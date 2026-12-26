package ru.cs2a.helper

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import java.io.File
import java.security.SecureRandom

class PromoTelegramService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var chatId = 0L
    private var vipChatId = 0L
    @Volatile private var vipJoinStarted = false
    @Volatile private var tdlibReady = false
    @Volatile private var vipHistoryScanStarted = false
    @Volatile private var vipHistoryScanCancelled = false
    @Volatile private var vipHistoryScanJob: Job? = null
    private val vipHistoryCandidates = LinkedHashSet<String>()
    private val processedVipLiveMessageCodes = LinkedHashSet<String>()
    @Volatile private var historyScanStarted = false
    @Volatile private var historyScanCancelled = false
    @Volatile private var historyScanJob: Job? = null
    private var channelSearchStarted = false
    private var historyPagesScanned = 0
    private val historyCandidates = LinkedHashSet<String>()
    // TDLib may emit both a new-message update and one or more edit updates for one post.
    // Remember message-id/code pairs to avoid submitting the same post repeatedly.
    private val processedLiveMessageCodes = LinkedHashSet<String>()

    @Synchronized
    private fun markLiveMessageCode(messageId: Long, code: String): Boolean {
        val key = "$messageId:$code"
        if (!processedLiveMessageCodes.add(key)) return false
        while (processedLiveMessageCodes.size > 5000) {
            val iterator = processedLiveMessageCodes.iterator()
            if (iterator.hasNext()) { iterator.next(); iterator.remove() } else break
        }
        return true
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        TokenStore.init(this)
        vipChatId = TokenStore.getString("vipChatId").toLongOrNull() ?: 0L
        createChannel()
        startForeground(NOTIFICATION_ID, notification("Подключение к Telegram…"))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null && (TokenStore.getBool("promoAuto") || TokenStore.getBool("vipAuto") || TokenStore.getBool("promoScanRequested") || TokenStore.getBool("vipScanRequested")) && client == null) startClient()
        when (intent?.action) {
            ACTION_VIP_START -> {
                TokenStore.setBool("vipAuto", true)
                if (client == null) startClient() else joinVipChannel()
            }
            ACTION_VIP_STOP -> {
                TokenStore.setBool("vipAuto", false)
                vipStatus("VIP · мониторинг остановлен")
            }
            ACTION_VIP_SCAN_HISTORY -> {
                if (TokenStore.getBool("licenseIsTrial")) {
                    TokenStore.setBool("vipScanRequested", false)
                    vipScanStatus("VIP · проверка истории недоступна в тестовом периоде")
                } else if (vipHistoryScanStarted || TokenStore.getBool("vipScanRequested")) {
                    vipScanStatus("VIP · проверка истории уже запущена")
                } else {
                    vipHistoryScanCancelled = false
                    TokenStore.setBool("vipScanRequested", true)
                    if (client == null) startClient() else joinVipChannel()
                }
            }
            ACTION_VIP_SCAN_STOP -> {
                vipHistoryScanCancelled = true
                TokenStore.setBool("vipScanRequested", false)
                vipHistoryScanJob?.cancel()
                vipHistoryScanJob = null
                vipHistoryScanStarted = false
                vipHistoryCandidates.clear()
                vipScanStatus("VIP · проверка остановлена пользователем")
            }
            ACTION_STOP -> {
                TokenStore.setBool("promoAuto", false)
                TokenStore.setBool("vipAuto", false)
                TokenStore.setBool("vipScanRequested", false)
                vipHistoryScanCancelled = true
                vipHistoryScanJob?.cancel()
                try { client?.send(TdApi.Close(), null) } catch (_: Exception) {}
                client = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_CODE -> {
                val code = TokenStore.getString("promoLoginCode")
                TokenStore.setString("promoLoginCode", "")
                if (code.isNotBlank()) {
                    val activeClient = client
                    if (activeClient == null) status("Сессия Telegram не активна. Нажмите «Подключить Telegram» и запросите новый код.")
                    else activeClient.send(TdApi.CheckAuthenticationCode(code), authResult("код отправлен"))
                }
                return START_STICKY
            }
            ACTION_PASSWORD -> {
                val password = TokenStore.getSecret("promo2fa")
                if (password.isNotBlank()) {
                    val activeClient = client
                    if (activeClient == null) status("Сессия Telegram не активна. Подключите Telegram заново.")
                    else activeClient.send(TdApi.CheckAuthenticationPassword(password), authResult("пароль отправлен"))
                }
                return START_STICKY
            }
            ACTION_START -> {
                TokenStore.setBool("promoAuto", false)
                startClient()
            }
            ACTION_SCAN_HISTORY -> {
                if (TokenStore.getBool("licenseIsTrial")) {
                    TokenStore.setBool("promoScanRequested", false)
                    status("Поиск по всей истории недоступен в тестовом периоде")
                } else if (historyScanStarted || TokenStore.getBool("promoScanRequested")) {
                    status("Проверка истории уже запущена")
                } else {
                    historyScanCancelled = false
                    TokenStore.setBool("promoScanRequested", true)
                    if (client == null) startClient() else if (chatId != 0L) scanHistory() else findChannel()
                }
            }
            ACTION_MONITOR_START -> {
                TokenStore.setBool("promoAuto", true)
                if (client == null) startClient() else if (chatId != 0L) status("Мониторинг канала активен") else findChannel()
            }
            ACTION_MONITOR_STOP -> {
                TokenStore.setBool("promoAuto", false)
                status(if (chatId != 0L) "Telegram подключён · мониторинг остановлен" else "Мониторинг остановлен")
            }
            ACTION_SCAN_STOP -> {
                historyScanCancelled = true
                TokenStore.setBool("promoScanRequested", false)
                historyScanJob?.cancel()
                historyScanJob = null
                historyScanStarted = false
                status("Проверка истории остановлена пользователем")
            }
        }
        return START_STICKY
    }

    private fun startClient() {
        if (client != null) return
        tdlibReady = false
        val apiId = TokenStore.getString("promoApiId").toIntOrNull()
        val apiHash = TokenStore.getSecret("promoApiHash")
        val phone = TokenStore.getSecret("promoPhone")
        TokenStore.setString("promoAuthStage", "none")
        if (apiId == null || apiId <= 0 || apiHash.isBlank() || phone.isBlank()) {
            status("Заполните API ID, API Hash и номер телефона")
            stopSelf()
            return
        }
        try {
            System.loadLibrary("tdjni")
            client = Client.create(Client.ResultHandler { update -> handleUpdate(update) }, null, null)
            status("Инициализация Telegram…")
        } catch (e: Exception) {
            status("Ошибка TDLib: ${e.message}")
            Logs.add(this, "promo", "Ошибка инициализации Telegram: " + (e.message ?: e.javaClass.simpleName), "bad")
            Log.e("CS2APromo", "TDLib init failed", e)
        }
    }

    private fun handleUpdate(obj: TdApi.Object) {
        when (obj) {
            is TdApi.UpdateAuthorizationState -> when (val state = obj.authorizationState) {
                is TdApi.AuthorizationStateWaitTdlibParameters -> {
                    val dir = File(filesDir, "telegram-session").apply { mkdirs() }
                    val p = TdApi.SetTdlibParameters().apply {
                        useTestDc = false
                        databaseDirectory = dir.absolutePath
                        filesDirectory = File(dir, "files").apply { mkdirs() }.absolutePath
                        var dbKey = TokenStore.getSecret("promoDbKey")
                        if (dbKey.isBlank()) {
                            val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
                            dbKey = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                            TokenStore.saveSecret("promoDbKey", dbKey)
                        }
                        databaseEncryptionKey = android.util.Base64.decode(dbKey, android.util.Base64.NO_WRAP)
                        useFileDatabase = true
                        useChatInfoDatabase = true
                        useMessageDatabase = true
                        useSecretChats = false
                        apiId = TokenStore.getString("promoApiId").toInt()
                        apiHash = TokenStore.getSecret("promoApiHash")
                        systemLanguageCode = "ru"
                        deviceModel = Build.MODEL ?: "Android"
                        systemVersion = Build.VERSION.RELEASE ?: "Android"
                        applicationVersion = BuildConfig.VERSION_NAME
                    }
                    client?.send(p, authResult("параметры Telegram заданы"))
                }
                is TdApi.AuthorizationStateWaitPhoneNumber -> {
                    val phone = TokenStore.getSecret("promoPhone")
                    if (phone.isNotBlank()) client?.send(TdApi.SetAuthenticationPhoneNumber(phone, null), authResult("номер отправлен"))
                    else status("Введите номер телефона")
                }
                is TdApi.AuthorizationStateWaitCode -> {
                    TokenStore.setString("promoAuthStage", "code")
                    status("Telegram отправил код. Введите его в приложении")
                }
                is TdApi.AuthorizationStateWaitPassword -> {
                    TokenStore.setString("promoAuthStage", "password")
                    status("Требуется пароль двухэтапной аутентификации")
                }
                is TdApi.AuthorizationStateReady -> {
                    tdlibReady = true
                    TokenStore.setString("promoAuthStage", "none")
                    TokenStore.saveSecret("promo2fa", "")
                    TokenStore.setString("promoLoginCode", "")
                    status("Telegram подключён · поиск канала")
                    findChannel()
                    if (TokenStore.getBool("vipAuto") || TokenStore.getBool("vipScanRequested")) joinVipChannel()
                }
                is TdApi.AuthorizationStateClosed -> {
                    tdlibReady = false
                    client = null
                    if (TokenStore.getBool("promoAuto")) status("Сессия Telegram закрыта")
                }
                else -> status("Состояние Telegram: ${state.javaClass.simpleName}")
            }
            is TdApi.UpdateNewMessage -> {
                when {
                    TokenStore.getBool("promoAuto") && obj.message.chatId == chatId ->
                        scope.launch { processMessage(obj.message, false) }
                    TokenStore.getBool("vipAuto") && vipChatId != 0L && obj.message.chatId == vipChatId ->
                        scope.launch { processVipMessage(obj.message) }
                }
            }
            is TdApi.UpdateMessageEdited -> {
                when {
                    TokenStore.getBool("promoAuto") && obj.chatId == chatId -> {
                        // Existing @promo_runs edit handling is intentionally unchanged.
                        client?.send(TdApi.GetMessage(obj.chatId, obj.messageId)) { result ->
                            if (result is TdApi.Message && TokenStore.getBool("promoAuto")) {
                                scope.launch { processMessage(result, false) }
                            }
                        }
                    }
                    TokenStore.getBool("vipAuto") && vipChatId != 0L && obj.chatId == vipChatId -> {
                        client?.send(TdApi.GetMessage(obj.chatId, obj.messageId)) { result ->
                            if (result is TdApi.Message && TokenStore.getBool("vipAuto")) {
                                scope.launch { processVipMessage(result) }
                            }
                        }
                    }
                }
            }
            is TdApi.UpdateConnectionState -> status("Telegram: ${obj.state.javaClass.simpleName}")
        }
    }

    private fun authResult(label: String) = Client.ResultHandler { result ->
        if (result is TdApi.Error) status("Telegram: ${result.message}")
        else status(label)
    }

    private fun findChannel() {
        if (!tdlibReady) return
        if (channelSearchStarted) return
        channelSearchStarted = true
        client?.send(TdApi.SearchPublicChat("@promo_runs")) { result ->
            if (result is TdApi.Chat) {
                chatId = result.id
                client?.send(TdApi.OpenChat(chatId), authResult("Канал подключён"))
                when {
                    TokenStore.getBool("promoScanRequested") -> scanHistory()
                    TokenStore.getBool("promoAuto") -> status("Мониторинг канала активен")
                    else -> status("Telegram подключён · канал готов")
                }
            } else if (result is TdApi.Error) {
                channelSearchStarted = false
                status("Не удалось подключиться к каналу: ${result.message}")
            }
        }
    }

    /**
     * VIP uses its own private invite-link join and parser. The public @promo_runs
     * lookup and its history/activation pipeline above remain independent.
     */
    private fun joinVipChannel() {
        if ((!TokenStore.getBool("vipAuto") && !TokenStore.getBool("vipScanRequested")) || vipJoinStarted) return
        if (!tdlibReady) {
            vipStatus("VIP · ожидаю завершения авторизации Telegram…")
            return
        }
        if (vipChatId != 0L) {
            // The saved chat ID can be stale if the user left the channel or changed accounts.
            // Check the invite first: chatId is non-zero only while this account is a member.
            vipJoinStarted = true
            client?.send(TdApi.CheckChatInviteLink(VIP_INVITE_LINK)) { inviteResult ->
                vipJoinStarted = false
                if (inviteResult is TdApi.ChatInviteLinkInfo && inviteResult.chatId != 0L) {
                    handleVipChatReady(inviteResult.chatId)
                } else {
                    vipChatId = 0L
                    TokenStore.setString("vipChatId", "")
                    requestVipInviteJoin()
                }
            }
            return
        }
        requestVipInviteJoin()
    }

    private fun requestVipInviteJoin() {
        if ((!TokenStore.getBool("vipAuto") && !TokenStore.getBool("vipScanRequested")) || vipJoinStarted) return
        vipJoinStarted = true
        vipStatus("VIP · проверяю приглашение и доступ аккаунта…")
        client?.send(TdApi.JoinChatByInviteLink(VIP_INVITE_LINK)) { result ->
            vipJoinStarted = false
            when (result) {
                is TdApi.Chat -> handleVipChatReady(result.id)
                is TdApi.Error -> {
                    if (result.message.contains("USER_ALREADY_PARTICIPANT", ignoreCase = true)) {
                        vipStatus("VIP · аккаунт уже состоит в канале, восстанавливаю подключение…")
                        client?.send(TdApi.CheckChatInviteLink(VIP_INVITE_LINK)) { inviteResult ->
                            if (inviteResult is TdApi.ChatInviteLinkInfo && inviteResult.chatId != 0L) {
                                handleVipChatReady(inviteResult.chatId)
                            } else {
                                val detail = if (inviteResult is TdApi.Error) inviteResult.message else inviteResult.javaClass.simpleName
                                vipStatus("VIP · аккаунт уже участник, но Telegram не вернул ID канала: $detail")
                            }
                        }
                    } else {
                        vipStatus("VIP · не удалось вступить: ${result.message}. Проверьте ссылку и доступ аккаунта.")
                    }
                }
                else -> vipStatus("VIP · неожиданный тип ответа Telegram: ${result.javaClass.simpleName}")
            }
        }
    }

    private fun handleVipChatReady(id: Long) {
        if (id == 0L) {
            vipStatus("VIP · Telegram вернул пустой ID канала")
            return
        }
        vipChatId = id
        TokenStore.setString("vipChatId", id.toString())
        client?.send(TdApi.OpenChat(id)) { openResult ->
            if (openResult is TdApi.Error) {
                vipStatus("VIP · ID канала сохранён, но открыть его не удалось: ${openResult.message}")
            } else {
                onVipChannelReady()
            }
        }
    }

    private fun onVipChannelReady() {
        when {
            TokenStore.getBool("vipScanRequested") -> startVipHistoryScan()
            TokenStore.getBool("vipAuto") -> vipStatus("VIP · канал подключён, мониторинг активен")
            else -> vipStatus("VIP · канал подключён и готов")
        }
    }

    private fun extractVipCodes(message: TdApi.Message): List<String> {
        val formatted = when (val content = message.content) {
            is TdApi.MessageText -> content.text
            is TdApi.MessagePhoto -> content.caption
            is TdApi.MessageVideo -> content.caption
            is TdApi.MessageAnimation -> content.caption
            is TdApi.MessageDocument -> content.caption
            is TdApi.MessageAudio -> content.caption
            else -> return emptyList()
        }
        val body = formatted.text ?: return emptyList()
        val entities = formatted.entities.mapNotNull { entity ->
            if (entity.type.javaClass.simpleName !in setOf("TextEntityTypeCode", "TextEntityTypePre", "TextEntityTypePreCode")) return@mapNotNull null
            val start = entity.offset.coerceAtLeast(0)
            val end = (start + entity.length).coerceAtMost(body.length)
            if (start >= end) null else body.substring(start, end)
        }
        return VipPromoParser.extract(body, entities)
    }

    private suspend fun processVipMessage(message: TdApi.Message) {
        processVipCodes(extractVipCodes(message), fromHistory = false, chatId = message.chatId, messageId = message.id)
    }

    private suspend fun processVipCodes(codes: List<String>, fromHistory: Boolean, chatId: Long? = null, messageId: Long? = null) {
        // Keep post discovery and extraction unchanged; only process codes in reverse post order.
        for (code in codes.asReversed()) {
            if (fromHistory && vipHistoryScanCancelled) return
            if (fromHistory && PromoActivator.historyAttempted(code)) continue
            if (!fromHistory && chatId != null && messageId != null) {
                val key = "$chatId:$messageId:$code"
                val isNew = synchronized(processedVipLiveMessageCodes) {
                    val added = processedVipLiveMessageCodes.add(key)
                    while (processedVipLiveMessageCodes.size > 5000) {
                        val iterator = processedVipLiveMessageCodes.iterator()
                        if (iterator.hasNext()) { iterator.next(); iterator.remove() } else break
                    }
                    added
                }
                if (!isNew) continue
            }
            if (PromoActivator.alreadyProcessed(code)) continue
            Logs.add(this@PromoTelegramService, "promo", "VIP · найден код: $code" + if (fromHistory) " · история" else " · новый пост", "ok")
            val result = PromoActivator.enqueue(code, TokenStore.getString("promoMirror", "cs2a.run")) { response ->
                Logs.add(this@PromoTelegramService, "promo", "VIP · ${response.code}: ${response.message}" + if (response.status > 0) " (HTTP ${response.status})" else "", if (response.activated) "ok" else "bad")
            }
            if (result.message != "запрос отправлен; ожидание ответа не блокирует очередь") {
                Logs.add(this@PromoTelegramService, "promo", "VIP · ${result.code}: ${result.message}", "bad")
            }
        }
    }

    private fun startVipHistoryScan() {
        if (TokenStore.getBool("licenseIsTrial")) {
            TokenStore.setBool("vipScanRequested", false)
            vipScanStatus("VIP · проверка истории недоступна в тестовом периоде")
            return
        }
        if (vipHistoryScanStarted || vipChatId == 0L) return
        vipHistoryScanStarted = true
        vipHistoryScanCancelled = false
        vipHistoryCandidates.clear()
        vipHistoryScanJob = null
        TokenStore.setBool("vipScanRequested", false)
        val cutoff = 1_772_064_000L
        vipScanStatus("VIP · проверяю историю канала с 26.02.2026")
        scanVipHistoryPage(0L, cutoff, 0)
    }

    private fun scanVipHistoryPage(fromMessageId: Long, cutoff: Long, scanned: Int) {
        if (vipHistoryScanCancelled) return
        val activeClient = client
        if (activeClient == null) {
            vipHistoryScanStarted = false
            vipScanStatus("VIP · проверка остановлена: соединение Telegram потеряно")
            return
        }
        activeClient.send(TdApi.GetChatHistory(vipChatId, fromMessageId, 0, 100, false)) { result ->
            if (vipHistoryScanCancelled) return@send
            if (result is TdApi.Messages) {
                val page = result.messages
                val pageJob = scope.launch(start = CoroutineStart.LAZY) {
                    for (msg in page) {
                        if (vipHistoryScanCancelled) return@launch
                        if (msg.date.toLong() >= cutoff) {
                            for (code in extractVipCodes(msg)) {
                                val added = synchronized(vipHistoryCandidates) { vipHistoryCandidates.add(code) }
                                if (added) Logs.add(this@PromoTelegramService, "promo", "VIP · найден код: $code · история", "ok")
                            }
                        }
                    }
                    if (vipHistoryScanCancelled) return@launch
                    val oldest = page.minByOrNull { it.id }
                    val total = scanned + page.size
                    val hasOlderPage = oldest != null &&
                        oldest.date.toLong() >= cutoff &&
                        (fromMessageId == 0L || oldest.id < fromMessageId)
                    if (hasOlderPage) {
                        scanVipHistoryPage(oldest!!.id, cutoff, total)
                    } else {
                        val candidates = synchronized(vipHistoryCandidates) { vipHistoryCandidates.toList() }
                        vipHistoryScanJob = scope.launch {
                            for (code in candidates) {
                                if (vipHistoryScanCancelled) break
                                processVipCodes(listOf(code), fromHistory = true)
                            }
                            vipHistoryScanStarted = false
                            vipHistoryScanJob = null
                            synchronized(vipHistoryCandidates) { vipHistoryCandidates.clear() }
                            if (!vipHistoryScanCancelled) vipScanStatus("VIP · проверка завершена · просмотрено сообщений: $total")
                        }
                    }
                }
                vipHistoryScanJob = pageJob
                pageJob.start()
            } else if (result is TdApi.Error) {
                vipHistoryScanStarted = false
                vipHistoryScanJob = null
                vipScanStatus("VIP · ошибка чтения истории: ${result.message}")
            }
        }
    }

    private fun vipStatus(text: String) {
        TokenStore.setString("vipStatus", text)
        Logs.add(this, "promo", text)
    }

    private fun vipScanStatus(text: String) {
        TokenStore.setString("vipScanStatus", text)
        Logs.add(this, "promo", text)
    }
    private fun scanHistory() {
        if (TokenStore.getBool("licenseIsTrial")) {
            TokenStore.setBool("promoScanRequested", false)
            historyScanStarted = false
            status("Поиск по всей истории недоступен в тестовом периоде")
            return
        }
        if (historyScanStarted || chatId == 0L) return
        historyScanStarted = true
        historyScanCancelled = false
        historyPagesScanned = 0
        historyCandidates.clear()
        historyScanJob = null
        TokenStore.setBool("promoScanRequested", false)
        // Fixed start of promo history: 26 February 2026, 00:00 UTC.
        val cutoff = 1_772_064_000L
        status("Проверяю историю канала с 26.02.2026")
        scanHistoryPage(0L, cutoff, 0)
    }

    private fun scanHistoryPage(fromMessageId: Long, cutoff: Long, scanned: Int) {
        if (historyScanCancelled) return
        val activeClient = client
        if (activeClient == null) {
            historyScanStarted = false
            status("Проверка остановлена: соединение Telegram потеряно")
            return
        }
        activeClient.send(TdApi.GetChatHistory(chatId, fromMessageId, 0, 100, false)) { result ->
            if (historyScanCancelled) return@send
            if (result is TdApi.Messages) {
                val page = result.messages
                historyPagesScanned++
                val pageJob = scope.launch(start = CoroutineStart.LAZY) {
                    for (msg in page) {
                        if (historyScanCancelled) return@launch
                        if (msg.date.toLong() >= cutoff) {
                            for (code in extractCodes(msg)) {
                                if (historyCandidates.add(code)) {
                                    Logs.add(this@PromoTelegramService, "promo", "Найден код: $code · история", "ok")
                                }
                            }
                        }
                    }
                    if (historyScanCancelled) return@launch
                    val oldest = page.minByOrNull { it.id }
                    val total = scanned + page.size
                    // TDLib may return a partial page even when older messages remain.
                    // Page length is NOT a reliable end-of-history signal; continue until
                    // the page is empty, reaches the cutoff, or makes no ID progress.
                    val hasOlderPage = oldest != null &&
                        oldest.date.toLong() >= cutoff &&
                        (fromMessageId == 0L || oldest.id < fromMessageId)
                    if (hasOlderPage) {
                        scanHistoryPage(oldest!!.id, cutoff, total)
                    } else {
                        val candidates = historyCandidates.toList()
                        historyScanJob = scope.launch {
                            for (code in candidates) {
                                if (historyScanCancelled) break
                                processCodes(listOf(code), true)
                            }
                            historyScanStarted = false
                            historyScanJob = null
                            historyCandidates.clear()
                            if (!historyScanCancelled) {
                                status("Проверка истории завершена · просмотрено сообщений: " + total)
                            }
                        }
                    }
                }
                historyScanJob = pageJob
                pageJob.start()
            } else if (result is TdApi.Error) {
                historyScanStarted = false
                historyScanJob = null
                status("Ошибка чтения истории: " + result.message)
            }
        }
    }

    private fun extractCodes(message: TdApi.Message): List<String> {
        val formatted = when (val content = message.content) {
            is TdApi.MessageText -> content.text
            is TdApi.MessagePhoto -> content.caption
            is TdApi.MessageVideo -> content.caption
            is TdApi.MessageAnimation -> content.caption
            is TdApi.MessageDocument -> content.caption
            is TdApi.MessageAudio -> content.caption
            else -> return emptyList()
        }
        val body = formatted.text ?: return emptyList()
        val segments = formatted.entities.mapNotNull { entity ->
            val typeName = entity.type.javaClass.simpleName
            if (typeName !in setOf("TextEntityTypeCode", "TextEntityTypePre", "TextEntityTypePreCode")) {
                return@mapNotNull null
            }
            val start = entity.offset.coerceAtLeast(0)
            val end = (start + entity.length).coerceAtMost(body.length)
            if (start >= end) null else body.substring(start, end)
        }
        return PromoCodeParser.extract(body, segments)
    }

    private suspend fun processMessage(message: TdApi.Message, fromHistory: Boolean) {
        processCodes(extractCodes(message), fromHistory, if (fromHistory) null else message.id)
    }

    private suspend fun processCodes(codes: List<String>, fromHistory: Boolean, messageId: Long? = null) {
        // Keep post discovery and extraction unchanged; only process codes in reverse post order.
        for (code in codes.asReversed()) {
            if (fromHistory && historyScanCancelled) return
            if (fromHistory && PromoActivator.historyAttempted(code)) continue
            if (!fromHistory && messageId != null && !markLiveMessageCode(messageId, code)) continue
            if (PromoActivator.alreadyProcessed(code)) continue
            if (!fromHistory) {
                Logs.add(this@PromoTelegramService, "promo", "Найден код: $code · новый пост", "ok")
            }
            val mirror = TokenStore.getString("promoMirror", "cs2a.run")
            val result = PromoActivator.enqueue(code, mirror) { response ->
                Logs.add(
                    this@PromoTelegramService,
                    "promo",
                    "${response.code}: ${response.message}" + if (response.status > 0) " (HTTP ${response.status})" else "",
                    if (response.activated) "ok" else "bad"
                )
            }
            if (result.message != "запрос отправлен; ожидание ответа не блокирует очередь") {
                Logs.add(this@PromoTelegramService, "promo", "${result.code}: ${result.message}", "bad")
            }
        }
    }

    private fun status(text: String) {
        TokenStore.setString("promoStatus", text)
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, notification(text))
        Logs.add(this, "promo", text)
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 911, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, App.CHANNEL_PROMO)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("CS2A · мониторинг промокодов")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(App.CHANNEL_PROMO, "Мониторинг промокодов Telegram", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    override fun onDestroy() {
        historyScanCancelled = true
        historyScanJob?.cancel()
        vipHistoryScanCancelled = true
        vipHistoryScanJob?.cancel()
        scope.cancel()
        if (!TokenStore.getBool("promoAuto") && !TokenStore.getBool("vipAuto")) client = null
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "ru.cs2a.helper.PROMO_START"
        const val ACTION_VIP_START = "ru.cs2a.helper.PROMO_VIP_START"
        const val ACTION_VIP_STOP = "ru.cs2a.helper.PROMO_VIP_STOP"
        const val ACTION_VIP_SCAN_HISTORY = "ru.cs2a.helper.PROMO_VIP_SCAN_HISTORY"
        const val ACTION_VIP_SCAN_STOP = "ru.cs2a.helper.PROMO_VIP_SCAN_STOP"
        const val ACTION_STOP = "ru.cs2a.helper.PROMO_STOP"
        private const val VIP_INVITE_LINK = "https://t.me/+28-KKLs6y8Y4ZGE0"
        const val ACTION_SCAN_HISTORY = "ru.cs2a.helper.PROMO_SCAN_HISTORY"
        const val ACTION_MONITOR_START = "ru.cs2a.helper.PROMO_MONITOR_START"
        const val ACTION_MONITOR_STOP = "ru.cs2a.helper.PROMO_MONITOR_STOP"
        const val ACTION_SCAN_STOP = "ru.cs2a.helper.PROMO_SCAN_STOP"
        const val ACTION_CODE = "ru.cs2a.helper.PROMO_CODE"
        const val ACTION_PASSWORD = "ru.cs2a.helper.PROMO_PASSWORD"
        private const val NOTIFICATION_ID = 52
        @Volatile private var client: Client? = null

        fun start(context: Context) {
            val intent = Intent(context, PromoTelegramService::class.java).setAction(ACTION_START)
            androidx.core.content.ContextCompat.startForegroundService(context, intent)
        }
        fun stop(context: Context) {
            context.startService(Intent(context, PromoTelegramService::class.java).setAction(ACTION_MONITOR_STOP))
        }
        fun startVipMonitoring(context: Context) {
            androidx.core.content.ContextCompat.startForegroundService(
                context, Intent(context, PromoTelegramService::class.java).setAction(ACTION_VIP_START)
            )
        }
        fun stopVipMonitoring(context: Context) {
            context.startService(Intent(context, PromoTelegramService::class.java).setAction(ACTION_VIP_STOP))
        }
        fun scanVipHistory(context: Context) {
            androidx.core.content.ContextCompat.startForegroundService(
                context, Intent(context, PromoTelegramService::class.java).setAction(ACTION_VIP_SCAN_HISTORY)
            )
        }
        fun stopVipHistoryScan(context: Context) {
            context.startService(Intent(context, PromoTelegramService::class.java).setAction(ACTION_VIP_SCAN_STOP))
        }
        fun scanHistory(context: Context) {
            if (TokenStore.getBool("licenseIsTrial")) return
            context.startService(Intent(context, PromoTelegramService::class.java).setAction(ACTION_SCAN_HISTORY))
        }
        fun startMonitoring(context: Context) {
            androidx.core.content.ContextCompat.startForegroundService(
                context, Intent(context, PromoTelegramService::class.java).setAction(ACTION_MONITOR_START)
            )
        }
        fun stopHistoryScan(context: Context) {
            context.startService(Intent(context, PromoTelegramService::class.java).setAction(ACTION_SCAN_STOP))
        }
        fun submitCode(context: Context, code: String) {
            TokenStore.setString("promoLoginCode", code)
            context.startService(Intent(context, PromoTelegramService::class.java).setAction(ACTION_CODE))
        }
        fun submitPassword(context: Context, password: String) {
            TokenStore.saveSecret("promo2fa", password)
            context.startService(Intent(context, PromoTelegramService::class.java).setAction(ACTION_PASSWORD))
        }
    }
}
