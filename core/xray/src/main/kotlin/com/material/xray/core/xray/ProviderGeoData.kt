package com.material.xray.core.xray

import com.material.xray.core.model.RoutingGeoData
import com.material.xray.core.model.RoutingRule
import com.material.xray.core.model.RoutingRuleOperator
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The bundled geodata files Xray loads from its working directory. */
const val GEOIP_FILE_NAME = "geoip.dat"
const val GEOSITE_FILE_NAME = "geosite.dat"

internal val PROVIDER_GEO_DATA_STALE_AFTER_MS = TimeUnit.HOURS.toMillis(48)
internal val PROVIDER_GEO_DATA_RETRY_AFTER_MS = TimeUnit.HOURS.toMillis(4)
private const val PROVIDER_GEO_DATA_FILE_PREFIX = "provider-"
const val PROVIDER_GEO_DATA_FILE_SUFFIX = ".dat"
private const val PROVIDER_GEO_DATA_HASH_LENGTH = 16
const val PROVIDER_GEO_DATA_DOWNLOAD_SUFFIX = ".download"
private const val GEOSITE_PREFIX = "geosite:"
private const val GEOIP_PREFIX = "geoip:"

/**
 * Name of the file holding the provider geodata downloaded from [url]. Files are keyed by URL, so
 * subscriptions that point at the same data share one download.
 */
fun providerGeoDataFileName(url: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
    val hash = digest.joinToString("") { "%02x".format(Locale.ROOT, it) }.take(PROVIDER_GEO_DATA_HASH_LENGTH)
    return "$PROVIDER_GEO_DATA_FILE_PREFIX$hash$PROVIDER_GEO_DATA_FILE_SUFFIX"
}

fun isProviderGeoDataFileName(name: String): Boolean = name.startsWith(PROVIDER_GEO_DATA_FILE_PREFIX) && name.endsWith(PROVIDER_GEO_DATA_FILE_SUFFIX)

data class ProviderGeoDataFailure(val at: Long, val throughTunnel: Boolean)

/**
 * Whether a provider file should be fetched now, given what is on disk and how the last attempt
 * failed. A failure outside the tunnel says nothing about the tunnel, so it never delays an attempt
 * through it.
 */
fun providerGeoDataNeedsDownload(
    lastModified: Long?,
    lastFailure: ProviderGeoDataFailure?,
    now: Long,
    force: Boolean,
    throughTunnel: Boolean,
): Boolean {
    val stale = lastModified == null || now - lastModified >= PROVIDER_GEO_DATA_STALE_AFTER_MS
    if (!stale) return false
    if (force || lastFailure == null) return true
    if (throughTunnel && !lastFailure.throughTunnel) return true
    return now - lastFailure.at >= PROVIDER_GEO_DATA_RETRY_AFTER_MS
}

/**
 * Reads the category codes of a `geoip.dat` or `geosite.dat`. Both are a protobuf list whose
 * entries carry their code in field 1, so the rest of every entry is skipped without being parsed.
 * Throws [IOException] for anything that is not such a list, which is how a download is validated.
 */
fun readGeoDataCodes(input: InputStream): Set<String> {
    val reader = ProtobufReader(input)
    val codes = mutableSetOf<String>()
    while (true) {
        val entryTag = reader.readVarintOrNull() ?: break
        if (entryTag != LIST_ENTRY_TAG) throw IOException("Not a geodata file")
        var remaining = reader.readVarint()
        while (remaining > 0) {
            val start = reader.position
            val tag = reader.readVarint()
            val wireType = (tag and WIRE_TYPE_MASK).toInt()
            if (tag == LIST_ENTRY_TAG) {
                codes += reader.readString(reader.readVarint()).uppercase()
            } else {
                reader.skipField(wireType)
            }
            remaining -= reader.position - start
        }
        if (remaining < 0) throw IOException("Corrupted geodata entry")
    }
    return codes
}

fun readGeoDataCodes(file: File): Set<String> = file.inputStream().buffered().use(::readGeoDataCodes)

private const val LIST_ENTRY_TAG = 0x0AL
private const val WIRE_TYPE_MASK = 0x07L
private const val WIRE_VARINT = 0
private const val WIRE_FIXED64 = 1
private const val WIRE_LENGTH_DELIMITED = 2
private const val WIRE_FIXED32 = 5
private const val FIXED64_BYTES = 8L
private const val FIXED32_BYTES = 4L
private const val VARINT_PAYLOAD_BITS = 7
private const val VARINT_PAYLOAD_MASK = 0x7F
private const val VARINT_CONTINUATION = 0x80
private const val VARINT_MAX_SHIFT = 63
private const val MAX_STRING_BYTES = 1024L

