package com.v2ray.ang.ui.subscription

import android.app.Application
import android.graphics.Bitmap
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.dto.SubscriptionUpdateMessage
import com.v2ray.ang.dto.entities.SubscriptionCache
import com.v2ray.ang.dto.entities.SubscriptionItem
import com.v2ray.ang.extension.moveItem
import com.v2ray.ang.handler.AngConfigManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsChangeManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.helper.MessageHelper
import com.v2ray.ang.ui.base.BaseViewModel
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.QRCodeDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class LastGoodSnapshotInfo(
    val createdAtMillis: Long,
    val profileCount: Int,
)

class SubscriptionsViewModel(application: Application) : BaseViewModel(application) {
    private var qrCodeJob: Job? = null
    private val _qrCode = MutableStateFlow<Bitmap?>(null)
    internal val qrCode = _qrCode.asStateFlow()
    private val subscriptions: MutableList<SubscriptionCache> =
        MmkvManager.decodeSubscriptions().toMutableList()

    private val _subsFlow = MutableStateFlow(subscriptions.toList())
    val subsFlow: StateFlow<List<SubscriptionCache>> = _subsFlow.asStateFlow()
    private val _lastGoodSnapshots = MutableStateFlow<Map<String, LastGoodSnapshotInfo>>(emptyMap())
    val lastGoodSnapshots: StateFlow<Map<String, LastGoodSnapshotInfo>> = _lastGoodSnapshots.asStateFlow()
    private val _pendingSnapshotRecoveries = MutableStateFlow<Set<String>>(emptySet())
    val pendingSnapshotRecoveries: StateFlow<Set<String>> = _pendingSnapshotRecoveries.asStateFlow()
    private val _pendingRemoveAllRecoveryState = MutableStateFlow<String?>(null)
    val pendingRemoveAllRecoveryState: StateFlow<String?> = _pendingRemoveAllRecoveryState.asStateFlow()
    private val _pendingSnapshotCleanups = MutableStateFlow<Set<String>>(emptySet())
    val pendingSnapshotCleanups: StateFlow<Set<String>> = _pendingSnapshotCleanups.asStateFlow()
    private val _malformedSnapshotCleanupMarker = MutableStateFlow(false)
    val malformedSnapshotCleanupMarker: StateFlow<Boolean> = _malformedSnapshotCleanupMarker.asStateFlow()
    private val _snapshotCleanupStateUnreadable = MutableStateFlow(false)
    val snapshotCleanupStateUnreadable: StateFlow<Boolean> = _snapshotCleanupStateUnreadable.asStateFlow()
    private var cleanupRetryRunning = false
    private val _removeAllRecoveryRetryFailed = MutableStateFlow(false)
    val removeAllRecoveryRetryFailed: StateFlow<Boolean> = _removeAllRecoveryRetryFailed.asStateFlow()
    private var snapshotPreviewJob: Job? = null

    fun getAll(): List<SubscriptionCache> = subscriptions.toList()

    fun reload() {
        subscriptions.clear()
        subscriptions.addAll(MmkvManager.decodeSubscriptions())
        _subsFlow.value = subscriptions.toList()
        refreshLastGoodSnapshots()
    }

