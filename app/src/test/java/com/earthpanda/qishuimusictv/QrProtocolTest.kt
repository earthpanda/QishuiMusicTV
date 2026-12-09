package com.earthpanda.qishuimusictv

import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.URI

class QrProtocolTest {
    @Test fun acceptsOnlyTrustedLoginCookiesFromResponseHeaders() {
        val headers = listOf("sessionid=abc123; Path=/passport; Domain=.qishui.com; Secure", "other=ignored; Path=/")
        assertEquals(true, QrProtocol.hasSessionCookieHeader(headers))
        assertEquals(mapOf("sessionid" to "abc123"), QrProtocol.responseSessionCookies("api.qishui.com", headers))
        assertEquals(emptyMap<String, String>(), QrProtocol.responseSessionCookies("example.org", headers))
        assertEquals(emptyMap<String, String>(), QrProtocol.responseSessionCookies("api.qishui.com", listOf("sessionid=abc; Domain=example.org")))
        assertEquals(emptyMap<String, String>(), QrProtocol.responseSessionCookies("api.qishui.com", listOf("sessionid=abc; Max-Age=0")))
    }

    @Test fun redirectSessionRequiresTrustedHostAndSafeCookieValue() {
        assertEquals("abc123", QrProtocol.redirectSession(URI("https://api.qishui.com/callback?sessionid=abc123")))
        assertEquals(null, QrProtocol.redirectSession(URI("https://example.org/callback?sessionid=abc123")))
        assertEquals(null, QrProtocol.redirectSession(URI("https://api.qishui.com/callback?sessionid=abc%3Bother%3Dvalue")))
        assertEquals(null, QrProtocol.redirectSession(URI("https://api.qishui.com/callback?sessionid=abc%0Adef")))
    }

    @Test fun confirmedStateWinsOverTransientErrors() {
        assertEquals(QrResponse.CONFIRMED, QrProtocol.classify("3", 7, false, false))
        assertEquals(QrResponse.CONFIRMED, QrProtocol.classify("", 2046, true, false))
        assertEquals(QrResponse.CONFIRMED, QrProtocol.classify("", 2, false, true))
    }

    @Test fun scannedExpiredAndLimitedAreDistinct() {
        assertEquals(QrResponse.SCANNED, QrProtocol.classify("2", 0, false, false))
        assertEquals(QrResponse.EXPIRED, QrProtocol.classify("expired", 0, false, false))
        assertEquals(QrResponse.LIMITED, QrProtocol.classify("2", 7, false, false))
        assertEquals(QrResponse.VERIFY, QrProtocol.classify("2", 2046, false, false))
        assertEquals(QrResponse.ERROR, QrProtocol.classify("", 42, false, false))
    }
}
