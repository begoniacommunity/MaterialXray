package com.material.xray.core.connection

import com.material.xray.core.connection.routing.Cidr
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootlessVpnNetworkPlanTest {

    @Test
    fun `IPv6 disabled with LAN bypass off keeps rootless VPN IPv4-only and fail-closed`() {
        val plan = planRootlessVpnNetwork(allowIpv6 = false, bypassLan = false, supportsExcludeRoutes = true)

        assertEquals(
            listOf(VpnNetworkPrefix(address = "10.10.14.1", prefixLength = 30)),
            plan.addresses,
        )
        assertEquals(
            listOf(VpnNetworkPrefix(address = "0.0.0.0", prefixLength = 0)),
            plan.routes,
        )
        assertEquals(emptyList<VpnNetworkPrefix>(), plan.excludedRoutes)
        assertEquals(listOf("10.10.14.2"), plan.dnsServers)
        assertEquals("10.10.14.2", plan.syntheticDnsAddress)
    }

    @Test
    fun `IPv6 enabled with LAN bypass off assigns an address and captures the default IPv6 route`() {
        val plan = planRootlessVpnNetwork(allowIpv6 = true, bypassLan = false, supportsExcludeRoutes = false)

        assertEquals(
            listOf(
                VpnNetworkPrefix(address = "10.10.14.1", prefixLength = 30),
                VpnNetworkPrefix(address = "fd10:10:14::1", prefixLength = 64),
            ),
            plan.addresses,
        )
        assertEquals(
            listOf(
                VpnNetworkPrefix(address = "0.0.0.0", prefixLength = 0),
                VpnNetworkPrefix(address = "::", prefixLength = 0),
            ),
            plan.routes,
        )
        assertEquals(emptyList<VpnNetworkPrefix>(), plan.excludedRoutes)
    }

    @Test
    fun `API 33+ with LAN bypass excludes IPv4 LAN routes while keeping synthetic DNS in tunnel`() {
        val plan = planRootlessVpnNetwork(allowIpv6 = false, bypassLan = true, supportsExcludeRoutes = true)

        assertEquals(
            listOf(
                VpnNetworkPrefix(address = "0.0.0.0", prefixLength = 0),
                VpnNetworkPrefix(address = "10.10.14.2", prefixLength = 32),
            ),
            plan.routes,
        )
        assertEquals(
            listOf(
                VpnNetworkPrefix(address = "10.0.0.0", prefixLength = 8),
                VpnNetworkPrefix(address = "100.64.0.0", prefixLength = 10),
                VpnNetworkPrefix(address = "169.254.0.0", prefixLength = 16),
                VpnNetworkPrefix(address = "172.16.0.0", prefixLength = 12),
                VpnNetworkPrefix(address = "192.168.0.0", prefixLength = 16),
                VpnNetworkPrefix(address = "224.0.0.0", prefixLength = 4),
                VpnNetworkPrefix(address = "240.0.0.0", prefixLength = 4),
            ),
            plan.excludedRoutes,
        )
        assertNoLoopbackPrefixes(plan)
    }

    @Test
    fun `API 33+ with IPv6 and LAN bypass also excludes IPv6 LAN routes`() {
        val plan = planRootlessVpnNetwork(allowIpv6 = true, bypassLan = true, supportsExcludeRoutes = true)

        assertEquals(
            listOf(
                VpnNetworkPrefix(address = "0.0.0.0", prefixLength = 0),
                VpnNetworkPrefix(address = "10.10.14.2", prefixLength = 32),
                VpnNetworkPrefix(address = "::", prefixLength = 0),
            ),
            plan.routes,
        )
        assertEquals(
            listOf(
                VpnNetworkPrefix(address = "10.0.0.0", prefixLength = 8),
                VpnNetworkPrefix(address = "100.64.0.0", prefixLength = 10),
                VpnNetworkPrefix(address = "169.254.0.0", prefixLength = 16),
                VpnNetworkPrefix(address = "172.16.0.0", prefixLength = 12),
                VpnNetworkPrefix(address = "192.168.0.0", prefixLength = 16),
                VpnNetworkPrefix(address = "224.0.0.0", prefixLength = 4),
                VpnNetworkPrefix(address = "240.0.0.0", prefixLength = 4),
                VpnNetworkPrefix(address = "fc00::", prefixLength = 7),
                VpnNetworkPrefix(address = "fe80::", prefixLength = 10),
                VpnNetworkPrefix(address = "ff00::", prefixLength = 8),
            ),
            plan.excludedRoutes,
        )
        assertNoLoopbackPrefixes(plan)
    }

    @Test
    fun `pre-API 33 with LAN bypass splits IPv4 routes around LAN while keeping synthetic DNS`() {
        val plan = planRootlessVpnNetwork(allowIpv6 = false, bypassLan = true, supportsExcludeRoutes = false)

        assertEquals(emptyList<VpnNetworkPrefix>(), plan.excludedRoutes)
        assertNoLoopbackPrefixes(plan)
        assertNoOverlappingRoutes(plan.routes)

        val cidrs = plan.routes.map(::toCidr)
        assertTrue(cidrs.none(Cidr::isIpv6))

        listOf(
            "1.1.1.1",
            "8.8.8.8",
            "9.255.255.255",
            "10.10.14.2",
            "11.0.0.1",
            "100.63.255.255",
            "100.128.0.1",
            "169.253.255.255",
            "169.255.0.1",
            "172.15.255.255",
            "172.32.0.1",
            "192.167.255.255",
            "192.169.0.1",
            "223.255.255.255",
        ).forEach { ip ->
            assertTrue("Expected $ip to be routed through VPN", cidrs.matchesIpv4(ip))
        }

        listOf(
            "10.0.0.1",
            "10.10.14.1",
            "10.10.14.3",
            "10.255.255.254",
            "100.64.0.1",
            "100.127.255.254",
            "169.254.1.1",
            "172.16.0.1",
            "172.31.255.254",
            "192.168.1.112",
            "224.0.0.251",
            "239.255.255.250",
            "255.255.255.255",
        ).forEach { ip ->
            assertFalse("Expected $ip to bypass VPN", cidrs.matchesIpv4(ip))
        }
    }

    @Test
    fun `pre-API 33 with IPv6 and LAN bypass splits IPv6 routes around local ranges`() {
        val plan = planRootlessVpnNetwork(allowIpv6 = true, bypassLan = true, supportsExcludeRoutes = false)

        assertEquals(emptyList<VpnNetworkPrefix>(), plan.excludedRoutes)
        assertNoLoopbackPrefixes(plan)
        assertNoOverlappingRoutes(plan.routes)

        val ipv6Cidrs = plan.routes.map(::toCidr).filter(Cidr::isIpv6)
        assertTrue(ipv6Cidrs.isNotEmpty())

        listOf(
            "2001:4860:4860::8888",
            "2606:4700:4700::1111",
            "fbff:ffff::1",
            "fe00::1",
            "fec0::1",
        ).forEach { ip ->
            assertTrue("Expected $ip to be routed through VPN", ipv6Cidrs.matchesIpv6(ip))
        }

        listOf(
            "fc00::1",
            "fd10:10:14::1",
            "fe80::1",
            "ff02::fb",
        ).forEach { ip ->
            assertFalse("Expected $ip to bypass VPN", ipv6Cidrs.matchesIpv6(ip))
        }
    }

    @Test
    fun `FakeDNS pools are carved out of LAN exclusions on both API 33+ and pre-API 33`() {
        val pools = listOf("100.64.0.0/16", "fc00::/18")
        val api33 = planRootlessVpnNetwork(
            allowIpv6 = true,
            bypassLan = true,
            supportsExcludeRoutes = true,
            fakeDnsPools = pools,
        )
        val excludedCidrs = api33.excludedRoutes.map(::toCidr)
        assertFalse("FakeDNS IPv4 pool must not be excluded", excludedCidrs.matchesIpv4("100.64.1.2"))
        assertTrue("Non-overlapping CGNAT remains excluded", excludedCidrs.matchesIpv4("100.65.1.2"))
        assertFalse("FakeDNS IPv6 pool must not be excluded", excludedCidrs.matchesIpv6("fc00::42"))
        assertTrue("Non-overlapping ULA remains excluded", excludedCidrs.matchesIpv6("fd10:10:14::1"))
        assertNoLoopbackPrefixes(api33)

        val preApi33 = planRootlessVpnNetwork(
            allowIpv6 = true,
            bypassLan = true,
            supportsExcludeRoutes = false,
            fakeDnsPools = pools,
        )
        val routedCidrs = preApi33.routes.map(::toCidr)
        assertTrue("FakeDNS IPv4 pool must be routed into VPN", routedCidrs.matchesIpv4("100.64.1.2"))
        assertFalse("Non-overlapping CGNAT stays bypassed", routedCidrs.matchesIpv4("100.65.1.2"))
        assertTrue("FakeDNS IPv6 pool must be routed into VPN", routedCidrs.matchesIpv6("fc00::42"))
        assertFalse("Non-overlapping ULA stays bypassed", routedCidrs.matchesIpv6("fd10:10:14::1"))
        assertNoLoopbackPrefixes(preApi33)
        assertNoOverlappingRoutes(preApi33.routes)
    }

    private fun assertNoLoopbackPrefixes(plan: RootlessVpnNetworkPlan) {
        (plan.routes + plan.excludedRoutes).forEach { prefix ->
            assertFalse(
                "VpnService.Builder rejects loopback prefix ${prefix.address}/${prefix.prefixLength}",
                InetAddress.getByName(prefix.address).isLoopbackAddress,
            )
        }
    }

    private fun assertNoOverlappingRoutes(routes: List<VpnNetworkPrefix>) {
        val cidrs = routes.map(::toCidr)
        for (i in cidrs.indices) {
            for (j in i + 1 until cidrs.size) {
                assertFalse("Routes ${cidrs[i]} and ${cidrs[j]} overlap", cidrs[i].contains(cidrs[j]) || cidrs[j].contains(cidrs[i]))
            }
        }
    }

    private fun toCidr(prefix: VpnNetworkPrefix): Cidr = requireNotNull(Cidr.parse("${prefix.address}/${prefix.prefixLength}"))

    private fun List<Cidr>.matchesIpv4(address: String): Boolean {
        val host = requireNotNull(Cidr.parse("$address/32"))
        return any { it.contains(host) }
    }

    private fun List<Cidr>.matchesIpv6(address: String): Boolean {
        val host = requireNotNull(Cidr.parse("$address/128"))
        return any { it.contains(host) }
    }
}
