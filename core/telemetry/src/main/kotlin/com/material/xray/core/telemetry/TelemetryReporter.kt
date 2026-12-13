package com.material.xray.core.telemetry

import com.material.xray.core.common.platform.MonotonicClock
import com.material.xray.core.common.platform.elapsedMillis
import com.material.xray.core.model.ConnectionProgress
import com.material.xray.core.model.ConnectionState
import com.material.xray.core.model.RootConnectionBackend
import com.material.xray.core.xray.CoreExit
import com.material.xray.core.xray.TproxyCompatibility
import org.koin.core.annotation.Singleton

enum class TelemetryServiceMode(val value: String) {
    Root("root"),
    Vpn("vpn"),
}

enum class ConnectionOutcome(val value: String) {
    Success("success"),
    Failure("failure"),
    Interrupted("interrupted"),
}

enum class ConnectionFailureStage(val value: String) {
    Preparation("preparation"),
    Cleanup("cleanup"),
    Configuration("configuration"),
    Core("core"),
    Tunnel("tunnel"),
    Routing("routing"),
    Api("api"),
    Unknown("unknown"),
}

enum class ConnectionFailureReason(val value: String) {
    ServerRoutingRefreshFailed("server_routing_refresh_failed"),
    RuntimeSettingsLoadFailed("runtime_settings_load_failed"),
    RootAccessUnavailable("root_access_unavailable"),
    VpnInterfaceSetupFailed("vpn_interface_setup_failed"),
    PreviousRuntimeCleanupFailed("previous_runtime_cleanup_failed"),
    TunInterfaceDetectionFailed("tun_interface_detection_failed"),
    RuntimeLogPreparationFailed("runtime_log_preparation_failed"),
    CertificateBundlePreparationFailed("certificate_bundle_preparation_failed"),
    TproxyGuardInstallFailed("tproxy_guard_install_failed"),
    CoreBinarySetupFailed("core_binary_setup_failed"),
    RoutingDataSetupFailed("routing_data_setup_failed"),
    PhysicalRouteDetectionFailed("physical_route_detection_failed"),
    ServerResolutionFailed("server_resolution_failed"),
    AppRoutingPlanFailed("app_routing_plan_failed"),
    ApiClientSetupFailed("api_client_setup_failed"),
    ConfigGenerationFailed("config_generation_failed"),
    ConfigWriteFailed("config_write_failed"),
    CoreLaunchFailed("core_launch_failed"),
    TunSetupFailed("tun_setup_failed"),
    TproxyActivationFailed("tproxy_activation_failed"),
    ApiReadinessFailed("api_readiness_failed"),
    TproxyVerificationFailed("tproxy_verification_failed"),
    TproxyGuardRemovalFailed("tproxy_guard_removal_failed"),
    RootRoutingFailed("root_routing_failed"),
    Unknown("unknown"),
}

