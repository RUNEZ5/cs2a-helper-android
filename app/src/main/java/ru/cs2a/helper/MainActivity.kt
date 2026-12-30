package ru.cs2a.helper

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.Gravity
import android.widget.ScrollView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ImageView
import android.graphics.BitmapFactory
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.cs2a.helper.alarm.AlarmScheduler
import ru.cs2a.helper.spam.SpamForegroundService
import ru.cs2a.helper.spam.SpamState
import ru.cs2a.helper.update.UpdateManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.net.URL
import android.content.ClipData

class MainActivity : AppCompatActivity() {
    companion object {
        private const val KEY_RISK_WARNING_ACCEPTED = "risk_warning_accepted"
    }

    private val handler = Handler(Looper.getMainLooper())
    private val raffleCountdownViews = linkedMapOf<Int, TextView>()
    private val raffleCountdownTick = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            for ((id, view) in raffleCountdownViews) {
                val finish = TokenStore.getString("raffle_${id}_roundFinish").toLongOrNull() ?: 0L
                view.text = when {
                    finish <= 0L -> "СИНХРОНИЗАЦИЯ РАУНДА…"
                    now >= finish -> "ИДЁТ ПРОКРУТКА"
                    else -> {
                        val seconds = ((finish - now) / 1000L).coerceAtLeast(0L)
                        val days = seconds / 86400L
                        val hours = (seconds % 86400L) / 3600L
                        val minutes = (seconds % 3600L) / 60L
                        val secs = seconds % 60L
                        if (days > 0) String.format(Locale.US, "ДО КОНЦА: %dд %02d:%02d:%02d", days, hours, minutes, secs)
                        else String.format(Locale.US, "ДО КОНЦА: %02d:%02d:%02d", hours, minutes, secs)
                    }
                }
            }
            handler.postDelayed(this, 1_000L)
        }
    }

    // Первичный проход автоучастия не должен отменяться при пересоздании Activity.
    private val raffleAutomationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var selectedPromoResultsCategory = "activated"
    private var analyticsLoading = false
    private var analyticsLastLoadedAt = 0L
    private var mainUiActive = false
    private var layoutGeneration = 0
    private var selectedTab = "farm"
    private var updateCheckRunning = false
    private var updateDialog: AlertDialog? = null
    private val notifPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) Toast.makeText(this, "Без разрешения на уведомления не будет видно, что служба спама работает", Toast.LENGTH_LONG).show()
    }
    private val panels: Map<String, View>
        get() = mapOf(
            "farm" to findViewById<View>(R.id.panelFarm),
            "raffles" to findViewById<View>(R.id.panelRaffles),
            "spam" to findViewById<View>(R.id.panelSpam),
            "status" to findViewById<View>(R.id.panelStatus),
            "promo" to findViewById<View>(R.id.panelPromo),
            "analytics" to findViewById<View>(R.id.panelAnalytics),
            "about" to findViewById<View>(R.id.panelAbout),
        )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        selectedTab = savedInstanceState?.getString("selectedTab") ?: "farm"
        TokenStore.init(this)
        verifyLicenseAndContinue()
    }

    override fun onResume() {
        super.onResume()
        if (mainUiActive && TokenStore.getSecret("licenseToken").isBlank()) {
            stopLicensedServices()
            showLicenseScreen("Доступ к приложению отозван. Введите действующий лицензионный ключ.")
            return
        }
        if (mainUiActive && TokenStore.isApiTokenValid() && TokenStore.visitorId().isNotBlank()) {
            MedkitService.start(this)
        }
    }

    override fun onDestroy() {
        mainUiActive = false
        handler.removeCallbacksAndMessages(null)
        updateDialog?.dismiss()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("selectedTab", selectedTab)
        super.onSaveInstanceState(outState)
    }

    
    private fun continueIntoApp() {
        layoutGeneration++
        setContentView(R.layout.activity_main)
        findViewById<View>(R.id.mainRoot).background = StarfieldDrawable()
        val preferences = getSharedPreferences("app_preferences", MODE_PRIVATE)
        if (preferences.getBoolean(KEY_RISK_WARNING_ACCEPTED, false)) {
            initializeMainUi()
        } else {
            showFirstLaunchDisclaimer()
        }
        scheduleLicenseRecheck()
    }

    private fun verifyLicenseAndContinue() {
        showLicenseScreen("Проверяю лицензию…", loading = true)
        lifecycleScope.launch {
            val token = TokenStore.getSecret("licenseToken")
            if (token.isBlank()) {
                stopLicensedServices()
                showLicenseScreen("Для использования приложения необходим лицензионный ключ.")
                return@launch
            }
            val result = LicenseManager.validate(this@MainActivity, token)
            if (result.valid) {
                TokenStore.setString("licenseLastValidated", System.currentTimeMillis().toString())
                TokenStore.setBool("licenseIsTrial", result.isTrial)
                TokenStore.setInt("licenseDurationDays", result.durationDays ?: -1)
                continueIntoApp()
            } else {
                val last = TokenStore.getString("licenseLastValidated").toLongOrNull() ?: 0L
                val grace = 72L * 60L * 60L * 1000L
                if (result.networkError && last > 0L && System.currentTimeMillis() - last < grace) {
                    continueIntoApp()
                } else {
                    if (!result.networkError) {
                        TokenStore.saveSecret("licenseToken", "")
                        TokenStore.setString("licenseLastValidated", "")
                    }
                    stopLicensedServices()
                    showLicenseScreen(
                        if (result.networkError) "Не удалось связаться с сервером. Проверьте интернет и попробуйте снова."
                        else "Лицензия недействительна, истекла или была отозвана. Введите действующий ключ."
                    )
                }
            }
        }
    }

    private fun showLicenseScreen(message: String, loading: Boolean = false) {
        layoutGeneration++
        mainUiActive = false
        handler.removeCallbacksAndMessages(null)
        raffleCountdownViews.clear()
        analyticsLoading = false
        analyticsLastLoadedAt = 0L
        updateDialog?.dismiss()
        val root = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.bg))
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(40), dp(24), dp(24))
        }
        root.addView(content)
        content.addView(TextView(this).apply {
            text = "CS2A ПОМОЩНИК"
            textSize = 25f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent))
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(-1, -2))
        content.addView(TextView(this).apply {
            text = "АКТИВАЦИЯ ЛИЦЕНЗИИ"
            textSize = 18f
            gravity = Gravity.CENTER
            setPadding(0, dp(18), 0, dp(22))
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text))
        }, LinearLayout.LayoutParams(-1, -2))
        content.addView(TextView(this).apply {
            text = message
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(20))
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.textDim))
        }, LinearLayout.LayoutParams(-1, -2))
        val keyInput = EditText(this).apply {
            hint = "Введите лицензионный ключ"
            isSingleLine = true
            isEnabled = !loading
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            minHeight = dp(48)
            setPadding(dp(18), dp(14), dp(18), dp(14))
        }
        content.addView(keyInput, LinearLayout.LayoutParams(-1, -2))
        val activate = Button(this).apply {
            text = if (loading) "ПОДОЖДИТЕ…" else "АКТИВИРОВАТЬ"
            isEnabled = !loading
        }
        content.addView(activate, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
        activate.setOnClickListener {
            val key = keyInput.text.toString().trim()
            if (key.isBlank()) {
                keyInput.error = "Введите ключ"
                return@setOnClickListener
            }
            activate.isEnabled = false
            activate.text = "АКТИВАЦИЯ…"
            lifecycleScope.launch {
                val result = LicenseManager.activate(this@MainActivity, key)
                if (result.valid && !result.token.isNullOrBlank()) {
                    TokenStore.saveSecret("licenseToken", result.token)
                    TokenStore.setBool("licenseIsTrial", result.isTrial)
                    TokenStore.setInt("licenseDurationDays", result.durationDays ?: -1)
                    TokenStore.setString("licenseLastValidated", System.currentTimeMillis().toString())
                    Toast.makeText(this@MainActivity, "Лицензия успешно активирована", Toast.LENGTH_LONG).show()
                    continueIntoApp()
                } else {
                    activate.isEnabled = true
                    activate.text = "АКТИВИРОВАТЬ"
                    Toast.makeText(this@MainActivity, result.message, Toast.LENGTH_LONG).show()
                }
            }
        }
        val contact = Button(this).apply {
            text = "НАПИСАТЬ В ЛС КАНАЛА"
            isEnabled = !loading
            setOnClickListener {
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/runchikist?direct"))) }
                catch (_: Exception) { Toast.makeText(this@MainActivity, "Свяжитесь с администратором: https://t.me/runchikist?direct", Toast.LENGTH_LONG).show() }
            }
        }
        content.addView(contact, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        setContentView(root)
    }

    private fun stopLicensedServices() {
        TokenStore.setBool("rafflesAuto", false)
        for (item in LOTTERIES) {
            TokenStore.setBool("rafflesAuto_" + item.id, false)
            AlarmScheduler.cancelLottery(this, item.id)
        }
        TokenStore.setBool("farmAuto", false)
        TokenStore.setBool("promoAuto", false)
        TokenStore.setBool("vipAuto", false)
        TokenStore.setBool("promoScanRequested", false)
        TokenStore.setBool("vipScanRequested", false)
        MedkitService.stop(this)
        stopService(Intent(this, SpamForegroundService::class.java))
        stopService(Intent(this, PromoTelegramService::class.java))
        stopService(Intent(this, ActivityStatusService::class.java))
    }

    private fun scheduleLicenseRecheck() {
        handler.postDelayed({
            lifecycleScope.launch {
                val token = TokenStore.getSecret("licenseToken")
                if (token.isBlank()) {
                    stopLicensedServices()
                    showLicenseScreen("Лицензия не найдена. Введите ключ.")
                    return@launch
                }
                val result = LicenseManager.validate(this@MainActivity, token)
                if (result.valid) {
                    TokenStore.setString("licenseLastValidated", System.currentTimeMillis().toString())
                    TokenStore.setBool("licenseIsTrial", result.isTrial)
                    TokenStore.setInt("licenseDurationDays", result.durationDays ?: -1)
                    if (mainUiActive) refreshJwtPasteVisibility()
                    scheduleLicenseRecheck()
                } else {
                    val last = TokenStore.getString("licenseLastValidated").toLongOrNull() ?: 0L
                    val grace = 72L * 60L * 60L * 1000L
                    if (result.networkError && last > 0L && System.currentTimeMillis() - last < grace) {
                        scheduleLicenseRecheck()
                    } else {
                        if (!result.networkError) {
                            TokenStore.saveSecret("licenseToken", "")
                            TokenStore.setString("licenseLastValidated", "")
                        }
                        stopLicensedServices()
                        showLicenseScreen("Лицензия недействительна или отозвана. Свяжитесь с администратором через личные сообщения канала.")
                    }
                }
            }
        }, 6L * 60L * 60L * 1000L)
    }

    private fun showFirstLaunchDisclaimer() {
        AlertDialog.Builder(this)
            .setTitle("Предупреждение и принятие рисков")
            .setMessage(
                "Это приложение предоставляется «как есть». Использование его функций может привести к " +
                    "ограничению, блокировке или потере доступа к аккаунту, потере средств и другим последствиям. " +
                    "Вы самостоятельно оцениваете риски и несёте ответственность за использование приложения и его функций.\n\n" +
                    "Разработчик не гарантирует отсутствие санкций со стороны сторонних сервисов и не несёт " +
                    "ответственности за блокировки или ограничения аккаунта, а также связанные с этим последствия. " +
                    "Принимая условия, вы подтверждаете, что понимаете риски и не будете предъявлять автору " +
                    "претензии в связи с блокировкой или ограничением аккаунта."
            )            .setCancelable(false)            .setPositiveButton("Принимаю риски и ответственность") { _, _ ->                getSharedPreferences("app_preferences", MODE_PRIVATE)                    .edit()
                    .putBoolean(KEY_RISK_WARNING_ACCEPTED, true)
                    .apply()
                initializeMainUi()
            }
            .setNegativeButton("Не принимаю — выйти") { _, _ ->
                finish()
            }
            .show()
    }

    private fun initializeMainUi() {
        mainUiActive = true
        if (TokenStore.isApiTokenValid() && TokenStore.visitorId().isNotBlank()) {
            MedkitService.start(this)
        }
        // Сначала скрываем все include-панели: в FrameLayout не должно оставаться
        // видимой панели по умолчанию, особенно последней панели «О разработчике».
        panels.values.forEach { it.visibility = View.GONE }
        showTab(selectedTab.takeIf { panels.containsKey(it) } ?: "farm")
        findViewById<Button>(R.id.tabFarm).setOnClickListener { showTab("farm") }
        findViewById<Button>(R.id.tabRaffles).setOnClickListener { showTab("raffles") }
        findViewById<Button>(R.id.tabSpam).setOnClickListener { showTab("spam") }
        findViewById<Button>(R.id.tabStatus).setOnClickListener { showTab("status") }
        findViewById<Button>(R.id.tabPromo).setOnClickListener { showTab("promo") }
        findViewById<Button>(R.id.tabAnalytics).setOnClickListener { showTab("analytics") }
        findViewById<TextView>(R.id.topSettingsBtn).setOnClickListener { showAppSettings() }
        findViewById<View>(R.id.topNotificationsBtn).setOnClickListener { showNotificationsInbox() }

        setupFarm()
        setupRaffles()
        setupSpam()
        setupStatus()
        setupAnalytics()
        setupPromo()
        setupDeveloper()
        refreshLoop()
        checkForUpdate(silent = true)
        ensureNotificationPermission()
        NotificationCenter.schedule(this)
    }

    private fun showAppSettings() {
        val options = arrayOf(
            "Настройки уведомлений Android",
            "Разрешение на уведомления",
            "Оптимизация батареи",
            "Проверить обновления",
            "Диагностические логи",
            "О приложении"
        )
        AlertDialog.Builder(this)
            .setTitle("Настройки CS2A Helper")
            .setAdapter(android.widget.ArrayAdapter(this, R.layout.settings_option, options)) { _, which ->
                when (which) {
                    0 -> {
                        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                        try { startActivity(intent) }
                        catch (_: Exception) { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
                    }
                    1 -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                        ) ensureNotificationPermission()
                        else Toast.makeText(this, "Разрешение на уведомления уже выдано или не требуется на этой версии Android", Toast.LENGTH_LONG).show()
                    }
                    2 -> {
                        try {
                            val pm = getSystemService(POWER_SERVICE) as PowerManager
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !pm.isIgnoringBatteryOptimizations(packageName)) {
                                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
                            } else Toast.makeText(this, "Ограничение батареи уже отключено", Toast.LENGTH_SHORT).show()
                        } catch (_: Exception) { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                    }
                    3 -> checkForUpdate(silent = false)
                    4 -> exportDiagnosticLogs()
                    5 -> showTab("about")
                }
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun showNotificationsInbox() {
        val notices = NotificationCenter.history(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(8))
        }
        root.addView(TextView(this).apply {
            text = "ВАШИ НАГРАДЫ"
            textSize = 11f
            letterSpacing = 0.12f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent))
        })
        if (notices.isEmpty()) {
            root.addView(TextView(this).apply {
                text = "Здесь появятся победы в розыгрышах и активированные промокоды."
                textSize = 14f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.textDim))
                setPadding(0, dp(18), 0, dp(18))
            })
        } else {
            notices.forEach { notice ->
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(if (notice.isRead) 0xFF182235.toInt() else 0xFF202F46.toInt())
                        cornerRadius = dp(14).toFloat()
                        setStroke(dp(1), 0x44566B91)
                    }
                }
                card.addView(TextView(this).apply {
                    text = if (notice.type == 15) "ПОБЕДА В РОЗЫГРЫШЕ" else "ПРОМОКОД АКТИВИРОВАН"
                    textSize = 13f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent))
                })
                card.addView(TextView(this).apply {
                    text = notice.description
                    textSize = 14f
                    setPadding(0, dp(7), 0, dp(3))
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text))
                })
                if (notice.amount.isNotBlank()) card.addView(TextView(this).apply {
                    text = notice.amount
                    textSize = 22f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(0xFF42D392.toInt())
                })
                card.addView(TextView(this).apply {
                    text = notice.createdAt.replace("T", " ").replace(".000Z", " UTC")
                    textSize = 13f
                    setPadding(0, dp(5), 0, 0)
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.textDim))
                })
                val params = LinearLayout.LayoutParams(-1, -2)
                params.bottomMargin = dp(9)
                root.addView(card, params)
            }
        }
        val scroll = ScrollView(this).apply { addView(root) }
        AlertDialog.Builder(this)
            .setTitle("Уведомления")
            .setView(scroll)
            .setPositiveButton("Закрыть", null)
            .setNeutralButton("Настройки Android") { _, _ ->
                val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                try { startActivity(intent) }
                catch (_: Exception) { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
            }
            .show()
    }

    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // ---------------- Обновления (GitHub Releases) ----------------
    private fun checkForUpdate(silent: Boolean) {
        if (updateCheckRunning || updateDialog?.isShowing == true) return
        val generation = layoutGeneration
        updateCheckRunning = true
        lifecycleScope.launch {
            val result = try { UpdateManager.checkLatest() } finally { updateCheckRunning = false }
            if (isFinishing || isDestroyed || generation != layoutGeneration) return@launch
            val info = result.info
            if (info == null) {
                if (!silent) updateDialog = AlertDialog.Builder(this@MainActivity)
                    .setTitle("Проверка обновлений")
                    .setMessage(if (result.failed) "Не удалось проверить обновления. Проверьте интернет и повторите позже."
                        else "У вас установлена последняя версия приложения.")
                    .setPositiveButton("Закрыть", null)
                    .show()
                return@launch
            }
            updateDialog = AlertDialog.Builder(this@MainActivity)
                .setTitle("Доступно обновление: ${info.versionName}")
                .setMessage(info.notes.ifBlank { "Новая версия приложения." })
                .setPositiveButton("Скачать и установить") { _, _ ->
                    UpdateManager.downloadAndInstall(this@MainActivity, info) {
                        Toast.makeText(this@MainActivity, "Скачивание начато, уведомление появится по завершении", Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton("Позже", null)
                .show()
        }
    }

    private fun showTab(name: String) {
        selectedTab = name
        // Скрываем предыдущую панель до показа выбранного раздела.
        val selectedPanel = panels[name]
        for ((k, v) in panels) {
            if (k != name) {
                v.animate().cancel()
                v.visibility = View.GONE
                v.alpha = 1f
                v.translationY = 0f
            }
        }
        selectedPanel?.let { panel ->
            panel.animate().cancel()
            panel.visibility = View.VISIBLE
            panel.alpha = 0f
            panel.translationY = 18f

            panel.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(280L)
                .setInterpolator(android.view.animation.DecelerateInterpolator(1.7f))
                .start()
        }

        val page = when (name) {
            "farm" -> "Ферма" to "Ежедневные награды и автоматизация"
            "raffles" -> "Розыгрыши" to "Автоматическое участие и расписание"
            "spam" -> "Чат-активность" to "Управление сообщениями и шаблоном"
            "promo" -> "Промокоды" to "Поиск, проверка и активация"
            "status" -> "Статус и настройки" to "Аккаунт, обслуживание и диагностика"
            "analytics" -> "Статистика" to "Ваш профиль и общие показатели CS2A"
            "about" -> "О приложении" to "Информация о разработчике"
            else -> "CS2A Helper" to "Ваш помощник"
        }
        findViewById<TextView>(R.id.pageTitle).text = page.first
        findViewById<TextView>(R.id.pageSubtitle).text = page.second
        if (name == "analytics") refreshAnalytics()

        val tabIds = mapOf(
            "farm" to R.id.tabFarm,
            "raffles" to R.id.tabRaffles,
            "spam" to R.id.tabSpam,
            "promo" to R.id.tabPromo,
            "status" to R.id.tabStatus,
            "analytics" to R.id.tabAnalytics
        )
        for ((key, id) in tabIds) {
            val tab = findViewById<Button>(id)
            val selected = key == name
            tab.setTextColor(ContextCompat.getColor(this, if (selected) R.color.bg else R.color.textDim))
            tab.compoundDrawableTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(this, if (selected) R.color.bg else R.color.textDim)
            )
            tab.isSelected = selected
            tab.backgroundTintList = null
            tab.setBackgroundResource(R.drawable.nav_tab_background)
        }
        findViewById<View>(R.id.pageScroll).scrollTo(0, 0)
        tabIds[name]?.let { id ->
            val tab = findViewById<Button>(id)
            tab.post {
                if (tab.isSelected) tab.requestRectangleOnScreen(android.graphics.Rect(0, 0, tab.width, tab.height), true)
            }
        }
    }


    // ---------------- Аналитика ----------------
    private fun setupAnalytics() {
        findViewById<Button>(R.id.analyticsRefreshBtn).setOnClickListener { refreshAnalytics(force = true) }
    }

    private fun refreshAnalytics(force: Boolean = false) {
        if (analyticsLoading) return
        if (!TokenStore.isApiTokenValid()) {
            findViewById<TextView>(R.id.analyticsStatus).text = "Сначала войдите на cs2a.run во вкладке «Статус»."
            return
        }
        if (!force && System.currentTimeMillis() - analyticsLastLoadedAt < 60_000L) return
        analyticsLoading = true
        val generation = layoutGeneration
        val refresh = findViewById<Button>(R.id.analyticsRefreshBtn)
        refresh.isEnabled = false
        refresh.text = "ЗАГРУЖАЮ…"
        findViewById<TextView>(R.id.analyticsStatus).text = "Запрашиваю актуальные данные аккаунта и сайта…"
        lifecycleScope.launch {
            try {
                val result = Api.getAnalytics()
                if (generation != layoutGeneration) return@launch
                val snapshot = result.snapshot
                if (snapshot == null) {
                    findViewById<TextView>(R.id.analyticsStatus).text = result.error ?: "Не удалось загрузить статистику."
                    return@launch
                }
                renderAnalytics(snapshot)
                analyticsLastLoadedAt = snapshot.fetchedAt
                findViewById<TextView>(R.id.analyticsStatus).text = "Данные успешно загружены · личные показатели сверены по ID аккаунта."
            } catch (e: Exception) {
                if (generation != layoutGeneration) return@launch
                findViewById<TextView>(R.id.analyticsStatus).text = "Ошибка загрузки: ${e.message ?: "неизвестная ошибка"}"
            } finally {
                if (generation == layoutGeneration) {
                analyticsLoading = false
                refresh.isEnabled = true
                refresh.text = "ОБНОВИТЬ СТАТИСТИКУ"
                }
            }
        }
    }

    private fun renderAnalytics(data: Api.AnalyticsSnapshot) {
        val profile = findViewById<LinearLayout>(R.id.analyticsProfileCard)
        profile.removeAllViews()

        fun addProfileLine(target: LinearLayout, label: String, value: String, valueColor: Int? = null) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, dp(8))
            }
            row.addView(TextView(this).apply {
                text = label
                textSize = 12f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.textDim))
            }, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(TextView(this).apply {
                text = value
                textSize = 13f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(valueColor ?: ContextCompat.getColor(this@MainActivity, R.color.text))
                gravity = Gravity.END
            }, LinearLayout.LayoutParams(0, -2, 1.15f))
            target.addView(row)
            target.addView(View(this).apply { setBackgroundColor(0x33566B91) },
                LinearLayout.LayoutParams(-1, dp(1)))
        }

        fun money(value: Double?): String {
            if (value == null) return "—"
            val formatted = formatAnalyticsNumber(value, 2)
            val currency = data.currency?.takeIf { it.isNotBlank() }
            return if (currency == null) formatted else "$formatted $currency"
        }

        addProfileLine(profile, "Аккаунт", data.username)
        addProfileLine(profile, "Дата регистрации", formatAnalyticsDate(data.registeredAt))
        addProfileLine(profile, "Депозит за 30 дней", money(data.deposits30Usd), 0xFFFFC857.toInt())

        val rubWallets = data.wallets.filter {
            it.currencyId == 1 || it.currency.equals("RUB", true) || it.currency == "₽" || it.currency.contains("руб", true)
        }
        val usdWallets = data.wallets.filter {
            it.currencyId == 2 || it.currency.equals("USD", true) || it.currency == "$" || it.currency.contains("дол", true)
        }

        fun addWalletBlock(title: String, wallets: List<Api.WalletSnapshot>, color: Int, tint: Int) {
            val block = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(13), dp(10), dp(13), dp(10))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(0x24151D2B)
                    cornerRadius = dp(13).toFloat()
                    setStroke(dp(2), color)
                }
            }
            block.addView(TextView(this).apply {
                text = title
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(color)
                setPadding(0, 0, 0, dp(5))
            })
            if (wallets.isEmpty()) {
                block.addView(TextView(this).apply {
                    text = "Данные по этому кошельку пока недоступны."
                    textSize = 12f
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.textDim))
                    setPadding(0, dp(6), 0, dp(4))
                })
            }
            wallets.forEach { wallet ->
                fun walletMoney(value: Double?): String =
                    if (value == null) "—" else "${formatAnalyticsNumber(value, 2)} ${wallet.currency}"
                addProfileLine(block, "Баланс", walletMoney(wallet.balance))
                addProfileLine(block, "Депозиты", walletMoney(wallet.totalDeposits), 0xFF42D392.toInt())
                addProfileLine(block, "Выводы", walletMoney(wallet.totalWithdraws), 0xFF63A9FF.toInt())
                val deposits = wallet.totalDeposits
                val withdraws = wallet.totalWithdraws
                if (deposits != null && withdraws != null) {
                    val net = deposits - withdraws
                    when {
                        net > 0.005 -> addProfileLine(block, "Ваш минус", walletMoney(net), 0xFFFF7777.toInt())
                        net < -0.005 -> addProfileLine(block, "Вы в плюсе на", walletMoney(kotlin.math.abs(net)), 0xFF42D392.toInt())
                        else -> addProfileLine(block, "Вы в нуле", walletMoney(0.0), 0xFFB8C5D8.toInt())
                    }
                }
            }
            profile.addView(block, LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(12)
            })
        }

        addWalletBlock("RUB  ·  РУБЛИ", rubWallets, 0xFF35D49A.toInt(), 0xFF35D49A.toInt())
        addWalletBlock("USD  ·  ДОЛЛАРЫ", usdWallets, 0xFF579BFF.toInt(), 0xFF579BFF.toInt())

        val otherWallets = data.wallets.filter { it !in rubWallets && it !in usdWallets }
        if (otherWallets.isNotEmpty()) {
            addWalletBlock("ДРУГИЕ ВАЛЮТЫ", otherWallets, 0xFF8995A8.toInt(), 0xFF8995A8.toInt())
        }

        profile.addView(TextView(this).apply {
            text = "Показатели отражают разницу депозитов и выводов, а не гарантированный выигрыш или проигрыш. Не пытайся отыгрываться депозитами."
            textSize = 11.5f
            setTextColor(0xFFB7C3FF.toInt())
            setPadding(0, dp(12), 0, dp(4))
        })

        val stats = findViewById<LinearLayout>(R.id.analyticsSiteStats)
        stats.removeAllViews()
        val labels = listOf(
            "playersTotal" to "Игроки",
            "upgradesTotal" to "Апгрейды",
            "boxbattlesTotal" to "Битвы кейсов",
            "boxOpeningsTotal" to "Открытия кейсов",
            "terminalSessionsTotal" to "Сессии терминала",
            "winsTotal" to "Сумма выигрышей"
        )
        val available = labels.mapNotNull { (key, label) -> data.siteStatistics[key]?.let { Triple(key, label, it) } }
        if (available.isEmpty()) {
            stats.addView(TextView(this).apply {
                text = "Общая статистика пока недоступна: сервер не вернул данные /v1/statistics/state."
                textSize = 12f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.textDim))
            })
        } else {
            for (chunk in available.chunked(2)) {
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                for ((key, label, value) in chunk) {
                    val tile = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(10), dp(12), dp(10), dp(12))
                        background = android.graphics.drawable.GradientDrawable().apply {
                            setColor(0x331B2944)
                            cornerRadius = dp(12).toFloat()
                            setStroke(dp(1), 0x44566B91)
                        }
                    }
                    tile.addView(TextView(this).apply {
                        text = label
                        textSize = 11f
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.textDim))
                    })
                    tile.addView(TextView(this).apply {
                        text = formatAnalyticsNumber(value, if (key == "winsTotal") 2 else 0)
                        textSize = 19f
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent))
                        setPadding(0, dp(5), 0, 0)
                    })
                    val params = LinearLayout.LayoutParams(0, -2, 1f)
                    if (row.childCount > 0) params.leftMargin = dp(8)
                    row.addView(tile, params)
                }
                if (chunk.size == 1) row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply { leftMargin = dp(8) })
                val rowParams = LinearLayout.LayoutParams(-1, -2)
                if (stats.childCount > 0) rowParams.topMargin = dp(8)
                stats.addView(row, rowParams)
            }
        }
        findViewById<TextView>(R.id.analyticsUpdated).text = "Обновлено: ${SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.getDefault()).format(Date(data.fetchedAt))}"
    }

    private fun formatAnalyticsNumber(value: Double, decimals: Int): String {
        val symbols = java.text.DecimalFormatSymbols(Locale("ru", "RU"))
        val format = java.text.DecimalFormat("#,##0.##", symbols)
        format.maximumFractionDigits = decimals
        format.minimumFractionDigits = 0
        return format.format(value)
    }

    private fun formatAnalyticsDate(value: String?): String {
        if (value.isNullOrBlank()) return "не найдена в ответе API"
        val millis = value.toLongOrNull()?.let { if (it < 10_000_000_000L) it * 1000L else it } ?: run {
            try { java.time.Instant.parse(value).toEpochMilli() } catch (_: Exception) {
                try { java.time.OffsetDateTime.parse(value).toInstant().toEpochMilli() } catch (_: Exception) {
                    try { java.time.LocalDate.parse(value.take(10)).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli() } catch (_: Exception) { null }
                }
            }
        }
        return millis?.let { SimpleDateFormat("dd.MM.yyyy", Locale.getDefault()).format(Date(it)) } ?: value
    }

    private fun setupDeveloper() {
        val generation = layoutGeneration
        val photo = findViewById<ImageView>(R.id.developerPhoto)
        lifecycleScope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                try {
                    URL("https://i.pinimg.com/736x/27/1c/84/271c846c76dc801be5ff6f1a80bc56b0.jpg")
                        .openConnection()
                        .apply {
                            connectTimeout = 15000
                            readTimeout = 20000
                        }
                        .getInputStream()
                        .use { BitmapFactory.decodeStream(it) }
                } catch (_: Exception) {
                    null
                }
            }
            if (bitmap != null && generation == layoutGeneration) photo.setImageBitmap(bitmap)
        }
    }

    private fun setupPromo() {
        val apiId = findViewById<EditText>(R.id.promoApiId)
        val apiHash = findViewById<EditText>(R.id.promoApiHash)
        val phone = findViewById<EditText>(R.id.promoPhone)
        val code = findViewById<EditText>(R.id.promoLoginCode)
        val password = findViewById<EditText>(R.id.promoPassword)
        val mirror = findViewById<Spinner>(R.id.promoMirror)

        apiId.setText(TokenStore.getString("promoApiId"))
        apiHash.setText(TokenStore.getSecret("promoApiHash"))
        phone.setText(TokenStore.getSecret("promoPhone"))
        mirror.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, PromoActivator.mirrors)
        val savedMirror = TokenStore.getString("promoMirror", "cs2a.run")
        mirror.setSelection(PromoActivator.mirrors.indexOf(savedMirror).coerceAtLeast(0))
        // Restore the pending Telegram authorization step after Activity recreation.
        refreshPromoAuthUi()
        if (TokenStore.getBool("licenseIsTrial")) {
            findViewById<View>(R.id.promoHistoryScanCard).visibility = View.GONE
        }

        val promoResultTitles = mapOf(
            "activated" to "Активированные промокоды",
            "deposit" to "Не активированы · условия депозита",
            "used" to "Не активированы · уже использованы",
            "invalid" to "Не активированы · неверные или истекшие",
            "other" to "Не активированы · другие причины"
        )
        fun selectPromoResults(category: String) {
            selectedPromoResultsCategory = category
            findViewById<TextView>(R.id.promoResultsTitle).text = promoResultTitles[category] ?: "Результаты"
            findViewById<TextView>(R.id.promoResultsList).text = PromoActivator.historyForCategory(category)
        }
        val promoResultCategories = arrayOf(
            "Активированные",
            "Не активированы · требуется депозит",
            "Не активированы · уже использованы",
            "Не активированы · неверные или истекшие",
            "Не активированы · другие причины"
        )
        val promoResultKeys = arrayOf("activated", "deposit", "used", "invalid", "other")
        findViewById<Button>(R.id.promoResultsCategoryBtn).setOnClickListener {
            val current = promoResultKeys.indexOf(selectedPromoResultsCategory).coerceAtLeast(0)
            AlertDialog.Builder(this)
                .setTitle("История промокодов")
                .setSingleChoiceItems(promoResultCategories, current) { dialog, which ->
                    selectPromoResults(promoResultKeys[which])
                    dialog.dismiss()
                }
                .setNegativeButton("Закрыть", null)
                .show()
        }
        findViewById<Button>(R.id.promoTelegramInfoBtn).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Зачем нужны TG ID и TG Hash?")
                .setMessage(
                    "Эти данные нужны приложению, чтобы подключиться к Telegram и находить промокоды в публикациях выбранного публичного канала.\n\n" +
                    "Разработчик не получает доступ к вашим личным перепискам: авторизация Telegram хранится на вашем устройстве. Приложение использует её для чтения публикаций этого канала и не отправляет сообщения, не открывает личные диалоги и не передаёт историю ваших чатов на сервер разработчика.\n\n" +
                    "Важно: Telegram авторизует приложение от имени вашего аккаунта. Поэтому нельзя честно обещать, что сам Telegram API технически не допускает других действий; однако в текущей реализации они не используются."
                )
                .setPositiveButton("Понятно", null)
                .show()
        }
        selectPromoResults(selectedPromoResultsCategory)

        findViewById<Button>(R.id.promoStartBtn).setOnClickListener {
            val id = apiId.text.toString().trim().toIntOrNull()
            val hash = apiHash.text.toString().trim()
            val number = phone.text.toString().trim()
            if (id == null || id <= 0 || hash.isBlank() || number.isBlank()) {
                Toast.makeText(this, "Заполните API ID, API Hash и номер Telegram", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            if (!TokenStore.isApiTokenValid()) {
                Toast.makeText(this, "Сначала войдите на выбранное зеркало CS2A во вкладке «Статус»", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            TokenStore.setString("promoApiId", id.toString())
            TokenStore.saveSecret("promoApiHash", hash)
            TokenStore.saveSecret("promoPhone", number)
            TokenStore.setString("promoMirror", PromoActivator.mirrors[mirror.selectedItemPosition])
            TokenStore.setBool("promoAuto", false)
            TokenStore.setBool("promoScanRequested", false)
            PromoTelegramService.start(this)
            findViewById<TextView>(R.id.promoStatus).text = "Подключаюсь к Telegram…"
        }
        findViewById<Button>(R.id.promoScanBtn).setOnClickListener {
            PromoTelegramService.scanHistory(this)
            findViewById<TextView>(R.id.promoStatus).text = "Проверяю историю канала…"
        }
        findViewById<Button>(R.id.promoMonitorBtn).setOnClickListener {
            if (!TokenStore.isApiTokenValid()) {
                Toast.makeText(this, "Сначала войдите на выбранное зеркало CS2A во вкладке «Статус»", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            PromoTelegramService.startMonitoring(this)
            findViewById<TextView>(R.id.promoStatus).text = "Запускаю мониторинг канала…"
        }
        findViewById<Button>(R.id.vipScanBtn).setOnClickListener {
            if (TokenStore.getString("promoApiId").isBlank() || TokenStore.getSecret("promoApiHash").isBlank() || TokenStore.getSecret("promoPhone").isBlank()) {
                Toast.makeText(this, "Сначала заполните и подключите Telegram выше", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            if (!TokenStore.isApiTokenValid()) {
                Toast.makeText(this, "Сначала войдите на выбранное зеркало CS2A во вкладке «Статус»", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            if (TokenStore.getBool("licenseIsTrial")) {
                Toast.makeText(this, "Проверка истории недоступна в тестовом периоде", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            PromoTelegramService.scanVipHistory(this)
            findViewById<TextView>(R.id.vipScanStatus).text = "VIP · подключаюсь и проверяю историю…"
        }
        findViewById<Button>(R.id.vipScanStopBtn).setOnClickListener {
            PromoTelegramService.stopVipHistoryScan(this)
            findViewById<TextView>(R.id.vipScanStatus).text = "VIP · останавливаю проверку…"
        }
        findViewById<Button>(R.id.vipMonitorBtn).setOnClickListener {
            if (TokenStore.getString("promoApiId").isBlank() || TokenStore.getSecret("promoApiHash").isBlank() || TokenStore.getSecret("promoPhone").isBlank()) {
                Toast.makeText(this, "Сначала заполните и подключите Telegram выше", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            if (!TokenStore.isApiTokenValid()) {
                Toast.makeText(this, "Сначала войдите на выбранное зеркало CS2A во вкладке «Статус»", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            PromoTelegramService.startVipMonitoring(this)
            findViewById<TextView>(R.id.vipStatus).text = "VIP · подключаю приватный канал…"
        }
        findViewById<Button>(R.id.vipStopBtn).setOnClickListener {
            PromoTelegramService.stopVipMonitoring(this)
            findViewById<TextView>(R.id.vipStatus).text = "VIP · мониторинг остановлен"
        }
        findViewById<Button>(R.id.promoSubmitCodeBtn).setOnClickListener {
            val value = code.text.toString().trim()
            if (value.isBlank()) { Toast.makeText(this, "Введите код из Telegram", Toast.LENGTH_SHORT).show(); return@setOnClickListener }
            PromoTelegramService.submitCode(this, value)
            code.text.clear()
        }
        findViewById<Button>(R.id.promoSubmitPasswordBtn).setOnClickListener {
            val value = password.text.toString()
            if (value.isBlank()) { Toast.makeText(this, "Введите пароль 2FA", Toast.LENGTH_SHORT).show(); return@setOnClickListener }
            PromoTelegramService.submitPassword(this, value)
            password.text.clear()
        }
        findViewById<Button>(R.id.promoScanStopBtn).setOnClickListener {
            PromoTelegramService.stopHistoryScan(this)
            findViewById<TextView>(R.id.promoStatus).text = "Останавливаю проверку истории…"
        }
        findViewById<Button>(R.id.promoClearHistoryBtn).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Удалить историю промокодов?")
                .setMessage("Будут удалены сохранённые результаты активации для текущего аккаунта. Повторная проверка сможет найти эти коды снова.")
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Удалить") { _, _ ->
                    if (PromoActivator.clearCurrentAccountHistory()) {
                        selectPromoResults(selectedPromoResultsCategory)
                        Toast.makeText(this, "История промокодов очищена", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this, "Нет активного токена аккаунта", Toast.LENGTH_SHORT).show()
                    }
                }
                .show()        }
        findViewById<Button>(R.id.promoStopBtn).setOnClickListener {
            PromoTelegramService.stop(this)
            TokenStore.setBool("promoAuto", false)
            findViewById<TextView>(R.id.promoStatus).text = "Остановлено"
            ActivityStatusService.sync(this)
        }
    }


    // ---------------- Ферма ----------------
    private fun setupFarm() {
        val spinner = findViewById<Spinner>(R.id.farmEggSpinner)
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, FARM_EGGS.map { "${it.label} (tier ${it.tier})" })
        val savedTier = TokenStore.getInt("farmTier", DEFAULT_FARM_TIER)
        spinner.setSelection(FARM_EGGS.indexOfFirst { it.tier == savedTier }.coerceAtLeast(0))
        spinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) {
                TokenStore.setInt("farmTier", FARM_EGGS[pos].tier)
            }
            override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
        }

        val autoSwitch = findViewById<Switch>(R.id.farmAutoSwitch)
        autoSwitch.isChecked = TokenStore.getBool("farmAuto")
        autoSwitch.setOnCheckedChangeListener { _, on ->
            TokenStore.setBool("farmAuto", on)
            if (on) AlarmScheduler.scheduleFarm(this) else AlarmScheduler.cancelFarm(this)
            Logs.add(this, "farm", if (on) "Автозабор яйца включён (ежедневно, 03:00 МСК)" else "Автозабор яйца выключен", "")
        }

        val sellSwitch = findViewById<Switch>(R.id.farmSellSwitch)
        sellSwitch.isChecked = TokenStore.getBool("farmSellOpened")
        sellSwitch.setOnCheckedChangeListener { _, on -> TokenStore.setBool("farmSellOpened", on) }

        findViewById<Button>(R.id.farmClaimBtn).setOnClickListener {
            lifecycleScope.launch { Api.farmEggAttempt(this@MainActivity); refreshLogs() }
        }

        // Снимаем будильник кэшбека, оставшийся от предыдущих версий.
        AlarmScheduler.cancelCashback(this)
        TokenStore.setBool("cashbackAuto", false)
    }

    // ---------------- Розыгрыши ----------------
    private fun setupRaffles() {
        val list = findViewById<LinearLayout>(R.id.rafflesList)
        list.removeAllViews()
        val actionButtons = linkedMapOf<Int, Button>()
        raffleCountdownViews.clear()
        val imageTargets = mutableListOf<Pair<ImageView, Lottery>>()
        val groups = listOf(
            "hour" to ("Розыгрыши каждый час" to "Для тех, кто постоянно онлайн!"),
            "day" to ("Розыгрыши каждые 24 часа" to "Пополняешь баланс каждый день? Тогда эти розыгрыши для тебя!"),
            "week" to ("Розыгрыши каждую неделю" to "Несколько розыгрышей для активных игроков!"),
            "month" to ("Розыгрыши на целый месяц" to "Весь месяц был активным на сайте или сделал крупный депозит?"),
            "old" to ("Розыгрыши для олдов сайта" to "Давно на проекте и имеешь длинную историю депозитов?")
        )
        fun refreshButtons() {
            val global = TokenStore.getBool("rafflesAuto")
            for ((id, button) in actionButtons) {
                val individual = TokenStore.getBool("rafflesAuto_" + id)
                button.text = when {
                    global -> "В общем автоучастии ✓"
                    individual -> "Вы участвуете ✓"
                    else -> "Участвовать автоматически"
                }
            }
        }
        for ((period, header) in groups) {
            val items = LOTTERIES.filter { it.period == period }
            if (items.isEmpty()) continue
            val section = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(4), 0, dp(12)) }
            section.addView(TextView(this).apply {
                text = header.first; textSize = 17f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text))
            })
            section.addView(TextView(this).apply {
                text = header.second; textSize = 11.5f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.textDim))
                setPadding(0, dp(3), 0, dp(10))
            })
            for (item in items) {
                val shell = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    // Keep the content safely inside the animated outline so it cannot cover its corners.
                    setPadding(dp(4), dp(4), dp(4), dp(4))
                    background = NeonRaffleBorderDrawable(resources.displayMetrics.density)
                }
                val surface = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(9), dp(9), dp(9), dp(9))
                    background = android.graphics.drawable.GradientDrawable(
                        android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
                        intArrayOf(0x50171D38.toInt(), 0x60202449.toInt(), 0x50171D38.toInt())
                    ).apply { cornerRadius = dp(10).toFloat() }
                }
                val image = ImageView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(108), dp(108))
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    contentDescription = item.name + ", изображение Factory New"
                }
                surface.addView(image)
                val info = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                    setPadding(dp(9), 0, dp(2), 0)
                }
                val wear = when {
                    item.name.contains("Factory New", true) -> "FN"
                    item.name.contains("Minimal Wear", true) -> "MW"
                    item.name.contains("Field-Tested", true) -> "FT"
                    item.name.contains("Well-Worn", true) -> "WW"
                    item.name.contains("Battle-Scarred", true) -> "BS"
                    else -> "CS2"
                }
                info.addView(TextView(this).apply {
                    text = item.name.substringBefore(" (").replace(" | ", "  •  ")
                    textSize = 13f; setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text))
                })
                info.addView(TextView(this).apply {
                    text = wear + "  ·  " + item.price; textSize = 13f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(0xFFB6A6FF.toInt()); setPadding(0, dp(3), 0, dp(5))
                })
                info.addView(TextView(this).apply {
                    text = LOTTERY_DEPOSIT_CONDITIONS[item.id].orEmpty(); textSize = 11f
                    setTextColor(0xFFB7C3FF.toInt()); setPadding(0, 0, 0, dp(8))
                })
                val countdown = TextView(this).apply {
                    text = "СИНХРОНИЗАЦИЯ РАУНДА…"
                    textSize = 11.5f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(0xFFFFC58A.toInt())
                    setPadding(0, 0, 0, dp(8))
                }
                raffleCountdownViews[item.id] = countdown
                info.addView(countdown)
                val button = Button(this).apply {
                    textSize = 10.5f; isAllCaps = false
                    setTextColor(0xFF17182C.toInt())
                    background = android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = dp(9).toFloat(); setColor(0xFFFFD1C2.toInt())
                    }
                    setPadding(dp(8), dp(2), dp(8), dp(2)); minHeight = dp(38)
                    setOnClickListener {
                        if (TokenStore.getBool("rafflesAuto")) {
                            Toast.makeText(this@MainActivity, "Все розыгрыши уже включены общим автоучастием", Toast.LENGTH_SHORT).show()
                            return@setOnClickListener
                        }
                        val key = "rafflesAuto_" + item.id
                        val enable = !TokenStore.getBool(key)
                        TokenStore.setBool(key, enable)
                        if (enable) {
                            TokenStore.setString("raffle_${item.id}_enabledAt", System.currentTimeMillis().toString())
                            TokenStore.setString("raffle_${item.id}_terminalRound", "")
                            TokenStore.setString("raffle_${item.id}_pendingRound", "")
                            AlarmScheduler.scheduleLotteryAt(this@MainActivity, item.id, System.currentTimeMillis() + 1_000L)
                            Logs.add(this@MainActivity, "raffles", "Автоучастие включено: первый допуск по личному расписанию для " + item.name, "ok")
                        } else {
                            TokenStore.setString("raffle_${item.id}_pendingRound", "")
                            AlarmScheduler.scheduleLotteryAt(this@MainActivity, item.id, System.currentTimeMillis() + 1_000L)
                            Logs.add(this@MainActivity, "raffles", "Отключено автоучастие для: " + item.name, "")
                        }
                        refreshButtons(); refreshLogs()
                    }
                }
                info.addView(button); actionButtons[item.id] = button
                surface.addView(info)
                shell.addView(surface, LinearLayout.LayoutParams(-1, -2))
                section.addView(shell, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
                imageTargets.add(image to item)
            }
            list.addView(section, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }
        // Load item artwork sequentially off the UI thread instead of starting 25 jobs at once.
        lifecycleScope.launch {
            for ((target, lottery) in imageTargets) {
                val bitmap = withContext(Dispatchers.IO) {
                    RaffleSkinImages.loadFactoryNew(this@MainActivity, lottery)
                }
                if (bitmap != null && !isFinishing && !isDestroyed) target.setImageBitmap(bitmap)
            }
        }
        val autoSwitch = findViewById<Switch>(R.id.rafflesAutoSwitch)
        autoSwitch.setOnCheckedChangeListener(null)
        autoSwitch.isChecked = TokenStore.getBool("rafflesAuto")
        refreshButtons()
        autoSwitch.setOnCheckedChangeListener { _, on ->
            TokenStore.setBool("rafflesAuto", on)
            for (item in LOTTERIES) {
                TokenStore.setBool("rafflesAuto_" + item.id, false)
                if (on) {
                    TokenStore.setString("raffle_${item.id}_enabledAt", System.currentTimeMillis().toString())
                    TokenStore.setString("raffle_${item.id}_terminalRound", "")
                    TokenStore.setString("raffle_${item.id}_pendingRound", "")
                } else {
                    TokenStore.setString("raffle_${item.id}_pendingRound", "")
                }
                AlarmScheduler.scheduleLotteryAt(this, item.id, System.currentTimeMillis() + 1_000L)
            }
            Logs.add(this, "raffles", if (on) "Включено общее автоучастие во всех " + LOTTERIES.size + " розыгрышах" else "Общее автоучастие выключено", "")
            refreshButtons(); refreshLogs()
        }
        restoreRaffleAutomation()
    }

    // Таймеры раундов синхронизируются для всех карточек независимо от автоучастия.
    private fun restoreRaffleAutomation() {
        for (item in LOTTERIES) {
            AlarmScheduler.scheduleLotteryAt(this, item.id, System.currentTimeMillis() + 1_000L)
        }
        handler.removeCallbacks(raffleCountdownTick)
        handler.post(raffleCountdownTick)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    // ---------------- Спам ----------------
    private fun setupSpam() {
        val textEdit = findViewById<EditText>(R.id.spamText)
        textEdit.setText(TokenStore.getString("spamText"))
        textEdit.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) { TokenStore.setString("spamText", s?.toString().orEmpty()) }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })

        findViewById<Button>(R.id.spamStartBtn).setOnClickListener {
            if (TokenStore.getString("spamText").isBlank()) {
                Toast.makeText(this, "Введите сообщение", Toast.LENGTH_SHORT).show(); return@setOnClickListener
            }
            if (!TokenStore.isApiTokenValid()) {
                Toast.makeText(this, "Сначала войдите на cs2a.run", Toast.LENGTH_LONG).show(); return@setOnClickListener
            }
            val intent = Intent(this, SpamForegroundService::class.java).setAction(SpamForegroundService.ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
        }
        findViewById<Button>(R.id.spamStopBtn).setOnClickListener {
            val intent = Intent(this, SpamForegroundService::class.java).setAction(SpamForegroundService.ACTION_STOP)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
        }
        findViewById<TextView>(R.id.spamStatus).text = SpamState.status.value
    }

    // ---------------- Статус ----------------
    private fun setupStatus() {
        findViewById<Button>(R.id.loginBtn).setOnClickListener { startActivity(Intent(this, LoginActivity::class.java)) }
        refreshJwtPasteVisibility()
        val jwtInput = findViewById<EditText>(R.id.jwtPasteInput)
        jwtInput.setText("")
        findViewById<Button>(R.id.saveJwtBtn).setOnClickListener {
            val pasted = jwtInput.text.toString().trim()
            val payload = TokenStore.decodeJwtPayload(pasted)
            val exp = payload?.optDouble("exp", 0.0)?.let { (it * 1000.0).toLong() } ?: 0L
            if (pasted.split(".").size != 3 || payload == null || exp <= System.currentTimeMillis() + 60_000L) {
                jwtInput.error = "Вставьте действующий JWT-токен"
                Toast.makeText(this, "JWT некорректен или срок его действия истёк", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            TokenStore.saveJwt(pasted)
            if (TokenStore.visitorId().isNotBlank()) MedkitService.start(this)
            jwtInput.text?.clear()
            refreshStatus()
            lifecycleScope.launch {
                val linked = LicenseManager.linkCsgorunAccount(this@MainActivity)
                if (linked.valid) {
                    Toast.makeText(this@MainActivity, "JWT сохранён. Аккаунт синхронизирован ✅", Toast.LENGTH_LONG).show()
                } else {
                    val message = linked.message.ifBlank { "JWT сохранён на устройстве." }
                    Toast.makeText(this@MainActivity, "JWT сохранён. $message", Toast.LENGTH_LONG).show()
                }
            }
        }
        findViewById<Button>(R.id.logoutBtn).setOnClickListener {
            TokenStore.clearJwt()
            MedkitService.stop(this)
            refreshStatus()
            Toast.makeText(this, "Токен удалён", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.batteryBtn).setOnClickListener {
            try {
                val pm = getSystemService(POWER_SERVICE) as PowerManager
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !pm.isIgnoringBatteryOptimizations(packageName)) {
                    startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
                } else {
                    Toast.makeText(this, "Уже отключено", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
        findViewById<Button>(R.id.updateBtn).setOnClickListener { checkForUpdate(silent = false) }
        findViewById<Button>(R.id.exportLogsBtn).setOnClickListener { exportDiagnosticLogs() }
        findViewById<TextView>(R.id.appVersion).text = "Версия: ${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})"
        refreshStatus()
    }

    private fun refreshJwtPasteVisibility() {
        val durationDays = TokenStore.getInt("licenseDurationDays", Int.MIN_VALUE)
        val allowed = durationDays == -1 || durationDays >= 365
        val visibility = if (allowed) View.VISIBLE else View.GONE
        findViewById<View>(R.id.jwtPasteLabel).visibility = visibility
        findViewById<EditText>(R.id.jwtPasteInput).visibility = visibility
        findViewById<Button>(R.id.saveJwtBtn).visibility = visibility
    }

    private fun exportDiagnosticLogs() {
        Toast.makeText(this, "Готовлю архив логов…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val archive = Logs.exportArchive(this@MainActivity, "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                withContext(Dispatchers.Main) {
                    val uri = FileProvider.getUriForFile(
                        this@MainActivity,
                        "${BuildConfig.APPLICATION_ID}.fileprovider",
                        archive
                    )
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "application/zip"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        clipData = ClipData.newUri(contentResolver, "CS2A diagnostics", uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(send, "Сохранить или отправить диагностические логи"))
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Не удалось подготовить логи: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private val expFmt = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault())
    private fun refreshStatus() {
        val tv = findViewById<TextView>(R.id.tokenStatus)
        tv.text = if (TokenStore.isApiTokenValid()) {
            "Токен: получен ✅ (действует до ${expFmt.format(Date(TokenStore.jwtExp()))})"
        } else "Токен: не получен — войдите на cs2a.run"
    }

    private fun refreshLogs() {
        findViewById<TextView>(R.id.farmLog).text = Logs.render(this, "farm")
        findViewById<TextView>(R.id.rafflesLog).text = Logs.render(this, "raffles")
        findViewById<TextView>(R.id.spamLog).text = Logs.render(this, "spam")
    }

    private fun refreshPromoAuthUi(promoStatus: String? = null) {
        val status = promoStatus ?: TokenStore.getString("promoStatus", "")
        val stage = TokenStore.getString("promoAuthStage").ifBlank {
            when {
                status.contains("отправил код", ignoreCase = true) -> "code"
                status.contains("требуется пароль", ignoreCase = true) -> "password"
                else -> "none"
            }
        }
        val waitingCode = stage == "code"
        val waitingPassword = stage == "password"
        findViewById<View>(R.id.promoCodeLabel).visibility = if (waitingCode) View.VISIBLE else View.GONE
        findViewById<EditText>(R.id.promoLoginCode).visibility = if (waitingCode) View.VISIBLE else View.GONE
        findViewById<Button>(R.id.promoSubmitCodeBtn).visibility = if (waitingCode) View.VISIBLE else View.GONE
        findViewById<View>(R.id.promoPasswordLabel).visibility = if (waitingPassword) View.VISIBLE else View.GONE
        findViewById<EditText>(R.id.promoPassword).visibility = if (waitingPassword) View.VISIBLE else View.GONE
        findViewById<Button>(R.id.promoSubmitPasswordBtn).visibility = if (waitingPassword) View.VISIBLE else View.GONE
    }

    private fun refreshLoop() {
        if (!mainUiActive) return
        refreshStatus()
        val visiblePanel = panels.entries.firstOrNull { it.value.visibility == View.VISIBLE }?.key
        when (visiblePanel) {
            "farm" -> findViewById<TextView>(R.id.farmLog).text = Logs.render(this, "farm")
            "raffles" -> findViewById<TextView>(R.id.rafflesLog).text = Logs.render(this, "raffles")
            "spam" -> {
                findViewById<TextView>(R.id.spamStatus).text = SpamState.status.value
                findViewById<TextView>(R.id.spamLog).text = Logs.render(this, "spam")
            }
            "promo" -> {
                val promoStatus = TokenStore.getString("promoStatus", "Остановлено").ifBlank { "Остановлено" }
                findViewById<TextView>(R.id.promoStatus).text = promoStatus
                findViewById<TextView>(R.id.vipStatus).text = TokenStore.getString("vipStatus", "VIP · не подключён")
                findViewById<TextView>(R.id.vipScanStatus).text = TokenStore.getString("vipScanStatus", "VIP · проверка не запущена")
                refreshPromoAuthUi(promoStatus)
                findViewById<TextView>(R.id.promoLog).text = Logs.render(this, "promo")
                findViewById<TextView>(R.id.promoResultsList).text = PromoActivator.historyForCategory(selectedPromoResultsCategory)
            }
        }

        ActivityStatusService.sync(this)
        handler.postDelayed({ refreshLoop() }, 3000)
    }
}
