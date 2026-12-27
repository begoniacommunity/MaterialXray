package com.material.xray.core.connection

import com.material.xray.core.common.log.LogBuffer
import com.material.xray.core.common.log.LogSource
import com.material.xray.core.connection.routing.TproxyTrafficPlan
import com.material.xray.core.connection.routing.TunManager
import com.material.xray.core.model.ConnectionProgress
import com.material.xray.core.model.ProfileRoutingOverrideEngine
import com.material.xray.core.model.Protocol
import com.material.xray.core.model.RootConnectionBackend
import com.material.xray.core.model.ServerConfig
import com.material.xray.core.model.XrayOutbound
import com.material.xray.core.model.XrayRuntimeSettings
import com.material.xray.core.model.resolveDnsServersForIpv6
import com.material.xray.core.telemetry.ConnectionTelemetryStep
import com.material.xray.core.xray.ConfigGenerator
import com.material.xray.core.xray.OtherVpnDns
import com.material.xray.core.xray.PROTECTED_FROM_VPN_MARK
import com.material.xray.core.xray.TUN_INBOUND_TAG
import com.material.xray.core.xray.XRAY_LATENCY_PROBE_INBOUND_TAG
import com.material.xray.core.xray.XrayApiEndpoint
import com.material.xray.core.xray.XrayInbound
import com.material.xray.core.xray.coreSocket
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * Writes the core's config for a connect, and keeps the inputs of the running one in [active] so
 * routing changes can be swapped into the live core without a restart.
 */
