package com.material.xray.core.connection

import com.material.xray.core.common.connection.ConnectionStateCoordinator
import com.material.xray.core.common.log.LogBuffer
import com.material.xray.core.common.log.LogSource
import com.material.xray.core.model.ConnectionState
import com.material.xray.core.model.XrayRuntimeSettings
import com.material.xray.core.telemetry.CoreRecoveryCause
import com.material.xray.core.xray.XraySysStats
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class XrayHealthWatchdogConfig(
    val processIntervalMs: Long,
    val tproxyCheckIntervalMs: Long,
    val memoryCheckIntervalMs: Long,
    val apiProbeIntervalMs: Long,
    val snapshotIntervalMs: Long,
    val tunnelFailureThreshold: Int,
    val apiFailureThreshold: Int,
    val checkFailureLogThreshold: Int,
)

interface XrayHealthProbe {
    suspend fun isProcessAlive(pid: Int): Boolean
    suspend fun readCrashReason(): String
    suspend fun readProcessResidentMemoryMb(pid: Int): Long?
    suspend fun readXraySysStats(): XraySysStats?
}

class XrayHealthWatchdog(
    private val scope: CoroutineScope,
    private val stateCoordinator: ConnectionStateCoordinator,
    private val healthProbe: XrayHealthProbe,
    private val log: LogBuffer,
    private val config: XrayHealthWatchdogConfig,
    private val passiveMonitoringEnabled: () -> Boolean,
    private val memoryRestartThresholdMiB: () -> Int,
    private val elapsedRealtime: () -> Long,
    private val tunnelAvailable: suspend (ConnectionState.Connected) -> Boolean,
    private val runtimeModeRecoveryReason: suspend () -> String?,
    private val scheduleNetworkSafetyCheck: suspend () -> Unit,
    private val recover: (cause: CoreRecoveryCause, reason: String, watchedPid: Int, pidToKill: Int?) -> Boolean,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Stretches every interval, so the checks run less often while nobody is looking at the phone. */
    private val intervalScale: () -> Long = { 1L },
) {
    private var processJob: Job? = null
    private var apiJob: Job? = null
    private var generation = 0L

    @Volatile private var currentSession: HealthWatchdogSession? = null

    @Synchronized
    fun start(state: ConnectionState.Connected): Boolean {
        val allJobsActive = processJob?.isActive == true &&
            (!passiveMonitoringEnabled() || apiJob?.isActive == true)
        if (currentSession?.pid == state.corePid && allJobsActive) return false

        startSession(state.corePid)
        return true
    }

    /** Restarts the timers, so a shorter [intervalScale] applies now rather than after the wait in progress. */
    @Synchronized
    fun reschedule() {
        currentSession?.let { startSession(it.pid) }
    }

    private fun startSession(pid: Int) {
        cancelJobs()
        val session = HealthWatchdogSession(++generation, pid)
        currentSession = session
        startProcessHealth(session)
        if (passiveMonitoringEnabled()) startApiHealth(session)
    }

    @Synchronized
    fun stop() {
        generation++
        currentSession = null
        cancelJobs()
    }

    private fun cancelJobs() {
        processJob?.cancel()
        processJob = null
        apiJob?.cancel()
        apiJob = null
    }

    private fun startProcessHealth(session: HealthWatchdogSession) {
        val healthMonitor = healthMonitor()
        processJob = scope.launch(dispatcher) {
            var keepWatching = true
            var consecutiveCheckFailures = 0
            while (isActive && keepWatching) {
                delay(config.processIntervalMs * intervalScale())
                try {
                    keepWatching = checkProcessHealth(session, healthMonitor)
                    if (keepWatching && consecutiveCheckFailures > 0) {
                        log.append(
                            LogSource.APP,
                            "Local Xray health monitoring recovered after $consecutiveCheckFailures failed check(s)",
                        )
                    }
                    consecutiveCheckFailures = 0
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    consecutiveCheckFailures++
                    if (consecutiveCheckFailures == 1 || consecutiveCheckFailures == config.checkFailureLogThreshold) {
                        log.append(
                            LogSource.APP,
                            "Local Xray health check failed ($consecutiveCheckFailures): " +
                                (error.message ?: error.javaClass.simpleName),
                        )
                    }
                }
            }
        }
    }

    private fun startApiHealth(session: HealthWatchdogSession) {
        val healthMonitor = healthMonitor()
        apiJob = scope.launch(dispatcher) {
            delay(config.processIntervalMs)
            while (isActive && isCurrent(session)) {
                try {
                    checkApiHealth(session, healthMonitor)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    log.append(
                        LogSource.APP,
                        "Local Xray API health check failed: ${error.message ?: error.javaClass.simpleName}",
                    )
                }
                delay(config.apiProbeIntervalMs * intervalScale())
            }
        }
    }

    private suspend fun checkProcessHealth(
        session: HealthWatchdogSession,
        healthMonitor: LocalXrayHealthMonitor,
    ): Boolean {
        val pid = session.pid
        val state = stateCoordinator.state.value as? ConnectionState.Connected ?: return false
        if (!isCurrent(session) || state.corePid != pid) return false

        val reason = runtimeModeRecoveryReason()
        if (!isCurrent(session)) return false
        if (reason != null) return !recover(CoreRecoveryCause.RuntimeModeChanged, reason, pid, null)

        if (!healthProbe.isProcessAlive(pid)) {
            if (!isCurrent(session)) return false
            val reason = healthProbe.readCrashReason()
            if (!isCurrent(session)) return false
            return !recover(
                CoreRecoveryCause.ProcessExit,
                "xray process $pid exited unexpectedly ($reason); reconnecting...",
                pid,
                null,
            )
        }
        if (!isCurrent(session)) return false

        val now = elapsedRealtime()
        val shouldCheckTunnel = passiveMonitoringEnabled() &&
            (state.tunName != TPROXY_INTERFACE_LABEL || healthMonitor.shouldCheckTproxy(now))
        if (shouldCheckTunnel && !checkTunnel(session, state, healthMonitor)) {
            return false
        }

        if (healthMonitor.shouldCheckMemory(now)) {
            val residentMemoryMb = healthProbe.readProcessResidentMemoryMb(pid)
            if (!isCurrent(session)) return false
            val thresholdMiB = memoryRestartThresholdMiB()
            if (XrayRuntimeSettings.shouldRestartForMemory(residentMemoryMb, thresholdMiB)) {
                return !recover(
                    CoreRecoveryCause.MemoryLimit,
                    "xray process $pid exceeded $thresholdMiB MiB RSS ($residentMemoryMb MiB); restarting...",
                    pid,
                    pid,
                )
            }
        }
        scheduleNetworkSafetyCheck()
        return true
    }

    private suspend fun checkTunnel(
        session: HealthWatchdogSession,
        state: ConnectionState.Connected,
        healthMonitor: LocalXrayHealthMonitor,
    ): Boolean {
        val transition = healthMonitor.recordTunnelAvailability(tunnelAvailable(state))
        when {
            transition.recovered -> log.append(
                LogSource.APP,
                "Xray tunnel became available again after ${transition.consecutiveFailures} failed check(s)",
            )

            transition.consecutiveFailures == 1 -> log.append(
                LogSource.APP,
                "Xray tunnel is unavailable; verifying before recovery",
            )
        }
        if (transition.consecutiveFailures < config.tunnelFailureThreshold) return true
        if (!isCurrent(session)) return false
        return !recover(
            CoreRecoveryCause.TunnelUnavailable,
            "xray process ${state.corePid} is alive but tunnel ${state.tunName} is unavailable; reconnecting...",
            state.corePid,
            null,
        )
    }

    private suspend fun checkApiHealth(session: HealthWatchdogSession, healthMonitor: LocalXrayHealthMonitor) {
        val pid = session.pid
        val now = elapsedRealtime()
        if (!healthMonitor.shouldProbeApi(now)) return

        val sysStats = healthProbe.readXraySysStats()
        if (!isCurrent(session)) return
        val transition = healthMonitor.recordApiResponsiveness(sysStats != null)
        when {
            transition.recovered -> log.append(
                LogSource.APP,
                "Local Xray API recovered after ${transition.consecutiveFailures} failed probe(s)",
            )

            transition.consecutiveFailures == 1 -> log.append(
                LogSource.APP,
                "Local Xray API did not respond; the core process is still alive",
            )

            transition.thresholdReached -> log.append(
                LogSource.APP,
                "Local Xray API is unresponsive after ${transition.consecutiveFailures} probes; " +
                    "automatic restart was suppressed because forwarding may still be healthy",
            )
        }

        if (sysStats != null && healthMonitor.shouldRecordSnapshot(now)) {
            val residentMemoryMb = healthProbe.readProcessResidentMemoryMb(pid)
            log.append(
                LogSource.APP,
                "Xray health: pid=$pid, rss=${residentMemoryMb?.let { "$it MiB" } ?: "unknown"}, " +
                    "goAlloc=${sysStats.alloc.bytesToMiB()} MiB, goSys=${sysStats.sys.bytesToMiB()} MiB, " +
                    "goroutines=${sysStats.numGoroutine}, liveObjects=${sysStats.liveObjects}, " +
                    "uptime=${sysStats.uptimeSeconds}s",
            )
        }
    }

    private fun healthMonitor() = LocalXrayHealthMonitor(
        memoryCheckIntervalMs = config.memoryCheckIntervalMs,
        tproxyCheckIntervalMs = config.tproxyCheckIntervalMs,
        apiProbeIntervalMs = config.apiProbeIntervalMs,
        snapshotIntervalMs = config.snapshotIntervalMs,
        tunnelFailureThreshold = config.tunnelFailureThreshold,
        apiFailureThreshold = config.apiFailureThreshold,
        intervalScale = intervalScale,
    )

    private fun isCurrent(session: HealthWatchdogSession): Boolean {
        val currentPid = (stateCoordinator.state.value as? ConnectionState.Connected)?.corePid
        return currentSession == session && currentPid == session.pid
    }
}

private data class HealthWatchdogSession(
    val generation: Long,
    val pid: Int,
)

private const val BYTES_PER_MIB = 1024L * 1024L

private fun Long.bytesToMiB(): Long = this / BYTES_PER_MIB
