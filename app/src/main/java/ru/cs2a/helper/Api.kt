package ru.cs2a.helper

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

// Повторяет authedFetch() из background.js: те же запросы, что шлёт сам сайт,
// с заголовком Authorization: JWT <токен>. Если токен протух и обновить его негде,
// просим пользователя перезайти в приложении.
object Api {
    const val AUTH_MSG = "нет авторизации (токен устарел) — войдите заново в разделе «Статус»"
    private val JSON = "application/json".toMediaType()

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    data class ApiResult(val status: Int, val data: JSONObject?, val unauthorized: Boolean, val error: String? = null, val rawBody: String? = null)

    suspend fun call(path: String, method: String = "POST", json: JSONObject? = null): ApiResult = withContext(Dispatchers.IO) {
        val jwt = TokenStore.jwt()
        if (jwt.isNullOrBlank() || !TokenStore.isApiTokenValid()) {
            return@withContext ApiResult(0, null, true, AUTH_MSG)
        }
        try {
            val b = Request.Builder()
                .url(API + path)
                .header("Accept", "application/json, text/plain, */*")
                .header("Authorization", "JWT $jwt")
                .header("Origin", ORIGIN)
                .header("Referer", "$ORIGIN/")
            when (method) {
                "GET" -> b.get()
                else -> {
                    val body = (json ?: JSONObject()).toString().toRequestBody(JSON)
                    b.method(method, body)
                }
            }
            client.newCall(b.build()).execute().use { res ->
                val text = res.body?.string()
                val data = try { if (text.isNullOrBlank()) null else JSONObject(text) } catch (e: Exception) { null }
                val errMsg = data?.optString("error").orEmpty()
                val unauthorized = res.code == 401 || errMsg.contains("unauthorized", ignoreCase = true)
                ApiResult(res.code, data, unauthorized, rawBody = text)
            }
        } catch (e: Exception) {
            ApiResult(-1, null, false, e.message ?: "ошибка сети")
        }
    }

    /** Получает персональный Centrifuge-токен из штатного current-state сайта. */
    suspend fun fetchCentrifugeToken(): String? = withContext(Dispatchers.IO) {
        val visitorId = TokenStore.visitorId().takeIf { it.isNotBlank() } ?: return@withContext null
        val encoded = java.net.URLEncoder.encode(visitorId, Charsets.UTF_8.name())
        val response = call("/current-state?montaznayaPena=$encoded", "GET")
        if (response.unauthorized || response.status !in 200..299) return@withContext null
        val state = unwrap(response.data)
        val actualUserId = state.optJSONObject("auth")?.optJSONObject("user")
            ?.opt("id")?.takeUnless { it == JSONObject.NULL }?.toString()
        val expectedUserId = TokenStore.csgorunUserId()
        if (!actualUserId.isNullOrBlank() && !expectedUserId.isNullOrBlank() &&
            actualUserId != expectedUserId
        ) return@withContext null
        findString(state, "centrifugeToken")
    }

    /** Отправляет ровно один пустой POST на одно полученное событие аптечки. */
    suspend fun useMedkit(): ApiResult = withContext(Dispatchers.IO) {
        val jwt = TokenStore.jwt()
        if (jwt.isNullOrBlank() || !TokenStore.isApiTokenValid()) {
            return@withContext ApiResult(0, null, true, AUTH_MSG)
        }
        try {
            val request = Request.Builder()
                .url("https://onemails.net/use-medkit")
                .header("Accept", "application/json, text/plain, */*")
                .header("Authorization", "JWT $jwt")
                .header("Origin", ORIGIN)
                .header("Referer", "$ORIGIN/")
                .post(ByteArray(0).toRequestBody(null))
                .build()
            client.newCall(request).execute().use { response ->
                val body = response.body?.string()
                val data = try { if (body.isNullOrBlank()) null else JSONObject(body) } catch (_: Exception) { null }
                ApiResult(
                    status = response.code,
                    data = data,
                    unauthorized = response.code == 401,
                    rawBody = body
                )
            }
        } catch (e: Exception) {
            ApiResult(-1, null, false, e.message ?: "ошибка сети")
        }
    }

    fun unwrap(d: JSONObject?): JSONObject {
        if (d == null) return JSONObject()
        val inner = d.optJSONObject("data")
        return inner ?: d
    }

