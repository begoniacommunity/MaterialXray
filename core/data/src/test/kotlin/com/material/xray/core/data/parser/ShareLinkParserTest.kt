package com.material.xray.core.data.parser

import com.material.xray.core.model.Protocol
import com.material.xray.core.model.SERVER_EXTRA_USERNAME
import com.material.xray.core.model.SERVER_EXTRA_WIREGUARD_ADDRESS
import com.material.xray.core.model.SERVER_EXTRA_WIREGUARD_MTU
import com.material.xray.core.model.SERVER_EXTRA_WIREGUARD_PUBLIC_KEY
import com.material.xray.core.model.SERVER_EXTRA_WIREGUARD_RESERVED
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareLinkParserTest {
    @org.junit.Test
    fun `certificate pins survive VLESS Trojan and VMess link imports`() {
        val pin = "ab".repeat(32)
        val vmess = java.util.Base64.getEncoder().encodeToString("""{"add":"example.com","port":"443","id":"id","tls":"tls","pcs":"$pin"}""".toByteArray())
        listOf("vless://id@example.com:443?security=tls&pcs=$pin", "trojan://secret@example.com:443?pcs=$pin", "vmess://$vmess").forEach { link ->
            org.junit.Assert.assertEquals(listOf(pin), ShareLinkParser().parse(link)?.security?.pinnedPeerCertSha256)
        }
        org.junit.Assert.assertNull(ShareLinkParser().parse("vless://id@example.com:443?security=tls&pcs=invalid"))
    }

    private val parser = ShareLinkParser()

    @Test
    fun `dispatch supported share link schemes`() {
        val json = """{"v":"2","ps":"Tokyo","add":"1.2.3.4","port":"443","id":"abc-def","aid":"0","net":"ws","type":"none","host":"example.com","path":"/ws","tls":"tls","sni":"example.com"}"""
        val encoded = java.util.Base64.getEncoder().encodeToString(json.toByteArray())
        val methodPassword = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString("aes-256-gcm:testpassword".toByteArray())

        mapOf(
            "vless://uuid@example.com:443" to Protocol.VLESS,
            "vmess://$encoded" to Protocol.VMESS,
            "trojan://secret@example.com:443" to Protocol.TROJAN,
            "ss://$methodPassword@1.2.3.4:8388" to Protocol.SHADOWSOCKS,
            "hysteria2://secret@example.com:443" to Protocol.HYSTERIA2,
            "http://user:pass@example.com:8080#HTTP" to Protocol.HTTP,
            "https://user:pass@example.com:8443#HTTPS" to Protocol.HTTP,
            "socks5://example.com:1080#Name" to Protocol.SOCKS,
            "wg://key@example.com:51820?publickey=pub&address=10.0.0.2%2F32" to Protocol.WIREGUARD,
        ).forEach { (uri, protocol) ->
            assertEquals(uri, protocol, parser.parse(uri)?.protocol)
        }
    }

    @Test
    fun `parse HTTP and SOCKS links from subscription body`() {
        val socksCredentials = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString("socks-user:socks-pass".toByteArray())
        val configs = parser.parseMultiple(
            """
            https://http-user:http%3Apass@proxy.example.com:8443#HTTP%20Proxy
            socks://$socksCredentials@socks.example.com:1080#SOCKS%20Proxy
            """.trimIndent(),
        )

        assertEquals(2, configs.size)
        assertEquals(Protocol.HTTP, configs[0].protocol)
        assertEquals("http-user", configs[0].extra[SERVER_EXTRA_USERNAME])
        assertEquals("http:pass", configs[0].password)
        assertEquals("tls", configs[0].security.type)
        assertEquals(Protocol.SOCKS, configs[1].protocol)
        assertEquals("socks-user", configs[1].extra[SERVER_EXTRA_USERNAME])
        assertEquals("socks-pass", configs[1].password)
    }

    @Test
    fun `parse HTTP proxy with default port from subscription body`() {
        val config = parser.parseMultiple("http://proxy.example.com#HTTP").single()

        assertEquals(Protocol.HTTP, config.protocol)
        assertEquals(80, config.port)
    }

    @Test
    fun `parse legacy whole-payload SOCKS link from subscription body`() {
        val payload = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString("alice:secret@socks.example.com:1080".toByteArray())

        val config = parser.parseMultiple("socks://$payload#Legacy%20SOCKS").single()

        assertEquals(Protocol.SOCKS, config.protocol)
        assertEquals("socks.example.com", config.address)
        assertEquals("alice", config.extra[SERVER_EXTRA_USERNAME])
        assertEquals("secret", config.password)
        assertEquals("Legacy SOCKS", config.name)
    }

    @Test
    fun `parse standard Base64 SOCKS credentials containing slash`() {
        val credentials = java.util.Base64.getEncoder().encodeToString("alice:???".toByteArray())
        assertTrue('/' in credentials)

        val config = parser.parseMultiple("socks://$credentials@socks.example.com:1080").single()

        assertEquals("alice", config.extra[SERVER_EXTRA_USERNAME])
        assertEquals("???", config.password)
    }

    @Test
    fun `parse WireGuard link from subscription body`() {
        val uri = "wireguard://private%2Bkey%3D@[2001:db8::1]:51820" +
            "?publickey=public%2Bkey%3D&address=172.16.0.2%2F32%2C2606%3A4700%3A110%3A%3A2%2F128" +
            "&mtu=1280&reserved=1%2C2%2C3#WireGuard%20Proxy"

        val config = parser.parseMultiple(uri).single()

        assertEquals(Protocol.WIREGUARD, config.protocol)
        assertEquals("2001:db8::1", config.address)
        assertEquals(51820, config.port)
        assertEquals("private+key=", config.password)
        assertEquals("public+key=", config.extra[SERVER_EXTRA_WIREGUARD_PUBLIC_KEY])
        assertEquals("172.16.0.2/32,2606:4700:110::2/128", config.extra[SERVER_EXTRA_WIREGUARD_ADDRESS])
        assertEquals("1280", config.extra[SERVER_EXTRA_WIREGUARD_MTU])
        assertEquals("1,2,3", config.extra[SERVER_EXTRA_WIREGUARD_RESERVED])
        assertEquals("WireGuard Proxy", config.name)
    }

    @Test
    fun `parse direct HTTP and HTTPS proxy links`() {
        val http = requireNotNull(parser.parse("http://user:http%3Apass@1.2.3.4:8080#UK Proxy"))
        assertEquals(Protocol.HTTP, http.protocol)
        assertEquals("1.2.3.4", http.address)
        assertEquals(8080, http.port)
        assertEquals("user", http.extra[SERVER_EXTRA_USERNAME])
        assertEquals("http:pass", http.password)
        assertEquals("none", http.security.type)
        assertEquals("UK Proxy", http.name)

        val https = requireNotNull(parser.parse("https://[2001:db8::1]:8443#TLS%20IPv6"))
        assertEquals(Protocol.HTTP, https.protocol)
        assertEquals("2001:db8::1", https.address)
        assertEquals(8443, https.port)
        assertTrue(https.extra.isEmpty())
        assertEquals("", https.password)
        assertEquals("tls", https.security.type)
        assertEquals("TLS IPv6", https.name)

        val tokenOnly = requireNotNull(parser.parse("http://apikey@proxy.example.com:3128"))
        assertEquals("apikey", tokenOnly.extra[SERVER_EXTRA_USERNAME])
        assertEquals("", tokenOnly.password)

        val passwordOnlyHttp = requireNotNull(parser.parse("http://:secret-token@proxy.example.com:3128/"))
        assertTrue(passwordOnlyHttp.extra.isEmpty())
        assertEquals("secret-token", passwordOnlyHttp.password)
        assertEquals(3128, passwordOnlyHttp.port)

        val passwordOnlySocks = requireNotNull(parser.parse("socks5://:socks-token@socks.example.com:1080"))
        assertTrue(passwordOnlySocks.extra.isEmpty())
        assertEquals("socks-token", passwordOnlySocks.password)

        val trailingSlashHttps = requireNotNull(parser.parse("https://proxy.example.com:8443/#Slash"))
        assertEquals("proxy.example.com", trailingSlashHttps.address)
        assertEquals(8443, trailingSlashHttps.port)
        assertEquals("tls", trailingSlashHttps.security.type)
        assertEquals("Slash", trailingSlashHttps.name)
    }

    @Test
    fun `direct HTTP parse rejects subscription URLs and invalid ports`() {
        listOf(
            "https://panel.example.com/sub/token",
            "https://panel.example.com:2096/sub/token",
            "https://panel.example.com:8443//",
            "https://panel.example.com:8443?token=abc",
            "https://panel.example.com:8443/?token=abc",
            "https://panel.example.com",
            "https://panel.example.com/",
            "http://proxy.example.com#HTTP",
            "http://example.com:0",
            "http://example.com:65536",
        ).forEach { url ->
            assertNull(url, parser.parse(url))
        }
        assertTrue(parser.parseMultiple("http://example.com:0\nhttps://example.com:65536").isEmpty())
    }

    @Test
    fun `parse unknown scheme returns null`() {
        assertNull(parser.parse("ftp://user:pass@example.com:21"))
    }

    @Test
    fun `parse malformed URI returns null`() {
        assertNull(parser.parse("vless://not-valid"))
    }
}
