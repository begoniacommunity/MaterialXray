package com.material.xray.core.data.repository

import com.material.xray.core.model.RoutingRule
import com.material.xray.core.model.RoutingRuleCatalog
import com.material.xray.core.model.RoutingRulePreset
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SettingsRoutingRulesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val store by lazy {
        PreferenceDataStores.settings { File(folder.root, "settings.preferences_pb") }
    }
    private val repository by lazy { SettingsRepository(store) { } }

    @Test
    fun `fresh store starts with no custom routing rules`() = runBlocking {
        assertEquals(emptyList<RoutingRule>(), repository.customRoutingRules.first())
    }

    @Test
    fun `applying presets appends only rules that have no equivalent rule yet`() = runBlocking {
        assertEquals(3, repository.appendRoutingRulesIfAbsent(RoutingRuleCatalog.rulesFor(RoutingRulePreset.Russia)))
        assertEquals(
            listOf("ru-direct", "block-quic", "block-ads"),
            repository.customRoutingRules.first().map(RoutingRule::id),
        )

        assertEquals(1, repository.appendRoutingRulesIfAbsent(RoutingRuleCatalog.rulesFor(RoutingRulePreset.China)))
        assertEquals(
            listOf("ru-direct", "block-quic", "block-ads", "cn-direct"),
            repository.customRoutingRules.first().map(RoutingRule::id),
        )

        assertEquals(0, repository.appendRoutingRulesIfAbsent(RoutingRuleCatalog.rulesFor(RoutingRulePreset.Russia)))
        assertEquals(
            listOf("ru-direct", "block-quic", "block-ads", "cn-direct"),
            repository.customRoutingRules.first().map(RoutingRule::id),
        )
    }

    @Test
    fun `deleted legacy defaults stay absent without a serialized custom rule list`() {
        val rules = legacyDefaultRoutingRules(
            stateOverrides = emptyMap(),
            deletedDefaultRuleIds = setOf("ru-direct", "block-ads", "block-quic"),
        )

        assertEquals(emptyList<Any>(), rules)
    }
}
