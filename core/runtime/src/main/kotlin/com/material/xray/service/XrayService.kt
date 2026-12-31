package com.material.xray.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.InetAddresses
import android.net.IpPrefix
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.material.xray.core.android.locale.appLocaleChanges
import com.material.xray.core.android.locale.forAppLanguage
import com.material.xray.core.android.locale.localizedString
import com.material.xray.core.common.connection.ConnectionEvent
import com.material.xray.core.common.connection.ConnectionStateCoordinator
import com.material.xray.core.common.format.scaleBytes
import com.material.xray.core.common.log.LogBuffer
import com.material.xray.core.common.log.LogSource
import com.material.xray.core.connection.ConnectionAttemptOutcome
import com.material.xray.core.connection.ConnectionFailure
import com.material.xray.core.connection.ConnectionLifecycle
import com.material.xray.core.connection.ConnectionManager
import com.material.xray.core.connection.ConnectionPreparation
import com.material.xray.core.connection.ConnectionRequest
import com.material.xray.core.connection.ConnectionStep
import com.material.xray.core.connection.ConnectionStepExecutor
import com.material.xray.core.connection.NetworkRetargetResult
import com.material.xray.core.connection.NetworkRetargetRetryOutcome
import com.material.xray.core.connection.NetworkRetargetWorker
import com.material.xray.core.connection.OutboundTrafficTotals
import com.material.xray.core.connection.PhysicalRouteUpdateResult
import com.material.xray.core.connection.RootlessVpnNetworkPlan
import com.material.xray.core.connection.TPROXY_INTERFACE_LABEL
import com.material.xray.core.connection.VPN_SERVICE_INTERFACE_LABEL
import com.material.xray.core.connection.XrayHealthWatchdog
import com.material.xray.core.connection.XrayHealthWatchdogConfig
import com.material.xray.core.connection.bytesPerSecond
import com.material.xray.core.connection.metricsPollIntervalMs
import com.material.xray.core.connection.planRootlessVpnNetwork
import com.material.xray.core.connection.readOutboundTraffic
import com.material.xray.core.connection.retryNetworkRetarget
import com.material.xray.core.connection.routing.TproxyCompatibilityDetector
import com.material.xray.core.connection.routing.TunManager
import com.material.xray.core.data.app.AppInventorySource
import com.material.xray.core.data.repository.ProviderRoutingActiveUpdate
import com.material.xray.core.data.repository.ProviderRoutingCoordinator
import com.material.xray.core.data.repository.ServerRepository
import com.material.xray.core.data.repository.SettingsRepository
import com.material.xray.core.data.repository.SubscriptionRepository
import com.material.xray.core.database.DatabaseOpenChecker
import com.material.xray.core.database.dao.AppBypassDao
import com.material.xray.core.database.entity.AppRouteAssignment
import com.material.xray.core.database.entity.AppRouteMode
import com.material.xray.core.database.entity.routeAssignment
import com.material.xray.core.model.ActiveBalancerSelection
import com.material.xray.core.model.ConnectionProgress
import com.material.xray.core.model.ConnectionState
import com.material.xray.core.model.Ipv6Mode
import com.material.xray.core.model.NotificationField
import com.material.xray.core.model.NotificationSettings
import com.material.xray.core.model.NotificationStyle
import com.material.xray.core.model.PingMethod
import com.material.xray.core.model.RootConnectionBackend
import com.material.xray.core.model.ServerConfig
import com.material.xray.core.model.SessionTrafficMetrics
import com.material.xray.core.model.SniffingMode
import com.material.xray.core.model.XrayOutbound
import com.material.xray.core.model.XrayRuntimeSettings
import com.material.xray.core.model.primaryBalancerTag
import com.material.xray.core.model.proxyOutboundCount
import com.material.xray.core.model.withProfileDnsOverride
import com.material.xray.core.network.Ipv6Detector
import com.material.xray.core.network.Ipv6SessionState
import com.material.xray.core.network.ServerLatencyTester
import com.material.xray.core.root.RootShell
import com.material.xray.core.runtime.AlwaysOnVpnState
import com.material.xray.core.runtime.ConnectionManagerFactory
import com.material.xray.core.runtime.NetworkServerManager
import com.material.xray.core.runtime.SettingsRuntimeManager
import com.material.xray.core.runtime.StartupDiagnosticsLogger
import com.material.xray.core.runtime.XRAY_LOG_FILE_NAME
import com.material.xray.core.runtime.XrayLogStreamer
import com.material.xray.core.runtime.appStateFile
import com.material.xray.core.runtime.appXrayBinary
import com.material.xray.core.telemetry.ConnectionOutcome
import com.material.xray.core.telemetry.ConnectionTelemetryStep
import com.material.xray.core.telemetry.CoreRecoveryCause
import com.material.xray.core.telemetry.TelemetryConnectionContext
import com.material.xray.core.telemetry.TelemetryReporter
import com.material.xray.core.telemetry.TelemetryServiceMode
import com.material.xray.core.ui.R
import com.material.xray.core.ui.format.rateUnit
import com.material.xray.core.ui.format.sizeUnit
import com.material.xray.core.xray.ActiveConfigOverrideStore
import com.material.xray.core.xray.ConfigGenerator
import com.material.xray.core.xray.TproxyCompatibility
import com.material.xray.core.xray.TunInterfaceDetector
import com.material.xray.core.xray.XrayState
import com.material.xray.core.xray.XrayStateReadResult
import java.io.FileDescriptor
import java.io.PrintWriter
import java.text.NumberFormat
import java.util.Locale
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.koin.android.ext.android.inject

