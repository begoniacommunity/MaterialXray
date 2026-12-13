package com.material.xray.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FakeDnsSettingsTest {
    @Test
    fun `accepts default and custom valid pools and masks host bits`() {
        assertTrue(FakeDnsSettings.isValidIpv4Pool(FakeDnsSettings.DEFAULT_IPV4_POOL))
        assertTrue(FakeDnsSettings.isValidIpv6Pool(FakeDnsSettings.DEFAULT_IPV6_POOL))
        assertEquals("198.18.0.0/15", FakeDnsSettings.parseOrNullIpv4Pool("198.18.1.5/15"))
        assertEquals("100.64.0.0/16", FakeDnsSettings.parseOrNullIpv4Pool("100.64.9.1/16"))
        assertEquals("fc00::/18", FakeDnsSettings.parseOrNullIpv6Pool("fc00::1/18"))
        assertEquals(FakeDnsSettings.DEFAULT_IPV4_POOL, FakeDnsSettings.parseOrNullIpv4Pool("   "))
        assertEquals(FakeDnsSettings.DEFAULT_IPV6_POOL, FakeDnsSettings.parseOrNullIpv6Pool(""))
    }

    @Test
    fun `rejects loopback multicast link-local TUN subnets and wrong families`() {
        assertFalse(FakeDnsSettings.isValidIpv4Pool("127.0.0.0/8"))
        assertFalse(FakeDnsSettings.isValidIpv4Pool("169.254.0.0/16"))
        assertFalse(FakeDnsSettings.isValidIpv4Pool("224.0.0.0/16"))
        assertFalse(FakeDnsSettings.isValidIpv4Pool("10.10.14.0/24"))
        assertFalse(FakeDnsSettings.isValidIpv4Pool("10.0.0.0/24"))
        assertFalse(FakeDnsSettings.isValidIpv4Pool("10.0.1.0/24"))
        assertFalse(FakeDnsSettings.isValidIpv4Pool("198.51.100.0/24"))
        assertFalse(FakeDnsSettings.isValidIpv4Pool("198.18.0.0/25"))
        assertFalse(FakeDnsSettings.isValidIpv4Pool("fc00::/18"))
        assertNull(FakeDnsSettings.parseOrNullIpv4Pool("not-a-cidr"))

        assertFalse(FakeDnsSettings.isValidIpv6Pool("::1/128"))
        assertFalse(FakeDnsSettings.isValidIpv6Pool("::ffff:0:0/96"))
        assertFalse(FakeDnsSettings.isValidIpv6Pool("fe80::/16"))
        assertFalse(FakeDnsSettings.isValidIpv6Pool("ff00::/16"))
        assertFalse(FakeDnsSettings.isValidIpv6Pool("fd10:10:14::/64"))
        assertFalse(FakeDnsSettings.isValidIpv6Pool("fd10:10:14:1::/64"))
        assertFalse(FakeDnsSettings.isValidIpv6Pool("2001:db8::/32"))
        assertFalse(FakeDnsSettings.isValidIpv6Pool("fc00::/120"))
        assertFalse(FakeDnsSettings.isValidIpv6Pool("198.18.0.0/15"))
        assertNull(FakeDnsSettings.parseOrNullIpv6Pool("fc00::"))
    }

    @Test
    fun `parses sniffing modes with Override default`() {
        assertEquals(SniffingMode.Override, SniffingMode.fromValue(null))
        assertEquals(SniffingMode.Override, SniffingMode.fromValue("unknown"))
        assertEquals(SniffingMode.FakeDns, SniffingMode.fromValue("fakedns"))
        assertEquals(SniffingMode.Override, SniffingMode.fromValue("override"))
        assertEquals(SniffingMode.RouteOnly, SniffingMode.fromValue("route_only"))
    }

    @Test
    fun `clamps FakeDNS pool size below subnet capacity`() {
        assertEquals(65_535, FakeDnsSettings.poolSizeFor("198.18.0.0/15"))
        assertEquals(65_535, FakeDnsSettings.poolSizeFor("100.64.0.0/16"))
        assertEquals(32_767, FakeDnsSettings.poolSizeFor("100.64.0.0/17"))
        assertEquals(255, FakeDnsSettings.poolSizeFor("100.64.0.0/24"))
        assertEquals(65_535, FakeDnsSettings.poolSizeFor("fc00::/18"))
        assertEquals(65_535, FakeDnsSettings.poolSizeFor("fd00:f000::/112"))
    }
}