private class ProtobufReader(private val input: InputStream) {
    var position = 0L
        private set

    fun readVarintOrNull(): Long? {
        val first = input.read()
        if (first < 0) return null
        position++
        return continueVarint(first)
    }

    fun readVarint(): Long = continueVarint(readByte())

    // Only short category codes are read whole, so a larger length means the file is not geodata.
    fun readString(length: Long): String {
        if (length !in 0..MAX_STRING_BYTES) throw IOException("Unexpected protobuf string length $length")
        val bytes = ByteArray(length.toInt())
        var offset = 0
        while (offset < bytes.size) {
            val read = input.read(bytes, offset, bytes.size - offset)
            if (read < 0) throw EOFException()
            offset += read
        }
        position += length
        return String(bytes, Charsets.UTF_8)
    }

    fun skipField(wireType: Int) {
        when (wireType) {
            WIRE_VARINT -> readVarint()
            WIRE_FIXED64 -> skip(FIXED64_BYTES)
            WIRE_LENGTH_DELIMITED -> skip(readVarint())
            WIRE_FIXED32 -> skip(FIXED32_BYTES)
            else -> throw IOException("Unsupported protobuf wire type $wireType")
        }
    }

    private fun continueVarint(firstByte: Int): Long {
        var value = 0L
        var shift = 0
        var byte = firstByte
        while (true) {
            value = value or ((byte and VARINT_PAYLOAD_MASK).toLong() shl shift)
            if (byte and VARINT_CONTINUATION == 0) return value
            shift += VARINT_PAYLOAD_BITS
            if (shift > VARINT_MAX_SHIFT) throw IOException("Malformed varint")
            byte = readByte()
        }
    }

    private fun readByte(): Int {
        val byte = input.read()
        if (byte < 0) throw EOFException()
        position++
        return byte
    }

    private fun skip(count: Long) {
        if (count < 0) throw IOException("Negative protobuf length")
        var remaining = count
        while (remaining > 0) {
            val skipped = input.skip(remaining)
            if (skipped > 0) {
                remaining -= skipped
            } else {
                if (input.read() < 0) throw EOFException()
                remaining--
            }
        }
        position += count
    }
}

data class ProviderGeoDataResolution(
    val rules: List<RoutingRule>,
    /** Provider files the resolved rules now read from. */
    val usedUrls: Set<String> = emptySet(),
    /** Provider files the rules point at that are not on disk, which puts them in compatibility mode. */
    val unavailableUrls: Set<String> = emptySet(),
    /** Entries no available file defines; Xray refuses to start on any of them, so they are left out. */
    val droppedEntries: List<String> = emptyList(),
    val sourceIndices: List<Int>? = null,
) {
    fun profileInsertIndex(original: List<RoutingRule>, index: Int): Int = sourceIndices?.count { it < index }
        ?: original.take(index).count { rule -> rules.any { it.id == rule.id && it.geoData == rule.geoData } }
}

/**
 * Points the `geoip:` and `geosite:` entries of provider rules at the provider's own files.
 *
 * An entry the provider file defines is rewritten to `ext:<file>:<code>`. Without that file (or
 * when it lacks the code) the entry falls back to the app's default data, and when that lacks the
 * code too the entry is dropped. A rule that loses a whole condition is dropped with it rather than
 * left to match more traffic than the provider meant.
 *
 * [providerCodes] returns the codes of the provider file downloaded from a URL, or null when that
 * file is not available.
 */