    private fun findString(obj: JSONObject?, key: String, depth: Int = 0): String? {
        if (obj == null || depth > 6) return null
        val direct = obj.opt(key)
        if (direct != null && direct != JSONObject.NULL) {
            val text = direct.toString().trim()
            if (text.isNotBlank() && text != "null") return text
        }
        val keys = obj.keys()
        while (keys.hasNext()) {
            val child = obj.optJSONObject(keys.next()) ?: continue
            findString(child, key, depth + 1)?.let { return it }
        }
        return null
    }

    private fun findNumber(obj: JSONObject?, key: String, depth: Int = 0): Double? {
        if (obj == null || depth > 6) return null
        val direct = obj.opt(key)
        if (direct != null && direct != JSONObject.NULL) {
            when (direct) {
                is Number -> return direct.toDouble()
                is String -> direct.replace(',', '.').toDoubleOrNull()?.let { return it }
            }
        }
        val keys = obj.keys()
        while (keys.hasNext()) {
            val child = obj.optJSONObject(keys.next()) ?: continue
            findNumber(child, key, depth + 1)?.let { return it }
        }
        return null
    }

    private fun apiError(r: ApiResult): String? {
        if (r.error != null) return r.error
        if (r.unauthorized) return AUTH_MSG
        if (r.status !in 200..299) return "HTTP ${r.status}"
        val root = r.data ?: return "пустой ответ сервера"
        if (root.optBoolean("success", true) == false) {
            return root.optString("error").ifBlank { "сервер отклонил запрос" }
        }
        val data = unwrap(root)
        if (data.has("error")) return data.optString("error").ifBlank { "ошибка сервера" }
        return null
    }

    data class WalletSnapshot(
        val id: Long,
        val currencyId: Int,
        val currency: String,
        val balance: Double?,
        val totalDeposits: Double?,
        val totalWithdraws: Double?,
        val totalDiscounts: Double?,
        val totalBonuses: Double?
    )

    data class AnalyticsSnapshot(
        val username: String,
        val registeredAt: String?,
        val balance: Double?,
        val currency: String?,
        val totalDeposits: Double?,
        val totalWithdraws: Double?,
        val deposits30Usd: Double?,
        val wallets: List<WalletSnapshot>,
        val siteStatistics: Map<String, Double>,
        val fetchedAt: Long
    )

    data class AnalyticsResult(val snapshot: AnalyticsSnapshot? = null, val error: String? = null)

