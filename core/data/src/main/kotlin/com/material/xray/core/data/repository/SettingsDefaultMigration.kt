package com.material.xray.core.data.repository

import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.material.xray.core.model.BackupData
import com.material.xray.core.model.DnsPreset
import com.material.xray.core.model.Ipv6Mode
import com.material.xray.core.model.RoutingPolicyControl
import com.material.xray.core.model.RoutingRule
import com.material.xray.core.model.RoutingRuleCatalog
import com.material.xray.core.model.canonicalDnsServers
import com.material.xray.core.xray.GeoDataDefaults
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

internal val SETTINGS_DEFAULTS_REVISION = intPreferencesKey("__settings_defaults_revision")

private interface SettingDefaultChange {
    val revision: Int
    fun apply(preferences: MutablePreferences, isFreshStore: Boolean = false)
}

private fun <T> settingDefaultChange(
    revision: Int,
    key: Preferences.Key<T>,
    previousDefault: T,
): SettingDefaultChange = object : SettingDefaultChange {
    override val revision = revision

    override fun apply(preferences: MutablePreferences, isFreshStore: Boolean) {
        if (preferences[key] == previousDefault) preferences.remove(key)
    }
}

private fun <T> removedSettingChange(
    revision: Int,
    key: Preferences.Key<T>,
): SettingDefaultChange = object : SettingDefaultChange {
    override val revision = revision

    override fun apply(preferences: MutablePreferences, isFreshStore: Boolean) {
        preferences.remove(key)
    }
}

internal class SettingsDefaultMigration : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean {
        val sourceRevision = currentData[SETTINGS_DEFAULTS_REVISION] ?: 0
        validateSettingsDefaultsRevision(sourceRevision)
        return sourceRevision < CURRENT_SETTINGS_DEFAULTS_REVISION
    }

    override suspend fun migrate(currentData: Preferences): Preferences = mutablePreferencesOf()
        .apply {
            this += currentData
            applySettingsDefaultChanges(
                preferences = this,
                sourceRevision = currentData[SETTINGS_DEFAULTS_REVISION] ?: 0,
                isFreshStore = currentData.asMap().isEmpty(),
            )
        }

    override suspend fun cleanUp() = Unit
}

internal fun applySettingsDefaultChanges(
    preferences: MutablePreferences,
    sourceRevision: Int,
    isFreshStore: Boolean = false,
) {
    validateSettingsDefaultsRevision(sourceRevision)
    SETTINGS_DEFAULT_CHANGES
        .asSequence()
        .filter { it.revision > sourceRevision && it.revision <= CURRENT_SETTINGS_DEFAULTS_REVISION }
        .sortedBy { it.revision }
        .forEach { it.apply(preferences, isFreshStore) }
    preferences[SETTINGS_DEFAULTS_REVISION] = CURRENT_SETTINGS_DEFAULTS_REVISION
}

internal fun settingsDefaultsRevisionFromBackup(
    settings: Map<String, String>,
    backupVersion: Int?,
): Int = if (backupVersion != null && backupVersion >= BackupData.SPARSE_SETTINGS_VERSION) {
    val encodedRevision = settings[SETTINGS_DEFAULTS_REVISION.name]
    val revision = encodedRevision?.toIntOrNull()
    require(encodedRevision == null || revision != null) { "Invalid settings defaults revision" }
    (revision ?: 0).also { restoredRevision ->
        validateSettingsDefaultsRevision(restoredRevision)
    }
} else {
    0
}

private fun validateSettingsDefaultsRevision(sourceRevision: Int) {
    require(sourceRevision in 0..CURRENT_SETTINGS_DEFAULTS_REVISION) {
        "Unsupported settings defaults revision $sourceRevision"
    }
}

internal const val CURRENT_SETTINGS_DEFAULTS_REVISION = 14
private const val PREVIOUS_XRAY_BUFFER_SIZE_KIB = 512
private const val PREVIOUS_TUN_NAME = "xray0"
private const val PREVIOUS_DNS_SERVERS = "1.1.1.1,1.0.0.1"
private const val PREVIOUS_IPV6_DNS_SERVERS =
    "1.1.1.1,1.0.0.1,2606:4700:4700::1111,2606:4700:4700::1001"