fun resolveProviderGeoData(
    rules: List<RoutingRule>,
    defaultGeoipCodes: Set<String>,
    defaultGeositeCodes: Set<String>,
    providerCodes: (String) -> Set<String>?,
): ProviderGeoDataResolution {
    val resolver = GeoDataEntryResolver(defaultGeoipCodes, defaultGeositeCodes, providerCodes)
    val sourceIndices = mutableListOf<Int>()
    val resolved = rules.mapIndexedNotNull { index, rule ->
        val geoData = rule.geoData ?: run {
            sourceIndices += index
            return@mapIndexedNotNull rule
        }
        val domains = rule.domains.mapNotNull { resolver.resolveDomain(it, geoData.geositeUrl) }
        val ips = rule.ips.mapNotNull { resolver.resolveIp(it, geoData.geoipUrl) }
        val next = rule.copy(domains = domains, ips = ips)
        val lostCondition = (rule.domains.isNotEmpty() && domains.isEmpty()) || (rule.ips.isNotEmpty() && ips.isEmpty())
        val resolvedRule = when {
            next.matchesAllTraffic() && !rule.matchesAllTraffic() -> null
            rule.operator == RoutingRuleOperator.AND && lostCondition -> null
            else -> next
        }
        if (resolvedRule != null) sourceIndices += index
        resolvedRule
    }
    return ProviderGeoDataResolution(
        rules = resolved,
        usedUrls = resolver.usedUrls,
        unavailableUrls = resolver.unavailableUrls,
        droppedEntries = resolver.droppedEntries,
        sourceIndices = sourceIndices,
    )
}

data class RawConfigGeoDataResolution(
    val rawJson: String,
    /** Provider files the resolved profile now reads from. */
    val usedUrls: Set<String> = emptySet(),
    /** Provider files the profile's subscription points at that are not on disk yet. */
    val unavailableUrls: Set<String> = emptySet(),
    /** Entries missing from every available geodata file, left out so Xray can start. */
    val droppedEntries: List<String> = emptyList(),
)

data class CombinedGeoDataResolution(
    val rules: ProviderGeoDataResolution,
    val rawConfig: RawConfigGeoDataResolution? = null,
) {
    val usedUrls: Set<String>
        get() = rules.usedUrls + rawConfig?.usedUrls.orEmpty()
    val unavailableUrls: Set<String>
        get() = rules.unavailableUrls + rawConfig?.unavailableUrls.orEmpty()
    val droppedEntries: List<String>
        get() = (rules.droppedEntries + rawConfig?.droppedEntries.orEmpty()).distinct()
}

/**
 * Resolves `geoip:` and `geosite:` entries inside a raw JSON Xray profile.
 *
 * When [geoData] is present, entries defined by those provider files are rewritten to
 * `ext:<file>:<code>`. Otherwise (or while the provider file is unavailable) entries fall back to
 * the app's default geodata. Any entry absent from every available file is dropped, and a rule that
 * loses an entire `domain`/`domains`/`ip` condition is dropped with it rather than widened.
 *
 * Passing null for [defaultGeoipCodes] or [defaultGeositeCodes] leaves entries of that kind
 * untouched when no provider file resolves them.
 */
