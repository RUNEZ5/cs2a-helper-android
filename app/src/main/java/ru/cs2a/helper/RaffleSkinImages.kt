package ru.cs2a.helper

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Resolves transparent Factory New item artwork. The real raffle wear and ID stay unchanged. */
object RaffleSkinImages {
    private const val SKINS_URL = "https://raw.githubusercontent.com/ByMykel/CSGO-API/main/public/api/en/skins_not_grouped.json"
    private const val CHARMS_URL = "https://raw.githubusercontent.com/ByMykel/CSGO-API/main/public/api/en/keychains.json"
    private val lock = Mutex()
    @Volatile private var imageUrls: Map<String, String>? = null

    suspend fun loadFactoryNew(context: Context, item: Lottery): Bitmap? {
        val url = lock.withLock {
            imageUrls ?: buildIndex(context.applicationContext).also { imageUrls = it }
        }[item.id.toString()]?.takeIf { it.isNotBlank() } ?: return null
        val file = File(context.cacheDir, "raffle_fn_" + item.id + ".png")
        if (!file.exists() || file.length() == 0L) {
            val bytes = download(url) ?: return null
            file.writeBytes(bytes)
        }
        return decodeScaled(file)
    }

    private fun decodeScaled(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val maxSide = 360
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxSide && bounds.outHeight / (sample * 2) >= maxSide) {
            sample *= 2
        }
        return BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        })
    }

    private fun buildIndex(context: Context): Map<String, String> {
        val result = mutableMapOf<String, String>()
        val skinsText = readCachedJson(context, "cs2_skins_fn.json", SKINS_URL)
        if (skinsText != null) {
            val array = JSONArray(skinsText)
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                if (!obj.optJSONObject("wear")?.optString("name").equals("Factory New", true)) continue
                val marketName = obj.optString("market_hash_name")
                val image = obj.optString("image")
                if (marketName.isNotBlank() && image.startsWith("https://")) {
                    result[marketName.substringBeforeLast(" (Factory New)")] = image
                }
            }
        }
        val charmsText = readCachedJson(context, "cs2_keychains.json", CHARMS_URL)
        if (charmsText != null) {
            val array = JSONArray(charmsText)
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val name = obj.optString("name")
                val image = obj.optString("image")
                if (name.isNotBlank() && image.startsWith("https://")) {
                    result[name] = image
                    result["Charm | " + name] = image
                }
            }
        }
        val mapped = mutableMapOf<String, String>()
        for (lottery in LOTTERIES) {
            val cleanName = lottery.name.substringBeforeLast(" (").trim()
            val charmName = cleanName.substringAfter(" | ", cleanName)
            mapped[lottery.id.toString()] = result[cleanName] ?: result["Charm | " + charmName] ?: result[charmName] ?: ""
        }
        return mapped
    }

    private fun readCachedJson(context: Context, name: String, url: String): String? {
        val file = File(context.cacheDir, name)
        if (file.exists() && System.currentTimeMillis() - file.lastModified() < 7L * 24 * 60 * 60 * 1000) {
            return runCatching { file.readText() }.getOrNull()
        }
        val text = download(url)?.toString(Charsets.UTF_8)
            ?: return runCatching { if (file.exists()) file.readText() else null }.getOrNull()
        runCatching { file.writeText(text) }
        return text
    }

    private fun download(url: String): ByteArray? = try {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 12000
        connection.readTimeout = 20000
        connection.requestMethod = "GET"
        connection.setRequestProperty("User-Agent", "CS2A-Helper-Android")
        try { connection.inputStream.use { it.readBytes() } } finally { connection.disconnect() }
    } catch (_: Exception) { null }
}
