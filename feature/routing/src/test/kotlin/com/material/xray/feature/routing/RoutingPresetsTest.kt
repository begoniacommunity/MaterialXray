package com.material.xray.feature.routing

import com.material.xray.core.model.RoutingRuleCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RoutingPresetsTest {
    @Test
    fun `presetRuleBaseId matches exact preset ids and numeric deduplication suffixes only`() {
        assertEquals(RoutingRuleCatalog.RULE_ID_RU_DIRECT, presetRuleBaseId("ru-direct"))
        assertEquals(RoutingRuleCatalog.RULE_ID_CN_DIRECT, presetRuleBaseId("cn-direct"))
        assertEquals(RoutingRuleCatalog.RULE_ID_IR_DIRECT, presetRuleBaseId("ir-direct"))
        assertEquals(RoutingRuleCatalog.RULE_ID_BLOCK_QUIC, presetRuleBaseId("block-quic"))
        assertEquals(RoutingRuleCatalog.RULE_ID_BLOCK_ADS, presetRuleBaseId("block-ads"))
        assertEquals(RoutingRuleCatalog.RULE_ID_BLOCK_ADS, presetRuleBaseId("block-ads-2"))

        assertNull(presetRuleBaseId("block-ads-provider"))
        assertNull(presetRuleBaseId("custom-1234"))
    }
}
