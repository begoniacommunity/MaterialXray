package com.material.xray.core.model

import java.util.Locale
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
enum class RoutingRuleOperator {
    AND,
    OR,
}

@Serializable
data class RoutingGeoData(
    val geoipUrl: String? = null,
    val geositeUrl: String? = null,
) {
    fun urls(): List<String> = listOfNotNull(geoipUrl, geositeUrl)
}

@Serializable
data class RoutingRule(
    val id: String,
    val name: String,
    val outboundTag: String,
    val domains: List<String> = emptyList(),
    val ips: List<String> = emptyList(),
    val port: String? = null,
    val protocols: List<String> = emptyList(),
    val operator: RoutingRuleOperator = RoutingRuleOperator.AND,
    val enabled: Boolean = true,
    /** Provider geodata this rule's `geoip:` and `geosite:` entries refer to instead of the app's own. */
    val geoData: RoutingGeoData? = null,
) {
    fun toXrayRule(): JsonObject = buildJsonObject {
        val cleanDomains = domains.cleanEntries()
        val cleanIps = ips.cleanEntries()
        val cleanProtocols = protocols.cleanEntries()
        put("type", "field")
        put("outboundTag", outboundTag)
        if (cleanDomains.isNotEmpty()) put("domain", cleanDomains.asJsonArray())
        if (cleanIps.isNotEmpty()) put("ip", cleanIps.asJsonArray())
        port?.takeIf { it.isNotBlank() }?.let { put("port", it) }
        if (cleanProtocols.isNotEmpty()) put("protocol", cleanProtocols.asJsonArray())
    }

    /**
     * Reports whether this rule carries no matching condition at all.
     *
     * Xray rules match on domains, IPs, ports, or protocols. When none of those are set, both
     * [toXrayRule] and the OR expansion emit a rule that contains only `type` and `outboundTag`,
     * which Xray treats as matching every connection and routes it to [outboundTag]. Because
     * routing rules are evaluated in order, such a rule also shadows every rule after it.
     */
    fun matchesAllTraffic(): Boolean = domains.cleanEntries().isEmpty() &&
        ips.cleanEntries().isEmpty() &&
        port.isNullOrBlank() &&
        protocols.cleanEntries().isEmpty()

    private fun List<String>.cleanEntries(): List<String> = map { it.trim() }.filter { it.isNotEmpty() }

    private fun List<String>.asJsonArray(): JsonArray = buildJsonArray {
        forEach { add(JsonPrimitive(it)) }
    }
}

fun RoutingRule.toXrayRules(): List<JsonObject> {
    if (operator == RoutingRuleOperator.AND) return listOf(toXrayRule())

    fun base(): MutableMap<String, JsonElement> = mutableMapOf(
        "type" to JsonPrimitive("field"),
        "outboundTag" to JsonPrimitive(outboundTag),
    )

    val rules = buildList {
        domains.cleanRoutingEntries().takeIf(List<String>::isNotEmpty)?.let { values ->
            add(JsonObject(base().apply { put("domain", values.asRoutingJsonArray()) }))
        }
        ips.cleanRoutingEntries().takeIf(List<String>::isNotEmpty)?.let { values ->
            add(JsonObject(base().apply { put("ip", values.asRoutingJsonArray()) }))
        }
        port?.takeIf(String::isNotBlank)?.let { add(JsonObject(base().apply { put("port", JsonPrimitive(it)) })) }
        protocols.cleanRoutingEntries().takeIf(List<String>::isNotEmpty)?.let { values ->
            add(JsonObject(base().apply { put("protocol", values.asRoutingJsonArray()) }))
        }
    }
    return rules.ifEmpty { listOf(JsonObject(base())) }
}

private fun List<String>.cleanRoutingEntries(): List<String> = map(String::trim).filter(String::isNotEmpty)

private fun List<String>.asRoutingJsonArray(): JsonArray = buildJsonArray { forEach { add(JsonPrimitive(it)) } }

/**
 * Reports whether two rules produce the same Xray matching criteria and target outbound, ignoring
 * display metadata ([RoutingRule.id], [RoutingRule.name]) and [RoutingRule.enabled].
 */
fun RoutingRule.isEquivalentTo(other: RoutingRule): Boolean = canonicalClauses() == other.canonicalClauses()

private data class CanonicalRoutingClause(
    val outboundTag: String,
    val domains: Set<String>,
    val ips: Set<String>,
    val port: String?,
    val protocols: Set<String>,
    val geoData: RoutingGeoData?,
)

