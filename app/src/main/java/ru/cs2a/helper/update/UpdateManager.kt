package ru.cs2a.helper.update

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import ru.cs2a.helper.BuildConfig
import java.io.File
import java.util.concurrent.TimeUnit

// Проверка обновлений через GitHub Releases: workflow сборки (.github/workflows/build.yml)
// после каждой сборки публикует релиз с тегом "v<номер_сборки>" и прикреплённым .apk; номер
// сборки совпадает с versionCode самого приложения (прокинут в build.gradle.kts через
// -PappVersionCode). "latest" у GitHub — это просто самый свежий непомеченный как pre-release
// релиз, поэтому отдельный "rolling"-тег не нужен.
object UpdateManager {
    private const val REPO = "RUNEZ5/cs2a-helper-android"
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    data class UpdateInfo(val versionCode: Int, val versionName: String, val apkUrl: String, val notes: String)
    data class CheckResult(val info: UpdateInfo? = null, val failed: Boolean = false)
    private var activeDownloadId: Long? = null

    suspend fun checkLatest(): CheckResult = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url("https://api.github.com/repos/$REPO/releases/latest")
                .header("Accept", "application/vnd.github+json")
                .build()
            client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return@withContext CheckResult(failed = true)
                val text = res.body?.string() ?: return@withContext CheckResult(failed = true)
                parseRelease(text, BuildConfig.VERSION_CODE)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { CheckResult(failed = true) }
    }

    internal fun parseRelease(text: String, currentVersion: Int): CheckResult {
        return try {
                val o = JSONObject(text)
                val tag = o.optString("tag_name")
                val code = tag.removePrefix("v").toIntOrNull() ?: return CheckResult(failed = true)
                if (code <= currentVersion) return CheckResult()
                val assets = o.optJSONArray("assets") ?: return CheckResult(failed = true)
                var apkUrl: String? = null
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    val url = a.optString("browser_download_url")
                    if (a.optString("name").endsWith(".apk") &&
                        url.startsWith("https://github.com/$REPO/releases/download/$tag/")) {
                        apkUrl = url
                        break
                    }
                }
                if (apkUrl == null) return CheckResult(failed = true)
                CheckResult(UpdateInfo(code, o.optString("name", tag), apkUrl, o.optString("body", "")))
        } catch (e: Exception) { CheckResult(failed = true) }
    }

    fun downloadAndInstall(ctx: Context, info: UpdateInfo, onQueued: () -> Unit = {}) {
        val app = ctx.applicationContext
        if (activeDownloadId != null) {
            Toast.makeText(app, "Обновление уже скачивается", Toast.LENGTH_SHORT).show()
            return
        }
        val dm = app.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val dir = app.getExternalFilesDir("updates")
        if (dir == null) {
            Toast.makeText(app, "Хранилище недоступно. Повторите позже.", Toast.LENGTH_LONG).show()
            return
        }
        if (!dir.exists()) dir.mkdirs()
        val file = File(dir, "cs2a-helper-update-${info.versionCode}.apk")
        if (file.exists()) file.delete()

        val request = DownloadManager.Request(Uri.parse(info.apkUrl))
            .setTitle("CS2A Помощник — обновление ${info.versionName}")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationUri(Uri.fromFile(file))
            .setAllowedOverMetered(true)

        var downloadId = -1L
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1)
                if (id != downloadId) return
                if (intent.action != DownloadManager.ACTION_DOWNLOAD_COMPLETE) return
                val status = try {
                    dm.query(DownloadManager.Query().setFilterById(downloadId))?.use { cursor ->
                        if (cursor.moveToFirst()) cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)) else null
                    }
                } catch (_: Exception) { null }
                // Ignore premature broadcasts; only the DownloadManager status is authoritative.
                if (status != null && status != DownloadManager.STATUS_SUCCESSFUL && status != DownloadManager.STATUS_FAILED) return
                try { app.unregisterReceiver(this) } catch (_: Exception) {}
                activeDownloadId = null
                if (status != DownloadManager.STATUS_SUCCESSFUL || !file.exists()) {
                    Toast.makeText(app, "Не удалось скачать обновление. Повторите попытку.", Toast.LENGTH_LONG).show()
                    return
                }
                try {
                val uri = FileProvider.getUriForFile(app, app.packageName + ".fileprovider", file)
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                app.startActivity(installIntent)
                } catch (_: Exception) {
                    Toast.makeText(app, "Не удалось открыть установщик. Проверьте разрешение на установку приложений.", Toast.LENGTH_LONG).show()
                }
            }
        }
        val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                app.registerReceiver(receiver, filter)
            }
            downloadId = dm.enqueue(request)
            activeDownloadId = downloadId
            onQueued()
        } catch (_: Exception) {
            try { app.unregisterReceiver(receiver) } catch (_: Exception) {}
            activeDownloadId = null
            Toast.makeText(app, "Не удалось начать загрузку обновления.", Toast.LENGTH_LONG).show()
        }
    }
}
