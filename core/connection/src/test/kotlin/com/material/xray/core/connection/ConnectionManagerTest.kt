package com.material.xray.core.connection

import com.material.xray.core.common.connection.ConnectionStateCoordinator
import com.material.xray.core.common.log.LogBuffer
import com.material.xray.core.common.log.LogSource
import com.material.xray.core.connection.routing.TproxyManager
import com.material.xray.core.connection.routing.TproxyTrafficGroup
import com.material.xray.core.connection.routing.TproxyTrafficPlan
import com.material.xray.core.connection.routing.TunManager
import com.material.xray.core.model.ActiveBalancerSelection
import com.material.xray.core.model.BalancerOutbound
import com.material.xray.core.model.ConnectionState
import com.material.xray.core.model.LocalProxySettings
import com.material.xray.core.model.OtherVpnMode
import com.material.xray.core.model.Protocol
import com.material.xray.core.model.RootConnectionBackend
import com.material.xray.core.model.RoutingGeoData
import com.material.xray.core.model.RoutingRule
import com.material.xray.core.model.ServerConfig
import com.material.xray.core.model.XrayLogLevel
import com.material.xray.core.model.XrayOutbound
import com.material.xray.core.model.XrayRuntimeSettings
import com.material.xray.core.xray.CombinedGeoDataResolution
import com.material.xray.core.xray.ConfigGenerator
import com.material.xray.core.xray.CoreExit
import com.material.xray.core.xray.GeoDataStatus
import com.material.xray.core.xray.OtherVpnDns
import com.material.xray.core.xray.PROTECTED_FROM_VPN_MARK
import com.material.xray.core.xray.ProviderGeoDataResolution
import com.material.xray.core.xray.RawConfigGeoDataResolution
import com.material.xray.core.xray.TproxyRuntimeState
import com.material.xray.core.xray.XrayApiEndpoint
import com.material.xray.core.xray.XrayState
import com.material.xray.core.xray.XraySysStats
import com.material.xray.core.xray.providerGeoDataFileName
import com.material.xray.core.xray.resolveRawConfigGeoData
import kotlin.reflect.KClass
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionManagerTest {

    @Test
    fun `binary setup failure cleans runtime and publishes error`() = runTest {
        val harness = Harness().apply { binary.ready = false }

        harness.manager.connect(server(), runtimeSettings(), preparation = ConnectionPreparation.ReusePreparedRuntime)

        assertEquals(1, harness.cleanup.cleanCalls)
        assertEquals(0, harness.rootProcess.startCalls)
        assertEquals(0, harness.userProcess.stopCalls)
        assertEquals(
            ConnectionState.Error(harness.environment.message(ConnectionError.XrayBinaryNotFound::class)),
            harness.stateCoordinator.state.value,
        )
    }

    @Test
    fun `process readiness failure records diagnostics before cleanup`() = runTest {
        val harness = Harness().apply {
            tunGateway.configureResult = TunManager.TunSetupResult(success = false, processExited = true)
            rootProcess.crashReason = "startup failed"
        }

        harness.manager.connect(server(), runtimeSettings(), preparation = ConnectionPreparation.ReusePreparedRuntime)

        assertEquals(1, harness.diagnostics.calls)
        assertEquals(1, harness.cleanup.cleanCalls)
        assertEquals(0, harness.tunGateway.applyCalls)
        assertEquals(
            ConnectionState.Error(harness.environment.message(ConnectionError.XrayCrashed::class)),
            harness.stateCoordinator.state.value,
        )
    }

    @Test
    fun `routing failure cleans runtime and publishes error`() = runTest {
        val harness = Harness().apply {
            tunGateway.routingResult = TunManager.RoutingResult(success = false, error = "route failed")
        }

        harness.manager.connect(server(), runtimeSettings(), preparation = ConnectionPreparation.ReusePreparedRuntime)

        assertEquals(1, harness.tunGateway.applyCalls)
        assertEquals(1, harness.cleanup.cleanCalls)
        assertEquals(
            ConnectionState.Error(harness.environment.message(ConnectionError.ApplyIpRouting::class)),
            harness.stateCoordinator.state.value,
        )
    }

    @Test
    fun `disconnect falls back to complete cleanup when known state stop fails`() = runTest {
        val harness = Harness().apply {
            stateStore.state = XrayState(xrayPid = 42)
            cleanup.knownStateStopped = false
        }

        harness.manager.disconnect(updateState = true, fastCleanup = true)

        assertEquals(1, harness.cleanup.knownStateStopCalls)
        assertEquals(1, harness.cleanup.cleanCalls)
        assertEquals(0, harness.userProcess.stopCalls)
        assertEquals(ConnectionState.Disconnected, harness.stateCoordinator.state.value)
        val messages = harness.log.entries.value.map { it.message }
        assertTrue(messages.any { it == "Release Xray runtime..." })
        assertTrue(messages.any { it.startsWith("Release Xray runtime took ") })
        assertTrue(messages.any { it == "Close Xray control API..." })
        assertTrue(messages.any { it.startsWith("Close Xray control API took ") })
        assertNull(harness.stateCoordinator.connectionProgress.value)
    }

    @Test
    fun `connect preserves earlier core log entries across restarts`() = runTest {
        val harness = Harness()
        harness.log.append(LogSource.XRAY, "[Error] previous core failure")

        harness.manager.connect(server(), runtimeSettings(), preparation = ConnectionPreparation.ReusePreparedRuntime)

        assertTrue(
            harness.log.entries.value.any {
                it.source == LogSource.XRAY && it.message == "[Error] previous core failure"
            },
        )
    }

    @Test
    fun `disconnect without runtime or persisted state is already clean`() = runTest {
        val harness = Harness().apply { cleanup.knownStateStopped = false }

        harness.manager.disconnect(updateState = false, fastCleanup = true)

        assertEquals(0, harness.cleanup.knownStateStopCalls)
        assertEquals(0, harness.cleanup.cleanCalls)
    }

    @Test
    fun `full connect skips duplicate cleanup after successful root disconnect`() = runTest {
        val harness = Harness()
        harness.manager.connect(server(), runtimeSettings(), preparation = ConnectionPreparation.ReusePreparedRuntime)
        assertTrue(harness.manager.disconnect(updateState = true, fastCleanup = true))

        harness.manager.connect(server(), runtimeSettings(), preparation = ConnectionPreparation.Full)

        assertEquals(1, harness.cleanup.knownStateStopCalls)
        assertEquals(0, harness.cleanup.cleanCalls)
        assertTrue(harness.log.entries.value.any { it.message == "Previous root runtime is already clean" })
    }

    @Test
    fun `full connect consumes persisted clean proof after service recreation`() = runTest {
        val harness = Harness().apply { cleanup.knownCleanState = true }

        harness.manager.connect(server(), runtimeSettings(), preparation = ConnectionPreparation.Full)

        assertEquals(0, harness.cleanup.cleanCalls)
        assertFalse(harness.cleanup.knownCleanState)
        assertTrue(harness.log.entries.value.any { it.message == "Previous root runtime is already clean" })
    }

    @Test
    fun `reuse reconnect consumes clean proof before a later full connect`() = runTest {
        val harness = Harness()
        harness.manager.connect(server(), runtimeSettings(), preparation = ConnectionPreparation.ReusePreparedRuntime)
        assertTrue(harness.manager.disconnect(updateState = true, fastCleanup = true))
        harness.manager.connect(server(), runtimeSettings(), preparation = ConnectionPreparation.ReusePreparedRuntime)

        harness.manager.connect(server(), runtimeSettings(), preparation = ConnectionPreparation.Full)

        assertEquals(1, harness.cleanup.cleanCalls)
    }

    @Test
    fun `failed cleanup prevents disconnect from being published`() = runTest {
        val harness = Harness().apply {
            stateStore.state = XrayState(xrayPid = 42)
            cleanup.knownStateStopped = false
            cleanup.cleanResult = false
        }

        val disconnected = harness.manager.disconnect(updateState = true, fastCleanup = true)

        assertFalse(disconnected)
        assertEquals(
            ConnectionState.Error(harness.environment.message(ConnectionError.CleanupFailed::class)),
            harness.stateCoordinator.state.value,
        )
        assertEquals(42, harness.stateStore.state?.xrayPid)
        assertTrue(harness.log.entries.value.any { it.message.startsWith("Release Xray runtime failed after ") })
    }

    @Test
    fun `failed initial cleanup prevents a replacement process from starting`() = runTest {
        val harness = Harness().apply { cleanup.cleanResult = false }

        harness.manager.connect(server(), runtimeSettings(), preparation = ConnectionPreparation.Full)

        assertEquals(0, harness.rootProcess.startCalls)
        assertEquals(
            ConnectionState.Error(harness.environment.message(ConnectionError.CleanupFailed::class)),
            harness.stateCoordinator.state.value,
        )
    }

    @Test
    fun `root connection serves its API on a socket the core names through its working directory`() = runTest {
        val harness = Harness()

        harness.manager.connect(server(), runtimeSettings(), preparation = ConnectionPreparation.ReusePreparedRuntime)

        val endpoint = harness.createdApiEndpoints.single() as XrayApiEndpoint.FileSystemUnixSocket
        val name = endpoint.path.substringAfterLast('/')
        assertEquals("/tmp/xray/bin/sockets/$name", endpoint.path)
        assertEquals("/proc/self/cwd/sockets/$name", endpoint.listenPath)
        assertNull(harness.stateStore.state?.xrayApiPort)
        assertTrue(harness.rootRuntime.protectedApis.isEmpty())
        val config = Json.parseToJsonElement(requireNotNull(harness.binary.configJson)).jsonObject
        assertEquals(endpoint.listenPath, config.getValue("api").jsonObject.getValue("listen").jsonPrimitive.content)
        val httpListen = config.getValue("inbounds").jsonArray
            .map { it.jsonObject }
            .single { it["tag"]?.jsonPrimitive?.content == "mxray-http-in" }
            .getValue("listen").jsonPrimitive.content
        assertTrue(httpListen.startsWith("/proc/self/cwd/sockets/mxray-http-"))
        assertTrue(httpListen.endsWith(".sock,0660"))
    }

    @Test
    fun `restored root connection reattaches to its working directory API socket`() = runTest {
        val harness = Harness()
        harness.binary.configJson = """{"api":{"listen":"/proc/self/cwd/sockets/api.sock"}}"""
        harness.stateStore.state = XrayState(xrayPid = 42)

        assertTrue(harness.manager.restoreRootApiClients())

        assertEquals(
            listOf(XrayApiEndpoint.FileSystemUnixSocket("/tmp/xray/bin/sockets/api.sock", "/proc/self/cwd/sockets/api.sock")),
            harness.createdApiEndpoints,
        )
        assertTrue(harness.rootRuntime.protectedApis.isEmpty())
    }

    @Test
    fun `MXray HTTP inbound is omitted when routing toggle is off`() = runTest {
        val harness = Harness()

        harness.manager.connect(
            server(),
            runtimeSettings().copy(routeMxrayTrafficThroughXray = false),
            preparation = ConnectionPreparation.ReusePreparedRuntime,
        )

        val config = Json.parseToJsonElement(requireNotNull(harness.binary.configJson)).jsonObject
        assertTrue(
            config.getValue("inbounds").jsonArray.none { inbound ->
                inbound.jsonObject["tag"]?.jsonPrimitive?.content == "mxray-http-in"
            },
        )
    }

    @Test
    fun `routing-only change replaces live rules and persists generated config`() = runTest {
        val harness = Harness()
        val settings = runtimeSettings()
        harness.manager.connect(server(), settings, preparation = ConnectionPreparation.ReusePreparedRuntime)
        val connectedState = harness.stateCoordinator.state.value as ConnectionState.Connected
        val updatedSettings = settings.copy(
            routingRules = listOf(
                RoutingRule(
                    id = "block-ads",
                    name = "Block ads",
                    outboundTag = "block",
                    domains = listOf("geosite:category-ads-all"),
                ),
            ),
        )

        val applied = harness.manager.applyXrayRoutingChanges(connectedState, updatedSettings)

        assertTrue(applied)
        assertEquals(1, harness.xrayRoutingUpdater.calls)
        val persistedRouting = Json.parseToJsonElement(requireNotNull(harness.binary.configJson))
            .jsonObject
            .getValue("routing")
            .jsonObject
        assertEquals(persistedRouting, harness.xrayRoutingUpdater.lastRouting)
    }

    @Test
    fun `routing change that also changes DNS declines live update`() = runTest {
        val harness = Harness()
        val settings = runtimeSettings()
        harness.manager.connect(server(), settings, preparation = ConnectionPreparation.ReusePreparedRuntime)
        val connectedState = harness.stateCoordinator.state.value as ConnectionState.Connected
        val updatedSettings = settings.copy(
            routingRules = listOf(
                RoutingRule(
                    id = "direct-example",
                    name = "Direct example",
                    outboundTag = "direct",
                    domains = listOf("domain:example.com"),
                ),
            ),
        )

        val applied = harness.manager.applyXrayRoutingChanges(connectedState, updatedSettings)

        assertFalse(applied)
        assertEquals(0, harness.xrayRoutingUpdater.calls)
        assertTrue(harness.log.entries.value.any { it.message == "Live routing update requires changes outside Xray routing" })
    }

    @Test
    fun `domain strategy change declines live update`() = runTest {
        val harness = Harness()
        val settings = runtimeSettings()
        harness.manager.connect(server(), settings, preparation = ConnectionPreparation.ReusePreparedRuntime)
        val connectedState = harness.stateCoordinator.state.value as ConnectionState.Connected

        val applied = harness.manager.applyXrayRoutingChanges(
            connectedState,
            settings.copy(routingDomainStrategy = "AsIs"),
        )

        assertFalse(applied)
        assertEquals(0, harness.xrayRoutingUpdater.calls)
        assertTrue(
            harness.log.entries.value.any {
                it.message == "Live routing update requires a restart to change domain strategy"
            },
        )
    }

    @Test
    fun `failed live routing command leaves persisted config unchanged`() = runTest {
        val harness = Harness()
        val settings = runtimeSettings()
        harness.manager.connect(server(), settings, preparation = ConnectionPreparation.ReusePreparedRuntime)
        val connectedState = harness.stateCoordinator.state.value as ConnectionState.Connected
        val originalConfig = harness.binary.configJson
        harness.xrayRoutingUpdater.result = XrayRoutingUpdateResult.Failed("API unavailable")

        val applied = harness.manager.applyXrayRoutingChanges(
            connectedState,
            settings.copy(
                routingRules = listOf(
                    RoutingRule(
                        id = "block-ads",
                        name = "Block ads",
                        outboundTag = "block",
                        domains = listOf("geosite:category-ads-all"),
                    ),
                ),
            ),
        )

        assertFalse(applied)
        assertEquals(originalConfig, harness.binary.configJson)
        assertTrue(harness.log.entries.value.any { it.message == "Live Xray routing update failed: API unavailable" })
    }

    @Test
    fun `raw profile starts in compatibility mode and live updates once provider geodata arrives`() = runTest {
        val harness = Harness()
        val geositeUrl = "https://cdn.example/geosite.dat"
        val geoipUrl = "https://cdn.example/geoip.dat"
        var providerFilesReady = false
        harness.routingData.resolver = { rules, rawJson, rawGeoData, includeDns ->
            val rawResolution = rawJson?.let {
                resolveRawConfigGeoData(
                    rawJson = it,
                    geoData = rawGeoData,
                    defaultGeoipCodes = setOf("PRIVATE"),
                    defaultGeositeCodes = setOf("YANDEX"),
                    providerCodes = { url ->
                        if (!providerFilesReady) {
                            null
                        } else {
                            when (url) {
                                geositeUrl -> setOf("WIN-UPDATE")
                                geoipUrl -> setOf("TELEGRAM")
                                else -> null
                            }
                        }
                    },
                    includeDns = includeDns,
                )
            }
            CombinedGeoDataResolution(ProviderGeoDataResolution(rules), rawResolution)
        }
        val rawServer = server().copy(
            rawConfigJson = """
                {
                  "outbounds": [{"tag": "proxy", "protocol": "vless", "settings": {}}],
                  "routing": {
                    "rules": [
                      {"domain": ["geosite:yandex", "geosite:win-update"], "outboundTag": "direct"},
                      {"ip": ["geoip:telegram"], "outboundTag": "proxy"}
                    ]
                  }
                }
            """.trimIndent(),
            subscriptionGeoData = RoutingGeoData(geoipUrl = geoipUrl, geositeUrl = geositeUrl),
        )
        val settings = runtimeSettings()

        harness.manager.connect(rawServer, settings, preparation = ConnectionPreparation.ReusePreparedRuntime)

        val initialConfig = requireNotNull(harness.binary.configJson)
        assertFalse(initialConfig.contains("win-update"))
        assertFalse(initialConfig.contains("geoip:telegram"))
        assertTrue(initialConfig.contains("geosite:yandex"))

        providerFilesReady = true
        val connectedState = harness.stateCoordinator.state.value as ConnectionState.Connected
        val applied = harness.manager.applyXrayRoutingChanges(connectedState, settings)

        assertTrue(applied)
        val updatedConfig = requireNotNull(harness.binary.configJson)
        assertTrue(updatedConfig.contains("ext:${providerGeoDataFileName(geositeUrl)}:win-update"))
        assertTrue(updatedConfig.contains("ext:${providerGeoDataFileName(geoipUrl)}:telegram"))
    }

    @Test
    fun `TPROXY root connection creates no TUN and persists backend state`() = runTest {
        val harness = Harness()

        harness.manager.connect(
            server(),
            runtimeSettings().copy(
                rootConnectionBackend = RootConnectionBackend.Tproxy,
                tunnelTetheredClients = true,
            ),
            preparation = ConnectionPreparation.ReusePreparedRuntime,
        )

        assertEquals(0, harness.tunGateway.nameDetectionCalls)
        assertEquals(0, harness.tunGateway.configureCalls)
        assertEquals(0, harness.tunGateway.applyCalls)
        assertEquals(1, harness.tproxyGateway.guardCalls)
        assertEquals(1, harness.tproxyGateway.activateCalls)
        assertEquals(RootConnectionBackend.Tproxy, harness.stateStore.state?.rootConnectionBackend)
        assertEquals("TPROXY", harness.stateStore.state?.tunName)
        assertEquals("wlan0", harness.stateStore.state?.tproxy?.tetherUpstreamInterface)
        val config = Json.parseToJsonElement(requireNotNull(harness.binary.configJson)).jsonObject
        assertTrue(config.getValue("inbounds").jsonArray.none { it.jsonObject["protocol"]?.jsonPrimitive?.content == "tun" })
        val inbounds = config.getValue("inbounds").jsonArray.map { it.jsonObject }
        assertEquals("0.0.0.0", inbounds.single { it["protocol"]?.jsonPrimitive?.content == "tunnel" }["listen"]?.jsonPrimitive?.content)
        assertTrue(inbounds.any { it["tag"]?.jsonPrimitive?.content == "mxray-http-in" })
        assertTrue(
            config.getValue("outbounds").jsonArray.none { outbound ->
                outbound.jsonObject["streamSettings"]?.jsonObject
                    ?.get("sockopt")?.jsonObject
                    ?.containsKey("interface") == true
            },
        )
    }

    @Test
    fun `TPROXY proxy default folds default-selected apps into the base route`() = runTest {
        val routingPlanBuilder = RecordingRoutingPlanBuilder()
        val harness = Harness(routingPlanBuilder)
        val settings = runtimeSettings().copy(
            rootConnectionBackend = RootConnectionBackend.Tproxy,
            defaultOutbound = XrayOutbound.Direct,
            routingFallbackOutbound = XrayOutbound.Proxy,
        )

        harness.manager.connect(
            server(),
            settings,
            preparation = ConnectionPreparation.ReusePreparedRuntime,
        )
        val connectedState = harness.stateCoordinator.state.value as ConnectionState.Connected

        assertTrue(harness.manager.applyAppRoutingChanges(connectedState, settings))
        assertEquals(listOf(false, false), routingPlanBuilder.includeDefaultSelectedRouteCalls)
    }

    @Test
    fun `periodic TPROXY check uses lightweight probe and audits after a failure`() = runTest {
        val harness = Harness()
        harness.manager.connect(
            server(),
            runtimeSettings().copy(rootConnectionBackend = RootConnectionBackend.Tproxy),
            preparation = ConnectionPreparation.ReusePreparedRuntime,
        )
        assertEquals(1, harness.tproxyGateway.verificationCalls)

        assertTrue(harness.manager.isRootTrafficAvailable(tunAvailable = false))
        assertEquals(1, harness.tproxyGateway.healthCalls)
        assertEquals(1, harness.tproxyGateway.verificationCalls)

        harness.environment.advanceTime(10 * 60_000L)
        assertTrue(harness.manager.isRootTrafficAvailable(tunAvailable = false))
        assertEquals(2, harness.tproxyGateway.verificationCalls)

        harness.tproxyGateway.healthResult = false
        assertTrue(harness.manager.isRootTrafficAvailable(tunAvailable = false))
        assertEquals(3, harness.tproxyGateway.verificationCalls)
    }

    @Test
    fun `TPROXY non-proxy default keeps a separate default-selected route`() = runTest {
        val routingPlanBuilder = RecordingRoutingPlanBuilder()
        val harness = Harness(routingPlanBuilder)

        harness.manager.connect(
            server(),
            runtimeSettings().copy(
                rootConnectionBackend = RootConnectionBackend.Tproxy,
                defaultOutbound = XrayOutbound.Proxy,
                routingFallbackOutbound = XrayOutbound.Direct,
            ),
            preparation = ConnectionPreparation.ReusePreparedRuntime,
        )

        assertEquals(listOf(true), routingPlanBuilder.includeDefaultSelectedRouteCalls)
    }

    @Test
    fun `root TUN keeps a separate default-selected route for a proxy default`() = runTest {
        val routingPlanBuilder = RecordingRoutingPlanBuilder()
        val harness = Harness(routingPlanBuilder)

        harness.manager.connect(
            server(),
            runtimeSettings().copy(
                rootConnectionBackend = RootConnectionBackend.Tun,
                defaultOutbound = XrayOutbound.Proxy,
            ),
            preparation = ConnectionPreparation.ReusePreparedRuntime,
        )

        assertEquals(listOf(true), routingPlanBuilder.includeDefaultSelectedRouteCalls)
    }

    @Test
    fun `live routing update reconnects when TPROXY default route consolidation changes`() = runTest {
        val harness = Harness()
        val settings = runtimeSettings().copy(rootConnectionBackend = RootConnectionBackend.Tproxy)
        harness.manager.connect(server(), settings, preparation = ConnectionPreparation.ReusePreparedRuntime)
        val connectedState = harness.stateCoordinator.state.value as ConnectionState.Connected

        val applied = harness.manager.applyXrayRoutingChanges(
            connectedState,
            settings.copy(routingFallbackOutbound = XrayOutbound.Direct),
        )

        assertFalse(applied)
        assertEquals(0, harness.xrayRoutingUpdater.calls)
        assertTrue(
            harness.log.entries.value.any {
                it.message == "Live routing update requires a restart to change the TPROXY default route"
            },
        )
    }

    @Test
    fun `local TPROXY leaves outbounds unbound and retargets without reconnect`() = runTest {
        val harness = Harness()
        val settings = runtimeSettings().copy(rootConnectionBackend = RootConnectionBackend.Tproxy)
        harness.manager.connect(server(), settings, preparation = ConnectionPreparation.ReusePreparedRuntime)
        val connected = harness.stateCoordinator.state.value as ConnectionState.Connected
        val config = Json.parseToJsonElement(requireNotNull(harness.binary.configJson)).jsonObject

        config.getValue("outbounds").jsonArray.forEach { outbound ->
            val sockopt = outbound.jsonObject["streamSettings"]?.jsonObject?.get("sockopt")?.jsonObject
            assertFalse(sockopt?.containsKey("interface") == true)
            sockopt?.let { assertEquals(PROTECTED_FROM_VPN_MARK, it["mark"]?.jsonPrimitive?.int) }
        }

        val route = TunManager.PhysicalRoute(dev = "rmnet0", gateway = null, table = "main")
        assertEquals(
            PhysicalRouteUpdateResult.Applied(route),
            harness.manager.updatePhysicalBypassRoute(connected, route, settings),
        )
        assertEquals("rmnet0", harness.stateStore.state?.physicalInterface)
    }

    @Test
    fun `edited TPROXY config protects every outbound from other VPNs`() = runTest {
        val harness = Harness()
        harness.binary.overrideConfigJson = """
            {
              "inbounds": [],
              "outbounds": [
                {"tag":"proxy","protocol":"vless","streamSettings":{"sockopt":{"mark":255,"interface":"wlan0"}}},
                {"tag":"direct","protocol":"freedom"}
              ]
            }
        """.trimIndent()

        harness.manager.connect(
            server(),
            runtimeSettings().copy(rootConnectionBackend = RootConnectionBackend.Tproxy),
            preparation = ConnectionPreparation.ReusePreparedRuntime,
        )

        val config = Json.parseToJsonElement(requireNotNull(harness.binary.configJson)).jsonObject
        config.getValue("outbounds").jsonArray.forEach { outbound ->
            val sockopt = outbound.jsonObject.getValue("streamSettings").jsonObject.getValue("sockopt").jsonObject
            assertEquals(PROTECTED_FROM_VPN_MARK, sockopt["mark"]?.jsonPrimitive?.int)
            assertFalse(sockopt.containsKey("interface"))
        }
    }

    @Test
    fun `TPROXY routes another VPN's DNS zone and notices when it changes`() = runTest {
        val harness = Harness()
        val tailscale = OtherVpnDns(netId = 161, servers = listOf("100.100.100.100"), domains = listOf("van-morpho.ts.net"))
        harness.environment.vpnDns = tailscale

        harness.manager.connect(
            server(),
            runtimeSettings().copy(rootConnectionBackend = RootConnectionBackend.Tproxy),
            preparation = ConnectionPreparation.ReusePreparedRuntime,
        )

        val config = Json.parseToJsonElement(requireNotNull(harness.binary.configJson)).jsonObject
        val firstDnsServer = config.getValue("dns").jsonObject.getValue("servers").jsonArray.first().jsonObject
        assertEquals("100.100.100.100", firstDnsServer.getValue("address").jsonPrimitive.content)
        assertFalse(harness.manager.otherVpnDnsChanged())

        harness.environment.vpnDns = tailscale.copy(netId = 162)
        assertTrue(harness.manager.otherVpnDnsChanged())
        harness.environment.vpnDns = null
        assertTrue(harness.manager.otherVpnDnsChanged())
    }

    @Test
    fun `root mode uses the network's resolvers for system DNS and notices when they change`() = runTest {
        val harness = Harness()

        harness.manager.connect(
            server(),
            runtimeSettings().copy(dnsServers = ""),
            preparation = ConnectionPreparation.ReusePreparedRuntime,
        )

        val servers = Json.parseToJsonElement(requireNotNull(harness.binary.configJson)).jsonObject
            .getValue("dns").jsonObject.getValue("servers").jsonArray
        val system = servers.mapNotNull { it as? JsonObject }.single { it["tag"]?.jsonPrimitive?.content == "system-dns" }
        assertEquals("192.168.1.1", system.getValue("address").jsonPrimitive.content)
        assertFalse(harness.manager.systemDnsChanged())

        harness.environment.networkDns = listOf("10.0.0.1")
        assertTrue(harness.manager.systemDnsChanged())
    }

    @Test
    fun `configured resolvers do not follow the network's DNS`() = runTest {
        val harness = Harness()

        harness.manager.connect(server(), runtimeSettings(), preparation = ConnectionPreparation.ReusePreparedRuntime)

        assertFalse(requireNotNull(harness.binary.configJson).contains("192.168.1.1"))
        harness.environment.networkDns = listOf("10.0.0.1")
        assertFalse(harness.manager.systemDnsChanged())
    }

    @Test
    fun `rootless keeps Android's resolver for system DNS`() = runTest {
        val harness = Harness()

        harness.manager.connect(
            server(),
            runtimeSettings().copy(useRootService = false, tunName = "tun0", dnsServers = ""),
            establishVpnInterface = { null },
        )

        val config = requireNotNull(harness.binary.configJson)
        assertFalse(config.contains("192.168.1.1"))
        assertTrue(config.contains("\"localhost\""))
    }

    @Test
    fun `profile DNS does not follow another VPN's DNS`() = runTest {
        val harness = Harness()
        harness.environment.vpnDns = OtherVpnDns(netId = 161, servers = listOf("100.100.100.100"), domains = listOf("van-morpho.ts.net"))
        val rawServer = server().copy(
            rawConfigJson = """{"dns":{"servers":["9.9.9.9"]},"outbounds":[{"tag":"proxy","protocol":"vless","settings":{}}]}""",
        )

        harness.manager.connect(
            rawServer,
            runtimeSettings().copy(rootConnectionBackend = RootConnectionBackend.Tproxy, preferProfileDns = true),
            preparation = ConnectionPreparation.ReusePreparedRuntime,
        )

        assertFalse(requireNotNull(harness.binary.configJson).contains("100.100.100.100"))
        harness.environment.vpnDns = null
        assertFalse(harness.manager.otherVpnDnsChanged())
    }

    @Test
    fun `root TUN leaves another VPN's DNS alone`() = runTest {
        val harness = Harness()
        harness.environment.vpnDns = OtherVpnDns(netId = 161, servers = listOf("100.100.100.100"), domains = listOf("van-morpho.ts.net"))

        harness.manager.connect(server(), runtimeSettings(), preparation = ConnectionPreparation.ReusePreparedRuntime)

        assertFalse(requireNotNull(harness.binary.configJson).contains("100.100.100.100"))
        harness.environment.vpnDns = null
        assertFalse(harness.manager.otherVpnDnsChanged())
    }

    @Test
    fun `auto-routing leaves another VPN's networks to it and follows their changes`() = runTest {
        val harness = Harness()
        harness.environment.vpnRoutes = listOf("0.0.0.0/0", "203.0.113.0/24")
        val settings = runtimeSettings().copy(rootConnectionBackend = RootConnectionBackend.Tproxy)

        harness.manager.connect(server(), settings, preparation = ConnectionPreparation.ReusePreparedRuntime)
        val connected = harness.stateCoordinator.state.value as ConnectionState.Connected
        assertEquals(listOf("203.0.113.0/24"), harness.stateStore.state?.tproxy?.otherVpnRoutes)

        harness.manager.followOtherVpnRouting(connected, settings)
        assertTrue(harness.tproxyGateway.updatedStates.isEmpty())

        harness.environment.vpnRoutes = emptyList()
        harness.manager.followOtherVpnRouting(connected, settings)
        assertEquals(listOf(emptyList<String>()), harness.tproxyGateway.updatedStates.map { it.otherVpnRoutes })
        assertEquals(emptyList<String>(), harness.stateStore.state?.tproxy?.otherVpnRoutes)
        assertEquals(0, harness.tproxyGateway.otherVpnRuleSyncs)
    }

    @Test
    fun `stand down steps aside while another VPN claims the internet and resumes after`() = runTest {
        val harness = Harness()
        harness.environment.vpnRoutes = listOf("0.0.0.0/0", "203.0.113.0/24")
        val settings = runtimeSettings().copy(
            rootConnectionBackend = RootConnectionBackend.Tproxy,
            otherVpnMode = OtherVpnMode.StandDown,
        )

        harness.manager.connect(server(), settings, preparation = ConnectionPreparation.ReusePreparedRuntime)
        val connected = harness.stateCoordinator.state.value as ConnectionState.Connected
        assertEquals(listOf("0.0.0.0/0"), harness.stateStore.state?.tproxy?.standDownRoutes)

        harness.environment.vpnRoutes = emptyList()
        harness.manager.followOtherVpnRouting(connected, settings)
        assertEquals(listOf(emptyList<String>()), harness.tproxyGateway.updatedStates.map { it.standDownRoutes })
        assertEquals(emptyList<String>(), harness.stateStore.state?.tproxy?.standDownRoutes)
        assertEquals(0, harness.tproxyGateway.otherVpnRuleSyncs)
    }

    @Test
    fun `tunnel-in-tunnel mirrors VPN rules instead of returning its routes`() = runTest {
        val harness = Harness()
        harness.environment.vpnRoutes = listOf("203.0.113.0/24")
        val settings = runtimeSettings().copy(
            rootConnectionBackend = RootConnectionBackend.Tproxy,
            otherVpnMode = OtherVpnMode.TunnelInTunnel,
        )

        harness.manager.connect(server(), settings, preparation = ConnectionPreparation.ReusePreparedRuntime)
        val connected = harness.stateCoordinator.state.value as ConnectionState.Connected
        assertEquals(emptyList<String>(), harness.stateStore.state?.tproxy?.otherVpnRoutes)
        assertEquals(1, harness.tproxyGateway.otherVpnRuleSyncs)

        harness.manager.followOtherVpnRouting(connected, settings)
        assertEquals(2, harness.tproxyGateway.otherVpnRuleSyncs)
        assertTrue(harness.tproxyGateway.updatedStates.isEmpty())
    }

    @Test
    fun `IPv6-disabled TPROXY leaves system IPv6 DNS open only on IPv6-only DNS networks`() = runTest {
        val harness = Harness()
        harness.environment.networkDns = listOf("2001:4860:4860::8888")
        val settings = runtimeSettings().copy(rootConnectionBackend = RootConnectionBackend.Tproxy, allowIpv6 = false)

        harness.manager.connect(server(), settings, preparation = ConnectionPreparation.ReusePreparedRuntime)
        val connected = harness.stateCoordinator.state.value as ConnectionState.Connected
        assertEquals(false, harness.stateStore.state?.tproxy?.rejectSystemIpv6Dns)

        harness.environment.networkDns = listOf("192.168.1.1", "2001:db8::1")
        harness.manager.followOtherVpnRouting(connected, settings)
        assertEquals(listOf(true), harness.tproxyGateway.updatedStates.map { it.rejectSystemIpv6Dns })
        assertEquals(true, harness.stateStore.state?.tproxy?.rejectSystemIpv6Dns)
    }

    @Test
    fun `tethered TPROXY updates upstream without reconnecting`() = runTest {
        val harness = Harness()
        val settings = runtimeSettings().copy(
            rootConnectionBackend = RootConnectionBackend.Tproxy,
            tunnelTetheredClients = true,
        )
        harness.manager.connect(server(), settings, preparation = ConnectionPreparation.ReusePreparedRuntime)
        val connected = harness.stateCoordinator.state.value as ConnectionState.Connected

        val route = TunManager.PhysicalRoute(dev = "rmnet0", gateway = null, table = "main")
        val result = harness.manager.updatePhysicalBypassRoute(
            connected,
            route,
            settings,
        )

        assertEquals(PhysicalRouteUpdateResult.Applied(route), result)
        assertEquals("rmnet0", harness.stateStore.state?.tproxy?.tetherUpstreamInterface)
        assertEquals(1, harness.tproxyGateway.tetherUpstreamUpdateCalls)
    }

    @Test
    fun `tether address change updates routing without restarting the core`() = runTest {
        val harness = Harness()
        val settings = runtimeSettings().copy(
            rootConnectionBackend = RootConnectionBackend.Tproxy,
            tunnelTetheredClients = true,
        )
        harness.manager.connect(server(), settings, preparation = ConnectionPreparation.ReusePreparedRuntime)
        val pid = harness.stateStore.state?.xrayPid

        assertTrue(harness.manager.refreshTetherAddresses())
        assertEquals(pid, harness.stateStore.state?.xrayPid)
        assertEquals(listOf("127.0.0.1/32"), harness.stateStore.state?.tproxy?.localAddresses)
        assertEquals(1, harness.tproxyGateway.tetherAddressUpdateCalls)
    }

    @Test
    fun `backend switch preserves guard until replacement runtime is ready`() = runTest {
        val harness = Harness()
        val tproxySettings = runtimeSettings().copy(rootConnectionBackend = RootConnectionBackend.Tproxy)
        harness.manager.connect(server(), tproxySettings, preparation = ConnectionPreparation.ReusePreparedRuntime)

        assertTrue(harness.manager.prepareSeamlessReconnect())
        assertTrue(harness.manager.hasTransitionGuard)
        assertTrue(
            harness.manager.disconnect(
                updateState = false,
                fastCleanup = true,
                preserveTproxyGuard = true,
            ),
        )
        assertTrue(harness.cleanup.lastPreserveTproxyGuard)

        harness.manager.connect(server(), runtimeSettings(), preparation = ConnectionPreparation.ReusePreparedRuntime)

        assertFalse(harness.manager.hasTransitionGuard)
        assertEquals(2, harness.tproxyGateway.removeGuardCalls)
    }

    @Test
    fun `failed seamless replacement keeps guard for retry`() = runTest {
        val harness = Harness()
        val settings = runtimeSettings().copy(rootConnectionBackend = RootConnectionBackend.Tproxy)
        harness.manager.connect(server(), settings, preparation = ConnectionPreparation.ReusePreparedRuntime)
        assertTrue(harness.manager.prepareSeamlessReconnect())
        assertTrue(
            harness.manager.disconnect(
                updateState = false,
                fastCleanup = true,
                preserveTproxyGuard = true,
            ),
        )
        harness.tproxyGateway.activationResult = TunManager.RoutingResult(
            success = false,
            error = "iptables: Resource temporarily unavailable",
        )

        harness.manager.connect(server(), settings, preparation = ConnectionPreparation.ReusePreparedRuntime)

        assertTrue(harness.manager.hasTransitionGuard)
        assertTrue(harness.cleanup.lastPreserveTproxyGuard)
        harness.manager.clearFailedTransitionGuard()
        assertFalse(harness.manager.hasTransitionGuard)
    }

    @Test
    fun `TPROXY readiness failure rolls back routing and startup guard`() = runTest {
        val harness = Harness().apply { apiClients.sysStats = null }

        harness.manager.connect(
            server(),
            runtimeSettings().copy(rootConnectionBackend = RootConnectionBackend.Tproxy),
            preparation = ConnectionPreparation.ReusePreparedRuntime,
        )

        assertEquals(1, harness.tproxyGateway.activateCalls)
        assertEquals(1, harness.cleanup.cleanCalls)
        assertEquals(1, harness.tproxyGateway.removeGuardCalls)
        assertFalse(harness.manager.hasTransitionGuard)
        assertTrue(harness.stateCoordinator.state.value is ConnectionState.Error)
    }

    @Test
    fun `TPROXY verification failure logs the exact cause after diagnostics`() = runTest {
        val failure = "TPROXY routing verification failed: missing v4 rule: -A MXP278b -p tcp"
        val harness = Harness().apply {
            tproxyGateway.verificationResult = TunManager.RoutingResult(success = false, error = failure)
        }

        harness.manager.connect(
            server(),
            runtimeSettings().copy(rootConnectionBackend = RootConnectionBackend.Tproxy),
            preparation = ConnectionPreparation.ReusePreparedRuntime,
        )

        assertEquals(1, harness.diagnostics.tproxyCalls)
        assertTrue(harness.log.entries.value.any { it.message == "ERROR: $failure" })
    }

    @Test
    fun `raw connection uses profile DNS when runtime preference is enabled`() = runTest {
        val rawServer = server().copy(
            protocol = Protocol.RAW,
            rawConfigJson = """
                {
                  "dns":{"servers":["9.9.9.9"],"disableCache":true},
                  "outbounds":[{"tag":"proxy","protocol":"vless","settings":{}}]
                }
            """.trimIndent(),
        )
        val harness = Harness()
        harness.manager.connect(
            rawServer,
            runtimeSettings().copy(preferProfileDns = true),
            preparation = ConnectionPreparation.ReusePreparedRuntime,
        )
        val config = Json.parseToJsonElement(requireNotNull(harness.binary.configJson)).jsonObject
        assertEquals(Json.parseToJsonElement(rawServer.rawConfigJson).jsonObject.getValue("dns"), config.getValue("dns"))
        assertTrue(harness.stateCoordinator.state.value is ConnectionState.Connected)
    }

    @Test
    fun `raw connection propagates bootstrap hosts into proxied default DNS`() = runTest {
        val rawServer = server().copy(
            protocol = Protocol.RAW,
            address = "proxy.example",
            rawConfigJson = """
                {
                  "outbounds": [
                    {"tag":"proxy","protocol":"vless","settings":{}}
                  ]
                }
            """.trimIndent(),
        )
        val resolvedServer = rawServer.copy(
            bootstrapDnsHosts = mapOf("proxy.example" to listOf("192.0.2.20")),
        )
        val harness = Harness().apply {
            serverResolver.result = ServerResolution(
                server = resolvedServer,
                attempted = true,
                selectedAddress = "192.0.2.20",
                candidates = listOf("192.0.2.20"),
            )
        }

        harness.manager.connect(rawServer, runtimeSettings(), preparation = ConnectionPreparation.ReusePreparedRuntime)

        val config = Json.parseToJsonElement(requireNotNull(harness.binary.configJson)).jsonObject
        val hosts = config.getValue("dns").jsonObject.getValue("hosts").jsonObject
        assertEquals(
            listOf("192.0.2.20"),
            hosts.getValue("proxy.example").jsonArray.map { it.jsonPrimitive.content },
        )
        val defaultDnsRule = config.getValue("routing").jsonObject.getValue("rules").jsonArray.first {
            it.jsonObject["inboundTag"]?.jsonArray?.singleOrNull()?.jsonPrimitive?.content == "default-dns"
        }
        assertEquals("proxy", defaultDnsRule.jsonObject.getValue("outboundTag").jsonPrimitive.content)
        assertEquals(listOf(rawServer), harness.serverResolver.servers)
    }

    @Test
    fun `server resolution retries without rerunning earlier setup`() = runTest {
        val unresolved = ServerResolution(
            server = server(),
            attempted = true,
            selectedAddress = null,
            candidates = emptyList(),
            unresolvedHosts = listOf(server().address),
        )
        val resolved = unresolved.copy(
            server = server().copy(address = "192.0.2.20"),
            selectedAddress = "192.0.2.20",
            candidates = listOf("192.0.2.20"),
            unresolvedHosts = emptyList(),
        )
        val harness = Harness().apply {
            serverResolver.results += listOf(unresolved, unresolved, resolved)
        }

        harness.manager.connect(server(), runtimeSettings(), preparation = ConnectionPreparation.ReusePreparedRuntime)

        assertTrue(harness.stateCoordinator.state.value is ConnectionState.Connected)
        assertEquals(3, harness.serverResolver.servers.size)
        assertEquals(1, harness.rootRuntime.openCalls)
        assertEquals(1, harness.rootProcess.startCalls)
    }

    @Test
    fun `server addresses are warmed only when another VPN covers a root runtime`() = runTest {
        val harness = Harness()
        val nextServer = server().copy(address = "next.example.com")

        harness.manager.warmServerAddresses(nextServer)
        assertTrue(harness.serverResolver.servers.isEmpty())

        harness.manager.connect(server(), runtimeSettings(), preparation = ConnectionPreparation.ReusePreparedRuntime)
        val resolveCallsAfterConnect = harness.serverResolver.servers.size

        // Without another app's VPN, the guarded connect resolves directly through the physical network.
        harness.manager.warmServerAddresses(nextServer)
        assertEquals(resolveCallsAfterConnect, harness.serverResolver.servers.size)

        harness.environment.vpnRoutes = listOf("0.0.0.0/0")
        harness.manager.warmServerAddresses(nextServer)
        assertEquals(nextServer, harness.serverResolver.servers.last())
    }

    @Test
    fun `physical route detection retries without rerunning earlier setup`() = runTest {
        val route = TunManager.PhysicalRoute(dev = "wlan0", gateway = "192.0.2.1", table = "main")
        val harness = Harness().apply {
            tunGateway.physicalRoutes += listOf(null, null, route)
        }

        harness.manager.connect(server(), runtimeSettings(), preparation = ConnectionPreparation.ReusePreparedRuntime)

        assertTrue(harness.stateCoordinator.state.value is ConnectionState.Connected)
        assertEquals(3, harness.tunGateway.detectedRouteTunNames.size)
        assertEquals(1, harness.rootRuntime.openCalls)
        assertEquals(1, harness.serverResolver.servers.size)
        assertEquals(1, harness.rootProcess.startCalls)
    }

    @Test
    fun `root connection fails before launch when SELinux blocks the core sockets`() = runTest {
        val harness = Harness().apply { rootProcess.coreSocketAccess = false }

        harness.manager.connect(server(), runtimeSettings(), preparation = ConnectionPreparation.ReusePreparedRuntime)

        assertEquals(
            ConnectionState.Error(harness.environment.message(ConnectionError.CoreSocketBlocked::class)),
            harness.stateCoordinator.state.value,
        )
        assertEquals(0, harness.rootProcess.startCalls)
    }

    @Test
    fun `connection is not published before Xray API readiness`() = runTest {
        val harness = Harness().apply { apiClients.sysStats = null }

        harness.manager.connect(server(), runtimeSettings(), preparation = ConnectionPreparation.ReusePreparedRuntime)

        assertEquals(
            ConnectionState.Error(harness.environment.message(ConnectionError.XrayApiNotReady::class)),
            harness.stateCoordinator.state.value,
        )
        assertEquals(1, harness.cleanup.cleanCalls)
    }

    @Test
    fun `connection waits through transient Xray API startup failures`() = runTest {
        val harness = Harness().apply { apiClients.unavailableSysStatsQueries = 3 }

        harness.manager.connect(server(), runtimeSettings(), preparation = ConnectionPreparation.ReusePreparedRuntime)

        assertTrue(harness.stateCoordinator.state.value is ConnectionState.Connected)
        assertEquals(4, harness.apiClients.sysStatsQueries)
    }

    @Test
    fun `connection rolls back when Xray exits after becoming API ready`() = runTest {
        val harness = Harness().apply { rootProcess.alive = false }

        harness.manager.connect(server(), runtimeSettings(), preparation = ConnectionPreparation.ReusePreparedRuntime)

        assertEquals(1, harness.tunGateway.applyCalls)
        assertEquals(1, harness.cleanup.cleanCalls)
        assertEquals(
            ConnectionState.Error(harness.environment.message(ConnectionError.XrayCrashed::class)),
            harness.stateCoordinator.state.value,
        )
    }

    @Test
    fun `connection cancellation cleans partial runtime without publishing an error`() = runTest {
        val harness = Harness()
        val queryStarted = CompletableDeferred<Unit>()
        val cleanupStarted = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>()
        harness.apiClients.queryStarted = queryStarted
        harness.apiClients.releaseQuery = CompletableDeferred()
        harness.cleanup.cleanStarted = cleanupStarted
        harness.cleanup.releaseClean = releaseCleanup

        val connection = async {
            harness.manager.connect(server(), runtimeSettings(), preparation = ConnectionPreparation.ReusePreparedRuntime)
        }
        queryStarted.await()
        connection.cancel()
        cleanupStarted.await()
        releaseCleanup.complete(Unit)
        connection.join()

        assertEquals(1, harness.cleanup.cleanCalls)
        assertEquals(1, harness.apiClients.statsCloseCalls)
        assertEquals(ConnectionState.Disconnected, harness.stateCoordinator.state.value)
        assertNull(harness.stateCoordinator.connectionProgress.value)
    }

    @Test
    fun `restored root connection recreates stats and routing clients`() = runTest {
        val harness = Harness()
        val selection = ActiveBalancerSelection(outbounds = listOf(BalancerOutbound(outboundTag = "proxy-2", latencyMs = 45)))
        harness.apiClients.trafficStats = mapOf("outbound>>>proxy>>>traffic>>>uplink" to 1024L)
        harness.apiClients.balancerSelection = selection
        harness.stateStore.state = XrayState(xrayPid = 42, xrayApiPort = 49_321)

        val restored = harness.manager.restoreRootApiClients()

        assertTrue(restored)
        assertEquals(listOf(XrayApiEndpoint.LoopbackTcp(49_321)), harness.createdApiEndpoints)
        assertEquals(listOf(49_321 to harness.environment.appUid), harness.rootRuntime.protectedApis)
        assertEquals(harness.apiClients.trafficStats, harness.manager.readOutboundTrafficStatsBytes())
        assertEquals(harness.apiClients.sysStats, harness.manager.readXraySysStats())
        assertEquals(selection, harness.manager.readBalancerSelection("primary"))
    }

    @Test
    fun `service destruction defers API client close until active query completes`() = runTest {
        val harness = Harness()
        harness.manager.connect(server(), runtimeSettings(), preparation = ConnectionPreparation.ReusePreparedRuntime)
        val queryStarted = CompletableDeferred<Unit>()
        val releaseQuery = CompletableDeferred<Unit>()
        harness.apiClients.queryStarted = queryStarted
        harness.apiClients.releaseQuery = releaseQuery

        val query = async { harness.manager.readXraySysStats() }
        queryStarted.await()
        harness.manager.prepareForServiceDestruction()

        assertEquals(0, harness.apiClients.statsCloseCalls)
        releaseQuery.complete(Unit)
        query.await()
        assertEquals(1, harness.apiClients.statsCloseCalls)
    }

    @Test
    fun `service destruction closes API clients created by a queued replacement`() = runTest {
        val harness = Harness()
        harness.manager.connect(server(), runtimeSettings(), preparation = ConnectionPreparation.ReusePreparedRuntime)
        val queryStarted = CompletableDeferred<Unit>()
        val releaseQuery = CompletableDeferred<Unit>()
        harness.apiClients.queryStarted = queryStarted
        harness.apiClients.releaseQuery = releaseQuery

        val query = async { harness.manager.readXraySysStats() }
        queryStarted.await()
        val replacement = async(start = CoroutineStart.UNDISPATCHED) {
            harness.manager.restoreRootApiClients()
        }
        harness.manager.prepareForServiceDestruction()

        releaseQuery.complete(Unit)
        query.await()
        assertTrue(replacement.await())
        assertEquals(2, harness.apiClients.statsCloseCalls)
    }

    @Test
    fun `root state restores missing core API port from config`() = runTest {
        val harness = Harness().apply {
            stateStore.state = XrayState(xrayPid = 42)
            binary.configJson = """{"api":{"listen":"127.0.0.1:49322"}}"""
        }

        val restored = harness.manager.restoreRootApiClients()

        assertTrue(restored)
        assertEquals(listOf(XrayApiEndpoint.LoopbackTcp(49_322)), harness.createdApiEndpoints)
    }

    @Test
    fun `legacy Unix API requests core restart instead of creating unusable clients`() = runTest {
        val harness = Harness().apply {
            stateStore.state = XrayState(xrayPid = 42)
            binary.configJson = """{"api":{"listen":"@material-xray-api-legacy"}}"""
        }

        assertFalse(harness.manager.restoreRootApiClients())
        assertTrue(harness.createdApiEndpoints.isEmpty())
    }

    @Test
    fun `root restore leaves the firewall untouched without a restorable state`() = runTest {
        val missingState = Harness().apply {
            binary.configJson = """{"api":{"listen":"127.0.0.1:49322"}}"""
        }
        val rootlessState = Harness().apply {
            stateStore.state = XrayState(xrayPid = 42, xrayApiPort = 49_321, physicalInterface = VPN_SERVICE_INTERFACE_LABEL)
        }

        assertFalse(missingState.manager.restoreRootApiClients())
        assertFalse(rootlessState.manager.restoreRootApiClients())

        assertTrue(missingState.rootRuntime.protectedApis.isEmpty())
        assertTrue(rootlessState.rootRuntime.protectedApis.isEmpty())
    }

    @Test
    fun `root connection resolves an empty TUN name to an available wlan name`() = runTest {
        val harness = Harness().apply { tunGateway.availableWlanName = "wlan2" }

        harness.manager.connect(
            server(),
            runtimeSettings().copy(tunName = ""),
            preparation = ConnectionPreparation.ReusePreparedRuntime,
        )

        assertEquals(1, harness.tunGateway.nameDetectionCalls)
        assertEquals(listOf("wlan2"), harness.tunGateway.detectedRouteTunNames)
        assertEquals("wlan2", harness.stateStore.state?.tunName)
        assertEquals("wlan2", (harness.stateCoordinator.state.value as ConnectionState.Connected).tunName)
    }

    @Test
    fun `root connection preserves a custom TUN name`() = runTest {
        val harness = Harness()

        harness.manager.connect(
            server(),
            runtimeSettings().copy(tunName = "custom0"),
            preparation = ConnectionPreparation.ReusePreparedRuntime,
        )

        assertEquals(0, harness.tunGateway.nameDetectionCalls)
        assertEquals("custom0", harness.stateStore.state?.tunName)
    }

    @Test
    fun `root connection applies configured IPv6 policy`() = runTest {
        val harness = Harness()

        harness.manager.connect(
            server(),
            runtimeSettings().copy(allowIpv6 = true),
            preparation = ConnectionPreparation.ReusePreparedRuntime,
        )

        assertTrue(harness.tunGateway.lastAllowIpv6)
        assertEquals(true, harness.tunGateway.lastConfiguredAllowIpv6)
    }

    @Test
    fun `root TUN connection has the core launched with its own TUN interface`() = runTest {
        val harness = Harness()
        val settings = runtimeSettings().copy(tunMtu = 1400)

        harness.manager.connect(server(), settings, preparation = ConnectionPreparation.ReusePreparedRuntime)

        val tunName = requireNotNull(harness.stateStore.state?.tunName)
        assertEquals(RootTunDevice(tunName, 1400), harness.rootProcess.lastTun)
    }

    @Test
    fun `active routing uses resolved TUN name instead of empty setting`() = runTest {
        val harness = Harness()
        val connectedState = ConnectionState.Connected(
            serverName = "Test",
            corePid = 42,
            tunName = "wlan2",
            physicalInterface = "wlan0",
        )

        harness.manager.applyAppRoutingChanges(
            connectedState,
            runtimeSettings().copy(tunName = ""),
        )

        assertEquals("wlan2", harness.activeRouting.lastTunName)
    }

    @Test
    fun `rootless teardown stops the child instead of reclaiming root state`() = runTest {
        val harness = Harness()
        harness.stateStore.state = XrayState(xrayPid = 42, physicalInterface = VPN_SERVICE_INTERFACE_LABEL)

        harness.manager.disconnect(updateState = true, fastCleanup = true)

        assertEquals(1, harness.userProcess.stopCalls)
        assertEquals(0, harness.cleanup.knownStateStopCalls)
        assertEquals(0, harness.cleanup.cleanCalls)
        assertNull(harness.stateStore.state)
        assertEquals(ConnectionState.Disconnected, harness.stateCoordinator.state.value)
    }

    @Test
    fun `proxy only starts the core without a tunnel or root`() = runTest {
        val harness = Harness()
        val proxy = LocalProxySettings(port = 10808, username = "user1234", password = "pass5678", allowLan = false)

        harness.manager.connect(
            server(),
            runtimeSettings().copy(useRootService = true, deviceTunnel = false, localProxy = proxy, tunName = "tun0"),
            establishVpnInterface = { error("proxy only must not establish a VPN interface") },
        )

        assertEquals(listOf<Int?>(null), harness.userProcess.startedTunFds)
        assertEquals(0, harness.rootProcess.startCalls)
        assertEquals(0, harness.rootRuntime.openCalls)
        val inbounds = Json.parseToJsonElement(requireNotNull(harness.binary.configJson)).jsonObject.getValue("inbounds").jsonArray
        val protocols = inbounds.map { it.jsonObject.getValue("protocol").jsonPrimitive.content }
        assertFalse("tun" in protocols)
        val mixed = inbounds.single { it.jsonObject.getValue("protocol").jsonPrimitive.content == "mixed" }.jsonObject
        assertEquals("127.0.0.1", mixed.getValue("listen").jsonPrimitive.content)
        assertEquals(10808, mixed.getValue("port").jsonPrimitive.content.toInt())
    }

    @Test
    fun `tunnel and proxy run in one core`() = runTest {
        val harness = Harness()
        val proxy = LocalProxySettings(port = 10808, username = "user1234", password = "pass5678", allowLan = true)

        harness.manager.connect(
            server(),
            runtimeSettings().copy(useRootService = false, localProxy = proxy, tunName = "tun0"),
            establishVpnInterface = { 7 },
        )

        assertEquals(listOf<Int?>(7), harness.userProcess.startedTunFds)
        val inbounds = Json.parseToJsonElement(requireNotNull(harness.binary.configJson)).jsonObject.getValue("inbounds").jsonArray
        val protocols = inbounds.map { it.jsonObject.getValue("protocol").jsonPrimitive.content }
        assertTrue("tun" in protocols)
        val mixed = inbounds.single { it.jsonObject.getValue("protocol").jsonPrimitive.content == "mixed" }.jsonObject
        assertEquals("0.0.0.0", mixed.getValue("listen").jsonPrimitive.content)
    }

    @Test
    fun `refuses to start with both the tunnel and the proxy off`() = runTest {
        val harness = Harness()

        harness.manager.connect(
            server(),
            runtimeSettings().copy(useRootService = false, deviceTunnel = false, localProxy = null),
            establishVpnInterface = { error("nothing should start") },
        )

        assertTrue(harness.userProcess.startedTunFds.isEmpty())
        assertNull(harness.binary.configJson)
        assertEquals(
            ConnectionState.Error(harness.environment.message(ConnectionError.NothingToStart::class), retryable = false),
            harness.stateCoordinator.state.value,
        )
    }

    @Test
    fun `rootless VPN starts after routing data and config are ready`() = runTest {
        val harness = Harness()
        harness.stateStore.state = XrayState(xrayPid = 42, physicalInterface = VPN_SERVICE_INTERFACE_LABEL)
        var establishmentAttempted = false

        harness.manager.connect(
            server(),
            runtimeSettings().copy(useRootService = false, tunName = "tun0"),
            establishVpnInterface = {
                establishmentAttempted = true
                assertEquals(1, harness.routingData.readyCalls)
                assertTrue(harness.binary.configJson != null)
                null
            },
        )

        assertTrue(establishmentAttempted)
        assertEquals(2, harness.userProcess.stopCalls)
        assertEquals(0, harness.cleanup.cleanCalls)
        assertEquals(0, harness.cleanup.knownStateStopCalls)
        assertNull(harness.stateStore.state)
        assertEquals(
            ConnectionState.Error(
                harness.environment.message(ConnectionError.VpnPermissionRequired::class),
                retryable = false,
            ),
            harness.stateCoordinator.state.value,
        )
    }

    @Test
    fun `root connect waits for network when offline even if a stale default route is present`() = runTest {
        val harness = Harness()
        harness.environment.physicalNetworkAvailable = false

        harness.manager.connect(server(), runtimeSettings().copy(rootConnectionBackend = RootConnectionBackend.Tproxy))

        assertEquals(ConnectionState.WaitingForNetwork(server().name), harness.stateCoordinator.state.value)
        assertTrue(harness.tunGateway.detectedRouteTunNames.isEmpty())
        assertEquals(0, harness.rootProcess.startCalls)
        assertFalse(harness.manager.hasTransitionGuard)
    }

    @Test
    fun `root connect waits for network instead of erroring when offline with no physical route`() = runTest {
        val harness = Harness()
        harness.environment.physicalNetworkAvailable = false
        repeat(3) { harness.tunGateway.physicalRoutes += null }

        harness.manager.connect(server(), runtimeSettings().copy(rootConnectionBackend = RootConnectionBackend.Tproxy))

        assertEquals(ConnectionState.WaitingForNetwork(server().name), harness.stateCoordinator.state.value)
        assertFalse(harness.manager.hasTransitionGuard)
    }

    @Test
    fun `root reconnect removes transition guard when network disappears before connect`() = runTest {
        val harness = Harness()
        val settings = runtimeSettings().copy(rootConnectionBackend = RootConnectionBackend.Tproxy)
        harness.manager.connect(server(), settings)
        assertTrue(harness.manager.prepareSeamlessReconnect())
        assertTrue(harness.manager.hasTransitionGuard)
        assertTrue(harness.manager.disconnect(updateState = false, fastCleanup = true, preserveTproxyGuard = true))

        harness.environment.physicalNetworkAvailable = false
        repeat(3) { harness.tunGateway.physicalRoutes += null }

        harness.manager.connect(server(), settings, preparation = ConnectionPreparation.ReusePreparedRuntime)

        assertEquals(ConnectionState.WaitingForNetwork(server().name), harness.stateCoordinator.state.value)
        assertFalse(harness.manager.hasTransitionGuard)
        assertTrue(harness.tproxyGateway.removeGuardCalls > 0)
    }

    @Test
    fun `root connect still errors when a physical network exists but no physical route is found`() = runTest {
        val harness = Harness()
        harness.environment.physicalNetworkAvailable = true
        repeat(3) { harness.tunGateway.physicalRoutes += null }

        harness.manager.connect(server(), runtimeSettings())

        assertEquals(
            ConnectionState.Error(harness.environment.message(ConnectionError.PhysicalRouteNotFound::class)),
            harness.stateCoordinator.state.value,
        )
    }

    private class Harness(
        routingPlanBuilder: RoutingPlanBuilder = EmptyRoutingPlanBuilder(),
        rootDnsProxy: RootDnsProxyController = NoOpRootDnsProxyController,
    ) {
        val environment = FakeConnectionEnvironment()
        val rootRuntime = FakeRootRuntime()
        val binary = FakeXrayBinary()
        val routingData = FakeRoutingData()
        val tunGateway = FakeTunGateway()
        val tproxyGateway = FakeTproxyGateway(environment.appUid)
        val cleanup = FakeCleanup()
        val stateStore = FakeStateStore()
        val rootProcess = FakeRootProcess()
        val userProcess = FakeUserProcess()
        val diagnostics = FakeDiagnostics()
        val activeRouting = FakeActiveRoutingController()
        val stateCoordinator = ConnectionStateCoordinator()
        val log = LogBuffer()
        val apiClients = FakeApiClients()
        val xrayRoutingUpdater = FakeXrayRoutingUpdater()
        val serverResolver = FakeServerResolver()
        val createdApiEndpoints = mutableListOf<XrayApiEndpoint>()
        val manager = ConnectionManager(
            configGenerator = ConfigGenerator(),
            stateCoordinator = stateCoordinator,
            log = log,
            dependencies = ConnectionManagerDependencies(
                environment = environment,
                rootRuntime = rootRuntime,
                xrayBinary = binary,
                routingData = routingData,
                serverResolver = serverResolver,
                tunGateway = tunGateway,
                tproxyGateway = tproxyGateway,
                cleanup = cleanup,
                stateStore = stateStore,
                rootProcess = rootProcess,
                userProcess = userProcess,
                diagnostics = diagnostics,
                routingPlanBuilder = routingPlanBuilder,
                activeRouting = activeRouting,
                apiClientFactory = ConnectionApiClientFactory { endpoint ->
                    createdApiEndpoints += endpoint
                    apiClients.clients
                },
                xrayRoutingUpdater = xrayRoutingUpdater,
                prepareCertificateBundle = {},
                rootDnsProxy = rootDnsProxy,
            ),
        )
    }

    private class FakeXrayRoutingUpdater : ConnectionXrayRoutingUpdater {
        var calls = 0
        var lastRouting: kotlinx.serialization.json.JsonObject? = null
        var result: XrayRoutingUpdateResult = XrayRoutingUpdateResult.Applied

        override suspend fun replace(
            endpoint: XrayApiEndpoint,
            routing: kotlinx.serialization.json.JsonObject,
        ): XrayRoutingUpdateResult {
            calls += 1
            lastRouting = routing
            return result
        }
    }

    private class FakeConnectionEnvironment : ConnectionEnvironment {
        override val binDir = "/tmp/xray/bin"
        override val appUid = 10_123
        override val processId = 123
        override val appInstallTime = 600L
        private var clock = 0L

        override fun elapsedRealtime(): Long = clock.also { clock += 250L }
        fun advanceTime(durationMs: Long) {
            clock += durationMs
        }

        override fun describe(error: ConnectionError): String = message(error::class)

        fun message(error: KClass<out ConnectionError>): String = "message:${error.simpleName}"

        var vpnDns: OtherVpnDns? = null
        override fun otherVpnDns(): OtherVpnDns? = vpnDns

        var vpnRoutes: List<String> = emptyList()
        override fun otherVpnRoutes(): List<String> = vpnRoutes

        var networkDns: List<String> = listOf("192.168.1.1")
        override fun networkDnsServers(): List<String> = networkDns

        var physicalNetworkAvailable = true
        override fun hasPhysicalNetwork(): Boolean = physicalNetworkAvailable
    }

    private class FakeRootRuntime : ConnectionRootRuntime {
        var apiProtectionReady = true
        var openCalls = 0
        val protectedApis = mutableListOf<Pair<Int, Int>>()

        override suspend fun open(): Boolean {
            openCalls += 1
            return true
        }
        override fun networkNamespaceName(): String = "init"
        override suspend fun protectLoopbackApi(port: Int, appUid: Int): Boolean {
            protectedApis += port to appUid
            return apiProtectionReady
        }
        override suspend fun readActiveConnectionCount(pid: Int): Int = 0
        override suspend fun readProcessMetrics(pid: Int): ProcessMetrics = ProcessMetrics(1, 0)
    }

    private class FakeXrayBinary : ConnectionXrayBinary {
        override val binaryPath = "/tmp/xray/libxray.so"
        override val userCommand = listOf(binaryPath)
        override val rootLauncherPath = "/tmp/xray/libxrayroot.so"
        var ready = true
        var configJson: String? = null
        var overrideConfigJson: String? = null

        override fun configPath(): String = "/tmp/xray/config.json"
        override suspend fun ensureAvailable(): Boolean = ready
        override suspend fun readConfig(): String? = configJson
        override suspend fun readOverrideConfig(): String? = overrideConfigJson
        override suspend fun writeConfig(configJson: String) {
            this.configJson = configJson
        }
    }

    private class FakeRoutingData : ConnectionRoutingData {
        var readyCalls = 0
        var resolver: (List<RoutingRule>, String?, RoutingGeoData?, Boolean) -> CombinedGeoDataResolution =
            { rules, rawJson, _, _ ->
                CombinedGeoDataResolution(
                    rules = ProviderGeoDataResolution(rules),
                    rawConfig = rawJson?.let(::RawConfigGeoDataResolution),
                )
            }

        override suspend fun needsRefresh(): Boolean = false

        override suspend fun ensureReady(): GeoDataStatus {
            readyCalls += 1
            return GeoDataStatus(
                geoipUrl = "https://example.com/geoip.dat",
                geositeUrl = "https://example.com/geosite.dat",
                downloaded = false,
            )
        }

        override suspend fun resolveGeoData(
            rules: List<RoutingRule>,
            rawConfigJson: String?,
            rawConfigGeoData: RoutingGeoData?,
            includeRawDns: Boolean,
        ): CombinedGeoDataResolution = resolver(rules, rawConfigJson, rawConfigGeoData, includeRawDns)
    }

    private class FakeServerResolver : ConnectionServerResolver {
        var result: ServerResolution? = null
        val results = mutableListOf<ServerResolution>()
        val servers = mutableListOf<ServerConfig>()

        override suspend fun resolve(server: ServerConfig, allowIpv6: Boolean): ServerResolution {
            servers += server
            if (results.isNotEmpty()) return results.removeAt(0)
            return result ?: ServerResolution(
                server = server,
                attempted = false,
                selectedAddress = null,
                candidates = emptyList(),
            )
        }
    }

    private class FakeTunGateway : TunRoutingGateway {
        var configureResult = TunManager.TunSetupResult(success = true)
        var routingResult = TunManager.RoutingResult(success = true)
        var dynamicLocalAddresses = false
        var restoredDynamicLocalAddresses: Boolean? = null
        var refreshTetherCalls = 0
        var refreshTetherResult = TunManager.TetherAddressRefreshResult(success = true)
        var applyCalls = 0
        var availableWlanName: String? = "wlan0"
        var nameDetectionCalls = 0
        var lastAllowIpv6 = false
        var configureCalls = 0
        var lastConfiguredAllowIpv6: Boolean? = null
        val detectedRouteTunNames = mutableListOf<String>()
        val physicalRoutes = mutableListOf<TunManager.PhysicalRoute?>()

        override fun usesDynamicLocalAddresses(): Boolean = restoredDynamicLocalAddresses ?: dynamicLocalAddresses

        override fun restoreTetherDynamicLocalAddresses(dynamicLocalAddresses: Boolean) {
            restoredDynamicLocalAddresses = dynamicLocalAddresses
        }

        override suspend fun refreshTetherAddresses(): TunManager.TetherAddressRefreshResult {
            refreshTetherCalls += 1
            return refreshTetherResult
        }

        override suspend fun findAvailableWlanName(): String? {
            nameDetectionCalls += 1
            return availableWlanName
        }

        override suspend fun detectPhysicalRoute(tunName: String): TunManager.PhysicalRoute? {
            detectedRouteTunNames += tunName
            if (physicalRoutes.isNotEmpty()) return physicalRoutes.removeAt(0)
            return TunManager.PhysicalRoute(
                dev = "wlan0",
                gateway = "192.0.2.1",
                table = "main",
            )
        }

        override suspend fun configureTun(
            tunName: String,
            appRouteCount: Int,
            allowIpv6: Boolean,
            processId: Int?,
            isProcessAlive: suspend () -> Boolean,
        ): TunManager.TunSetupResult {
            configureCalls += 1
            lastConfiguredAllowIpv6 = allowIpv6
            return configureResult
        }

        override suspend fun applyRouting(
            tunName: String,
            fwmark: Int,
            routeTable: Int,
            bypassTable: Int,
            physicalRoute: TunManager.PhysicalRoute,
            allowIpv6: Boolean,
            bypassUids: Set<Int>,
            appTunRoutes: List<TunManager.AppTunRoute>,
            managedAppRouteCount: Int,
            routeProfileIds: Set<Int>,
            tunnelTetheredClients: Boolean,
            bypassLan: Boolean,
            cleanExistingState: Boolean,
            fakeDnsIpv4Pool: String?,
            fakeDnsIpv6Pool: String?,
            blockedUids: Set<Int>,
        ): TunManager.RoutingResult {
            applyCalls += 1
            lastAllowIpv6 = allowIpv6
            return routingResult
        }

        override suspend fun replacePhysicalBypassRoute(
            bypassTable: Int,
            physicalRoute: TunManager.PhysicalRoute,
        ): TunManager.RoutingResult = routingResult
    }

    private class FakeTproxyGateway(private val appUid: Int) : TproxyRoutingGateway {
        var guardCalls = 0
        var activateCalls = 0
        var removeGuardCalls = 0
        var activationResult = TunManager.RoutingResult(success = true)
        var tetherAddressUpdateCalls = 0
        var tetherUpstreamUpdateCalls = 0
        var verificationResult = TunManager.RoutingResult(success = true)
        var verificationCalls = 0
        var healthCalls = 0
        var healthResult = true
        val updatedStates = mutableListOf<TproxyRuntimeState>()
        var otherVpnRuleSyncs = 0

        override suspend fun createPlan(
            appRoutingPlan: AppRoutingPlan,
            routeTable: Int,
            allowIpv6: Boolean,
            existingState: TproxyRuntimeState?,
            tetherUpstreamInterface: String?,
            bypassLan: Boolean,
            otherVpnMode: OtherVpnMode,
            otherVpnRoutes: List<String>,
            rejectSystemIpv6Dns: Boolean,
            dnsProxyActive: Boolean,
            fakeDnsIpv4Pool: String?,
            fakeDnsIpv6Pool: String?,
        ): TproxyTrafficPlan {
            val state = existingState ?: TproxyManager.createRuntimeState(
                routeTable = routeTable + 200,
                groups = listOf(Long.MAX_VALUE to "tproxy-in-default"),
                ports = listOf(48_321),
                allowIpv6 = allowIpv6,
                tetherUpstreamInterface = tetherUpstreamInterface,
                bypassLan = bypassLan,
                otherVpnMode = otherVpnMode,
                otherVpnRoutes = otherVpnRoutes,
                rejectSystemIpv6Dns = rejectSystemIpv6Dns,
                dnsProxyActive = dnsProxyActive,
                fakeDnsIpv4Pool = fakeDnsIpv4Pool,
                fakeDnsIpv6Pool = fakeDnsIpv6Pool,
            )
            return TproxyTrafficPlan(
                runtimeState = state,
                groups = listOf(TproxyTrafficGroup(state.groups.single(), emptySet(), isBase = true)),
                bypassUids = appRoutingPlan.directUids + appUid,
                routeProfileIds = appRoutingPlan.routeProfileIds,
            )
        }

        override suspend fun installGuard(plan: TproxyTrafficPlan): TunManager.RoutingResult {
            guardCalls += 1
            return TunManager.RoutingResult(success = true)
        }
        override suspend fun activate(plan: TproxyTrafficPlan): TunManager.RoutingResult {
            activateCalls += 1
            return activationResult
        }
        override suspend fun update(plan: TproxyTrafficPlan, currentSlot: String): TunManager.RoutingResult {
            updatedStates += plan.runtimeState
            return TunManager.RoutingResult(success = true)
        }
        override suspend fun syncOtherVpnRules(state: TproxyRuntimeState): TunManager.RoutingResult {
            otherVpnRuleSyncs++
            return TunManager.RoutingResult(success = true)
        }
        override suspend fun readLocalAddresses(includeIpv6: Boolean): List<String> = listOf("127.0.0.1/32")
        override suspend fun updateTetherAddresses(plan: TproxyTrafficPlan): TunManager.RoutingResult {
            tetherAddressUpdateCalls++
            return TunManager.RoutingResult(success = true)
        }
        override suspend fun updateTetherUpstream(plan: TproxyTrafficPlan, previousUpstream: String): TunManager.RoutingResult {
            tetherUpstreamUpdateCalls++
            return TunManager.RoutingResult(success = true)
        }
        override suspend fun verify(state: TproxyRuntimeState): TunManager.RoutingResult {
            verificationCalls++
            return verificationResult
        }
        override suspend fun checkHealth(state: TproxyRuntimeState): Boolean {
            healthCalls++
            return healthResult
        }
        override suspend fun removeGuard(): Boolean {
            removeGuardCalls += 1
            return true
        }
    }

    private class FakeCleanup : ConnectionCleanup {
        var cleanCalls = 0
        var knownStateStopCalls = 0
        var knownStateStopped = true
        var cleanResult = true
        var cleanStarted: CompletableDeferred<Unit>? = null
        var releaseClean: CompletableDeferred<Unit>? = null
        var lastPreserveTproxyGuard = false
        var knownCleanState = false

        override suspend fun ensureCleanState(fallbackTunName: String, preserveTproxyGuard: Boolean): Boolean {
            cleanCalls += 1
            lastPreserveTproxyGuard = preserveTproxyGuard
            cleanStarted?.complete(Unit)
            releaseClean?.await()
            return cleanResult
        }

        override suspend fun ensureKnownStateStopped(fallbackTunName: String, preserveTproxyGuard: Boolean): Boolean {
            knownStateStopCalls += 1
            lastPreserveTproxyGuard = preserveTproxyGuard
            return knownStateStopped
        }

        override fun recordKnownCleanState(): Boolean {
            knownCleanState = true
            return true
        }

        override fun consumeKnownCleanState(): Boolean = knownCleanState.also { knownCleanState = false }
    }

    private class FakeStateStore : ConnectionStateStore {
        var state: XrayState? = null

        override suspend fun read(): XrayState? = state

        override suspend fun write(state: XrayState) {
            this.state = state
        }

        override suspend fun delete() {
            state = null
        }
    }

    private class FakeRootProcess : RootXrayProcessController {
        var startCalls = 0
        var crashReason = "process failed"
        var alive = true
        var lastTun: RootTunDevice? = null
        var coreSocketAccess = true

        override suspend fun prepareLogFile() = Unit

        override suspend fun start(binDir: String, tun: RootTunDevice?, goMaxProcs: Int): Int {
            startCalls += 1
            lastTun = tun
            return 42
        }

        override suspend fun isAlive(pid: Int): Boolean = alive
        override suspend fun kill(pid: Int, signal: Int): Boolean = true
        override suspend fun readResidentMemoryMb(pid: Int): Long = 1
        override suspend fun readCrashReason(lines: Int): String = crashReason
        override suspend fun readExit(): CoreExit = CoreExit(CoreExit.Status.Unknown, CoreExit.LogMarker.None)
        override suspend fun ensureNativeRuntimeExemptions() = Unit
        override suspend fun ensureCoreSocketAccess(): Boolean = coreSocketAccess
    }

    private class FakeUserProcess : UserXrayProcessController {
        var stopCalls = 0
        val startedTunFds = mutableListOf<Int?>()

        override suspend fun prepareLogFile() = Unit
        override fun start(binDir: String, tunFd: Int?, goMaxProcs: Int): Int {
            startedTunFds += tunFd
            return 42
        }
        override suspend fun isAlive(pid: Int): Boolean = true
        override suspend fun kill(pid: Int, signal: Int): Boolean = true

        override suspend fun stop() {
            stopCalls += 1
        }

        override suspend fun stopOrphan(pid: Int) = Unit
        override fun requestStop() = Unit
        override suspend fun readResidentMemoryMb(pid: Int): Long = 1
        override suspend fun readCrashReason(lines: Int): String = "process failed"
        override suspend fun readExit(): CoreExit = CoreExit(CoreExit.Status.Exited(2), CoreExit.LogMarker.GoPanic)
        override fun readActiveConnectionCount(pid: Int): Int = 0
    }

    private class FakeDiagnostics : ConnectionDiagnosticReporter {
        var calls = 0
        var tproxyCalls = 0

        override suspend fun logNamespaceDiagnostics(stage: String, tunName: String?, xrayPid: Int?) {
            calls += 1
        }

        override suspend fun logTproxyDiagnostics(stage: String, state: TproxyRuntimeState, xrayPid: Int?) {
            tproxyCalls += 1
        }
    }

    private class EmptyRoutingPlanBuilder : RoutingPlanBuilder {
        override suspend fun build(
            baseRouteTable: Int,
            includeProxyRoutes: Boolean,
            includeTunRoutes: Boolean,
            includeDefaultSelectedRoute: Boolean,
            defaultProxyServer: ServerConfig?,
            allowIpv6: Boolean,
        ) = AppRoutingPlan(
            directUids = emptySet(),
            proxyRoutes = emptyList(),
            tunRoutes = emptyList(),
            proxyServerIds = emptyList(),
            routeProfileIds = setOf(0),
        )
    }

    private class RecordingRoutingPlanBuilder : RoutingPlanBuilder {
        val includeDefaultSelectedRouteCalls = mutableListOf<Boolean>()

        override suspend fun build(
            baseRouteTable: Int,
            includeProxyRoutes: Boolean,
            includeTunRoutes: Boolean,
            includeDefaultSelectedRoute: Boolean,
            defaultProxyServer: ServerConfig?,
            allowIpv6: Boolean,
        ): AppRoutingPlan {
            includeDefaultSelectedRouteCalls += includeDefaultSelectedRoute
            return AppRoutingPlan(
                directUids = emptySet(),
                proxyRoutes = emptyList(),
                tunRoutes = emptyList(),
                proxyServerIds = emptyList(),
                routeProfileIds = setOf(0),
            )
        }
    }

    private class FakeActiveRoutingController : ActiveRoutingController {
        var lastTunName: String? = null

        override suspend fun applyAppRoutingChanges(
            connectedState: ConnectionState.Connected,
            tunName: String,
            fwmark: Int,
            routeTable: Int,
            allowIpv6: Boolean,
            tunnelTetheredClients: Boolean,
            bypassLan: Boolean,
            fakeDnsIpv4Pool: String?,
            fakeDnsIpv6Pool: String?,
        ): Boolean {
            lastTunName = tunName
            return false
        }

        override suspend fun updatePhysicalBypassRoute(
            connectedState: ConnectionState.Connected,
            physicalRoute: TunManager.PhysicalRoute,
            tunName: String,
            fwmark: Int,
            routeTable: Int,
        ): PhysicalRouteUpdateResult = PhysicalRouteUpdateResult.Applied(physicalRoute)
    }

    private class FakeApiClients {
        var trafficStats: Map<String, Long> = emptyMap()
        var balancerSelection: ActiveBalancerSelection? = null
        var sysStats: XraySysStats? = XraySysStats(1, 2, 3, 4, 5, 6, 7, 8, 9, 10)
        var unavailableSysStatsQueries = 0
        var sysStatsQueries = 0
        var queryStarted: CompletableDeferred<Unit>? = null
        var releaseQuery: CompletableDeferred<Unit>? = null
        var statsCloseCalls = 0

        private val stats = object : ConnectionStatsClient {
            override suspend fun queryOutboundTrafficStatsBytes(): Map<String, Long> = trafficStats
            override suspend fun getSysStats(): XraySysStats? {
                sysStatsQueries++
                queryStarted?.complete(Unit)
                releaseQuery?.await()
                if (unavailableSysStatsQueries > 0) {
                    unavailableSysStatsQueries--
                    return null
                }
                return sysStats
            }
            override fun close() {
                statsCloseCalls++
            }
        }
        private val routing = object : ConnectionRoutingClient {
            override suspend fun queryBalancerSelection(balancerTag: String): ActiveBalancerSelection? = balancerSelection
            override fun close() = Unit
        }
        val clients = ConnectionApiClients(stats, routing)
    }

    internal companion object {
        internal fun createDnsProxyTestContext(rootDnsProxy: RootDnsProxyController): DnsProxyTestContext {
            val harness = Harness(rootDnsProxy = rootDnsProxy)
            return DnsProxyTestContext(
                manager = harness.manager,
                stateCoordinator = harness.stateCoordinator,
                readState = { harness.stateStore.state },
                readConfig = { harness.binary.configJson },
                routingUpdateCalls = { harness.xrayRoutingUpdater.calls },
                appUid = harness.environment.appUid,
            )
        }

        internal fun createTunTetherTestContext(
            dynamicLocalAddresses: Boolean = false,
            routingResult: TunManager.RoutingResult = TunManager.RoutingResult(success = true),
            refreshTetherResult: TunManager.TetherAddressRefreshResult = TunManager.TetherAddressRefreshResult(success = true),
        ): TunTetherTestContext {
            val harness = Harness()
            harness.tunGateway.dynamicLocalAddresses = dynamicLocalAddresses
            harness.tunGateway.routingResult = routingResult
            harness.tunGateway.refreshTetherResult = refreshTetherResult
            return TunTetherTestContext(
                manager = harness.manager,
                log = harness.log,
                readState = { harness.stateStore.state },
                refreshCalls = { harness.tunGateway.refreshTetherCalls },
                restoredDynamicMode = { harness.tunGateway.restoredDynamicLocalAddresses },
            )
        }

        fun server() = ServerConfig(
            protocol = Protocol.VLESS,
            name = "Test",
            address = "192.0.2.2",
            port = 443,
            password = "test-uuid",
            extra = mapOf("encryption" to "none"),
        )

        fun runtimeSettings() = XrayRuntimeSettings(
            tunName = "xray0",
            fwmark = 255,
            routeTable = 100,
            useRootService = true,
            rootConnectionBackend = RootConnectionBackend.Tun,
            dnsServers = "1.1.1.1",
            domesticDnsServers = "223.5.5.5",
            logLevel = XrayLogLevel.Error,
            defaultOutbound = XrayOutbound.Proxy,
            bypassLan = true,
            allowIpv6 = false,
            routingRules = emptyList(),
        )
    }
}
