package com.v2ray.ang.handler

import android.content.Context
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import com.tencent.mmkv.MMKV
import com.tencent.mmkv.MMKVHandler
import com.tencent.mmkv.MMKVLogLevel
import com.tencent.mmkv.MMKVRecoverStrategic
import com.v2ray.ang.AppConfig.DEFAULT_SUBSCRIPTION_ID
import com.v2ray.ang.AppConfig.PREF_IS_BOOTED
import com.v2ray.ang.AppConfig.PREF_ROUTING_RULESET
import com.v2ray.ang.AppConfig.TAG
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.dto.entities.AssetUrlCache
import com.v2ray.ang.dto.entities.AssetUrlItem
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.dto.entities.RulesetItem
import com.v2ray.ang.dto.entities.ServerAffiliationInfo
import com.v2ray.ang.dto.entities.SubscriptionCache
import com.v2ray.ang.dto.entities.SubscriptionItem
import com.v2ray.ang.dto.entities.WebDavConfig
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.extension.isGroupType
import com.v2ray.ang.util.JsonUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop

internal class ProfileStorageException(message: String) : IllegalStateException(message)

object MmkvManager {

    //region private

    private const val ID_MAIN = "MAIN"
    private const val ID_PROFILE_FULL_CONFIG = "PROFILE_FULL_CONFIG"
    private const val ID_SERVER_RAW = "SERVER_RAW"
    private const val ID_SERVER_AFF = "SERVER_AFF"
    private const val ID_SUB = "SUB"
    private const val ID_ASSET = "ASSET"
    private const val ID_SETTING = "SETTING"
    private const val ID_SUBSCRIPTION_SNAPSHOT = "BUNKER_SUBSCRIPTION_SNAPSHOTS"
    private const val KEY_SELECTED_SERVER = "SELECTED_SERVER"
    private const val KEY_ANG_CONFIGS = "ANG_CONFIGS"
    private const val KEY_SUB_SERVER_PREFIX = "SUB_SERVERS_"
    private const val KEY_SUB_IDS = "SUB_IDS"
    private const val KEY_SUBSCRIPTION_RESTORE_PREFIX = "BUNKER_SNAPSHOT_RESTORE_"
    private const val KEY_SUBSCRIPTION_SNAPSHOT_CLEANUP_PREFIX = "BUNKER_SNAPSHOT_CLEANUP_"
    private const val KEY_REMOVE_ALL_PENDING = "BUNKER_REMOVE_ALL_PENDING"
    private const val KEY_REMOVE_ALL_INDEX_BACKUP_PREFIX = "BUNKER_REMOVE_ALL_INDEX_"
    private const val KEY_REMOVE_ALL_INDEX_BACKUP_MANIFEST = "BUNKER_REMOVE_ALL_MANIFEST"
    private const val KEY_LEGACY_SERVER_INDEX_MIGRATED_PREFIX = "LEGACY_SERVER_INDEX_MIGRATED_"
    private const val KEY_WEBDAV_CONFIG = "WEBDAV_CONFIG"

    private val recoveryHandler = object : MMKVHandler {
        override fun onMMKVCRCCheckFail(mmapID: String) =
            recoverFromStorageError(mmapID, "CRC check")

        override fun onMMKVFileLengthError(mmapID: String) =
            recoverFromStorageError(mmapID, "file length check")

        override fun wantLogRedirecting(): Boolean = false

        override fun mmkvLog(
            level: MMKVLogLevel,
            file: String,
            line: Int,
            function: String,
            message: String
        ) = Unit
    }

    private val mainStorage by lazy { MMKV.mmkvWithID(ID_MAIN, MMKV.MULTI_PROCESS_MODE) }
    private val profileFullStorage by lazy { MMKV.mmkvWithID(ID_PROFILE_FULL_CONFIG, MMKV.MULTI_PROCESS_MODE) }
    private val serverRawStorage by lazy { MMKV.mmkvWithID(ID_SERVER_RAW, MMKV.MULTI_PROCESS_MODE) }
    private val serverAffStorage by lazy { MMKV.mmkvWithID(ID_SERVER_AFF, MMKV.MULTI_PROCESS_MODE) }
    private val subStorage by lazy { MMKV.mmkvWithID(ID_SUB, MMKV.MULTI_PROCESS_MODE) }
    private val assetStorage by lazy { MMKV.mmkvWithID(ID_ASSET, MMKV.MULTI_PROCESS_MODE) }
    private val settingsStorage by lazy { MMKV.mmkvWithID(ID_SETTING, MMKV.MULTI_PROCESS_MODE) }
    private val subscriptionSnapshotStorage by lazy {
        MMKV.mmkvWithID(ID_SUBSCRIPTION_SNAPSHOT, MMKV.MULTI_PROCESS_MODE)
    }
    private val subscriptionSnapshotRepository by lazy {
        SubscriptionSnapshotRepository(
            store = MmkvSnapshotBlobStore(subscriptionSnapshotStorage),
            cipher = SubscriptionSnapshotCipher(AndroidKeystoreSnapshotKeyProvider(subscriptionSnapshotStorage)),
        )
    }

    private inline fun <T> withProfileIndexLock(block: () -> T): T {
        return synchronized(mainStorage) {
            mainStorage.lock()
            try {
                block()
            } finally {
                mainStorage.unlock()
            }
        }
    }

    /** MMKV remove() has no success result; verify marker deletion before releasing a barrier. */
    private fun removeMainKeyAndVerify(key: String, description: String) {
        mainStorage.remove(key)
        if (mainStorage.containsKey(key)) {
            throw ProfileStorageException("Could not remove $description")
        }
    }

    /**
     * Checks whether a legacy subscription has persisted state before attempting destructive
     * cleanup during startup. A malformed global subscription list is treated as unknown, not
     * as proof that every legacy subscription exists.
     */
    fun hasSubscriptionArtifacts(subscriptionId: String): Boolean = withProfileIndexLock {
        val normalizedId = getSubscriptionId(subscriptionId)
        val listed = mainStorage.decodeString(KEY_SUB_IDS)?.let { raw ->
            JsonUtil.fromJsonSafe(raw, Array<String>::class.java)?.contains(normalizedId) == true
        } ?: false
        val indexKey = serverListKey(normalizedId)
        val hasServerProfiles = if (!mainStorage.containsKey(indexKey)) {
            false
        } else {
            // removeSubscription currently leaves an empty index after committing deletion.
            // Treat a valid empty index as no artifact, but keep corrupt indexes visible so
            // startup cleanup can log and retry safely instead of silently ignoring them.
            val decoded = ProfileReplacement.decodeExistingServerIndex(
                indexExists = true,
                rawJson = mainStorage.decodeString(indexKey),
            )
            decoded == null || decoded.isNotEmpty()
        }
        listed ||
            hasServerProfiles ||
            subStorage.containsKey(normalizedId) ||
            mainStorage.containsKey(snapshotRestoreMarkerKey(normalizedId)) ||
            subscriptionSnapshotRepository.hasAny(normalizedId)
    }

    fun hasPendingSnapshotRestore(subscriptionId: String): Boolean = withProfileIndexLock {
        hasPendingSnapshotRestoreMarkerLocked(subscriptionId)
    }

    fun getPendingSnapshotRestoreIds(): Set<String> = withProfileIndexLock {
        val keys = mainStorage.allKeys()
            ?: throw ProfileStorageException("Cannot enumerate snapshot recovery markers")
        keys.asSequence()
            .filter {
                it.startsWith(KEY_SUBSCRIPTION_RESTORE_PREFIX) &&
                    !it.endsWith("_BACKUP_READY") && !it.endsWith("_APPLIED")
            }
            .map { it.removePrefix(KEY_SUBSCRIPTION_RESTORE_PREFIX) }
            .filter { it.isNotBlank() }
            .toSet()
    }

    fun hasPendingRemoveAll(): Boolean = withProfileIndexLock {
        mainStorage.containsKey(KEY_REMOVE_ALL_PENDING)
    }

    /** Pending subscription-deletion journals, including orphaned subscription IDs. */
    fun getPendingSnapshotCleanupIds(): Set<String> = withProfileIndexLock {
        val keys = mainStorage.allKeys()
            ?: throw ProfileStorageException("Cannot enumerate subscription cleanup journals")
        keys.asSequence()
            .filter { it.startsWith(KEY_SUBSCRIPTION_SNAPSHOT_CLEANUP_PREFIX) }
            .map { it.removePrefix(KEY_SUBSCRIPTION_SNAPSHOT_CLEANUP_PREFIX) }
            .filter { it.isNotBlank() }
            .toSet()
    }

    data class PendingSnapshotCleanupState(
        val subscriptionIds: Set<String>,
        val hasMalformedMarker: Boolean,
    )

    /** Read both cleanup-journal views atomically under the shared profile-index lock. */
    fun getPendingSnapshotCleanupState(): PendingSnapshotCleanupState = withProfileIndexLock {
        val keys = mainStorage.allKeys()
            ?: throw ProfileStorageException("Cannot enumerate subscription cleanup journals")
        val matching = keys.filter { it.startsWith(KEY_SUBSCRIPTION_SNAPSHOT_CLEANUP_PREFIX) }
        PendingSnapshotCleanupState(
            subscriptionIds = matching
                .map { it.removePrefix(KEY_SUBSCRIPTION_SNAPSHOT_CLEANUP_PREFIX) }
                .filter { it.isNotBlank() }
                .toSet(),
            hasMalformedMarker = matching.any {
                it.removePrefix(KEY_SUBSCRIPTION_SNAPSHOT_CLEANUP_PREFIX).isBlank()
            },
        )
    }

    /** A cleanup marker without an ID is malformed and cannot be retried automatically. */
    fun hasMalformedSnapshotCleanupMarker(): Boolean =
        getPendingSnapshotCleanupState().hasMalformedMarker

    /**
     * Removes only cleanup journals whose suffix is blank after explicit user confirmation.
     * Each exact key is verified independently; journals with non-blank IDs are untouched.
     */
    fun discardMalformedSnapshotCleanupMarker(): Boolean = withProfileIndexLock {
        val keys = mainStorage.allKeys()
            ?: throw ProfileStorageException("Cannot enumerate subscription cleanup journals")
        val malformedKeys = keys.filter { key ->
            key.startsWith(KEY_SUBSCRIPTION_SNAPSHOT_CLEANUP_PREFIX) &&
                key.removePrefix(KEY_SUBSCRIPTION_SNAPSHOT_CLEANUP_PREFIX).isBlank()
        }
        if (malformedKeys.isEmpty()) return@withProfileIndexLock false
        malformedKeys.forEach { key ->
            removeMainKeyAndVerify(key, "malformed subscription cleanup marker")
        }
        true
    }

    /** Safe, non-secret state label for the recovery UI. */
    fun getPendingRemoveAllRecoveryState(): String? = withProfileIndexLock {
        if (!mainStorage.containsKey(KEY_REMOVE_ALL_PENDING)) return@withProfileIndexLock null
        when (mainStorage.decodeString(KEY_REMOVE_ALL_PENDING)) {
            "PREPARED" -> "PREPARED"
            "COMMITTED" -> "COMMITTED"
            null -> "UNREADABLE"
            else -> "UNKNOWN"
        }
    }

    /** Retries only an already-pending transaction; it must never start a fresh remove-all. */
    fun retryPendingRemoveAllRecovery(): Boolean = runCatching {
        removeAllServer(recoveryOnly = true)
        true
    }.onFailure { error ->
        Log.e(TAG, "Pending remove-all recovery could not be completed", error)
    }.getOrDefault(false)

    /**
     * Explicit last-resort recovery for a damaged remove-all journal.
     *
     * This is intentionally destructive: it completes the user's original "remove all
     * profiles" request without relying on possibly corrupt indexes/backups. Subscription
     * records and their URLs are retained. The pending marker is removed last, so any
     * interruption remains retryable and continues to block profile mutations.
     */
    fun forceCompletePendingRemoveAllRecovery(): Boolean = runCatching {
        withProfileIndexLock {
            if (!mainStorage.containsKey(KEY_REMOVE_ALL_PENDING)) {
                throw ProfileStorageException("No pending remove-all transaction exists")
            }
            val keys = mainStorage.allKeys()
                ?: throw ProfileStorageException("Cannot enumerate storage keys for emergency recovery")

            // An emergency wipe is an explicit user-authorized destructive decision.
            // Publish COMMITTED before touching any payload store so a process death can
            // never make startup interpret the partially wiped state as PREPARED and restore
            // indexes that now point to deleted payloads.
            requireStorageWrite(
                mainStorage.encode(KEY_REMOVE_ALL_PENDING, "COMMITTED"),
                "Failed to commit emergency remove-all intent",
            )
            if (mainStorage.decodeString(KEY_REMOVE_ALL_PENDING) != "COMMITTED") {
                throw ProfileStorageException("Emergency remove-all COMMITTED marker read-back failed")
            }

            // Complete the destructive intent idempotently. Never remove the journal until
            // every payload store and every profile index/cleanup marker has been verified.
            profileFullStorage.clearAll()
            serverAffStorage.clearAll()
            serverRawStorage.clearAll()
            subscriptionSnapshotStorage.clearAll()
            if (profileFullStorage.allKeys()?.isNotEmpty() != false ||
                serverAffStorage.allKeys()?.isNotEmpty() != false ||
                serverRawStorage.allKeys()?.isNotEmpty() != false ||
                subscriptionSnapshotStorage.allKeys()?.isNotEmpty() != false
            ) {
                throw ProfileStorageException("Emergency recovery could not verify payload cleanup")
            }

            removeMainKeyAndVerify(KEY_SELECTED_SERVER, "selected profile")
            keys.filter { key ->
                key.startsWith(KEY_SUB_SERVER_PREFIX) ||
                    key.startsWith(KEY_SUBSCRIPTION_RESTORE_PREFIX) ||
                    key.startsWith(KEY_SUBSCRIPTION_SNAPSHOT_CLEANUP_PREFIX) ||
                    key.startsWith(KEY_LEGACY_SERVER_INDEX_MIGRATED_PREFIX) ||
                    key.startsWith(KEY_REMOVE_ALL_INDEX_BACKUP_PREFIX) ||
                    key == KEY_REMOVE_ALL_INDEX_BACKUP_MANIFEST ||
                    key == KEY_ANG_CONFIGS
            }.distinct().forEach { key ->
                removeMainKeyAndVerify(key, "recovery metadata $key")
            }

            val remainingKeys = mainStorage.allKeys()
                ?: throw ProfileStorageException("Cannot verify emergency recovery metadata cleanup")
            if (remainingKeys.any { key ->
                    key.startsWith(KEY_SUB_SERVER_PREFIX) ||
                        key.startsWith(KEY_SUBSCRIPTION_RESTORE_PREFIX) ||
                        key.startsWith(KEY_SUBSCRIPTION_SNAPSHOT_CLEANUP_PREFIX) ||
                        key.startsWith(KEY_LEGACY_SERVER_INDEX_MIGRATED_PREFIX) ||
                        key.startsWith(KEY_REMOVE_ALL_INDEX_BACKUP_PREFIX) ||
                        key == KEY_REMOVE_ALL_INDEX_BACKUP_MANIFEST ||
                        key == KEY_ANG_CONFIGS ||
                        key == KEY_SELECTED_SERVER
                }
            ) {
                throw ProfileStorageException("Emergency recovery left profile metadata behind")
            }

            // Keep subscription definitions (SUB_IDS and SUB) intact. Remove the global
            // barrier only after all profile payloads and indexes have been verified empty.
            removeMainKeyAndVerify(KEY_REMOVE_ALL_PENDING, "remove-all recovery marker")
        }
        true
    }.onFailure { error ->
        Log.e(TAG, "Emergency remove-all recovery failed; barrier remains active", error)
    }.getOrDefault(false)

