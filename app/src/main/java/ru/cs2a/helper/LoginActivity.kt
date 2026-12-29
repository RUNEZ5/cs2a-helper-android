package ru.cs2a.helper

import android.annotation.SuppressLint
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.json.JSONTokener

// Один и тот же экран служит для входа (JWT подхватывается из localStorage) и для «обучения»
// формата отправки в чат: откройте чат и один раз напишите сообщение вручную — внедрённый
// скрипт (cs2a_inject.js) запомнит формат и мы сохраним его как JSON (TokenStore.spamTplJson).
// Фоновая служба спама при следующем запуске импортирует этот JSON в свой собственный WebView
// (window.__cs2aImportTpl) — учиться заново на каждом перезапуске не нужно.
class LoginActivity : AppCompatActivity() {
    private lateinit var webView: WebView
    private val handler = Handler(Looper.getMainLooper())
    private var polling = true
    private var accountSyncAttempted = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_login)
        TokenStore.init(this)

        webView = findViewById(R.id.webView)
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.addJavascriptInterface(Bridge(), "AndroidBridge")
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String?) {
                if (isFinishing || isDestroyed) return
                val js = assets.open("cs2a_inject.js").bufferedReader().use { it.readText() }
                view.evaluateJavascript(js, null)
            }
        }
        webView.loadUrl(ORIGIN)

        findViewById<Button>(R.id.doneBtn).setOnClickListener { finish() }
        findViewById<Button>(R.id.loginHint).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Вход в аккаунт")
                .setMessage("Войдите в свой аккаунт на сайте. После завершения нажмите «Готово». Для выхода из аккаунта используйте кнопку справа.")
                .setPositiveButton("Понятно", null)
                .show()
        }
        findViewById<android.view.View>(R.id.logoutBrowserBtn).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Выйти из аккаунта?")
                .setMessage("Будут удалены cookies и данные входа встроенного браузера. Привязка лицензии к текущему аккаунту CSGORun останется.")
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Выйти") { _, _ -> logoutFromBrowser() }
                .show()
        }
        pollToken()
    }

    private fun logoutFromBrowser() {
        polling = false
        accountSyncAttempted = true
        webView.evaluateJavascript(
            "(function(){try{localStorage.clear();sessionStorage.clear();}catch(e){} return true;})();"
        ) {
            if (isFinishing || isDestroyed) return@evaluateJavascript
            CookieManager.getInstance().removeAllCookies {
                if (isFinishing || isDestroyed) return@removeAllCookies
                CookieManager.getInstance().flush()
                WebStorage.getInstance().deleteAllData()
                webView.stopLoading()
                webView.clearCache(true)
                webView.clearHistory()
                webView.clearFormData()
                returnToLicenseScreen("Вы вышли из аккаунта. Для продолжения работы введите лицензионный ключ.")
            }
        }
    }

    private fun returnToLicenseScreen(message: String) {
        polling = false
        TokenStore.clearJwt()
        MedkitService.stop(this)
        TokenStore.saveSecret("licenseToken", "")
        TokenStore.setString("licenseLastValidated", "")
        TokenStore.setBool("licenseIsTrial", false)
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }

    private fun handleAccountLinkResult(result: LicenseResponse) {
        if (result.valid) {
            Toast.makeText(
                this,
                result.message.ifBlank { "Аккаунт CSGORun привязан к лицензии ✅" },
                Toast.LENGTH_LONG
            ).show()
            return
        }

        Toast.makeText(this, result.message, Toast.LENGTH_LONG).show()
        val permanentBindingError =
            result.message.contains("уже привязана к другому аккаунту", ignoreCase = true) ||
            result.message.contains("заблокирован", ignoreCase = true)
        if (!result.networkError && permanentBindingError) {
            returnToLicenseScreen("Лицензия не подходит для этого аккаунта. Введите действующий ключ.")
        }
    }

    private fun jsResultToString(raw: String?): String? {
        if (raw == null || raw == "null") return null
        return try { JSONTokener(raw).nextValue() as? String } catch (e: Exception) { null }
    }

    private fun pollToken() {
        if (!polling) return
        // Сохраняем fingerprint, который сайт передаёт в /current-state?montaznayaPena=...
        if (TokenStore.visitorId().isBlank()) {
            webView.evaluateJavascript("(function(){try{return localStorage.getItem('fp:visitorId')||'';}catch(e){return '';}})();") { raw ->
                if (!polling) return@evaluateJavascript
                jsResultToString(raw)?.takeIf { it.isNotBlank() }?.let { TokenStore.saveVisitorId(it) }
            }
        }
        webView.evaluateJavascript("(function(){try{return localStorage.getItem('auth-token')||'';}catch(e){return '';}})();") { raw ->
            if (!polling) return@evaluateJavascript
            val token = jsResultToString(raw)?.takeIf { it.isNotBlank() }
            if (token != null && token != TokenStore.jwt()) {
                accountSyncAttempted = false
                TokenStore.saveJwt(token)
                if (TokenStore.isApiTokenValid()) Toast.makeText(this, "Токен получен ✅", Toast.LENGTH_SHORT).show()
            }
            if (TokenStore.isApiTokenValid() && TokenStore.visitorId().isNotBlank()) {
                MedkitService.start(this@LoginActivity)
            }
            if (!accountSyncAttempted && TokenStore.isApiTokenValid()) {
                accountSyncAttempted = true
                lifecycleScope.launch {
                    val linked = LicenseManager.linkCsgorunAccount(this@LoginActivity)
                    handleAccountLinkResult(linked)
                }
            }
            if (polling) handler.postDelayed({ pollToken() }, 1000)
        }
    }

    inner class Bridge {
        @JavascriptInterface
        fun emit(type: String, json: String) {
            handler.post {
                if (!polling) return@post
                when (type) {
                    "profile" -> {
                        try {
                            val profile = JSONObject(json)
                            val userId = profile.optString("userId")
                            val username = profile.optString("username")
                            if (TokenStore.saveCsgorunUsername(userId, username)) {
                                lifecycleScope.launch {
                                    val linked = LicenseManager.linkCsgorunAccount(this@LoginActivity)
                                    handleAccountLinkResult(linked)
                                }
                            }
                        } catch (e: Exception) { }
                    }
                    "jwt" -> {
                        try {
                            val token = JSONObject(json).optString("token")
                            if (token.isNotBlank()) {
                                val tokenChanged = token != TokenStore.jwt()
                                if (tokenChanged) accountSyncAttempted = false
                                TokenStore.saveJwt(token)
                                if (TokenStore.visitorId().isNotBlank()) MedkitService.start(this@LoginActivity)
                                if (!accountSyncAttempted) {
                                    accountSyncAttempted = true
                                    lifecycleScope.launch {
                                        val linked = LicenseManager.linkCsgorunAccount(this@LoginActivity)
                                        handleAccountLinkResult(linked)
                                    }
                                }
                            }
                        } catch (e: Exception) { }
                    }
                    "learned" -> {
                        webView.evaluateJavascript("window.__cs2aExportTpl();") { raw ->
                            val tplJson = jsResultToString(raw)
                            if (!tplJson.isNullOrBlank()) {
                                TokenStore.setString("spamTplJson", tplJson)
                                TokenStore.setBool("spamHasTemplate", true)
                                Toast.makeText(this@LoginActivity, "Формат отправки записан ✅", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
            }
        }

        @JavascriptInterface
        fun resolve(reqId: Int, json: String) { /* не используется на этом экране */ }
    }

    override fun onDestroy() {
        polling = false
        handler.removeCallbacksAndMessages(null)
        webView.stopLoading()
        webView.removeJavascriptInterface("AndroidBridge")
        (webView.parent as? android.view.ViewGroup)?.removeView(webView)
        webView.destroy()
        super.onDestroy()
    }
}
