package com.material.xray.core.runtime

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.system.Os
import android.system.OsConstants
import com.material.xray.core.common.log.LogBuffer
import com.material.xray.core.common.log.LogSource
import com.material.xray.core.connection.RootTunDevice
import com.material.xray.core.connection.RootXrayProcessController
import com.material.xray.core.connection.UserXrayProcessController
import com.material.xray.core.connection.XrayProcessBinary
import com.material.xray.core.root.RootShell
import com.material.xray.core.root.shellQuote
import com.material.xray.core.xray.CORE_SOCKET_DIR
import com.material.xray.core.xray.CORE_WORKING_DIR
import com.material.xray.core.xray.CoreExit
import com.material.xray.core.xray.XRAY_EXECUTABLE_NAME
import com.material.xray.core.xray.coreWorkingDirPath
import com.material.xray.core.xray.xrayGoMaxProcsEnvironment
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.koin.core.annotation.Singleton

internal interface RootCommandRunner {
    suspend fun execute(command: String): RootShell.Result
}

internal class RootShellCommandRunner(
    private val shell: RootShell,
) : RootCommandRunner {
    override suspend fun execute(command: String): RootShell.Result = shell.execute(command)
}

internal interface XrayRuntimeEnvironment {
    val filesDir: File
    val packageName: String
    val packageUid: Int
    val memoryPageSizeKb: Long?

    /** The app's own SELinux context, such as `u:r:untrusted_app:s0:c20,c257,c512,c768`. */
    val selinuxContext: String?

    fun isIgnoringBatteryOptimizations(): Boolean?
    fun isExemptFromLowPowerStandby(): Boolean?
}

internal class AndroidXrayRuntimeEnvironment(
    private val context: Context,
) : XrayRuntimeEnvironment {
    override val filesDir: File
        get() = context.filesDir

    override val packageName: String
        get() = context.packageName

    override val packageUid: Int
        get() = context.applicationInfo.uid

    override val memoryPageSizeKb: Long? by lazy {
        runCatching { Os.sysconf(OsConstants._SC_PAGESIZE) }
            .getOrNull()
            ?.takeIf { it > 0L && it % BYTES_PER_KILOBYTE == 0L }
            ?.div(BYTES_PER_KILOBYTE)
    }

    override val selinuxContext: String? by lazy {
        runCatching { File("/proc/self/attr/current").readText().trimEnd('\u0000', '\n') }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }
    }

    override fun isIgnoringBatteryOptimizations(): Boolean? = context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName)

    override fun isExemptFromLowPowerStandby(): Boolean? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        context.getSystemService(PowerManager::class.java)?.isExemptFromLowPowerStandby
    } else {
        null
    }
}

/**
 * Outlives the per-connection [XrayProcessSupervisor]: the policy only changes at boot, or when the
 * check itself patches it, so one confirmation holds for the app process.
 */
@Singleton
class CoreSocketAccessState {
    @Volatile
    var confirmed = false
}