    /**
     * Retries snapshot cleanup left behind by a process death or a failed subscription delete.
     * A restore marker is retained until both encrypted slots have been removed successfully.
     */
    fun cleanupOrphanedSubscriptionSnapshots(): Int {
        // A process may die after the indexes are cleared but before the global payload stores
        // are wiped. Resume the explicit remove-all operation before processing per-subscription
        // snapshot markers; key presence is fail-closed even if its value is unreadable.
        val removeAllState = withProfileIndexLock {
            val present = mainStorage.containsKey(KEY_REMOVE_ALL_PENDING)
            present to if (present) mainStorage.decodeString(KEY_REMOVE_ALL_PENDING) else null
        }
        if (ProfileReplacement.shouldResumeRemoveAll(removeAllState.first, removeAllState.second)) {
            try {
                removeAllServer(recoveryOnly = true)
            } catch (error: Throwable) {
                Log.w(TAG, "Committed remove-all remains pending; cleanup is deferred", error)
                return 0
            }
        } else if (removeAllState.first) {
            if (removeAllState.second == "PREPARED") {
                // PREPARED means indexes may be partially cleared, but payload deletion was
                // never committed. removeAllServer() restores the durable index backups.
                try {
                    removeAllServer(recoveryOnly = true)
                } catch (error: Throwable) {
                    Log.w(TAG, "Prepared remove-all rollback remains pending", error)
                    return 0
                }
            } else {
                // Unknown or unreadable markers are barriers, never delete authorization.
                Log.w(TAG, "Uncommitted or unreadable remove-all marker found; automatic destructive retry is blocked")
                return 0
            }
        }
        // Snapshot-restore markers describe a restore transaction, not a deletion. Only the
        // dedicated cleanup marker is a durable deletion intent and must resume removeSubscription.
        val pending = withProfileIndexLock {
            val keys = mainStorage.allKeys()
                ?: throw ProfileStorageException("Cannot enumerate pending snapshot cleanup markers")
            val deletionIds = keys
                .filter { it.startsWith(KEY_SUBSCRIPTION_SNAPSHOT_CLEANUP_PREFIX) }
                .map { it.removePrefix(KEY_SUBSCRIPTION_SNAPSHOT_CLEANUP_PREFIX) }
                .filter { it.isNotBlank() }
                .distinct()
            val listedSubscriptionIds = ProfileReplacement.decodeExistingServerIndex(
                indexExists = mainStorage.containsKey(KEY_SUB_IDS),
                rawJson = mainStorage.decodeString(KEY_SUB_IDS),
            )
            // A damaged global subscription index must not prevent independent deletion
            // journals from being retried. It only disables orphan-restore auto-classification.
            val restoreOnlyIds = if (listedSubscriptionIds == null) {
                emptyList()
            } else keys
                .filter {
                    it.startsWith(KEY_SUBSCRIPTION_RESTORE_PREFIX) &&
                        !it.endsWith("_BACKUP_READY") && !it.endsWith("_APPLIED")
                }
                .map { it.removePrefix(KEY_SUBSCRIPTION_RESTORE_PREFIX) }
                .filter { it.isNotBlank() && it !in deletionIds }
                .distinct()
                .filter { id ->
                    if (subStorage.containsKey(id) || id in listedSubscriptionIds) {
                        false
                    } else {
                        val indexKey = serverListKey(id)
                        if (!mainStorage.containsKey(indexKey)) true
                        else {
                            val index = ProfileReplacement.decodeExistingServerIndex(
                                indexExists = true,
                                rawJson = mainStorage.decodeString(indexKey),
                            ) ?: throw ProfileStorageException("Cannot inspect orphan server index for $id")
                            index.isEmpty()
                        }
                    }
                }
            deletionIds to restoreOnlyIds
        }

        var cleaned = 0
        // Do not hold the profile-index lock here: removeSubscription acquires it itself.
        // Re-running the deletion path is idempotent and completes index, payload and snapshot
        // cleanup from whichever durable phase was reached before process death.
        pending.first.forEach { subscriptionId ->
            try {
                val recordStillExists = withProfileIndexLock { subStorage.containsKey(subscriptionId) }
                if (!ProfileReplacement.shouldResumeSubscriptionDeletion(
                        cleanupMarkerExists = true,
                        subscriptionRecordExists = recordStillExists,
                    )) {
                    // The marker is written before the first index mutation. If the record
                    // remains, the deletion did not reach its commit point: restore the original
                    // indexes from the journal instead of silently deleting the subscription.
                    withProfileIndexLock {
                        val markerKey = snapshotCleanupMarkerKey(subscriptionId)
                        val markerJson = mainStorage.decodeString(markerKey)
                        val originalServers = if (markerJson != null) {
                            ProfileReplacement.decodeExistingServerIndex(true, markerJson)
                                ?: throw ProfileStorageException("Cannot decode original server GUIDs from cleanup journal")
                        } else if (mainStorage.decodeBool(markerKey, false)) {
                            // Legacy markers only stored a boolean, not the original GUIDs.
                            // They can be rolled back only while the old non-empty index remains.
                            val legacyIndexKey = serverListKey(subscriptionId)
                            val legacyIndex = ProfileReplacement.decodeExistingServerIndex(
                                indexExists = mainStorage.containsKey(legacyIndexKey),
                                rawJson = mainStorage.decodeString(legacyIndexKey),
                            ) ?: throw ProfileStorageException("Cannot inspect legacy deletion index")
                            if (legacyIndex.isEmpty()) {
                                // Recover only from payloads that explicitly identify this
                                // subscription. Unknown/corrupt payloads abort and remain intact.
                                recoverLegacySubscriptionServerListLocked(subscriptionId)
                            } else legacyIndex
                        } else {
                            throw ProfileStorageException("Cannot roll back deletion with an unreadable cleanup journal")
                        }
                        val indexExists = mainStorage.containsKey(KEY_SUB_IDS)
                        val subscriptionIds = if (indexExists) {
                            ProfileReplacement.decodeExistingServerIndex(true, mainStorage.decodeString(KEY_SUB_IDS))
                                ?: throw ProfileStorageException("Cannot restore unreadable subscription index")
                        } else {
                            subStorage.allKeys()?.toList()
                                ?: throw ProfileStorageException("Cannot rebuild missing subscription index")
                        }
                        val restoredIds = if (subscriptionId in subscriptionIds) subscriptionIds
                            else subscriptionIds + subscriptionId
                        requireStorageWrite(
                            persistServerList(originalServers, subscriptionId),
                            "Failed to restore subscription server index after interrupted deletion",
                        )
                        requireStorageWrite(
                            mainStorage.encode(KEY_SUB_IDS, JsonUtil.toJson(restoredIds)),
                            "Failed to restore subscription ID after interrupted deletion",
                        )
                        val verifiedServers = ProfileReplacement.decodeExistingServerIndex(
                            true, mainStorage.decodeString(serverListKey(subscriptionId)),
                        )
                        val verifiedIds = ProfileReplacement.decodeExistingServerIndex(
                            true, mainStorage.decodeString(KEY_SUB_IDS),
                        )
                        if (verifiedServers != originalServers || verifiedIds != restoredIds ||
                            !subStorage.containsKey(subscriptionId)
                        ) {
                            throw ProfileStorageException("Interrupted subscription deletion rollback verification failed")
                        }
                        removeMainKeyAndVerify(markerKey, "subscription cleanup journal")
                    }
                } else {
                    removeSubscription(subscriptionId)
                }
                cleaned++
            } catch (error: Throwable) {
                Log.w(TAG, "Interrupted subscription deletion remains pending for $subscriptionId", error)
            }
        }

        // Older interrupted restore/deletion states may have a restore marker but no dedicated
        // deletion marker. If the subscription record is already absent, only discard its
        // encrypted snapshots and restore markers; never infer a deletion from a restore marker.
        pending.second.forEach { subscriptionId ->
            try {
                withProfileIndexLock {
                    if (subStorage.containsKey(subscriptionId)) return@withProfileIndexLock
                    val indexKey = serverListKey(subscriptionId)
                    if (mainStorage.containsKey(indexKey)) {
                        val index = ProfileReplacement.decodeExistingServerIndex(
                            indexExists = true,
                            rawJson = mainStorage.decodeString(indexKey),
                        ) ?: throw ProfileStorageException("Cannot inspect orphan server index for $subscriptionId")
                        if (index.isNotEmpty()) return@withProfileIndexLock
                        removeMainKeyAndVerify(indexKey, "orphan subscription server index")
                    }
                    subscriptionSnapshotRepository.delete(subscriptionId)
                    val restoreKey = snapshotRestoreMarkerKey(subscriptionId)
                    removeMainKeyAndVerify("${restoreKey}_BACKUP_READY", "orphan restore backup marker")
                    removeMainKeyAndVerify("${restoreKey}_APPLIED", "orphan restore applied marker")
                    removeMainKeyAndVerify(restoreKey, "orphan restore marker")
                    cleaned++
                }
            } catch (error: Throwable) {
                Log.w(TAG, "Orphan restore snapshot cleanup remains pending for $subscriptionId", error)
            }
        }
        return cleaned
    }

    /**
     * Explicitly abandons an interrupted restore after user confirmation. Both encrypted
     * snapshots are deleted before markers are cleared, so a failed deletion leaves the
     * recovery state visible and continues to block profile replacement.
     */
    fun discardPendingSnapshotRestore(subscriptionId: String): Boolean = withProfileIndexLock {
        val normalizedId = getSubscriptionId(subscriptionId)
        if (normalizedId == DEFAULT_SUBSCRIPTION_ID) return@withProfileIndexLock false
        if (mainStorage.containsKey(KEY_REMOVE_ALL_PENDING)) return@withProfileIndexLock false
        val markerKey = snapshotRestoreMarkerKey(normalizedId)
        if (!mainStorage.containsKey(markerKey)) return@withProfileIndexLock false

        if (mainStorage.containsKey(snapshotRestoreAppliedKey(normalizedId))) {
            // The user explicitly chose to discard recovery data. Even after an applied
            // restore, remove the reverse snapshot before releasing markers so the UI promise
            // ("delete both encrypted copies") remains true.
            try {
                subscriptionSnapshotRepository.delete(normalizedId)
            } catch (error: Throwable) {
                Log.e(TAG, "Could not discard applied restore snapshots; markers remain", error)
                return@withProfileIndexLock false
            }
            removeMainKeyAndVerify(snapshotRestoreBackupReadyKey(normalizedId), "snapshot backup-ready marker")
            removeMainKeyAndVerify(snapshotRestoreAppliedKey(normalizedId), "snapshot applied marker")
            removeMainKeyAndVerify(markerKey, "snapshot restore marker")
            return@withProfileIndexLock true
        }

        try {
            subscriptionSnapshotRepository.delete(normalizedId)
        } catch (error: Throwable) {
            Log.e(TAG, "Could not discard encrypted snapshots; restore markers remain", error)
            return@withProfileIndexLock false
        }
        removeMainKeyAndVerify(snapshotRestoreBackupReadyKey(normalizedId), "snapshot backup-ready marker")
        removeMainKeyAndVerify(snapshotRestoreAppliedKey(normalizedId), "snapshot applied marker")
        removeMainKeyAndVerify(markerKey, "snapshot restore marker")
        true
    }

    fun getLastGoodSnapshotPreview(subscriptionId: String): SubscriptionSnapshotPreview? =
        withProfileIndexLock {
            val normalizedId = getSubscriptionId(subscriptionId)
            if (normalizedId == DEFAULT_SUBSCRIPTION_ID || !subStorage.containsKey(normalizedId)) {
                return@withProfileIndexLock null
            }
            // While recovery is pending, the newest slot may be the reverse snapshot
            // of an interrupted restore, not the last-good state intended for preview.
            if (mainStorage.containsKey(KEY_REMOVE_ALL_PENDING) ||
                mainStorage.containsKey(snapshotRestoreMarkerKey(normalizedId))
            ) return@withProfileIndexLock null
            val snapshot = subscriptionSnapshotRepository.loadLatest(normalizedId)
                ?: return@withProfileIndexLock null
            SubscriptionSnapshotPreview(
                createdAtMillis = snapshot.createdAtMillis,
                profileCount = snapshot.serverGuids.size,
            )
        }

