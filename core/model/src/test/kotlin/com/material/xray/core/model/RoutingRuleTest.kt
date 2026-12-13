package com.material.xray.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RoutingRuleTest {
    private fun rule(
        domains: List<String> = emptyList(),
        ips: List<String> = emptyList(),
        port: String? = null,
        protocols: List<String> = emptyList(),
    ) = RoutingRule(
        id = "test",
        name = "Test",
        outboundTag = "direct",
        domains = domains,
        ips = ips,
        port = port,
        protocols = protocols,
    )

    @Test
    fun ruleWithoutAnyConditionMatchesAllTraffic() {
        assertTrue(rule().matchesAllTraffic())
    }

    @Test
    fun blankConditionsAreTreatedAsAbsent() {
        assertTrue(
            rule(
                domains = listOf("", "  "),
                ips = listOf(" "),
                port = "   ",
                protocols = listOf(""),
            ).matchesAllTraffic(),
        )
    }

    @Test
    fun anySingleConditionStopsTheRuleFromMatchingAllTraffic() {
        assertFalse(rule(domains = listOf("domain:ru")).matchesAllTraffic())
        assertFalse(rule(ips = listOf("geoip:ru")).matchesAllTraffic())
        assertFalse(rule(port = "443").matchesAllTraffic())
        assertFalse(rule(protocols = listOf("tls")).matchesAllTraffic())
    }

    @Test
    fun presetRulesFollowRequestedOrderAndNeverMatchAllTraffic() {
        RoutingRulePreset.entries.forEach { preset ->
            val rules = RoutingRuleCatalog.rulesFor(preset)
            assertEquals(3, rules.size)
            rules.forEach { rule ->
                assertFalse("${preset.id}:${rule.id}", rule.matchesAllTraffic())
            }
            assertEquals("direct", rules[0].outboundTag)
            assertEquals(RoutingRuleOperator.OR, rules[0].operator)
            assertTrue(rules[0].enabled)

            assertEquals(RoutingRuleCatalog.RULE_ID_BLOCK_QUIC, rules[1].id)
            assertEquals("block", rules[1].outboundTag)
            assertEquals(listOf("quic"), rules[1].protocols)
            assertTrue(rules[1].enabled)

            assertEquals(RoutingRuleCatalog.RULE_ID_BLOCK_ADS, rules[2].id)
            assertEquals("block", rules[2].outboundTag)
            assertEquals(listOf("geosite:category-ads-all"), rules[2].domains)
            assertFalse(rules[2].enabled)
        }
    }

    @Test
    fun equivalenceIgnoresMetadataEnabledStateOrderAndCase() {
        val quicAnd = RoutingRule(
            id = "block-quic",
            name = "Block QUIC",
            outboundTag = "block",
            protocols = listOf("quic"),
            operator = RoutingRuleOperator.AND,
            enabled = true,
        )
        val quicManualOr = RoutingRule(
            id = "custom-99",
            name = "Disable HTTP3",
            outboundTag = "block",
            protocols = listOf(" QUIC "),
            operator = RoutingRuleOperator.OR,
            enabled = false,
        )
        assertTrue(quicAnd.isEquivalentTo(quicManualOr))

        val ruPreset = RoutingRuleCatalog.rulesFor(RoutingRulePreset.Russia).first()
        val ruReordered = ruPreset.copy(
            id = "custom-ru",
            name = "RU direct",
            domains = ruPreset.domains.reversed().map(String::uppercase),
            ips = listOf("GEOIP:RU"),
            enabled = false,
        )
        assertTrue(ruPreset.isEquivalentTo(ruReordered))
        assertFalse(ruPreset.isEquivalentTo(ruPreset.copy(operator = RoutingRuleOperator.AND)))
        assertFalse(ruPreset.isEquivalentTo(ruPreset.copy(outboundTag = "proxy")))
        assertFalse(ruPreset.isEquivalentTo(ruPreset.copy(domains = ruPreset.domains + "domain:example.com")))
    }

    @Test
    fun equivalencePreservesCaseSensitivityForRegexpDomains() {
        val lower = rule(domains = listOf("regexp:^foo$"))
        val upper = rule(domains = listOf("REGEXP:^FOO$"))
        val normalizedPrefix = rule(domains = listOf("REGEXP:^foo$"))

        assertFalse(lower.isEquivalentTo(upper))
        assertTrue(lower.isEquivalentTo(normalizedPrefix))
    }

    @Test
    fun appendMissingRulesSkipsEquivalentRulesAndAvoidsIdCollisions() {
        val afterRussia = RoutingRuleCatalog.appendMissingRules(
            existing = emptyList(),
            candidates = RoutingRuleCatalog.rulesFor(RoutingRulePreset.Russia),
        )
        assertEquals(listOf("ru-direct", "block-quic", "block-ads"), afterRussia.map(RoutingRule::id))

        val renamedAndToggled = afterRussia.map { rule ->
            if (rule.id == "block-quic") rule.copy(name = "No QUIC", enabled = false) else rule
        }
        val afterChina = RoutingRuleCatalog.appendMissingRules(
            existing = renamedAndToggled,
            candidates = RoutingRuleCatalog.rulesFor(RoutingRulePreset.China),
        )
        assertEquals(listOf("ru-direct", "block-quic", "block-ads", "cn-direct"), afterChina.map(RoutingRule::id))
        assertFalse(afterChina.first { it.id == "block-quic" }.enabled)

        // If an existing rule shares a preset id but was edited into a different rule, appending must allocate a fresh id.
        val customizedBlockAds = afterChina.map { rule ->
            if (rule.id == "block-ads") rule.copy(domains = rule.domains + "domain:tracker.example") else rule
        }
        val afterIran = RoutingRuleCatalog.appendMissingRules(
            existing = customizedBlockAds,
            candidates = RoutingRuleCatalog.rulesFor(RoutingRulePreset.Iran),
        )
        assertEquals(
            listOf("ru-direct", "block-quic", "block-ads", "cn-direct", "ir-direct", "block-ads-2"),
            afterIran.map(RoutingRule::id),
        )
        assertEquals(afterIran.size, afterIran.map(RoutingRule::id).distinct().size)
    }
}