fun resolveRawConfigGeoData(
    rawJson: String,
    geoData: RoutingGeoData?,
    defaultGeoipCodes: Set<String>?,
    defaultGeositeCodes: Set<String>?,
    providerCodes: (String) -> Set<String>?,
    includeDns: Boolean = false,
): RawConfigGeoDataResolution {
    if (rawJson.isBlank()) return RawConfigGeoDataResolution(rawJson)
    val root = runCatching { rawGeoDataJson.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
        ?: return RawConfigGeoDataResolution(rawJson)

    val resolver = GeoDataEntryResolver(defaultGeoipCodes, defaultGeositeCodes, providerCodes)
    val updated = root.toMutableMap()
    var changed = false

    val routing = root["routing"] as? JsonObject
    val resolvedRouting = routing?.let { resolveRawRoutingObject(it, geoData, resolver) }
    if (resolvedRouting != null && resolvedRouting != routing) {
        updated["routing"] = resolvedRouting
        changed = true
    }

    if (includeDns) {
        val dns = root["dns"] as? JsonObject
        val resolvedDns = dns?.let { resolveRawDnsObject(it, geoData, resolver) }
        if (resolvedDns != null && resolvedDns != dns) {
            updated["dns"] = resolvedDns
            changed = true
        }
    }

    val nextJson = if (changed) {
        rawGeoDataJson.encodeToString(JsonObject.serializer(), JsonObject(updated))
    } else {
        rawJson
    }
    return RawConfigGeoDataResolution(
        rawJson = nextJson,
        usedUrls = resolver.usedUrls,
        unavailableUrls = resolver.unavailableUrls,
        droppedEntries = resolver.droppedEntries,
    )
}

private val rawGeoDataJson = Json

private fun resolveRawRoutingObject(
    routing: JsonObject,
    geoData: RoutingGeoData?,
    resolver: GeoDataEntryResolver,
): JsonObject {
    val rules = routing["rules"] as? JsonArray ?: return routing
    var changed = false
    val resolvedRules = rules.mapNotNull { element ->
        val rule = element as? JsonObject ?: return@mapNotNull element
        val resolved = resolveRawRoutingRule(rule, geoData, resolver)
        if (resolved != rule) changed = true
        resolved
    }
    return if (changed) JsonObject(routing + ("rules" to JsonArray(resolvedRules))) else routing
}

private fun resolveRawRoutingRule(
    rule: JsonObject,
    geoData: RoutingGeoData?,
    resolver: GeoDataEntryResolver,
): JsonObject? {
    val updated = rule.toMutableMap()
    var changed = false
    var lostCondition = false
    for (key in RAW_DOMAIN_RULE_KEYS) {
        val resolved = rule[key]?.let { resolveJsonStringList(it) { entry -> resolver.resolveDomain(entry, geoData?.geositeUrl) } }
            ?: continue
        if (resolved.emptied) {
            lostCondition = true
        } else if (resolved.changed) {
            updated[key] = resolved.element
            changed = true
        }
    }
    for (key in RAW_IP_RULE_KEYS) {
        val resolved = rule[key]?.let { resolveJsonStringList(it) { entry -> resolver.resolveIp(entry, geoData?.geoipUrl) } }
            ?: continue
        if (resolved.emptied) {
            lostCondition = true
        } else if (resolved.changed) {
            updated[key] = resolved.element
            changed = true
        }
    }
    return when {
        lostCondition -> null
        changed -> JsonObject(updated)
        else -> rule
    }
}

private fun resolveRawDnsObject(
    dns: JsonObject,
    geoData: RoutingGeoData?,
    resolver: GeoDataEntryResolver,
): JsonObject {
    val servers = dns["servers"] as? JsonArray ?: return dns
    var changed = false
    val resolvedServers = servers.mapNotNull { element ->
        val server = element as? JsonObject ?: return@mapNotNull element
        val resolved = resolveRawDnsServer(server, geoData, resolver)
        if (resolved != server) changed = true
        resolved
    }
    return if (changed) JsonObject(dns + ("servers" to JsonArray(resolvedServers))) else dns
}

private fun resolveRawDnsServer(
    server: JsonObject,
    geoData: RoutingGeoData?,
    resolver: GeoDataEntryResolver,
): JsonObject? {
    val updated = server.toMutableMap()
    var changed = false
    var dropServer = false
    server["domains"]?.let { raw ->
        resolveJsonStringList(raw) { resolver.resolveDomain(it, geoData?.geositeUrl) }?.let { resolved ->
            if (resolved.emptied) {
                dropServer = true
            } else if (resolved.changed) {
                updated["domains"] = resolved.element
                changed = true
            }
        }
    }
    // Xray gives `expectedIPs` precedence over `expectIPs` when non-empty; resolve whichever is
    // active and drop the resolver if its IP filter empties rather than disabling validation.
    val activeExpectedKey = if (server["expectedIPs"].isNonEmptyStringList()) "expectedIPs" else "expectIPs"
    for (key in listOf(activeExpectedKey, "unexpectedIPs")) {
        val resolved = server[key]?.let { resolveJsonStringList(it) { entry -> resolver.resolveIp(entry, geoData?.geoipUrl) } }
            ?: continue
        if (resolved.emptied) {
            dropServer = true
        } else if (resolved.changed) {
            updated[key] = resolved.element
            changed = true
        }
    }
    if (activeExpectedKey == "expectedIPs" && server.containsKey("expectIPs")) {
        updated.remove("expectIPs")
        changed = true
    }
    return when {
        dropServer -> null
        changed -> JsonObject(updated)
        else -> server
    }
}

private data class ResolvedStringList(
    val element: JsonElement,
    val changed: Boolean,
    val emptied: Boolean,
)

private fun JsonElement?.isNonEmptyStringList(): Boolean = when (this) {
    is JsonPrimitive -> isString && content.isNotEmpty()
    is JsonArray -> isNotEmpty()
    else -> false
}

private fun resolveJsonStringList(
    raw: JsonElement,
    resolve: (String) -> String?,
): ResolvedStringList? = when (raw) {
    is JsonPrimitive -> if (!raw.isString) {
        null
    } else {
        val next = resolve(raw.content)
        when {
            next == null -> ResolvedStringList(raw, changed = true, emptied = true)
            next != raw.content -> ResolvedStringList(JsonPrimitive(next), changed = true, emptied = false)
            else -> ResolvedStringList(raw, changed = false, emptied = false)
        }
    }

    is JsonArray -> {
        var changed = false
        val resolved = buildList<JsonElement>(raw.size) {
            for (element in raw) {
                if (element is JsonPrimitive && element.isString) {
                    val next = resolve(element.content)
                    when {
                        next == null -> changed = true

                        next != element.content -> {
                            add(JsonPrimitive(next))
                            changed = true
                        }

                        else -> add(element)
                    }
                } else {
                    add(element)
                }
            }
        }
        val emptied = raw.isNotEmpty() && resolved.isEmpty()
        ResolvedStringList(
            element = if (changed) JsonArray(resolved) else raw,
            changed = changed,
            emptied = emptied,
        )
    }

    else -> null
}

private val RAW_DOMAIN_RULE_KEYS = listOf("domain", "domains")
private val RAW_IP_RULE_KEYS = listOf("ip", "source", "sourceIP")

private class GeoDataEntryResolver(
    private val defaultGeoipCodes: Set<String>?,
    private val defaultGeositeCodes: Set<String>?,
    private val providerCodes: (String) -> Set<String>?,
) {
    val usedUrls = mutableSetOf<String>()
    val unavailableUrls = mutableSetOf<String>()
    val droppedEntries = mutableListOf<String>()

    fun resolveDomain(entry: String, geositeUrl: String?): String? = resolveEntry(entry, GEOSITE_PREFIX, geositeUrl, defaultGeositeCodes)

    fun resolveIp(entry: String, geoipUrl: String?): String? = resolveEntry(entry, GEOIP_PREFIX, geoipUrl, defaultGeoipCodes)

    private fun resolveEntry(
        entry: String,
        prefix: String,
        url: String?,
        defaultCodes: Set<String>?,
    ): String? {
        val negation = entry.takeWhile { it == '!' }
        val body = entry.substring(negation.length)
        if (!body.startsWith(prefix, ignoreCase = true)) return entry
        val value = body.substring(prefix.length)
        val code = value.trimStart('!').substringBefore('@').uppercase()
        val fileCodes = url?.let(providerCodes)
        if (url != null && fileCodes == null) unavailableUrls += url
        return when {
            url != null && fileCodes != null && code in fileCodes -> {
                usedUrls += url
                "${negation}ext:${providerGeoDataFileName(url)}:$value"
            }

            defaultCodes == null || code in defaultCodes -> entry

            else -> {
                droppedEntries += entry
                null
            }
        }
    }
}

data class ProviderGeoDataState(
    /** Provider files currently on disk, by [providerGeoDataFileName]. */
    val availableFiles: Set<String> = emptySet(),
    /** URLs being downloaded right now. */
    val downloading: Set<String> = emptySet(),
    /** URLs the running connection was started without, so it is in compatibility mode. */
    val activeUnavailableUrls: Set<String> = emptySet(),
)

enum class ProviderGeoDataNotice {
    Downloading,
    CompatibilityMode,
    ReadyToApply,
}

/** What the routing screen tells the user about the geodata behind the selected provider's rules. */
fun providerGeoDataNotice(
    urls: Set<String>,
    state: ProviderGeoDataState,
    connected: Boolean,
): ProviderGeoDataNotice? {
    val missing = urls.filterNot { providerGeoDataFileName(it) in state.availableFiles }
    val activeMissing = state.activeUnavailableUrls.intersect(urls)
    val activeUrlsNowAvailable = activeMissing.isNotEmpty() &&
        activeMissing.all { providerGeoDataFileName(it) in state.availableFiles }
    return when {
        missing.any { it in state.downloading } -> ProviderGeoDataNotice.Downloading
        missing.isNotEmpty() -> ProviderGeoDataNotice.CompatibilityMode
        connected && activeUrlsNowAvailable -> ProviderGeoDataNotice.ReadyToApply
        else -> null
    }
}

fun List<RoutingRule>.providerGeoDataUrls(): Set<String> = flatMapTo(mutableSetOf()) { it.geoData?.urls().orEmpty() }
