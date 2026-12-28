package com.v2ray.ang.handler

import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.extension.isGroupType

internal object ProfileReplacement {

    /** A blank suffix is a malformed ownership index; callers must fail closed. */
    fun hasEmptyServerIndexId(keys: Collection<String>, prefix: String): Boolean =
        keys.any { it.startsWith(prefix) && it.removePrefix(prefix).isBlank() }

    /** Any pending per-subscription deletion journal makes orphan cleanup unsafe. */
    fun hasPendingSubscriptionCleanup(keys: Collection<String>, prefix: String): Boolean =
        keys.any { it.startsWith(prefix) }

    /** Server indexes must contain unique, non-blank GUIDs; an empty list is valid. */
    fun isValidServerIndex(serverIds: List<String>): Boolean =
        serverIds.none { it.isBlank() } && serverIds.distinct().size == serverIds.size

    /** Reordering may change positions, but must never add or drop profile ownership. */
    fun hasSameServerIndexMembers(current: List<String>, candidate: List<String>): Boolean =
        isValidServerIndex(current) &&
            isValidServerIndex(candidate) &&
            current.size == candidate.size &&
            current.toSet() == candidate.toSet()

    /**
     * Reads an existing subscription index without treating a corrupt index as an empty list.
     * A missing key is a new subscription; a present but unreadable key must fail closed.
     */
    fun decodeExistingServerIndex(indexExists: Boolean, rawJson: String?): List<String>? {
        if (!indexExists) return emptyList()
        if (rawJson.isNullOrBlank()) return null

        val parsed = runCatching {
            com.google.gson.JsonParser.parseString(rawJson)
        }.getOrNull() ?: return null
        if (!parsed.isJsonArray) return null

        val decoded = mutableListOf<String>()
        for (element in parsed.asJsonArray) {
            if (!element.isJsonPrimitive || !element.asJsonPrimitive.isString) return null
            decoded.add(element.asString)
        }
        if (!isValidServerIndex(decoded)) return null
        return decoded
    }

    /**
     * Legacy migration may publish only when the index key is absent and no per-sub
     * completion marker exists. Even an existing empty index is treated as intentional.
     */
    fun shouldPublishLegacyServerIndex(
        indexExists: Boolean,
        existingIndex: List<String>?,
        migrationCompleted: Boolean,
    ): Boolean = !migrationCompleted && !indexExists && existingIndex != null && existingIndex.isEmpty()

    /**
     * An interrupted restore is bound to the exact slot and generation in its marker.
     * If that pinned snapshot is unavailable, selecting the newest slot is unsafe: it may
     * be the reverse snapshot captured from the pre-restore state. Keep the marker and abort.
     */
    fun shouldAbortRestoreWhenPinnedSnapshotMissing(
        hasPendingRestoreMarker: Boolean,
        pinnedSnapshotAvailable: Boolean,
    ): Boolean = hasPendingRestoreMarker && !pinnedSnapshotAvailable

    /** A marker key is pending even when its value cannot be decoded. */
    fun hasPendingRestore(hasMarkerKey: Boolean): Boolean = hasMarkerKey

    /** A present journal flag is trusted only when its stored boolean decodes to true. */
    fun isCorruptJournalFlag(flagExists: Boolean, decodedTrue: Boolean): Boolean =
        flagExists && !decodedTrue

    /** Whether the subscription index needs publication based on its pre-write state. */
    fun shouldPublishSubscriptionIndex(indexExists: Boolean, subscriptionAlreadyListed: Boolean): Boolean =
        !indexExists || !subscriptionAlreadyListed

    /** A subscription deletion is resumed automatically only after its record is gone. */
    fun shouldResumeSubscriptionDeletion(cleanupMarkerExists: Boolean, subscriptionRecordExists: Boolean): Boolean =
        cleanupMarkerExists && !subscriptionRecordExists

    /** Only an explicit committed journal authorizes startup to finish a global destructive clear. */
    fun shouldResumeRemoveAll(markerExists: Boolean, markerValue: String?): Boolean =
        markerExists && markerValue == "COMMITTED"

    /** Every profile replacement path must stop while a restore transaction is pending. */
    fun shouldBlockProfileReplacement(hasPendingRestoreMarker: Boolean): Boolean =
        hasPendingRestoreMarker

    /**
     * A failed optional snapshot must block replacement when recovery is already pending.
     * Without a pending restore marker, snapshot storage failure remains non-fatal.
     */
    fun shouldAbortReplacementAfterSnapshotFailure(hasPendingRestoreMarker: Boolean): Boolean =
        hasPendingRestoreMarker