    // Читает агрегированный ответ, который сайт использует при загрузке сессии.
    // montaznayaPena — visitorId из localStorage, а не секрет и не ID аккаунта.
    suspend fun getAnalytics(): AnalyticsResult {
        val visitorId = TokenStore.visitorId()
        if (visitorId.isBlank()) {
            return AnalyticsResult(error = "Не найден visitorId. Откройте «Войти на cs2a.run», дождитесь полной загрузки сайта и повторите.")
        }
        val encoded = java.net.URLEncoder.encode(visitorId, Charsets.UTF_8.name())
        val response = call("/current-state?montaznayaPena=$encoded", "GET")
        if (response.error != null) return AnalyticsResult(error = response.error)
        if (response.unauthorized) return AnalyticsResult(error = AUTH_MSG)
        if (response.status !in 200..299) return AnalyticsResult(error = "Не удалось получить данные: HTTP ${response.status}")

        val root = response.data ?: return AnalyticsResult(error = "Сервер вернул пустой ответ")
        val payload = root.optJSONObject("data") ?: root
        val auth = payload.optJSONObject("auth")
            ?: return AnalyticsResult(error = "В ответе нет данных авторизации аккаунта")
        val user = auth.optJSONObject("user")
            ?: return AnalyticsResult(error = "Аккаунт не найден в ответе. Проверьте вход на cs2a.run")

        val actualUserId = user.opt("id")?.takeUnless { it == JSONObject.NULL }?.toString()
        val expectedUserId = TokenStore.csgorunUserId()
        if (actualUserId.isNullOrBlank() || expectedUserId.isNullOrBlank() || actualUserId != expectedUserId) {
            return AnalyticsResult(error = "Защита профиля: ID аккаунта в ответе не совпал с ID авторизационного JWT. Личные финансы не показаны.")
        }

        fun number(obj: JSONObject?, key: String): Double? {
            val value = obj?.opt(key) ?: return null
            if (value == JSONObject.NULL) return null
            return when (value) {
                is Number -> value.toDouble()
                is String -> value.replace(',', '.').toDoubleOrNull()
                else -> null
            }
        }
        fun firstText(obj: JSONObject, keys: List<String>): String? {
            for (key in keys) {
                val value = obj.opt(key)
                if (value != null && value != JSONObject.NULL) {
                    val text = value.toString().trim()
                    if (text.isNotBlank() && text != "null") return text
                }
            }
            return null
        }

        val wallet = auth.optJSONObject("wallet")
        val currencyValue = wallet?.opt("currency")
        val currency = when (currencyValue) {
            is JSONObject -> firstText(currencyValue, listOf("symbol", "name", "code"))
            is String -> currencyValue.takeIf { it.isNotBlank() }
            else -> null
        }

        fun walletNumber(obj: JSONObject?, key: String): Double? = number(obj, key)
        fun walletLabel(obj: JSONObject): String {
            val nested = obj.optJSONObject("currency")
            return firstText(nested ?: JSONObject(), listOf("symbol", "name", "code"))
                ?: when (obj.optInt("currencyId", -1)) {
                    1 -> "RUB"
                    2 -> "USD"
                    else -> "Валюта ${obj.optInt("currencyId", -1)}"
                }
        }
        fun toWallet(obj: JSONObject): WalletSnapshot = WalletSnapshot(
            id = obj.optLong("id", -1L),
            currencyId = obj.optInt("currencyId", -1),
            currency = walletLabel(obj),
            balance = walletNumber(obj, "balance"),
            totalDeposits = walletNumber(obj, "totalDeposits"),
            totalWithdraws = walletNumber(obj, "totalWithdraws"),
            totalDiscounts = walletNumber(obj, "totalDiscounts"),
            totalBonuses = walletNumber(obj, "totalBonuses")
        )
        fun serverFailure(operation: String, result: ApiResult): String {
            val body = result.rawBody?.takeIf { it.isNotBlank() } ?: result.data?.toString() ?: "пустой ответ"
            return "$operation · HTTP ${result.status}:\n$body"
        }

        // /v1/user/wallets возвращает идентификаторы всех кошельков. Если в записи
        // нет финансовых итогов, читаем их через штатное переключение кошелька сайта.
        val walletsResponse = call("/v1/user/wallets", "GET")
        val walletsRoot = walletsResponse.data
        val walletArray = walletsRoot?.optJSONArray("data")
        if (walletsResponse.error != null || walletsResponse.unauthorized ||
            walletsResponse.status !in 200..299 || walletArray == null
        ) {
            val message = if (walletArray == null && walletsResponse.status in 200..299) {
                "Сервер не вернул список кошельков (data отсутствует или равен null).\n" +
                    (walletsResponse.rawBody ?: walletsRoot?.toString().orEmpty())
            } else serverFailure("Не удалось получить список кошельков", walletsResponse)
            return AnalyticsResult(error = message)
        }

        val walletObjects = mutableListOf<JSONObject>()
        for (i in 0 until walletArray.length()) {
            walletArray.optJSONObject(i)?.let { walletObjects.add(it) }
        }
        val originalWalletId = wallet?.optLong("id", -1L) ?: -1L
        if (originalWalletId <= 0L || walletObjects.none { it.optLong("id", -1L) == originalWalletId }) {
            return AnalyticsResult(error = "Не удалось определить исходный активный кошелёк. Переключение не выполнялось.")
        }

        var switchedAway = false
        var walletError: String? = null
        for (i in walletObjects.indices) {
            val record = walletObjects[i]
            val id = record.optLong("id", -1L)
            if (id <= 0L) {
                walletError = "Сервер вернул кошелёк без корректного ID: $record"
                break
            }
            val hasTotals = record.has("totalDeposits") && record.has("totalWithdraws") &&
                record.opt("totalDeposits") != JSONObject.NULL && record.opt("totalWithdraws") != JSONObject.NULL
            if (hasTotals) continue

            if (id == originalWalletId) {
                // Для исходного кошелька используем auth.wallet из current-state.
                wallet?.let { walletObjects[i] = it }
                continue
            }

            val change = call("/v1/user/change-wallet", "POST", JSONObject().put("walletId", id))
            val changeError = apiError(change)
            if (changeError != null) {
                walletError = serverFailure("Не удалось переключиться на кошелёк $id: $changeError", change)
                break
            }
            switchedAway = true

            val refreshed = call("/current-state?montaznayaPena=$encoded", "GET")
            val refreshedError = apiError(refreshed)
            if (refreshedError != null) {
                walletError = serverFailure("Не удалось прочитать данные кошелька $id: $refreshedError", refreshed)
                break
            }
            val refreshedPayload = refreshed.data?.optJSONObject("data") ?: refreshed.data
            val refreshedWallet = refreshedPayload?.optJSONObject("auth")?.optJSONObject("wallet")
            if (refreshedWallet == null || refreshedWallet.optLong("id", -1L) != id) {
                walletError = "После переключения сервер не подтвердил активный кошелёк $id.\nОтвет: ${refreshed.rawBody ?: refreshed.data}"
                break
            }
            walletObjects[i] = refreshedWallet
        }

        // Возвращаем именно тот кошелёк, который был активен до начала аналитики.
        if (switchedAway) {
            val restore = call("/v1/user/change-wallet", "POST", JSONObject().put("walletId", originalWalletId))
            val restoreError = apiError(restore)
            if (restoreError != null) {
                val restoreMessage = serverFailure("Не удалось автоматически вернуть исходный кошелёк $originalWalletId: $restoreError", restore)
                walletError = listOfNotNull(walletError, restoreMessage,
                    "Пожалуйста, вручную выберите исходную валюту на сайте CS2A.").joinToString("\n\n")
            }
        }
        if (walletError != null) return AnalyticsResult(error = walletError)

        val walletSnapshots = walletObjects.map { toWallet(it) }
        if (walletSnapshots.any { it.totalDeposits == null || it.totalWithdraws == null }) {
            return AnalyticsResult(error = "Сервер не вернул полные суммы депозитов и выводов для всех кошельков. Данные не были подменены нулями.")
        }

        val main = payload.optJSONObject("main")
        val siteKeys = listOf(
            "playersTotal", "upgradesTotal", "boxbattlesTotal",
            "boxOpeningsTotal", "terminalSessionsTotal", "winsTotal"
        )

        // На сайте глобальная статистика подгружается отдельным запросом
        // GET /v1/statistics/state. В current-state объект main.siteStatistics
        // может содержать только начальные нули, поэтому запрашиваем источник отдельно.
        fun findSiteStatistics(obj: JSONObject?, depth: Int = 0): JSONObject? {
            if (obj == null || depth > 5) return null
            obj.optJSONObject("siteStatistics")?.let { return it }
            if (siteKeys.any { obj.has(it) }) return obj
            val keys = obj.keys()
            while (keys.hasNext()) {
                val child = obj.optJSONObject(keys.next()) ?: continue
                findSiteStatistics(child, depth + 1)?.let { return it }
            }
            return null
        }

        val statisticsResponse = call("/v1/statistics/state", "GET")
        val statisticsRoot = if (
            statisticsResponse.error == null &&
            !statisticsResponse.unauthorized &&
            statisticsResponse.status in 200..299
        ) {
            unwrap(statisticsResponse.data)
        } else null
        val rawSiteStats = findSiteStatistics(statisticsRoot)
            ?: findSiteStatistics(main)
            ?: findSiteStatistics(payload)
        val siteStats = linkedMapOf<String, Double>()
        for (key in siteKeys) number(rawSiteStats, key)?.let { siteStats[key] = it }

        // The website exposes this personal metric in the VIP Club state, not
        // in current-state/wallet. Failure here must not hide the rest of analytics.
        val vipResponse = call("/v1/vip-club-v2/state", "GET")
        val deposits30Usd = if (vipResponse.status in 200..299 && !vipResponse.unauthorized) {
            findNumber(vipResponse.data, "deposits30Usd")
        } else null

        val username = firstText(user, listOf("username", "login", "nickname", "name"))
            ?: TokenStore.csgorunUsername().ifBlank { "Аккаунт #$actualUserId" }
        val registeredAt = firstText(user, listOf(
            "createdAt", "created_at", "registeredAt", "registered_at",
            "registrationDate", "registration_date", "registered"
        ))

        return AnalyticsResult(
            snapshot = AnalyticsSnapshot(
                username = username,
                registeredAt = registeredAt,
                balance = number(wallet, "balance"),
                currency = currency,
                totalDeposits = number(wallet, "totalDeposits"),
                totalWithdraws = number(wallet, "totalWithdraws"),
                deposits30Usd = deposits30Usd,
                wallets = walletSnapshots,
                siteStatistics = siteStats,
                fetchedAt = System.currentTimeMillis()
            )
        )
    }
    // ---------------- ферма ----------------
    // Защита от одновременного ручного нажатия и срабатывания будильника.
    private val farmEggMutex = Mutex()