private fun RoutingRule.canonicalClauses(): Set<CanonicalRoutingClause> {
    val normalizedOutbound = outboundTag.trim()
    val normalizedDomains = domains.mapNotNull(::normalizeDomainEntry).toSet()
    val normalizedIps = ips.map { it.trim().lowercase(Locale.ROOT) }.filter(String::isNotEmpty).toSet()
    val normalizedPort = normalizePort(port)
    val normalizedProtocols = protocols.map { it.trim().lowercase(Locale.ROOT) }.filter(String::isNotEmpty).toSet()
    val normalizedGeoData = geoData.normalized()
    if (operator == RoutingRuleOperator.AND) {
        return setOf(
            CanonicalRoutingClause(
                outboundTag = normalizedOutbound,
                domains = normalizedDomains,
                ips = normalizedIps,
                port = normalizedPort,
                protocols = normalizedProtocols,
                geoData = normalizedGeoData,
            ),
        )
    }
    val clauses = buildSet {
        if (normalizedDomains.isNotEmpty()) {
            add(CanonicalRoutingClause(normalizedOutbound, normalizedDomains, emptySet(), null, emptySet(), normalizedGeoData))
        }
        if (normalizedIps.isNotEmpty()) {
            add(CanonicalRoutingClause(normalizedOutbound, emptySet(), normalizedIps, null, emptySet(), normalizedGeoData))
        }
        if (normalizedPort != null) {
            add(CanonicalRoutingClause(normalizedOutbound, emptySet(), emptySet(), normalizedPort, emptySet(), normalizedGeoData))
        }
        if (normalizedProtocols.isNotEmpty()) {
            add(CanonicalRoutingClause(normalizedOutbound, emptySet(), emptySet(), null, normalizedProtocols, normalizedGeoData))
        }
    }
    return clauses.ifEmpty {
        setOf(CanonicalRoutingClause(normalizedOutbound, emptySet(), emptySet(), null, emptySet(), normalizedGeoData))
    }
}

private fun normalizeDomainEntry(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    return if (trimmed.startsWith("regexp:", ignoreCase = true)) {
        "regexp:${trimmed.substring("regexp:".length)}"
    } else {
        trimmed.lowercase(Locale.ROOT)
    }
}

private fun normalizePort(raw: String?): String? {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    return trimmed
        .split(',')
        .mapNotNull { token -> token.replace(" ", "").takeIf(String::isNotEmpty) }
        .distinct()
        .sorted()
        .joinToString(",")
        .takeIf(String::isNotEmpty)
}

private fun RoutingGeoData?.normalized(): RoutingGeoData? {
    val geoip = this?.geoipUrl?.trim()?.takeIf(String::isNotEmpty)
    val geosite = this?.geositeUrl?.trim()?.takeIf(String::isNotEmpty)
    return if (geoip == null && geosite == null) null else RoutingGeoData(geoip, geosite)
}

enum class RoutingRulePreset(val id: String) {
    Russia("russia"),
    China("china"),
    Iran("iran"),
}

object RoutingRuleCatalog {
    const val RULE_ID_RU_DIRECT = "ru-direct"
    const val RULE_ID_CN_DIRECT = "cn-direct"
    const val RULE_ID_IR_DIRECT = "ir-direct"
    const val RULE_ID_BLOCK_QUIC = "block-quic"
    const val RULE_ID_BLOCK_ADS = "block-ads"

    private val ruDirectDomains = listOf(
        "domain:ru",
        "domain:su",
        "domain:xn--p1ai",
        "geosite:category-ru",
    )
    private val ruDirectIps = listOf("geoip:ru")

    private val cnDirectDomains = listOf(
        "domain:cn",
        "geosite:cn",
    )
    private val cnDirectIps = listOf("geoip:cn")

    private val irDirectDomains = listOf(
        "domain:ir",
        "domain:xn--mgba3a4f16a",
        "geosite:category-ir",
    )
    private val irDirectIps = listOf("geoip:ir")

    private fun ruDirectRule(): RoutingRule = RoutingRule(
        id = RULE_ID_RU_DIRECT,
        name = "Bypass Russian domains and IPs",
        outboundTag = "direct",
        domains = ruDirectDomains,
        ips = ruDirectIps,
        operator = RoutingRuleOperator.OR,
    )