@Suppress("LargeClass")
class XrayService(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : VpnService() {

    private val rootShell: RootShell by inject()

    private val appBypassDao: AppBypassDao by inject()

    private val appInventory: AppInventorySource by inject()

    private val databaseOpenChecker: DatabaseOpenChecker by inject()

    private val serverRepository: ServerRepository by inject()
    private val networkServerManager: NetworkServerManager by inject()

    private val subscriptionRepository: SubscriptionRepository by inject()

    private val settingsRepo: SettingsRepository by inject()
    private val settingsRuntimeManager: SettingsRuntimeManager by inject()

    private val connectionStateCoordinator: ConnectionStateCoordinator by inject()

    private val alwaysOnVpnState: AlwaysOnVpnState by inject()

    private val logBuffer: LogBuffer by inject()

    private val connectionManagerFactory: ConnectionManagerFactory by inject()

    private val providerRoutingCoordinator: ProviderRoutingCoordinator by inject()

    private val startupDiagnosticsLogger: StartupDiagnosticsLogger by inject()

    private val serverLatencyTester: ServerLatencyTester by inject()

    private val tproxyCompatibilityDetector: TproxyCompatibilityDetector by inject()

    private val activeConfigOverrideStore: ActiveConfigOverrideStore by inject()

    private val telemetryReporter: TelemetryReporter by inject()

    private val ipv6Detector: Ipv6Detector by inject()

    private lateinit var connectionManager: ConnectionManager
    private lateinit var connectionLifecycle: ConnectionLifecycle
    private lateinit var healthWatchdog: XrayHealthWatchdog
    private lateinit var xrayLogStreamer: XrayLogStreamer
    private val stepExecutor by lazy {
        ConnectionStepExecutor(
            elapsedRealtime = SystemClock::elapsedRealtime,
            log = { message -> logBuffer.append(LogSource.APP, message) },
            onProgressStarted = connectionStateCoordinator::beginConnectionProgress,
            onProgressFinished = connectionStateCoordinator::endConnectionProgress,
            onTraceStarted = telemetryReporter::startConnectionStep,
            onTelemetryStepFailed = telemetryReporter::recordConnectionStepFailure,
        )
    }
    private val stateFile by lazy { appStateFile(this) }
    private val waitingForNetworkMarker by lazy { filesDir.resolve(WAITING_FOR_NETWORK_MARKER_FILE) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val activeConfig: ServerConfig?
        get() = connectionLifecycle.activeConfig
    private val networkCallbacks = mutableListOf<ConnectivityManager.NetworkCallback>()
    private lateinit var networkRetargetWorker: NetworkRetargetWorker
    private var activePhysicalNetwork: PhysicalNetworkSnapshot? = null
    private var networkCallbacksAvailable = false

    // Written by main-thread command paths, read and rewritten by the IO watchdog loop.
    @Volatile
    private var lastNetworkSafetyCheckAtMs = 0L
    private var lastRootAccessCheckAtMs = 0L
    private var lastRootAccessConfirmedAtMs = 0L
    private var processRecoveryJob: Job? = null
    private var alwaysOnRetryJob: Job? = null
    private var waitingForNetworkFallbackJob: Job? = null
    private var fullReconfigurationPending = false

    /** Whether the running session carries IPv6, which later partial updates must keep. */
    @Volatile
    private var sessionAllowIpv6: Boolean? = null

    /** Whether the current session runs the device tunnel; false while only the local proxy runs. */
    @Volatile private var sessionDeviceTunnel = true

    /** The Auto verdict the running session was built with; null outside Auto. */
    private var sessionAutoIpv6: Boolean? = null

    /** The network that verdict was given for; a recheck only matters once this changes. */
    private var sessionIpv6Network: String? = null
    private var ipv6ConfirmJob: Job? = null
    private var ipv6RecheckJob: Job? = null

    @Volatile
    private var xrayMemoryRestartThresholdMiB = XrayRuntimeSettings.DEFAULT_XRAY_MEMORY_RESTART_THRESHOLD_MIB

    @Volatile
    private var passiveHealthMonitoringEnabled = SettingsRepository.DEFAULT_PASSIVE_HEALTH_MONITORING_ENABLED

    @Volatile
    private var rootServiceRequested: Boolean? = null
    private var balancerSelectionJob: Job? = null
    private var balancerSelectionTag: String? = null
    private var pingJob: Job? = null
    private var vpnInterface: ParcelFileDescriptor? = null

    // Written on the main thread, read by the IO metrics loop.
    @Volatile
    private var notificationSettings = NotificationSettings()

    // Written on the main thread, read by the IO metrics loop to skip redundant updates.
    @Volatile
    private var notificationMetrics = NotificationMetrics()
    private var metricsJob: Job? = null
    private var metricsIntervalMs = 0
    private var lastNotificationContent: NotificationContent? = null
    private var terminalFailureNotificationShown = false

    @Volatile private var screenInteractive = true
    private var consecutiveRootAccessFailures = 0
    private var screenStateReceiverRegistered = false
    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val interactive = when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> true
                Intent.ACTION_SCREEN_OFF -> false
                else -> return
            }
            if (screenInteractive == interactive) return
            screenInteractive = interactive
            if (interactive && ::healthWatchdog.isInitialized) healthWatchdog.reschedule()
            updateBalancerSelectionTracker()
            updatePingTracker()
            updateMetricsJob()
        }
    }
    private val networkRetargetWakeLock by lazy {
        getSystemService(PowerManager::class.java).newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "$packageName:network-retarget",
        ).apply {
            setReferenceCounted(false)
        }
    }
    private val connectionCommandWakeLock by lazy {
        getSystemService(PowerManager::class.java).newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "$packageName:connection-command",
        ).apply {
            setReferenceCounted(false)
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            alwaysOnVpnState.update(isAlwaysOn)
        }
        createNotificationChannel()
        startAsForeground(
            localizedString(R.string.app_name),
            localizedString(R.string.notification_status_starting),
            showDisconnectAction = false,
        )

        screenInteractive = getSystemService(PowerManager::class.java).isInteractive
        xrayLogStreamer = XrayLogStreamer(filesDir.resolve(XRAY_LOG_FILE_NAME), logBuffer).also { it.start(scope) }
        connectionManager = connectionManagerFactory.create(withLogDrain = xrayLogStreamer::drainAndReset)
        connectionLifecycle = ConnectionLifecycle(
            scope = scope,
            beforeCommand = ::acquireConnectionCommandWakeLock,
            afterCommand = ::releaseConnectionCommandWakeLock,
            runAttempt = { request ->
                executeStep(
                    ConnectionStep(
                        label = "Establish Xray connection",
                        progress = ConnectionProgress.PreparingRuntime,
                        isSuccessful = { it != ConnectionAttemptOutcome.Failed },
                        action = {
                            connectOnceWithCurrentSettings(
                                config = request.config,
                                transitionState = request.transitionState,
                                preparation = request.preparation,
                            )
                        },
                    ),
                )
            },
            currentFailure = {
                val error = connectionStateCoordinator.state.value as? ConnectionState.Error
                ConnectionFailure(
                    message = error?.message ?: localizedString(R.string.notification_unknown_connection_error),
                    retryable = error?.retryable != false,
                )
            },
            onConnected = {
                alwaysOnRetryJob?.cancel()
                alwaysOnRetryJob = null
                setWaitingForNetworkMarker(false)
            },
            onWaitingForNetwork = {
                alwaysOnRetryJob?.cancel()
                alwaysOnRetryJob = null
                connectionManager.clearFailedTransitionGuard()
                closeVpnInterface()
                setWaitingForNetworkMarker(true)
                if (currentPhysicalNetworkSnapshot() != null) {
                    scheduleNetworkRetarget("network appeared while waiting", settle = false)
                }
            },
            onExhausted = { failure ->
                setWaitingForNetworkMarker(false)
                connectionManager.clearFailedTransitionGuard()
                closeVpnInterface()
                if (isRunningAlwaysOnVpn() && failure.retryable) {
                    scheduleAlwaysOnRetry()
                } else {
                    showConnectionFailureNotification(failure.message)
                }
            },
            onCommandFailure = ::handleUnexpectedCommandFailure,
            onIdle = {
                if (connectionStateCoordinator.state.value is ConnectionState.Disconnected) updateNotification()
            },
        )
        healthWatchdog = XrayHealthWatchdog(
            scope = scope,
            stateCoordinator = connectionStateCoordinator,
            healthProbe = connectionManager,
            log = logBuffer,
            config = XrayHealthWatchdogConfig(
                processIntervalMs = PROCESS_WATCHDOG_INTERVAL_MS,
                tproxyCheckIntervalMs = TPROXY_HEALTH_CHECK_INTERVAL_MS,
                memoryCheckIntervalMs = MEMORY_HEALTH_CHECK_INTERVAL_MS,
                apiProbeIntervalMs = LOCAL_API_HEALTH_PROBE_INTERVAL_MS,
                snapshotIntervalMs = LOCAL_HEALTH_SNAPSHOT_INTERVAL_MS,
                tunnelFailureThreshold = TUNNEL_FAILURE_THRESHOLD,
                apiFailureThreshold = LOCAL_API_FAILURE_THRESHOLD,
                checkFailureLogThreshold = HEALTH_CHECK_FAILURE_LOG_THRESHOLD,
            ),
            passiveMonitoringEnabled = { passiveHealthMonitoringEnabled },
            memoryRestartThresholdMiB = { xrayMemoryRestartThresholdMiB },
            elapsedRealtime = SystemClock::elapsedRealtime,
            tunnelAvailable = { state ->
                if (connectionManager.isUsingRootRuntime) {
                    connectionManager.isRootTrafficAvailable(TunInterfaceDetector.isInterfaceUp(state.tunName))
                } else {
                    !sessionDeviceTunnel || vpnInterface?.fileDescriptor?.valid() == true
                }
            },
            runtimeModeRecoveryReason = ::runtimeModeRecoveryReason,
            scheduleNetworkSafetyCheck = ::maybeScheduleNetworkSafetyCheck,
            recover = { cause, reason, watchedPid, pidToKill ->
                recoverNativeProcess(cause, reason, watchedPid, pidToKill)
            },
            intervalScale = ::healthIntervalScale,
        )
        networkRetargetWorker = NetworkRetargetWorker(
            scope = scope,
            settleDelayMs = NETWORK_RETARGET_SETTLE_DELAY_MS,
            shouldHandle = { activeConfig != null },
            beforeBatch = ::acquireNetworkRetargetWakeLock,
            afterBatch = ::releaseNetworkRetargetWakeLock,
            onFailure = { error ->
                logBuffer.append(LogSource.APP, "Network verification failed: ${error.message ?: error.javaClass.simpleName}")
            },
            handle = ::retargetNetworkUntilStable,
        )

        scope.launch {
            connectionStateCoordinator.state.drop(1).collect { state ->
                telemetryReporter.recordConnectionState(state)
                handleStateSideEffects(state)
                updateNotification()
                XrayTileService.requestStateRefresh(this@XrayService)
            }
        }

        scope.launch {
            connectionStateCoordinator.activeBalancerSelectionSubscribers.collect {
                updateBalancerSelectionTracker()
            }
        }

        scope.launch {
            connectionStateCoordinator.sessionTrafficSubscribers.collect {
                updateMetricsJob()
            }
        }

        scope.launch {
            connectionStateCoordinator.activePingSubscribers.collect {
                updatePingTracker()
            }
        }

        scope.launch {
            settingsRepo.notificationSettings.collectLatest { settings ->
                notificationSettings = settings
                if (!settings.showTrafficSpeed) {
                    notificationMetrics = notificationMetrics.copy(proxyBps = null, directBps = null)
                }
                if (!settings.showSessionTraffic) {
                    notificationMetrics = notificationMetrics.copy(sessionUplinkBytes = null, sessionDownlinkBytes = null)
                }
                if (!settings.showPing) notificationMetrics = notificationMetrics.copy(pingMs = null)
                updateMetricsJob()
                updatePingTracker()
                updateNotification()
            }
        }

        scope.launch {
            settingsRepo.xrayMemoryRestartThresholdMiB.collect { thresholdMiB ->
                xrayMemoryRestartThresholdMiB = thresholdMiB
            }
        }

        scope.launch {
            settingsRepo.useRootService.collect { requested ->
                rootServiceRequested = requested
            }
        }

        scope.launch {
            settingsRepo.passiveHealthMonitoringEnabled.collect { enabled ->
                if (passiveHealthMonitoringEnabled == enabled) return@collect
                passiveHealthMonitoringEnabled = enabled
                logBuffer.append(
                    LogSource.APP,
                    "Passive connection health monitoring ${if (enabled) "enabled" else "disabled"}",
                )
                if (connectionStateCoordinator.state.value !is ConnectionState.Connected) return@collect
                stopProcessWatchdog()
                (connectionStateCoordinator.state.value as? ConnectionState.Connected)?.let(::startProcessWatchdog)
            }
        }

        scope.launch {
            appLocaleChanges.collect {
                refreshLocalizedSystemUi()
            }
        }

        ContextCompat.registerReceiver(
            this,
            screenStateReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        screenStateReceiverRegistered = true
        registerNetworkCallback()
        val tetherPollingBackend = combine(
            connectionStateCoordinator.state,
            settingsRepo.tunnelTetheredClients,
            settingsRepo.rootConnectionBackend,
        ) { state, tetherEnabled, backend ->
            backend.takeIf {
                state is ConnectionState.Connected && tetherEnabled && connectionManager.isUsingRootRuntime
            }
        }.stateIn(scope, SharingStarted.Eagerly, null)
        scope.launch {
            while (isActive) {
                tetherPollingBackend.filterNotNull().first()
                delay(LOCAL_ADDRESS_CHECK_INTERVAL_MS)
                tetherPollingBackend.value?.let { refreshTetherLocalAddresses(it) }
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshLocalizedSystemUi()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONNECT -> {
                startAsForeground(
                    localizedString(R.string.app_name),
                    localizedString(R.string.notification_status_starting),
                    showDisconnectAction = false,
                )
                val configJson = intent.getStringExtra(EXTRA_SERVER_CONFIG) ?: return START_NOT_STICKY
                launchConnectionCommand {
                    // Home and the tile both connect the selected server.
                    val config = (networkServerManager.selectForConnection() ?: Json.decodeFromString<ServerConfig>(configJson))
                        .withProfileDnsOverride(settingsRepo.lastServerId.first())
                    connectionLifecycle.updateActiveConfig(config)
                    connectWithCurrentSettings(config)
                }
            }

            ACTION_AUTO_CONNECT -> {
                startAsForeground(
                    localizedString(R.string.app_name),
                    localizedString(R.string.notification_status_starting),
                    showDisconnectAction = false,
                )
                launchConnectionCommand { autoConnect() }
            }

            ACTION_RECOVER_AFTER_PACKAGE_REPLACEMENT -> {
                startAsForeground(
                    localizedString(R.string.app_name),
                    localizedString(R.string.notification_status_starting),
                    showDisconnectAction = false,
                )
                launchConnectionCommand {
                    if (isRunningAlwaysOnVpn()) {
                        connectAlwaysOnVpn()
                    } else {
                        restoreRunningConnectionStatus(connectIfMissing = true)
                    }
                }
            }

            ACTION_SWITCH_SERVER -> {
                startAsForeground(
                    localizedString(R.string.app_name),
                    localizedString(R.string.notification_status_switching_server),
                    showDisconnectAction = false,
                )
                requestReconfiguration(forceFull = false)
            }

            ACTION_DISCONNECT -> {
                if (isRunningAlwaysOnVpn()) {
                    lastNotificationContent = null
                    updateNotification()
                } else {
                    launchDisconnectCommand()
                }
            }

            ACTION_FORCE_DISCONNECT -> launchDisconnectCommand()

            ACTION_RELOAD -> {
                requestReconfiguration(forceFull = true)
            }

            ACTION_RELOAD_APP_ROUTING -> {
                launchConnectionCommand { reloadAppRouting() }
            }

            ACTION_RELOAD_XRAY_ROUTING -> {
                launchConnectionCommand { reloadXrayRouting() }
            }

            ACTION_RESTORE_STATUS -> {
                startAsForeground(
                    localizedString(R.string.app_name),
                    localizedString(R.string.notification_status_starting),
                    showDisconnectAction = false,
                )
                launchConnectionCommand {
                    if (isRunningAlwaysOnVpn()) {
                        connectAlwaysOnVpn()
                    } else {
                        restoreRunningConnectionStatus()
                    }
                }
            }

            SERVICE_INTERFACE -> {
                alwaysOnVpnState.update(true)
                launchConnectionCommand { connectAlwaysOnVpn() }
            }
        }
        if (intent == null) {
            launchConnectionCommand {
                if (isRunningAlwaysOnVpn()) {
                    connectAlwaysOnVpn()
                } else {
                    restoreRunningConnectionStatus(restoreWaitingSession = true)
                }
            }
        }
        return START_STICKY
    }

    private fun launchDisconnectCommand() {
        alwaysOnRetryJob?.cancel()
        alwaysOnRetryJob = null
        cancelWaitingForNetworkRetry()
        launchConnectionCommand {
            connectionLifecycle.updateActiveConfig(null)
            activePhysicalNetwork = null
            setWaitingForNetworkMarker(false)
            stopProcessWatchdog()
            connectionManager.disconnect()
            closeVpnInterface()
            stopSelf()
        }
    }

    override fun onDestroy() {
        if (screenStateReceiverRegistered) {
            unregisterReceiver(screenStateReceiver)
            screenStateReceiverRegistered = false
        }
        unregisterNetworkCallback()
        if (::connectionLifecycle.isInitialized) connectionLifecycle.updateActiveConfig(null)
        activePhysicalNetwork = null
        if (::networkRetargetWorker.isInitialized) networkRetargetWorker.close()
        releaseNetworkRetargetWakeLock()
        releaseConnectionCommandWakeLock()
        processRecoveryJob?.cancel()
        waitingForNetworkFallbackJob?.cancel()
        stopBalancerSelectionTracker()
        stopProcessWatchdog()
        if (::xrayLogStreamer.isInitialized) xrayLogStreamer.close()
        val rootManagedTunnel = ::connectionManager.isInitialized &&
            (connectionManager.isUsingRootRuntime || connectionStateCoordinator.state.value.describesRootManagedTunnel())
        if (::connectionManager.isInitialized) connectionManager.prepareForServiceDestruction()
        scope.cancel()
        // A root-managed core keeps running after this service is gone, so a state describing it
        // stays true. The rootless core is a child of this process and dies with it, so leaving
        // that state as connected would strand the UI, the tile, and every disconnect request.
        if (!rootManagedTunnel) connectionStateCoordinator.markRuntimeStopped()
        closeVpnInterface()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = super.onBind(intent)

    override fun dump(fd: FileDescriptor, writer: PrintWriter, args: Array<out String>) {
        writer.println("state=${connectionStateCoordinator.state.value}")
        writer.println("rootRuntime=${::connectionManager.isInitialized && connectionManager.isUsingRootRuntime}")
        writer.println("--- logs ---")
        writer.print(logBuffer.formatAll())
    }

    private fun launchConnectionCommand(block: suspend () -> Unit) {
        connectionLifecycle.launch(block)
    }

    private fun requestReconfiguration(forceFull: Boolean) {
        fullReconfigurationPending = fullReconfigurationPending || forceFull
        connectionLifecycle.launchLatest(RECONFIGURE_SETTLE_DELAY_MS) {
            val runFullReconfiguration = fullReconfigurationPending
            fullReconfigurationPending = false
            reloadActiveConnection(forceFull = runFullReconfiguration)
        }
    }

    private suspend fun <T> runConnectionCommand(block: suspend () -> T): T = connectionLifecycle.serialized(block)

    private suspend fun <T> executeStep(step: ConnectionStep<T>): T = stepExecutor.execute(step)

    private suspend fun connectWithCurrentSettings(config: ServerConfig): ConnectionAttemptOutcome = connectWithCurrentSettings(
        config,
        ConnectionState.Connecting,
    )

    private suspend fun connectWithCurrentSettings(
        config: ServerConfig,
        transitionState: ConnectionState = ConnectionState.Connecting,
        preparation: ConnectionPreparation = ConnectionPreparation.Full,
    ): ConnectionAttemptOutcome {
        startupDiagnosticsLogger.logIfMissing()
        terminalFailureNotificationShown = false
        getSystemService(NotificationManager::class.java).cancel(FAILURE_NOTIFICATION_ID)
        val runtimeSettings = settingsRepo.runtimeSettingsSnapshot()
        val alwaysOnVpn = isRunningAlwaysOnVpn()
        val connection = runtimeSettings.telemetryConnectionContext(alwaysOnVpn)
        telemetryReporter.recordConnectionAttempt(connection)
        val startedAt = SystemClock.elapsedRealtime()
        var attemptOutcome: ConnectionAttemptOutcome? = null
        try {
            val result = connectionLifecycle.connect(
                ConnectionRequest(
                    config = config,
                    transitionState = transitionState,
                    preparation = preparation,
                ),
            )
            attemptOutcome = result
            return result
        } finally {
            val outcome = when (attemptOutcome) {
                ConnectionAttemptOutcome.Connected -> ConnectionOutcome.Success

                ConnectionAttemptOutcome.Failed -> ConnectionOutcome.Failure

                ConnectionAttemptOutcome.WaitingForNetwork,
                null,
                -> ConnectionOutcome.Interrupted
            }
            telemetryReporter.recordConnectionCompletion(
                outcome = outcome,
                durationMillis = SystemClock.elapsedRealtime() - startedAt,
            )
        }
    }

    /**
     * Stops the running core and connects [config] again without publishing a disconnected state,
     * so the change reads as one continuous transition rather than a drop followed by a connect.
     *
     * Returns false when the runtime could not be stopped, which leaves the previous connection
     * state untouched and means the caller must not treat the restart as having happened.
     */
    private suspend fun restartRuntime(
        config: ServerConfig,
        transitionState: ConnectionState = ConnectionState.Connecting,
        preparation: ConnectionPreparation = ConnectionPreparation.ReusePreparedRuntime,
        reconnectDelayMs: Long = 0,
    ): Boolean = executeStep(
        ConnectionStep(
            label = "Restart Xray runtime",
            progress = ConnectionProgress.StoppingCore,
            isSuccessful = { it },
            action = { restartRuntimeOnce(config, transitionState, preparation, reconnectDelayMs) },
        ),
    )

    private suspend fun restartRuntimeOnce(
        config: ServerConfig,
        transitionState: ConnectionState,
        preparation: ConnectionPreparation,
        reconnectDelayMs: Long,
    ): Boolean {
        connectionManager.warmServerAddresses(config)
        if (!connectionManager.prepareSeamlessReconnect()) return false
        if (
            !connectionManager.disconnect(
                updateState = false,
                fastCleanup = true,
                preserveTproxyGuard = connectionManager.hasTransitionGuard,
            )
        ) {
            return false
        }
        // Rootless restarts keep the old tunnel until the new one is established: Android moves the
        // VPN's apps onto the new interface in one step, so meanwhile their traffic waits in a tunnel
        // nothing reads instead of leaving over the bare network. A switch into root mode closes it
        // first, so root setup does not take this app's own VPN for another one.
        val previousInterface = vpnInterface
        vpnInterface = null
        if (settingsRepo.useRootService.first()) runCatching { previousInterface?.close() }
        try {
            if (reconnectDelayMs > 0) delay(reconnectDelayMs)
            return connectWithCurrentSettings(config, transitionState, preparation) == ConnectionAttemptOutcome.Connected
        } finally {
            runCatching { previousInterface?.close() }
        }
    }

    /**
     * A fast reconnect follows root commands that just worked, and the watchdog asks a fresh su
     * session on the same interval while the screen is on, so it trusts a confirmation that recent,
     * or any while the screen is off, instead of asking again. A grant revoked within that window is
     * caught by the watchdog's next check.
     */
    private suspend fun checkRootRuntimeAccess(preparation: ConnectionPreparation): Boolean {
        val recentlyConfirmed = preparation.reusesStaticRuntime &&
            (!screenInteractive || SystemClock.elapsedRealtime() - lastRootAccessConfirmedAtMs < ROOT_ACCESS_CHECK_INTERVAL_MS)
        val confirmed = recentlyConfirmed || confirmRootAccess()
        if (confirmed && !recentlyConfirmed) lastRootAccessConfirmedAtMs = SystemClock.elapsedRealtime()
        return confirmed && withContext(ioDispatcher) { rootShell.open(RootShell.NetworkNamespace.INIT) }
    }

    private suspend fun connectOnceWithCurrentSettings(
        config: ServerConfig,
        transitionState: ConnectionState = ConnectionState.Connecting,
        preparation: ConnectionPreparation = ConnectionPreparation.Full,
    ): ConnectionAttemptOutcome {
        closeVpnInterface()
        executeStep(
            ConnectionStep(
                "Refresh selected server routing",
                ConnectionProgress.PreparingRuntime,
                telemetryStep = ConnectionTelemetryStep.RefreshServerRouting,
            ) {
                providerRoutingCoordinator.refreshSelectedServer(ProviderRoutingActiveUpdate.DEFER)
            },
        )
        val forceVpnService = isRunningAlwaysOnVpn()
        val runtimeSettings = executeStep(
            ConnectionStep(
                "Load runtime settings",
                ConnectionProgress.PreparingRuntime,
                telemetryStep = ConnectionTelemetryStep.LoadRuntimeSettings,
            ) {
                settingsRepo.runtimeSettingsSnapshot()
            },
        ).let { loaded ->
            when {
                // Always-on VPN is Android asking for the tunnel, whatever the app's own switch says.
                forceVpnService -> loaded.copy(deviceTunnel = true)

                // Root only routes the tunnel, so without one there is no root runtime to start.
                !loaded.deviceTunnel -> loaded.copy(useRootService = false)

                else -> loaded
            }
        }
        sessionDeviceTunnel = runtimeSettings.deviceTunnel
        rootServiceRequested = runtimeSettings.useRootService
        val rootServiceAvailable = if (runtimeSettings.useRootService && !forceVpnService) {
            executeStep(
                ConnectionStep(
                    "Check root runtime access",
                    ConnectionProgress.PreparingRuntime,
                    telemetryStep = ConnectionTelemetryStep.RootAccess,
                    isSuccessful = { it },
                    action = { checkRootRuntimeAccess(preparation) },
                ),
            )
        } else {
            false
        }
        if (runtimeSettings.useRootService && !forceVpnService && !rootServiceAvailable) {
            settingsRepo.setUseRootService(false)
            rootServiceRequested = false
            logBuffer.append(
                LogSource.APP,
                "Root mode cannot access Android's init network namespace; using Android VpnService",
            )
            connectionStateCoordinator.emitEvent(ConnectionEvent.RootUnavailableFallback)
        }
        val useRootService = shouldUseRootService(runtimeSettings.useRootService, rootServiceAvailable, forceVpnService)
        val tproxyCompatibility = if (
            useRootService && runtimeSettings.rootConnectionBackend == RootConnectionBackend.Tproxy
        ) {
            tproxyCompatibilityDetector.detect()
        } else {
            TproxyCompatibility.Unknown
        }
        val autoIpv6 = autoIpv6For(config, useRootService, runtimeSettings.rootConnectionBackend, tproxyCompatibility)
        sessionAutoIpv6 = autoIpv6
        if (autoIpv6 == null) ipv6Detector.publishSessionState(null)
        val requestedRuntimeSettings = autoIpv6?.let { runtimeSettings.copy(allowIpv6 = it) } ?: runtimeSettings
        val baseRuntimeSettings = if (useRootService) {
            requestedRuntimeSettings
        } else {
            requestedRuntimeSettings.copy(useRootService = false, tunName = ROOTLESS_TUN_NAME)
        }
        val effectiveRuntimeSettings = baseRuntimeSettings.copy(
            allowIpv6 = effectiveTproxyIpv6(
                requested = baseRuntimeSettings.allowIpv6,
                useRootService = baseRuntimeSettings.useRootService,
                backend = baseRuntimeSettings.rootConnectionBackend,
                compatibility = tproxyCompatibility,
            ),
        )
        telemetryReporter.updateConnectionContext(
            effectiveRuntimeSettings.telemetryConnectionContext(alwaysOnVpn = forceVpnService),
            clearPriorFailure = runtimeSettings.useRootService && !useRootService,
        )
        if (baseRuntimeSettings.allowIpv6 && !effectiveRuntimeSettings.allowIpv6) {
            logBuffer.append(LogSource.APP, "TPROXY IPv6 is unavailable; using IPv4-only TPROXY")
        }
        sessionAllowIpv6 = effectiveRuntimeSettings.allowIpv6
        val rootlessNetworkPlan = buildRootlessNetworkPlan(config, effectiveRuntimeSettings)
        connectionManager.connect(
            server = config,
            runtimeSettings = effectiveRuntimeSettings,
            establishVpnInterface = {
                setupVpnInterface(config, effectiveRuntimeSettings, requireNotNull(rootlessNetworkPlan))?.fd
            },
            syntheticDnsAddress = rootlessNetworkPlan?.syntheticDnsAddress,
            transitionState = transitionState,
            preparation = preparation,
        )
        return finishConnectAttempt(effectiveRuntimeSettings.useRootService)
    }

    private suspend fun buildRootlessNetworkPlan(
        config: ServerConfig,
        settings: XrayRuntimeSettings,
    ): RootlessVpnNetworkPlan? {
        if (settings.useRootService || !settings.deviceTunnel) return null
        val useRootlessFakeDns = settings.sniffingMode == SniffingMode.FakeDns &&
            !ConfigGenerator().usesProfileDns(config, settings.preferProfileDns) &&
            withContext(ioDispatcher) { appXrayBinary(this@XrayService).readOverrideConfig() } == null
        val fakeDnsPools = if (useRootlessFakeDns) {
            buildList {
                add(settings.fakeDnsIpv4Pool)
                if (settings.allowIpv6) add(settings.fakeDnsIpv6Pool)
            }
        } else {
            emptyList()
        }
        return planRootlessVpnNetwork(
            allowIpv6 = settings.allowIpv6,
            bypassLan = settings.bypassLan,
            supportsExcludeRoutes = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
            fakeDnsPools = fakeDnsPools,
        )
    }

    private fun finishConnectAttempt(useRootService: Boolean): ConnectionAttemptOutcome = when (connectionStateCoordinator.state.value) {
        is ConnectionState.Connected -> {
            activePhysicalNetwork = currentPhysicalNetworkSnapshot()
            ConnectionAttemptOutcome.Connected
        }

        is ConnectionState.WaitingForNetwork -> {
            activePhysicalNetwork = null
            ConnectionAttemptOutcome.WaitingForNetwork
        }

        else -> {
            if (!useRootService) activePhysicalNetwork = null
            ConnectionAttemptOutcome.Failed
        }
    }

    private suspend fun connectAlwaysOnVpn() {
        val state = connectionStateCoordinator.state.value
        // A proxy-only session is rootless too, but has no tunnel for Android to keep up.
        val vpnSessionUp = state is ConnectionState.Connected && !connectionManager.isUsingRootRuntime && sessionDeviceTunnel
        if (vpnSessionUp && activeConfig != null) return

        stopProcessWatchdog()
        closeVpnInterface()

        val persistedStateResult = withContext(ioDispatcher) { stateFile.readResult() }
        val rootModeConfigured = settingsRepo.useRootService.first()
        when {
            state is ConnectionState.Connected -> {
                if (!connectionManager.prepareSeamlessReconnect()) return
                if (
                    !connectionManager.disconnect(
                        updateState = false,
                        fastCleanup = true,
                        preserveTproxyGuard = connectionManager.hasTransitionGuard,
                    )
                ) {
                    return
                }
            }

            mayHaveRootRuntime(rootModeConfigured, persistedStateResult, ::isRootShellAvailable) -> {
                if (!connectionManager.ensureCleanRootRuntime()) return
            }

            else -> withContext(ioDispatcher) { stateFile.delete() }
        }

        val config = loadLastServerConfig()
        if (config == null) {
            alwaysOnRetryJob?.cancel()
            alwaysOnRetryJob = null
            connectionLifecycle.updateActiveConfig(null)
            val message = localizedString(R.string.connection_error_no_server_selected)
            logBuffer.append(LogSource.APP, "Always-on VPN could not start: no server is selected")
            connectionStateCoordinator.markError(message, retryable = false)
            updateNotification()
            showConnectionFailureNotification(message)
            return
        }

        connectionLifecycle.updateActiveConfig(config)
        connectWithCurrentSettings(config)
    }

    private suspend fun autoConnect() {
        if (isRunningAlwaysOnVpn()) {
            connectAlwaysOnVpn()
            return
        }

        val config = loadLastServerConfig()
        if (config == null) {
            val persistedStateResult = withContext(ioDispatcher) { stateFile.readResult() }
            val mayHaveRootRuntime = mayHaveRootRuntime(
                rootModeConfigured = settingsRepo.useRootService.first(),
                persistedState = persistedStateResult,
                isRootShellAvailable = ::isRootShellAvailable,
            )
            if (mayHaveRootRuntime && !connectionManager.ensureCleanRootRuntime()) return
            connectionStateCoordinator.markDisconnected()
            stopSelf()
            return
        }
        connectionLifecycle.updateActiveConfig(config)
        connectWithCurrentSettings(config)
    }

    private fun scheduleAlwaysOnRetry() {
        if (alwaysOnRetryJob?.isActive == true) return
        alwaysOnRetryJob = scope.launch {
            delay(ALWAYS_ON_RETRY_DELAY_MS)
            runConnectionCommand {
                alwaysOnRetryJob = null
                if (!isRunningAlwaysOnVpn()) return@runConnectionCommand
                if (connectionStateCoordinator.state.value is ConnectionState.Connected) return@runConnectionCommand
                logBuffer.append(LogSource.APP, "Retrying always-on VPN connection...")
                val config = loadLastServerConfig()
                if (config == null) {
                    connectAlwaysOnVpn()
                } else {
                    connectionLifecycle.updateActiveConfig(config)
                    connectWithCurrentSettings(config)
                }
            }
        }
    }

    private fun isRunningAlwaysOnVpn(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        isAlwaysOn
    } else {
        alwaysOnVpnState.active.value
    }

    private suspend fun reloadActiveConnection(forceFull: Boolean = true): Boolean {
        val connectionState = connectionStateCoordinator.state.value
        if (
            connectionState !is ConnectionState.Connected &&
            connectionState !is ConnectionState.WaitingForNetwork &&
            connectionState !is ConnectionState.Error
        ) {
            return true
        }

        val previousConfig = activeConfig
        val config = loadLastServerConfig() ?: previousConfig ?: return true
        val switchingServer = config != previousConfig
        if (!forceFull && connectionState is ConnectionState.Connected && !switchingServer) {
            logBuffer.append(LogSource.APP, "Server switch skipped; already connected to ${config.name}")
            updateNotification()
            return true
        }
        connectionLifecycle.updateActiveConfig(config)

        if (connectionState is ConnectionState.WaitingForNetwork) {
            val staysInRootTunnel = settingsRepo.useRootService.first() &&
                settingsRepo.deviceTunnel.first() &&
                !isRunningAlwaysOnVpn()
            if (!forceFull && staysInRootTunnel && currentPhysicalNetworkSnapshot() == null) {
                connectionStateCoordinator.markWaitingForNetwork(config.name)
                return true
            }
            return connectWithCurrentSettings(config) != ConnectionAttemptOutcome.Failed
        }

        if (connectionState is ConnectionState.Error) {
            return connectWithCurrentSettings(config) != ConnectionAttemptOutcome.Failed
        }

        stopProcessWatchdog()
        logBuffer.append(
            LogSource.APP,
            if (switchingServer) "Switching to ${config.name}..." else "Applying routing changes...",
        )
        connectionStateCoordinator.markApplyingRoutingChanges()
        updateNotification()
        return restartRuntime(
            config,
            ConnectionState.ApplyingRoutingChanges,
            preparation = if (switchingServer && !forceFull) {
                ConnectionPreparation.FastServerSwitch
            } else {
                ConnectionPreparation.Full
            },
        )
    }

    private suspend fun reloadAppRouting(): Boolean = executeStep(
        ConnectionStep(
            label = "Apply app routing changes",
            progress = ConnectionProgress.UpdatingAppRouting,
            isSuccessful = { it },
            action = { reloadAppRoutingOnce() },
        ),
    )

    private suspend fun reloadAppRoutingOnce(): Boolean {
        val config = activeConfig ?: return true
        val connectedState = connectionStateCoordinator.state.value as? ConnectionState.Connected
        if (connectedState == null) {
            return reloadActiveConnection()
        }
        if (!connectionManager.isUsingRootRuntime) {
            return reloadActiveConnection()
        }

        val runtimeSettings = sessionRuntimeSettings()

        logBuffer.append(LogSource.APP, "Applying app routing changes...")
        connectionStateCoordinator.markApplyingRoutingChanges()
        updateNotification()

        val fastApplied = connectionManager.applyAppRoutingChanges(
            connectedState = connectedState,
            runtimeSettings = runtimeSettings,
        )
        if (fastApplied) {
            connectionStateCoordinator.markConnected(connectedState)
            return true
        }

        stopProcessWatchdog()
        logBuffer.append(LogSource.APP, "Restarting Xray to apply app routing topology changes...")
        return restartRuntime(config, ConnectionState.ApplyingRoutingChanges)
    }

    private suspend fun reloadXrayRouting(): Boolean = executeStep(
        ConnectionStep(
            label = "Apply Xray routing changes",
            progress = ConnectionProgress.ConfiguringRouting,
            isSuccessful = { it },
            action = { reloadXrayRoutingOnce() },
        ),
    )

    private suspend fun reloadXrayRoutingOnce(): Boolean {
        val config = activeConfig ?: return true
        val connectedState = connectionStateCoordinator.state.value as? ConnectionState.Connected
            ?: return reloadActiveConnection()
        val runtimeSettings = sessionRuntimeSettings()

        logBuffer.append(LogSource.APP, "Applying Xray routing changes...")
        connectionStateCoordinator.markApplyingRoutingChanges()
        updateNotification()

        if (connectionManager.applyXrayRoutingChanges(connectedState, runtimeSettings)) {
            connectionStateCoordinator.markConnected(connectedState)
            return true
        }

        stopProcessWatchdog()
        logBuffer.append(LogSource.APP, "Restarting Xray to apply routing changes...")
        return restartRuntime(config, ConnectionState.ApplyingRoutingChanges)
    }

    private suspend fun restoreRunningConnectionStatus(
        connectIfMissing: Boolean = false,
        restoreWaitingSession: Boolean = false,
    ): Boolean = executeStep(
        ConnectionStep(
            label = "Restore running connection status",
            progress = ConnectionProgress.InspectingSavedRuntime,
            isSuccessful = { it },
            action = { restoreRunningConnectionStatusOnce(connectIfMissing, restoreWaitingSession) },
        ),
    )

    private suspend fun restoreRunningConnectionStatusOnce(
        connectIfMissing: Boolean,
        restoreWaitingSession: Boolean,
    ): Boolean {
        val alreadyConnected = connectionStateCoordinator.state.value as? ConnectionState.Connected
        if (alreadyConnected != null && activeConfig != null) {
            activePhysicalNetwork = currentPhysicalNetworkSnapshot()
            handleStateSideEffects(alreadyConnected)
            updateNotification()
            scheduleNetworkRetarget("running status restored", settle = false)
            return true
        }
        val alreadyWaiting = connectionStateCoordinator.state.value as? ConnectionState.WaitingForNetwork
        if (alreadyWaiting != null && activeConfig != null) {
            handleStateSideEffects(alreadyWaiting)
            updateNotification()
            scheduleNetworkRetarget("waiting status restored", settle = false)
            return true
        }

        val restoredState = detectRestorableRunningConnection()
        if (restoredState == null) {
            val staleState = withContext(ioDispatcher) { stateFile.read() }
            recoverMissingRuntime(staleState, connectIfMissing)?.let { return it }
            if (restoreWaitingSession && consumeWaitingForNetworkMarker()) {
                logBuffer.append(LogSource.APP, "Restoring session that was waiting for network")
                reconnectMissingRuntime(wasRunning = true)?.let { return it }
            }
            logBuffer.append(LogSource.APP, "No restorable running Xray state was found")
            connectionStateCoordinator.markDisconnected()
            updateNotification()
            stopSelf()
            return true
        }

        val restoredServerId = settingsRepo.lastServerId.first()
        connectionLifecycle.updateActiveConfig(loadServerConfig(restoredServerId))
        if (activeConfig == null) {
            logBuffer.append(LogSource.APP, "Stopping restored Xray runtime without selected server config")
            if (!connectionManager.disconnect(updateState = false, fastCleanup = true)) return false
            if (restoredServerId >= 0) {
                settingsRepo.compareAndSetLastServerId(restoredServerId, -1)
                activeConfigOverrideStore.clear()
            }
            showConnectionFailureNotification(localizedString(R.string.connection_error_selected_server_removed))
            connectionStateCoordinator.markDisconnected()
            updateNotification()
            stopSelf()
            return true
        }
        if (!connectionManager.restoreRootApiClients()) {
            val config = activeConfig
            if (config != null) {
                logBuffer.append(LogSource.APP, "Restarting Xray to migrate its control API")
                stopProcessWatchdog()
                return restartRuntime(config)
            }
            logBuffer.append(LogSource.APP, "Could not secure the restored Xray API; stopping Xray")
            if (!connectionManager.disconnect(updateState = false, fastCleanup = true)) return false
            connectionStateCoordinator.markDisconnected()
            updateNotification()
            stopSelf()
            return true
        }
        connectionStateCoordinator.restoreConnected(restoredState)
        val restoredIpv6 = withContext(ioDispatcher) { stateFile.read()?.ipv6Enabled } ?: false
        sessionAllowIpv6 = restoredIpv6
        sessionAutoIpv6 = restoredIpv6.takeIf { settingsRepo.ipv6Mode.first() == Ipv6Mode.Auto }
        sessionIpv6Network = ipv6Detector.networkKey()
        ipv6Detector.publishSessionState(
            sessionAutoIpv6?.let { restoredAuto ->
                when {
                    restoredAuto -> Ipv6SessionState.Enabled
                    sessionIpv6Network == null -> Ipv6SessionState.NoIpv6Network
                    else -> Ipv6SessionState.CheckFailed
                }
            },
        )
        xrayLogStreamer.showRecentHistory()
        activePhysicalNetwork = currentPhysicalNetworkSnapshot()
        handleStateSideEffects(restoredState)
        updateNotification()
        if (activeConfig != null) {
            scheduleNetworkRetarget("service state restored", settle = false)
            scheduleIpv6Recheck()
        }
        return true
    }

    private suspend fun recoverMissingRuntime(staleState: XrayState?, connectIfMissing: Boolean): Boolean? {
        if (
            staleState?.rootConnectionBackend == RootConnectionBackend.Tproxy ||
            staleState?.transitionGuard != null
        ) {
            logBuffer.append(LogSource.APP, "Cleaning incomplete TPROXY runtime before reconnecting")
            var preserveGuard = false
            if (staleState.tproxy != null || staleState.transitionGuard != null) {
                if (!connectionManager.prepareSeamlessReconnect()) {
                    failRuntimeRestore("Could not take over the recorded TPROXY runtime")
                    return false
                }
                preserveGuard = connectionManager.hasTransitionGuard
            }
            if (!connectionManager.ensureCleanRootRuntime(preserveTproxyGuard = preserveGuard)) {
                failRuntimeRestore("Could not clean the recorded TPROXY runtime")
                return false
            }
            reconnectMissingRuntime(wasRunning = true)?.let { return it }
            connectionManager.clearFailedTransitionGuard()
        } else if (shouldCleanRecordedRootRuntime(staleState, connectIfMissing)) {
            logBuffer.append(LogSource.APP, "Cleaning incompatible recorded root runtime before reconnecting")
            if (!connectionManager.ensureCleanRootRuntime()) {
                failRuntimeRestore("Could not clean the recorded root runtime")
                return false
            }
        }
        return if (connectIfMissing) reconnectMissingRuntime(wasRunning = staleState != null) else null
    }

    private suspend fun reconnectMissingRuntime(wasRunning: Boolean): Boolean? {
        val config = loadLastServerConfig()
        if (config == null) {
            // A refresh that drops the selected server leaves the running core alone, so this
            // restart is where the user would otherwise lose the connection without a word.
            if (wasRunning) showConnectionFailureNotification(localizedString(R.string.connection_error_selected_server_removed))
            return null
        }
        connectionLifecycle.updateActiveConfig(config)
        return connectWithCurrentSettings(config) != ConnectionAttemptOutcome.Failed
    }

    private fun failRuntimeRestore(message: String) {
        logBuffer.append(LogSource.APP, message)
        connectionStateCoordinator.markError(message)
        updateNotification()
    }

    private suspend fun detectRestorableRunningConnection(): ConnectionState.Connected? = withContext(ioDispatcher) {
        val runtimeSettings = settingsRepo.runtimeSettingsSnapshot()
        if (!runtimeSettings.useRootService) return@withContext null

        val state = stateFile.read() ?: return@withContext null
        if (state.appInstallTime != currentAppInstallTime()) return@withContext null
        if (state.rootConnectionBackend != runtimeSettings.rootConnectionBackend) return@withContext null
        if (state.xrayPid <= 0) return@withContext null
        if (!connectionManager.isRestorableRootProcessAlive(state.xrayPid)) return@withContext null
        if (
            !connectionManager.isRestorableRootRoutingAvailable(
                state,
                TunInterfaceDetector.isInterfaceUp(state.tunName),
            )
        ) {
            return@withContext null
        }

        val persistedRoute = selectRestoredPhysicalRoute(state, fallback = null)
        val fallbackRoute = if (persistedRoute == null) {
            connectionManager.detectPhysicalRoute(state.tunName)
        } else {
            null
        }
        val restoredRoute = persistedRoute ?: fallbackRoute
        ConnectionState.Connected(
            serverName = state.serverName.takeIf { it.isNotBlank() }
                ?: localizedString(R.string.notification_selected_server),
            corePid = state.xrayPid,
            tunName = state.tunName,
            physicalInterface = restoredRoute?.dev ?: "unknown",
            physicalGateway = restoredRoute?.gateway,
            physicalTable = restoredRoute?.table,
            startTime = state.timestamp,
        )
    }

    private suspend fun loadLastServerConfig(): ServerConfig? {
        if (connectionStateCoordinator.state.value !is ConnectionState.Connected) {
            networkServerManager.selectForConnection()
        }
        val lastServerId = settingsRepo.lastServerId.first()
        return loadServerConfig(lastServerId)
    }

    private suspend fun isRootShellAvailable(): Boolean = withContext(ioDispatcher) {
        rootShell.open(RootShell.NetworkNamespace.INIT)
    }

    private fun currentAppInstallTime(): Long = packageManager.getPackageInfo(packageName, 0).lastUpdateTime

    private suspend fun loadServerConfig(serverId: Long): ServerConfig? {
        if (serverId < 0) return null
        val serverEntity = serverRepository.getById(serverId) ?: return null
        val config = runCatching { serverRepository.parseConfig(serverEntity) }.getOrNull() ?: return null
        return config.withProfileDnsOverride(serverId)
    }

    private suspend fun ServerConfig.withProfileDnsOverride(serverId: Long): ServerConfig = withProfileDnsOverride(subscriptionRepository.observeUseProfileDnsOverrideForServer(serverId).first())

    private fun handleStateSideEffects(state: ConnectionState) {
        when (state) {
            is ConnectionState.Connected -> {
                startProcessWatchdog(state)
                updateBalancerSelectionTracker()
            }

            else -> {
                stopBalancerSelectionTracker()
                stopProcessWatchdog()
                stopMetrics()
            }
        }
        updateWaitingForNetworkFallback(state is ConnectionState.WaitingForNetwork)
        updatePingTracker()
        updateMetricsJob()
    }

    private fun updateWaitingForNetworkFallback(waiting: Boolean) {
        if (!waiting) {
            cancelWaitingForNetworkRetry()
            return
        }
        if (!networkCallbacksAvailable) scheduleWaitingForNetworkRetry()
    }

    private fun scheduleWaitingForNetworkRetry() {
        if (waitingForNetworkFallbackJob?.isActive == true) return
        waitingForNetworkFallbackJob = scope.launch {
            while (isActive && connectionStateCoordinator.state.value is ConnectionState.WaitingForNetwork) {
                delay(WAITING_FOR_NETWORK_FALLBACK_INTERVAL_MS)
                scheduleNetworkRetarget("waiting for network retry", settle = false)
            }
        }
    }

    private fun cancelWaitingForNetworkRetry() {
        waitingForNetworkFallbackJob?.cancel()
        waitingForNetworkFallbackJob = null
    }

    private suspend fun setWaitingForNetworkMarker(waiting: Boolean) = withContext(ioDispatcher) {
        if (waiting) {
            runCatching { waitingForNetworkMarker.writeText(currentAppInstallTime().toString()) }
        } else {
            runCatching { waitingForNetworkMarker.delete() }
        }
    }

    private suspend fun consumeWaitingForNetworkMarker(): Boolean = withContext(ioDispatcher) {
        if (!waitingForNetworkMarker.isFile) return@withContext false
        runCatching { waitingForNetworkMarker.delete() }
        true
    }

    private fun startBalancerSelectionTracker() {
        val balancerTag = activeConfig?.primaryBalancerTag()
        if (balancerTag == null) {
            pauseBalancerSelectionTracker()
            return
        }
        if (balancerSelectionJob?.isActive == true && balancerSelectionTag == balancerTag) return

        pauseBalancerSelectionTracker()
        balancerSelectionTag = balancerTag

        balancerSelectionJob = scope.launch(ioDispatcher) {
            while (isActive && connectionStateCoordinator.state.value is ConnectionState.Connected) {
                val selection = connectionManager.readBalancerSelection(balancerTag)
                // Null is reserved for the first sample; an empty result keeps the header visible
                // when the API is unavailable or has no eligible servers.
                connectionStateCoordinator.updateActiveBalancerSelection(selection ?: ActiveBalancerSelection())
                delay(BALANCER_SELECTION_POLL_INTERVAL_MS)
            }
        }
    }

    private fun stopBalancerSelectionTracker() {
        pauseBalancerSelectionTracker()
        connectionStateCoordinator.updateActiveBalancerSelection(null)
    }

    private fun pauseBalancerSelectionTracker() {
        balancerSelectionJob?.cancel()
        balancerSelectionJob = null
        balancerSelectionTag = null
    }

    private fun updateBalancerSelectionTracker() {
        val hasUiSubscriber = connectionStateCoordinator.activeBalancerSelectionSubscribers.value > 0
        if (
            screenInteractive &&
            hasUiSubscriber &&
            connectionStateCoordinator.state.value is ConnectionState.Connected
        ) {
            startBalancerSelectionTracker()
        } else {
            pauseBalancerSelectionTracker()
        }
    }

    /**
     * Keeps a single round-trip measurement for whatever the tunnel is using, shared by the
     * connection banner and the notification so neither probes the endpoint on its own.
     *
     * It runs far slower than the metrics poll because each reading is an end-to-end HTTP request
     * through the server.
     */
    private fun updatePingTracker() {
        val wanted = notificationSettings.needsPingProbe || connectionStateCoordinator.activePingSubscribers.value > 0
        if (
            screenInteractive &&
            wanted &&
            connectionStateCoordinator.state.value is ConnectionState.Connected
        ) {
            startPingTracker()
        } else {
            pausePingTracker()
        }
    }

    private fun startPingTracker() {
        if (pingJob?.isActive == true) return

        pingJob = scope.launch(ioDispatcher) {
            while (isActive && connectionStateCoordinator.state.value is ConnectionState.Connected) {
                val latencyMs = measureActivePing()
                connectionStateCoordinator.updateActivePing(latencyMs)
                // The ping field can be the only one enabled, in which case the metrics loop is not
                // running and this is the only thing that can put the reading in the notification.
                if (notificationSettings.showPing && notificationMetrics.pingMs != latencyMs) {
                    withContext(Dispatchers.Main) {
                        notificationMetrics = notificationMetrics.copy(pingMs = latencyMs)
                        updateNotification()
                    }
                }
                delay(PING_POLL_INTERVAL_MS)
            }
        }
    }

    private fun pausePingTracker() {
        pingJob?.cancel()
        pingJob = null
    }

    /** Balancers use their own observer; ordinary servers repeat the server-list health check. */
    private suspend fun measureActivePing(): Int? {
        val config = activeConfig ?: return null
        val balancerTag = config.primaryBalancerTag()
        if (balancerTag != null) {
            return connectionManager.readBalancerSelection(balancerTag)?.latencyMs?.toInt()
        }
        val method = activePingMethod(
            hasEditedRuntimeConfig = activeConfigOverrideStore.exists(),
            proxyOutboundCount = config.proxyOutboundCount(),
        ) ?: return null
        val probeUrl = settingsRepo.latencyCheckUrl.first()
        // Only generated configs carry the probe inbound; a raw profile has no `proxy` tag to pin it to.
        val result = if (config.rawConfigJson.isBlank()) {
            serverLatencyTester.measureThroughActiveCore(probeUrl)
        } else {
            serverLatencyTester.measure(
                server = config,
                method = method,
                probeUrl = probeUrl,
                dnsServers = settingsRepo.dnsServers.first(),
                domesticDnsServers = settingsRepo.domesticDnsServers.first(),
                allowIpv6 = sessionAllowIpv6 ?: false,
            )
        }
        return result.latencyMs.takeIf { it >= 0 }
    }

    private fun startProcessWatchdog(state: ConnectionState.Connected) {
        if (healthWatchdog.start(state)) {
            lastNetworkSafetyCheckAtMs = SystemClock.elapsedRealtime()
        }
    }

    /**
     * The watchdog and the periodic route check have nothing to watch for that a network callback or
     * a crash would not also report, so they run less often while the screen is off.
     */
    private fun healthIntervalScale(): Long = if (screenInteractive) 1L else IDLE_HEALTH_INTERVAL_SCALE

    /**
     * Asks fresh su sessions until one answers, because a single one can time out under memory
     * pressure and the last, failed check switches the stored setting to rootless mode.
     */
    private suspend fun confirmRootAccess(): Boolean {
        repeat(ROOT_ACCESS_FAILURE_THRESHOLD - 1) { attempt ->
            if (rootShell.checkAccess(RootShell.NetworkNamespace.INIT)) return true
            logBuffer.append(LogSource.APP, "Root access check failed (${attempt + 1}); retrying")
            delay(ROOT_ACCESS_RETRY_DELAY_MS)
        }
        return settingsRuntimeManager.checkRootAvailability(reloadConnection = false)
    }

    private suspend fun runtimeModeRecoveryReason(): String? {
        val now = SystemClock.elapsedRealtime()
        // Revoking root takes the root manager's UI, so a screen-off probe could only find a slow su.
        if (
            connectionManager.isUsingRootRuntime &&
            screenInteractive &&
            now - lastRootAccessCheckAtMs >= ROOT_ACCESS_CHECK_INTERVAL_MS
        ) {
            lastRootAccessCheckAtMs = now
            if (rootShell.checkAccess(RootShell.NetworkNamespace.INIT)) {
                consecutiveRootAccessFailures = 0
                lastRootAccessConfirmedAtMs = now
            } else if (++consecutiveRootAccessFailures < ROOT_ACCESS_FAILURE_THRESHOLD) {
                // A fresh su can time out under memory pressure, and falling back rewrites the setting.
                logBuffer.append(LogSource.APP, "Root access check failed ($consecutiveRootAccessFailures); retrying")
            } else if (!settingsRuntimeManager.checkRootAvailability(reloadConnection = false)) {
                consecutiveRootAccessFailures = 0
                rootServiceRequested = false
                return "Root access lost; switching to Android VpnService..."
            } else {
                consecutiveRootAccessFailures = 0
                lastRootAccessConfirmedAtMs = now
            }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val alwaysOnVpn = isAlwaysOn
        if (alwaysOnVpnState.active.value != alwaysOnVpn) {
            alwaysOnVpnState.update(alwaysOnVpn)
            withContext(Dispatchers.Main) {
                lastNotificationContent = null
                updateNotification()
            }
        }
        if (!sessionDeviceTunnel) {
            return "Always-on VPN enabled; starting the device tunnel...".takeIf { alwaysOnVpn }
        }
        val shouldRunRootService = (rootServiceRequested ?: return null) && !alwaysOnVpn
        if (connectionManager.isUsingRootRuntime == shouldRunRootService) return null

        return if (alwaysOnVpn) {
            "Always-on VPN enabled; switching to Android VpnService..."
        } else {
            "Always-on VPN disabled; restoring the configured service mode..."
        }
    }

    private suspend fun maybeScheduleNetworkSafetyCheck() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastNetworkSafetyCheckAtMs < NETWORK_SAFETY_CHECK_INTERVAL_MS * healthIntervalScale()) return
        lastNetworkSafetyCheckAtMs = now

        withContext(Dispatchers.Main.immediate) {
            if (!connectionManager.isUsingRootRuntime || activeConfig == null) return@withContext

            val currentNetwork = currentPhysicalNetworkSnapshot()
            val networkChanged = currentNetwork != null && activePhysicalNetwork?.sameNetwork(currentNetwork) != true
            if (!shouldVerifyRootRoute(passiveHealthMonitoringEnabled, networkChanged, networkCallbacksAvailable)) {
                return@withContext
            }
            val reason = when {
                networkChanged -> "watchdog observed a new network"
                !networkCallbacksAvailable -> "network callback fallback"
                else -> PERIODIC_ROOT_ROUTE_VERIFICATION_REASON
            }
            scheduleNetworkRetarget(reason = reason, settle = false)
        }
    }

    private fun stopProcessWatchdog() {
        if (::healthWatchdog.isInitialized) healthWatchdog.stop()
    }

    /**
     * One loop serves both the notification and the connection banner, because both want the same
     * Xray counters and polling them twice would double the gRPC traffic for no extra information.
     */
    private fun updateMetricsJob() {
        val connectedState = connectionStateCoordinator.state.value as? ConnectionState.Connected
        val intervalMs = metricsPollIntervalMs(
            notificationIntervalMs = notificationSettings.updateIntervalMs,
            notificationWantsMetrics = notificationSettings.needsMetricsPoll,
            uiWantsSessionTraffic = uiWantsSessionTraffic(),
        )
        if (connectedState == null || intervalMs == null) {
            stopMetrics()
        } else if (screenInteractive) {
            startMetrics(connectedState, intervalMs)
        } else {
            pauseMetrics()
        }
    }

    private fun uiWantsSessionTraffic(): Boolean = connectionStateCoordinator.sessionTrafficSubscribers.value > 0

    private fun startMetrics(state: ConnectionState.Connected, intervalMs: Int) {
        // Every input that feeds the interval routes back through updateMetricsJob, which restarts
        // the loop whenever the answer changes, so the loop can hold the interval it started with.
        if (metricsJob?.isActive == true && metricsIntervalMs == intervalMs) return

        pauseMetrics()
        metricsIntervalMs = intervalMs
        metricsJob = scope.launch(ioDispatcher) {
            // The previous traffic sample is owned by this coroutine: sharing it as a field let a
            // cancelled loop's late write leak a stale sample into the next metrics session.
            //
            // It is primed before the first tick because a rate needs two samples: without this
            // the loop's opening reading would carry byte totals but no speeds, and reopening the
            // home screen would dash both rate cells for a whole interval.
            var previousSample: TrafficSample? = primingSample()
            if (previousSample != null) delay(METRICS_PRIMING_DELAY_MS)
            var nextNotificationUpdateAtMs = 0L
            while (isActive) {
                val connectedState = connectionStateCoordinator.state.value as? ConnectionState.Connected ?: break
                val reading = readMetrics(connectedState, previousSample)
                previousSample = reading.trafficSample
                // Only a real reading is published. A tick that read no traffic at all must not
                // wipe the figures the banner is showing, and a disconnect clears them anyway.
                reading.sessionTraffic?.let(connectionStateCoordinator::updateSessionTraffic)
                val nowMs = SystemClock.elapsedRealtime()
                if (reading.metrics != notificationMetrics && nowMs >= nextNotificationUpdateAtMs) {
                    nextNotificationUpdateAtMs = nowMs + notificationSettings.updateIntervalMs
                    withContext(Dispatchers.Main) {
                        notificationMetrics = reading.metrics
                        updateNotification()
                    }
                }
                delay(intervalMs.toLong())
            }
        }
        if (state.corePid <= 0) stopMetrics()
    }

    /**
     * Stops the loop without clearing the last session traffic reading: the poll also stops when
     * the banner simply goes off screen, and the connection it measured is still running. A state
     * that is no longer connected clears the reading in the coordinator itself.
     */
    private fun stopMetrics() {
        pauseMetrics()
        notificationMetrics = NotificationMetrics()
    }

    private fun pauseMetrics() {
        metricsJob?.cancel()
        metricsJob = null
        metricsIntervalMs = 0
    }

    private suspend fun readMetrics(
        state: ConnectionState.Connected,
        previousSample: TrafficSample?,
    ): MetricsReading {
        val settings = notificationSettings
        val wantsTraffic = settings.showTrafficSpeed || settings.showSessionTraffic || uiWantsSessionTraffic()
        val trafficReading = if (wantsTraffic) {
            readTraffic(previousSample)
        } else {
            TrafficReading(speeds = null, sample = null)
        }
        // The banner can be the only reason traffic was read at all, so the notification metrics
        // must stay empty unless the user asked the notification for them: a field it changes
        // every tick would rebuild the notification text once per poll for nothing.
        val notificationSpeeds = trafficReading.speeds?.takeIf { settings.showTrafficSpeed }
        val processMetrics = if (settings.showRamUsage && settings.showConnectionCount) {
            connectionManager.readProcessMetrics(state.corePid)
        } else {
            null
        }
        val ramMb = if (settings.showRamUsage) {
            if (processMetrics == null) {
                connectionManager.readProcessResidentMemoryMb(state.corePid)
            } else {
                processMetrics.residentMemoryMb
            }
        } else {
            null
        }
        val connectionCount = if (settings.showConnectionCount) {
            if (processMetrics == null) {
                connectionManager.readActiveConnectionCount(state.corePid)
            } else {
                processMetrics.activeConnectionCount
            }
        } else {
            null
        }
        // The totals need no second sample, so the session field reports from the very first tick.
        val sessionTotals = trafficReading.sample?.totals?.takeIf { settings.showSessionTraffic }
        return MetricsReading(
            metrics = NotificationMetrics(
                proxyBps = notificationSpeeds?.proxyBps,
                directBps = notificationSpeeds?.directBps,
                ramMb = ramMb,
                connectionCount = connectionCount,
                pingMs = connectionStateCoordinator.activePingMs.value.takeIf { settings.showPing },
                sessionUplinkBytes = sessionTotals?.proxyUplinkBytes,
                sessionDownlinkBytes = sessionTotals?.proxyDownlinkBytes,
            ),
            sessionTraffic = trafficReading.sessionTraffic(),
            trafficSample = trafficReading.sample,
        )
    }

    /**
     * A first traffic sample to measure the loop's opening rates against, or `null` when no
     * consumer wants traffic and the read would be a wasted round trip.
     */
    private suspend fun primingSample(): TrafficSample? {
        if (!notificationSettings.showTrafficSpeed && !uiWantsSessionTraffic()) return null
        return readTraffic(previous = null).sample
    }

    private suspend fun readTraffic(previous: TrafficSample?): TrafficReading {
        val totals = connectionManager.readOutboundTrafficStatsBytes().readOutboundTraffic()
            ?: return TrafficReading(speeds = null, sample = null)
        // Rates are measured against the monotonic clock: a wall-clock correction between two
        // samples would otherwise print a rate that never happened.
        val sample = TrafficSample(elapsedRealtimeMs = SystemClock.elapsedRealtime(), totals = totals)
        if (previous == null) return TrafficReading(speeds = null, sample = sample)
        val elapsedMs = sample.elapsedRealtimeMs - previous.elapsedRealtimeMs
        return TrafficReading(
            speeds = TrafficSpeeds(
                directBps = bytesPerSecond(sample.totals.directBytes, previous.totals.directBytes, elapsedMs),
                uplinkBps = bytesPerSecond(sample.totals.proxyUplinkBytes, previous.totals.proxyUplinkBytes, elapsedMs),
                downlinkBps = bytesPerSecond(sample.totals.proxyDownlinkBytes, previous.totals.proxyDownlinkBytes, elapsedMs),
            ),
            sample = sample,
        )
    }

    @Synchronized
    private fun recoverNativeProcess(
        cause: CoreRecoveryCause,
        reason: String,
        watchedPid: Int,
        pidToKill: Int? = null,
    ): Boolean {
        if (!isConnectedProcess(watchedPid)) return false
        if (processRecoveryJob?.isActive == true) return true

        processRecoveryJob = scope.launch {
            runConnectionCommand {
                if (!isConnectedProcess(watchedPid)) return@runConnectionCommand
                val config = activeConfig ?: return@runConnectionCommand
                executeStep(
                    ConnectionStep(
                        "Recover Xray runtime",
                        ConnectionProgress.StoppingCore,
                        isSuccessful = { it },
                        action = {
                            stopProcessWatchdog()
                            logBuffer.append(LogSource.APP, reason)
                            // The restart truncates the log and forgets the exit status.
                            val exit = if (cause == CoreRecoveryCause.ProcessExit) connectionManager.readCoreExit() else null

                            if (pidToKill != null) {
                                connectionManager.killProcess(pidToKill, signal = 9)
                            }

                            connectionStateCoordinator.startConnection(ConnectionState.Connecting)
                            updateNotification(localizedString(R.string.notification_status_recovering_core))
                            val restarted = restartRuntime(config, reconnectDelayMs = PROCESS_RESTART_DELAY_MS)
                            telemetryReporter.recordCoreRecovery(cause, restarted, exit)
                            restarted
                        },
                    ),
                )
            }
        }
        return true
    }

    private fun isConnectedProcess(watchedPid: Int): Boolean {
        val currentPid = (connectionStateCoordinator.state.value as? ConnectionState.Connected)?.corePid
        return currentPid == watchedPid
    }

    // Downstream hotspot/USB/Bluetooth interfaces are not default INTERNET networks. Keep
    // their exact-address rules current on kernels without xt_addrtype even when passive health
    // monitoring is disabled.
    private suspend fun refreshTetherLocalAddresses(backend: RootConnectionBackend) {
        if (!connectionManager.isUsingRootRuntime) return
        if (!connectionManager.needsLocalAddressPolling(backend)) return
        if (backend == RootConnectionBackend.Tproxy && !connectionManager.isTetherIngressActive()) return
        runConnectionCommand {
            val config = activeConfig ?: return@runConnectionCommand
            if (connectionStateCoordinator.state.value !is ConnectionState.Connected) return@runConnectionCommand
            if (!connectionManager.needsLocalAddressPolling(backend)) return@runConnectionCommand
            try {
                if (connectionManager.localAddressesChanged(backend)) {
                    logBuffer.append(LogSource.APP, "Local interface addresses changed; refreshing tether routing")
                    if (!connectionManager.refreshTetherAddresses(backend)) {
                        logBuffer.append(LogSource.APP, "In-place tether address refresh unavailable; restarting Xray runtime")
                        restartRuntime(config, ConnectionState.ApplyingRoutingChanges)
                    }
                }
            } catch (error: java.io.IOException) {
                logBuffer.append(LogSource.APP, "Could not refresh local addresses; retaining installed rules: ${error.message}")
            }
        }
    }

    private fun registerNetworkCallback() {
        val connectivityManager = getSystemService(ConnectivityManager::class.java)
        val callbackHandler = Handler(mainLooper)
        val defaultRegistered = registerNetworkWatcher("default") { callback ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                connectivityManager.registerDefaultNetworkCallback(callback, callbackHandler)
            } else {
                connectivityManager.registerDefaultNetworkCallback(callback)
            }
        }

        val physicalNetworkRequest = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val physicalRegistered = registerNetworkWatcher("physical") { callback ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                connectivityManager.registerNetworkCallback(physicalNetworkRequest, callback, callbackHandler)
            } else {
                connectivityManager.registerNetworkCallback(physicalNetworkRequest, callback)
            }
        }
        // Another app's VPN may not be this app's default network, yet its DNS still has to be followed.
        val vpnNetworkRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        registerNetworkWatcher("VPN") { callback ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                connectivityManager.registerNetworkCallback(vpnNetworkRequest, callback, callbackHandler)
            } else {
                connectivityManager.registerNetworkCallback(vpnNetworkRequest, callback)
            }
        }
        networkCallbacksAvailable = defaultRegistered || physicalRegistered
    }

    private fun registerNetworkWatcher(
        source: String,
        register: (ConnectivityManager.NetworkCallback) -> Unit,
    ): Boolean {
        val callback = networkCallback(source)
        return runCatching {
            register(callback)
            networkCallbacks += callback
        }.fold(
            onSuccess = { true },
            onFailure = { error ->
                logBuffer.append(LogSource.APP, "Could not watch $source network changes: ${error.message}")
                false
            },
        )
    }

    private fun acquireNetworkRetargetWakeLock() {
        runCatching {
            networkRetargetWakeLock.acquire(NETWORK_RETARGET_WAKE_LOCK_TIMEOUT_MS)
        }.onFailure { error ->
            logBuffer.append(LogSource.APP, "Could not hold CPU awake for network change: ${error.message}")
        }
    }

    private fun releaseNetworkRetargetWakeLock() {
        runCatching {
            if (networkRetargetWakeLock.isHeld) networkRetargetWakeLock.release()
        }
    }

    private fun acquireConnectionCommandWakeLock() {
        runCatching {
            connectionCommandWakeLock.acquire(CONNECTION_COMMAND_WAKE_LOCK_TIMEOUT_MS)
        }.onFailure { error ->
            logBuffer.append(LogSource.APP, "Could not hold CPU awake for connection command: ${error.message}")
        }
    }

    private fun releaseConnectionCommandWakeLock() {
        runCatching {
            if (connectionCommandWakeLock.isHeld) connectionCommandWakeLock.release()
        }
    }

    private fun networkCallback(source: String) = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            scheduleNetworkRetarget("$source available", settle = false)
            scheduleIpv6Recheck()
        }

        override fun onLost(network: Network) {
            scheduleNetworkRetarget("$source lost", settle = false)
            scheduleIpv6Recheck()
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            scheduleNetworkRetarget("$source capabilities changed", settle = true)
            scheduleIpv6Recheck()
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            scheduleNetworkRetarget("$source link properties changed", settle = true)
            scheduleIpv6Recheck()
        }
    }

    private fun unregisterNetworkCallback() {
        val connectivityManager = getSystemService(ConnectivityManager::class.java)
        networkCallbacks.forEach { callback ->
            runCatching {
                connectivityManager.unregisterNetworkCallback(callback)
            }
        }
        networkCallbacks.clear()
        networkCallbacksAvailable = false
    }

    /** Auto settles IPv6 per network, so a changed network gets the question asked again once it calms down. */
    private fun scheduleIpv6Recheck() {
        if (sessionAutoIpv6 == null) return
        val config = activeConfig ?: return
        launchIpv6Check(config, settleDelayMs = IPV6_RECHECK_SETTLE_DELAY_MS, afterConnect = false)
    }

    /**
     * Decides Auto before the core starts, so the answer never costs a second restart: a remembered
     * one, or the quick direct check. The check through the server then runs for the next connection.
     * Null when Auto is not in charge.
     */
    private suspend fun autoIpv6For(
        config: ServerConfig,
        useRootService: Boolean,
        backend: RootConnectionBackend,
        tproxyCompatibility: TproxyCompatibility,
    ): Boolean? {
        if (settingsRepo.ipv6Mode.first() != Ipv6Mode.Auto) return null
        // Auto has nothing to decide where TPROXY cannot carry IPv6 at all.
        if (!effectiveTproxyIpv6(true, useRootService, backend, tproxyCompatibility)) return null
        val decision = ipv6Detector.decide(config)
        sessionIpv6Network = decision.networkKey
        ipv6Detector.publishSessionState(decision.state)
        val reason = when (decision.state) {
            Ipv6SessionState.NoIpv6Network -> "this network has no IPv6"
            Ipv6SessionState.CheckFailed -> "IPv6 failed the check on this network"
            else -> "IPv6 works on this network"
        }
        logBuffer.append(LogSource.APP, "IPv6 (auto): ${if (decision.enabled) "enabled" else "disabled"}, $reason")
        if (!decision.confirmed) launchIpv6Check(config, settleDelayMs = 0, afterConnect = true)
        return decision.enabled
    }

    /**
     * Restarts the core only when the network really changed and the answer with it; on the same
     * network a different answer waits for the next connection instead.
     */
    private fun launchIpv6Check(config: ServerConfig, settleDelayMs: Long, afterConnect: Boolean) {
        // Kept apart, so the callbacks a starting VPN sets off cannot cancel the check after connecting.
        val job = scope.launch {
            delay(settleDelayMs)
            // A lost network is no answer; the next one to appear brings its own recheck.
            if (!ipv6Detector.hasPhysicalNetwork()) return@launch
            val network = ipv6Detector.networkKey()
            val sameNetwork = network == sessionIpv6Network
            // Android reports capability changes all the time on cellular; only a new prefix matters.
            if (!afterConnect && sameNetwork) return@launch
            val works = ipv6Detector.check(config)
            val running = sessionAutoIpv6 ?: return@launch
            if (activeConfig != config) return@launch
            if (works == running) {
                sessionIpv6Network = network
                return@launch
            }
            if (sameNetwork) {
                if (running) ipv6Detector.publishSessionState(Ipv6SessionState.EnabledUntilReconnect)
                return@launch
            }
            launchConnectionCommand {
                // A reconnect that ran meanwhile, such as root mode's route fix-up, already decided afresh.
                if (sessionIpv6Network == network || sessionAutoIpv6 == works) return@launchConnectionCommand
                if (connectionStateCoordinator.state.value !is ConnectionState.Connected) return@launchConnectionCommand
                logBuffer.append(
                    LogSource.APP,
                    if (works) "IPv6 works on this network; reconnecting with IPv6" else "IPv6 is not working on this network; reconnecting without it",
                )
                reloadActiveConnection(forceFull = true)
            }
        }
        if (afterConnect) {
            ipv6ConfirmJob?.cancel()
            ipv6ConfirmJob = job
        } else {
            ipv6RecheckJob?.cancel()
            ipv6RecheckJob = job
        }
    }

    /** Settings as the running session uses them; partial updates must not flip its IPv6. */
    private suspend fun sessionRuntimeSettings(): XrayRuntimeSettings {
        val settings = settingsRepo.runtimeSettingsSnapshot()
        return sessionAllowIpv6?.let { settings.copy(allowIpv6 = it) } ?: settings
    }

    private fun scheduleNetworkRetarget(reason: String, settle: Boolean) {
        activeConfig ?: return
        networkRetargetWorker.signal(
            reason = reason,
            settle = settle,
            passive = reason == PERIODIC_ROOT_ROUTE_VERIFICATION_REASON,
        )
    }

    private suspend fun retargetNetworkUntilStable(reason: String) {
        executeStep(
            ConnectionStep(
                label = "Stabilize physical network route",
                isSuccessful = { it != NetworkRetargetRetryOutcome.Exhausted },
                slowSuccessLogThresholdMs = SLOW_NETWORK_STABILIZATION_LOG_THRESHOLD_MS,
                action = { retargetNetworkUntilStableOnce(reason) },
            ),
        )
    }

    private suspend fun retargetNetworkUntilStableOnce(reason: String): NetworkRetargetRetryOutcome {
        val requiresPassiveMonitoring = reason == PERIODIC_ROOT_ROUTE_VERIFICATION_REASON
        if (requiresPassiveMonitoring && !passiveHealthMonitoringEnabled) return NetworkRetargetRetryOutcome.Stopped
        val outcome = retryNetworkRetarget(
            retryDelaysMs = NETWORK_RETARGET_RETRY_DELAYS_MS,
            shouldContinue = {
                activeConfig != null && (!requiresPassiveMonitoring || passiveHealthMonitoringEnabled)
            },
        ) { attempt ->
            retargetNetwork(reason, attempt)
        }
        if (outcome == NetworkRetargetRetryOutcome.Exhausted) {
            handleExhaustedNetworkRetarget(reason)
        }
        return outcome
    }

    private suspend fun handleExhaustedNetworkRetarget(reason: String) = runConnectionCommand {
        val config = activeConfig ?: return@runConnectionCommand
        val state = connectionStateCoordinator.state.value
        if (state is ConnectionState.WaitingForNetwork) {
            if (currentPhysicalNetworkSnapshot() != null) {
                logBuffer.append(LogSource.APP, "Network appeared ($reason), still waiting for a usable physical route; retrying")
                scheduleWaitingForNetworkRetry()
            }
            return@runConnectionCommand
        }
        if (state !is ConnectionState.Connected || !connectionManager.isUsingRootRuntime) return@runConnectionCommand

        val currentNetwork = currentPhysicalNetworkSnapshot()
        val currentRoute = withContext(ioDispatcher) {
            connectionManager.detectPhysicalRoute(state.tunName)
        }
        if (shouldPauseForMissingNetwork(currentNetwork != null, currentRoute != null)) {
            pauseTunnelForNetwork(reason, config)
            return@runConnectionCommand
        }
        logBuffer.append(LogSource.APP, "Network changed ($reason), but no usable physical route appeared")
        updateNotification(localizedString(R.string.notification_status_waiting_for_physical_route))
    }

    private suspend fun pauseTunnelForNetwork(reason: String, config: ServerConfig) {
        logBuffer.append(LogSource.APP, "Network unavailable ($reason); pausing tunnel until network returns")
        stopProcessWatchdog()
        val stopped = connectionManager.disconnect(
            updateState = false,
            fastCleanup = true,
            preserveTproxyGuard = false,
        )
        if (!stopped) return
        activePhysicalNetwork = null
        setWaitingForNetworkMarker(true)
        connectionStateCoordinator.markWaitingForNetwork(config.name)
        if (currentPhysicalNetworkSnapshot() != null) {
            scheduleNetworkRetarget("network appeared while pausing", settle = false)
        }
    }

    private suspend fun retargetNetwork(reason: String, attempt: Int): NetworkRetargetResult = runConnectionCommand {
        if (reason == PERIODIC_ROOT_ROUTE_VERIFICATION_REASON && !passiveHealthMonitoringEnabled) {
            return@runConnectionCommand NetworkRetargetResult.Done
        }
        val latestConfig = activeConfig ?: return@runConnectionCommand NetworkRetargetResult.Done
        val state = connectionStateCoordinator.state.value
        if (state is ConnectionState.WaitingForNetwork) {
            return@runConnectionCommand resumeFromWaitingForNetwork(reason, attempt, latestConfig)
        }
        val latestState = state as? ConnectionState.Connected
            ?: return@runConnectionCommand NetworkRetargetResult.Done
        if (!connectionManager.isUsingRootRuntime) return@runConnectionCommand followRootlessNetwork(reason, latestConfig)

        val previousNetwork = activePhysicalNetwork
        val currentNetwork = currentPhysicalNetworkSnapshot()
        val currentRoute = withContext(ioDispatcher) {
            connectionManager.detectPhysicalRoute(latestState.tunName)
        }
        if (reason == PERIODIC_ROOT_ROUTE_VERIFICATION_REASON && !passiveHealthMonitoringEnabled) {
            return@runConnectionCommand NetworkRetargetResult.Done
        }

        if (currentRoute == null) {
            if (attempt == 1) {
                logBuffer.append(LogSource.APP, "Network changed ($reason), waiting for a usable physical route")
            }
            updateNotification(localizedString(R.string.notification_status_waiting_for_physical_route))
            return@runConnectionCommand NetworkRetargetResult.Retry
        }

        if (shouldWaitForMatchingPhysicalNetwork(reason, attempt, previousNetwork, currentNetwork, currentRoute)) {
            return@runConnectionCommand NetworkRetargetResult.Retry
        }

        val dnsSource = when {
            connectionManager.otherVpnDnsChanged() -> "the other VPN's DNS"
            connectionManager.systemDnsChanged() -> "the network's DNS"
            else -> null
        }
        if (dnsSource != null) {
            logBuffer.append(LogSource.APP, "Network changed ($reason), reconnecting to follow $dnsSource")
            val resolvedConfig = resolveConfigForNetworkReconnect(latestConfig)
            stopProcessWatchdog()
            connectionStateCoordinator.startConnection(ConnectionState.Connecting)
            restartRuntime(resolvedConfig)
            return@runConnectionCommand NetworkRetargetResult.Done
        }
        connectionManager.followOtherVpnRouting(latestState, sessionRuntimeSettings())

        val physicalRouteChanged = !currentRoute.matches(latestState)
        if (!physicalRouteChanged) {
            activePhysicalNetwork = currentNetwork ?: previousNetwork
            updateNotification()
            return@runConnectionCommand NetworkRetargetResult.Done
        }

        refreshPhysicalRoutingForNetworkChange(
            reason = reason,
            latestConfig = latestConfig,
            latestState = latestState,
            currentRoute = currentRoute,
            currentNetwork = currentNetwork,
            previousNetwork = previousNetwork,
        )
    }

    private suspend fun resumeFromWaitingForNetwork(
        reason: String,
        attempt: Int,
        latestConfig: ServerConfig,
    ): NetworkRetargetResult {
        val currentNetwork = currentPhysicalNetworkSnapshot()
        if (currentNetwork == null) {
            if (networkCallbacksAvailable) cancelWaitingForNetworkRetry()
            return NetworkRetargetResult.Done
        }
        val configuredTunName = settingsRepo.tunName.first().trim()
        val currentRoute = withContext(ioDispatcher) {
            connectionManager.detectPhysicalRoute(configuredTunName)
        }
        if (currentRoute == null) {
            if (attempt == 1) {
                logBuffer.append(LogSource.APP, "Network appeared ($reason), waiting for a usable physical route")
            }
            return NetworkRetargetResult.Retry
        }
        if (shouldRetryWaitingNetworkMatch(attempt, currentNetwork.interfaceName, currentRoute.dev)) {
            if (attempt == 1) {
                logBuffer.append(
                    LogSource.APP,
                    "Network appeared ($reason), waiting for root route ${currentRoute.dev} to match " +
                        "Android interface ${currentNetwork.interfaceName}",
                )
            }
            return NetworkRetargetResult.Retry
        }
        val configToConnect = loadLastServerConfig() ?: latestConfig
        connectionLifecycle.updateActiveConfig(configToConnect)
        logBuffer.append(LogSource.APP, "Network returned (${currentRoute.describe()}); reconnecting...")
        connectWithCurrentSettings(configToConnect)
        return NetworkRetargetResult.Done
    }

    /**
     * Android moves a rootless core's new sockets to the new network on its own, but the connections
     * it already holds to the servers stay on the old one and hang until TCP gives up, which on a
     * lost Wi-Fi took minutes. A restart drops them, as root mode's reconnect does.
     */
    private suspend fun followRootlessNetwork(reason: String, config: ServerConfig): NetworkRetargetResult {
        // A lost network is not the next one; the network that replaces it signals again.
        val currentNetwork = currentPhysicalNetworkSnapshot() ?: return NetworkRetargetResult.Done
        val previousNetwork = activePhysicalNetwork
        if (previousNetwork == null || previousNetwork.sameNetwork(currentNetwork)) {
            activePhysicalNetwork = currentNetwork
            return NetworkRetargetResult.Done
        }
        logBuffer.append(
            LogSource.APP,
            "Network changed ($reason): ${previousNetwork.describe()} -> ${currentNetwork.describe()}, " +
                "restarting the core to drop connections on the old network",
        )
        val resolvedConfig = resolveConfigForNetworkReconnect(config)
        stopProcessWatchdog()
        connectionStateCoordinator.startConnection(ConnectionState.Connecting)
        restartRuntime(resolvedConfig)
        return NetworkRetargetResult.Done
    }

    private suspend fun refreshPhysicalRoutingForNetworkChange(
        reason: String,
        latestConfig: ServerConfig,
        latestState: ConnectionState.Connected,
        currentRoute: TunManager.PhysicalRoute,
        currentNetwork: PhysicalNetworkSnapshot?,
        previousNetwork: PhysicalNetworkSnapshot?,
    ): NetworkRetargetResult {
        logBuffer.append(
            LogSource.APP,
            "Network route changed ($reason): ${latestState.describePhysicalRoute()} -> " +
                "${currentRoute.describe()}, refreshing routing...",
        )
        updateNotification(localizedString(R.string.notification_status_refreshing_physical_route))
        val runtimeSettings = sessionRuntimeSettings()
        val result = withContext(ioDispatcher) {
            connectionManager.updatePhysicalBypassRoute(
                connectedState = latestState,
                physicalRoute = currentRoute,
                runtimeSettings = runtimeSettings,
            )
        }
        return when (result) {
            is PhysicalRouteUpdateResult.Applied -> {
                connectionStateCoordinator.markConnected(
                    latestState.copy(
                        physicalInterface = result.route.dev,
                        physicalGateway = result.route.gateway,
                        physicalTable = result.route.table,
                    ),
                )
                activePhysicalNetwork = currentPhysicalNetworkSnapshot() ?: currentNetwork ?: previousNetwork
                updateNotification()
                NetworkRetargetResult.Done
            }

            PhysicalRouteUpdateResult.RequiresReconnect -> {
                if (reason == PERIODIC_ROOT_ROUTE_VERIFICATION_REASON && !passiveHealthMonitoringEnabled) {
                    updateNotification()
                    return NetworkRetargetResult.Done
                }
                reconnectForPhysicalRouteChange(latestConfig, latestState, currentRoute)
                NetworkRetargetResult.Done
            }
        }
    }

    private fun shouldWaitForMatchingPhysicalNetwork(
        reason: String,
        attempt: Int,
        previousNetwork: PhysicalNetworkSnapshot?,
        currentNetwork: PhysicalNetworkSnapshot?,
        currentRoute: TunManager.PhysicalRoute,
    ): Boolean {
        if (previousNetwork != null && currentNetwork == null) {
            if (attempt == 1) {
                logBuffer.append(LogSource.APP, "Network changed ($reason), waiting for an active physical network")
            }
            updateNotification(localizedString(R.string.notification_status_waiting_for_physical_network))
            return true
        }
        if (currentNetwork?.interfaceName != null && currentRoute.dev != currentNetwork.interfaceName) {
            if (attempt == 1) {
                logBuffer.append(
                    LogSource.APP,
                    "Network changed ($reason), waiting for root route ${currentRoute.dev} to match " +
                        "Android interface ${currentNetwork.interfaceName}",
                )
            }
            updateNotification(localizedString(R.string.notification_status_waiting_for_physical_route))
            return true
        }
        return false
    }

    private suspend fun reconnectForPhysicalRouteChange(
        config: ServerConfig,
        previousState: ConnectionState.Connected,
        currentRoute: TunManager.PhysicalRoute,
    ) {
        val resolvedConfig = resolveConfigForNetworkReconnect(config)
        updateNotification(
            localizedString(
                R.string.notification_status_pinning_interface,
                previousState.tunName,
                currentRoute.dev,
            ),
        )
        stopProcessWatchdog()
        connectionStateCoordinator.startConnection(ConnectionState.Connecting)
        restartRuntime(resolvedConfig)
    }

    /** Settles per-network server selection before a network-driven restart so a handover restarts once. */
    private suspend fun resolveConfigForNetworkReconnect(currentConfig: ServerConfig): ServerConfig {
        val selected = networkServerManager.selectForConnection() ?: return currentConfig
        val resolved = selected.withProfileDnsOverride(settingsRepo.lastServerId.first())
        if (resolved != currentConfig) {
            logBuffer.append(LogSource.APP, "Network reconnect switching to ${resolved.name}")
            connectionLifecycle.updateActiveConfig(resolved)
        }
        return resolved
    }

    private suspend fun setupVpnInterface(
        server: ServerConfig,
        runtimeSettings: XrayRuntimeSettings,
        networkPlan: RootlessVpnNetworkPlan,
    ): ParcelFileDescriptor? {
        if (prepare(this) != null) {
            connectionStateCoordinator.markError(
                message = localizedString(R.string.connection_error_vpn_permission_required),
                retryable = false,
            )
            stopSelf()
            return null
        }

        val builder = Builder()
            .setSession(localizedString(R.string.app_name))
            .setMtu(runtimeSettings.tunMtu)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Inherit meteredness from the underlying network instead of defaulting to metered.
            builder.setMetered(false)
        }

        networkPlan.addresses.forEach { prefix ->
            builder.addAddress(prefix.address, prefix.prefixLength)
        }
        networkPlan.routes.forEach { prefix ->
            builder.addRoute(prefix.address, prefix.prefixLength)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            networkPlan.excludedRoutes.forEach { prefix ->
                builder.excludeRoute(IpPrefix(InetAddresses.parseNumericAddress(prefix.address), prefix.prefixLength))
            }
        }
        networkPlan.dnsServers.forEach(builder::addDnsServer)

        addDisallowedPackage(builder, packageName, ignoreMissing = true)
        val appRouteAssignments = withContext(ioDispatcher) { appBypassDao.getAll() }
        val captivePortalPackages = rootlessCaptivePortalBypassPackages(
            bypassCaptivePortal = runtimeSettings.bypassCaptivePortal,
            portalPackages = if (runtimeSettings.bypassCaptivePortal) {
                appInventory.captivePortalLoginPackages()
            } else {
                emptySet()
            },
            assignedPackages = appRouteAssignments.map { it.packageName }.toSet(),
        )
        captivePortalPackages.forEach { portalPackage ->
            addDisallowedPackage(builder, portalPackage, ignoreMissing = true)
        }
        val bypassPackages = appRouteAssignments
            .filter { entity ->
                when (entity.routeAssignment()) {
                    AppRouteAssignment(AppRouteMode.Direct),
                    AppRouteAssignment(AppRouteMode.Bypass),
                    -> true

                    else -> false
                }
            }
            .map { it.packageName }
            .distinct()
        val defaultIsProxy = ConfigGenerator().effectiveDefaultOutbound(
            server = server,
            defaultOutbound = runtimeSettings.defaultOutbound,
            routingFallbackOutbound = runtimeSettings.routingFallbackOutbound,
        ) == XrayOutbound.Proxy
        val rootOnlyRouteCount = appRouteAssignments.count { entity ->
            val route = entity.routeAssignment()
            route.mode == AppRouteMode.Server ||
                route.mode == AppRouteMode.Block ||
                (route.mode == AppRouteMode.DefaultOutbound && route.serverId != null) ||
                route.alwaysProxied ||
                (route.mode == AppRouteMode.DefaultSelected && !defaultIsProxy)
        }

        bypassPackages.forEach { packageName ->
            addDisallowedPackage(builder, packageName, ignoreMissing = false)
        }
        if (bypassPackages.isNotEmpty()) {
            logBuffer.append(LogSource.APP, "Rootless app routing: ${bypassPackages.size} app package(s) bypass VPN")
        }
        if (rootOnlyRouteCount > 0) {
            logBuffer.append(
                LogSource.APP,
                "Rootless app routing: $rootOnlyRouteCount root-only app route(s) follow the default outbound",
            )
        }

        closeVpnInterface()
        val establishError = localizedString(R.string.connection_error_vpn_interface)
        return runCatching { builder.establish() ?: error(establishError) }
            .onSuccess { descriptor ->
                vpnInterface = descriptor
                logBuffer.append(LogSource.APP, "Android VPN interface established")
            }
            .onFailure { error ->
                connectionStateCoordinator.markError(error.message ?: establishError)
            }
            .getOrNull()
    }

    private fun addDisallowedPackage(builder: Builder, packageName: String, ignoreMissing: Boolean) {
        runCatching {
            builder.addDisallowedApplication(packageName)
        }.onFailure { error ->
            if (error !is PackageManager.NameNotFoundException || !ignoreMissing) {
                logBuffer.append(LogSource.APP, "Could not exclude $packageName from VPN: ${error.message}")
            }
        }
    }

    private fun closeVpnInterface() {
        runCatching { vpnInterface?.close() }
        vpnInterface = null
    }

    /**
     * Tears the runtime down after a connection command failed for a reason nothing anticipated.
     *
     * Closing the tunnel descriptor is not enough on its own: the rootless core holds a duplicate
     * of it and a root-managed core owns the routing outright, so the runtime is stopped first.
     * The failure is then reported the same way an exhausted connection attempt is, which keeps
     * an always-on VPN retrying instead of silently staying down.
     */
    private suspend fun handleUnexpectedCommandFailure(error: Throwable) {
        telemetryReporter.recordUnexpectedCommandFailure(error)
        val description = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
        logBuffer.append(LogSource.APP, "Connection command failed unexpectedly: $description")
        // An unreadable database needs MainActivity's recovery screen; retrying cannot fix it.
        val databaseReadable = databaseOpenChecker.canRead()
        val message = localizedString(
            if (databaseReadable) R.string.notification_unknown_connection_error else R.string.connection_error_database_unavailable,
        )
        stopProcessWatchdog()
        withContext(NonCancellable) {
            setWaitingForNetworkMarker(false)
            runCatching { connectionManager.disconnect(updateState = false, fastCleanup = true) }
        }
        closeVpnInterface()
        connectionStateCoordinator.markError(message, retryable = databaseReadable)
        if (databaseReadable && isRunningAlwaysOnVpn()) scheduleAlwaysOnRetry() else showConnectionFailureNotification(message)
    }

    override fun onRevoke() {
        alwaysOnVpnState.update(false)
        alwaysOnRetryJob?.cancel()
        alwaysOnRetryJob = null
        cancelWaitingForNetworkRetry()
        launchConnectionCommand {
            connectionLifecycle.updateActiveConfig(null)
            activePhysicalNetwork = null
            setWaitingForNetworkMarker(false)
            stopProcessWatchdog()
            connectionManager.disconnect()
            closeVpnInterface()
            stopSelf()
        }
    }

    @Suppress("DEPRECATION")
    private fun currentPhysicalNetworkSnapshot(): PhysicalNetworkSnapshot? {
        val connectivityManager = getSystemService(ConnectivityManager::class.java)
        connectivityManager.activeNetwork
            ?.toPhysicalNetworkSnapshot(connectivityManager)
            ?.let { return it }

        return connectivityManager.allNetworks
            .asSequence()
            .mapNotNull { network -> network.toPhysicalNetworkSnapshot(connectivityManager) }
            .sortedWith(
                compareByDescending<PhysicalNetworkSnapshot> { it.validated }
                    .thenBy { it.priority },
            )
            .firstOrNull()
    }

    private fun Network.toPhysicalNetworkSnapshot(
        connectivityManager: ConnectivityManager,
    ): PhysicalNetworkSnapshot? {
        val capabilities = connectivityManager.getNetworkCapabilities(this) ?: return null
        if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return null
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null
        val transports = capabilities.physicalTransports()
        if (transports.isEmpty()) return null

        return PhysicalNetworkSnapshot(
            handle = networkHandle,
            label = transports.joinToString("+"),
            interfaceName = connectivityManager.getLinkProperties(this)?.interfaceName,
            validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            priority = transports.minOf(::transportPriority),
        )
    }

    private fun NetworkCapabilities.physicalTransports(): List<String> = buildList {
        if (hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add(TRANSPORT_LABEL_WIFI)
        if (hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add(TRANSPORT_LABEL_ETHERNET)
        if (hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add(TRANSPORT_LABEL_CELLULAR)
    }

    private fun transportPriority(label: String): Int = when (label) {
        TRANSPORT_LABEL_WIFI -> 0
        TRANSPORT_LABEL_ETHERNET -> 1
        TRANSPORT_LABEL_CELLULAR -> 2
        else -> 3
    }

    private fun TunManager.PhysicalRoute.matches(state: ConnectionState.Connected): Boolean = dev == state.physicalInterface &&
        gateway == state.physicalGateway &&
        table == state.physicalTable

    private fun ConnectionState.Connected.describePhysicalRoute(): String = buildString {
        append(physicalInterface)
        if (!physicalGateway.isNullOrBlank()) append(" via $physicalGateway")
        if (!physicalTable.isNullOrBlank()) append(" table $physicalTable")
    }

    private fun TunManager.PhysicalRoute.describe(): String = buildString {
        append(dev)
        if (!gateway.isNullOrBlank()) append(" via $gateway")
        if (!table.isNullOrBlank()) append(" table $table")
    }

    private fun updateNotification(overrideText: String? = null) {
        val state = connectionStateCoordinator.state.value
        if (state is ConnectionState.Disconnected) {
            // A fresh service starts out Disconnected before its first command has even run, and
            // commands pass through Disconnected while they rebuild the tunnel. Dropping foreground
            // then would leave the process throttled as background work for the rest of the
            // session, so the notification is only withdrawn once the service has gone idle.
            if (connectionLifecycle.isBusy) return
            lastNotificationContent = null
            getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
            stopForeground(STOP_FOREGROUND_REMOVE)
            return
        }
        if (state is ConnectionState.Error && terminalFailureNotificationShown) {
            lastNotificationContent = null
            getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
            stopForeground(STOP_FOREGROUND_REMOVE)
            return
        }

        val title = when (state) {
            is ConnectionState.Connected -> state.serverName
            is ConnectionState.WaitingForNetwork -> state.serverName
            else -> localizedString(R.string.app_name)
        }
        val text = overrideText ?: when (state) {
            is ConnectionState.Connected -> connectedNotificationText(state)

            is ConnectionState.WaitingForNetwork -> localizedString(R.string.notification_status_waiting_for_network)

            is ConnectionState.Connecting -> localizedString(R.string.notification_status_connecting)

            ConnectionState.ApplyingRoutingChanges ->
                localizedString(R.string.notification_status_applying_routing_changes)

            ConnectionState.UpdatingRoutingData -> localizedString(R.string.notification_status_updating_routing_data)

            is ConnectionState.RestartRequired -> localizedString(R.string.notification_status_restart_required)

            is ConnectionState.InterfaceBusy -> localizedString(R.string.notification_status_interface_busy)

            is ConnectionState.Disconnecting -> localizedString(R.string.notification_status_disconnecting)

            is ConnectionState.Error -> localizedString(R.string.notification_status_error, state.message)

            ConnectionState.Disconnected -> return
        }
        val showDisconnectAction = state !is ConnectionState.Error && !alwaysOnVpnState.active.value
        val content = NotificationContent(title, text, showDisconnectAction)
        if (content == lastNotificationContent) return
        lastNotificationContent = content
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(title, text, showDisconnectAction))
    }

    private fun refreshLocalizedSystemUi() {
        lastNotificationContent = null
        createNotificationChannel()
        updateNotification()
        XrayTileService.requestStateRefresh(this)
    }

    private fun showConnectionFailureNotification(message: String) {
        terminalFailureNotificationShown = true
        lastNotificationContent = null
        getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        stopForeground(STOP_FOREGROUND_REMOVE)

        val openAppIntent = packageManager.getLaunchIntentForPackage(packageName) ?: Intent()
        val openIntent = PendingIntent.getActivity(
            this,
            2,
            openAppIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(this, FAILURE_CHANNEL_ID)
            .setContentTitle(localizedString(R.string.notification_connection_failed))
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setSmallIcon(R.drawable.material_xray_monochrome)
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()

        getSystemService(NotificationManager::class.java)
            .notify(FAILURE_NOTIFICATION_ID, notification)
    }

    private fun connectedNotificationText(state: ConnectionState.Connected): String {
        val baseText = when {
            state.physicalInterface == VPN_SERVICE_INTERFACE_LABEL -> localizedString(R.string.notification_vpn_service_active)

            state.tunName == TPROXY_INTERFACE_LABEL -> localizedString(
                R.string.notification_root_tproxy_active,
                state.physicalInterface,
            )

            else -> localizedString(
                R.string.notification_root_service_active,
                state.tunName,
                state.physicalInterface,
            )
        }
        val settings = notificationSettings
        if (!settings.anyFieldEnabled) return baseText

        val metrics = notificationMetrics
        val separator = if (settings.style == NotificationStyle.Compact) {
            localizedString(R.string.notification_separator_compact)
        } else {
            localizedString(R.string.notification_separator_expanded)
        }
        return settings.normalizedFieldOrder(rootMode = state.physicalInterface != VPN_SERVICE_INTERFACE_LABEL)
            .mapNotNull { field -> notificationFieldText(field, settings, metrics, state) }
            .joinToString(separator)
            .ifBlank { baseText }
    }

    private fun notificationFieldText(
        field: NotificationField,
        settings: NotificationSettings,
        metrics: NotificationMetrics,
        state: ConnectionState.Connected,
    ): String? {
        if (!settings.isFieldEnabled(field)) return null
        val compact = settings.style == NotificationStyle.Compact
        return when (field) {
            NotificationField.TrafficSpeed -> {
                val proxy = formatNullableBytesPerSecond(metrics.proxyBps)
                val direct = formatNullableBytesPerSecond(metrics.directBps)
                if (compact) {
                    localizedString(R.string.notification_traffic_compact, proxy, direct)
                } else {
                    localizedString(R.string.notification_traffic_expanded, proxy, direct)
                }
            }

            NotificationField.RamUsage -> {
                val ram = metrics.ramMb?.let(::formatMebibytes)
                    ?: localizedString(R.string.notification_metric_unavailable)
                if (compact) {
                    localizedString(R.string.notification_ram_compact, ram)
                } else {
                    localizedString(R.string.notification_ram_expanded, ram)
                }
            }

            NotificationField.ConnectionCount -> {
                val count = metrics.connectionCount
                val formattedCount = count?.let { formatInteger(it.toLong()) }
                    ?: localizedString(R.string.notification_metric_unavailable)
                when {
                    compact -> localizedString(R.string.notification_connections_compact, formattedCount)

                    count == null -> localizedString(
                        R.string.notification_connections_expanded_unavailable,
                        formattedCount,
                    )

                    else -> forAppLanguage().resources.getQuantityString(
                        R.plurals.notification_connections_expanded,
                        count,
                        formattedCount,
                    )
                }
            }

            NotificationField.Ping -> {
                val ping = metrics.pingMs?.let(::formatMilliseconds)
                    ?: localizedString(R.string.notification_metric_unavailable)
                if (compact) {
                    localizedString(R.string.notification_ping_compact, ping)
                } else {
                    localizedString(R.string.notification_ping_expanded, ping)
                }
            }

            NotificationField.SessionTraffic -> {
                val downloaded = formatNullableBytes(metrics.sessionDownlinkBytes)
                val uploaded = formatNullableBytes(metrics.sessionUplinkBytes)
                if (compact) {
                    localizedString(R.string.notification_session_compact, downloaded, uploaded)
                } else {
                    localizedString(R.string.notification_session_expanded, downloaded, uploaded)
                }
            }

            NotificationField.PinnedInterface -> localizedString(
                if (compact) R.string.notification_pinned_interface_compact else R.string.notification_pinned_interface_expanded,
                state.physicalInterface,
            )
        }
    }

    private fun formatNullableBytesPerSecond(bytesPerSecond: Long?): String = bytesPerSecond?.let(::formatBytesPerSecond)
        ?: localizedString(R.string.notification_metric_unavailable)

    private fun formatBytesPerSecond(bytesPerSecond: Long): String {
        val scaled = scaleBytes(bytesPerSecond, appLocale())
        return localizedString(R.string.value_with_unit, scaled.value, localizedString(scaled.magnitude.rateUnit()))
    }

    private fun formatNullableBytes(bytes: Long?): String = bytes?.let(::formatBytes)
        ?: localizedString(R.string.notification_metric_unavailable)

    private fun formatBytes(bytes: Long): String {
        val scaled = scaleBytes(bytes, appLocale())
        return localizedString(R.string.value_with_unit, scaled.value, localizedString(scaled.magnitude.sizeUnit()))
    }

    private fun formatMilliseconds(value: Int): String = localizedString(
        R.string.value_with_unit,
        formatInteger(value.toLong()),
        localizedString(R.string.unit_milliseconds),
    )

    private fun formatMebibytes(value: Long): String = localizedString(
        R.string.value_with_unit,
        formatInteger(value),
        localizedString(R.string.traffic_unit_mebibytes),
    )

    private fun formatInteger(value: Long): String = NumberFormat.getIntegerInstance(appLocale()).format(value)

    private fun appLocale(): Locale = forAppLanguage().resources.configuration.locales[0]

    private fun startAsForeground(title: String, text: String, showDisconnectAction: Boolean) {
        terminalFailureNotificationShown = false
        lastNotificationContent = NotificationContent(title, text, showDisconnectAction)
        startForeground(NOTIFICATION_ID, buildNotification(title, text, showDisconnectAction))
    }

    private fun buildNotification(title: String, text: String, showDisconnectAction: Boolean): Notification {
        val openAppIntent = packageManager.getLaunchIntentForPackage(packageName) ?: Intent()
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val disconnectIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, XrayService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(R.drawable.material_xray_monochrome)
            .setContentIntent(openIntent)
            .setShowWhen(false)
            .setWhen(0)
            .setUsesChronometer(false)
            .setOnlyAlertOnce(true)
            .setOngoing(true)

        if (showDisconnectAction) {
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                localizedString(R.string.notification_disconnect),
                disconnectIntent,
            )
        }

        return builder.build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        val channel = NotificationChannel(
            CHANNEL_ID,
            localizedString(R.string.notification_channel_service),
            NotificationManager.IMPORTANCE_LOW,
        )
        val failureChannel = NotificationChannel(
            FAILURE_CHANNEL_ID,
            localizedString(R.string.notification_channel_connection_failures),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            enableVibration(true)
        }
        getSystemService(NotificationManager::class.java).apply {
            createNotificationChannel(channel)
            createNotificationChannel(failureChannel)
        }
    }

    private data class PhysicalNetworkSnapshot(
        val handle: Long,
        val label: String,
        val interfaceName: String?,
        val validated: Boolean,
        val priority: Int,
    ) {
        fun sameNetwork(other: PhysicalNetworkSnapshot): Boolean = handle == other.handle &&
            interfaceName == other.interfaceName

        fun describe(): String = interfaceName?.let { "$label ($it)" } ?: label
    }

    private data class NotificationMetrics(
        val proxyBps: Long? = null,
        val directBps: Long? = null,
        val ramMb: Long? = null,
        val connectionCount: Int? = null,
        val pingMs: Int? = null,
        val sessionUplinkBytes: Long? = null,
        val sessionDownlinkBytes: Long? = null,
    )

    private data class NotificationContent(
        val title: String,
        val text: String,
        val showDisconnectAction: Boolean,
    )

    private data class TrafficSample(
        val elapsedRealtimeMs: Long,
        val totals: OutboundTrafficTotals,
    )

    private data class TrafficSpeeds(
        val directBps: Long,
        val uplinkBps: Long,
        val downlinkBps: Long,
    ) {
        val proxyBps: Long get() = uplinkBps + downlinkBps
    }

    private data class MetricsReading(
        val metrics: NotificationMetrics,
        val sessionTraffic: SessionTrafficMetrics?,
        val trafficSample: TrafficSample?,
    )

    private data class TrafficReading(
        val speeds: TrafficSpeeds?,
        val sample: TrafficSample?,
    ) {
        /**
         * A reading is published whole or not at all.
         *
         * A rate needs two samples, so a tick with nothing to compare against has byte totals but
         * no speeds. Publishing that half reading would blank the rate cells of a banner that is
         * already showing figures, which reads as a flicker; withholding it leaves the previous
         * complete reading in place until a real one replaces it.
         */
        fun sessionTraffic(): SessionTrafficMetrics? {
            val totals = sample?.totals ?: return null
            val speeds = speeds ?: return null
            return SessionTrafficMetrics(
                uplinkBps = speeds.uplinkBps,
                downlinkBps = speeds.downlinkBps,
                uplinkBytes = totals.proxyUplinkBytes,
                downlinkBytes = totals.proxyDownlinkBytes,
            )
        }
    }

    companion object {
        const val CHANNEL_ID = "xray_service"
        const val FAILURE_CHANNEL_ID = "xray_connection_failures"
        const val NOTIFICATION_ID = 1
        const val FAILURE_NOTIFICATION_ID = 2
        const val ACTION_CONNECT = "com.material.xray.CONNECT"
        private const val ACTION_AUTO_CONNECT = "com.material.xray.AUTO_CONNECT"
        private const val ACTION_RECOVER_AFTER_PACKAGE_REPLACEMENT =
            "com.material.xray.RECOVER_AFTER_PACKAGE_REPLACEMENT"
        const val ACTION_SWITCH_SERVER = "com.material.xray.SWITCH_SERVER"
        const val ACTION_DISCONNECT = "com.material.xray.DISCONNECT"
        private const val ACTION_FORCE_DISCONNECT = "com.material.xray.FORCE_DISCONNECT"
        const val ACTION_RELOAD = "com.material.xray.RELOAD"
        const val ACTION_RELOAD_APP_ROUTING = "com.material.xray.RELOAD_APP_ROUTING"
        const val ACTION_RELOAD_XRAY_ROUTING = "com.material.xray.RELOAD_XRAY_ROUTING"
        const val ACTION_RESTORE_STATUS = "com.material.xray.RESTORE_STATUS"
        const val EXTRA_SERVER_CONFIG = "server_config"
        private const val NETWORK_RETARGET_SETTLE_DELAY_MS = 250L
        private const val SLOW_NETWORK_STABILIZATION_LOG_THRESHOLD_MS = 500L
        private const val NETWORK_RETARGET_WAKE_LOCK_TIMEOUT_MS = 30_000L
        private const val CONNECTION_COMMAND_WAKE_LOCK_TIMEOUT_MS = 10 * 60_000L
        private const val LOCAL_ADDRESS_CHECK_INTERVAL_MS = 5_000L
        private const val NETWORK_SAFETY_CHECK_INTERVAL_MS = 60_000L
        private const val ROOT_ACCESS_CHECK_INTERVAL_MS = 30_000L
        private const val ROOT_ACCESS_FAILURE_THRESHOLD = 3
        private const val ROOT_ACCESS_RETRY_DELAY_MS = 1_000L
        private const val IDLE_HEALTH_INTERVAL_SCALE = 6L
        private const val PERIODIC_ROOT_ROUTE_VERIFICATION_REASON = "periodic root route verification"
        private val NETWORK_RETARGET_RETRY_DELAYS_MS = listOf(250L, 500L, 1_000L, 2_000L)
        private const val WAITING_FOR_NETWORK_FALLBACK_INTERVAL_MS = 10_000L
        private const val WAITING_FOR_NETWORK_MARKER_FILE = "waiting_for_network"
        private const val LOCAL_API_HEALTH_PROBE_INTERVAL_MS = 60_000L
        private const val MEMORY_HEALTH_CHECK_INTERVAL_MS = 10_000L
        private const val LOCAL_HEALTH_SNAPSHOT_INTERVAL_MS = 5 * 60_000L
        private const val TUNNEL_FAILURE_THRESHOLD = 2
        private const val LOCAL_API_FAILURE_THRESHOLD = 3
        private const val HEALTH_CHECK_FAILURE_LOG_THRESHOLD = 3
        private const val ALWAYS_ON_RETRY_DELAY_MS = 30_000L
        private const val PROCESS_RESTART_DELAY_MS = 2_000L
        private const val PROCESS_WATCHDOG_INTERVAL_MS = 10_000L
        private const val TPROXY_HEALTH_CHECK_INTERVAL_MS = 60_000L
        private const val BALANCER_SELECTION_POLL_INTERVAL_MS = 5_000L
        private const val METRICS_PRIMING_DELAY_MS = 250L
        private const val RECONFIGURE_SETTLE_DELAY_MS = 200L

        // Long enough for a network change, and root mode's route fix-up, to settle before probing it.
        private const val IPV6_RECHECK_SETTLE_DELAY_MS = 1_500L
        private const val PING_POLL_INTERVAL_MS = 10_000L
        private const val ROOTLESS_TUN_NAME = "tun0"
        private const val TRANSPORT_LABEL_WIFI = "wifi"
        private const val TRANSPORT_LABEL_ETHERNET = "ethernet"
        private const val TRANSPORT_LABEL_CELLULAR = "cellular"

        fun connect(context: Context, serverConfig: ServerConfig) {
            val intent = Intent(context, XrayService::class.java).apply {
                action = ACTION_CONNECT
                putExtra(EXTRA_SERVER_CONFIG, Json.encodeToString(ServerConfig.serializer(), serverConfig))
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun autoConnect(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, XrayService::class.java).setAction(ACTION_AUTO_CONNECT),
            )
        }

        fun recoverAfterPackageReplacement(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, XrayService::class.java).setAction(ACTION_RECOVER_AFTER_PACKAGE_REPLACEMENT),
            )
        }

        fun switchServer(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, XrayService::class.java).setAction(ACTION_SWITCH_SERVER),
            )
        }

        fun disconnect(context: Context, force: Boolean = false) {
            context.startService(
                Intent(context, XrayService::class.java).setAction(
                    if (force) ACTION_FORCE_DISCONNECT else ACTION_DISCONNECT,
                ),
            )
        }

        fun reload(context: Context) {
            context.startService(
                Intent(context, XrayService::class.java).setAction(ACTION_RELOAD),
            )
        }

        fun reloadAppRouting(context: Context) {
            context.startService(
                Intent(context, XrayService::class.java).setAction(ACTION_RELOAD_APP_ROUTING),
            )
        }

        fun reloadXrayRouting(context: Context) {
            context.startService(
                Intent(context, XrayService::class.java).setAction(ACTION_RELOAD_XRAY_ROUTING),
            )
        }

        fun restoreStatus(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, XrayService::class.java).setAction(ACTION_RESTORE_STATUS),
            )
        }
    }
}

