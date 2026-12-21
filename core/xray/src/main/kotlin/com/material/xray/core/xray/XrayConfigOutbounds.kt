package com.material.xray.core.xray

import com.material.xray.core.common.text.decodeUriComponent
import com.material.xray.core.model.HTTP_HOST_TRANSPORTS
import com.material.xray.core.model.NON_PROXY_OUTBOUND_PROTOCOLS
import com.material.xray.core.model.Protocol
import com.material.xray.core.model.SERVER_EXTRA_HYSTERIA_CONGESTION
import com.material.xray.core.model.SERVER_EXTRA_HYSTERIA_DOWN
import com.material.xray.core.model.SERVER_EXTRA_HYSTERIA_OBFS
import com.material.xray.core.model.SERVER_EXTRA_HYSTERIA_OBFS_PACKET_SIZE
import com.material.xray.core.model.SERVER_EXTRA_HYSTERIA_OBFS_PASSWORD
import com.material.xray.core.model.SERVER_EXTRA_HYSTERIA_PIN_SHA256
import com.material.xray.core.model.SERVER_EXTRA_HYSTERIA_UDP_HOP_INTERVAL
import com.material.xray.core.model.SERVER_EXTRA_HYSTERIA_UDP_HOP_PORTS
import com.material.xray.core.model.SERVER_EXTRA_HYSTERIA_UDP_IDLE_TIMEOUT
import com.material.xray.core.model.SERVER_EXTRA_HYSTERIA_UP
import com.material.xray.core.model.SERVER_EXTRA_MLDSA65_VERIFY
import com.material.xray.core.model.SERVER_EXTRA_SPIDER_X
import com.material.xray.core.model.SERVER_EXTRA_USERNAME
import com.material.xray.core.model.SERVER_EXTRA_WIREGUARD_ADDRESS
import com.material.xray.core.model.SERVER_EXTRA_WIREGUARD_ALLOWED_IPS
import com.material.xray.core.model.SERVER_EXTRA_WIREGUARD_KEEP_ALIVE
import com.material.xray.core.model.SERVER_EXTRA_WIREGUARD_MTU
import com.material.xray.core.model.SERVER_EXTRA_WIREGUARD_PRESHARED_KEY
import com.material.xray.core.model.SERVER_EXTRA_WIREGUARD_PUBLIC_KEY
import com.material.xray.core.model.SERVER_EXTRA_WIREGUARD_RESERVED
import com.material.xray.core.model.SERVER_EXTRA_XHTTP_EXTRA
import com.material.xray.core.model.ServerConfig
import com.material.xray.core.model.SniffingMode
import com.material.xray.core.model.XrayOutbound
import com.material.xray.core.model.XrayRuntimeSettings
import com.material.xray.core.model.firstHttpHost
import com.material.xray.core.model.normalizeTransportAlpn
import com.material.xray.core.model.normalizedXrayTransportType
import java.net.URI
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal fun buildTunInbound(
    tunName: String,
    tag: String,
    mtu: Int = XrayRuntimeSettings.DEFAULT_TUN_MTU,
    sniffingMode: SniffingMode = SniffingMode.RouteOnly,
) = buildJsonObject {
    put("port", 0)
    put("protocol", "tun")
    put(
        "settings",
        buildJsonObject {
            put("name", tunName)
            put("MTU", mtu)
        },
    )
    put("sniffing", buildSniffing(sniffingMode))
    put("tag", tag)
}

