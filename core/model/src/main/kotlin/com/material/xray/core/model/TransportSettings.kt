package com.material.xray.core.model

/** Transports that carry an HTTP `Host` header (or `:authority`) which also serves as a TLS SNI fallback. */
val HTTP_HOST_TRANSPORTS = setOf("ws", "xhttp", "httpupgrade")

/** Transports whose Xray dialers send a plain HTTP/1.1 `Upgrade` handshake and fail if TLS negotiates `h2` or `h3`. */
val HTTP_1_1_UPGRADE_TRANSPORTS = setOf("ws", "httpupgrade")

/** Extracts a single valid HTTP `Host` value, dropping surrounding whitespace and extra comma-separated entries. */
fun String.firstHttpHost(): String = split(',')
    .asSequence()
    .map(String::trim)
    .firstOrNull(String::isNotEmpty)
    .orEmpty()

/** Strips empty entries and removes `h2` / `h3` on HTTP/1.1-only upgrade transports. */
fun normalizeTransportAlpn(transportType: String, alpn: Iterable<String>): List<String> {
    val trimmed = alpn.map(String::trim).filter(String::isNotEmpty)
    return if (transportType.trim().lowercase() in HTTP_1_1_UPGRADE_TRANSPORTS) {
        trimmed.filterNot { it.equals("h2", ignoreCase = true) || it.equals("h3", ignoreCase = true) }
    } else {
        trimmed
    }
}
