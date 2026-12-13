package com.material.xray.core.connection

import com.material.xray.core.common.connection.ConnectionStateCoordinator
import com.material.xray.core.model.ConnectionState
import com.material.xray.core.model.RootConnectionBackend
import com.material.xray.core.model.RoutingRule
import com.material.xray.core.model.SniffingMode
import com.material.xray.core.xray.XrayState
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal data class DnsProxyTestContext(
    val manager: ConnectionManager,
    val stateCoordinator: ConnectionStateCoordinator,
    val readState: () -> XrayState?,
    val readConfig: () -> String?,
    val routingUpdateCalls: () -> Int,
    val appUid: Int,
)

class RootDnsProxyLifecycleTest {

    @Test
    fun `root TPROXY FakeDNS starts dnsproxyd proxy, activates after core readiness, and monitors health`() = runTest {
        val dnsProxy = FakeRootDnsProxy(allocatedPort = 53_530, startedPid = 888)
        val context = ConnectionManagerTest.createDnsProxyTestContext(dnsProxy)
        val settings = ConnectionManagerTest.runtimeSettings().copy(
            rootConnectionBackend = RootConnectionBackend.Tproxy,
            sniffingMode = SniffingMode.FakeDns,
        )

        context.manager.connect(ConnectionManagerTest.server(), settings)

        assertTrue(context.stateCoordinator.state.value is ConnectionState.Connected)
        assertEquals(1, dnsProxy.startedPolicies.size)
        assertFalse("Proxy must start inactive until Xray is ready", dnsProxy.startedPolicies.single().active)
        assertEquals(1, dnsProxy.updatedPolicies.size)
        val activated = dnsProxy.updatedPolicies.single().second
        assertTrue(activated.active)
        assertEquals(53_530, activated.port)
        assertEquals(context.appUid, activated.appUid)

        val persisted = requireNotNull(context.readState())
        assertEquals(888, persisted.dnsProxyPid)
        assertEquals(53_530, persisted.dnsProxyPort)
        assertTrue(requireNotNull(persisted.tproxy).dnsProxyActive)
        assertFalse(requireNotNull(persisted.tproxy).rejectSystemIpv6Dns)

        val writtenConfig = requireNotNull(context.readConfig())
        assertTrue(writtenConfig.contains("\"fakedns\""))
        assertTrue(writtenConfig.contains("\"mxray-dns-in\""))
        assertTrue(writtenConfig.contains("53530"))

        assertTrue(context.manager.isRootTrafficAvailable(tunAvailable = true))
        dnsProxy.healthy = false
        assertFalse(context.manager.isRootTrafficAvailable(tunAvailable = true))
    }

    @Test
    fun `root FakeDNS gracefully falls back to override sniffing when dnsproxyd access is denied`() = runTest {
        val dnsProxy = FakeRootDnsProxy(accessAllowed = false)
        val context = ConnectionManagerTest.createDnsProxyTestContext(dnsProxy)
        val settings = ConnectionManagerTest.runtimeSettings().copy(
            rootConnectionBackend = RootConnectionBackend.Tproxy,
            sniffingMode = SniffingMode.FakeDns,
        )

        context.manager.connect(ConnectionManagerTest.server(), settings)

        assertTrue(context.stateCoordinator.state.value is ConnectionState.Connected)
        assertTrue(dnsProxy.startedPolicies.isEmpty())
        val persisted = requireNotNull(context.readState())
        assertNull(persisted.dnsProxyPid)
        assertFalse(requireNotNull(persisted.tproxy).dnsProxyActive)
        val writtenConfig = requireNotNull(context.readConfig())
        assertFalse(writtenConfig.contains("\"fakedns\""))
        assertFalse(writtenConfig.contains("\"mxray-dns-in\""))
        assertFalse(writtenConfig.contains("\"routeOnly\""))
    }

    @Test
    fun `live Xray routing update applies IP rule without restart while FakeDNS keeps AsIs strategy`() = runTest {
        val dnsProxy = FakeRootDnsProxy(allocatedPort = 53_530, startedPid = 888)
        val context = ConnectionManagerTest.createDnsProxyTestContext(dnsProxy)
        val initialSettings = ConnectionManagerTest.runtimeSettings().copy(
            rootConnectionBackend = RootConnectionBackend.Tproxy,
            sniffingMode = SniffingMode.FakeDns,
            routingDomainStrategy = "IPIfNonMatch",
            routingRules = emptyList(),
        )
        context.manager.connect(ConnectionManagerTest.server(), initialSettings)
        val connected = context.stateCoordinator.state.value as ConnectionState.Connected
        assertTrue(requireNotNull(context.readConfig()).contains("\"domainStrategy\":\"AsIs\""))

        val updatedSettings = initialSettings.copy(
            routingRules = listOf(
                RoutingRule(
                    id = "ru-ip",
                    name = "RU IPs",
                    ips = listOf("geoip:ru"),
                    outboundTag = "direct",
                    enabled = true,
                ),
            ),
        )
        assertTrue(context.manager.applyXrayRoutingChanges(connected, updatedSettings))
        assertEquals(1, context.routingUpdateCalls())
        assertTrue(requireNotNull(context.readConfig()).contains("\"domainStrategy\":\"AsIs\""))
    }

    private class FakeRootDnsProxy(
        private val accessAllowed: Boolean = true,
        private val allocatedPort: Int? = 53_530,
        private val startedPid: Int = 888,
    ) : RootDnsProxyController {
        val startedPolicies = mutableListOf<RootDnsProxyPolicy>()
        val updatedPolicies = mutableListOf<Pair<Int, RootDnsProxyPolicy>>()
        var healthy = true

        override suspend fun ensureAccess(): Boolean = accessAllowed
        override suspend fun allocatePort(excludedPorts: Set<Int>): Int? = allocatedPort?.takeIf { it !in excludedPorts }
        override suspend fun start(policy: RootDnsProxyPolicy): Int {
            startedPolicies += policy
            return startedPid
        }
        override suspend fun updatePolicy(pid: Int, policy: RootDnsProxyPolicy): Boolean {
            updatedPolicies += pid to policy
            return true
        }
        override suspend fun isHealthy(pid: Int): Boolean = healthy
        override suspend fun stop(pid: Int?): Boolean = true
    }
}
