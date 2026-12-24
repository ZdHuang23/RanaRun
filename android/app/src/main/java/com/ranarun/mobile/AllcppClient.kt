package com.ranarun.mobile

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.brotli.BrotliInterceptor
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.spec.X509EncodedKeySpec
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

data class EventItem(
    val id: String,
    val name: String,
    val address: String,
    val eventTime: String
)

data class TicketTypeItem(
    val id: String,
    val name: String,
    val square: String,
    val priceFen: Int,
    val remainder: Int,
    val purchaseLimit: Int,
    val isRealName: Boolean,
    val sellStartTimeMs: Long
) {
    val priceText: String
        get() = String.format(Locale.US, "%.2f", priceFen / 100.0)
}

data class PurchaserItem(
    val id: String,
    val realname: String,
    val idcard: String,
    val mobile: String
) {
    val hasRealName: Boolean
        get() = idcard.isNotBlank()

    val maskedIdCard: String
        get() = if (idcard.length >= 8) {
            "${idcard.take(4)}****${idcard.takeLast(4)}"
        } else if (idcard.isNotBlank()) {
            idcard
        } else {
            "未填身份证"
        }
}

data class OrderAttemptResult(
    val success: Boolean,
    val retry: Boolean,
    val shouldStop: Boolean,
    val wafBlocked: Boolean,
    val rateLimited: Boolean,
    val outOfStock: Boolean,
    val notStartedYet: Boolean,
    val message: String,
    val orderInfo: String? = null,
    val payUrl: String? = null
)

object AllcppSigner {
    private const val NONCE_CHARSET = "ABCDEFGHJKMNPQRSTWXYZ"

    fun generateSignatureParams(ticketTypeId: String, clockOffsetMs: Double = 0.0): Triple<String, String, String> {
        val sb = StringBuilder(5)
        repeat(5) {
            sb.append(NONCE_CHARSET[Random.nextInt(NONCE_CHARSET.length)])
        }
        val nonce = sb.toString()
        val calibratedTs = System.currentTimeMillis() + clockOffsetMs.toLong()
        val tsStr = calibratedTs.toString()
        val raw = "cpp2C0T2y5u0m7a2d9l$tsStr$nonce${ticketTypeId}mKSEDLushKSIJSISHMNFEDNSUYQEAVJSfwp"
        val reversedUpper = raw.reversed().uppercase(Locale.ROOT)
        val md5Bytes = MessageDigest.getInstance("MD5").digest(reversedUpper.toByteArray(Charsets.UTF_8))
        val sign = md5Bytes.joinToString("") { "%02x".format(it) }
        return Triple(tsStr, nonce, sign)
    }
}

object AlipayConverter {
    private const val PUBLIC_KEY_B64 =
        "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDENksAVqDoz5SMCZq0bsZwE+I3NjrANyTTwUVSf1+ec1PfPB4tiocEpYJFCYju9MIbawR8ivECbUWjpffZq5QllJg+19CB7V5rYGcEnb/M7CS3lFF2sNcRFJUtXUUAqyR3/l7PmpxTwObZ4DLG258dhE2vFlVGXjnuLs+FI2hg4QIDAQAB"
    private const val DES3_KEY = "23h4fhdilenbs741kogue1tl"

