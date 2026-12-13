package com.v2ray.ang.ui.main

import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.v2ray.ang.AngApplication
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.core.LauncherManager
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.enums.PermissionType
import com.v2ray.ang.extension.toastError
import com.v2ray.ang.extension.toastInfo
import com.v2ray.ang.extension.toastSuccess
import com.v2ray.ang.handler.AngConfigManager
import com.v2ray.ang.handler.TelegramSosManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsChangeManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.SubscriptionInfoParser
import com.v2ray.ang.ui.AboutActivity
import com.v2ray.ang.ui.backup.BackupActivity
import com.v2ray.ang.ui.base.HelperBaseComponentActivity
import com.v2ray.ang.ui.checkupdate.CheckUpdateActivity
import com.v2ray.ang.ui.compose.ThemeManager
import com.v2ray.ang.ui.logcat.LogcatActivity
import com.v2ray.ang.ui.perappproxy.PerAppProxyActivity
import com.v2ray.ang.ui.routing.RoutingSettingActivity
import com.v2ray.ang.ui.server.ProfileEditorResult
import com.v2ray.ang.ui.server.ServerCustomConfigActivity
import com.v2ray.ang.ui.server.ServerGroupActivity
import com.v2ray.ang.ui.server.ServerHttpActivity
import com.v2ray.ang.ui.server.ServerHysteria2Activity
import com.v2ray.ang.ui.server.ServerMasqueActivity
import com.v2ray.ang.ui.server.ServerProxyChainActivity
import com.v2ray.ang.ui.server.ServerShadowsocksActivity
import com.v2ray.ang.ui.server.ServerSocksActivity
import com.v2ray.ang.ui.server.ServerTrojanActivity
import com.v2ray.ang.ui.server.ServerVlessActivity
import com.v2ray.ang.ui.server.ServerVmessActivity
import com.v2ray.ang.ui.server.ServerWireguardActivity
import com.v2ray.ang.ui.settings.SettingsActivity
import com.v2ray.ang.ui.subscription.SubSettingActivity
import com.v2ray.ang.ui.userasset.UserAssetActivity
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : HelperBaseComponentActivity() {

    private val mainViewModel: MainViewModel by viewModels {
        MainViewModel.Factory(application, MainRepository(application as AngApplication))
    }

    private var showThemeDialog by mutableStateOf(false)
    private var isVpnPermissionPending = false
    private var isStartRequestPending = false

    private val wallpaperPickerLauncher =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
            if (uri != null) {
                lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        val destFile = File(filesDir, "custom_wallpaper.jpg")
                        contentResolver.openInputStream(uri)?.use { input ->
                            destFile.outputStream().use { output ->
                                input.copyTo(output)
                            }
                        }
                        withContext(Dispatchers.Main) {
                            ThemeManager.setCustomWallpaper(destFile.absolutePath)
                            toastSuccess("Фон успешно установлен! ✨")
                        }
                    } catch (e: Exception) {
                        withContext(Dispatchers.Main) {
                            toastError("Ошибка установки фона: ${e.message}")
                        }
                    }
                }
            }
        }

    private val requestVpnPermission =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            isVpnPermissionPending = false
            if (result.resultCode == RESULT_OK) {
                startV2Ray()
            } else {
                mainViewModel.isAutoSelectPending = false
            }
        }

    private val profileEditorLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            val data = result.data ?: return@registerForActivityResult
            val action = data.getStringExtra(ProfileEditorResult.EXTRA_ACTION)
                ?: return@registerForActivityResult
            if (action != ProfileEditorResult.ACTION_SAVED &&
                action != ProfileEditorResult.ACTION_DELETED
            ) return@registerForActivityResult
            val restartService = data.getBooleanExtra(
                ProfileEditorResult.EXTRA_RESTART_SERVICE, false
            )
            val selectedProfileSaved = action == ProfileEditorResult.ACTION_SAVED &&
                    data.getStringExtra(ProfileEditorResult.EXTRA_GUID) == mainViewModel.uiState.value.selectedGuid
            mainViewModel.onAction(MainAction.RefreshGroups)
            if (restartService || selectedProfileSaved) LauncherManager.restartService(this)
        }

    private val settingsActivityLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            val restartService = SettingsChangeManager.consumeRestartService()
            val refreshGroups = SettingsChangeManager.consumeSetupGroupTab()
            mainViewModel.refreshUiSettings()
            if (refreshGroups) mainViewModel.onAction(MainAction.RefreshGroups)
            if (restartService) LauncherManager.restartService(this)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isVpnPermissionPending = savedInstanceState?.getBoolean(STATE_VPN_PERMISSION_PENDING) ?: false
        mainViewModel.onAction(MainAction.Initialize)

        checkAndRequestPermission(PermissionType.POST_NOTIFICATIONS) {}
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_VPN_PERMISSION_PENDING, isVpnPermissionPending)
    }

    @Composable
    override fun ScreenContent() {
        BackHandler { moveTaskToBack(false) }
        MainScreen(
            mainViewModel = mainViewModel,
            onAction = { action ->
                when (action) {
                    MainAction.ToggleService -> handleFabAction()
                    MainAction.TestCurrentServer -> handleLayoutTestClick()
                    MainAction.TestRealAllServers -> {
                        toastInfo("Замер пинга всех серверов...")
                        mainViewModel.testAllRealPing()
                    }
                    MainAction.SortByTestResults -> {
                        toastInfo("Сортировка по минимальному пингу ⚡")
                        mainViewModel.onAction(action)
                    }
                    MainAction.AutoSelectBestServer -> handleAutoSelectBestServer()
                    MainAction.ImportQRcode -> importQRcode()
                    MainAction.ImportClipboard -> importClipboard()
                    MainAction.ImportConfigLocal -> importConfigLocal()
                    is MainAction.ImportManually -> importManually(action.type)
                    MainAction.RestartService -> LauncherManager.restartServiceOrStart(this, ::requestServiceStart)
                    MainAction.LocateSelectedServer -> mainViewModel.triggerLocateSelectedServer()
                    is MainAction.SelectServer -> setSelectServer(action.guid)
                    is MainAction.EditServer -> editServer(action.guid, action.profile)
                    is MainAction.ShareClipboard -> shareToClipboard(action.guid)
                    is MainAction.ShareFullContent -> shareFullContentAsync(action.guid)
                    is MainAction.OpenSubscriptionLink -> openSubscriptionLink(action.url)
                    MainAction.TelegramSos -> {
                        TelegramSosManager.launchTelegramProxy(this)
                        toastSuccess("🚀 Подключение к резервному Telegram Proxy...")
                    }
                    else -> mainViewModel.onAction(action)
                }
            },
            onNavigate = { route -> navigateTo(route) },
        )

        if (showThemeDialog) {
            CustomThemeDialog(
                onDismiss = { showThemeDialog = false },
                onPickWallpaper = {
                    showThemeDialog = false
                    wallpaperPickerLauncher.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                    )
                },
                onResetWallpaper = {
                    showThemeDialog = false
                    ThemeManager.setCustomWallpaper(null)
                    toastSuccess("Фон сброшен на стандартный Cyber Purple")
                }
            )
        }
    }

    private fun shareToClipboard(guid: String): Boolean =
        AngConfigManager.share2Clipboard(this, guid) == 0

    private fun shareFullContentAsync(guid: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            val result = AngConfigManager.shareFullContent2Clipboard(this@MainActivity, guid)
            withContext(Dispatchers.Main) {
                if (result == 0) toastSuccess(R.string.toast_success)
                else toastError(R.string.toast_failure)
            }
        }
    }

    private fun openSubscriptionLink(url: String) {
        // Links come from a remote panel, so only http(s) and tg:// are ever handed to ACTION_VIEW.
        val safeUrl = SubscriptionInfoParser.sanitizeLink(url) ?: return
        Utils.openUri(this, safeUrl)
    }

    private fun navigateTo(destination: MainDestination) {
        val intent = when (destination) {
            MainDestination.Subscriptions -> Intent(this, SubSettingActivity::class.java)
            MainDestination.PerAppProxy -> Intent(this, PerAppProxyActivity::class.java)
            MainDestination.Routing -> Intent(this, RoutingSettingActivity::class.java)
            MainDestination.UserAssets -> Intent(this, UserAssetActivity::class.java)
            MainDestination.Settings -> Intent(this, SettingsActivity::class.java)
            MainDestination.Logcat -> Intent(this, LogcatActivity::class.java)
            MainDestination.CheckUpdate -> Intent(this, CheckUpdateActivity::class.java)
            MainDestination.BackupRestore -> Intent(this, BackupActivity::class.java)
            MainDestination.About -> Intent(this, AboutActivity::class.java)
            MainDestination.CustomTheme -> {
                showThemeDialog = true
                return
            }
            MainDestination.Promotion -> {
                Utils.openUri(this, AppConfig.TG_K0TLUX_URL)
                return
            }
        }
        settingsActivityLauncher.launch(intent)
    }

    private fun handleFabAction() {
        if (mainViewModel.uiState.value.isRunning) {
            mainViewModel.isAutoSelectPending = false
            LauncherManager.stopService(this)
        } else {
            // Keep the primary action deterministic; auto-select remains a separate action.
            requestServiceStart()
        }
    }

    private fun requestServiceStart() {
        if (isVpnPermissionPending || isStartRequestPending) {
            LogUtil.w(AppConfig.TAG, "Connect request ignored: another start/permission request is pending")
            return
        }

        isStartRequestPending = true
        lifecycleScope.launch {
            try {
                val groupId = mainViewModel.uiState.value.selectedGroupId
                LogUtil.i(AppConfig.TAG, "Connect requested: group=$groupId")
                val servers = mainViewModel.ensureGroupLoaded(groupId)
                if (servers.isEmpty()) {
                    LogUtil.w(AppConfig.TAG, "Connect aborted: selected group has no decoded servers (group=$groupId)")
                    handleNoServers()
                    return@launch
                }

                LogUtil.i(AppConfig.TAG, "Connect preflight passed: group=$groupId servers=${servers.size}")
                if (!SettingsManager.isVpnMode()) {
                    startV2Ray()
                    return@launch
                }

                val intent = VpnService.prepare(this@MainActivity)
                if (intent == null) {
                    startV2Ray()
                } else {
                    isVpnPermissionPending = true
                    requestVpnPermission.launch(intent)
                }
            } catch (error: Exception) {
                isVpnPermissionPending = false
                LogUtil.e(AppConfig.TAG, "Connect preflight failed", error)
                toastError("Не удалось подготовить подключение: ${error.message ?: "неизвестная ошибка"}")
            } finally {
                isStartRequestPending = false
            }
        }
    }

    private fun handleLayoutTestClick() {
        if (mainViewModel.uiState.value.isRunning) {
            toastInfo("Замер пинга текущего подключения...")
            mainViewModel.testCurrentServerRealPing()
        } else {
            toastInfo("Замер пинга всех серверов...")
            mainViewModel.testAllRealPing()
        }
    }

    private fun handleAutoSelectBestServer() {
        if (isVpnPermissionPending || isStartRequestPending) return

        val state = mainViewModel.uiState.value
        val servers = mainViewModel.serverGroupState(state.selectedGroupId).value.servers
        if (servers.isEmpty()) {
            handleNoServers()
            return
        }

        if (mainViewModel.autoSelectBestServer()) {
            mainViewModel.isAutoSelectPending = false
            if (mainViewModel.uiState.value.isRunning) {
                if (state.selectedGuid != mainViewModel.uiState.value.selectedGuid) {
                    LauncherManager.restartService(this)
                }
            } else {
                toastSuccess("🎯 Подключение к лучшему серверу...")
                requestServiceStart()
            }
        } else {
            val candidate = servers.find { it.profile.configType == EConfigType.POLICYGROUP }
                ?: servers.first()
            mainViewModel.updateSelectedGuid(candidate.guid)

            mainViewModel.testAllRealPing()
            // testAllRealPing() cancels the previous run and clears this flag.
            mainViewModel.isAutoSelectPending = true

            if (!mainViewModel.uiState.value.isRunning) {
                toastSuccess("🎯 1-Click подключение: запуск туннеля...")
                requestServiceStart()
            }
        }
    }

    private fun handleNoServers() {
        mainViewModel.isAutoSelectPending = false
        toastInfo("Нет серверов. Добавьте или импортируйте сервер.")
    }

    private fun startV2Ray() {
        LogUtil.i(AppConfig.TAG, "Starting Xray service: selectedGroup=${mainViewModel.uiState.value.selectedGroupId}")
        var currentGuid = mainViewModel.uiState.value.selectedGuid
        val groupId = mainViewModel.uiState.value.selectedGroupId
        val groupState = mainViewModel.serverGroupState(groupId).value

        // 1-Click Auto-Fallback: If no server is currently selected, pick best tested server or first available
        if (currentGuid.isNullOrEmpty()) {
            if (!mainViewModel.autoSelectBestServer()) {
                val candidate = groupState.servers.find { it.profile.configType == EConfigType.POLICYGROUP }
                    ?: groupState.servers.firstOrNull()
                if (candidate != null) {
                    currentGuid = candidate.guid
                    mainViewModel.updateSelectedGuid(currentGuid)
                    toastInfo("⚡ Выбран узел: ${candidate.profile.remarks}")
                } else {
                    handleNoServers()
                    return
                }
            } else {
                currentGuid = mainViewModel.uiState.value.selectedGuid
            }
        }

        val currentServer = groupState.servers.find { it.guid == currentGuid }
        if (currentServer != null && currentServer.testDelayMillis < 0L) {
            val working = groupState.servers.filter {
                it.profile.configType != EConfigType.POLICYGROUP && it.testDelayMillis > 0L
            }
            if (working.isNotEmpty()) {
                val best = working.minByOrNull { it.testDelayMillis }!!
                currentGuid = best.guid
                mainViewModel.updateSelectedGuid(best.guid)
                toastInfo("⚡ Выбран рабочий узел: ${best.profile.remarks} (${best.testDelayMillis} мс)")
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN
        ) {
            checkAndRequestPermission(PermissionType.ACCESS_LOCAL_NETWORK) {}
        }
        if (currentGuid.isNullOrBlank()) {
            LogUtil.e(AppConfig.TAG, "Xray start aborted: selected profile GUID is empty")
            toastError("Не выбран сервер для подключения")
            return
        }
        LogUtil.i(AppConfig.TAG, "Launching Xray service for profile=$currentGuid")
        LauncherManager.startService(this, currentGuid)
    }

    private fun importManually(createConfigType: Int) {
        val intent = when (createConfigType) {
            EConfigType.POLICYGROUP.value -> Intent(this, ServerGroupActivity::class.java)
            EConfigType.PROXYCHAIN.value -> Intent(this, ServerProxyChainActivity::class.java)
            EConfigType.VMESS.value -> Intent(this, ServerVmessActivity::class.java)
            EConfigType.VLESS.value -> Intent(this, ServerVlessActivity::class.java)
            EConfigType.SHADOWSOCKS.value -> Intent(this, ServerShadowsocksActivity::class.java)
            EConfigType.SOCKS.value -> Intent(this, ServerSocksActivity::class.java)
            EConfigType.HTTP.value -> Intent(this, ServerHttpActivity::class.java)
            EConfigType.TROJAN.value -> Intent(this, ServerTrojanActivity::class.java)
            EConfigType.WIREGUARD.value -> Intent(this, ServerWireguardActivity::class.java)
            EConfigType.HYSTERIA2.value -> Intent(this, ServerHysteria2Activity::class.java)
            EConfigType.MASQUE.value -> Intent(this, ServerMasqueActivity::class.java)
            else -> Intent(this, ServerHttpActivity::class.java).apply {
                putExtra("createConfigType", createConfigType)
            }
        }.apply {
            putExtra("subscriptionId", mainViewModel.uiState.value.selectedGroupId)
        }
        profileEditorLauncher.launch(intent)
    }

    private fun importQRcode() {
        launchQRCodeScanner { scanResult ->
            if (scanResult != null) {
                mainViewModel.onAction(MainAction.ImportBatchConfig(scanResult))
            }
        }
    }

    private fun importClipboard() {
        try {
            val text = Utils.getClipboard(this)
            mainViewModel.onAction(MainAction.ImportBatchConfig(text))
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to import config from clipboard", e)
        }
    }

    private fun importConfigLocal() {
        launchFileChooser { uri ->
            if (uri == null) return@launchFileChooser
            try {
                contentResolver.openInputStream(uri)?.bufferedReader()?.use { reader ->
                    mainViewModel.onAction(MainAction.ImportBatchConfig(reader.readText()))
                }
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to read content from URI", e)
            }
        }
    }

    private fun editServer(guid: String, profile: ProfileItem) {
        val activityClass = when (profile.configType) {
            EConfigType.CUSTOM, EConfigType.CUSTOM_OUTBOUND -> ServerCustomConfigActivity::class.java
            EConfigType.POLICYGROUP -> ServerGroupActivity::class.java
            EConfigType.PROXYCHAIN -> ServerProxyChainActivity::class.java
            EConfigType.VMESS -> ServerVmessActivity::class.java
            EConfigType.VLESS -> ServerVlessActivity::class.java
            EConfigType.SHADOWSOCKS -> ServerShadowsocksActivity::class.java
            EConfigType.SOCKS -> ServerSocksActivity::class.java
            EConfigType.HTTP -> ServerHttpActivity::class.java
            EConfigType.TROJAN -> ServerTrojanActivity::class.java
            EConfigType.WIREGUARD -> ServerWireguardActivity::class.java
            EConfigType.HYSTERIA2 -> ServerHysteria2Activity::class.java
            EConfigType.MASQUE -> ServerMasqueActivity::class.java
            else -> ServerHttpActivity::class.java
        }
        val intent = Intent(this, activityClass).apply {
            putExtra("guid", guid)
            putExtra("isRunning", mainViewModel.uiState.value.isRunning)
            putExtra("createConfigType", profile.configType.value)
            putExtra("subscriptionId", mainViewModel.uiState.value.selectedGroupId)
        }
        profileEditorLauncher.launch(intent)
    }

    private fun setSelectServer(guid: String) {
        val selected = mainViewModel.uiState.value.selectedGuid
        if (guid != selected) {
            mainViewModel.updateSelectedGuid(guid)
            LauncherManager.restartService(this)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BUTTON_B) {
            moveTaskToBack(false)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private companion object {
        const val STATE_VPN_PERMISSION_PENDING = "vpn_permission_pending"
    }
}

@Composable
private fun CustomThemeDialog(
    onDismiss: () -> Unit,
    onPickWallpaper: () -> Unit,
    onResetWallpaper: () -> Unit
) {
    val wallpaperPath by ThemeManager.customWallpaper.collectAsState()
    val hasWallpaper = !wallpaperPath.isNullOrBlank()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.bunker_custom_theme_title), style = MaterialTheme.typography.titleLarge) },
        text = {
            Column {
                Text(
                    text = if (hasWallpaper) stringResource(R.string.bunker_custom_theme_has_wallpaper)
                    else stringResource(R.string.bunker_custom_theme_no_wallpaper),
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(modifier = Modifier.height(16.dp))
                FilledTonalButton(
                    onClick = onPickWallpaper,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(painterResource(R.drawable.ic_image_24dp), contentDescription = null)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(text = stringResource(R.string.bunker_custom_theme_pick))
                }
                if (hasWallpaper) {
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = onResetWallpaper,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(painterResource(R.drawable.ic_delete_24dp), contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(text = stringResource(R.string.bunker_custom_theme_reset))
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )

}
