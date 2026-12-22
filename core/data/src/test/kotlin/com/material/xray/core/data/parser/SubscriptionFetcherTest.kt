package com.material.xray.core.data.parser

import com.material.xray.core.common.platform.PlatformInfo
import com.material.xray.core.model.HAPP_USER_AGENT
import com.material.xray.core.model.Protocol
import com.material.xray.core.model.RoutingGeoData
import com.material.xray.core.model.SERVER_EXTRA_HYSTERIA_INSECURE
import com.material.xray.core.model.SERVER_EXTRA_HYSTERIA_OBFS
import com.material.xray.core.model.SERVER_EXTRA_HYSTERIA_OBFS_PASSWORD
import com.material.xray.core.model.SERVER_EXTRA_HYSTERIA_UDP_HOP_PORTS
import com.material.xray.core.model.SERVER_EXTRA_HYSTERIA_UP
import com.material.xray.core.model.SERVER_EXTRA_USERNAME
import com.material.xray.core.model.SERVER_EXTRA_WIREGUARD_ADDRESS
import com.material.xray.core.model.SERVER_EXTRA_WIREGUARD_PUBLIC_KEY
import com.material.xray.core.model.SubscriptionAppRoutingMode
import com.material.xray.core.model.SubscriptionHeader
import com.material.xray.core.model.SubscriptionRequestIdentity
import com.material.xray.core.model.SubscriptionUserAgentMode
import com.material.xray.core.model.XrayCoreRequirement
import com.material.xray.core.model.endpointSummary
import com.material.xray.core.network.DirectHttpClient
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.Base64
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol as OkHttpProtocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionFetcherTest {
    @Test
    fun `JSON profile certificate pins are preserved separately from ClientHello fingerprint`() {
        val pin = "ab".repeat(32)
        val fetcher = SubscriptionFetcher(DirectHttpClient(OkHttpClient()), testDeviceIdentity, testPlatform)
        val config = fetcher.parseJsonConfig("""{"outbounds":[{"protocol":"trojan","settings":{"servers":[{"address":"example.com","port":443,"password":"secret"}]},"streamSettings":{"security":"tls","tlsSettings":{"fingerprint":"chrome","pinnedPeerCertSha256":"$pin"}}}]}""")
        assertEquals(listOf(pin), config?.security?.pinnedPeerCertSha256)
        assertEquals("chrome", config?.security?.fingerprint)
    }

    @Test
    fun `one invalid certificate pin does not discard valid JSON subscription entries`() {
        val fetcher = SubscriptionFetcher(DirectHttpClient(OkHttpClient()), testDeviceIdentity, testPlatform)
        val pin = "ab".repeat(32)
        val invalid = """{"outbounds":[{"protocol":"trojan","settings":{"servers":[{"address":"bad.example","port":443,"password":"secret"}]},"streamSettings":{"security":"tls","tlsSettings":{"pinnedPeerCertSha256":"bad"}}}]}"""
        val valid = invalid.replace("bad.example", "good.example").replace("\"bad\"", "\"$pin,\"")
        val config = fetcher.parseJsonConfig("[$invalid,$valid]")
        assertEquals("good.example", config?.address)
        assertEquals(listOf(pin), config?.security?.pinnedPeerCertSha256)
    }

    private val testDeviceIdentity = object : SubscriptionDeviceIdentity {
        override fun appVersion(): String = "test"

        override fun hardwareId(): String = "test-hwid"
    }

    private val testPlatform = object : PlatformInfo {
        override val sdkInt: Int = 34
        override val osName: String = "Android"
        override val osVersion: String = "14"
        override val manufacturer: String = "Google"
        override val model: String = "Pixel 8"
        override val device: String = "shiba"
        override val processId: Int = 1
        override val uid: Int = 10123
        override val buildFingerprint: String = "google/shiba/shiba:14"
        override val primaryAbi: String = "arm64-v8a"
    }

    @Test
    fun `parse app routing headers normalizes package list`() {
        val headers = Headers.headersOf(
            "per-app-proxy-list",
            "com.example.app, org.example.second; invalid-package",
            "per-app-proxy-mode",
            "proxy",
        )

        val routing = requireNotNull(SubscriptionStandardHeaders.parseAppRouting(headers))

        assertEquals(SubscriptionAppRoutingMode.DefaultSelected, routing.mode)
        assertEquals(listOf("com.example.app", "org.example.second"), routing.packageNames)
    }

    @Test
    fun `parse app routing treats bypass mode as direct`() {
        val headers = Headers.headersOf(
            "per-app-proxy-list",
            "com.example.app",
            "per-app-proxy-mode",
            "bypass",
        )

        val routing = requireNotNull(SubscriptionStandardHeaders.parseAppRouting(headers))

        assertEquals(SubscriptionAppRoutingMode.Direct, routing.mode)
        assertEquals(listOf("com.example.app"), routing.packageNames)
    }

    @Test
    fun `parse app routing reads invert list as exception packages`() {
        val headers = Headers.headersOf(
            "per-app-proxy-mode",
            "on",
            "per-app-proxy-list-invert",
            "com.example.app, org.example.second",
        )

        val routing = requireNotNull(SubscriptionStandardHeaders.parseAppRouting(headers))

        assertEquals(SubscriptionAppRoutingMode.DefaultSelected, routing.mode)
        assertEquals(listOf("com.example.app", "org.example.second"), routing.packageNames)
        assertEquals(true, routing.inverted)
        assertEquals(
            SubscriptionAppRoutingMode.Direct,
            routing.assignmentModeFor("com.example.app"),
        )
        assertEquals(
            SubscriptionAppRoutingMode.DefaultSelected,
            routing.assignmentModeFor("com.example.unlisted"),
        )
    }

    @Test
    fun `parse app routing unions invert list with regular list`() {
        val headers = Headers.headersOf(
            "per-app-proxy-list",
            "com.example.proxy",
            "per-app-proxy-mode",
            "bypass",
            "per-app-proxy-list-invert",
            "com.example.app",
        )

        val routing = requireNotNull(SubscriptionStandardHeaders.parseAppRouting(headers))

        assertEquals(SubscriptionAppRoutingMode.Direct, routing.mode)
        assertEquals(listOf("com.example.proxy", "com.example.app"), routing.packageNames)
        assertEquals(true, routing.inverted)
    }

    @Test
    fun `parse app routing keeps invert off when header absent`() {
        val headers = Headers.headersOf(
            "per-app-proxy-list",
            "com.example.app",
            "per-app-proxy-mode",
            "bypass",
        )

        val routing = requireNotNull(SubscriptionStandardHeaders.parseAppRouting(headers))

        assertEquals(false, routing.inverted)
    }

    @Test
    fun `parse metadata reads always hwid enable header`() {
        val enabled = SubscriptionStandardHeaders.parseMetadata(
            Headers.headersOf("subscription-always-hwid-enable", " true "),
        )

        assertEquals(true, enabled.requiresHardwareId)

        val disabled = SubscriptionStandardHeaders.parseMetadata(
            Headers.headersOf("subscription-always-hwid-enable", "0"),
        )

        assertEquals(false, disabled.requiresHardwareId)

        val absent = SubscriptionStandardHeaders.parseMetadata(Headers.headersOf())

        assertEquals(false, absent.requiresHardwareId)
    }

    @Test
    fun `parse use profile dns header is tri-state`() {
        fun parse(value: String?) = parseUseProfileDnsHeader(
            if (value == null) Headers.headersOf() else Headers.headersOf("mxray-use-dns-from-json", value),
        )

        assertEquals(true, parse(" 1 "))
        assertEquals(true, parse("TRUE"))
        assertEquals(false, parse("0"))
        assertEquals(false, parse("off"))
        assertNull(parse("maybe"))
        assertNull(parse(""))
        assertNull(parse(null))
    }

    @Test
    fun `parse core requirement headers ignores values that are not versions`() {
        fun parse(min: String?, max: String?) = parseCoreRequirementHeaders(
            Headers.Builder().apply {
                min?.let { add("mxray-min-core-version", it) }
                max?.let { add("mxray-max-core-version", it) }
            }.build(),
        )

        assertEquals(XrayCoreRequirement(min = "26.10.10"), parse(" v26.10.10 ", null))
        assertEquals(XrayCoreRequirement(max = "26.12.31"), parse("latest", "26.12.31"))
        assertEquals(XrayCoreRequirement("26.1.23", "26.9.30"), parse("26.1.23", "v26.9.30"))
        assertNull(parse("soon", "null"))
        assertNull(parse(null, null))
    }

    @Test
    fun `fetch stamps the core requirement on every config`() = runTest {
        val body = """
            #mxray-min-core-version: 26.10.10
            vless://uuid@example.com:443?encryption=none&type=tcp#One
            vless://uuid@example.org:443?encryption=none&type=tcp#Two
        """.trimIndent()

        val configs = fetcherReturning(body, contentType = "text/plain").fetchWithMetadata("https://subscriptions.example/sub").configs

        assertEquals(List(2) { XrayCoreRequirement(min = "26.10.10") }, configs.map { it.subscriptionCoreRequirement })
    }

    @Test
    fun `requests report the active core version unless a custom header replaces it`() = runTest {
        val identity = object : SubscriptionDeviceIdentity by testDeviceIdentity {
            override fun xrayCoreVersion(): String = "v26.10.25"
        }
        val auto = RequestCapture()
        capturingFetcher(auto, deviceIdentity = identity).fetchWithMetadata("https://subscriptions.example/auto", SubscriptionRequestIdentity())
        assertEquals("26.10.25", requireNotNull(auto.request).header("x-xray-core"))

        val custom = RequestCapture()
        capturingFetcher(custom, deviceIdentity = identity).fetchWithMetadata(
            "https://subscriptions.example/custom",
            SubscriptionRequestIdentity(
                mode = SubscriptionUserAgentMode.CUSTOM,
                customHeaders = listOf(SubscriptionHeader("x-xray-core", "1.8.0")),
            ),
        )
        assertEquals(listOf("1.8.0"), requireNotNull(custom.request).headers("x-xray-core"))

        val unknown = RequestCapture()
        capturingFetcher(unknown).fetchWithMetadata("https://subscriptions.example/unknown", SubscriptionRequestIdentity())
        assertNull(requireNotNull(unknown.request).header("x-xray-core"))
    }

    @Test
    fun `fetch stamps the dns directive on every config`() = runTest {
        val body = """
            #mxray-use-dns-from-json: 1
            vless://uuid@example.com:443?encryption=none&type=tcp#One
            vless://uuid@example.org:443?encryption=none&type=tcp#Two
        """.trimIndent()

        val configs = fetcherReturning(body, contentType = "text/plain").fetchWithMetadata("https://subscriptions.example/sub").configs

        assertEquals(listOf(true, true), configs.map { it.subscriptionUseProfileDns })
        val plain = fetcherReturning("vless://uuid@example.com:443?encryption=none&type=tcp#One", contentType = "text/plain")
            .fetchWithMetadata("https://subscriptions.example/sub").configs
        assertNull(plain.single().subscriptionUseProfileDns)
    }

    @Test
    fun `fetch stamps happ geodata urls onto json configs even when routing-enable is 0`() = runTest {
        val happRouting = "happ://routing/add/" + Base64.getEncoder().encodeToString(
            """{"Geoipurl":"https://cdn.example/geoip.dat","Geositeurl":"https://cdn.example/geosite.dat","DirectSites":[]}""".toByteArray(),
        )
        val jsonBody = """
            [
              {
                "remarks": "Smart",
                "outbounds": [{"tag": "proxy", "protocol": "vless", "settings": {"vnext": [{"address": "example.com", "port": 443, "users": [{"id": "uuid"}]}]}}],
                "routing": {"rules": [{"domain": ["geosite:win-update"], "outboundTag": "DIRECT"}]}
              }
            ]
        """.trimIndent()

        val fetchedJson = fetcherReturning(
            body = jsonBody,
            contentType = "application/json",
            headers = mapOf("routing" to happRouting, "routing-enable" to "0"),
        ).fetchWithMetadata("https://subscriptions.example/sub", preferJson = false)

        assertNull(fetchedJson.routing)
        assertEquals(
            RoutingGeoData(
                geoipUrl = "https://cdn.example/geoip.dat",
                geositeUrl = "https://cdn.example/geosite.dat",
            ),
            fetchedJson.configs.single().subscriptionGeoData,
        )

        val fetchedPlain = fetcherReturning(
            body = "vless://uuid@example.com:443?encryption=none&type=tcp#One",
            contentType = "text/plain",
            headers = mapOf("routing" to happRouting, "routing-enable" to "0"),
        ).fetchWithMetadata("https://subscriptions.example/sub", preferJson = false)
        assertNull(fetchedPlain.configs.single().subscriptionGeoData)
    }

    @Test
    fun `parse metadata reads url replacement headers`() {
        val metadata = SubscriptionStandardHeaders.parseMetadata(
            Headers.headersOf(
                "new-url",
                " https://mynew-domain.com/sub ",
                "new-domain",
                " mynew-domain.com ",
            ),
        )

        assertEquals("https://mynew-domain.com/sub", metadata.newUrl)
        assertEquals("mynew-domain.com", metadata.newDomain)
    }

    @Test
    fun `parse routing header decodes provider rules`() {
        val payload = """
            {
              "domainStrategy": "IPIfNonMatch",
              "domainMatcher": "hybrid",
              "rules": [
                {
                  "__name__": "Block ads",
                  "id": "block-ads-provider",
                  "type": "field",
                  "domain": ["geosite:category-ads-all"],
                  "outboundTag": "block"
                },
                {
                  "__name__": "DIRECT for RU domains",
                  "id": "ru-domains-provider",
                  "type": "field",
                  "domain": ["domain:ru", "geosite:category-ru"],
                  "outboundTag": "direct"
                },
                {
                  "__name__": "DIRECT for RU IPs",
                  "id": "ru-ips-provider",
                  "type": "field",
                  "ip": ["geoip:ru"],
                  "outboundTag": "direct"
                }
              ]
            }
        """.trimIndent()
        val headers = Headers.headersOf(
            "routing",
            Base64.getEncoder().encodeToString(payload.toByteArray()),
        )

        val routing = requireNotNull(SubscriptionRoutingHeaderParser.parse(headers))

        assertEquals("IPIfNonMatch", routing.domainStrategy)
        assertEquals("hybrid", routing.domainMatcher)
        assertEquals(listOf("Block ads", "DIRECT for RU domains", "DIRECT for RU IPs"), routing.rules.map { it.name })
        assertEquals(listOf("geosite:category-ads-all"), routing.rules[0].domains)
        assertEquals("block", routing.rules[0].outboundTag)
        assertEquals(listOf("geoip:ru"), routing.rules[2].ips)
        assertEquals("direct", routing.rules[2].outboundTag)
        assertNull(routing.fallbackOutboundTag)
    }

    @Test
    fun `parse routing header ignores invalid payload`() {
        val headers = Headers.headersOf("routing", "not-valid-routing")

        assertNull(SubscriptionRoutingHeaderParser.parse(headers))
    }

    @Test
    fun `parse routing header skips unsupported rules instead of broadening them`() {
        val payload = """
            {
              "rules": [
                {"outboundTag": "block", "domain": ["domain:missing-type.example"]},
                {
                  "type": "field",
                  "outboundTag": "direct",
                  "domain": ["domain:network-only.example"],
                  "network": "tcp"
                },
                {
                  "type": "field",
                  "outboundTag": "direct",
                  "domain": ["domain:supported.example"]
                }
              ]
            }
        """.trimIndent()
        val headers = Headers.headersOf(
            "routing",
            Base64.getEncoder().encodeToString(payload.toByteArray()),
        )

        val routing = requireNotNull(SubscriptionRoutingHeaderParser.parse(headers))

        assertEquals(listOf("domain:supported.example"), routing.rules.single().domains)
    }

    @Test
    fun `fetch parses json subscription outbound`() = runTest {
        val body = """
            {
              "remarks": "JSON Server",
              "outbounds": [
                {
                  "protocol": "vless",
                  "settings": {
                    "vnext": [
                      {
                        "address": "example.com",
                        "port": 443,
                        "users": [
                          { "id": "uuid", "encryption": "none", "flow": "xtls-rprx-vision" }
                        ]
                      }
                    ]
                  },
                  "streamSettings": {
                    "network": "ws",
                    "security": "tls",
                    "wsSettings": { "path": "/ws", "headers": { "Host": "edge.example" } },
                    "tlsSettings": { "serverName": "sni.example", "fingerprint": "chrome", "alpn": ["h2"] }
                  }
                }
              ]
            }
        """.trimIndent()
        val fetcher = fetcherReturning(body, contentType = "application/json")

        val subscription = fetcher.fetchWithMetadata("https://subscriptions.example/json")

        val config = subscription.configs.single()
        assertEquals(Protocol.VLESS, config.protocol)
        assertEquals("JSON Server", config.name)
        assertEquals("example.com", config.address)
        assertEquals(443, config.port)
        assertEquals("uuid", config.password)
        assertEquals("ws", config.transport.type)
        assertEquals("/ws", config.transport.path)
        assertEquals("edge.example", config.transport.host)
        assertEquals("tls", config.security.type)
        assertEquals("sni.example", config.security.sni)
        assertEquals("chrome", config.security.fingerprint)
        assertEquals(listOf("h2"), config.security.alpn)
        assertEquals("none", config.extra["encryption"])
        assertEquals("xtls-rprx-vision", config.extra["flow"])
        assertTrue(config.rawConfigJson.isNotBlank())
        assertEquals("vless • tls • ws", config.endpointSummary())
    }

    @Test
    fun `parseJsonConfig derives metadata from flat Xray v26_12 outbound settings`() {
        val fetcher = SubscriptionFetcher(DirectHttpClient(OkHttpClient()), testDeviceIdentity, testPlatform)

        val vless = requireNotNull(
            fetcher.parseJsonConfig(
                """{"remarks":"Flat VLESS","outbounds":[{"protocol":"vless","settings":{"address":"vless.example","port":443,"id":"uuid-1","encryption":"mlkem768x25519plus.native.0rtt.key","flow":"xtls-rprx-vision"},"streamSettings":{"network":"raw","security":"none"}}]}""",
            ),
        )
        assertEquals(Protocol.VLESS, vless.protocol)
        assertEquals("vless.example", vless.address)
        assertEquals(443, vless.port)
        assertEquals("uuid-1", vless.password)
        assertEquals("mlkem768x25519plus.native.0rtt.key", vless.extra["encryption"])
        assertEquals("xtls-rprx-vision", vless.extra["flow"])
        assertEquals("vlessenc • native • raw", vless.endpointSummary())

        val vmess = requireNotNull(
            fetcher.parseJsonConfig(
                """{"outbounds":[{"protocol":"vmess","settings":{"address":"vmess.example","port":8443,"id":"uuid-2","security":"auto"}}]}""",
            ),
        )
        assertEquals(Protocol.VMESS, vmess.protocol)
        assertEquals("vmess.example", vmess.address)
        assertEquals(8443, vmess.port)
        assertEquals("uuid-2", vmess.password)

        val trojan = requireNotNull(
            fetcher.parseJsonConfig(
                """{"outbounds":[{"protocol":"trojan","settings":{"address":"trojan.example","port":443,"password":"secret"}}]}""",
            ),
        )
        assertEquals(Protocol.TROJAN, trojan.protocol)
        assertEquals("trojan.example", trojan.address)
        assertEquals(443, trojan.port)
        assertEquals("secret", trojan.password)

        val ss = requireNotNull(
            fetcher.parseJsonConfig(
                """{"outbounds":[{"protocol":"shadowsocks","settings":{"address":"ss.example","port":8388,"method":"2022-blake3-aes-128-gcm","password":"key"}}]}""",
            ),
        )
        assertEquals(Protocol.SHADOWSOCKS, ss.protocol)
        assertEquals("ss.example", ss.address)
        assertEquals(8388, ss.port)
        assertEquals("key", ss.password)
        assertEquals("2022-blake3-aes-128-gcm", ss.extra["method"])

        val socks = requireNotNull(
            fetcher.parseJsonConfig(
                """{"outbounds":[{"protocol":"socks","settings":{"address":"socks.example","port":1080,"pass":"token-only"}}]}""",
            ),
        )
        assertEquals(Protocol.SOCKS, socks.protocol)
        assertEquals("socks.example", socks.address)
        assertEquals(1080, socks.port)
        assertEquals("token-only", socks.password)
        assertNull(socks.extra[SERVER_EXTRA_USERNAME])
    }

    @Test
    fun `fetch labels configs with multiple proxy outbounds as multiconnect`() = runTest {
        val body = """
            {
              "remarks": "Auto",
              "outbounds": [
                { "protocol": "vless", "tag": "proxy-2" },
                {
                  "protocol": "trojan",
                  "tag": "proxy",
                  "settings": { "servers": [{ "address": "proxy.example", "port": 443, "password": "secret" }] }
                },
                { "protocol": "hysteria", "tag": "proxy-3" },
                { "protocol": "freedom", "tag": "direct" },
                { "protocol": "blackhole", "tag": "block" }
              ]
            }
        """.trimIndent()
        val fetcher = fetcherReturning(body, contentType = "application/json")

        val config = fetcher.fetchWithMetadata("https://subscriptions.example/json-auto").configs.single()

        assertEquals(Protocol.TROJAN, config.protocol)
        assertEquals("proxy.example", config.address)
        assertEquals("multi • 3 servers", config.endpointSummary())
    }

    @Test
    fun `fetch decodes base64 legacy subscription body`() = runTest {
        val link = "vless://uuid@example.com:443?encryption=none&type=tcp#Base64%20Server"
        val encoded = Base64.getEncoder().encodeToString(link.toByteArray())
        val fetcher = fetcherReturning(encoded, contentType = "text/plain")

        val subscription = fetcher.fetchWithMetadata("https://subscriptions.example/base64")

        val config = subscription.configs.single()
        assertEquals(Protocol.VLESS, config.protocol)
        assertEquals("Base64 Server", config.name)
        assertEquals("example.com", config.address)
        assertEquals(443, config.port)
        assertEquals("uuid", config.password)
        assertEquals("none", config.extra["encryption"])
        assertEquals(link, config.rawUri)
    }

    @Test
    fun `fetch reports HTTP status failures`() = runTest {
        val fetcher = fetcherReturning(
            body = "Forbidden",
            contentType = "text/plain",
            statusCode = 403,
        )

        val error = runCatching {
            fetcher.fetchWithMetadata("https://subscriptions.example/forbidden")
        }.exceptionOrNull()

        assertTrue(error is SubscriptionFetchException)
        error as SubscriptionFetchException
        assertEquals(SubscriptionFetchException.Reason.HTTP_STATUS, error.reason)
        assertEquals(403, error.statusCode)
    }

    @Test
    fun `fetch reports empty successful responses`() = runTest {
        val fetcher = fetcherReturning(body = "", contentType = "text/plain")

        val error = runCatching {
            fetcher.fetchWithMetadata("https://subscriptions.example/empty")
        }.exceptionOrNull()

        assertTrue(error is SubscriptionFetchException)
        error as SubscriptionFetchException
        assertEquals(SubscriptionFetchException.Reason.EMPTY_RESPONSE, error.reason)
        assertEquals(200, error.statusCode)
    }

    @Test
    fun `fetch rejects oversized responses with a declared length`() = runTest {
        assertTooLarge(fetcherReturning(body = oversizedBody(), contentType = "text/plain"))
    }

    @Test
    fun `fetch rejects oversized responses without a declared length`() = runTest {
        assertTooLarge(fetcherReturning(body = oversizedBody(), contentType = "text/plain", knownLength = false))
    }

    @Test
    fun `fetch accepts responses of unknown length under the cap`() = runTest {
        val fetcher = fetcherReturning(
            body = "vless://uuid@example.com:443?encryption=none&type=tcp#One",
            contentType = "text/plain",
            knownLength = false,
        )

        val fetched = fetcher.fetchWithMetadata("https://subscriptions.example/chunked")

        assertEquals(1, fetched.configs.size)
    }

    private fun oversizedBody(): String = "a".repeat((MAX_SUBSCRIPTION_BODY_BYTES + 1).toInt())

    private suspend fun assertTooLarge(fetcher: SubscriptionFetcher) {
        val error = runCatching {
            fetcher.fetchWithMetadata("https://subscriptions.example/huge")
        }.exceptionOrNull()

        assertTrue(error is SubscriptionFetchException)
        error as SubscriptionFetchException
        assertEquals(SubscriptionFetchException.Reason.RESPONSE_TOO_LARGE, error.reason)
    }

    @Test
    fun `fetch reports responses without supported configurations`() = runTest {
        val fetcher = fetcherReturning(body = "not a subscription", contentType = "text/plain")

        val error = runCatching {
            fetcher.fetchWithMetadata("https://subscriptions.example/unsupported")
        }.exceptionOrNull()

        assertTrue(error is SubscriptionFetchException)
        error as SubscriptionFetchException
        assertEquals(SubscriptionFetchException.Reason.UNSUPPORTED_CONTENT, error.reason)
        assertEquals(200, error.statusCode)
    }

    @Test
    fun `fetch parses json Hysteria outbound`() = runTest {
        val body = """
            {
              "remarks": "HY2 JSON",
              "outbounds": [
                {
                  "protocol": "hysteria",
                  "settings": {
                    "version": 2,
                    "address": "hy.example.com",
                    "port": 443
                  },
                  "streamSettings": {
                    "network": "hysteria",
                    "security": "tls",
                    "hysteriaSettings": { "version": 2, "auth": "authSecret" },
                    "tlsSettings": { "serverName": "real.example.com", "allowInsecure": true, "alpn": ["h3"] },
                    "finalmask": {
                      "udp": [
                        { "type": "salamander", "settings": { "password": "obfsSecret" } }
                      ],
                      "quicParams": {
                        "brutalUp": "100 mbps",
                        "udpHop": { "ports": "20000-30000", "interval": 30 }
                      }
                    }
                  }
                }
              ]
            }
        """.trimIndent()
        val fetcher = fetcherReturning(body, contentType = "application/json")

        val subscription = fetcher.fetchWithMetadata("https://subscriptions.example/json-hy2")

        val config = subscription.configs.single()
        assertEquals(Protocol.HYSTERIA2, config.protocol)
        assertEquals("HY2 JSON", config.name)
        assertEquals("hy.example.com", config.address)
        assertEquals(443, config.port)
        assertEquals("authSecret", config.password)
        assertEquals("hysteria", config.transport.type)
        assertEquals("tls", config.security.type)
        assertEquals("real.example.com", config.security.sni)
        assertEquals(listOf("h3"), config.security.alpn)
        assertEquals("true", config.extra[SERVER_EXTRA_HYSTERIA_INSECURE])
        assertEquals("salamander", config.extra[SERVER_EXTRA_HYSTERIA_OBFS])
        assertEquals("obfsSecret", config.extra[SERVER_EXTRA_HYSTERIA_OBFS_PASSWORD])
        assertEquals("100 mbps", config.extra[SERVER_EXTRA_HYSTERIA_UP])
        assertEquals("20000-30000", config.extra[SERVER_EXTRA_HYSTERIA_UDP_HOP_PORTS])
        assertTrue(config.rawConfigJson.isNotBlank())
    }

    @Test
    fun `fetch derives HTTP SOCKS and WireGuard json outbounds`() = runTest {
        val body = """
            [
              {
                "remarks": "HTTP JSON",
                "outbounds": [{
                  "protocol": "http",
                  "settings": { "address": "http.example", "port": 8080, "user": "alice", "pass": "secret" }
                }]
              },
              {
                "remarks": "SOCKS JSON",
                "outbounds": [{
                  "protocol": "socks",
                  "settings": { "address": "socks.example", "port": 1080 }
                }]
              },
              {
                "remarks": "WireGuard JSON",
                "outbounds": [{
                  "protocol": "wireguard",
                  "settings": {
                    "secretKey": "private-key",
                    "address": ["172.16.0.2/32"],
                    "peers": [{
                      "endpoint": "[2001:db8::1]:51820",
                      "publicKey": "public-key"
                    }]
                  }
                }]
              }
            ]
        """.trimIndent()
        val configs = fetcherReturning(body, contentType = "application/json")
            .fetchWithMetadata("https://subscriptions.example/json-proxies")
            .configs

        assertEquals(listOf(Protocol.HTTP, Protocol.SOCKS, Protocol.WIREGUARD), configs.map { it.protocol })
        assertEquals("alice", configs[0].extra[SERVER_EXTRA_USERNAME])
        assertEquals("secret", configs[0].password)
        assertEquals("socks.example", configs[1].address)
        assertEquals("2001:db8::1", configs[2].address)
        assertEquals(51820, configs[2].port)
        assertEquals("private-key", configs[2].password)
        assertEquals("public-key", configs[2].extra[SERVER_EXTRA_WIREGUARD_PUBLIC_KEY])
        assertEquals("172.16.0.2/32", configs[2].extra[SERVER_EXTRA_WIREGUARD_ADDRESS])
    }

    @Test
    fun `cleartext subscription url is rejected before any request is sent`() = runTest {
        val requests = mutableListOf<Request>()
        val fetcher = requestAwareFetcher(requests) { TestResponse("", "text/plain") }

        val error = runCatching {
            fetcher.fetchWithMetadata("http://subscriptions.example/sub")
        }.exceptionOrNull()

        assertTrue(error is SubscriptionFetchException)
        assertEquals(
            SubscriptionFetchException.Reason.INSECURE_TRANSPORT,
            (error as SubscriptionFetchException).reason,
        )
        assertTrue(requests.isEmpty())
    }

    @Test
    fun `insecure updates allow cleartext subscription url`() = runTest {
        val requests = mutableListOf<Request>()
        val fetcher = requestAwareFetcher(requests) {
            TestResponse("vless://uuid@example.com:443?encryption=none&type=tcp#Node", "text/plain")
        }

        val subscription = fetcher.fetchWithMetadata(
            url = "http://subscriptions.example/sub",
            allowInsecureUpdates = true,
        )

        assertEquals(1, subscription.configs.size)
        assertEquals("http", requests.single().url.scheme)
    }

    @Test
    fun `insecure updates allow an untrusted certificate for the matching host`() = runTest {
        val certificate = HeldCertificate.Builder()
            .addSubjectAlternativeName("localhost")
            .build()
        val serverCertificates = HandshakeCertificates.Builder()
            .heldCertificate(certificate)
            .build()

        MockWebServer().use { server ->
            server.useHttps(serverCertificates.sslSocketFactory())
            server.enqueue(MockResponse(body = "vless://uuid@example.com:443?encryption=none&type=tcp#Node"))
            server.start()

            val subscription = SubscriptionFetcher(DirectHttpClient(OkHttpClient()), testDeviceIdentity, testPlatform).fetchWithMetadata(
                url = server.url("/sub").toString(),
                allowInsecureUpdates = true,
            )

            assertEquals(1, subscription.configs.size)
        }
    }

    @Test
    fun `strict updates reject an untrusted certificate`() = runTest {
        val certificate = HeldCertificate.Builder()
            .addSubjectAlternativeName("localhost")
            .build()
        val serverCertificates = HandshakeCertificates.Builder()
            .heldCertificate(certificate)
            .build()

        MockWebServer().use { server ->
            server.useHttps(serverCertificates.sslSocketFactory())
            server.enqueue(MockResponse(body = "vless://uuid@example.com:443?encryption=none&type=tcp#Node"))
            server.start()
            val client = OkHttpClient.Builder()
                .dns { listOf(InetAddress.getByName("127.0.0.1")) }
                .build()

            val error = runCatching {
                SubscriptionFetcher(DirectHttpClient(client), testDeviceIdentity, testPlatform).fetchWithMetadata(server.url("/sub").toString())
            }.exceptionOrNull()

            assertTrue(error is javax.net.ssl.SSLHandshakeException)
        }
    }

    @Test
    fun `insecure updates accept a certificate for the wrong host`() = runTest {
        val certificate = HeldCertificate.Builder()
            .commonName("wrong.example")
            .addSubjectAlternativeName("wrong.example")
            .build()
        val serverCertificates = HandshakeCertificates.Builder()
            .heldCertificate(certificate)
            .build()

        MockWebServer().use { server ->
            server.useHttps(serverCertificates.sslSocketFactory())
            server.enqueue(MockResponse(body = "vless://uuid@example.com:443?encryption=none&type=tcp#Node"))
            server.start()
            val client = OkHttpClient.Builder()
                .dns { listOf(InetAddress.getByName("127.0.0.1")) }
                .build()

            val subscription = SubscriptionFetcher(DirectHttpClient(client), testDeviceIdentity, testPlatform).fetchWithMetadata(
                url = server.url("/sub").toString(),
                allowInsecureUpdates = true,
            )

            assertEquals(1, subscription.configs.size)
        }
    }

    @Test
    fun `unfollowed redirect to cleartext is reported as insecure transport`() = runTest {
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(OkHttpProtocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .headers(Headers.headersOf("location", "http://subscriptions.example/moved"))
                    .body("".toResponseBody("text/plain".toMediaType()))
                    .build()
            }
            .build()
        val fetcher = SubscriptionFetcher(DirectHttpClient(client), testDeviceIdentity, testPlatform)

        val error = runCatching {
            fetcher.fetchWithMetadata("https://subscriptions.example/sub")
        }.exceptionOrNull()

        assertTrue(error is SubscriptionFetchException)
        assertEquals(
            SubscriptionFetchException.Reason.INSECURE_TRANSPORT,
            (error as SubscriptionFetchException).reason,
        )
    }

    private fun fetcherReturning(
        body: String,
        contentType: String,
        statusCode: Int = 200,
        knownLength: Boolean = true,
        headers: Map<String, String> = emptyMap(),
    ): SubscriptionFetcher {
        val responseHeaders = Headers.Builder()
            .add("content-type", contentType)
            .apply { headers.forEach { (name, value) -> add(name, value) } }
            .build()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(OkHttpProtocol.HTTP_1_1)
                    .code(statusCode)
                    .message(if (statusCode == 200) "OK" else "Error")
                    .headers(responseHeaders)
                    .body(
                        if (knownLength) {
                            body.toResponseBody(contentType.toMediaType())
                        } else {
                            Buffer().writeUtf8(body).asResponseBody(contentType.toMediaType(), contentLength = -1)
                        },
                    )
                    .build()
            }
            .build()
        return SubscriptionFetcher(DirectHttpClient(client), testDeviceIdentity, testPlatform)
    }

    @Test
    fun `auto identity sends material user agent and device headers`() = runTest {
        val capture = RequestCapture()
        val fetcher = capturingFetcher(capture)

        fetcher.fetchWithMetadata("https://subscriptions.example/auto", SubscriptionRequestIdentity())

        val request = requireNotNull(capture.request)
        assertEquals("Material Xray/test (Android 14; Google Pixel 8)", request.header("User-Agent"))
        assertEquals("Android", request.header("x-device-os"))
        assertTrue(request.header("x-hwid").orEmpty().isNotBlank())
    }

    @Test
    fun `prefer json fetches json endpoint and preserves query parameters`() = runTest {
        val requests = mutableListOf<Request>()
        val jsonBody = """
            {
              "remarks": "JSON Server",
              "outbounds": [{"protocol":"vless","settings":{"vnext":[{"address":"json.example","port":443,"users":[{"id":"uuid"}]}]}}]
            }
        """.trimIndent()
        val fetcher = requestAwareFetcher(requests) { request ->
            assertEquals("token=value", request.url.encodedQuery)
            TestResponse(jsonBody, "application/json")
        }

        val subscription = fetcher.fetchWithMetadata(
            url = "https://subscriptions.example/base?token=value",
            preferJson = true,
        )

        assertEquals(listOf("/base/json"), requests.map { it.url.encodedPath })
        assertEquals("json.example", subscription.configs.single().address)
    }

    @Test
    fun `prefer json falls back to base url when json endpoint is empty`() = runTest {
        val requests = mutableListOf<Request>()
        val fetcher = requestAwareFetcher(requests) { request ->
            if (request.url.encodedPath.endsWith("/json")) {
                TestResponse("", "application/json")
            } else {
                TestResponse("vless://uuid@base.example:443?encryption=none&type=tcp#Base", "text/plain")
            }
        }

        val subscription = fetcher.fetchWithMetadata(
            url = "https://subscriptions.example/base",
            preferJson = true,
        )

        assertEquals(listOf("/base/json", "/base"), requests.map { it.url.encodedPath })
        assertEquals("base.example", subscription.configs.single().address)
    }

    @Test
    fun `prefer json falls back to base url when json endpoint is broken`() = runTest {
        val requests = mutableListOf<Request>()
        val fetcher = requestAwareFetcher(requests) { request ->
            if (request.url.encodedPath.endsWith("/json")) {
                TestResponse("{broken", "application/json")
            } else {
                TestResponse("vless://uuid@base.example:443?encryption=none&type=tcp#Base", "text/plain")
            }
        }

        val subscription = fetcher.fetchWithMetadata(
            url = "https://subscriptions.example/base",
            preferJson = true,
        )

        assertEquals(listOf("/base/json", "/base"), requests.map { it.url.encodedPath })
        assertEquals("base.example", subscription.configs.single().address)
    }

    @Test
    fun `prefer json falls back to base url when json endpoint is not found`() = runTest {
        val requests = mutableListOf<Request>()
        val fetcher = requestAwareFetcher(requests) { request ->
            if (request.url.encodedPath.endsWith("/json")) {
                TestResponse("Not found", "text/plain", code = 404)
            } else {
                TestResponse("vless://uuid@base.example:443?encryption=none&type=tcp#Base", "text/plain")
            }
        }

        val subscription = fetcher.fetchWithMetadata(
            url = "https://subscriptions.example/base",
            preferJson = true,
        )

        assertEquals(listOf("/base/json", "/base"), requests.map { it.url.encodedPath })
        assertEquals("base.example", subscription.configs.single().address)
    }

    @Test
    fun `prefer json fails instead of taking share links when json endpoint is unreachable`() = runTest {
        val requests = mutableListOf<Request>()
        val fetcher = requestAwareFetcher(requests) { request ->
            if (request.url.encodedPath.endsWith("/json")) throw SocketTimeoutException("timeout")
            TestResponse("vless://uuid@base.example:443?encryption=none&type=tcp#Base", "text/plain")
        }

        val error = runCatching {
            fetcher.fetchWithMetadata(url = "https://subscriptions.example/base", preferJson = true)
        }.exceptionOrNull()

        assertTrue(error is SocketTimeoutException)
        assertEquals(listOf("/base/json", "/base"), requests.map { it.url.encodedPath })
    }

    @Test
    fun `prefer json fails instead of taking share links on transient json status`() = runTest {
        listOf(429, 503).forEach { code ->
            val requests = mutableListOf<Request>()
            val fetcher = requestAwareFetcher(requests) { request ->
                if (request.url.encodedPath.endsWith("/json")) {
                    TestResponse("busy", "text/plain", code = code)
                } else {
                    TestResponse("vless://uuid@base.example:443?encryption=none&type=tcp#Base", "text/plain")
                }
            }

            val error = runCatching {
                fetcher.fetchWithMetadata(url = "https://subscriptions.example/base", preferJson = true)
            }.exceptionOrNull()

            assertEquals(code, (error as SubscriptionFetchException).statusCode)
            assertEquals(listOf("/base/json", "/base"), requests.map { it.url.encodedPath })
        }
    }

    @Test
    fun `prefer json takes share links after a failing json endpoint when no json profiles are held`() = runTest {
        listOf(null, 429, 502).forEach { code ->
            val requests = mutableListOf<Request>()
            val fetcher = requestAwareFetcher(requests) { request ->
                when {
                    !request.url.encodedPath.endsWith("/json") -> TestResponse("vless://uuid@base.example:443?encryption=none&type=tcp#Base", "text/plain")
                    code == null -> throw SocketTimeoutException("timeout")
                    else -> TestResponse("", "text/plain", code = code)
                }
            }

            val subscription = fetcher.fetchWithMetadata(url = "https://subscriptions.example/base", preferJson = true, protectJsonProfiles = false)

            assertEquals("Base", subscription.configs.single().name)
            assertEquals(listOf("/base/json", "/base"), requests.map { it.url.encodedPath })
        }
    }

    @Test
    fun `prefer json takes json profiles from the saved url after a failing json endpoint`() = runTest {
        val requests = mutableListOf<Request>()
        val fetcher = requestAwareFetcher(requests) { request ->
            if (request.url.encodedPath.endsWith("/json")) {
                TestResponse("", "text/plain", code = 502)
            } else {
                TestResponse("""{"remarks":"Base","outbounds":[{"protocol":"trojan","settings":{"servers":[{"address":"base.example","port":443,"password":"secret"}]}}]}""", "application/json")
            }
        }

        val subscription = fetcher.fetchWithMetadata(url = "https://subscriptions.example/base", preferJson = true)

        assertEquals("Base", subscription.configs.single().name)
        assertEquals(listOf("/base/json", "/base"), requests.map { it.url.encodedPath })
    }

    @Test
    fun `disabled json preference fetches only saved url`() = runTest {
        val requests = mutableListOf<Request>()
        val fetcher = requestAwareFetcher(requests) {
            TestResponse("vless://uuid@base.example:443?encryption=none&type=tcp#Base", "text/plain")
        }

        fetcher.fetchWithMetadata(
            url = "https://subscriptions.example/base",
            preferJson = false,
        )

        assertEquals(listOf("/base"), requests.map { it.url.encodedPath })
    }

    @Test
    fun `auto identity omits hwid when disabled`() = runTest {
        val capture = RequestCapture()
        val fetcher = capturingFetcher(capture)

        fetcher.fetchWithMetadata(
            "https://subscriptions.example/auto-no-hwid",
            SubscriptionRequestIdentity(sendHardwareId = false),
        )

        assertNull(requireNotNull(capture.request).header("x-hwid"))
    }

    @Test
    fun `happ identity sends happ user agent`() = runTest {
        val capture = RequestCapture()
        val fetcher = capturingFetcher(capture)

        fetcher.fetchWithMetadata(
            "https://subscriptions.example/happ",
            SubscriptionRequestIdentity(mode = SubscriptionUserAgentMode.HAPP),
        )

        val request = requireNotNull(capture.request)
        assertEquals(HAPP_USER_AGENT, request.header("User-Agent"))
        assertEquals("Android", request.header("x-device-os"))
        assertTrue(request.header("x-hwid").orEmpty().isNotBlank())
    }

    @Test
    fun `custom identity sends custom user agent and headers without device headers`() = runTest {
        val capture = RequestCapture()
        val fetcher = capturingFetcher(capture)

        fetcher.fetchWithMetadata(
            "https://subscriptions.example/custom",
            SubscriptionRequestIdentity(
                mode = SubscriptionUserAgentMode.CUSTOM,
                customUserAgent = "MyClient/2.0",
                customHeaders = listOf(SubscriptionHeader("X-Test", "abc")),
            ),
        )

        val request = requireNotNull(capture.request)
        assertEquals("MyClient/2.0", request.header("User-Agent"))
        assertEquals("abc", request.header("X-Test"))
        assertNull(request.header("x-device-os"))
        // HWID toggle is on by default, so it is still appended in custom mode.
        assertTrue(request.header("x-hwid").orEmpty().isNotBlank())
    }

    @Test
    fun `custom identity preserves user provided hwid header`() = runTest {
        val capture = RequestCapture()
        val fetcher = capturingFetcher(capture)

        fetcher.fetchWithMetadata(
            "https://subscriptions.example/custom-hwid",
            SubscriptionRequestIdentity(
                mode = SubscriptionUserAgentMode.CUSTOM,
                customUserAgent = "MyClient/2.0",
                customHeaders = listOf(SubscriptionHeader("x-hwid", "custom-device")),
            ),
        )

        assertEquals("custom-device", requireNotNull(capture.request).header("x-hwid"))
    }

    @Test
    fun `body comment headers extract known keys and ignore unknown lines`() {
        val body = """
            #profile-title: Test Panel
            # profile-update-interval: 12
            #SUBSCRIPTION-USERINFO: upload=1; download=2; total=3; expire=4
            #created-by: some panel
            #no-colon-line
            vless://uuid@example.com:443?encryption=none&type=tcp#Node
        """.trimIndent()

        val headers = SubscriptionBodyComments.parse(body)

        assertEquals("Test Panel", headers["profile-title"])
        assertEquals("12", headers["profile-update-interval"])
        assertEquals("upload=1; download=2; total=3; expire=4", headers["subscription-userinfo"])
        assertNull(headers["created-by"])
        assertEquals(3, headers.size)
    }

    @Test
    fun `body comment headers accept routing key`() {
        val body = """
            #routing: happ://routing/add/eyJCbG9jayI6WyJleGFtcGxlLmNvbSJdfQ==
            vless://uuid@example.com:443?encryption=none&type=tcp#Node
        """.trimIndent()

        val headers = SubscriptionBodyComments.parse(body)

        assertEquals("happ://routing/add/eyJCbG9jayI6WyJleGFtcGxlLmNvbSJdfQ==", headers["routing"])
    }

    @Test
    fun `body comment headers accept routing enable key`() {
        val body = """
            #routing-enable: 0
            vless://uuid@example.com:443?encryption=none&type=tcp#Node
        """.trimIndent()

        val headers = SubscriptionBodyComments.parse(body)

        assertEquals("0", headers["routing-enable"])
    }

    @Test
    fun `body comment headers keep non-ascii values`() {
        val body = """
            #profile-title: Мой VPN
            vless://uuid@example.com:443?encryption=none&type=tcp#Node
        """.trimIndent()

        val headers = SubscriptionBodyComments.parse(body)

        assertEquals("Мой VPN", headers["profile-title"])
    }

    @Test
    fun `merged headers keep non-ascii response header values`() {
        val responseHeaders = Headers.Builder()
            .addUnsafeNonAscii("profile-title", "Титул из заголовка")
            .build()
        val bodyHeaders = SubscriptionBodyComments.parse("#per-app-proxy-list: com.example.one")

        val merged = SubscriptionBodyComments.merge(responseHeaders, bodyHeaders)

        assertEquals("Титул из заголовка", merged["profile-title"])
    }

    @Test
    fun `merged headers union per app proxy list from both sources`() {
        val responseHeaders = Headers.headersOf("per-app-proxy-list", "com.example.one")
        val bodyHeaders = SubscriptionBodyComments.parse("#per-app-proxy-list: com.example.two")

        val merged = SubscriptionBodyComments.merge(responseHeaders, bodyHeaders)

        assertEquals(listOf("com.example.two", "com.example.one"), merged.values("per-app-proxy-list"))
    }

    @Test
    fun `fetch reads metadata from body comments`() = runTest {
        val fetcher = capturingFetcher(
            capture = RequestCapture(),
            body = """
                #profile-title: Comment Panel
                #subscription-userinfo: upload=11; download=22; total=33; expire=1700000000
                #support-url: https://t.me/example
                vless://uuid@example.com:443?encryption=none&type=tcp#Node
            """.trimIndent(),
        )

        val fetched = fetcher.fetchWithMetadata("https://subscriptions.example/comments")

        assertEquals("Comment Panel", fetched.metadata.profileTitle)
        assertEquals(11L, fetched.metadata.subscriptionUserInfo?.upload)
        assertEquals("https://t.me/example", fetched.metadata.supportUrl)
        assertEquals(1, fetched.configs.size)
    }

    @Test
    fun `fetch reads metadata from comments inside base64 body`() = runTest {
        val body = Base64.getEncoder().encodeToString(
            """
                #profile-title: Encoded Panel
                vless://uuid@example.com:443?encryption=none&type=tcp#Node
            """.trimIndent().toByteArray(),
        )
        val fetcher = capturingFetcher(
            capture = RequestCapture(),
            body = body,
            contentType = "application/octet-stream",
        )

        val fetched = fetcher.fetchWithMetadata("https://subscriptions.example/base64-comments")

        assertEquals("Encoded Panel", fetched.metadata.profileTitle)
        assertEquals(1, fetched.configs.size)
    }

    @Test
    fun `response headers win over body comment metadata`() = runTest {
        val capture = RequestCapture()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                capture.request = chain.request()
                Response.Builder()
                    .request(chain.request())
                    .protocol(OkHttpProtocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .headers(Headers.headersOf("profile-title", "Header Title"))
                    .body(
                        """
                            #profile-title: Comment Title
                            vless://uuid@example.com:443?encryption=none&type=tcp#Node
                        """.trimIndent().toResponseBody("text/plain".toMediaType()),
                    )
                    .build()
            }
            .build()

        val fetched = SubscriptionFetcher(DirectHttpClient(client), testDeviceIdentity, testPlatform).fetchWithMetadata("https://subscriptions.example/precedence")

        assertEquals("Header Title", fetched.metadata.profileTitle)
    }

    @Test
    fun `required hwid in body comments blocks adding before consent`() = runTest {
        val capture = RequestCapture()
        val fetcher = capturingFetcher(capture, body = "#subscription-always-hwid-enable: true\nvless://uuid@node.example:443#Node")
        try {
            fetcher.fetchWithMetadata("https://example.com/sub", SubscriptionRequestIdentity(sendHardwareId = false), requireHardwareIdConsent = true)
            org.junit.Assert.fail("Expected hardware ID consent")
        } catch (_: SubscriptionHardwareIdRequiredException) {
            assertNull(requireNotNull(capture.request).header("x-hwid"))
        }
    }

    @Test
    fun `global hwid off also omits a custom hwid header`() = runTest {
        val capture = RequestCapture()
        capturingFetcher(capture).fetchWithMetadata(
            "https://example.com/sub",
            SubscriptionRequestIdentity(mode = SubscriptionUserAgentMode.CUSTOM, sendHardwareId = false, customHeaders = listOf(SubscriptionHeader("X-Hwid", "custom-device"))),
        )
        assertNull(requireNotNull(capture.request).header("x-hwid"))
    }

    @Test
    fun `body metadata on rejected response can request hwid consent`() = runTest {
        var captured: Request? = null
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            captured = chain.request()
            Response.Builder().request(chain.request()).protocol(OkHttpProtocol.HTTP_1_1)
                .code(403).message("HWID required")
                .body("#subscription-always-hwid-enable: true".toResponseBody())
                .build()
        }.build()
        try {
            SubscriptionFetcher(DirectHttpClient(client), testDeviceIdentity, testPlatform).fetchWithMetadata(
                "https://example.com/sub",
                SubscriptionRequestIdentity(sendHardwareId = false),
                requireHardwareIdConsent = true,
            )
            org.junit.Assert.fail("Expected HWID consent")
        } catch (_: SubscriptionHardwareIdRequiredException) {
            assertNull(requireNotNull(captured).header("x-hwid"))
        }
    }

    private class RequestCapture {
        @Volatile
        var request: Request? = null
    }

    private data class TestResponse(
        val body: String,
        val contentType: String,
        val code: Int = 200,
    )

    private fun requestAwareFetcher(
        requests: MutableList<Request>,
        responseFor: (Request) -> TestResponse,
    ): SubscriptionFetcher {
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                requests += request
                val response = responseFor(request)
                Response.Builder()
                    .request(request)
                    .protocol(OkHttpProtocol.HTTP_1_1)
                    .code(response.code)
                    .message("OK")
                    .headers(Headers.headersOf("content-type", response.contentType))
                    .body(response.body.toResponseBody(response.contentType.toMediaType()))
                    .build()
            }
            .build()
        return SubscriptionFetcher(DirectHttpClient(client), testDeviceIdentity, testPlatform)
    }

    private fun capturingFetcher(
        capture: RequestCapture,
        body: String = "vless://uuid@example.com:443?encryption=none&type=tcp#Captured",
        contentType: String = "text/plain",
        deviceIdentity: SubscriptionDeviceIdentity = testDeviceIdentity,
    ): SubscriptionFetcher {
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                capture.request = chain.request()
                Response.Builder()
                    .request(chain.request())
                    .protocol(OkHttpProtocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .headers(Headers.headersOf("content-type", contentType))
                    .body(body.toResponseBody(contentType.toMediaType()))
                    .build()
            }
            .build()
        return SubscriptionFetcher(DirectHttpClient(client), deviceIdentity, testPlatform)
    }
}