private const val PREVIOUS_ROUTING_DOMAIN_STRATEGY = "IPOnDemand"

// Increment the revision and append a change whenever a compiled default changes or a setting is retired.
private val SETTINGS_DEFAULT_CHANGES = listOf(
    settingDefaultChange(
        revision = 1,
        key = SettingsRepository.XRAY_BUFFER_SIZE_KIB,
        previousDefault = PREVIOUS_XRAY_BUFFER_SIZE_KIB,
    ),
    settingDefaultChange(
        revision = 2,
        key = SettingsRepository.TUN_NAME,
        previousDefault = PREVIOUS_TUN_NAME,
    ),
    removedSettingChange(
        revision = 3,
        key = stringPreferencesKey("latency_dns_servers"),
    ),
    dnsPresetCanonicalisationChange(revision = 4),
    object : SettingDefaultChange {
        override val revision = 5

        override fun apply(preferences: MutablePreferences, isFreshStore: Boolean) {
            val storedServers = preferences[SettingsRepository.DNS_SERVERS]
            if (storedServers == PREVIOUS_DNS_SERVERS || storedServers == PREVIOUS_IPV6_DNS_SERVERS) {
                preferences.remove(SettingsRepository.DNS_SERVERS)
            }
        }
    },
    dnsPresetCanonicalisationChange(revision = 6),
    providerRoutingSeparationChange(revision = 7),
    missingCustomRoutingRepair(revision = 8),
    staleProviderRoutingCleanup(revision = 9),
    settingDefaultChange(
        revision = 10,
        key = SettingsRepository.ROUTING_DOMAIN_STRATEGY,
        previousDefault = PREVIOUS_ROUTING_DOMAIN_STRATEGY,
    ),
    settingDefaultChange(
        revision = 10,
        key = SettingsRepository.PROVIDER_ROUTING_DOMAIN_STRATEGY,
        previousDefault = PREVIOUS_ROUTING_DOMAIN_STRATEGY,
    ),
    ipv6ModeChange(revision = 11),
    settingDefaultChange(
        revision = 12,
        key = SettingsRepository.DOMESTIC_DNS_SERVERS,
        previousDefault = DnsPreset.Yandex.servers(encrypted = false),
    ),
    settingDefaultChange(
        revision = 13,
        key = SettingsRepository.GEOIP_URL,
        previousDefault = GeoDataDefaults.PREVIOUS_V2FLY_GEOIP_URL,
    ),
    settingDefaultChange(
        revision = 13,
        key = SettingsRepository.GEOSITE_URL,
        previousDefault = GeoDataDefaults.PREVIOUS_V2FLY_GEOSITE_URL,
    ),
    materializeLegacyDefaultRoutingRules(revision = 14),
)

/** The IPv6 switch became a mode. Only an explicit off stays off; everyone else gets Auto, the new default. */
private fun ipv6ModeChange(revision: Int): SettingDefaultChange = object : SettingDefaultChange {
    override val revision = revision

    override fun apply(preferences: MutablePreferences, isFreshStore: Boolean) {
        if (preferences[SettingsRepository.LEGACY_ALLOW_IPV6] == false) {
            preferences[SettingsRepository.IPV6_MODE] = Ipv6Mode.Off.persistedValue
        }
        preferences.remove(SettingsRepository.LEGACY_ALLOW_IPV6)
    }
}

