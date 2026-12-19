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
import org.json.JSONObject\nimport java.util.Locale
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
                        stopSpamLoop("Сайт сообщил, что чат остановлен")
                        stopSelf()
                        break
                    }
                    if (result.banned) {
                        stopSpamLoop("БАН В ЧАТЕ: " + (result.error ?: "сервер запретил отправку"))
                        stopSelf()
                        break
                    }
                    if (result.restricted) {
                        val status = "Ограничение чата: " + (result.error ?: "пауза 30 сек.")
                        Logs.add(this@SpamForegroundService, "spam", status, "bad")
                        SpamState.set(true, status)
                        updateNotification(status)
                        delay(result.retryAfterMs.coerceIn(5_000L, 900_000L))
                        continue
                    }
                    if (result.error != null || !result.sent) {
                        val reason = "Отправка не подтверждена: " + (result.error ?: "неизвестный ответ сервера")
                        Logs.add(this@SpamForegroundService, "spam", reason, "bad")
                        stopSpamLoop(reason)
                        stopSelf()
                        break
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

    private data class SendResult(
        val stopped: Boolean = false,
        val error: String? = null,
        val sent: Boolean = false,
        val banned: Boolean = false,
        val restricted: Boolean = false,
        val retryAfterMs: Long = 30_000L
    )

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
                val json = try { JSONObject(body) } catch (_: Exception) { null }
                val text = (body + " " + (json?.toString() ?: "")).lowercase(Locale.ROOT)
                val ban = Regex("\\b(banned|ban|muted|mute|blocked|blacklisted)\\b|забанен|заблокирован|бан в чате|запрещено писать").containsMatchIn(text)
                val limited = response.code == 429 || Regex("rate.?limit|too many requests|too fast|cooldown|slow down|flood|ограничени|слишком часто|слишком быстро|подождите|флуд|лимит сообщений").containsMatchIn(text)
                if (json?.optBoolean("stopped", false) == true || json?.optJSONObject("data")?.optBoolean("stopped", false) == true)
                    return SendResult(stopped = true)
                if (ban || response.code == 403)
                    return SendResult(error = body.take(180).ifBlank { "HTTP ${response.code}: доступ к чату запрещён" }, banned = true)
                if (limited) {
                    val retry = json?.optLong("retryAfter", 30L)?.takeIf { it > 0 } ?: 30L
                    return SendResult(error = body.take(180).ifBlank { "слишком частые сообщения" }, restricted = true, retryAfterMs = (retry * 1000L).coerceIn(5_000L, 900_000L))
                }
                if (response.code == 401) return SendResult(error = "Авторизация отклонена (HTTP 401)")
                if (!response.isSuccessful) return SendResult(error = "HTTP ${response.code}: " + body.take(180))
                val confirmed = json?.let { root ->
                    val keys = listOf("success", "ok", "sent", "accepted", "created")
                    keys.any { root.opt(it) == true || root.optJSONObject("data")?.opt(it) == true } ||
                        listOf("status", "state", "result").any {
                            root.optString(it).lowercase(Locale.ROOT) in setOf("success", "ok", "sent", "accepted", "created")
                        }
                } ?: (text.contains("success") || text.contains("sent") || text.contains("успешно"))
                if (confirmed) SendResult(sent = true)
                else SendResult(error = "HTTP ${response.code}, но сервер не подтвердил отправку: " + body.take(220).ifBlank { "(пустой ответ)" })
            }
        } catch (_: java.net.SocketTimeoutException) {
            SendResult(error = "Таймаут ответа сервера")
        } catch (_: java.io.IOException) {
            SendResult(error = "Ошибка подключения к серверу")
        }
    }

    private fun stopSpamLoop(reason: String) {
        val wasRunning = running
        running = false
        loopJob?.cancel()
        loopJob = null
        SpamState.set(false, reason)
        if (wasRunning) Logs.add(this, "spam", "Спамер остановлен: $reason", if (reason.contains("ошиб", true) || reason.contains("бан", true) || reason.contains("не подтвержд", true)) "bad" else "")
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