    /**
     * Manually restores the newest verified snapshot. The current state is first saved as
     * the other slot so the user can reverse the operation by invoking restore again.
     */
    fun restoreLastGoodSnapshot(subscriptionId: String): Boolean = runCatching {
        withProfileIndexLock {
            val normalizedId = getSubscriptionId(subscriptionId)
            if (normalizedId == DEFAULT_SUBSCRIPTION_ID || !subStorage.containsKey(normalizedId)) {
                return@withProfileIndexLock false
            }

            if (mainStorage.containsKey(KEY_REMOVE_ALL_PENDING)) {
                Log.w(TAG, "Snapshot restore is blocked while remove-all recovery is pending")
                return@withProfileIndexLock false
            }
            val restoreMarkerKey = snapshotRestoreMarkerKey(normalizedId)
            val backupReadyKey = snapshotRestoreBackupReadyKey(normalizedId)
            val appliedKey = snapshotRestoreAppliedKey(normalizedId)
            val markerExists = mainStorage.containsKey(restoreMarkerKey)
            val decodedMarker = if (markerExists) mainStorage.decodeString(restoreMarkerKey) else null
            val hasPendingRestoreMarker = ProfileReplacement.hasPendingRestore(markerExists)
            if (hasPendingRestoreMarker && decodedMarker == null) {
                Log.e(TAG, "Restore marker exists but is unreadable; refusing fallback restore")
                return@withProfileIndexLock false
            }
            var pendingRestore = decodedMarker
            // Presence alone is not enough: a malformed or unreadable boolean must never
            // authorize skipping the restore. Only an explicit true value is a commit signal.
            val appliedMarkerExists = mainStorage.containsKey(appliedKey)
            val restoreAlreadyApplied = appliedMarkerExists && mainStorage.decodeBool(appliedKey, false)
            if (ProfileReplacement.isCorruptJournalFlag(appliedMarkerExists, restoreAlreadyApplied)) {
                Log.e(TAG, "Restore applied marker exists but is not a readable true value; preserving recovery state")
                return@withProfileIndexLock false
            }

            // The applied marker is written only after every profile, index, selection and
            // cleanup mutation has completed. If it survives a process death, only marker
            // cleanup remains; do not re-run restore or overwrite the reverse snapshot.
            if (restoreAlreadyApplied) {
                removeMainKeyAndVerify(backupReadyKey, "snapshot backup-ready marker")
                removeMainKeyAndVerify(appliedKey, "snapshot applied marker")
                removeMainKeyAndVerify(restoreMarkerKey, "snapshot restore marker")
                return@withProfileIndexLock true
            }

            var snapshot = pendingRestore?.let { marker ->
                val parts = marker.split(':')
                val generation = parts.getOrNull(1)?.toLongOrNull()
                if (parts.size == 2 && generation != null) {
                    subscriptionSnapshotRepository.loadExact(normalizedId, parts[0], generation)
                } else null
            }
            if (ProfileReplacement.shouldAbortRestoreWhenPinnedSnapshotMissing(
                    hasPendingRestoreMarker = pendingRestore != null,
                    pinnedSnapshotAvailable = snapshot != null,
                )
            ) {
                // The exact target of an interrupted restore is unavailable. The other slot
                // may contain the reverse snapshot of the pre-restore state, not Last-Good.
                // Preserve all recovery markers and abort instead of guessing another target.
                Log.e(TAG, "Pinned snapshot generation is unavailable; preserving restore markers and aborting")
                return@withProfileIndexLock false
            }

            var targetMarker: String? = null
            var targetSlot: String? = null
            if (snapshot == null) {
                // A ready flag without its restore marker is residue from a crash during
                // successful cleanup; it must not suppress the next reverse snapshot.
                removeMainKeyAndVerify(backupReadyKey, "stale snapshot backup-ready marker")
                snapshot = subscriptionSnapshotRepository.loadLatest(normalizedId)
                    ?: return@withProfileIndexLock false
                targetSlot = subscriptionSnapshotRepository.loadLatestSlot(normalizedId)
                    ?: return@withProfileIndexLock false
                targetMarker = "$targetSlot:${snapshot.generation}"
            }
            if (!snapshot.validate(normalizedId)) return@withProfileIndexLock false

            val otherSubscriptionServers = decodeServersInOtherSubscriptions(normalizedId)
            if (ProfileReplacement.hasSharedOrUnknownSnapshotProfiles(snapshot.serverGuids, otherSubscriptionServers)) {
                Log.w(TAG, "Snapshot restore rejected because profile ownership is shared or unreadable")
                return@withProfileIndexLock false
            }

            // Fully decode and validate the target before changing either snapshot slot or marker.
            val decodedProfiles = linkedMapOf<String, ProfileItem>()
            for (entry in snapshot.profiles) {
                val profile = JsonUtil.fromJsonSafe(entry.profileJson, ProfileItem::class.java)
                    ?: return@withProfileIndexLock false
                if (profile.subscriptionId.isNotBlank() && profile.subscriptionId != normalizedId) {
                    Log.w(TAG, "Snapshot restore rejected a profile assigned to another subscription")
                    return@withProfileIndexLock false
                }
                decodedProfiles[entry.guid] = profile
            }
            if (decodedProfiles.keys.toList() != snapshot.serverGuids) return@withProfileIndexLock false

            val indexKey = serverListKey(normalizedId)
            val decodedCurrentServers = ProfileReplacement.decodeExistingServerIndex(
                indexExists = mainStorage.containsKey(indexKey),
                rawJson = mainStorage.decodeString(indexKey),
            )
            val currentServers = decodedCurrentServers.orEmpty()
            if (decodedCurrentServers == null) {
                Log.w(TAG, "Current subscription index is unreadable; restoring snapshot without pruning unknown payloads")
            }

            // Pin the original target BEFORE writing the reverse snapshot. A crash can therefore
            // never make the newly captured current state look like the last-good restore target.
            if (pendingRestore == null) {
                val marker = targetMarker ?: return@withProfileIndexLock false
                requireStorageWrite(
                    mainStorage.encode(restoreMarkerKey, marker),
                    "Failed to persist snapshot restore marker",
                )
                pendingRestore = marker
            }

            // A second marker records completion of the reverse snapshot. If the process dies
            // during capture, the next attempt retries it while the target slot remains pinned.
            val backupReadyMarkerExists = mainStorage.containsKey(backupReadyKey)
            val backupReady = backupReadyMarkerExists && mainStorage.decodeBool(backupReadyKey, false)
            if (ProfileReplacement.isCorruptJournalFlag(backupReadyMarkerExists, backupReady)) {
                Log.e(TAG, "Restore backup-ready marker exists but is not a readable true value; preserving recovery state")
                return@withProfileIndexLock false
            }
            if (!backupReady) {
                if (currentServers.isNotEmpty() && !saveSubscriptionSnapshot(normalizedId, currentServers)) {
                    Log.w(TAG, "Current state could not be secured; aborting snapshot restore")
                    return@withProfileIndexLock false
                }
                requireStorageWrite(
                    mainStorage.encode(backupReadyKey, true),
                    "Failed to persist snapshot restore backup state",
                )
            }

            // Write all payloads before publishing the restored index.
            for (entry in snapshot.profiles) {
                requireStorageWrite(profileFullStorage.encode(entry.guid, entry.profileJson), "Failed to restore profile payload")
                if (entry.rawConfig == null) serverRawStorage.remove(entry.guid)
                else requireStorageWrite(serverRawStorage.encode(entry.guid, entry.rawConfig), "Failed to restore raw profile payload")
                if (entry.affiliationJson == null) serverAffStorage.remove(entry.guid)
                else requireStorageWrite(serverAffStorage.encode(entry.guid, entry.affiliationJson), "Failed to restore profile affiliation")
            }
            requireStorageWrite(persistServerList(snapshot.serverGuids, normalizedId), "Failed to publish restored subscription index")

            val previousSelection = getSelectServer()
            if (ProfileReplacement.shouldApplySnapshotSelection(previousSelection, otherSubscriptionServers)) {
                if (snapshot.selectedGuid != null) {
                    requireStorageWrite(mainStorage.encode(KEY_SELECTED_SERVER, snapshot.selectedGuid), "Failed to restore selected profile")
                } else {
                    mainStorage.remove(KEY_SELECTED_SERVER)
                }
            }

            val referencedByOtherGroups = decodeServersReferencedByOtherGroups(normalizedId)
            val safeGroupReferences = if (otherSubscriptionServers == null || referencedByOtherGroups == null) null else referencedByOtherGroups
            val removablePayloads = ProfileReplacement.findRemovablePayloads(
                replacedServers = currentServers,
                replacementServers = snapshot.serverGuids.toSet(),
                protectedServer = snapshot.selectedGuid,
                serversReferencedByOtherGroups = safeGroupReferences,
                protectedServers = otherSubscriptionServers.orEmpty(),
            )
            removeProfilePayloads(removablePayloads)

            // Mark data application complete before releasing either recovery marker. If the
            // process dies during cleanup, the next call knows not to overwrite the reverse
            // snapshot that still contains the pre-restore state.
            requireStorageWrite(
                mainStorage.encode(appliedKey, true),
                "Failed to persist completed snapshot restore state",
            )
            removeMainKeyAndVerify(backupReadyKey, "snapshot backup-ready marker")
            removeMainKeyAndVerify(appliedKey, "snapshot applied marker")
            removeMainKeyAndVerify(restoreMarkerKey, "snapshot restore marker")
            true
        }
    }.onFailure { error ->
        Log.e(TAG, "Failed to restore last-good subscription snapshot", error)
    }.getOrDefault(false)

    private fun snapshotRestoreBackupReadyKey(subscriptionId: String): String {
        return "${snapshotRestoreMarkerKey(subscriptionId)}_BACKUP_READY"
    }

    private fun snapshotRestoreAppliedKey(subscriptionId: String): String {
        return "${snapshotRestoreMarkerKey(subscriptionId)}_APPLIED"
    }

    private fun saveSubscriptionSnapshot(subscriptionId: String, serverGuids: List<String>): Boolean {
        val normalizedId = getSubscriptionId(subscriptionId)
        // The default bucket contains manually managed profiles, not a removable subscription.
        if (normalizedId == DEFAULT_SUBSCRIPTION_ID || serverGuids.isEmpty()) return true

        val snapshotProfiles = serverGuids.map { guid ->
            val profileJson = profileFullStorage.decodeString(guid) ?: return false
            if (profileJson.isBlank()) return false
            val decodedProfile = JsonUtil.fromJsonSafe(profileJson, ProfileItem::class.java) ?: return false
            if (decodedProfile.subscriptionId.isNotBlank() && decodedProfile.subscriptionId != normalizedId) {
                Log.w(TAG, "Rejected snapshot because a profile belongs to another subscription")
                return false
            }
            val affiliationJson = serverAffStorage.decodeString(guid)
            if (affiliationJson != null &&
                JsonUtil.fromJsonSafe(affiliationJson, ServerAffiliationInfo::class.java) == null
            ) {
                return false
            }
            SubscriptionSnapshotProfile(
                guid = guid,
                profileJson = profileJson,
                rawConfig = serverRawStorage.decodeString(guid),
                affiliationJson = affiliationJson,
            )
        }

        val snapshot = SubscriptionSnapshot(
            subscriptionId = normalizedId,
            createdAtMillis = System.currentTimeMillis(),
            serverGuids = serverGuids,
            profiles = snapshotProfiles,
            selectedGuid = getSelectServer()?.takeIf { it in serverGuids },
        )
        val markerKey = snapshotRestoreMarkerKey(normalizedId)
        var pinnedSlot: String? = null
        if (mainStorage.containsKey(markerKey)) {
            val marker = mainStorage.decodeString(markerKey) ?: return false
            val parts = marker.split(':')
            val generation = parts?.getOrNull(1)?.toLongOrNull()
            val slot = parts?.firstOrNull()
            val pinnedSnapshot = if (
                parts?.size == 2 &&
                generation != null &&
                slot != null &&
                slot in setOf(SubscriptionSnapshotCipher.SLOT_A, SubscriptionSnapshotCipher.SLOT_B)
            ) {
                subscriptionSnapshotRepository.loadExact(normalizedId, slot, generation)
            } else {
                null
            }

            if (pinnedSnapshot != null) {
                pinnedSlot = slot
            } else {
                // A restore marker represents an interrupted recovery transaction. If its
                // exact generation is unavailable, do not release it or guess another slot:
                // that slot may contain the reverse snapshot from before the restore.
                Log.e(TAG, "Pinned snapshot is unavailable; refusing to capture over recovery state")
                return false
            }
        }
        return subscriptionSnapshotRepository.save(snapshot, protectedSlot = pinnedSlot)
    }

    private fun removeProfilePayloads(guids: Collection<String>) {
        if (guids.isEmpty()) return
        val keys = guids.toTypedArray()
        profileFullStorage.removeValuesForKeys(keys)
        serverAffStorage.removeValuesForKeys(keys)
        serverRawStorage.removeValuesForKeys(keys)
    }

    private fun requireStorageWrite(success: Boolean, message: String) {
        if (!success) throw ProfileStorageException(message)
    }

    private fun persistServerList(serverList: List<String>, subscriptionId: String): Boolean {
        if (!ProfileReplacement.isValidServerIndex(serverList)) {
            Log.e(TAG, "Rejected invalid server index for subscription ${getSubscriptionId(subscriptionId)}")
            return false
        }
        return mainStorage.encode(serverListKey(subscriptionId), JsonUtil.toJson(serverList))
    }

    private fun serverListKey(subscriptionId: String): String {
        return "$KEY_SUB_SERVER_PREFIX${getSubscriptionId(subscriptionId)}"
    }

    private fun snapshotRestoreMarkerKey(subscriptionId: String): String {
        return "$KEY_SUBSCRIPTION_RESTORE_PREFIX${getSubscriptionId(subscriptionId)}"
    }

    private fun snapshotCleanupMarkerKey(subscriptionId: String): String {
        return "$KEY_SUBSCRIPTION_SNAPSHOT_CLEANUP_PREFIX${getSubscriptionId(subscriptionId)}"
    }

    /**
     * Reads profile ownership from every other subscription, including the default/manual bucket.
     * Null means at least one existing index is unreadable, so selection must be left untouched.
     */
    private fun decodeServersInOtherSubscriptions(subscriptionId: String): Set<String>? {
        val subscriptionIds = if (mainStorage.containsKey(KEY_SUB_IDS)) {
            ProfileReplacement.decodeExistingServerIndex(
                indexExists = true,
                rawJson = mainStorage.decodeString(KEY_SUB_IDS),
            ) ?: return null
        } else {
            emptyList()
        }
        // Include orphaned SUB_SERVERS_* indexes as well as IDs listed in SUB_IDS.
        // An orphaned index can still own a shared payload and must prevent its deletion.
        val allKeys = mainStorage.allKeys() ?: return null
        if (ProfileReplacement.hasEmptyServerIndexId(allKeys.asList(), KEY_SUB_SERVER_PREFIX)) return null
        val indexedIds = allKeys
            .filter { it.startsWith(KEY_SUB_SERVER_PREFIX) }
            .map { it.removePrefix(KEY_SUB_SERVER_PREFIX) }
        val otherIds = (subscriptionIds + indexedIds + DEFAULT_SUBSCRIPTION_ID)
            .toMutableSet()
        otherIds.remove(getSubscriptionId(subscriptionId))

        val servers = mutableSetOf<String>()
        for (otherId in otherIds) {
            val key = serverListKey(otherId)
            if (!mainStorage.containsKey(key)) continue
            val decoded = ProfileReplacement.decodeExistingServerIndex(
                indexExists = true,
                rawJson = mainStorage.decodeString(key),
            ) ?: return null
            servers.addAll(decoded)
        }
        return servers
    }

    /**
     * Returns every server referenced outside the target group, or null if the raw indexes
     * cannot provide a complete view.
     */
    private fun decodeServersReferencedByOtherGroups(subscriptionId: String): Set<String>? {
        val targetKey = serverListKey(subscriptionId)
        val keys = mainStorage.allKeys() ?: return null
        if (ProfileReplacement.hasEmptyServerIndexId(keys.asList(), KEY_SUB_SERVER_PREFIX)) return null
        if (targetKey !in keys) return null

        val referencedServers = mutableSetOf<String>()
        for (key in keys) {
            if (!key.startsWith(KEY_SUB_SERVER_PREFIX) || key == targetKey) continue

            val json = mainStorage.decodeString(key)
            if (json.isNullOrBlank()) return null
            val serverIds = JsonUtil.fromJsonSafe(json, Array<String>::class.java) ?: return null
            referencedServers.addAll(serverIds)
        }
        return referencedServers
    }

    //endregion

    /**
     * Initializes MMKV with best-effort recovery so a damaged store is not silently discarded.
     */
    fun initialize(context: Context) {
        val logLevel = if (BuildConfig.DEBUG) {
            MMKVLogLevel.LevelDebug
        } else {
            MMKVLogLevel.LevelInfo
        }
        MMKV.initialize(
            context,
            context.filesDir.resolve("mmkv").absolutePath,
            null,
            logLevel,
            recoveryHandler
        )
    }

    private fun recoverFromStorageError(mmapID: String, error: String): MMKVRecoverStrategic {
        Log.e(TAG, "MMKV $error failed for $mmapID; attempting data recovery")
        return MMKVRecoverStrategic.OnErrorRecover
    }

    //region Server

    /**
     * Reads the legacy server list from KEY_ANG_CONFIGS for migration.
     * This method is for migration purposes only.
     *
     * @return The JSON string of legacy server list, or null if not exists.
     */
    fun readLegacyServerList(): String? {
        return mainStorage.decodeString(KEY_ANG_CONFIGS)
    }

    /**
     * Publishes a legacy server index at most once per subscription. The completion marker
     * and index write share the profile-index lock, so a retry cannot overwrite user edits.
     */
    fun migrateLegacyServerIndexOnce(serverList: MutableList<String>, subscriptionId: String): Boolean =
        withProfileIndexLock {
            val normalizedId = getSubscriptionId(subscriptionId)
            val markerKey = "$KEY_LEGACY_SERVER_INDEX_MIGRATED_PREFIX$normalizedId"
            val completed = mainStorage.decodeBool(markerKey, false)
            if (completed) return@withProfileIndexLock true
            if (normalizedId != DEFAULT_SUBSCRIPTION_ID && !subStorage.containsKey(normalizedId)) {
                return@withProfileIndexLock false
            }
            if (hasPendingSnapshotRestoreLocked(normalizedId)) {
                Log.w(TAG, "Deferred legacy index migration while snapshot recovery is pending")
                return@withProfileIndexLock false
            }

            val indexKey = serverListKey(normalizedId)
            val indexExists = mainStorage.containsKey(indexKey)
            val existing = ProfileReplacement.decodeExistingServerIndex(
                indexExists = indexExists,
                rawJson = mainStorage.decodeString(indexKey),
            ) ?: throw ProfileStorageException("Cannot migrate legacy index over an unreadable subscription index")

            if (ProfileReplacement.shouldPublishLegacyServerIndex(indexExists, existing, completed)) {
                requireStorageWrite(persistServerList(serverList, normalizedId), "Failed to migrate legacy server index")
            }
            requireStorageWrite(mainStorage.encode(markerKey, true), "Failed to mark legacy server index migration")
            true
        }