    suspend fun farmEggAttempt(ctx: android.content.Context): Boolean = farmEggMutex.withLock {
        // Сначала читаем фактическое состояние аккаунта. Никакой выбранный вручную tier
        // или локальный каталог не должен определять, какое яйцо можно забрать.
        val stateResult = call("/v1/farm/state", "GET")
        val stateError = apiError(stateResult)
        if (stateError != null) {
            Logs.add(ctx, "farm", "Не удалось проверить ферму: $stateError", "bad")
            return@withLock false
        }

        val state = unwrap(stateResult.data)
        val dailyEgg = state.optJSONObject("dailyEgg")
        if (dailyEgg == null) {
            val firstPending = state.optBoolean("firstEggPending", false)
            val reason = if (firstPending) "ожидается первое яйцо аккаунта" else "сервер не вернул dailyEgg"
            Logs.add(ctx, "farm", "Яйцо не найдено: $reason", "")
            return@withLock false
        }

        val status = dailyEgg.optString("status", "unknown").lowercase()
        val tier = dailyEgg.optInt("tier", -1)
        val boxId = dailyEgg.optInt("boxId", 0)
        val slug = dailyEgg.optString("slug", "").trim()
        val nextEggAt = dailyEgg.optString("nextEggAt", "")

        if (status != "ready") {
            val message = when (status) {
                "opened" -> "Ежедневное яйцо уже открыто"
                "claimed" -> "Яйцо уже забрано; повторное получение пропущено"
                "expired" -> "Срок получения яйца истёк"
                else -> "Яйцо пока недоступно (status: $status)"
            }
            Logs.add(ctx, "farm", message + if (nextEggAt.isNotBlank()) "; следующее: $nextEggAt" else "", "")
            return@withLock false
        }

        if (tier < 0 || boxId <= 0 || slug.isBlank()) {
            Logs.add(ctx, "farm", "Сервер сообщил status=ready, но не вернул корректные tier/boxId/slug", "bad")
            return@withLock false
        }

        Logs.add(ctx, "farm", "Найдено доступное яйцо: $slug (tier $tier, boxId $boxId)", "ok")

        // Claim использует tier из dailyEgg текущего аккаунта, а не сохранённую настройку.
        val claim = call("/v1/farm/eggs/daily/claim", "POST", JSONObject().put("tier", tier))
        val claimError = apiError(claim)
        if (claimError != null) {
            Logs.add(ctx, "farm", "Не удалось забрать яйцо $slug: $claimError", "bad")
            return@withLock false
        }

        Logs.add(ctx, "farm", "Яйцо забрано: $slug (tier $tier) — открываю", "ok")
        val opened = openFarmBox(ctx, boxId, slug)
        if (opened == null) {
            Logs.add(ctx, "farm", "Яйцо забрано, но открыть кейс $slug не удалось", "bad")
            return@withLock false
        }

        Logs.add(ctx, "farm", "Кейс открыт ✅" + (opened.second?.let { " → $it" } ?: ""), "ok")
        if (TokenStore.getBool("farmSellOpened") && opened.first != 0) {
            val sold = sellFarmItem(opened.first)
            if (sold) Logs.add(ctx, "farm", "Предмет продан ✅", "ok")
            else Logs.add(ctx, "farm", "Продажа предмета: не удалось", "bad")
        }
        true
    }