    private fun cnDirectRule(): RoutingRule = RoutingRule(
        id = RULE_ID_CN_DIRECT,
        name = "Bypass Chinese domains and IPs",
        outboundTag = "direct",
        domains = cnDirectDomains,
        ips = cnDirectIps,
        operator = RoutingRuleOperator.OR,
    )

    private fun irDirectRule(): RoutingRule = RoutingRule(
        id = RULE_ID_IR_DIRECT,
        name = "Bypass Iranian domains and IPs",
        outboundTag = "direct",
        domains = irDirectDomains,
        ips = irDirectIps,
        operator = RoutingRuleOperator.OR,
    )

    private fun blockQuicRule(enabled: Boolean): RoutingRule = RoutingRule(
        id = RULE_ID_BLOCK_QUIC,
        name = "Block QUIC",
        outboundTag = "block",
        protocols = listOf("quic"),
        enabled = enabled,
    )

    private fun blockAdsRule(): RoutingRule = RoutingRule(
        id = RULE_ID_BLOCK_ADS,
        name = "Block ads",
        outboundTag = "block",
        domains = listOf("geosite:category-ads-all"),
        enabled = false,
    )

    fun rulesFor(preset: RoutingRulePreset): List<RoutingRule> = listOf(
        when (preset) {
            RoutingRulePreset.Russia -> ruDirectRule()
            RoutingRulePreset.China -> cnDirectRule()
            RoutingRulePreset.Iran -> irDirectRule()
        },
        blockQuicRule(enabled = true),
        blockAdsRule(),
    )

    fun presetRulesById(): Map<String, RoutingRule> = listOf(
        ruDirectRule(),
        cnDirectRule(),
        irDirectRule(),
        blockQuicRule(enabled = true),
        blockAdsRule(),
    ).associateBy(RoutingRule::id)

    fun missingRulesFor(preset: RoutingRulePreset, existing: List<RoutingRule>): List<RoutingRule> = rulesFor(preset)
        .filterNot { candidate -> existing.any { it.isEquivalentTo(candidate) } }

    fun appendMissingRules(existing: List<RoutingRule>, candidates: List<RoutingRule>): List<RoutingRule> {
        val result = existing.toMutableList()
        val usedIds = existing.mapTo(mutableSetOf()) { it.id }
        for (candidate in candidates) {
            if (result.any { it.isEquivalentTo(candidate) }) continue
            val uniqueId = allocateUniqueId(candidate.id, usedIds)
            usedIds += uniqueId
            result += if (uniqueId == candidate.id) candidate else candidate.copy(id = uniqueId)
        }
        return result
    }

    /**
     * The rules older versions shipped on fresh installs. Used only by settings migration to
     * preserve existing installs that upgrade from before presets replaced shipped defaults.
     */
    fun legacyDefaults(): List<RoutingRule> = listOf(
        ruDirectRule(),
        blockAdsRule(),
        blockQuicRule(enabled = false),
    )

    fun legacyDefaultIds(): Set<String> = legacyDefaults().mapTo(mutableSetOf()) { it.id }

    fun mergeLegacyDefaults(savedRules: List<RoutingRule>, deletedDefaultRuleIds: Set<String> = emptySet()): List<RoutingRule> {
        val normalizedRules = savedRules.map { rule ->
            if (rule.isUntouchedLegacyRuDirect()) {
                rule.copy(domains = ruDirectDomains, ips = ruDirectIps)
            } else {
                rule
            }
        }.filterNot { rule ->
            rule.id == "default-proxy" ||
                rule.id == "lan-ip-direct" ||
                rule.id == "lan-domain-direct"
        }
        val existingIds = normalizedRules.mapTo(mutableSetOf()) { it.id }
        val missingDefaultRules = legacyDefaults().filterNot { it.id in existingIds || it.id in deletedDefaultRuleIds }
        if (missingDefaultRules.isEmpty()) return normalizedRules
        return normalizedRules + missingDefaultRules
    }

    private fun RoutingRule.isUntouchedLegacyRuDirect(): Boolean = id == RULE_ID_RU_DIRECT &&
        name == "Bypass Russian domains and IPs" &&
        outboundTag == "direct" &&
        ips == ruDirectIps &&
        domains in listOf(
            listOf("domain:ru"),
            listOf("domain:ru", "geosite:ru"),
        )

    private fun allocateUniqueId(baseId: String, usedIds: Set<String>): String {
        if (baseId !in usedIds) return baseId
        var suffix = 2
        while ("$baseId-$suffix" in usedIds) suffix++
        return "$baseId-$suffix"
    }
}
