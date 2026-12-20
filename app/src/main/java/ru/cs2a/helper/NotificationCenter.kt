package ru.cs2a.helper

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class Cs2aNotice(
    val id: String,
    val type: Int,
    val title: String,
    val description: String,
    val amount: String,
    val createdAt: String,
    val isRead: Boolean
)

object NotificationCenter {
    private const val PREFS = "cs2a_notice_center"
    private const val HISTORY = "history"
    private const val INITIALIZED = "initialized"
    private val allowedTypes = setOf(15, 89, 73, 141)

    fun schedule(context: Context) {
        val immediate = OneTimeWorkRequestBuilder<Cs2aNotificationWorker>().build()
        WorkManager.getInstance(context).enqueueUniqueWork("cs2a_server_notifications_initial", androidx.work.ExistingWorkPolicy.KEEP, immediate)
        val request = PeriodicWorkRequestBuilder<Cs2aNotificationWorker>(15, TimeUnit.MINUTES).build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            "cs2a_server_notifications", ExistingPeriodicWorkPolicy.UPDATE, request
        )
    }

    fun history(context: Context): List<Cs2aNotice> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(HISTORY, "[]") ?: "[]"
        val array = try { JSONArray(raw) } catch (_: Exception) { JSONArray() }
        return (0 until array.length()).mapNotNull { i ->
            val o = array.optJSONObject(i) ?: return@mapNotNull null
            Cs2aNotice(o.optString("id"), o.optInt("type"), o.optString("title"),
                o.optString("description"), o.optString("amount"), o.optString("createdAt"), o.optBoolean("isRead"))
        }.sortedByDescending { it.createdAt }
    }

    internal fun process(context: Context, list: List<JSONObject>) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val old = history(context).associateBy { it.id }.toMutableMap()
        val fresh = list.mapNotNull { parse(it) }.distinctBy { it.id }
        val firstRun = !prefs.getBoolean(INITIALIZED, false)
        for (notice in fresh) {
            val previous = old.put(notice.id, notice)
            if (!firstRun && previous == null) post(context, notice)
        }
        val saved = JSONArray()
        old.values.sortedByDescending { it.createdAt }.take(100).forEach { n ->
            saved.put(JSONObject().put("id", n.id).put("type", n.type).put("title", n.title)
                .put("description", n.description).put("amount", n.amount)
                .put("createdAt", n.createdAt).put("isRead", n.isRead))
        }
        prefs.edit().putString(HISTORY, saved.toString()).putBoolean(INITIALIZED, true).apply()
    }

    private fun parse(o: JSONObject): Cs2aNotice? {
        val type = o.optInt("type", -1)
        if (type !in allowedTypes) return null
        val id = o.opt("id")?.toString()?.takeIf { it.isNotBlank() && it != "null" } ?: return null
        val p = o.optJSONObject("payload") ?: JSONObject()
        fun value(key: String): String = if (p.has(key)) p.opt(key).toString() else o.opt(key)?.toString().orEmpty()
        val symbol = value("currencySymbol").ifBlank { "$" }
        val amount = when (type) {
            15 -> value("amount").takeIf { it.isNotBlank() }?.let { "$symbol$it" } ?: ""
            89 -> value("price").takeIf { it.isNotBlank() }?.let { "$" + it } ?: ""
            73, 141 -> value("amount").takeIf { it.isNotBlank() }?.let { "$symbol$it" } ?: ""
            else -> ""
        }
        val item = when (type) {
            15 -> value("name")
            89 -> value("slug").ifBlank { value("localizationKey") }
            141 -> "Фрибет"
            73 -> "Денежный промокод"
            else -> ""
        }
        val title = if (type == 15) "Победа в розыгрыше" else "Промокод активирован"
        val description = when (type) {
            15 -> item.ifBlank { "Вы выиграли приз" }
            89 -> if (item.isBlank()) "Получен кейс" else "Получен кейс: $item"
            141 -> "Получен фрибет"
            else -> "Средства начислены на баланс"
        }
        return Cs2aNotice(id, type, title, description, amount, o.optString("createdAt"), o.optBoolean("isRead"))
    }

    private fun post(context: Context, n: Cs2aNotice) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val manager = context.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && manager.getNotificationChannel("cs2a_rewards") == null) {
            manager.createNotificationChannel(NotificationChannel("cs2a_rewards", "Победы и промокоды", NotificationManager.IMPORTANCE_DEFAULT))
        }
        val text = listOf(n.description, n.amount).filter { it.isNotBlank() }.joinToString(" · ")
        val notification = NotificationCompat.Builder(context, "cs2a_rewards")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(n.title).setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true).setOnlyAlertOnce(true).build()
        manager.notify(n.id.hashCode(), notification)
    }
}

class Cs2aNotificationWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        TokenStore.init(applicationContext)
        val visitor = TokenStore.visitorId()
        val expectedUser = TokenStore.csgorunUserId()
        if (visitor.isBlank() || expectedUser.isNullOrBlank() || !TokenStore.isApiTokenValid()) return Result.retry()
        return try {
            val encoded = URLEncoder.encode(visitor, Charsets.UTF_8.name())
            val response = Api.call("/current-state?montaznayaPena=$encoded", "GET")
            if (response.error != null || response.unauthorized || response.status !in 200..299) return Result.retry()
            val root = response.data ?: return Result.retry()
            val data = root.optJSONObject("data") ?: root
            val auth = data.optJSONObject("auth") ?: return Result.retry()
            val actualUser = auth.optJSONObject("user")?.opt("id")?.toString()
            if (actualUser != expectedUser) return Result.failure()
            val array = findNotifications(data) ?: return Result.retry()
            val notices = (0 until array.length()).mapNotNull { array.optJSONObject(it) }
            NotificationCenter.process(applicationContext, notices)
            Result.success()
        } catch (_: Exception) { Result.retry() }
    }

    private fun findNotifications(root: JSONObject, depth: Int = 0): JSONArray? {
        if (depth > 6) return null
        root.optJSONArray("notifications")?.let { return it }
        val keys = root.keys()
        while (keys.hasNext()) {
            val child = root.optJSONObject(keys.next()) ?: continue
            findNotifications(child, depth + 1)?.let { return it }
        }
        return null
    }
}
