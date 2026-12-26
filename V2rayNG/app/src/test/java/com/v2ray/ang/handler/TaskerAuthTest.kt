package com.v2ray.ang.handler

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TaskerAuthTest {

    @Test
    fun trustedTaskerPackagesAreRecognized() {
        listOf(
            "com.twofortyfouram.locale",
            "net.dinglisch.android.taskerm",
            "net.dinglisch.android.tasker",
            "net.dinglisch.android.taskercupcake"
        ).forEach { assertTrue(TaskerAuth.isTrustedTaskerPackage(it), it) }
    }

    @Test
    fun untrustedOrMissingPackagesAreRejected() {
        listOf(null, "", "   ", "com.example.other", "com.twofortyfouram.locale.evil").forEach {
            assertFalse(TaskerAuth.isTrustedTaskerPackage(it), it.toString())
        }
    }

    @Test
    fun matchingTokenAuthorizesOnAnyApiLevelAndHostPackage() {
        assertTrue(TaskerAuth.isAuthorized("secret-token", "secret-token", null, 24))
        assertTrue(TaskerAuth.isAuthorized("secret-token", "secret-token", "com.example.other", 37))
    }

    @Test
    fun wrongOrEmptyTokenNeverFallsBackToLegacySenderCheck() {
        assertFalse(TaskerAuth.isAuthorized("wrong", "secret-token", "net.dinglisch.android.taskerm", 34))
        assertFalse(TaskerAuth.isAuthorized("", "secret-token", "net.dinglisch.android.taskerm", 34))
        assertFalse(TaskerAuth.isAuthorized("secret-token", null, "net.dinglisch.android.taskerm", 34))
        assertFalse(TaskerAuth.isAuthorized("secret-token", "", "net.dinglisch.android.taskerm", 34))
    }

    @Test
    fun legacyWithoutTokenIsAllowedOnlyFromTrustedSenderOnApi34Plus() {
        assertTrue(TaskerAuth.isAuthorized(null, null, "net.dinglisch.android.taskerm", 34))
        assertTrue(TaskerAuth.isAuthorized(null, "unused-token", "com.twofortyfouram.locale", 37))
        assertFalse(TaskerAuth.isAuthorized(null, null, "net.dinglisch.android.taskerm", 33))
        assertFalse(TaskerAuth.isAuthorized(null, null, "net.dinglisch.android.taskerm", 24))
        assertFalse(TaskerAuth.isAuthorized(null, null, "com.example.other", 34))
        assertFalse(TaskerAuth.isAuthorized(null, null, null, 34))
    }

    @Test
    fun constantTimeCompareRejectsMissingValues() {
        assertFalse(TaskerAuth.constantTimeEquals(null, "token"))
        assertFalse(TaskerAuth.constantTimeEquals("token", null))
        assertFalse(TaskerAuth.constantTimeEquals("", "token"))
        assertFalse(TaskerAuth.constantTimeEquals("token", "Token"))
        assertTrue(TaskerAuth.constantTimeEquals("token", "token"))
    }
}