    fun clearLegacyServerList() {
        withProfileIndexLock {
            mainStorage.remove(KEY_ANG_CONFIGS)
        }
    }


    /**
     * Gets the selected server GUID.
     *
     * @return The selected server GUID.
     */
    fun getSelectServer(): String? {
        return mainStorage.decodeString(KEY_SELECTED_SERVER)
    }

    /**
     * Sets the selected server GUID.
     *
     * @param guid The server GUID.
     */
    fun setSelectServer(guid: String) {
        withProfileIndexLock {
            if (hasPendingSnapshotRestoreLocked(DEFAULT_SUBSCRIPTION_ID) ||
                subscriptionIdsForServerLocked(guid).any(::hasPendingSnapshotRestoreLocked)
            ) {
                throw ProfileStorageException("Cannot change selected profile while snapshot recovery is pending")
            }
            requireStorageWrite(mainStorage.encode(KEY_SELECTED_SERVER, guid), "Failed to save selected profile")
        }
    }

    /**
     * Encodes the server list for a given subscription.
     * Saves to the subscription's serverList (including default subscription for ungrouped servers).
     *
     * @param serverList The list of server GUIDs.
     * @param subscriptionId The subscription ID.
     */
    fun encodeServerList(serverList: MutableList<String>, subscriptionId: String) {
        withProfileIndexLock {
            val normalizedId = getSubscriptionId(subscriptionId)
            if (normalizedId != DEFAULT_SUBSCRIPTION_ID && !subStorage.containsKey(normalizedId)) {
                throw ProfileStorageException("Cannot publish a server index for a removed subscription")
            }
            if (hasPendingSnapshotRestoreLocked(normalizedId)) {
                throw ProfileStorageException("Cannot publish a server index while snapshot recovery is pending")
            }
            // This public path is for sorting/reordering only. A UI list may be stale
            // after another process imports or removes profiles; require exact membership
            // equality so publishing an old order cannot drop or resurrect profile GUIDs.
            val currentServerList = decodeServerListForMutationLocked(normalizedId)
            if (!ProfileReplacement.hasSameServerIndexMembers(currentServerList, serverList)) {
                throw ProfileStorageException(
                    "Cannot reorder profiles because the server index membership changed; reload and retry",
                )
            }
            requireStorageWrite(
                persistServerList(serverList, normalizedId),
                "Failed to publish server index",
            )
            val verified = decodeServerListForMutationLocked(normalizedId)
            if (verified != serverList) {
                throw ProfileStorageException("Published server index read-back verification failed")
            }
        }
    }


    /**
     * Decodes the server list for a given subscription.
     * If subscriptionId is empty, returns ungrouped servers.
     * Otherwise, returns servers from the specified subscription's serverList.
     *
     * @param subscriptionId The subscription ID.
     * @return The list of server GUIDs.
     */
    fun decodeServerList(subscriptionId: String): MutableList<String> {
        val json = mainStorage.decodeString(serverListKey(subscriptionId))
        return if (json.isNullOrBlank()) {
            mutableListOf()
        } else {
            JsonUtil.fromJsonSafe(json, Array<String>::class.java)?.toMutableList() ?: mutableListOf()
        }
    }

    /**
     * Reads an index before a mutation. Missing means a new/empty bucket; a present but
     * malformed value is an error, never an empty list. Caller must hold withProfileIndexLock.
     */
    private fun decodeServerListForMutationLocked(subscriptionId: String): MutableList<String> {
        val key = serverListKey(subscriptionId)
        val decoded = ProfileReplacement.decodeExistingServerIndex(
            indexExists = mainStorage.containsKey(key),
            rawJson = mainStorage.decodeString(key),
        ) ?: throw ProfileStorageException(
            "Cannot modify profiles because the server index for $subscriptionId is unreadable",
        )
        return decoded.toMutableList()
    }

    /**
     * Decodes all server list (merged from all subscriptions including default subscription).
     * Use this when you need the complete server list.
     *
     * @return The list of all server GUIDs.
     */
    fun decodeAllServerList(): MutableList<String> {
        val allServers = linkedSetOf<String>()
        val subsList = decodeSubsList().toMutableSet()
        subsList.add(DEFAULT_SUBSCRIPTION_ID)

        // Include orphaned indexes too: migration and cleanup must not silently miss profiles
        // merely because a previous partial write removed their ID from SUB_IDS.
        val indexedIds = mainStorage.allKeys().orEmpty()
            .filter { it.startsWith(KEY_SUB_SERVER_PREFIX) }
            .map { it.removePrefix(KEY_SUB_SERVER_PREFIX) }
            .filter { it.isNotBlank() }
        (subsList + indexedIds).forEach { subscriptionId ->
            allServers.addAll(decodeServerList(subscriptionId))
        }
        return allServers.toMutableList()
    }

    /**
     * Strict migration-only enumeration. Unlike the UI convenience reader, this fails closed
     * on unreadable subscription/index storage so a migration cannot mark itself complete after
     * silently skipping an orphaned or corrupt server index.
     */
    fun decodeAllServerListForMigration(): MutableList<String> = withProfileIndexLock {
        val allKeys = mainStorage.allKeys()
            ?: throw ProfileStorageException("Cannot enumerate server indexes for migration")
        val listedIds = if (mainStorage.containsKey(KEY_SUB_IDS)) {
            ProfileReplacement.decodeExistingServerIndex(
                indexExists = true,
                rawJson = mainStorage.decodeString(KEY_SUB_IDS),
            ) ?: throw ProfileStorageException("Cannot migrate with an unreadable subscription index")
        } else {
            emptyList()
        }
        if (ProfileReplacement.hasEmptyServerIndexId(allKeys.asList(), KEY_SUB_SERVER_PREFIX)) {
            throw ProfileStorageException("Cannot migrate with a malformed empty subscription server-index ID")
        }
        val indexedIds = allKeys
            .filter { it.startsWith(KEY_SUB_SERVER_PREFIX) }
            .map { it.removePrefix(KEY_SUB_SERVER_PREFIX) }
        val allServers = linkedSetOf<String>()
        (listedIds + indexedIds + DEFAULT_SUBSCRIPTION_ID).distinct().forEach { subscriptionId ->
            val key = serverListKey(subscriptionId)
            if (!mainStorage.containsKey(key)) return@forEach
            val serverIds = ProfileReplacement.decodeExistingServerIndex(
                indexExists = true,
                rawJson = mainStorage.decodeString(key),
            ) ?: throw ProfileStorageException("Cannot migrate with an unreadable server index for $subscriptionId")
            allServers.addAll(serverIds)
        }
        allServers.toMutableList()
    }


    /**
     * Decodes the server configuration.
     *
     * @param guid The server GUID.
     * @return The server configuration.
     */
    fun decodeServerConfig(guid: String): ProfileItem? {
        if (guid.isBlank()) {
            return null
        }
        val json = profileFullStorage.decodeString(guid)
        if (json.isNullOrBlank()) {
            return null
        }
        return JsonUtil.fromJsonSafe(json, ProfileItem::class.java)
    }

    /** Distinguishes a missing payload from a present but unreadable profile JSON. */
    fun hasServerConfigRecord(guid: String): Boolean =
        guid.isNotBlank() && profileFullStorage.containsKey(guid)

    /**
     * Performs a profile read-modify-write under the cross-process profile lock. Startup
     * migrations run in several Android processes, so decoding and encoding in separate
     * calls can otherwise overwrite each other's field updates.
     */
    fun updateServerConfigIfPresent(guid: String, transform: (ProfileItem) -> Unit): Boolean =
        withProfileIndexLock {
            if (guid.isBlank()) return@withProfileIndexLock false
            val raw = profileFullStorage.decodeString(guid) ?: return@withProfileIndexLock false
            val profile = JsonUtil.fromJsonSafe(raw, ProfileItem::class.java)
                ?: throw ProfileStorageException("Cannot update unreadable profile $guid")
            val owners = subscriptionIdsForServerLocked(guid) + getSubscriptionId(profile.subscriptionId)
            if (owners.any(::hasPendingSnapshotRestoreLocked)) {
                Log.w(TAG, "Deferred profile migration while snapshot recovery is pending")
                return@withProfileIndexLock false
            }
            transform(profile)
            requireStorageWrite(
                profileFullStorage.encode(guid, JsonUtil.toJson(profile)),
                "Failed to update profile $guid",
            )
            true
        }



    /**
     * Encodes the server configuration.
     *
     * @param guid The server GUID.
     * @param config The server configuration.
     * @return The server GUID.
     */
    fun encodeServerConfig(guid: String, config: ProfileItem): String {
        val key = guid.ifBlank { Utils.getUuid() }
        withProfileIndexLock {
            val subId = getSubscriptionId(config.subscriptionId)
            if (hasPendingSnapshotRestoreLocked(subId)) {
                throw ProfileStorageException("Cannot add a profile while snapshot recovery is pending")
            }
            if (subId != DEFAULT_SUBSCRIPTION_ID && !subStorage.containsKey(subId)) {
                throw ProfileStorageException("Cannot add a profile to a removed subscription")
            }
            // Validate the existing index before writing any payload. A corrupt index must
            // never be replaced by a list containing only the newly imported profile.
            val serverList = decodeServerListForMutationLocked(subId)
            requireStorageWrite(
                profileFullStorage.encode(key, JsonUtil.toJson(config)),
                "Failed to save profile payload",
            )

            if (!serverList.contains(key)) {
                serverList.add(0, key)
                requireStorageWrite(
                    persistServerList(serverList, subId),
                    "Failed to publish profile index",
                )
                if (getSelectServer().isNullOrBlank()) {
                    requireStorageWrite(
                        mainStorage.encode(KEY_SELECTED_SERVER, key),
                        "Failed to update selected profile",
                    )
                }
            }
        }

        return key
    }

    /**
     * Saves a profile batch before publishing its group index and removing replaced payloads.
     *
     * @param profiles Generated GUIDs and parsed profiles, in insertion order.
     * @param rawConfigs Optional raw configuration payloads keyed by profile GUID.
     * @param subscriptionId The destination subscription ID.
     * @param append Whether to append to the existing group index.
     * @param protectSubscriptionShrink Whether to reject suspicious remote subscription shrink.
     * @return true when the batch was committed, false when the shrink guard rejected it.
     */
    internal fun saveServerProfiles(
        profiles: Map<String, ProfileItem>,
        rawConfigs: Map<String, String>,
        subscriptionId: String,
        append: Boolean,
        protectSubscriptionShrink: Boolean = false,
    ): Boolean {
        if (profiles.isEmpty()) return false

        return withProfileIndexLock {
            val normalizedSubscriptionId = getSubscriptionId(subscriptionId)
            // Every profile write path shares the same global recovery barrier. This
            // includes default-bucket imports and manual append imports, not only remote
            // subscription replacements. A restore/remove-all transaction may have payloads
            // and indexes temporarily out of sync across any bucket.
            if (hasPendingSnapshotRestoreLocked(normalizedSubscriptionId)) {
                Log.e(TAG, "Rejected profile write while snapshot/remove-all recovery is pending")
                return@withProfileIndexLock false
            }
            // Never recreate an orphan bucket for a subscription that has already been
            // deleted. The default bucket is intentionally not backed by a subscription row.
            if (normalizedSubscriptionId != DEFAULT_SUBSCRIPTION_ID &&
                !subStorage.containsKey(normalizedSubscriptionId)
            ) {
                Log.w(TAG, "Rejected profile write because destination subscription no longer exists")
                return@withProfileIndexLock false
            }
            if (protectSubscriptionShrink && !subStorage.containsKey(normalizedSubscriptionId)) {
                Log.w(TAG, "Rejected remote update because the subscription was removed before commit")
                return@withProfileIndexLock false
            }
            // Validate the destination index for every path (remote/manual, append/replace)
            // before snapshots or payload writes. The UI decoder remains permissive; mutation
            // code must never interpret a present corrupt index as an empty bucket.
            val existingServers = try {
                decodeServerListForMutationLocked(normalizedSubscriptionId)
            } catch (error: ProfileStorageException) {
                Log.w(TAG, "Rejected profile batch because its existing server index is unreadable", error)
                return@withProfileIndexLock false
            }
            val replacedServers = if (append) emptyList() else existingServers.toList()
            if (protectSubscriptionShrink && !append) {
                val oldProfiles = replacedServers.map(::decodeServerConfig)
                // An unreadable baseline makes the shrink ratio unknowable; do not overwrite it remotely.
                if (oldProfiles.any { it == null }) {
                    Log.w(TAG, "Rejected subscription replacement because an existing profile is unreadable")
                    return@withProfileIndexLock false
                }
                val oldCount = oldProfiles.count { it?.configType?.isGroupType() == false }
                val newServerProfiles = profiles.values.filterNot { it.configType.isGroupType() }
                val newCount = newServerProfiles.size
                // A successfully parsed single CUSTOM payload is a complete config, not a truncated node feed.
                val singleConfigType = newServerProfiles.singleOrNull()?.configType
                val isSingleCustomConfig = singleConfigType == EConfigType.CUSTOM ||
                    singleConfigType == EConfigType.CUSTOM_OUTBOUND
                if (ProfileReplacement.shouldRejectSubscriptionShrink(
                        oldCount = oldCount,
                        newCount = newCount,
                        protectSubscriptionShrink = true,
                        isSingleCustomConfig = isSingleCustomConfig,
                    )
                ) {
                    Log.w(TAG, "Rejected suspicious subscription shrink: $oldCount -> $newCount server profiles")
                    return@withProfileIndexLock false
                }
            }
            if (protectSubscriptionShrink && !append && replacedServers.isNotEmpty()) {
                if (!saveSubscriptionSnapshot(subscriptionId, replacedServers)) {
                    // A pending restore marker means the current state may be between recovery
                    // phases. Do not replace it when the exact recovery snapshot cannot be secured.
                    if (ProfileReplacement.shouldAbortReplacementAfterSnapshotFailure(
                            hasPendingRestoreMarker = mainStorage.containsKey(snapshotRestoreMarkerKey(normalizedSubscriptionId)),
                        )
                    ) {
                        Log.e(TAG, "Rejected subscription replacement while snapshot recovery is unresolved")
                        return@withProfileIndexLock false
                    }
                    // Without pending recovery, optional backup failure does not disable the
                    // independent subscription shrink guard.
                    Log.w(TAG, "Last-good snapshot was not saved; continuing with subscription shrink protection")
                }
            }

            val previousSelection = getSelectServer()
            val selectedProfile = if (!append &&
                previousSelection != null &&
                previousSelection in replacedServers
            ) {
                decodeServerConfig(previousSelection)
            } else {
                null
            }
            val replacementSelection = ProfileReplacement.findSelectedReplacement(
                profiles = profiles,
                currentSelection = previousSelection,
                selectedProfile = selectedProfile,
            )

            profiles.forEach { (guid, profile) ->
                requireStorageWrite(
                    profileFullStorage.encode(guid, JsonUtil.toJson(profile)),
                    "Failed to save profile payload",
                )
                rawConfigs[guid]?.let { raw ->
                    requireStorageWrite(
                        serverRawStorage.encode(guid, raw),
                        "Failed to save raw profile payload",
                    )
                }
            }

            val serverList = if (append) {
                existingServers
            } else {
                ProfileReplacement.findKeptGroups(
                    replacedProfiles = replacedServers.associateWith(::decodeServerConfig),
                    profiles = profiles.values,
                ).toMutableList()
            }
            val indexedServers = serverList.toHashSet()
            profiles.keys.forEach { guid ->
                if (indexedServers.add(guid)) {
                    serverList.add(0, guid)
                }
            }
            requireStorageWrite(
                persistServerList(serverList, subscriptionId),
                "Failed to publish profile index",
            )
            val publishedServerList = decodeServerListForMutationLocked(normalizedSubscriptionId)
            if (publishedServerList != serverList) {
                throw ProfileStorageException(
                    "Published profile index did not match the replacement batch; payload cleanup was skipped",
                )
            }
            replacementSelection?.let { guid ->
                requireStorageWrite(
                    mainStorage.encode(KEY_SELECTED_SERVER, guid),
                    "Failed to update selected profile",
                )
            }
            if (replacedServers.isEmpty()) return@withProfileIndexLock true

            val protectedServer = replacementSelection ?: previousSelection
            val referencedByOtherGroups = decodeServersReferencedByOtherGroups(subscriptionId)
            val removablePayloads = ProfileReplacement.findRemovablePayloads(
                replacedServers = replacedServers,
                replacementServers = serverList.toSet(),
                protectedServer = protectedServer,
                serversReferencedByOtherGroups = referencedByOtherGroups,
            )
            removeProfilePayloads(removablePayloads)
            true
        }
    }

