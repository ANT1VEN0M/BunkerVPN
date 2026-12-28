package com.v2ray.ang.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class LogUtilRedactUrlTest {

    @Test
    fun redactsCredentialsPathQueryAndFragment() {
        val redacted = LogUtil.redactUrl("https://user:secret@example.com:8443/sub/path?token=abc#frag")

        assertEquals("https://example.com:8443", redacted)
        assertFalse(redacted.contains("user"))
        assertFalse(redacted.contains("secret"))
        assertFalse(redacted.contains("token"))
        assertFalse(redacted.contains("sub"))
    }

    @Test
    fun keepsSchemeHostAndExplicitPort() {
        assertEquals("http://example.com", LogUtil.redactUrl("http://example.com/sub?token=1"))
        assertEquals("https://example.com:9443", LogUtil.redactUrl("https://example.com:9443"))
        assertEquals("vmess://host:443", LogUtil.redactUrl("vmess://user@host:443?path=%2Fsecret#x"))
    }

    @Test
    fun handlesBlankAndMalformedValues() {
        assertEquals("<empty>", LogUtil.redactUrl(null))
        assertEquals("<empty>", LogUtil.redactUrl("   "))
        assertEquals("[redacted-url]", LogUtil.redactUrl("not a url"))
        assertEquals("[redacted-url]", LogUtil.redactUrl("http://[broken"))
    }

    @Test
    fun neverReturnsUserInfoOrPathForOpaqueUri() {
        val redacted = LogUtil.redactUrl("mailto:user@example.com?token=secret")

        assertFalse(redacted.contains("user"))
        assertFalse(redacted.contains("secret"))
        assertFalse(redacted.contains("token"))
    }
}
