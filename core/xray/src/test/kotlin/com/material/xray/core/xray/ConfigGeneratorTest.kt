package com.material.xray.core.xray

import com.material.xray.core.model.LocalProxySettings
import com.material.xray.core.model.ProfileRoutingOverride
import com.material.xray.core.model.Protocol
import com.material.xray.core.model.RoutingRule
import com.material.xray.core.model.RoutingRuleCatalog
import com.material.xray.core.model.RoutingRulePreset
import com.material.xray.core.model.ServerConfig
import com.material.xray.core.model.XrayLogLevel
import com.material.xray.core.model.XrayOutbound
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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

class ConfigGeneratorTest {

    private val generator = ConfigGenerator()

    private val vlessReality = ServerConfig(
        protocol = Protocol.VLESS,
        name = "Test",
        address = "1.2.3.4",
        port = 443,
        password = "test-uuid",
        transport = ServerConfig.Transport(type = "tcp"),
        security = ServerConfig.Security(
            type = "reality",
            sni = "example.com",
            fingerprint = "chrome",
            publicKey = "testpbk",
        ),
        extra = mapOf("flow" to "xtls-rprx-vision", "encryption" to "none"),
    )

    @Test
    fun `profile DNS preference applies only to raw profiles with a DNS object`() {
        val rawBase = """"outbounds":[{"tag":"proxy","protocol":"vless","settings":{}}]"""
        for (dns in listOf("{}", """{"servers":["9.9.9.9"]}""")) {
            val rawServer = vlessReality.copy(rawConfigJson = "{$rawBase,\"dns\":$dns}")
            val config = Json.parseToJsonElement(generator.generate(rawServer, preferProfileDns = true)).jsonObject
            assertEquals(Json.parseToJsonElement(dns), config.getValue("dns"))
            val defaultConfig = Json.parseToJsonElement(generator.generate(rawServer)).jsonObject
            assertEquals("default-dns", defaultConfig.getValue("dns").jsonObject.getValue("tag").jsonPrimitive.content)
        }
        for (dnsField in listOf("", ",\"dns\":null", ",\"dns\":[]", ",\"dns\":\"invalid\"")) {
            val rawServer = vlessReality.copy(rawConfigJson = "{$rawBase$dnsField}")
            assertEquals(generator.generate(rawServer), generator.generate(rawServer, preferProfileDns = true))
        }
        assertEquals(generator.generate(vlessReality), generator.generate(vlessReality, preferProfileDns = true))
    }

    @Test
    fun `subscription DNS directive overrides the profile DNS preference`() {
        val rawServer = vlessReality.copy(
            rawConfigJson = """{"dns":{"servers":["9.9.9.9"]},"outbounds":[{"tag":"proxy","protocol":"vless","settings":{}}]}""",
        )
        fun dnsTag(server: ServerConfig, preferProfileDns: Boolean) = Json.parseToJsonElement(generator.generate(server, preferProfileDns = preferProfileDns))
            .jsonObject.getValue("dns").jsonObject["tag"]?.jsonPrimitive?.content

        for (preferProfileDns in listOf(false, true)) {
            assertNull(dnsTag(rawServer.copy(subscriptionUseProfileDns = true), preferProfileDns))
            assertEquals("default-dns", dnsTag(rawServer.copy(subscriptionUseProfileDns = false), preferProfileDns))
        }
        assertTrue(generator.usesProfileDns(rawServer.copy(subscriptionUseProfileDns = true), preferProfileDns = false))
        assertFalse(generator.usesProfileDns(rawServer.copy(subscriptionUseProfileDns = false), preferProfileDns = true))
        assertTrue(generator.usesProfileDns(rawServer, preferProfileDns = true))
    }

    @Test
    fun `profile DNS interception uses the supplied TPROXY inbounds`() {
        val rawServer = vlessReality.copy(
            rawConfigJson = """
                {"dns":{"servers":["9.9.9.9"]},"outbounds":[{"tag":"proxy","protocol":"vless","settings":{}}]}
            """.trimIndent(),
        )
        val config = Json.parseToJsonElement(
            generator.generate(
                rawServer,
                preferProfileDns = true,
                inbounds = listOf(XrayInbound.Tproxy(48_321, "tproxy-in-default", allowIpv6 = false)),
            ),
        ).jsonObject
        val rules = config.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        assertEquals("53", rules.first().getValue("port").jsonPrimitive.content)
        assertEquals("dns-out", rules.first().getValue("outboundTag").jsonPrimitive.content)
        assertTrue(rules.all { it.getValue("inboundTag").jsonArray.single().jsonPrimitive.content == "tproxy-in-default" })
        assertEquals(
            "dns",
            config.getValue("outbounds").jsonArray.single {
                it.jsonObject["tag"]?.jsonPrimitive?.content == "dns-out"
            }.jsonObject.getValue("protocol").jsonPrimitive.content,
        )
    }

