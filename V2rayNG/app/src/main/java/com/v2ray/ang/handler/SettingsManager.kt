package com.v2ray.ang.handler

import android.content.Context
import android.content.res.AssetManager
import android.os.Build
import android.text.TextUtils
import com.v2ray.ang.AppConfig
import com.v2ray.ang.AppConfig.ANG_PACKAGE
import com.v2ray.ang.AppConfig.DEFAULT_SUBSCRIPTION_ID
import com.v2ray.ang.AppConfig.GEOIP_PRIVATE
import com.v2ray.ang.AppConfig.GEOSITE_PRIVATE
import com.v2ray.ang.AppConfig.TAG_DIRECT
import com.v2ray.ang.AppConfig.VPN
import com.v2ray.ang.dto.V2rayConfig
import com.v2ray.ang.dto.entities.ProfileEntry
import com.v2ray.ang.dto.entities.RulesetItem
import com.v2ray.ang.dto.entities.SubscriptionItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.enums.RoutingType
import com.v2ray.ang.enums.VpnInterfaceAddressConfig
import com.v2ray.ang.extension.moveItem
import com.v2ray.ang.handler.MmkvManager.decodeAllServerList
import com.v2ray.ang.handler.MmkvManager.decodeServerConfig
import com.v2ray.ang.handler.MmkvManager.decodeSubsList
import com.v2ray.ang.handler.MmkvManager.decodeSubscription
import com.v2ray.ang.handler.MmkvManager.decodeSubscriptions
import com.v2ray.ang.handler.MmkvManager.encodeSubscription
import com.v2ray.ang.handler.MmkvManager.removeSubscription
import com.v2ray.ang.util.JsonUtil
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlin.random.Random

internal fun hasCompleteSocksCredentials(username: String?, password: String?): Boolean =
    !username.isNullOrBlank() && !password.isNullOrBlank()

internal fun generateSocksCredentials(): Pair<String, String> {
    val username = "bunker-" + UUID.randomUUID().toString().replace("-", "")
    val password = UUID.randomUUID().toString().replace("-", "") +
        UUID.randomUUID().toString().replace("-", "")
    return username to password
}

object SettingsManager {

    @Volatile
    private var runtimeSocksPort: Int? = null

    fun initApp(context: Context) {
        // Application.onCreate runs in the main, daemon, task and WorkManager processes.
        // Storage failures must be logged and retried on a later initialization, not crash-loop
        // every process before the user can open the app.
        val steps = listOf<Pair<String, () -> Unit>>(
            "default settings" to { ensureDefaultSettings() },
            "default subscription" to { ensureDefaultSubscription() },
            "orphan snapshot cleanup" to { MmkvManager.cleanupOrphanedSubscriptionSnapshots() },
            "legacy subscription URL migration" to { migrateLegacyBunkerSubscriptionUrl() },
            "routing rulesets" to { initRoutingRulesets(context) },
            "legacy server-list migration" to { migrateServerListToSubscriptions() },
            "Hysteria2 migration" to { migrateHysteria2PinSHA256() },
            "proxy-chain migration" to { migrateProxyChainProfileList() },
        )
        steps.forEach { (name, action) ->
            runCatching { action() }
                .onFailure { LogUtil.e(ANG_PACKAGE, "Initialization step failed ($name); it will be retried later", it) }
        }
    }

    /**
     * Initialize routing rulesets.
     * @param context The application context.
     */
    private fun initRoutingRulesets(context: Context) {
        val exist = MmkvManager.decodeRoutingRulesets()
        if (exist.isNullOrEmpty()) {
            val rulesetList = getPresetRoutingRulesets(context)
            MmkvManager.encodeRoutingRulesets(rulesetList)
        }
    }

    /**
     * Get preset routing rulesets.
     * @param context The application context.
     * @param type The routing preset type.
     * @return A mutable list of RulesetItem.
     */
    private fun getPresetRoutingRulesets(context: Context, type: RoutingType = RoutingType.WHITE_RUSSIA): MutableList<RulesetItem>? {
        val assets = Utils.readTextFromAssets(context, type.fileName)
        if (TextUtils.isEmpty(assets)) {
            return null
        }

        return JsonUtil.fromJsonSafe(assets, Array<RulesetItem>::class.java)?.toMutableList()
    }

