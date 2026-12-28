package com.v2ray.ang.handler

import java.security.MessageDigest

/**
 * Authorization policy for Tasker/Locale automation callbacks.
 *
 * New tasks carry a per-install token created through the trusted Tasker edit flow.
 * Legacy tasks without a token are accepted only on API 34+ when Android reports a
 * whitelisted Tasker/Locale sender package. A present but incorrect token never falls
 * back to the legacy check.
 */
object TaskerAuth {

    private val TRUSTED_TASKER_PACKAGES = setOf(
        "com.twofortyfouram.locale",
        "net.dinglisch.android.taskerm",
        "net.dinglisch.android.tasker",
        "net.dinglisch.android.taskercupcake"
    )

    internal const val LEGACY_SENDER_MIN_API = 34

    fun isTrustedTaskerPackage(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        return packageName.trim() in TRUSTED_TASKER_PACKAGES
    }

    fun constantTimeEquals(provided: String?, expected: String?): Boolean {
        if (provided == null || expected == null) return false
        return MessageDigest.isEqual(
            provided.toByteArray(Charsets.UTF_8),
            expected.toByteArray(Charsets.UTF_8)
        )
    }

    fun isAuthorized(
        providedToken: String?,
        expectedToken: String?,
        senderPackage: String?,
        sdkInt: Int
    ): Boolean {
        if (providedToken != null) {
            return providedToken.isNotEmpty() &&
                !expectedToken.isNullOrEmpty() &&
                constantTimeEquals(providedToken, expectedToken)
        }
        if (sdkInt < LEGACY_SENDER_MIN_API) return false
        return isTrustedTaskerPackage(senderPackage)
    }
}
