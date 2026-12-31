package com.material.xray.feature.settings

import android.app.Application
import android.net.Uri
import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.material.xray.core.common.connection.ConnectionStateCoordinator
import com.material.xray.core.data.repository.BackupManager
import com.material.xray.core.data.repository.BackupSummary
import com.material.xray.core.data.repository.PreparedBackupImport
import com.material.xray.core.data.repository.ProviderRoutingCoordinator
import com.material.xray.core.data.repository.SettingsRepository
import com.material.xray.core.data.repository.SubscriptionRepository
import com.material.xray.core.model.AppUpdateCheckStatus
import com.material.xray.core.model.ConnectionState
import com.material.xray.core.model.FakeDnsSettings
import com.material.xray.core.model.Ipv6Mode
import com.material.xray.core.model.LatencyTestConcurrency
import com.material.xray.core.model.LauncherIcon
import com.material.xray.core.model.LauncherName
import com.material.xray.core.model.LocalProxySettings
import com.material.xray.core.model.NotificationField
import com.material.xray.core.model.NotificationStyle
import com.material.xray.core.model.OtherVpnMode
import com.material.xray.core.model.RootConnectionBackend
import com.material.xray.core.model.RoutingPolicyControl
import com.material.xray.core.model.SniffingMode
import com.material.xray.core.model.XrayLogLevel
import com.material.xray.core.model.XrayOutbound
import com.material.xray.core.model.XrayRuntimeSettings
import com.material.xray.core.model.isInProgress
import com.material.xray.core.network.Ipv6Detector
import com.material.xray.core.runtime.AppUpdateChecker
import com.material.xray.core.runtime.GeoDataAsset
import com.material.xray.core.runtime.GeoDataManager
import com.material.xray.core.runtime.OemAutostartManager
import com.material.xray.core.runtime.SettingsRuntimeManager
import com.material.xray.core.runtime.XrayCoreVersion
import com.material.xray.core.ui.R
import com.material.xray.core.ui.components.ActionFeedback
import com.material.xray.core.xray.TproxyCompatibility
import com.material.xray.service.XrayService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.core.annotation.KoinViewModel

data class AssetUpdateMessage(
    @param:StringRes val messageResId: Int,
    val detail: String? = null,
)

data class BackupOperationMessage(
    @param:StringRes val messageResId: Int,
    val detail: String? = null,
)

private const val APP_UPDATE_CHECK_STATUS_MINIMUM_DURATION_MILLIS = 750L
private const val RUNTIME_MODE_SETTLE_MILLIS = 200L

internal fun canClearGeoData(state: ConnectionState): Boolean = when (state) {
    ConnectionState.Connecting,
    ConnectionState.ApplyingRoutingChanges,
    ConnectionState.UpdatingRoutingData,
    ConnectionState.Disconnecting,
    -> false

    else -> true
}

