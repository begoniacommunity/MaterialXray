package com.material.xray.core.data.parser

import com.material.xray.core.common.text.decodeUriComponentLeniently
import com.material.xray.core.model.Protocol
import com.material.xray.core.model.ServerConfig
import java.net.URI

object ShadowsocksParser {

    fun parse(uri: String): ServerConfig? = runCatching {
        val stripped = uri.removePrefix("ss://")
        val fragmentIdx = stripped.indexOf('#')
        val name = if (fragmentIdx >= 0) {
            decodeUriComponentLeniently(stripped.substring(fragmentIdx + 1))
        } else {
            ""
        }
        val main = if (fragmentIdx >= 0) stripped.substring(0, fragmentIdx) else stripped
        if (hasUnsupportedPlugin(main.substringAfter('?', ""))) return null
        val withoutQuery = main.substringBefore('?')

        val atIdx = withoutQuery.lastIndexOf('@')
        if (atIdx < 0) return parseLegacy(withoutQuery, name, uri)

        val userInfo = withoutQuery.substring(0, atIdx)
        val hostPort = withoutQuery.substring(atIdx + 1).substringBefore('/')
        val (method, password) = parseCredentials(userInfo) ?: return null

        val parsed = URI("ss://x@$hostPort")
        val host = parsed.host ?: return null
        val port = parsed.port.takeIfValidPort() ?: return null

        ServerConfig(
            protocol = Protocol.SHADOWSOCKS,
            name = name,
            address = host,
            port = port,
            password = password,
            extra = mapOf("method" to method),
            rawUri = uri,
        )
    }.getOrNull()

    /**
     * Parses both SIP022 plain/percent-encoded `method:password` (used by Shadowsocks-2022,
     * including multi-user `serverKey:userKey`) and SIP002 base64-encoded userinfo.
     */
    private fun parseCredentials(rawUserInfo: String): Pair<String, String>? {
        val decodedUri = decodeUriComponentLeniently(rawUserInfo)
        val decoded = if (':' in decodedUri) {
            decodedUri
        } else {
            decodeLenientBase64ToUtf8(decodedUri) ?: return null
        }
        val colonIdx = decoded.indexOf(':')
        if (colonIdx <= 0) return null
        val method = decoded.substring(0, colonIdx).trim()
        val password = decoded.substring(colonIdx + 1)
        if (method.isEmpty() || password.isEmpty()) return null
        return method to password
    }

    private fun parseLegacy(encoded: String, name: String, rawUri: String): ServerConfig? = runCatching {
        val decoded = decodeLenientBase64ToUtf8(encoded) ?: return null
        val atIdx = decoded.lastIndexOf('@')
        if (atIdx < 0) return null
        val methodPassword = decoded.substring(0, atIdx)
        val endpointAndQuery = decoded.substring(atIdx + 1)
        if (hasUnsupportedPlugin(endpointAndQuery.substringAfter('?', ""))) return null
        val hostPort = endpointAndQuery.substringBefore('?').substringBefore('/')
        val colonIdx = methodPassword.indexOf(':')
        if (colonIdx <= 0) return null
        val method = methodPassword.substring(0, colonIdx).trim()
        val password = methodPassword.substring(colonIdx + 1)
        if (method.isEmpty() || password.isEmpty()) return null
        val parsed = URI("ss://x@$hostPort")

        ServerConfig(
            protocol = Protocol.SHADOWSOCKS,
            name = name,
            address = parsed.host ?: return null,
            port = parsed.port.takeIfValidPort() ?: return null,
            password = password,
            extra = mapOf("method" to method),
            rawUri = rawUri,
        )
    }.getOrNull()

    private fun hasUnsupportedPlugin(rawQuery: String): Boolean {
        if (rawQuery.isEmpty()) return false
        return rawQuery.split('&').any { part ->
            val segments = part.split('=', limit = 2)
            val key = decodeUriComponentLeniently(segments[0]).trim()
            key.equals("plugin", ignoreCase = true) &&
                (segments.size == 1 || decodeUriComponentLeniently(segments[1]).isNotBlank())
        }
    }
}