    // Возвращает (userItemId, имя предмета) или null при ошибке.
    private suspend fun openFarmBox(ctx: android.content.Context, boxId: Int, slug: String): Pair<Int, String?>? {
        val show = call("/v1/box/$slug/show", "GET")
        val showError = apiError(show)
        if (showError != null) {
            Logs.add(ctx, "farm", "Не удалось получить параметры кейса: $showError", "bad")
            return null
        }
        val shown = unwrap(show.data)
        val boxAmount = when {
            shown.has("price") -> shown.optInt("price", 0)
            shown.has("amount") -> shown.optInt("amount", 0)
            else -> shown.optInt("boxAmount", 0)
        }

        val body = JSONObject()
            .put("boxId", boxId)
            .put("count", 1)
            .put("duration", 5000)
            .put("isFree", true)
            .put("boxAmount", boxAmount)
        val result = call("/v1/box/open", "POST", body)
        if (apiError(result) != null) return null

        val data = unwrap(result.data)
        val won = data.optJSONObject("item") ?: data.optJSONObject("skin")
            ?: data.optJSONArray("items")?.optJSONObject(0)
        val name = won?.optString("name")?.ifBlank { null }
            ?: won?.optString("marketHashName")?.ifBlank { null }
            ?: won?.optString("localizationKey")?.ifBlank { null }
        val userItemId = won?.optInt("userItemId", won.optInt("id", 0)) ?: 0
        return Pair(userItemId, name)
    }