@Suppress("TooManyFunctions")
@KoinViewModel
class SettingsViewModel(
    private val context: Application,
    private val settingsRepo: SettingsRepository,
    private val appUpdateChecker: AppUpdateChecker,
    private val backupManager: BackupManager,
    private val connectionStateCoordinator: ConnectionStateCoordinator,
    private val providerRoutingCoordinator: ProviderRoutingCoordinator,
    private val settingsRuntimeManager: SettingsRuntimeManager,
    private val oemAutostartManager: OemAutostartManager,
    private val geoDataManager: GeoDataManager,
    private val subscriptionRepository: SubscriptionRepository,
    ipv6Detector: Ipv6Detector,
    settingsDataState: SettingsDataState,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val _geoipUpdating = MutableStateFlow(false)
    private val _geositeUpdating = MutableStateFlow(false)
    private val _geoDataClearing = MutableStateFlow(false)
    private val _assetUpdateEvents = Channel<AssetUpdateMessage>(Channel.BUFFERED)
    private val _rootAccessDeniedEvents = Channel<Unit>(Channel.BUFFERED)
    private val _backupBusy = MutableStateFlow(false)
    private val _backupImportSummary = MutableStateFlow<BackupSummary?>(null)
    private val _backupEvents = Channel<BackupOperationMessage>(Channel.BUFFERED)
    private val _appUpdateCheckStatus = MutableStateFlow<AppUpdateCheckStatus?>(null)
    private val _appUpdateFeedback = MutableStateFlow<ActionFeedback?>(null)
    private val _geoDataUpdateFeedback = MutableStateFlow<Map<GeoDataAsset, ActionFeedback>>(emptyMap())
    private var preparedBackupImport: PreparedBackupImport? = null
    private var rootModeJob: Job? = null
    private var rootAccessJob: Job? = null
    private val _rootAccessChecking = MutableStateFlow(false)
    private var rootBackendJob: Job? = null

    val settings = settingsDataState.data
    val selectedSubscriptionRequiresHwid = settingsDataState.selectedSubscriptionRequiresHardwareId
    val selectedSubscriptionProfileDns = settingsDataState.selectedSubscriptionProfileDns
    val geoipUpdating: StateFlow<Boolean> = _geoipUpdating.asStateFlow()
    val geositeUpdating: StateFlow<Boolean> = _geositeUpdating.asStateFlow()
    val geoDataClearing: StateFlow<Boolean> = _geoDataClearing.asStateFlow()
    val connectionState = connectionStateCoordinator.state
    val ipv6SessionState = ipv6Detector.sessionState
    val geoDataDownloadProgress = geoDataManager.downloadProgress
    val geoDataLastUpdated = geoDataManager.lastUpdated
    val geoDataCachedSizes = geoDataManager.cachedSizes
    val assetUpdateEvents: Flow<AssetUpdateMessage> = _assetUpdateEvents.receiveAsFlow()
    val rootAccessDeniedEvents: Flow<Unit> = _rootAccessDeniedEvents.receiveAsFlow()
    val backupBusy: StateFlow<Boolean> = _backupBusy.asStateFlow()
    val backupImportSummary: StateFlow<BackupSummary?> = _backupImportSummary.asStateFlow()
    val backupEvents: Flow<BackupOperationMessage> = _backupEvents.receiveAsFlow()
    val rootAvailable: StateFlow<Boolean?> = settingsRuntimeManager.rootAvailable
    val rootAccessChecking: StateFlow<Boolean> = _rootAccessChecking.asStateFlow()
    val tproxyCompatibility: StateFlow<TproxyCompatibility> = settingsRuntimeManager.tproxyCompatibility
    val xrayCoreVersion: StateFlow<XrayCoreVersion> = settingsRuntimeManager.xrayCoreVersion
    val appUpdateCheckStatus: StateFlow<AppUpdateCheckStatus?> = _appUpdateCheckStatus.asStateFlow()
    val appUpdateFeedback = _appUpdateFeedback.asStateFlow()
    val geoDataUpdateFeedback = _geoDataUpdateFeedback.asStateFlow()
    val oemAutostartGuidance = oemAutostartManager.guidance

    init {
        viewModelScope.launch { settingsRuntimeManager.loadRuntimeDiagnostics() }
        viewModelScope.launch { geoDataManager.loadLastUpdated() }
    }

    fun setTunName(name: String) = updateXrayConfigStringSetting(name, currentSettings().tunName, settingsRepo::setTunName)

    fun setDnsServers(servers: String) = updateXrayConfigStringSetting(
        servers,
        currentSettings().dnsServers,
        settingsRepo::setDnsServers,
    )
    fun setDomesticDnsServers(servers: String) = updateXrayConfigStringSetting(
        servers,
        currentSettings().domesticDnsServers,
        settingsRepo::setDomesticDnsServers,
    )
    fun setSniffingMode(mode: SniffingMode) = viewModelScope.launch {
        if (mode == currentSettings().sniffingMode) return@launch
        settingsRepo.setSniffingMode(mode)
        reloadActiveConnectionIfConnected()
    }
    fun setFakeDnsPools(ipv4Pool: String, ipv6Pool: String) = viewModelScope.launch {
        val normalizedIpv4 = FakeDnsSettings.parseOrNullIpv4Pool(ipv4Pool) ?: return@launch
        val normalizedIpv6 = FakeDnsSettings.parseOrNullIpv6Pool(ipv6Pool) ?: return@launch
        val current = currentSettings()
        if (normalizedIpv4 == current.fakeDnsIpv4Pool && normalizedIpv6 == current.fakeDnsIpv6Pool) return@launch
        settingsRepo.setFakeDnsIpv4Pool(normalizedIpv4)
        settingsRepo.setFakeDnsIpv6Pool(normalizedIpv6)
        reloadActiveConnectionIfConnected()
    }
    fun setPreferProfileDns(enabled: Boolean) = viewModelScope.launch {
        val provider = selectedSubscriptionProfileDns.value.provider
        if (provider != null) {
            // The subscription decides for its own servers, so the answer belongs to it, not to the
            // global setting. Agreeing with the provider drops the override so later headers apply.
            subscriptionRepository.setUseProfileDnsOverrideForServer(
                settingsRepo.lastServerId.first(),
                enabled.takeIf { it != provider },
            )
            reloadActiveConnectionIfConnected()
            return@launch
        }
        if (enabled == currentSettings().preferProfileDns) return@launch
        settingsRepo.setPreferProfileDns(enabled)
        reloadActiveConnectionIfConnected()
    }
    fun setAutoConnect(enabled: Boolean) = viewModelScope.launch {
        settingsRepo.setAutoConnect(enabled)
        if (enabled) {
            oemAutostartManager.grantWithRoot(force = true)
        } else {
            oemAutostartManager.onAutoConnectDisabled()
        }
    }

    fun refreshXrayCoreVersion() = viewModelScope.launch { settingsRuntimeManager.refreshXrayCoreVersion() }

    fun refreshOemAutostartGuidance() = viewModelScope.launch {
        if (currentSettings().useRootService && rootAvailable.value == true) {
            oemAutostartManager.refreshWithRoot()
        } else {
            oemAutostartManager.refresh()
        }
    }

    fun hideOemAutostartNotice() = oemAutostartManager.hideNotice()

    fun openOemAutostartSettings() = oemAutostartManager.openSettings()

    fun retryRootAccess() {
        if (rootAccessJob?.isActive == true) return
        rootAccessJob = viewModelScope.launch {
            _rootAccessChecking.value = true
            try {
                settingsRuntimeManager.checkRootAvailability()
            } finally {
                _rootAccessChecking.value = false
            }
        }
    }

    fun setUseRootService(enabled: Boolean) {
        rootModeJob?.cancel()
        rootModeJob = viewModelScope.launch {
            delay(RUNTIME_MODE_SETTLE_MILLIS)
            if (enabled == currentSettings().useRootService) return@launch
            if (!enabled) {
                settingsRuntimeManager.setUseRootService(false)
                return@launch
            }

            val rootAvailable = settingsRuntimeManager.setUseRootService(true)
            if (!rootAvailable) {
                _rootAccessDeniedEvents.send(Unit)
                return@launch
            }

            if (currentSettings().autoConnect) oemAutostartManager.grantWithRoot(force = true)

            if (tproxyCompatibility.value != TproxyCompatibility.Checking) {
                settingsRuntimeManager.detectTproxyCompatibility()
            }
        }
    }
    fun setRootConnectionBackend(backend: RootConnectionBackend) {
        rootBackendJob?.cancel()
        rootBackendJob = viewModelScope.launch {
            delay(RUNTIME_MODE_SETTLE_MILLIS)
            if (backend == currentSettings().rootConnectionBackend) return@launch
            if (backend == RootConnectionBackend.Tproxy &&
                tproxyCompatibility.value is TproxyCompatibility.Unsupported
            ) {
                return@launch
            }
            settingsRuntimeManager.setRootConnectionBackend(backend)
        }
    }

    fun retryTproxyCompatibilityCheck() = checkTproxyCompatibility(forceRefresh = true)
    fun setBypassLan(enabled: Boolean) = viewModelScope.launch {
        if (enabled == currentSettings().bypassLan) return@launch
        settingsRepo.setBypassLan(enabled)
        reloadActiveConnectionIfConnected()
    }
    fun setBypassCaptivePortal(enabled: Boolean) = viewModelScope.launch {
        if (enabled == currentSettings().bypassCaptivePortal) return@launch
        settingsRepo.setBypassCaptivePortal(enabled)
        reloadActiveConnectionIfConnected()
    }
    fun setTunnelTetheredClients(enabled: Boolean) = viewModelScope.launch {
        if (enabled == currentSettings().tunnelTetheredClients) return@launch
        settingsRepo.setTunnelTetheredClients(enabled)
        reloadActiveConnectionIfConnected()
    }
    fun setDeviceTunnel(enabled: Boolean) = viewModelScope.launch {
        if (enabled == currentSettings().deviceTunnel) return@launch
        settingsRepo.setDeviceTunnel(enabled)
        reloadActiveConnectionIfConnected(includeWaitingForNetwork = !enabled)
    }
    fun setLocalProxyEnabled(enabled: Boolean) = viewModelScope.launch {
        if (enabled == currentSettings().localProxyEnabled) return@launch
        settingsRepo.setLocalProxyEnabled(enabled)
        reloadActiveConnectionIfConnected()
    }
    fun setLocalProxyAllowLan(enabled: Boolean) = viewModelScope.launch {
        val settings = currentSettings()
        if (enabled == settings.localProxy.allowLan) return@launch
        settingsRepo.setLocalProxyAllowLan(enabled)
        if (settings.localProxyEnabled) reloadActiveConnectionIfConnected()
    }
    fun setLocalProxyPort(port: Int) = viewModelScope.launch {
        val settings = currentSettings()
        if (port == settings.localProxy.port || !LocalProxySettings.isValidPort(port)) return@launch
        settingsRepo.setLocalProxyPort(port)
        if (settings.localProxyEnabled) reloadActiveConnectionIfConnected()
    }

    fun setLocalProxyUsername(username: String) = viewModelScope.launch {
        val settings = currentSettings()
        if (username == settings.localProxy.username || !LocalProxySettings.isValidCredential(username)) return@launch
        settingsRepo.setLocalProxyUsername(username)
        if (settings.localProxyEnabled) reloadActiveConnectionIfConnected()
    }
    fun setLocalProxyPassword(password: String) = viewModelScope.launch {
        val settings = currentSettings()
        if (password == settings.localProxy.password || !LocalProxySettings.isValidCredential(password)) return@launch
        settingsRepo.setLocalProxyPassword(password)
        if (settings.localProxyEnabled) reloadActiveConnectionIfConnected()
    }

    /** This device's address on the local network, for the local proxy's connection details. */
    suspend fun lanAddress(): String? = withContext(ioDispatcher) { deviceLanAddress() }
    fun setOtherVpnMode(mode: OtherVpnMode) = viewModelScope.launch {
        if (mode == currentSettings().otherVpnMode) return@launch
        settingsRepo.setOtherVpnMode(mode)
        reloadActiveConnectionIfConnected()
    }
    fun setIpv6Mode(mode: Ipv6Mode) = viewModelScope.launch {
        val settings = currentSettings()
        if (mode == settings.ipv6Mode) return@launch
        if (
            mode != Ipv6Mode.Off &&
            !isIpv6SelectionEnabled(settings.useRootService, settings.rootConnectionBackend, tproxyCompatibility.value)
        ) {
            return@launch
        }
        settingsRepo.setIpv6Mode(mode)
        reloadActiveConnectionIfConnected()
    }
    fun setXrayBufferSizeKiB(bufferSizeKiB: Int) = viewModelScope.launch {
        if (
            bufferSizeKiB == currentSettings().xrayBufferSizeKiB ||
            !XrayRuntimeSettings.isValidXrayBufferSizeKiB(bufferSizeKiB)
        ) {
            return@launch
        }
        settingsRepo.setXrayBufferSizeKiB(bufferSizeKiB)
        reloadActiveConnectionIfConnected()
    }
    fun setXrayGoMaxProcs(goMaxProcs: Int) = viewModelScope.launch {
        if (goMaxProcs == currentSettings().xrayGoMaxProcs || !XrayRuntimeSettings.isValidXrayGoMaxProcs(goMaxProcs)) return@launch
        settingsRepo.setXrayGoMaxProcs(goMaxProcs)
        reloadActiveConnectionIfConnected()
    }
    fun setTunMtu(mtu: Int) = viewModelScope.launch {
        if (mtu == currentSettings().tunMtu || !XrayRuntimeSettings.isValidTunMtu(mtu)) return@launch
        settingsRepo.setTunMtu(mtu)
        reloadActiveConnectionIfConnected()
    }
    fun setXrayMemoryRestartThresholdMiB(thresholdMiB: Int) = viewModelScope.launch {
        if (
            thresholdMiB == currentSettings().xrayMemoryRestartThresholdMiB ||
            !XrayRuntimeSettings.isValidXrayMemoryRestartThresholdMiB(thresholdMiB)
        ) {
            return@launch
        }
        settingsRepo.setXrayMemoryRestartThresholdMiB(thresholdMiB)
    }
    fun setPassiveHealthMonitoringEnabled(enabled: Boolean) = viewModelScope.launch {
        if (enabled == currentSettings().passiveHealthMonitoringEnabled) return@launch
        settingsRepo.setPassiveHealthMonitoringEnabled(enabled)
    }
    fun setXrayLogLevel(level: XrayLogLevel) = viewModelScope.launch {
        if (level == currentSettings().xrayLogLevel) return@launch
        settingsRepo.setXrayLogLevel(level)
        reloadActiveConnectionIfConnected()
    }
    fun setDefaultOutbound(outbound: XrayOutbound) = viewModelScope.launch {
        if (outbound == currentSettings().defaultOutbound) return@launch
        settingsRepo.setDefaultOutbound(outbound)
        reloadActiveConnectionIfConnected()
    }
    fun setLauncherIcon(icon: LauncherIcon) = viewModelScope.launch {
        if (icon == currentSettings().launcherIcon) return@launch
        settingsRuntimeManager.setLauncherIcon(icon)
    }
    fun setLauncherName(name: LauncherName) = viewModelScope.launch {
        if (name != currentSettings().launcherName) settingsRuntimeManager.setLauncherName(name)
    }
    fun setShowTitleBarLogo(enabled: Boolean) = viewModelScope.launch {
        if (enabled == currentSettings().showTitleBarLogo) return@launch
        settingsRepo.setShowTitleBarLogo(enabled)
    }
    fun setFloatingConnectButton(enabled: Boolean) = viewModelScope.launch {
        if (enabled == currentSettings().floatingConnectButton) return@launch
        settingsRepo.setFloatingConnectButton(enabled)
    }
    fun setShowAdvancedOptions(enabled: Boolean) = viewModelScope.launch {
        if (enabled == currentSettings().showAdvancedOptions) return@launch
        settingsRepo.setShowAdvancedOptions(enabled)
        reloadActiveConnectionIfConnected()
    }
    fun setRouteMxrayTrafficThroughXray(enabled: Boolean) = viewModelScope.launch {
        if (enabled == currentSettings().routeMxrayTrafficThroughXray) return@launch
        settingsRepo.setRouteMxrayTrafficThroughXray(enabled)
        reloadActiveConnectionIfConnected()
    }

    fun setNotificationUpdateIntervalMs(intervalMs: Int) = viewModelScope.launch {
        settingsRepo.setNotificationUpdateIntervalMs(intervalMs)
    }
    fun setNotificationStyle(style: NotificationStyle) = viewModelScope.launch {
        settingsRepo.setNotificationStyle(style)
    }
    fun setNotificationShowTrafficSpeed(enabled: Boolean) = viewModelScope.launch {
        settingsRepo.setNotificationShowTrafficSpeed(enabled)
    }
    fun setNotificationShowRamUsage(enabled: Boolean) = viewModelScope.launch {
        settingsRepo.setNotificationShowRamUsage(enabled)
    }
    fun setNotificationShowConnectionCount(enabled: Boolean) = viewModelScope.launch {
        settingsRepo.setNotificationShowConnectionCount(enabled)
    }
    fun setNotificationShowPing(enabled: Boolean) = viewModelScope.launch {
        settingsRepo.setNotificationShowPing(enabled)
    }
    fun setNotificationShowSessionTraffic(enabled: Boolean) = viewModelScope.launch {
        settingsRepo.setNotificationShowSessionTraffic(enabled)
    }
    fun setNotificationShowPinnedInterface(enabled: Boolean) = viewModelScope.launch {
        settingsRepo.setNotificationShowPinnedInterface(enabled)
    }
    fun setNotificationFieldEnabled(field: NotificationField, enabled: Boolean) = when (field) {
        NotificationField.TrafficSpeed -> setNotificationShowTrafficSpeed(enabled)
        NotificationField.RamUsage -> setNotificationShowRamUsage(enabled)
        NotificationField.ConnectionCount -> setNotificationShowConnectionCount(enabled)
        NotificationField.Ping -> setNotificationShowPing(enabled)
        NotificationField.SessionTraffic -> setNotificationShowSessionTraffic(enabled)
        NotificationField.PinnedInterface -> setNotificationShowPinnedInterface(enabled)
    }
    fun setNotificationFieldOrder(order: List<NotificationField>) = viewModelScope.launch {
        settingsRepo.setNotificationFieldOrder(order)
    }

    fun setSubscriptionSendHardwareId(enabled: Boolean) = viewModelScope.launch {
        settingsRepo.setSubscriptionSendHardwareId(enabled)
    }
    fun setDiagnosticsEnabled(enabled: Boolean) = viewModelScope.launch {
        if (enabled == currentSettings().diagnosticsEnabled) return@launch
        settingsRepo.setDiagnosticsEnabled(enabled)
    }
    fun setAppUpdateChecksEnabled(enabled: Boolean) = viewModelScope.launch {
        if (enabled == currentSettings().appUpdateChecksEnabled) return@launch
        settingsRuntimeManager.setAppUpdateChecksEnabled(enabled)
    }
    fun setAppUpdateIntervalSeconds(seconds: Int) = viewModelScope.launch {
        settingsRuntimeManager.setAppUpdateIntervalSeconds(seconds)
    }
    fun checkForAppUpdate() {
        if (_appUpdateCheckStatus.value?.isInProgress == true) return
        _appUpdateCheckStatus.value = AppUpdateCheckStatus.Starting
        viewModelScope.launch {
            var statusShownAtMillis: Long? = null
            val showStatus: suspend (AppUpdateCheckStatus) -> Unit = { status ->
                statusShownAtMillis?.let { shownAtMillis ->
                    val elapsedMillis = SystemClock.elapsedRealtime() - shownAtMillis
                    delay((APP_UPDATE_CHECK_STATUS_MINIMUM_DURATION_MILLIS - elapsedMillis).coerceAtLeast(0L))
                }
                _appUpdateCheckStatus.value = status
                statusShownAtMillis = SystemClock.elapsedRealtime()
            }
            try {
                val update = appUpdateChecker.check(manual = true, onStatus = showStatus)
                showStatus(
                    update?.let {
                        AppUpdateCheckStatus.UpdateAvailable(it.tagName)
                    } ?: AppUpdateCheckStatus.UpToDate,
                )
                _appUpdateFeedback.value = ActionFeedback(successful = true)
            } catch (error: CancellationException) {
                _appUpdateCheckStatus.value = null
                throw error
            } catch (_: Exception) {
                showStatus(AppUpdateCheckStatus.Failed)
                _appUpdateFeedback.value = ActionFeedback(successful = false)
            }
        }
    }
    fun setRoutingPolicyControl(policy: RoutingPolicyControl) = viewModelScope.launch {
        if (policy == currentSettings().routingPolicyControl) return@launch
        settingsRepo.setRoutingPolicyControl(policy)
        if (policy == RoutingPolicyControl.SubscriptionProvider) {
            providerRoutingCoordinator.refreshSelectedServer()
        }
    }

    fun setGeoipUrl(url: String) = viewModelScope.launch { settingsRepo.setGeoipUrl(url) }
    fun setGeositeUrl(url: String) = viewModelScope.launch { settingsRepo.setGeositeUrl(url) }
    fun setGeoDataUpdateIntervalSeconds(asset: GeoDataAsset, seconds: Int) = viewModelScope.launch {
        when (asset) {
            GeoDataAsset.GEOIP -> settingsRepo.setGeoipUpdateIntervalSeconds(seconds)
            GeoDataAsset.GEOSITE -> settingsRepo.setGeositeUpdateIntervalSeconds(seconds)
        }
    }

    fun setGeoDataUpdateChecksEnabled(asset: GeoDataAsset, enabled: Boolean) = viewModelScope.launch {
        when (asset) {
            GeoDataAsset.GEOIP -> settingsRepo.setGeoipUpdateChecksEnabled(enabled)
            GeoDataAsset.GEOSITE -> settingsRepo.setGeositeUpdateChecksEnabled(enabled)
        }
    }

    fun setLatencyCheckUrl(url: String) = viewModelScope.launch { settingsRepo.setLatencyCheckUrl(url) }
    fun setLatencyTestConcurrency(concurrency: Int) = viewModelScope.launch {
        if (!LatencyTestConcurrency.isValid(concurrency)) return@launch
        settingsRepo.setLatencyTestConcurrency(concurrency)
    }
    fun setSortOutboundsByLatency(enabled: Boolean) = viewModelScope.launch {
        settingsRepo.setSortOutboundsByLatency(enabled)
    }

    fun updateGeoipAsset(url: String) {
        updateGeoDataAsset(
            asset = GeoDataAsset.GEOIP,
            url = url,
            updating = _geoipUpdating,
            successMessageResId = R.string.settings_geoip_updated,
        )
    }

    fun updateGeositeAsset(url: String) {
        updateGeoDataAsset(
            asset = GeoDataAsset.GEOSITE,
            url = url,
            updating = _geositeUpdating,
            successMessageResId = R.string.settings_geosite_updated,
        )
    }

    fun clearGeoData(asset: GeoDataAsset? = null) {
        if (_geoDataClearing.value) return
        if (!canClearGeoData(connectionState.value)) return
        if (asset == null && isGeoDataOperationInProgress()) return
        val assetUpdating = when (asset) {
            GeoDataAsset.GEOIP -> _geoipUpdating.value
            GeoDataAsset.GEOSITE -> _geositeUpdating.value
            null -> false
        }
        if (assetUpdating) return
        _geoDataClearing.value = true
        viewModelScope.launch {
            try {
                val result = runCatching { geoDataManager.clearCachedData(asset) }
                result.exceptionOrNull()?.let { error ->
                    if (error is CancellationException) throw error
                }
                if (result.isSuccess) {
                    _assetUpdateEvents.send(
                        if (asset == null) {
                            AssetUpdateMessage(R.string.settings_geodata_cleared)
                        } else {
                            AssetUpdateMessage(R.string.settings_geo_asset_deleted, asset.displayName)
                        },
                    )
                } else {
                    val detail = requireNotNull(result.exceptionOrNull()).message
                    _assetUpdateEvents.send(
                        detail?.takeIf(String::isNotBlank)?.let {
                            AssetUpdateMessage(R.string.settings_geodata_clear_failed_with_detail, it)
                        } ?: AssetUpdateMessage(R.string.settings_geodata_clear_failed),
                    )
                }
            } finally {
                _geoDataClearing.value = false
            }
        }
    }

    fun exportBackup(uri: Uri) {
        if (_backupBusy.value) return
        viewModelScope.launch {
            _backupBusy.value = true
            val result = runCatching { withContext(ioDispatcher) { backupManager.export(uri.toString()) } }
            result.exceptionOrNull()?.let { error ->
                if (error is CancellationException) throw error
            }
            _backupEvents.send(
                if (result.isSuccess) {
                    BackupOperationMessage(R.string.settings_backup_exported)
                } else {
                    backupFailureMessage(
                        defaultMessageResId = R.string.settings_backup_export_failed,
                        detailedMessageResId = R.string.settings_backup_export_failed_with_detail,
                        error = requireNotNull(result.exceptionOrNull()),
                    )
                },
            )
            _backupBusy.value = false
        }
    }

    fun prepareBackupImport(uri: Uri) {
        if (_backupBusy.value) return
        viewModelScope.launch {
            _backupBusy.value = true
            val result = runCatching { withContext(ioDispatcher) { backupManager.prepareImport(uri.toString()) } }
            result.onSuccess { prepared ->
                preparedBackupImport = prepared
                _backupImportSummary.value = prepared.summary
            }.onFailure { error ->
                if (error is CancellationException) throw error
                _backupEvents.send(
                    backupFailureMessage(
                        defaultMessageResId = R.string.settings_backup_import_failed,
                        detailedMessageResId = R.string.settings_backup_import_failed_with_detail,
                        error = error,
                    ),
                )
            }
            _backupBusy.value = false
        }
    }

    fun dismissBackupImport() {
        if (_backupBusy.value) return
        preparedBackupImport = null
        _backupImportSummary.value = null
    }

    fun confirmBackupImport() {
        val prepared = preparedBackupImport ?: return
        if (_backupBusy.value) return
        viewModelScope.launch {
            _backupBusy.value = true
            val result = runCatching { withContext(ioDispatcher) { backupManager.restore(prepared) } }
            result.exceptionOrNull()?.let { error ->
                if (error is CancellationException) throw error
            }
            if (result.isSuccess) {
                preparedBackupImport = null
                _backupImportSummary.value = null
                _backupEvents.send(BackupOperationMessage(R.string.settings_backup_imported))
            } else {
                _backupEvents.send(
                    backupFailureMessage(
                        defaultMessageResId = R.string.settings_backup_import_failed,
                        detailedMessageResId = R.string.settings_backup_import_failed_with_detail,
                        error = requireNotNull(result.exceptionOrNull()),
                    ),
                )
            }
            _backupBusy.value = false
        }
    }

    private fun backupFailureMessage(
        @StringRes defaultMessageResId: Int,
        @StringRes detailedMessageResId: Int,
        error: Throwable,
    ): BackupOperationMessage = error.message?.takeIf { it.isNotBlank() }?.let { detail ->
        BackupOperationMessage(detailedMessageResId, detail)
    } ?: BackupOperationMessage(defaultMessageResId)

    private fun updateGeoDataAsset(
        asset: GeoDataAsset,
        url: String,
        updating: MutableStateFlow<Boolean>,
        @StringRes successMessageResId: Int,
    ) {
        if (updating.value || _geoDataClearing.value) return
        updating.value = true
        viewModelScope.launch {
            try {
                runCatching {
                    settingsRuntimeManager.updateGeoDataAsset(asset, url)
                }.onSuccess {
                    _geoDataUpdateFeedback.update { feedback -> feedback + (asset to ActionFeedback(successful = true)) }
                    _assetUpdateEvents.send(AssetUpdateMessage(successMessageResId))
                }.onFailure { error ->
                    if (error is CancellationException) throw error
                    _geoDataUpdateFeedback.update { it + (asset to ActionFeedback(successful = false)) }
                    _assetUpdateEvents.send(
                        error.message?.let { detail ->
                            AssetUpdateMessage(R.string.settings_asset_update_failed_with_detail, detail)
                        } ?: AssetUpdateMessage(R.string.settings_asset_update_failed),
                    )
                }
            } finally {
                updating.value = false
            }
        }
    }

    private fun isGeoDataOperationInProgress(): Boolean = _geoipUpdating.value || _geositeUpdating.value || _geoDataClearing.value

    private fun updateXrayConfigStringSetting(
        newValue: String,
        currentValue: String,
        setter: suspend (String) -> Unit,
    ) {
        viewModelScope.launch {
            val trimmedValue = newValue.trim()
            if (trimmedValue == currentValue) return@launch
            setter(trimmedValue)
            reloadActiveConnectionIfConnected()
        }
    }

    private fun reloadActiveConnectionIfConnected(includeWaitingForNetwork: Boolean = false) {
        val state = connectionStateCoordinator.state.value
        if (state is ConnectionState.Connected || (includeWaitingForNetwork && state is ConnectionState.WaitingForNetwork)) {
            XrayService.reload(context)
        }
    }

    private fun checkTproxyCompatibility(forceRefresh: Boolean = false) {
        if (tproxyCompatibility.value == TproxyCompatibility.Checking) return
        viewModelScope.launch {
            settingsRuntimeManager.detectTproxyCompatibility(forceRefresh)
        }
    }

    private fun currentSettings() = checkNotNull(settings.value) { "Settings are not loaded" }
}

internal fun isIpv6SelectionEnabled(
    rootServiceActive: Boolean,
    backend: RootConnectionBackend,
    compatibility: TproxyCompatibility,
): Boolean = !(
    rootServiceActive &&
        backend == RootConnectionBackend.Tproxy &&
        compatibility is TproxyCompatibility.Supported &&
        !compatibility.ipv6
    )