internal fun buildTproxyInbound(
    port: Int,
    tag: String,
    allowIpv6: Boolean,
    acceptNonLoopback: Boolean = false,
    sniffingMode: SniffingMode = SniffingMode.RouteOnly,
) = buildJsonObject {
    require(port in 1..65_535) { "Invalid TPROXY port: $port" }
    put(
        "listen",
        if (allowIpv6) {
            "::"
        } else if (acceptNonLoopback) {
            "0.0.0.0"
        } else {
            "127.0.0.1"
        },
    )
    put("port", port)
    put("protocol", "tunnel")
    put(
        "settings",
        buildJsonObject {
            put("allowedNetwork", "tcp,udp")
            put("followRedirect", true)
        },
    )
    put("sniffing", buildSniffing(sniffingMode))
    put(
        "streamSettings",
        buildJsonObject {
            put(
                "sockopt",
                buildJsonObject {
                    put("tproxy", "tproxy")
                },
            )
        },
    )
    put("tag", tag)
}

/** One port for both SOCKS5 and HTTP clients, which Xray calls `mixed`; both are held to the same account. */
internal fun buildMixedInbound(
    listen: String,
    port: Int,
    username: String,
    password: String,
    tag: String,
    sniffingMode: SniffingMode = SniffingMode.RouteOnly,
) = buildJsonObject {
    require(port in 1..65_535) { "Invalid proxy port: $port" }
    put("listen", listen)
    put("port", port)
    put("protocol", "mixed")
    put(
        "settings",
        buildJsonObject {
            put("auth", "password")
            put(
                "accounts",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("user", username)
                            put("pass", password)
                        },
                    )
                },
            )
            put("udp", true)
        },
    )
    put("sniffing", buildSniffing(sniffingMode))
    put("tag", tag)
}

private fun buildSniffing(mode: SniffingMode) = buildJsonObject {
    put("enabled", true)
    if (mode == SniffingMode.RouteOnly) {
        put("routeOnly", true)
    }
    put(
        "destOverride",
        buildJsonArray {
            add("http")
            add("tls")
            add("quic")
            if (mode == SniffingMode.FakeDns) {
                add("fakedns")
            }
        },
    )
}

/** The socket is inside the app-private directory; group access lets the app reach a root-mode core, which shares its gid. */
internal fun buildPrivateHttpInbound(path: String, tag: String) = buildJsonObject {
    require(path.startsWith('/') && ',' !in path) { "Private HTTP socket path must be absolute" }
    put("listen", "$path,$PRIVATE_HTTP_SOCKET_MODE")
    put("protocol", "http")
    put("settings", buildJsonObject { put("allowTransparent", false) })
    put("tag", tag)
}

fun buildProxyOutbound(
    server: ServerConfig,
    fwmark: Int,
    physicalInterface: String?,
    tag: String,
    allowIpv6: Boolean = false,
    domainStrategyOverride: String? = null,
): JsonObject {
    if (server.rawConfigJson.isNotBlank()) {
        return buildRawProxyOutbound(server.rawConfigJson, fwmark, physicalInterface, tag, allowIpv6, domainStrategyOverride)
    }

    return buildJsonObject {
        put("tag", tag)
        put("protocol", server.protocol.scheme)
        put("settings", buildOutboundSettings(server))
        put("streamSettings", buildStreamSettings(server, fwmark, physicalInterface, allowIpv6, domainStrategyOverride))
    }
}

internal fun buildDirectOutbound(fwmark: Int, physicalInterface: String?, allowIpv6: Boolean = false) = buildJsonObject {
    put("tag", "direct")
    put("protocol", "freedom")
    put("streamSettings", buildJsonObject { put("sockopt", buildSockopt(fwmark, physicalInterface, allowIpv6)) })
}

internal fun buildDnsOutbound(fwmark: Int, physicalInterface: String?, allowIpv6: Boolean = false) = buildJsonObject {
    put("tag", "dns-out")
    put("protocol", "dns")
    put("settings", buildJsonObject {})
    put("streamSettings", buildJsonObject { put("sockopt", buildSockopt(fwmark, physicalInterface, allowIpv6)) })
}

internal const val OTHER_VPN_OUTBOUND_TAG = "other-vpn"

