package com.v2ray.ang.ui.subscription

import android.content.Intent
import android.os.Bundle
import androidx.activity.viewModels
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.platform.LocalContext
import com.v2ray.ang.extension.toast
import com.v2ray.ang.handler.SettingsChangeManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.MmkvManager.rememberMmkvBool
import com.v2ray.ang.ui.base.BaseComponentActivity
import com.v2ray.ang.ui.compose.AppTopBar
import com.v2ray.ang.ui.compose.DeleteConfirmDialog
import com.v2ray.ang.ui.compose.ItemDivider
import com.v2ray.ang.ui.compose.NavigationBarsBottomPadding
import com.v2ray.ang.ui.compose.QRCodeDialog
import com.v2ray.ang.ui.compose.ReorderableListItem
import com.v2ray.ang.ui.compose.SelectListDialog
import com.v2ray.ang.ui.compose.SettingsSwitchItem
import com.v2ray.ang.ui.compose.verticalScrollbar
import com.v2ray.ang.util.Utils
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

private enum class SubscriptionShareAction(@StringRes val labelRes: Int) {
    QRCode(R.string.share_subscription_qrcode),
    Clipboard(R.string.share_subscription_clipboard)
}

private data class SubscriptionDeleteTarget(val guid: String, val name: String)
private data class SnapshotRestoreTarget(val guid: String, val name: String, val createdAtMillis: Long, val profileCount: Int)

class SubSettingActivity : BaseComponentActivity() {
    private val viewModel: SubscriptionsViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
    }

    @Composable
    override fun ScreenContent() {
        val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
        SubSettingScreen(
            viewModel = viewModel,
            isLoading = isLoading,
            onBackClick = { finish() },
            onAddClick = { startActivity(Intent(this, SubEditActivity::class.java)) },
            onSubUpdate = { viewModel.updateSubscriptions() },
            onEditSub = { subId ->
                startActivity(Intent(this, SubEditActivity::class.java).putExtra("subId", subId))
            },
            onRemoveSub = { subId -> removeSub(subId) },
            onRestoreSnapshot = viewModel::restoreLastGoodSnapshot,
            onDiscardSnapshotRecovery = viewModel::discardPendingSnapshotRestore,
            onForceCompleteRemoveAllRecovery = viewModel::forceCompletePendingRemoveAllRecovery,
            onShareQRCode = viewModel::shareQRCode,
            onShareClipboard = { url ->
                Utils.setClipboard(this, url)
                toast(getString(R.string.toast_success))
            }
        )
    }

    override fun onResume() {
        super.onResume()
        viewModel.reload()
    }

    private fun removeSub(subId: String) {
        viewModel.remove(subId)
    }
}

