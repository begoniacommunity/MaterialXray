package com.material.xray.core.xray

import com.material.xray.core.model.RoutingGeoData
import com.material.xray.core.model.RoutingRule
import com.material.xray.core.model.RoutingRuleOperator
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderGeoDataTest {
    private val geoipUrl = "https://cdn.example/geoip.dat"
    private val geositeUrl = "https://cdn.example/geosite.dat"
    private val geoData = RoutingGeoData(geoipUrl = geoipUrl, geositeUrl = geositeUrl)
    private val geoipFile = providerGeoDataFileName(geoipUrl)
    private val geositeFile = providerGeoDataFileName(geositeUrl)

    @Test
    fun `reads category codes from geodata list`() {
        val bytes = geoDataList(
            entry(stringField(1, "win-spy"), stringField(2, "ignored domain payload")),
            // Field order is not guaranteed, so the code may follow other fields.
            entry(stringField(3, "x"), varintField(4, 300), stringField(1, "WHITELIST")),
        )

        assertEquals(setOf("WIN-SPY", "WHITELIST"), readGeoDataCodes(ByteArrayInputStream(bytes)))
    }

    @Test
    fun `rejects data that is not a geodata list`() {
        val html = "<html>captive portal</html>".toByteArray()

        assertThrows(IOException::class.java) { readGeoDataCodes(ByteArrayInputStream(html)) }
    }

    @Test
    fun `rejects oversized code length instead of allocating it`() {
        val bytes = lengthDelimited(1, varint(0x0A) + varint(Long.MAX_VALUE shr 1))

        assertThrows(IOException::class.java) { readGeoDataCodes(ByteArrayInputStream(bytes)) }
    }

    @Test
    fun `rejects truncated geodata`() {
        val bytes = geoDataList(entry(stringField(1, "WIN-SPY")))

        assertThrows(IOException::class.java) {
            readGeoDataCodes(ByteArrayInputStream(bytes.copyOf(bytes.size - 2)))
        }
    }

    @Test
    fun `provider entries point at the provider file when it defines them`() {
        val rule = providerRule(domains = listOf("geosite:win-spy", "geosite:category-ads@ads", "domain:example.com"))

        val resolution = resolve(listOf(rule), providerGeosite = setOf("WIN-SPY", "CATEGORY-ADS"))

        assertEquals(
            listOf("ext:$geositeFile:win-spy", "ext:$geositeFile:category-ads@ads", "domain:example.com"),
            resolution.rules.single().domains,
        )
        assertEquals(setOf(geositeUrl), resolution.usedUrls)
        assertTrue(resolution.unavailableUrls.isEmpty())
        assertTrue(resolution.droppedEntries.isEmpty())
    }

    @Test
    fun `negated ip entries keep their negation`() {
        val rule = providerRule(ips = listOf("!geoip:direct", "geoip:!private"))

        val resolution = resolve(listOf(rule), providerGeoip = setOf("DIRECT", "PRIVATE"))

        assertEquals(listOf("!ext:$geoipFile:direct", "ext:$geoipFile:!private"), resolution.rules.single().ips)
    }

    @Test
    fun `missing provider file falls back to default data and drops the rest`() {
        val rule = providerRule(
            domains = listOf("geosite:category-ru", "geosite:whitelist"),
            ips = listOf("geoip:private", "geoip:direct"),
        )

        val resolution = resolve(
            listOf(rule),
            providerGeoip = null,
            providerGeosite = null,
            defaultGeoip = setOf("PRIVATE"),
            defaultGeosite = setOf("CATEGORY-RU"),
        )

        val resolved = resolution.rules.single()
        assertEquals(listOf("geosite:category-ru"), resolved.domains)
        assertEquals(listOf("geoip:private"), resolved.ips)
        assertEquals(setOf(geoipUrl, geositeUrl), resolution.unavailableUrls)
        assertEquals(listOf("geosite:whitelist", "geoip:direct"), resolution.droppedEntries)
    }

    @Test
    fun `rule left without conditions is dropped instead of matching all traffic`() {
        val blockRule = providerRule(outboundTag = "block", domains = listOf("geosite:win-spy"))

        val resolution = resolve(listOf(blockRule), providerGeosite = null)

        assertTrue(resolution.rules.isEmpty())
    }

    @Test
    fun `AND rule that loses a whole condition is dropped`() {
        val rule = providerRule(
            domains = listOf("geosite:win-spy"),
            ips = listOf("geoip:private"),
            operator = RoutingRuleOperator.AND,
        )

        val resolution = resolve(listOf(rule), providerGeosite = null, defaultGeoip = setOf("PRIVATE"))

        assertTrue(resolution.rules.isEmpty())
    }

    @Test
    fun `OR rule keeps its remaining conditions`() {
        val rule = providerRule(domains = listOf("geosite:win-spy"), ips = listOf("geoip:private"))

        val resolution = resolve(listOf(rule), providerGeosite = null, defaultGeoip = setOf("PRIVATE"))

        val resolved = resolution.rules.single()
        assertTrue(resolved.domains.isEmpty())
        assertEquals(listOf("geoip:private"), resolved.ips)
    }

    @Test
    fun `rules without provider geodata are left alone`() {
        val custom = RoutingRule(id = "custom", name = "Custom", outboundTag = "block", domains = listOf("geosite:nope"))

        val resolution = resolve(listOf(custom), defaultGeosite = emptySet())

        assertEquals(listOf(custom), resolution.rules)
        assertTrue(resolution.droppedEntries.isEmpty())
    }

    @Test
    fun `raw config rewrites domain, domains and ip entries to provider files`() {
        val raw = """
            {
              "routing": {
                "rules": [
                  {
                    "domain": ["keyword:yandex", "geosite:win-update", "geosite:category-ads@ads"],
                    "outboundTag": "DIRECT"
                  },
                  {
                    "domains": ["geosite:category-ru", "domain:example.com"],
                    "balancerTag": "BRIDGE"
                  },
                  {
                    "ip": ["!geoip:telegram", "geoip:private", "1.1.1.1/32"],
                    "outboundTag": "tg-proxy"
                  }
                ]
              }
            }
        """.trimIndent()

        val resolution = resolveRawConfigGeoData(
            rawJson = raw,
            geoData = geoData,
            defaultGeoipCodes = setOf("PRIVATE"),
            defaultGeositeCodes = setOf("CATEGORY-RU"),
            providerCodes = { url ->
                when (url) {
                    geoipUrl -> setOf("TELEGRAM")
                    geositeUrl -> setOf("WIN-UPDATE", "CATEGORY-ADS")
                    else -> null
                }
            },
        )

        val rules = Json.parseToJsonElement(resolution.rawJson).jsonObject["routing"]!!.jsonObject["rules"]!!.jsonArray
        assertEquals(3, rules.size)
        assertEquals(
            listOf("keyword:yandex", "ext:$geositeFile:win-update", "ext:$geositeFile:category-ads@ads"),
            rules[0].jsonObject["domain"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(
            listOf("geosite:category-ru", "domain:example.com"),
            rules[1].jsonObject["domains"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(
            listOf("!ext:$geoipFile:telegram", "geoip:private", "1.1.1.1/32"),
            rules[2].jsonObject["ip"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(setOf(geoipUrl, geositeUrl), resolution.usedUrls)
        assertTrue(resolution.unavailableUrls.isEmpty())
        assertTrue(resolution.droppedEntries.isEmpty())
    }

    @Test
    fun `raw config drops unknown entries and emptied rules in compatibility mode`() {
        val raw = """
            {
              "routing": {
                "rules": [
                  {
                    "domain": ["geosite:yandex", "geosite:win-update"],
                    "outboundTag": "DIRECT"
                  },
                  {
                    "ip": ["geoip:telegram"],
                    "outboundTag": "tg-proxy"
                  },
                  {
                    "domain": ["geosite:telegram"],
                    "outboundTag": "tg-proxy"
                  }
                ]
              }
            }
        """.trimIndent()

        val resolution = resolveRawConfigGeoData(
            rawJson = raw,
            geoData = geoData,
            defaultGeoipCodes = setOf("PRIVATE", "RU"),
            defaultGeositeCodes = setOf("YANDEX", "TELEGRAM"),
            providerCodes = { null },
        )

        val rules = Json.parseToJsonElement(resolution.rawJson).jsonObject["routing"]!!.jsonObject["rules"]!!.jsonArray
        assertEquals(2, rules.size)
        assertEquals(
            listOf("geosite:yandex"),
            rules[0].jsonObject["domain"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(
            listOf("geosite:telegram"),
            rules[1].jsonObject["domain"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(setOf(geoipUrl, geositeUrl), resolution.unavailableUrls)
        assertEquals(listOf("geosite:win-update", "geoip:telegram"), resolution.droppedEntries)
    }

    @Test
    fun `raw config without provider geodata still drops unknown codes against default data`() {
        val raw = """
            {
              "routing": {
                "rules": [
                  {"domain": ["geosite:win-update", "geosite:yandex"], "outboundTag": "DIRECT"},
                  {"ip": ["geoip:telegram"], "outboundTag": "tg-proxy"}
                ]
              }
            }
        """.trimIndent()

        val resolution = resolveRawConfigGeoData(
            rawJson = raw,
            geoData = null,
            defaultGeoipCodes = setOf("PRIVATE"),
            defaultGeositeCodes = setOf("YANDEX"),
            providerCodes = { null },
        )

        val rules = Json.parseToJsonElement(resolution.rawJson).jsonObject["routing"]!!.jsonObject["rules"]!!.jsonArray
        assertEquals(1, rules.size)
        assertEquals(listOf("geosite:yandex"), rules[0].jsonObject["domain"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue(resolution.unavailableUrls.isEmpty())
        assertEquals(listOf("geosite:win-update", "geoip:telegram"), resolution.droppedEntries)
    }

    @Test
    fun `raw config leaves entries untouched when default geodata codes are unavailable`() {
        val raw = """{"routing":{"rules":[{"domain":["geosite:win-update"],"ip":["geoip:telegram"],"outboundTag":"DIRECT"}]}}"""

        val resolution = resolveRawConfigGeoData(
            rawJson = raw,
            geoData = null,
            defaultGeoipCodes = null,
            defaultGeositeCodes = null,
            providerCodes = { null },
        )

        assertEquals(raw, resolution.rawJson)
        assertTrue(resolution.droppedEntries.isEmpty())
    }

    @Test
    fun `raw config resolves string-form and source ip conditions`() {
        val raw = """
            {
              "routing": {
                "rules": [
                  {"domain": "geosite:win-update", "source": "geoip:telegram", "outboundTag": "DIRECT"},
                  {"ip": "geoip:telegram", "sourceIP": ["geoip:private", "geoip:missing"], "outboundTag": "proxy"}
                ]
              }
            }
        """.trimIndent()

        val resolved = resolveRawConfigGeoData(
            rawJson = raw,
            geoData = geoData,
            defaultGeoipCodes = setOf("PRIVATE"),
            defaultGeositeCodes = emptySet(),
            providerCodes = { url ->
                when (url) {
                    geoipUrl -> setOf("TELEGRAM")
                    geositeUrl -> setOf("WIN-UPDATE")
                    else -> null
                }
            },
        )
        val rules = Json.parseToJsonElement(resolved.rawJson).jsonObject["routing"]!!.jsonObject["rules"]!!.jsonArray
        assertEquals(2, rules.size)
        assertEquals("ext:$geositeFile:win-update", rules[0].jsonObject["domain"]!!.jsonPrimitive.content)
        assertEquals("ext:$geoipFile:telegram", rules[0].jsonObject["source"]!!.jsonPrimitive.content)
        assertEquals("ext:$geoipFile:telegram", rules[1].jsonObject["ip"]!!.jsonPrimitive.content)
        assertEquals(listOf("geoip:private"), rules[1].jsonObject["sourceIP"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("geoip:missing"), resolved.droppedEntries)

        val compat = resolveRawConfigGeoData(
            rawJson = raw,
            geoData = geoData,
            defaultGeoipCodes = setOf("PRIVATE"),
            defaultGeositeCodes = emptySet(),
            providerCodes = { null },
        )
        val compatRules = Json.parseToJsonElement(compat.rawJson).jsonObject["routing"]!!.jsonObject["rules"]!!.jsonArray
        assertTrue(compatRules.isEmpty())
        assertEquals(setOf(geoipUrl, geositeUrl), compat.unavailableUrls)
    }

    @Test
    fun `raw config resolves profile dns filters only when enabled and fails closed when unavailable`() {
        val raw = """
            {
              "dns": {
                "servers": [
                  "localhost",
                  {"address": "1.1.1.1", "domains": ["geosite:win-update"]},
                  {"address": "2.2.2.2", "domains": ["geosite:private"], "expectIPs": ["geoip:telegram"]},
                  {"address": "3.3.3.3", "domains": ["geosite:private"], "expectedIPs": ["geoip:telegram"], "expectIPs": ["geoip:missing"], "unexpectedIPs": "geoip:bad"},
                  {"address": "8.8.8.8", "domains": ["geosite:private", "geosite:win-update"], "expectIPs": ["geoip:private", "geoip:telegram"]}
                ]
              }
            }
        """.trimIndent()

        val ignoredDns = resolveRawConfigGeoData(
            rawJson = raw,
            geoData = geoData,
            defaultGeoipCodes = setOf("PRIVATE"),
            defaultGeositeCodes = setOf("PRIVATE"),
            providerCodes = { null },
            includeDns = false,
        )
        assertEquals(raw, ignoredDns.rawJson)
        assertTrue(ignoredDns.unavailableUrls.isEmpty())

        val compatDns = resolveRawConfigGeoData(
            rawJson = raw,
            geoData = geoData,
            defaultGeoipCodes = setOf("PRIVATE"),
            defaultGeositeCodes = setOf("PRIVATE"),
            providerCodes = { null },
            includeDns = true,
        )
        val compatServers = Json.parseToJsonElement(compatDns.rawJson).jsonObject["dns"]!!.jsonObject["servers"]!!.jsonArray
        assertEquals(2, compatServers.size)
        assertEquals("localhost", compatServers[0].jsonPrimitive.content)
        assertEquals("8.8.8.8", compatServers[1].jsonObject["address"]!!.jsonPrimitive.content)
        assertEquals(
            listOf("geosite:private"),
            compatServers[1].jsonObject["domains"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(
            listOf("geoip:private"),
            compatServers[1].jsonObject["expectIPs"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(setOf(geoipUrl, geositeUrl), compatDns.unavailableUrls)

        val resolvedDns = resolveRawConfigGeoData(
            rawJson = raw,
            geoData = geoData,
            defaultGeoipCodes = setOf("PRIVATE"),
            defaultGeositeCodes = setOf("PRIVATE"),
            providerCodes = { url ->
                when (url) {
                    geoipUrl -> setOf("TELEGRAM", "BAD")
                    geositeUrl -> setOf("WIN-UPDATE")
                    else -> null
                }
            },
            includeDns = true,
        )
        val resolvedServers = Json.parseToJsonElement(resolvedDns.rawJson).jsonObject["dns"]!!.jsonObject["servers"]!!.jsonArray
        assertEquals(5, resolvedServers.size)
        val server3 = resolvedServers[3].jsonObject
        assertEquals(listOf("ext:$geoipFile:telegram"), server3["expectedIPs"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertNull(server3["expectIPs"])
        assertEquals("ext:$geoipFile:bad", server3["unexpectedIPs"]!!.jsonPrimitive.content)
    }

    @Test
    fun `fresh file is not downloaded again`() {
        val now = PROVIDER_GEO_DATA_STALE_AFTER_MS * 2

        assertFalse(needsDownload(lastModified = now - 1, now = now, force = true))
    }

    @Test
    fun `missing or stale file waits out a recent failure unless forced`() {
        val now = PROVIDER_GEO_DATA_STALE_AFTER_MS * 2
        val recentFailure = ProviderGeoDataFailure(now - PROVIDER_GEO_DATA_RETRY_AFTER_MS + 1, throughTunnel = false)
        val oldFailure = ProviderGeoDataFailure(now - PROVIDER_GEO_DATA_RETRY_AFTER_MS, throughTunnel = false)
        val stale = now - PROVIDER_GEO_DATA_STALE_AFTER_MS

        assertTrue(needsDownload(now = now))
        assertFalse(needsDownload(lastFailure = recentFailure, now = now))
        assertTrue(needsDownload(lastFailure = recentFailure, now = now, force = true))
        assertTrue(needsDownload(lastFailure = oldFailure, now = now))
        assertFalse(needsDownload(lastModified = stale, lastFailure = recentFailure, now = now))
        assertTrue(needsDownload(lastModified = stale, now = now))
    }

    @Test
    fun `direct failure does not delay an attempt through the tunnel`() {
        val now = PROVIDER_GEO_DATA_STALE_AFTER_MS * 2
        val directFailure = ProviderGeoDataFailure(now - 1, throughTunnel = false)
        val tunnelFailure = ProviderGeoDataFailure(now - 1, throughTunnel = true)

        assertTrue(needsDownload(lastFailure = directFailure, now = now, throughTunnel = true))
        assertFalse(needsDownload(lastFailure = tunnelFailure, now = now, throughTunnel = true))
        assertFalse(needsDownload(lastFailure = tunnelFailure, now = now, throughTunnel = false))
    }

    @Test
    fun `file name is stable per url`() {
        assertEquals(providerGeoDataFileName(geoipUrl), providerGeoDataFileName(geoipUrl))
        assertFalse(providerGeoDataFileName(geoipUrl) == providerGeoDataFileName(geositeUrl))
        assertTrue(Regex("provider-[0-9a-f]{16}\\.dat").matches(providerGeoDataFileName(geoipUrl)))
    }

    @Test
    fun `notice reports downloads, compatibility mode and data ready to apply`() {
        val urls = setOf(geoipUrl, geositeUrl)
        val all = setOf(geoipFile, geositeFile)

        assertEquals(
            ProviderGeoDataNotice.Downloading,
            providerGeoDataNotice(urls, ProviderGeoDataState(downloading = setOf(geoipUrl)), connected = true),
        )
        assertEquals(
            ProviderGeoDataNotice.CompatibilityMode,
            providerGeoDataNotice(urls, ProviderGeoDataState(availableFiles = setOf(geoipFile)), connected = false),
        )
        val startedWithout = ProviderGeoDataState(availableFiles = all, activeUnavailableUrls = setOf(geositeUrl))
        assertEquals(ProviderGeoDataNotice.ReadyToApply, providerGeoDataNotice(urls, startedWithout, connected = true))
        assertNull(providerGeoDataNotice(urls, startedWithout, connected = false))
        assertNull(providerGeoDataNotice(urls, ProviderGeoDataState(availableFiles = all), connected = true))
        // Data the running connection lacked belongs to another provider once the selection changes.
        val otherUrl = "https://other.example/geosite.dat"
        val otherAvailable = startedWithout.copy(availableFiles = all + providerGeoDataFileName(otherUrl))
        assertNull(providerGeoDataNotice(setOf(otherUrl), otherAvailable, connected = true))
    }

    private fun needsDownload(
        lastModified: Long? = null,
        lastFailure: ProviderGeoDataFailure? = null,
        now: Long,
        force: Boolean = false,
        throughTunnel: Boolean = false,
    ) = providerGeoDataNeedsDownload(lastModified, lastFailure, now, force, throughTunnel)

    private fun providerRule(
        outboundTag: String = "direct",
        domains: List<String> = emptyList(),
        ips: List<String> = emptyList(),
        operator: RoutingRuleOperator = RoutingRuleOperator.OR,
    ) = RoutingRule(
        id = "happ-$outboundTag",
        name = "Provider",
        outboundTag = outboundTag,
        domains = domains,
        ips = ips,
        operator = operator,
        geoData = geoData,
    )

    private fun resolve(
        rules: List<RoutingRule>,
        providerGeoip: Set<String>? = emptySet(),
        providerGeosite: Set<String>? = emptySet(),
        defaultGeoip: Set<String> = emptySet(),
        defaultGeosite: Set<String> = emptySet(),
    ) = resolveProviderGeoData(rules, defaultGeoip, defaultGeosite) { url ->
        when (url) {
            geoipUrl -> providerGeoip
            geositeUrl -> providerGeosite
            else -> null
        }
    }

    private fun geoDataList(vararg entries: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        entries.forEach { write(lengthDelimited(1, it)) }
    }.toByteArray()

    private fun entry(vararg fields: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        fields.forEach(::write)
    }.toByteArray()

    private fun stringField(number: Int, value: String) = lengthDelimited(number, value.toByteArray())

    private fun varintField(number: Int, value: Long) = varint((number shl 3).toLong()) + varint(value)

    private fun lengthDelimited(number: Int, payload: ByteArray) = varint(((number shl 3) or 2).toLong()) + varint(payload.size.toLong()) + payload

    private fun varint(value: Long): ByteArray {
        val output = ByteArrayOutputStream()
        var remaining = value
        while (remaining >= 0x80) {
            output.write(((remaining and 0x7F) or 0x80).toInt())
            remaining = remaining ushr 7
        }
        output.write(remaining.toInt())
        return output.toByteArray()
    }
}
