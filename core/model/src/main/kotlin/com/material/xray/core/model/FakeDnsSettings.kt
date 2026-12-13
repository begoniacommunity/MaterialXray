package com.material.xray.core.model

import java.net.InetAddress

/**
 * Defaults and CIDR validation for Xray's FakeDNS address pools.
 *
 * Custom pools are rejected when they overlap loopback, link-local, multicast, unspecified,
 * reserved-broadcast, or Material Xray's own TUN/tether subnets, because handing out addresses
 * from those ranges would hijack local sockets or tunnel peers.
 */
object FakeDnsSettings {
    const val DEFAULT_IPV4_POOL = "198.18.0.0/15"
    const val DEFAULT_IPV6_POOL = "fc00::/18"
    const val DEFAULT_POOL_SIZE = 65_535

    const val MIN_IPV4_PREFIX = 8
    const val MAX_IPV4_PREFIX = 24
    const val MIN_IPV6_PREFIX = 16
    const val MAX_IPV6_PREFIX = 112

    private val FORBIDDEN_IPV4_CIDRS = listOf(
        "0.0.0.0/8",
        "127.0.0.0/8",
        "169.254.0.0/16",
        "224.0.0.0/4",
        "240.0.0.0/4",
        // Rootless and root TUN (including all 10.0.{1..254}.1/30 per-app routes) plus tether DNS.
        "10.10.14.0/30",
        "10.0.0.0/16",
        "198.51.100.1/32",
    ).map { requireNotNull(ParsedCidr.parse(it)) }

    private val FORBIDDEN_IPV6_CIDRS = listOf(
        "::/128",
        "::1/128",
        "::ffff:0:0/96",
        "fe80::/10",
        "ff00::/8",
        // Rootless and root TUN (including all fd10:10:14:{1..fe}::1/64 per-app routes) plus tether DNS.
        "fd10:10:14::/48",
        "2001:db8::1/128",
    ).map { requireNotNull(ParsedCidr.parse(it)) }

    fun isValidIpv4Pool(value: String): Boolean {
        val parsed = ParsedCidr.parse(value.trim()) ?: return false
        if (parsed.isIpv6 || parsed.prefixLength !in MIN_IPV4_PREFIX..MAX_IPV4_PREFIX) return false
        return FORBIDDEN_IPV4_CIDRS.none(parsed::overlaps)
    }

    fun isValidIpv6Pool(value: String): Boolean {
        val parsed = ParsedCidr.parse(value.trim()) ?: return false
        if (!parsed.isIpv6 || parsed.prefixLength !in MIN_IPV6_PREFIX..MAX_IPV6_PREFIX) return false
        return FORBIDDEN_IPV6_CIDRS.none(parsed::overlaps)
    }

    /** Returns the canonical masked IPv4 pool CIDR, or [DEFAULT_IPV4_POOL] when blank/invalid. */
    fun normalizeIpv4Pool(value: String?): String {
        val trimmed = value?.trim().orEmpty()
        if (trimmed.isEmpty()) return DEFAULT_IPV4_POOL
        val parsed = ParsedCidr.parse(trimmed)?.takeIf {
            !it.isIpv6 && it.prefixLength in MIN_IPV4_PREFIX..MAX_IPV4_PREFIX && FORBIDDEN_IPV4_CIDRS.none(it::overlaps)
        }
        return parsed?.toString() ?: DEFAULT_IPV4_POOL
    }

    /** Returns the canonical masked IPv6 pool CIDR, or [DEFAULT_IPV6_POOL] when blank/invalid. */
    fun normalizeIpv6Pool(value: String?): String {
        val trimmed = value?.trim().orEmpty()
        if (trimmed.isEmpty()) return DEFAULT_IPV6_POOL
        val parsed = ParsedCidr.parse(trimmed)?.takeIf {
            it.isIpv6 && it.prefixLength in MIN_IPV6_PREFIX..MAX_IPV6_PREFIX && FORBIDDEN_IPV6_CIDRS.none(it::overlaps)
        }
        return parsed?.toString() ?: DEFAULT_IPV6_POOL
    }

    /** Returns the canonical masked pool when valid (blank resets to default), or null when invalid. */
    fun parseOrNullIpv4Pool(value: String): String? {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return DEFAULT_IPV4_POOL
        if (!isValidIpv4Pool(trimmed)) return null
        return requireNotNull(ParsedCidr.parse(trimmed)).toString()
    }

