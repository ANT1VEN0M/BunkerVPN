package com.v2ray.ang.handler

import com.google.gson.GsonBuilder
import java.nio.charset.StandardCharsets

/**
 * Converts snapshot models to bounded JSON bytes before encryption and validates every
 * decoded snapshot before any caller is allowed to restore it.
 */
internal object SubscriptionSnapshotCodec {
    private val gson = GsonBuilder().disableHtmlEscaping().create()

    fun serialize(snapshot: SubscriptionSnapshot): ByteArray {
        require(snapshot.validate(snapshot.subscriptionId)) { "Snapshot model is invalid" }
        val bytes = gson.toJson(snapshot).toByteArray(StandardCharsets.UTF_8)
        require(bytes.isNotEmpty() && bytes.size <= SubscriptionSnapshotCipher.MAX_PLAINTEXT_BYTES) {
            "Snapshot payload exceeds the configured size limit"
        }
        return bytes
    }

    fun deserialize(plaintext: ByteArray, expectedSubscriptionId: String): SubscriptionSnapshot? {
        if (expectedSubscriptionId.isBlank()) return null
        if (plaintext.isEmpty() || plaintext.size > SubscriptionSnapshotCipher.MAX_PLAINTEXT_BYTES) return null
        val snapshot = runCatching {
            gson.fromJson(String(plaintext, StandardCharsets.UTF_8), SubscriptionSnapshot::class.java)
        }.getOrNull() ?: return null
        return snapshot.takeIf { it.validate(expectedSubscriptionId) }
    }
}