    private fun refreshLastGoodSnapshots() {
        snapshotPreviewJob?.cancel()
        val subscriptionIds = subscriptions.map { it.guid }
        snapshotPreviewJob = viewModelScope.launch(Dispatchers.IO) {
            val previews = linkedMapOf<String, LastGoodSnapshotInfo>()
            val pending = linkedSetOf<String>()
            try {
                // Include restore markers whose subscription row or SUB_IDS entry is missing.
                // These orphan transactions still hold the global profile mutation barrier.
                pending.addAll(MmkvManager.getPendingSnapshotRestoreIds())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to enumerate snapshot recovery markers", error)
            }

            subscriptionIds.forEach { id ->
                currentCoroutineContext().ensureActive()
                try {
                    MmkvManager.getLastGoodSnapshotPreview(id)?.let { preview ->
                        previews[id] = LastGoodSnapshotInfo(preview.createdAtMillis, preview.profileCount)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    // A preview read failure must not prevent recovery-marker inspection.
                    LogUtil.e(AppConfig.TAG, "Failed to read last-good snapshot preview for $id", error)
                }

                currentCoroutineContext().ensureActive()
                try {
                    if (MmkvManager.hasPendingSnapshotRestore(id)) pending.add(id)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    // Unknown recovery state is displayed as pending, never silently hidden.
                    pending.add(id)
                    LogUtil.e(AppConfig.TAG, "Could not inspect snapshot recovery for $id; keeping recovery visible", error)
                }
            }

            val removeAllState = try {
                MmkvManager.getPendingRemoveAllRecoveryState()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to inspect remove-all recovery state", error)
                "UNREADABLE"
            }
            val cleanupState = try {
                MmkvManager.getPendingSnapshotCleanupState()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to inspect subscription cleanup journals", error)
                null
            }
            val cleanupIds = cleanupState?.subscriptionIds.orEmpty()
            val malformedCleanup = cleanupState?.hasMalformedMarker ?: true

            currentCoroutineContext().ensureActive()
            _lastGoodSnapshots.value = previews
            _pendingSnapshotRecoveries.value = pending
            _pendingRemoveAllRecoveryState.value = removeAllState
            _pendingSnapshotCleanups.value = cleanupIds
            _malformedSnapshotCleanupMarker.value = malformedCleanup
            _snapshotCleanupStateUnreadable.value = cleanupState == null
            if (removeAllState == null) _removeAllRecoveryRetryFailed.value = false
        }
    }

    fun discardPendingSnapshotRestore(subscriptionId: String) {
        launchLoading {
            val discarded = withContext(Dispatchers.IO) {
                MmkvManager.discardPendingSnapshotRestore(subscriptionId)
            }
            if (discarded) {
                toastSuccess(R.string.toast_snapshot_recovery_discarded)
                reload()
            } else {
                toastError(R.string.toast_snapshot_recovery_discard_failed)
                reload()
            }
        }
    }

    fun retryPendingSnapshotCleanup() {
        if (cleanupRetryRunning) return
        cleanupRetryRunning = true
        launchLoading {
            try {
                val state = withContext(Dispatchers.IO) {
                    MmkvManager.cleanupOrphanedSubscriptionSnapshots()
                    MmkvManager.getPendingSnapshotCleanupState()
                }
                if (state.subscriptionIds.isEmpty() && !state.hasMalformedMarker) {
                    toastSuccess(R.string.toast_subscription_cleanup_recovered)
                } else {
                    toastError(R.string.toast_subscription_cleanup_pending)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to retry subscription cleanup recovery", error)
                toastError(R.string.toast_subscription_cleanup_pending)
            } finally {
                cleanupRetryRunning = false
                reload()
            }
        }
    }

    fun discardMalformedSnapshotCleanupMarker() {
        launchLoading {
            try {
                val discarded = withContext(Dispatchers.IO) {
                    MmkvManager.discardMalformedSnapshotCleanupMarker()
                }
                if (discarded) {
                    toastSuccess(R.string.toast_malformed_cleanup_marker_discarded)
                } else {
                    toastError(R.string.toast_malformed_cleanup_marker_discard_failed)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to discard malformed subscription cleanup marker", error)
                toastError(R.string.toast_malformed_cleanup_marker_discard_failed)
            } finally {
                reload()
            }
        }
    }

    fun retryPendingRemoveAllRecovery() {
        launchLoading {
            val recovered = withContext(Dispatchers.IO) {
                MmkvManager.retryPendingRemoveAllRecovery()
            }
            _removeAllRecoveryRetryFailed.value = !recovered
            if (recovered) {
                toastSuccess(R.string.toast_remove_all_recovery_completed)
            } else {
                toastError(R.string.toast_remove_all_recovery_failed)
            }
            reload()
        }
    }

    /** User-confirmed destructive escape hatch for an unreadable/incomplete remove-all journal. */
    fun forceCompletePendingRemoveAllRecovery() {
        launchLoading {
            val recovered = withContext(Dispatchers.IO) {
                MmkvManager.forceCompletePendingRemoveAllRecovery()
            }
            if (recovered) {
                toastSuccess(R.string.toast_remove_all_emergency_completed)
            } else {
                toastError(R.string.toast_remove_all_emergency_failed)
            }
            reload()
        }
    }

    fun restoreLastGoodSnapshot(subscriptionId: String) {
        launchLoading {
            val restored = withContext(Dispatchers.IO) {
                MmkvManager.restoreLastGoodSnapshot(subscriptionId)
            }
            if (restored) {
                SettingsChangeManager.makeSetupGroupTab()
                toastSuccess(R.string.toast_snapshot_restored)
                reload()
            } else {
                toastError(R.string.toast_snapshot_restore_failed)
            }
        }
    }

    fun remove(subId: String): Boolean {
        if (subscriptions.none { it.guid == subId }) return false
        return try {
            SettingsManager.removeSubscriptionWithDefault(subId)
            subscriptions.removeAll { it.guid == subId }
            _lastGoodSnapshots.value = _lastGoodSnapshots.value - subId
            SettingsChangeManager.makeSetupGroupTab()
            _subsFlow.value = subscriptions.toList()
            true
        } catch (error: Exception) {
            LogUtil.e(AppConfig.TAG, "Subscription removal may have committed before a follow-up step failed: $subId", error)
            // Reload even on failure: deletion can commit before updater cancellation or
            // default-subscription repair fails, and the in-memory list must not lie.
            runCatching { reload() }
                .onFailure { LogUtil.e(AppConfig.TAG, "Failed to reload subscriptions after removal error", it) }
            toastError(R.string.toast_failure)
            false
        }
    }

    fun update(subId: String, item: SubscriptionItem) {
        val idx = subscriptions.indexOfFirst { it.guid == subId }
        if (idx < 0) return
        val saved = runCatching { MmkvManager.saveSubscriptionIfPresent(subId, item) }
            .onFailure { LogUtil.e(AppConfig.TAG, "Failed to persist subscription edit $subId", it) }
            .getOrDefault(false)
        if (!saved) {
            toastError(R.string.toast_failure)
            runCatching { reload() }
                .onFailure { LogUtil.e(AppConfig.TAG, "Failed to reload subscriptions after update error", it) }
            return
        }
        subscriptions[idx] = SubscriptionCache(subId, item)
        SettingsChangeManager.makeSetupGroupTab()
        _subsFlow.value = subscriptions.toList()
    }

    internal fun shareQRCode(url: String) {
        dismissQRCode()
        qrCodeJob = viewModelScope.launch {
            val bitmap = withContext(Dispatchers.Default) { QRCodeDecoder.createQRCode(url) }
            if (bitmap == null) toastError(R.string.toast_failure)
            _qrCode.value = bitmap
        }
    }

    internal fun dismissQRCode() {
        qrCodeJob?.cancel()
        qrCodeJob = null
        _qrCode.value = null
    }

    fun move(fromPosition: Int, toPosition: Int) {
        val previousOrder = subscriptions.toList()
        if (!subscriptions.moveItem(fromPosition, toPosition)) return
        try {
            MmkvManager.encodeSubsList(subscriptions.mapTo(mutableListOf()) { it.guid })
            SettingsChangeManager.makeSetupGroupTab()
            _subsFlow.value = subscriptions.toList()
        } catch (error: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to persist subscription order", error)
            subscriptions.clear()
            subscriptions.addAll(previousOrder)
            _subsFlow.value = subscriptions.toList()
            toastError(R.string.toast_failure)
        }
    }

    fun updateSubscriptions() {
        val autoTestAfterUpdateSubscription = MmkvManager.decodeSettingsBool(AppConfig.PREF_AUTO_TEST_AFTER_UPDATE_SUBSCRIPTION, false)

        if (autoTestAfterUpdateSubscription) {
            updateSubscriptionsMore()
        } else {
            updateSubscriptionsOnly()
        }
    }

    fun updateSubscriptionsOnly() {
        launchLoading {
            try {
                val result = withContext(Dispatchers.IO) {
                    AngConfigManager.updateConfigViaSubAll()
                }

                when {
                    result.successCount + result.failureCount + result.skipCount == 0 ->
                        toast(R.string.title_update_subscription_no_subscription)

                    result.successCount > 0 && result.failureCount + result.skipCount == 0 ->
                        toast(
                            getQuantityString(
                                R.plurals.title_update_config_count,
                                result.configCount,
                                result.configCount,
                            )
                        )

                    else ->
                        toast(getString(R.string.title_update_subscription_result, result.configCount, result.successCount, result.failureCount, result.skipCount))
                }
                if (result.configCount > 0) {
                    SettingsChangeManager.makeSetupGroupTab()
                }
                reload()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Subscription update failed", e)
                toastError(R.string.toast_failure)
            }
        }
    }

    fun updateSubscriptionsMore() {
        SettingsChangeManager.makeSetupGroupTab()
        val subIds = MmkvManager.decodeSubscriptions()
            .filter { it.subscription.enabled && it.subscription.url.isNotEmpty() }
            .map { it.guid }

        if (subIds.isNotEmpty()) {
            MessageHelper.sendMsg2SubscriptionService(app, SubscriptionUpdateMessage(AppConfig.MSG_SUB_UPDATE_START, false, subIds))
        }

        toast(R.string.subscription_updater_job_tips)
    }
}
