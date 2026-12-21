package com.material.xray.core.data.parser

import com.material.xray.core.common.text.decodeUriComponentLeniently
import com.material.xray.core.model.Protocol
import com.material.xray.core.model.ServerConfig
import com.material.xray.core.model.parseCertificateFingerprints
import java.net.URI

object TrojanParser {

    fun parse(uri: String): ServerConfig? = runCatching {
        val parsed = URI(uri)
        val password = parsed.rawUserInfo ?: return null
        val host = parsed.host ?: return null
        val port = parsed.port.takeIfValidPort() ?: return null
        val fragment = parsed.rawFragment?.let(::decodeUriComponentLeniently).orEmpty()
        val params = parseQuery(parsed.rawQuery ?: "")

        ServerConfig(
            protocol = Protocol.TROJAN,
            name = fragment,
            address = host,
            port = port,
            password = decodeUriComponentLeniently(password),
            transport = ServerConfig.Transport(
                type = params["type"]?.trim()?.lowercase()?.ifEmpty { "tcp" } ?: "tcp",
                path = params["path"].orEmpty(),
                host = params["host"]?.trim().orEmpty(),
                serviceName = params["serviceName"].orEmpty(),
            ),
            security = ServerConfig.Security(
                type = params["security"]?.trim()?.lowercase()?.ifEmpty { "tls" } ?: "tls",
                sni = params["sni"]?.trim().orEmpty(),
                fingerprint = params["fp"]?.trim().orEmpty(),
                alpn = parseAlpn(params["alpn"]),
                pinnedPeerCertSha256 = parseCertificateFingerprints(params["pcs"] ?: params["pinnedPeerCertSha256"].orEmpty()),
            ),
            rawUri = uri,
        )
    }.getOrNull()
}
