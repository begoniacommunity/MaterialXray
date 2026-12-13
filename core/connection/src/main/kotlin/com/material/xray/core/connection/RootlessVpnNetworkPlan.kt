package com.material.xray.core.connection

import com.material.xray.core.connection.routing.Cidr
import com.material.xray.core.connection.routing.subtractCidr
import java.net.InetAddress

data class VpnNetworkPrefix(
    val address: String,
    val prefixLength: Int,
)

data class RootlessVpnNetworkPlan(
    val addresses: List<VpnNetworkPrefix>,
    val routes: List<VpnNetworkPrefix>,
    val excludedRoutes: List<VpnNetworkPrefix> = emptyList(),
    val dnsServers: List<String>,
    val syntheticDnsAddress: String,
)

fun planRootlessVpnNetwork(
    allowIpv6: Boolean,
    bypassLan: Boolean = true,
    supportsExcludeRoutes: Boolean = true,
    fakeDnsPools: List<String> = emptyList(),
): RootlessVpnNetworkPlan {
    val parsedFakeDns = fakeDnsPools.mapNotNull(Cidr::parse)
    val fakeDnsIpv4 = parsedFakeDns.filterNot(Cidr::isIpv6)
    val fakeDnsIpv6 = parsedFakeDns.filter(Cidr::isIpv6)
    val excludedIpv4 = if (bypassLan) subtractFromPrefixes(IPV4_LAN_EXCLUDED_ROUTES, fakeDnsIpv4) else emptyList()
    val excludedIpv6 = if (bypassLan && allowIpv6) subtractFromPrefixes(IPV6_LAN_EXCLUDED_ROUTES, fakeDnsIpv6) else emptyList()
    val routes = buildList {
        if (!bypassLan || supportsExcludeRoutes) {
            add(VpnNetworkPrefix(address = IPV4_DEFAULT_ROUTE, prefixLength = DEFAULT_ROUTE_PREFIX_LENGTH))
            if (bypassLan) {
                // Keep the synthetic DNS peer inside the tunnel even though 10.0.0.0/8 is excluded.
                add(VpnNetworkPrefix(address = ROOTLESS_VPN_DNS_ADDRESS, prefixLength = IPV4_HOST_PREFIX_LENGTH))
            }
            if (allowIpv6) {
                add(VpnNetworkPrefix(address = IPV6_DEFAULT_ROUTE, prefixLength = DEFAULT_ROUTE_PREFIX_LENGTH))
            }
        } else {
            addAll(subtractPrefixes(VpnNetworkPrefix(IPV4_DEFAULT_ROUTE, DEFAULT_ROUTE_PREFIX_LENGTH), excludedIpv4))
            add(VpnNetworkPrefix(address = ROOTLESS_VPN_DNS_ADDRESS, prefixLength = IPV4_HOST_PREFIX_LENGTH))
            if (allowIpv6) {
                addAll(subtractPrefixes(VpnNetworkPrefix(IPV6_DEFAULT_ROUTE, DEFAULT_ROUTE_PREFIX_LENGTH), excludedIpv6))
            }
        }
    }
    return RootlessVpnNetworkPlan(
        addresses = buildList {
            add(VpnNetworkPrefix(address = VPN_IPV4_ADDRESS, prefixLength = VPN_IPV4_PREFIX_LENGTH))
            if (allowIpv6) {
                add(VpnNetworkPrefix(address = VPN_IPV6_ADDRESS, prefixLength = VPN_IPV6_PREFIX_LENGTH))
            }
        },
        routes = routes,
        excludedRoutes = if (supportsExcludeRoutes) excludedIpv4 + excludedIpv6 else emptyList(),
        // Xray's first routing rule intercepts port 53, so Android only needs an on-link DNS target.
        dnsServers = listOf(ROOTLESS_VPN_DNS_ADDRESS),
        syntheticDnsAddress = ROOTLESS_VPN_DNS_ADDRESS,
    )
}

private fun subtractFromPrefixes(
    prefixes: List<VpnNetworkPrefix>,
    exclusions: List<Cidr>,
): List<VpnNetworkPrefix> {
    if (exclusions.isEmpty()) return prefixes
    return prefixes.flatMap { prefix ->
        val cidr = prefix.toCidr()
        if (exclusions.none { cidr.contains(it) || it.contains(cidr) }) {
            listOf(prefix)
        } else {
            exclusions.fold(listOf(cidr)) { remaining, exclusion ->
                remaining.flatMap { candidate -> subtractCidr(candidate, exclusion) }
            }.map(Cidr::toVpnNetworkPrefix)
        }
    }
}

private fun subtractPrefixes(
    base: VpnNetworkPrefix,
    excluded: List<VpnNetworkPrefix>,
): List<VpnNetworkPrefix> {
    val baseCidr = base.toCidr()
    val excludedCidrs = excluded.map(VpnNetworkPrefix::toCidr)
    return excludedCidrs
        .fold(listOf(baseCidr)) { remaining, exclusion ->
            remaining.flatMap { candidate -> subtractCidr(candidate, exclusion) }
        }
        .map(Cidr::toVpnNetworkPrefix)
}

private fun VpnNetworkPrefix.toCidr(): Cidr = requireNotNull(Cidr.parse("$address/$prefixLength")) {
    "Invalid VPN prefix: $address/$prefixLength"
}

private fun Cidr.toVpnNetworkPrefix(): VpnNetworkPrefix = VpnNetworkPrefix(
    address = requireNotNull(InetAddress.getByAddress(address).hostAddress),
    prefixLength = prefixLength,
)

private const val VPN_IPV4_ADDRESS = "10.10.14.1"
private const val VPN_IPV4_PREFIX_LENGTH = 30
private const val VPN_IPV6_ADDRESS = "fd10:10:14::1"
private const val VPN_IPV6_PREFIX_LENGTH = 64
private const val ROOTLESS_VPN_DNS_ADDRESS = "10.10.14.2"
private const val IPV4_DEFAULT_ROUTE = "0.0.0.0"
private const val IPV6_DEFAULT_ROUTE = "::"
private const val DEFAULT_ROUTE_PREFIX_LENGTH = 0
private const val IPV4_HOST_PREFIX_LENGTH = 32

private val IPV4_LAN_EXCLUDED_ROUTES = listOf(
    VpnNetworkPrefix(address = "10.0.0.0", prefixLength = 8),
    VpnNetworkPrefix(address = "100.64.0.0", prefixLength = 10),
    VpnNetworkPrefix(address = "169.254.0.0", prefixLength = 16),
    VpnNetworkPrefix(address = "172.16.0.0", prefixLength = 12),
    VpnNetworkPrefix(address = "192.168.0.0", prefixLength = 16),
    VpnNetworkPrefix(address = "224.0.0.0", prefixLength = 4),
    VpnNetworkPrefix(address = "240.0.0.0", prefixLength = 4),
)

private val IPV6_LAN_EXCLUDED_ROUTES = listOf(
    VpnNetworkPrefix(address = "fc00::", prefixLength = 7),
    VpnNetworkPrefix(address = "fe80::", prefixLength = 10),
    VpnNetworkPrefix(address = "ff00::", prefixLength = 8),
)
