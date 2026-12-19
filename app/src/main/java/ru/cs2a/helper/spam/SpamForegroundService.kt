package ru.cs2a.helper.spam

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import ru.cs2a.helper.App
import ru.cs2a.helper.Logs
import ru.cs2a.helper.MainActivity
import ru.cs2a.helper.R
import ru.cs2a.helper.TokenStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Фоновая отправка сообщений с журналом событий и управлением из уведомления. */
class SpamForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loopJob: Job? = null
    @Volatile private var running = false
    @Volatile private var sentCount = 0
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        TokenStore.init(this)
        startForeground(NOTIF_ID, buildNotification("Подготовка…"))
        if (intent?.action == ACTION_STOP) {
            stopSpamLoop("Остановлено вручную")
            stopSelf()
            return START_NOT_STICKY
        }
        startSpamLoop()
        return START_NOT_STICKY
    }

    private fun startSpamLoop() {
        if (running) return
        val message = TokenStore.getString("spamText").trim()
        val jwt = TokenStore.jwt().orEmpty()
        if (message.isBlank() || jwt.isBlank() || !TokenStore.isApiTokenValid()) {
            val reason = "Не удалось запустить: проверьте сообщение и авторизацию"
            SpamState.set(false, reason)
            Logs.add(this, "spam", reason, "bad")
            updateNotification(reason)
            stopSelf()
            return
        }

        val intervalMs = TokenStore.getInt("spamDelay", 2000).coerceAtLeast(500)
        sentCount = 0
        running = true
        SpamState.set(true, "Запуск спамера…")
        Logs.add(this, "spam", "Спамер запущен. Интервал: ${intervalMs} мс", "ok")
        updateNotification("Подключение к чату…")
        loopJob = serviceScope.launch {
            while (isActive && running) {
                try {
                    val result = sendMessage(message, jwt)
                    if (result.stopped) {
                        stopSpamLoop("Чат остановлен сайтом")
                        stopSelf()
                        break
                    }
                    if (result.error != null) {
                        val status = "Ошибка: ${result.error}"
                        Logs.add(this@SpamForegroundService, "spam", result.error, "bad")
                        SpamState.set(true, status)
                        updateNotification(status)
                        delay(3_000L)
                        continue
                    }
                    sentCount++
                    val time = timeFormat.format(Date())
                    val status = "Работает · отправлено: $sentCount · последняя: $time"
                    Logs.add(this@SpamForegroundService, "spam", "Сообщение отправлено (#$sentCount)", "ok")
                    SpamState.set(true, status)
                    updateNotification("Отправлено: $sentCount · $time")
                    delay(intervalMs.toLong())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val messageText = "Ошибка: ${e.javaClass.simpleName}"
                    Logs.add(this@SpamForegroundService, "spam", messageText, "bad")
                    SpamState.set(true, messageText)
                    updateNotification(messageText)
                    delay(3_000L)
                }
            }
        }
    }

    private data class SendResult(val stopped: Boolean = false, val error: String? = null)

    private fun sendMessage(message: String, jwt: String): SendResult {
        val payload = JSONObject().put("text", message)
        val request = Request.Builder()
            .url("https://cs2run.app/chat/ru")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .header("Content-Type", "application/json")
            .header("Authorization", "JWT $jwt")
            .header("Origin", "https://cs2a.run")
            .header("Referer", "https://cs2a.run/")
            .header("Accept", "application/json, text/plain, */*")
            .header("User-Agent", "Mozilla/5.0 (Linux; Android) AppleWebKit/537.36")
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (response.code != 200) return SendResult(error = "HTTP ${response.code} — повтор через 3 сек.")
                val json = try { JSONObject(body) } catch (_: Exception) { JSONObject() }
                val data = json.optJSONObject("data")
                if (data?.optBoolean("stopped", false) == true) SendResult(stopped = true) else SendResult()
            }
        } catch (_: java.net.SocketTimeoutException) {
            SendResult(error = "Таймаут — повтор через 3 сек.")
        } catch (_: java.io.IOException) {
            SendResult(error = "Ошибка подключения — повтор через 3 сек.")
        }
    }

    private fun stopSpamLoop(reason: String) {
        val wasRunning = running
        running = false
        loopJob?.cancel()
        loopJob = null
        SpamState.set(false, reason)
        if (wasRunning) Logs.add(this, "spam", "Спамер остановлен: $reason", if (reason.contains("ошиб", true)) "bad" else "")
        updateNotification(reason)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = NotificationCompat.Builder(this, App.CHANNEL_SPAM)
            .setContentTitle("CS2A Помощник — отправка в чат")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(openIntent)
            .setOngoing(running)
            .setOnlyAlertOnce(true)
        if (running) {
            val stopIntent = PendingIntent.getService(
                this,
                STOP_REQUEST_CODE,
                Intent(this, SpamForegroundService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(android.R.drawable.ic_media_pause, "Остановить", stopIntent)
        }
        return builder.build()
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        manager.notify(NOTIF_ID, buildNotification(text))
    }

    override fun onDestroy() {
        if (running) {
            running = false
            SpamState.set(false, "Служба остановлена")
            Logs.add(this, "spam", "Служба спамера завершилась", "bad")
        }
        loopJob?.cancel()
        serviceScope.coroutineContext[Job]?.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "ru.cs2a.helper.spam.START"
        const val ACTION_STOP = "ru.cs2a.helper.spam.STOP"
        const val NOTIF_ID = 42
        private const val STOP_REQUEST_CODE = 43
    }
}
