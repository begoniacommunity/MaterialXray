package com.material.xray.core.telemetry

import com.material.xray.core.model.ConnectionProgress
import com.material.xray.core.model.RootConnectionBackend
import com.material.xray.core.xray.CoreExit
import com.material.xray.core.xray.TproxyCompatibility
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TelemetryReporterTest {
    @Test
    fun `disabled reporter emits nothing`() {
        val client = FakeTelemetryClient()
        val reporter = TelemetryReporter(client) { 0 }

        reporter.recordConnectionAttempt(connection())
        reporter.recordConnectionCompletion(
            outcome = ConnectionOutcome.Success,
            durationMillis = 25,
        )

        assertTrue(client.metrics.isEmpty())
        assertTrue(client.distributions.isEmpty())
        assertTrue(client.breadcrumbs.isEmpty())
    }

    @Test
    fun `opt out closes client and stops telemetry`() {
        val client = FakeTelemetryClient()
        val reporter = TelemetryReporter(client) { 0 }
        reporter.setEnabled(true)
        reporter.recordConnectionAttempt(connection())

        reporter.setEnabled(false)
        val emittedBeforeDisabledCall = client.metrics.size
        reporter.recordConnectionAttempt(connection())

        assertEquals(1, client.enableCount)
        assertEquals(1, client.disableCount)
        assertEquals(emittedBeforeDisabledCall, client.metrics.size)
        assertEquals(TelemetryStatus.Cancelled, client.transactions.single().finishedWith)
    }

    @Test
    fun `reporter adopts an early initialized client`() {
        val client = FakeTelemetryClient(initiallyEnabled = true)
        val reporter = TelemetryReporter(client) { 0 }

        reporter.recordConnectionAttempt(connection())
        reporter.setEnabled(false)

        assertEquals(0, client.enableCount)
        assertEquals(1, client.disableCount)
        assertEquals(1, client.transactions.size)
        assertEquals(TelemetryStatus.Cancelled, client.transactions.single().finishedWith)
    }

    @Test
    fun `connection completion records one exhaustive outcome`() {
        val client = FakeTelemetryClient()
        val reporter = TelemetryReporter(client) { 0 }.apply { setEnabled(true) }

        reporter.recordConnectionAttempt(connection())
        reporter.recordConnectionCompletion(
            outcome = ConnectionOutcome.Failure,
            durationMillis = 25,
        )

        assertEquals(
            listOf(
                RecordedMetric(
                    name = "connection.attempted",
                    attributes = mapOf("service_mode" to "root", "root_backend" to "tproxy"),
                ),
                RecordedMetric(
                    name = "connection.completed",
                    attributes = mapOf(
                        "service_mode" to "root",
                        "root_backend" to "tproxy",
                        "outcome" to "failure",
                        "failure_stage" to "unknown",
                        "failure_reason" to "unknown",
                    ),
                ),
            ),
            client.metrics,
        )
        assertEquals(
            RecordedDistribution(
                name = "connection.duration",
                value = 25,
                attributes = mapOf(
                    "service_mode" to "root",
                    "root_backend" to "tproxy",
                    "outcome" to "failure",
                    "failure_stage" to "unknown",
                    "failure_reason" to "unknown",
                ),
            ),
            client.distributions.single(),
        )
        assertEquals(TelemetryStatus.InternalError, client.transactions.single().finishedWith)
    }

    @Test
    fun `interrupted connection is counted and timed`() {
        val client = FakeTelemetryClient()
        val reporter = TelemetryReporter(client) { 0 }.apply { setEnabled(true) }

        reporter.recordConnectionAttempt(connection())
        reporter.recordConnectionCompletion(
            outcome = ConnectionOutcome.Interrupted,
            durationMillis = 40,
        )

        assertEquals("interrupted", client.metrics.last().attributes["outcome"])
        assertEquals("interrupted", client.distributions.single().attributes["outcome"])
        assertEquals(TelemetryStatus.Aborted, client.transactions.single().finishedWith)
    }

    @Test
    fun `specific connection step uses stable trace id`() {
        val client = FakeTelemetryClient()
        val reporter = TelemetryReporter(client) { 0 }.apply { setEnabled(true) }
        reporter.recordConnectionAttempt(connection())

        reporter.startConnectionStep(
            ConnectionProgress.ConfiguringRouting,
            ConnectionTelemetryStep.ActivateTproxy,
        )

        assertEquals(
            RecordedChildSpan("connection.step", "tproxy.activate"),
            client.transactions.single().children.single(),
        )
    }

    @Test
    fun `connection failure uses first specific step classification`() {
        val client = FakeTelemetryClient()
        val reporter = TelemetryReporter(client) { 0 }.apply { setEnabled(true) }
        reporter.recordConnectionAttempt(connection())

        reporter.recordConnectionStepFailure(ConnectionTelemetryStep.ActivateTproxy)
        reporter.recordConnectionStepFailure(ConnectionTelemetryStep.WaitForApi)
        reporter.recordConnectionCompletion(ConnectionOutcome.Failure, 50)

        assertEquals(
            mapOf(
                "service_mode" to "root",
                "root_backend" to "tproxy",
                "outcome" to "failure",
                "failure_stage" to "routing",
                "failure_reason" to "tproxy_activation_failed",
            ),
            client.metrics.last().attributes,
        )
    }

    @Test
    fun `root fallback records effective VPN context and clears handled failure`() {
        val client = FakeTelemetryClient()
        val reporter = TelemetryReporter(client) { 0 }.apply { setEnabled(true) }
        reporter.recordConnectionAttempt(connection())
        reporter.recordConnectionStepFailure(ConnectionTelemetryStep.RootAccess)

        reporter.updateConnectionContext(
            connection(
                mode = TelemetryServiceMode.Vpn,
                backend = RootConnectionBackend.Tun,
            ),
            clearPriorFailure = true,
        )
        reporter.recordConnectionStepFailure(ConnectionTelemetryStep.VpnInterface)
        reporter.recordConnectionCompletion(ConnectionOutcome.Failure, 50)

        assertEquals(
            mapOf("service_mode" to "vpn", "root_backend" to "none"),
            client.metrics.first().attributes,
        )
        assertEquals("vpn_interface_setup_failed", client.metrics.last().attributes["failure_reason"])
    }

    @Test
    fun `TPROXY compatibility uses fixed low cardinality attributes`() {
        val client = FakeTelemetryClient()
        val reporter = TelemetryReporter(client) { 0 }.apply { setEnabled(true) }

        reporter.recordTproxyCompatibility(
            TproxyCompatibility.Unsupported(
                reason = TproxyCompatibility.Reason.OwnerMatchUnavailable,
                details = "secret shell output",
            ),
            cached = true,
        )

        assertEquals(
            RecordedMetric(
                name = "tproxy.compatibility.checked",
                attributes = mapOf(
                    "result" to "unsupported",
                    "reason" to "owner_match_unavailable",
                    "ipv6_supported" to false,
                    "cached" to true,
                ),
            ),
            client.metrics.single(),
        )
        assertTrue(client.messages.isEmpty())
    }

    @Test
    fun `fresh probe malfunctions create a fixed issue without raw output`() {
        val client = FakeTelemetryClient()
        val reporter = TelemetryReporter(client) { 0 }.apply { setEnabled(true) }

        reporter.recordTproxyCompatibility(
            TproxyCompatibility.Unsupported(
                reason = TproxyCompatibility.Reason.CommandTimedOut,
                details = "secret shell output",
            ),
            cached = false,
        )

        assertEquals(
            RecordedMessage(
                message = "TPROXY compatibility probe malfunctioned",
                fingerprint = "tproxy-compatibility-command_timed_out",
                tags = mapOf("reason" to "command_timed_out"),
            ),
            client.messages.single(),
        )
    }

    @Test
    fun `probe timeouts report where the probe stopped`() {
        val client = FakeTelemetryClient()
        val reporter = TelemetryReporter(client) { 0 }.apply { setEnabled(true) }

        reporter.recordTproxyCompatibility(
            TproxyCompatibility.Unsupported(TproxyCompatibility.Reason.CommandTimedOut, timedOutAt = "ipv4:gid"),
            cached = false,
        )

        assertEquals(mapOf("reason" to "command_timed_out", "timed_out_at" to "ipv4:gid"), client.messages.single().tags)
    }

    @Test
    fun `Go runtime core exits get distinct fingerprints messages and independent throttling`() {
        val client = FakeTelemetryClient()
        var nowMs = 0L
        val reporter = TelemetryReporter(client) { nowMs * 1_000_000L }.apply { setEnabled(true) }

        reporter.recordCoreRecovery(
            CoreRecoveryCause.ProcessExit,
            succeeded = true,
            exit = CoreExit(CoreExit.Status.Exited(2), CoreExit.LogMarker.GoPanic),
        )
        nowMs = 1_000L
        // A second panic within the throttle window is suppressed even if the exit status differs.
        reporter.recordCoreRecovery(
            CoreRecoveryCause.ProcessExit,
            succeeded = true,
            exit = CoreExit(CoreExit.Status.Unknown, CoreExit.LogMarker.GoPanic),
        )
        nowMs = 2_000L
        // A SIGKILL that also logged a Go OOM is still reported under the OOM category.
        reporter.recordCoreRecovery(
            CoreRecoveryCause.ProcessExit,
            succeeded = true,
            exit = CoreExit(CoreExit.Status.Signaled(9), CoreExit.LogMarker.GoOutOfMemory),
        )
        nowMs = 3_000L
        reporter.recordCoreRecovery(
            CoreRecoveryCause.ProcessExit,
            succeeded = true,
            exit = CoreExit(CoreExit.Status.Exited(2), CoreExit.LogMarker.GoFatalError),
        )
        nowMs = 15 * 60 * 1_000L
        reporter.recordCoreRecovery(
            CoreRecoveryCause.ProcessExit,
            succeeded = true,
            exit = CoreExit(CoreExit.Status.Exited(2), CoreExit.LogMarker.GoPanic),
        )

        assertEquals(5, client.metrics.size)
        assertEquals(5, client.breadcrumbs.size)
        assertEquals(
            listOf(
                RecordedMessage(
                    message = "Xray core panicked",
                    fingerprint = "core-exit-go_panic",
                    tags = mapOf(
                        "cause" to "process_exit",
                        "recovery_succeeded" to "true",
                        "exit_status" to "exit_2",
                        "log_marker" to "go_panic",
                    ),
                ),
                RecordedMessage(
                    message = "Xray core ran out of memory",
                    fingerprint = "core-exit-go_out_of_memory",
                    tags = mapOf(
                        "cause" to "process_exit",
                        "recovery_succeeded" to "true",
                        "exit_status" to "signal_9",
                        "log_marker" to "go_out_of_memory",
                    ),
                ),
                RecordedMessage(
                    message = "Xray core hit a Go fatal error",
                    fingerprint = "core-exit-go_fatal_error",
                    tags = mapOf(
                        "cause" to "process_exit",
                        "recovery_succeeded" to "true",
                        "exit_status" to "exit_2",
                        "log_marker" to "go_fatal_error",
                    ),
                ),
                RecordedMessage(
                    message = "Xray core panicked",
                    fingerprint = "core-exit-go_panic",
                    tags = mapOf(
                        "cause" to "process_exit",
                        "recovery_succeeded" to "true",
                        "exit_status" to "exit_2",
                        "log_marker" to "go_panic",
                    ),
                ),
            ),
            client.messages,
        )
    }

    @Test
    fun `core exits without a Go log marker are classified by exit status`() {
        val client = FakeTelemetryClient()
        val reporter = TelemetryReporter(client) { 0 }.apply { setEnabled(true) }

        reporter.recordCoreRecovery(
            CoreRecoveryCause.ProcessExit,
            succeeded = true,
            exit = CoreExit(CoreExit.Status.Exited(1), CoreExit.LogMarker.None),
        )
        reporter.recordCoreRecovery(
            CoreRecoveryCause.ProcessExit,
            succeeded = true,
            exit = CoreExit(CoreExit.Status.Signaled(11), CoreExit.LogMarker.None),
        )
        reporter.recordCoreRecovery(
            CoreRecoveryCause.ProcessExit,
            succeeded = true,
            exit = CoreExit(CoreExit.Status.Unknown, CoreExit.LogMarker.None),
        )

        assertEquals(
            listOf(
                RecordedMessage(
                    message = "Xray core exited with code 1",
                    fingerprint = "core-exit-exit_1",
                    tags = mapOf(
                        "cause" to "process_exit",
                        "recovery_succeeded" to "true",
                        "exit_status" to "exit_1",
                        "log_marker" to "none",
                    ),
                ),
                RecordedMessage(
                    message = "Xray core terminated by signal 11",
                    fingerprint = "core-exit-signal_11",
                    tags = mapOf(
                        "cause" to "process_exit",
                        "recovery_succeeded" to "true",
                        "exit_status" to "signal_11",
                        "log_marker" to "none",
                    ),
                ),
                RecordedMessage(
                    message = "Xray core exited unexpectedly",
                    fingerprint = "core-exit-unknown",
                    tags = mapOf(
                        "cause" to "process_exit",
                        "recovery_succeeded" to "true",
                        "exit_status" to "unknown",
                        "log_marker" to "none",
                    ),
                ),
            ),
            client.messages,
        )
    }

    @Test
    fun `recovered external SIGKILL skips Sentry issue while keeping recovery telemetry`() {
        val client = FakeTelemetryClient()
        val reporter = TelemetryReporter(client) { 0 }.apply { setEnabled(true) }

        reporter.recordCoreRecovery(
            CoreRecoveryCause.ProcessExit,
            succeeded = true,
            exit = CoreExit(CoreExit.Status.Signaled(9), CoreExit.LogMarker.None),
        )

        assertTrue(client.messages.isEmpty())
        assertEquals(
            RecordedMetric("core.recovery", mapOf("cause" to "process_exit", "succeeded" to true)),
            client.metrics.single(),
        )
        assertEquals(
            RecordedBreadcrumb("core.recovery", "process_exit", mapOf("succeeded" to true)),
            client.breadcrumbs.single(),
        )
    }

    @Test
    fun `failed recovery after external SIGKILL is still reported`() {
        val client = FakeTelemetryClient()
        val reporter = TelemetryReporter(client) { 0 }.apply { setEnabled(true) }

        // A recovered external SIGKILL must not consume the throttle window for a failed recovery.
        reporter.recordCoreRecovery(
            CoreRecoveryCause.ProcessExit,
            succeeded = true,
            exit = CoreExit(CoreExit.Status.Signaled(9), CoreExit.LogMarker.None),
        )
        reporter.recordCoreRecovery(
            CoreRecoveryCause.ProcessExit,
            succeeded = false,
            exit = CoreExit(CoreExit.Status.Signaled(9), CoreExit.LogMarker.None),
        )

        assertEquals(
            RecordedMessage(
                message = "Xray core terminated by signal 9",
                fingerprint = "core-exit-signal_9",
                tags = mapOf(
                    "cause" to "process_exit",
                    "recovery_succeeded" to "false",
                    "exit_status" to "signal_9",
                    "log_marker" to "none",
                ),
            ),
            client.messages.single(),
        )
    }

    @Test
    fun `core exit without exit details falls back to unknown category`() {
        val client = FakeTelemetryClient()
        val reporter = TelemetryReporter(client) { 0 }.apply { setEnabled(true) }

        reporter.recordCoreRecovery(CoreRecoveryCause.ProcessExit, succeeded = true)
        reporter.recordCoreRecovery(
            CoreRecoveryCause.ProcessExit,
            succeeded = true,
            exit = CoreExit(CoreExit.Status.Unknown, CoreExit.LogMarker.None),
        )

        assertEquals(
            RecordedMessage(
                message = "Xray core exited unexpectedly",
                fingerprint = "core-exit-unknown",
                tags = mapOf(
                    "cause" to "process_exit",
                    "recovery_succeeded" to "true",
                ),
            ),
            client.messages.single(),
        )
    }

    private fun connection(
        mode: TelemetryServiceMode = TelemetryServiceMode.Root,
        backend: RootConnectionBackend = RootConnectionBackend.Tproxy,
    ) = TelemetryConnectionContext(
        mode = mode,
        backend = backend,
        alwaysOnVpn = false,
        allowIpv6 = true,
        bypassLan = true,
    )
}