/** Reaches resolvers inside another app's VPN, which the protected outbounds above skip. */
internal fun buildOtherVpnOutbound(otherVpnDns: OtherVpnDns, allowIpv6: Boolean = false) = buildJsonObject {
    put("tag", OTHER_VPN_OUTBOUND_TAG)
    put("protocol", "freedom")
    put("streamSettings", buildJsonObject { put("sockopt", buildSockopt(otherVpnDns.socketMark, null, allowIpv6)) })
}

internal fun buildBlockOutbound() = buildJsonObject {
    put("tag", "block")
    put("protocol", "blackhole")
}

internal fun buildCoreOutbounds(
    defaultOutbound: XrayOutbound,
    proxyOutbound: JsonObject,
    directOutbound: JsonObject,
    dnsOutbound: JsonObject,
    blockOutbound: JsonObject,
    appProxyOutbounds: List<JsonObject>,
): List<JsonObject> {
    val coreOutbounds = mapOf(
        XrayOutbound.Proxy to proxyOutbound,
        XrayOutbound.Direct to directOutbound,
        XrayOutbound.Block to blockOutbound,
    )
    return buildList {
        add(coreOutbounds.getValue(defaultOutbound))
        appProxyOutbounds.forEach(::add)
        XrayOutbound.entries
            .filterNot { it == defaultOutbound }
            .forEach { add(coreOutbounds.getValue(it)) }
        add(dnsOutbound)
    }
}

// Android's protectedFromVpn fwmark bit, the one VpnService.protect() sets: these sockets skip
// other apps' VPNs and follow the underlying default network.
const val PROTECTED_FROM_VPN_MARK = 0x20000

// RFC 8305's recommended connection attempt delay.
private const val HAPPY_EYEBALLS_TRY_DELAY_MS = 250

internal fun buildSockopt(
    fwmark: Int,
    physicalInterface: String?,
    allowIpv6: Boolean = false,
    domainStrategyOverride: String? = null,
) = buildJsonObject {
    if (fwmark > 0) {
        put("mark", fwmark)
    }
    put("domainStrategy", domainStrategyOverride ?: if (allowIpv6) "UseIP" else "UseIPv4")
    if (allowIpv6) {
        // Without this Xray dials one of a host's addresses at random, so a lossy IPv6 path stalls
        // half the connections for seconds. Racing them caps that at the try delay.
        put(
            "happyEyeballs",
            buildJsonObject {
                put("tryDelayMs", HAPPY_EYEBALLS_TRY_DELAY_MS)
                put("prioritizeIPv6", true)
            },
        )
    }
    if (!physicalInterface.isNullOrBlank()) {
        put("interface", physicalInterface)
    }
}

private fun buildRawProxyOutbound(
    rawJson: String,
    fwmark: Int,
    physicalInterface: String?,
    tag: String,
    allowIpv6: Boolean,
    domainStrategyOverride: String? = null,
): JsonObject {
    val rawObject = Json.parseToJsonElement(rawJson).jsonObject
    val outbounds = rawObject["outbounds"]?.jsonArray?.mapNotNull { it as? JsonObject }.orEmpty()
    val candidate = outbounds.firstOrNull { outbound ->
        outbound["tag"]?.jsonPrimitive?.contentOrNull.equals("proxy", ignoreCase = true)
    } ?: outbounds.firstOrNull { outbound ->
        val protocol = outbound["protocol"]?.jsonPrimitive?.contentOrNull?.lowercase()
        protocol !in NON_PROXY_OUTBOUND_PROTOCOLS
    } ?: error("Raw JSON config has no proxy outbound")

    val outbound = candidate.toMutableMap()
    val stream = (outbound["streamSettings"] as? JsonObject)?.toMutableMap() ?: mutableMapOf()
    stream["sockopt"] = buildSockopt(fwmark, physicalInterface, allowIpv6, domainStrategyOverride)
    outbound["tag"] = JsonPrimitive(tag)
    outbound["streamSettings"] = JsonObject(stream)
    return JsonObject(outbound)
}