    private suspend fun sellFarmItem(userItemId: Int): Boolean {
        val body = JSONObject()
            .put("userItemIds", org.json.JSONArray().put(userItemId))
            .put("wishItemIds", org.json.JSONArray())
        val result = call("/marketplace/exchange-items", "POST", body)
        return apiError(result) == null
    }

    data class LotteryRound(val id: String, val startAt: Long, val finishAt: Long)

    private data class CachedLotteryRound(
        val id: String,
        val startAt: String,
        val finishAt: String
    )

    // Все 25 розыгрышей используют один общий endpoint /lottery/state.
    // Сериализуем чтение и на короткое время кэшируем общий ответ, чтобы
    // одновременные WorkManager-задачи не открывали десятки HTTP/2 streams.
    private val lotteryStateMutex = Mutex()
    private var lotteryStateCacheAt = 0L
    private var lotteryStateCacheToken: String? = null
    private var lotteryStateCache: Map<Int, CachedLotteryRound?> = emptyMap()
    private var lotteryStateCacheError: String? = null
    private const val LOTTERY_STATE_CACHE_MS = 3_000L

    suspend fun getLotteryRound(ctx: android.content.Context, lotteryId: Int): LotteryRound? =
        lotteryStateMutex.withLock {
            val token = TokenStore.jwt().orEmpty()
            val now = System.currentTimeMillis()
            val cacheIsFresh = lotteryStateCacheToken == token &&
                now >= lotteryStateCacheAt &&
                now - lotteryStateCacheAt <= LOTTERY_STATE_CACHE_MS

            if (cacheIsFresh) {
                lotteryStateCacheError?.let { throw IllegalStateException(it) }
                return@withLock toLotteryRound(lotteryStateCache[lotteryId])
            }

            try {
                val response = call("/lottery/state?mode=1", "GET")
                if (response.error != null || response.unauthorized || response.status !in 200..299) {
                    throw IllegalStateException(
                        response.error ?: if (response.unauthorized) AUTH_MSG else "HTTP ${response.status}"
                    )
                }

                val root = response.data ?: throw IllegalStateException("пустой ответ состояния розыгрышей")
                val data = unwrap(root)
                val categories = data.optJSONArray("categories")
                    ?: root.optJSONObject("data")?.optJSONArray("categories")
                    ?: throw IllegalStateException("сервер не вернул категории розыгрышей")

                val rounds = HashMap<Int, CachedLotteryRound?>()
                for (i in 0 until categories.length()) {
                    val lotteries = categories.optJSONObject(i)?.optJSONArray("lotteries") ?: continue
                    for (j in 0 until lotteries.length()) {
                        val lottery = lotteries.optJSONObject(j) ?: continue
                        val id = lottery.optInt("id", -1)
                        if (id < 0) continue
                        val round = lottery.optJSONObject("round")
                        rounds[id] = if (round == null) {
                            null
                        } else {
                            CachedLotteryRound(
                                id = round.opt("id")?.toString()?.takeIf { it.isNotBlank() } ?: "",
                                startAt = round.optString("startAt"),
                                finishAt = round.optString("finishAt")
                            )
                        }
                    }
                }

                lotteryStateCache = rounds
                lotteryStateCacheToken = token
                lotteryStateCacheAt = System.currentTimeMillis()
                lotteryStateCacheError = null
                toLotteryRound(rounds[lotteryId])
            } catch (e: Exception) {
                // Не запускаем 25 одинаковых запросов подряд, если общий endpoint
                // временно недоступен. Все ожидающие workers получат ту же ошибку,
                // а их штатный retry повторит запрос после короткого cooldown.
                lotteryStateCache = emptyMap()
                lotteryStateCacheToken = token
                lotteryStateCacheAt = System.currentTimeMillis()
                lotteryStateCacheError = e.message ?: e.javaClass.simpleName
                throw e
            }
        }