    /**
     * Removes the server configuration.
     *
     * @param guid The server GUID.
     */
    fun removeServer(guid: String) {
        if (guid.isBlank()) return

        withProfileIndexLock {
            val config = decodeServerConfig(guid)
            val subId = getSubscriptionId(config?.subscriptionId)
            if (hasPendingSnapshotRestoreLocked(subId)) {
                Log.w(TAG, "Rejected server removal while snapshot recovery is pending")
                return@withProfileIndexLock
            }
            if (subId != DEFAULT_SUBSCRIPTION_ID && !subStorage.containsKey(subId)) {
                return@withProfileIndexLock
            }
            val serverList = decodeServerListForMutationLocked(subId)
            val otherOwners = decodeServersInOtherSubscriptions(subId)
            if (!serverList.remove(guid)) return@withProfileIndexLock

            requireStorageWrite(
                persistServerList(serverList, subId),
                "Failed to publish server removal",
            )

            val stillOwnedElsewhere = otherOwners?.contains(guid) == true
            if (getSelectServer() == guid && otherOwners != null && !stillOwnedElsewhere) {
                mainStorage.remove(KEY_SELECTED_SERVER)
            }
            // If ownership is unreadable, preserve the payload rather than risk breaking
            // another subscription or a group that still references the same GUID.
            if (otherOwners != null && !stillOwnedElsewhere) {
                removeProfilePayloads(listOf(guid))
            }
        }
    }

    /**
     * Removes the server configurations via subscription ID.
     *
     * @param subscriptionId The subscription ID.
     */
    fun removeServerViaSubid(subscriptionId: String?) {
        withProfileIndexLock {
            val subId = getSubscriptionId(subscriptionId)
            if (hasPendingSnapshotRestoreLocked(subId)) {
                Log.w(TAG, "Rejected profile removal while snapshot recovery is pending")
                return@withProfileIndexLock
            }
            if (subId != DEFAULT_SUBSCRIPTION_ID && !subStorage.containsKey(subId)) {
                return@withProfileIndexLock
            }
            val serverList = decodeServerListForMutationLocked(subId)
            val otherOwners = decodeServersInOtherSubscriptions(subId)
            requireStorageWrite(
                persistServerList(emptyList(), subId),
                "Failed to clear subscription server index",
            )

            val selectedServer = getSelectServer()
            if (selectedServer != null && selectedServer in serverList &&
                otherOwners != null && selectedServer !in otherOwners
            ) {
                mainStorage.remove(KEY_SELECTED_SERVER)
            }

            if (otherOwners != null) {
                removeProfilePayloads(serverList.filterNot { it in otherOwners })
            }
        }
    }

    /**
     * Removes multiple server configurations from a subscription.
     *
     * @param guids The list of server GUIDs.
     * @param subscriptionId The subscription ID.
     */
    fun removeServers(guids: List<String>, subscriptionId: String) {
        if (guids.isEmpty()) return
        withProfileIndexLock {
            val subId = getSubscriptionId(subscriptionId)
            if (hasPendingSnapshotRestoreLocked(subId)) {
                Log.w(TAG, "Rejected bulk profile removal while snapshot recovery is pending")
                return@withProfileIndexLock
            }
            if (subId != DEFAULT_SUBSCRIPTION_ID && !subStorage.containsKey(subId)) {
                return@withProfileIndexLock
            }
            val serverList = decodeServerListForMutationLocked(subId)
            val removed = serverList.filter { it in guids }.distinct()
            if (removed.isEmpty()) return@withProfileIndexLock

            val otherOwners = decodeServersInOtherSubscriptions(subId)
            serverList.removeAll(removed.toSet())
            requireStorageWrite(
                persistServerList(serverList, subId),
                "Failed to publish bulk server removal",
            )

            val selectedServer = getSelectServer()
            if (selectedServer != null && selectedServer in removed &&
                otherOwners != null && selectedServer !in otherOwners
            ) {
                mainStorage.remove(KEY_SELECTED_SERVER)
            }
            if (otherOwners != null) {
                removeProfilePayloads(removed.filterNot { it in otherOwners })
            }
        }
    }

    /**
     * Decodes the server affiliation information.
     *
     * @param guid The server GUID.
     * @return The server affiliation information.
     */
    fun decodeServerAffiliationInfo(guid: String): ServerAffiliationInfo? {
        if (guid.isBlank()) {
            return null
        }
        val json = serverAffStorage.decodeString(guid)
        if (json.isNullOrBlank()) {
            return null
        }
        return JsonUtil.fromJsonSafe(json, ServerAffiliationInfo::class.java)
    }

    /**
     * Encodes the server test delay in milliseconds.
     *
     * @param guid The server GUID.
     * @param testResult The test delay in milliseconds.
     */
    fun encodeServerTestDelayMillis(guid: String, testResult: Long) {
        if (guid.isBlank()) return
        withProfileIndexLock {
            if (hasPendingSnapshotRestoreLocked(DEFAULT_SUBSCRIPTION_ID) ||
                subscriptionIdsForServerLocked(guid).any(::hasPendingSnapshotRestoreLocked)
            ) {
                throw ProfileStorageException("Cannot update test results while snapshot recovery is pending")
            }
            val aff = decodeServerAffiliationInfo(guid) ?: ServerAffiliationInfo()
            aff.testDelayMillis = testResult
            requireStorageWrite(
                serverAffStorage.encode(guid, JsonUtil.toJson(aff)),
                "Failed to save server test result",
            )
        }
    }

    /**
     * Clears all test delay results.
     *
     * @param keys The list of server GUIDs.
     */
    fun clearAllTestDelayResults(keys: List<String>?) {
        if (keys.isNullOrEmpty()) return
        withProfileIndexLock {
            keys.forEach { key ->
                if (hasPendingSnapshotRestoreLocked(DEFAULT_SUBSCRIPTION_ID) ||
                    subscriptionIdsForServerLocked(key).any(::hasPendingSnapshotRestoreLocked)
                ) {
                    throw ProfileStorageException("Cannot clear test results while snapshot recovery is pending")
                }
                decodeServerAffiliationInfo(key)?.let { aff ->
                    aff.testDelayMillis = 0
                    requireStorageWrite(
                        serverAffStorage.encode(key, JsonUtil.toJson(aff)),
                        "Failed to clear server test result",
                    )
                }
            }
        }
    }