    /**
     * Finds the profile that should become selected after publishing a replacement batch.
     * The first profile becomes selected when the store has no current selection.
     */
    fun findSelectedReplacement(
        profiles: Map<String, ProfileItem>,
        currentSelection: String?,
        selectedProfile: ProfileItem?,
    ): String? {
        if (profiles.isEmpty()) return null
        if (currentSelection.isNullOrBlank()) return profiles.keys.first()
        if (selectedProfile == null) return null

        if (selectedProfile.remarks.isNotBlank()) {
            profiles.entries.firstOrNull { (_, candidate) ->
                isSameText(candidate.remarks, selectedProfile.remarks) &&
                        isSameText(candidate.server, selectedProfile.server) &&
                        isSameText(candidate.serverPort, selectedProfile.serverPort) &&
                        isSameText(candidate.password, selectedProfile.password)
            }?.key?.let { return it }

            profiles.entries.firstOrNull { (_, candidate) ->
                isSameText(candidate.remarks, selectedProfile.remarks)
            }?.key?.let { return it }
        }

        profiles.entries.firstOrNull { (_, candidate) ->
            isSameText(candidate.server, selectedProfile.server) &&
                    isSameText(candidate.serverPort, selectedProfile.serverPort) &&
                    isSameText(candidate.password, selectedProfile.password)
        }?.key?.let { return it }

        profiles.entries.firstOrNull { (_, candidate) ->
            isSameText(candidate.server, selectedProfile.server) &&
                    isSameText(candidate.serverPort, selectedProfile.serverPort)
        }?.key?.let { return it }

        profiles.entries.firstOrNull { (_, candidate) ->
            isSameText(candidate.server, selectedProfile.server)
        }?.key?.let { return it }

        return profiles.keys.firstOrNull()
    }

    /**
     * Finds replaced payloads that are safe to remove.
     *
     * A null cross-group reference set means that at least one raw group index could not
     * be read. In that case deletion fails closed.
     */
    fun findRemovablePayloads(
        replacedServers: Collection<String>,
        replacementServers: Set<String>,
        protectedServer: String?,
        serversReferencedByOtherGroups: Set<String>?,
        protectedServers: Set<String> = emptySet(),
    ): Set<String> {
        if (serversReferencedByOtherGroups == null) return emptySet()

        return replacedServers.filterTo(linkedSetOf()) { guid ->
            guid != protectedServer &&
                    guid !in protectedServers &&
                    guid !in replacementServers &&
                    guid !in serversReferencedByOtherGroups
        }
    }

    /**
     * Finds the replaced group profiles that stay in the replaced group index.
     *
     * Groups are kept so that groups created by hand survive a subscription update. A group
     * that the batch imports again (same type and remarks) is dropped: share links such as
     * v2rayn:// create it with a new GUID on every update, so keeping it would add a copy.
     */
    fun findKeptGroups(
        replacedProfiles: Map<String, ProfileItem?>,
        profiles: Collection<ProfileItem>,
    ): List<String> {
        val importedGroups = profiles
            .filter { it.configType.isGroupType() }
            .mapTo(hashSetOf()) { it.configType to it.remarks }

        return replacedProfiles.filter { (_, profile) ->
            profile != null &&
                    profile.configType.isGroupType() &&
                    (profile.configType to profile.remarks) !in importedGroups
        }.keys.toList()
    }

    /**
     * Snapshot restore must not rewrite payloads that are also indexed by another subscription.
     * Unknown ownership is treated as shared so recovery fails closed rather than corrupting
     * another subscription's profile data.
     */
    fun hasSharedOrUnknownSnapshotProfiles(
        snapshotServers: Collection<String>,
        serversInOtherSubscriptions: Set<String>?,
    ): Boolean {
        if (serversInOtherSubscriptions == null) return true
        return snapshotServers.any { it in serversInOtherSubscriptions }
    }

    /**
     * A snapshot may change the selected server only when the current selection is absent
     * or belongs to the subscription being restored. A selection from another subscription
     * must remain untouched.
     */
    fun shouldApplySnapshotSelection(
        currentSelection: String?,
        serversInOtherSubscriptions: Set<String>?,
    ): Boolean {
        if (currentSelection == null) return true
        // Unknown indexes mean ownership cannot be established safely; leave selection alone.
        if (serversInOtherSubscriptions == null) return false
        return currentSelection !in serversInOtherSubscriptions
    }

    /**
     * Rejects unusually small subscription replacements before any profile is written.
     *
     * Small subscriptions are left alone to avoid blocking legitimate one-to-few-node feeds.
     * The guard is only enabled for remote subscription refreshes, never manual imports.
     */
    fun shouldRejectSubscriptionShrink(
        oldCount: Int,
        newCount: Int,
        protectSubscriptionShrink: Boolean,
        isSingleCustomConfig: Boolean = false,
        hasUnreadableOldProfiles: Boolean = false,
    ): Boolean {
        if (!protectSubscriptionShrink) return false
        if (hasUnreadableOldProfiles) return true
        if (oldCount < 10 || isSingleCustomConfig) return false
        val minimumExpected = maxOf(3, (oldCount * 35 + 99) / 100)
        return newCount < minimumExpected
    }

    private fun isSameText(left: String?, right: String?): Boolean {
        if (left.isNullOrBlank() || right.isNullOrBlank()) return false
        return left.trim().equals(right.trim(), ignoreCase = true)
    }
}