    private fun toLotteryRound(round: CachedLotteryRound?): LotteryRound? {
        if (round == null) return null
        if (round.id.isBlank()) return null
        val start = parseApiDate(round.startAt)
        val finish = parseApiDate(round.finishAt)
        if (start <= 0L || finish <= 0L) {
            throw IllegalStateException("неверные даты раунда ${round.id}")
        }
        return LotteryRound(round.id, start, finish)
    }

    private fun parseApiDate(value: String): Long = try {
        java.time.Instant.parse(value).toEpochMilli()
    } catch (_: Exception) {
        0L
    }

    // ---------------- розыгрыши ----------------
    // Результат нужен планировщику: временные сетевые ошибки можно повторить,
    // а невыполненные условия и постоянные 4xx не должны запускать бесконечные повторы.
    enum class LotteryJoinOutcome {
        SUCCESS, CONDITIONS_NOT_MET, RETRYABLE_ERROR, PERMANENT_ERROR
    }

    // Единая очередь для ручного участия, массового автоучастия и фоновых задач.
    private val lotteryJoinMutex = Mutex()

    suspend fun joinLottery(ctx: android.content.Context, item: Lottery): Boolean =
        joinLotteryDetailed(ctx, item) == LotteryJoinOutcome.SUCCESS

    suspend fun joinLotteryDetailed(
        ctx: android.content.Context,
        item: Lottery
    ): LotteryJoinOutcome = lotteryJoinMutex.withLock {
        try {
            performLotteryJoin(ctx, item)
        } finally {
            // Отмечаем попытку даже при сетевой ошибке, чтобы запуск приложения
            // не дублировал один и тот же пропущенный цикл бесконечно.
            TokenStore.setString("rafflesLastAttempt_" + item.id, System.currentTimeMillis().toString())
            delay(100L)
        }
    }

    private suspend fun performLotteryJoin(
        ctx: android.content.Context,
        item: Lottery
    ): LotteryJoinOutcome {
        val r = call("/lottery/join", "POST", JSONObject().put("lotteryId", item.id))
        val root = r.data ?: JSONObject()
        val data = unwrap(root)
        val serverError = data.optString("error").ifBlank { root.optString("error") }

        val outcome: LotteryJoinOutcome
        val message: String
        when {
            r.unauthorized -> {
                outcome = LotteryJoinOutcome.PERMANENT_ERROR
                message = "ошибка: $AUTH_MSG"
            }
            serverError == "CONDITION_ERROR" -> {
                outcome = LotteryJoinOutcome.CONDITIONS_NOT_MET
                message = "условия розыгрыша ещё не выполнены ⚠️"
            }
            r.error != null || r.status == -1 -> {
                outcome = LotteryJoinOutcome.RETRYABLE_ERROR
                message = "временная сетевая ошибка: ${r.error ?: "HTTP ${r.status}"}"
            }
            r.status == 408 || r.status == 429 || r.status in 500..599 -> {
                outcome = LotteryJoinOutcome.RETRYABLE_ERROR
                message = "временная ошибка сервера: HTTP ${r.status}"
            }
            r.status == 403 -> {
                outcome = LotteryJoinOutcome.PERMANENT_ERROR
                message = "сервер отклонил участие (HTTP 403)"
            }
            r.status !in 200..299 -> {
                outcome = LotteryJoinOutcome.PERMANENT_ERROR
                message = "ошибка: HTTP ${r.status}" +
                    if (serverError.isNotBlank()) " — $serverError" else ""
            }
            data.optBoolean("success", root.optBoolean("success", true)) == false ||
                data.has("error") || root.has("error") -> {
                outcome = LotteryJoinOutcome.PERMANENT_ERROR
                message = "ошибка сервера: ${serverError.ifBlank { "запрос отклонён" }}"
            }
            else -> {
                outcome = LotteryJoinOutcome.SUCCESS
                message = "участвую ✅"
            }
        }

        Logs.add(
            ctx,
            "raffles",
            "${item.name}: $message",
            when (outcome) {
                LotteryJoinOutcome.SUCCESS -> "ok"
                LotteryJoinOutcome.CONDITIONS_NOT_MET -> ""
                else -> "bad"
            }
        )
        return outcome
    }
}