private data class RecordedMetric(
    val name: String,
    val attributes: Map<String, Any>,
)

private data class RecordedDistribution(
    val name: String,
    val value: Long,
    val attributes: Map<String, Any>,
)

private data class RecordedBreadcrumb(
    val category: String,
    val message: String,
    val data: Map<String, Any>,
)

private data class RecordedMessage(
    val message: String,
    val fingerprint: String,
    val tags: Map<String, String>,
)

private data class RecordedChildSpan(
    val operation: String,
    val description: String,
)

private class FakeTelemetryClient(initiallyEnabled: Boolean = false) : TelemetryClient {
    override var isEnabled = initiallyEnabled
        private set
    var enableCount = 0
    var disableCount = 0
    val metrics = mutableListOf<RecordedMetric>()
    val distributions = mutableListOf<RecordedDistribution>()
    val breadcrumbs = mutableListOf<RecordedBreadcrumb>()
    val transactions = mutableListOf<FakeTelemetryTransaction>()
    val messages = mutableListOf<RecordedMessage>()

    override fun enable() {
        enableCount++
        isEnabled = true
    }

    override fun disable() {
        disableCount++
        isEnabled = false
    }

    override fun setTag(key: String, value: String) = Unit

    override fun count(name: String, attributes: Map<String, Any>) {
        metrics += RecordedMetric(name, attributes)
    }

    override fun distributionMillis(name: String, value: Long, attributes: Map<String, Any>) {
        distributions += RecordedDistribution(name, value, attributes)
    }

    override fun addBreadcrumb(category: String, message: String, data: Map<String, Any>) {
        breadcrumbs += RecordedBreadcrumb(category, message, data)
    }

    override fun startTransaction(name: String, operation: String): TelemetryTransaction = FakeTelemetryTransaction().also(transactions::add)

    override fun captureException(error: Throwable, fingerprint: List<String>, tags: Map<String, String>) = Unit

    override fun captureMessage(message: String, fingerprint: String, tags: Map<String, String>) {
        messages += RecordedMessage(message, fingerprint, tags)
    }
}

private class FakeTelemetryTransaction : TelemetryTransaction {
    var finishedWith: TelemetryStatus? = null
    val children = mutableListOf<RecordedChildSpan>()

    override fun setTag(key: String, value: String) = Unit

    override fun startChild(operation: String, description: String): TelemetrySpan {
        children += RecordedChildSpan(operation, description)
        return TelemetrySpan {}
    }

    override fun finish(status: TelemetryStatus) {
        finishedWith = status
    }
}