private fun providerRoutingSeparationChange(revision: Int): SettingDefaultChange = object : SettingDefaultChange {
    override val revision = revision

    override fun apply(preferences: MutablePreferences, isFreshStore: Boolean) {
        if (
            RoutingPolicyControl.fromValue(preferences[SettingsRepository.ROUTING_POLICY_CONTROL]) !=
            RoutingPolicyControl.SubscriptionProvider
        ) {
            return
        }
        preferences.move(SettingsRepository.ROUTING_RULES, SettingsRepository.PROVIDER_ROUTING_RULES)
        preferences.move(SettingsRepository.ROUTING_RULES_VERSION, SettingsRepository.PROVIDER_ROUTING_RULES_VERSION)
        preferences.move(SettingsRepository.ROUTING_DOMAIN_STRATEGY, SettingsRepository.PROVIDER_ROUTING_DOMAIN_STRATEGY)
        preferences.move(SettingsRepository.ROUTING_DOMAIN_MATCHER, SettingsRepository.PROVIDER_ROUTING_DOMAIN_MATCHER)
        preferences.move(SettingsRepository.ROUTING_FALLBACK_OUTBOUND, SettingsRepository.PROVIDER_ROUTING_FALLBACK_OUTBOUND)
        preferences.remove(SettingsRepository.ROUTING_RULE_STATES)
    }
}

private fun missingCustomRoutingRepair(revision: Int): SettingDefaultChange = object : SettingDefaultChange {
    override val revision = revision

    override fun apply(preferences: MutablePreferences, isFreshStore: Boolean) {
        val providerControlled =
            RoutingPolicyControl.fromValue(preferences[SettingsRepository.ROUTING_POLICY_CONTROL]) ==
                RoutingPolicyControl.SubscriptionProvider
        val customRoutingAbsent =
            preferences[SettingsRepository.ROUTING_RULES] == null &&
                preferences[SettingsRepository.ROUTING_RULES_VERSION] == null &&
                preferences[SettingsRepository.DELETED_DEFAULT_ROUTING_RULE_IDS] == null
        if (providerControlled && customRoutingAbsent) {
            preferences[SettingsRepository.DELETED_DEFAULT_ROUTING_RULE_IDS] = RoutingRuleCatalog.legacyDefaultIds()
        }
    }
}

/**
 * Provider routing used to apply only while the subscription controlled routing, so manual mode kept
 * whatever it last stored without using it. It now applies in both modes, so a manual install's
 * leftover copy is dropped rather than suddenly taking effect.
 */
private fun staleProviderRoutingCleanup(revision: Int): SettingDefaultChange = object : SettingDefaultChange {
    override val revision = revision

    override fun apply(preferences: MutablePreferences, isFreshStore: Boolean) {
        if (
            RoutingPolicyControl.fromValue(preferences[SettingsRepository.ROUTING_POLICY_CONTROL]) ==
            RoutingPolicyControl.SubscriptionProvider
        ) {
            return
        }
        preferences.remove(SettingsRepository.PROVIDER_ROUTING_RULES)
        preferences.remove(SettingsRepository.PROVIDER_ROUTING_RULES_VERSION)
        preferences.remove(SettingsRepository.PROVIDER_ROUTING_DOMAIN_STRATEGY)
        preferences.remove(SettingsRepository.PROVIDER_ROUTING_DOMAIN_MATCHER)
        preferences.remove(SettingsRepository.PROVIDER_ROUTING_FALLBACK_OUTBOUND)
    }
}

/**
 * Fresh installs no longer ship built-in default routing rules; presets are chosen explicitly.
 * Upgrading installs (and older backups) materialize whatever legacy defaults were previously
 * effective so existing routing behavior does not change silently, then retire the legacy keys.
 */