internal fun rootlessCaptivePortalBypassPackages(
    bypassCaptivePortal: Boolean,
    portalPackages: Set<String>,
    assignedPackages: Set<String>,
): Set<String> = if (bypassCaptivePortal) portalPackages - assignedPackages else emptySet()

internal fun shouldUseRootService(
    requested: Boolean,
    available: Boolean,
    alwaysOnVpn: Boolean,
): Boolean = requested && available && !alwaysOnVpn

private fun XrayRuntimeSettings.telemetryConnectionContext(alwaysOnVpn: Boolean) = TelemetryConnectionContext(
    mode = if (useRootService && !alwaysOnVpn) TelemetryServiceMode.Root else TelemetryServiceMode.Vpn,
    backend = rootConnectionBackend,
    alwaysOnVpn = alwaysOnVpn,
    allowIpv6 = allowIpv6,
    bypassLan = bypassLan,
)

internal fun activePingMethod(
    hasEditedRuntimeConfig: Boolean,
    proxyOutboundCount: Int?,
): PingMethod? = PingMethod.Httping.takeUnless { hasEditedRuntimeConfig || proxyOutboundCount != null }

internal fun effectiveTproxyIpv6(
    requested: Boolean,
    useRootService: Boolean,
    backend: RootConnectionBackend,
    compatibility: TproxyCompatibility,
): Boolean = requested &&
    !(
        useRootService &&
            backend == RootConnectionBackend.Tproxy &&
            compatibility is TproxyCompatibility.Supported &&
            !compatibility.ipv6
        )

