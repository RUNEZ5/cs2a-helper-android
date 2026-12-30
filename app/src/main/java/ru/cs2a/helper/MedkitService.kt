package ru.cs2a.helper

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Keeps the site's own Centrifuge subscription alive while the Android app is in background.
 * The only subscription used here is the authenticated account's public medkit event channel.
 */
class MedkitService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val socketClient = OkHttpClient.Builder()
        .pingInterval(25, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()
    private var loopJob: Job? = null
    // A changed site JWT requires a fresh Centrifuge connection token and subscription.
    private var activeJwt: String? = null
    @Volatile private var socket: WebSocket? = null
    private val dedupeLock = Any()
    private var lastPayload = ""
    private var lastPayloadAt = 0L
    private var lastConnectionLogAt = 0L

    override fun onCreate() {
        super.onCreate()
        TokenStore.init(this)
        running = true
        startForeground(NOTIFICATION_ID, buildNotification())
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!TokenStore.isApiTokenValid() || TokenStore.visitorId().isBlank() ||
            TokenStore.getSecret("licenseToken").isBlank()
        ) {
            stopSelf()
            return START_NOT_STICKY
        }
        TokenStore.setBool("medkitAuto", true)
        val currentJwt = TokenStore.jwt()
        if (loopJob?.isActive != true || activeJwt != currentJwt) {
            loopJob?.cancel()
            socket?.cancel()
            activeJwt = currentJwt
            loopJob = serviceScope.launch { connectionLoop() }
        }
        return START_STICKY
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 940, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, App.CHANNEL_ACTIVITY)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("CS2AHelper")
            .setContentText("Автоактивация аптечки активна")
            .setContentIntent(open)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private suspend fun connectionLoop() {
        var retryDelay = 3_000L
        while (serviceScope.isActive) {
            if (!TokenStore.isApiTokenValid() || TokenStore.getSecret("licenseToken").isBlank()) {
                stopSelf()
                break
            }
            if (TokenStore.visitorId().isBlank()) {
                delay(10_000L)
                continue
            }
            val token = Api.fetchCentrifugeToken()
            if (token.isNullOrBlank()) {
                logConnection("Не удалось получить токен события аптечки; повтор через 15 секунд", "bad")
                delay(15_000L)
                continue
            }
            connectAndWait(token)
            delay(retryDelay)
            retryDelay = (retryDelay * 2L).coerceAtMost(30_000L)
        }
    }

    private suspend fun connectAndWait(token: String) {
        val ended = CompletableDeferred<Unit>()
        val request = Request.Builder()
            .url(CENTRIFUGE_URL)
            .header("Origin", SITE_ORIGIN)
            .build()
        val listener = object : WebSocketListener() {
            private var subscribeSent = false

            override fun onOpen(webSocket: WebSocket, response: Response) {
                logConnection("Соединение с каналом аптечки установлено", "ok")
                val command = JSONObject()
                    .put("id", 1)
                    .put("connect", JSONObject().put("token", token).put("name", "js"))
                webSocket.send(command.toString() + "\n")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                for (line in text.split('\n')) {
                    if (line.isBlank()) continue
                    val frame = try { JSONObject(line) } catch (_: Exception) { continue }
                    if (frame.optInt("id") == 1) {
                        if (frame.has("error")) {
                            logConnection("Сервер отклонил подключение аптечки: ${frame.optJSONObject("error") ?: frame.opt("error")}", "bad")
                            ended.complete(Unit)
                            webSocket.close(1000, "Centrifuge connect rejected")
                            continue
                        }
                        if (frame.optJSONObject("connect") != null && !subscribeSent) {
                            subscribeSent = true
                            val subscribe = JSONObject()
                                .put("id", 2)
                                .put("subscribe", JSONObject().put("channel", MEDKIT_CHANNEL))
                            webSocket.send(subscribe.toString() + "\n")
                        }
                    }
                    if (frame.optInt("id") == 2 && frame.has("error")) {
                        logConnection("Сервер отклонил подписку на аптечку: ${frame.optJSONObject("error") ?: frame.opt("error")}", "bad")
                        ended.complete(Unit)
                        webSocket.close(1000, "Centrifuge subscription rejected")
                        continue
                    }
                    val push = frame.optJSONObject("push") ?: continue
                    if (push.has("disconnect")) {
                        ended.complete(Unit)
                        webSocket.close(1000, "Centrifuge disconnected")
                        continue
                    }
                    if (push.optString("channel") != MEDKIT_CHANNEL) continue
                    val data = push.optJSONObject("pub")?.optJSONObject("data") ?: continue
                    handleMedkitEvent(data)
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                ended.complete(Unit)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                logConnection("Соединение аптечки оборвалось: ${t.message ?: "ошибка сети"}", "bad")
                ended.complete(Unit)
            }
        }
        val activeSocket = socketClient.newWebSocket(request, listener)
        socket = activeSocket
        try {
            ended.await()
        } finally {
            activeSocket.close(1000, "Reconnecting")
            if (socket === activeSocket) socket = null
        }
    }

    private fun handleMedkitEvent(payload: JSONObject) {
        val fingerprint = payload.toString()
        val now = System.currentTimeMillis()
        synchronized(dedupeLock) {
            if (fingerprint == lastPayload && now - lastPayloadAt < 5_000L) return
            lastPayload = fingerprint
            lastPayloadAt = now
        }
        // The server decides whether the medkit can actually be claimed. A locked response
        // is not retried; one publication results in one POST and never a retry loop.
        serviceScope.launch {
            val result = Api.useMedkit()
            val message = when {
                result.error != null -> "Запрос аптечки: ${result.error}"
                result.unauthorized -> "Запрос аптечки: токен устарел"
                result.status in 200..299 -> "Аптечка: запрос принят (HTTP ${result.status})"
                else -> "Аптечка: сервер вернул HTTP ${result.status}"
            }
            Logs.add(applicationContext, "medkit", message, if (result.status in 200..299) "ok" else "bad")
        }
    }

    private fun logConnection(message: String, level: String) {
        val now = System.currentTimeMillis()
        if (level == "ok" || now - lastConnectionLogAt >= 30_000L) {
            lastConnectionLogAt = now
            Logs.add(applicationContext, "medkit", message, level)
        }
    }

    override fun onDestroy() {
        loopJob?.cancel()
        socket?.cancel()
        socket = null
        serviceScope.cancel()
        activeJwt = null
        running = false
        requestedJwt = null
        super.onDestroy()
    }

    companion object {
        private const val ACTION_STOP = "ru.cs2a.helper.action.STOP_MEDKIT"
        private const val NOTIFICATION_ID = 42
        private const val CENTRIFUGE_URL = "wss://ws.cs2run.app/connection/websocket"
        private const val SITE_ORIGIN = "https://cs2a.run"
        private const val MEDKIT_CHANNEL = "csgorun:medkit"

        @Volatile private var running = false
        @Volatile private var requestedJwt: String? = null

        @Synchronized
        fun start(context: Context) {
            val app = context.applicationContext
            TokenStore.init(app)
            if (!TokenStore.isApiTokenValid() || TokenStore.visitorId().isBlank() ||
                TokenStore.getSecret("licenseToken").isBlank()
            ) return
            val jwt = TokenStore.jwt()
            TokenStore.setBool("medkitAuto", true)
            if (running && requestedJwt == jwt) return
            requestedJwt = jwt
            ContextCompat.startForegroundService(app, Intent(app, MedkitService::class.java))
        }

        @Synchronized
        fun stop(context: Context) {
            val app = context.applicationContext
            TokenStore.init(app)
            TokenStore.setBool("medkitAuto", false)
            requestedJwt = null
            app.stopService(Intent(app, MedkitService::class.java))
        }
    }
}
