package com.material.xray.core.connection.routing

import com.material.xray.core.model.appUidRangeForProfile
import com.material.xray.core.model.isApplicationUid
import com.material.xray.core.model.profileIdForUid
import com.material.xray.core.root.RootShell
import com.material.xray.core.root.shellQuote
import com.material.xray.core.xray.FirewallCommands
import com.material.xray.core.xray.FirewallCommands.IPV4
import com.material.xray.core.xray.FirewallCommands.IPV6
import com.material.xray.core.xray.LocalAddressChangeTracker
import com.material.xray.core.xray.LocalAddresses
import com.material.xray.core.xray.appTunAddressCidr
import com.material.xray.core.xray.appTunIpv6AddressCidr
import com.material.xray.core.xray.shellAnd

class TunManager internal constructor(
    private val executeCommand: suspend (String) -> RootShell.Result,
) {
    constructor(shell: RootShell) : this(executeCommand = { command -> shell.execute(command) })

    private val localAddressTracker = LocalAddressChangeTracker()

    @Volatile private var activeTetherConfig: TetherConfig? = null

    @Volatile private var restoredDynamicLocalAddresses: Boolean = false
    private var installedLocalAddresses: List<String> = emptyList()

    fun usesDynamicLocalAddresses(): Boolean = activeTetherConfig?.dynamicLocalAddresses ?: restoredDynamicLocalAddresses

    fun restoreTetherDynamicLocalAddresses(dynamicLocalAddresses: Boolean) {
        restoredDynamicLocalAddresses = dynamicLocalAddresses
    }

    suspend fun supportsDynamicLocalAddresses(includeIpv6: Boolean): Boolean {
        val tools = if (includeIpv6) FirewallCommands.tools else listOf(IPV4)
        val tables = listOf("mangle", "nat")
        return tools.all { tool ->
            tables.all { table ->
                executeCommand(
                    FirewallCommands.localAddressMatchProbeCommand(
                        tool = tool,
                        table = table,
                        chain = TETHER_ADDRTYPE_PROBE_CHAIN,
                    ),
                ).isSuccess
            }
        }
    }

    suspend fun localAddressesChanged(): Boolean {
        if (usesDynamicLocalAddresses()) return false
        return localAddressTracker.hasStableChange(
            LocalAddresses.read(localAddressTracker.includeIpv6, executeCommand),
        )
    }

    suspend fun refreshTetherAddresses(): TetherAddressRefreshResult {
        val config = activeTetherConfig
            ?: return TetherAddressRefreshResult(success = false, error = "TUN tether configuration is not active")
        if (config.dynamicLocalAddresses) {
            return TetherAddressRefreshResult(success = true)
        }
        val newAddresses = LocalAddresses.read(config.allowIpv6, executeCommand)
        val previous = installedLocalAddresses
        val added = newAddresses - previous.toSet()
        val removed = previous - newAddresses.toSet()
        val command = tetherAddressRefreshCommand(config, newAddresses)
        val result = executeCommand(command)
        if (!result.isSuccess) {
            return TetherAddressRefreshResult(
                success = false,
                added = added,
                removed = removed,
                error = result.toRoutingError("tether address refresh").error,
            )
        }
        installedLocalAddresses = newAddresses
        localAddressTracker.markInstalled(newAddresses, config.allowIpv6)
        return TetherAddressRefreshResult(success = true, added = added, removed = removed)
    }

    private data class TetherConfig(
        val tunName: String,
        val upstreamInterface: String,
        val allowIpv6: Boolean,
        val bypassLan: Boolean,
        val dynamicLocalAddresses: Boolean,
        val fakeDnsIpv4Pool: String?,
        val fakeDnsIpv6Pool: String?,
    )

    data class TetherAddressRefreshResult(
        val success: Boolean,
        val added: List<String> = emptyList(),
        val removed: List<String> = emptyList(),
        val error: String? = null,
    )

    data class PhysicalRoute(
        val dev: String,
        val gateway: String?,
        val table: String?,
    )

    data class RoutingResult(
        val success: Boolean,
        val error: String? = null,
        val tetherDynamicLocalAddresses: Boolean? = null,
        val tetherLocalAddressCount: Int = 0,
    )

    data class TunSetupResult(
        val success: Boolean,
        val processExited: Boolean = false,
        val error: String? = null,
    )

    /**
     * An app group sharing the one TUN interface. Its table routes into that interface with the
     * group's own source address, which is how Xray tells the groups apart.
     */
    data class AppTunRoute(
        val index: Int,
        val routeTable: Int,
        val uids: Set<Int>,
    )

    suspend fun findAvailableWlanName(): String? {
        val result = executeCommand("ip -o link show 2>/dev/null")
        if (!result.isSuccess) return null

        val interfaceNames = result.output.lineSequence().mapNotNull(::parseLinkInterfaceName)
        return nextAvailableWlanName(interfaceNames)
    }

    /**
     * Waits for the core's TUN interface and gives it one address per family for the main route
     * plus one for each of [appRouteCount] app groups.
     */
    suspend fun configureTun(
        tunName: String,
        appRouteCount: Int = 0,
        allowIpv6: Boolean = false,
        processId: Int? = null,
        isProcessAlive: suspend () -> Boolean = { true },
    ): TunSetupResult {
        val quotedTunName = shellQuote(tunName)
        val addressCidrs = tunAddressCidrs(appRouteCount)
        val ipv6AddressCidrs = if (allowIpv6) tunIpv6AddressCidrs(appRouteCount) else emptyList()
        val upCommand = buildList {
            if (ipv6AddressCidrs.isNotEmpty()) {
                val disableIpv6Path = shellQuote("/proc/sys/net/ipv6/conf/$tunName/disable_ipv6")
                add("{ [ ! -e $disableIpv6Path ] || echo 0 > $disableIpv6Path; } 2>/dev/null || true")
            }
            addressCidrs.forEach { add("ip addr replace ${shellQuote(it)} dev $quotedTunName") }
            // Without nodad an address stays tentative for a while, and a route cannot use a
            // tentative address as its source.
            ipv6AddressCidrs.forEach { add("ip -6 addr replace ${shellQuote(it)} dev $quotedTunName nodad") }
            add("ip link set $quotedTunName up")
        }.shellAnd()
        if (processId != null) {
            val setupCommand = "i=0; while [ \$i -lt $TUN_WAIT_ATTEMPTS ]; do " +
                "kill -0 $processId 2>/dev/null || exit $TUN_PROCESS_EXIT_CODE; " +
                "if ip link show $quotedTunName >/dev/null 2>&1; then $upCommand; exit \$?; fi; " +
                "sleep ${TUN_WAIT_POLL_INTERVAL_MS / 1_000.0}; i=\$((i + 1)); done; " +
                "exit $TUN_WAIT_TIMEOUT_EXIT_CODE"
            val result = executeCommand(setupCommand)
            when {
                result.isSuccess -> Unit

                result.exitCode == TUN_PROCESS_EXIT_CODE -> return TunSetupResult(success = false, processExited = true)

                result.exitCode == TUN_WAIT_TIMEOUT_EXIT_CODE -> {
                    return if (isProcessAlive()) {
                        TunSetupResult(success = false, error = "TUN interface $tunName did not come up within timeout")
                    } else {
                        TunSetupResult(success = false, processExited = true)
                    }
                }

                else -> return TunSetupResult(success = false, error = result.toCommandError(upCommand))
            }
        } else {
            val waitResult = waitForTunInChunks(quotedTunName, upCommand, isProcessAlive)
            if (waitResult != null) return waitResult
        }

        if (ipv6AddressCidrs.isNotEmpty()) {
            val inspectCommand = "ip -6 addr show dev $quotedTunName"
            val inspectResult = executeCommand(inspectCommand)
            val missing = ipv6AddressCidrs.firstOrNull { cidr ->
                inspectResult.output.lineSequence().none { line ->
                    val normalized = line.trim()
                    normalized.startsWith("inet6 $cidr ") &&
                        "tentative" !in normalized &&
                        "dadfailed" !in normalized
                }
            }
            if (!inspectResult.isSuccess || missing != null) {
                val detail = inspectResult.toCommandError(inspectCommand)
                return TunSetupResult(
                    success = false,
                    error = "IPv6 address ${missing ?: ipv6AddressCidrs.first()} was not configured on $tunName: $detail",
                )
            }
        }

        return TunSetupResult(success = true)
    }

    private suspend fun waitForTunInChunks(
        quotedTunName: String,
        upCommand: String,
        isProcessAlive: suspend () -> Boolean,
    ): TunSetupResult? {
        var configured = false
        repeat(TUN_WAIT_ATTEMPTS / TUN_WAIT_CHUNK_ATTEMPTS) {
            if (configured) return@repeat
            val setupCommand = "i=0; while [ \$i -lt $TUN_WAIT_CHUNK_ATTEMPTS ]; do " +
                "if ip link show $quotedTunName >/dev/null 2>&1; then $upCommand; exit \$?; fi; " +
                "sleep ${TUN_WAIT_POLL_INTERVAL_MS / 1_000.0}; i=\$((i + 1)); done; " +
                "exit $TUN_WAIT_TIMEOUT_EXIT_CODE"
            val upResult = executeCommand(setupCommand)
            if (upResult.isSuccess) {
                configured = true
                return@repeat
            }
            if (upResult.exitCode != TUN_WAIT_TIMEOUT_EXIT_CODE) {
                return TunSetupResult(success = false, error = upResult.toCommandError(upCommand))
            }
            if (!isProcessAlive()) return TunSetupResult(success = false, processExited = true)
        }
        if (!configured) {
            return TunSetupResult(success = false, error = "TUN interface $quotedTunName did not come up within timeout")
        }
        return null
    }

    suspend fun detectPhysicalRoute(tunName: String): PhysicalRoute? {
        detectPhysicalRouteFromRouteGet(tunName)?.let { return it }

        val result = executeCommand("ip route show table all 2>/dev/null | grep '^default '")
        return result.output
            .lineSequence()
            .mapNotNull { parseDefaultRoute(it) }
            .sortedWith(compareByDescending<PhysicalRoute> { it.gateway != null }.thenBy { it.dev })
            .firstOrNull { route ->
                route.dev != tunName &&
                    !route.dev.startsWith("tun") &&
                    !route.dev.startsWith("xray") &&
                    route.dev != "dummy0"
            }
    }

    private suspend fun detectPhysicalRouteFromRouteGet(tunName: String): PhysicalRoute? {
        val result = executeCommand("ip route get 1.1.1.1 2>/dev/null")
        if (!result.isSuccess) return null

        return result.output
            .lineSequence()
            .mapNotNull { parseDefaultRoute(it) }
            .firstOrNull { route ->
                route.dev != tunName &&
                    !route.dev.startsWith("tun") &&
                    !route.dev.startsWith("xray") &&
                    route.dev != "dummy0"
            }
    }

    suspend fun applyRouting(
        tunName: String,
        fwmark: Int,
        routeTable: Int,
        bypassTable: Int,
        physicalRoute: PhysicalRoute,
        allowIpv6: Boolean,
        bypassUids: Set<Int>,
        appTunRoutes: List<AppTunRoute> = emptyList(),
        managedAppRouteCount: Int = appTunRoutes.size,
        routeProfileIds: Set<Int> = setOf(0),
        tunnelTetheredClients: Boolean = false,
        bypassLan: Boolean = true,
        cleanExistingState: Boolean = true,
        fakeDnsIpv4Pool: String? = null,
        fakeDnsIpv6Pool: String? = null,
        blockedUids: Set<Int> = emptySet(),
    ): RoutingResult {
        val managedAppTables = appRouteTables(routeTable, managedAppRouteCount)
            .plus(appTunRoutes.map { it.routeTable })
            .distinct()
        val appUids = appTunRoutes.flatMap { it.uids }.toSet()
        val effectiveBlockedUids = blockedUids - bypassUids
        val routedProfileIds = (routeProfileIds + (bypassUids + effectiveBlockedUids + appUids).map(::profileIdForUid))
            .filter { it >= 0 }
            .toSet()
            .ifEmpty { setOf(0) }
        val updateGuardTable = routeTable + UPDATE_GUARD_ROUTE_TABLE_OFFSET
        val blockTable = routeTable + BLOCK_ROUTE_TABLE_OFFSET

        val guardResult = installRoutingUpdateGuard(updateGuardTable, routedProfileIds, bypassUids)
        if (!guardResult.success) return guardResult

        val uidRoutingCommands = defaultUidRoutingRuleCommands(
            routeTable = routeTable,
            bypassUids = bypassUids + effectiveBlockedUids + appUids,
            profileIds = routedProfileIds,
        ).toMutableList()
        if (effectiveBlockedUids.isNotEmpty()) {
            uidRoutingCommands += includedUidRoutingRuleCommands(
                routeTable = blockTable,
                uids = effectiveBlockedUids,
                priority = BLOCK_UID_RULE_PRIORITY,
            )
        }
        appTunRoutes.forEach { route ->
            uidRoutingCommands += includedUidRoutingRuleCommands(
                routeTable = route.routeTable,
                uids = route.uids,
                priority = APP_UID_RULE_PRIORITY,
            )
        }
        if (tunnelTetheredClients) {
            uidRoutingCommands += tetherRoutingRuleCommand(routeTable)
        }

        val ipv6UidRoutingCommands = defaultUidRoutingRuleCommands(
            routeTable = routeTable,
            bypassUids = bypassUids + effectiveBlockedUids + appUids,
            profileIds = routedProfileIds,
            ruleCommand = "ip -6 rule",
        ).toMutableList()
        if (effectiveBlockedUids.isNotEmpty()) {
            ipv6UidRoutingCommands += includedUidRoutingRuleCommands(
                routeTable = blockTable,
                uids = effectiveBlockedUids,
                priority = BLOCK_UID_RULE_PRIORITY,
                ruleCommand = "ip -6 rule",
            )
        }
        appTunRoutes.forEach { route ->
            ipv6UidRoutingCommands += includedUidRoutingRuleCommands(
                routeTable = route.routeTable,
                uids = route.uids,
                priority = APP_UID_RULE_PRIORITY,
                ruleCommand = "ip -6 rule",
            )
        }
        if (tunnelTetheredClients) {
            ipv6UidRoutingCommands += tetherRoutingRuleCommand(routeTable, ruleCommand = "ip -6 rule")
        }

        val bypassRoute = physicalBypassRouteCommand(bypassTable, physicalRoute)
        val routeTables = listOf(bypassTable, routeTable, blockTable) + managedAppTables
        if (cleanExistingState) {
            val setupCommands = buildList {
                add(tetherCleanupCommand())
                add("ip rule del fwmark $fwmark table $bypassTable prio 10 2>/dev/null || true")
                add(removeManagedRoutingTablesCommand(routeTables, "ip rule"))
                add(removeManagedRoutingTablesCommand(routeTables, "ip -6 rule"))
                add(flushRouteTablesCommand(routeTables, "ip route"))
                add(flushRouteTablesCommand(routeTables, "ip -6 route"))
            }.shellAnd()
            val cleanupResult = executeCommand(setupCommands)
            if (!cleanupResult.isSuccess) return cleanupResult.toRoutingError("stale IP routing cleanup")
        }
        val ipv4Setup = buildList {
            add(bypassRoute.removePrefix("ip "))
            add("rule add fwmark $fwmark table $bypassTable prio 10")
            add("route replace default dev $tunName src ${DEFAULT_TUN_ADDRESS_CIDR.address()} table $routeTable")
            if (effectiveBlockedUids.isNotEmpty()) {
                add("route replace unreachable default table $blockTable")
            }
            appTunRoutes.forEach { route ->
                add("route replace default dev $tunName src ${appTunAddressCidr(route.index).address()} table ${route.routeTable}")
            }
            addAll(uidRoutingCommands.map { it.removePrefix("ip ") })
        }
        val ipv6Setup = buildList {
            add(ipv6TunRouteCommand(tunName, DEFAULT_TUN_IPV6_ADDRESS_CIDR, routeTable, allowIpv6).removePrefix("ip -6 "))
            if (effectiveBlockedUids.isNotEmpty()) {
                add("route replace unreachable default table $blockTable")
            }
            appTunRoutes.forEach { route ->
                add(
                    ipv6TunRouteCommand(tunName, appTunIpv6AddressCidr(route.index), route.routeTable, allowIpv6)
                        .removePrefix("ip -6 "),
                )
            }
            addAll(ipv6UidRoutingCommands.map { it.removePrefix("ip -6 ") })
        }
        val setupCommand = ipBatchCommand(ipv4Setup, ipv6 = false) + " && " + ipBatchCommand(ipv6Setup, ipv6 = true)
        val setupResult = executeCommand(setupCommand)
        if (!setupResult.isSuccess) return setupResult.toRoutingError("IP routing setup")

        var tetherDynamicLocalAddresses: Boolean? = null
        var tetherLocalAddressCount = 0
        if (tunnelTetheredClients) {
            val dynamicLocalAddresses = supportsDynamicLocalAddresses(allowIpv6)
            val addresses = if (dynamicLocalAddresses) emptyList() else LocalAddresses.read(allowIpv6, executeCommand)
            val tetherCommand = tetherSetupCommand(
                tunName = tunName,
                upstreamInterface = physicalRoute.dev,
                allowIpv6 = allowIpv6,
                bypassLan = bypassLan,
                localAddresses = addresses,
                dynamicLocalAddresses = dynamicLocalAddresses,
                fakeDnsIpv4Pool = fakeDnsIpv4Pool,
                fakeDnsIpv6Pool = fakeDnsIpv6Pool,
            )
            val tetherResult = executeCommand(tetherCommand)
            if (!tetherResult.isSuccess) return tetherResult.toRoutingError("tether routing setup")
            activeTetherConfig = TetherConfig(
                tunName = tunName,
                upstreamInterface = physicalRoute.dev,
                allowIpv6 = allowIpv6,
                bypassLan = bypassLan,
                dynamicLocalAddresses = dynamicLocalAddresses,
                fakeDnsIpv4Pool = fakeDnsIpv4Pool,
                fakeDnsIpv6Pool = fakeDnsIpv6Pool,
            )
            restoredDynamicLocalAddresses = dynamicLocalAddresses
            installedLocalAddresses = addresses
            if (!dynamicLocalAddresses) {
                localAddressTracker.markInstalled(addresses, allowIpv6)
            }
            tetherDynamicLocalAddresses = dynamicLocalAddresses
            tetherLocalAddressCount = addresses.size
        } else {
            activeTetherConfig = null
            restoredDynamicLocalAddresses = false
            installedLocalAddresses = emptyList()
        }

        val guardRemoval = removeRoutingUpdateGuard(updateGuardTable, routedProfileIds, bypassUids)
        return if (guardRemoval.success) {
            guardRemoval.copy(
                tetherDynamicLocalAddresses = tetherDynamicLocalAddresses,
                tetherLocalAddressCount = tetherLocalAddressCount,
            )
        } else {
            guardRemoval
        }
    }

    suspend fun replacePhysicalBypassRoute(
        bypassTable: Int,
        physicalRoute: PhysicalRoute,
    ): RoutingResult {
        val command = physicalBypassRouteCommand(bypassTable, physicalRoute)
        val result = executeCommand(command)
        return if (result.isSuccess) RoutingResult(success = true) else result.toRoutingError(command)
    }

    fun routingRemovalCommand(
        fwmark: Int,
        routeMark: Int,
        routeTable: Int,
        tunName: String,
        managedAppRouteCount: Int,
    ): String {
        val bypassTable = routeTable + 1
        val updateGuardTable = routeTable + UPDATE_GUARD_ROUTE_TABLE_OFFSET
        val blockTable = routeTable + BLOCK_ROUTE_TABLE_OFFSET
        val appTables = appRouteTables(routeTable, managedAppRouteCount)
        val routeTables = listOf(bypassTable, routeTable, updateGuardTable, blockTable) + appTables
        val commands = listOf(
            tetherCleanupCommand(),
            "ip rule del fwmark $fwmark table main prio 10 2>/dev/null || true",
            "ip rule del fwmark $fwmark table $bypassTable prio 10 2>/dev/null || true",
            "ip rule del fwmark $routeMark table $routeTable prio 20 2>/dev/null || true",
            removeManagedRoutingTablesCommand(routeTables, "ip rule"),
            removeManagedRoutingTablesCommand(routeTables, "ip -6 rule"),
            flushRouteTablesCommand(routeTables, "ip route"),
            flushRouteTablesCommand(routeTables, "ip -6 route"),
            managedLinkRemovalCommand(listOf(tunName)),
        )
        return "status=0; " +
            commands.joinToString("; ") { command -> "( $command ) || status=1" } +
            "; exit \$status"
    }

    private fun defaultUidRoutingRuleCommands(
        routeTable: Int,
        bypassUids: Set<Int>,
        profileIds: Set<Int>,
        ruleCommand: String = "ip rule",
        priority: Int = DEFAULT_UID_RULE_PRIORITY,
    ): List<String> = routedUidRanges(bypassUids, profileIds).map { range ->
        uidRoutingRuleCommand(
            start = range.first,
            end = range.last,
            routeTable = routeTable,
            priority = priority,
            ruleCommand = ruleCommand,
        )
    }

    private fun routedUidRanges(
        bypassUids: Set<Int>,
        profileIds: Set<Int>,
    ): List<IntRange> {
        val ranges = mutableListOf<IntRange>()
        profileIds.toSortedSet().forEach { profileId ->
            val profileRange = appUidRangeForProfile(profileId)
            val excluded = bypassUids
                .filter { it in profileRange }
                .toSortedSet()
            var start = profileRange.first
            for (uid in excluded) {
                if (start < uid) {
                    ranges += start..(uid - 1)
                }
                start = uid + 1
            }
            if (start <= profileRange.last) {
                ranges += start..profileRange.last
            }
        }
        return ranges
    }

    private fun includedUidRoutingRuleCommands(
        routeTable: Int,
        uids: Set<Int>,
        priority: Int,
        ruleCommand: String = "ip rule",
    ): List<String> = includedUidRanges(uids).map { range ->
        uidRoutingRuleCommand(range.first, range.last, routeTable, priority, ruleCommand)
    }

    private fun includedUidRanges(uids: Set<Int>): List<IntRange> {
        val included = uids.filter(::isApplicationUid).toSortedSet()
        if (included.isEmpty()) return emptyList()

        val ranges = mutableListOf<IntRange>()
        var start = included.first()
        var previous = start
        included.drop(1).forEach { uid ->
            if (uid == previous + 1) {
                previous = uid
            } else {
                ranges += start..previous
                start = uid
                previous = uid
            }
        }
        ranges += start..previous
        return ranges
    }

    private fun uidRoutingRuleCommand(
        start: Int,
        end: Int,
        routeTable: Int,
        priority: Int = DEFAULT_UID_RULE_PRIORITY,
        ruleCommand: String = "ip rule",
    ): String = "$ruleCommand add iif lo uidrange $start-$end table $routeTable prio $priority"

    private fun tetherRoutingRuleCommand(routeTable: Int, ruleCommand: String = "ip rule"): String = "$ruleCommand add fwmark $TETHER_MARK_HEX/$TETHER_MARK_HEX table $routeTable prio $TETHER_RULE_PRIORITY"

    private fun tetherSetupCommand(
        tunName: String,
        upstreamInterface: String,
        allowIpv6: Boolean,
        bypassLan: Boolean,
        localAddresses: List<String>,
        dynamicLocalAddresses: Boolean = false,
        fakeDnsIpv4Pool: String? = null,
        fakeDnsIpv6Pool: String? = null,
    ): String {
        val tun = shellQuote(tunName)
        val upstream = shellQuote(upstreamInterface)
        val ipv4Lan = subtractCidrs(IPV4_LAN_CIDRS.takeIf { bypassLan }.orEmpty(), listOfNotNull(fakeDnsIpv4Pool))
        val ipv6Lan = subtractCidrs(IPV6_LAN_CIDRS.takeIf { bypassLan }.orEmpty(), listOfNotNull(fakeDnsIpv6Pool.takeIf { allowIpv6 }))
        val ipv4BypassCidrs = IPV4_ALWAYS_BYPASS_CIDRS + ipv4Lan
        val ipv6BypassCidrs = IPV6_ALWAYS_BYPASS_CIDRS + ipv6Lan
        return buildList {
            add("echo 0 > ${shellQuote("/proc/sys/net/ipv4/conf/$tunName/rp_filter")} 2>/dev/null || true")
            addAll(tetherMangleSetup(IPV4, tun, upstream, ipv4BypassCidrs, localAddresses, dynamicLocalAddresses))
            addAll(tetherDnsSetup(IPV4, TETHER_DNS_IPV4, localAddresses, dynamicLocalAddresses))
            addAll(
                tetherForwardSetup(
                    IPV4,
                    tun,
                    upstream,
                    allowTraffic = true,
                    bypassCidrs = ipv4BypassCidrs,
                ),
            )
            if (allowIpv6) {
                addAll(tetherMangleSetup(IPV6, tun, upstream, ipv6BypassCidrs, localAddresses, dynamicLocalAddresses))
                addAll(tetherDnsSetup(IPV6, TETHER_DNS_IPV6, localAddresses, dynamicLocalAddresses))
            }
            addAll(tetherForwardSetup(IPV6, tun, upstream, allowIpv6, ipv6BypassCidrs))
        }.shellAnd()
    }

    private fun tetherAddressRefreshCommand(config: TetherConfig, localAddresses: List<String>): String {
        val tun = shellQuote(config.tunName)
        val upstream = shellQuote(config.upstreamInterface)
        val ipv4Lan = subtractCidrs(IPV4_LAN_CIDRS.takeIf { config.bypassLan }.orEmpty(), listOfNotNull(config.fakeDnsIpv4Pool))
        val ipv6Lan = subtractCidrs(IPV6_LAN_CIDRS.takeIf { config.bypassLan }.orEmpty(), listOfNotNull(config.fakeDnsIpv6Pool.takeIf { config.allowIpv6 }))
        val ipv4BypassCidrs = IPV4_ALWAYS_BYPASS_CIDRS + ipv4Lan
        val ipv6BypassCidrs = IPV6_ALWAYS_BYPASS_CIDRS + ipv6Lan
        return buildList {
            addAll(
                tetherChainSwap(
                    tool = IPV4,
                    table = "mangle",
                    liveChain = TETHER_PREROUTING_CHAIN,
                    stagingChain = TETHER_PREROUTING_STAGING_CHAIN,
                    rules = tetherMangleRules(IPV4, TETHER_PREROUTING_STAGING_CHAIN, tun, upstream, ipv4BypassCidrs, localAddresses, dynamicLocalAddresses = false),
                ),
            )
            addAll(
                tetherChainSwap(
                    tool = IPV4,
                    table = "nat",
                    liveChain = TETHER_DNS_CHAIN,
                    stagingChain = TETHER_DNS_STAGING_CHAIN,
                    rules = tetherDnsRules(IPV4, TETHER_DNS_STAGING_CHAIN, TETHER_DNS_IPV4, localAddresses, dynamicLocalAddresses = false),
                ),
            )
            if (config.allowIpv6) {
                addAll(
                    tetherChainSwap(
                        tool = IPV6,
                        table = "mangle",
                        liveChain = TETHER_PREROUTING_CHAIN,
                        stagingChain = TETHER_PREROUTING_STAGING_CHAIN,
                        rules = tetherMangleRules(IPV6, TETHER_PREROUTING_STAGING_CHAIN, tun, upstream, ipv6BypassCidrs, localAddresses, dynamicLocalAddresses = false),
                    ),
                )
                addAll(
                    tetherChainSwap(
                        tool = IPV6,
                        table = "nat",
                        liveChain = TETHER_DNS_CHAIN,
                        stagingChain = TETHER_DNS_STAGING_CHAIN,
                        rules = tetherDnsRules(IPV6, TETHER_DNS_STAGING_CHAIN, TETHER_DNS_IPV6, localAddresses, dynamicLocalAddresses = false),
                    ),
                )
            }
        }.shellAnd()
    }

    private fun tetherChainSwap(
        tool: String,
        table: String,
        liveChain: String,
        stagingChain: String,
        rules: List<String>,
    ): List<String> = buildList {
        add("while $tool -t $table -D PREROUTING -j $stagingChain 2>/dev/null; do :; done")
        add("$tool -t $table -F $stagingChain 2>/dev/null || true")
        add("$tool -t $table -X $stagingChain 2>/dev/null || true")
        add("$tool -t $table -N $stagingChain")
        addAll(rules)
        add("$tool -t $table -I PREROUTING 1 -j $stagingChain")
        add("while $tool -t $table -D PREROUTING -j $liveChain 2>/dev/null; do :; done")
        add("$tool -t $table -F $liveChain 2>/dev/null || true")
        add("$tool -t $table -X $liveChain 2>/dev/null || true")
        add("$tool -t $table -E $stagingChain $liveChain")
    }

    private fun tetherMangleSetup(
        tool: String,
        tunName: String,
        upstreamInterface: String,
        bypassCidrs: List<String>,
        localAddresses: List<String>,
        dynamicLocalAddresses: Boolean,
    ): List<String> = buildList {
        add("$tool -t mangle -N $TETHER_PREROUTING_CHAIN")
        addAll(
            tetherMangleRules(
                tool = tool,
                chain = TETHER_PREROUTING_CHAIN,
                tunName = tunName,
                upstreamInterface = upstreamInterface,
                bypassCidrs = bypassCidrs,
                localAddresses = localAddresses,
                dynamicLocalAddresses = dynamicLocalAddresses,
            ),
        )
        add("$tool -t mangle -I PREROUTING 1 -j $TETHER_PREROUTING_CHAIN")
    }

    private fun tetherMangleRules(
        tool: String,
        chain: String,
        tunName: String,
        upstreamInterface: String,
        bypassCidrs: List<String>,
        localAddresses: List<String>,
        dynamicLocalAddresses: Boolean,
    ): List<String> = buildList {
        add("$tool -t mangle -A $chain -i $tunName -j RETURN")
        add("$tool -t mangle -A $chain -i $upstreamInterface -j RETURN")
        for (protocol in listOf("tcp", "udp")) {
            add(
                "$tool -t mangle -A $chain -p $protocol --dport 53 " +
                    "-j MARK --set-xmark $TETHER_MARK_HEX/$TETHER_MARK_HEX",
            )
        }
        if (dynamicLocalAddresses) {
            add("$tool -t mangle -A $chain -m addrtype --dst-type LOCAL -j RETURN")
        } else {
            LocalAddresses.forTool(localAddresses, tool).forEach { address ->
                add("$tool -t mangle -A $chain -d $address -j RETURN")
            }
        }
        bypassCidrs.forEach { cidr ->
            add("$tool -t mangle -A $chain -d $cidr -j RETURN")
        }
        add(
            "$tool -t mangle -A $chain " +
                "-j MARK --set-xmark $TETHER_MARK_HEX/$TETHER_MARK_HEX",
        )
    }

    private fun tetherDnsSetup(
        tool: String,
        destination: String,
        localAddresses: List<String>,
        dynamicLocalAddresses: Boolean,
    ): List<String> = buildList {
        add("$tool -t nat -N $TETHER_DNS_CHAIN")
        addAll(tetherDnsRules(tool, TETHER_DNS_CHAIN, destination, localAddresses, dynamicLocalAddresses))
        add("$tool -t nat -I PREROUTING 1 -j $TETHER_DNS_CHAIN")
    }

    private fun tetherDnsRules(
        tool: String,
        chain: String,
        destination: String,
        localAddresses: List<String>,
        dynamicLocalAddresses: Boolean,
    ): List<String> = buildList {
        if (dynamicLocalAddresses) {
            for (protocol in listOf("tcp", "udp")) {
                add(
                    "$tool -t nat -A $chain -m mark --mark $TETHER_MARK_HEX/$TETHER_MARK_HEX " +
                        "-m addrtype --dst-type LOCAL -p $protocol --dport 53 -j DNAT --to-destination $destination",
                )
            }
        } else {
            LocalAddresses.forTool(localAddresses, tool).forEach { address ->
                for (protocol in listOf("tcp", "udp")) {
                    add(
                        "$tool -t nat -A $chain -m mark --mark $TETHER_MARK_HEX/$TETHER_MARK_HEX " +
                            "-d $address -p $protocol --dport 53 -j DNAT --to-destination $destination",
                    )
                }
            }
        }
    }

    private fun tetherForwardSetup(
        tool: String,
        tunName: String,
        upstreamInterface: String,
        allowTraffic: Boolean,
        bypassCidrs: List<String>,
    ): List<String> = buildList {
        add("$tool -t filter -N $TETHER_FORWARD_CHAIN")
        add("$tool -t filter -A $TETHER_FORWARD_CHAIN -i $upstreamInterface -j RETURN")
        add("$tool -t filter -A $TETHER_FORWARD_CHAIN -i $tunName -j ACCEPT")
        if (allowTraffic) {
            add("$tool -t filter -A $TETHER_FORWARD_CHAIN -o $tunName -j ACCEPT")
            bypassCidrs.forEach { cidr ->
                add("$tool -t filter -A $TETHER_FORWARD_CHAIN -d $cidr -j RETURN")
            }
            val reject = if (tool.startsWith("ip6tables")) {
                "REJECT --reject-with icmp6-no-route"
            } else {
                "REJECT --reject-with icmp-net-unreachable"
            }
            add("$tool -t filter -A $TETHER_FORWARD_CHAIN -j $reject")
        } else {
            for (protocol in listOf("tcp", "udp")) {
                add(
                    "$tool -t filter -A $TETHER_FORWARD_CHAIN -p $protocol --dport 53 " +
                        "-j REJECT --reject-with icmp6-no-route",
                )
            }

            bypassCidrs.forEach { cidr ->
                add("$tool -t filter -A $TETHER_FORWARD_CHAIN -d $cidr -j RETURN")
            }
            add("$tool -t filter -A $TETHER_FORWARD_CHAIN -j REJECT --reject-with icmp6-no-route")
        }
        add("$tool -t filter -I FORWARD 1 -j $TETHER_FORWARD_CHAIN")
        if (!allowTraffic) {
            add("$tool -t filter -N $TETHER_INPUT_CHAIN")
            add("$tool -t filter -A $TETHER_INPUT_CHAIN -i $upstreamInterface -j RETURN")
            add("$tool -t filter -A $TETHER_INPUT_CHAIN -i $tunName -j RETURN")
            for (protocol in listOf("tcp", "udp")) {
                add("$tool -t filter -A $TETHER_INPUT_CHAIN -p $protocol --dport 53 -j REJECT --reject-with icmp6-no-route")
            }
            add("$tool -t filter -I INPUT 1 -j $TETHER_INPUT_CHAIN")
        }
    }

    private fun tetherCleanupCommand(): String = buildList {
        for (tool in listOf(IPV4, IPV6)) {
            val saveTool = tool.substringBefore(' ') + "-save"
            val cleanup = listOf(
                "while $tool -t mangle -D PREROUTING -j $TETHER_PREROUTING_CHAIN 2>/dev/null; do :; done",
                "while $tool -t mangle -D PREROUTING -j $TETHER_PREROUTING_STAGING_CHAIN 2>/dev/null; do :; done",
                "$tool -t mangle -F $TETHER_PREROUTING_CHAIN 2>/dev/null || true",
                "$tool -t mangle -X $TETHER_PREROUTING_CHAIN 2>/dev/null || true",
                "$tool -t mangle -F $TETHER_PREROUTING_STAGING_CHAIN 2>/dev/null || true",
                "$tool -t mangle -X $TETHER_PREROUTING_STAGING_CHAIN 2>/dev/null || true",
                "$tool -t mangle -F $TETHER_ADDRTYPE_PROBE_CHAIN 2>/dev/null || true",
                "$tool -t mangle -X $TETHER_ADDRTYPE_PROBE_CHAIN 2>/dev/null || true",
                "while $tool -t nat -D PREROUTING -j $TETHER_DNS_CHAIN 2>/dev/null; do :; done",
                "while $tool -t nat -D PREROUTING -j $TETHER_DNS_STAGING_CHAIN 2>/dev/null; do :; done",
                "$tool -t nat -F $TETHER_DNS_CHAIN 2>/dev/null || true",
                "$tool -t nat -X $TETHER_DNS_CHAIN 2>/dev/null || true",
                "$tool -t nat -F $TETHER_DNS_STAGING_CHAIN 2>/dev/null || true",
                "$tool -t nat -X $TETHER_DNS_STAGING_CHAIN 2>/dev/null || true",
                "$tool -t nat -F $TETHER_ADDRTYPE_PROBE_CHAIN 2>/dev/null || true",
                "$tool -t nat -X $TETHER_ADDRTYPE_PROBE_CHAIN 2>/dev/null || true",
                "while $tool -t filter -D INPUT -j $TETHER_INPUT_CHAIN 2>/dev/null; do :; done",
                "$tool -t filter -F $TETHER_INPUT_CHAIN 2>/dev/null || true",
                "$tool -t filter -X $TETHER_INPUT_CHAIN 2>/dev/null || true",
                "while $tool -t filter -D INPUT -j $TETHER_FORWARD_CHAIN 2>/dev/null; do :; done",
                "while $tool -t filter -D FORWARD -j $TETHER_FORWARD_CHAIN 2>/dev/null; do :; done",
                "$tool -t filter -F $TETHER_FORWARD_CHAIN 2>/dev/null || true",
                "$tool -t filter -X $TETHER_FORWARD_CHAIN 2>/dev/null || true",
                FirewallCommands.absentChains(listOf(TETHER_INPUT_CHAIN, TETHER_FORWARD_CHAIN), tables = listOf("filter"), tools = listOf(tool)),
                "! $tool -t filter -C INPUT -j $TETHER_INPUT_CHAIN 2>/dev/null && " +
                    "! $tool -t mangle -C PREROUTING -j $TETHER_PREROUTING_CHAIN 2>/dev/null && " +
                    "! $tool -t mangle -C PREROUTING -j $TETHER_PREROUTING_STAGING_CHAIN 2>/dev/null && " +
                    "! $tool -t nat -C PREROUTING -j $TETHER_DNS_CHAIN 2>/dev/null && " +
                    "! $tool -t nat -C PREROUTING -j $TETHER_DNS_STAGING_CHAIN 2>/dev/null && " +
                    "! $tool -t filter -C INPUT -j $TETHER_FORWARD_CHAIN 2>/dev/null && " +
                    "! $tool -t filter -C FORWARD -j $TETHER_FORWARD_CHAIN 2>/dev/null",
            ).joinToString("; ")
            add(
                "if rules=\$($saveTool 2>/dev/null); then " +
                    "case \"\$rules\" in *$TETHER_PREROUTING_CHAIN*|*$TETHER_PREROUTING_STAGING_CHAIN*|" +
                    "*$TETHER_DNS_CHAIN*|*$TETHER_DNS_STAGING_CHAIN*|*$TETHER_ADDRTYPE_PROBE_CHAIN*|" +
                    "*$TETHER_FORWARD_CHAIN*|*$TETHER_INPUT_CHAIN*) $cleanup;; esac; else $cleanup; fi",
            )
        }
    }.shellAnd()

    private fun physicalBypassRouteCommand(
        bypassTable: Int,
        physicalRoute: PhysicalRoute,
    ): String = if (physicalRoute.gateway != null) {
        "ip route replace default via ${physicalRoute.gateway} dev ${physicalRoute.dev} table $bypassTable"
    } else {
        "ip route replace default dev ${physicalRoute.dev} table $bypassTable"
    }

    private fun flushRouteTablesCommand(routeTables: List<Int>, routeCommand: String): String = routeTables.distinct()
        .map { table -> "$routeCommand flush table $table 2>/dev/null" }.shellAnd()

    private fun removeManagedRoutingTablesCommand(routeTables: List<Int>, ruleCommand: String): String {
        val tables = routeTables.distinct().joinToString(" ")
        if (tables.isBlank()) return "true"
        val ipCommand = if (ruleCommand == "ip -6 rule") "ip -6" else "ip"
        return "tables='$tables'; rules=\$($ruleCommand show 2>/dev/null) || exit 1; " +
            "batch=\$(printf '%s\\n' \"\$rules\" | while IFS= read -r line; do " +
            "pref=\${line%%:*}; case \"\$pref\" in ''|*[!0-9]*) continue;; esac; " +
            "for table in \$tables; do " +
            "case \" \$line \" in *\" lookup \$table \"*) " +
            "printf 'rule del %s\\n' \"\${line#*:}\"; break;; " +
            "esac; " +
            "done; " +
            "done); [ -z \"\$batch\" ] || printf '%s\\n' \"\$batch\" | " +
            "$ipCommand -force -batch - >/dev/null 2>&1"
    }

    private suspend fun installRoutingUpdateGuard(
        guardTable: Int,
        profileIds: Set<Int>,
        bypassUids: Set<Int>,
    ): RoutingResult {
        // Root mode requires both families so a policy update can never leak over IPv6.
        val ipv4 = listOf("route replace unreachable default table $guardTable") +
            updateGuardRuleCommands(guardTable, profileIds, bypassUids, "ip rule", operation = "add")
                .map { it.removePrefix("ip ") }
        val ipv6 = listOf("route replace unreachable default table $guardTable") +
            updateGuardRuleCommands(guardTable, profileIds, bypassUids, "ip -6 rule", operation = "add")
                .map { it.removePrefix("ip -6 ") }
        val command = ipBatchCommand(ipv4, ipv6 = false) + " && " + ipBatchCommand(ipv6, ipv6 = true)
        val result = executeCommand(command)
        return if (result.isSuccess) RoutingResult(success = true) else result.toRoutingError("routing update guard setup")
    }

    private suspend fun removeRoutingUpdateGuard(
        guardTable: Int,
        profileIds: Set<Int>,
        bypassUids: Set<Int>,
    ): RoutingResult {
        val flushCommand = listOf(
            flushRouteTablesCommand(listOf(guardTable), "ip route"),
            flushRouteTablesCommand(listOf(guardTable), "ip -6 route"),
        ).shellAnd()
        val ipv4Deletion = updateGuardRuleCommands(guardTable, profileIds, bypassUids, "ip rule", operation = "del")
            .map { it.removePrefix("ip ") }
        val ipv6Deletion = updateGuardRuleCommands(guardTable, profileIds, bypassUids, "ip -6 rule", operation = "del")
            .map { it.removePrefix("ip -6 ") }
        val command = buildString {
            append(ipBatchCommand(ipv4Deletion, ipv6 = false, force = true))
            append(" && ")
            append(ipBatchCommand(ipv6Deletion, ipv6 = true, force = true))
            append(" && v4_remaining=\$(ip rule show table $guardTable) ")
            append("&& v6_remaining=\$(ip -6 rule show table $guardTable) ")
            append("&& remaining=\"\$v4_remaining\n\$v6_remaining\" ")
            append("&& case \"\$remaining\" in *'$UPDATE_GUARD_PRIORITY:'*) false;; *) true;; esac && ")
            append(flushCommand)
        }
        val result = executeCommand(command)
        return if (result.isSuccess) RoutingResult(success = true) else result.toRoutingError("routing update guard removal")
    }

    private fun updateGuardRuleCommands(
        guardTable: Int,
        profileIds: Set<Int>,
        bypassUids: Set<Int>,
        ruleCommand: String,
        operation: String,
    ): List<String> = routedUidRanges(bypassUids, profileIds).map { range ->
        "$ruleCommand $operation iif lo uidrange ${range.first}-${range.last} " +
            "table $guardTable prio $UPDATE_GUARD_PRIORITY"
    }

    private fun ipBatchCommand(commands: List<String>, ipv6: Boolean, force: Boolean = false): String {
        val arguments = commands.joinToString(" ") { line -> shellQuote(line) }
        val ipCommand = if (ipv6) "ip -6" else "ip"
        val forceOption = if (force) " -force" else ""
        return "printf '%s\\n' $arguments | $ipCommand$forceOption -batch -"
    }

    private fun parseDefaultRoute(line: String): PhysicalRoute? {
        val fields = line.trim().split(Regex("\\s+"))
        val devIndex = fields.indexOf("dev")
        if (devIndex == -1 || devIndex + 1 >= fields.size) return null

        val viaIndex = fields.indexOf("via")
        val tableIndex = fields.indexOf("table")
        return PhysicalRoute(
            dev = fields[devIndex + 1],
            gateway = if (viaIndex != -1 && viaIndex + 1 < fields.size) fields[viaIndex + 1] else null,
            table = if (tableIndex != -1 && tableIndex + 1 < fields.size) fields[tableIndex + 1] else null,
        )
    }

    private fun RootShell.Result.toRoutingError(command: String): RoutingResult {
        val details = listOf(output.trim(), error.trim()).filter { it.isNotEmpty() }.joinToString(" | ")
        return RoutingResult(
            success = false,
            error = if (details.isEmpty()) {
                "$command (exit=$exitCode)"
            } else {
                "$command (exit=$exitCode): $details"
            },
        )
    }

    private fun RootShell.Result.toCommandError(command: String): String {
        val details = listOf(output.trim(), error.trim()).filter { it.isNotEmpty() }.joinToString(" | ")
        return if (details.isEmpty()) {
            "$command (exit=$exitCode)"
        } else {
            "$command (exit=$exitCode): $details"
        }
    }

    companion object {
        private const val APP_ROUTE_TABLE_OFFSET = 10
        private const val UPDATE_GUARD_ROUTE_TABLE_OFFSET = 2
        private const val BLOCK_ROUTE_TABLE_OFFSET = 3
        private const val MAX_APP_TUN_ROUTES = 64
        private const val APP_UID_RULE_PRIORITY = 12000
        private const val DEFAULT_UID_RULE_PRIORITY = 12010
        private const val UPDATE_GUARD_PRIORITY = 11999
        internal const val TETHER_RULE_PRIORITY = 11998
        private const val BLOCK_UID_RULE_PRIORITY = 11997
        private const val TETHER_MARK_HEX = "0x10000000"
        internal const val TETHER_PREROUTING_CHAIN = "MXTP"
        private const val TETHER_PREROUTING_STAGING_CHAIN = "MXTPN"
        private const val TETHER_DNS_CHAIN = "MXTD"
        private const val TETHER_DNS_STAGING_CHAIN = "MXTDN"
        private const val TETHER_ADDRTYPE_PROBE_CHAIN = "MXTPD"
        private const val TETHER_FORWARD_CHAIN = "MXTF"
        private const val TETHER_INPUT_CHAIN = "MXTI"
        private const val TETHER_DNS_IPV4 = "198.51.100.1"
        private const val TETHER_DNS_IPV6 = "2001:db8::1"
        private const val TUN_WAIT_TIMEOUT_EXIT_CODE = 124
        private const val TUN_PROCESS_EXIT_CODE = 125
        private val IPV4_ALWAYS_BYPASS_CIDRS = listOf(
            "0.0.0.0/8",
            "127.0.0.0/8",
            "169.254.0.0/16",
            "224.0.0.0/4",
            "240.0.0.0/4",
        )
        private val IPV4_LAN_CIDRS = listOf("10.0.0.0/8", "100.64.0.0/10", "172.16.0.0/12", "192.168.0.0/16")
        private val IPV6_ALWAYS_BYPASS_CIDRS = listOf("::/128", "::1/128", "fe80::/10", "ff00::/8")
        private val IPV6_LAN_CIDRS = listOf("fc00::/7")
        const val DEFAULT_TUN_ADDRESS_CIDR = "10.0.0.1/30"
        const val DEFAULT_TUN_IPV6_ADDRESS_CIDR = "fd10:10:14::1/64"
        private const val TUN_WAIT_ATTEMPTS = 120
        private const val TUN_WAIT_CHUNK_ATTEMPTS = 5
        private const val TUN_WAIT_POLL_INTERVAL_MS = 50L

        fun appRouteTable(baseRouteTable: Int, index: Int): Int = baseRouteTable + APP_ROUTE_TABLE_OFFSET + index - 1

        internal fun tunAddressCidrs(appRouteCount: Int): List<String> = listOf(DEFAULT_TUN_ADDRESS_CIDR) +
            (1..appRouteCount.coerceIn(0, MAX_APP_TUN_ROUTES)).map(::appTunAddressCidr)

        internal fun tunIpv6AddressCidrs(appRouteCount: Int): List<String> = listOf(DEFAULT_TUN_IPV6_ADDRESS_CIDR) +
            (1..appRouteCount.coerceIn(0, MAX_APP_TUN_ROUTES)).map(::appTunIpv6AddressCidr)

        private fun String.address(): String = substringBefore('/')

        internal fun nextAvailableWlanName(interfaceNames: Sequence<String>): String {
            val occupiedNames = interfaceNames.toSet()
            return (0..occupiedNames.size)
                .asSequence()
                .map { index -> "wlan$index" }
                .first { candidate -> candidate !in occupiedNames }
        }

        internal fun parseLinkInterfaceName(line: String): String? = line
            .substringAfter(": ", missingDelimiterValue = "")
            .substringBefore(':')
            .substringBefore('@')
            .trim()
            .takeIf { it.isNotEmpty() }

        internal fun ipv6TunRouteCommand(
            tunName: String,
            sourceAddressCidr: String,
            routeTable: Int,
            allowIpv6: Boolean,
        ): String = if (allowIpv6) {
            "ip -6 route replace default dev $tunName src ${sourceAddressCidr.address()} table $routeTable"
        } else {
            "ip -6 route replace unreachable default table $routeTable"
        }

        private fun appRouteTables(baseRouteTable: Int, count: Int): List<Int> = (1..count.coerceIn(0, MAX_APP_TUN_ROUTES)).map { appRouteTable(baseRouteTable, it) }
    }
}

internal fun managedLinkRemovalCommand(interfaceNames: List<String>): String {
    val interfaces = interfaceNames.joinToString(" ") { value -> "'${value.replace("'", "'\\''")}'" }
    return "for interface in $interfaces; do " +
        "if ip link show \"\$interface\" >/dev/null 2>&1; then " +
        "ip link del \"\$interface\" || " +
        "{ if ip link show \"\$interface\" >/dev/null 2>&1; then exit 1; fi; }; fi; done"
}