private fun materializeLegacyDefaultRoutingRules(revision: Int): SettingDefaultChange = object : SettingDefaultChange {
    override val revision = revision

    override fun apply(preferences: MutablePreferences, isFreshStore: Boolean) {
        val deletedDefaultIds = preferences[SettingsRepository.DELETED_DEFAULT_ROUTING_RULE_IDS].orEmpty()
        val statesEncoded = preferences[SettingsRepository.ROUTING_RULE_STATES]
        preferences.remove(SettingsRepository.DELETED_DEFAULT_ROUTING_RULE_IDS)
        preferences.remove(SettingsRepository.ROUTING_RULE_STATES)
        if (isFreshStore) return

        val rulesEncoded = preferences[SettingsRepository.ROUTING_RULES]
        val rulesVersion = preferences[SettingsRepository.ROUTING_RULES_VERSION]
        val savedRules = rulesEncoded
            ?.takeIf { it.isNotBlank() && rulesVersion == SettingsRepository.CURRENT_ROUTING_RULES_VERSION }
            ?.let(::decodeLegacyRoutingRulesOrNull)
        if (savedRules != null) {
            val merged = RoutingRuleCatalog.mergeLegacyDefaults(savedRules.distinctBy { it.id }, deletedDefaultIds)
            preferences[SettingsRepository.ROUTING_RULES] = encodeLegacyRoutingRules(merged)
            return
        }

        val stateOverrides = decodeLegacyRoutingRuleStates(statesEncoded)
        val materialized = legacyDefaultRoutingRules(stateOverrides, deletedDefaultIds)
        if (materialized.isNotEmpty()) {
            preferences[SettingsRepository.ROUTING_RULES] = encodeLegacyRoutingRules(materialized)
            preferences[SettingsRepository.ROUTING_RULES_VERSION] = SettingsRepository.CURRENT_ROUTING_RULES_VERSION
        } else {
            preferences.remove(SettingsRepository.ROUTING_RULES)
            preferences.remove(SettingsRepository.ROUTING_RULES_VERSION)
        }
    }
}

private val legacyRoutingJson = Json { ignoreUnknownKeys = true }

private fun decodeLegacyRoutingRulesOrNull(encoded: String): List<RoutingRule>? = runCatching {
    legacyRoutingJson.decodeFromString(ListSerializer(RoutingRule.serializer()), encoded)
}.getOrNull()

private fun encodeLegacyRoutingRules(rules: List<RoutingRule>): String = legacyRoutingJson.encodeToString(ListSerializer(RoutingRule.serializer()), rules)

private fun decodeLegacyRoutingRuleStates(encoded: String?): Map<String, Boolean> = runCatching {
    if (encoded.isNullOrBlank()) {
        emptyMap()
    } else {
        legacyRoutingJson.decodeFromString(MapSerializer(String.serializer(), Boolean.serializer()), encoded)
    }
}.getOrDefault(emptyMap())

internal fun legacyDefaultRoutingRules(
    stateOverrides: Map<String, Boolean>,
    deletedDefaultRuleIds: Set<String>,
): List<RoutingRule> = RoutingRuleCatalog.legacyDefaults()
    .filterNot { it.id in deletedDefaultRuleIds }
    .map { rule -> rule.copy(enabled = stateOverrides[rule.id] ?: rule.enabled) }

private fun <T> MutablePreferences.move(from: Preferences.Key<T>, to: Preferences.Key<T>) {
    this[from]?.let { this[to] = it }
    remove(from)
}

/**
 * Rewrites a stored DNS setting to the current form of the preset it came from.
 *
 * Earlier builds kept IPv6 resolvers out of these settings whenever IPv6 connections were off, and
 * appended guessed ones when they were on. Both addresses of a provider now live in its preset, so
 * a value that names a provider is replaced with that provider's full list. A list that matches no
 * provider is the user's own and is left alone.
 *
 * It runs at two revisions because ordering against revision 5 matters: canonicalising at 4 turns a
 * half-populated Cloudflare list back into the retired default, which 5 then clears so the shipped
 * default applies. Revision 6 is what reaches installs that already passed 5.
 */
private fun dnsPresetCanonicalisationChange(revision: Int): SettingDefaultChange = object : SettingDefaultChange {
    override val revision = revision

    override fun apply(preferences: MutablePreferences, isFreshStore: Boolean) {
        preferences.canonicaliseDnsSetting(SettingsRepository.DNS_SERVERS)
        preferences.canonicaliseDnsSetting(SettingsRepository.DOMESTIC_DNS_SERVERS)
    }
}

private fun MutablePreferences.canonicaliseDnsSetting(key: Preferences.Key<String>) {
    val storedValue = this[key] ?: return
    canonicalDnsServers(storedValue)?.let { this[key] = it }
}