    /**
     * Removes all server configurations.
     *
     * @return The number of server configurations removed.
     */
    fun removeAllServer(recoveryOnly: Boolean = false): Int = withProfileIndexLock {
        val removeAllMarkerExists = mainStorage.containsKey(KEY_REMOVE_ALL_PENDING)
        if (recoveryOnly && !removeAllMarkerExists) {
            throw ProfileStorageException("No pending remove-all transaction exists to recover")
        }
        val removeAllMarkerState = if (removeAllMarkerExists) {
            mainStorage.decodeString(KEY_REMOVE_ALL_PENDING)
                ?: throw ProfileStorageException("Remove-all journal is unreadable; refusing destructive recovery")
        } else null

        // PREPARED is never permission to continue deleting. Restore the exact indexes
        // persisted before the transaction began, then release the barrier. A subsequent
        // explicit user action can start a fresh remove-all transaction.
        if (removeAllMarkerState == "PREPARED") {
            val backupKeys = mainStorage.allKeys()
                ?.filter { it.startsWith(KEY_REMOVE_ALL_INDEX_BACKUP_PREFIX) }
                ?: throw ProfileStorageException("Cannot enumerate remove-all index journal")
            val manifestRaw = mainStorage.decodeString(KEY_REMOVE_ALL_INDEX_BACKUP_MANIFEST)
                ?: throw ProfileStorageException("PREPARED remove-all journal has no readable backup manifest")
            val expectedBackupIds = ProfileReplacement.decodeExistingServerIndex(true, manifestRaw)
                ?: throw ProfileStorageException("PREPARED remove-all backup manifest is corrupt")
            val actualBackupIds = backupKeys.map { it.removePrefix(KEY_REMOVE_ALL_INDEX_BACKUP_PREFIX) }.toSet()
            if (expectedBackupIds.isEmpty() || actualBackupIds != expectedBackupIds.toSet()) {
                throw ProfileStorageException("PREPARED remove-all index backups are incomplete; recovery is blocked")
            }
            backupKeys.forEach { backupKey ->
                val subscriptionId = backupKey.removePrefix(KEY_REMOVE_ALL_INDEX_BACKUP_PREFIX)
                val raw = mainStorage.decodeString(backupKey)
                    ?: throw ProfileStorageException("Remove-all index backup is unreadable for $subscriptionId")
                if (raw == "__ABSENT__") {
                    mainStorage.remove(serverListKey(subscriptionId))
                    if (mainStorage.containsKey(serverListKey(subscriptionId))) {
                        throw ProfileStorageException("Could not restore absent server index for $subscriptionId")
                    }
                } else {
                    val original = ProfileReplacement.decodeExistingServerIndex(true, raw)
                        ?: throw ProfileStorageException("Remove-all index backup is corrupt for $subscriptionId")
                    requireStorageWrite(
                        persistServerList(original, subscriptionId),
                        "Failed to roll back interrupted remove-all index for $subscriptionId",
                    )
                    val verified = ProfileReplacement.decodeExistingServerIndex(
                        mainStorage.containsKey(serverListKey(subscriptionId)),
                        mainStorage.decodeString(serverListKey(subscriptionId)),
                    )
                    if (verified != original || !mainStorage.containsKey(serverListKey(subscriptionId))) {
                        throw ProfileStorageException("Interrupted remove-all rollback verification failed for $subscriptionId")
                    }
                }
            }
            // Release the barrier only after every original index has been verified.
            // Remove the marker before its backups: if marker removal fails, the next
            // startup still has everything required to retry the rollback.
            mainStorage.remove(KEY_REMOVE_ALL_PENDING)
            if (mainStorage.containsKey(KEY_REMOVE_ALL_PENDING)) {
                throw ProfileStorageException("Could not clear recovered PREPARED remove-all journal")
            }
            backupKeys.forEach(mainStorage::remove)
            mainStorage.remove(KEY_REMOVE_ALL_INDEX_BACKUP_MANIFEST)
            return@withProfileIndexLock 0
        }
        if (removeAllMarkerExists && removeAllMarkerState != "COMMITTED") {
            throw ProfileStorageException("Unknown remove-all journal state; refusing destructive recovery")
        }
        val resumingCommittedRemoveAll = removeAllMarkerState == "COMMITTED"

        if (!removeAllMarkerExists) {
            val keysBeforeClear = mainStorage.allKeys()
                ?: throw ProfileStorageException("Cannot inspect pending restores before remove-all")
            if (keysBeforeClear.any { it.startsWith(KEY_SUBSCRIPTION_RESTORE_PREFIX) &&
                    !it.endsWith("_BACKUP_READY") && !it.endsWith("_APPLIED") }) {
                throw ProfileStorageException("Cannot remove all profiles while snapshot recovery is pending")
            }
        }
        ProfileReplacement.decodeExistingServerIndex(
            indexExists = mainStorage.containsKey(KEY_SUB_IDS),
            rawJson = mainStorage.decodeString(KEY_SUB_IDS),
        ) ?: throw ProfileStorageException("Cannot clear all servers with an unreadable subscription index")
        val subscriptions = decodeSubscriptionsLocked()
        // Include orphaned SUB_SERVERS_* indexes too. Otherwise a stale index omitted from
        // SUB_IDS could continue pointing at payloads after the global payload stores are cleared.
        val allMainKeys = mainStorage.allKeys()
            ?: throw ProfileStorageException("Cannot clear all servers because storage keys are unreadable")
        val indexedSubscriptionIds = allMainKeys
            .filter { it.startsWith(KEY_SUB_SERVER_PREFIX) }
            .map { it.removePrefix(KEY_SUB_SERVER_PREFIX) }
            .filter { it.isNotBlank() }
        // The default bucket stores manually added profiles and is not returned by
        // decodeSubscriptions(), but its index must be cleared with the other indexes.
        val subscriptionIds = (
            subscriptions.map { it.guid } + indexedSubscriptionIds + DEFAULT_SUBSCRIPTION_ID
        ).distinct()

        // Clear every index first. A failed write must not be followed by deleting payloads
        // that a still-published index references. If a later index write fails, restore the
        // indexes already cleared before returning the error.
        val originalIndexPresence = subscriptionIds.associateWith { subscriptionId ->
            mainStorage.containsKey(serverListKey(subscriptionId))
        }
        val originalIndexes = subscriptionIds.associateWith { subscriptionId ->
            val indexKey = serverListKey(subscriptionId)
            ProfileReplacement.decodeExistingServerIndex(
                indexExists = originalIndexPresence.getValue(subscriptionId),
                rawJson = mainStorage.decodeString(indexKey),
            ) ?: throw ProfileStorageException(
                "Cannot clear all servers because the index for $subscriptionId is unreadable",
            )
        }
        // Persist every original index before publishing PREPARED. If the process dies
        // during index clearing, startup can restore the exact pre-transaction state.
        if (!resumingCommittedRemoveAll) {
            val staleBackupKeys = mainStorage.allKeys()
                ?.filter { it.startsWith(KEY_REMOVE_ALL_INDEX_BACKUP_PREFIX) }
                ?: throw ProfileStorageException("Cannot enumerate stale remove-all index backups")
            staleBackupKeys.forEach(mainStorage::remove)
            val remainingStaleBackupKeys = mainStorage.allKeys()
                ?.filter { it.startsWith(KEY_REMOVE_ALL_INDEX_BACKUP_PREFIX) }
                ?: throw ProfileStorageException("Cannot verify stale remove-all index backup cleanup")
            if (remainingStaleBackupKeys.isNotEmpty()) {
                throw ProfileStorageException("Stale remove-all index backups could not be cleared safely")
            }
            mainStorage.remove(KEY_REMOVE_ALL_INDEX_BACKUP_MANIFEST)
            if (mainStorage.containsKey(KEY_REMOVE_ALL_INDEX_BACKUP_MANIFEST)) {
                throw ProfileStorageException("Stale remove-all backup manifest could not be cleared safely")
            }
            originalIndexes.forEach { (subscriptionId, original) ->
                requireStorageWrite(
                    mainStorage.encode(
                        "$KEY_REMOVE_ALL_INDEX_BACKUP_PREFIX$subscriptionId",
                        if (originalIndexPresence.getValue(subscriptionId)) JsonUtil.toJson(original) else "__ABSENT__",
                    ),
                    "Failed to persist remove-all index backup for $subscriptionId",
                )
            }
            requireStorageWrite(
                mainStorage.encode(
                    KEY_REMOVE_ALL_INDEX_BACKUP_MANIFEST,
                    JsonUtil.toJson(subscriptionIds),
                ),
                "Failed to persist remove-all backup manifest",
            )
            val expectedManifest = JsonUtil.toJson(subscriptionIds)
            if (mainStorage.decodeString(KEY_REMOVE_ALL_INDEX_BACKUP_MANIFEST) != expectedManifest) {
                throw ProfileStorageException("Remove-all backup manifest read-back verification failed")
            }
            originalIndexes.forEach { (subscriptionId, original) ->
                val expectedBackup = if (originalIndexPresence.getValue(subscriptionId)) {
                    JsonUtil.toJson(original)
                } else "__ABSENT__"
                if (mainStorage.decodeString("$KEY_REMOVE_ALL_INDEX_BACKUP_PREFIX$subscriptionId") != expectedBackup) {
                    throw ProfileStorageException("Remove-all index backup read-back verification failed for $subscriptionId")
                }
            }
            requireStorageWrite(
                mainStorage.encode(KEY_REMOVE_ALL_PENDING, "PREPARED"),
                "Failed to mark remove-all operation as pending",
            )
            if (mainStorage.decodeString(KEY_REMOVE_ALL_PENDING) != "PREPARED") {
                throw ProfileStorageException("Remove-all PREPARED marker read-back verification failed")
            }
            val attemptedIndexes = mutableListOf<String>()
            try {
                subscriptionIds.forEach { subscriptionId ->
                    // Include the current index before writing: even a failed storage write must
                    // be included in rollback verification in case the backend partially applied it.
                    attemptedIndexes.add(subscriptionId)
                    requireStorageWrite(
                        persistServerList(emptyList(), subscriptionId),
                        "Failed to clear server index for subscription $subscriptionId",
                    )
                }
            } catch (error: Throwable) {
            var rollbackSucceeded = true
            attemptedIndexes.asReversed().forEach { subscriptionId ->
                runCatching {
                    if (originalIndexPresence.getValue(subscriptionId)) {
                        requireStorageWrite(
                            persistServerList(originalIndexes.getValue(subscriptionId), subscriptionId),
                            "Failed to roll back server index for subscription $subscriptionId",
                        )
                    } else {
                        mainStorage.remove(serverListKey(subscriptionId))
                    }
                    val restored = ProfileReplacement.decodeExistingServerIndex(
                        indexExists = mainStorage.containsKey(serverListKey(subscriptionId)),
                        rawJson = mainStorage.decodeString(serverListKey(subscriptionId)),
                    )
                    if (restored != originalIndexes.getValue(subscriptionId) ||
                        mainStorage.containsKey(serverListKey(subscriptionId)) != originalIndexPresence.getValue(subscriptionId)
                    ) {
                        throw ProfileStorageException("Server index rollback verification failed for $subscriptionId")
                    }
                }.onFailure {
                    rollbackSucceeded = false
                    Log.e(TAG, "Failed to roll back server index for subscription $subscriptionId", it)
                }
            }
            if (rollbackSucceeded) {
                mainStorage.remove(KEY_REMOVE_ALL_PENDING)
                if (mainStorage.containsKey(KEY_REMOVE_ALL_PENDING)) {
                    Log.e(TAG, "Remove-all indexes rolled back, but PREPARED barrier could not be cleared")
                } else {
                    mainStorage.allKeys().orEmpty()
                        .filter { it.startsWith(KEY_REMOVE_ALL_INDEX_BACKUP_PREFIX) }
                        .forEach(mainStorage::remove)
                    mainStorage.remove(KEY_REMOVE_ALL_INDEX_BACKUP_MANIFEST)
                }
            } else Log.e(TAG, "Remove-all rollback incomplete; automatic deletion is disabled")
            throw error
            }
            requireStorageWrite(
                mainStorage.encode(KEY_REMOVE_ALL_PENDING, "COMMITTED"),
                "Failed to commit remove-all intent after clearing indexes",
            )
            if (mainStorage.decodeString(KEY_REMOVE_ALL_PENDING) != "COMMITTED") {
                throw ProfileStorageException("Remove-all COMMITTED marker read-back verification failed")
            }
        }
        val profileIds = profileFullStorage.allKeys().orEmpty()
        val count = profileIds.size
        // A global profile clear invalidates even a selection that was already dangling.
        mainStorage.remove(KEY_SELECTED_SERVER)
        if (mainStorage.containsKey(KEY_SELECTED_SERVER)) {
            throw ProfileStorageException("Remove-all could not clear the selected server marker")
        }
        profileFullStorage.clearAll()
        serverAffStorage.clearAll()
        serverRawStorage.clearAll()

        // Verify destructive clears before acknowledging the durable remove-all intent.
        if (profileFullStorage.allKeys()?.isNotEmpty() != false ||
            serverAffStorage.allKeys()?.isNotEmpty() != false ||
            serverRawStorage.allKeys()?.isNotEmpty() != false
        ) {
            throw ProfileStorageException("Could not verify that all server payload stores were cleared")
        }

        // This store contains only encrypted subscription snapshots. Clear it wholesale so
        // blobs belonging to unknown/orphaned subscription IDs cannot survive "remove all".
        subscriptionSnapshotStorage.clearAll()
        if (subscriptionSnapshotStorage.allKeys()?.isNotEmpty() != false) {
            throw ProfileStorageException("Could not verify that subscription snapshots were cleared")
        }
        val cleanupKeys = mainStorage.allKeys()
            ?: throw ProfileStorageException("Could not enumerate cleanup markers after remove-all")
        cleanupKeys
            .filter {
                it.startsWith(KEY_SUBSCRIPTION_RESTORE_PREFIX) ||
                    it.startsWith(KEY_SUBSCRIPTION_SNAPSHOT_CLEANUP_PREFIX) ||
                    it.startsWith(KEY_LEGACY_SERVER_INDEX_MIGRATED_PREFIX)
            }
            .forEach(mainStorage::remove)
        // A malformed legacy key with an empty subscription suffix is not represented in
        // subscriptionIds. Once payload deletion is committed, remove every remaining index
        // key directly so it cannot trap COMMITTED recovery in an endless retry loop.
        val allServerIndexKeys = mainStorage.allKeys()
            ?.filter { it.startsWith(KEY_SUB_SERVER_PREFIX) }
            ?: throw ProfileStorageException("Could not enumerate remaining server indexes")
        allServerIndexKeys.forEach { key ->
            removeMainKeyAndVerify(key, "server index $key")
        }
        mainStorage.remove(KEY_ANG_CONFIGS)
        if (mainStorage.containsKey(KEY_ANG_CONFIGS)) {
            throw ProfileStorageException("Remove-all left the legacy server index behind")
        }
        val remainingKeys = mainStorage.allKeys()
            ?: throw ProfileStorageException("Could not verify remove-all cleanup markers")
        if (remainingKeys.any {
                it.startsWith(KEY_SUBSCRIPTION_RESTORE_PREFIX) ||
                    it.startsWith(KEY_SUBSCRIPTION_SNAPSHOT_CLEANUP_PREFIX) ||
                    it.startsWith(KEY_LEGACY_SERVER_INDEX_MIGRATED_PREFIX) ||
                    it.startsWith(KEY_SUB_SERVER_PREFIX)
            }
        ) {
            throw ProfileStorageException("Remove-all left subscription cleanup metadata behind")
        }
        mainStorage.allKeys().orEmpty()
            .filter { it.startsWith(KEY_REMOVE_ALL_INDEX_BACKUP_PREFIX) }
            .forEach(mainStorage::remove)
        mainStorage.remove(KEY_REMOVE_ALL_INDEX_BACKUP_MANIFEST)
        if (mainStorage.containsKey(KEY_REMOVE_ALL_INDEX_BACKUP_MANIFEST) ||
            mainStorage.allKeys().orEmpty().any { it.startsWith(KEY_REMOVE_ALL_INDEX_BACKUP_PREFIX) }
        ) {
            throw ProfileStorageException("Remove-all left its index backup journal behind")
        }
        mainStorage.remove(KEY_REMOVE_ALL_PENDING)
        if (mainStorage.containsKey(KEY_REMOVE_ALL_PENDING)) {
            throw ProfileStorageException("Could not clear completed remove-all journal")
        }
        count
    }

    /**
     * Removes invalid server configurations.
     *
     * @param guid The server GUID.
     * @return The number of server configurations removed.
     */
    fun removeInvalidServer(guid: String): Int {
        var count = 0
        if (guid.isNotEmpty()) {
            decodeServerAffiliationInfo(guid)?.let { aff ->
                if (aff.testDelayMillis < 0L) {
                    removeServer(guid)
                    count++
                }
            }
        } else {
            serverAffStorage.allKeys()?.forEach { key ->
                decodeServerAffiliationInfo(key)?.let { aff ->
                    if (aff.testDelayMillis < 0L) {
                        removeServer(key)
                        count++
                    }
                }
            }
        }
        return count
    }

    /**
     * Encodes the raw server configuration.
     *
     * @param guid The server GUID.
     * @param config The raw server configuration.
     */
    fun encodeServerRaw(guid: String, config: String) {
        withProfileIndexLock {
            if (subscriptionIdsForServerLocked(guid).any(::hasPendingSnapshotRestoreLocked)) {
                throw ProfileStorageException("Cannot update raw profile data while snapshot recovery is pending")
            }
            val subId = getSubscriptionId(decodeServerConfig(guid)?.subscriptionId)
            if (hasPendingSnapshotRestoreLocked(subId)) {
                throw ProfileStorageException("Cannot update raw profile data while snapshot recovery is pending")
            }
            requireStorageWrite(
                serverRawStorage.encode(guid, config),
                "Failed to save raw server configuration",
            )
        }
    }

    /**
     * Decodes the raw server configuration.
     *
     * @param guid The server GUID.
     * @return The raw server configuration.
     */
    fun decodeServerRaw(guid: String): String? {
        return serverRawStorage.decodeString(guid)
    }

    /**
     * Removes profile payloads that are provably absent from their raw SUB_SERVERS_* index.
     *
     * SUB_IDS and SUB are intentionally ignored: either store can be missing after MMKV
     * recovery while the group indexes still identify live profiles. If any group index or
     * profile payload needed for a decision is unreadable, that data is preserved.
     *
     * @return The number of profile payloads removed, or null if cleanup could not run safely.
     */
    internal fun removeOrphanedServerProfiles(): Int? = synchronized(mainStorage) {
        mainStorage.lock()
        try {
            val markerKeys = mainStorage.allKeys()
                ?: throw ProfileStorageException("Cannot inspect recovery markers before orphan cleanup")
            if (KEY_REMOVE_ALL_PENDING in markerKeys ||
                ProfileReplacement.hasPendingSubscriptionCleanup(
                    markerKeys.asList(),
                    KEY_SUBSCRIPTION_SNAPSHOT_CLEANUP_PREFIX,
                ) ||
                markerKeys.any { it.startsWith(KEY_SUBSCRIPTION_RESTORE_PREFIX) &&
                    !it.endsWith("_BACKUP_READY") && !it.endsWith("_APPLIED") }
            ) {
                Log.w(TAG, "Orphan profile cleanup is blocked while subscription recovery is pending")
                return@synchronized null
            }
            if (ProfileReplacement.hasEmptyServerIndexId(markerKeys.asList(), KEY_SUB_SERVER_PREFIX)) {
                Log.w(TAG, "Orphan profile cleanup is blocked by a malformed server-index key")
                return@synchronized null
            }
            val indexedServersBySubscription = markerKeys
                .asSequence()
                .filter { key -> key.startsWith(KEY_SUB_SERVER_PREFIX) }
                .associate { key ->
                    val subscriptionId = key.removePrefix(KEY_SUB_SERVER_PREFIX)
                    val json = mainStorage.decodeString(key)
                    val serverIds = if (json.isNullOrBlank()) {
                        null
                    } else {
                        JsonUtil.fromJsonSafe(json, Array<String>::class.java)?.toSet()
                    }
                    subscriptionId to serverIds
                }

            val profileIds = profileFullStorage.allKeys()
                ?: throw ProfileStorageException("Cannot enumerate profile payloads before orphan cleanup")
            val profiles = profileIds.map { guid ->
                StoredProfileReference(
                    guid = guid,
                    subscriptionId = decodeServerConfig(guid)?.subscriptionId,
                )
            }
            val orphans = OrphanProfileCleaner.findOrphans(
                profiles = profiles,
                indexedServersBySubscription = indexedServersBySubscription,
                selectedServer = getSelectServer(),
            ) ?: return@synchronized null

            if (orphans.isNotEmpty()) {
                val keys = orphans.toTypedArray()
                profileFullStorage.removeValuesForKeys(keys)
                serverAffStorage.removeValuesForKeys(keys)
                serverRawStorage.removeValuesForKeys(keys)
            }
            orphans.size
        } finally {
            mainStorage.unlock()
        }
    }

    //endregion

    //region Subscriptions

    private fun getSubscriptionId(subscriptionId: String?): String {
        return subscriptionId?.ifEmpty { DEFAULT_SUBSCRIPTION_ID } ?: DEFAULT_SUBSCRIPTION_ID
    }

    /** Must be called while holding the profile-index lock. */
    private fun subscriptionIdsForServerLocked(guid: String): Set<String> {
        val keys = mainStorage.allKeys()
            ?: throw ProfileStorageException("Cannot enumerate profile owners while storage keys are unreadable")
        if (ProfileReplacement.hasEmptyServerIndexId(keys.asList(), KEY_SUB_SERVER_PREFIX)) {
            throw ProfileStorageException("Cannot resolve profile ownership because a server index has an empty subscription ID")
        }
        val owners = linkedSetOf<String>()
        decodeServerConfig(guid)?.subscriptionId?.let { owners.add(getSubscriptionId(it)) }
        keys.filter { it.startsWith(KEY_SUB_SERVER_PREFIX) }.forEach { key ->
            val raw = mainStorage.decodeString(key)
                ?: throw ProfileStorageException("Cannot read profile ownership index $key")
            val ids = JsonUtil.fromJsonSafe(raw, Array<String>::class.java)
                ?: throw ProfileStorageException("Cannot decode profile ownership index $key")
            if (guid in ids) owners.add(key.removePrefix(KEY_SUB_SERVER_PREFIX))
        }
        return owners
    }

