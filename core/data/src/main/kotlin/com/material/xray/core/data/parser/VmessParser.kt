package com.material.xray.core.data.parser

import com.material.xray.core.model.Protocol
import com.material.xray.core.model.ServerConfig
import com.material.xray.core.model.parseCertificateFingerprints
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

object VmessParser {

    fun parse(uri: String): ServerConfig? = runCatching {
        val encoded = uri.removePrefix("vmess://")
        val decoded = decodeLenientBase64ToUtf8(encoded) ?: return null
        val json = Json.parseToJsonElement(decoded).jsonObject

        fun str(key: String) = json[key]?.jsonPrimitive?.contentOrNull.orEmpty()

        val port = str("port").toValidPortOrNull() ?: return null
        val address = str("add").ifEmpty { return null }
        val net = str("net")
        val tls = str("tls")

        ServerConfig(
            protocol = Protocol.VMESS,
            name = str("ps"),
            address = address,
            port = port,
            password = str("id"),
            transport = ServerConfig.Transport(
                type = net.trim().lowercase().ifEmpty { "tcp" },
                path = str("path"),
                host = str("host").trim(),
                serviceName = str("serviceName"),
            ),
            security = ServerConfig.Security(
                type = tls.trim().lowercase().ifEmpty { "none" },
                sni = str("sni").trim(),
                fingerprint = str("fp").trim(),
                alpn = parseAlpn(str("alpn")),
                pinnedPeerCertSha256 = parseCertificateFingerprints(str("pcs").ifBlank { str("pinnedPeerCertSha256") }),
            ),
            extra = buildMap {
                str("aid").takeIf { it.isNotEmpty() }?.let { put("alterId", it) }
            },
            rawUri = uri,
        )
    }.getOrNull()
}
