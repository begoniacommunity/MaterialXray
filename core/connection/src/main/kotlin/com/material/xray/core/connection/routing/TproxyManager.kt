package com.material.xray.core.connection.routing

import com.material.xray.core.model.OtherVpnMode
import com.material.xray.core.model.appUidRangeForProfile
import com.material.xray.core.model.isApplicationUid
import com.material.xray.core.root.RootShell
import com.material.xray.core.root.shellQuote
import com.material.xray.core.xray.FirewallCommands
import com.material.xray.core.xray.FirewallCommands.IPV4
import com.material.xray.core.xray.FirewallCommands.IPV6
import com.material.xray.core.xray.FirewallRestoreBatch
import com.material.xray.core.xray.LocalAddressChangeTracker
import com.material.xray.core.xray.LocalAddresses
import com.material.xray.core.xray.TproxyGroupState
import com.material.xray.core.xray.TproxyRuntimeState
import com.material.xray.core.xray.shellAnd

data class TproxyTrafficGroup(
    val state: TproxyGroupState,
    val uids: Set<Int>,
    val isBase: Boolean = false,
)

data class TproxyTrafficPlan(
    val runtimeState: TproxyRuntimeState,
    val groups: List<TproxyTrafficGroup>,
    val bypassUids: Set<Int>,
    val routeProfileIds: Set<Int>,
    val blockedUids: Set<Int> = emptySet(),
)