    /** Must be called while holding the profile-index lock. */
    private fun hasPendingSnapshotRestoreLocked(
        subscriptionId: String,
        allowPendingSubscriptionCleanup: Boolean = false,
    ): Boolean {
        if (mainStorage.containsKey(KEY_REMOVE_ALL_PENDING)) return true
        // Some callers update metadata by GUID and may not be able to resolve ownership
        // while a restore is between index phases. During recovery, block mutations globally
        // rather than allowing an unknown-owner GUID to bypass the per-subscription guard.
        val keys = mainStorage.allKeys()
            ?: throw ProfileStorageException("Cannot inspect snapshot recovery markers before profile mutation")
        val anyRestorePending = keys.any {
            it.startsWith(KEY_SUBSCRIPTION_RESTORE_PREFIX) &&
                !it.endsWith("_BACKUP_READY") && !it.endsWith("_APPLIED")
        }
        val normalizedId = getSubscriptionId(subscriptionId)
        val cleanupPending = normalizedId != DEFAULT_SUBSCRIPTION_ID &&
            mainStorage.containsKey(snapshotCleanupMarkerKey(normalizedId))
        return anyRestorePending ||
            (!allowPendingSubscriptionCleanup && cleanupPending) ||
            hasPendingSnapshotRestoreMarkerLocked(normalizedId)
    }

    /** Marker-only query used by the recovery UI; global clear is not a per-subscription restore. */
    private fun hasPendingSnapshotRestoreMarkerLocked(subscriptionId: String): Boolean {
        val normalizedId = getSubscriptionId(subscriptionId)
        return normalizedId != DEFAULT_SUBSCRIPTION_ID &&
            mainStorage.containsKey(snapshotRestoreMarkerKey(normalizedId))
    }

    /**
     * Initializes a missing subscription index while the caller holds the shared profile lock.
     * A present empty index is intentional; a present corrupt index must never be replaced
     * with a guessed list from the subscription payload store.
     */
    private fun initSubsListLocked() {
        if (mainStorage.containsKey(KEY_SUB_IDS)) {
            if (ProfileReplacement.decodeExistingServerIndex(
                    indexExists = true,
                    rawJson = mainStorage.decodeString(KEY_SUB_IDS),
                ) == null
            ) {
                Log.e(TAG, "Cannot initialize subscriptions from an unreadable SUB_IDS index; preserving stored data")
            }
            return
        }
        val storedIds = subStorage.allKeys() ?: run {
            Log.e(TAG, "Cannot initialize SUB_IDS because subscription keys are unreadable; preserving stored data")
            return
        }
        if (storedIds.isNotEmpty()) {
            requireStorageWrite(
                mainStorage.encode(KEY_SUB_IDS, JsonUtil.toJson(storedIds)),
                "Failed to initialize subscription index",
            )
        }
    }

    /**
     * Decodes subscriptions under the same cross-process lock used by index mutations.
     *
     * @return The list of subscriptions.
     */
    fun decodeSubscriptions(): List<SubscriptionCache> = withProfileIndexLock {
        decodeSubscriptionsLocked()
    }

    /** Must be called while holding the profile-index lock; avoids recursively locking MMKV. */
    private fun decodeSubscriptionsLocked(): List<SubscriptionCache> {
        initSubsListLocked()
        val subscriptions = mutableListOf<SubscriptionCache>()
        decodeSubsList().forEach { key ->
            val json = subStorage.decodeString(key)
            if (!json.isNullOrBlank()) {
                val item = JsonUtil.fromJsonSafe(json, SubscriptionItem::class.java) ?: SubscriptionItem()
                subscriptions.add(SubscriptionCache(key, item))
            }
        }
        return subscriptions
    }

    /**
     * Removes the subscription.
     *
     * @param subid The subscription ID.
     */
    /**
     * Reconstructs a legacy subscription's GUID list only from readable payloads that
     * explicitly name that subscription. Unreadable payloads are deliberately omitted: they
     * are not authorized for deletion and the orphan cleaner preserves undecodable payloads.
     * Caller must hold the profile-index lock.
     */
    private fun recoverLegacySubscriptionServerListLocked(subscriptionId: String): List<String> {
        val profileIds = profileFullStorage.allKeys()
            ?: throw ProfileStorageException("Cannot enumerate profile payloads for legacy subscription recovery")
        val owned = mutableListOf<String>()
        profileIds.forEach { guid ->
            val profile = decodeServerConfig(guid) ?: return@forEach
            if (getSubscriptionId(profile.subscriptionId) == subscriptionId) {
                owned.add(guid)
            }
        }
        return owned
    }

    fun removeSubscription(subid: String) {
        withProfileIndexLock {
            val normalizedId = getSubscriptionId(subid)
            if (normalizedId == DEFAULT_SUBSCRIPTION_ID) return@withProfileIndexLock
            val cleanupMarkerKey = snapshotCleanupMarkerKey(normalizedId)
            val otherRestorePending = mainStorage.allKeys()?.any { key ->
                key.startsWith(KEY_SUBSCRIPTION_RESTORE_PREFIX) &&
                    !key.endsWith("_BACKUP_READY") &&
                    !key.endsWith("_APPLIED") &&
                    key != snapshotRestoreMarkerKey(normalizedId)
            } ?: throw ProfileStorageException("Cannot inspect other recovery markers before subscription deletion")
            val deletionAlreadyCommitted = !mainStorage.containsKey(KEY_REMOVE_ALL_PENDING) &&
                !otherRestorePending &&
                mainStorage.containsKey(cleanupMarkerKey) &&
                !subStorage.containsKey(normalizedId)
            if (hasPendingSnapshotRestoreLocked(normalizedId, allowPendingSubscriptionCleanup = true) && !deletionAlreadyCommitted) {
                throw ProfileStorageException("Cannot remove a subscription while profile recovery is pending")
            }

            val serverIndexKey = serverListKey(normalizedId)
            val indexServerList = ProfileReplacement.decodeExistingServerIndex(
                indexExists = mainStorage.containsKey(serverIndexKey),
                rawJson = mainStorage.decodeString(serverIndexKey),
            ) ?: throw ProfileStorageException("Cannot remove subscription with an unreadable server index")
            // New cleanup markers carry the original server GUIDs so startup can finish
            // payload deletion even if the process died after publishing an empty index.
            // Legacy boolean markers fall back to the currently published index.
            val serverList = if (mainStorage.containsKey(cleanupMarkerKey)) {
                val markerValue = mainStorage.decodeString(cleanupMarkerKey)
                if (markerValue == null) {
                    // Only the historical boolean marker is eligible for the legacy fallback.
                    // An unreadable value of any other type must not silently lose original GUIDs.
                    if (mainStorage.decodeBool(cleanupMarkerKey, false)) {
                        if (indexServerList.isNotEmpty()) indexServerList
                        else recoverLegacySubscriptionServerListLocked(normalizedId)
                    } else throw ProfileStorageException("Cannot resume deletion with an unreadable cleanup marker")
                } else {
                    ProfileReplacement.decodeExistingServerIndex(true, markerValue)
                        ?: throw ProfileStorageException("Cannot resume deletion with an unreadable cleanup marker")
                }
            } else indexServerList
            val subsIndexExists = mainStorage.containsKey(KEY_SUB_IDS)
            val subsList = if (subsIndexExists) {
                ProfileReplacement.decodeExistingServerIndex(
                    indexExists = true,
                    rawJson = mainStorage.decodeString(KEY_SUB_IDS),
                ) ?: throw ProfileStorageException("Cannot remove subscription with an unreadable subscription index")
            } else {
                subStorage.allKeys()?.toList()
                    ?: throw ProfileStorageException("Cannot rebuild a missing subscription index during deletion")
            }
            val updatedSubsList = subsList.filterNot { it == normalizedId }

            // Publish the durable cleanup marker BEFORE the first index mutation. A process
            // death at any later point is therefore discoverable by startup cleanup. The marker
            // records the user's deletion intent, so startup resumes the deletion even if the
            // subscription record or one of its indexes still exists.
            val cleanupJournalJson = JsonUtil.toJson(serverList)
            requireStorageWrite(
                mainStorage.encode(cleanupMarkerKey, cleanupJournalJson),
                "Failed to mark subscription snapshot for cleanup",
            )
            if (mainStorage.decodeString(cleanupMarkerKey) != cleanupJournalJson) {
                throw ProfileStorageException("Subscription cleanup journal read-back verification failed")
            }

            // Commit indexes before deleting payloads. If either write fails, profile data and
            // the encrypted snapshot remain available for recovery.
            requireStorageWrite(
                persistServerList(emptyList(), normalizedId),
                "Failed to clear removed subscription server index",
            )
            if (!mainStorage.encode(KEY_SUB_IDS, JsonUtil.toJson(updatedSubsList))) {
                // Do not continue into destructive cleanup unless the first index mutation
                // has been rolled back. Preserve payloads and the snapshot on any failure.
                val rollback = runCatching {
                    requireStorageWrite(
                        persistServerList(serverList, normalizedId),
                        "Failed to restore subscription server index",
                    )
                    val restoredIndex = ProfileReplacement.decodeExistingServerIndex(
                        indexExists = mainStorage.containsKey(serverIndexKey),
                        rawJson = mainStorage.decodeString(serverIndexKey),
                    )
                    if (restoredIndex != serverList) {
                        throw ProfileStorageException("Subscription server index rollback read-back failed")
                    }
                }
                if (rollback.isFailure) {
                    Log.e(TAG, "Subscription index rollback failed; payload cleanup was skipped", rollback.exceptionOrNull())
                    throw ProfileStorageException("Subscription removal failed and its server index rollback also failed")
                }
                throw ProfileStorageException("Failed to remove subscription index entry")
            }

            encodeSettings("user_deleted_sub_$normalizedId", true)
            subStorage.remove(normalizedId)
            if (subStorage.containsKey(normalizedId)) {
                throw ProfileStorageException("Subscription record could not be removed; cleanup intent retained")
            }
            val selectedServer = getSelectServer()
            val otherSubscriptionServers = decodeServersInOtherSubscriptions(normalizedId)
            if (selectedServer != null && selectedServer in serverList &&
                otherSubscriptionServers?.contains(selectedServer) != true
            ) {
                // Keep selection when another subscription may still own this profile, or
                // when ownership cannot be established because an index is unreadable.
                if (otherSubscriptionServers != null) {
                    mainStorage.remove(KEY_SELECTED_SERVER)
                }
            }

            // Preserve payloads referenced by groups in other subscriptions. If another index is
            // unreadable, fail closed and leave the payloads orphaned rather than breaking groups.
            val referencedByOtherGroups = decodeServersReferencedByOtherGroups(normalizedId)
            val safeReferences = if (otherSubscriptionServers == null || referencedByOtherGroups == null) {
                null
            } else {
                referencedByOtherGroups
            }
            val removablePayloads = ProfileReplacement.findRemovablePayloads(
                replacedServers = serverList,
                replacementServers = emptySet(),
                protectedServer = null,
                serversReferencedByOtherGroups = safeReferences,
                protectedServers = otherSubscriptionServers.orEmpty(),
            )
            removeProfilePayloads(removablePayloads)
            // Keep the now-empty index visible until group-reference analysis has completed.
            // Removing it earlier makes decodeServersReferencedByOtherGroups fail closed and
            // would retain every payload as an orphan.
            mainStorage.remove(serverIndexKey)

            // Keep recovery markers until encrypted snapshot deletion has succeeded. If
            // deletion fails, the stale marker remains discoverable for a later cleanup pass
            // instead of silently orphaning an encrypted blob with no recovery metadata.
            try {
                subscriptionSnapshotRepository.delete(normalizedId)
            } catch (error: Throwable) {
                // The subscription record and indexes are already removed. Keep the durable
                // cleanup marker for startup retry, but let the caller finish updater cancellation
                // and default-subscription repair in this process.
                Log.e(TAG, "Subscription was removed; encrypted snapshot cleanup remains pending", error)
                return@withProfileIndexLock
            }
            removeMainKeyAndVerify(snapshotRestoreBackupReadyKey(normalizedId), "subscription restore backup marker")
            removeMainKeyAndVerify(snapshotRestoreAppliedKey(normalizedId), "subscription restore applied marker")
            removeMainKeyAndVerify(snapshotRestoreMarkerKey(normalizedId), "subscription restore marker")
            removeMainKeyAndVerify(snapshotCleanupMarkerKey(normalizedId), "subscription cleanup journal")
        }
    }

    /**
     * Encodes the subscription.
     *
     * @param guid The subscription GUID.
     * @param subItem The subscription item.
     */
    fun encodeSubscription(guid: String, subItem: SubscriptionItem): String {
        val key = guid.ifBlank { Utils.getUuid() }
        withProfileIndexLock {
            if (hasPendingSnapshotRestoreLocked(key)) {
                throw ProfileStorageException("Cannot create or update a subscription while profile recovery is pending")
            }
            val existedBefore = subStorage.containsKey(key)
            var previousJson: String? = null
            var previousIndexJson: String? = null
            var indexExistedBefore = false
            var indexWriteAttempted = false
            var indexRollbackSucceeded = true
            try {
                // Capture both sides of the transaction before touching either store.
                previousJson = if (existedBefore) {
                    subStorage.decodeString(key)
                        ?: throw ProfileStorageException("Cannot replace an unreadable existing subscription record")
                } else null
                indexExistedBefore = mainStorage.containsKey(KEY_SUB_IDS)
                previousIndexJson = if (indexExistedBefore) {
                    mainStorage.decodeString(KEY_SUB_IDS)
                        ?: throw ProfileStorageException("Cannot add subscription because SUB_IDS is unreadable")
                } else null
                val subsList = if (indexExistedBefore) {
                    ProfileReplacement.decodeExistingServerIndex(
                        indexExists = true,
                        rawJson = previousIndexJson,
                    )?.toMutableList()
                        ?: throw ProfileStorageException("Cannot add subscription because SUB_IDS is unreadable")
                } else {
                    subStorage.allKeys()?.toMutableList()
                        ?: throw ProfileStorageException("Cannot initialize subscription index because storage keys are unreadable")
                }
                val indexNeedsUpdate = ProfileReplacement.shouldPublishSubscriptionIndex(
                    indexExists = indexExistedBefore,
                    subscriptionAlreadyListed = key in subsList,
                )
                if (key !in subsList) subsList.add(key)
                requireStorageWrite(
                    subStorage.encode(key, JsonUtil.toJson(subItem)),
                    "Failed to save subscription record",
                )
                if (indexNeedsUpdate) {
                    indexWriteAttempted = true
                    requireStorageWrite(
                        mainStorage.encode(KEY_SUB_IDS, JsonUtil.toJson(subsList)),
                        "Failed to publish subscription index",
                    )
                }
            } catch (error: Throwable) {
                // Restore the index first so it cannot retain a newly-published ID whose
                // record is about to be removed. Preserve the distinction between a missing
                // index and a deliberately empty index.
                if (indexWriteAttempted) {
                    try {
                        if (indexExistedBefore) {
                            requireStorageWrite(
                                mainStorage.encode(KEY_SUB_IDS, previousIndexJson!!),
                                "Failed to roll back subscription index",
                            )
                            if (mainStorage.decodeString(KEY_SUB_IDS) != previousIndexJson) {
                                throw ProfileStorageException("Subscription index rollback verification failed")
                            }
                        } else {
                            mainStorage.remove(KEY_SUB_IDS)
                            if (mainStorage.containsKey(KEY_SUB_IDS)) {
                                throw ProfileStorageException("New subscription index rollback verification failed")
                            }
                        }
                    } catch (rollbackError: Throwable) {
                        indexRollbackSucceeded = false
                        error.addSuppressed(rollbackError)
                        Log.e(TAG, "Subscription index rollback failed; storage state is uncertain", rollbackError)
                    }
                }

                // Restore the exact previous record. For a new record, preserve it if the
                // index rollback failed: an uncertain index may already reference this ID.
                if (existedBefore && previousJson != null) {
                    try {
                        requireStorageWrite(subStorage.encode(key, previousJson), "Failed to roll back existing subscription record")
                        if (subStorage.decodeString(key) != previousJson) {
                            throw ProfileStorageException("Existing subscription rollback verification failed")
                        }
                    } catch (rollbackError: Throwable) {
                        error.addSuppressed(rollbackError)
                        Log.e(TAG, "Existing subscription rollback failed; storage state is uncertain", rollbackError)
                    }
                } else if (!existedBefore && indexRollbackSucceeded) {
                    try {
                        subStorage.remove(key)
                        if (subStorage.containsKey(key)) {
                            throw ProfileStorageException("New subscription rollback verification failed")
                        }
                    } catch (rollbackError: Throwable) {
                        error.addSuppressed(rollbackError)
                        Log.e(TAG, "New subscription rollback failed; storage state is uncertain", rollbackError)
                    }
                } else if (!existedBefore) {
                    error.addSuppressed(ProfileStorageException(
                        "New subscription record was preserved because its index rollback could not be verified",
                    ))
                    Log.e(TAG, "Preserved new subscription record because SUB_IDS rollback is uncertain")
                }
                throw error
            }
        }
        return key
    }
    /**
     * Decodes the subscription.
     *
     * @param subscriptionId The subscription ID.
     * @return The subscription item.
     */
    fun decodeSubscription(subscriptionId: String): SubscriptionItem? {
        val json = subStorage.decodeString(subscriptionId) ?: return null
        return JsonUtil.fromJsonSafe(json, SubscriptionItem::class.java)
    }