enum class ConnectionTelemetryStep(
    val value: String,
    internal val failureStage: ConnectionFailureStage,
    internal val failureReason: ConnectionFailureReason,
) {
    RefreshServerRouting(
        "routing.server.refresh",
        ConnectionFailureStage.Preparation,
        ConnectionFailureReason.ServerRoutingRefreshFailed,
    ),
    LoadRuntimeSettings(
        "runtime.settings.load",
        ConnectionFailureStage.Preparation,
        ConnectionFailureReason.RuntimeSettingsLoadFailed,
    ),
    RootAccess("root.access", ConnectionFailureStage.Preparation, ConnectionFailureReason.RootAccessUnavailable),
    VpnInterface("vpn.interface.establish", ConnectionFailureStage.Tunnel, ConnectionFailureReason.VpnInterfaceSetupFailed),
    CleanupPreviousRuntime(
        "runtime.cleanup",
        ConnectionFailureStage.Cleanup,
        ConnectionFailureReason.PreviousRuntimeCleanupFailed,
    ),
    DetectTunInterface(
        "tun.interface.detect",
        ConnectionFailureStage.Tunnel,
        ConnectionFailureReason.TunInterfaceDetectionFailed,
    ),
    PrepareLog(
        "runtime.log.prepare",
        ConnectionFailureStage.Preparation,
        ConnectionFailureReason.RuntimeLogPreparationFailed,
    ),
    PrepareCertificateBundle(
        "runtime.certificates.prepare",
        ConnectionFailureStage.Preparation,
        ConnectionFailureReason.CertificateBundlePreparationFailed,
    ),
    InstallTproxyGuard(
        "tproxy.guard.install",
        ConnectionFailureStage.Routing,
        ConnectionFailureReason.TproxyGuardInstallFailed,
    ),
    PrepareCoreBinary("core.binary.prepare", ConnectionFailureStage.Core, ConnectionFailureReason.CoreBinarySetupFailed),
    PrepareRoutingData(
        "routing.data.prepare",
        ConnectionFailureStage.Preparation,
        ConnectionFailureReason.RoutingDataSetupFailed,
    ),
    DetectPhysicalRoute(
        "network.route.detect",
        ConnectionFailureStage.Routing,
        ConnectionFailureReason.PhysicalRouteDetectionFailed,
    ),
    ResolveServer("server.resolve", ConnectionFailureStage.Preparation, ConnectionFailureReason.ServerResolutionFailed),
    BuildAppRouting("routing.app.plan", ConnectionFailureStage.Routing, ConnectionFailureReason.AppRoutingPlanFailed),
    CreateApiClients("api.clients.create", ConnectionFailureStage.Api, ConnectionFailureReason.ApiClientSetupFailed),
    GenerateConfig(
        "config.generate",
        ConnectionFailureStage.Configuration,
        ConnectionFailureReason.ConfigGenerationFailed,
    ),
    WriteConfig("config.write", ConnectionFailureStage.Configuration, ConnectionFailureReason.ConfigWriteFailed),
    LaunchCore("core.process.launch", ConnectionFailureStage.Core, ConnectionFailureReason.CoreLaunchFailed),
    ConfigureTun("tun.root.configure", ConnectionFailureStage.Tunnel, ConnectionFailureReason.TunSetupFailed),
    ActivateTproxy("tproxy.activate", ConnectionFailureStage.Routing, ConnectionFailureReason.TproxyActivationFailed),
    WaitForApi("api.ready", ConnectionFailureStage.Api, ConnectionFailureReason.ApiReadinessFailed),
    VerifyTproxy("tproxy.verify", ConnectionFailureStage.Routing, ConnectionFailureReason.TproxyVerificationFailed),
    RemoveTproxyGuard(
        "tproxy.guard.remove",
        ConnectionFailureStage.Cleanup,
        ConnectionFailureReason.TproxyGuardRemovalFailed,
    ),
    ApplyRootRouting("routing.root.apply", ConnectionFailureStage.Routing, ConnectionFailureReason.RootRoutingFailed),
}

enum class CoreRecoveryCause(val value: String) {
    ProcessExit("process_exit"),
    MemoryLimit("memory_limit"),
    TunnelUnavailable("tunnel_unavailable"),
    RuntimeModeChanged("runtime_mode_changed"),
}

private enum class TproxyCompatibilityResult(val value: String) {
    Supported("supported"),
    Unsupported("unsupported"),
}

fun interface TelemetrySpan {
    fun finish(succeeded: Boolean)
}

/**
 * Fixed, low-cardinality description of how a connection was requested. Everything in here is an
 * enum or a boolean so it can safely become a metric attribute, a scope tag, or breadcrumb data.
 */