private fun buildOutboundSettings(server: ServerConfig): JsonObject = when (server.protocol) {
    Protocol.VLESS -> buildJsonObject {
        put(
            "vnext",
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("address", server.address)
                        put("port", server.port)
                        put(
                            "users",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("id", server.password)
                                        put("encryption", server.extra["encryption"] ?: "none")
                                        server.extra["flow"]?.let { put("flow", it) }
                                    },
                                )
                            },
                        )
                    },
                )
            },
        )
    }

    Protocol.VMESS -> buildJsonObject {
        put(
            "vnext",
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("address", server.address)
                        put("port", server.port)
                        put(
                            "users",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("id", server.password)
                                        put("alterId", server.extra["alterId"]?.toIntOrNull() ?: 0)
                                        put("security", "auto")
                                    },
                                )
                            },
                        )
                    },
                )
            },
        )
    }

    Protocol.TROJAN -> buildJsonObject {
        put(
            "servers",
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("address", server.address)
                        put("port", server.port)
                        put("password", server.password)
                    },
                )
            },
        )
    }

    Protocol.SHADOWSOCKS -> buildJsonObject {
        put(
            "servers",
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("address", server.address)
                        put("port", server.port)
                        put("method", server.extra["method"] ?: "aes-256-gcm")
                        put("password", server.password)
                    },
                )
            },
        )
    }

    Protocol.HYSTERIA2 -> buildJsonObject {
        put("version", 2)
        put("address", server.address)
        put("port", server.port)
    }

    Protocol.HTTP, Protocol.SOCKS -> buildJsonObject {
        put("address", server.address)
        put("port", server.port)
        val username = server.extra[SERVER_EXTRA_USERNAME].orEmpty()
        if (username.isNotEmpty() || server.password.isNotEmpty()) {
            put("user", username)
            put("pass", server.password)
        }
    }

    Protocol.WIREGUARD -> buildJsonObject {
        put("secretKey", server.password)
        put(
            "address",
            buildJsonArray {
                server.extra.csvValues(SERVER_EXTRA_WIREGUARD_ADDRESS).forEach(::add)
            },
        )
        put(
            "peers",
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("publicKey", server.extra[SERVER_EXTRA_WIREGUARD_PUBLIC_KEY].orEmpty())
                        put("endpoint", formatEndpoint(server.address, server.port))
                        server.extra[SERVER_EXTRA_WIREGUARD_PRESHARED_KEY]
                            ?.takeIf { it.isNotBlank() }
                            ?.let { put("preSharedKey", it) }
                        server.extra[SERVER_EXTRA_WIREGUARD_KEEP_ALIVE]?.toIntOrNull()?.let { put("keepAlive", it) }
                        server.extra.csvValues(SERVER_EXTRA_WIREGUARD_ALLOWED_IPS)
                            .takeIf { it.isNotEmpty() }
                            ?.let { allowedIps ->
                                put("allowedIPs", buildJsonArray { allowedIps.forEach(::add) })
                            }
                    },
                )
            },
        )
        server.extra[SERVER_EXTRA_WIREGUARD_MTU]?.toIntOrNull()?.let { put("mtu", it) }
        server.extra.csvValues(SERVER_EXTRA_WIREGUARD_RESERVED)
            .mapNotNull(String::toIntOrNull)
            .takeIf { it.size == 3 }
            ?.let { reserved -> put("reserved", buildJsonArray { reserved.forEach(::add) }) }
    }

    Protocol.RAW -> error("Raw JSON configs must be handled before outbound generation")
}

private fun Map<String, String>.csvValues(key: String): List<String> = get(key)
    ?.split(',')
    ?.map(String::trim)
    ?.filter(String::isNotEmpty)
    .orEmpty()

private fun formatEndpoint(address: String, port: Int): String = if (':' in address) "[$address]:$port" else "$address:$port"