    private val fastClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .callTimeout(3, TimeUnit.SECONDS)
            .build()
    }

    fun convertToH5(alipaySdkOrderInfo: String): String? {
        if (alipaySdkOrderInfo.isBlank()) return null
        return try {
            val jsonReq = "{\"tid\":\"1612f577ee44ef450cc06232719e3404a5d1d855cc6246013f296702c6bdddf5\"," +
                "\"user_agent\":\"Msp/9.1.5 (Android 12;Linux 4.4.146;zh_CN;http;540*960;21.0;WIFI;87699552;32617;1;000000000000000;000000000000000;8efce46e85;GOOGLE;H002;false;00:00:00:00:00:00;-1.0;-1.0;sdk-and-lite;65r7u2pfruicqrn;r2agza5c56pzmev;<unknown ssid>;02:00:00:00:00:00)\"," +
                "\"has_alipay\":false,\"has_msp_app\":false,\"external_info\":\"$alipaySdkOrderInfo\"," +
                "\"app_key\":\"2022002145675770\",\"utdid\":\"87314235C8AE4E773747689735D33F58\"," +
                "\"new_client_key\":\"8efcf8b134\",\"action\":{\"type\":\"cashier\",\"method\":\"main\"},\"gzip\":true}"

            val desKey = SecretKeySpec(DES3_KEY.toByteArray(Charsets.UTF_8), "DESede")
            val encCipher = Cipher.getInstance("DESede/ECB/PKCS5Padding")
            encCipher.init(Cipher.ENCRYPT_MODE, desKey)
            val encDataB64 = Base64.encodeToString(encCipher.doFinal(jsonReq.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)

            val pubKeyBytes = Base64.decode(PUBLIC_KEY_B64, Base64.DEFAULT)
            val pubKey = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(pubKeyBytes))
            val rsaCipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
            rsaCipher.init(Cipher.ENCRYPT_MODE, pubKey)
            val param1 = Base64.encodeToString(rsaCipher.doFinal(DES3_KEY.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)

            val param2 = String.format(Locale.ROOT, "%08X", param1.length)
            val param3 = String.format(Locale.ROOT, "%08X", encDataB64.length)
            val reqData = param2 + param1 + param3 + encDataB64

            val payload = JSONObject().put(
                "data",
                JSONObject()
                    .put("device", "GOOGLE-H002")
                    .put("namespace", "com.alipay.mobilecashier")
                    .put("api_name", "com.alipay.mcpay")
                    .put("api_version", "4.0.2")
                    .put("params", JSONObject().put("req_data", reqData))
            )

            val req = Request.Builder()
                .url("http://mcgw.alipay.com/gateway.do")
                .header("Accept-Charset", "UTF-8")
                .header("Cookie", "zone=RZ43A")
                .header("Cookie2", "\$Version=1")
                .header("User-Agent", "msp")
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            fastClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val outer = JSONObject(resp.body?.string().orEmpty())
                val resDataB64 = outer.getJSONObject("data").getJSONObject("params").getString("res_data")
                val decCipher = Cipher.getInstance("DESede/ECB/PKCS5Padding")
                decCipher.init(Cipher.DECRYPT_MODE, desKey)
                val plain = String(decCipher.doFinal(Base64.decode(resDataB64, Base64.DEFAULT)), Charsets.UTF_8)
                val inner = JSONObject(plain)
                val onloadName = inner.getJSONObject("form").getJSONObject("onload").getString("name")
                val parts = onloadName.split("'")
                if (parts.size > 7) parts[7] else null
            }
        } catch (_: Exception) {
            null
        }
    }
}

class AllcppClient private constructor(private val appContext: Context) {