class TproxyManager internal constructor(
    private val appUid: Int,
    private val executeCommand: suspend (String) -> RootShell.Result,
) {
    constructor(shell: RootShell, appUid: Int) : this(appUid, { command -> shell.execute(command) })

    private var bulkRestoreSupported = false
    private var useIndividualCommands = false
    private var guardCoversTethering = false
    private var installedGuard: String? = null
    private var activationAppliedAtomically = false
    private val localAddressTracker = LocalAddressChangeTracker()

    @Volatile private var dynamicLocalAddresses = false
    private var ipv6UnreachableRoutingSupported: Boolean? = null

    internal suspend fun readLocalAddresses(includeIpv6: Boolean): List<String> = LocalAddresses.read(includeIpv6, executeCommand)

    fun usesDynamicLocalAddresses(): Boolean = dynamicLocalAddresses

    suspend fun localAddressesChanged(): Boolean {
        if (dynamicLocalAddresses) return false
        return localAddressTracker.hasStableChange(readLocalAddresses(localAddressTracker.includeIpv6))
    }

    suspend fun supportsDynamicLocalAddresses(includeIpv6: Boolean): Boolean {
        val tools = if (includeIpv6) FirewallCommands.tools else listOf(IPV4)
        return tools.all { tool -> executeCommand(localAddressMatchProbeCommand(tool, appUid)).isSuccess }
    }

    suspend fun supportsIpv6UnreachableRouting(): Boolean {
        ipv6UnreachableRoutingSupported?.let { return it }
        return executeCommand(ipv6UnreachableRoutingProbeCommand()).isSuccess.also { supported ->
            ipv6UnreachableRoutingSupported = supported
        }
    }

    private fun localAddressMatchProbeCommand(tool: String, appUid: Int): String = FirewallCommands.localAddressMatchProbeCommand(
        tool = tool,
        table = "mangle",
        chain = "MXD${appUid.toString(16)}",
    )

    /**
     * Installs or refreshes the startup guard. A reconnect asks again for the guard it installed a
     * moment earlier; while its hooks are still there, nothing is rebuilt. Cleanup removes hooks
     * with their chains, so a guard torn down meanwhile fails the hook check and is installed again.
     */
    suspend fun installGuard(plan: TproxyTrafficPlan): TunManager.RoutingResult {
        val guard = guardRestoreCommand(plan, appUid, checkSupport = false)
        if (guard == installedGuard && executeCommand(guardHooksPresentCommand(plan)).isSuccess) {
            return TunManager.RoutingResult(success = true)
        }
        installedGuard = null
        val result = installGuardChecked(plan)
        if (result.success) installedGuard = guard
        return result
    }

    private suspend fun installGuardChecked(plan: TproxyTrafficPlan): TunManager.RoutingResult {
        if (useIndividualCommands) return installGuardIndividually(plan, hasCompleteGuard(plan))
        val restored = executeCommand(guardRestoreCommand(plan, appUid, checkSupport = !bulkRestoreSupported))
        if (restored.isSuccess) {
            bulkRestoreSupported = true
            guardCoversTethering = plan.runtimeState.tetherUpstreamInterface != null
            return TunManager.RoutingResult(success = true)
        }
        if (restored.canRetryIndividually()) {
            val existingGuard = hasCompleteGuard(plan)
            useIndividualCommands = true
            return installGuardIndividually(plan, existingGuard).withRestoreError(restored)
        }
        return restored.toRoutingResult("TPROXY bulk startup guard setup")
    }

    suspend fun activate(plan: TproxyTrafficPlan): TunManager.RoutingResult {
        val state = plan.runtimeState
        activationAppliedAtomically = false
        dynamicLocalAddresses = state.dynamicLocalAddresses
        localAddressTracker.markInstalled(state.localAddresses, state.ipv6Enabled)
        val inspection = executeCommand(activationInspectionCommand(state))
        if (!inspection.isSuccess) return inspection.toRoutingResult("TPROXY namespace inspection")
        val sections = inspection.output.split(ACTIVATION_INSPECTION_SEPARATOR, limit = 2)
        if (sections.size != 2) {
            return TunManager.RoutingResult(success = false, error = "TPROXY namespace inspection returned invalid output")
        }
        if (
            overlappingFwmarkRules(sections[0], state.markPrefix, state.markMask).any {
                it.priority <= state.rulePriority && !isOtherVpnMirrorRule(it)
            }
        ) {
            return TunManager.RoutingResult(success = false, error = "TPROXY packet-mark namespace conflicts with an existing rule")
        }
        if (sections[1].isNotBlank()) {
            return TunManager.RoutingResult(success = false, error = "TPROXY route table ${state.routeTable} is already in use")
        }
        if (useIndividualCommands) return execute(activationCommand(plan, appUid), "TPROXY routing setup")
        val restored = executeCommand(activationRestoreCommand(plan, appUid, checkSupport = !bulkRestoreSupported))
        if (restored.isSuccess) {
            activationAppliedAtomically = true
            return TunManager.RoutingResult(success = true)
        }
        if (!restored.canRetryIndividually()) {
            return restored.toRoutingResult("TPROXY bulk routing setup")
        }
        val cleanup = executeCommand(cleanupCommand(state, appUid, preserveGuard = true))
        if (!cleanup.isSuccess) return cleanup.toRoutingResult("TPROXY routing rollback")
        useIndividualCommands = true
        return activate(plan).withRestoreError(restored)
    }

    private fun guardHooksPresentCommand(plan: TproxyTrafficPlan): String {
        val guard = chainNames(appUid).guard
        return FirewallCommands.tools.flatMap { tool ->
            buildList {
                add("$tool -t mangle -C OUTPUT -j $guard 2>/dev/null")
                if (plan.runtimeState.tetherUpstreamInterface != null) {
                    add("$tool -t filter -C INPUT -j ${guard}I 2>/dev/null")
                    add("$tool -t filter -C FORWARD -j $guard 2>/dev/null")
                }
            }
        }.shellAnd()
    }

    private suspend fun hasCompleteGuard(plan: TproxyTrafficPlan): Boolean = executeCommand(guardHookVerifyCommand(plan, appUid)).isSuccess

    private suspend fun installGuardIndividually(
        plan: TproxyTrafficPlan,
        existingGuard: Boolean,
    ): TunManager.RoutingResult {
        if (existingGuard) {
            val verified = executeCommand(guardPlanVerifyCommand(plan, appUid))
            if (verified.isSuccess) {
                guardCoversTethering = plan.runtimeState.tetherUpstreamInterface != null
                return TunManager.RoutingResult(success = true)
            }
            return TunManager.RoutingResult(
                success = false,
                error = "TPROXY startup guard changed and cannot be refreshed safely without iptables-restore",
            )
        }
        val cleanup = executeCommand(guardCleanupCommand(appUid))
        if (!cleanup.isSuccess) return cleanup.toRoutingResult("TPROXY startup guard rollback")
        val result = execute(guardInstallCommand(plan, appUid), "TPROXY startup guard setup")
        if (result.success) {
            guardCoversTethering = plan.runtimeState.tetherUpstreamInterface != null
        } else {
            executeCommand(guardCleanupCommand(appUid))
        }
        return result
    }

    // An extension warning from restore does not prove standalone iptables will fail too.
    // Retry only after rollback; a genuinely missing extension still fails closed.
    private fun RootShell.Result.canRetryIndividually(): Boolean = exitCode == COMMAND_NOT_FOUND_EXIT_CODE ||
        (exitCode > 0 && "Extension " in error && "not supported, missing kernel module?" in error)

    private fun TunManager.RoutingResult.withRestoreError(restored: RootShell.Result): TunManager.RoutingResult = if (success) this else copy(error = "$error; restore failure: ${restored.output} ${restored.error}".trim())

    suspend fun update(plan: TproxyTrafficPlan, currentSlot: String): TunManager.RoutingResult {
        val nextSlot = if (currentSlot == SLOT_A) SLOT_B else SLOT_A
        return execute(updateCommand(plan, appUid, currentSlot, nextSlot), "TPROXY app routing update")
    }

    /**
     * Mirrors other VPNs' uid-range rules ahead of the core's, so that for the apps such a VPN
     * covers, whatever it routes goes into it. Sockets VPN apps protect keep going to the core,
     * which carries the VPN's own traffic, and destinations it does not route fall through.
     */
    suspend fun syncOtherVpnRules(state: TproxyRuntimeState): TunManager.RoutingResult {
        val families = if (state.ipv6Enabled) listOf("ip", "ip -6") else listOf("ip")
        val selector = otherVpnMarkSelector(state.markPrefix, state.markMask)
        val commands = families.flatMap { ipCommand ->
            val listing = executeCommand("$ipCommand rule show")
            if (!listing.isSuccess) return listing.toRoutingResult("Other VPN rule listing")
            val wanted = MirroredVpnRule.vpnRules(listing.output)
            val installed = MirroredVpnRule.mirroredRules(listing.output, selector)
            // Adding first leaves no moment where a covered app's open connection lands on the core.
            (wanted - installed).map { "$ipCommand rule add ${it.selector(selector)}" } +
                (installed - wanted).map { "$ipCommand rule del ${it.selector(selector)}" }
        }
        if (commands.isEmpty()) return TunManager.RoutingResult(success = true)
        return execute(commands.shellAnd(), "Other VPN rule sync")
    }

    suspend fun updateTetherAddresses(plan: TproxyTrafficPlan): TunManager.RoutingResult {
        val state = plan.runtimeState
        requireNotNull(state.tetherUpstreamInterface)
        val result = execute(tetherRoutingUpdateCommand(plan), "TPROXY tether address update")
        if (result.success) localAddressTracker.markInstalled(state.localAddresses, state.ipv6Enabled)
        return result
    }

    suspend fun updateTetherUpstream(plan: TproxyTrafficPlan, previousUpstream: String): TunManager.RoutingResult {
        val upstream = requireNotNull(plan.runtimeState.tetherUpstreamInterface)
        val upstreamGuard = execute(installUpstreamGuardCommand(previousUpstream, upstream), "TPROXY upstream guard setup")
        if (!upstreamGuard.success) return upstreamGuard
        val guard = installGuard(plan)
        if (!guard.success) return guard
        val updated = execute(tetherRoutingUpdateCommand(plan), "TPROXY tether upstream update")
        if (!updated.success) return updated
        val verified = verify(plan.runtimeState)
        if (!verified.success) return verified
        val guardRemoved = execute(removeUpstreamGuardCommand(), "TPROXY upstream guard removal")
        if (!guardRemoved.success) return guardRemoved
        if (!removeGuard()) return TunManager.RoutingResult(false, "Could not remove TPROXY tether transition guard")
        localAddressTracker.markInstalled(plan.runtimeState.localAddresses, plan.runtimeState.ipv6Enabled)
        return TunManager.RoutingResult(success = true)
    }

    private fun installUpstreamGuardCommand(previousUpstream: String, nextUpstream: String): String {
        require(TETHER_INTERFACE_PATTERN.matches(previousUpstream) && TETHER_INTERFACE_PATTERN.matches(nextUpstream))
        val chain = "${chainNames(appUid).guard}P"
        return FirewallCommands.tools.map { tool ->
            FirewallRestoreBatch(
                tool,
                "mangle",
                listOf(
                    "$tool -t mangle -N $chain",
                    "$tool -t mangle -A $chain -i $previousUpstream -j ACCEPT",
                    "$tool -t mangle -A $chain -i $nextUpstream -j ACCEPT",
                    "$tool -t mangle -I PREROUTING 1 -j $chain",
                ),
            ).command()
        }.shellAnd()
    }

    private fun removeUpstreamGuardCommand(): String {
        val chain = "${chainNames(appUid).guard}P"
        return FirewallCommands.tools.flatMap { tool ->
            listOf(
                "$tool -t mangle -D PREROUTING -j $chain",
                "$tool -t mangle -F $chain",
                "$tool -t mangle -X $chain",
            )
        }.shellAnd()
    }

    private fun tetherAddressUpdateCommand(plan: TproxyTrafficPlan): String {
        val state = plan.runtimeState
        val names = chainNames(appUid)
        val tools = if (state.ipv6Enabled) FirewallCommands.tools else listOf(IPV4)
        return tools.map { tool ->
            val chain = names.tetherSlot(state.tetherChainSlot)
            val previousChain = names.tetherSlot(state.nextTetherChainSlot())
            val rules = buildPreroutingCommands(tool, names.prerouting, chain, plan)
                .filter { it.startsWith("$tool -t mangle -A $chain ") }
            FirewallRestoreBatch(
                tool,
                "mangle",
                listOf("$tool -t mangle -F $chain") + rules + "$tool -t mangle -R ${names.prerouting} 1 -j $chain",
            ).command().let { restore ->
                "$tool -t mangle -C ${names.prerouting} -j $previousChain && " +
                    "{ $tool -t mangle -N $chain 2>/dev/null || true; } && $restore"
            }
        }.shellAnd()
    }

    private fun tetherRoutingUpdateCommand(plan: TproxyTrafficPlan): String {
        val commands = mutableListOf(tetherAddressUpdateCommand(plan))
        if (!plan.runtimeState.ipv6Enabled) {
            val names = chainNames(appUid)
            val forwardChain = names.tetherForwardSlot(plan.runtimeState.tetherChainSlot)
            val inputChain = names.tetherInputSlot(plan.runtimeState.tetherChainSlot)
            val forwardRules = ipv6TetherRejectRules(forwardChain, plan)
            val inputRules = tetherInputRuleCommands(IPV6, inputChain, requireNotNull(plan.runtimeState.tetherUpstreamInterface), "REJECT --reject-with icmp6-no-route")
            val restore = FirewallRestoreBatch(
                IPV6,
                "filter",
                listOf(
                    "$IPV6 -t filter -F $forwardChain",
                    "$IPV6 -t filter -F $inputChain",
                ) + forwardRules + inputRules + listOf(
                    "$IPV6 -t filter -R ${names.prerouting} 1 -j $forwardChain",
                    "$IPV6 -t filter -R ${names.prerouting}I 1 -j $inputChain",
                ),
            ).command()
            val previousForwardChain = names.tetherForwardSlot(plan.runtimeState.nextTetherChainSlot())
            val previousInputChain = names.tetherInputSlot(plan.runtimeState.nextTetherChainSlot())
            commands += "$IPV6 -t filter -C ${names.prerouting} -j $previousForwardChain && " +
                "$IPV6 -t filter -C ${names.prerouting}I -j $previousInputChain && " +
                "{ $IPV6 -t filter -N $forwardChain 2>/dev/null || true; " +
                "$IPV6 -t filter -N $inputChain 2>/dev/null || true; } && $restore"
        }
        return commands.shellAnd()
    }

    suspend fun verify(state: TproxyRuntimeState): TunManager.RoutingResult = verify(state, verifyCommand(state, appUid))

    /**
     * Confirms the activation just applied, once the core is up. A bulk activation commits each
     * table through iptables-restore, which is atomic, behind the route commands it is chained to,
     * so its success already proves the rules and re-reading every table would only cost time on
     * the connect path. What it cannot prove is that the core bound the TPROXY ports.
     */
    suspend fun verifyActivation(state: TproxyRuntimeState): TunManager.RoutingResult = verify(
        state,
        if (activationAppliedAtomically) tproxyListenerVerifyCommand(state) else verifyCommand(state, appUid),
    )

    private suspend fun verify(state: TproxyRuntimeState, command: String): TunManager.RoutingResult {
        dynamicLocalAddresses = state.dynamicLocalAddresses
        localAddressTracker.ensureInstalled(state.localAddresses, state.ipv6Enabled)
        if (state.tetherUpstreamInterface != null && !state.dynamicLocalAddresses && state.localAddresses.isEmpty()) {
            return TunManager.RoutingResult(false, "Local interface addresses were not captured during routing setup")
        }
        return execute(command, "TPROXY routing verification")
    }

    suspend fun checkHealth(state: TproxyRuntimeState): Boolean = executeCommand(
        healthCheckCommand(state),
    ).isSuccess

    internal fun healthCheckCommand(state: TproxyRuntimeState): String {
        val names = chainNames(appUid)
        val mark = "${hex(state.markPrefix)}/${hex(state.markMask)}"
        return buildList {
            add(
                "newline='\n'; has_line() { case \"\$newline\$1\$newline\" in " +
                    "*\"\$newline\$2\$newline\"*) true;; *) false;; esac; }",
            )
            add("v4=\$($IPV4 -t mangle -S)")
            add("has_line \"\$v4\" '-A OUTPUT -j ${names.output}'")
            add("has_line \"\$v4\" '-A PREROUTING -j ${names.prerouting}'")
            add("v6=\$($IPV6 -t ${if (state.ipv6Enabled) "mangle" else "filter"} -S)")
            add("has_line \"\$v6\" '-A OUTPUT -j ${names.output}'")
            if (state.ipv6Enabled) add("has_line \"\$v6\" '-A PREROUTING -j ${names.prerouting}'")
            add("rules=\$(ip rule show)")
            add("printf '%s\\n' \"\$rules\" | grep -Eq 'fwmark $mark.*lookup ${state.routeTable}([[:space:]]|$)'")
            add("routes=\$(ip route show table ${state.routeTable})")
            add("printf '%s\\n' \"\$routes\" | grep -Eq '^local default dev lo([[:space:]]|$)'")
            if (state.ipv6Enabled) {
                add("rules6=\$(ip -6 rule show)")
                add("printf '%s\\n' \"\$rules6\" | grep -Eq 'fwmark $mark.*lookup ${state.routeTable}([[:space:]]|$)'")
                add("routes6=\$(ip -6 route show table ${state.routeTable})")
                add("printf '%s\\n' \"\$routes6\" | grep -Eq '^local default dev lo([[:space:]]|$)'")
            } else {
                if (state.hasActiveIpv6UnreachableRouting) {
                    add("rules6=\$(ip -6 rule show pref ${state.rulePriority})")
                    add("printf '%s\\n' \"\$rules6\" | grep -Eq 'iif lo uidrange .*lookup ${state.routeTable}([[:space:]]|$)'")
                    add("routes6=\$(ip -6 route show table ${state.routeTable})")
                    add("printf '%s\\n' \"\$routes6\" | grep -Eq '^unreachable default([[:space:]]|$)'")
                }
                if (state.usesIpv6DnsUnreachableRouting) {
                    add("v6m=\$($IPV6 -t mangle -S)")
                    add("has_line \"\$v6m\" '-A OUTPUT -j ${names.output}'")
                    add("rules6_dns=\$(ip -6 rule show pref ${state.rulePriority})")
                    add("printf '%s\\n' \"\$rules6_dns\" | grep -Eq 'fwmark $mark.*unreachable([[:space:]]|$)'")
                }
            }
            addAll(listenerChecks(state))
        }.shellAnd()
    }

    suspend fun removeGuard(): Boolean {
        installedGuard = null
        val removed = (bulkRestoreSupported && executeCommand(guardRemovalRestoreCommand(guardCoversTethering)).isSuccess) ||
            executeCommand(guardCleanupCommand(appUid, guardCoversTethering)).isSuccess
        if (removed) guardCoversTethering = false
        return removed
    }

    private suspend fun execute(command: String, label: String): TunManager.RoutingResult {
        val result = executeCommand(command)
        if (result.isSuccess) return TunManager.RoutingResult(success = true)
        return result.toRoutingResult(label)
    }

    private fun RootShell.Result.toRoutingResult(label: String): TunManager.RoutingResult {
        val details = listOf(output.trim(), error.trim()).filter(String::isNotEmpty).joinToString(" | ")
        return TunManager.RoutingResult(
            success = false,
            error = if (details.isEmpty()) "$label failed (exit=$exitCode)" else "$label failed: $details",
        )
    }

    private fun activationInspectionCommand(state: TproxyRuntimeState): String = buildList {
        add("ip rule show")
        if (state.usesIpv6Routing) add("ip -6 rule show")
        add("printf '\\n$ACTIVATION_INSPECTION_SEPARATOR\\n'")
        add("ip route show table ${state.routeTable}")
        if (state.usesIpv6Routing) add("ip -6 route show table ${state.routeTable}")
    }.joinToString(" && ")

    internal fun guardRemovalRestoreCommand(includeFilterTables: Boolean): String {
        val guard = chainNames(appUid).guard
        return FirewallCommands.tools.flatMap { tool ->
            buildList {
                if (includeFilterTables) {
                    add(
                        FirewallRestoreBatch(
                            tool,
                            "filter",
                            listOf(
                                "$tool -t filter -D INPUT -j ${guard}I",
                                "$tool -t filter -D FORWARD -j $guard",
                                "$tool -t filter -F ${guard}I",
                                "$tool -t filter -X ${guard}I",
                                "$tool -t filter -F $guard",
                                "$tool -t filter -X $guard",
                            ),
                        ).command(),
                    )
                }
                add(
                    FirewallRestoreBatch(
                        tool,
                        "mangle",
                        listOf(
                            "$tool -t mangle -D OUTPUT -j $guard",
                            "$tool -t mangle -F $guard",
                            "$tool -t mangle -X $guard",
                        ),
                    ).command(),
                )
            }
        }.shellAnd()
    }

    companion object {
        const val SLOT_A = "a"
        const val SLOT_B = "b"

        // Run before Android's first fwmark rule (normally priority 10000). Group marking preserves
        // Android's low fwmark fields, so those rules must not consume intercepted packets first.
        const val RULE_PRIORITY = 9_990

        // Tunnel-in-tunnel copies of other VPNs' rules, consulted just before the core's.
        const val OTHER_VPN_RULE_PRIORITY = 9_980
        private const val ACTIVATION_INSPECTION_SEPARATOR = "__MXRAY_TPROXY_ROUTES__"
        private const val COMMAND_NOT_FOUND_EXIT_CODE = 127
        private const val GUARD_REUSED_FLAG = "guard_reused"

        fun createRuntimeState(
            routeTable: Int,
            groups: List<Pair<Long, String>>,
            ports: List<Int>,
            allowIpv6: Boolean,
            tetherUpstreamInterface: String? = null,
            bypassLan: Boolean = true,
            localAddresses: List<String> = emptyList(),
            dynamicLocalAddresses: Boolean = false,
            otherVpnMode: OtherVpnMode = OtherVpnMode.default,
            otherVpnRoutes: List<String> = emptyList(),
            rejectSystemIpv6Dns: Boolean = true,
            ipv6UnreachableRouting: Boolean = false,
            dnsProxyActive: Boolean = false,
            fakeDnsIpv4Pool: String? = null,
            fakeDnsIpv6Pool: String? = null,
        ): TproxyRuntimeState {
            require(groups.isNotEmpty())
            require(groups.size == ports.size)
            require(routeTable in 1..32_765)
            require(ports.all { it in 1..65_535 } && ports.distinct().size == ports.size)
            require(groups.size <= TproxyCompatibilityDetector.MAX_GROUPS)
            require(tetherUpstreamInterface == null || TETHER_INTERFACE_PATTERN.matches(tetherUpstreamInterface))
            return TproxyRuntimeState(
                markPrefix = TproxyCompatibilityDetector.MARK_PREFIX,
                markMask = TproxyCompatibilityDetector.MARK_MASK,
                routeTable = routeTable,
                rulePriority = RULE_PRIORITY,
                outputChainSlot = SLOT_A,
                groups = groups.mapIndexed { index, (routeKey, inboundTag) ->
                    TproxyGroupState(
                        routeKey = routeKey,
                        mark = TproxyCompatibilityDetector.groupMark(index + 1),
                        port = ports[index],
                        inboundTag = inboundTag,
                    )
                },
                ipv6Enabled = allowIpv6,
                tetherUpstreamInterface = tetherUpstreamInterface,
                bypassLan = bypassLan,
                localAddresses = localAddresses,
                dynamicLocalAddresses = dynamicLocalAddresses,
                otherVpnMode = otherVpnMode,
                rejectSystemIpv6Dns = rejectSystemIpv6Dns,
                ipv6UnreachableRouting = ipv6UnreachableRouting && !allowIpv6,
                dnsProxyActive = dnsProxyActive,
                fakeDnsIpv4Pool = fakeDnsIpv4Pool,
                fakeDnsIpv6Pool = fakeDnsIpv6Pool.takeIf { allowIpv6 },
            ).followingOtherVpn(otherVpnRoutes)
        }

        /** What the output chain returns for every app, and what it adds with LAN bypass on. */
        internal val alwaysReturnedCidrs
            get() = listOf(loopbackCidr(IPV4)) + outputNonLoopbackReturnedCidrs(IPV4) +
                listOf(loopbackCidr(IPV6)) + outputNonLoopbackReturnedCidrs(IPV6)
        internal val lanReturnedCidrs get() = localLanCidrs(IPV4) + localLanCidrs(IPV6)

        fun activationCommand(plan: TproxyTrafficPlan, appUid: Int): String {
            validatePlan(plan, appUid)
            return (routingActivationCommands(plan, appUid) + firewallActivationCommands(plan, appUid).flatMap { it.commands })
                .shellAnd()
        }

        internal fun activationRestoreCommand(plan: TproxyTrafficPlan, appUid: Int, checkSupport: Boolean = true): String {
            validatePlan(plan, appUid)
            val restores = firewallActivationCommands(plan, appUid)
            val activation = buildList {
                addAll(routingActivationCommands(plan, appUid))
                restores.forEach { restore ->
                    add(restore.command())
                }
            }.shellAnd()
            val rollback = cleanupCommand(plan.runtimeState, appUid, preserveGuard = true)
            val guardedActivation = "if $activation; then true; else status=\$?; $rollback; exit \$status; fi"
            return if (checkSupport) {
                "if ${FirewallCommands.restoreAvailable()}; then $guardedActivation; else exit 127; fi"
            } else {
                guardedActivation
            }
        }

        fun guardInstallCommand(plan: TproxyTrafficPlan, appUid: Int): String {
            validatePlan(plan, appUid)
            val names = chainNames(appUid)
            val commands = buildGuardCommands(IPV4, names.guard, plan, appUid).toMutableList()
            commands += buildGuardCommands(IPV6, names.guard, plan, appUid)
            if (plan.runtimeState.tetherUpstreamInterface != null) {
                commands += buildTetherGuardCommands(IPV4, names.guard, plan)
                commands += buildTetherGuardCommands(IPV6, names.guard, plan)
            } else {
                commands += tetherGuardCleanupCommands(IPV4, names.guard)
                commands += tetherGuardCleanupCommands(IPV6, names.guard)
            }
            return commands.shellAnd()
        }

        internal fun guardRestoreCommand(
            plan: TproxyTrafficPlan,
            appUid: Int,
            checkSupport: Boolean = true,
        ): String {
            validatePlan(plan, appUid)
            val guard = chainNames(appUid).guard
            val restores = FirewallCommands.tools.flatMap { tool ->
                buildList {
                    val setup = FirewallRestoreBatch(tool, "mangle", guardSetupCommands(tool, guard, plan, appUid))
                    val refresh = FirewallRestoreBatch(tool, "mangle", guardRefreshCommands(tool, guard, plan, appUid))
                    add(
                        "if $tool -t mangle -S $guard >/dev/null 2>&1; then $GUARD_REUSED_FLAG=1; " +
                            "if $tool -t mangle -C OUTPUT -j $guard 2>/dev/null; then ${refresh.command()}; else " +
                            "${guardMangleCleanupCommands(tool, guard).joinToString("; ")}; ${setup.command()}; fi; " +
                            "else ${setup.command()}; fi",
                    )
                    if (plan.runtimeState.tetherUpstreamInterface != null) {
                        val filterSetup = FirewallRestoreBatch(tool, "filter", tetherGuardSetupCommands(tool, guard, plan))
                        val filterRefresh = FirewallRestoreBatch(tool, "filter", tetherGuardRefreshCommands(tool, guard, plan))
                        add(
                            "if $tool -t filter -C INPUT -j ${guard}I 2>/dev/null && " +
                                "$tool -t filter -C FORWARD -j $guard 2>/dev/null; then " +
                                "$GUARD_REUSED_FLAG=1; ${filterRefresh.command()}; else " +
                                "${conditionalTetherGuardCleanup(tool, guard)}; " +
                                "${filterSetup.command()}; fi",
                        )
                    } else {
                        add(conditionalTetherGuardCleanup(tool, guard))
                    }
                }
            }
            // A guard restored from nothing is complete once iptables-restore commits; only one built
            // on chains or hooks that already existed needs reading back.
            val guardedRestore = "$GUARD_REUSED_FLAG=; if ${restores.shellAnd()}; " +
                "then if [ -n \"\$$GUARD_REUSED_FLAG\" ]; then ${guardPlanVerifyCommand(plan, appUid)}; fi; " +
                "else status=\$?; " +
                "if ${guardHookVerifyCommand(plan, appUid)}; then true; else ${guardCleanupCommand(appUid)}; fi; " +
                "exit \$status; fi"
            return if (checkSupport) {
                "if ${FirewallCommands.restoreAvailable()}; then $guardedRestore; else exit 127; fi"
            } else {
                guardedRestore
            }
        }

        private fun routingActivationCommands(plan: TproxyTrafficPlan, appUid: Int): List<String> {
            val state = plan.runtimeState
            val markPrefix = hex(state.markPrefix)
            val markMask = hex(state.markMask)
            return buildList {
                add("ip route replace local 0.0.0.0/0 dev lo table ${state.routeTable}")
                add("ip rule add fwmark $markPrefix/$markMask table ${state.routeTable} pref ${state.rulePriority}")
                if (state.ipv6Enabled) {
                    add("ip -6 route replace local ::/0 dev lo table ${state.routeTable}")
                    add("ip -6 rule add fwmark $markPrefix/$markMask table ${state.routeTable} pref ${state.rulePriority}")
                } else {
                    ipv6UnreachableSetup(plan, appUid)?.let(::add)
                }
            }
        }

        private fun firewallActivationCommands(plan: TproxyTrafficPlan, appUid: Int): List<FirewallRestoreBatch> {
            val state = plan.runtimeState
            val names = chainNames(appUid)
            val ipv4 = buildPreroutingCommands(IPV4, names.prerouting, names.tetherSlot(state.tetherChainSlot), plan) +
                buildOutputActivationCommands(IPV4, names, plan, appUid, SLOT_A)
            return buildList {
                add(FirewallRestoreBatch(IPV4, "mangle", ipv4))
                if (state.ipv6Enabled) {
                    add(
                        FirewallRestoreBatch(
                            tool = IPV6,
                            table = "mangle",
                            commands = buildPreroutingCommands(IPV6, names.prerouting, names.tetherSlot(state.tetherChainSlot), plan) +
                                buildOutputActivationCommands(IPV6, names, plan, appUid, SLOT_A),
                        ),
                    )
                } else {
                    if (state.ipv6UnreachableRouting) {
                        add(
                            FirewallRestoreBatch(
                                tool = IPV6,
                                table = "mangle",
                                commands = buildIpv6DnsMangleActivationCommands(names, plan, appUid, SLOT_A),
                            ),
                        )
                    }
                    add(
                        FirewallRestoreBatch(
                            tool = IPV6,
                            table = "filter",
                            commands = buildIpv6RejectActivationCommands(names, plan, appUid, SLOT_A),
                        ),
                    )
                }
            }
        }

        fun updateCommand(
            plan: TproxyTrafficPlan,
            appUid: Int,
            currentSlot: String,
            nextSlot: String,
        ): String {
            validatePlan(plan, appUid)
            require(currentSlot in setOf(SLOT_A, SLOT_B) && nextSlot in setOf(SLOT_A, SLOT_B) && currentSlot != nextSlot)
            val names = chainNames(appUid)
            val commands = buildOutputUpdateCommands(IPV4, names, plan, appUid, currentSlot, nextSlot).toMutableList()
            if (plan.runtimeState.ipv6Enabled) {
                commands += buildOutputUpdateCommands(IPV6, names, plan, appUid, currentSlot, nextSlot)
            } else {
                if (plan.runtimeState.ipv6UnreachableRouting) {
                    commands += buildIpv6DnsMangleUpdateCommands(names, plan, appUid, currentSlot, nextSlot)
                }
                commands += buildIpv6RejectUpdateCommands(names, plan, appUid, currentSlot, nextSlot)
                if (plan.runtimeState.ipv6UnreachableRouting) {
                    commands += ipv6UnreachableUpdate(plan, appUid)
                }
            }
            return commands.shellAnd()
        }

        /**
         * Defines `has_<family>`, which reports a missing rule and its chain's actual rules on stderr.
         * The chain is listed again rather than filtered out of the snapshot: printf is an executable
         * on Android, and a whole table can exceed the kernel's 128 KiB limit for one argument.
         */
        private fun ruleCheckFunction(family: String, listRules: String): String = "has_$family() { case \"\$newline\$${family}_rules\$newline\" in " +
            "*\"\$newline\$1\$newline\"*) true;; *) " +
            "{ printf 'missing $family rule: %s\\n' \"\$1\" >&2; " +
            "chain=\${1#-A }; chain=\${chain%% *}; $listRules \"\$chain\" >&2; return 1; };; esac; }"

        fun verifyCommand(state: TproxyRuntimeState, appUid: Int): String {
            val names = chainNames(appUid)
            val prefix = hex(state.markPrefix)
            val mask = hex(state.markMask)
            val groupMask = hex(TproxyCompatibilityDetector.GROUP_MARK_MASK)
            val baseMark = hex(state.groups.first().mark)
            val clearXrayMarkRule =
                "${names.slot(state.outputChainSlot)} -m owner --gid-owner $appUid " +
                    "-m mark --mark $prefix/$mask -j MARK --set-xmark 0x0/$groupMask"
            val returnXrayRule = "${names.slot(state.outputChainSlot)} -m owner --gid-owner $appUid -j RETURN"
            fun hasV4(rule: String) = "has_v4 ${shellQuote("-A $rule")}"
            fun hasV6(rule: String) = "has_v6 ${shellQuote("-A $rule")}"
            val commands = mutableListOf(
                "v4_rules=\$($IPV4 -t mangle -S)",
                "v4_slot_rules=\$($IPV4 -t mangle -S ${names.slot(state.outputChainSlot)})",
                "newline='\n'",
                ruleCheckFunction("v4", "$IPV4 -t mangle -S"),
                "has_v4_fragment() { case \"\$v4_slot_rules\" in *\"\$1\"*) true;; *) return 1;; esac; }",
                "has_v4_order() { case \"\$newline\$v4_slot_rules\$newline\" in " +
                    "*\"\$newline\$1\$newline\$2\$newline\"*) true;; *) return 1;; esac; }",
                hasV4("OUTPUT -j ${names.output}"),
                hasV4("${names.output} -j ${names.slot(state.outputChainSlot)}"),
                hasV4("PREROUTING -j ${names.prerouting}"),
                hasV4("${names.prerouting} -j ${names.tetherSlot(state.tetherChainSlot)}"),
                hasV4("INPUT -j ${names.prerouting}L"),
                "ip rule show | grep -Eq 'fwmark $prefix/$mask.*lookup ${state.routeTable}([[:space:]]|$)'",
                "ip route show table ${state.routeTable} | grep -Eq '^local default dev lo([[:space:]]|$)'",
                hasV4(clearXrayMarkRule),
                hasV4(returnXrayRule),
                "has_v4_order ${shellQuote("-A $clearXrayMarkRule")} ${shellQuote("-A $returnXrayRule")}",
            )
            for (protocol in listOf("tcp", "udp")) {
                commands += if (state.dnsProxyActive) {
                    "has_v4_fragment ${shellQuote("-m $protocol --dport 53 -j MARK --set-xmark $baseMark/$groupMask")}"
                } else {
                    hasV4(
                        "${names.slot(state.outputChainSlot)} -p $protocol -m $protocol --dport 53 " +
                            "-j MARK --set-xmark $baseMark/$groupMask",
                    )
                }
            }
            state.groups.forEach { group ->
                val mark = hex(group.mark)
                commands += "has_v4_fragment ${shellQuote("--set-xmark $mark/$groupMask")}"
                for (protocol in listOf("tcp", "udp")) {
                    commands += hasV4("${names.prerouting}L ${listenerDestinationMatch(state)}-p $protocol -m $protocol --dport ${group.port} -m mark ! --mark $prefix/$mask -j DROP")
                    commands += hasV4(
                        "${names.tetherSlot(state.tetherChainSlot)} -p $protocol -m mark --mark $mark/$groupMask -j TPROXY --on-port ${group.port} --on-ip ${
                            tproxyOnIp(IPV4, state.ipv6Enabled, state.tetherUpstreamInterface != null)
                        } --tproxy-mark $mark/$groupMask",
                    )
                    commands += hasV4(
                        "${names.slot(state.outputChainSlot)} " +
                            "${canonicalLocalDestinationMatch(state, protocol)} -m $protocol --dport ${group.port} -j DROP",
                    )
                }
            }
            if (state.ipv6Enabled) {
                commands += "v6_rules=\$($IPV6 -t mangle -S)"
                commands += "v6_slot_rules=\$($IPV6 -t mangle -S ${names.slot(state.outputChainSlot)})"
                commands += ruleCheckFunction("v6", "$IPV6 -t mangle -S")
                commands += "has_v6_fragment() { case \"\$v6_slot_rules\" in *\"\$1\"*) true;; *) return 1;; esac; }"
                commands += "has_v6_order() { case \"\$newline\$v6_slot_rules\$newline\" in " +
                    "*\"\$newline\$1\$newline\$2\$newline\"*) true;; *) return 1;; esac; }"
                commands += hasV6("OUTPUT -j ${names.output}")
                commands += hasV6("${names.output} -j ${names.slot(state.outputChainSlot)}")
                commands += hasV6("PREROUTING -j ${names.prerouting}")
                commands += hasV6("${names.prerouting} -j ${names.tetherSlot(state.tetherChainSlot)}")
                commands += hasV6("INPUT -j ${names.prerouting}L")
                commands += "ip -6 rule show | grep -Eq 'fwmark $prefix/$mask.*lookup ${state.routeTable}([[:space:]]|$)'"
                commands += "ip -6 route show table ${state.routeTable} | grep -Eq '^local default dev lo([[:space:]]|$)'"
                commands += hasV6(clearXrayMarkRule)
                commands += hasV6(returnXrayRule)
                commands += "has_v6_order ${shellQuote("-A $clearXrayMarkRule")} ${shellQuote("-A $returnXrayRule")}"
                for (protocol in listOf("tcp", "udp")) {
                    commands += if (state.dnsProxyActive) {
                        "has_v6_fragment ${shellQuote("-m $protocol --dport 53 -j MARK --set-xmark $baseMark/$groupMask")}"
                    } else {
                        hasV6(
                            "${names.slot(state.outputChainSlot)} -p $protocol -m $protocol --dport 53 " +
                                "-j MARK --set-xmark $baseMark/$groupMask",
                        )
                    }
                }
                state.groups.forEach { group ->
                    val mark = hex(group.mark)
                    commands += "has_v6_fragment ${shellQuote("--set-xmark $mark/$groupMask")}"
                    for (protocol in listOf("tcp", "udp")) {
                        commands += hasV6("${names.prerouting}L ${listenerDestinationMatch(state)}-p $protocol -m $protocol --dport ${group.port} -m mark ! --mark $prefix/$mask -j DROP")
                        commands += hasV6(
                            "${names.tetherSlot(state.tetherChainSlot)} -p $protocol -m mark --mark $mark/$groupMask -j TPROXY " +
                                "--on-port ${group.port} --on-ip ${tproxyOnIp(IPV6, state.ipv6Enabled)} " +
                                "--tproxy-mark $mark/$groupMask",
                        )
                        commands += hasV6(
                            "${names.slot(state.outputChainSlot)} " +
                                "${canonicalLocalDestinationMatch(state, protocol)} " +
                                "-m $protocol --dport ${group.port} -j DROP",
                        )
                    }
                }
            } else {
                commands += "v6_rules=\$($IPV6 -t filter -S)"
                commands += "v6_slot_rules=\$($IPV6 -t filter -S ${names.slot(state.outputChainSlot)})"
                commands += ruleCheckFunction("v6", "$IPV6 -t filter -S")
                commands += hasV6("OUTPUT -j ${names.output}")
                commands += hasV6("${names.output} -j ${names.slot(state.outputChainSlot)}")
                commands += hasV6("${names.slot(state.outputChainSlot)} -m owner --gid-owner $appUid -j RETURN")
                if (state.rejectSystemIpv6Dns) {
                    commands += hasV6(
                        "${names.slot(state.outputChainSlot)} -p tcp -m tcp --dport 53 " +
                            "-j REJECT --reject-with tcp-reset",
                    )
                    if (state.usesIpv6DnsUnreachableRouting) {
                        commands += "v6_mangle_rules=\$($IPV6 -t mangle -S)"
                        commands += "v6_mangle_slot_rules=\$($IPV6 -t mangle -S ${names.slot(state.outputChainSlot)})"
                        commands += ruleCheckFunction("v6_mangle", "$IPV6 -t mangle -S")
                        commands += "has_v6_mangle ${shellQuote("-A OUTPUT -j ${names.output}")}"
                        commands += "has_v6_mangle ${shellQuote("-A ${names.output} -j ${names.slot(state.outputChainSlot)}")}"
                        commands += "has_v6_mangle ${shellQuote("-A $clearXrayMarkRule")}"
                        commands += "has_v6_mangle ${shellQuote("-A $returnXrayRule")}"
                        commands += "has_v6_mangle_order() { case \"\$newline\$v6_mangle_slot_rules\$newline\" in " +
                            "*\"\$newline\$1\$newline\$2\$newline\"*) true;; *) return 1;; esac; }"
                        commands += "has_v6_mangle_order ${shellQuote("-A $clearXrayMarkRule")} ${shellQuote("-A $returnXrayRule")}"
                        commands += "has_v6_mangle " + shellQuote(
                            "-A ${names.slot(state.outputChainSlot)} -p udp -m udp --dport 53 " +
                                "-j MARK --set-xmark $baseMark/$groupMask",
                        )
                        commands += "ip -6 rule show pref ${state.rulePriority} | " +
                            "grep -Eq 'fwmark $prefix/$mask.*unreachable([[:space:]]|$)'"
                    } else {
                        commands += hasV6(
                            "${names.slot(state.outputChainSlot)} -p udp -m udp --dport 53 " +
                                "-j REJECT --reject-with icmp6-no-route",
                        )
                    }
                    commands += hasV6(
                        "${names.slot(state.outputChainSlot)} -p tcp -m tcp --dport 853 " +
                            "-j REJECT --reject-with tcp-reset",
                    )
                }
                commands += "case \"\$v6_slot_rules\" in *'--reject-with icmp6-no-route'*) true;; *) false;; esac"
                if (state.hasActiveIpv6UnreachableRouting) {
                    commands += "ip -6 rule show pref ${state.rulePriority} | " +
                        "grep -Eq 'iif lo uidrange .*lookup ${state.routeTable}([[:space:]]|$)'"
                    commands += "ip -6 route show table ${state.routeTable} | grep -Eq '^unreachable default([[:space:]]|$)'"
                }
            }
            state.tetherUpstreamInterface?.let { upstream ->
                val tetherChain = names.tetherSlot(state.tetherChainSlot)
                val basePort = state.groups.first().port
                commands += hasV4("$tetherChain -i $upstream -j RETURN")
                if (state.ipv6Enabled) commands += hasV6("$tetherChain -i $upstream -j RETURN")
                if (state.dynamicLocalAddresses) {
                    commands += hasV4("$tetherChain -m addrtype --dst-type LOCAL -j RETURN")
                    if (state.ipv6Enabled) {
                        commands += hasV6("$tetherChain -m addrtype --dst-type LOCAL -j RETURN")
                    }
                } else {
                    LocalAddresses.forTool(state.localAddresses, IPV4).forEach { address ->
                        commands += hasV4("$tetherChain -d $address -j RETURN")
                    }
                    if (state.ipv6Enabled) {
                        LocalAddresses.forTool(state.localAddresses, IPV6).forEach { address ->
                            commands += hasV6("$tetherChain -d $address -j RETURN")
                        }
                    }
                }
                for (protocol in listOf("tcp", "udp")) {
                    commands += hasV4(
                        "$tetherChain -p $protocol -m $protocol --dport 53 -j TPROXY --on-port $basePort " +
                            "--on-ip 0.0.0.0 --tproxy-mark $baseMark/$groupMask",
                    )
                    commands += hasV4(
                        "$tetherChain -p $protocol -j TPROXY --on-port $basePort --on-ip 0.0.0.0 " +
                            "--tproxy-mark $baseMark/$groupMask",
                    )
                }
                if (!state.ipv6Enabled) {
                    commands += hasV6("INPUT -j ${names.prerouting}I")
                    commands += hasV6("FORWARD -j ${names.prerouting}")
                    commands += hasV6("${names.prerouting} -j ${names.tetherForwardSlot(state.tetherChainSlot)}")
                    commands += hasV6("${names.prerouting}I -j ${names.tetherInputSlot(state.tetherChainSlot)}")
                    commands += hasV6("${names.tetherInputSlot(state.tetherChainSlot)} -i $upstream -j RETURN")
                    commands += hasV6("${names.tetherForwardSlot(state.tetherChainSlot)} -i $upstream -j RETURN")
                }
            }
            commands += listenerChecks(state)
            return commands.shellAnd()
        }

        fun cleanupCommand(state: TproxyRuntimeState?, appUid: Int, preserveGuard: Boolean = false): String {
            require(appUid > 0)
            val names = chainNames(appUid)
            val table = state?.routeTable
            val priority = state?.rulePriority ?: RULE_PRIORITY
            val prefix = hex(state?.markPrefix ?: TproxyCompatibilityDetector.MARK_PREFIX)
            val mask = hex(state?.markMask ?: TproxyCompatibilityDetector.MARK_MASK)
            val mirrorSelector = otherVpnMarkSelector(
                state?.markPrefix ?: TproxyCompatibilityDetector.MARK_PREFIX,
                state?.markMask ?: TproxyCompatibilityDetector.MARK_MASK,
            )
            val commands = mutableListOf<String>()
            for (tool in FirewallCommands.tools) {
                commands += "$tool -t mangle -D PREROUTING -j ${names.guard}P 2>/dev/null || true"
                commands += "$tool -t mangle -F ${names.guard}P 2>/dev/null || true"
                commands += "$tool -t mangle -X ${names.guard}P 2>/dev/null || true"
                if (!preserveGuard) {
                    commands += "$tool -t mangle -D OUTPUT -j ${names.guard} 2>/dev/null || true"
                    commands += "$tool -t filter -D INPUT -j ${names.guard} 2>/dev/null || true"
                    commands += "$tool -t filter -D INPUT -j ${names.guard}I 2>/dev/null || true"
                    commands += "$tool -t filter -F ${names.guard}I 2>/dev/null || true"
                    commands += "$tool -t filter -X ${names.guard}I 2>/dev/null || true"
                    commands += "$tool -t filter -D FORWARD -j ${names.guard} 2>/dev/null || true"
                    commands += "$tool -t filter -F ${names.guard} 2>/dev/null || true"
                    commands += "$tool -t filter -X ${names.guard} 2>/dev/null || true"
                }
                commands += "$tool -t mangle -D OUTPUT -j ${names.output} 2>/dev/null || true"
                commands += "$tool -t mangle -D PREROUTING -j ${names.prerouting} 2>/dev/null || true"
                commands += "$tool -t mangle -D INPUT -j ${names.prerouting}L 2>/dev/null || true"
                commands += "$tool -t filter -D INPUT -j ${names.prerouting} 2>/dev/null || true"
                commands += "$tool -t filter -D INPUT -j ${names.prerouting}I 2>/dev/null || true"
                commands += "$tool -t filter -F ${names.prerouting}I 2>/dev/null || true"
                commands += "$tool -t filter -X ${names.prerouting}I 2>/dev/null || true"
                commands += "$tool -t filter -D FORWARD -j ${names.prerouting} 2>/dev/null || true"
                val chains = listOf(names.output, names.slotA, names.slotB, names.prerouting, names.tetherSlot(SLOT_A), names.tetherSlot(SLOT_B), names.prerouting + "L") +
                    names.guard.takeUnless { preserveGuard }
                for (chain in chains.filterNotNull()) {
                    commands += "$tool -t mangle -F $chain 2>/dev/null || true"
                    commands += "$tool -t mangle -X $chain 2>/dev/null || true"
                }
                commands += "$tool -t filter -F ${names.prerouting} 2>/dev/null || true"
                commands += "$tool -t filter -X ${names.prerouting} 2>/dev/null || true"
                for (slot in listOf(SLOT_A, SLOT_B)) {
                    for (chain in listOf(names.tetherForwardSlot(slot), names.tetherInputSlot(slot))) {
                        commands += "$tool -t filter -F $chain 2>/dev/null || true"
                        commands += "$tool -t filter -X $chain 2>/dev/null || true"
                    }
                }
            }
            commands += "$IPV6 -t filter -D OUTPUT -j ${names.output} 2>/dev/null || true"
            for (chain in listOf(names.output, names.slotA, names.slotB)) {
                commands += "$IPV6 -t filter -F $chain 2>/dev/null || true"
                commands += "$IPV6 -t filter -X $chain 2>/dev/null || true"
            }
            for (ipCommand in listOf("ip", "ip -6")) {
                commands += ipRoutingCleanupCommand(ipCommand, prefix, mask, priority, mirrorSelector, table)
            }
            val tetherSlots = listOf(SLOT_A, SLOT_B).flatMap { slot ->
                listOf(names.tetherSlot(slot), names.tetherForwardSlot(slot), names.tetherInputSlot(slot))
            }
            val ownedChains = listOf(names.output, names.slotA, names.slotB, names.prerouting, names.prerouting + "I", names.prerouting + "L", names.guard + "P") +
                tetherSlots +
                listOf(names.guard, names.guard + "I").takeUnless { preserveGuard }.orEmpty()
            val absentChains = FirewallCommands.absentChains(ownedChains)
            // Matched with case rather than piped through grep: printf and grep are separate
            // executables on Android, and this check runs on every disconnect.
            val routingAbsent = buildList {
                for (ipCommand in listOf("ip", "ip -6")) {
                    add("rules=\$($ipCommand rule show) || false")
                    add("case \"\$rules\" in *'fwmark $prefix/$mask'*) false;; esac")
                    add("case \"\$rules\" in *'fwmark $mirrorSelector'*) false;; esac")
                    if (ipCommand == "ip -6") {
                        add(
                            "set -f; old_ifs=\$IFS; IFS=\$newline; matched=; " +
                                "for line in \$rules; do case \"\$line\" in \"$priority:\"*'iif lo uidrange '*) matched=1; break;; esac; done; " +
                                "IFS=\$old_ifs; set +f; [ -z \"\$matched\" ]",
                        )
                    }
                    table?.let { routeTable ->
                        add("routes=\$($ipCommand route show table $routeTable) || false")
                        add("[ -z \"\$routes\" ]")
                    }
                }
            }.shellAnd()
            val snapshots = "v4_mangle_rules=\$($IPV4 -t mangle -S) && " +
                "v4_filter_rules=\$($IPV4 -t filter -S) && " +
                "v6_mangle_rules=\$($IPV6 -t mangle -S) && " +
                "v6_filter_rules=\$($IPV6 -t filter -S)"
            val hasLine = "newline='\n'; has_line() { case \"\$newline\$1\$newline\" in " +
                "*\"\$newline\$2\$newline\"*) true;; *) false;; esac; }"
            val ownedChainCheck = "owned=; for chain in ${ownedChains.joinToString(" ")}; do " +
                "for rules in \"\$v4_mangle_rules\" \"\$v4_filter_rules\" \"\$v6_mangle_rules\" \"\$v6_filter_rules\"; do " +
                "if has_line \"\$rules\" \"-N \$chain\"; then owned=1; break 2; fi; done; done"
            val noOwnedState = "[ -z \"\$owned\" ] && $routingAbsent"
            val (firewallCommands, routingCommands) = commands.partition { FIREWALL_CLEANUP_COMMAND.matches(it) }
            val individualCleanup = firewallCommands.joinToString("; ") { conditionalFirewallCleanup(it) }
            // One iptables-restore per table replaces a process per deleted hook and chain. Restore
            // commits each table atomically, so its success proves the chains gone; any failure
            // falls back to the individual commands and the read-back they always had.
            val firewallCleanup = "${batchedFirewallCleanup(firewallCommands, ownedChains)}; " +
                "if [ -z \"\$batched\" ]; then $individualCleanup; $absentChains; fi"
            val cleanup = (listOf(firewallCleanup) + routingCommands + routingAbsent).joinToString("; ")
            return "$hasLine; $snapshots || exit 1; $ownedChainCheck; " +
                "if $noOwnedState; then true; else $cleanup; fi"
        }

        fun guardCleanupCommand(appUid: Int, includeFilterTables: Boolean = true): String {
            require(appUid > 0)
            val guard = chainNames(appUid).guard
            val tools = FirewallCommands.tools
            val commands = tools.flatMap { tool ->
                buildList {
                    add("$tool -t mangle -D OUTPUT -j $guard 2>/dev/null || true")
                    add("$tool -t mangle -F $guard 2>/dev/null || true")
                    add("$tool -t mangle -X $guard 2>/dev/null || true")
                    if (includeFilterTables) {
                        add("$tool -t filter -D INPUT -j $guard 2>/dev/null || true")
                        add("$tool -t filter -D INPUT -j ${guard}I 2>/dev/null || true")
                        add("$tool -t filter -F ${guard}I 2>/dev/null || true")
                        add("$tool -t filter -X ${guard}I 2>/dev/null || true")
                        add("$tool -t filter -D FORWARD -j $guard 2>/dev/null || true")
                        add("$tool -t filter -F $guard 2>/dev/null || true")
                        add("$tool -t filter -X $guard 2>/dev/null || true")
                    }
                }
            }.toMutableList()
            commands += FirewallCommands.absentChains(listOf(guard, guard + "I"))
            return commands.joinToString("; ")
        }

        fun guardHookVerifyCommand(plan: TproxyTrafficPlan, appUid: Int): String {
            validatePlan(plan, appUid)
            require(appUid > 0)
            val guard = chainNames(appUid).guard
            return buildList {
                for (tool in FirewallCommands.tools) {
                    add(firstHookIs(tool, "mangle", "OUTPUT", guard))
                    if (plan.runtimeState.tetherUpstreamInterface != null) {
                        add(firstHookIs(tool, "filter", "INPUT", "${guard}I"))
                        add(firstHookIs(tool, "filter", "FORWARD", guard))
                    }
                }
            }.shellAnd()
        }

        fun guardPlanVerifyCommand(plan: TproxyTrafficPlan, appUid: Int): String {
            validatePlan(plan, appUid)
            val guard = chainNames(appUid).guard
            return buildList {
                for (tool in FirewallCommands.tools) {
                    add(firstHookIs(tool, "mangle", "OUTPUT", guard))
                    add(exactChain(tool, "mangle", guard, guardRuleCommands(tool, guard, plan, appUid)))
                    if (plan.runtimeState.tetherUpstreamInterface != null) {
                        add(firstHookIs(tool, "filter", "INPUT", "${guard}I"))
                        add(firstHookIs(tool, "filter", "FORWARD", guard))
                        add(exactChain(tool, "filter", guard, tetherForwardRuleCommands(tool, guard, plan)))
                        add(exactChain(tool, "filter", "${guard}I", tetherInputRuleCommands(tool, "${guard}I", plan)))
                    } else {
                        add("! $tool -t filter -C INPUT -j ${guard}I 2>/dev/null")
                        add("! $tool -t filter -C FORWARD -j $guard 2>/dev/null")
                    }
                }
            }.shellAnd()
        }

        private fun buildGuardCommands(
            tool: String,
            chain: String,
            plan: TproxyTrafficPlan,
            appUid: Int,
        ): List<String> {
            val setup = guardSetupCommands(tool, chain, plan, appUid).shellAnd()
            return listOf("if $tool -t mangle -C OUTPUT -j $chain 2>/dev/null; then true; else $setup; fi")
        }

        private fun buildTetherGuardCommands(tool: String, chain: String, plan: TproxyTrafficPlan): List<String> {
            val setup = tetherGuardSetupCommands(tool, chain, plan).shellAnd()
            val cleanup = tetherGuardCleanupCommands(tool, chain).joinToString("; ")
            return listOf(
                "if $tool -t filter -C INPUT -j ${chain}I 2>/dev/null && " +
                    "$tool -t filter -C FORWARD -j $chain 2>/dev/null; then true; else $cleanup; $setup; fi",
            )
        }

        private fun tetherGuardCleanupCommands(tool: String, chain: String): List<String> = listOf(
            "$tool -t filter -D INPUT -j $chain 2>/dev/null || true",
            "$tool -t filter -D INPUT -j ${chain}I 2>/dev/null || true",
            "$tool -t filter -F ${chain}I 2>/dev/null || true",
            "$tool -t filter -X ${chain}I 2>/dev/null || true",
            "$tool -t filter -D FORWARD -j $chain 2>/dev/null || true",
            "$tool -t filter -F $chain 2>/dev/null || true",
            "$tool -t filter -X $chain 2>/dev/null || true",
        )

        private fun conditionalTetherGuardCleanup(tool: String, chain: String): String = "if $tool -t filter -S $chain >/dev/null 2>&1 || " +
            "$tool -t filter -S ${chain}I >/dev/null 2>&1; then $GUARD_REUSED_FLAG=1; " +
            "${tetherGuardCleanupCommands(tool, chain).joinToString("; ")}; fi"

        private fun tetherGuardSetupCommands(tool: String, chain: String, plan: TproxyTrafficPlan): List<String> = buildList {
            add("$tool -t filter -N $chain")
            addAll(tetherForwardRuleCommands(tool, chain, plan))
            add("$tool -t filter -N ${chain}I")
            addAll(tetherInputRuleCommands(tool, "${chain}I", plan))
            add("$tool -t filter -I INPUT 1 -j ${chain}I")
            add("$tool -t filter -I FORWARD 1 -j $chain")
        }

        private fun tetherGuardRefreshCommands(tool: String, chain: String, plan: TproxyTrafficPlan): List<String> = buildList {
            add("$tool -t filter -D INPUT -j ${chain}I")
            add("$tool -t filter -D FORWARD -j $chain")
            add("$tool -t filter -F $chain")
            addAll(tetherForwardRuleCommands(tool, chain, plan))
            add("$tool -t filter -F ${chain}I")
            addAll(tetherInputRuleCommands(tool, "${chain}I", plan))
            add("$tool -t filter -I INPUT 1 -j ${chain}I")
            add("$tool -t filter -I FORWARD 1 -j $chain")
        }

        private fun tetherForwardRuleCommands(tool: String, chain: String, plan: TproxyTrafficPlan): List<String> = buildList {
            val upstream = requireNotNull(plan.runtimeState.tetherUpstreamInterface)
            add("$tool -t filter -A $chain -i $upstream -j RETURN")
            for (protocol in listOf("tcp", "udp")) {
                add("$tool -t filter -A $chain -p $protocol -m $protocol --dport 53 -j DROP")
            }
            tetherBypassCidrs(tool, plan.runtimeState.bypassLan).forEach { cidr ->
                add("$tool -t filter -A $chain -d $cidr -j RETURN")
            }
            add("$tool -t filter -A $chain -j DROP")
        }

        private fun tetherInputRuleCommands(tool: String, chain: String, plan: TproxyTrafficPlan): List<String> = tetherInputRuleCommands(
            tool = tool,
            chain = chain,
            upstream = requireNotNull(plan.runtimeState.tetherUpstreamInterface),
            target = "DROP",
            guardedState = plan.runtimeState,
        )

        private fun tetherInputRuleCommands(
            tool: String,
            chain: String,
            upstream: String,
            target: String,
            guardedState: TproxyRuntimeState? = null,
        ): List<String> = buildList {
            guardedState?.let { state ->
                add("$tool -t filter -A $chain -m mark --mark ${hex(state.markPrefix)}/${hex(state.markMask)} -j DROP")
            }
            add("$tool -t filter -A $chain -i $upstream -j RETURN")
            for (protocol in listOf("tcp", "udp")) {
                add("$tool -t filter -A $chain -p $protocol -m $protocol --dport 53 -j $target")
            }
        }

        private fun guardSetupCommands(
            tool: String,
            chain: String,
            plan: TproxyTrafficPlan,
            appUid: Int,
        ): List<String> = buildList {
            add("$tool -t mangle -N $chain")
            addAll(guardRuleCommands(tool, chain, plan, appUid))
            add("$tool -t mangle -I OUTPUT 1 -j $chain")
        }

        private fun guardRefreshCommands(
            tool: String,
            chain: String,
            plan: TproxyTrafficPlan,
            appUid: Int,
        ): List<String> = buildList {
            add("$tool -t mangle -D OUTPUT -j $chain")
            add("$tool -t mangle -F $chain")
            addAll(guardRuleCommands(tool, chain, plan, appUid))
            add("$tool -t mangle -I OUTPUT 1 -j $chain")
        }

        private fun guardRuleCommands(
            tool: String,
            chain: String,
            plan: TproxyTrafficPlan,
            appUid: Int,
        ): List<String> = buildList {
            val state = plan.runtimeState
            add(
                "$tool -t mangle -A $chain -m owner --gid-owner $appUid " +
                    "-m mark --mark ${hex(state.markPrefix)}/${hex(state.markMask)} " +
                    "-j MARK --set-xmark 0x0/${hex(TproxyCompatibilityDetector.GROUP_MARK_MASK)}",
            )
            add("$tool -t mangle -A $chain -m owner --gid-owner $appUid -j RETURN")
            add("$tool -t mangle -A $chain -m owner --uid-owner $appUid -j RETURN")
            uidRanges(plan.bypassUids - appUid).forEach { range ->
                add("$tool -t mangle -A $chain -m owner --uid-owner ${range.asArgument()} -j RETURN")
            }
            plan.routeProfileIds.toSortedSet().forEach { profileId ->
                val range = appUidRangeForProfile(profileId)
                add("$tool -t mangle -A $chain -m owner --uid-owner ${range.asArgument()} -j DROP")
            }
        }

        private fun firstHookIs(tool: String, table: String, hook: String, target: String): String = "[ \"\$($tool -t $table -S $hook | grep '^-A $hook ' | head -n 1)\" = " +
            "${shellQuote("-A $hook -j $target")} ]"

        private fun exactChain(
            tool: String,
            table: String,
            chain: String,
            ruleCommands: List<String>,
        ): String {
            val prefix = "$tool -t $table "
            val expected = buildList {
                add("-N $chain")
                ruleCommands.forEach { command ->
                    require(command.startsWith(prefix))
                    add(command.removePrefix(prefix))
                }
            }.joinToString("\n")
            return "actual=\$($tool -t $table -S $chain) && [ \"\$actual\" = ${shellQuote(expected)} ]"
        }

        private fun guardMangleCleanupCommands(tool: String, chain: String): List<String> = listOf(
            "$tool -t mangle -D OUTPUT -j $chain 2>/dev/null || true",
            "$tool -t mangle -F $chain 2>/dev/null || true",
            "$tool -t mangle -X $chain 2>/dev/null || true",
        )

        private fun buildPreroutingCommands(
            tool: String,
            dispatcher: String,
            chain: String,
            plan: TproxyTrafficPlan,
        ): List<String> = buildList {
            val groupMask = hex(TproxyCompatibilityDetector.GROUP_MARK_MASK)
            add("$tool -t mangle -N $dispatcher")
            add("$tool -t mangle -N $chain")
            add("$tool -t mangle -A $dispatcher -j $chain")
            plan.groups.forEach { group ->
                val mark = hex(group.state.mark)
                val onIp = tproxyOnIp(
                    tool,
                    plan.runtimeState.ipv6Enabled,
                    acceptNonLoopback = plan.runtimeState.tetherUpstreamInterface != null,
                )
                for (protocol in listOf("tcp", "udp")) {
                    add(
                        "$tool -t mangle -A $chain -p $protocol -m mark --mark $mark/$groupMask " +
                            "-j TPROXY --on-ip $onIp --on-port ${group.state.port} " +
                            "--tproxy-mark $mark/$groupMask",
                    )
                }
            }
            plan.runtimeState.tetherUpstreamInterface?.let { upstreamInterface ->
                val upstream = upstreamInterface
                val base = plan.groups.single { it.isBase }
                val mark = hex(base.state.mark)
                val onIp = tproxyOnIp(tool, plan.runtimeState.ipv6Enabled, acceptNonLoopback = true)
                val localAddresses = LocalAddresses.forTool(plan.runtimeState.localAddresses, tool)
                add("$tool -t mangle -A $chain -i lo -j RETURN")
                add("$tool -t mangle -A $chain -i $upstream -j RETURN")
                for (protocol in listOf("tcp", "udp")) {
                    add(
                        "$tool -t mangle -A $chain -p $protocol --dport 53 -j TPROXY --on-ip $onIp " +
                            "--on-port ${base.state.port} --tproxy-mark $mark/$groupMask",
                    )
                }
                if (plan.runtimeState.dynamicLocalAddresses) {
                    add("$tool -t mangle -A $chain -m addrtype --dst-type LOCAL -j RETURN")
                } else {
                    localAddresses.forEach { address ->
                        add("$tool -t mangle -A $chain -d $address -j RETURN")
                    }
                }
                tetherBypassCidrs(tool, plan.runtimeState.bypassLan, plan.runtimeState).forEach { cidr ->
                    add("$tool -t mangle -A $chain -d $cidr -j RETURN")
                }
                for (protocol in listOf("tcp", "udp")) {
                    add(
                        "$tool -t mangle -A $chain -p $protocol -j TPROXY --on-ip $onIp " +
                            "--on-port ${base.state.port} --tproxy-mark $mark/$groupMask",
                    )
                }
                add("$tool -t mangle -A $chain -j DROP")
            }
            // A direct connection to a wildcard listener must not depend on an address snapshot.
            // Intercepted traffic carries our mark and retains its original destination port.
            val listenerChain = dispatcher + "L"
            add("$tool -t mangle -N $listenerChain")
            plan.groups.forEach { group ->
                for (protocol in listOf("tcp", "udp")) {
                    add(
                        "$tool -t mangle -A $listenerChain ${listenerDestinationMatch(plan.runtimeState)}-p $protocol --dport ${group.state.port} " +
                            "-m mark ! --mark ${hex(plan.runtimeState.markPrefix)}/${hex(plan.runtimeState.markMask)} -j DROP",
                    )
                }
            }
            add("$tool -t mangle -I INPUT 1 -j $listenerChain")
            add("$tool -t mangle -I PREROUTING 1 -j $dispatcher")
        }

        private fun buildOutputActivationCommands(
            tool: String,
            names: ChainNames,
            plan: TproxyTrafficPlan,
            appUid: Int,
            slot: String,
        ): List<String> {
            val slotChain = names.slot(slot)
            return buildList {
                add("$tool -t mangle -N $slotChain")
                addAll(outputRules(tool, slotChain, plan, appUid))
                add("$tool -t mangle -N ${names.output}")
                add("$tool -t mangle -A ${names.output} -j $slotChain")
                // The startup guard owns position 1 until listeners and routing verify successfully.
                add("$tool -t mangle -I OUTPUT 2 -j ${names.output}")
            }
        }

        private fun buildOutputUpdateCommands(
            tool: String,
            names: ChainNames,
            plan: TproxyTrafficPlan,
            appUid: Int,
            currentSlot: String,
            nextSlot: String,
        ): List<String> {
            val currentChain = names.slot(currentSlot)
            val nextChain = names.slot(nextSlot)
            return buildList {
                add("$tool -t mangle -F $nextChain 2>/dev/null || true")
                add("$tool -t mangle -X $nextChain 2>/dev/null || true")
                add("$tool -t mangle -N $nextChain")
                addAll(outputRules(tool, nextChain, plan, appUid))
                add("$tool -t mangle -R ${names.output} 1 -j $nextChain")
                add("$tool -t mangle -F $currentChain")
                add("$tool -t mangle -X $currentChain")
            }
        }

        private fun buildIpv6DnsMangleActivationCommands(
            names: ChainNames,
            plan: TproxyTrafficPlan,
            appUid: Int,
            slot: String,
        ): List<String> {
            val slotChain = names.slot(slot)
            return buildList {
                add("$IPV6 -t mangle -N $slotChain")
                addAll(ipv6DnsMangleRules(slotChain, plan, appUid))
                add("$IPV6 -t mangle -N ${names.output}")
                add("$IPV6 -t mangle -A ${names.output} -j $slotChain")
                // The startup guard owns position 1 until listeners and routing verify successfully.
                add("$IPV6 -t mangle -I OUTPUT 2 -j ${names.output}")
            }
        }

        private fun buildIpv6DnsMangleUpdateCommands(
            names: ChainNames,
            plan: TproxyTrafficPlan,
            appUid: Int,
            currentSlot: String,
            nextSlot: String,
        ): List<String> {
            val currentChain = names.slot(currentSlot)
            val nextChain = names.slot(nextSlot)
            return buildList {
                add("$IPV6 -t mangle -F $nextChain 2>/dev/null || true")
                add("$IPV6 -t mangle -X $nextChain 2>/dev/null || true")
                add("$IPV6 -t mangle -N $nextChain")
                addAll(ipv6DnsMangleRules(nextChain, plan, appUid))
                add("$IPV6 -t mangle -R ${names.output} 1 -j $nextChain")
                add("$IPV6 -t mangle -F $currentChain")
                add("$IPV6 -t mangle -X $currentChain")
            }
        }

        /**
         * Marks IPv6 UDP/53 packets for the `ip -6 rule fwmark ... unreachable` rule so Android's
         * `netd` gets `ENETUNREACH` instead of `EPERM` from `ip6tables -t filter REJECT`. `netd`
         * treats `EPERM` as a network-restricted drop and refuses to record failure stats for that
         * server, which can deadlock DNS when the IPv4 server briefly trips `BROKEN`.
         */
        private fun ipv6DnsMangleRules(
            chain: String,
            plan: TproxyTrafficPlan,
            appUid: Int,
        ): List<String> = buildList {
            val state = plan.runtimeState
            val prefix = hex(state.markPrefix)
            val mask = hex(state.markMask)
            val baseMark = hex(plan.groups.single { it.isBase }.state.mark)
            val groupMask = hex(TproxyCompatibilityDetector.GROUP_MARK_MASK)
            add(
                "$IPV6 -t mangle -A $chain -m owner --gid-owner $appUid " +
                    "-m mark --mark $prefix/$mask -j MARK --set-xmark 0x0/$groupMask",
            )
            add("$IPV6 -t mangle -A $chain -m owner --gid-owner $appUid -j RETURN")
            if (!state.rejectSystemIpv6Dns) return@buildList
            add("$IPV6 -t mangle -A $chain -m owner --uid-owner $appUid -j RETURN")
            add("$IPV6 -t mangle -A $chain -d ${loopbackCidr(IPV6)} -j RETURN")
            uidRanges(plan.blockedUids - appUid).forEach { range ->
                add("$IPV6 -t mangle -A $chain -m owner --uid-owner ${range.asArgument()} -j DROP")
            }
            outputNonLoopbackReturnedCidrs(IPV6).forEach { cidr ->
                add("$IPV6 -t mangle -A $chain -d $cidr -j RETURN")
            }
            state.standDownRoutes.filter { ':' in it }.forEach { cidr ->
                add("$IPV6 -t mangle -A $chain -d $cidr -j RETURN")
            }
            uidRanges(plan.bypassUids - appUid).forEach { range ->
                add("$IPV6 -t mangle -A $chain -m owner --uid-owner ${range.asArgument()} -j RETURN")
            }
            add("$IPV6 -t mangle -A $chain -p udp --dport 53 -j MARK --set-xmark $baseMark/$groupMask")
        }

        private fun buildIpv6RejectActivationCommands(
            names: ChainNames,
            plan: TproxyTrafficPlan,
            appUid: Int,
            slot: String,
        ): List<String> {
            val slotChain = names.slot(slot)
            return buildList {
                add("$IPV6 -t filter -N $slotChain")
                addAll(ipv6RejectRules(slotChain, plan, appUid))
                add("$IPV6 -t filter -N ${names.output}")
                add("$IPV6 -t filter -A ${names.output} -j $slotChain")
                add("$IPV6 -t filter -I OUTPUT 1 -j ${names.output}")
                if (plan.runtimeState.tetherUpstreamInterface != null) {
                    val forwardChain = names.tetherForwardSlot(plan.runtimeState.tetherChainSlot)
                    val inputChain = names.tetherInputSlot(plan.runtimeState.tetherChainSlot)
                    add("$IPV6 -t filter -N ${names.prerouting}")
                    add("$IPV6 -t filter -N $forwardChain")
                    add("$IPV6 -t filter -A ${names.prerouting} -j $forwardChain")
                    addAll(ipv6TetherRejectRules(forwardChain, plan))
                    add("$IPV6 -t filter -N ${names.prerouting}I")
                    add("$IPV6 -t filter -N $inputChain")
                    add("$IPV6 -t filter -A ${names.prerouting}I -j $inputChain")
                    addAll(tetherInputRuleCommands(IPV6, inputChain, requireNotNull(plan.runtimeState.tetherUpstreamInterface), "REJECT --reject-with icmp6-no-route"))
                    add("$IPV6 -t filter -I INPUT 1 -j ${names.prerouting}I")
                    add("$IPV6 -t filter -I FORWARD 1 -j ${names.prerouting}")
                }
            }
        }

        private fun buildIpv6RejectUpdateCommands(
            names: ChainNames,
            plan: TproxyTrafficPlan,
            appUid: Int,
            currentSlot: String,
            nextSlot: String,
        ): List<String> {
            val currentChain = names.slot(currentSlot)
            val nextChain = names.slot(nextSlot)
            return buildList {
                add("$IPV6 -t filter -F $nextChain 2>/dev/null || true")
                add("$IPV6 -t filter -X $nextChain 2>/dev/null || true")
                add("$IPV6 -t filter -N $nextChain")
                addAll(ipv6RejectRules(nextChain, plan, appUid))
                add("$IPV6 -t filter -R ${names.output} 1 -j $nextChain")
                add("$IPV6 -t filter -F $currentChain")
                add("$IPV6 -t filter -X $currentChain")
            }
        }

        private fun ipv6RejectRules(
            chain: String,
            plan: TproxyTrafficPlan,
            appUid: Int,
        ): List<String> = buildList {
            val reject = "REJECT --reject-with icmp6-no-route"
            add("$IPV6 -t filter -A $chain -m owner --gid-owner $appUid -j RETURN")
            add("$IPV6 -t filter -A $chain -m owner --uid-owner $appUid -j RETURN")
            add("$IPV6 -t filter -A $chain -d ${loopbackCidr(IPV6)} -j RETURN")
            uidRanges(plan.blockedUids - appUid).forEach { range ->
                add("$IPV6 -t filter -A $chain -m owner --uid-owner ${range.asArgument()} -j $reject")
            }
            outputNonLoopbackReturnedCidrs(IPV6).forEach { cidr ->
                add("$IPV6 -t filter -A $chain -d $cidr -j RETURN")
            }
            // With IPv6 off for the core, what Stand down hands over goes to the other VPN instead of being refused.
            plan.runtimeState.standDownRoutes.filter { ':' in it }.forEach { cidr ->
                add("$IPV6 -t filter -A $chain -d $cidr -j RETURN")
            }
            uidRanges(plan.bypassUids - appUid).forEach { range ->
                add("$IPV6 -t filter -A $chain -m owner --uid-owner ${range.asArgument()} -j RETURN")
            }
            // Android's system resolver (netd) runs outside managed app UIDs. Blocking its IPv6
            // DNS/DoT forces fallback to IPv4 (which TPROXY captures), except on IPv6-only-DNS
            // networks (e.g. 464XLAT) where no IPv4 resolver exists.
            // TCP uses tcp-reset so connect() gets immediate ECONNREFUSED instead of SYN-timeout
            // hangs or EPERM; UDP/53 uses fwmark policy routing (ENETUNREACH) when available so
            // netd records failures instead of treating EPERM as network-restricted.
            if (plan.runtimeState.rejectSystemIpv6Dns) {
                add("$IPV6 -t filter -A $chain -p tcp --dport 53 -j REJECT --reject-with tcp-reset")
                if (!plan.runtimeState.usesIpv6DnsUnreachableRouting) {
                    add("$IPV6 -t filter -A $chain -p udp --dport 53 -j $reject")
                }
                add("$IPV6 -t filter -A $chain -p tcp --dport 853 -j REJECT --reject-with tcp-reset")
            }
            if (plan.runtimeState.bypassLan) {
                if (!plan.runtimeState.rejectSystemIpv6Dns) {
                    plan.routeProfileIds.toSortedSet().forEach { profileId ->
                        val profile = appUidRangeForProfile(profileId).asArgument()
                        for (protocol in listOf("tcp", "udp")) {
                            add("$IPV6 -t filter -A $chain -m owner --uid-owner $profile -p $protocol --dport 53 -j $reject")
                        }
                    }
                }
                plan.groups.filter { it.isForced }.forEach { group ->
                    uidRanges(group.uids).forEach { range ->
                        add("$IPV6 -t filter -A $chain -m owner --uid-owner ${range.asArgument()} -j $reject")
                    }
                }
                localLanCidrs(IPV6).forEach { cidr ->
                    add("$IPV6 -t filter -A $chain -d $cidr -j RETURN")
                }
            }
            plan.routeProfileIds.toSortedSet().forEach { profileId ->
                add(
                    "$IPV6 -t filter -A $chain -m owner --uid-owner ${appUidRangeForProfile(profileId).asArgument()} " +
                        "-j $reject",
                )
            }
        }

        private fun ipv6TetherRejectRules(chain: String, plan: TproxyTrafficPlan): List<String> = buildList {
            val upstream = requireNotNull(plan.runtimeState.tetherUpstreamInterface)
            add("$IPV6 -t filter -A $chain -i $upstream -j RETURN")
            for (protocol in listOf("tcp", "udp")) {
                add("$IPV6 -t filter -A $chain -p $protocol --dport 53 -j REJECT --reject-with icmp6-no-route")
            }

            tetherBypassCidrs(IPV6, plan.runtimeState.bypassLan, plan.runtimeState).forEach { cidr ->
                add("$IPV6 -t filter -A $chain -d $cidr -j RETURN")
            }
            add("$IPV6 -t filter -A $chain -j REJECT --reject-with icmp6-no-route")
        }

        private fun outputRules(
            tool: String,
            chain: String,
            plan: TproxyTrafficPlan,
            appUid: Int,
        ): List<String> = buildList {
            val state = plan.runtimeState
            val prefix = hex(state.markPrefix)
            val mask = hex(state.markMask)
            val base = plan.groups.single { it.isBase }
            val baseMark = hex(base.state.mark)
            val groupMask = hex(TproxyCompatibilityDetector.GROUP_MARK_MASK)
            add(
                "$tool -t mangle -A $chain -m owner --gid-owner $appUid " +
                    "-m mark --mark $prefix/$mask -j MARK --set-xmark 0x0/$groupMask",
            )
            add("$tool -t mangle -A $chain -m owner --gid-owner $appUid -j RETURN")
            add("$tool -t mangle -A $chain -m owner --uid-owner $appUid -j RETURN")
            state.groups.forEach { group ->
                for (protocol in listOf("tcp", "udp")) {
                    add(
                        "$tool -t mangle -A $chain ${
                            localDestinationMatch(state)
                        } -p $protocol " +
                            "--dport ${group.port} -j DROP",
                    )
                }
            }
            add("$tool -t mangle -A $chain -d ${loopbackCidr(tool)} -j RETURN")
            uidRanges(plan.blockedUids - appUid).forEach { range ->
                add("$tool -t mangle -A $chain -m owner --uid-owner ${range.asArgument()} -j DROP")
            }
            outputNonLoopbackReturnedCidrs(tool).forEach { cidr ->
                add("$tool -t mangle -A $chain -d $cidr -j RETURN")
            }
            // Stand down hands everything the other VPN routes, DNS included, to it. The rules below
            // stay in place, so verification and a later resume see the usual chain.
            state.standDownRoutes.filter { (':' in it) == (tool == IPV6) }.forEach { cidr ->
                add("$tool -t mangle -A $chain -d $cidr -j RETURN")
            }
            uidRanges(plan.bypassUids - appUid).forEach { range ->
                add("$tool -t mangle -A $chain -m owner --uid-owner ${range.asArgument()} -j RETURN")
            }
            val (forcedGroups, ruleGroups) = plan.groups.filterNot { it.isBase }.partition { it.isForced }
            forcedGroups.forEach { group ->
                uidRanges(group.uids).forEach { range ->
                    for (protocol in listOf("tcp", "udp")) {
                        val match = "-m owner --uid-owner ${range.asArgument()} -p $protocol --dport 53"
                        add("$tool -t mangle -A $chain $match -j MARK --set-xmark ${hex(group.state.mark)}/$groupMask")
                        add("$tool -t mangle -A $chain $match -j RETURN")
                    }
                }
            }
            if (state.dnsProxyActive) {
                // The root dnsproxyd proxy intercepts Android's system resolver per-UID, so leave
                // netd (UID 0) unmarked for bypassed apps while still capturing direct port-53
                // sockets from managed app ranges ahead of LAN bypass.
                plan.routeProfileIds.toSortedSet().forEach { profileId ->
                    val range = appUidRangeForProfile(profileId).asArgument()
                    for (protocol in listOf("tcp", "udp")) {
                        add(
                            "$tool -t mangle -A $chain -m owner --uid-owner $range " +
                                "-p $protocol --dport 53 -j MARK --set-xmark $baseMark/$groupMask",
                        )
                    }
                }
            } else {
                // Android sends application DNS through a system resolver UID outside the managed app ranges.
                for (protocol in listOf("tcp", "udp")) {
                    add("$tool -t mangle -A $chain -p $protocol --dport 53 -j MARK --set-xmark $baseMark/$groupMask")
                }
            }
            // Forced groups ignore routing rules, LAN bypass included, so they are marked before it.
            // DNS is already marked by now and keeps going to the core.
            forcedGroups.forEach { group ->
                uidRanges(group.uids).forEach { range ->
                    addMarkRules(tool, chain, range, group.state.mark, groupMask)
                }
            }
            if (state.bypassLan) {
                localLanCidrs(tool, state).forEach { cidr ->
                    add("$tool -t mangle -A $chain -d $cidr -m mark ! --mark $prefix/$mask -j RETURN")
                }
            }
            // Auto-routing leaves another VPN's own networks to it, the same way as the LAN.
            subtractCidrs(
                state.otherVpnRoutes.filter { (':' in it) == (tool == IPV6) },
                activeFakeDnsCidrs(state, tool),
            ).forEach { cidr ->
                add("$tool -t mangle -A $chain -d $cidr -m mark ! --mark $prefix/$mask -j RETURN")
            }
            ruleGroups.forEach { group ->
                uidRanges(group.uids).forEach { range ->
                    addMarkRules(tool, chain, range, group.state.mark, groupMask)
                }
            }
            add("$tool -t mangle -A $chain -m mark --mark $prefix/$mask -j RETURN")
            plan.routeProfileIds.toSortedSet().forEach { profileId ->
                addMarkRules(tool, chain, appUidRangeForProfile(profileId), base.state.mark, groupMask)
            }
            add("$tool -t mangle -A $chain -m mark --mark $prefix/$mask -j RETURN")
            plan.routeProfileIds.toSortedSet().forEach { profileId ->
                val range = appUidRangeForProfile(profileId)
                add("$tool -t mangle -A $chain -m owner --uid-owner ${range.asArgument()} -j DROP")
            }
        }

        private fun MutableList<String>.addMarkRules(
            tool: String,
            chain: String,
            range: IntRange,
            mark: Int,
            markMask: String,
        ) {
            val markHex = hex(mark)
            for (protocol in listOf("tcp", "udp")) {
                add(
                    "$tool -t mangle -A $chain -m owner --uid-owner ${range.asArgument()} -p $protocol " +
                        "-j MARK --set-xmark $markHex/$markMask",
                )
            }
        }

        private fun localDestinationMatch(state: TproxyRuntimeState): String = if (state.ipv6Enabled || state.tetherUpstreamInterface != null) "-o lo" else "-d 127.0.0.0/8"

        private fun canonicalLocalDestinationMatch(state: TproxyRuntimeState, protocol: String): String = "${localDestinationMatch(state)} -p $protocol"

        private fun listenerDestinationMatch(state: TproxyRuntimeState): String = if (state.ipv6Enabled || state.tetherUpstreamInterface != null) "" else "-d 127.0.0.0/8 "

        private fun tproxyOnIp(tool: String, ipv6Enabled: Boolean, acceptNonLoopback: Boolean = false): String = when {
            tool == IPV6 -> "::"
            ipv6Enabled || acceptNonLoopback -> "0.0.0.0"
            else -> "127.0.0.1"
        }

        private fun activeFakeDnsCidrs(state: TproxyRuntimeState?, tool: String): List<String> {
            if (state == null) return emptyList()
            return if (tool == IPV6) {
                listOfNotNull(state.fakeDnsIpv6Pool.takeIf { state.ipv6Enabled })
            } else {
                listOfNotNull(state.fakeDnsIpv4Pool)
            }
        }

        private fun tetherBypassCidrs(
            tool: String,
            bypassLan: Boolean,
            state: TproxyRuntimeState? = null,
        ): List<String> {
            val excluded = activeFakeDnsCidrs(state, tool)
            return if (tool == IPV6) {
                IPV6_ALWAYS_BYPASS_CIDRS + subtractCidrs(IPV6_LAN_CIDRS.takeIf { bypassLan }.orEmpty(), excluded)
            } else {
                IPV4_ALWAYS_BYPASS_CIDRS + subtractCidrs(IPV4_LAN_CIDRS.takeIf { bypassLan }.orEmpty(), excluded)
            }
        }

        private fun localLanCidrs(tool: String, state: TproxyRuntimeState? = null): List<String> {
            val base = if (tool == IPV6) {
                IPV6_LAN_CIDRS + "fe80::/10"
            } else {
                IPV4_LAN_CIDRS + "169.254.0.0/16"
            }
            return subtractCidrs(base, activeFakeDnsCidrs(state, tool))
        }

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
    }
}

