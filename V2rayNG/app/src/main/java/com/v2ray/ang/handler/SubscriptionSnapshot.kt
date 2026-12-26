package com.v2ray.ang.handler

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
) {
    fun validate(expectedSubscriptionId: String): Boolean {
        if (schemaVersion != CURRENT_SCHEMA_VERSION) return false
        if (subscriptionId.isBlank() || subscriptionId != expectedSubscriptionId) return false
        if (createdAtMillis <= 0L || serverGuids.size != profiles.size) return false
        if (serverGuids.any(String::isBlank) || serverGuids.distinct().size != serverGuids.size) return false
        if (profiles.map { it.guid } != serverGuids) return false
        if (profiles.any { it.guid.isBlank() || it.profileJson.isBlank() }) return false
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
