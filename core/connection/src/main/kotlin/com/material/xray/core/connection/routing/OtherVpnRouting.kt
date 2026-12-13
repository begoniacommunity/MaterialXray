package com.material.xray.core.connection.routing

import com.material.xray.core.model.OtherVpnMode
import com.material.xray.core.xray.PROTECTED_FROM_VPN_MARK
import com.material.xray.core.xray.TproxyRuntimeState
import java.math.BigInteger
import java.net.InetAddress

/** An address block in either family, as iptables and ip rules take it. */
internal data class Cidr(val address: ByteArray, val prefixLength: Int) {
    val isIpv6: Boolean get() = address.size == IPV6_BYTES

    /** Whether every address in [other] falls inside this block. */
    fun contains(other: Cidr): Boolean {
        if (other.address.size != address.size || other.prefixLength < prefixLength) return false
        val fullBytes = prefixLength / Byte.SIZE_BITS
        for (index in 0 until fullBytes) {
            if (address[index] != other.address[index]) return false
        }
        val remainingBits = prefixLength % Byte.SIZE_BITS
        if (remainingBits == 0) return true
        val mask = (BYTE_MASK shl (Byte.SIZE_BITS - remainingBits)) and BYTE_MASK
        return (address[fullBytes].toInt() and mask) == (other.address[fullBytes].toInt() and mask)
    }

    override fun toString(): String = "${InetAddress.getByAddress(address).hostAddress}/$prefixLength"

    fun toCanonicalString(): String {
        val host = if (isIpv6) formatCompressedIpv6(address) else requireNotNull(InetAddress.getByAddress(address).hostAddress)
        return "$host/$prefixLength"
    }

    override fun equals(other: Any?): Boolean = other is Cidr && prefixLength == other.prefixLength && address.contentEquals(other.address)

    override fun hashCode(): Int = 31 * address.contentHashCode() + prefixLength

    companion object {
        private const val IPV4_BYTES = 4
        private const val IPV6_BYTES = 16
        private const val BYTE_MASK = 0xff
        private val LITERAL = Regex("""[0-9A-Fa-f.:]+""")

        /** Parses "address/length" with the host bits cleared, or null for anything but a numeric block. */
        fun parse(value: String): Cidr? {
            val address = value.substringBefore('/').substringBefore('%')
            val prefixLength = value.substringAfter('/', "").toIntOrNull() ?: return null
            // A numeric literal never reaches DNS; this check keeps hostnames out entirely.
            if (!LITERAL.matches(address) || (':' !in address && address.count { it == '.' } != 3)) return null
            val bytes = runCatching { InetAddress.getByName(address).address }.getOrNull() ?: return null
            if (bytes.size != IPV4_BYTES && bytes.size != IPV6_BYTES) return null
            if (prefixLength !in 0..bytes.size * Byte.SIZE_BITS) return null
            val masked = bytes.copyOf()
            for (bit in prefixLength until masked.size * Byte.SIZE_BITS) {
                val index = bit / Byte.SIZE_BITS
                masked[index] = (masked[index].toInt() and (1 shl (Byte.SIZE_BITS - 1 - bit % Byte.SIZE_BITS)).inv()).toByte()
            }
            return Cidr(masked, prefixLength)
        }
    }
}

/**
 * The routes another VPN publishes that Auto-routing leaves to it: anything narrower than a
 * default route, minus what the TPROXY output chain already returns as local or LAN traffic.
 */
fun otherVpnBypassRoutes(routes: List<String>, bypassLan: Boolean, ipv6Enabled: Boolean): List<String> {
    val alreadyReturned = (
        TproxyManager.alwaysReturnedCidrs + TproxyManager.lanReturnedCidrs.takeIf { bypassLan }.orEmpty()
        ).mapNotNull(Cidr::parse)
    // Default routes stay with the core, which is the point of Auto-routing.
    val candidates = routes.mapNotNull(Cidr::parse).filter { it.prefixLength > 0 && (ipv6Enabled || !it.isIpv6) }
    // A VPN can also claim the whole internet without one, as two halves or as everything but the
    // private ranges. That is a full tunnel too, so none of that family is left to it.
    val fullTunnelFamilies = candidates.groupBy { it.isIpv6 }.filterValues(::coversHalfOfFamily).keys
    return candidates.asSequence()
        .filterNot { it.isIpv6 in fullTunnelFamilies }
        .filterNot { route -> alreadyReturned.any { it.contains(route) } }
        .map(Cidr::toString)
        .distinct()
        .sorted()
        .toList()
}

/**
 * What Stand down leaves to another VPN publishing [routes]: in each family where it claims the
 * internet, every destination it routes. Anything it does not route stays with the core.
 */
fun otherVpnStandDownRoutes(routes: List<String>): List<String> = routes.mapNotNull(Cidr::parse)
    .groupBy { it.isIpv6 }
    .values
    .filter(::coversHalfOfFamily)
    .flatMap(::outermost)
    .map(Cidr::toString)
    .sorted()

/** This state with what its mode leaves to another VPN that publishes [routes]. */
fun TproxyRuntimeState.followingOtherVpn(routes: List<String>): TproxyRuntimeState = copy(
    otherVpnRoutes = if (otherVpnMode == OtherVpnMode.TunnelInTunnel) emptyList() else otherVpnBypassRoutes(routes, bypassLan, ipv6Enabled),
    standDownRoutes = if (otherVpnMode == OtherVpnMode.StandDown) otherVpnStandDownRoutes(routes) else emptyList(),
)

private fun outermost(routes: List<Cidr>): List<Cidr> = routes.filterNot { route -> routes.any { it != route && it.contains(route) } }.distinct()

