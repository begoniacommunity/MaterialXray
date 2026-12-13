package com.material.xray.core.xray

import com.material.xray.core.model.LocalProxySettings
import com.material.xray.core.model.Protocol
import com.material.xray.core.model.RoutingRule
import com.material.xray.core.model.ServerConfig
import com.material.xray.core.model.SniffingMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FakeDnsConfigTest {

    private val generator = ConfigGenerator()

    private val server = ServerConfig(
        protocol = Protocol.VLESS,
        name = "Test",
        address = "1.2.3.4",
        port = 443,
        password = "test-uuid",
        transport = ServerConfig.Transport(type = "tcp"),
        security = ServerConfig.Security(type = "none"),
        extra = mapOf("encryption" to "none"),
    )

    @Test
    fun `FakeDns mode emits fakedns pools, dns server entry, and destOverride without routeOnly`() {
        val ipv4Only = Json.parseToJsonElement(
            generator.generate(
                server = server,
                allowIpv6 = false,
                sniffingMode = SniffingMode.FakeDns,
                fakeDnsIpv4Pool = "100.64.0.0/24",
                fakeDnsIpv6Pool = "fd00:f000::/48",
                otherVpnDns = OtherVpnDns(
                    netId = 100,
                    servers = listOf("100.100.100.100"),
                    domains = listOf("ts.net"),
                ),
            ),
        ).jsonObject

        val ipv4Pools = ipv4Only.getValue("fakedns").jsonArray
        assertEquals(1, ipv4Pools.size)
        assertEquals("100.64.0.0/24", ipv4Pools[0].jsonObject.getValue("ipPool").jsonPrimitive.content)
        assertEquals(255, ipv4Pools[0].jsonObject.getValue("poolSize").jsonPrimitive.int)

        val dnsServers = ipv4Only.getValue("dns").jsonObject.getValue("servers").jsonArray
        assertEquals("other-vpn-dns", dnsServers[0].jsonObject.getValue("tag").jsonPrimitive.content)
        assertEquals("fakedns", (dnsServers[1] as JsonPrimitive).content)
        assertTrue(dnsServers.any { it is JsonObject && it["tag"]?.jsonPrimitive?.content == "domestic-dns" })

        val sniffing = ipv4Only.getValue("inbounds").jsonArray.single().jsonObject.getValue("sniffing").jsonObject
        assertTrue(sniffing.getValue("enabled").jsonPrimitive.boolean)
        assertFalse("routeOnly" in sniffing)
        assertEquals(
            listOf("http", "tls", "quic", "fakedns"),
            sniffing.getValue("destOverride").jsonArray.map { it.jsonPrimitive.content },
        )

        val dualStack = Json.parseToJsonElement(
            generator.generate(
                server = server,
                allowIpv6 = true,
                sniffingMode = SniffingMode.FakeDns,
                fakeDnsIpv4Pool = "198.18.0.0/15",
                fakeDnsIpv6Pool = "fc00::/18",
            ),
        ).jsonObject
        val dualPools = dualStack.getValue("fakedns").jsonArray
        assertEquals(2, dualPools.size)
        assertEquals("198.18.0.0/15", dualPools[0].jsonObject.getValue("ipPool").jsonPrimitive.content)
        assertEquals(65_535, dualPools[0].jsonObject.getValue("poolSize").jsonPrimitive.int)
        assertEquals("fc00::/18", dualPools[1].jsonObject.getValue("ipPool").jsonPrimitive.content)
        assertEquals(65_535, dualPools[1].jsonObject.getValue("poolSize").jsonPrimitive.int)
    }

    @Test
    fun `Override and RouteOnly modes omit fakedns and set routeOnly only for RouteOnly`() {
        val overrideConfig = Json.parseToJsonElement(
            generator.generate(server = server, sniffingMode = SniffingMode.Override),
        ).jsonObject
        assertNull(overrideConfig["fakedns"])
        val overrideSniffing = overrideConfig.getValue("inbounds").jsonArray.single().jsonObject.getValue("sniffing").jsonObject
        assertFalse("routeOnly" in overrideSniffing)
        assertEquals(
            listOf("http", "tls", "quic"),
            overrideSniffing.getValue("destOverride").jsonArray.map { it.jsonPrimitive.content },
        )

        val routeOnlyConfig = Json.parseToJsonElement(
            generator.generate(server = server, sniffingMode = SniffingMode.RouteOnly),
        ).jsonObject
        assertNull(routeOnlyConfig["fakedns"])
        val routeOnlySniffing = routeOnlyConfig.getValue("inbounds").jsonArray.single().jsonObject.getValue("sniffing").jsonObject
        assertTrue(routeOnlySniffing.getValue("routeOnly").jsonPrimitive.boolean)
        assertEquals(
            listOf("http", "tls", "quic"),
            routeOnlySniffing.getValue("destOverride").jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun `FakeDns switches IPIfNonMatch to AsIs unless an enabled non-LAN IP rule exists`() {
        val domainOnlyRules = listOf(
            RoutingRule(
                id = "ads",
                name = "Ads",
                domains = listOf("geosite:category-ads-all"),
                outboundTag = "block",
                enabled = true,
            ),
            RoutingRule(
                id = "disabled-ip",
                name = "Disabled RU",
                ips = listOf("geoip:ru"),
                outboundTag = "direct",
                enabled = false,
            ),
            RoutingRule(
                id = "private-ip",
                name = "Private",
                ips = listOf("geoip:private"),
                outboundTag = "direct",
                enabled = true,
            ),
        )
        val downgraded = Json.parseToJsonElement(
            generator.generate(
                server = server,
                bypassLan = true,
                routingRules = domainOnlyRules,
                routingDomainStrategy = "IPIfNonMatch",
                sniffingMode = SniffingMode.FakeDns,
            ),
        ).jsonObject
        assertEquals("AsIs", downgraded.getValue("routing").jsonObject.getValue("domainStrategy").jsonPrimitive.content)

        val withIpRule = Json.parseToJsonElement(
            generator.generate(
                server = server,
                bypassLan = true,
                routingRules = domainOnlyRules + RoutingRule(
                    id = "ru-ip",
                    name = "RU",
                    ips = listOf("geoip:ru"),
                    outboundTag = "direct",
                    enabled = true,
                ),
                routingDomainStrategy = "IPIfNonMatch",
                sniffingMode = SniffingMode.FakeDns,
            ),
        ).jsonObject
        assertEquals("IPIfNonMatch", withIpRule.getValue("routing").jsonObject.getValue("domainStrategy").jsonPrimitive.content)

        val ipOnDemand = Json.parseToJsonElement(
            generator.generate(
                server = server,
                routingRules = domainOnlyRules,
                routingDomainStrategy = "IPOnDemand",
                sniffingMode = SniffingMode.FakeDns,
            ),
        ).jsonObject
        assertEquals("IPOnDemand", ipOnDemand.getValue("routing").jsonObject.getValue("domainStrategy").jsonPrimitive.content)
    }

    @Test
    fun `raw config FakeDns respects preferProfileDns and raw IP rules`() {
        val rawWithProfileDns = server.copy(
            rawConfigJson = """
                {
                  "dns": {"servers": ["9.9.9.9"]},
                  "outbounds": [{"tag": "proxy", "protocol": "vless", "settings": {}}],
                  "routing": {"domainStrategy": "IPIfNonMatch", "rules": []}
                }
            """.trimIndent(),
        )
        val profileDnsConfig = Json.parseToJsonElement(
            generator.generate(rawWithProfileDns, preferProfileDns = true, sniffingMode = SniffingMode.FakeDns),
        ).jsonObject
        assertNull(profileDnsConfig["fakedns"])
        val profileSniffing = profileDnsConfig.getValue("inbounds").jsonArray.single().jsonObject.getValue("sniffing").jsonObject
        assertTrue(profileSniffing.getValue("routeOnly").jsonPrimitive.boolean)
        assertEquals(listOf("http", "tls", "quic"), profileSniffing.getValue("destOverride").jsonArray.map { it.jsonPrimitive.content })
        assertEquals("IPIfNonMatch", profileDnsConfig.getValue("routing").jsonObject.getValue("domainStrategy").jsonPrimitive.content)

        val rawWithoutIpRules = server.copy(
            rawConfigJson = """
                {
                  "outbounds": [{"tag": "proxy", "protocol": "vless", "settings": {}}],
                  "routing": {
                    "domainStrategy": "IPIfNonMatch",
                    "rules": [{"type": "field", "ip": ["geoip:private"], "outboundTag": "direct"}]
                  }
                }
            """.trimIndent(),
        )
        val rawDowngraded = Json.parseToJsonElement(
            generator.generate(rawWithoutIpRules, sniffingMode = SniffingMode.FakeDns),
        ).jsonObject
        assertNotNull(rawDowngraded["fakedns"])
        assertEquals("AsIs", rawDowngraded.getValue("routing").jsonObject.getValue("domainStrategy").jsonPrimitive.content)

        val rawWithIpRule = server.copy(
            rawConfigJson = """
                {
                  "outbounds": [{"tag": "proxy", "protocol": "vless", "settings": {}}],
                  "routing": {
                    "domainStrategy": "IPIfNonMatch",
                    "rules": [{"type": "field", "ip": ["geoip:ru"], "outboundTag": "direct"}]
                  }
                }
            """.trimIndent(),
        )
        val rawPreserved = Json.parseToJsonElement(
            generator.generate(rawWithIpRule, sniffingMode = SniffingMode.FakeDns),
        ).jsonObject
        assertEquals("IPIfNonMatch", rawPreserved.getValue("routing").jsonObject.getValue("domainStrategy").jsonPrimitive.content)
    }

    @Test
    fun `local proxy without tunnel inbound downgrades FakeDns to Override`() {
        val proxy = LocalProxySettings(port = 10808, username = "u", password = "p", allowLan = false)
        val config = Json.parseToJsonElement(
            generator.generate(
                server = server,
                inbounds = listOf(XrayInbound.Mixed(proxy)),
                sniffingMode = SniffingMode.FakeDns,
            ),
        ).jsonObject
        assertNull(config["fakedns"])
        val sniffing = config.getValue("inbounds").jsonArray.single().jsonObject.getValue("sniffing").jsonObject
        assertFalse("routeOnly" in sniffing)
        assertEquals(listOf("http", "tls", "quic"), sniffing.getValue("destOverride").jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `DnsProxy inbound listens on loopback UDP and routes directly to dns-out`() {
        val inbounds = listOf(
            XrayInbound.Tproxy(48_321, "tproxy-in-default", allowIpv6 = false),
            XrayInbound.DnsProxy(port = 53_530),
        )
        val config = Json.parseToJsonElement(
            generator.generate(server = server, inbounds = inbounds, sniffingMode = SniffingMode.FakeDns),
        ).jsonObject

        val dnsIn = config.getValue("inbounds").jsonArray.single {
            it.jsonObject["tag"]?.jsonPrimitive?.content == XRAY_DNS_PROXY_INBOUND_TAG
        }.jsonObject
        assertEquals("127.0.0.1", dnsIn.getValue("listen").jsonPrimitive.content)
        assertEquals(53_530, dnsIn.getValue("port").jsonPrimitive.int)
        assertEquals("tunnel", dnsIn.getValue("protocol").jsonPrimitive.content)
        assertEquals("udp", dnsIn.getValue("settings").jsonObject.getValue("allowedNetwork").jsonPrimitive.content)
        assertFalse("sniffing" in dnsIn)

        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val firstRule = rules.first()
        assertEquals(listOf(XRAY_DNS_PROXY_INBOUND_TAG), firstRule.getValue("inboundTag").jsonArray.map { it.jsonPrimitive.content })
        assertEquals("dns-out", firstRule.getValue("outboundTag").jsonPrimitive.content)

        val port53Rule = rules.first { it["port"]?.jsonPrimitive?.content == "53" }
        assertEquals(listOf("tproxy-in-default"), port53Rule.getValue("inboundTag").jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `applyRuntimeIdentity preserves FakeDns sniffing only when fakedns is configured`() {
        val withFakeDns = """{"fakedns":[{"ipPool":"198.18.0.0/15","poolSize":65535}],"outbounds":[]}"""
        val patchedWith = Json.parseToJsonElement(
            requireNotNull(generator.applyRuntimeIdentity(withFakeDns, "xray0", sniffingMode = SniffingMode.RouteOnly)),
        ).jsonObject
        val withDest = patchedWith.getValue("inbounds").jsonArray.single().jsonObject
            .getValue("sniffing").jsonObject.getValue("destOverride").jsonArray.map { it.jsonPrimitive.content }
        assertTrue("fakedns" in withDest)

        val withoutFakeDns = """{"outbounds":[]}"""
        val patchedWithout = Json.parseToJsonElement(
            requireNotNull(generator.applyRuntimeIdentity(withoutFakeDns, "xray0", sniffingMode = SniffingMode.FakeDns)),
        ).jsonObject
        val withoutSniffing = patchedWithout.getValue("inbounds").jsonArray.single().jsonObject
            .getValue("sniffing").jsonObject
        assertTrue(withoutSniffing.getValue("routeOnly").jsonPrimitive.boolean)
        assertFalse("fakedns" in withoutSniffing.getValue("destOverride").jsonArray.map { it.jsonPrimitive.content })
    }
}
