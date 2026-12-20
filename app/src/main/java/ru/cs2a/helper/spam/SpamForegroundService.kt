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
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/** Фоновая отправка сообщений с журналом событий и управлением из уведомления. */
class SpamForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loopJob: Job? = null
    @Volatile private var running = false
    private val client = OkHttpClient.Builder()
        // Python requests не повторяет POST автоматически; отключаем скрытые повторы OkHttp.
        .retryOnConnectionFailure(false)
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

        val intervalMs = FIXED_COOLDOWN_MS
        running = true
        SpamState.set(true, "Запуск спамера…")
        Logs.add(this, "spam", "Спамер запущен. Фиксированный интервал: ${intervalMs} мс", "ok")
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
                        val status = "Сервер просит увеличить паузу: " + (result.error ?: "tooMany")
                        Logs.add(this@SpamForegroundService, "spam", status, "bad")
                        SpamState.set(true, status)
                        updateNotification(status)
                        delay(result.retryAfterMs.coerceAtLeast(intervalMs.toLong()))
                        continue
                    }
                    if (result.error != null || !result.sent) {
                        val reason = "Ответ чата: " + (result.error ?: "отправка не подтверждена")
                        Logs.add(this@SpamForegroundService, "spam", reason, "bad")
                        SpamState.set(true, reason)
                        updateNotification(reason)
                        delay(3_000L)
                        continue
                    }
                    // Успешные отправки не считаем и не записываем в журнал.
                    SpamState.set(true, "Работает · интервал ${intervalMs} мс")
                    updateNotification("Работает · интервал ${intervalMs} мс")
                    // Следующая отправка — не раньше чем через 2020 мс после server date.
                    delay(result.cooldownRemainingMs.coerceAtLeast(0L))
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
        val retryAfterMs: Long = 3_000L,
        val cooldownRemainingMs: Long = FIXED_COOLDOWN_MS.toLong()
    )

    /** Ответы разбираются по контракту Python-клиента. HTTP 403 сам по себе не означает бан. */
    private fun sendMessage(message: String, jwt: String): SendResult {
        val payload = JSONObject().put("text", message)
        val request = Request.Builder()
            .url("https://onemails.net/chat/ru")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .header("Content-Type", "application/json")
            .header("Authorization", "JWT $jwt")
            .header("Origin", "https://cs2a.run")
            .header("Referer", "https://cs2a.run/")
            .header("Accept", "application/json, text/plain, */*")
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                val root = try { JSONObject(body) } catch (_: Exception) { null }
                val data = root?.optJSONObject("data")
                val errorCode = sequenceOf(root?.optString("error").orEmpty(), data?.optString("error").orEmpty())
                    .firstOrNull { it.isNotBlank() }.orEmpty()
                val normalizedError = errorCode.lowercase(Locale.ROOT)

                if (data?.optBoolean("stopped", false) == true) return SendResult(stopped = true)

                val rootBanned = root?.optBoolean("failed", false) == true && root.optBoolean("ban", false)
                val dataBanned = data?.optBoolean("failed", false) == true && data.optBoolean("ban", false)
                if (rootBanned || dataBanned || normalizedError in setOf("banned", "chatbanned", "userbanned")) {
                    return SendResult(error = body.take(180).ifBlank { "Сервер сообщил о бане в чате" }, banned = true)
                }

                if (normalizedError in setOf("tomany", "toomany", "too_many", "too_many_requests") || response.code == 429) {
                    val retrySeconds = root?.optLong("retryAfter", 3L)?.takeIf { it > 0 } ?: 3L
                    return SendResult(error = body.take(180).ifBlank { "tooMany" }, restricted = true,
                        retryAfterMs = (retrySeconds * 1000L).coerceIn(3_000L, 900_000L))
                }
                if (response.code == 401) return SendResult(error = "Авторизация отклонена (HTTP 401)")
                if (response.code != 200) return SendResult(error = "HTTP ${response.code}: " + body.take(180))

                // Успех подтверждается success=true и data=true; date задаёт начало кулдауна.
                if (root?.optBoolean("success", false) == true && root.opt("data") == true) {
                    val serverDate = parseServerDate(root.optString("date"))
                    val remaining = serverDate?.let {
                        (it.time + FIXED_COOLDOWN_MS - System.currentTimeMillis()).coerceAtLeast(0L)
                    } ?: FIXED_COOLDOWN_MS.toLong()
                    SendResult(sent = true, cooldownRemainingMs = remaining)
                } else {
                    SendResult(error = body.take(220).ifBlank { "Неожиданный ответ сервера" })
                }
            }
        } catch (_: java.net.SocketTimeoutException) {
            SendResult(error = "Таймаут ответа сервера")
        } catch (_: java.io.IOException) {
            SendResult(error = "Ошибка подключения к серверу")
        }
    }
    private fun parseServerDate(value: String?): Date? {
        if (value.isNullOrBlank()) return null
        return try {
            val parser = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSX", Locale.US)
            parser.timeZone = TimeZone.getTimeZone("UTC")
            parser.isLenient = false
            parser.parse(value)
        } catch (_: Exception) {
            null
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
        private const val FIXED_COOLDOWN_MS = 2020
        const val ACTION_START = "ru.cs2a.helper.spam.START"
        const val ACTION_STOP = "ru.cs2a.helper.spam.STOP"
        const val NOTIF_ID = 42
        private const val STOP_REQUEST_CODE = 43
    }
}
