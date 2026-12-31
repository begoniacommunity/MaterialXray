package com.material.xray.core.connection

/**
 * Policy written to `dnsproxy.conf` and reloaded by `libmxraydns.so` on `SIGHUP`.
 */
data class RootDnsProxyPolicy(
    val active: Boolean,
    val port: Int,
    val ipv6: Boolean,
    val appUid: Int,
    val otherVpnNetId: Int,
    val profileIds: Set<Int>,
    val bypassUids: Set<Int>,
    val blockedUids: Set<Int> = emptySet(),
) {
    fun encode(): String = buildString {
        appendLine("active=${if (active) 1 else 0}")
        appendLine("port=$port")
        appendLine("ipv6=${if (ipv6) 1 else 0}")
        appendLine("app_uid=$appUid")
        appendLine("other_vpn_netid=$otherVpnNetId")
        profileIds.toSortedSet().forEach { appendLine("profile=$it") }
        bypassUids.toSortedSet().forEach { appendLine("bypass=$it") }
        blockedUids.toSortedSet().forEach { appendLine("block=$it") }
    }
}

/**
 * Lifecycle seam for the root-mode per-UID `/dev/socket/dnsproxyd` proxy daemon (`libmxraydns.so`).
 */
interface RootDnsProxyController {
    /** Ensures the helper binary exists and SELinux permits apps and system_server to connect to it. */
    suspend fun ensureAccess(): Boolean = false

    /** Allocates a free IPv4 loopback UDP port for Xray's `mxray-dns-in` inbound. */
    suspend fun allocatePort(excludedPorts: Set<Int> = emptySet()): Int? = null

    /** Writes [policy] and starts `libmxraydns.so`, returning its supervisor PID (> 0) or -1 on failure. */
    suspend fun start(policy: RootDnsProxyPolicy): Int = -1

    /** Atomically rewrites `dnsproxy.conf` and signals [pid] with `SIGHUP` to reload it. */
    suspend fun updatePolicy(pid: Int, policy: RootDnsProxyPolicy): Boolean = false

    /** True while [pid] is alive and `/dev/socket/dnsproxyd` remains bind-mounted in PID 1's mount namespace. */
    suspend fun isHealthy(pid: Int): Boolean = false

    /** Stops [pid] (when positive) and restores `/dev/socket/dnsproxyd`. */
    suspend fun stop(pid: Int?): Boolean = true
}

object NoOpRootDnsProxyController : RootDnsProxyController