private fun loopbackCidr(tool: String): String = if (tool == IPV6) "::1/128" else "127.0.0.0/8"

private fun outputNonLoopbackReturnedCidrs(tool: String): List<String> = if (tool == IPV6) {
    listOf("ff00::/8")
} else {
    listOf("224.0.0.0/4", "255.255.255.255/32")
}

// Groups that skip routing rules: always-proxied apps and apps forced through a server.
private val TproxyTrafficGroup.isForced: Boolean
    get() = !isBase && state.routeKey < 0 && state.routeKey != Long.MIN_VALUE

private fun uidRanges(uids: Set<Int>): List<IntRange> {
    val sorted = uids.filter(::isApplicationUid).toSortedSet()
    if (sorted.isEmpty()) return emptyList()
    val ranges = mutableListOf<IntRange>()
    var start = sorted.first()
    var previous = start
    sorted.drop(1).forEach { uid ->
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

private fun validatePlan(plan: TproxyTrafficPlan, appUid: Int) {
    require(appUid > 0)
    require(plan.groups.isNotEmpty() && plan.groups.count { it.isBase } == 1)
    require(plan.groups.map { it.state } == plan.runtimeState.groups)
    require(plan.routeProfileIds.all { it >= 0 })
    require(plan.runtimeState.tetherUpstreamInterface.let { it == null || TETHER_INTERFACE_PATTERN.matches(it) })
}

private fun IntRange.asArgument(): String = if (first == last) first.toString() else "$first-$last"

private fun hex(value: Int): String = "0x${value.toUInt().toString(16)}"

private val TETHER_INTERFACE_PATTERN = Regex("[A-Za-z0-9_.:-]{1,15}")

private fun chainNames(appUid: Int): ChainNames {
    require(appUid > 0)
    val suffix = appUid.toString(16)
    return ChainNames(
        guard = "MXG$suffix",
        output = "MXO$suffix",
        slotA = "MXOA$suffix",
        slotB = "MXOB$suffix",
        prerouting = "MXP$suffix",
    )
}

private data class ChainNames(
    val guard: String,
    val output: String,
    val slotA: String,
    val slotB: String,
    val prerouting: String,
) {
    fun slot(value: String): String = if (value == TproxyManager.SLOT_A) slotA else slotB

    fun tetherSlot(value: String): String {
        require(value == TproxyManager.SLOT_A || value == TproxyManager.SLOT_B)
        return prerouting + value.uppercase()
    }

    fun tetherForwardSlot(value: String): String = tetherSlot(value) + "F"

    fun tetherInputSlot(value: String): String = tetherSlot(value) + "I"
}

internal fun tproxyListenerVerifyCommand(state: TproxyRuntimeState): String = listenerChecks(state).shellAnd()

/**
 * Captures each protocol's listeners straight into a variable. Piping one listing through printf
 * failed under UDP load: every transparent socket the core opens for UDP replies is listed, and
 * printf, an executable on Android, rejects an argument over 128 KiB.
 */
private fun listenerChecks(state: TproxyRuntimeState): List<String> = buildList {
    add("has_port() { case \"\$1\" in *\":\$2 \"*|*\".\$2 \"*) true;; *) return 1;; esac; }")
    add("tcp_listeners=\$(ss -lnt)")
    add("udp_listeners=\$(ss -lnu)")
    state.groups.forEach { group ->
        add("has_port \"\$tcp_listeners\" ${group.port}")
        add("has_port \"\$udp_listeners\" ${group.port}")
    }
}

private val FIREWALL_CLEANUP_COMMAND = Regex(
    """^(iptables|ip6tables) -w 2 -t (mangle|filter) -([DFX]) ([A-Za-z0-9_]+)(?: -j ([A-Za-z0-9_]+))? 2>/dev/null \|\| true$""",
)

private fun conditionalFirewallCleanup(command: String): String {
    val match = FIREWALL_CLEANUP_COMMAND.matchEntire(command) ?: return command
    val tool = match.groupValues[1]
    val table = match.groupValues[2]
    val action = match.groupValues[3]
    val chain = match.groupValues[4]
    val target = match.groupValues[5]
    val snapshot = "${if (tool == "iptables") "v4" else "v6"}_${table}_rules"
    val rule = if (action == "D") "-A $chain -j $target" else "-N $chain"
    return "if has_line \"\$$snapshot\" ${shellQuote(rule)}; then $command; fi"
}

/**
 * Collects the deletions [conditionalFirewallCleanup] would run one by one into a restore payload
 * per table, from the same snapshots, and applies them. Leaves `batched` set only when every owned
 * chain the snapshots show has a deletion queued and every non-empty table committed; otherwise the
 * caller runs the single commands and reads the tables back. Payload lines hold only chain names,
 * so the echo builtin carries them safely.
 */
private fun batchedFirewallCleanup(commands: List<String>, ownedChains: List<String>): String {
    val deletions = commands.mapNotNull { FIREWALL_CLEANUP_COMMAND.matchEntire(it)?.groupValues }.map { groups ->
        val tool = groups[1]
        val table = groups[2]
        val action = groups[3]
        val chain = groups[4]
        val existing = if (action == "D") "-A $chain -j ${groups[5]}" else "-N $chain"
        val line = if (action == "D") "-D $chain -j ${groups[5]}" else "-$action $chain"
        BatchedDeletion(tool, table, "${if (tool == "iptables") "v4" else "v6"}_$table", existing, line)
    }
    val batches = deletions.distinctBy { it.snapshot }
    val snapshots = listOf("v4_mangle", "v4_filter", "v6_mangle", "v6_filter")
    val reset = snapshots.joinToString("; ") { "${it}_batch=" }
    val coverage = snapshots.joinToString("; ") { snapshot ->
        "for chain in ${ownedChains.joinToString(" ")}; do if has_line \"\$${snapshot}_rules\" \"-N \$chain\" && " +
            "! has_line \"\$${snapshot}_batch\" \"-X \$chain\"; then batched=; fi; done"
    }
    val collect = deletions.joinToString("; ") { deletion ->
        "if has_line \"\$${deletion.snapshot}_rules\" ${shellQuote(deletion.existing)}; then " +
            "${deletion.snapshot}_batch=\"\$${deletion.snapshot}_batch${deletion.line}\$newline\"; fi"
    }
    val apply = batches.joinToString("; ") { batch ->
        val restore = FirewallCommands.restore(if (batch.tool == "iptables") IPV4 else IPV6)
        "if [ -n \"\$${batch.snapshot}_batch\" ]; then echo \"*${batch.table}\$newline\$${batch.snapshot}_batch\"COMMIT | " +
            "$restore 2>/dev/null || batched=; fi"
    }
    return "batched=1; $reset; $collect; $coverage; if [ -n \"\$batched\" ]; then $apply; fi"
}

private data class BatchedDeletion(
    val tool: String,
    val table: String,
    val snapshot: String,
    val existing: String,
    val line: String,
)

/**
 * Whether IPv6-disabled TPROXY should reject system-resolver (netd) IPv6 DNS/DoT so queries fall
 * back to IPv4. False only when the physical network advertises DNS servers and every one of them
 * is IPv6 (e.g. cellular 464XLAT), where rejecting IPv6 DNS would leave netd with no fallback.
 */
fun shouldRejectSystemIpv6Dns(networkDnsServers: List<String>): Boolean = networkDnsServers.isEmpty() || networkDnsServers.any { ':' !in it }

private const val IPV6_UNREACHABLE_PROBE_TABLE = 19_600
private const val IPV6_UNREACHABLE_PROBE_PRIORITY = 9_989
private const val IPV6_UNREACHABLE_PROBE_UID = 99_998
private const val IPV6_UNREACHABLE_PROBE_FWMARK = "0x08000000/0x18000000"

internal fun ipv6UnreachableRoutingProbeCommand(): String {
    val table = IPV6_UNREACHABLE_PROBE_TABLE
    val priority = IPV6_UNREACHABLE_PROBE_PRIORITY
    val uidRange = "$IPV6_UNREACHABLE_PROBE_UID-$IPV6_UNREACHABLE_PROBE_UID"
    return "[ -z \"\$(ip -6 rule show pref $priority 2>/dev/null)\" ] && " +
        "[ -z \"\$(ip -6 route show table $table 2>/dev/null)\" ] && " +
        "{ ip -6 route replace unreachable default table $table && " +
        "ip -6 route replace throw fc00::/7 table $table && " +
        "ip -6 rule add iif lo uidrange $uidRange table $table pref $priority && " +
        "ip -6 rule add fwmark $IPV6_UNREACHABLE_PROBE_FWMARK unreachable pref $priority; " +
        "result=\$?; " +
        "ip -6 rule del fwmark $IPV6_UNREACHABLE_PROBE_FWMARK pref $priority 2>/dev/null || true; " +
        "ip -6 rule del pref $priority iif lo uidrange $uidRange table $table 2>/dev/null || true; " +
        "ip -6 route del throw fc00::/7 table $table 2>/dev/null || true; " +
        "ip -6 route del unreachable default table $table 2>/dev/null || true; " +
        "[ \$result -eq 0 ]; }"
}

private fun ipv6UnreachableSetup(plan: TproxyTrafficPlan, appUid: Int): String? {
    val state = plan.runtimeState
    val table = state.routeTable
    val priority = state.rulePriority
    val markPrefix = "0x${state.markPrefix.toUInt().toString(16)}"
    val markMask = "0x${state.markMask.toUInt().toString(16)}"
    val batch = buildList {
        if (state.hasActiveIpv6UnreachableRouting) {
            val ranges = routedUidRanges(plan.bypassUids + appUid, plan.routeProfileIds)
            if (ranges.isNotEmpty()) {
                val throwCidrs = buildList {
                    add("ff00::/8")
                    if (state.bypassLan) addAll(listOf("fc00::/7", "fe80::/10"))
                    addAll(state.standDownRoutes.filter { ':' in it })
                }.distinct()
                add("route replace unreachable default table $table")
                throwCidrs.forEach { cidr -> add("route replace throw $cidr table $table") }
                ranges.forEach { range ->
                    add("rule add iif lo uidrange ${range.first}-${range.last} table $table pref $priority")
                }
            }
        }
        if (state.usesIpv6DnsUnreachableRouting) {
            add("rule add fwmark $markPrefix/$markMask unreachable pref $priority")
        }
    }
    if (batch.isEmpty()) return null
    return "printf '%s\\n' ${shellQuote(batch.joinToString("\n"))} | ip -6 -batch -"
}

private fun ipv6UnreachableUpdate(plan: TproxyTrafficPlan, appUid: Int): String {
    val state = plan.runtimeState
    val priority = state.rulePriority
    val table = state.routeTable
    val markPrefix = "0x${state.markPrefix.toUInt().toString(16)}"
    val markMask = "0x${state.markMask.toUInt().toString(16)}"
    val removeOld = "newline='\n'; ip_rules=\$(ip -6 rule show 2>/dev/null) || exit 1; " +
        "ip_routes=\$(ip -6 route show table $table 2>/dev/null) || exit 1; " +
        "ip_batch=; set -f; ip_ifs=\$IFS; IFS=\$newline; " +
        "for line in \$ip_rules; do case \" \$line \" in " +
        "\" $priority:\"*\"iif lo uidrange \"*\" lookup $table \"*) " +
        "ip_batch=\"\${ip_batch}rule del pref $priority \${line#*:}\$newline\";; " +
        "\" $priority:\"*\"fwmark $markPrefix/$markMask\"*) " +
        "ip_batch=\"\${ip_batch}rule del fwmark $markPrefix/$markMask pref $priority\$newline\";; esac; done; " +
        "for rline in \$ip_routes; do case \"\$rline\" in " +
        "'unreachable default'*) ip_batch=\"\${ip_batch}route del unreachable default table $table\$newline\";; " +
        "'throw '*) rdest=\${rline#throw }; rdest=\${rdest%% *}; " +
        "ip_batch=\"\${ip_batch}route del throw \$rdest table $table\$newline\";; esac; done; " +
        "IFS=\$ip_ifs; set +f; " +
        "[ -z \"\$ip_batch\" ] || echo \"\$ip_batch\" | ip -6 -force -batch - >/dev/null 2>&1"
    val setup = ipv6UnreachableSetup(plan, appUid)
    return if (setup != null) "$removeOld && $setup" else removeOld
}

private fun routedUidRanges(
    bypassUids: Set<Int>,
    profileIds: Set<Int>,
): List<IntRange> {
    val ranges = mutableListOf<IntRange>()
    profileIds.toSortedSet().forEach { profileId ->
        val profileRange = appUidRangeForProfile(profileId)
        val excluded = bypassUids.filter { it in profileRange }.toSortedSet()
        var start = profileRange.first
        for (uid in excluded) {
            if (start < uid) ranges += start..(uid - 1)
            start = uid + 1
        }
        if (start <= profileRange.last) ranges += start..profileRange.last
    }
    return ranges
}

/**
 * Removes one IP family's TPROXY rules and routes through a single `ip -batch`, planned from one
 * rule listing with shell builtins: every `ip` process costs more than the change it makes. A
 * listing that cannot be read leaves the batch empty, and the caller's read-back fails the stage.
 */
private fun ipRoutingCleanupCommand(
    ipCommand: String,
    prefix: String,
    mask: String,
    priority: Int,
    mirrorSelector: String,
    table: Int?,
): String {
    val anyAddress = if (ipCommand == "ip -6") "::/0" else "0.0.0.0/0"
    val mirrorPriority = TproxyManager.OTHER_VPN_RULE_PRIORITY
    val knownRoutes = buildList {
        table?.let {
            add("route del local $anyAddress dev lo table $it")
            if (ipCommand == "ip -6") add("route del unreachable default table $it")
        }
    }
    val ipv6UnreachableCleanup = if (ipCommand == "ip -6") {
        "\"$priority:\"*\"iif lo uidrange \"*\" lookup \"*) ip_table=\${line##*lookup }; ip_table=\${ip_table%% *}; " +
            "case \"\$ip_table\" in ''|*[!0-9]*) ;; " +
            "*) case \"\$newline\$ip_v6_tables\" in *\"\$newline\$ip_table\$newline\"*) ;; " +
            "*) ip_v6_tables=\"\$ip_v6_tables\$ip_table\$newline\";; esac;; esac; " +
            "ip_batch=\"\${ip_batch}rule del pref $priority \${line#*:}\$newline\";; "
    } else {
        ""
    }
    val ipv6OwnedRoutes = if (ipCommand == "ip -6") {
        val seed = table?.let { "ip_v6_tables=\"$it\$newline\"; " } ?: "ip_v6_tables=; "
        val collectThrows = "; for ip_t in \$ip_v6_tables; do " +
            "IFS=\$ip_ifs; ip_routes=\$(ip -6 route show table \$ip_t 2>/dev/null); IFS=\$newline; " +
            "ip_batch=\"\${ip_batch}route del unreachable default table \$ip_t\$newline\"; " +
            "for rline in \$ip_routes; do case \"\$rline\" in " +
            "'throw '*) rdest=\${rline#throw }; rdest=\${rdest%% *}; " +
            "ip_batch=\"\${ip_batch}route del throw \$rdest table \$ip_t\$newline\";; esac; done; done"
        seed to collectThrows
    } else {
        "" to ""
    }
    val plan = "${ipv6OwnedRoutes.first}ip_rules=\$($ipCommand rule show 2>/dev/null); ip_batch=; set -f; ip_ifs=\$IFS; IFS=\$newline; " +
        "for line in \$ip_rules; do case \"\$line\" in " +
        "\"$priority:\"*\"fwmark $prefix/$mask\"*) ip_table=\${line##*lookup }; ip_table=\${ip_table%% *}; " +
        "case \"\$ip_table\" in ''|*[!0-9]*) ;; " +
        "*) ip_batch=\"\${ip_batch}route del local $anyAddress dev lo table \$ip_table\$newline\";; esac; " +
        "ip_batch=\"\${ip_batch}rule del fwmark $prefix/$mask pref $priority\$newline\";; " +
        ipv6UnreachableCleanup +
        "\"$mirrorPriority:\"*\"fwmark $mirrorSelector\"*) " +
        "ip_batch=\"\${ip_batch}rule del fwmark $mirrorSelector pref $mirrorPriority\$newline\";; " +
        "esac; done${ipv6OwnedRoutes.second}; IFS=\$ip_ifs; set +f" +
        knownRoutes.joinToString("") { "; ip_batch=\"\${ip_batch}$it\$newline\"" }
    return "$plan; [ -z \"\$ip_batch\" ] || echo \"\$ip_batch\" | $ipCommand -force -batch - >/dev/null 2>&1; true"
}
