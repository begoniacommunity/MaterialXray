package com.material.xray.core.xray

import com.material.xray.core.common.io.AtomicFile
import com.material.xray.core.common.log.AppLogger
import com.material.xray.core.common.log.NoOpAppLogger
import com.material.xray.core.model.OtherVpnMode
import com.material.xray.core.model.RootConnectionBackend
import java.io.File
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class TproxyRuntimeState(
    val markPrefix: Int,
    val markMask: Int,
    val routeTable: Int,
    val rulePriority: Int,
    val outputChainSlot: String,
    val tetherChainSlot: String = "a",
    val groups: List<TproxyGroupState>,
    val ipv6Enabled: Boolean,
    val tetherUpstreamInterface: String? = null,
    // Covers local apps too; the stored name predates that.
    @SerialName("tetherBypassLan")
    val bypassLan: Boolean = true,
    val localAddresses: List<String> = emptyList(),
    val dynamicLocalAddresses: Boolean = false,
    val otherVpnMode: OtherVpnMode = OtherVpnMode.default,
    /** Another VPN's own networks, which local apps reach through that VPN rather than the core. */
    val otherVpnRoutes: List<String> = emptyList(),
    /** What Stand down hands to another VPN claiming the internet: everything it routes, for every app. */
    val standDownRoutes: List<String> = emptyList(),
    /** Whether IPv6-disabled TPROXY also rejects system-resolver (netd) IPv6 DNS/DoT so it falls back to IPv4. */
    val rejectSystemIpv6Dns: Boolean = true,
    /** Whether IPv6-disabled TPROXY installs an unreachable IPv6 policy-routing table for managed apps. */
    val ipv6UnreachableRouting: Boolean = false,
    /** Whether the root `dnsproxyd` per-UID proxy daemon owns DNS interception for proxied apps. */
    val dnsProxyActive: Boolean = false,
    /** Active FakeDNS CIDR pools carved out of LAN bypass when FakeDNS is enabled. */
    val fakeDnsIpv4Pool: String? = null,
    val fakeDnsIpv6Pool: String? = null,
) {
    val tetherIngress: TetherIngressState
        get() = tetherUpstreamInterface?.let { TetherIngressState.Active(it, dynamicLocalAddresses) }
            ?: TetherIngressState.Disabled

    /** Whether IPv6-disabled TPROXY currently enforces an unreachable IPv6 routing table for managed apps. */
    val hasActiveIpv6UnreachableRouting: Boolean
        get() = !ipv6Enabled && ipv6UnreachableRouting && standDownRoutes.none { ':' in it && it.endsWith("/0") }

    /** Whether this state installs any `ip -6` policy rules or routes in [routeTable]. */
    val usesIpv6Routing: Boolean
        get() = ipv6Enabled || ipv6UnreachableRouting

    /**
     * Whether IPv6-disabled TPROXY blocks IPv6 UDP/53 through an `ip -6 rule fwmark ... unreachable`
     * policy rule (marked in `ip6tables -t mangle OUTPUT`) instead of `ip6tables -t filter REJECT`.
     * Policy routing returns `ENETUNREACH` instead of `EPERM`, so Android's `DnsResolver` records
     * the failure and falls back instead of treating the resolver as network-restricted (`<no data>`).
     */
    val usesIpv6DnsUnreachableRouting: Boolean
        get() = !ipv6Enabled && ipv6UnreachableRouting && rejectSystemIpv6Dns

    fun nextTetherChainSlot(): String = if (tetherChainSlot == "a") "b" else "a"
}

sealed interface TetherIngressState {
    data object Disabled : TetherIngressState

    data class Preparing(val upstream: String) : TetherIngressState

    data class Active(val upstream: String, val dynamicLocalAddresses: Boolean) : TetherIngressState
}

@Serializable
data class TproxyGroupState(
    val routeKey: Long,
    val mark: Int,
    val port: Int,
    val inboundTag: String,
)

@Serializable
data class XrayState(
    /**
     * The APK install that started the core. A root core outlives package replacement, so a
     * different install means it may be running a binary the new package no longer ships.
     */
    val appInstallTime: Long? = null,
    val xrayPid: Int = -1,
    val xrayApiPort: Int? = null,
    val tunName: String = "xray0",
    val serverName: String = "",
    val ipRulesApplied: Boolean = false,
    val appProxyServerIds: List<Long> = emptyList(),
    val routeTable: Int = 100,
    val bypassTable: Int = 101,
    val fwmark: Int = 255,
    val routeMark: Int = 100,
    val physicalInterface: String? = null,
    val physicalGateway: String? = null,
    val physicalTable: String? = null,
    val timestamp: Long = System.currentTimeMillis(),
    val rootConnectionBackend: RootConnectionBackend = RootConnectionBackend.Tun,
    val tproxy: TproxyRuntimeState? = null,
    val transitionGuard: TproxyRuntimeState? = null,
    /** Whether the session carries IPv6, which Auto mode may decide differently next time. */
    val ipv6Enabled: Boolean = false,
    /** PID of the root `dnsproxyd` per-UID proxy supervisor, when active. */
    val dnsProxyPid: Int? = null,
    /** Loopback UDP port where Xray receives queries forwarded by `libmxraydns.so`. */
    val dnsProxyPort: Int? = null,
    /** Whether Root TUN tether routing uses kernel `addrtype` (`true`), static snapshot (`false`), or is inactive (`null`). */
    val tunTetherDynamicLocalAddresses: Boolean? = null,
    /** Whether the active config's default fallback route sends unmatched traffic through Xray's proxy outbound. */
    val usesProxyDefaultRoute: Boolean? = null,
)

/**
 * Outcome of reading the persisted runtime state.
 *
 * [Absent] and [Unreadable] are deliberately distinct: a file that exists but cannot be parsed may
 * still describe a live root-managed runtime, so callers must not treat it as proof that nothing
 * is running.
 */
sealed interface XrayStateReadResult {
    data class Present(val state: XrayState) : XrayStateReadResult
    data object Absent : XrayStateReadResult
    data object Unreadable : XrayStateReadResult
}

/** What the running connection set up, kept in `state.json` under [XrayPaths.filesDir] so it can be undone later. */
class StateFile(
    paths: XrayPaths,
    private val logger: AppLogger = NoOpAppLogger,
) {
    private val file = AtomicFile(File(paths.filesDir, "state.json"))
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    fun readResult(): XrayStateReadResult {
        if (!file.exists()) return XrayStateReadResult.Absent
        return runCatching {
            val encoded = file.openRead().bufferedReader().use { it.readText() }
            json.decodeFromString<XrayState>(encoded)
        }.fold(
            onSuccess = { XrayStateReadResult.Present(it) },
            onFailure = { error ->
                logger.w(TAG, "state.json exists but could not be read", error)
                XrayStateReadResult.Unreadable
            },
        )
    }

    fun read(): XrayState? = (readResult() as? XrayStateReadResult.Present)?.state

    fun write(state: XrayState) {
        file.writeBytes(json.encodeToString(state).toByteArray())
    }

    fun delete() {
        file.delete()
    }

    private companion object {
        private const val TAG = "StateFile"
    }
}