/**
 * Whether a root-managed runtime may still be installed and has to be cleaned before connecting.
 *
 * An unreadable state file may describe a live root runtime, so it is not mistaken for a clean
 * slate. Only root could have installed one, though: without root there is nothing to clean, and
 * a cleanup that can never succeed would block every connection attempt.
 */
internal suspend fun mayHaveRootRuntime(
    rootModeConfigured: Boolean,
    persistedState: XrayStateReadResult,
    isRootShellAvailable: suspend () -> Boolean,
): Boolean = when {
    rootModeConfigured -> true
    persistedState is XrayStateReadResult.Present -> persistedState.state.physicalInterface != VPN_SERVICE_INTERFACE_LABEL
    persistedState is XrayStateReadResult.Unreadable -> isRootShellAvailable()
    else -> false
}

internal fun shouldCleanRecordedRootRuntime(state: XrayState?, connectIfMissing: Boolean): Boolean = connectIfMissing && state != null && state.physicalInterface != VPN_SERVICE_INTERFACE_LABEL

internal fun shouldVerifyRootRoute(
    passiveHealthMonitoringEnabled: Boolean,
    networkChanged: Boolean,
    networkCallbacksAvailable: Boolean,
): Boolean = passiveHealthMonitoringEnabled || networkChanged || !networkCallbacksAvailable

