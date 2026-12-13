package com.material.xray.core.model

/**
 * How Xray handles traffic sniffing and DNS resolution for tunneled connections.
 *
 * - [FakeDns]: Xray's DNS hands out virtual IPs from the FakeDNS pool and sniffing maps them back
 *   to domain names, eliminating client-side DNS round-trips for proxied domains.
 * - [Override]: real DNS resolution, replacing destination IPs with sniffed HTTP/TLS/QUIC domains
 *   so the proxy server resolves them remotely.
 * - [RouteOnly]: real DNS resolution; sniffed domains are used for routing rules only while the
 *   outbound keeps the original destination IP.
 */
enum class SniffingMode(val persistedValue: String) {
    Override("override"),
    RouteOnly("route_only"),
    FakeDns("fakedns"),
    ;

    companion object {
        val default: SniffingMode = Override

        fun fromValue(value: String?): SniffingMode = entries.firstOrNull {
            it.persistedValue.equals(value?.trim(), ignoreCase = true)
        } ?: default
    }
}
