package com.earthpanda.qishuimusictv

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class AccountProfile(val id: String, val name: String, val vip: Boolean)
internal data class AccountPlaylist(val id: String, val title: String, val count: Int, val cover: String, val type: Int)
internal data class QrState(val status: String, val message: String)
internal data class QrTicket(val url: String, val expiresAtElapsedMs: Long)

internal class SodaAccount(private val context: Context) {
    private val prefs = context.getSharedPreferences("soda_account", Context.MODE_PRIVATE)
    private val random = SecureRandom()
    private val manager = CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER)
    private var token = ""
    private var frontier = false
    private var responseDateMs = 0L
    @Volatile private var cookie = readSecret()
    private val deviceId = prefs.getString("device_id", null) ?: digits(16).also { prefs.edit().putString("device_id", it).apply() }
    private val installId = prefs.getString("install_id", null) ?: digits(15).also { prefs.edit().putString("install_id", it).apply() }
    private var msToken = ""
    private var portrait = ""
    private var lastDiagnostic = ""
    private val responseSessionCookies = linkedMapOf<String, String>()
    private var lastResponseHasSessionHeader = false
    val hasSession: Boolean get() = cookie.isNotBlank()

    fun createQr(): QrTicket {
        token = ""
        lastDiagnostic = ""
        responseSessionCookies.clear()
        lastResponseHasSessionHeader = false
        manager.cookieStore.removeAll()
        msToken = Base64.encodeToString(ByteArray(96).also(random::nextBytes), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        portrait = "${UUID.randomUUID()}.login"
        for (name in listOf("xmst", "xmsty")) {
            manager.cookieStore.add(URI("https://api.qishui.com/"), java.net.HttpCookie(name, msToken).apply { domain = "api.qishui.com"; path = "/" })
        }
        val data = passport("GET", "/passport/web/get_qrcode/", mapOf("next" to "https://api.qishui.com", "need_logo" to "false", "need_short_url" to "false", "is_new_login" to "1"), null)
        val payload = data.optJSONObject("data") ?: error("二维码获取失败，请重试")
        if (data.optString("message") != "success" || payload.optInt("error_code") != 0) error(payload.optString("description").ifBlank { "二维码获取失败，请重试" })
        token = payload.optString("token"); frontier = payload.optBoolean("is_frontier")
        val url = payload.optString("qrcode_index_url")
        val uri = runCatching { URI(url) }.getOrNull()
        if (token.isBlank() || uri?.scheme != "https" || uri.host != "bff-pc.qishui.com") error("二维码地址无效，请重试")
        val deadline = QrExpiry.deadline(SystemClock.elapsedRealtime(), responseDateMs, System.currentTimeMillis(), payload.optLong("expire_time"))
        Log.w("SodaLogin", "qr_created expiry_known=${payload.optLong("expire_time") > 0}")
        return QrTicket(url, deadline)
    }

    fun poll(): QrState {
        var stage = "status"
        try {
        if (token.isBlank()) return QrState("expired", "二维码已过期，请刷新")
        val body = form(mapOf("need_logo" to "false", "need_short_url" to "false", "is_frontier" to frontier.toString(), "token" to token, "is_new_login" to "1", "next" to "https://api.qishui.com"))
        val payload = passport("POST", "/passport/web/check_qrconnect/", emptyMap(), body)
        val data = payload.optJSONObject("data") ?: error("登录状态暂时不可用")
        val code = data.optInt("error_code")
        val status = data.optString("status").lowercase()
        val response = QrProtocol.classify(status, code, data.optBoolean("logged_in"), data.has("session_cookie") && !data.isNull("session_cookie"))
        val diagnostic = "status=${response.name} code=$code"
        if (diagnostic != lastDiagnostic) { Log.w("SodaLogin", diagnostic); lastDiagnostic = diagnostic }
        when (response) {
            QrResponse.VERIFY -> return QrState("verify", "需要进一步验证，请刷新后重试")
            QrResponse.EXPIRED -> return QrState("expired", "二维码已过期，请刷新")
            QrResponse.LIMITED -> return QrState("limited", "正在等待确认，请稍候")
            QrResponse.ERROR -> error("登录状态暂时不可用")
            QrResponse.SCANNED -> return QrState("scanned", "已扫码，请在手机上确认")
            QrResponse.WAITING -> return QrState("waiting", "等待扫码")
            QrResponse.CONFIRMED -> Unit
        }
        stage = "credentials"
        val values = mutableListOf<String>()
        values += cookieHeader("https://api.qishui.com/passport/web/check_qrconnect/")
        values += responseSessionCookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        val storedLoginCookie = manager.cookieStore.cookies.any { it.name in setOf("sessionid", "sessionid_ss", "sid_guard", "sid_tt") && it.value.isNotBlank() }
        Log.w("SodaLogin", "login_cookie_stored=$storedLoginCookie response_session_header=$lastResponseHasSessionHeader response_session_accepted=${responseSessionCookies.isNotEmpty()}")
        for (source in listOf(data, payload)) for (key in listOf("cookie", "session_cookie")) source.optString(key).takeIf(String::isNotBlank)?.let(values::add)
        for (key in listOf("sessionid", "session_id")) data.optString(key).takeIf(String::isNotBlank)?.let { values += "sessionid=$it" }
        for (source in listOf(data, payload)) source.optJSONObject("auth")?.let { auth ->
            for (key in listOf("sessionid", "session_id")) auth.optString(key).takeIf(String::isNotBlank)?.let { values += "sessionid=$it" }
        }
        val redirect = data.optString("redirect_url")
        if (redirect.isNotBlank()) {
            val uri = runCatching { URI(redirect) }.getOrNull()
            if (uri?.scheme == "https" && uri.userInfo == null && uri.host in setOf("api.qishui.com", "www.qishui.com", "bff-pc.qishui.com")) {
                val querySession = QrProtocol.redirectSession(uri)
                if (querySession != null) values += "sessionid=$querySession"
                Log.w("SodaLogin", "redirect_query_session_present=${querySession != null}")
                val result = runCatching { request("GET", redirect, null, passport = true, expectJson = false) }
                val failure = result.exceptionOrNull()
                val category = when (failure) {
                    null -> "none"
                    is java.net.SocketTimeoutException -> "timeout"
                    is java.io.IOException -> "network"
                    is IllegalStateException -> "http_or_state"
                    else -> "other"
                }
                Log.w("SodaLogin", "redirect_allowed=true request_completed=${failure == null} category=$category")
                values += cookieHeader(redirect, "https://api.qishui.com/passport/web/check_qrconnect/")
            } else Log.w("SodaLogin", "redirect_allowed=false")
        }
        val merged = linkedMapOf<String, String>()
        values.joinToString("; ").split(';').forEach { part ->
            val index = part.indexOf('=')
            if (index > 0) merged[part.substring(0, index).trim()] = part.substring(index + 1).trim()
        }
        val hasLoginCookie = listOf("sessionid", "sessionid_ss", "sid_guard", "sid_tt").any { !merged[it].isNullOrBlank() }
        Log.w("SodaLogin", "login_cookie_present=$hasLoginCookie")
        if (!hasLoginCookie) {
            Log.w("SodaLogin", "failure_stage=credentials category=missing_cookie")
            return QrState("login_error", "登录验证未完成，请刷新二维码重试")
        }
        val candidate = merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
        stage = "profile"
        profile(candidate)
        stage = "storage"
        saveSecret(candidate); cookie = candidate; token = ""
        Log.w("SodaLogin", "login_complete")
        return QrState("success", "登录成功")
        } catch (error: Exception) {
            val category = when (error) {
                is java.net.SocketTimeoutException -> "timeout"
                is java.io.IOException -> "network"
                is org.json.JSONException -> "response"
                is java.security.GeneralSecurityException -> "storage"
                is IllegalStateException -> "state"
                else -> "other"
            }
            Log.w("SodaLogin", "failure_stage=$stage category=$category")
            throw error
        }
    }

    fun profile(value: String = cookie): AccountProfile {
        if (value.isBlank()) error("请先登录")
        val data = api("/luna/pc/me", emptyMap(), value)
        val info = data.optJSONObject("my_info") ?: error("无法读取账号信息，请重试")
        val id = info.optString("id"); if (id.isBlank()) error("登录已失效，请重新扫码")
        return AccountProfile(id, info.optString("nickname").ifBlank { info.optString("public_name").ifBlank { "汽水用户" } }, info.optBoolean("is_vip"))
    }

    fun playlists(profile: AccountProfile): List<AccountPlaylist> {
        val result = mutableListOf<AccountPlaylist>(); var cursor = ""; val seen = mutableSetOf<String>()
        repeat(20) {
            if (!seen.add(cursor)) return@repeat
            val data = api("/luna/pc/user/playlist", mapOf("user_id" to profile.id, "cursor" to cursor, "count" to "50"), cookie)
            val items = data.optJSONArray("playlists")
            if (items != null) for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val id = item.optString("id"); val name = item.optString("title").ifBlank { item.optString("public_title") }
                if (id.isNotBlank() && name.isNotBlank()) result += AccountPlaylist(id, name, item.optInt("count_tracks"), image(item.optJSONObject("url_cover")), item.optInt("type", -1))
            }
            val next = data.optString("next_cursor")
            if (!data.optBoolean("has_more") || next.isBlank() || next == cursor) return result.distinctBy { it.id }
            cursor = next
        }
        return result.distinctBy { it.id }
    }

    fun cookieForRequest(): String = cookie
    fun setFavorite(trackId: String, liked: Boolean) {
        if (cookie.isBlank()) error("请先登录")
        val media = org.json.JSONArray().put(JSONObject().put("type", "track").put("id", trackId))
        val body = JSONObject().put("media", media).apply { if (liked) put("scene", "") }.toString()
        val path = if (liked) "/luna/pc/me/collection/media" else "/luna/pc/me/collection/media/delete"
        api(path, emptyMap(), cookie, body)
    }
    fun logout() { cookie = ""; token = ""; manager.cookieStore.removeAll(); prefs.edit().remove("session").apply() }

    private fun passport(method: String, path: String, extra: Map<String, String>, body: String?): JSONObject {
        val params = linkedMapOf("passport_jssdk_version" to "2.4.13", "passport_jssdk_type" to "normal", "is_from_ttaccountsdk" to "1", "aid" to "386088", "language" to "zh", "account_sdk_source" to "web", "p_js_v" to "2.4.13", "p_js_t" to "pro", "p_zt" to "3.3.5", "p_ver" to "1.0.29", "request_host" to "app%3A%2F%2Fresources", "p_bd" to "1.0.0.41", "is_new_login" to "1", "is_from_iesaccountsaas" to "1", "device_platform" to "PC", "version_code" to "3.5.2", "account_sdk_source_info" to "00", "biz_trace_id" to hex(8), "device_id" to deviceId, "install_id" to installId, "did" to deviceId, "iid" to installId, "msToken" to msToken)
        params.putAll(extra)
        return JSONObject(request(method, "https://api.qishui.com$path?${form(params.toSortedMap())}", body, passport = true))
    }

    private fun api(path: String, extra: Map<String, String>, session: String, body: String? = null): JSONObject {
        val params = linkedMapOf("aid" to "386088", "app_name" to "luna_pc", "region" to "cn", "geo_region" to "cn", "os_region" to "cn", "device_id" to deviceId, "iid" to deviceId, "fp" to deviceId, "version_name" to "3.3.0", "version_code" to "30030000", "channel" to "official", "build_mode" to "master", "ac" to "wifi", "tz_name" to "Asia/Shanghai", "device_platform" to "windows", "device_type" to "Windows", "os_version" to "Windows 11")
        params.putAll(extra)
        val method = if (body == null) "GET" else "POST"
        val result = JSONObject(request(method, "https://api.qishui.com$path?${form(params)}", body, session = session, jsonBody = body != null))
        val status = result.optInt("status_code", 0)
        if (body != null && status != 0) Log.w("SodaFavorite", "write_status=$status")
        if (status != 0) error(if (status == 1000003) "登录已失效，请重新扫码" else "账号内容暂时不可用，请重试")
        return result
    }

    private fun request(method: String, address: String, body: String?, passport: Boolean = false, session: String = "", expectJson: Boolean = true, jsonBody: Boolean = false): String {
        val url = URL(address); val connection = url.openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 12_000; connection.readTimeout = 15_000; connection.instanceFollowRedirects = false
            connection.requestMethod = method
            connection.setRequestProperty("User-Agent", if (passport) "LunaPC/3.0.0(290101097)" else "LunaPC/3.3.0(359450208)")
            connection.setRequestProperty("Accept", "application/json, text/javascript")
            if (passport) {
                connection.setRequestProperty("x-tt-passport-verify-portrait", portrait)
                connection.setRequestProperty("x-tt-passport-trace-id", hex(8))
                val header = manager.get(url.toURI(), emptyMap())["Cookie"]?.joinToString("; ").orEmpty()
                if (header.isNotBlank()) connection.setRequestProperty("Cookie", header)
            } else if (session.isNotBlank()) connection.setRequestProperty("Cookie", session)
            if (body != null) {
                connection.doOutput = true; connection.setRequestProperty("Content-Type", if (jsonBody) "application/json" else "application/x-www-form-urlencoded")
                connection.setRequestProperty("x-ss-stub", MessageDigest.getInstance("MD5").digest(body.toByteArray()).joinToString("") { "%02X".format(it) })
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = connection.responseCode
            if (jsonBody && code !in 200..299) Log.w("SodaFavorite", "write_http_status=$code")
            if (!expectJson) Log.w("SodaLogin", "redirect_http_status=$code")
            if (passport) {
                responseDateMs = connection.date
                val headers = connection.headerFields.filterKeys { it != null }
                if (url.host == "api.qishui.com" && url.path == "/passport/web/check_qrconnect/") {
                    val setCookies = headers.entries.filter { it.key.equals("Set-Cookie", ignoreCase = true) }.flatMap { it.value }
                    lastResponseHasSessionHeader = QrProtocol.hasSessionCookieHeader(setCookies)
                    responseSessionCookies.putAll(QrProtocol.responseSessionCookies(url.host, setCookies))
                }
                manager.put(url.toURI(), headers)
            }
            if (code !in 200..299 && !(passport && code in 300..399)) error("网络请求失败，请稍后重试")
            val text = if (code in 200..299) connection.inputStream.bufferedReader().use { it.readText() } else ""
            if (expectJson && text.isBlank()) error("服务暂时没有返回数据，请重试")
            return text
        } finally { connection.disconnect() }
    }

    private fun cookieHeader(vararg extraUrls: String): String =
        (listOf("https://api.qishui.com/", "https://www.qishui.com/", "https://bff-pc.qishui.com/") + extraUrls)
            .flatMap { manager.get(URI(it), emptyMap())["Cookie"].orEmpty() }.joinToString("; ")
    private fun form(values: Map<String, String>) = values.entries.joinToString("&") { "${encode(it.key)}=${encode(it.value)}" }
    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")
    private fun digits(size: Int) = buildString { repeat(size) { append(random.nextInt(10)) } }
    private fun hex(size: Int) = ByteArray(size).also(random::nextBytes).joinToString("") { "%02x".format(it) }
    private fun image(value: JSONObject?): String {
        val root = value?.optJSONArray("urls")?.optString(0).orEmpty(); val uri = value?.optString("uri").orEmpty()
        return if (root.isBlank() || uri.isBlank() || root.contains(uri) || !root.endsWith('/')) root else "$root$uri~c5_300x300.jpg"
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("soda_session", null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("soda_session", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    private fun saveSecret(value: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding"); cipher.init(Cipher.ENCRYPT_MODE, key())
        val bytes = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        prefs.edit().putString("session", Base64.encodeToString(bytes, Base64.NO_WRAP)).apply()
    }
    private fun readSecret(): String = runCatching {
        val value = prefs.getString("session", null) ?: return ""
        val bytes = Base64.decode(value, Base64.NO_WRAP); val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8)
    }.getOrDefault("")
}
