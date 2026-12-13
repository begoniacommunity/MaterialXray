package com.material.xray.core.runtime

import android.content.Context
import com.material.xray.core.common.log.LogBuffer
import com.material.xray.core.common.log.LogSource
import com.material.xray.core.connection.RootDnsProxyController
import com.material.xray.core.connection.RootDnsProxyPolicy
import com.material.xray.core.connection.XrayProcessBinary
import com.material.xray.core.root.RootShell
import java.io.File
import java.net.DatagramSocket
import java.net.InetAddress
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Manages the root-mode per-UID `/dev/socket/dnsproxyd` proxy daemon (`libmxraydns.so`).
 */
internal class RootDnsProxySupervisor(
    context: Context,
    private val shell: RootShell,
    private val xrayBinary: XrayProcessBinary,
    private val log: LogBuffer,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : RootDnsProxyController {
    private val binDir = File(context.filesDir, "bin")
    private val policyFile = File(binDir, POLICY_FILE_NAME)
    private val policyTempFile = File(binDir, "$POLICY_FILE_NAME.tmp")
    private val readyFile = File(binDir, READY_FILE_NAME)
    private val logFile = File(binDir, LOG_FILE_NAME)

    @Volatile private var accessConfirmed = false

    override suspend fun ensureAccess(): Boolean {
        val launcherPath = xrayBinary.dnsProxyLauncherPath
        if (launcherPath.isNullOrBlank()) {
            log.append(LogSource.APP, "Root dnsproxyd proxy helper is unavailable")
            return false
        }
        if (accessConfirmed) return true

        val appContext = readSelfSelinuxContext()
        if (appContext == null || !SELINUX_CONTEXT_PATTERN.matches(appContext)) {
            val enforcing = shell.execute("[ ! -e /sys/fs/selinux/enforce ] || [ \"\$(cat /sys/fs/selinux/enforce 2>/dev/null)\" = 0 ]").isSuccess
            if (enforcing) {
                accessConfirmed = true
                return true
            }
            log.append(LogSource.APP, "SELinux dnsproxyd check skipped: unknown app context")
            return false
        }

        val result = shell.execute(dnsProxySocketAccessCommand(appContext))
        val verdict = result.output.trim()
        return when {
            verdict == "allowed" -> {
                accessConfirmed = true
                true
            }
            verdict.startsWith("denied ") -> {
                log.append(
                    LogSource.APP,
                    "SELinux blocks apps from root dnsproxyd proxy (${verdict.removePrefix("denied ")}); " +
                        "falling back without modifying device-wide SELinux policy",
                )
                false
            }
            else -> {
                val detail = result.error.trim().takeIf { it.isNotEmpty() }?.let { ": $it" }.orEmpty()
                log.append(LogSource.APP, "SELinux dnsproxyd check inconclusive ($verdict)$detail")
                false
            }
        }
    }

    override suspend fun allocatePort(excludedPorts: Set<Int>): Int? = withContext(ioDispatcher) {
        val loopback = InetAddress.getByName("127.0.0.1")
        repeat(PORT_ALLOCATION_ATTEMPTS) {
            val port = runCatching {
                DatagramSocket(0, loopback).use { it.localPort }
            }.getOrNull() ?: return@withContext null
            if (port in 1..65_535 && port !in excludedPorts) return@withContext port
        }
        null
    }

    override suspend fun start(policy: RootDnsProxyPolicy): Int {
        val launcherPath = xrayBinary.dnsProxyLauncherPath ?: return -1
        if (!writePolicyAtomically(policy)) return -1

        val command = buildString {
            append("rm -f ${shellQuote(readyFile.absolutePath)}; ")
            append("nohup ${shellQuote(launcherPath)} run ${shellQuote(policyFile.absolutePath)} ${shellQuote(readyFile.absolutePath)} ")
            append("</dev/null > ${shellQuote(logFile.absolutePath)} 2>&1 & ")
            append("pid=\$!; attempt=0; ")
            append("while [ \$attempt -lt $START_WAIT_ATTEMPTS ]; do ")
            append("if [ -s ${shellQuote(readyFile.absolutePath)} ]; then echo \$pid; exit 0; fi; ")
            append("kill -0 \$pid 2>/dev/null || exit 1; ")
            append("sleep 0.02; attempt=\$((attempt + 1)); done; ")
            append("kill \$pid 2>/dev/null || true; exit 1")
        }
        val result = shell.execute(command, timeoutMs = START_TIMEOUT_MS)
        val pid = result.output.trim().lineSequence().lastOrNull()?.toIntOrNull()
        if (result.isSuccess && pid != null && pid > 0) {
            return pid
        }
        val tail = readLogTail()
        if (tail.isNotEmpty()) {
            log.append(LogSource.APP, "Root dnsproxyd proxy start failed: $tail")
        }
        stop(pid)
        return -1
    }

    override suspend fun updatePolicy(pid: Int, policy: RootDnsProxyPolicy): Boolean {
        if (pid <= 0) return false
        if (!writePolicyAtomically(policy)) return false
        return shell.execute("kill -HUP $pid 2>/dev/null").isSuccess
    }

    override suspend fun isHealthy(pid: Int): Boolean {
        if (pid <= 0) return false
        val command = "kill -0 $pid 2>/dev/null && grep -Fq ' /dev/socket/dnsproxyd ' /proc/1/mountinfo 2>/dev/null"
        return shell.execute(command).isSuccess
    }

    override suspend fun stop(pid: Int?): Boolean = shell.execute(
        dnsProxyCleanupCommand(xrayBinary.dnsProxyLauncherPath, pid),
    ).isSuccess

    private suspend fun writePolicyAtomically(policy: RootDnsProxyPolicy): Boolean = withContext(ioDispatcher) {
        runCatching {
            binDir.mkdirs()
            policyTempFile.writeText(policy.encode())
            if (!policyTempFile.renameTo(policyFile)) {
                policyFile.writeText(policy.encode())
                policyTempFile.delete()
            }
            true
        }.getOrDefault(false)
    }

    private suspend fun readSelfSelinuxContext(): String? = withContext(ioDispatcher) {
        runCatching {
            File("/proc/self/attr/current").readText().trim('\u0000', '\n', '\r', ' ')
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    private suspend fun readLogTail(): String = withContext(ioDispatcher) {
        runCatching {
            logFile.takeIf { it.isFile }?.readLines()?.takeLast(5)?.joinToString(" | ")?.trim()
        }.getOrNull().orEmpty()
    }

    private companion object {
        const val POLICY_FILE_NAME = "dnsproxy.conf"
        const val READY_FILE_NAME = "dnsproxy.ready"
        const val LOG_FILE_NAME = "dnsproxy.log"
        const val PORT_ALLOCATION_ATTEMPTS = 256
        const val START_WAIT_ATTEMPTS = 100
        const val START_TIMEOUT_MS = 10_000L
        val SELINUX_CONTEXT_PATTERN = Regex("[a-z]+:[a-z]+:[a-z0-9_]+:[a-z0-9:,.-]+")
    }
}

internal const val DNS_PROXY_EXECUTABLE_NAME = "libmxraydns.so"

/**
 * Checks read-only whether the existing SELinux policy permits both the app's own domain and
 * `system_server` to `connectto` the root shell's domain (`unix_stream_socket`).
 *
 * Intentionally does NOT patch `allow domain <root_type> unix_stream_socket connectto`: doing so
 * would expose every socket owned by the root manager's domain (e.g. `magiskd`) to every app on
 * the device until reboot. On enforcing devices where the root domain rejects app `connectto`,
 * callers fall back cleanly to route-only sniffing instead.
 */
internal fun dnsProxySocketAccessCommand(appContext: String): String = buildString {
    append("cls=/sys/fs/selinux/class/unix_stream_socket; ")
    append("[ ! -e /sys/fs/selinux/enforce ] || [ \"\$(cat /sys/fs/selinux/enforce 2>/dev/null)\" = 0 ] && { echo allowed; exit 0; }; ")
    append("core=\$(tr -d '\\0' < /proc/self/attr/current 2>/dev/null); ")
    append("index=\$(cat \$cls/index 2>/dev/null); bit=\$(cat \$cls/perms/connectto 2>/dev/null); ")
    append("[ -n \"\$core\" ] && [ -n \"\$index\" ] && [ -n \"\$bit\" ] || { echo unknown; exit 0; }; ")
    append("allowed_one() { av=''; exec 3<>/sys/fs/selinux/access || return 2; ")
    append("printf '%s %s %s' \"\$1\" \"\$core\" \"\$index\" >&3 && read -r av _ _ _ _ flags <&3; exec 3>&-; ")
    append("[ -n \"\$av\" ] || return 2; ")
    append("[ \$(( (0x\$av >> (bit - 1)) & 1 )) = 1 ] || [ \$(( 0x\${flags:-0} & 1 )) = 1 ]; }; ")
    append("allowed_all() { for src in ${shellQuote(appContext)} u:r:system_server:s0; do ")
    append("allowed_one \"\$src\"; s=\$?; [ \$s = 0 ] || return \$s; done; return 0; }; ")
    append("allowed_all; status=\$?; ")
    append("[ \$status = 0 ] && { echo allowed; exit 0; }; [ \$status = 2 ] && { echo unknown; exit 0; }; ")
    append("echo \"denied \$core\"")
}

/**
 * Stops any running `libmxraydns.so` supervisor/worker and guarantees `/dev/socket/dnsproxyd` is no
 * longer bind-mounted in PID 1's mount namespace.
 */
internal fun dnsProxyCleanupCommand(dnsProxyLauncherPath: String?, persistedPid: Int?): String = buildString {
    append("candidates=${shellQuote(persistedPid?.takeIf { it > 0 }?.toString().orEmpty())}; ")
    append("for pid in \$(pidof $DNS_PROXY_EXECUTABLE_NAME 2>/dev/null); do case \" \$candidates \" in *\" \$pid \"*) ;; ")
    append("*) candidates=\"\$candidates \$pid\";; esac; done; owned=''; ")
    append("for pid in \$candidates; do case \"\$pid\" in ''|*[!0-9]*) continue;; esac; ")
    append("[ -r \"/proc/\$pid/cmdline\" ] || continue; ")
    append("case \"\$(cat -v \"/proc/\$pid/cmdline\" 2>/dev/null)\" in *$DNS_PROXY_EXECUTABLE_NAME*) owned=\"\$owned \$pid\";; esac; done; ")
    append("for pid in \$owned; do kill \"\$pid\" 2>/dev/null || true; done; ")
    append("attempt=0; while [ \$attempt -lt 100 ]; do alive=''; for pid in \$owned; do ")
    append("if [ -d \"/proc/\$pid\" ]; then alive=\"\$alive \$pid\"; fi; done; ")
    append("[ -z \"\$alive\" ] && break; sleep 0.01; attempt=\$((attempt + 1)); done; ")
    append("for pid in \$alive; do kill -9 \"\$pid\" 2>/dev/null || true; done; ")
    append("[ -z \"\$alive\" ] || sleep 0.05; ")
    append("if grep -Fq ' /dev/socket/dnsproxyd ' /proc/1/mountinfo 2>/dev/null || ")
    append("[ -e /dev/socket/.mxray_real_dnsproxyd ] || [ -e /dev/socket/.mxray_proxy_dnsproxyd ]; then ")
    if (!dnsProxyLauncherPath.isNullOrBlank()) {
        append("${shellQuote(dnsProxyLauncherPath)} cleanup || exit 1; ")
    } else {
        append("umount -l /dev/socket/dnsproxyd 2>/dev/null || true; ")
        append("umount -l /dev/socket/.mxray_real_dnsproxyd 2>/dev/null || true; ")
        append("rm -f /dev/socket/.mxray_proxy_dnsproxyd /dev/socket/.mxray_real_dnsproxyd 2>/dev/null || true; ")
    }
    append("fi; ")
    append("! grep -Fq ' /dev/socket/dnsproxyd ' /proc/1/mountinfo 2>/dev/null")
}
