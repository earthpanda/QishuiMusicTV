package com.earthpanda.qishuimusictv

import java.net.URI
import java.net.URLDecoder
import java.net.HttpCookie

internal enum class QrResponse { CONFIRMED, SCANNED, WAITING, LIMITED, EXPIRED, VERIFY, ERROR }

internal object QrProtocol {
    private val loginCookieNames = setOf("sessionid", "sessionid_ss", "sid_guard", "sid_tt")

    fun responseSessionCookies(host: String, headers: List<String>): Map<String, String> {
        if (host != "api.qishui.com") return emptyMap()
        val result = linkedMapOf<String, String>()
        for (header in headers) for (cookie in runCatching { HttpCookie.parse(header) }.getOrDefault(emptyList())) {
            val domain = cookie.domain?.trimStart('.')?.lowercase()
            if (cookie.name !in loginCookieNames || (domain != null && domain !in setOf("qishui.com", "api.qishui.com"))) continue
            if (cookie.hasExpired() || cookie.value.isBlank() || cookie.value.length > 4096 ||
                cookie.value.any { it.code !in 0x21..0x7e || it == ';' || it == ',' }) continue
            result[cookie.name] = cookie.value
        }
        return result
    }

    fun hasSessionCookieHeader(headers: List<String>): Boolean = headers.any { header ->
        header.substringBefore('=').trim().lowercase() in loginCookieNames
    }

    fun redirectSession(uri: URI): String? {
        if (uri.scheme != "https" || uri.userInfo != null || uri.host !in setOf("api.qishui.com", "www.qishui.com", "bff-pc.qishui.com")) return null
        return uri.rawQuery?.split('&')?.firstNotNullOfOrNull { part ->
            val pair = part.split('=', limit = 2)
            if (pair.size != 2 || pair[0] != "sessionid") return@firstNotNullOfOrNull null
            val value = runCatching { URLDecoder.decode(pair[1], "UTF-8") }.getOrNull()
            value?.takeIf { it.isNotBlank() && it.length <= 4096 && it.all { c -> c.code in 0x21..0x7e && c != ';' && c != ',' } }
        }
    }

    fun classify(status: String, errorCode: Int, loggedIn: Boolean, sessionCookie: Boolean): QrResponse {
        val value = status.trim().lowercase()
        if (value in setOf("3", "confirmed", "success") || loggedIn || sessionCookie) return QrResponse.CONFIRMED
        if (errorCode == 2046) return QrResponse.VERIFY
        if (errorCode == 2 || value in setOf("expired", "expire", "timeout")) return QrResponse.EXPIRED
        if (errorCode == 7) return QrResponse.LIMITED
        if (errorCode != 0) return QrResponse.ERROR
        if (value == "2" || value == "scanned") return QrResponse.SCANNED
        return QrResponse.WAITING
    }
}