    /** Distinguishes a missing subscription from a present but unreadable record. */
    fun hasSubscriptionRecord(subscriptionId: String): Boolean =
        subStorage.containsKey(getSubscriptionId(subscriptionId))


    /**
     * Updates an existing subscription without recreating a record that was deleted by
     * another process while a background refresh was running.
     */
    fun updateSubscriptionIfPresent(
        subscriptionId: String,
        transform: (SubscriptionItem) -> Unit,
    ): Boolean = withProfileIndexLock {
        val normalizedId = getSubscriptionId(subscriptionId)
        if (hasPendingSnapshotRestoreLocked(normalizedId)) {
            Log.w(TAG, "Deferred subscription metadata update while profile recovery is pending")
            return@withProfileIndexLock false
        }
        if (!subStorage.containsKey(normalizedId)) {
            return@withProfileIndexLock false
        }
        val raw = subStorage.decodeString(normalizedId) ?: return@withProfileIndexLock false
        val item = JsonUtil.fromJsonSafe(raw, SubscriptionItem::class.java)
            ?: return@withProfileIndexLock false
        transform(item)
        requireStorageWrite(
            subStorage.encode(normalizedId, JsonUtil.toJson(item)),
            "Failed to update existing subscription record",
        )
        true
    }

    /** Replaces an existing subscription record without adding it back to SUB_IDS. */
    fun saveSubscriptionIfPresent(subscriptionId: String, item: SubscriptionItem): Boolean =
        withProfileIndexLock {
            val normalizedId = getSubscriptionId(subscriptionId)
            if (hasPendingSnapshotRestoreLocked(normalizedId)) {
                Log.w(TAG, "Deferred profile migration while snapshot recovery is pending")
                return@withProfileIndexLock false
            }
            if (!subStorage.containsKey(normalizedId)) {
                return@withProfileIndexLock false
            }
            requireStorageWrite(
                subStorage.encode(normalizedId, JsonUtil.toJson(item)),
                "Failed to save existing subscription record",
            )
            true
        }

    /**
     * Encodes the subscription list.
     *
     * @param subsList The list of subscription IDs.
     */
    fun encodeSubsList(subsList: MutableList<String>) {
        withProfileIndexLock {
            // Callers may hold a stale UI/background snapshot of the subscription order.
            // Never let that stale list republish an ID removed by another process.
            val storedIds = subStorage.allKeys()?.toSet()
                ?: throw ProfileStorageException("Cannot save subscription order because storage keys are unreadable")
            val requestedOrder = SubscriptionIndexCodec.filterExisting(
                subsList.map(::getSubscriptionId),
                storedIds,
            )
            val currentOrder = if (mainStorage.containsKey(KEY_SUB_IDS)) {
                ProfileReplacement.decodeExistingServerIndex(
                    indexExists = true,
                    rawJson = mainStorage.decodeString(KEY_SUB_IDS),
                ) ?: throw ProfileStorageException("Cannot preserve subscription order because the current index is unreadable")
            } else {
                emptyList()
            }
            // A stale UI order may omit a subscription created by another process after
            // the screen loaded. Preserve those live IDs after the requested ordering.
            val mergedOrder = (requestedOrder + currentOrder + storedIds.sorted()).distinct()
                .filter { it in storedIds }
            requireStorageWrite(
                mainStorage.encode(KEY_SUB_IDS, JsonUtil.toJson(mergedOrder)),
                "Failed to save subscription index",
            )
            val verifiedOrder = ProfileReplacement.decodeExistingServerIndex(
                indexExists = mainStorage.containsKey(KEY_SUB_IDS),
                rawJson = mainStorage.decodeString(KEY_SUB_IDS),
            )
            if (verifiedOrder != mergedOrder) {
                throw ProfileStorageException("Subscription index read-back verification failed")
            }
        }
    }

    /**
     * Decodes the subscription list.
     *
     * @return The list of subscription IDs.
     */
    fun decodeSubsList(): MutableList<String> {
        // Keep the first occurrence so a damaged index cannot produce duplicate Compose keys.
        return SubscriptionIndexCodec.decode(mainStorage.decodeString(KEY_SUB_IDS)).toMutableList()
    }

    //endregion

    //region Asset

    /**
     * Decodes the asset URLs.
     *
     * @return The list of asset URLs.
     */
    fun decodeAssetUrls(): List<AssetUrlCache> {
        val assetUrlItems = mutableListOf<AssetUrlCache>()
        assetStorage.allKeys()?.forEach { key ->
            val json = assetStorage.decodeString(key)
            if (!json.isNullOrBlank()) {
                val item = JsonUtil.fromJsonSafe(json, AssetUrlItem::class.java) ?: AssetUrlItem()
                assetUrlItems.add(AssetUrlCache(key, item))
            }
        }
        return assetUrlItems.sortedBy { it.assetUrl.addedTime }
    }

    /**
     * Removes the asset URL.
     *
     * @param assetid The asset ID.
     */
    fun removeAssetUrl(assetid: String) {
        assetStorage.remove(assetid)
    }

    /**
     * Encodes the asset.
     *
     * @param assetid The asset ID.
     * @param assetItem The asset item.
     */
    fun encodeAsset(assetid: String, assetItem: AssetUrlItem) {
        val key = assetid.ifBlank { Utils.getUuid() }
        assetStorage.encode(key, JsonUtil.toJson(assetItem))
    }

    /**
     * Decodes the asset.
     *
     * @param assetid The asset ID.
     * @return The asset item.
     */
    fun decodeAsset(assetid: String): AssetUrlItem? {
        val json = assetStorage.decodeString(assetid) ?: return null
        return JsonUtil.fromJsonSafe(json, AssetUrlItem::class.java)
    }

    //endregion

    //region Routing

    /**
     * Decodes the routing rulesets.
     *
     * @return The list of routing rulesets.
     */
    fun decodeRoutingRulesets(): MutableList<RulesetItem>? {
        val ruleset = settingsStorage.decodeString(PREF_ROUTING_RULESET)
        if (ruleset.isNullOrEmpty()) return null
        return JsonUtil.fromJsonSafe(ruleset, Array<RulesetItem>::class.java)?.toMutableList() ?: mutableListOf()
    }

    /**
     * Encodes the routing rulesets.
     *
     * @param rulesetList The list of routing rulesets.
     */
    fun encodeRoutingRulesets(rulesetList: MutableList<RulesetItem>?) {
        if (rulesetList.isNullOrEmpty())
            encodeSettings(PREF_ROUTING_RULESET, "")
        else
            encodeSettings(PREF_ROUTING_RULESET, JsonUtil.toJson(rulesetList))
    }

    //endregion

    //region settings
    /**
     * Encodes the settings.
     *
     * @param key The settings key.
     * @param value The settings value.
     * @return Whether the encoding was successful.
     */
    fun encodeSettings(key: String, value: String?): Boolean {
        return settingsStorage.encode(key, value)
    }

    /**
     * Encodes the settings.
     *
     * @param key The settings key.
     * @param value The settings value.
     * @return Whether the encoding was successful.
     */
    fun encodeSettings(key: String, value: Int): Boolean {
        return settingsStorage.encode(key, value)
    }

    /**
     * Encodes the settings.
     *
     * @param key The settings key.
     * @param value The settings value.
     * @return Whether the encoding was successful.
     */
    fun encodeSettings(key: String, value: Long): Boolean {
        return settingsStorage.encode(key, value)
    }

    /**
     * Encodes the settings.
     *
     * @param key The settings key.
     * @param value The settings value.
     * @return Whether the encoding was successful.
     */
    fun encodeSettings(key: String, value: Float): Boolean {
        return settingsStorage.encode(key, value)
    }

    /**
     * Encodes the settings.
     *
     * @param key The settings key.
     * @param value The settings value.
     * @return Whether the encoding was successful.
     */
    fun encodeSettings(key: String, value: Boolean): Boolean {
        return settingsStorage.encode(key, value)
    }

    /**
     * Encodes the settings.
     *
     * @param key The settings key.
     * @param value The settings value.
     * @return Whether the encoding was successful.
     */
    fun encodeSettings(key: String, value: MutableSet<String>): Boolean {
        return settingsStorage.encode(key, value)
    }

    /**
     * Decodes the settings string.
     *
     * @param key The settings key.
     * @return The settings value.
     */
    fun decodeSettingsString(key: String): String? {
        return settingsStorage.decodeString(key)
    }

    /**
     * Decodes the settings string.
     *
     * @param key The settings key.
     * @param defaultValue The default value.
     * @return The settings value.
     */
    fun decodeSettingsString(key: String, defaultValue: String?): String? {
        return settingsStorage.decodeString(key, defaultValue)
    }

    /**
     * Decodes the settings integer.
     *
     * @param key The settings key.
     * @param defaultValue The default value.
     * @return The settings value.
     */
    fun decodeSettingsInt(key: String, defaultValue: Int): Int {
        return settingsStorage.decodeInt(key, defaultValue)
    }

    /**
     * Decodes the settings long.
     *
     * @param key The settings key.
     * @param defaultValue The default value.
     * @return The settings value.
     */
    fun decodeSettingsLong(key: String, defaultValue: Long): Long {
        return settingsStorage.decodeLong(key, defaultValue)
    }

    /**
     * Decodes the settings float.
     *
     * @param key The settings key.
     * @param defaultValue The default value.
     * @return The settings value.
     */
    fun decodeSettingsFloat(key: String, defaultValue: Float): Float {
        return settingsStorage.decodeFloat(key, defaultValue)
    }

    /**
     * Decodes the settings boolean.
     *
     * @param key The settings key.
     * @return The settings value.
     */
    fun decodeSettingsBool(key: String): Boolean {
        return settingsStorage.decodeBool(key, false)
    }

    /**
     * Decodes the settings boolean.
     *
     * @param key The settings key.
     * @param defaultValue The default value.
     * @return The settings value.
     */
    fun decodeSettingsBool(key: String, defaultValue: Boolean): Boolean {
        return settingsStorage.decodeBool(key, defaultValue)
    }

    /**
     * Decodes the settings string set.
     *
     * @param key The settings key.
     * @return The settings value.
     */
    fun decodeSettingsStringSet(key: String): MutableSet<String>? {
        return settingsStorage.decodeStringSet(key)
    }


    /**
     * Encodes the start on boot setting.
     *
     * @param startOnBoot Whether to start on boot.
     */
    fun encodeStartOnBoot(startOnBoot: Boolean) {
        encodeSettings(PREF_IS_BOOTED, startOnBoot)
    }

    /**
     * Decodes the start on boot setting.
     *
     * @return Whether to start on boot.
     */
    fun decodeStartOnBoot(): Boolean {
        return decodeSettingsBool(PREF_IS_BOOTED, false)
    }

    //endregion

    //region WebDAV

    /**
     * Encodes the WebDAV config as JSON into storage.
     */
    fun encodeWebDavConfig(config: WebDavConfig): Boolean {
        return mainStorage.encode(KEY_WEBDAV_CONFIG, JsonUtil.toJson(config))
    }

    /**
     * Decodes the WebDAV config from storage.
     */
    fun decodeWebDavConfig(): WebDavConfig? {
        val json = mainStorage.decodeString(KEY_WEBDAV_CONFIG) ?: return null
        return JsonUtil.fromJsonSafe(json, WebDavConfig::class.java)
    }

    //endregion

    //region Bunker Traffic Speed Sharing

    private const val KEY_TRAFFIC_DOWN_BPS = "bunker_traffic_down_bps"
    private const val KEY_TRAFFIC_UP_BPS = "bunker_traffic_up_bps"
    private const val KEY_TRAFFIC_TIMESTAMP = "bunker_traffic_timestamp"

    fun encodeTrafficSpeed(downBps: Long, upBps: Long) {
        mainStorage.encode(KEY_TRAFFIC_DOWN_BPS, downBps)
        mainStorage.encode(KEY_TRAFFIC_UP_BPS, upBps)
        mainStorage.encode(KEY_TRAFFIC_TIMESTAMP, System.currentTimeMillis())
    }

    fun decodeTrafficSpeed(): Pair<Long, Long> {
        val timestamp = mainStorage.decodeLong(KEY_TRAFFIC_TIMESTAMP, 0L)
        if (System.currentTimeMillis() - timestamp > 4000L) {
            return Pair(0L, 0L)
        }
        val down = mainStorage.decodeLong(KEY_TRAFFIC_DOWN_BPS, 0L)
        val up = mainStorage.decodeLong(KEY_TRAFFIC_UP_BPS, 0L)
        return Pair(down, up)
    }

    //endregion

    //region Compose helpers for Settings

    /**
     * MMKV-backed String state, auto-persists and notifies on change.
     */
    @Composable
    fun rememberMmkvString(
        key: String,
        default: String = ""
    ): MutableState<String> {
        val state = remember(key) {
            mutableStateOf(decodeSettingsString(key, default) ?: default)
        }

        LaunchedEffect(key) {
            snapshotFlow { state.value }
                .drop(1)
                .distinctUntilChanged()
                .collectLatest { value ->
                    encodeSettings(key, value)
                    SettingsChangeManager.notifySettingChanged(key)
                }
        }
        return state
    }

    /**
     * MMKV-backed Boolean state, auto-persists and notifies on change.
     */
    @Composable
    fun rememberMmkvBool(
        key: String,
        default: Boolean = false
    ): MutableState<Boolean> {
        val state = remember(key) {
            mutableStateOf(decodeSettingsBool(key, default))
        }

        LaunchedEffect(key) {
            snapshotFlow { state.value }
                .drop(1)
                .distinctUntilChanged()
                .collectLatest { value ->
                    encodeSettings(key, value)
                    SettingsChangeManager.notifySettingChanged(key)
                }
        }
        return state
    }

    //endregion
}