internal class XrayProcessSupervisor(
    private val environment: XrayRuntimeEnvironment,
    private val commandRunner: RootCommandRunner,
    private val xrayBinary: XrayProcessBinary,
    private val log: LogBuffer,
    private val coreSocketAccess: CoreSocketAccessState = CoreSocketAccessState(),
    private val withLogDrain: suspend (suspend () -> Unit) -> Unit = { it() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : RootXrayProcessController {
    val logFile: String
        get() = environment.filesDir.resolve(XRAY_LOG_FILE_NAME).invariantSeparatorsPath

    override suspend fun prepareLogFile() {
        withLogDrain {
            val file = environment.filesDir.resolve(XRAY_LOG_FILE_NAME)
            try {
                withContext(ioDispatcher) { FileOutputStream(file, false).use { } }
            } catch (_: IOException) {
                commandRunner.execute("rm -f ${shellQuote(logFile)}")
                withContext(ioDispatcher) { FileOutputStream(file, false).use { } }
            } catch (_: SecurityException) {
                commandRunner.execute("rm -f ${shellQuote(logFile)}")
                withContext(ioDispatcher) { FileOutputStream(file, false).use { } }
            }
        }
    }

    override suspend fun start(binDir: String, tun: RootTunDevice?, goMaxProcs: Int): Int {
        val binaryPath = requireNotNull(xrayBinary.binaryPath) { "xray binary is unavailable" }
        val launcherPath = requireNotNull(xrayBinary.rootLauncherPath) { "Root launcher is unavailable" }
        val appGid = environment.packageUid
        require(appGid > 0)
        // A fast server switch skips the binary check that otherwise creates it.
        withContext(ioDispatcher) { File(binDir, CORE_SOCKET_DIR).mkdirs() }
        val xrayCommand = buildString {
            // Not env: the installer's library path contains '=', which env would take for another
            // assignment. Xray falls back from every xray.* name to its XRAY_* spelling, so the
            // names a shell can export carry the whole environment.
            append("cd ${shellQuote(binDir)} && export")
            xrayEnvironment(CORE_WORKING_DIR, coreWorkingDirPath(XRAY_CERTIFICATE_BUNDLE_FILE), goMaxProcs)
                .filterKeys { SHELL_VARIABLE_NAME.matches(it) }
                .forEach { (key, value) -> append(" $key=${shellQuote(value)}") }
            append(" && exec ${shellQuote(launcherPath)} $ROOT_CORE_UID $appGid ${shellQuote(xrayBinary.configPath())} ")
            append(if (tun != null) "${shellQuote(tun.name)} ${tun.mtu} " else "- - ")
            append("${shellQuote(binaryPath)} run -c stdin:")
        }
        val command = buildString {
            append("if ${rootCoreAccessCommand(binDir, binaryPath)}; then $xrayCommand > ${shellQuote(logFile)} 2>&1 & fi; ")
            append(rootCoreOwnershipFunction(xrayBinary.configPath(), appGid))
            append("found=\"\"; ")
            append("i=0; ")
            append("while [ \$i -lt 20 ]; do ")
            append("for pid in \$(pidof $XRAY_EXECUTABLE_NAME 2>/dev/null); do ")
            append("if is_owned \"\$pid\"; then found=\"\$pid\"; break; fi; ")
            append("done; ")
            append("[ -n \"\$found\" ] && break; ")
            append("sleep 0.05; ")
            append("i=\$((i + 1)); ")
            append("done; ")
            append("printf '%s' \"\$found\"")
        }
        val result = commandRunner.execute(command)
        val pid = result.output.trim().toIntOrNull() ?: -1
        // The core's own log stays empty when the shell never got as far as starting it.
        if (pid <= 0 && result.error.isNotBlank()) log.append(LogSource.APP, "Root core launch: ${result.error.trim()}")
        return pid
    }

    /**
     * The core runs as [ROOT_CORE_UID] with the app's gid, so the working directory has to admit the
     * group: read-only, apart from the socket directory. A core the user installed lives in the
     * app's private storage too, and the launcher execs it through its directory.
     */
    private fun rootCoreAccessCommand(binDir: String, binaryPath: String): String = buildString {
        val socketDir = File(binDir, CORE_SOCKET_DIR).invariantSeparatorsPath
        append("chmod -R g+rX ${shellQuote(binDir)} && chmod g-w ${shellQuote(binDir)} && chmod g+w ${shellQuote(socketDir)}")
        val binary = File(binaryPath)
        val parentDir = binary.parentFile?.invariantSeparatorsPath
        if (parentDir != null && binary.startsWith(environment.filesDir)) {
            append(" && chmod g+x ${shellQuote(parentDir)} ${shellQuote(binaryPath)}")
        }
    }

    override suspend fun isAlive(pid: Int): Boolean {
        if (pid <= 0) return false
        val command = rootCoreOwnershipFunction(xrayBinary.configPath(), environment.packageUid) +
            "kill -0 $pid 2>/dev/null && " +
            "[ \"\$(awk '/^State:/ { print \$2 }' /proc/$pid/status 2>/dev/null)\" != Z ] && " +
            "is_owned $pid"
        return commandRunner.execute(command).isSuccess
    }

    override suspend fun kill(pid: Int, signal: Int): Boolean {
        if (pid <= 0) return false
        return commandRunner.execute("kill -$signal $pid 2>/dev/null").isSuccess
    }

    override suspend fun readResidentMemoryMb(pid: Int): Long? {
        val rssKb = readResidentMemoryKb(pid) ?: return null
        return (rssKb + KILOBYTES_PER_MEGABYTE - 1) / KILOBYTES_PER_MEGABYTE
    }

    override suspend fun readCrashReason(lines: Int): String {
        val crashLog = commandRunner.execute("tail -n $lines ${shellQuote(logFile)} 2>/dev/null").output.trim()
        return crashLog.lines().lastOrNull { it.isNotBlank() } ?: "xray process exited"
    }

    override suspend fun readExit(): CoreExit {
        val line = commandRunner.execute("grep -m 1 -E ${shellQuote(CoreExit.LogMarker.LINE_PATTERN)} ${shellQuote(logFile)} 2>/dev/null")
            .output.trim()
        return CoreExit(CoreExit.Status.Unknown, CoreExit.LogMarker.of(line))
    }

    override suspend fun ensureCoreSocketAccess(): Boolean {
        if (coreSocketAccess.confirmed) return true
        val appContext = environment.selinuxContext
        if (appContext == null || !SELINUX_CONTEXT.matches(appContext)) {
            log.append(LogSource.APP, "SELinux core socket check skipped: unknown app context")
            return true
        }
        val result = commandRunner.execute(coreSocketAccessCommand(appContext))
        val verdict = result.output.trim()
        when {
            verdict == "allowed" -> coreSocketAccess.confirmed = true

            verdict.startsWith("patched ") -> {
                log.append(LogSource.APP, "Allowed the app to reach the core's sockets with ${verdict.removePrefix("patched ")}")
                coreSocketAccess.confirmed = true
            }

            verdict.startsWith("denied ") -> {
                log.append(
                    LogSource.APP,
                    "SELinux blocks the app from the core's sockets and no policy tool could add: ${verdict.removePrefix("denied ")}",
                )
                return false
            }

            // Without selinuxfs there is nothing to ask; the API readiness check still catches a block.
            else -> log.append(
                LogSource.APP,
                "SELinux core socket check unavailable${result.error.trim().takeIf { it.isNotEmpty() }?.let { ": $it" }.orEmpty()}",
            )
        }
        return true
    }

    override suspend fun ensureNativeRuntimeExemptions() {
        val packageName = environment.packageName
        val packageUid = environment.packageUid

        val wasIgnoringBatteryOptimizations = environment.isIgnoringBatteryOptimizations() == true
        if (wasIgnoringBatteryOptimizations) {
            log.append(LogSource.APP, "Battery optimizations already disabled for $packageName")
        } else {
            val result = commandRunner.execute("cmd deviceidle whitelist +${shellQuote(packageName)}")
            if (result.isSuccess) {
                val nowIgnoringBatteryOptimizations = environment.isIgnoringBatteryOptimizations() == true
                log.append(
                    LogSource.APP,
                    if (nowIgnoringBatteryOptimizations) {
                        "Added $packageName to the device idle whitelist"
                    } else {
                        "Requested device idle whitelist for $packageName"
                    },
                )
            } else {
                log.append(
                    LogSource.APP,
                    "Could not update device idle whitelist for $packageName: ${
                        result.error.ifBlank { result.output }.ifBlank { "unknown error" }
                    }",
                )
            }
        }

        if (packageUid > 0) {
            val netPolicyResult = commandRunner.execute("cmd netpolicy add restrict-background-whitelist $packageUid")
            if (netPolicyResult.isSuccess) {
                log.append(LogSource.APP, "Added uid=$packageUid to the background-data allowlist")
            } else if (netPolicyResult.exitCode != 0) {
                val details = netPolicyResult.error.ifBlank { netPolicyResult.output }.trim()
                log.append(
                    LogSource.APP,
                    "Background-data allowlist update skipped for uid=$packageUid${
                        details.takeIf { it.isNotEmpty() }?.let { ": $it" }.orEmpty()
                    }",
                )
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val lowPowerStandbyExempt = environment.isExemptFromLowPowerStandby() == true
            log.append(
                LogSource.APP,
                if (lowPowerStandbyExempt) {
                    "Low Power Standby exemption is active for $packageName"
                } else {
                    "Low Power Standby exemption is not active for $packageName"
                },
            )
        }
    }

    private suspend fun readResidentMemoryKb(pid: Int): Long? {
        if (pid <= 0) return null

        val statmResult = commandRunner.execute(
            "awk '{ print \$2; exit }' /proc/$pid/statm 2>/dev/null",
        )
        val rssPages = statmResult.output.trim().toLongOrNull() ?: return null
        val pageSizeKb = environment.memoryPageSizeKb ?: return null
        return rssPages * pageSizeKb
    }

    private companion object {
        private const val KILOBYTES_PER_MEGABYTE = 1024L
    }
}

internal class UserXrayProcessSupervisor(
    private val environment: XrayRuntimeEnvironment,
    private val xrayBinary: XrayProcessBinary,
    private val processLauncher: UserXrayProcessLauncher = AndroidUserXrayProcessLauncher(),
    private val withLogDrain: suspend (suspend () -> Unit) -> Unit = { it() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : UserXrayProcessController {
    // Probes and lifecycle commands arrive from different dispatchers, so the tracked PID needs
    // cross-thread visibility.
    @Volatile
    private var pid: Int = -1

    // Only the probe that reaps the child sees its status, so it is kept for the recovery that follows.
    @Volatile
    private var lastExitStatus: CoreExit.Status = CoreExit.Status.Unknown
    private val logFile: File
        get() = environment.filesDir.resolve(XRAY_LOG_FILE_NAME)

    override suspend fun prepareLogFile() {
        withLogDrain {
            withContext(ioDispatcher) { FileOutputStream(logFile, false).use { } }
        }
    }

    // Deliberately not dispatched elsewhere. The caller owns the tunnel ParcelFileDescriptor and
    // only lends the raw descriptor number, so duplicating it into the child has to happen before
    // the caller can reach a suspension point and let a teardown close it underneath us. fork and
    // execve do not wait on IO, so there is nothing to move off the caller's thread anyway.
    override fun start(binDir: String, tunFd: Int?, goMaxProcs: Int): Int {
        val command = requireNotNull(xrayBinary.userCommand) { "xray binary is unavailable" }
        // A fast server switch skips the binary check that otherwise creates it.
        File(binDir, CORE_SOCKET_DIR).mkdirs()
        lastExitStatus = CoreExit.Status.Unknown
        pid = processLauncher.start(
            command = command,
            configPath = xrayBinary.configPath(),
            workingDir = binDir,
            logPath = logFile.absolutePath,
            tunFd = tunFd,
            environment = xrayEnvironment(binDir, File(binDir, XRAY_CERTIFICATE_BUNDLE_FILE).absolutePath, goMaxProcs),
        )
        return pid
    }

    override suspend fun isAlive(pid: Int): Boolean {
        if (pid <= 0 || this.pid != pid) return false
        val exitStatus = processLauncher.poll(pid) ?: return true
        if (this.pid == pid) {
            // The liveness probe reaps the child, so from here the kernel is free to recycle the
            // PID. Dropping it now keeps later stop/kill calls from signalling whatever process
            // inherits the number.
            this.pid = -1
            lastExitStatus = exitStatus
        }
        return false
    }

    override suspend fun kill(pid: Int, signal: Int): Boolean {
        if (pid <= 0 || this.pid != pid) return false
        return processLauncher.kill(pid, signal)
    }

    override suspend fun stop() {
        val stoppedPid = pid.takeIf { it > 0 } ?: return
        stopProcess(stoppedPid)
        pid = -1
    }

    override suspend fun stopOrphan(pid: Int) {
        if (pid > 0 && this.pid != pid) stopProcess(pid)
    }

    override fun requestStop() {
        val stoppedPid = pid.takeIf { it > 0 } ?: return
        processLauncher.kill(stoppedPid, signal = 15)
        pid = -1
    }

    override suspend fun readResidentMemoryMb(pid: Int): Long? {
        if (pid <= 0) return null
        val rssPages = runCatching {
            readStatmResidentPages(File("/proc/$pid/statm"))
        }.getOrNull() ?: return null
        val pageSizeKb = environment.memoryPageSizeKb ?: return null
        val rssKb = rssPages * pageSizeKb
        return (rssKb + KILOBYTES_PER_MEGABYTE - 1) / KILOBYTES_PER_MEGABYTE
    }

    override suspend fun readCrashReason(lines: Int): String = runCatching {
        logFile.takeIf { it.isFile }
            ?.readLines()
            ?.takeLast(lines)
            ?.lastOrNull { it.isNotBlank() }
    }.getOrNull() ?: "xray process exited"

    override suspend fun readExit(): CoreExit = CoreExit(
        status = lastExitStatus,
        logMarker = withContext(ioDispatcher) {
            runCatching {
                logFile.useLines { lines -> CoreExit.LogMarker.of(lines.firstOrNull(GO_RUNTIME_LINE::containsMatchIn)) }
            }.getOrDefault(CoreExit.LogMarker.None)
        },
    )

    override fun readActiveConnectionCount(pid: Int): Int? = File("/proc/$pid/fd")
        .takeIf { it.isDirectory }
        ?.listFiles()
        ?.count { fd -> runCatching { Os.readlink(fd.absolutePath).startsWith("socket:") }.getOrDefault(false) }

    private companion object {
        private const val KILOBYTES_PER_MEGABYTE = 1024L
        private const val STOP_GRACE_TIMEOUT_MS = 1_000L
        private const val KILL_GRACE_TIMEOUT_MS = 500L
        private const val STOP_POLL_INTERVAL_MS = 50L
        private val GO_RUNTIME_LINE = Regex(CoreExit.LogMarker.LINE_PATTERN)
    }

    private suspend fun waitUntilStopped(pid: Int, timeoutMs: Long): Boolean {
        var elapsedMs = 0L
        while (elapsedMs <= timeoutMs) {
            if (processLauncher.poll(pid) != null) return true
            delay(STOP_POLL_INTERVAL_MS)
            elapsedMs += STOP_POLL_INTERVAL_MS
        }
        return false
    }

    private suspend fun stopProcess(pid: Int) {
        processLauncher.kill(pid, signal = 15)
        if (!waitUntilStopped(pid, STOP_GRACE_TIMEOUT_MS)) {
            processLauncher.kill(pid, signal = 9)
            waitUntilStopped(pid, KILL_GRACE_TIMEOUT_MS)
        }
    }
}

private fun readStatmResidentPages(file: File): Long? = FileInputStream(file).use { input ->
    val buffer = ByteArray(STATM_BUFFER_SIZE)
    val length = input.read(buffer)
    parseStatmResidentPages(buffer, length)
}

internal fun parseStatmResidentPages(buffer: ByteArray, length: Int): Long? {
    if (length <= 0 || length > buffer.size) return null
    var index = 0
    while (index < length && !buffer[index].isAsciiWhitespace()) index++
    if (index == length) return null
    while (index < length && buffer[index].isAsciiWhitespace()) index++
    val start = index
    var value = 0L
    while (index < length && buffer[index] in ASCII_ZERO..ASCII_NINE) {
        value = value * 10L + (buffer[index] - ASCII_ZERO)
        index++
    }
    if (start == index) return null
    return value
}

private fun Byte.isAsciiWhitespace(): Boolean = this == ASCII_SPACE || this == ASCII_TAB || this == ASCII_NEWLINE

internal interface UserXrayProcessLauncher {
    /** Starts [command] followed by `run -c` [configPath], handing it [tunFd] when there is one. */
    fun start(
        command: List<String>,
        configPath: String,
        workingDir: String,
        logPath: String,
        tunFd: Int?,
        environment: Map<String, String>,
    ): Int

    /** Null while [pid] runs. Collecting its status reaps the child, so only the first poll after it ends sees how. */
    fun poll(pid: Int): CoreExit.Status?

    fun kill(pid: Int, signal: Int): Boolean
}

class AndroidUserXrayProcessLauncher : UserXrayProcessLauncher {
    override fun start(
        command: List<String>,
        configPath: String,
        workingDir: String,
        logPath: String,
        tunFd: Int?,
        environment: Map<String, String>,
    ): Int {
        val env = (System.getenv() + environment)
            .map { (key, value) -> "$key=$value" }
            .toTypedArray()
        return nativeStart(command.toTypedArray(), configPath, workingDir, logPath, tunFd ?: NO_TUN_FD, env)
    }

    override fun poll(pid: Int): CoreExit.Status? = when (val result = nativePoll(pid)) {
        POLL_RUNNING -> null
        in 0 until POLL_SIGNAL_OFFSET -> CoreExit.Status.Exited(result)
        in POLL_SIGNAL_OFFSET..Int.MAX_VALUE -> CoreExit.Status.Signaled(result - POLL_SIGNAL_OFFSET)
        else -> CoreExit.Status.Unknown
    }

    override fun kill(pid: Int, signal: Int): Boolean = nativeKill(pid, signal)

    private companion object {
        /** Tells the native launcher to start the core without a tunnel descriptor. */
        private const val NO_TUN_FD = -1

        // The encoding of nativePoll's result, shared with xray_launcher.c.
        private const val POLL_RUNNING = -1
        private const val POLL_SIGNAL_OFFSET = 256

        init {
            System.loadLibrary("xray_launcher")
        }

        @JvmStatic
        external fun nativeStart(
            command: Array<String>,
            configPath: String,
            workingDir: String,
            logPath: String,
            tunFd: Int,
            environment: Array<String>,
        ): Int

        @JvmStatic
        external fun nativePoll(pid: Int): Int

        @JvmStatic
        external fun nativeKill(pid: Int, signal: Int): Boolean
    }
}

private fun xrayAssetEnvironment(assetDir: String): Map<String, String> = mapOf(
    "xray.location.asset" to assetDir,
    "XRAY_LOCATION_ASSET" to assetDir,
)

private fun xrayEnvironment(
    assetDir: String,
    certificateBundlePath: String,
    goMaxProcs: Int,
): Map<String, String> = xrayAssetEnvironment(assetDir) +
    // Go does not reliably discover Android's CA store, especially in the rootless process.
    mapOf("SSL_CERT_FILE" to certificateBundlePath) +
    xrayGoMaxProcsEnvironment(goMaxProcs)

private val SHELL_VARIABLE_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")

internal fun shellQuote(value: String): String = "'${value.replace("'", "'\\''")}'"

internal const val XRAY_LOG_FILE_NAME = "xray.log"
internal const val XRAY_CERTIFICATE_BUNDLE_FILE = "xray-ca-certificates.pem"

/**
 * The uid the root-mode core runs as. Android names no uid here, and a uid below 10000 counts as a
 * system one, which the app-standby and background firewall chains always let through.
 */
internal const val ROOT_CORE_UID = 9990

private val SELINUX_CONTEXT = Regex("[a-z]+:[a-z]+:[a-z0-9_]+:[a-z0-9:,.-]+")

/**
 * The core keeps the root shell's SELinux domain, and its sockets are of that domain. KernelSU's own
 * `ksu` domain lets apps connect to them; the `su` domain of older KernelSU, or of other root
 * solutions, may not. This asks the kernel through selinuxfs, adds the one missing rule with
 * whichever policy tool the root solution ships, and prints `allowed`, `patched <tool>`,
 * `denied <rule>` or `unknown`.
 */
internal fun coreSocketAccessCommand(appContext: String): String = buildString {
    val appType = appContext.split(':')[2]
    append("app=${shellQuote(appContext)}; cls=/sys/fs/selinux/class/unix_stream_socket; ")
    append("[ \"\$(cat /sys/fs/selinux/enforce 2>/dev/null)\" = 0 ] && { echo allowed; exit 0; }; ")
    append("core=\$(tr -d '\\0' < /proc/self/attr/current 2>/dev/null); ")
    append("index=\$(cat \$cls/index 2>/dev/null); bit=\$(cat \$cls/perms/connectto 2>/dev/null); ")
    append("[ -n \"\$core\" ] && [ -n \"\$index\" ] && [ -n \"\$bit\" ] || { echo unknown; exit 0; }; ")
    // Prints "allowed decided auditallow auditdeny seqno flags" in hex; flag 1 marks a permissive domain.
    append("allowed() { av=''; exec 3<>/sys/fs/selinux/access || return 2; ")
    append("printf '%s %s %s' \"\$app\" \"\$core\" \"\$index\" >&3 && read -r av _ _ _ _ flags <&3; exec 3>&-; ")
    append("[ -n \"\$av\" ] || return 2; ")
    append("[ \$(( (0x\$av >> (bit - 1)) & 1 )) = 1 ] || [ \$(( 0x\${flags:-0} & 1 )) = 1 ]; }; ")
    append("allowed; status=\$?; ")
    append("[ \$status = 0 ] && { echo allowed; exit 0; }; [ \$status = 2 ] && { echo unknown; exit 0; }; ")
    append("type=\${core#*:*:}; rule=\"allow $appType \${type%%:*} unix_stream_socket connectto\"; ")
    append("for tool in ksud /data/adb/ksud apd /data/adb/apd magiskpolicy supolicy; do ")
    append("command -v \"\$tool\" >/dev/null 2>&1 || continue; ")
    append("case \${tool##*/} in ksud|apd) \"\$tool\" sepolicy patch \"\$rule\";; *) \"\$tool\" --live \"\$rule\";; esac >/dev/null 2>&1 || continue; ")
    append("allowed && { echo \"patched \${tool##*/}\"; exit 0; }; ")
    append("done; ")
    append("echo \"denied \$rule\"")
}

/**
 * Defines `is_owned <pid>`, true for this app's root-mode core. A sandboxed core runs as
 * [ROOT_CORE_UID], or as uid 0 where the kernel cannot hand it capabilities otherwise, with the
 * app's gid, which nothing else outside the app has. One started before the sandbox existed is
 * recognised by its config path.
 */
internal fun rootCoreOwnershipFunction(configPath: String, appGid: Int): String = buildString {
    append("is_owned() { [ -r \"/proc/\$1/status\" ] || return 1; ")
    append("ids=\$(awk '/^Uid:/ { u = \$2 } /^Gid:/ { g = \$2 \":\" \$3 } END { print u \":\" g }' \"/proc/\$1/status\" 2>/dev/null) || return 1; ")
    append("case \"\$ids\" in $ROOT_CORE_UID:$appGid:$appGid|0:$appGid:$appGid) return 0;; esac; ")
    // Unlike Toybox tr, cat terminates if a procfs read races with process exit.
    append("cmdline=\$(cat -v \"/proc/\$1/cmdline\" 2>/dev/null) || return 1; ")
    append("case \"\$cmdline\" in *${shellQuote(configPath)}*) return 0;; *) return 1;; esac; }; ")
}

private const val BYTES_PER_KILOBYTE = 1024L
private const val STATM_BUFFER_SIZE = 128
private const val ASCII_ZERO: Byte = 48
private const val ASCII_NINE: Byte = 57
private const val ASCII_SPACE: Byte = 32
private const val ASCII_TAB: Byte = 9
private const val ASCII_NEWLINE: Byte = 10
