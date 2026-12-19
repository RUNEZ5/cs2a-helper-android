package ru.cs2a.helper.spam

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import ru.cs2a.helper.App
import ru.cs2a.helper.MainActivity
import ru.cs2a.helper.R
import ru.cs2a.helper.TokenStore
import java.util.concurrent.TimeUnit

/**
 * Фоновая отправка по тому же прямому HTTP-запросу, что и cs2run_spamer.py.
 * Не обучает и не сохраняет шаблоны, не ведёт счётчик/историю отправок.
 */
class SpamForegroundService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()
    @Volatile private var running = false
    private var loopToken = 0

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
        return START_STICKY
    }

    private fun startSpamLoop() {
        if (running) return
        val message = TokenStore.getString("spamText")
        if (message.isBlank()) {
            stopSpamLoop("Введите сообщение")
            return
        }
        if (!TokenStore.isApiTokenValid()) {
            stopSpamLoop("Нет действующего JWT — войдите на cs2a.run")
            return
        }
        running = true
        loopToken++
        setStatus("Запущено")
        step(loopToken)
    }

    private fun stopSpamLoop(reason: String) {
        running = false
        loopToken++
        setStatus(reason)
    }

    private fun setStatus(value: String) {
        SpamState.set(running, value)
        TokenStore.setString("spamStatus", value)
        updateNotification(value)
    }

    private fun step(myToken: Int) {
        if (!running || myToken != loopToken) return
        val message = TokenStore.getString("spamText")
        if (message.isBlank()) {
            stopSpamLoop("Остановлено: пустое сообщение")
            return
        }
        val jwt = TokenStore.jwt().orEmpty()
        if (jwt.isBlank() || !TokenStore.isApiTokenValid()) {
            stopSpamLoop("Остановлено: JWT истёк — войдите заново")
            return
        }
        val body = JSONObject().put("text", message).toString()
            .toRequestBody("application/json; charset=utf-8".toMediaType())
        val request = Request.Builder()
            .url(CHAT_URL)
            .post(body)
            .header("Authorization", "JWT $jwt")
            .header("Origin", "https://cs2a.run")
            .header("Referer", "https://cs2a.run/")
            .header("Accept", "application/json, text/plain, */*")
            .header("User-Agent", USER_AGENT)
            .build()

        Thread {
            try {
                client.newCall(request).execute().use { response ->
                    val responseText = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        retry(myToken, "HTTP ${response.code}")
                        return@Thread
                    }
                    val json = JSONObject(responseText)
                    val data = json.opt("data")
                    if (data is JSONObject && data.optBoolean("stopped", false)) {
                        handler.post {
                            if (myToken == loopToken && running) stopSpamLoop("Чат остановлен сервером")
                        }
                        return@Thread
                    }
                    val delay = TokenStore.getInt("spamDelay", 1900).coerceAtLeast(500)
                    val status = if (data == true) "Работает" else "Сервер вернул неожиданный ответ"
                    handler.post {
                        if (myToken == loopToken && running) {
                            setStatus(status)
                            handler.postDelayed({ step(myToken) }, delay.toLong())
                        }
                    }
                }
            } catch (e: Exception) {
                retry(myToken, when (e) {
                    is java.net.SocketTimeoutException -> "Таймаут — повтор через 3 сек."
                    is java.io.IOException -> "Ошибка подключения — повтор через 3 сек."
                    else -> "Ошибка запроса — повтор через 3 сек."
                })
            }
        }.start()
    }

    private fun retry(myToken: Int, message: String) {
        handler.post {
            if (myToken != loopToken || !running) return@post
            setStatus(message)
            handler.postDelayed({ step(myToken) }, RETRY_DELAY_MS)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, App.CHANNEL_SPAM)
            .setContentTitle("CS2A Помощник — чат")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(openIntent)
            .setOngoing(running)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    override fun onDestroy() {
        running = false
        loopToken++
        SpamState.set(false, "Остановлено")
        client.dispatcher.cancelAll()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "ru.cs2a.helper.spam.START"
        const val ACTION_STOP = "ru.cs2a.helper.spam.STOP"
        const val NOTIF_ID = 42
        private const val CHAT_URL = "https://cs2run.app/chat/ru"
        private const val RETRY_DELAY_MS = 3_000L
        private const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
    }
}