private fun buildStreamSettings(
    server: ServerConfig,
    fwmark: Int,
    physicalInterface: String?,
    allowIpv6: Boolean,
    domainStrategyOverride: String? = null,
) = buildJsonObject {
    put("network", server.transport.type.normalizedXrayTransportType())
    put("security", server.security.type.trim().lowercase())
    put("sockopt", buildSockopt(fwmark, physicalInterface, allowIpv6, domainStrategyOverride))
    putSecuritySettings(server)
    putTransportSettings(server)
}

private fun JsonObjectBuilder.putSecuritySettings(server: ServerConfig) {
    val transportType = server.transport.type.trim().lowercase()
    when (server.security.type.trim().lowercase()) {
        "tls" -> put(
            "tlsSettings",
            buildJsonObject {
                val configuredAlpn = normalizeTransportAlpn(transportType, server.security.alpn)
                val alpn = if (server.protocol == Protocol.HYSTERIA2 && configuredAlpn.isEmpty()) {
                    listOf("h3")
                } else {
                    configuredAlpn
                }
                val fallbackSni = server.transport.host.firstHttpHost()
                    .takeIf { transportType in HTTP_HOST_TRANSPORTS }
                    .orEmpty()
                val serverName = server.security.sni.trim().ifEmpty { fallbackSni }
                if (serverName.isNotEmpty()) put("serverName", serverName)
                if (server.security.fingerprint.isNotBlank()) put("fingerprint", server.security.fingerprint.trim())
                if (alpn.isNotEmpty()) {
                    put("alpn", buildJsonArray { alpn.forEach { add(it) } })
                }
                val certificatePins = server.security.pinnedPeerCertSha256.joinToString(",")
                    .ifBlank { server.extra[SERVER_EXTRA_HYSTERIA_PIN_SHA256].orEmpty() }
                if (certificatePins.isNotBlank()) put("pinnedPeerCertSha256", certificatePins)
            },
        )

        "reality" -> put(
            "realitySettings",
            buildJsonObject {
                if (server.security.sni.isNotBlank()) put("serverName", server.security.sni.trim())
                if (server.security.fingerprint.isNotBlank()) put("fingerprint", server.security.fingerprint.trim())
                if (server.security.publicKey.isNotEmpty()) put("publicKey", server.security.publicKey)
                if (server.security.shortId.isNotEmpty()) put("shortId", server.security.shortId)
                server.extraOrRawUri(SERVER_EXTRA_MLDSA65_VERIFY, "pqv")?.let { put("mldsa65Verify", it) }
                server.extraOrRawUri(SERVER_EXTRA_SPIDER_X, "spx")?.let { put("spiderX", it) }
            },
        )
    }
}

private fun JsonObjectBuilder.putTransportSettings(server: ServerConfig) {
    when (server.transport.type.trim().lowercase()) {
        "ws" -> put(
            "wsSettings",
            buildJsonObject {
                if (server.transport.path.isNotEmpty()) put("path", server.transport.path)
                val host = server.transport.host.firstHttpHost()
                if (host.isNotEmpty()) put("host", host)
            },
        )

        "grpc" -> put(
            "grpcSettings",
            buildJsonObject {
                if (server.transport.serviceName.isNotEmpty()) put("serviceName", server.transport.serviceName)
            },
        )

        "xhttp" -> put(
            "xhttpSettings",
            buildJsonObject {
                if (server.transport.path.isNotEmpty()) put("path", server.transport.path)
                val host = server.transport.host.firstHttpHost()
                if (host.isNotEmpty()) put("host", host)
                if (server.transport.mode.isNotBlank()) put("mode", server.transport.mode.trim())
                server.extraOrRawUri(SERVER_EXTRA_XHTTP_EXTRA, "extra")
                    ?.let { rawExtra -> runCatching { Json.parseToJsonElement(rawExtra) }.getOrNull() }
                    ?.let { put("extra", it) }
            },
        )

        "httpupgrade" -> put(
            "httpupgradeSettings",
            buildJsonObject {
                if (server.transport.path.isNotEmpty()) put("path", server.transport.path)
                val host = server.transport.host.firstHttpHost()
                if (host.isNotEmpty()) put("host", host)
            },
        )

        "hysteria" -> {
            put(
                "hysteriaSettings",
                buildJsonObject {
                    put("version", 2)
                    put("auth", server.password)
                    server.extra[SERVER_EXTRA_HYSTERIA_UDP_IDLE_TIMEOUT]
                        ?.toIntOrNull()
                        ?.let { put("udpIdleTimeout", it) }
                },
            )
            val finalMask = buildHysteriaFinalMask(server)
            if (finalMask.isNotEmpty()) {
                put("finalmask", finalMask)
            }
        }
    }
}

