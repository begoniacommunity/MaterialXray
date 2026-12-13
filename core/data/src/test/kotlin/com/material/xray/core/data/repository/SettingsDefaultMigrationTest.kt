package com.material.xray.core.data.repository

import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.material.xray.core.model.DnsPreset
import com.material.xray.core.model.RoutingPolicyControl
import com.material.xray.core.model.RoutingRule
import com.material.xray.core.model.RoutingRuleCatalog
import com.material.xray.core.xray.GeoDataDefaults
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsDefaultMigrationTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `known previous default is removed so current default can apply`() = runTest {
        val preferences = mutablePreferencesOf(SettingsRepository.XRAY_BUFFER_SIZE_KIB to 512)
        val migration = SettingsDefaultMigration()

        assertTrue(migration.shouldMigrate(preferences))
        val migrated = migration.migrate(preferences)

        assertNull(migrated[SettingsRepository.XRAY_BUFFER_SIZE_KIB])
        assertEquals(CURRENT_SETTINGS_DEFAULTS_REVISION, migrated[SETTINGS_DEFAULTS_REVISION])
    }

    @Test
    fun `non-default value survives migration`() = runTest {
        val preferences = mutablePreferencesOf(SettingsRepository.XRAY_BUFFER_SIZE_KIB to 1024)

        val migrated = SettingsDefaultMigration().migrate(preferences)

        assertEquals(1024, migrated[SettingsRepository.XRAY_BUFFER_SIZE_KIB])
    }

    @Test
    fun `previous TUN name default is removed for automatic selection`() = runTest {
        val preferences = mutablePreferencesOf(SettingsRepository.TUN_NAME to "xray0")

        val migrated = SettingsDefaultMigration().migrate(preferences)

        assertNull(migrated[SettingsRepository.TUN_NAME])
        assertEquals(CURRENT_SETTINGS_DEFAULTS_REVISION, migrated[SETTINGS_DEFAULTS_REVISION])
    }

    @Test
    fun `previous routing domain strategy default is removed for both routing sources`() = runTest {
        val preferences = mutablePreferencesOf(
            SETTINGS_DEFAULTS_REVISION to 9,
            SettingsRepository.ROUTING_DOMAIN_STRATEGY to "IPOnDemand",
            SettingsRepository.PROVIDER_ROUTING_DOMAIN_STRATEGY to "IPOnDemand",
        )

        val migrated = SettingsDefaultMigration().migrate(preferences)

        assertNull(migrated[SettingsRepository.ROUTING_DOMAIN_STRATEGY])
        assertNull(migrated[SettingsRepository.PROVIDER_ROUTING_DOMAIN_STRATEGY])
    }

    @Test
    fun `chosen routing domain strategy survives migration`() = runTest {
        val preferences = mutablePreferencesOf(
            SETTINGS_DEFAULTS_REVISION to 9,
            SettingsRepository.ROUTING_DOMAIN_STRATEGY to "AsIs",
        )

        val migrated = SettingsDefaultMigration().migrate(preferences)

        assertEquals("AsIs", migrated[SettingsRepository.ROUTING_DOMAIN_STRATEGY])
    }

    @Test
    fun `removed latency DNS setting is deleted`() = runTest {
        val latencyDnsServers = stringPreferencesKey("latency_dns_servers")
        val preferences = mutablePreferencesOf(
            SETTINGS_DEFAULTS_REVISION to 2,
            latencyDnsServers to "9.9.9.9",
        )

        val migrated = SettingsDefaultMigration().migrate(preferences)

        assertNull(migrated[latencyDnsServers])
        assertEquals(CURRENT_SETTINGS_DEFAULTS_REVISION, migrated[SETTINGS_DEFAULTS_REVISION])
    }

    @Test
    fun `migration leaves a resolver list that matches no provider alone`() = runTest {
        val preferences = mutablePreferencesOf(
            SETTINGS_DEFAULTS_REVISION to 3,
            SettingsRepository.LEGACY_ALLOW_IPV6 to true,
            SettingsRepository.DNS_SERVERS to "8.8.8.8,9.9.9.9",
            SettingsRepository.DOMESTIC_DNS_SERVERS to "192.0.2.53",
        )

        val migrated = SettingsDefaultMigration().migrate(preferences)

        assertEquals("8.8.8.8,9.9.9.9", migrated[SettingsRepository.DNS_SERVERS])
        assertEquals("192.0.2.53", migrated[SettingsRepository.DOMESTIC_DNS_SERVERS])
    }

    @Test
    fun `migration gives a provider list the IPv6 addresses an earlier build left out`() = runTest {
        val preferences = mutablePreferencesOf(
            SETTINGS_DEFAULTS_REVISION to 5,
            SettingsRepository.DNS_SERVERS to "https://8.8.8.8/dns-query,https://8.8.4.4/dns-query",
            SettingsRepository.DOMESTIC_DNS_SERVERS to "94.140.14.14,94.140.15.15",
        )

        val migrated = SettingsDefaultMigration().migrate(preferences)

        assertEquals(
            "https://8.8.8.8/dns-query,https://8.8.4.4/dns-query," +
                "https://[2001:4860:4860::8888]/dns-query,https://[2001:4860:4860::8844]/dns-query",
            migrated[SettingsRepository.DNS_SERVERS],
        )
        assertEquals(
            "94.140.14.14,94.140.15.15,2a10:50c0::ad1:ff,2a10:50c0::ad2:ff",
            migrated[SettingsRepository.DOMESTIC_DNS_SERVERS],
        )
        assertEquals(CURRENT_SETTINGS_DEFAULTS_REVISION, migrated[SETTINGS_DEFAULTS_REVISION])
    }

    @Test
    fun `the retired Yandex direct default gives way to the system resolver`() = runTest {
        suspend fun migrate(stored: String) = SettingsDefaultMigration().migrate(
            mutablePreferencesOf(
                SETTINGS_DEFAULTS_REVISION to 11,
                SettingsRepository.DOMESTIC_DNS_SERVERS to stored,
            ),
        )[SettingsRepository.DOMESTIC_DNS_SERVERS]

        assertNull(migrate(DnsPreset.Yandex.servers(encrypted = false)))
        val encryptedYandex = DnsPreset.Yandex.servers(encrypted = true)
        assertEquals(encryptedYandex, migrate(encryptedYandex))
        assertEquals("", migrate(""))
        assertEquals("192.0.2.53", migrate("192.0.2.53"))
    }

    @Test
    fun `pre-IPv6 revision Cloudflare defaults fall back to the current default`() = runTest {
        val ipv4Preferences = mutablePreferencesOf(
            SETTINGS_DEFAULTS_REVISION to 3,
            SettingsRepository.DNS_SERVERS to "1.1.1.1,1.0.0.1",
        )
        val dualStackPreferences = mutablePreferencesOf(
            SETTINGS_DEFAULTS_REVISION to 3,
            SettingsRepository.LEGACY_ALLOW_IPV6 to true,
            SettingsRepository.DNS_SERVERS to "1.1.1.1,1.0.0.1",
        )

        val migratedIpv4 = SettingsDefaultMigration().migrate(ipv4Preferences)
        val migratedDualStack = SettingsDefaultMigration().migrate(dualStackPreferences)

        assertNull(migratedIpv4[SettingsRepository.DNS_SERVERS])
        assertNull(migratedDualStack[SettingsRepository.DNS_SERVERS])
    }

    @Test
    fun `migration leaves a provider list that is already current`() = runTest {
        val current = "8.8.8.8,8.8.4.4,2001:4860:4860::8888,2001:4860:4860::8844"
        val preferences = mutablePreferencesOf(
            SETTINGS_DEFAULTS_REVISION to 5,
            SettingsRepository.DNS_SERVERS to current,
        )

        val migrated = SettingsDefaultMigration().migrate(preferences)

        assertEquals(current, migrated[SettingsRepository.DNS_SERVERS])
        assertEquals(CURRENT_SETTINGS_DEFAULTS_REVISION, migrated[SETTINGS_DEFAULTS_REVISION])
    }

    @Test
    fun `migration keeps a hand-mixed list that borrows one address from a provider`() = runTest {
        val preferences = mutablePreferencesOf(
            SETTINGS_DEFAULTS_REVISION to 5,
            SettingsRepository.DNS_SERVERS to "8.8.8.8,2606:4700:4700::1111",
        )

        val migrated = SettingsDefaultMigration().migrate(preferences)

        assertEquals("8.8.8.8,2606:4700:4700::1111", migrated[SettingsRepository.DNS_SERVERS])
    }

    @Test
    fun `previous DNS defaults are removed so explicit endpoint defaults can apply`() = runTest {
        val ipv4Preferences = mutablePreferencesOf(
            SETTINGS_DEFAULTS_REVISION to 4,
            SettingsRepository.DNS_SERVERS to "1.1.1.1,1.0.0.1",
        )
        val dualStackPreferences = mutablePreferencesOf(
            SETTINGS_DEFAULTS_REVISION to 4,
            SettingsRepository.LEGACY_ALLOW_IPV6 to true,
            SettingsRepository.DNS_SERVERS to
                "1.1.1.1,1.0.0.1,2606:4700:4700::1111,2606:4700:4700::1001",
        )

        val migratedIpv4 = SettingsDefaultMigration().migrate(ipv4Preferences)
        val migratedDualStack = SettingsDefaultMigration().migrate(dualStackPreferences)

        assertNull(migratedIpv4[SettingsRepository.DNS_SERVERS])
        assertNull(migratedDualStack[SettingsRepository.DNS_SERVERS])
        assertEquals(CURRENT_SETTINGS_DEFAULTS_REVISION, migratedIpv4[SETTINGS_DEFAULTS_REVISION])
    }

    @Test
    fun `provider controlled routing moves into provider storage`() = runTest {
        val preferences = mutablePreferencesOf(
            SETTINGS_DEFAULTS_REVISION to 6,
            SettingsRepository.ROUTING_POLICY_CONTROL to RoutingPolicyControl.SubscriptionProvider.value,
            SettingsRepository.ROUTING_RULES to "provider-rules",
            SettingsRepository.ROUTING_RULES_VERSION to 2,
            SettingsRepository.ROUTING_DOMAIN_STRATEGY to "IPIfNonMatch",
            SettingsRepository.ROUTING_DOMAIN_MATCHER to "mph",
            SettingsRepository.ROUTING_FALLBACK_OUTBOUND to "direct",
            SettingsRepository.ROUTING_RULE_STATES to "states",
            SettingsRepository.DELETED_DEFAULT_ROUTING_RULE_IDS to setOf("block-ads"),
        )

        val migrated = SettingsDefaultMigration().migrate(preferences)

        assertEquals("provider-rules", migrated[SettingsRepository.PROVIDER_ROUTING_RULES])
        assertEquals(2, migrated[SettingsRepository.PROVIDER_ROUTING_RULES_VERSION])
        assertEquals("IPIfNonMatch", migrated[SettingsRepository.PROVIDER_ROUTING_DOMAIN_STRATEGY])
        assertEquals("mph", migrated[SettingsRepository.PROVIDER_ROUTING_DOMAIN_MATCHER])
        assertEquals("direct", migrated[SettingsRepository.PROVIDER_ROUTING_FALLBACK_OUTBOUND])
        assertEquals(2, migrated[SettingsRepository.ROUTING_RULES_VERSION])
        assertEquals(
            listOf("ru-direct", "block-quic"),
            decodeRules(migrated[SettingsRepository.ROUTING_RULES]!!).map(RoutingRule::id),
        )
        assertNull(migrated[SettingsRepository.ROUTING_RULE_STATES])
        assertNull(migrated[SettingsRepository.DELETED_DEFAULT_ROUTING_RULE_IDS])
    }

    @Test
    fun `direct provider routing upgrade without custom state suppresses defaults`() = runTest {
        val preferences = mutablePreferencesOf(
            SETTINGS_DEFAULTS_REVISION to 6,
            SettingsRepository.ROUTING_POLICY_CONTROL to RoutingPolicyControl.SubscriptionProvider.value,
            SettingsRepository.ROUTING_RULES to "provider-rules",
            SettingsRepository.ROUTING_RULES_VERSION to 2,
        )

        val migrated = SettingsDefaultMigration().migrate(preferences)

        assertEquals("provider-rules", migrated[SettingsRepository.PROVIDER_ROUTING_RULES])
        assertNull(migrated[SettingsRepository.ROUTING_RULES])
        assertNull(migrated[SettingsRepository.DELETED_DEFAULT_ROUTING_RULE_IDS])
    }

    @Test
    fun `user controlled routing remains in custom storage`() = runTest {
        val customRule = RoutingRule(id = "custom-1", name = "Work", outboundTag = "direct", domains = listOf("domain:work.example"))
        val preferences = mutablePreferencesOf(
            SETTINGS_DEFAULTS_REVISION to 6,
            SettingsRepository.ROUTING_POLICY_CONTROL to RoutingPolicyControl.User.value,
            SettingsRepository.ROUTING_RULES to encodeRules(listOf(customRule)),
            SettingsRepository.ROUTING_RULES_VERSION to 2,
            SettingsRepository.DELETED_DEFAULT_ROUTING_RULE_IDS to RoutingRuleCatalog.legacyDefaultIds(),
        )

        val migrated = SettingsDefaultMigration().migrate(preferences)

        assertEquals(listOf(customRule), decodeRules(migrated[SettingsRepository.ROUTING_RULES]!!))
        assertEquals(2, migrated[SettingsRepository.ROUTING_RULES_VERSION])
        assertNull(migrated[SettingsRepository.PROVIDER_ROUTING_RULES])
    }

    @Test
    fun `revision seven provider state without custom routing suppresses resurrected defaults`() = runTest {
        val preferences = mutablePreferencesOf(
            SETTINGS_DEFAULTS_REVISION to 7,
            SettingsRepository.ROUTING_POLICY_CONTROL to RoutingPolicyControl.SubscriptionProvider.value,
            SettingsRepository.PROVIDER_ROUTING_RULES to "[]",
        )

        val migrated = SettingsDefaultMigration().migrate(preferences)

        assertNull(migrated[SettingsRepository.ROUTING_RULES])
        assertNull(migrated[SettingsRepository.DELETED_DEFAULT_ROUTING_RULE_IDS])
        assertEquals(CURRENT_SETTINGS_DEFAULTS_REVISION, migrated[SETTINGS_DEFAULTS_REVISION])
    }

    @Test
    fun `revision seven repair preserves existing custom routing state`() = runTest {
        val customRule = RoutingRule(id = "custom-1", name = "Work", outboundTag = "direct", domains = listOf("domain:work.example"))
        val preferences = mutablePreferencesOf(
            SETTINGS_DEFAULTS_REVISION to 7,
            SettingsRepository.ROUTING_POLICY_CONTROL to RoutingPolicyControl.SubscriptionProvider.value,
            SettingsRepository.ROUTING_RULES to encodeRules(listOf(customRule)),
            SettingsRepository.ROUTING_RULES_VERSION to 2,
            SettingsRepository.DELETED_DEFAULT_ROUTING_RULE_IDS to RoutingRuleCatalog.legacyDefaultIds(),
        )

        val migrated = SettingsDefaultMigration().migrate(preferences)

        assertEquals(listOf(customRule), decodeRules(migrated[SettingsRepository.ROUTING_RULES]!!))
        assertNull(migrated[SettingsRepository.DELETED_DEFAULT_ROUTING_RULE_IDS])
    }

    @Test
    fun `manual routing drops the provider rules it left unused`() = runTest {
        val customRule = RoutingRule(id = "custom-1", name = "Work", outboundTag = "direct", domains = listOf("domain:work.example"))
        val preferences = mutablePreferencesOf(
            SETTINGS_DEFAULTS_REVISION to 8,
            SettingsRepository.ROUTING_POLICY_CONTROL to RoutingPolicyControl.User.value,
            SettingsRepository.ROUTING_RULES to encodeRules(listOf(customRule)),
            SettingsRepository.ROUTING_RULES_VERSION to 2,
            SettingsRepository.DELETED_DEFAULT_ROUTING_RULE_IDS to RoutingRuleCatalog.legacyDefaultIds(),
            SettingsRepository.PROVIDER_ROUTING_RULES to "provider-rules",
            SettingsRepository.PROVIDER_ROUTING_RULES_VERSION to 2,
            SettingsRepository.PROVIDER_ROUTING_DOMAIN_STRATEGY to "IPIfNonMatch",
        )

        val migrated = SettingsDefaultMigration().migrate(preferences)

        assertEquals(listOf(customRule), decodeRules(migrated[SettingsRepository.ROUTING_RULES]!!))
        assertNull(migrated[SettingsRepository.PROVIDER_ROUTING_RULES])
        assertNull(migrated[SettingsRepository.PROVIDER_ROUTING_RULES_VERSION])
        assertNull(migrated[SettingsRepository.PROVIDER_ROUTING_DOMAIN_STRATEGY])
    }

    @Test
    fun `automatic routing keeps its provider rules`() = runTest {
        val preferences = mutablePreferencesOf(
            SETTINGS_DEFAULTS_REVISION to 8,
            SettingsRepository.ROUTING_POLICY_CONTROL to RoutingPolicyControl.SubscriptionProvider.value,
            SettingsRepository.PROVIDER_ROUTING_RULES to "provider-rules",
        )

        val migrated = SettingsDefaultMigration().migrate(preferences)

        assertEquals("provider-rules", migrated[SettingsRepository.PROVIDER_ROUTING_RULES])
    }

    @Test
    fun `current revision does not rerun migrations`() = runTest {
        val preferences = mutablePreferencesOf(SETTINGS_DEFAULTS_REVISION to CURRENT_SETTINGS_DEFAULTS_REVISION)

        assertFalse(SettingsDefaultMigration().shouldMigrate(preferences))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `DataStore lifecycle rejects newer settings revision`() = runTest {
        SettingsDefaultMigration().shouldMigrate(
            mutablePreferencesOf(SETTINGS_DEFAULTS_REVISION to CURRENT_SETTINGS_DEFAULTS_REVISION + 1),
        )
    }

    @Test
    fun `legacy backup cannot inject internal defaults revision`() {
        val settings = mapOf(SETTINGS_DEFAULTS_REVISION.name to "99")

        assertEquals(0, settingsDefaultsRevisionFromBackup(settings, backupVersion = 3))
    }

    @Test
    fun `only an explicit IPv6 off survives the switch becoming a mode`() = runTest {
        val cases = listOf(false to "off", true to null, null to null)
        for ((allowIpv6, expectedMode) in cases) {
            val preferences = mutablePreferencesOf(SETTINGS_DEFAULTS_REVISION to 10)
            allowIpv6?.let { preferences[SettingsRepository.LEGACY_ALLOW_IPV6] = it }

            val migrated = SettingsDefaultMigration().migrate(preferences)

            assertEquals(expectedMode, migrated[SettingsRepository.IPV6_MODE])
            assertNull(migrated[SettingsRepository.LEGACY_ALLOW_IPV6])
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun `negative settings revision is rejected`() = runTest {
        SettingsDefaultMigration().shouldMigrate(mutablePreferencesOf(SETTINGS_DEFAULTS_REVISION to -1))
    }

    @Test
    fun `previous v2fly default geodata urls are cleared for the loyalsoldier default`() = runTest {
        val preferences = mutablePreferencesOf(
            SETTINGS_DEFAULTS_REVISION to 12,
            SettingsRepository.GEOIP_URL to GeoDataDefaults.PREVIOUS_V2FLY_GEOIP_URL,
            SettingsRepository.GEOSITE_URL to GeoDataDefaults.PREVIOUS_V2FLY_GEOSITE_URL,
        )

        val migrated = SettingsDefaultMigration().migrate(preferences)

        assertNull(migrated[SettingsRepository.GEOIP_URL])
        assertNull(migrated[SettingsRepository.GEOSITE_URL])
        assertEquals(CURRENT_SETTINGS_DEFAULTS_REVISION, migrated[SETTINGS_DEFAULTS_REVISION])
    }

    @Test
    fun `custom geodata urls survive the default switch migration`() = runTest {
        val customGeoip = "https://custom.example/geoip.dat"
        val customGeosite = "https://custom.example/geosite.dat"
        val preferences = mutablePreferencesOf(
            SETTINGS_DEFAULTS_REVISION to 12,
            SettingsRepository.GEOIP_URL to customGeoip,
            SettingsRepository.GEOSITE_URL to customGeosite,
        )

        val migrated = SettingsDefaultMigration().migrate(preferences)

        assertEquals(customGeoip, migrated[SettingsRepository.GEOIP_URL])
        assertEquals(customGeosite, migrated[SettingsRepository.GEOSITE_URL])
    }

    @Test
    fun `fresh store starts without materialized legacy routing rules`() = runTest {
        val migrated = SettingsDefaultMigration().migrate(emptyPreferences())

        assertNull(migrated[SettingsRepository.ROUTING_RULES])
        assertNull(migrated[SettingsRepository.ROUTING_RULES_VERSION])
        assertNull(migrated[SettingsRepository.DELETED_DEFAULT_ROUTING_RULE_IDS])
        assertEquals(CURRENT_SETTINGS_DEFAULTS_REVISION, migrated[SETTINGS_DEFAULTS_REVISION])
    }

    @Test
    fun `upgrading install without saved custom rules materializes legacy defaults`() = runTest {
        val preferences = mutablePreferencesOf(
            SETTINGS_DEFAULTS_REVISION to 13,
            SettingsRepository.ROUTING_POLICY_CONTROL to RoutingPolicyControl.User.value,
        )

        val migrated = SettingsDefaultMigration().migrate(preferences)

        assertEquals(RoutingRuleCatalog.legacyDefaults(), decodeRules(migrated[SettingsRepository.ROUTING_RULES]!!))
        assertEquals(SettingsRepository.CURRENT_ROUTING_RULES_VERSION, migrated[SettingsRepository.ROUTING_RULES_VERSION])
        assertNull(migrated[SettingsRepository.DELETED_DEFAULT_ROUTING_RULE_IDS])
        assertNull(migrated[SettingsRepository.ROUTING_RULE_STATES])
    }

    @Test
    fun `upgrading install with legacy rule states and deletions preserves them`() = runTest {
        val preferences = mutablePreferencesOf(
            SETTINGS_DEFAULTS_REVISION to 13,
            SettingsRepository.ROUTING_RULE_STATES to """{"block-quic":true}""",
            SettingsRepository.DELETED_DEFAULT_ROUTING_RULE_IDS to setOf("block-ads"),
        )

        val migrated = SettingsDefaultMigration().migrate(preferences)
        val rules = decodeRules(migrated[SettingsRepository.ROUTING_RULES]!!)

        assertEquals(listOf("ru-direct", "block-quic"), rules.map(RoutingRule::id))
        assertTrue(rules.first { it.id == "block-quic" }.enabled)
        assertNull(migrated[SettingsRepository.DELETED_DEFAULT_ROUTING_RULE_IDS])
        assertNull(migrated[SettingsRepository.ROUTING_RULE_STATES])
    }

    @Test
    fun `upgrading install with saved custom rules preserves deletions and strips retired defaults`() = runTest {
        val saved = listOf(
            RoutingRule(id = "default-proxy", name = "Default", outboundTag = "proxy", port = "0-65535"),
            RoutingRule(id = "custom-1", name = "Work", outboundTag = "direct", domains = listOf("domain:work.example")),
        )
        val preferences = mutablePreferencesOf(
            SETTINGS_DEFAULTS_REVISION to 13,
            SettingsRepository.ROUTING_RULES to Json.encodeToString(ListSerializer(RoutingRule.serializer()), saved),
            SettingsRepository.ROUTING_RULES_VERSION to SettingsRepository.CURRENT_ROUTING_RULES_VERSION,
            SettingsRepository.DELETED_DEFAULT_ROUTING_RULE_IDS to setOf("ru-direct", "block-ads"),
        )

        val migrated = SettingsDefaultMigration().migrate(preferences)
        val rules = decodeRules(migrated[SettingsRepository.ROUTING_RULES]!!)

        assertEquals(listOf("custom-1", "block-quic"), rules.map(RoutingRule::id))
        assertFalse(rules.first { it.id == "block-quic" }.enabled)
        assertNull(migrated[SettingsRepository.DELETED_DEFAULT_ROUTING_RULE_IDS])
    }

    @Test
    fun `upgrading install with all legacy defaults suppressed stays empty`() = runTest {
        val preferences = mutablePreferencesOf(
            SETTINGS_DEFAULTS_REVISION to 13,
            SettingsRepository.DELETED_DEFAULT_ROUTING_RULE_IDS to RoutingRuleCatalog.legacyDefaultIds(),
        )

        val migrated = SettingsDefaultMigration().migrate(preferences)

        assertNull(migrated[SettingsRepository.ROUTING_RULES])
        assertNull(migrated[SettingsRepository.DELETED_DEFAULT_ROUTING_RULE_IDS])
    }

    @Test
    fun `upgrading install with malformed saved rules falls back to legacy defaults`() = runTest {
        val preferences = mutablePreferencesOf(
            SETTINGS_DEFAULTS_REVISION to 13,
            SettingsRepository.ROUTING_RULES to "not-valid-json",
            SettingsRepository.ROUTING_RULES_VERSION to SettingsRepository.CURRENT_ROUTING_RULES_VERSION,
            SettingsRepository.ROUTING_RULE_STATES to """{"block-quic":true}""",
            SettingsRepository.DELETED_DEFAULT_ROUTING_RULE_IDS to setOf("block-ads"),
        )

        val migrated = SettingsDefaultMigration().migrate(preferences)
        val rules = decodeRules(migrated[SettingsRepository.ROUTING_RULES]!!)

        assertEquals(listOf("ru-direct", "block-quic"), rules.map(RoutingRule::id))
        assertTrue(rules.first { it.id == "block-quic" }.enabled)
        assertNull(migrated[SettingsRepository.DELETED_DEFAULT_ROUTING_RULE_IDS])
        assertNull(migrated[SettingsRepository.ROUTING_RULE_STATES])
    }

    private fun encodeRules(rules: List<RoutingRule>): String = json.encodeToString(ListSerializer(RoutingRule.serializer()), rules)

    private fun decodeRules(encoded: String): List<RoutingRule> = json.decodeFromString(ListSerializer(RoutingRule.serializer()), encoded)
}