internal fun selectRestoredPhysicalRoute(
    state: XrayState,
    fallback: TunManager.PhysicalRoute?,
): TunManager.PhysicalRoute? {
    val persistedInterface = state.physicalInterface?.takeIf { it.isNotBlank() } ?: return fallback
    return TunManager.PhysicalRoute(
        dev = persistedInterface,
        gateway = state.physicalGateway,
        table = state.physicalTable,
    )
}

internal fun shouldPauseForMissingNetwork(
    hasPhysicalNetwork: Boolean,
    hasPhysicalRoute: Boolean,
): Boolean = !hasPhysicalNetwork || !hasPhysicalRoute

internal fun shouldRetryWaitingNetworkMatch(
    attempt: Int,
    androidInterfaceName: String?,
    routeDevice: String,
): Boolean = attempt < NETWORK_RETARGET_MATCH_ATTEMPTS &&
    androidInterfaceName != null &&
    routeDevice != androidInterfaceName

private const val NETWORK_RETARGET_MATCH_ATTEMPTS = 3

/**
 * Reports whether this state describes a tunnel owned by a root-managed core, which survives the
 * service that started it.
 */
private fun ConnectionState.describesRootManagedTunnel(): Boolean = this is ConnectionState.Connected && physicalInterface != VPN_SERVICE_INTERFACE_LABEL