private fun coversHalfOfFamily(routes: List<Cidr>): Boolean {
    val outermost = outermost(routes)
    val bits = outermost.firstOrNull()?.let { it.address.size * Byte.SIZE_BITS } ?: return false
    val covered = outermost.fold(BigInteger.ZERO) { sum, route -> sum + BigInteger.ONE.shiftLeft(bits - route.prefixLength) }
    return covered >= BigInteger.ONE.shiftLeft(bits - 1)
}

/** Matches traffic TPROXY marked for the core, except sockets a VPN app protected. */
internal fun otherVpnMarkSelector(markPrefix: Int, markMask: Int): String = "0x${markPrefix.toUInt().toString(16)}/0x${(markMask or PROTECTED_FROM_VPN_MARK).toUInt().toString(16)}"

internal fun isOtherVpnMirrorRule(rule: FwmarkRule): Boolean = rule.priority == TproxyManager.OTHER_VPN_RULE_PRIORITY &&
    rule.value == TproxyCompatibilityDetector.MARK_PREFIX.toUInt() &&
    rule.mask == (TproxyCompatibilityDetector.MARK_MASK or PROTECTED_FROM_VPN_MARK).toUInt()

/**
 * One of the uid-range rules Android installs for a VPN that apps cannot bypass, mirrored so
 * that traffic TPROXY marked for the core reaches that VPN instead.
 */
internal data class MirroredVpnRule(val firstUid: Int, val lastUid: Int, val table: String) {
    fun selector(markSelector: String): String = "fwmark $markSelector iif lo uidrange $firstUid-$lastUid lookup $table pref ${TproxyManager.OTHER_VPN_RULE_PRIORITY}"

    companion object {
        private val VPN_RULE = Regex("""^\d+:\s+from all fwmark 0x0/0x20000 (?:iif lo )?uidrange (\d+)-(\d+) lookup ([A-Za-z0-9_.-]{1,32})\s*$""")

        /** The VPN rules in an `ip rule show` listing, ignoring the copies made from them. */
        fun vpnRules(listing: String): Set<MirroredVpnRule> = parse(listing, VPN_RULE)

        /** The copies already installed with [markSelector], so a sync only touches what changed. */
        fun mirroredRules(listing: String, markSelector: String): Set<MirroredVpnRule> {
            val pattern = Regex(
                """^${TproxyManager.OTHER_VPN_RULE_PRIORITY}:\s+from all fwmark ${Regex.escape(markSelector)} """ +
                    """iif lo uidrange (\d+)-(\d+) lookup ([A-Za-z0-9_.-]{1,32})\s*$""",
            )
            return parse(listing, pattern)
        }

        private fun parse(listing: String, pattern: Regex): Set<MirroredVpnRule> = listing.lineSequence().mapNotNull { line ->
            val match = pattern.matchEntire(line.trim()) ?: return@mapNotNull null
            val (first, last, table) = match.destructured
            MirroredVpnRule(first.toIntOrNull() ?: return@mapNotNull null, last.toIntOrNull() ?: return@mapNotNull null, table)
        }.toSet()
    }
}

internal fun subtractCidr(candidate: Cidr, exclusion: Cidr): List<Cidr> = when {
    candidate.isIpv6 != exclusion.isIpv6 -> listOf(candidate)

    exclusion.contains(candidate) -> emptyList()

    !candidate.contains(exclusion) -> listOf(candidate)

    else -> {
        val (lower, upper) = splitCidr(candidate)
        subtractCidr(lower, exclusion) + subtractCidr(upper, exclusion)
    }
}

internal fun subtractCidrs(baseCidrs: List<String>, excludedCidrs: List<String>): List<String> {
    val exclusions = excludedCidrs.mapNotNull(Cidr::parse)
    if (exclusions.isEmpty()) return baseCidrs
    return baseCidrs.flatMap { rawBase ->
        val base = Cidr.parse(rawBase) ?: return@flatMap listOf(rawBase)
        if (exclusions.none { it.isIpv6 == base.isIpv6 && (base.contains(it) || it.contains(base)) }) {
            return@flatMap listOf(rawBase)
        }
        exclusions.fold(listOf(base)) { remaining, exclusion ->
            remaining.flatMap { candidate -> subtractCidr(candidate, exclusion) }
        }.map(Cidr::toCanonicalString)
    }
}

private fun splitCidr(cidr: Cidr): Pair<Cidr, Cidr> {
    val nextPrefixLength = cidr.prefixLength + 1
    val upperBytes = cidr.address.copyOf()
    val byteIndex = cidr.prefixLength / Byte.SIZE_BITS
    val bitMask = 1 shl (Byte.SIZE_BITS - 1 - cidr.prefixLength % Byte.SIZE_BITS)
    upperBytes[byteIndex] = (upperBytes[byteIndex].toInt() or bitMask).toByte()
    return Cidr(cidr.address.copyOf(), nextPrefixLength) to Cidr(upperBytes, nextPrefixLength)
}

private fun formatCompressedIpv6(bytes: ByteArray): String {
    val hextets = IntArray(8) { index ->
        ((bytes[index * 2].toInt() and 0xff) shl 8) or (bytes[index * 2 + 1].toInt() and 0xff)
    }
    var bestStart = -1
    var bestLen = 0
    var runStart = -1
    for (index in hextets.indices) {
        if (hextets[index] == 0) {
            if (runStart < 0) runStart = index
            val len = index - runStart + 1
            if (len > bestLen) {
                bestStart = runStart
                bestLen = len
            }
        } else {
            runStart = -1
        }
    }
    if (bestLen < 2) return hextets.joinToString(":") { it.toString(16) }
    val head = (0 until bestStart).joinToString(":") { hextets[it].toString(16) }
    val tail = (bestStart + bestLen until 8).joinToString(":") { hextets[it].toString(16) }
    return "$head::$tail"
}
