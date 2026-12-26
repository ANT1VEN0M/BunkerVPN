package com.v2ray.ang.handler

import com.google.gson.JsonParser

/**
 * Plaintext snapshot model. Instances must only exist in memory or inside the encrypted
 * snapshot codec; never persist this object as ordinary JSON.
 */
internal data class SubscriptionSnapshot(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val subscriptionId: String,
    val createdAtMillis: Long,
    val serverGuids: List<String>,
    val profiles: List<SubscriptionSnapshotProfile>,
    val selectedGuid: String?,
    val generation: Long = 1L,
) {
    fun validate(expectedSubscriptionId: String): Boolean {
        if (schemaVersion != CURRENT_SCHEMA_VERSION) return false
        if (subscriptionId.isBlank() || subscriptionId != expectedSubscriptionId) return false
        if (createdAtMillis <= 0L || generation <= 0L || serverGuids.isEmpty() || serverGuids.size != profiles.size) return false
        if (serverGuids.any(String::isBlank) || serverGuids.distinct().size != serverGuids.size) return false
        if (profiles.map { it.guid } != serverGuids) return false
        if (profiles.any { it.guid.isBlank() || it.profileJson.isBlank() }) return false
        if (profiles.any { profile ->
                !runCatching { JsonParser.parseString(profile.profileJson).isJsonObject }.getOrDefault(false)
            }
        ) return false
        if (profiles.any { profile ->
                profile.affiliationJson != null &&
                    !runCatching { JsonParser.parseString(profile.affiliationJson).isJsonObject }.getOrDefault(false)
            }
        ) return false
        if (selectedGuid != null && selectedGuid !in serverGuids) return false
        return true
    }

    companion object {
        const val CURRENT_SCHEMA_VERSION = 1
    }
}

internal data class SubscriptionSnapshotProfile(
    val guid: String,
    val profileJson: String,
    val rawConfig: String?,
    val affiliationJson: String?,
)

internal data class SubscriptionSnapshotPreview(
    val createdAtMillis: Long,
    val profileCount: Int,
)
