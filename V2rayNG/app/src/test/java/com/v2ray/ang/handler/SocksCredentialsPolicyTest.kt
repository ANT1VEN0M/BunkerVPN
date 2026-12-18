package com.v2ray.ang.handler

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SocksCredentialsPolicyTest {
    @Test
    fun completeCredentialsArePreserved() {
        assertTrue(hasCompleteSocksCredentials("bunker-user", "strong-password"))
    }

    @Test
    fun missingUsernameRequiresRegeneration() {
        assertFalse(hasCompleteSocksCredentials(null, "strong-password"))
        assertFalse(hasCompleteSocksCredentials("", "strong-password"))
        assertFalse(hasCompleteSocksCredentials("   ", "strong-password"))
    }

    @Test
    fun missingPasswordRequiresRegeneration() {
        assertFalse(hasCompleteSocksCredentials("bunker-user", null))
        assertFalse(hasCompleteSocksCredentials("bunker-user", ""))
        assertFalse(hasCompleteSocksCredentials("bunker-user", "   "))
    }

    @Test
    fun generatedCredentialsAreCompleteAndUnique() {
        val first = generateSocksCredentials()
        val second = generateSocksCredentials()
        assertTrue(hasCompleteSocksCredentials(first.first, first.second))
        assertTrue(first.first.startsWith("bunker-"))
        assertTrue(first != second)
    }
}