@Composable
fun SubSettingScreen(
    viewModel: SubscriptionsViewModel,
    isLoading: Boolean,
    onBackClick: () -> Unit,
    onAddClick: () -> Unit,
    onSubUpdate: () -> Unit,
    onEditSub: (String) -> Unit,
    onRemoveSub: (String) -> Unit,
    onRestoreSnapshot: (String) -> Unit,
    onDiscardSnapshotRecovery: (String) -> Unit,
    onForceCompleteRemoveAllRecovery: () -> Unit,
    onShareQRCode: (String) -> Unit,
    onShareClipboard: (String) -> Unit
) {
    val context = LocalContext.current
    val subscriptions by viewModel.subsFlow.collectAsStateWithLifecycle()
    val snapshotPreviews by viewModel.lastGoodSnapshots.collectAsStateWithLifecycle()
    val pendingSnapshotRecoveries by viewModel.pendingSnapshotRecoveries.collectAsStateWithLifecycle()
    val pendingSnapshotCleanups by viewModel.pendingSnapshotCleanups.collectAsStateWithLifecycle()
    val malformedSnapshotCleanupMarker by viewModel.malformedSnapshotCleanupMarker.collectAsStateWithLifecycle()
    val snapshotCleanupStateUnreadable by viewModel.snapshotCleanupStateUnreadable.collectAsStateWithLifecycle()
    val pendingRemoveAllRecoveryState by viewModel.pendingRemoveAllRecoveryState.collectAsStateWithLifecycle()
    val removeAllRecoveryRetryFailed by viewModel.removeAllRecoveryRetryFailed.collectAsStateWithLifecycle()
    val listedSubscriptionIds = subscriptions.map { it.guid }.toSet()
    val orphanRecoveryIds = pendingSnapshotRecoveries.filterNot { it in listedSubscriptionIds }.sorted()
    var showUpdateDialog by remember { mutableStateOf(false) }
    var removeTarget by remember { mutableStateOf<SubscriptionDeleteTarget?>(null) }
    var restoreTarget by remember { mutableStateOf<SnapshotRestoreTarget?>(null) }
    var discardRecoveryTarget by remember { mutableStateOf<SubscriptionDeleteTarget?>(null) }
    var showForceRemoveAllRecoveryDialog by remember { mutableStateOf(false) }
    var showDiscardMalformedCleanupDialog by remember { mutableStateOf(false) }
    var forceWipeAcknowledged by remember { mutableStateOf(false) }
    val confirmRemove = MmkvManager.decodeSettingsBool(AppConfig.PREF_CONFIRM_REMOVE, false)

    var shareTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    val qrCodeBitmap by viewModel.qrCode.collectAsStateWithLifecycle()

    val lazyListState = rememberLazyListState()
    val reorderableState = rememberReorderableLazyListState(lazyListState) { from, to ->
        viewModel.move(from.index, to.index)
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            AppTopBar(
                title = stringResource(R.string.title_sub_setting),
                onBackClick = onBackClick,
                isLoading = isLoading,
                actions = {
                    IconButton(onClick = onAddClick) {
                        Icon(painterResource(R.drawable.ic_add_24dp), contentDescription = stringResource(R.string.acc_add_subscription))
                    }
                    IconButton(onClick = { showUpdateDialog = true }) {
                        Icon(painterResource(R.drawable.ic_restore_24dp), contentDescription = stringResource(R.string.acc_update_subscriptions))
                    }
                }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            state = lazyListState,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScrollbar(lazyListState),
            contentPadding = NavigationBarsBottomPadding()
        ) {
            if (pendingRemoveAllRecoveryState != null) {
                item(key = "pending-remove-all-recovery") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.title_remove_all_recovery),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Text(
                            text = stringResource(
                                R.string.summary_remove_all_recovery,
                                pendingRemoveAllRecoveryState ?: "UNKNOWN",
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        TextButton(onClick = viewModel::retryPendingRemoveAllRecovery) {
                            Text(stringResource(R.string.action_retry_remove_all_recovery))
                        }
                        if (pendingRemoveAllRecoveryState == "UNREADABLE" ||
                            pendingRemoveAllRecoveryState == "UNKNOWN" ||
                            removeAllRecoveryRetryFailed
                        ) {
                            TextButton(onClick = {
                                forceWipeAcknowledged = false
                                showForceRemoveAllRecoveryDialog = true
                            }) {
                                Text(
                                    text = stringResource(R.string.action_force_complete_remove_all_recovery),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                    ItemDivider()
                }
            }
            if (pendingSnapshotCleanups.isNotEmpty() || malformedSnapshotCleanupMarker) {
                item(key = "pending-subscription-cleanup-journals") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.title_pending_subscription_cleanup),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Text(
                            text = stringResource(R.string.summary_pending_subscription_cleanup),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (snapshotCleanupStateUnreadable) {
                            Text(
                                text = stringResource(R.string.summary_subscription_cleanup_unreadable),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        } else if (pendingSnapshotCleanups.isNotEmpty()) {
                            Text(
                                text = pendingSnapshotCleanups.sorted().joinToString(", "),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (malformedSnapshotCleanupMarker && !snapshotCleanupStateUnreadable) {
                            Text(
                                text = stringResource(R.string.summary_malformed_subscription_cleanup),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        TextButton(
                            onClick = viewModel::retryPendingSnapshotCleanup,
                            enabled = !isLoading,
                        ) {
                            Text(stringResource(R.string.action_retry_subscription_cleanup))
                        }
                        if (malformedSnapshotCleanupMarker && !snapshotCleanupStateUnreadable) {
                            TextButton(
                                onClick = { showDiscardMalformedCleanupDialog = true },
                                enabled = !isLoading,
                            ) {
                                Text(stringResource(R.string.action_discard_malformed_cleanup_marker))
                            }
                        }
                    }
                    ItemDivider()
                }
            }
            if (orphanRecoveryIds.isNotEmpty()) {
                item(key = "orphan-snapshot-recovery-markers") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.title_discard_snapshot_recovery),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        orphanRecoveryIds.forEach { orphanId ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(orphanId, style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        text = stringResource(R.string.orphan_snapshot_recovery_description),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                                TextButton(onClick = {
                                    discardRecoveryTarget = SubscriptionDeleteTarget(
                                        orphanId,
                                        "Orphan recovery $orphanId",
                                    )
                                }) {
                                    Text(stringResource(R.string.action_discard_recovery))
                                }
                            }
                        }
                    }
                    ItemDivider()
                }
            }
            itemsIndexed(
                items = subscriptions,
                key = { _, item -> item.guid }
            ) { _, subCache ->
                ReorderableItem(reorderableState, key = subCache.guid) { isDragging ->
                    ReorderableListItem(
                        scope = this,
                        isDragging = isDragging
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = subCache.subscription.remarks,
                                    style = MaterialTheme.typography.bodyLarge,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (subCache.subscription.url.isNotEmpty()) {
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = subCache.subscription.url,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = Utils.formatTimestamp(subCache.subscription.lastUpdated),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            Column(
                                horizontalAlignment = Alignment.End,
                                modifier = Modifier.padding(start = 8.dp)
                            ) {
                                Row {
                                    if (subCache.subscription.url.isNotEmpty()) {
                                        IconButton(onClick = {
                                            shareTarget = Pair(subCache.guid, subCache.subscription.url)
                                        }) {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_share_24dp),
                                                contentDescription = stringResource(R.string.acc_share_subscription)
                                            )
                                        }
                                    }
                                    snapshotPreviews[subCache.guid]?.let { preview ->
                                        IconButton(onClick = {
                                            restoreTarget = SnapshotRestoreTarget(
                                                guid = subCache.guid,
                                                name = subCache.subscription.remarks,
                                                createdAtMillis = preview.createdAtMillis,
                                                profileCount = preview.profileCount,
                                            )
                                        }) {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_restore_24dp),
                                                contentDescription = stringResource(R.string.acc_restore_subscription_snapshot)
                                            )
                                        }
                                    }
                                    if (subCache.guid in pendingSnapshotRecoveries) {
                                        IconButton(onClick = {
                                            discardRecoveryTarget = SubscriptionDeleteTarget(
                                                subCache.guid,
                                                subCache.subscription.remarks,
                                            )
                                        }) {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_delete_24dp),
                                                contentDescription = stringResource(R.string.acc_discard_snapshot_recovery)
                                            )
                                        }
                                    }
                                    IconButton(onClick = { onEditSub(subCache.guid) }) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_edit_24dp),
                                            contentDescription = stringResource(R.string.acc_edit)
                                        )
                                    }
                                    IconButton(onClick = {
                                        if (confirmRemove) removeTarget = SubscriptionDeleteTarget(subCache.guid, subCache.subscription.remarks)
                                        else onRemoveSub(subCache.guid)
                                    }) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_delete_24dp),
                                            contentDescription = stringResource(R.string.acc_delete)
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                Switch(
                                    checked = subCache.subscription.enabled,
                                    onCheckedChange = { checked ->
                                        val updated = subCache.subscription.copy()
                                        updated.enabled = checked
                                        viewModel.update(subCache.guid, updated)
                                    },
                                    modifier = Modifier.scale(0.7f),
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = MaterialTheme.colorScheme.onSecondary,
                                        checkedTrackColor = MaterialTheme.colorScheme.secondary
                                    )
                                )
                            }
                        }
                    }
                    ItemDivider()
                }
            }
        }
    }

    if (shareTarget != null) {
        val (_, url) = shareTarget!!
        SelectListDialog(
            options = SubscriptionShareAction.entries,
            optionText = { stringResource(it.labelRes) },
            onSelected = { action ->
                shareTarget = null
                when (action) {
                    SubscriptionShareAction.QRCode -> onShareQRCode(url)
                    SubscriptionShareAction.Clipboard -> onShareClipboard(url)
                }
            },
            onDismiss = { shareTarget = null }
        )
    }

    // QR Code Dialog
    if (qrCodeBitmap != null) {
        QRCodeDialog(
            bitmap = qrCodeBitmap,
            onDismiss = viewModel::dismissQRCode
        )
    }

    removeTarget?.let { target ->
        DeleteConfirmDialog(
            message = stringResource(R.string.confirm_delete_subscription_group),
            itemName = target.name,
            onConfirm = {
                removeTarget = null
                onRemoveSub(target.guid)
            },
            onDismiss = { removeTarget = null }
        )
    }

    discardRecoveryTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { discardRecoveryTarget = null },
            title = { Text(stringResource(R.string.title_discard_snapshot_recovery)) },
            text = {
                Column {
                    Text(target.name)
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(stringResource(R.string.confirm_discard_snapshot_recovery))
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    discardRecoveryTarget = null
                    onDiscardSnapshotRecovery(target.guid)
                }) {
                    Text(stringResource(R.string.action_discard_recovery))
                }
            },
            dismissButton = {
                TextButton(onClick = { discardRecoveryTarget = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    if (showDiscardMalformedCleanupDialog) {
        AlertDialog(
            onDismissRequest = { showDiscardMalformedCleanupDialog = false },
            title = { Text(stringResource(R.string.title_discard_malformed_cleanup_marker)) },
            text = { Text(stringResource(R.string.confirm_discard_malformed_cleanup_marker)) },
            confirmButton = {
                TextButton(
                    enabled = !isLoading,
                    onClick = {
                        showDiscardMalformedCleanupDialog = false
                        viewModel.discardMalformedSnapshotCleanupMarker()
                    },
                ) {
                    Text(stringResource(R.string.action_discard_malformed_cleanup_marker))
                }
            },
            dismissButton = {
                TextButton(onClick = { showDiscardMalformedCleanupDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    if (showForceRemoveAllRecoveryDialog) {
        AlertDialog(
            onDismissRequest = {
                showForceRemoveAllRecoveryDialog = false
                forceWipeAcknowledged = false
            },
            title = { Text(stringResource(R.string.title_force_remove_all_recovery)) },
            text = {
                Column {
                    Text(stringResource(R.string.confirm_force_remove_all_recovery))
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        stringResource(R.string.warning_retry_remove_all_recovery_first),
                        color = MaterialTheme.colorScheme.error,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = forceWipeAcknowledged,
                            onCheckedChange = { forceWipeAcknowledged = it },
                        )
                        Text(stringResource(R.string.label_acknowledge_force_remove_all_recovery))
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = forceWipeAcknowledged,
                    onClick = {
                        showForceRemoveAllRecoveryDialog = false
                        forceWipeAcknowledged = false
                        onForceCompleteRemoveAllRecovery()
                    }
                ) {
                    Text(
                        text = stringResource(R.string.action_force_complete_remove_all_recovery),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    showForceRemoveAllRecoveryDialog = false
                    forceWipeAcknowledged = false
                }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    restoreTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { restoreTarget = null },
            title = { Text(stringResource(R.string.title_last_good_snapshot)) },
            text = {
                Column {
                    Text(target.name)
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        stringResource(
                            R.string.summary_last_good_snapshot,
                            Utils.formatTimestamp(target.createdAtMillis),
                            target.profileCount,
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(stringResource(R.string.confirm_restore_subscription_snapshot))
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    restoreTarget = null
                    onRestoreSnapshot(target.guid)
                }) {
                    Text(stringResource(R.string.action_restore_snapshot))
                }
            },
            dismissButton = {
                TextButton(onClick = { restoreTarget = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    if (showUpdateDialog) {

        var updateSubscription by rememberMmkvBool(AppConfig.PREF_UPDATE_SUBSCRIPTION, false)
        var autoTestAfterUpdateSubscription by rememberMmkvBool(AppConfig.PREF_AUTO_TEST_AFTER_UPDATE_SUBSCRIPTION, false)
        var autoRemoveInvalidAfterTest by rememberMmkvBool(AppConfig.PREF_AUTO_REMOVE_INVALID_AFTER_TEST, false)
        var autoSortAfterTest by rememberMmkvBool(AppConfig.PREF_AUTO_SORT_AFTER_TEST, false)

        AlertDialog(
            onDismissRequest = { showUpdateDialog = false },
            text = {
                Column {
                    SettingsSwitchItem(
                        title = stringResource(R.string.title_sub_update),
                        checked = updateSubscription,
                        onCheckedChange = { updateSubscription = it }
                    )
                    SettingsSwitchItem(
                        title = stringResource(R.string.title_pref_auto_test_after_update_subscription),
                        summary = stringResource(R.string.summary_pref_auto_test_after_update_subscription),
                        checked = autoTestAfterUpdateSubscription,
                        onCheckedChange = { autoTestAfterUpdateSubscription = it }
                    )
                    SettingsSwitchItem(
                        title = stringResource(R.string.title_pref_auto_remove_invalid_after_test),
                        summary = stringResource(R.string.summary_pref_auto_remove_invalid_after_test),
                        checked = autoRemoveInvalidAfterTest,
                        enabled = autoTestAfterUpdateSubscription,
                        onCheckedChange = { autoRemoveInvalidAfterTest = it }
                    )
                    SettingsSwitchItem(
                        title = stringResource(R.string.title_pref_auto_sort_after_test),
                        summary = stringResource(R.string.summary_pref_auto_sort_after_test),
                        checked = autoSortAfterTest,
                        enabled = autoTestAfterUpdateSubscription,
                        onCheckedChange = { autoSortAfterTest = it }
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    TextButton(
                        onClick = {
                            SettingsManager.restoreDefaultSubscriptions()
                            viewModel.reload()
                            SettingsChangeManager.makeSetupGroupTab()
                            showUpdateDialog = false
                            context.toast(context.getString(R.string.toast_default_subscriptions_restored))
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = stringResource(R.string.title_restore_default_subscriptions),
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showUpdateDialog = false
                    onSubUpdate()
                }) {
                    Text(text = stringResource(R.string.action_ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { showUpdateDialog = false }) {
                    Text(text = stringResource(R.string.action_cancel))
                }
            }
        )
    }
}