    companion object {
        const val BASE_URL_WEB = "https://www.allcpp.cn/"
        const val USER_BASE_URL = "https://user.allcpp.cn/"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        @Volatile
        private var INSTANCE: AllcppClient? = null

        fun getInstance(context: Context): AllcppClient {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: AllcppClient(context.applicationContext).also { INSTANCE = it }
            }
        }
    }

    private val cookieMap = ConcurrentHashMap<String, String>()
    @Volatile
    private var headersMap: Map<String, String> = emptyMap()

    init {
        reloadFromStore()
    }

    fun reloadFromStore() {
        val env = EnvStore.loadOrCreateEnv(appContext)
        headersMap = env.headers
        cookieMap.clear()
        cookieMap.putAll(env.cookies)
    }

    fun currentEnv(): EnvProfile {
        return EnvProfile(headers = headersMap.toMap(), cookies = cookieMap.toMap())
    }

    private fun persistCookies() {
        EnvStore.saveEnv(appContext, currentEnv())
    }

    private val cookieJar = object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            if (!url.host.endsWith("allcpp.cn")) return
            var changed = false
            for (c in cookies) {
                if (c.value.isNotEmpty() && cookieMap[c.name] != c.value) {
                    cookieMap[c.name] = c.value
                    changed = true
                }
            }
            if (changed) persistCookies()
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            if (!url.host.endsWith("allcpp.cn")) return emptyList()
            return cookieMap.entries.mapNotNull { (name, value) ->
                runCatching {
                    Cookie.Builder()
                        .name(name)
                        .value(value)
                        .domain("allcpp.cn")
                        .path("/")
                        .build()
                }.getOrNull()
            }
        }
    }

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .cookieJar(cookieJar)
        .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(3500, TimeUnit.MILLISECONDS)
        .writeTimeout(3000, TimeUnit.MILLISECONDS)
        .callTimeout(4000, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        // BrotliInterceptor 自动附加 Accept-Encoding: br, gzip 并透明解压响应体
        .addInterceptor(BrotliInterceptor)
        .addInterceptor { chain ->
            val orig = chain.request()
            val builder = orig.newBuilder()
            if (orig.url.host.endsWith("allcpp.cn")) {
                headersMap.forEach { (k, v) ->
                    if (!k.equals("Accept-Encoding", ignoreCase = true) && !k.equals("Cookie", ignoreCase = true)) {
                        builder.header(k, v)
                    }
                }
            }
            chain.proceed(builder.build())
        }
        .build()

    suspend fun regenerateDeviceEnv(keepCookies: Boolean): EnvProfile = withContext(Dispatchers.IO) {
        val latestVer = fetchLatestIosVersion()
        val env = EnvStore.regenerateEnv(appContext, appVersion = latestVer, keepCookies = keepCookies)
        reloadFromStore()
        if (!env.hasLogin) {
            runCatching {
                httpClient.newCall(Request.Builder().url(BASE_URL_WEB).get().build()).execute().close()
            }
        }
        currentEnv()
    }

    private fun fetchLatestIosVersion(): String {
        return try {
            val req = Request.Builder()
                .url("https://itunes.apple.com/cn/lookup?id=982817844")
                .header("User-Agent", "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X)")
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return "3.27.8"
                val obj = JSONObject(resp.body?.string().orEmpty())
                val arr = obj.optJSONArray("results")
                if (arr != null && arr.length() > 0) {
                    arr.getJSONObject(0).optString("version", "3.27.8").ifBlank { "3.27.8" }
                } else {
                    "3.27.8"
                }
            }
        } catch (_: Exception) {
            "3.27.8"
        }
    }

    suspend fun sendLoginSms(country: String, phone: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        try {
            if (cookieMap.isEmpty()) {
                runCatching { httpClient.newCall(Request.Builder().url(BASE_URL_WEB).get().build()).execute().close() }
            }
            val checkUrl = "${USER_BASE_URL}api/checkAccount/phone?country=$country&phone=${phone.trim()}"
            val exists = httpClient.newCall(Request.Builder().url(checkUrl).get().build()).execute().use { r ->
                r.isSuccessful && r.body?.string()?.trim() == "true"
            }
            if (!exists) {
                return@withContext false to "账号不存在，请先在 ALLCPP 官方 App 注册并完成实名"
            }
            val codeUrl = "${USER_BASE_URL}api/code/phone?country=$country&phone=${phone.trim()}"
            httpClient.newCall(Request.Builder().url(codeUrl).get().build()).execute().use { r ->
                if (r.isSuccessful) {
                    true to "短信验证码已发送"
                } else {
                    false to "发送失败(${r.code}): ${r.body?.string()?.take(150)}"
                }
            }
        } catch (e: Exception) {
            false to "网络请求失败: ${e.message}"
        }
    }

    suspend fun loginWithSms(country: String, phone: String, code: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        try {
            val form = FormBody.Builder()
                .add("phone", phone.trim())
                .add("country", country.trim())
                .add("phoneCode", code.trim())
                .build()
            val req = Request.Builder()
                .url("${USER_BASE_URL}api/login/phone/code")
                .post(form)
                .build()

            httpClient.newCall(req).execute().use { resp ->
                val txt = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext false to "登录失败(${resp.code}): ${txt.take(150)}"
                }
                runCatching {
                    val json = JSONObject(txt)
                    if (json.has("isSuccess") && !json.optBoolean("isSuccess", true)) {
                        val msg = json.optString("message").ifBlank { json.optString("msg", txt) }
                        return@withContext false to "登录失败: $msg"
                    }
                    val token = json.optString("token", "")
                    if (token.isNotBlank()) {
                        cookieMap["token"] = token
                        persistCookies()
                    }
                }
                if (!currentEnv().hasLogin && listOf("错误", "失效", "过期", "失败", "不正确").any { txt.contains(it) }) {
                    return@withContext false to "验证码校验未通过: ${txt.take(150)}"
                }
                persistCookies()
                true to "登录成功 (已保存 ${cookieMap.size} 项 Cookie)"
            }
        } catch (e: Exception) {
            false to "登录请求异常: ${e.message}"
        }
    }

    suspend fun searchEvents(keyword: String): Result<List<EventItem>> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${BASE_URL_WEB}allcpp/event/eventMainListV2.do".toHttpUrl().newBuilder()
                .addQueryParameter("city", "")
                .addQueryParameter("isWannaGo", "0")
                .addQueryParameter("keyword", keyword.trim())
                .addQueryParameter("pageNo", "1")
                .addQueryParameter("pageSize", "20")
                .addQueryParameter("sort", "1")
                .build()

            httpClient.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                val bodyStr = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IllegalStateException("HTTP ${resp.code}: ${bodyStr.take(120)}")
                }
                val json = JSONObject(bodyStr)
                if (!json.optBoolean("isSuccess", false)) {
                    throw IllegalStateException(json.optString("message", "搜索失败"))
                }
                val arr = json.optJSONObject("result")?.optJSONArray("list") ?: JSONArray()
                val items = mutableListOf<EventItem>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    items.add(
                        EventItem(
                            id = o.opt("id")?.toString().orEmpty(),
                            name = o.optString("name").ifBlank { o.optString("eventName", "未知活动") },
                            address = o.optString("address", "-"),
                            eventTime = o.optString("eventTime", "")
                        )
                    )
                }
                items
            }
        }
    }

    suspend fun getTicketTypes(eventId: String): Result<Pair<String, List<TicketTypeItem>>> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${BASE_URL_WEB}allcpp/ticket/getTicketTypeList.do".toHttpUrl().newBuilder()
                .addQueryParameter("eventMainId", eventId.trim())
                .build()
            httpClient.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                val bodyStr = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IllegalStateException("HTTP ${resp.code} (可能请求过快被限流): ${bodyStr.take(120)}")
                }
                val json = JSONObject(bodyStr)
                val container = if (json.has("result") && json.optBoolean("isSuccess", false)) {
                    json.getJSONObject("result")
                } else {
                    json
                }
                val eventName = container.optJSONObject("ticketMain")?.optString("eventName")
                    ?.ifBlank { container.optJSONObject("ticketMain")?.optString("name", "") }
                    .orEmpty()
                val arr = container.optJSONArray("ticketTypeList") ?: JSONArray()
                val list = mutableListOf<TicketTypeItem>()
                for (i in 0 until arr.length()) {
                    val t = arr.getJSONObject(i)
                    list.add(
                        TicketTypeItem(
                            id = t.opt("id")?.toString().orEmpty(),
                            name = t.optString("ticketName").ifBlank { t.optString("name", "票种") },
                            square = t.optString("square", ""),
                            priceFen = if (t.has("ticketPrice")) t.optInt("ticketPrice", 0) else t.optInt("price", 0),
                            remainder = t.optInt("remainderNum", 0),
                            purchaseLimit = t.optInt("purchaseNum", 0),
                            isRealName = t.optBoolean("realnameAuth", false) || t.optBoolean("isRealName", false),
                            sellStartTimeMs = t.optLong("sellStartTime", 0L)
                        )
                    )
                }
                eventName to list
            }
        }
    }

    suspend fun getPurchasers(): Result<List<PurchaserItem>> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${BASE_URL_WEB}allcpp/user/purchaser/getList.do"
            httpClient.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                val bodyStr = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IllegalStateException("HTTP ${resp.code}，请确认账号已登录")
                }
                val arr = JSONArray(bodyStr)
                val list = mutableListOf<PurchaserItem>()
                for (i in 0 until arr.length()) {
                    val p = arr.getJSONObject(i)
                    list.add(
                        PurchaserItem(
                            id = p.opt("id")?.toString().orEmpty(),
                            realname = p.optString("realname", ""),
                            idcard = p.optString("idcard", ""),
                            mobile = p.optString("mobile", "")
                        )
                    )
                }
                list
            }
        }
    }

    fun warmupConnectionBlocking(): Boolean {
        return try {
            val req = Request.Builder().url(BASE_URL_WEB).head().build()
            httpClient.newCall(req).execute().use { true }
        } catch (_: Exception) {
            false
        }
    }

    fun submitOrderBlocking(
        ticketId: String,
        purchaserIds: String,
        count: Int,
        clockOffsetMs: Double
    ): OrderAttemptResult {
        return try {
            val (tsStr, nonce, sign) = AllcppSigner.generateSignatureParams(ticketId, clockOffsetMs)
            val payload = JSONObject().apply {
                put("timeStamp", tsStr)
                put("nonce", nonce)
                put("sign", sign)
                put("ticketTypeId", ticketId)
                put("count", count)
                put("purchaserIds", purchaserIds)
            }

            val req = Request.Builder()
                .url("${BASE_URL_WEB}api/ticket/pay/ali.do")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build()

            httpClient.newCall(req).execute().use { resp ->
                val bodyStr = resp.body?.string().orEmpty()
                val json = runCatching { JSONObject(bodyStr) }.getOrNull()
                val msg = json?.optString("message").orEmpty()
                val errCode = json?.optInt("errorCode", 0) ?: 0
                val tengineErr = resp.header("X-Tengine-Error").orEmpty().trim()

                // 1. 阿里云边缘 WAF / RateLimit 响应头精确识别
                if (resp.code == 403 && tengineErr.isNotEmpty()) {
                    return OrderAttemptResult(
                        success = false,
                        retry = true,
                        shouldStop = false,
                        wafBlocked = true,
                        rateLimited = tengineErr.contains("ratelimit", ignoreCase = true),
                        outOfStock = false,
                        notStartedYet = false,
                        message = "[边缘WAF拦截: $tengineErr] ${msg.ifBlank { "请求被边缘网关限制" }}"
                    )
                }

                if (json == null) {
                    return OrderAttemptResult(
                        success = false,
                        retry = true,
                        shouldStop = false,
                        wafBlocked = false,
                        rateLimited = false,
                        outOfStock = false,
                        notStartedYet = false,
                        message = "HTTP ${resp.code}: ${bodyStr.take(100)}"
                    )
                }

                // 2. 抢票锁单成功
                if (json.optBoolean("isSuccess", false)) {
                    val orderInfo = json.optJSONObject("result")?.optString("orderInfo").orEmpty()
                    val payUrl = runCatching { AlipayConverter.convertToH5(orderInfo) }.getOrNull()
                    return OrderAttemptResult(
                        success = true,
                        retry = false,
                        shouldStop = false,
                        wafBlocked = false,
                        rateLimited = false,
                        outOfStock = false,
                        notStartedYet = false,
                        message = "抢票锁单成功！请立即前往 ALLCPP App 或支付宝完成付款！",
                        orderInfo = orderInfo,
                        payUrl = payUrl
                    )
                }

                // 3. 明确不可重试的致命错误
                val fatalKeywords = listOf("限购", "已购买", "重复", "实名", "答题", "礼仪", "未登录", "请先登录", "已结束", "已停售", "下架", "不存在")
                if (fatalKeywords.any { msg.contains(it) }) {
                    return OrderAttemptResult(
                        success = false,
                        retry = false,
                        shouldStop = true,
                        wafBlocked = false,
                        rateLimited = false,
                        outOfStock = false,
                        notStartedYet = false,
                        message = msg
                    )
                }

                // 4. 各类可重试状态分类
                val notStarted = listOf("开票时间未到", "未开始", "未开售", "未到").any { msg.contains(it) }
                val outOfStock = listOf("余票", "库存", "售罄").any { msg.contains(it) }
                val rateLimited = msg.contains("频繁")
                val crowded = msg.contains("拥挤") || errCode == -99999

                OrderAttemptResult(
                    success = false,
                    retry = true,
                    shouldStop = false,
                    wafBlocked = false,
                    rateLimited = rateLimited,
                    outOfStock = outOfStock,
                    notStartedYet = notStarted,
                    message = when {
                        msg.isNotBlank() -> msg
                        crowded -> "通道拥挤，请稍后再试"
                        else -> "暂未成功(code=$errCode)"
                    }
                )
            }
        } catch (e: Exception) {
            OrderAttemptResult(
                success = false,
                retry = true,
                shouldStop = false,
                wafBlocked = false,
                rateLimited = false,
                outOfStock = false,
                notStartedYet = false,
                message = "请求异常: ${e.message}"
            )
        }
    }
}