    /** Returns the canonical masked pool when valid (blank resets to default), or null when invalid. */
    fun parseOrNullIpv6Pool(value: String): String? {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return DEFAULT_IPV6_POOL
        if (!isValidIpv6Pool(trimmed)) return null
        return requireNotNull(ParsedCidr.parse(trimmed)).toString()
    }

    /**
     * Xray requires `log2(poolSize) < hostBits` (strictly fewer LRU entries than addresses in the
     * subnet), so smaller custom IPv4 pools clamp below [DEFAULT_POOL_SIZE].
     */
    fun poolSizeFor(cidr: String): Int {
        val parsed = ParsedCidr.parse(cidr.trim()) ?: return DEFAULT_POOL_SIZE
        val hostBits = parsed.address.size * Byte.SIZE_BITS - parsed.prefixLength
        return if (hostBits >= MAX_POOL_BITS) DEFAULT_POOL_SIZE else (1 shl hostBits) - 1
    }

    private const val MAX_POOL_BITS = 16
}

private const val IPV6_HEXTET_COUNT = 8

private fun formatCompressedIpv6(bytes: ByteArray): String {
    val hextets = IntArray(IPV6_HEXTET_COUNT) { index ->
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
    val tail = (bestStart + bestLen until IPV6_HEXTET_COUNT).joinToString(":") { hextets[it].toString(16) }
    return "$head::$tail"
}

private data class ParsedCidr(val address: ByteArray, val prefixLength: Int) {
    val isIpv6: Boolean get() = address.size == IPV6_BYTES

    fun overlaps(other: ParsedCidr): Boolean {
        if (address.size != other.address.size) return false
        val minPrefix = minOf(prefixLength, other.prefixLength)
        val fullBytes = minPrefix / Byte.SIZE_BITS
        for (index in 0 until fullBytes) {
            if (address[index] != other.address[index]) return false
        }
        val remainingBits = minPrefix % Byte.SIZE_BITS
        if (remainingBits == 0) return true
        val mask = (BYTE_MASK shl (Byte.SIZE_BITS - remainingBits)) and BYTE_MASK
        return (address[fullBytes].toInt() and mask) == (other.address[fullBytes].toInt() and mask)
    }

    override fun toString(): String {
        val host = if (isIpv6) formatCompressedIpv6(address) else InetAddress.getByAddress(address).hostAddress
        return "$host/$prefixLength"
    }

    override fun equals(other: Any?): Boolean = other is ParsedCidr && prefixLength == other.prefixLength && address.contentEquals(other.address)

    override fun hashCode(): Int = 31 * address.contentHashCode() + prefixLength

    companion object {
        private const val IPV4_BYTES = 4
        private const val IPV6_BYTES = 16
        private const val BYTE_MASK = 0xff

        fun parse(value: String): ParsedCidr? {
            if ('/' !in value) return null
            val addressPart = value.substringBefore('/')
            val prefixPart = value.substringAfter('/')
            if ('/' in prefixPart) return null
            val prefixLength = prefixPart.toIntOrNull() ?: return null
            if ('%' in addressPart || addressPart.startsWith('[')) return null
            val expectedBytes = when {
                isIpv4DnsServerLiteral(addressPart) -> IPV4_BYTES
                isIpv6DnsServerLiteral(addressPart) -> IPV6_BYTES
                else -> return null
            }
            val rawBytes = runCatching { InetAddress.getByName(addressPart).address }.getOrNull() ?: return null
            // Java's InetAddress collapses IPv4-mapped IPv6 literals (::ffff:0:0) into 4-byte Inet4Address.
            val bytes = if (expectedBytes == IPV6_BYTES && rawBytes.size == IPV4_BYTES) {
                ByteArray(IPV6_BYTES).also { mapped ->
                    mapped[10] = BYTE_MASK.toByte()
                    mapped[11] = BYTE_MASK.toByte()
                    rawBytes.copyInto(mapped, destinationOffset = 12)
                }
            } else {
                rawBytes
            }
            if (bytes.size != expectedBytes) return null
            if (prefixLength !in 0..bytes.size * Byte.SIZE_BITS) return null
            val masked = bytes.copyOf()
            for (bit in prefixLength until masked.size * Byte.SIZE_BITS) {
                val index = bit / Byte.SIZE_BITS
                masked[index] = (masked[index].toInt() and (1 shl (Byte.SIZE_BITS - 1 - bit % Byte.SIZE_BITS)).inv()).toByte()
            }
            return ParsedCidr(masked, prefixLength)
        }
    }
}
