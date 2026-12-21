package com.material.xray.core.data.parser

import com.material.xray.core.common.text.decodeUriComponentLeniently
import com.material.xray.core.model.Protocol
import com.material.xray.core.model.SERVER_EXTRA_MLDSA65_VERIFY
import com.material.xray.core.model.SERVER_EXTRA_SPIDER_X
import com.material.xray.core.model.SERVER_EXTRA_XHTTP_EXTRA
import com.material.xray.core.model.ServerConfig
import com.material.xray.core.model.parseCertificateFingerprints
import java.net.URI

object VlessParser {

    fun parse(uri: String): ServerConfig? = runCatching {
        val parsed = URI(uri)
        val userInfo = parsed.rawUserInfo ?: return null
        val host = parsed.host ?: return null
        val port = parsed.port.takeIfValidPort() ?: return null
        val fragment = parsed.rawFragment?.let(::decodeUriComponentLeniently).orEmpty()
        val params = parseQuery(parsed.rawQuery ?: "")

        ServerConfig(
            protocol = Protocol.VLESS,
            name = fragment,
            address = host,
            port = port,
            password = decodeUriComponentLeniently(userInfo),
            transport = ServerConfig.Transport(
                type = params["type"]?.trim()?.lowercase()?.ifEmpty { "tcp" } ?: "tcp",
                path = params["path"].orEmpty(),
                host = params["host"]?.trim().orEmpty(),
                serviceName = params["serviceName"].orEmpty(),
                mode = params["mode"].orEmpty(),
            ),
            security = ServerConfig.Security(
                type = params["security"]?.trim()?.lowercase()?.ifEmpty { "none" } ?: "none",
                sni = params["sni"]?.trim().orEmpty(),
                fingerprint = params["fp"]?.trim().orEmpty(),
                alpn = parseAlpn(params["alpn"]),
                publicKey = params["pbk"].orEmpty(),
                shortId = params["sid"].orEmpty(),
                pinnedPeerCertSha256 = parseCertificateFingerprints(params["pcs"] ?: params["pinnedPeerCertSha256"].orEmpty()),
            ),
            extra = buildMap {
                params["encryption"]?.let { put("encryption", it) }
                params["flow"]?.let { put("flow", it) }
                params["extra"]?.let { put(SERVER_EXTRA_XHTTP_EXTRA, it) }
                params["pqv"]?.let { put(SERVER_EXTRA_MLDSA65_VERIFY, it) }
                params["spx"]?.let { put(SERVER_EXTRA_SPIDER_X, it) }
            },
            rawUri = uri,
        )
    }.getOrNull()
}
