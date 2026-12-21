package com.material.xray.core.data.parser

import com.material.xray.core.common.text.decodeUriComponentLeniently
import com.material.xray.core.model.Protocol
import com.material.xray.core.model.SERVER_EXTRA_USERNAME
import com.material.xray.core.model.ServerConfig
import java.net.URI

internal object HttpProxyParser {
    private val schemes = setOf("http", "https")

    fun parse(uri: String): ServerConfig? = parseHttpProxyUri(uri, directOnly = false)

    /**
     * Only an authority-only `http(s)://[user[:pass]@]host:port[/][#name]` link counts when a user
     * adds it directly; anything without an explicit port or carrying a non-root path or query is a
     * subscription URL.
     */
    fun parseDirect(uri: String): ServerConfig? = parseHttpProxyUri(uri, directOnly = true)

    private fun parseHttpProxyUri(uri: String, directOnly: Boolean): ServerConfig? = runCatching {
        if (uri.any { it == '\r' || it == '\n' }) return null
        val fragmentIndex = uri.indexOf('#')
        val withoutFragment = if (fragmentIndex >= 0) uri.substring(0, fragmentIndex) else uri
        val fragment = if (fragmentIndex >= 0) decodeUriComponentLeniently(uri.substring(fragmentIndex + 1)) else ""
        val parsed = URI(withoutFragment)
        val scheme = parsed.scheme?.lowercase()?.takeIf { it in schemes } ?: return null
        val hasNonRootPath = !parsed.rawPath.isNullOrEmpty() && parsed.rawPath != "/"
        if (directOnly && (hasNonRootPath || parsed.rawQuery != null)) return null
        val host = parsed.host?.trim('[', ']') ?: return null
        val port = when {
            parsed.port != -1 -> parsed.port.takeIfValidPort() ?: return null
            directOnly -> return null
            scheme == "https" -> 443
            else -> 80
        }
        val rawCredentials = parsed.rawUserInfo
        val credentials = when {
            rawCredentials == null -> emptyList()
            ':' in rawCredentials -> rawCredentials.split(':', limit = 2).map(::decodeUriComponentLeniently)
            else -> listOf(decodeUriComponentLeniently(rawCredentials))
        }

        ServerConfig(
            protocol = Protocol.HTTP,
            name = fragment,
            address = host,
            port = port,
            password = credentials.getOrElse(1) { "" },
            security = ServerConfig.Security(type = if (scheme == "https") "tls" else "none"),
            extra = credentials.firstOrNull()?.takeIf { it.isNotEmpty() }
                ?.let { mapOf(SERVER_EXTRA_USERNAME to it) }
                .orEmpty(),
            rawUri = uri,
        )
    }.getOrNull()
}

internal object SocksParser {
    private val schemes = setOf("socks", "socks5", "socks5h")

    fun parse(uri: String): ServerConfig? = runCatching {
        if (uri.any { it == '\r' || it == '\n' }) return null
        val scheme = uri.substringBefore("://", "").lowercase()
        if (scheme !in schemes) return null
        val payload = uri.substringAfter("://").substringBefore('#').substringBefore('?')
        val fragment = uri.substringAfter('#', "").let(::decodeUriComponentLeniently)
        parsePayload(payload, fragment, uri, credentialsAreDecoded = false)
            ?: decodeLenientBase64ToUtf8(payload)?.let {
                parsePayload(it, fragment, uri, credentialsAreDecoded = true)
            }
    }.getOrNull()

    private fun parsePayload(
        payload: String,
        fragment: String,
        rawUri: String,
        credentialsAreDecoded: Boolean,
    ): ServerConfig? {
        val atIndex = payload.lastIndexOf('@')
        val rawCredentials = payload.takeIf { atIndex >= 0 }?.substring(0, atIndex)
        val endpoint = payload.substring(atIndex + 1)
        val parsedEndpoint = runCatching { URI("socks://$endpoint") }.getOrNull() ?: return null
        val host = parsedEndpoint.host?.trim('[', ']') ?: return null
        val port = parsedEndpoint.port.takeIfValidPort() ?: return null
        val credentials = when {
            rawCredentials == null -> emptyList()

            credentialsAreDecoded -> rawCredentials.split(':', limit = 2)

            ':' in rawCredentials -> rawCredentials.split(':', limit = 2).map(::decodeUriComponentLeniently)

            else -> decodeLenientBase64ToUtf8(decodeUriComponentLeniently(rawCredentials))
                ?.split(':', limit = 2)
                .orEmpty()
        }

        return ServerConfig(
            protocol = Protocol.SOCKS,
            name = fragment,
            address = host,
            port = port,
            password = credentials.getOrElse(1) { "" },
            extra = credentials.firstOrNull()?.takeIf { it.isNotEmpty() }
                ?.let { mapOf(SERVER_EXTRA_USERNAME to it) }
                .orEmpty(),
            rawUri = rawUri,
        )
    }
}
