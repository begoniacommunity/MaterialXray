package com.material.xray.core.connection

import com.material.xray.core.common.log.LogBuffer
import com.material.xray.core.connection.routing.TproxyManager
import com.material.xray.core.connection.routing.TproxyTrafficPlan
import com.material.xray.core.connection.routing.TunManager
import com.material.xray.core.model.ConnectionState
import com.material.xray.core.model.OtherVpnMode
import com.material.xray.core.model.Protocol
import com.material.xray.core.model.RootConnectionBackend
import com.material.xray.core.model.ServerConfig
import com.material.xray.core.model.XrayOutbound
import com.material.xray.core.xray.OtherVpnDns
import com.material.xray.core.xray.TproxyRuntimeState
import com.material.xray.core.xray.XrayState
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ActiveTproxyRoutingTest {

    @Test
    fun `applyAppRoutingChanges requests reconnect when split-tunnel raw server adds first Proxy app`() = runTest {
        val includeDefaultSelectedCalls = mutableListOf<Boolean>()
        val routingPlanBuilder = object : RoutingPlanBuilder {
            override suspend fun build(
                baseRouteTable: Int,
                includeProxyRoutes: Boolean,
                includeTunRoutes: Boolean,
                includeDefaultSelectedRoute: Boolean,
                defaultProxyServer: ServerConfig?,
                allowIpv6: Boolean,
            ): AppRoutingPlan {
                includeDefaultSelectedCalls += includeDefaultSelectedRoute
                return AppRoutingPlan(
                    directUids = emptySet(),
                    proxyRoutes = emptyList(),
                    tunRoutes = if (includeDefaultSelectedRoute) {
                        listOf(TunManager.AppTunRoute(index = 1, routeTable = baseRouteTable + 10, uids = setOf(10_042)))
                    } else {
                        emptyList()
                    },
                    proxyServerIds = if (includeDefaultSelectedRoute) listOf(Long.MIN_VALUE) else emptyList(),
                    routeProfileIds = setOf(0),
                )
            }
        }
        val tproxyState = TproxyManager.createRuntimeState(
            routeTable = 102,
            groups = listOf(0L to "tproxy-in-default"),
            ports = listOf(21_000),
            allowIpv6 = false,
            tetherUpstreamInterface = null,
            bypassLan = true,
            localAddresses = emptyList(),
            dynamicLocalAddresses = false,
            otherVpnMode = OtherVpnMode.AutoRouting,
            otherVpnRoutes = emptyList(),
            rejectSystemIpv6Dns = true,
            ipv6UnreachableRouting = false,
            dnsProxyActive = false,
            fakeDnsIpv4Pool = null,
            fakeDnsIpv6Pool = null,
        )
        val stateStore = object : ConnectionStateStore {
            var state: XrayState? = XrayState(
                xrayPid = 4242,
                tunName = "tproxy",
                fwmark = 255,
                routeTable = 100,
                rootConnectionBackend = RootConnectionBackend.Tproxy,
                appProxyServerIds = emptyList(),
                tproxy = tproxyState,
            )

            override suspend fun read(): XrayState? = state

            override suspend fun write(state: XrayState) {
                this.state = state
            }

            override suspend fun delete() {
                state = null
            }
        }
        val log = LogBuffer()
        val environment = object : ConnectionEnvironment {
            override val binDir: String = "/tmp"
            override val appUid: Int = 10_000
            override val processId: Int = 100
            override val appInstallTime: Long = 1L
            override fun elapsedRealtime(): Long = 1_000L
            override fun describe(error: ConnectionError): String = error.toString()
            override fun otherVpnDns(): OtherVpnDns? = null
        }
        val splitTunnelRawServer = ServerConfig(
            protocol = Protocol.RAW,
            name = "Split Raw",
            address = "203.0.113.8",
            port = 443,
            password = "",
            rawConfigJson = """
                {
                  "outbounds": [
                    {"tag":"proxy","protocol":"vless","settings":{"address":"203.0.113.8","port":443,"id":"uuid","encryption":"none"}},
                    {"tag":"bypass","protocol":"freedom"}
                  ],
                  "routing": {"rules": [{"network":"tcp,udp","outboundTag":"bypass"}]}
                }
            """.trimIndent(),
        )
        val stepExecutor = ConnectionStepExecutor(
            elapsedRealtime = environment::elapsedRealtime,
            log = {},
            onProgressStarted = { 0L },
            onProgressFinished = {},
        )
        val activeTproxy = ActiveTproxyRouting(
            gateway = NoOpTproxyGateway,
            stateStore = stateStore,
            appRoutingPlanner = routingPlanBuilder,
            environment = environment,
            log = log,
            stepExecutor = stepExecutor,
            isProcessAlive = { true },
            isRootProcessAlive = { true },
            activeServer = { splitTunnelRawServer },
        )
        val settings = ConnectionManagerTest.runtimeSettings().copy(
            rootConnectionBackend = RootConnectionBackend.Tproxy,
            defaultOutbound = XrayOutbound.Proxy,
        )
        val connected = ConnectionState.Connected(
            serverName = splitTunnelRawServer.name,
            corePid = 4242,
            tunName = "tproxy",
            physicalInterface = "wlan0",
        )

        val appliedInPlace = activeTproxy.applyAppRoutingChanges(connected, settings)

        assertFalse(appliedInPlace)
        assertEquals(listOf(true), includeDefaultSelectedCalls)

        // Also survives app process recovery when activeServer is null and XrayState persisted usesProxyDefaultRoute = false.
        stateStore.state = stateStore.state?.copy(usesProxyDefaultRoute = false)
        val recoveredTproxy = ActiveTproxyRouting(
            gateway = NoOpTproxyGateway,
            stateStore = stateStore,
            appRoutingPlanner = routingPlanBuilder,
            environment = environment,
            log = log,
            stepExecutor = stepExecutor,
            isProcessAlive = { true },
            isRootProcessAlive = { true },
            activeServer = { null },
        )
        assertFalse(recoveredTproxy.applyAppRoutingChanges(connected, settings))
        assertEquals(listOf(true, true), includeDefaultSelectedCalls)
    }

    private object NoOpTproxyGateway : TproxyRoutingGateway {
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
        ): TproxyTrafficPlan = error("Topology change should return false before building a replacement plan")

        override suspend fun readLocalAddresses(includeIpv6: Boolean): List<String> = emptyList()
        override suspend fun installGuard(plan: TproxyTrafficPlan) = TunManager.RoutingResult(success = true)
        override suspend fun activate(plan: TproxyTrafficPlan) = TunManager.RoutingResult(success = true)
        override suspend fun update(plan: TproxyTrafficPlan, currentSlot: String) = TunManager.RoutingResult(success = true)
        override suspend fun updateTetherAddresses(plan: TproxyTrafficPlan) = TunManager.RoutingResult(success = true)
        override suspend fun updateTetherUpstream(plan: TproxyTrafficPlan, previousUpstream: String) = TunManager.RoutingResult(success = true)
        override suspend fun verify(state: TproxyRuntimeState) = TunManager.RoutingResult(success = true)
        override suspend fun checkHealth(state: TproxyRuntimeState): Boolean = true
        override suspend fun removeGuard(): Boolean = true
    }
}