    /**
     * Reset routing rulesets from presets.
     * @param context The application context.
     * @param type The routing preset type.
     */
    fun resetRoutingRulesetsFromPresets(context: Context, type: RoutingType) {
        val rulesetList = getPresetRoutingRulesets(context, type) ?: return
        resetRoutingRulesetsCommon(rulesetList)
    }

    /**
     * Checks if Anti-RKN (Bypass Russia domains/IPs) routing mode is enabled.
     */
    fun isAntiRknRoutingEnabled(): Boolean {
        val rules = MmkvManager.decodeRoutingRulesets() ?: return false
        return rules.any { rule ->
            rule.domain?.contains("geosite:category-ru") == true && rule.outboundTag == AppConfig.TAG_DIRECT
        }
    }

    /**
     * Toggles between Anti-RKN (Bypass Russia) and Global routing presets.
     */
    fun toggleAntiRknRouting(context: Context, enable: Boolean) {
        if (enable) {
            resetRoutingRulesetsFromPresets(context, RoutingType.WHITE_RUSSIA)
        } else {
            resetRoutingRulesetsFromPresets(context, RoutingType.GLOBAL)
        }
    }

    /**
     * Reset routing rulesets.
     * @param content The content of the rulesets.
     * @return True if successful, false otherwise.
     */
    fun resetRoutingRulesets(content: String?): Boolean {
        if (content.isNullOrEmpty()) {
            return false
        }

        try {
            val rulesetList = JsonUtil.fromJsonSafe(content, Array<RulesetItem>::class.java)?.toMutableList()
            if (rulesetList.isNullOrEmpty()) {
                return false
            }

            resetRoutingRulesetsCommon(rulesetList)
            return true
        } catch (e: Exception) {
            LogUtil.e(ANG_PACKAGE, "Failed to reset routing rulesets", e)
            return false
        }
    }

    /**
     * Common method to reset routing rulesets.
     * @param rulesetList The list of rulesets.
     */
    private fun resetRoutingRulesetsCommon(rulesetList: MutableList<RulesetItem>) {
        val rulesetNew: MutableList<RulesetItem> = mutableListOf()
        MmkvManager.decodeRoutingRulesets()?.forEach { key ->
            if (key.locked == true) {
                rulesetNew.add(key)
            }
        }

        rulesetNew.addAll(rulesetList)
        MmkvManager.encodeRoutingRulesets(rulesetNew)
    }

    /**
     * Get a routing ruleset by index.
     * @param index The index of the ruleset.
     * @return The RulesetItem.
     */
    fun getRoutingRuleset(index: Int): RulesetItem? {
        if (index < 0) return null

        val rulesetList = MmkvManager.decodeRoutingRulesets()
        if (rulesetList.isNullOrEmpty()) return null

        return rulesetList[index]
    }

    /**
     * Save a routing ruleset.
     * @param index The index of the ruleset.
     * @param ruleset The RulesetItem to save.
     */
    fun saveRoutingRuleset(index: Int, ruleset: RulesetItem?) {
        if (ruleset == null) return

        var rulesetList = MmkvManager.decodeRoutingRulesets()
        if (rulesetList.isNullOrEmpty()) {
            rulesetList = mutableListOf()
        }

        if (index < 0 || index >= rulesetList.count()) {
            rulesetList.add(0, ruleset)
        } else {
            rulesetList[index] = ruleset
        }
        MmkvManager.encodeRoutingRulesets(rulesetList)
    }

    /**
     * Remove a routing ruleset by index.
     * @param index The index of the ruleset.
     */
    fun removeRoutingRuleset(index: Int) {
        if (index < 0) return

        val rulesetList = MmkvManager.decodeRoutingRulesets()
        if (rulesetList.isNullOrEmpty()) return

        rulesetList.removeAt(index)
        MmkvManager.encodeRoutingRulesets(rulesetList)
    }

