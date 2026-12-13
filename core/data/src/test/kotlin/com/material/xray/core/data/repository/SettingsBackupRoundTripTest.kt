package com.material.xray.core.data.repository

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.material.xray.core.model.BackupData
import com.material.xray.core.model.FakeDnsSettings
import com.material.xray.core.model.NotificationField
import com.material.xray.core.model.RoutingRule
import com.material.xray.core.model.RoutingRuleCatalog
import com.material.xray.core.model.SniffingMode
import java.io.File
import java.lang.reflect.Modifier
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SettingsBackupRoundTripTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val store by lazy {
        PreferenceDataStores.settings { File(folder.root, "settings.preferences_pb") }
    }
    private val repository by lazy { SettingsRepository(store) { } }

    @Test
    fun `every settings key survives an export and import`() = runBlocking {
        // Companion properties compile to static fields of the outer class.
        val keys = SettingsRepository::class.java.declaredFields
            .filter { Modifier.isStatic(it.modifiers) && Preferences.Key::class.java.isAssignableFrom(it.type) }
            .onEach { it.isAccessible = true }
            .map { it.get(null) as Preferences.Key<*> }
            .filterNot { it.name in MIGRATED_LEGACY_KEYS }
        assertTrue(keys.size > SAMPLES.size / 2)
        store.edit { prefs -> keys.forEach { prefs.putSample(it) } }

        val exported = repository.getAllAsMap()
        repository.restoreFromMap(exported, sourceBackupVersion = BackupData.CURRENT_VERSION)

        assertEquals(keys.map { it.name }.sorted(), repository.getAllAsMap().keys.filter { key -> keys.any { it.name == key } }.sorted())
    }

    @Test
    fun `importing an older backup keeps the current diagnostics choice`() = runBlocking {
        store.edit { it[SettingsRepository.DIAGNOSTICS_ENABLED] = false }

        repository.restoreFromMap(mapOf("tun_name" to "tun9"), sourceBackupVersion = BackupData.SPARSE_SETTINGS_VERSION)

        assertEquals(false, store.data.first()[SettingsRepository.DIAGNOSTICS_ENABLED])
    }

    @Test
    fun `pinned interface selection and order survive backup restore in both settings flows`() = runBlocking {
        val order = listOf(NotificationField.PinnedInterface, NotificationField.Ping)
        repository.setNotificationShowPinnedInterface(true)
        repository.setNotificationFieldOrder(order)
        val backup = repository.getAllAsMap()
        repository.setNotificationShowPinnedInterface(false)

        repository.restoreFromMap(backup, sourceBackupVersion = BackupData.CURRENT_VERSION)

        val notification = repository.notificationSettings.first()
        val snapshot = repository.settingsSnapshot.first().notificationSettings
        assertTrue(notification.showPinnedInterface)
        assertEquals(order, notification.normalizedFieldOrder().take(2))
        assertEquals(notification, snapshot)
    }

    @Test
    fun `reordering rootless fields keeps the hidden pinned interface in its saved position`() = runBlocking {
        repository.setNotificationFieldOrder(listOf(NotificationField.Ping, NotificationField.PinnedInterface, NotificationField.TrafficSpeed))

        repository.setNotificationFieldOrder(listOf(NotificationField.TrafficSpeed, NotificationField.SessionTraffic, NotificationField.Ping))

        val order = repository.notificationSettings.first().normalizedFieldOrder()
        assertEquals(NotificationField.PinnedInterface, order[1])
        assertEquals(
            listOf(NotificationField.TrafficSpeed, NotificationField.SessionTraffic, NotificationField.Ping),
            order.filter { it != NotificationField.PinnedInterface }.take(3),
        )
    }

    @Test
    fun `custom update intervals preserve seconds through settings and backup restore`() = runBlocking {
        repository.setAppUpdateIntervalSeconds(3637)
        repository.setGeoDataUpdateIntervalSeconds(1805)
        val backup = repository.getAllAsMap()
        repository.setAppUpdateIntervalSeconds(7200)
        repository.setGeoDataUpdateIntervalSeconds(0)
        repository.restoreFromMap(backup, sourceBackupVersion = BackupData.CURRENT_VERSION)
        assertEquals(3637, repository.appUpdateIntervalSeconds.first())
        assertEquals(1805, repository.geoDataUpdateIntervalSeconds.first())
        assertEquals(3637, repository.settingsSnapshot.first().appUpdateIntervalSeconds)
        assertEquals(1805, repository.settingsSnapshot.first().geoDataUpdateIntervalSeconds)
    }

    @Test
    fun `legacy hour settings replace custom intervals when an older backup is restored`() = runBlocking {
        repository.setAppUpdateIntervalSeconds(61)
        repository.setGeoDataUpdateIntervalSeconds(31)
        repository.restoreFromMap(mapOf("app_update_interval_hours" to "24", "geo_data_update_interval_hours" to "48"), sourceBackupVersion = BackupData.CURRENT_VERSION)
        assertEquals(86400, repository.appUpdateIntervalSeconds.first())
        assertEquals(172800, repository.geoDataUpdateIntervalSeconds.first())
    }

    @Test
    fun `geo assets inherit the shared interval and then retain independent choices through backup`() = runBlocking {
        repository.setGeoDataUpdateIntervalSeconds(1805)
        assertEquals(1805, repository.geoipUpdateIntervalSeconds.first())
        assertEquals(1805, repository.geositeUpdateIntervalSeconds.first())
        repository.setGeoipUpdateIntervalSeconds(61)
        repository.setGeositeUpdateIntervalSeconds(3605)
        repository.setGeoipUpdateChecksEnabled(false)
        val backup = repository.getAllAsMap()
        repository.setGeoipUpdateIntervalSeconds(7200)
        repository.setGeositeUpdateChecksEnabled(false)
        repository.restoreFromMap(backup, sourceBackupVersion = BackupData.CURRENT_VERSION)
        assertEquals(61, repository.geoipUpdateIntervalSeconds.first())
        assertEquals(3605, repository.geositeUpdateIntervalSeconds.first())
        assertEquals(false, repository.geoipUpdateChecksEnabled.first())
        assertEquals(true, repository.geositeUpdateChecksEnabled.first())
        val snapshot = repository.settingsSnapshot.first()
        assertEquals(61, snapshot.geoipUpdateIntervalSeconds)
        assertEquals(3605, snapshot.geositeUpdateIntervalSeconds)
        assertEquals(false, snapshot.geoipUpdateChecksEnabled)
        assertEquals(true, snapshot.geositeUpdateChecksEnabled)
        repository.setGeoipUpdateChecksEnabled(true)
        assertEquals(61, repository.geoipUpdateIntervalSeconds.first())
        assertEquals(3605, repository.geositeUpdateIntervalSeconds.first())
    }

    @Test
    fun `disabled legacy geodata checks migrate to disabled assets with the previous default period`() = runBlocking {
        repository.setGeoDataUpdateIntervalSeconds(0)
        assertEquals(false, repository.geoipUpdateChecksEnabled.first())
        assertEquals(false, repository.geositeUpdateChecksEnabled.first())
        assertEquals(86400, repository.geoipUpdateIntervalSeconds.first())
        assertEquals(86400, repository.geositeUpdateIntervalSeconds.first())
        repository.setGeoipUpdateChecksEnabled(true)
        assertEquals(true, repository.geoipUpdateChecksEnabled.first())
        assertEquals(false, repository.geositeUpdateChecksEnabled.first())
    }

    @Test
    fun `older backups restore shared asset intervals instead of retaining new per-file overrides`() = runBlocking {
        repository.setGeoipUpdateIntervalSeconds(61)
        repository.setGeositeUpdateIntervalSeconds(3605)
        repository.restoreFromMap(mapOf("geo_data_update_interval_hours" to "48"), sourceBackupVersion = BackupData.CURRENT_VERSION)
        assertEquals(172800, repository.geoipUpdateIntervalSeconds.first())
        assertEquals(172800, repository.geositeUpdateIntervalSeconds.first())
        assertEquals(true, repository.geoipUpdateChecksEnabled.first())
        assertEquals(true, repository.geositeUpdateChecksEnabled.first())
    }

    @Test
    fun `sniffing mode and FakeDNS pools survive backup restore and populate runtime snapshot`() = runBlocking {
        repository.setSniffingMode(SniffingMode.FakeDns)
        repository.setFakeDnsIpv4Pool("100.64.0.0/16")
        repository.setFakeDnsIpv6Pool("fd00:f000::/48")
        val backup = repository.getAllAsMap()

        repository.setSniffingMode(SniffingMode.RouteOnly)
        repository.setFakeDnsIpv4Pool(FakeDnsSettings.DEFAULT_IPV4_POOL)
        repository.setFakeDnsIpv6Pool(FakeDnsSettings.DEFAULT_IPV6_POOL)
        repository.restoreFromMap(backup, sourceBackupVersion = BackupData.CURRENT_VERSION)

        val runtime = repository.runtimeSettingsSnapshot()
        assertEquals(SniffingMode.FakeDns, runtime.sniffingMode)
        assertEquals("100.64.0.0/16", runtime.fakeDnsIpv4Pool)
        assertEquals("fd00:f000::/48", runtime.fakeDnsIpv6Pool)
    }

    @Test
    fun `pre revision 14 backup preserves legacy defaults while current empty backup stays empty`() = runBlocking {
        repository.restoreFromMap(
            mapOf(
                SETTINGS_DEFAULTS_REVISION.name to "13",
                "routing_policy_control" to "user",
            ),
            sourceBackupVersion = BackupData.CURRENT_VERSION,
        )
        assertEquals(RoutingRuleCatalog.legacyDefaults(), repository.customRoutingRules.first())

        repository.restoreFromMap(
            mapOf(SETTINGS_DEFAULTS_REVISION.name to CURRENT_SETTINGS_DEFAULTS_REVISION.toString()),
            sourceBackupVersion = BackupData.CURRENT_VERSION,
        )
        assertEquals(emptyList<RoutingRule>(), repository.customRoutingRules.first())
    }

    @Suppress("UNCHECKED_CAST")
    private fun MutablePreferences.putSample(key: Preferences.Key<*>) {
        val sample = requireNotNull(SAMPLES[key.name]) {
            "Add a sample for ${key.name} here and restore it in SettingsRepository.restoreFromMap"
        }
        this[key as Preferences.Key<Any>] = sample
    }

    private companion object {
        /** Converted into other keys by the import, so they cannot round-trip by name. */
        val MIGRATED_LEGACY_KEYS = setOf(
            "allow_ipv6",
            "last_xray_log_level",
            "geo_data_base_url",
            "routing_rule_states",
            "deleted_default_routing_rule_ids",
        )

        val SAMPLES: Map<String, Any> = mapOf(
            "routing_scope_order" to "profile,subscription,custom",
            "tun_name" to "tun9",
            "dns_servers" to "9.9.9.9",
            "domestic_dns_servers" to "8.8.8.8",
            "prefer_profile_dns" to false,
            "sniffing_mode" to "fakedns",
            "fakedns_ipv4_pool" to "100.64.0.0/16",
            "fakedns_ipv6_pool" to "fd00:f000::/48",
            "fwmark" to 77,
            "route_table" to 77,
            "xray_buffer_size_kib" to 1024,
            "tun_mtu" to 1400,
            "xray_memory_restart_threshold_mib" to 256,
            "xray_gomaxprocs" to 2,
            "passive_health_monitoring_enabled" to false,
            "auto_connect" to true,
            "bypass_lan" to false,
            "bypass_captive_portal" to false,
            "tunnel_tethered_clients" to true,
            "device_tunnel" to false,
            "local_proxy_enabled" to true,
            "local_proxy_port" to 20000,
            "local_proxy_allow_lan" to true,
            "local_proxy_username" to "Usr4Test",
            "local_proxy_password" to "Pas5Test",
            "other_vpn_mode" to "auto",
            "ipv6_mode" to "off",
            "last_server_id" to 7L,
            "geoip_url" to "https://example.com/geoip.dat",
            "geosite_url" to "https://example.com/geosite.dat",
            "geo_data_update_interval_hours" to 48,
            "latency_check_url" to "https://example.com/204",
            "latency_test_concurrency" to 4,
            "default_ping_method" to "httping",
            "sort_outbounds_by_latency" to true,
            "show_both_latency_results" to true,
            "xray_log_level" to "debug",
            "default_outbound" to "direct",
            "launcher_icon" to "default",
            "launcher_name" to "material_xray",
            "show_title_bar_logo" to false,
            "floating_connect_button" to true,
            "show_advanced_options" to true,
            "route_mxray_traffic_through_xray" to false,
            "app_specific_server_note_shown" to true,
            "routing_policy_control" to "user",
            "routing_rules" to "[]",
            "routing_rules_version" to 2,
            "routing_domain_strategy" to "AsIs",
            "routing_domain_matcher" to "hybrid",
            "routing_fallback_outbound" to "direct",
            "provider_routing_rules" to "[]",
            "provider_routing_source_id" to 7L,
            "provider_routing_rules_version" to 2,
            "provider_routing_domain_strategy" to "AsIs",
            "provider_routing_domain_matcher" to "linear",
            "provider_routing_fallback_outbound" to "direct",
            "use_root_service" to true,
            "root_connection_backend" to "tproxy",
            "notification_update_interval_ms" to 2000,
            "notification_style" to "Compact",
            "notification_show_traffic_speed" to false,
            "notification_show_ram_usage" to true,
            "notification_show_connection_count" to true,
            "notification_show_ping" to true,
            "notification_show_session_traffic" to true,
            "notification_show_pinned_interface" to true,
            "notification_field_order" to "PING",
            "subscription_send_hwid" to false,
            "subscription_prefer_json" to true,
            "app_update_checks_enabled" to false,
            "app_update_interval_hours" to 24,
            "app_update_interval_seconds" to 3637,
            "geo_data_update_interval_seconds" to 1805,
            "geoip_update_interval_seconds" to 61,
            "geosite_update_interval_seconds" to 3605,
            "geoip_update_checks_enabled" to false,
            "geosite_update_checks_enabled" to true,
            "diagnostics_notice_shown" to true,
            "diagnostics_enabled" to false,
        )
    }
}