    @Test
    fun `local proxy is a password-protected mixed inbound that shares the traffic rules`() {
        val proxy = LocalProxySettings(port = 10808, username = "user1234", password = "pass5678", allowLan = false)
        val json = Json.parseToJsonElement(
            generator.generate(
                server = vlessReality,
                inbounds = listOf(XrayInbound.Tun("tun0", TUN_INBOUND_TAG), XrayInbound.Mixed(proxy)),
            ),
        ).jsonObject

        val mixed = json.getValue("inbounds").jsonArray.single { it.jsonObject["tag"]?.jsonPrimitive?.content == XRAY_LOCAL_PROXY_INBOUND_TAG }.jsonObject
        assertEquals("mixed", mixed.getValue("protocol").jsonPrimitive.content)
        assertEquals("127.0.0.1", mixed.getValue("listen").jsonPrimitive.content)
        val settings = mixed.getValue("settings").jsonObject
        assertEquals("password", settings.getValue("auth").jsonPrimitive.content)
        val account = settings.getValue("accounts").jsonArray.single().jsonObject
        assertEquals("user1234", account.getValue("user").jsonPrimitive.content)
        assertEquals("pass5678", account.getValue("pass").jsonPrimitive.content)
        assertTrue(settings.getValue("udp").jsonPrimitive.content.toBoolean())
        // The DNS interception rule covers every traffic inbound, so the proxy's port 53 traffic is answered too.
        val dnsRule = json.getValue("routing").jsonObject.getValue("rules").jsonArray.first {
            it.jsonObject["outboundTag"]?.jsonPrimitive?.content == "dns-out"
        }.jsonObject
        assertTrue(XRAY_LOCAL_PROXY_INBOUND_TAG in dnsRule.getValue("inboundTag").jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `generates TUN inbound with correct name and MTU`() {
        val config = generator.generate(vlessReality, tunName = "wlan2", fwmark = 255, tunMtu = 1400)
        val json = Json.parseToJsonElement(config).jsonObject
        val inbounds = json["inbounds"]!!.jsonArray
        val tun = inbounds.first { it.jsonObject["protocol"]?.jsonPrimitive?.content == "tun" }.jsonObject
        assertEquals(0, tun["port"]?.jsonPrimitive?.int)
        val settings = tun["settings"]!!.jsonObject
        assertEquals("wlan2", settings["name"]?.jsonPrimitive?.content)
        assertEquals(1400, settings["MTU"]?.jsonPrimitive?.int)
    }

    @Test
    fun `generates transparent inbound without a TUN interface`() {
        val config = generator.generate(
            vlessReality,
            fwmark = 255,
            inbounds = listOf(
                XrayInbound.Tproxy(
                    port = 48_321,
                    tag = "tproxy-in-default",
                    allowIpv6 = false,
                ),
            ),
        )
        val json = Json.parseToJsonElement(config).jsonObject
        val inbounds = json.getValue("inbounds").jsonArray
        val inbound = inbounds.single().jsonObject

        assertEquals("tunnel", inbound.getValue("protocol").jsonPrimitive.content)
        assertEquals("127.0.0.1", inbound.getValue("listen").jsonPrimitive.content)
        assertEquals(48_321, inbound.getValue("port").jsonPrimitive.int)
        assertTrue(inbound.getValue("settings").jsonObject.getValue("followRedirect").jsonPrimitive.boolean)
        assertEquals(
            "tproxy",
            inbound.getValue("streamSettings").jsonObject
                .getValue("sockopt").jsonObject
                .getValue("tproxy").jsonPrimitive.content,
        )
        assertTrue("mark" !in inbound.getValue("streamSettings").jsonObject.getValue("sockopt").jsonObject)
        assertTrue(inbounds.none { it.jsonObject["protocol"]?.jsonPrimitive?.content == "tun" })
        val firstRoutingRule = json.getValue("routing").jsonObject.getValue("rules").jsonArray.first().jsonObject
        assertEquals(
            listOf("tproxy-in-default"),
            firstRoutingRule.getValue("inboundTag").jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun `generates private HTTP socket without a network port`() {
        val config = generator.generate(
            vlessReality,
            inbounds = listOf(
                XrayInbound.Tun("tun0", "tun-in"),
                XrayInbound.PrivateHttp("/data/user/0/com.material.xray/files/bin/mxray-http.sock"),
            ),
        )
        val json = Json.parseToJsonElement(config).jsonObject
        val inbound = json.getValue("inbounds").jsonArray.last().jsonObject

        assertEquals("http", inbound.getValue("protocol").jsonPrimitive.content)
        assertEquals(
            "/data/user/0/com.material.xray/files/bin/mxray-http.sock,0660",
            inbound.getValue("listen").jsonPrimitive.content,
        )
        assertTrue("port" !in inbound)
        assertEquals(XRAY_APP_HTTP_INBOUND_TAG, inbound.getValue("tag").jsonPrimitive.content)
    }

    @Test
    fun `latency probe inbound is pinned to proxy ahead of every routing rule`() {
        val probe = XrayInbound.PrivateHttp("/data/mxray-probe.sock", XRAY_LATENCY_PROBE_INBOUND_TAG)
        val config = generator.generate(
            vlessReality,
            routingRules = RoutingRuleCatalog.rulesFor(RoutingRulePreset.Russia),
            inbounds = listOf(XrayInbound.Tun("tun0", "tun-in"), probe),
        )
        val json = Json.parseToJsonElement(config).jsonObject
        val rules = json.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val probeRules = rules.filter { rule ->
            rule["inboundTag"]?.jsonArray?.any { it.jsonPrimitive.content == XRAY_LATENCY_PROBE_INBOUND_TAG } == true
        }

        assertTrue(json.getValue("inbounds").jsonArray.any { it.jsonObject.getValue("tag").jsonPrimitive.content == XRAY_LATENCY_PROBE_INBOUND_TAG })
        assertEquals(listOf(rules.first()), probeRules)
        assertEquals("proxy", rules.first().getValue("outboundTag").jsonPrimitive.content)
    }

    @Test
    fun `raw config drops the latency probe inbound`() {
        val rawServer = vlessReality.copy(
            rawConfigJson = """{"outbounds": [{"tag":"proxy","protocol":"vless","settings":{}}]}""",
        )

        val config = generator.generate(
            rawServer,
            inbounds = listOf(
                XrayInbound.Tun("tun0", "tun-in"),
                XrayInbound.PrivateHttp("/data/mxray-probe.sock", XRAY_LATENCY_PROBE_INBOUND_TAG),
            ),
        )
        val inbounds = Json.parseToJsonElement(config).jsonObject.getValue("inbounds").jsonArray

        assertEquals(listOf("tun-in"), inbounds.map { it.jsonObject.getValue("tag").jsonPrimitive.content })
    }

    @Test
    fun `configures xray request buffer size`() {
        val config = generator.generate(vlessReality, xrayBufferSizeKiB = 1024)
        val json = Json.parseToJsonElement(config).jsonObject

        assertEquals(
            1024,
            json.getValue("policy").jsonObject
                .getValue("levels").jsonObject
                .getValue("0").jsonObject
                .getValue("bufferSize").jsonPrimitive.int,
        )
    }

    @Test
    fun `configures root control API on IPv4 loopback`() {
        val config = generator.generate(
            vlessReality,
            xrayApiEndpoint = XrayApiEndpoint.LoopbackTcp(48_123),
        )
        val api = Json.parseToJsonElement(config).jsonObject.getValue("api").jsonObject

        assertEquals("127.0.0.1:48123", api.getValue("listen").jsonPrimitive.content)
        assertNull(api["port"])
    }

    @Test
    fun `enables sniffing on the TUN inbound for routing`() {
        val config = generator.generate(vlessReality, tunName = "xray0", fwmark = 255)
        val json = Json.parseToJsonElement(config).jsonObject
        val tun = json["inbounds"]!!.jsonArray.first {
            it.jsonObject["protocol"]?.jsonPrimitive?.content == "tun"
        }.jsonObject
        val sniffing = tun["sniffing"]!!.jsonObject

        assertTrue(sniffing["enabled"]!!.jsonPrimitive.boolean)
        assertTrue(sniffing["routeOnly"]!!.jsonPrimitive.boolean)
        assertEquals(
            listOf("http", "tls", "quic"),
            sniffing["destOverride"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun `sets socket options on all outbounds`() {
        val config = generator.generate(vlessReality, tunName = "xray0", fwmark = 255)
        val json = Json.parseToJsonElement(config).jsonObject
        val outbounds = json["outbounds"]!!.jsonArray
        for (ob in outbounds) {
            if (ob.jsonObject["protocol"]?.jsonPrimitive?.content == "blackhole") continue
            val sockopt = ob.jsonObject["streamSettings"]?.jsonObject?.get("sockopt")?.jsonObject
            assertEquals("All outbounds must have fwmark", 255, sockopt?.get("mark")?.jsonPrimitive?.int)
            assertEquals(
                "All outbounds must resolve domains through xray DNS",
                "UseIPv4",
                sockopt?.get("domainStrategy")?.jsonPrimitive?.content,
            )
        }
    }

    @Test
    fun `uses error as the default xray log level`() {
        val config = generator.generate(vlessReality)
        val json = Json.parseToJsonElement(config).jsonObject

        assertEquals("none", json["log"]!!.jsonObject["access"]!!.jsonPrimitive.content)
        assertEquals("error", json["log"]!!.jsonObject["loglevel"]!!.jsonPrimitive.content)
    }

    @Test
    fun `uses the configured xray log level`() {
        val config = generator.generate(vlessReality, logLevel = XrayLogLevel.Debug)
        val json = Json.parseToJsonElement(config).jsonObject

        assertEquals("debug", json["log"]!!.jsonObject["loglevel"]!!.jsonPrimitive.content)
    }

    @Test
    fun `uses proxy as default outbound`() {
        val config = generator.generate(vlessReality)
        val json = Json.parseToJsonElement(config).jsonObject
        val firstOutbound = json["outbounds"]!!.jsonArray.first().jsonObject

        assertEquals("proxy", firstOutbound["tag"]?.jsonPrimitive?.content)
    }

    @Test
    fun `puts configured default outbound first`() {
        val config = generator.generate(vlessReality, defaultOutbound = XrayOutbound.Direct)
        val json = Json.parseToJsonElement(config).jsonObject
        val outboundTags = json["outbounds"]!!.jsonArray.map { it.jsonObject["tag"]?.jsonPrimitive?.content }

        assertEquals("direct", outboundTags.first())
        assertTrue("Proxy outbound must remain available for routing rules", "proxy" in outboundTags)
    }

    @Test
    fun `routing profile fallback overrides configured default outbound`() {
        val config = generator.generate(
            vlessReality,
            defaultOutbound = XrayOutbound.Direct,
            routingFallbackOutbound = XrayOutbound.Proxy,
        )
        val firstOutbound = Json.parseToJsonElement(config).jsonObject
            .getValue("outbounds").jsonArray
            .first().jsonObject

        assertEquals("proxy", firstOutbound.getValue("tag").jsonPrimitive.content)
    }

    @Test
    fun `routing profile fallback applies to raw configs`() {
        val rawServer = vlessReality.copy(
            rawConfigJson = """
                {
                  "outbounds": [
                    {"tag":"proxy","protocol":"vless","settings":{}}
                  ]
                }
            """.trimIndent(),
        )
        val config = generator.generate(
            rawServer,
            defaultOutbound = XrayOutbound.Proxy,
            routingFallbackOutbound = XrayOutbound.Direct,
        )
        val firstOutbound = Json.parseToJsonElement(config).jsonObject
            .getValue("outbounds").jsonArray
            .first().jsonObject

        assertEquals("direct", firstOutbound.getValue("tag").jsonPrimitive.content)
    }

    @Test
    fun `profile routing override removes its provider rule before injection`() {
        val originalRule = """{"type":"field","domain":["disabled.example"],"outboundTag":"proxy"}"""
        val rawServer = vlessReality.copy(
            rawConfigJson = """
                {
                  "outbounds": [{"tag":"proxy","protocol":"vless","settings":{}}],
                  "routing": {"rules": [$originalRule]}
                }
            """.trimIndent(),
            profileRoutingOverrides = listOf(
                ProfileRoutingOverride(
                    originalRuleJson = originalRule,
                    originalIndex = 0,
                    enabled = false,
                ),
            ),
        )

        val rules = Json.parseToJsonElement(generator.generate(rawServer)).jsonObject
            .getValue("routing").jsonObject
            .getValue("rules").jsonArray

        assertTrue(
            rules.none { rule ->
                rule.jsonObject["domain"]?.jsonArray?.any {
                    it.jsonPrimitive.content == "disabled.example"
                } == true
            },
        )
    }

    @Test
    fun `raw config receives transparent inbounds in TPROXY mode`() {
        val rawServer = vlessReality.copy(
            rawConfigJson = """
                {
                  "inbounds": [{"tag":"provider-in","protocol":"socks","port":1080}],
                  "outbounds": [{"tag":"proxy","protocol":"vless","settings":{}}]
                }
            """.trimIndent(),
        )

        val config = generator.generate(
            rawServer,
            inbounds = listOf(XrayInbound.Tproxy(48_321, "tproxy-in-default", allowIpv6 = false)),
        )
        val inbounds = Json.parseToJsonElement(config).jsonObject.getValue("inbounds").jsonArray

        assertEquals(listOf("tunnel"), inbounds.map { it.jsonObject.getValue("protocol").jsonPrimitive.content })
        assertEquals("tproxy-in-default", inbounds.single().jsonObject.getValue("tag").jsonPrimitive.content)
        assertEquals("127.0.0.1", inbounds.single().jsonObject.getValue("listen").jsonPrimitive.content)
    }

    @Test
    fun `dual stack TPROXY inbound listens on both address families`() {
        val config = generator.generate(
            vlessReality,
            inbounds = listOf(XrayInbound.Tproxy(48_321, "tproxy-in-default", allowIpv6 = true)),
        )
        val inbound = Json.parseToJsonElement(config).jsonObject.getValue("inbounds").jsonArray.single().jsonObject

        assertEquals("::", inbound.getValue("listen").jsonPrimitive.content)
    }

    @Test
    fun `IPv4 TPROXY tether inbound accepts forwarded traffic`() {
        val config = generator.generate(
            vlessReality,
            inbounds = listOf(
                XrayInbound.Tproxy(
                    48_321,
                    "tproxy-in-default",
                    allowIpv6 = false,
                    acceptNonLoopback = true,
                ),
            ),
        )
        val inbound = Json.parseToJsonElement(config).jsonObject.getValue("inbounds").jsonArray.single().jsonObject

        assertEquals("0.0.0.0", inbound.getValue("listen").jsonPrimitive.content)
    }

    @Test
    fun `raw config includes bootstrap DNS hosts for every proxy route`() {
        val rawServer = vlessReality.copy(
            rawConfigJson = """
                {
                  "outbounds": [
                    {"tag":"proxy","protocol":"vless","settings":{}}
                  ]
                }
            """.trimIndent(),
            bootstrapDnsHosts = mapOf("main.example" to listOf("192.0.2.1")),
        )
        val appRoute = AppProxyRoute(
            inboundTag = "app-in-1",
            routeIndex = 1,
            outboundTag = "app-proxy-1",
            server = vlessReality.copy(
                bootstrapDnsHosts = mapOf(
                    "main.example" to listOf("192.0.2.2"),
                    "app.example" to listOf("192.0.2.3"),
                ),
            ),
        )

        val dns = Json.parseToJsonElement(
            generator.generate(rawServer, appProxyRoutes = listOf(appRoute)),
        ).jsonObject.getValue("dns").jsonObject
        val hosts = dns.getValue("hosts").jsonObject

        assertEquals(listOf("192.0.2.3"), hosts.getValue("app.example").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(
            listOf("192.0.2.1", "192.0.2.2"),
            hosts.getValue("main.example").jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun `generates VLESS REALITY outbound correctly`() {
        val config = generator.generate(vlessReality, tunName = "xray0", fwmark = 255)
        val json = Json.parseToJsonElement(config).jsonObject
        val proxy = json["outbounds"]!!.jsonArray.first {
            it.jsonObject["tag"]?.jsonPrimitive?.content == "proxy"
        }.jsonObject
        assertEquals("vless", proxy["protocol"]?.jsonPrimitive?.content)
        val settings = proxy["settings"]!!.jsonObject
        assertEquals("1.2.3.4", settings["address"]?.jsonPrimitive?.content)
        assertEquals(443, settings["port"]?.jsonPrimitive?.int)
        assertEquals("test-uuid", settings["id"]?.jsonPrimitive?.content)
        assertEquals("xtls-rprx-vision", settings["flow"]?.jsonPrimitive?.content)
        val stream = proxy["streamSettings"]!!.jsonObject
        assertEquals("reality", stream["security"]?.jsonPrimitive?.content)
        val reality = stream["realitySettings"]!!.jsonObject
        assertEquals("example.com", reality["serverName"]?.jsonPrimitive?.content)
        assertEquals("testpbk", reality["publicKey"]?.jsonPrimitive?.content)
    }

    @Test
    fun `includes DNS routing rule for port 53`() {
        val config = generator.generate(
            vlessReality,
            tunName = "xray0",
            fwmark = 255,
            dnsServers = "1.1.1.1,8.8.8.8",
            syntheticDnsAddress = "10.10.14.2",
        )
        val json = Json.parseToJsonElement(config).jsonObject
        assertNotNull(json["dns"])
        assertEquals("default-dns", json["dns"]!!.jsonObject["tag"]!!.jsonPrimitive.content)
        val rules = json["routing"]!!.jsonObject["rules"]!!.jsonArray
        val dnsRule = rules.firstOrNull { it.jsonObject["port"]?.jsonPrimitive?.content == "53" }
        assertNotNull("Should have DNS port 53 routing rule", dnsRule)
        val inboundTags = dnsRule!!.jsonObject["inboundTag"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("tun-in"), inboundTags)
        val syntheticDnsRule = rules.first {
            it.jsonObject["ip"]?.jsonArray?.any { address -> address.jsonPrimitive.content == "10.10.14.2" } == true
        }
        assertEquals("block", syntheticDnsRule.jsonObject["outboundTag"]!!.jsonPrimitive.content)
        assertTrue("port" !in syntheticDnsRule.jsonObject)
        assertTrue("network" !in syntheticDnsRule.jsonObject)
        val dnsOverTlsRule = rules.first {
            it.jsonObject["port"]?.jsonPrimitive?.content == "853"
        }
        assertEquals("direct", dnsOverTlsRule.jsonObject["outboundTag"]!!.jsonPrimitive.content)
        val upstreamRule = rules.firstOrNull {
            it.jsonObject["inboundTag"]?.jsonArray?.singleOrNull()?.jsonPrimitive?.content == "default-dns"
        }
        assertNotNull("Default DNS queries should be routed through the proxy", upstreamRule)
        assertEquals("proxy", upstreamRule!!.jsonObject["outboundTag"]!!.jsonPrimitive.content)
    }

    @Test
    fun `uses system DNS when DNS servers are empty`() {
        val config = generator.generate(vlessReality, dnsServers = "")
        val json = Json.parseToJsonElement(config).jsonObject
        val servers = json["dns"]!!.jsonObject["servers"]!!.jsonArray

        assertEquals("localhost", servers.first().jsonPrimitive.content)
        // LAN names are direct, and an empty direct list sends them to the system resolver too.
        assertEquals(
            listOf("localhost"),
            servers.drop(1).map { it.jsonObject.getValue("address").jsonPrimitive.content },
        )
        assertTrue("tag" !in json["dns"]!!.jsonObject)
        assertTrue(
            json["routing"]!!.jsonObject["rules"]!!.jsonArray.none {
                it.jsonObject["inboundTag"]?.jsonArray?.singleOrNull()?.jsonPrimitive?.content == "default-dns"
            },
        )
    }

    @Test
    fun `adds domestic DNS for direct domains and routes it directly`() {
        val config = generator.generate(
            vlessReality,
            dnsServers = "1.1.1.1",
            domesticDnsServers = "77.88.8.8,77.88.8.1",
            routingRules = RoutingRuleCatalog.rulesFor(RoutingRulePreset.Russia),
        )
        val json = Json.parseToJsonElement(config).jsonObject

        val servers = json["dns"]!!.jsonObject["servers"]!!.jsonArray
        val domesticServers = servers.mapNotNull { it as? JsonObject }
            .filter { it["tag"]?.jsonPrimitive?.content == "domestic-dns" }
        assertEquals(2, domesticServers.size)
        assertEquals("77.88.8.8", domesticServers.first()["address"]!!.jsonPrimitive.content)
        val domesticDomains = domesticServers.first()["domains"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue(domesticDomains.contains("geosite:private"))
        assertTrue(domesticDomains.contains("domain:ru"))
        assertTrue(domesticDomains.contains("geosite:category-ru"))
        assertTrue(domesticServers.first()["skipFallback"]!!.jsonPrimitive.boolean)

        val domesticDnsRoute = json["routing"]!!.jsonObject["rules"]!!.jsonArray.firstOrNull {
            it.jsonObject["inboundTag"]?.jsonArray?.singleOrNull()?.jsonPrimitive?.content == "domestic-dns"
        }
        assertNotNull("Domestic DNS queries should be routed directly", domesticDnsRoute)
        assertEquals("direct", domesticDnsRoute!!.jsonObject["outboundTag"]!!.jsonPrimitive.content)
    }

    @Test
    fun `includes enabled preset routing rules`() {
        val routingRules = RoutingRuleCatalog.rulesFor(RoutingRulePreset.Russia)
        val config = generator.generate(vlessReality, routingRules = routingRules)
        val json = Json.parseToJsonElement(config).jsonObject
        val rules = json["routing"]!!.jsonObject["rules"]!!.jsonArray

        val lanIpRule = rules.firstOrNull {
            it.jsonObject["outboundTag"]?.jsonPrimitive?.content == "direct" &&
                it.jsonObject["ip"]?.jsonArray?.map { ip -> ip.jsonPrimitive.content } == LAN_BYPASS_IP_CIDRS
        }
        val lanDomainRule = rules.firstOrNull {
            it.jsonObject["domain"]?.jsonArray?.any { domain ->
                domain.jsonPrimitive.content == "geosite:private"
            } == true
        }
        val quicRule = rules.firstOrNull {
            it.jsonObject["protocol"]?.jsonArray?.any { protocol ->
                protocol.jsonPrimitive.content == "quic"
            } == true
        }
        val adsRule = rules.firstOrNull {
            it.jsonObject["domain"]?.jsonArray?.any { domain ->
                domain.jsonPrimitive.content == "geosite:category-ads-all"
            } == true
        }
        val defaultProxyRule = rules.firstOrNull {
            it.jsonObject["outboundTag"]?.jsonPrimitive?.content == "proxy" &&
                it.jsonObject["port"]?.jsonPrimitive?.content == "0-65535"
        }

        assertNotNull("Should include enabled LAN IP direct rule", lanIpRule)
        assertNotNull("Should include enabled LAN domain direct rule", lanDomainRule)
        assertNotNull("Block QUIC should be enabled in regional presets", quicRule)
        assertNull("Block Ads should be disabled by default", adsRule)
        assertNull("Default Proxy preset should not be emitted", defaultProxyRule)
    }

    @Test
    fun `omits lan direct rules when bypass lan is disabled`() {
        val config = generator.generate(vlessReality, bypassLan = false)
        val json = Json.parseToJsonElement(config).jsonObject
        val rules = json["routing"]!!.jsonObject["rules"]!!.jsonArray

        val lanIpRule = rules.firstOrNull {
            it.jsonObject["ip"]?.jsonArray?.map { ip -> ip.jsonPrimitive.content } == LAN_BYPASS_IP_CIDRS ||
                it.jsonObject["ip"]?.jsonArray?.any { ip ->
                    ip.jsonPrimitive.content == "geoip:private"
                } == true
        }
        val lanDomainRule = rules.firstOrNull {
            it.jsonObject["domain"]?.jsonArray?.any { domain ->
                domain.jsonPrimitive.content == "geosite:private"
            } == true
        }

        assertNull("LAN IP direct rule should be disabled by setting", lanIpRule)
        assertNull("LAN domain direct rule should be disabled by setting", lanDomainRule)
    }

    @Test
    fun `adds app specific outbound and source matched route on the shared TUN inbound`() {
        val appServer = vlessReality.copy(name = "Apps", address = "5.6.7.8")
        val config = generator.generate(
            vlessReality,
            tunMtu = 1400,
            appProxyRoutes = listOf(
                AppProxyRoute(
                    inboundTag = "app-in-42",
                    routeIndex = 1,
                    outboundTag = "app-proxy-42",
                    server = appServer,
                ),
            ),
        )
        val json = Json.parseToJsonElement(config).jsonObject
        val inbound = json["inbounds"]!!.jsonArray.single().jsonObject
        assertEquals("tun-in", inbound["tag"]!!.jsonPrimitive.content)
        assertEquals(1400, inbound["settings"]!!.jsonObject["MTU"]!!.jsonPrimitive.int)

        val appOutbound = json["outbounds"]!!.jsonArray.first {
            it.jsonObject["tag"]?.jsonPrimitive?.content == "app-proxy-42"
        }.jsonObject
        assertEquals("5.6.7.8", appOutbound["settings"]!!.jsonObject["address"]!!.jsonPrimitive.content)

        val appRoute = json["routing"]!!.jsonObject["rules"]!!.jsonArray.first {
            it.jsonObject["outboundTag"]?.jsonPrimitive?.content == "app-proxy-42"
        }.jsonObject
        assertEquals("tun-in", appRoute["inboundTag"]!!.jsonArray.single().jsonPrimitive.content)
        assertEquals(appRouteSourceAddresses(1), appRoute.sourceAddresses())
    }

    @Test
    fun `routes default selected app traffic through user rules before proxy fallback`() {
        val appServer = vlessReality.copy(name = "Default selected", address = "5.6.7.8")
        val config = generator.generate(
            vlessReality,
            defaultOutbound = XrayOutbound.Direct,
            routingRules = RoutingRuleCatalog.rulesFor(RoutingRulePreset.Russia),
            appProxyRoutes = listOf(
                AppProxyRoute(
                    inboundTag = "app-in-default-selected",
                    routeIndex = 1,
                    outboundTag = "proxy",
                    server = appServer,
                    applyRoutingRules = true,
                ),
            ),
        )
        val json = Json.parseToJsonElement(config).jsonObject
        val rules = json["routing"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }

        assertNull(
            "Default selected app route should reuse the main proxy outbound instead of adding a duplicate app outbound",
            json["outbounds"]!!.jsonArray.firstOrNull {
                it.jsonObject["tag"]?.jsonPrimitive?.content == "app-proxy-default-selected"
            },
        )
        val ruRuleIndex = rules.indexOfFirst {
            it["domain"]?.jsonArray?.any { domain -> domain.jsonPrimitive.content == "domain:ru" } == true
        }
        val fallbackIndex = rules.indexOfFirst {
            it.sourceAddresses() == appRouteSourceAddresses(1) &&
                it["outboundTag"]?.jsonPrimitive?.content == "proxy"
        }

        assertTrue("User routing rules should be emitted before default selected proxy fallback", ruRuleIndex in 0 until fallbackIndex)
    }

    @Test
    fun `always proxied app route precedes regular routing rules`() {
        val config = generator.generate(
            vlessReality,
            routingRules = RoutingRuleCatalog.rulesFor(RoutingRulePreset.Russia),
            appProxyRoutes = listOf(
                AppProxyRoute(
                    inboundTag = "app-in-always-proxied",
                    routeIndex = 1,
                    outboundTag = "proxy",
                    server = vlessReality,
                ),
            ),
        )
        val rules = Json.parseToJsonElement(config).jsonObject["routing"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        val forcedIndex = rules.indexOfFirst {
            it.sourceAddresses() == appRouteSourceAddresses(1) &&
                it["outboundTag"]?.jsonPrimitive?.content == "proxy"
        }
        val regularIndex = rules.indexOfFirst {
            it["domain"]?.jsonArray?.any { domain -> domain.jsonPrimitive.content == "domain:ru" } == true
        }
        assertTrue("Forced proxy route should precede regular routing rules", forcedIndex in 0 until regularIndex)
        assertEquals(
            1,
            Json.parseToJsonElement(config).jsonObject["outbounds"]!!.jsonArray.count {
                it.jsonObject["tag"]?.jsonPrimitive?.content == "proxy"
            },
        )
    }

    @Test
    fun `specific server without forced proxy applies rules before its own server fallback`() {
        val appServer = vlessReality.copy(name = "Specific", address = "5.6.7.8")
        val config = generator.generate(
            vlessReality,
            routingRules = RoutingRuleCatalog.rulesFor(RoutingRulePreset.Russia),
            appProxyRoutes = listOf(
                AppProxyRoute(
                    inboundTag = "app-in-42",
                    routeIndex = 1,
                    outboundTag = "app-proxy-42",
                    server = appServer,
                    applyRoutingRules = true,
                ),
            ),
        )
        val json = Json.parseToJsonElement(config).jsonObject
        val rules = json["routing"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        val regularIndex = rules.indexOfFirst {
            it["domain"]?.jsonArray?.any { domain -> domain.jsonPrimitive.content == "domain:ru" } == true
        }
        val fallbackIndex = rules.indexOfFirst {
            it.sourceAddresses() == appRouteSourceAddresses(1) &&
                it["outboundTag"]?.jsonPrimitive?.content == "app-proxy-42"
        }
        assertTrue(regularIndex in 0 until fallbackIndex)
        assertTrue(
            json["outbounds"]!!.jsonArray.any {
                it.jsonObject["tag"]?.jsonPrimitive?.content == "app-proxy-42"
            },
        )
    }

    @Test
    fun `default outbound route with specific server scopes proxy rules to server while inheriting direct fallback`() {
        val appServer = vlessReality.copy(name = "UK", address = "5.6.7.8")
        val proxyDomainRule = RoutingRule(
            id = "proxy-youtube",
            name = "YouTube",
            enabled = true,
            domains = listOf("domain:youtube.com"),
            outboundTag = "proxy",
        )
        val config = generator.generate(
            vlessReality,
            defaultOutbound = XrayOutbound.Direct,
            routingRules = listOf(proxyDomainRule),
            appProxyRoutes = listOf(
                AppProxyRoute(
                    inboundTag = "app-in-default-42",
                    routeIndex = 1,
                    outboundTag = "app-proxy-default-42",
                    server = appServer,
                    applyRoutingRules = true,
                    inheritDefaultFallback = true,
                ),
            ),
        )
        val rules = Json.parseToJsonElement(config).jsonObject["routing"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        val scopedRuleIndex = rules.indexOfFirst {
            it.sourceAddresses() == appRouteSourceAddresses(1) &&
                it["domain"]?.jsonArray?.any { d -> d.jsonPrimitive.content == "domain:youtube.com" } == true &&
                it["outboundTag"]?.jsonPrimitive?.content == "app-proxy-default-42"
        }
        val appFallbackIndex = rules.indexOfFirst {
            it.sourceAddresses() == appRouteSourceAddresses(1) &&
                it["domain"] == null &&
                it["outboundTag"]?.jsonPrimitive?.content == "direct"
        }
        assertTrue("Scoped proxy rule should precede direct fallback for Default+Server app", scopedRuleIndex in 0 until appFallbackIndex)
    }

    private fun JsonObject.sourceAddresses(): List<String> = this["source"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
}