private fun buildHysteriaFinalMask(server: ServerConfig): JsonObject = buildJsonObject {
    buildHysteriaUdpMask(server)?.let { udpMask ->
        put("udp", buildJsonArray { add(udpMask) })
    }

    val quicParams = buildHysteriaQuicParams(server)
    if (quicParams.isNotEmpty()) {
        put("quicParams", quicParams)
    }
}

private fun buildHysteriaUdpMask(server: ServerConfig): JsonObject? {
    val obfs = server.extra[SERVER_EXTRA_HYSTERIA_OBFS]?.takeIf { it.isNotBlank() } ?: return null
    val password = server.extra[SERVER_EXTRA_HYSTERIA_OBFS_PASSWORD]?.takeIf { it.isNotBlank() } ?: return null
    val normalizedObfs = obfs.lowercase()
    val type = if (normalizedObfs == "gecko") "salamander" else obfs

    return buildJsonObject {
        put("type", type)
        put(
            "settings",
            buildJsonObject {
                put("password", password)
                if (normalizedObfs == "gecko") {
                    put("packetSize", server.extra[SERVER_EXTRA_HYSTERIA_OBFS_PACKET_SIZE] ?: "512-1200")
                }
            },
        )
    }
}

private fun buildHysteriaQuicParams(server: ServerConfig): JsonObject = buildJsonObject {
    server.extra[SERVER_EXTRA_HYSTERIA_CONGESTION]?.takeIf { it.isNotBlank() }?.let { put("congestion", it) }
    server.extra[SERVER_EXTRA_HYSTERIA_UP]?.takeIf { it.isNotBlank() }?.let { put("brutalUp", it) }
    server.extra[SERVER_EXTRA_HYSTERIA_DOWN]?.takeIf { it.isNotBlank() }?.let { put("brutalDown", it) }

    server.extra[SERVER_EXTRA_HYSTERIA_UDP_HOP_PORTS]?.takeIf { it.isNotBlank() }?.let { ports ->
        put(
            "udpHop",
            buildJsonObject {
                put("ports", ports)
                server.extra[SERVER_EXTRA_HYSTERIA_UDP_HOP_INTERVAL]
                    ?.takeIf { it.isNotBlank() }
                    ?.let { interval ->
                        interval.toIntOrNull()?.let { put("interval", it) } ?: put("interval", interval)
                    }
            },
        )
    }
}

private fun ServerConfig.extraOrRawUri(extraKey: String, rawUriParam: String): String? = extra[extraKey]?.takeIf { it.isNotBlank() }
    ?: rawUriQueryParam(rawUriParam)

private fun ServerConfig.rawUriQueryParam(name: String): String? = runCatching {
    val query = URI(rawUri).rawQuery ?: return@runCatching null
    query.split("&")
        .asSequence()
        .mapNotNull { part ->
            val values = part.split("=", limit = 2)
            if (values.size == 2 && values[0] == name) {
                decodeUriComponent(values[1])
            } else {
                null
            }
        }
        .firstOrNull { it.isNotBlank() }
}.getOrNull()

const val PRIVATE_HTTP_SOCKET_MODE = "0660"