data class TelemetryConnectionContext(
    val mode: TelemetryServiceMode,
    val backend: RootConnectionBackend,
    val alwaysOnVpn: Boolean,
    val allowIpv6: Boolean,
    val bypassLan: Boolean,
) {
    internal val metricAttributes: Map<String, Any> = mapOf(
        "service_mode" to mode.value,
        "root_backend" to if (mode == TelemetryServiceMode.Root) backend.persistedValue else "none",
    )

    internal val scopeTags: Map<String, String> = metricAttributes.mapValues { it.value.toString() } +
        mapOf(
            "always_on_vpn" to alwaysOnVpn.toString(),
            "allow_ipv6" to allowIpv6.toString(),
            "bypass_lan" to bypassLan.toString(),
        )
}

@Singleton
class TelemetryReporter(
    private val client: TelemetryClient,
    private val clock: MonotonicClock,
) {
    @Volatile private var enabled = client.isEnabled
    private val lastIssueAt = mutableMapOf<String, Long>()
    private var activeConnectionTrace: TelemetryTransaction? = null
    private var activeConnectionContext: TelemetryConnectionContext? = null
    private var activeConnectionAttemptCounted = false
    private var activeConnectionFailure: Pair<ConnectionFailureStage, ConnectionFailureReason>? = null
    private var connectionAttemptActive = false

    @Synchronized
    fun setEnabled(enable: Boolean) {
        if (enable == enabled) return
        if (!enable) {
            enabled = false
            activeConnectionTrace?.finish(TelemetryStatus.Cancelled)
            activeConnectionTrace = null
            activeConnectionContext = null
            activeConnectionAttemptCounted = false
            activeConnectionFailure = null
            connectionAttemptActive = false
            client.disable()
            lastIssueAt.clear()
            return
        }

        client.enable()
        enabled = true
    }

    @Synchronized
    fun recordConnectionAttempt(connection: TelemetryConnectionContext) {
        if (!enabled) return
        activeConnectionContext = connection
        activeConnectionAttemptCounted = false
        activeConnectionFailure = null
        connectionAttemptActive = true
        connection.scopeTags.forEach(client::setTag)
        addBreadcrumb("connection", "attempt", connection.metricAttributes)
        activeConnectionTrace?.finish(TelemetryStatus.Aborted)
        activeConnectionTrace = client.startTransaction("connection.setup", "connection").apply {
            connection.metricAttributes.forEach { (key, value) -> setTag(key, value.toString()) }
        }
    }

    @Synchronized
    fun recordConnectionCompletion(
        outcome: ConnectionOutcome,
        durationMillis: Long,
    ) {
        val connection = activeConnectionContext ?: return
        recordActiveConnectionAttempt()
        val attributes = connection.metricAttributes +
            ("outcome" to outcome.value) +
            failureAttributes(outcome)
        count("connection.completed", attributes)
        if (enabled) {
            client.distributionMillis("connection.duration", durationMillis, attributes)
            addBreadcrumb(
                "connection",
                outcome.value,
                mapOf("duration_ms" to durationMillis),
            )
            activeConnectionTrace?.finish(outcome.telemetryStatus())
            activeConnectionTrace = null
            activeConnectionContext = null
            activeConnectionAttemptCounted = false
            activeConnectionFailure = null
            connectionAttemptActive = false
        }
    }

    fun recordConnectionState(state: ConnectionState) {
        if (!enabled) return
        val value = state.telemetryValue()
        client.setTag("connection_state", value)
        client.setTag("core_running", (state is ConnectionState.Connected).toString())
        val data = if (state is ConnectionState.Error) mapOf("retryable" to state.retryable) else emptyMap()
        addBreadcrumb("connection.state", value, data)
    }

    fun recordTproxyCompatibility(result: TproxyCompatibility, cached: Boolean) {
        val attributes = when (result) {
            is TproxyCompatibility.Supported -> mapOf(
                "result" to TproxyCompatibilityResult.Supported.value,
                "reason" to "none",
                "ipv6_supported" to result.ipv6,
                "cached" to cached,
            )

            is TproxyCompatibility.Unsupported -> mapOf(
                "result" to TproxyCompatibilityResult.Unsupported.value,
                "reason" to result.reason.telemetryValue(),
                "ipv6_supported" to false,
                "cached" to cached,
            )

            TproxyCompatibility.Checking,
            TproxyCompatibility.Unknown,
            -> return
        }
        count("tproxy.compatibility.checked", attributes)
        addBreadcrumb("tproxy.compatibility", attributes.getValue("result").toString(), attributes)

        val malfunction = (result as? TproxyCompatibility.Unsupported).takeUnless { cached }
        if (malfunction?.reason?.isProbeMalfunction() != true) return
        val reason = malfunction.reason.telemetryValue()
        if (!shouldReportIssue("tproxy_compatibility_$reason")) return
        captureSafeMessage(
            message = "TPROXY compatibility probe malfunctioned",
            fingerprint = "tproxy-compatibility-$reason",
            tags = mapOf("reason" to reason) + malfunction.timedOutAt?.let { mapOf("timed_out_at" to it) }.orEmpty(),
        )
    }

    @Synchronized
    fun startConnectionStep(
        progress: ConnectionProgress,
        telemetryStep: ConnectionTelemetryStep?,
    ): TelemetrySpan? {
        if (!enabled) return null
        val step = telemetryStep?.value ?: progress.telemetryValue()
        val span = activeConnectionTrace?.startChild("connection.step", step) ?: return null
        return TelemetrySpan { succeeded ->
            addBreadcrumb("connection.step", step, mapOf("succeeded" to succeeded))
            span.finish(succeeded)
        }
    }

    @Synchronized
    fun recordConnectionStepFailure(step: ConnectionTelemetryStep) {
        if (!enabled || !connectionAttemptActive || activeConnectionFailure != null) return
        activeConnectionFailure = step.failureStage to step.failureReason
    }

    @Synchronized
    fun updateConnectionContext(
        connection: TelemetryConnectionContext,
        clearPriorFailure: Boolean = false,
    ) {
        if (!enabled || !connectionAttemptActive) return
        activeConnectionContext = connection
        if (clearPriorFailure) activeConnectionFailure = null
        connection.scopeTags.forEach(client::setTag)
        activeConnectionTrace?.let { trace ->
            connection.metricAttributes.forEach { (key, value) -> trace.setTag(key, value.toString()) }
        }
        recordActiveConnectionAttempt()
    }

    /** [exit] describes the core that stopped, when [cause] is [CoreRecoveryCause.ProcessExit]. */
    fun recordCoreRecovery(cause: CoreRecoveryCause, succeeded: Boolean, exit: CoreExit? = null) {
        val attributes = mapOf("cause" to cause.value, "succeeded" to succeeded)
        count("core.recovery", attributes)
        addBreadcrumb("core.recovery", cause.value, mapOf("succeeded" to succeeded))
        if (cause != CoreRecoveryCause.ProcessExit) return
        // OEM killers and lmkd SIGKILL the core externally; skip filing an issue when recovery succeeded.
        if (succeeded && exit?.isExternalSigkill() == true) return
        val category = exit?.issueCategory() ?: CoreExit.Status.Unknown.telemetryValue()
        if (!shouldReportIssue("core_exit_$category")) return
        val exitTags = exit?.let {
            mapOf("exit_status" to it.status.telemetryValue(), "log_marker" to it.logMarker.telemetryValue())
        }.orEmpty()
        captureSafeMessage(
            message = exit?.issueMessage() ?: DEFAULT_CORE_EXIT_MESSAGE,
            fingerprint = "core-exit-$category",
            tags = mapOf("cause" to cause.value, "recovery_succeeded" to succeeded.toString()) + exitTags,
        )
    }

    fun recordUnexpectedCommandFailure(error: Throwable) {
        if (!enabled || !shouldReportIssue("unexpected_command_failure")) return
        client.captureException(
            error = error,
            fingerprint = listOf("unexpected-connection-command", error.javaClass.name),
            tags = mapOf("failure_category" to "unexpected_connection_command"),
        )
    }

    private fun count(name: String, attributes: Map<String, Any>) {
        if (!enabled) return
        client.count(name, attributes)
    }

    private fun recordActiveConnectionAttempt() {
        if (activeConnectionAttemptCounted) return
        val connection = activeConnectionContext ?: return
        count("connection.attempted", connection.metricAttributes)
        activeConnectionAttemptCounted = true
    }

    private fun addBreadcrumb(category: String, message: String, data: Map<String, Any>) {
        if (!enabled) return
        client.addBreadcrumb(category, message, data)
    }

    private fun CoreExit.isExternalSigkill(): Boolean = status == CoreExit.Status.Signaled(SIGKILL) && logMarker == CoreExit.LogMarker.None

    private fun CoreExit.issueCategory(): String = when (logMarker) {
        CoreExit.LogMarker.GoPanic,
        CoreExit.LogMarker.GoOutOfMemory,
        CoreExit.LogMarker.GoFatalError,
        -> logMarker.telemetryValue()

        CoreExit.LogMarker.None -> status.telemetryValue()
    }

    private fun CoreExit.issueMessage(): String = when (logMarker) {
        CoreExit.LogMarker.GoPanic -> "Xray core panicked"
        CoreExit.LogMarker.GoOutOfMemory -> "Xray core ran out of memory"
        CoreExit.LogMarker.GoFatalError -> "Xray core hit a Go fatal error"
        CoreExit.LogMarker.None -> status.issueMessage()
    }

    private fun CoreExit.Status.issueMessage(): String = when (this) {
        is CoreExit.Status.Exited -> "Xray core exited with code $code"
        is CoreExit.Status.Signaled -> "Xray core terminated by signal $signal"
        CoreExit.Status.Unknown -> DEFAULT_CORE_EXIT_MESSAGE
    }

    private fun CoreExit.Status.telemetryValue(): String = when (this) {
        is CoreExit.Status.Exited -> "exit_$code"
        is CoreExit.Status.Signaled -> "signal_$signal"
        CoreExit.Status.Unknown -> "unknown"
    }

    private fun CoreExit.LogMarker.telemetryValue(): String = when (this) {
        CoreExit.LogMarker.GoPanic -> "go_panic"
        CoreExit.LogMarker.GoOutOfMemory -> "go_out_of_memory"
        CoreExit.LogMarker.GoFatalError -> "go_fatal_error"
        CoreExit.LogMarker.None -> "none"
    }

    private fun captureSafeMessage(message: String, fingerprint: String, tags: Map<String, String>) {
        if (!enabled) return
        client.captureMessage(message, fingerprint, tags)
    }

    @Synchronized
    private fun shouldReportIssue(key: String): Boolean {
        if (!enabled) return false
        val now = clock.elapsedMillis()
        val previous = lastIssueAt[key]
        if (previous != null && now - previous < ISSUE_REPORT_INTERVAL_MS) return false
        lastIssueAt[key] = now
        return true
    }

    private fun ConnectionState.telemetryValue(): String = when (this) {
        ConnectionState.Disconnected -> "disconnected"
        ConnectionState.Connecting -> "connecting"
        ConnectionState.ApplyingRoutingChanges -> "applying_routing_changes"
        ConnectionState.UpdatingRoutingData -> "updating_routing_data"
        is ConnectionState.RestartRequired -> "restart_required"
        is ConnectionState.InterfaceBusy -> "interface_busy"
        is ConnectionState.Connected -> "connected"
        is ConnectionState.WaitingForNetwork -> "waiting_for_network"
        ConnectionState.Disconnecting -> "disconnecting"
        is ConnectionState.Error -> "error"
    }

    private fun ConnectionOutcome.telemetryStatus(): TelemetryStatus = when (this) {
        ConnectionOutcome.Success -> TelemetryStatus.Ok
        ConnectionOutcome.Failure -> TelemetryStatus.InternalError
        ConnectionOutcome.Interrupted -> TelemetryStatus.Aborted
    }

    private fun failureAttributes(outcome: ConnectionOutcome): Map<String, Any> {
        if (outcome != ConnectionOutcome.Failure) return emptyMap()
        val (stage, reason) = activeConnectionFailure
            ?: (ConnectionFailureStage.Unknown to ConnectionFailureReason.Unknown)
        return mapOf(
            "failure_stage" to stage.value,
            "failure_reason" to reason.value,
        )
    }

    private fun ConnectionProgress.telemetryValue(): String = when (this) {
        ConnectionProgress.PreparingRuntime -> "preparing_runtime"
        ConnectionProgress.PreparingCore -> "preparing_core"
        ConnectionProgress.UpdatingRoutingData -> "updating_routing_data"
        ConnectionProgress.ResolvingEntryServer -> "resolving_entry_server"
        ConnectionProgress.GeneratingConfiguration -> "generating_configuration"
        ConnectionProgress.StartingCore -> "starting_core"
        ConnectionProgress.ConfiguringTunnel -> "configuring_tunnel"
        ConnectionProgress.ConfiguringRouting -> "configuring_routing"
        ConnectionProgress.WaitingForCore -> "waiting_for_core"
        ConnectionProgress.StoppingCore -> "stopping_core"
        ConnectionProgress.CleaningRuntime -> "cleaning_runtime"
        ConnectionProgress.InspectingSavedRuntime -> "inspecting_saved_runtime"
        ConnectionProgress.VerifyingRuntime -> "verifying_runtime"
        ConnectionProgress.RestoringControlApi -> "restoring_control_api"
        ConnectionProgress.UpdatingNetworkRoute -> "updating_network_route"
        ConnectionProgress.UpdatingAppRouting -> "updating_app_routing"
    }

    private fun TproxyCompatibility.Reason.isProbeMalfunction(): Boolean = when (this) {
        TproxyCompatibility.Reason.ProbeCleanupFailed,
        TproxyCompatibility.Reason.CommandTimedOut,
        -> true

        else -> false
    }

    private fun TproxyCompatibility.Reason.telemetryValue(): String = when (this) {
        TproxyCompatibility.Reason.RootUnavailable -> "root_unavailable"
        TproxyCompatibility.Reason.InitNetworkNamespaceUnavailable -> "init_network_namespace_unavailable"
        TproxyCompatibility.Reason.IptablesMangleUnavailable -> "iptables_mangle_unavailable"
        TproxyCompatibility.Reason.ProcessGroupUnavailable -> "process_group_unavailable"
        TproxyCompatibility.Reason.OwnerMatchUnavailable -> "owner_match_unavailable"
        TproxyCompatibility.Reason.MarkTargetUnavailable -> "mark_target_unavailable"
        TproxyCompatibility.Reason.TproxyIpv4Unavailable -> "tproxy_ipv4_unavailable"
        TproxyCompatibility.Reason.Ipv6BlockingUnavailable -> "ipv6_blocking_unavailable"
        TproxyCompatibility.Reason.ListenerInspectionUnavailable -> "listener_inspection_unavailable"
        TproxyCompatibility.Reason.PolicyRoutingUnavailable -> "policy_routing_unavailable"
        TproxyCompatibility.Reason.RouteTableConflict -> "route_table_conflict"
        TproxyCompatibility.Reason.TproxyIpv6Unavailable -> "tproxy_ipv6_unavailable"
        TproxyCompatibility.Reason.MarkNamespaceConflict -> "mark_namespace_conflict"
        TproxyCompatibility.Reason.ProbeCleanupFailed -> "probe_cleanup_failed"
        TproxyCompatibility.Reason.CommandTimedOut -> "command_timed_out"
    }

    private companion object {
        const val ISSUE_REPORT_INTERVAL_MS = 15 * 60 * 1_000L
        const val SIGKILL = 9
        const val DEFAULT_CORE_EXIT_MESSAGE = "Xray core exited unexpectedly"
    }
}