    /**
     * Check if routing rulesets bypass LAN.
     * @return True if bypassing LAN, false otherwise.
     */
    fun routingRulesetsBypassLan(): Boolean {
        val vpnBypassLan = MmkvManager.decodeSettingsString(AppConfig.PREF_VPN_BYPASS_LAN, AppConfig.DEFAULT_VPN_BYPASS_LAN)
        if (vpnBypassLan == "1") {
            return true
        } else if (vpnBypassLan == "2") {
            return false
        }

        val guid = MmkvManager.getSelectServer() ?: return false
        val config = decodeServerConfig(guid) ?: return false
        if (config.configType == EConfigType.CUSTOM) {
            val raw = MmkvManager.decodeServerRaw(guid) ?: return false
            val v2rayConfig = JsonUtil.fromJsonSafe(raw, V2rayConfig::class.java)
            val exist = v2rayConfig?.routing?.rules?.filter { it.outboundTag == TAG_DIRECT }?.any {
                it.domain?.contains(GEOSITE_PRIVATE) == true || it.ip?.contains(GEOIP_PRIVATE) == true
            }
            return exist == true
        }

        val rulesetItems = MmkvManager.decodeRoutingRulesets()
        val exist = rulesetItems?.filter { it.enabled && it.outboundTag == TAG_DIRECT }?.any {
            it.domain?.contains(GEOSITE_PRIVATE) == true || it.ip?.contains(GEOIP_PRIVATE) == true
        }
        return exist == true
    }

    /**
     * Get server via remarks.
     * @param remarks The remarks of the server.
     * @return The ProfileItem.
     */
    fun getProfileEntryViaRemarks(remarks: String?): ProfileEntry? {
        if (remarks.isNullOrEmpty()) {
            return null
        }
        val serverList = decodeAllServerList()
        return serverList
            .mapNotNull { guid -> decodeServerConfig(guid)?.let { ProfileEntry(guid, it) } }
            .firstOrNull { it.profile.remarks == remarks }
    }

