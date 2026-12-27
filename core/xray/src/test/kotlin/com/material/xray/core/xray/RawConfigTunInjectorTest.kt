package com.material.xray.core.xray

import com.material.xray.core.model.Protocol
import com.material.xray.core.model.RoutingRule
import com.material.xray.core.model.ServerConfig
import com.material.xray.core.model.XrayLogLevel
import com.material.xray.core.model.XrayOutbound
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RawConfigTunInjectorTest {

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }
    private val injector = RawConfigTunInjector(json)

    @Test
    fun `provider DNS keeps bootstrap addresses for every balancer endpoint`() {
        val rawJson = """
            {
              "dns":{"servers":["https://1.1.1.1/dns-query"],"queryStrategy":"UseIP"},
              "outbounds":[
                {"tag":"proxy","protocol":"vless","settings":{"vnext":[{"address":"one.example"}]}},
                {"tag":"proxy-2","protocol":"vless","settings":{"vnext":[{"address":"two.example"}]}}
              ],
              "routing":{
                "rules":[{"network":"tcp,udp","balancerTag":"pool"}],
                "balancers":[{"tag":"pool","selector":["proxy"],"strategy":{"type":"leastLoad"}}]
              },
              "burstObservatory":{"subjectSelector":["proxy"]}
            }
        """.trimIndent()
        val server = ServerConfig(
            name = "Pool",
            protocol = Protocol.RAW,
            address = "",
            port = 0,
            password = "",
            rawConfigJson = rawJson,
            bootstrapDnsHosts = mapOf(
                "one.example" to listOf("192.0.2.1", "192.0.2.1"),
                "two.example" to listOf("192.0.2.2", "192.0.2.3"),
            ),
        )

        val root = json.parseToJsonElement(ConfigGenerator().generate(server, preferProfileDns = true)).jsonObject
        val original = json.parseToJsonElement(rawJson).jsonObject
        val dns = root.getValue("dns").jsonObject
        val hosts = dns.getValue("hosts").jsonObject
        assertEquals(listOf("192.0.2.1"), hosts.getValue("one.example").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("192.0.2.2", "192.0.2.3"), hosts.getValue("two.example").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(original.getValue("dns"), JsonObject(dns - "hosts"))
        assertEquals(
            original.getValue("routing").jsonObject.getValue("balancers"),
            root.getValue("routing").jsonObject.getValue("balancers"),
        )
        assertEquals(original.getValue("burstObservatory"), root.getValue("burstObservatory"))
    }

    @Test
    fun `profile DNS retains resolver options and routing without MX upstream overrides`() {
        val rawJson = """
            {
              "dns": {
                "tag":"default-dns",
                "hosts":{"proxy.example":"192.0.2.10"},
                "queryStrategy":"UseIP",
                "disableCache":true,
                "disableFallback":true,
                "servers":[
                  "1.1.1.1",
                  {"address":"https://dns.example/dns-query","domains":["domain:example"],
                   "tag":"domestic-dns","skipFallback":true,"expectIPs":["192.0.2.0/24"]}
                ]
              },
              "outbounds":[
                {"tag":"proxy","protocol":"vless","settings":{}},
                {"tag":"resolver-proxy","protocol":"vless","settings":{}},
                {"tag":"dns-out","protocol":"dns","settings":{"nonIPQuery":"drop"}}
              ],
              "routing":{
                "rules":[
                  {"inboundTag":["default-dns","domestic-dns"],"outboundTag":"resolver-proxy"},
                  {"ip":["1.1.1.1"],"outboundTag":"resolver-proxy"},
                  {"port":"853","outboundTag":"proxy"},
                  {"network":"tcp,udp","outboundTag":"proxy"}
                ]
              }
            }
        """.trimIndent()
        val raw = json.parseToJsonElement(rawJson).jsonObject
        val result = injector.inject(
            rawJson = rawJson,
            tunName = "xray0",
            fwmark = 255,
            dnsServers = "8.8.8.8",
            domesticDnsServers = "223.5.5.5",
            preferProfileDns = true,
            syntheticDnsAddress = "10.10.14.2",
            bootstrapDnsHosts = mapOf("proxy.example" to listOf("192.0.2.20")),
            logLevel = XrayLogLevel.Error,
            defaultOutbound = XrayOutbound.Proxy,
            bypassLan = true,
            routingRules = listOf(RoutingRule("all", "All direct", "direct")),
            appProxyRoutes = emptyList(),
            physicalInterface = "wlan0",
        )
        val root = json.parseToJsonElement(result).jsonObject
        assertEquals(raw.getValue("dns"), root.getValue("dns"))
        val rules = root.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val rawRules = raw.getValue("routing").jsonObject.getValue("rules").jsonArray
        assertEquals(rawRules.toList(), rules.takeLast(rawRules.size))
        val generatedRules = rules.dropLast(rawRules.size)
        assertTrue(generatedRules.all { it["inboundTag"]?.jsonArray?.singleOrNull()?.jsonPrimitive?.content == "tun-in" })
        assertTrue(generatedRules.none { it["port"]?.jsonPrimitive?.content == "853" })
        assertEquals("53", rules.first().getValue("port").jsonPrimitive.content)
        assertEquals("dns-out", rules.first().getValue("outboundTag").jsonPrimitive.content)
        assertEquals("block", rules[1].getValue("outboundTag").jsonPrimitive.content)
        assertEquals("10.10.14.2", rules[1].getValue("ip").jsonArray.single().jsonPrimitive.content)
        val dnsOutbound = root.getValue("outbounds").jsonArray.single {
            it.jsonObject["tag"]?.jsonPrimitive?.content == "dns-out"
        }.jsonObject
        assertEquals("drop", dnsOutbound.getValue("settings").jsonObject.getValue("nonIPQuery").jsonPrimitive.content)
        assertEquals(
            "255",
            dnsOutbound.getValue("streamSettings").jsonObject.getValue("sockopt").jsonObject.getValue("mark").jsonPrimitive.content,
        )
    }

    @Test
    fun `inject replaces provider inbounds with managed tun inbounds`() {
        val result = injector.inject(
            rawJson = """
                {
                  "inbounds": [
                    {"tag":"socks-in","listen":"127.0.0.1","port":10808,"protocol":"socks"},
                    {"tag":"http-in","listen":"127.0.0.1","port":10809,"protocol":"http"}
                  ],
                  "outbounds": [
                    {"protocol":"vless","settings":{}},
                    {"tag":"legacy-block","protocol":"blackhole"}
                  ]
                }
            """.trimIndent(),
            tunName = "xray0",
            fwmark = 255,
            dnsServers = "1.1.1.1",
            domesticDnsServers = "",
            syntheticDnsAddress = "10.10.14.2",
            logLevel = XrayLogLevel.Debug,
            defaultOutbound = XrayOutbound.Proxy,
            bypassLan = true,
            routingRules = emptyList(),
            appProxyRoutes = listOf(
                AppProxyRoute(
                    inboundTag = "app-in-7",
                    routeIndex = 1,
                    outboundTag = "app-proxy-7",
                    server = server("App route"),
                ),
            ),
            physicalInterface = "wlan0",
            xrayApiEndpoint = XrayApiEndpoint.LoopbackTcp(48_123),
            xrayBufferSizeKiB = 1024,
            tunMtu = 1400,
        )

        val root = json.parseToJsonElement(result).jsonObject
        assertEquals(
            listOf("StatsService", "RoutingService"),
            root.getValue("api").jsonObject.getValue("services").jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals("127.0.0.1:48123", root.getValue("api").jsonObject.getValue("listen").jsonPrimitive.content)
        val inbounds = root.getValue("inbounds").jsonArray
        val inbound = inbounds.single().jsonObject
        assertEquals("tun-in", inbound["tag"]!!.jsonPrimitive.content)
        assertEquals("tun", inbound["protocol"]!!.jsonPrimitive.content)
        assertTrue("listen" !in inbound)
        assertEquals("0", inbound["port"]!!.jsonPrimitive.content)
        assertEquals("1400", inbound["settings"]!!.jsonObject["MTU"]!!.jsonPrimitive.content)
        assertEquals("xray0", inbound["settings"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals(
            1024,
            root.getValue("policy").jsonObject
                .getValue("levels").jsonObject
                .getValue("0").jsonObject
                .getValue("bufferSize").jsonPrimitive.content.toInt(),
        )

        val outbounds = root.getValue("outbounds").jsonArray.map { it.jsonObject }
        assertEquals(
            listOf("proxy", "app-proxy-7", "direct", "block", "dns-out", "legacy-block"),
            outbounds.map { it["tag"]!!.jsonPrimitive.content },
        )
        val proxySockopt = outbounds.first().getValue("streamSettings").jsonObject.getValue("sockopt").jsonObject
        assertEquals(255, proxySockopt.getValue("mark").jsonPrimitive.content.toInt())
        assertEquals("wlan0", proxySockopt.getValue("interface").jsonPrimitive.content)
        assertEquals("debug", root.getValue("log").jsonObject.getValue("loglevel").jsonPrimitive.content)
        val syntheticDnsRule = root.getValue("routing").jsonObject.getValue("rules").jsonArray
            .map { it.jsonObject }
            .first { rule ->
                rule["ip"]?.jsonArray?.any { it.jsonPrimitive.content == "10.10.14.2" } == true
            }
        assertEquals("block", syntheticDnsRule.getValue("outboundTag").jsonPrimitive.content)
        assertTrue("port" !in syntheticDnsRule)
        assertTrue("network" !in syntheticDnsRule)
    }

    @Test
    fun `inject replaces provider tun inbound with app managed tun`() {
        val result = injector.inject(
            rawJson = """
                {
                  "inbounds": [{"tag":"tun-in","protocol":"tun","settings":{"name":"existing0"}}],
                  "outbounds": [{"tag":"proxy","protocol":"vless","settings":{}}]
                }
            """.trimIndent(),
            tunName = "xray0",
            fwmark = 1,
            dnsServers = "",
            domesticDnsServers = "",
            logLevel = XrayLogLevel.Error,
            defaultOutbound = XrayOutbound.Proxy,
            bypassLan = false,
            routingRules = emptyList(),
            appProxyRoutes = emptyList(),
            physicalInterface = null,
        )

        val inbounds = json.parseToJsonElement(result).jsonObject.getValue("inbounds").jsonArray
        assertEquals(1, inbounds.size)
        assertEquals("tun-in", inbounds.single().jsonObject["tag"]!!.jsonPrimitive.content)
        assertEquals("xray0", inbounds.single().jsonObject["settings"]!!.jsonObject["name"]!!.jsonPrimitive.content)
    }

    @Test
    fun `inject routes default DNS through case-variant proxy tags`() {
        val result = injector.inject(
            rawJson = """
                {
                  "outbounds": [{"tag":"Proxy","protocol":"vless","settings":{}}]
                }
            """.trimIndent(),
            tunName = "xray0",
            fwmark = 1,
            dnsServers = "1.1.1.1",
            domesticDnsServers = "",
            logLevel = XrayLogLevel.Error,
            defaultOutbound = XrayOutbound.Proxy,
            bypassLan = false,
            routingRules = emptyList(),
            appProxyRoutes = emptyList(),
            physicalInterface = null,
        )

        val root = json.parseToJsonElement(result).jsonObject
        val outboundTags = root.getValue("outbounds").jsonArray.map { it.jsonObject.getValue("tag").jsonPrimitive.content }
        assertEquals(1, outboundTags.count { it.equals("proxy", ignoreCase = true) })
        assertEquals("Proxy", outboundTags.first())
        val defaultDnsRule = root.getValue("routing").jsonObject.getValue("rules").jsonArray.first {
            it.jsonObject["inboundTag"]?.jsonArray?.singleOrNull()?.jsonPrimitive?.content == "default-dns"
        }
        assertEquals("Proxy", defaultDnsRule.jsonObject.getValue("outboundTag").jsonPrimitive.content)
    }

    @Test
    fun `inject preserves a provider proxy tag and its routing references`() {
        val providerTag = "usual-proxy-40"
        val result = injector.inject(
            rawJson = """
                {
                  "outbounds": [
                    {"tag":"$providerTag","protocol":"vless","settings":{}},
                    {"tag":"direct","protocol":"freedom"},
                    {"tag":"block","protocol":"blackhole"}
                  ],
                  "routing": {
                    "rules": [
                      {"domain":["example.org"],"outboundTag":"direct"},
                      {"network":"tcp,udp","outboundTag":"$providerTag"}
                    ]
                  }
                }
            """.trimIndent(),
            tunName = "xray0",
            fwmark = 1,
            dnsServers = "1.1.1.1",
            domesticDnsServers = "",
            logLevel = XrayLogLevel.Error,
            defaultOutbound = XrayOutbound.Proxy,
            bypassLan = false,
            routingRules = emptyList(),
            appProxyRoutes = listOf(
                AppProxyRoute(
                    inboundTag = "app-in-default-selected",
                    routeIndex = 1,
                    outboundTag = "proxy",
                    server = server("Default selected"),
                    applyRoutingRules = true,
                ),
                AppProxyRoute(
                    inboundTag = "app-in-always-proxied",
                    routeIndex = 2,
                    outboundTag = "proxy",
                    server = server("Default selected"),
                ),
            ),
            physicalInterface = null,
        )

        val root = json.parseToJsonElement(result).jsonObject
        val outboundTags = root.getValue("outbounds").jsonArray
            .map { it.jsonObject.getValue("tag").jsonPrimitive.content }
        assertEquals(listOf(providerTag, "direct", "block", "dns-out"), outboundTags)

        val rules = root.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val appFallback = rules.first {
            it.sourceAddresses() == appRouteSourceAddresses(1)
        }
        assertEquals(providerTag, appFallback.getValue("outboundTag").jsonPrimitive.content)
        val forcedRule = rules.first {
            it.sourceAddresses() == appRouteSourceAddresses(2)
        }
        assertEquals(providerTag, forcedRule.getValue("outboundTag").jsonPrimitive.content)
        assertTrue(rules.any { it["network"]?.jsonPrimitive?.content == "tcp,udp" && it["outboundTag"]?.jsonPrimitive?.content == providerTag })
    }

    @Test
    fun `inject preserves provider tags used by balancer and observatory selectors`() {
        val rawJson = """
            {
              "outbounds": [
                {"tag":"usual-proxy-01","protocol":"vless","settings":{}},
                {"tag":"usual-proxy-02","protocol":"vless","settings":{}}
              ],
              "routing": {
                "rules": [{"network":"tcp,udp","balancerTag":"balance"}],
                "balancers": [
                  {"tag":"balance","selector":["usual-"],"fallbackTag":"usual-proxy-01"}
                ]
              },
              "burstObservatory":{"subjectSelector":["usual-"]}
            }
        """.trimIndent()
        val original = json.parseToJsonElement(rawJson).jsonObject

        val result = injector.inject(
            rawJson = rawJson,
            tunName = "xray0",
            fwmark = 1,
            dnsServers = "1.1.1.1",
            domesticDnsServers = "",
            logLevel = XrayLogLevel.Error,
            defaultOutbound = XrayOutbound.Proxy,
            bypassLan = false,
            routingRules = emptyList(),
            appProxyRoutes = emptyList(),
            physicalInterface = null,
        )

        val root = json.parseToJsonElement(result).jsonObject
        assertEquals(
            listOf("usual-proxy-01", "direct", "block", "dns-out", "usual-proxy-02"),
            root.getValue("outbounds").jsonArray.map { it.jsonObject.getValue("tag").jsonPrimitive.content },
        )
        assertEquals(
            original.getValue("routing").jsonObject.getValue("balancers"),
            root.getValue("routing").jsonObject.getValue("balancers"),
        )
        assertEquals(original.getValue("burstObservatory"), root.getValue("burstObservatory"))
    }

    @Test
    fun `inject does not take freedom and blackhole aliases for the proxy outbound`() {
        val result = injector.inject(
            rawJson = """
                {
                  "outbounds": [
                    {"tag":"direct","protocol":"direct"},
                    {"tag":"block","protocol":"block"},
                    {"tag":"node-01","protocol":"vless","settings":{}},
                    {"tag":"node-02","protocol":"vless","settings":{}}
                  ],
                  "routing": {
                    "rules": [{"network":"tcp,udp","balancerTag":"balance"}],
                    "balancers": [{"tag":"balance","selector":["node-"]}]
                  }
                }
            """.trimIndent(),
            tunName = "xray0",
            fwmark = 1,
            dnsServers = "1.1.1.1",
            domesticDnsServers = "",
            logLevel = XrayLogLevel.Error,
            defaultOutbound = XrayOutbound.Proxy,
            bypassLan = false,
            routingRules = emptyList(),
            appProxyRoutes = emptyList(),
            physicalInterface = null,
        )

        val root = json.parseToJsonElement(result).jsonObject
        assertEquals(
            listOf("node-01", "direct", "block", "dns-out", "node-02"),
            root.getValue("outbounds").jsonArray.map { it.jsonObject.getValue("tag").jsonPrimitive.content },
        )
    }

    @Test
    fun `inject keeps the dialer proxy of chained outbounds`() {
        val result = injector.inject(
            rawJson = """
                {
                  "outbounds": [
                    {"tag":"proxy","protocol":"vless","settings":{},"streamSettings":{"sockopt":{"dialerProxy":"fragment","tcpFastOpen":true}}},
                    {"tag":"fragment","protocol":"freedom","settings":{"fragment":{"packets":"tlshello"}}}
                  ]
                }
            """.trimIndent(),
            tunName = "xray0",
            fwmark = 1,
            dnsServers = "1.1.1.1",
            domesticDnsServers = "",
            logLevel = XrayLogLevel.Error,
            defaultOutbound = XrayOutbound.Proxy,
            bypassLan = false,
            routingRules = emptyList(),
            appProxyRoutes = emptyList(),
            physicalInterface = null,
        )

        val outbounds = json.parseToJsonElement(result).jsonObject.getValue("outbounds").jsonArray.map { it.jsonObject }
        fun sockopt(tag: String) = outbounds.first { it.getValue("tag").jsonPrimitive.content == tag }
            .getValue("streamSettings").jsonObject.getValue("sockopt").jsonObject
        assertEquals(json.parseToJsonElement("""{"mark":1,"domainStrategy":"UseIPv4","dialerProxy":"fragment"}"""), sockopt("proxy"))
        assertEquals(json.parseToJsonElement("""{"mark":1,"domainStrategy":"UseIPv4"}"""), sockopt("fragment"))
    }

    @Test
    fun `inject preserves raw routing for multi-outbound profiles`() {
        val result = injector.inject(
            rawJson = """
                {
                  "outbounds": [
                    {"tag":"proxy","protocol":"vless","settings":{}},
                    {"tag":"proxy-2","protocol":"vless","settings":{}},
                    {"tag":"direct","protocol":"freedom"},
                    {"tag":"block","protocol":"blackhole"}
                  ],
                  "routing": {
                    "domainStrategy": "IPIfNonMatch",
                    "rules": [
                      {"ip":["1.1.1.1"],"network":"tcp","port":"443","outboundTag":"proxy-2"},
                      {"network":"tcp,udp","balancerTag":"balance"}
                    ],
                    "balancers": [{"tag":"balance","selector":["proxy"],"strategy":{"type":"leastLoad"}}]
                  },
                  "burstObservatory": {"subjectSelector":["proxy"]}
                }
            """.trimIndent(),
            tunName = "xray0",
            fwmark = 255,
            dnsServers = "1.1.1.1",
            domesticDnsServers = "",
            logLevel = XrayLogLevel.Error,
            defaultOutbound = XrayOutbound.Proxy,
            bypassLan = false,
            routingRules = emptyList(),
            appProxyRoutes = emptyList(),
            physicalInterface = null,
        )

        val root = json.parseToJsonElement(result).jsonObject
        val routing = root.getValue("routing").jsonObject
        assertEquals(
            listOf("StatsService", "RoutingService", "ObservatoryService"),
            root.getValue("api").jsonObject.getValue("services").jsonArray.map { it.jsonPrimitive.content },
        )
        val rules = routing.getValue("rules").jsonArray.map { it.jsonObject }
        assertEquals("IPIfNonMatch", routing.getValue("domainStrategy").jsonPrimitive.content)
        assertEquals("dns-out", rules.first().getValue("outboundTag").jsonPrimitive.content)
        assertEquals("default-dns", root.getValue("dns").jsonObject.getValue("tag").jsonPrimitive.content)
        val defaultDnsRule = rules.first {
            it["inboundTag"]?.jsonArray?.singleOrNull()?.jsonPrimitive?.content == "default-dns"
        }
        assertEquals("balance", defaultDnsRule.getValue("balancerTag").jsonPrimitive.content)
        assertTrue("outboundTag" !in defaultDnsRule)
        val rawEndpointRuleIndex = rules.indexOfFirst {
            it["ip"]?.jsonArray?.singleOrNull()?.jsonPrimitive?.content == "1.1.1.1"
        }
        val rawBalancerRuleIndex = rules.indexOfFirst {
            it["balancerTag"]?.jsonPrimitive?.content == "balance" && "inboundTag" !in it
        }
        val defaultDnsRuleIndex = rules.indexOf(defaultDnsRule)
        assertTrue("Raw endpoint route must be preserved", rawEndpointRuleIndex >= 0)
        assertTrue("Raw balancer route must be preserved", rawBalancerRuleIndex >= 0)
        assertTrue(
            "The app-managed DNS route must run before raw rules that could capture resolver traffic",
            defaultDnsRuleIndex < rawEndpointRuleIndex,
        )
        assertTrue(
            "The app-managed DNS route must run before raw catch-all rules",
            defaultDnsRuleIndex < rawBalancerRuleIndex,
        )
        assertEquals("balance", routing.getValue("balancers").jsonArray.single().jsonObject.getValue("tag").jsonPrimitive.content)
        assertEquals(
            listOf("proxy", "direct", "block", "dns-out", "proxy-2"),
            root.getValue("outbounds").jsonArray.map { it.jsonObject.getValue("tag").jsonPrimitive.content },
        )
        assertEquals(
            "proxy",
            root.getValue("burstObservatory").jsonObject
                .getValue("subjectSelector").jsonArray.single().jsonPrimitive.content,
        )
    }

    @Test
    fun `inject routes default DNS through raw catch-all outbound`() {
        val result = injector.inject(
            rawJson = """
                {
                  "outbounds": [
                    {"tag":"proxy","protocol":"vless","settings":{}},
                    {"tag":"proxy-2","protocol":"vless","settings":{}}
                  ],
                  "routing": {
                    "rules": [
                      {"domain":["example.com"],"outboundTag":"proxy"},
                      {"network":"tcp,udp","outboundTag":"proxy-2"}
                    ]
                  }
                }
            """.trimIndent(),
            tunName = "xray0",
            fwmark = 1,
            dnsServers = "1.1.1.1",
            domesticDnsServers = "",
            logLevel = XrayLogLevel.Error,
            defaultOutbound = XrayOutbound.Proxy,
            bypassLan = false,
            routingRules = emptyList(),
            appProxyRoutes = emptyList(),
            physicalInterface = null,
        )

        val defaultDnsRule = json.parseToJsonElement(result).jsonObject
            .getValue("routing").jsonObject
            .getValue("rules").jsonArray
            .map { it.jsonObject }
            .first { it["inboundTag"]?.jsonArray?.singleOrNull()?.jsonPrimitive?.content == "default-dns" }
        assertEquals("proxy-2", defaultDnsRule.getValue("outboundTag").jsonPrimitive.content)
        assertTrue("balancerTag" !in defaultDnsRule)
    }

    @Test
    fun `inject routes default-selected app fallback through raw catch-all balancer`() {
        val result = injector.inject(
            rawJson = """
                {
                  "outbounds": [{"tag":"proxy","protocol":"vless","settings":{}}],
                  "routing": {
                    "rules": [{"network":"tcp,udp","balancerTag":"balance"}],
                    "balancers": [{"tag":"balance","selector":["proxy"]}]
                  }
                }
            """.trimIndent(),
            tunName = "xray0",
            fwmark = 1,
            dnsServers = "1.1.1.1",
            domesticDnsServers = "",
            logLevel = XrayLogLevel.Error,
            defaultOutbound = XrayOutbound.Proxy,
            bypassLan = false,
            routingRules = emptyList(),
            appProxyRoutes = listOf(
                AppProxyRoute(
                    inboundTag = "app-in-default-selected",
                    routeIndex = 1,
                    outboundTag = "proxy",
                    server = server("Default selected"),
                    applyRoutingRules = true,
                ),
            ),
            physicalInterface = null,
        )

        val appFallback = json.parseToJsonElement(result).jsonObject
            .getValue("routing").jsonObject
            .getValue("rules").jsonArray
            .map { it.jsonObject }
            .first { it.sourceAddresses() == appRouteSourceAddresses(1) }
        assertEquals("balance", appFallback.getValue("balancerTag").jsonPrimitive.content)
        assertTrue("outboundTag" !in appFallback)
    }

    @Test
    fun `inject fails when raw config has no proxy-capable outbound`() {
        val failure = runCatching {
            injector.inject(
                rawJson = """
                    {
                      "outbounds": [
                        {"tag":"direct","protocol":"freedom"},
                        {"tag":"dns-out","protocol":"dns"},
                        {"tag":"block","protocol":"blackhole"}
                      ]
                    }
                """.trimIndent(),
                tunName = "xray0",
                fwmark = 1,
                dnsServers = "",
                domesticDnsServers = "",
                logLevel = XrayLogLevel.Error,
                defaultOutbound = XrayOutbound.Proxy,
                bypassLan = false,
                routingRules = emptyList(),
                appProxyRoutes = emptyList(),
                physicalInterface = null,
            )
        }

        assertTrue(failure.isFailure)
        assertEquals("Raw JSON config has no proxy outbound", failure.exceptionOrNull()?.message)
    }

    @Test
    fun `specific server fallback follows raw profile rules and keeps proxy matches on that server`() {
        val result = injector.inject(
            rawJson = """
                {
                  "outbounds": [{"tag":"proxy","protocol":"vless","settings":{}}],
                  "routing": {"rules": [
                    {"domain":["domain:direct.example"],"outboundTag":"direct"},
                    {"domain":["domain:proxy.example"],"outboundTag":"proxy"}
                  ]}
                }
            """.trimIndent(),
            tunName = "xray0",
            fwmark = 1,
            dnsServers = "",
            domesticDnsServers = "",
            logLevel = XrayLogLevel.Error,
            defaultOutbound = XrayOutbound.Proxy,
            bypassLan = false,
            routingRules = emptyList(),
            appProxyRoutes = listOf(
                AppProxyRoute(
                    inboundTag = "app-in-7",
                    routeIndex = 1,
                    outboundTag = "app-proxy-7",
                    server = server("Specific"),
                    applyRoutingRules = true,
                ),
            ),
            physicalInterface = null,
        )
        val rules = json.parseToJsonElement(result).jsonObject.getValue("routing").jsonObject
            .getValue("rules").jsonArray.map { it.jsonObject }
        val directIndex = rules.indexOfFirst {
            it["domain"]?.jsonArray?.singleOrNull()?.jsonPrimitive?.content == "domain:direct.example"
        }
        val scopedProxyIndex = rules.indexOfFirst {
            it["domain"]?.jsonArray?.singleOrNull()?.jsonPrimitive?.content == "domain:proxy.example" &&
                it.sourceAddresses() == appRouteSourceAddresses(1)
        }
        val fallbackIndex = rules.indexOfLast {
            it.sourceAddresses() == appRouteSourceAddresses(1) && it["domain"] == null
        }
        assertTrue(directIndex in 0 until scopedProxyIndex)
        assertTrue(scopedProxyIndex in 0 until fallbackIndex)
        assertEquals("app-proxy-7", rules[scopedProxyIndex].getValue("outboundTag").jsonPrimitive.content)
    }

    @Test
    fun `raw proxy rule with its own source is not scoped to a source matched app group`() {
        val result = injector.inject(
            rawJson = """
                {
                  "outbounds": [{"tag":"proxy","protocol":"vless","settings":{}}],
                  "routing": {"rules": [
                    {"source":["192.0.2.0/24"],"domain":["domain:proxy.example"],"outboundTag":"proxy"}
                  ]}
                }
            """.trimIndent(),
            tunName = "xray0",
            fwmark = 1,
            dnsServers = "",
            domesticDnsServers = "",
            logLevel = XrayLogLevel.Error,
            defaultOutbound = XrayOutbound.Proxy,
            bypassLan = false,
            routingRules = emptyList(),
            appProxyRoutes = listOf(
                AppProxyRoute(
                    inboundTag = "app-in-7",
                    routeIndex = 1,
                    outboundTag = "app-proxy-7",
                    server = server("Specific"),
                    applyRoutingRules = true,
                ),
            ),
            physicalInterface = null,
        )
        val rules = json.parseToJsonElement(result).jsonObject.getValue("routing").jsonObject
            .getValue("rules").jsonArray.map { it.jsonObject }

        val proxyRules = rules.filter { it["domain"]?.jsonArray?.singleOrNull()?.jsonPrimitive?.content == "domain:proxy.example" }
        assertEquals(listOf("192.0.2.0/24"), proxyRules.single().sourceAddresses())
    }

    @Test
    fun `inject migrates legacy vnext, servers, alterId, and proxySettings outbounds for Xray v26_12`() {
        val rawJson = """
            {
              "outbounds": [
                {
                  "tag": "vless-node",
                  "protocol": "vless",
                  "settings": {
                    "vnext": [
                      {
                        "address": "vless.example",
                        "port": 443,
                        "users": [{"id": "uuid-1", "flow": "xtls-rprx-vision"}]
                      }
                    ]
                  },
                  "proxySettings": {"tag": "socks-relay"}
                },
                {
                  "tag": "vmess-node",
                  "protocol": "vmess",
                  "settings": {
                    "vnext": [
                      {
                        "address": "vmess.example",
                        "port": 8443,
                        "users": [{"id": "uuid-2", "alterId": 0, "security": "auto"}]
                      }
                    ]
                  }
                },
                {
                  "tag": "trojan-node",
                  "protocol": "trojan",
                  "settings": {
                    "servers": [{"address": "trojan.example", "port": 443, "password": "secret"}]
                  }
                },
                {
                  "tag": "ss-node",
                  "protocol": "shadowsocks",
                  "settings": {
                    "servers": [{"address": "ss.example", "port": 8388, "method": "2022-blake3-aes-128-gcm", "password": "key", "uot": true}]
                  }
                },
                {
                  "tag": "socks-relay",
                  "protocol": "socks",
                  "settings": {
                    "servers": [{"address": "relay.example", "port": 1080, "users": [{"user": "u", "pass": "p"}]}]
                  }
                }
              ]
            }
        """.trimIndent()

        val injected = json.parseToJsonElement(
            injector.inject(
                rawJson = rawJson,
                tunName = "xray0",
                fwmark = 255,
                dnsServers = "1.1.1.1",
                domesticDnsServers = "",
                logLevel = XrayLogLevel.Error,
                defaultOutbound = XrayOutbound.Proxy,
                bypassLan = false,
                routingRules = emptyList(),
                appProxyRoutes = listOf(
                    AppProxyRoute(
                        inboundTag = "app-in-7",
                        routeIndex = 1,
                        outboundTag = "app-proxy-7",
                        server = ServerConfig(
                            protocol = Protocol.RAW,
                            name = "Raw App Route",
                            address = "vless.example",
                            port = 443,
                            password = "",
                            rawConfigJson = rawJson,
                        ),
                    ),
                ),
                physicalInterface = "wlan0",
            ),
        ).jsonObject

        val byTag = injected.getValue("outbounds").jsonArray
            .map { it.jsonObject }
            .associateBy { it.getValue("tag").jsonPrimitive.content }

        val vless = byTag.getValue("vless-node")
        assertTrue("proxySettings" !in vless)
        val vlessSettings = vless.getValue("settings").jsonObject
        assertTrue("vnext" !in vlessSettings)
        assertEquals("vless.example", vlessSettings.getValue("address").jsonPrimitive.content)
        assertEquals(443, vlessSettings.getValue("port").jsonPrimitive.int)
        assertEquals("uuid-1", vlessSettings.getValue("id").jsonPrimitive.content)
        assertEquals("none", vlessSettings.getValue("encryption").jsonPrimitive.content)
        assertEquals("xtls-rprx-vision", vlessSettings.getValue("flow").jsonPrimitive.content)
        val vlessSockopt = vless.getValue("streamSettings").jsonObject.getValue("sockopt").jsonObject
        assertEquals("socks-relay", vlessSockopt.getValue("dialerProxy").jsonPrimitive.content)
        assertTrue("interface" !in vlessSockopt)

        val vmessSettings = byTag.getValue("vmess-node").getValue("settings").jsonObject
        assertTrue("vnext" !in vmessSettings)
        assertTrue("alterId" !in vmessSettings)
        assertEquals("vmess.example", vmessSettings.getValue("address").jsonPrimitive.content)
        assertEquals("uuid-2", vmessSettings.getValue("id").jsonPrimitive.content)

        val trojanSettings = byTag.getValue("trojan-node").getValue("settings").jsonObject
        assertTrue("servers" !in trojanSettings)
        assertEquals("trojan.example", trojanSettings.getValue("address").jsonPrimitive.content)
        assertEquals("secret", trojanSettings.getValue("password").jsonPrimitive.content)

        val ssSettings = byTag.getValue("ss-node").getValue("settings").jsonObject
        assertTrue("servers" !in ssSettings)
        assertEquals("ss.example", ssSettings.getValue("address").jsonPrimitive.content)
        assertEquals("2022-blake3-aes-128-gcm", ssSettings.getValue("method").jsonPrimitive.content)
        assertEquals("true", ssSettings.getValue("uot").jsonPrimitive.content)

        val socksRelay = byTag.getValue("socks-relay")
        val socksSettings = socksRelay.getValue("settings").jsonObject
        assertTrue("servers" !in socksSettings)
        assertEquals("relay.example", socksSettings.getValue("address").jsonPrimitive.content)
        assertEquals("u", socksSettings.getValue("user").jsonPrimitive.content)
        assertEquals("p", socksSettings.getValue("pass").jsonPrimitive.content)
        assertEquals(
            "wlan0",
            socksRelay.getValue("streamSettings").jsonObject.getValue("sockopt").jsonObject.getValue("interface").jsonPrimitive.content,
        )

        // Also verifies buildRawProxyOutbound migration for per-app / Httping raw configs!
        val appProxy = byTag.getValue("app-proxy-7")
        assertTrue("vnext" !in appProxy.getValue("settings").jsonObject)
        assertEquals(
            "socks-relay",
            appProxy.getValue("streamSettings").jsonObject.getValue("sockopt").jsonObject.getValue("dialerProxy").jsonPrimitive.content,
        )

        // Also verifies ConfigGenerator.applyRuntimeIdentity migration for saved override configs!
        val patchedOverride = json.parseToJsonElement(
            requireNotNull(ConfigGenerator().applyRuntimeIdentity(rawJson, tunName = "tun0")),
        ).jsonObject
        val overrideVless = patchedOverride.getValue("outbounds").jsonArray.first().jsonObject
        assertTrue("vnext" !in overrideVless.getValue("settings").jsonObject)
        assertEquals("vless.example", overrideVless.getValue("settings").jsonObject.getValue("address").jsonPrimitive.content)
    }

    @Test
    fun `split-tunnel raw catch-all direct keeps Proxy apps on proxy and Default specific-server fallback on direct`() {
        val result = injector.inject(
            rawJson = """
                {
                  "outbounds": [{"tag":"proxy","protocol":"vless","settings":{}}],
                  "routing": {"rules": [
                    {"domain":["domain:proxied.example"],"outboundTag":"proxy"},
                    {"network":"tcp,udp","outboundTag":"direct"}
                  ]}
                }
            """.trimIndent(),
            tunName = "xray0",
            fwmark = 1,
            dnsServers = "",
            domesticDnsServers = "",
            logLevel = XrayLogLevel.Error,
            defaultOutbound = XrayOutbound.Proxy,
            bypassLan = false,
            routingRules = emptyList(),
            appProxyRoutes = listOf(
                AppProxyRoute(
                    inboundTag = "app-in-default-selected",
                    routeIndex = 1,
                    outboundTag = "proxy",
                    server = server("Default selected"),
                    applyRoutingRules = true,
                ),
                AppProxyRoute(
                    inboundTag = "app-in-default-7",
                    routeIndex = 2,
                    outboundTag = "app-proxy-default-7",
                    server = server("Server 7"),
                    applyRoutingRules = true,
                    inheritDefaultFallback = true,
                ),
            ),
            physicalInterface = null,
        )
        val rules = json.parseToJsonElement(result).jsonObject.getValue("routing").jsonObject
            .getValue("rules").jsonArray.map { it.jsonObject }

        val rawCatchAllIndex = rules.indexOfLast {
            it["source"] == null && it["domain"] == null && it["network"]?.jsonPrimitive?.content == "tcp,udp"
        }
        val proxyAppFallbackIndex = rules.indexOfLast {
            it.sourceAddresses() == appRouteSourceAddresses(1) && it["domain"] == null
        }
        val defaultServerScopedIndex = rules.indexOfFirst {
            it.sourceAddresses() == appRouteSourceAddresses(2) &&
                it["domain"]?.jsonArray?.singleOrNull()?.jsonPrimitive?.content == "domain:proxied.example"
        }
        val defaultServerFallbackIndex = rules.indexOfLast {
            it.sourceAddresses() == appRouteSourceAddresses(2) && it["domain"] == null
        }

        assertTrue(proxyAppFallbackIndex in 0 until rawCatchAllIndex)
        assertEquals("proxy", rules[proxyAppFallbackIndex].getValue("outboundTag").jsonPrimitive.content)
        assertTrue(defaultServerScopedIndex in 0 until defaultServerFallbackIndex)
        assertEquals("app-proxy-default-7", rules[defaultServerScopedIndex].getValue("outboundTag").jsonPrimitive.content)
        assertTrue(defaultServerFallbackIndex in 0 until rawCatchAllIndex)
        assertEquals("direct", rules[defaultServerFallbackIndex].getValue("outboundTag").jsonPrimitive.content)
    }

    @Test
    fun `rawConfigDefaultOutbound and Default specific-server fallback classify custom-tagged blackhole and freedom outbounds by protocol`() {
        val denyRawJson = """
            {
              "outbounds": [
                {"tag":"proxy","protocol":"vless","settings":{}},
                {"tag":"deny","protocol":"blackhole"}
              ],
              "routing": {"rules": [
                {"domain":["domain:proxied.example"],"outboundTag":"proxy"},
                {"id":"final","name":"Deny rest","network":"tcp,udp","outboundTag":"deny"}
              ]}
            }
        """.trimIndent()
        val bypassRawJson = """
            {
              "outbounds": [
                {"tag":"proxy","protocol":"vless","settings":{}},
                {"tag":"bypass-out","protocol":"freedom"}
              ],
              "routing": {"rules": [
                {"network":"tcp,udp","outboundTag":"bypass-out"}
              ]}
            }
        """.trimIndent()

        assertEquals(XrayOutbound.Block, injector.rawConfigDefaultOutbound(denyRawJson))
        assertEquals(XrayOutbound.Direct, injector.rawConfigDefaultOutbound(bypassRawJson))

        val result = injector.inject(
            rawJson = denyRawJson,
            tunName = "xray0",
            fwmark = 1,
            dnsServers = "",
            domesticDnsServers = "",
            logLevel = XrayLogLevel.Error,
            defaultOutbound = XrayOutbound.Proxy,
            bypassLan = false,
            routingRules = emptyList(),
            appProxyRoutes = listOf(
                AppProxyRoute(
                    inboundTag = "app-in-default-7",
                    routeIndex = 1,
                    outboundTag = "app-proxy-default-7",
                    server = server("Server 7"),
                    applyRoutingRules = true,
                    inheritDefaultFallback = true,
                ),
            ),
            physicalInterface = null,
        )
        val rules = json.parseToJsonElement(result).jsonObject.getValue("routing").jsonObject
            .getValue("rules").jsonArray.map { it.jsonObject }
        val defaultServerFallback = rules.last {
            it.sourceAddresses() == appRouteSourceAddresses(1) && it["domain"] == null
        }
        assertEquals("block", defaultServerFallback.getValue("outboundTag").jsonPrimitive.content)
    }

    private fun server(name: String) = ServerConfig(
        protocol = Protocol.VLESS,
        name = name,
        address = "203.0.113.8",
        port = 443,
        password = "uuid",
        transport = ServerConfig.Transport(type = "tcp"),
        security = ServerConfig.Security(type = "none"),
    )

    private fun JsonObject.sourceAddresses(): List<String> = this["source"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
}
