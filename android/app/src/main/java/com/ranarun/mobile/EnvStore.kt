package com.ranarun.mobile

import android.content.Context
import org.json.JSONObject
import kotlin.random.Random

data class EnvProfile(
    val headers: Map<String, String>,
    val cookies: Map<String, String>
) {
    val hasLogin: Boolean
        get() = cookies.keys.any { k ->
            val lower = k.lowercase()
            lower.contains("token") || lower.contains("jsessionid")
        }
}

data class SavedSnipeConfig(
    val eventId: String = "",
    val eventName: String = "",
    val ticketId: String = "",
    val ticketName: String = "",
    val sellStartTimeMs: Long = 0L,
    val customPresaleTime: String = "",
    val selectedPurchaserIds: Set<String> = emptySet(),
    val mode: String = "presale", // "presale" or "resale"
    val burstDelayMs: Int = 70,
    val normalDelayMs: Int = 320,
    val resaleRefreshMs: Int = 2000,
    val maxDurationMin: Double = 3.0,
    val autoRecalibrateBeforeStart: Boolean = true
)

object EnvStore {
    private const val PREF_NAME = "ranarun_mobile_prefs"
    private const val KEY_ENV_JSON = "env_json"
    private const val KEY_CONFIG_JSON = "snipe_config_json"

    private val IOS_VERSIONS = listOf(
        "15.4", "15.6", "16.1", "16.4", "16.6",
        "17.0", "17.2", "17.4", "17.6",
        "18.0", "18.1", "18.2"
    )

    fun loadOrCreateEnv(context: Context, defaultAppVer: String = "3.27.8"): EnvProfile {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_ENV_JSON, null)
        if (!raw.isNullOrBlank()) {
            parseEnvJson(raw)?.let { return it }
        }
        return regenerateEnv(context, defaultAppVer)
    }

    fun regenerateEnv(context: Context, appVersion: String = "3.27.8", keepCookies: Boolean = false): EnvProfile {
        val oldCookies = if (keepCookies) {
            val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            prefs.getString(KEY_ENV_JSON, null)?.let { parseEnvJson(it)?.cookies } ?: emptyMap()
        } else {
            emptyMap()
        }
        val iosVer = IOS_VERSIONS[Random.nextInt(IOS_VERSIONS.size)]
        val headers = linkedMapOf(
            "mobileSource" to "iOS",
            "equipmentType" to "0",
            "deviceVersion" to iosVer,
            "deviceSpec" to "iOS",
            "appHeader" to "mobile",
            "appVersion" to appVersion,
            "User-Agent" to "CPP/$appVersion (iPhone; iOS $iosVer;Scale/3.00)",
            "Accept-Language" to "zh-CN,zh;q=1",
            "Accept" to "*/*",
            "Connection" to "keep-alive"
        )
        val profile = EnvProfile(headers = headers, cookies = oldCookies)
        saveEnv(context, profile)
        return profile
    }

    fun saveEnv(context: Context, profile: EnvProfile) {
        val root = JSONObject()
        val headerObj = JSONObject()
        profile.headers.forEach { (k, v) ->
            if (!k.equals("Cookie", ignoreCase = true) && !k.equals("Accept-Encoding", ignoreCase = true)) {
                headerObj.put(k, v)
            }
        }
        val cookieObj = JSONObject()
        profile.cookies.forEach { (k, v) -> cookieObj.put(k, v) }
        root.put("header", headerObj)
        root.put("cookie", cookieObj)
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ENV_JSON, root.toString(2))
            .apply()
    }

    fun importEnvJson(context: Context, jsonText: String): Result<EnvProfile> {
        return runCatching {
            val profile = parseEnvJson(jsonText)
                ?: throw IllegalArgumentException("JSON 格式无效，需包含 header 字段")
            saveEnv(context, profile)
            profile
        }
    }

    fun exportEnvJson(context: Context): String {
        val profile = loadOrCreateEnv(context)
        val root = JSONObject()
        val h = JSONObject()
        profile.headers.forEach { (k, v) -> h.put(k, v) }
        val c = JSONObject()
        profile.cookies.forEach { (k, v) -> c.put(k, v) }
        root.put("header", h)
        root.put("cookie", c)
        return root.toString(2)
    }

    private fun parseEnvJson(raw: String): EnvProfile? {
        return try {
            val obj = JSONObject(raw)
            val headerJson = obj.optJSONObject("header") ?: return null
            val headers = linkedMapOf<String, String>()
            val hKeys = headerJson.keys()
            while (hKeys.hasNext()) {
                val k = hKeys.next()
                if (k.equals("Cookie", ignoreCase = true) || k.equals("Accept-Encoding", ignoreCase = true)) {
                    continue
                }
                val normalizedKey = if (k == "userAgent") "User-Agent" else k
                headers[normalizedKey] = headerJson.optString(k, "")
            }
            val cookies = linkedMapOf<String, String>()
            val cookieJson = obj.optJSONObject("cookie")
            if (cookieJson != null) {
                val cKeys = cookieJson.keys()
                while (cKeys.hasNext()) {
                    val ck = cKeys.next()
                    val cv = cookieJson.optString(ck, "")
                    if (cv.isNotEmpty()) cookies[ck] = cv
                }
            }
            EnvProfile(headers = headers, cookies = cookies)
        } catch (_: Exception) {
            null
        }
    }

    fun loadConfig(context: Context): SavedSnipeConfig {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CONFIG_JSON, null) ?: return SavedSnipeConfig()
        return try {
            val o = JSONObject(raw)
            val pids = linkedSetOf<String>()
            val arr = o.optJSONArray("selectedPurchaserIds")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val id = arr.optString(i).trim()
                    if (id.isNotEmpty()) pids.add(id)
                }
            }
            SavedSnipeConfig(
                eventId = o.optString("eventId", ""),
                eventName = o.optString("eventName", ""),
                ticketId = o.optString("ticketId", ""),
                ticketName = o.optString("ticketName", ""),
                sellStartTimeMs = o.optLong("sellStartTimeMs", 0L),
                customPresaleTime = o.optString("customPresaleTime", ""),
                selectedPurchaserIds = pids,
                mode = o.optString("mode", "presale"),
                burstDelayMs = o.optInt("burstDelayMs", 70),
                normalDelayMs = o.optInt("normalDelayMs", 320),
                resaleRefreshMs = o.optInt("resaleRefreshMs", 2000),
                maxDurationMin = o.optDouble("maxDurationMin", 3.0),
                autoRecalibrateBeforeStart = o.optBoolean("autoRecalibrateBeforeStart", true)
            )
        } catch (_: Exception) {
            SavedSnipeConfig()
        }
    }

    fun saveConfig(context: Context, cfg: SavedSnipeConfig) {
        val o = JSONObject().apply {
            put("eventId", cfg.eventId)
            put("eventName", cfg.eventName)
            put("ticketId", cfg.ticketId)
            put("ticketName", cfg.ticketName)
            put("sellStartTimeMs", cfg.sellStartTimeMs)
            put("customPresaleTime", cfg.customPresaleTime)
            put("selectedPurchaserIds", org.json.JSONArray(cfg.selectedPurchaserIds.toList()))
            put("mode", cfg.mode)
            put("burstDelayMs", cfg.burstDelayMs)
            put("normalDelayMs", cfg.normalDelayMs)
            put("resaleRefreshMs", cfg.resaleRefreshMs)
            put("maxDurationMin", cfg.maxDurationMin)
            put("autoRecalibrateBeforeStart", cfg.autoRecalibrateBeforeStart)
        }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CONFIG_JSON, o.toString())
            .apply()
    }
}