    /**
     * Collects non-empty profile remarks while excluding specific config types.
     */
    fun getProfileRemarks(excludeConfigTypes: Set<EConfigType> = setOf(EConfigType.CUSTOM)): List<String> {
        return decodeAllServerList()
            .asSequence()
            .mapNotNull { guid -> decodeServerConfig(guid) }
            .filter { profile -> profile.configType !in excludeConfigTypes }
            .map { it.remarks.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
    }

    /**
     * Removes the subscription.
     * If there are no remaining subscriptions,
     * it creates a new default subscription to ensure that ungroup
     **/
    fun removeSubscriptionWithDefault(subid: String) {
        // Do not mark the subscription deleted or cancel its updater until the storage
        // transaction succeeds. A damaged index must leave the subscription recoverable.
        MmkvManager.removeSubscription(subid)
        MmkvManager.encodeSettings("user_deleted_sub_$subid", true)
        SubscriptionUpdater.cancelOne(subId = subid)

        // After removal, check if there are any subscriptions left. If not, create a default subscription.
        val subsList2 = decodeSubsList()
        if (subsList2.isNotEmpty()) {
            return
        }

        val defaultSub = SubscriptionItem(
            remarks = "Default",
        )
        encodeSubscription(DEFAULT_SUBSCRIPTION_ID, defaultSub)
    }

    /**
     * Restores default built-in Bunker subscriptions if user explicitly requests it.
     */
    fun restoreDefaultSubscriptions() {
        val defaultIds = listOf(
            DEFAULT_SUBSCRIPTION_ID
        )
        for (id in defaultIds) {
            MmkvManager.encodeSettings("user_deleted_sub_$id", false)
        }
        ensureDefaultSubscription()
    }

    /**
     * Get the SOCKS port.
     * @return The SOCKS port.
     */
    fun getSocksPort(): Int {
        val port =
            if (IsDynamicSocksPort()) {
                runtimeSocksPort ?: refreshRuntimeSocksPort()
            } else {
                Utils.parseInt(MmkvManager.decodeSettingsString(AppConfig.PREF_SOCKS_PORT), AppConfig.PORT_SOCKS.toInt())
            }
        return port ?: AppConfig.PORT_SOCKS.toInt()
    }

    @Synchronized
    fun refreshRuntimeSocksPort(): Int? {
        if (IsDynamicSocksPort()) {
            runtimeSocksPort = generateRandomSocksPort()
            return runtimeSocksPort
        }
        return null
    }

    fun getSocksUsername(): String? {
        ensureDefaultSocksCredentials()
        return MmkvManager.decodeSettingsString(AppConfig.PREF_SOCKS_USERNAME)?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun getSocksPassword(): String? {
        ensureDefaultSocksCredentials()
        return MmkvManager.decodeSettingsString(AppConfig.PREF_SOCKS_PASSWORD)?.trim()?.takeIf { it.isNotEmpty() }
    }

    /**
     * Get the HTTP port.
     * @return The HTTP port.
     */
    fun getHttpPort(): Int {
        return getSocksPort() + if (Utils.isXray()) 0 else 1
    }

    private fun IsDynamicSocksPort(): Boolean {
        return MmkvManager.decodeSettingsBool(AppConfig.PREF_DYNAMIC_SOCKS_PORT, false)
    }

    private fun generateRandomSocksPort(): Int {
        return Random.nextInt(10000, 65535)
    }

    /**
     * Initialize assets.
     * @param context The application context.
     * @param assets The AssetManager.
     */
    fun initAssets(context: Context, assets: AssetManager) {
        val extFolder = Utils.userAssetPath(context)

        try {
            val geo = arrayOf(AppConfig.GEOSITE_DAT, AppConfig.GEOIP_DAT, AppConfig.GEOIP_ONLY_CN_PRIVATE_DAT)
            assets.list("")
                ?.filter { geo.contains(it) }
                ?.filter { !File(extFolder, it).exists() }
                ?.forEach {
                    val target = File(extFolder, it)
                    assets.open(it).use { input ->
                        FileOutputStream(target).use { output ->
                            input.copyTo(output)
                        }
                    }
                    LogUtil.i(AppConfig.TAG, "Copied from apk assets folder to ${target.absolutePath}")
                }
        } catch (e: Exception) {
            LogUtil.e(ANG_PACKAGE, "asset copy failed", e)
        }
    }

    /**
     * Get domestic DNS servers from preference.
     * @return A list of domestic DNS servers.
     */
    fun getDomesticDnsServers(): List<String> {
        val domesticDns =
            MmkvManager.decodeSettingsString(AppConfig.PREF_DOMESTIC_DNS) ?: AppConfig.DNS_DIRECT
        val ret = domesticDns.split(",").filter { Utils.isPureIpAddress(it) || Utils.isCoreDNSAddress(it) }
        if (ret.isEmpty()) {
            return listOf(AppConfig.DNS_DIRECT)
        }
        return ret
    }

    /**
     * Get remote DNS servers from preference.
     * @return A list of remote DNS servers.
     */
    fun getRemoteDnsServers(): List<String> {
        val remoteDns =
            MmkvManager.decodeSettingsString(AppConfig.PREF_REMOTE_DNS) ?: AppConfig.DNS_PROXY
        val ret = remoteDns.split(",").filter { Utils.isPureIpAddress(it) || Utils.isCoreDNSAddress(it) }
        if (ret.isEmpty()) {
            return listOf(AppConfig.DNS_PROXY)
        }
        return ret
    }

    /**
     * Get VPN DNS servers from preference.
     * @return A list of VPN DNS servers.
     */
    fun getVpnDnsServers(): List<String> {
        val vpnDns = MmkvManager.decodeSettingsString(AppConfig.PREF_VPN_DNS) ?: AppConfig.DNS_VPN
        return vpnDns.split(",").filter { Utils.isPureIpAddress(it) }
    }

    /**
     * Get delay test URL.
     * @param second Whether to use the second URL.
     * @return The delay test URL.
     */
    fun getDelayTestUrl(second: Boolean = false): String {
        return if (second) {
            AppConfig.DELAY_TEST_URL2
        } else {
            MmkvManager.decodeSettingsString(AppConfig.PREF_DELAY_TEST_URL)
                ?: AppConfig.DELAY_TEST_URL
        }
    }

    /**
     * Get real ping concurrency.
     * @return The number of concurrent real-ping tests (clamped to 1..128).
     */
    fun getRealPingConcurrency(): Int {
        val value = MmkvManager.decodeSettingsString(AppConfig.PREF_REAL_PING_CONCURRENCY)?.toIntOrNull() ?: 32
        return value.coerceIn(1, 128)
    }

    /**
     * Retrieves the currently selected VPN interface address configuration.
     * This method reads the user's preference for VPN interface addressing and returns
     * the corresponding configuration containing IPv4 and IPv6 addresses.
     *
     * @return The selected VpnInterfaceAddressConfig instance, or the default configuration
     *         if no valid selection is found or if the stored index is invalid.
     */
    fun getCurrentVpnInterfaceAddressConfig(): VpnInterfaceAddressConfig {
        val selectedIndex = MmkvManager.decodeSettingsString(AppConfig.PREF_VPN_INTERFACE_ADDRESS_CONFIG_INDEX, "0")?.toInt()
        return VpnInterfaceAddressConfig.getConfigByIndex(selectedIndex ?: 0)
    }

    /**
     * Get the VPN MTU from settings, defaulting to AppConfig.VPN_MTU.
     */
    fun getVpnMtu(): Int {
        return Utils.parseInt(MmkvManager.decodeSettingsString(AppConfig.PREF_VPN_MTU), AppConfig.VPN_MTU)
    }

    /**
     * Check if HEV TUN is being used.
     * @return True if HEV TUN is used, false otherwise.
     */
    fun isUsingHevTun(): Boolean {
        return MmkvManager.decodeSettingsBool(AppConfig.PREF_USE_HEV_TUNNEL, true)
    }

    /**
     * Check if VPN mode is enabled.
     * @return True if VPN mode is enabled, false otherwise.
     */
    fun isVpnMode(): Boolean {
        val mode = MmkvManager.decodeSettingsString(AppConfig.PREF_MODE)
        return mode == null || mode == VPN
    }

    /**
     * Check if a root (system-wide) run mode is selected.
     */
    fun isRootMode(): Boolean {
        return MmkvManager.decodeSettingsBool(AppConfig.PREF_ROOT_MODE_ENABLE, false)
    }

    /**
     *  Check if process routing can be used.
     */
    fun canUseProcessRouting(): Boolean {
        // Android 10+
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return false
        }

        // Must xray tun
        if (isUsingHevTun()) {
            return false
        }

        // Must have route only enabled
        if (MmkvManager.decodeSettingsBool(AppConfig.PREF_ROUTE_ONLY_ENABLED, false) == false) {
            return false
        }

        return true
    }

    /**
     * Ensure default settings are present in MMKV.
     */
    private fun ensureDefaultSettings() {
        // Write defaults in the exact order requested by the user
        ensureDefaultValue(AppConfig.PREF_MODE, VPN)
        ensureDefaultValue(AppConfig.PREF_VPN_DNS, AppConfig.DNS_VPN)
        ensureDefaultValue(AppConfig.PREF_VPN_MTU, AppConfig.VPN_MTU.toString())
        ensureDefaultValue(AppConfig.PREF_SOCKS_PORT, AppConfig.PORT_SOCKS)
        ensureDefaultSocksCredentials()
        ensureDefaultValue(AppConfig.PREF_REMOTE_DNS, AppConfig.DNS_PROXY)
        ensureDefaultValue(AppConfig.PREF_DOMESTIC_DNS, AppConfig.DNS_DIRECT)
        ensureDefaultValue(AppConfig.PREF_DELAY_TEST_URL, AppConfig.DELAY_TEST_URL)
        ensureDefaultValue(AppConfig.PREF_IP_API_URL, AppConfig.IP_API_URL)
        ensureDefaultValue(AppConfig.PREF_HEV_TUNNEL_RW_TIMEOUT, AppConfig.HEVTUN_RW_TIMEOUT)
        ensureDefaultValue(AppConfig.PREF_MUX_CONCURRENCY, "8")
        ensureDefaultValue(AppConfig.PREF_MUX_XUDP_CONCURRENCY, AppConfig.DEFAULT_MUX_XUDP_CONCURRENCY)
        if (!MmkvManager.decodeSettingsBool("__bunker_fragment_default_set__", false)) {
            MmkvManager.encodeSettings(AppConfig.PREF_FRAGMENT_ENABLED, true)
            MmkvManager.encodeSettings(AppConfig.PREF_FRAGMENT_PACKETS, "tlshello")
            MmkvManager.encodeSettings("__bunker_fragment_default_set__", true)
        }
        ensureDefaultValue(AppConfig.PREF_FRAGMENT_LENGTH, "20-60")
        ensureDefaultValue(AppConfig.PREF_FRAGMENT_INTERVAL, "5-15")
        ensureDefaultValue(AppConfig.PREF_FRAGMENT_MAXSPLIT, "10")
        ensureDefaultValue(AppConfig.PREF_OBSERVATORY_LEAST_PING_INTERVAL, AppConfig.OBSERVATORY_LEAST_PING_INTERVAL)
        ensureDefaultValue(AppConfig.PREF_OBSERVATORY_LEAST_LOAD_INTERVAL, AppConfig.OBSERVATORY_LEAST_LOAD_INTERVAL)
        ensureDefaultValue(AppConfig.PREF_OBSERVATORY_LEAST_LOAD_METHOD, AppConfig.OBSERVATORY_LEAST_LOAD_METHOD)
        ensureDefaultValue(AppConfig.PREF_OBSERVATORY_LEAST_LOAD_SAMPLING, AppConfig.OBSERVATORY_LEAST_LOAD_SAMPLING)
        ensureDefaultValue(AppConfig.PREF_OBSERVATORY_LEAST_LOAD_TIMEOUT, AppConfig.OBSERVATORY_LEAST_LOAD_TIMEOUT)
    }

    /**
     * Ensure the local SOCKS inbound always has credentials.
     *
     * Loopback is reachable by other apps on the same Android device, so binding to
     * localhost alone does not prevent port-scanning apps from using the proxy.
     * Generate per-install credentials when either field is missing; preserve custom credentials.
     */
    @Synchronized
    private fun ensureDefaultSocksCredentials() {
        val username = MmkvManager.decodeSettingsString(AppConfig.PREF_SOCKS_USERNAME)?.trim()
        val password = MmkvManager.decodeSettingsString(AppConfig.PREF_SOCKS_PASSWORD)?.trim()
        if (!hasCompleteSocksCredentials(username, password)) {
            val (newUsername, newPassword) = generateSocksCredentials()
            MmkvManager.encodeSettings(AppConfig.PREF_SOCKS_USERNAME, newUsername)
            MmkvManager.encodeSettings(AppConfig.PREF_SOCKS_PASSWORD, newPassword)
        }
    }

    private fun ensureDefaultValue(key: String, default: String) {
        if (MmkvManager.decodeSettingsString(key).isNullOrEmpty()) {
            MmkvManager.encodeSettings(key, default)
        }
    }
    private fun migrateHysteria2PinSHA256() {
        if (MmkvManager.hasPendingRemoveAll()) {
            LogUtil.w(ANG_PACKAGE, "Hysteria2 migration deferred while remove-all recovery is pending")
            return
        }
        // Check if migration has already been done
        val migrationKey = "hysteria2_pin_sha256_migrated"
        if (MmkvManager.decodeSettingsBool(migrationKey, false)) {
            return
        }

        val serverList = MmkvManager.decodeAllServerListForMigration()
        var writeFailed = false

        for (guid in serverList) {
            val profile = decodeServerConfig(guid)
            if (profile == null) {
                if (MmkvManager.hasServerConfigRecord(guid)) {
                    writeFailed = true
                    LogUtil.w(ANG_PACKAGE, "Hysteria2 migration found unreadable profile $guid; will retry")
                }
                continue
            }
            if (profile.configType != EConfigType.HYSTERIA2) {
                continue
            }
            if (profile.pinSHA256.isNullOrEmpty() || !profile.pinnedCA256.isNullOrEmpty()) {
                continue
            }
            // Profile migration writes the payload directly under the profile lock, so it
            // remains safe even when its former subscription record has been removed.
            val migrated = runCatching {
                MmkvManager.updateServerConfigIfPresent(guid) { current ->
                    if (current.configType == EConfigType.HYSTERIA2 &&
                        !current.pinSHA256.isNullOrEmpty() && current.pinnedCA256.isNullOrEmpty()
                    ) {
                        current.pinnedCA256 = current.pinSHA256
                        current.pinSHA256 = null
                    }
                }
            }.onFailure {
                writeFailed = true
                LogUtil.e(ANG_PACKAGE, "Hysteria2 migration could not save profile $guid; will retry next startup", it)
            }.getOrDefault(false)
            if (!migrated) writeFailed = true
        }

        if (!writeFailed && !MmkvManager.encodeSettings(migrationKey, true)) {
            LogUtil.w(ANG_PACKAGE, "Could not persist Hysteria2 migration marker; it will be retried")
        }
    }

    private fun migrateProxyChainProfileList() {
        if (MmkvManager.hasPendingRemoveAll()) {
            LogUtil.w(ANG_PACKAGE, "Proxy-chain migration deferred while remove-all recovery is pending")
            return
        }
        // Check if migration has already been done
        val migrationKey = "proxy_chain_profile_list_migrated"
        if (MmkvManager.decodeSettingsBool(migrationKey, false)) {
            return
        }

        val serverList = MmkvManager.decodeAllServerListForMigration()
        var writeFailed = false

        for (guid in serverList) {
            val profile = decodeServerConfig(guid)
            if (profile == null) {
                if (MmkvManager.hasServerConfigRecord(guid)) {
                    writeFailed = true
                    LogUtil.w(ANG_PACKAGE, "Proxy-chain migration found unreadable profile $guid; will retry")
                }
                continue
            }
            if (profile.proxyChainProfiles.isNullOrEmpty() || !profile.proxyChainProfileList.isNullOrEmpty()) {
                continue
            }
            // Profile migration writes the payload directly under the profile lock, so it
            // remains safe even when its former subscription record has been removed.
            val migrated = runCatching {
                MmkvManager.updateServerConfigIfPresent(guid) { current ->
                    if (current.proxyChainProfiles.isNullOrEmpty().not() &&
                        current.proxyChainProfileList.isNullOrEmpty()
                    ) {
                        current.proxyChainProfileList = current.proxyChainProfiles
                            ?.split(",")
                            ?.map { it.trim() }
                            ?.filter { it.isNotEmpty() }
                        current.proxyChainProfiles = null
                    }
                }
            }.onFailure {
                writeFailed = true
                LogUtil.e(ANG_PACKAGE, "Proxy-chain migration could not save profile $guid; will retry next startup", it)
            }.getOrDefault(false)
            if (!migrated) writeFailed = true
        }

        if (!writeFailed && !MmkvManager.encodeSettings(migrationKey, true)) {
            LogUtil.w(ANG_PACKAGE, "Could not persist proxy-chain migration marker; it will be retried")
        }
    }

    /**
     * Migrates server list from legacy KEY_ANG_CONFIGS to subscription-based storage.
     * This method should be called once during app initialization after the storage structure change.
     * Servers are grouped by their subscriptionId into respective subscription's serverList.
     * Servers without subscription are moved to the default subscription.
     * After migration, KEY_ANG_CONFIGS is removed.
     */
    private fun migrateServerListToSubscriptions() {
        if (MmkvManager.hasPendingRemoveAll()) {
            LogUtil.w(ANG_PACKAGE, "Legacy server-list migration deferred while remove-all recovery is pending")
            return
        }
        val migrationKey = "server_list_to_subscriptions_migrated"
        if (MmkvManager.decodeSettingsBool(migrationKey, false)) return

        ensureDefaultSubscription()
        val oldJson = MmkvManager.readLegacyServerList()
        if (oldJson.isNullOrBlank()) {
            if (MmkvManager.encodeSettings(migrationKey, true)) MmkvManager.clearLegacyServerList()
            return
        }

        val guids = JsonUtil.fromJsonSafe(oldJson, Array<String>::class.java)
        if (guids == null) {
            LogUtil.e(ANG_PACKAGE, "Legacy server list is unreadable; migration remains pending")
            return
        }

        val subscriptionServerMap = mutableMapOf<String, MutableList<String>>()
        var writeFailed = false
        guids.forEach { guid ->
            val config = decodeServerConfig(guid)
            if (config == null) {
                if (MmkvManager.hasServerConfigRecord(guid)) {
                    writeFailed = true
                    LogUtil.w(ANG_PACKAGE, "Legacy profile $guid is unreadable; migration remains pending")
                } else {
                    LogUtil.w(ANG_PACKAGE, "Skipping legacy GUID $guid because its profile payload is already absent")
                }
                return@forEach
            }
            val subId = config.subscriptionId.ifEmpty { DEFAULT_SUBSCRIPTION_ID }
            subscriptionServerMap.getOrPut(subId) { mutableListOf() }.add(guid)
        }
        subscriptionServerMap.forEach { (subId, serverGuids) ->
            if (subId != DEFAULT_SUBSCRIPTION_ID && decodeSubscription(subId) == null) {
                if (MmkvManager.hasSubscriptionRecord(subId)) {
                    writeFailed = true
                    LogUtil.w(ANG_PACKAGE, "Legacy index migration found unreadable subscription $subId; will retry")
                } else {
                    LogUtil.w(ANG_PACKAGE, "Skipping legacy index migration for removed subscription $subId")
                }
                return@forEach
            }
            runCatching {
                if (!MmkvManager.migrateLegacyServerIndexOnce(serverGuids, subId)) {
                    writeFailed = true
                    LogUtil.w(ANG_PACKAGE, "Legacy server index migration could not publish subscription $subId; will retry next startup")
                }
            }.onFailure {
                writeFailed = true
                LogUtil.e(ANG_PACKAGE, "Legacy server index migration could not save subscription $subId; will retry next startup", it)
            }
        }

        if (!writeFailed && MmkvManager.encodeSettings(migrationKey, true)) {
            MmkvManager.clearLegacyServerList()
        }
    }

    /**
     * Migrates the previous MosHub Bunker subscription URL for user-created subscriptions
     * while keeping subscription IDs, names and cached server lists intact.
     */
    private fun migrateLegacyBunkerSubscriptionUrl() {
        val legacyUrl = AppConfig.LEGACY_BUNKER_DEFAULT_SUB_URL
        val newUrl = AppConfig.BUNKER_DEFAULT_SUB_URL
        if (legacyUrl == newUrl) return
        val migrationKey = "bunker_subscription_url_migrated_v2"
        if (MmkvManager.decodeSettingsBool(migrationKey, false)) return
        MmkvManager.decodeSubscriptions().forEach { cache ->
            val normalized = cache.subscription.url?.trim()?.trimEnd('/')
            if (normalized == legacyUrl.trim().trimEnd('/')) {
                val updated = MmkvManager.updateSubscriptionIfPresent(cache.guid) { subscription ->
                    subscription.url = newUrl
                }
                if (!updated) throw IllegalStateException("Could not migrate subscription URL for ${cache.guid}")
            }
        }
        if (!MmkvManager.encodeSettings(migrationKey, true)) {
            throw IllegalStateException("Could not persist legacy subscription URL migration marker")
        }
    }

    /**
     * Ensures only the single official MosHub subscription exists.
     * All legacy built-in subscriptions are purged on upgrade/launch.
     */
    private fun ensureDefaultSubscription() {
        val legacySubIds = listOf(
            "__bunker_sub_whitelist__",
            "__bunker_sub_factory__",
            "__bunker_sub_turbo__",
            "__bunker_sub_youtube__",
            "__bunker_sub_tg_sos__",
            "__bunker_sub_discord__",
            "__bunker_sub_gold__"
        )
        for (legacyId in legacySubIds) {
            // Legacy cleanup runs during Application.onCreate in every app process. A damaged
            // legacy index must never turn startup into a permanent crash loop, and absent
            // legacy records should not create empty indexes/settings on every launch.
            if (!MmkvManager.hasSubscriptionArtifacts(legacyId)) continue
            runCatching {
                MmkvManager.removeSubscription(legacyId)
            }.onFailure { error ->
                LogUtil.e(ANG_PACKAGE, "Could not safely remove legacy subscription $legacyId", error)
            }
        }

        val existingDefault = decodeSubscription(DEFAULT_SUBSCRIPTION_ID)
        if (existingDefault == null) {
            val defaultSub = SubscriptionItem(
                remarks = "Бункер МИКС",
                url = AppConfig.BUNKER_DEFAULT_SUB_URL,
                enabled = true,
                autoUpdate = true,
                allowInsecureUrl = true
            )
            encodeSubscription(DEFAULT_SUBSCRIPTION_ID, defaultSub)

            val subsList = decodeSubsList()
            if (subsList.moveItem(subsList.lastIndex, 0)) {
                MmkvManager.encodeSubsList(subsList)
            }
        } else {
            var updated = false
            if (existingDefault.url != AppConfig.BUNKER_DEFAULT_SUB_URL) {
                existingDefault.url = AppConfig.BUNKER_DEFAULT_SUB_URL
                updated = true
            }
            if (existingDefault.remarks != "Бункер МИКС") {
                existingDefault.remarks = "Бункер МИКС"
                updated = true
            }
            if (updated) {
                encodeSubscription(DEFAULT_SUBSCRIPTION_ID, existingDefault)
            }
        }
    }
}
