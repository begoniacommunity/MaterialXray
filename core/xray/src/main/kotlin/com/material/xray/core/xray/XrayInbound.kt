package com.material.xray.core.xray

import com.material.xray.core.model.LocalProxySettings
import com.material.xray.core.model.SniffingMode
import com.material.xray.core.model.XrayRuntimeSettings
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

sealed interface XrayInbound {
    val tag: String

    data class Tun(
        val name: String,
        override val tag: String,
        val mtu: Int = XrayRuntimeSettings.DEFAULT_TUN_MTU,
    ) : XrayInbound

    data class Tproxy(
        val port: Int,
        override val tag: String,
        val allowIpv6: Boolean,
        val acceptNonLoopback: Boolean = false,
    ) : XrayInbound

    /** The user's local SOCKS5/HTTP proxy. */
    data class Mixed(
        val proxy: LocalProxySettings,
        override val tag: String = XRAY_LOCAL_PROXY_INBOUND_TAG,
    ) : XrayInbound

    /** Listens on [listenPath], the core's own name for the socket the app reaches at [path]. */
    data class PrivateHttp(
        val path: String,
        override val tag: String = XRAY_APP_HTTP_INBOUND_TAG,
        val listenPath: String = path,
    ) : XrayInbound

    /** Loopback UDP DNS inbound fed by the root `dnsproxyd` per-UID proxy daemon. */
    data class DnsProxy(
        val port: Int,
        override val tag: String = XRAY_DNS_PROXY_INBOUND_TAG,
    ) : XrayInbound
}

fun XrayInbound.toJson(sniffingMode: SniffingMode = SniffingMode.RouteOnly): JsonObject = when (this) {
    is XrayInbound.Tun -> buildTunInbound(name, tag, mtu, sniffingMode)
    is XrayInbound.Tproxy -> buildTproxyInbound(port, tag, allowIpv6, acceptNonLoopback, sniffingMode)
    is XrayInbound.PrivateHttp -> buildPrivateHttpInbound(listenPath, tag)
    is XrayInbound.Mixed -> buildMixedInbound(proxy.listenAddress, proxy.port, proxy.username, proxy.password, tag, sniffingMode)
    is XrayInbound.DnsProxy -> buildDnsProxyInbound(port, tag)
}

const val XRAY_APP_HTTP_INBOUND_TAG = "mxray-http-in"

const val XRAY_LOCAL_PROXY_INBOUND_TAG = "mxray-proxy-in"

/** Private HTTP inbound that generated configs always route to `proxy`, for the live latency reading. */
const val XRAY_LATENCY_PROBE_INBOUND_TAG = "mxray-probe-in"

/** Loopback UDP DNS inbound fed by the root `dnsproxyd` per-UID proxy daemon. */
const val XRAY_DNS_PROXY_INBOUND_TAG = "mxray-dns-in"

private fun buildDnsProxyInbound(
    port: Int,
    tag: String,
) = buildJsonObject {
    require(port in 1..65_535) { "Invalid DNS proxy port: $port" }
    put("listen", "127.0.0.1")
    put("port", port)
    put("protocol", "tunnel")
    put(
        "settings",
        buildJsonObject {
            put("address", "1.1.1.1")
            put("port", 53)
            put("allowedNetwork", "udp")
        },
    )
    put("tag", tag)
}