internal class XrayConfigWriter(
    private val configGenerator: ConfigGenerator,
    private val environment: ConnectionEnvironment,
    private val xrayBinary: ConnectionXrayBinary,
    private val routingData: ConnectionRoutingData,
    private val routingUpdater: ConnectionXrayRoutingUpdater,
    private val log: LogBuffer,
    private val stepExecutor: ConnectionStepExecutor,
    private val defaultDispatcher: CoroutineDispatcher,
) {
    /** Inputs of the config the running core was started with; null with no core or a hand-edited config. */
    var active: GeneratedXrayConfig? = null

    /** Points provider rules and raw JSON profiles at provider geodata, leaving out missing entries. */
    private suspend fun resolveConfigGeoData(
        server: ServerConfig,
        settings: XrayRuntimeSettings,
        preferProfileDns: Boolean = settings.preferProfileDns,
    ): ResolvedConfigInputs {
        val overriddenRawJson = server.rawConfigJson.takeIf { it.isNotBlank() }?.let { rawJson ->
            withContext(defaultDispatcher) {
                ProfileRoutingOverrideEngine.apply(rawJson, server.profileRoutingOverrides)
            }
        }
        val resolution = routingData.resolveGeoData(
            rules = settings.routingRules,
            rawConfigJson = overriddenRawJson,
            rawConfigGeoData = server.subscriptionGeoData,
            includeRawDns = configGenerator.usesProfileDns(server, preferProfileDns),
        )
        if (resolution.usedUrls.isNotEmpty()) {
            log.append(LogSource.APP, "Using provider routing data: ${resolution.usedUrls.joinToString()}")
        }
        if (resolution.unavailableUrls.isNotEmpty()) {
            log.append(
                LogSource.APP,
                "Provider routing data not downloaded yet, using compatibility mode: " +
                    resolution.unavailableUrls.joinToString(),
            )
        }
        if (resolution.droppedEntries.isNotEmpty()) {
            log.append(
                LogSource.APP,
                "Left out routing entries missing from routing data: " +
                    resolution.droppedEntries.joinToString(),
            )
        }
        val index = settings.profileRoutingInsertIndex?.let {
            resolution.rules.profileInsertIndex(settings.routingRules, it)
        }
        val resolvedServer = resolution.rawConfig?.let {
            server.copy(rawConfigJson = it.rawJson, profileRoutingOverrides = emptyList())
        } ?: server
        return ResolvedConfigInputs(
            server = resolvedServer,
            settings = settings.copy(routingRules = resolution.rules.rules, profileRoutingInsertIndex = index),
        )
    }

    /** Writes the config for a connect. Returns null when the hand-edited config was written instead. */
    suspend fun write(
        xrayServer: ServerConfig,
        runtimeSettings: XrayRuntimeSettings,
        managesSystemRouting: Boolean,
        rootBackend: RootConnectionBackend,
        appRoutingPlan: AppRoutingPlan,
        physicalRoute: TunManager.PhysicalRoute?,
        xrayApiEndpoint: XrayApiEndpoint,
        tproxyPlan: TproxyTrafficPlan?,
        syntheticDnsAddress: String?,
        dnsProxyPort: Int? = null,
    ): GeneratedXrayConfig? {
        val tproxyInbounds = tproxyPlan?.runtimeState?.groups?.map { group ->
            XrayInbound.Tproxy(
                port = group.port,
                tag = group.inboundTag,
                allowIpv6 = runtimeSettings.allowIpv6,
                acceptNonLoopback = tproxyPlan.runtimeState.tetherUpstreamInterface != null,
            )
        }
        val tunnelInbounds: List<XrayInbound> = when {
            !runtimeSettings.deviceTunnel -> emptyList()
            tproxyInbounds != null -> tproxyInbounds
            else -> listOf(XrayInbound.Tun(runtimeSettings.tunName, TUN_INBOUND_TAG, runtimeSettings.tunMtu))
        }
        val trafficInbounds = tunnelInbounds + listOfNotNull(runtimeSettings.localProxy?.let { XrayInbound.Mixed(it) })
        val effectiveInbounds = if (runtimeSettings.routeMxrayTrafficThroughXray) {
            val socket = coreSocket(environment.binDir, "mxray-http-${java.util.UUID.randomUUID().toString().take(12)}.sock")
            trafficInbounds + XrayInbound.PrivateHttp(path = socket.path, listenPath = socket.listenPath)
        } else {
            trafficInbounds
        }
        // The live ping times requests through the running core here instead of starting its own core.
        val probeSocket = coreSocket(environment.binDir, "mxray-probe-${java.util.UUID.randomUUID().toString().take(12)}.sock")
        val dnsProxyInbound = dnsProxyPort?.let { XrayInbound.DnsProxy(port = it) }
        val generatedInbounds = effectiveInbounds +
            listOfNotNull(dnsProxyInbound) +
            XrayInbound.PrivateHttp(path = probeSocket.path, tag = XRAY_LATENCY_PROBE_INBOUND_TAG, listenPath = probeSocket.listenPath)
        // Xray's GID-exempt sockets follow Android's current default route in both local and
        // tethered TPROXY. The tether firewall still tracks the upstream separately.
        val unboundTproxy = tproxyPlan != null
        // Root sits inside other VPNs' uid ranges, so without protection a full-tunnel VPN would
        // capture the core's own connections and loop them back into it.
        val outboundMark = when {
            tproxyPlan != null -> PROTECTED_FROM_VPN_MARK
            managesSystemRouting -> runtimeSettings.fwmark
            else -> 0
        }

        // A hand-edited config replaces generation wholesale, but not the identifiers this connect
        // just allocated: the API endpoint and the inbounds have to be the current ones or the
        // stats clients talk to nothing and the firewall rule guards the wrong port.
        if (
            writeOverride(
                runtimeSettings,
                xrayApiEndpoint,
                effectiveInbounds,
                outboundMark = PROTECTED_FROM_VPN_MARK.takeIf { tproxyPlan != null },
                clearOutboundInterfaces = unboundTproxy,
            )
        ) {
            return null
        }

        val resolvedInputs = resolveConfigGeoData(xrayServer, runtimeSettings)
        val followsOtherVpnDns = tproxyPlan != null &&
            !configGenerator.usesProfileDns(xrayServer, resolvedInputs.settings.preferProfileDns)
        val generatedConfig = GeneratedXrayConfig(
            server = xrayServer,
            runtimeSettings = resolvedInputs.settings,
            managesSystemRouting = managesSystemRouting,
            rootBackend = rootBackend,
            fwmark = outboundMark,
            followsOtherVpnDns = followsOtherVpnDns,
            otherVpnDns = if (followsOtherVpnDns) environment.otherVpnDns()?.forIpv6(resolvedInputs.settings.allowIpv6) else null,
            systemDnsServers = if (usesNetworkDns(managesSystemRouting, xrayServer, resolvedInputs.settings)) environment.networkDnsServers() else null,
            appRoutingPlan = appRoutingPlan,
            physicalRoute = physicalRoute.takeUnless { unboundTproxy },
            xrayApiEndpoint = xrayApiEndpoint,
            syntheticDnsAddress = syntheticDnsAddress,
            inbounds = generatedInbounds,
        )

        val configJson = stepExecutor.execute(
            ConnectionStep(
                "Config generation",
                ConnectionProgress.GeneratingConfiguration,
                telemetryStep = ConnectionTelemetryStep.GenerateConfig,
                action = { generate(generatedConfig, resolvedInputs.server) },
            ),
        )
        stepExecutor.execute(
            ConnectionStep(
                "Config write",
                ConnectionProgress.GeneratingConfiguration,
                telemetryStep = ConnectionTelemetryStep.WriteConfig,
                action = { xrayBinary.writeConfig(configJson) },
            ),
        )
        log.append(LogSource.APP, "Config written to ${xrayBinary.configPath()} (${configJson.length} chars)")
        generatedConfig.otherVpnDns?.let { log.append(LogSource.APP, "Other VPN DNS: ${it.describe()}") }
        generatedConfig.systemDnsServers?.let { log.append(LogSource.APP, "Network DNS: ${it.describeDnsServers()}") }
        return generatedConfig
    }

    /**
     * Whether another app's VPN changed the private DNS zone the running config routes to it. Xray
     * cannot reload DNS settings, so the caller has to reconnect to pick the change up.
     */
    fun otherVpnDnsChanged(): Boolean {
        val config = active?.takeIf { it.followsOtherVpnDns } ?: return false
        val current = environment.otherVpnDns()?.forIpv6(config.runtimeSettings.allowIpv6)
        if (current == config.otherVpnDns) return false
        log.append(LogSource.APP, "Other VPN DNS changed: ${config.otherVpnDns.describe()} -> ${current.describe()}")
        return true
    }

    /**
     * Whether the network's resolvers, which stand in for system DNS in root mode, changed since the
     * running config was written. Like [otherVpnDnsChanged], only a reconnect picks them up.
     */
    fun systemDnsChanged(): Boolean {
        val config = active ?: return false
        val previous = config.systemDnsServers ?: return false
        val current = environment.networkDnsServers()
        if (current == previous) return false
        log.append(LogSource.APP, "Network DNS changed: ${previous.describeDnsServers()} -> ${current.describeDnsServers()}")
        return true
    }

    /**
     * Root mode cannot use Xray's `localhost` resolver: it asks Android's, and the firewall sends
     * those queries back into Xray. An empty DNS list there uses the network's resolvers instead.
     */
    private fun usesNetworkDns(managesSystemRouting: Boolean, server: ServerConfig, settings: XrayRuntimeSettings): Boolean = managesSystemRouting &&
        !configGenerator.usesProfileDns(server, settings.preferProfileDns) &&
        (
            resolveDnsServersForIpv6(settings.dnsServers, settings.allowIpv6).isEmpty() ||
                resolveDnsServersForIpv6(settings.domesticDnsServers, settings.allowIpv6).isEmpty()
            )

    /**
     * Regenerates the [active] config with [runtimeSettings]' routing and swaps its routing section
     * into the core at [apiEndpoint]. Returns false when the change reaches outside Xray's routing,
     * which only a restart can apply.
     */
    suspend fun applyRoutingChanges(apiEndpoint: XrayApiEndpoint, runtimeSettings: XrayRuntimeSettings): Boolean {
        val currentInputs = active ?: return false
        val currentConfig = xrayBinary.readConfig()?.toJsonObjectOrNull() ?: return false
        if (currentInputs.runtimeSettings.routingDomainStrategy != runtimeSettings.routingDomainStrategy) {
            log.append(LogSource.APP, "Live routing update requires a restart to change domain strategy")
            return false
        }
        val resolved = resolveConfigGeoData(
            server = currentInputs.server,
            settings = runtimeSettings,
            preferProfileDns = currentInputs.runtimeSettings.preferProfileDns,
        )
        val nextRuntimeSettings = currentInputs.runtimeSettings.copy(
            routingRules = resolved.settings.routingRules,
            profileRoutingInsertIndex = resolved.settings.profileRoutingInsertIndex,
            routingDomainMatcher = runtimeSettings.routingDomainMatcher,
            routingFallbackOutbound = runtimeSettings.routingFallbackOutbound,
        )
        if (
            currentInputs.rootBackend == RootConnectionBackend.Tproxy &&
            currentInputs.runtimeSettings.usesProxyAsRoutingDefault(currentInputs.server) !=
            nextRuntimeSettings.usesProxyAsRoutingDefault(resolved.server)
        ) {
            log.append(LogSource.APP, "Live routing update requires a restart to change the TPROXY default route")
            return false
        }
        val nextInputs = currentInputs.copy(runtimeSettings = nextRuntimeSettings)
        val nextConfigJson = try {
            generate(nextInputs, resolved.server)
        } catch (error: IllegalArgumentException) {
            log.append(LogSource.APP, "Live routing update skipped: ${error.message}")
            return false
        } catch (error: IllegalStateException) {
            log.append(LogSource.APP, "Live routing update skipped: ${error.message}")
            return false
        }
        val nextConfig = nextConfigJson.toJsonObjectOrNull() ?: return false
        if (currentConfig.withoutRouting() != nextConfig.withoutRouting()) {
            log.append(LogSource.APP, "Live routing update requires changes outside Xray routing")
            return false
        }
        val currentStrategy = (currentConfig["routing"] as? JsonObject)?.get("domainStrategy")
        val nextRouting = nextConfig["routing"] as? JsonObject ?: return false
        if (currentStrategy != nextRouting["domainStrategy"]) {
            log.append(LogSource.APP, "Live routing update requires a restart to change effective domain strategy")
            return false
        }

        return when (val result = routingUpdater.replace(apiEndpoint, nextRouting)) {
            XrayRoutingUpdateResult.Applied -> {
                try {
                    xrayBinary.writeConfig(nextConfigJson)
                } catch (error: IOException) {
                    log.append(LogSource.APP, "Could not persist live routing update: ${error.message}")
                    return false
                } catch (error: SecurityException) {
                    log.append(LogSource.APP, "Could not persist live routing update: ${error.message}")
                    return false
                }
                active = nextInputs
                log.append(LogSource.APP, "Xray routing updated without restarting the core")
                true
            }

            is XrayRoutingUpdateResult.Failed -> {
                log.append(LogSource.APP, "Live Xray routing update failed: ${result.reason}")
                false
            }
        }
    }

    private suspend fun generate(config: GeneratedXrayConfig, server: ServerConfig): String = withContext(defaultDispatcher) {
        val settings = config.runtimeSettings
        configGenerator.generate(
            server = server,
            tunName = settings.tunName,
            fwmark = config.fwmark,
            dnsServers = settings.dnsServers,
            domesticDnsServers = settings.domesticDnsServers,
            preferProfileDns = settings.preferProfileDns,
            syntheticDnsAddress = config.syntheticDnsAddress,
            logLevel = settings.logLevel,
            defaultOutbound = settings.defaultOutbound,
            bypassLan = settings.bypassLan,
            allowIpv6 = settings.allowIpv6,
            routingRules = settings.routingRules,
            profileRoutingInsertIndex = settings.profileRoutingInsertIndex ?: settings.routingRules.size,
            routingDomainStrategy = settings.routingDomainStrategy,
            routingDomainMatcher = settings.routingDomainMatcher,
            routingFallbackOutbound = settings.routingFallbackOutbound,
            appProxyRoutes = config.appRoutingPlan.proxyRoutes,
            physicalInterface = config.physicalRoute?.dev,
            xrayApiEndpoint = config.xrayApiEndpoint,
            xrayBufferSizeKiB = settings.xrayBufferSizeKiB,
            tunMtu = settings.tunMtu,
            inbounds = config.inbounds,
            otherVpnDns = config.otherVpnDns,
            systemDnsServers = config.systemDnsServers.orEmpty(),
            sniffingMode = settings.sniffingMode,
            fakeDnsIpv4Pool = settings.fakeDnsIpv4Pool,
            fakeDnsIpv6Pool = settings.fakeDnsIpv6Pool,
        )
    }

    /**
     * Writes the hand-edited config, with this connect's runtime identity patched back into it.
     * Returns false when there is no override, or when it is too broken to patch, so the caller
     * generates a config as usual rather than starting the core against something unusable.
     */
    private suspend fun writeOverride(
        runtimeSettings: XrayRuntimeSettings,
        xrayApiEndpoint: XrayApiEndpoint,
        inbounds: List<XrayInbound>?,
        outboundMark: Int?,
        clearOutboundInterfaces: Boolean,
    ): Boolean {
        val override = xrayBinary.readOverrideConfig() ?: return false
        val patched = withContext(defaultDispatcher) {
            configGenerator.applyRuntimeIdentity(
                configJson = override,
                tunName = runtimeSettings.tunName,
                xrayApiEndpoint = xrayApiEndpoint,
                tunMtu = runtimeSettings.tunMtu,
                inbounds = inbounds,
                outboundMark = outboundMark,
                clearOutboundInterfaces = clearOutboundInterfaces,
                sniffingMode = runtimeSettings.sniffingMode,
            )
        }
        if (patched == null) {
            log.append(LogSource.APP, "Edited active config is not a JSON object; generating a config instead")
            return false
        }

        stepExecutor.execute(
            ConnectionStep(
                "Config write",
                ConnectionProgress.GeneratingConfiguration,
                telemetryStep = ConnectionTelemetryStep.WriteConfig,
                action = { xrayBinary.writeConfig(patched) },
            ),
        )
        log.append(LogSource.APP, "Using edited active config (${patched.length} chars)")
        return true
    }
    private data class ResolvedConfigInputs(
        val server: ServerConfig,
        val settings: XrayRuntimeSettings,
    )
}

internal data class GeneratedXrayConfig(
    val server: ServerConfig,
    val runtimeSettings: XrayRuntimeSettings,
    val managesSystemRouting: Boolean,
    val rootBackend: RootConnectionBackend,
    val fwmark: Int,
    val followsOtherVpnDns: Boolean,
    val otherVpnDns: OtherVpnDns?,
    /** The network's resolvers standing in for system DNS, or null when the config does not use them. */
    val systemDnsServers: List<String>? = null,
    val appRoutingPlan: AppRoutingPlan,
    val physicalRoute: TunManager.PhysicalRoute?,
    val xrayApiEndpoint: XrayApiEndpoint,
    val syntheticDnsAddress: String?,
    val inbounds: List<XrayInbound>?,
)

internal fun XrayRuntimeSettings.usesProxyAsRoutingDefault(server: ServerConfig? = null): Boolean {
    val rawConfig = server?.rawConfigJson?.takeIf { server.protocol == Protocol.RAW && it.isNotBlank() }
    if (rawConfig != null) {
        ConfigGenerator().rawConfigDefaultOutbound(rawConfig)?.let { return it == XrayOutbound.Proxy }
    }
    return (routingFallbackOutbound ?: defaultOutbound) == XrayOutbound.Proxy
}

private fun List<String>.describeDnsServers(): String = joinToString().ifEmpty { "none" }

private fun OtherVpnDns?.describe(): String = this?.let { "${it.domains.joinToString()} via ${it.servers.joinToString()} (net ${it.netId})" } ?: "none"

private fun String.toJsonObjectOrNull(): JsonObject? = runCatching {
    Json.parseToJsonElement(this) as? JsonObject
}.getOrNull()

private fun JsonObject.withoutRouting() = filterKeys { it != "routing" }
