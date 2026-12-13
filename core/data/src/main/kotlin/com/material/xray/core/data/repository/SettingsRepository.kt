package com.material.xray.core.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.material.xray.core.common.telemetry.DiagnosticsConsentMirroring
import com.material.xray.core.model.AppUpdateInterval
import com.material.xray.core.model.DnsPreset
import com.material.xray.core.model.FakeDnsSettings
import com.material.xray.core.model.GeoDataUpdateInterval
import com.material.xray.core.model.Ipv6Mode
import com.material.xray.core.model.LatencyTestConcurrency
import com.material.xray.core.model.LauncherIcon
import com.material.xray.core.model.LauncherName
import com.material.xray.core.model.LocalProxySettings
import com.material.xray.core.model.NotificationField
import com.material.xray.core.model.NotificationSettings
import com.material.xray.core.model.NotificationStyle
import com.material.xray.core.model.OtherVpnMode
import com.material.xray.core.model.PingMethod
import com.material.xray.core.model.RootConnectionBackend
import com.material.xray.core.model.RoutingPolicyControl
import com.material.xray.core.model.RoutingRule
import com.material.xray.core.model.RoutingRuleCatalog
import com.material.xray.core.model.RoutingRuleScope
import com.material.xray.core.model.SniffingMode
import com.material.xray.core.model.SubscriptionRouting
import com.material.xray.core.model.UpdateInterval
import com.material.xray.core.model.XrayLogLevel
import com.material.xray.core.model.XrayOutbound
import com.material.xray.core.model.XrayRuntimeSettings
import com.material.xray.core.model.orderRoutingRules
import com.material.xray.core.model.reorderedBy
import com.material.xray.core.network.CoreTrafficRoutingSetting
import com.material.xray.core.xray.GeoDataDefaults
import com.material.xray.core.xray.GeoDataUrlSettings
import com.material.xray.core.xray.XrayGoMaxProcsSetting
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.koin.core.annotation.Singleton

data class SettingsSnapshot(
    val tunName: String,
    val dnsServers: String,
    val domesticDnsServers: String,
    val preferProfileDns: Boolean,
    val sniffingMode: SniffingMode = SniffingMode.default,
    val fakeDnsIpv4Pool: String = FakeDnsSettings.DEFAULT_IPV4_POOL,
    val fakeDnsIpv6Pool: String = FakeDnsSettings.DEFAULT_IPV6_POOL,
    val autoConnect: Boolean,
    val useRootService: Boolean,
    val rootConnectionBackend: RootConnectionBackend,
    val bypassLan: Boolean,
    val bypassCaptivePortal: Boolean = true,
    val tunnelTetheredClients: Boolean,
    val deviceTunnel: Boolean,
    val localProxyEnabled: Boolean,
    val localProxy: LocalProxySettings,
    val otherVpnMode: OtherVpnMode,
    val ipv6Mode: Ipv6Mode,
    val xrayBufferSizeKiB: Int,
    val xrayGoMaxProcs: Int,
    val tunMtu: Int,
    val xrayMemoryRestartThresholdMiB: Int,
    val passiveHealthMonitoringEnabled: Boolean,
    val xrayLogLevel: XrayLogLevel,
    val defaultOutbound: XrayOutbound,
    val launcherIcon: LauncherIcon,
    val launcherName: LauncherName = LauncherName.default,
    val showTitleBarLogo: Boolean,
    val floatingConnectButton: Boolean,
    val showAdvancedOptions: Boolean,
    val routeMxrayTrafficThroughXray: Boolean = true,
    val notificationSettings: NotificationSettings,
    val subscriptionSendHardwareId: Boolean,
    val routingPolicyControl: RoutingPolicyControl,
    val geoipUrl: String,
    val geositeUrl: String,
    val geoDataUpdateIntervalHours: Int,
    val latencyCheckUrl: String,
    val latencyTestConcurrency: Int,
    val sortOutboundsByLatency: Boolean,
    val showBothLatencyResults: Boolean,
    val appUpdateChecksEnabled: Boolean,
    val appUpdateInterval: AppUpdateInterval,
    val diagnosticsNoticeShown: Boolean,
    val diagnosticsEnabled: Boolean,
    val appUpdateIntervalSeconds: Int = UpdateInterval.fromHours(appUpdateInterval.hours),
    val geoDataUpdateIntervalSeconds: Int = UpdateInterval.fromHours(geoDataUpdateIntervalHours),
    val geoipUpdateIntervalSeconds: Int = geoDataUpdateIntervalSeconds.takeIf { it > 0 } ?: GeoDataUpdateInterval.DEFAULT_HOURS * 3600,
    val geositeUpdateIntervalSeconds: Int = geoDataUpdateIntervalSeconds.takeIf { it > 0 } ?: GeoDataUpdateInterval.DEFAULT_HOURS * 3600,
    val geoipUpdateChecksEnabled: Boolean = geoDataUpdateIntervalSeconds > 0,
    val geositeUpdateChecksEnabled: Boolean = geoDataUpdateIntervalSeconds > 0,
)

@Suppress("TooManyFunctions")
@Singleton(binds = [CoreTrafficRoutingSetting::class, GeoDataUrlSettings::class, XrayGoMaxProcsSetting::class])
class SettingsRepository(
    @SettingsDataStore private val store: DataStore<Preferences>,
    private val diagnosticsConsentMirror: DiagnosticsConsentMirroring,
) : CoreTrafficRoutingSetting,
    GeoDataUrlSettings,
    XrayGoMaxProcsSetting {
    private val json = Json { ignoreUnknownKeys = true }

    companion object {
        val TUN_NAME = stringPreferencesKey("tun_name")
        val DNS_SERVERS = stringPreferencesKey("dns_servers")
        val DOMESTIC_DNS_SERVERS = stringPreferencesKey("domestic_dns_servers")
        val PREFER_PROFILE_DNS = booleanPreferencesKey("prefer_profile_dns")
        val SNIFFING_MODE = stringPreferencesKey("sniffing_mode")
        val FAKEDNS_IPV4_POOL = stringPreferencesKey("fakedns_ipv4_pool")
        val FAKEDNS_IPV6_POOL = stringPreferencesKey("fakedns_ipv6_pool")
        val FWMARK = intPreferencesKey("fwmark")
        val ROUTE_TABLE = intPreferencesKey("route_table")
        val XRAY_BUFFER_SIZE_KIB = intPreferencesKey("xray_buffer_size_kib")
        val TUN_MTU = intPreferencesKey("tun_mtu")
        val XRAY_MEMORY_RESTART_THRESHOLD_MIB = intPreferencesKey("xray_memory_restart_threshold_mib")
        val XRAY_GOMAXPROCS = intPreferencesKey("xray_gomaxprocs")
        val PASSIVE_HEALTH_MONITORING_ENABLED = booleanPreferencesKey("passive_health_monitoring_enabled")
        val AUTO_CONNECT = booleanPreferencesKey("auto_connect")
        val BYPASS_LAN = booleanPreferencesKey("bypass_lan")
        val BYPASS_CAPTIVE_PORTAL = booleanPreferencesKey("bypass_captive_portal")
        val TUNNEL_TETHERED_CLIENTS = booleanPreferencesKey("tunnel_tethered_clients")
        val DEVICE_TUNNEL = booleanPreferencesKey("device_tunnel")
        val LOCAL_PROXY_ENABLED = booleanPreferencesKey("local_proxy_enabled")
        val LOCAL_PROXY_PORT = intPreferencesKey("local_proxy_port")
        val LOCAL_PROXY_ALLOW_LAN = booleanPreferencesKey("local_proxy_allow_lan")
        val LOCAL_PROXY_USERNAME = stringPreferencesKey("local_proxy_username")
        val LOCAL_PROXY_PASSWORD = stringPreferencesKey("local_proxy_password")
        val OTHER_VPN_MODE = stringPreferencesKey("other_vpn_mode")
        val IPV6_MODE = stringPreferencesKey("ipv6_mode")

        /** Replaced by [IPV6_MODE]; kept so older backups restore, after which the migration converts it. */
        val LEGACY_ALLOW_IPV6 = booleanPreferencesKey("allow_ipv6")
        val LAST_SERVER_ID = longPreferencesKey("last_server_id")
        val GEOIP_URL = stringPreferencesKey("geoip_url")
        val GEOSITE_URL = stringPreferencesKey("geosite_url")
        val GEO_DATA_UPDATE_INTERVAL_HOURS = intPreferencesKey("geo_data_update_interval_hours")
        val LATENCY_CHECK_URL = stringPreferencesKey("latency_check_url")
        val LATENCY_TEST_CONCURRENCY = intPreferencesKey("latency_test_concurrency")
        val DEFAULT_PING_METHOD = stringPreferencesKey("default_ping_method")
        val SORT_OUTBOUNDS_BY_LATENCY = booleanPreferencesKey("sort_outbounds_by_latency")
        val SHOW_BOTH_LATENCY_RESULTS = booleanPreferencesKey("show_both_latency_results")
        val XRAY_LOG_LEVEL = stringPreferencesKey("xray_log_level")
        val LAST_XRAY_LOG_LEVEL = stringPreferencesKey("last_xray_log_level")
        val DEFAULT_OUTBOUND = stringPreferencesKey("default_outbound")
        val LAUNCHER_ICON = stringPreferencesKey("launcher_icon")
        val LAUNCHER_NAME = stringPreferencesKey("launcher_name")
        val SHOW_TITLE_BAR_LOGO = booleanPreferencesKey("show_title_bar_logo")
        val FLOATING_CONNECT_BUTTON = booleanPreferencesKey("floating_connect_button")
        val SHOW_ADVANCED_OPTIONS = booleanPreferencesKey("show_advanced_options")
        val ROUTE_MXRAY_TRAFFIC_THROUGH_XRAY = booleanPreferencesKey("route_mxray_traffic_through_xray")
        val APP_SPECIFIC_SERVER_NOTE_SHOWN = booleanPreferencesKey("app_specific_server_note_shown")
        val ROUTING_POLICY_CONTROL = stringPreferencesKey("routing_policy_control")
        val ROUTING_RULES = stringPreferencesKey("routing_rules")
        val ROUTING_SCOPE_ORDER = stringPreferencesKey("routing_scope_order")
        val ROUTING_RULES_VERSION = intPreferencesKey("routing_rules_version")
        val ROUTING_RULE_STATES = stringPreferencesKey("routing_rule_states")
        val DELETED_DEFAULT_ROUTING_RULE_IDS = stringSetPreferencesKey("deleted_default_routing_rule_ids")
        val ROUTING_DOMAIN_STRATEGY = stringPreferencesKey("routing_domain_strategy")
        val ROUTING_DOMAIN_MATCHER = stringPreferencesKey("routing_domain_matcher")
        val ROUTING_FALLBACK_OUTBOUND = stringPreferencesKey("routing_fallback_outbound")
        val PROVIDER_ROUTING_RULES = stringPreferencesKey("provider_routing_rules")
        val PROVIDER_ROUTING_SOURCE_ID = longPreferencesKey("provider_routing_source_id")
        val PROVIDER_ROUTING_RULES_VERSION = intPreferencesKey("provider_routing_rules_version")
        val PROVIDER_ROUTING_DOMAIN_STRATEGY = stringPreferencesKey("provider_routing_domain_strategy")
        val PROVIDER_ROUTING_DOMAIN_MATCHER = stringPreferencesKey("provider_routing_domain_matcher")
        val PROVIDER_ROUTING_FALLBACK_OUTBOUND = stringPreferencesKey("provider_routing_fallback_outbound")
        val USE_ROOT_SERVICE = booleanPreferencesKey("use_root_service")
        val ROOT_CONNECTION_BACKEND = stringPreferencesKey("root_connection_backend")
        val NOTIFICATION_UPDATE_INTERVAL_MS = intPreferencesKey("notification_update_interval_ms")
        val NOTIFICATION_STYLE = stringPreferencesKey("notification_style")
        val NOTIFICATION_SHOW_TRAFFIC_SPEED = booleanPreferencesKey("notification_show_traffic_speed")
        val NOTIFICATION_SHOW_RAM_USAGE = booleanPreferencesKey("notification_show_ram_usage")
        val NOTIFICATION_SHOW_CONNECTION_COUNT = booleanPreferencesKey("notification_show_connection_count")
        val NOTIFICATION_SHOW_PING = booleanPreferencesKey("notification_show_ping")
        val NOTIFICATION_SHOW_SESSION_TRAFFIC = booleanPreferencesKey("notification_show_session_traffic")
        val NOTIFICATION_SHOW_PINNED_INTERFACE = booleanPreferencesKey("notification_show_pinned_interface")
        val NOTIFICATION_FIELD_ORDER = stringPreferencesKey("notification_field_order")
        val SUBSCRIPTION_SEND_HWID = booleanPreferencesKey("subscription_send_hwid")
        val SUBSCRIPTION_PREFER_JSON = booleanPreferencesKey("subscription_prefer_json")
        val APP_UPDATE_CHECKS_ENABLED = booleanPreferencesKey("app_update_checks_enabled")
        val APP_UPDATE_INTERVAL_SECONDS = intPreferencesKey("app_update_interval_seconds")
        val GEOIP_UPDATE_INTERVAL_SECONDS = intPreferencesKey("geoip_update_interval_seconds")
        val GEOSITE_UPDATE_INTERVAL_SECONDS = intPreferencesKey("geosite_update_interval_seconds")
        val GEOIP_UPDATE_CHECKS_ENABLED = booleanPreferencesKey("geoip_update_checks_enabled")
        val GEOSITE_UPDATE_CHECKS_ENABLED = booleanPreferencesKey("geosite_update_checks_enabled")
        val GEO_DATA_UPDATE_INTERVAL_SECONDS = intPreferencesKey("geo_data_update_interval_seconds")
        val APP_UPDATE_INTERVAL_HOURS = intPreferencesKey("app_update_interval_hours")
        val DIAGNOSTICS_NOTICE_SHOWN = booleanPreferencesKey("diagnostics_notice_shown")
        val DIAGNOSTICS_ENABLED = booleanPreferencesKey("diagnostics_enabled")
        private val LEGACY_GEO_DATA_BASE_URL = stringPreferencesKey("geo_data_base_url")
        private const val CURRENT_ROUTING_RULES_VERSION = 2

        const val DEFAULT_GEOIP_URL = GeoDataDefaults.GEOIP_URL
        const val DEFAULT_GEOSITE_URL = GeoDataDefaults.GEOSITE_URL
        const val DEFAULT_LATENCY_CHECK_URL = "https://gstatic.com/generate_204"

        // Spelled as presets rather than literals so the shipped default is always one the DNS
        // screen can name back to the user.
        val DEFAULT_DNS_SERVERS = DnsPreset.Cloudflare.servers(encrypted = true)
        val DEFAULT_DOMESTIC_DNS_SERVERS = DnsPreset.System.servers(encrypted = false)
        const val DEFAULT_PASSIVE_HEALTH_MONITORING_ENABLED = true
        const val DEFAULT_TUN_NAME = ""
    }

    val tunName: Flow<String> = store.data.map { it[TUN_NAME] ?: DEFAULT_TUN_NAME }
    val dnsServers: Flow<String> = store.data.map { it[DNS_SERVERS] ?: DEFAULT_DNS_SERVERS }
    val domesticDnsServers: Flow<String> = store.data.map {
        it[DOMESTIC_DNS_SERVERS] ?: DEFAULT_DOMESTIC_DNS_SERVERS
    }
    val preferProfileDns: Flow<Boolean> = store.data.map { it[PREFER_PROFILE_DNS] ?: false }
    val sniffingMode: Flow<SniffingMode> = store.data.map { SniffingMode.fromValue(it[SNIFFING_MODE]) }
    val fakeDnsIpv4Pool: Flow<String> = store.data.map { FakeDnsSettings.normalizeIpv4Pool(it[FAKEDNS_IPV4_POOL]) }
    val fakeDnsIpv6Pool: Flow<String> = store.data.map { FakeDnsSettings.normalizeIpv6Pool(it[FAKEDNS_IPV6_POOL]) }
    val fwmark: Flow<Int> = store.data.map { it[FWMARK] ?: 255 }
    val routeTable: Flow<Int> = store.data.map { it[ROUTE_TABLE] ?: 100 }
    val xrayBufferSizeKiB: Flow<Int> = store.data.map { prefs ->
        XrayRuntimeSettings.normalizeXrayBufferSizeKiB(prefs[XRAY_BUFFER_SIZE_KIB])
    }
    val tunMtu: Flow<Int> = store.data.map { prefs ->
        XrayRuntimeSettings.normalizeTunMtu(prefs[TUN_MTU])
    }
    override val xrayGoMaxProcs: Flow<Int> = store.data.map { prefs ->
        XrayRuntimeSettings.normalizeXrayGoMaxProcs(prefs[XRAY_GOMAXPROCS])
    }
    val xrayMemoryRestartThresholdMiB: Flow<Int> = store.data.map { prefs ->
        XrayRuntimeSettings.normalizeXrayMemoryRestartThresholdMiB(prefs[XRAY_MEMORY_RESTART_THRESHOLD_MIB])
    }
    val passiveHealthMonitoringEnabled: Flow<Boolean> = store.data.map { prefs ->
        prefs[PASSIVE_HEALTH_MONITORING_ENABLED] ?: DEFAULT_PASSIVE_HEALTH_MONITORING_ENABLED
    }
    val autoConnect: Flow<Boolean> = store.data.map { it[AUTO_CONNECT] ?: false }
    val bypassLan: Flow<Boolean> = store.data.map { it[BYPASS_LAN] ?: true }
    val bypassCaptivePortal: Flow<Boolean> = store.data.map { it[BYPASS_CAPTIVE_PORTAL] ?: true }
    val tunnelTetheredClients: Flow<Boolean> = store.data.map { it[TUNNEL_TETHERED_CLIENTS] ?: false }
    val deviceTunnel: Flow<Boolean> = store.data.map { it[DEVICE_TUNNEL] ?: true }

    /** The local proxy to open, or null while it is off. */
    val localProxy: Flow<LocalProxySettings?> = store.data.map { prefs ->
        prefs.localProxySettings().takeIf { prefs[LOCAL_PROXY_ENABLED] == true }
    }
    val otherVpnMode: Flow<OtherVpnMode> = store.data.map { OtherVpnMode.fromValue(it[OTHER_VPN_MODE]) }
    val ipv6Mode: Flow<Ipv6Mode> = store.data.map { Ipv6Mode.fromValue(it[IPV6_MODE]) }
    val lastServerId: Flow<Long> = store.data.map { it[LAST_SERVER_ID] ?: -1L }
    val xrayLogLevel: Flow<XrayLogLevel> = store.data.map { prefs ->
        resolveXrayLogLevel(prefs[XRAY_LOG_LEVEL], prefs[LAST_XRAY_LOG_LEVEL])
    }
    val defaultOutbound: Flow<XrayOutbound> = store.data.map { prefs ->
        XrayOutbound.fromTag(prefs[DEFAULT_OUTBOUND])
    }
    val launcherIcon: Flow<LauncherIcon> = store.data.map { prefs ->
        LauncherIcon.fromValue(prefs[LAUNCHER_ICON])
    }
    val launcherName: Flow<LauncherName> = store.data.map { LauncherName.fromValue(it[LAUNCHER_NAME]) }
    val showTitleBarLogo: Flow<Boolean> = store.data.map { prefs ->
        prefs[SHOW_TITLE_BAR_LOGO] ?: true
    }
    val showAdvancedOptions: Flow<Boolean> = store.data.map { prefs ->
        prefs[SHOW_ADVANCED_OPTIONS] ?: false
    }
    override val routeMxrayTrafficThroughXray: Flow<Boolean> = store.data.map { prefs ->
        prefs[ROUTE_MXRAY_TRAFFIC_THROUGH_XRAY] ?: true
    }
    val appSpecificServerNoteShown: Flow<Boolean> = store.data.map { prefs ->
        prefs[APP_SPECIFIC_SERVER_NOTE_SHOWN] ?: false
    }
    val routingPolicyControl: Flow<RoutingPolicyControl> = store.data.map { prefs ->
        RoutingPolicyControl.fromValue(prefs[ROUTING_POLICY_CONTROL])
    }
    val useRootService: Flow<Boolean> = store.data.map { prefs ->
        prefs[USE_ROOT_SERVICE] ?: false
    }
    val rootConnectionBackend: Flow<RootConnectionBackend> = store.data.map { prefs ->
        RootConnectionBackend.fromValue(prefs[ROOT_CONNECTION_BACKEND])
    }
    override val geoipUrl: Flow<String> = store.data.map { prefs ->
        prefs[GEOIP_URL]
            ?: prefs[LEGACY_GEO_DATA_BASE_URL]?.let { legacyBaseUrl -> appendLegacyFileName(legacyBaseUrl, "geoip.dat") }
            ?: DEFAULT_GEOIP_URL
    }
    override val geositeUrl: Flow<String> = store.data.map { prefs ->
        prefs[GEOSITE_URL]
            ?: prefs[LEGACY_GEO_DATA_BASE_URL]?.let { legacyBaseUrl -> appendLegacyFileName(legacyBaseUrl, "geosite.dat") }
            ?: DEFAULT_GEOSITE_URL
    }
    val geoDataUpdateIntervalHours: Flow<Int> = store.data.map { prefs ->
        GeoDataUpdateInterval.normalize(prefs[GEO_DATA_UPDATE_INTERVAL_HOURS])
    }
    val latencyCheckUrl: Flow<String> = store.data.map { prefs ->
        prefs[LATENCY_CHECK_URL] ?: DEFAULT_LATENCY_CHECK_URL
    }
    val latencyTestConcurrency: Flow<Int> = store.data.map { prefs ->
        LatencyTestConcurrency.normalize(prefs[LATENCY_TEST_CONCURRENCY])
    }
    val defaultPingMethod: Flow<PingMethod> = store.data.map { prefs ->
        PingMethod.fromValue(prefs[DEFAULT_PING_METHOD])
    }
    val sortOutboundsByLatency: Flow<Boolean> = store.data.map { prefs ->
        prefs[SORT_OUTBOUNDS_BY_LATENCY] ?: false
    }
    val showBothLatencyResults: Flow<Boolean> = store.data.map { prefs ->
        prefs[SHOW_BOTH_LATENCY_RESULTS] ?: false
    }
    val customRoutingRules: Flow<List<RoutingRule>> = store.data.map { prefs ->
        decodeRoutingRules(
            rulesEncoded = prefs[ROUTING_RULES],
            rulesVersion = prefs[ROUTING_RULES_VERSION],
            statesEncoded = prefs[ROUTING_RULE_STATES],
            deletedDefaultRuleIds = prefs[DELETED_DEFAULT_ROUTING_RULE_IDS].orEmpty(),
        )
    }
    val subscriptionRoutingRules: Flow<List<RoutingRule>> = store.data.map { prefs ->
        decodeProviderRoutingRules(prefs[PROVIDER_ROUTING_RULES], prefs[PROVIDER_ROUTING_RULES_VERSION])
    }
    val subscriptionRoutingState: Flow<SubscriptionRoutingState> = store.data.map { prefs ->
        prefs.readSubscriptionRouting()
    }

    private fun Preferences.readSubscriptionRouting(): SubscriptionRoutingState = SubscriptionRoutingState(
        subscriptionId = this[PROVIDER_ROUTING_SOURCE_ID],
        routing = SubscriptionRouting(
            rules = decodeProviderRoutingRules(this[PROVIDER_ROUTING_RULES], this[PROVIDER_ROUTING_RULES_VERSION]),
            domainStrategy = SubscriptionRouting.normalizeDomainStrategy(this[PROVIDER_ROUTING_DOMAIN_STRATEGY]),
            domainMatcher = SubscriptionRouting.normalizeDomainMatcher(this[PROVIDER_ROUTING_DOMAIN_MATCHER]),
            fallbackOutboundTag = this[PROVIDER_ROUTING_FALLBACK_OUTBOUND],
        ).normalized(),
    )

    // Subscription rules apply in both modes; manual mode only stops refreshes from replacing them.
    val routingScopeOrder: Flow<List<RoutingRuleScope>> = store.data.map { RoutingRuleScope.decode(it[ROUTING_SCOPE_ORDER]) }
    private val orderedRoutingRules = combine(customRoutingRules, subscriptionRoutingRules, routingScopeOrder, ::orderRoutingRules)
    val routingRules: Flow<List<RoutingRule>> = orderedRoutingRules.map { it.rules }
    val customRoutingDomainStrategy: Flow<String> = store.data.map { prefs ->
        SubscriptionRouting.normalizeDomainStrategy(prefs[ROUTING_DOMAIN_STRATEGY])
    }
    val subscriptionRoutingDomainStrategy: Flow<String> = store.data.map { prefs ->
        SubscriptionRouting.normalizeDomainStrategy(prefs[PROVIDER_ROUTING_DOMAIN_STRATEGY])
    }
    val routingDomainStrategy: Flow<String> = combine(
        customRoutingDomainStrategy,
        subscriptionRoutingDomainStrategy,
        routingPolicyControl,
    ) { custom, provider, policy ->
        if (policy == RoutingPolicyControl.SubscriptionProvider) provider else custom
    }
    val customRoutingDomainMatcher: Flow<String?> = store.data.map { prefs ->
        SubscriptionRouting.normalizeDomainMatcher(prefs[ROUTING_DOMAIN_MATCHER])
    }
    val subscriptionRoutingDomainMatcher: Flow<String?> = store.data.map { prefs ->
        SubscriptionRouting.normalizeDomainMatcher(prefs[PROVIDER_ROUTING_DOMAIN_MATCHER])
    }
    val routingDomainMatcher: Flow<String?> = combine(
        customRoutingDomainMatcher,
        subscriptionRoutingDomainMatcher,
        routingPolicyControl,
    ) { custom, provider, policy ->
        if (policy == RoutingPolicyControl.SubscriptionProvider) provider else custom
    }
    val customRoutingFallbackOutbound: Flow<XrayOutbound?> = store.data.map { prefs ->
        XrayOutbound.fromTagOrNull(prefs[ROUTING_FALLBACK_OUTBOUND])
    }
    val subscriptionRoutingFallbackOutbound: Flow<XrayOutbound?> = store.data.map { prefs ->
        XrayOutbound.fromTagOrNull(prefs[PROVIDER_ROUTING_FALLBACK_OUTBOUND])
    }
    val routingFallbackOutbound: Flow<XrayOutbound?> = combine(
        customRoutingFallbackOutbound,
        subscriptionRoutingFallbackOutbound,
        routingPolicyControl,
    ) { custom, provider, policy ->
        if (policy == RoutingPolicyControl.SubscriptionProvider) provider else custom
    }
    val notificationSettings: Flow<NotificationSettings> = store.data.map { prefs ->
        NotificationSettings(
            updateIntervalMs = (prefs[NOTIFICATION_UPDATE_INTERVAL_MS] ?: NotificationSettings.DEFAULT_UPDATE_INTERVAL_MS)
                .coerceIn(NotificationSettings.MIN_UPDATE_INTERVAL_MS, NotificationSettings.MAX_UPDATE_INTERVAL_MS),
            style = NotificationStyle.fromValue(prefs[NOTIFICATION_STYLE]),
            showTrafficSpeed = prefs[NOTIFICATION_SHOW_TRAFFIC_SPEED] ?: true,
            showRamUsage = prefs[NOTIFICATION_SHOW_RAM_USAGE] ?: false,
            showConnectionCount = prefs[NOTIFICATION_SHOW_CONNECTION_COUNT] ?: false,
            showPing = prefs[NOTIFICATION_SHOW_PING] ?: true,
            showSessionTraffic = prefs[NOTIFICATION_SHOW_SESSION_TRAFFIC] ?: false,
            showPinnedInterface = prefs[NOTIFICATION_SHOW_PINNED_INTERFACE] ?: false,
            fieldOrder = decodeNotificationFieldOrder(prefs[NOTIFICATION_FIELD_ORDER]),
        )
    }

    val subscriptionSendHardwareId: Flow<Boolean> = store.data.map { prefs ->
        prefs[SUBSCRIPTION_SEND_HWID] ?: true
    }
    val legacySubscriptionPreferJson: Flow<Boolean> = store.data.map { prefs ->
        prefs[SUBSCRIPTION_PREFER_JSON] ?: true
    }
    val appUpdateChecksEnabled: Flow<Boolean> = store.data.map { prefs ->
        prefs[APP_UPDATE_CHECKS_ENABLED] ?: true
    }
    val appUpdateInterval: Flow<AppUpdateInterval> = store.data.map { prefs ->
        AppUpdateInterval.fromHours(prefs[APP_UPDATE_INTERVAL_HOURS])
    }
    val appUpdateIntervalSeconds: Flow<Int> = store.data.map { prefs ->
        UpdateInterval.normalize(prefs[APP_UPDATE_INTERVAL_SECONDS], UpdateInterval.fromHours(AppUpdateInterval.fromHours(prefs[APP_UPDATE_INTERVAL_HOURS]).hours))
    }
    val geoDataUpdateIntervalSeconds: Flow<Int> = store.data.map { it.legacyGeoDataIntervalSeconds() }
    val geoipUpdateIntervalSeconds: Flow<Int> = store.data.map { it.geoAssetIntervalSeconds(GEOIP_UPDATE_INTERVAL_SECONDS) }
    val geositeUpdateIntervalSeconds: Flow<Int> = store.data.map { it.geoAssetIntervalSeconds(GEOSITE_UPDATE_INTERVAL_SECONDS) }
    val geoipUpdateChecksEnabled: Flow<Boolean> = store.data.map { it.geoAssetChecksEnabled(GEOIP_UPDATE_CHECKS_ENABLED) }
    val geositeUpdateChecksEnabled: Flow<Boolean> = store.data.map { it.geoAssetChecksEnabled(GEOSITE_UPDATE_CHECKS_ENABLED) }

    private fun Preferences.legacyGeoDataIntervalSeconds(): Int = UpdateInterval.normalize(
        this[GEO_DATA_UPDATE_INTERVAL_SECONDS],
        UpdateInterval.fromHours(GeoDataUpdateInterval.normalize(this[GEO_DATA_UPDATE_INTERVAL_HOURS])),
        allowManual = true,
    )

    private fun Preferences.geoAssetIntervalSeconds(key: Preferences.Key<Int>): Int = UpdateInterval.normalize(
        this[key],
        legacyGeoDataIntervalSeconds().takeIf { it > 0 } ?: GeoDataUpdateInterval.DEFAULT_HOURS * 3600,
    )

    private fun Preferences.geoAssetChecksEnabled(key: Preferences.Key<Boolean>): Boolean = this[key] ?: (legacyGeoDataIntervalSeconds() > 0)

    val diagnosticsEnabled: Flow<Boolean> = store.data.map { prefs ->
        prefs[DIAGNOSTICS_ENABLED] ?: true
    }

    /** All persisted values needed for the Settings screen, emitted as one coherent frame. */
    val settingsSnapshot: Flow<SettingsSnapshot> = store.data.map { prefs ->
        val showAdvancedOptions = prefs[SHOW_ADVANCED_OPTIONS] ?: false
        SettingsSnapshot(
            tunName = prefs[TUN_NAME] ?: DEFAULT_TUN_NAME,
            dnsServers = prefs[DNS_SERVERS] ?: DEFAULT_DNS_SERVERS,
            domesticDnsServers = prefs[DOMESTIC_DNS_SERVERS] ?: DEFAULT_DOMESTIC_DNS_SERVERS,
            preferProfileDns = prefs[PREFER_PROFILE_DNS] ?: false,
            sniffingMode = SniffingMode.fromValue(prefs[SNIFFING_MODE]),
            fakeDnsIpv4Pool = FakeDnsSettings.normalizeIpv4Pool(prefs[FAKEDNS_IPV4_POOL]),
            fakeDnsIpv6Pool = FakeDnsSettings.normalizeIpv6Pool(prefs[FAKEDNS_IPV6_POOL]),
            autoConnect = prefs[AUTO_CONNECT] ?: false,
            useRootService = prefs[USE_ROOT_SERVICE] ?: false,
            rootConnectionBackend = RootConnectionBackend.fromValue(prefs[ROOT_CONNECTION_BACKEND]),
            bypassLan = prefs[BYPASS_LAN] ?: true,
            bypassCaptivePortal = prefs[BYPASS_CAPTIVE_PORTAL] ?: true,
            tunnelTetheredClients = prefs[TUNNEL_TETHERED_CLIENTS] ?: false,
            deviceTunnel = prefs[DEVICE_TUNNEL] ?: true,
            localProxyEnabled = prefs[LOCAL_PROXY_ENABLED] ?: false,
            localProxy = prefs.localProxySettings(),
            otherVpnMode = OtherVpnMode.fromValue(prefs[OTHER_VPN_MODE]),
            ipv6Mode = Ipv6Mode.fromValue(prefs[IPV6_MODE]),
            xrayBufferSizeKiB = XrayRuntimeSettings.normalizeXrayBufferSizeKiB(prefs[XRAY_BUFFER_SIZE_KIB]),
            xrayGoMaxProcs = XrayRuntimeSettings.normalizeXrayGoMaxProcs(prefs[XRAY_GOMAXPROCS]),
            tunMtu = XrayRuntimeSettings.normalizeTunMtu(prefs[TUN_MTU]),
            xrayMemoryRestartThresholdMiB =
                XrayRuntimeSettings.normalizeXrayMemoryRestartThresholdMiB(prefs[XRAY_MEMORY_RESTART_THRESHOLD_MIB]),
            passiveHealthMonitoringEnabled =
                prefs[PASSIVE_HEALTH_MONITORING_ENABLED] ?: DEFAULT_PASSIVE_HEALTH_MONITORING_ENABLED,
            xrayLogLevel = resolveXrayLogLevel(prefs[XRAY_LOG_LEVEL], prefs[LAST_XRAY_LOG_LEVEL]),
            defaultOutbound = XrayOutbound.fromTag(prefs[DEFAULT_OUTBOUND]),
            launcherIcon = LauncherIcon.fromValue(prefs[LAUNCHER_ICON]),
            launcherName = LauncherName.fromValue(prefs[LAUNCHER_NAME]),
            showTitleBarLogo = prefs[SHOW_TITLE_BAR_LOGO] ?: true,
            floatingConnectButton = prefs[FLOATING_CONNECT_BUTTON] ?: false,
            showAdvancedOptions = showAdvancedOptions,
            routeMxrayTrafficThroughXray = prefs[ROUTE_MXRAY_TRAFFIC_THROUGH_XRAY] ?: true,
            notificationSettings = NotificationSettings(
                updateIntervalMs =
                    (prefs[NOTIFICATION_UPDATE_INTERVAL_MS] ?: NotificationSettings.DEFAULT_UPDATE_INTERVAL_MS)
                        .coerceIn(NotificationSettings.MIN_UPDATE_INTERVAL_MS, NotificationSettings.MAX_UPDATE_INTERVAL_MS),
                style = NotificationStyle.fromValue(prefs[NOTIFICATION_STYLE]),
                showTrafficSpeed = prefs[NOTIFICATION_SHOW_TRAFFIC_SPEED] ?: true,
                showRamUsage = prefs[NOTIFICATION_SHOW_RAM_USAGE] ?: false,
                showConnectionCount = prefs[NOTIFICATION_SHOW_CONNECTION_COUNT] ?: false,
                showPing = prefs[NOTIFICATION_SHOW_PING] ?: true,
                showSessionTraffic = prefs[NOTIFICATION_SHOW_SESSION_TRAFFIC] ?: false,
                showPinnedInterface = prefs[NOTIFICATION_SHOW_PINNED_INTERFACE] ?: false,
                fieldOrder = decodeNotificationFieldOrder(prefs[NOTIFICATION_FIELD_ORDER]),
            ),
            subscriptionSendHardwareId = prefs[SUBSCRIPTION_SEND_HWID] ?: true,
            routingPolicyControl = RoutingPolicyControl.fromValue(prefs[ROUTING_POLICY_CONTROL]),
            geoipUrl = prefs[GEOIP_URL]
                ?: prefs[LEGACY_GEO_DATA_BASE_URL]?.let { appendLegacyFileName(it, "geoip.dat") }
                ?: DEFAULT_GEOIP_URL,
            geositeUrl = prefs[GEOSITE_URL]
                ?: prefs[LEGACY_GEO_DATA_BASE_URL]?.let { appendLegacyFileName(it, "geosite.dat") }
                ?: DEFAULT_GEOSITE_URL,
            geoDataUpdateIntervalHours = GeoDataUpdateInterval.normalize(prefs[GEO_DATA_UPDATE_INTERVAL_HOURS]),
            latencyCheckUrl = prefs[LATENCY_CHECK_URL] ?: DEFAULT_LATENCY_CHECK_URL,
            latencyTestConcurrency = LatencyTestConcurrency.normalize(prefs[LATENCY_TEST_CONCURRENCY]),
            sortOutboundsByLatency = prefs[SORT_OUTBOUNDS_BY_LATENCY] ?: false,
            showBothLatencyResults = prefs[SHOW_BOTH_LATENCY_RESULTS] ?: false,
            appUpdateChecksEnabled = prefs[APP_UPDATE_CHECKS_ENABLED] ?: true,
            appUpdateInterval = AppUpdateInterval.fromHours(prefs[APP_UPDATE_INTERVAL_HOURS]),
            appUpdateIntervalSeconds = UpdateInterval.normalize(prefs[APP_UPDATE_INTERVAL_SECONDS], UpdateInterval.fromHours(AppUpdateInterval.fromHours(prefs[APP_UPDATE_INTERVAL_HOURS]).hours)),
            geoDataUpdateIntervalSeconds = prefs.legacyGeoDataIntervalSeconds(),
            geoipUpdateIntervalSeconds = prefs.geoAssetIntervalSeconds(GEOIP_UPDATE_INTERVAL_SECONDS),
            geositeUpdateIntervalSeconds = prefs.geoAssetIntervalSeconds(GEOSITE_UPDATE_INTERVAL_SECONDS),
            geoipUpdateChecksEnabled = prefs.geoAssetChecksEnabled(GEOIP_UPDATE_CHECKS_ENABLED),
            geositeUpdateChecksEnabled = prefs.geoAssetChecksEnabled(GEOSITE_UPDATE_CHECKS_ENABLED),
            diagnosticsNoticeShown = prefs[DIAGNOSTICS_NOTICE_SHOWN] ?: false,
            diagnosticsEnabled = prefs[DIAGNOSTICS_ENABLED] ?: true,
        )
    }

    suspend fun runtimeSettingsSnapshot(): XrayRuntimeSettings {
        val ordered = orderedRoutingRules.first()
        return XrayRuntimeSettings(
            tunName = tunName.first(),
            fwmark = fwmark.first(),
            routeTable = routeTable.first(),
            useRootService = useRootService.first(),
            rootConnectionBackend = rootConnectionBackend.first(),
            dnsServers = dnsServers.first(),
            domesticDnsServers = domesticDnsServers.first(),
            preferProfileDns = preferProfileDns.first(),
            sniffingMode = sniffingMode.first(),
            fakeDnsIpv4Pool = fakeDnsIpv4Pool.first(),
            fakeDnsIpv6Pool = fakeDnsIpv6Pool.first(),
            logLevel = xrayLogLevel.first(),
            defaultOutbound = defaultOutbound.first(),
            bypassLan = bypassLan.first(),
            bypassCaptivePortal = bypassCaptivePortal.first(),
            tunnelTetheredClients = tunnelTetheredClients.first(),
            otherVpnMode = otherVpnMode.first(),
            // Auto is settled per session by the service, which starts from IPv4.
            allowIpv6 = ipv6Mode.first() == Ipv6Mode.On,
            routingRules = ordered.rules,
            profileRoutingInsertIndex = ordered.profileInsertIndex,
            xrayBufferSizeKiB = xrayBufferSizeKiB.first(),
            xrayGoMaxProcs = xrayGoMaxProcs.first(),
            tunMtu = tunMtu.first(),
            routingDomainStrategy = routingDomainStrategy.first(),
            routingDomainMatcher = routingDomainMatcher.first(),
            routingFallbackOutbound = routingFallbackOutbound.first(),
            routeMxrayTrafficThroughXray = routeMxrayTrafficThroughXray.first(),
            deviceTunnel = deviceTunnel.first(),
            localProxy = localProxy.first(),
        )
    }

    suspend fun setTunName(name: String) = store.edit { it[TUN_NAME] = name }
    suspend fun setDnsServers(servers: String) = store.edit { it[DNS_SERVERS] = servers }
    suspend fun setDomesticDnsServers(servers: String) = store.edit { it[DOMESTIC_DNS_SERVERS] = servers }
    suspend fun setPreferProfileDns(enabled: Boolean) = store.edit { it[PREFER_PROFILE_DNS] = enabled }
    suspend fun setSniffingMode(mode: SniffingMode) = store.edit { it[SNIFFING_MODE] = mode.persistedValue }
    suspend fun setFakeDnsIpv4Pool(cidr: String) {
        val normalized = requireNotNull(FakeDnsSettings.parseOrNullIpv4Pool(cidr)) { "Invalid FakeDNS IPv4 pool: $cidr" }
        store.edit { it[FAKEDNS_IPV4_POOL] = normalized }
    }
    suspend fun setFakeDnsIpv6Pool(cidr: String) {
        val normalized = requireNotNull(FakeDnsSettings.parseOrNullIpv6Pool(cidr)) { "Invalid FakeDNS IPv6 pool: $cidr" }
        store.edit { it[FAKEDNS_IPV6_POOL] = normalized }
    }
    suspend fun setXrayBufferSizeKiB(bufferSizeKiB: Int) {
        require(XrayRuntimeSettings.isValidXrayBufferSizeKiB(bufferSizeKiB))
        store.edit { it[XRAY_BUFFER_SIZE_KIB] = bufferSizeKiB }
    }
    suspend fun setTunMtu(mtu: Int) {
        require(XrayRuntimeSettings.isValidTunMtu(mtu))
        store.edit { it[TUN_MTU] = mtu }
    }
    suspend fun setXrayGoMaxProcs(goMaxProcs: Int) {
        require(XrayRuntimeSettings.isValidXrayGoMaxProcs(goMaxProcs))
        store.edit { it[XRAY_GOMAXPROCS] = goMaxProcs }
    }
    suspend fun setXrayMemoryRestartThresholdMiB(thresholdMiB: Int) {
        require(XrayRuntimeSettings.isValidXrayMemoryRestartThresholdMiB(thresholdMiB))
        store.edit { it[XRAY_MEMORY_RESTART_THRESHOLD_MIB] = thresholdMiB }
    }
    suspend fun setPassiveHealthMonitoringEnabled(enabled: Boolean) = store.edit {
        it[PASSIVE_HEALTH_MONITORING_ENABLED] = enabled
    }
    suspend fun setAutoConnect(enabled: Boolean) = store.edit { it[AUTO_CONNECT] = enabled }
    suspend fun setBypassLan(enabled: Boolean) = store.edit { it[BYPASS_LAN] = enabled }
    suspend fun setBypassCaptivePortal(enabled: Boolean) = store.edit { it[BYPASS_CAPTIVE_PORTAL] = enabled }
    suspend fun setTunnelTetheredClients(enabled: Boolean) = store.edit { it[TUNNEL_TETHERED_CLIENTS] = enabled }
    suspend fun setDeviceTunnel(enabled: Boolean) = store.edit { it[DEVICE_TUNNEL] = enabled }
    suspend fun setLocalProxyEnabled(enabled: Boolean) = store.edit { it[LOCAL_PROXY_ENABLED] = enabled }
    suspend fun setLocalProxyPort(port: Int) {
        require(LocalProxySettings.isValidPort(port))
        store.edit { it[LOCAL_PROXY_PORT] = port }
    }
    suspend fun setLocalProxyAllowLan(enabled: Boolean) = store.edit { it[LOCAL_PROXY_ALLOW_LAN] = enabled }
    suspend fun setLocalProxyUsername(username: String) {
        require(LocalProxySettings.isValidCredential(username))
        store.edit { it[LOCAL_PROXY_USERNAME] = username }
    }
    suspend fun setLocalProxyPassword(password: String) {
        require(LocalProxySettings.isValidCredential(password))
        store.edit { it[LOCAL_PROXY_PASSWORD] = password }
    }
    suspend fun setOtherVpnMode(mode: OtherVpnMode) = store.edit { it[OTHER_VPN_MODE] = mode.persistedValue }
    suspend fun setIpv6Mode(mode: Ipv6Mode) = store.edit { it[IPV6_MODE] = mode.persistedValue }
    suspend fun setLastServerId(id: Long) = store.edit { it[LAST_SERVER_ID] = id }
    suspend fun compareAndSetLastServerId(expectedId: Long, id: Long): Boolean {
        var updated = false
        store.edit { preferences ->
            if ((preferences[LAST_SERVER_ID] ?: -1L) == expectedId) {
                preferences[LAST_SERVER_ID] = id
                updated = true
            }
        }
        return updated
    }
    suspend fun setXrayLogLevel(level: XrayLogLevel) = store.edit { prefs ->
        prefs[XRAY_LOG_LEVEL] = level.value
        // A choice made now supersedes any level parked by the old advanced-options toggle.
        prefs.remove(LAST_XRAY_LOG_LEVEL)
    }
    suspend fun setDefaultOutbound(outbound: XrayOutbound) = store.edit { prefs ->
        prefs[DEFAULT_OUTBOUND] = outbound.tag
    }
    suspend fun setLauncherIcon(icon: LauncherIcon) = store.edit { prefs ->
        prefs[LAUNCHER_ICON] = icon.value
    }
    suspend fun setLauncherName(name: LauncherName) = store.edit { prefs -> prefs[LAUNCHER_NAME] = name.value }
    suspend fun setShowTitleBarLogo(enabled: Boolean) = store.edit { prefs ->
        prefs[SHOW_TITLE_BAR_LOGO] = enabled
    }
    suspend fun setFloatingConnectButton(enabled: Boolean) = store.edit { prefs ->
        prefs[FLOATING_CONNECT_BUTTON] = enabled
    }
    suspend fun setRouteMxrayTrafficThroughXray(enabled: Boolean) = store.edit { prefs ->
        prefs[ROUTE_MXRAY_TRAFFIC_THROUGH_XRAY] = enabled
    }
    suspend fun setShowAdvancedOptions(enabled: Boolean) = store.edit { prefs ->
        prefs[SHOW_ADVANCED_OPTIONS] = enabled
    }
    suspend fun setAppSpecificServerNoteShown(shown: Boolean) = store.edit { prefs ->
        prefs[APP_SPECIFIC_SERVER_NOTE_SHOWN] = shown
    }
    suspend fun setRoutingPolicyControl(policy: RoutingPolicyControl) = store.edit { prefs ->
        prefs[ROUTING_POLICY_CONTROL] = policy.value
    }
    suspend fun setUseRootService(enabled: Boolean) = store.edit { prefs ->
        prefs[USE_ROOT_SERVICE] = enabled
    }
    suspend fun setRootConnectionBackend(backend: RootConnectionBackend) = store.edit { prefs ->
        prefs[ROOT_CONNECTION_BACKEND] = backend.persistedValue
    }
    suspend fun setNotificationUpdateIntervalMs(intervalMs: Int) = store.edit { prefs ->
        prefs[NOTIFICATION_UPDATE_INTERVAL_MS] = intervalMs.coerceIn(
            NotificationSettings.MIN_UPDATE_INTERVAL_MS,
            NotificationSettings.MAX_UPDATE_INTERVAL_MS,
        )
    }
    suspend fun setNotificationStyle(style: NotificationStyle) = store.edit { prefs ->
        prefs[NOTIFICATION_STYLE] = style.name
    }
    suspend fun setNotificationShowTrafficSpeed(enabled: Boolean) = store.edit { prefs ->
        prefs[NOTIFICATION_SHOW_TRAFFIC_SPEED] = enabled
    }
    suspend fun setNotificationShowRamUsage(enabled: Boolean) = store.edit { prefs ->
        prefs[NOTIFICATION_SHOW_RAM_USAGE] = enabled
    }
    suspend fun setNotificationShowConnectionCount(enabled: Boolean) = store.edit { prefs ->
        prefs[NOTIFICATION_SHOW_CONNECTION_COUNT] = enabled
    }

    suspend fun setNotificationShowPing(enabled: Boolean) = store.edit { prefs ->
        prefs[NOTIFICATION_SHOW_PING] = enabled
    }

    suspend fun setNotificationShowSessionTraffic(enabled: Boolean) = store.edit { prefs ->
        prefs[NOTIFICATION_SHOW_SESSION_TRAFFIC] = enabled
    }
    suspend fun setNotificationShowPinnedInterface(enabled: Boolean) = store.edit { prefs ->
        prefs[NOTIFICATION_SHOW_PINNED_INTERFACE] = enabled
    }
    suspend fun setNotificationFieldOrder(fields: List<NotificationField>) = store.edit { prefs ->
        val order = (fields + NotificationSettings.DEFAULT_FIELD_ORDER).distinct().toMutableList()
        if (NotificationField.PinnedInterface !in fields) {
            val previousIndex = decodeNotificationFieldOrder(prefs[NOTIFICATION_FIELD_ORDER])
                .indexOf(NotificationField.PinnedInterface)
            order.remove(NotificationField.PinnedInterface)
            order.add(previousIndex, NotificationField.PinnedInterface)
        }
        prefs[NOTIFICATION_FIELD_ORDER] = encodeNotificationFieldOrder(order)
    }
    suspend fun setSubscriptionSendHardwareId(enabled: Boolean) = store.edit { prefs ->
        prefs[SUBSCRIPTION_SEND_HWID] = enabled
    }
    suspend fun setAppUpdateChecksEnabled(enabled: Boolean) = store.edit { prefs ->
        prefs[APP_UPDATE_CHECKS_ENABLED] = enabled
    }

    suspend fun setAppUpdateInterval(interval: AppUpdateInterval) = store.edit { prefs ->
        prefs[APP_UPDATE_INTERVAL_HOURS] = interval.hours
        prefs.remove(APP_UPDATE_INTERVAL_SECONDS)
        prefs[APP_UPDATE_CHECKS_ENABLED] = true
    }
    suspend fun setAppUpdateIntervalSeconds(seconds: Int) {
        require(UpdateInterval.isValid(seconds))
        store.edit { prefs ->
            prefs[APP_UPDATE_INTERVAL_SECONDS] = seconds
            prefs[APP_UPDATE_INTERVAL_HOURS] = (seconds + 3599) / 3600
            prefs[APP_UPDATE_CHECKS_ENABLED] = true
        }
    }
    suspend fun setGeoDataUpdateIntervalSeconds(seconds: Int) {
        require(UpdateInterval.isValid(seconds, allowManual = true))
        store.edit { prefs ->
            prefs[GEO_DATA_UPDATE_INTERVAL_SECONDS] = seconds
            prefs[GEO_DATA_UPDATE_INTERVAL_HOURS] = (seconds + 3599) / 3600
        }
    }
    suspend fun setGeoipUpdateIntervalSeconds(seconds: Int) = setGeoAssetIntervalSeconds(GEOIP_UPDATE_INTERVAL_SECONDS, GEOIP_UPDATE_CHECKS_ENABLED, seconds)
    suspend fun setGeositeUpdateIntervalSeconds(seconds: Int) = setGeoAssetIntervalSeconds(GEOSITE_UPDATE_INTERVAL_SECONDS, GEOSITE_UPDATE_CHECKS_ENABLED, seconds)

    private suspend fun setGeoAssetIntervalSeconds(intervalKey: Preferences.Key<Int>, enabledKey: Preferences.Key<Boolean>, seconds: Int) {
        require(UpdateInterval.isValid(seconds))
        store.edit { prefs ->
            prefs[intervalKey] = seconds
            prefs[enabledKey] = true
        }
    }

    suspend fun setGeoipUpdateChecksEnabled(enabled: Boolean) = store.edit { it[GEOIP_UPDATE_CHECKS_ENABLED] = enabled }
    suspend fun setGeositeUpdateChecksEnabled(enabled: Boolean) = store.edit { it[GEOSITE_UPDATE_CHECKS_ENABLED] = enabled }

    suspend fun setDiagnosticsEnabled(enabled: Boolean) {
        if (!enabled) diagnosticsConsentMirror.setEnabled(false)
        store.edit { prefs ->
            prefs[DIAGNOSTICS_ENABLED] = enabled
        }
        if (enabled) diagnosticsConsentMirror.setEnabled(true)
    }
    suspend fun markDiagnosticsNoticeShown() = store.edit { prefs ->
        prefs[DIAGNOSTICS_NOTICE_SHOWN] = true
    }
    suspend fun setGeoipUrl(url: String) = store.edit { prefs ->
        prefs.remove(LEGACY_GEO_DATA_BASE_URL)
        val trimmedUrl = url.trim()
        if (trimmedUrl.isEmpty()) prefs.remove(GEOIP_URL) else prefs[GEOIP_URL] = trimmedUrl
    }
    suspend fun setGeositeUrl(url: String) = store.edit { prefs ->
        prefs.remove(LEGACY_GEO_DATA_BASE_URL)
        val trimmedUrl = url.trim()
        if (trimmedUrl.isEmpty()) prefs.remove(GEOSITE_URL) else prefs[GEOSITE_URL] = trimmedUrl
    }
    suspend fun setGeoDataUpdateIntervalHours(hours: Int) {
        require(GeoDataUpdateInterval.isValid(hours))
        store.edit { prefs ->
            prefs.remove(GEO_DATA_UPDATE_INTERVAL_SECONDS)
            prefs[GEO_DATA_UPDATE_INTERVAL_HOURS] = hours
        }
    }
    suspend fun setLatencyCheckUrl(url: String) = store.edit { prefs ->
        val trimmedUrl = url.trim()
        if (trimmedUrl.isEmpty()) prefs.remove(LATENCY_CHECK_URL) else prefs[LATENCY_CHECK_URL] = trimmedUrl
    }
    suspend fun setLatencyTestConcurrency(concurrency: Int) {
        require(LatencyTestConcurrency.isValid(concurrency))
        store.edit { prefs -> prefs[LATENCY_TEST_CONCURRENCY] = concurrency }
    }
    suspend fun setDefaultPingMethod(method: PingMethod) = store.edit { prefs ->
        prefs[DEFAULT_PING_METHOD] = method.value
    }
    suspend fun setSortOutboundsByLatency(enabled: Boolean) = store.edit { prefs ->
        prefs[SORT_OUTBOUNDS_BY_LATENCY] = enabled
    }
    suspend fun setShowBothLatencyResults(enabled: Boolean) = store.edit { prefs ->
        prefs[SHOW_BOTH_LATENCY_RESULTS] = enabled
    }
    suspend fun setRoutingRule(rule: RoutingRule) = store.edit { prefs ->
        val updatedRules = decodeRoutingRules(
            rulesEncoded = prefs[ROUTING_RULES],
            rulesVersion = prefs[ROUTING_RULES_VERSION],
            statesEncoded = prefs[ROUTING_RULE_STATES],
            deletedDefaultRuleIds = prefs[DELETED_DEFAULT_ROUTING_RULE_IDS].orEmpty(),
        ).map { existing ->
            if (existing.id == rule.id) rule else existing
        }
        prefs[ROUTING_RULES] = encodeRoutingRules(updatedRules)
        prefs[ROUTING_RULES_VERSION] = CURRENT_ROUTING_RULES_VERSION
        prefs[DELETED_DEFAULT_ROUTING_RULE_IDS] = deletedDefaultRuleIds(updatedRules)
        prefs.remove(ROUTING_RULE_STATES)
    }
    suspend fun setRoutingRules(rules: List<RoutingRule>) = store.edit { prefs ->
        prefs[ROUTING_RULES] = encodeRoutingRules(rules)
        prefs[ROUTING_RULES_VERSION] = CURRENT_ROUTING_RULES_VERSION
        prefs[DELETED_DEFAULT_ROUTING_RULE_IDS] = deletedDefaultRuleIds(rules)
        prefs.remove(ROUTING_RULE_STATES)
    }

    /** Appends [rule] unless its id is already saved, so a repeated save cannot store a duplicate. */
    suspend fun addRoutingRule(rule: RoutingRule) = store.edit { prefs ->
        val current = decodeRoutingRules(prefs[ROUTING_RULES], prefs[ROUTING_RULES_VERSION], prefs[ROUTING_RULE_STATES], prefs[DELETED_DEFAULT_ROUTING_RULE_IDS].orEmpty())
        if (current.any { it.id == rule.id }) return@edit
        val updatedRules = current + rule
        prefs[ROUTING_RULES] = encodeRoutingRules(updatedRules)
        prefs[ROUTING_RULES_VERSION] = CURRENT_ROUTING_RULES_VERSION
        prefs[DELETED_DEFAULT_ROUTING_RULE_IDS] = deletedDefaultRuleIds(updatedRules)
        prefs.remove(ROUTING_RULE_STATES)
    }

    suspend fun reorderRoutingRules(scope: RoutingRuleScope, ids: List<String>) = store.edit { prefs ->
        when (scope) {
            RoutingRuleScope.Custom -> {
                val current = decodeRoutingRules(prefs[ROUTING_RULES], prefs[ROUTING_RULES_VERSION], prefs[ROUTING_RULE_STATES], prefs[DELETED_DEFAULT_ROUTING_RULE_IDS].orEmpty())
                val ordered = current.reorderedBy(ids, RoutingRule::id)
                prefs[ROUTING_RULES] = encodeRoutingRules(ordered)
                prefs[ROUTING_RULES_VERSION] = CURRENT_ROUTING_RULES_VERSION
                prefs[DELETED_DEFAULT_ROUTING_RULE_IDS] = deletedDefaultRuleIds(ordered)
                prefs.remove(ROUTING_RULE_STATES)
            }

            RoutingRuleScope.Subscription -> {
                val current = decodeProviderRoutingRules(prefs[PROVIDER_ROUTING_RULES], prefs[PROVIDER_ROUTING_RULES_VERSION])
                prefs[PROVIDER_ROUTING_RULES] = encodeRoutingRules(current.reorderedBy(ids, RoutingRule::id))
                prefs[PROVIDER_ROUTING_RULES_VERSION] = CURRENT_ROUTING_RULES_VERSION
                prefs[ROUTING_POLICY_CONTROL] = RoutingPolicyControl.User.value
            }

            RoutingRuleScope.Profile -> Unit
        }
    }

    suspend fun setRoutingScopeOrder(scopes: List<RoutingRuleScope>) = store.edit { prefs ->
        prefs[ROUTING_SCOPE_ORDER] = RoutingRuleScope.normalize(scopes).joinToString(",") { it.value }
        prefs[ROUTING_POLICY_CONTROL] = RoutingPolicyControl.User.value
    }

    suspend fun setCustomRouting(routing: SubscriptionRouting) = store.edit { prefs ->
        val normalized = routing.normalized()
        prefs[ROUTING_RULES] = encodeRoutingRules(normalized.rules)
        prefs[ROUTING_RULES_VERSION] = CURRENT_ROUTING_RULES_VERSION
        prefs[DELETED_DEFAULT_ROUTING_RULE_IDS] = deletedDefaultRuleIds(normalized.rules)
        prefs.remove(ROUTING_RULE_STATES)
        prefs[ROUTING_DOMAIN_STRATEGY] = normalized.domainStrategy
        normalized.domainMatcher?.let { prefs[ROUTING_DOMAIN_MATCHER] = it }
            ?: prefs.remove(ROUTING_DOMAIN_MATCHER)
        normalized.fallbackOutboundTag?.let { prefs[ROUTING_FALLBACK_OUTBOUND] = it }
            ?: prefs.remove(ROUTING_FALLBACK_OUTBOUND)
    }

    suspend fun setSubscriptionRouting(routing: SubscriptionRouting?, subscriptionId: Long? = null) = store.edit { prefs ->
        prefs.writeSubscriptionRouting(routing, subscriptionId)
    }

    suspend fun resetSubscriptionRouting(routing: SubscriptionRouting, subscriptionId: Long, expectedSourceId: Long?): Boolean {
        var changed = false
        store.edit { prefs ->
            val current = prefs.readSubscriptionRouting()
            if (current.subscriptionId != expectedSourceId) return@edit
            if (current == SubscriptionRoutingState(subscriptionId, routing.normalized())) return@edit
            prefs.writeSubscriptionRouting(routing, subscriptionId)
            changed = true
        }
        return changed
    }

    private fun MutablePreferences.writeSubscriptionRouting(routing: SubscriptionRouting?, subscriptionId: Long?) {
        val prefs = this
        subscriptionId?.let { prefs[PROVIDER_ROUTING_SOURCE_ID] = it } ?: prefs.remove(PROVIDER_ROUTING_SOURCE_ID)
        val normalized = routing?.normalized()
        val rules = normalized?.rules.orEmpty()
        prefs[PROVIDER_ROUTING_RULES] = encodeRoutingRules(rules)
        prefs[PROVIDER_ROUTING_RULES_VERSION] = CURRENT_ROUTING_RULES_VERSION
        prefs[PROVIDER_ROUTING_DOMAIN_STRATEGY] =
            normalized?.domainStrategy ?: SubscriptionRouting.DEFAULT_DOMAIN_STRATEGY
        normalized?.domainMatcher?.let { prefs[PROVIDER_ROUTING_DOMAIN_MATCHER] = it }
            ?: prefs.remove(PROVIDER_ROUTING_DOMAIN_MATCHER)
        normalized?.fallbackOutboundTag?.let { prefs[PROVIDER_ROUTING_FALLBACK_OUTBOUND] = it }
            ?: prefs.remove(PROVIDER_ROUTING_FALLBACK_OUTBOUND)
    }

    /** Edits a subscription-wide rule and takes routing manual in the same write, so no refresh can undo it. */
    suspend fun setSubscriptionRoutingRule(rule: RoutingRule) = store.edit { prefs ->
        prefs[ROUTING_POLICY_CONTROL] = RoutingPolicyControl.User.value
        val updatedRules = decodeProviderRoutingRules(prefs[PROVIDER_ROUTING_RULES], prefs[PROVIDER_ROUTING_RULES_VERSION])
            .map { existing -> if (existing.id == rule.id) rule else existing }
        prefs[PROVIDER_ROUTING_RULES] = encodeRoutingRules(updatedRules)
        prefs[PROVIDER_ROUTING_RULES_VERSION] = CURRENT_ROUTING_RULES_VERSION
    }

    suspend fun getAllAsMap(): Map<String, String> {
        val prefs = store.data.first()
        return prefs.asMap().entries.associate { (key, value) -> key.name to value.toString() }
    }

    suspend fun restoreFromMap(map: Map<String, String>, sourceBackupVersion: Int? = null) {
        store.edit { prefs ->
            // Backups before version 5 did not carry diagnostics consent, which must never flip on import.
            val diagnosticsEnabled = prefs[DIAGNOSTICS_ENABLED]
            val diagnosticsNoticeShown = prefs[DIAGNOSTICS_NOTICE_SHOWN]
            prefs.clear()
            map[NETWORK_SERVER_POLICY_KEY]?.let { prefs[stringPreferencesKey(NETWORK_SERVER_POLICY_KEY)] = encodeNetworkServerPolicy(decodeNetworkServerPolicy(it)) }
            map[NETWORK_SERVER_HISTORY_KEY]?.let { prefs[stringPreferencesKey(NETWORK_SERVER_HISTORY_KEY)] = encodeNetworkServerHistory(decodeNetworkServerHistory(it)) }
            map["tun_name"]?.let { prefs[TUN_NAME] = it }
            map["dns_servers"]?.let { prefs[DNS_SERVERS] = it }
            map["domestic_dns_servers"]?.let { prefs[DOMESTIC_DNS_SERVERS] = it }
            map["prefer_profile_dns"]?.toBooleanStrictOrNull()?.let { prefs[PREFER_PROFILE_DNS] = it }
            map["sniffing_mode"]?.let { prefs[SNIFFING_MODE] = SniffingMode.fromValue(it).persistedValue }
            map["fakedns_ipv4_pool"]?.let { prefs[FAKEDNS_IPV4_POOL] = FakeDnsSettings.normalizeIpv4Pool(it) }
            map["fakedns_ipv6_pool"]?.let { prefs[FAKEDNS_IPV6_POOL] = FakeDnsSettings.normalizeIpv6Pool(it) }
            map["fwmark"]?.let { prefs[FWMARK] = it.toIntOrNull() ?: 255 }
            map["route_table"]?.let { prefs[ROUTE_TABLE] = it.toIntOrNull() ?: 100 }
            map["xray_buffer_size_kib"]
                ?.toIntOrNull()
                ?.let(XrayRuntimeSettings::normalizeXrayBufferSizeKiB)
                ?.let { prefs[XRAY_BUFFER_SIZE_KIB] = it }
            map["tun_mtu"]
                ?.toIntOrNull()
                ?.let(XrayRuntimeSettings::normalizeTunMtu)
                ?.let { prefs[TUN_MTU] = it }
            map["xray_gomaxprocs"]
                ?.toIntOrNull()
                ?.let(XrayRuntimeSettings::normalizeXrayGoMaxProcs)
                ?.let { prefs[XRAY_GOMAXPROCS] = it }
            map["xray_memory_restart_threshold_mib"]
                ?.toIntOrNull()
                ?.let(XrayRuntimeSettings::normalizeXrayMemoryRestartThresholdMiB)
                ?.let { prefs[XRAY_MEMORY_RESTART_THRESHOLD_MIB] = it }
            map["passive_health_monitoring_enabled"]
                ?.toBooleanStrictOrNull()
                ?.let { prefs[PASSIVE_HEALTH_MONITORING_ENABLED] = it }
            map["auto_connect"]?.let { prefs[AUTO_CONNECT] = it.toBooleanStrictOrNull() ?: false }
            map["bypass_lan"]?.toBooleanStrictOrNull()?.let { prefs[BYPASS_LAN] = it }
            map["bypass_captive_portal"]?.toBooleanStrictOrNull()?.let { prefs[BYPASS_CAPTIVE_PORTAL] = it }
            map["tunnel_tethered_clients"]
                ?.toBooleanStrictOrNull()
                ?.let { prefs[TUNNEL_TETHERED_CLIENTS] = it }
            map["device_tunnel"]?.toBooleanStrictOrNull()?.let { prefs[DEVICE_TUNNEL] = it }
            map["local_proxy_enabled"]?.toBooleanStrictOrNull()?.let { prefs[LOCAL_PROXY_ENABLED] = it }
            map["local_proxy_port"]
                ?.toIntOrNull()
                ?.takeIf(LocalProxySettings::isValidPort)
                ?.let { prefs[LOCAL_PROXY_PORT] = it }
            map["local_proxy_allow_lan"]?.toBooleanStrictOrNull()?.let { prefs[LOCAL_PROXY_ALLOW_LAN] = it }
            map["local_proxy_username"]?.takeIf(LocalProxySettings::isValidCredential)?.let { prefs[LOCAL_PROXY_USERNAME] = it }
            map["local_proxy_password"]?.takeIf(LocalProxySettings::isValidCredential)?.let { prefs[LOCAL_PROXY_PASSWORD] = it }
            // Clearing dropped the credentials, and a backup from before the proxy carries none.
            prefs.ensureLocalProxyCredentials()
            map["other_vpn_mode"]?.let { prefs[OTHER_VPN_MODE] = OtherVpnMode.fromValue(it).persistedValue }
            map["ipv6_mode"]?.let { prefs[IPV6_MODE] = Ipv6Mode.fromValue(it).persistedValue }
            map["allow_ipv6"]?.toBooleanStrictOrNull()?.let { prefs[LEGACY_ALLOW_IPV6] = it }
            map["last_server_id"]?.let { prefs[LAST_SERVER_ID] = it.toLongOrNull() ?: -1L }
            val showAdvancedOptions = map["show_advanced_options"]?.toBooleanStrictOrNull()
            if (map["xray_log_level"] != null || map["last_xray_log_level"] != null) {
                prefs[XRAY_LOG_LEVEL] = resolveXrayLogLevel(map["xray_log_level"], map["last_xray_log_level"]).value
                prefs.remove(LAST_XRAY_LOG_LEVEL)
            }
            map["default_outbound"]?.let { prefs[DEFAULT_OUTBOUND] = XrayOutbound.fromTag(it).tag }
            map["launcher_icon"]?.let { prefs[LAUNCHER_ICON] = LauncherIcon.fromValue(it).value }
            map["launcher_name"]?.let { prefs[LAUNCHER_NAME] = LauncherName.fromValue(it).value }
            map["show_title_bar_logo"]?.toBooleanStrictOrNull()?.let { prefs[SHOW_TITLE_BAR_LOGO] = it }
            map["floating_connect_button"]?.toBooleanStrictOrNull()?.let { prefs[FLOATING_CONNECT_BUTTON] = it }
            showAdvancedOptions?.let { prefs[SHOW_ADVANCED_OPTIONS] = it }
            map["app_specific_server_note_shown"]
                ?.toBooleanStrictOrNull()
                ?.let { prefs[APP_SPECIFIC_SERVER_NOTE_SHOWN] = it }
            map["routing_policy_control"]
                ?.let { prefs[ROUTING_POLICY_CONTROL] = RoutingPolicyControl.fromValue(it).value }
            map["use_root_service"]?.toBooleanStrictOrNull()?.let { prefs[USE_ROOT_SERVICE] = it }
            map["root_connection_backend"]?.let { value ->
                prefs[ROOT_CONNECTION_BACKEND] = RootConnectionBackend.fromValue(value).persistedValue
            }
            map["route_mxray_traffic_through_xray"]
                ?.toBooleanStrictOrNull()
                ?.let { prefs[ROUTE_MXRAY_TRAFFIC_THROUGH_XRAY] = it }
            (map["diagnostics_enabled"]?.toBooleanStrictOrNull() ?: diagnosticsEnabled)
                ?.let { prefs[DIAGNOSTICS_ENABLED] = it }
            (map["diagnostics_notice_shown"]?.toBooleanStrictOrNull() ?: diagnosticsNoticeShown)
                ?.let { prefs[DIAGNOSTICS_NOTICE_SHOWN] = it }
            map["notification_update_interval_ms"]
                ?.toIntOrNull()
                ?.coerceIn(NotificationSettings.MIN_UPDATE_INTERVAL_MS, NotificationSettings.MAX_UPDATE_INTERVAL_MS)
                ?.let { prefs[NOTIFICATION_UPDATE_INTERVAL_MS] = it }
            map["notification_style"]?.let { prefs[NOTIFICATION_STYLE] = NotificationStyle.fromValue(it).name }
            map["notification_show_traffic_speed"]
                ?.toBooleanStrictOrNull()
                ?.let { prefs[NOTIFICATION_SHOW_TRAFFIC_SPEED] = it }
            map["notification_show_ram_usage"]
                ?.toBooleanStrictOrNull()
                ?.let { prefs[NOTIFICATION_SHOW_RAM_USAGE] = it }
            map["notification_show_connection_count"]
                ?.toBooleanStrictOrNull()
                ?.let { prefs[NOTIFICATION_SHOW_CONNECTION_COUNT] = it }
            map["notification_show_ping"]
                ?.toBooleanStrictOrNull()
                ?.let { prefs[NOTIFICATION_SHOW_PING] = it }
            map["notification_show_session_traffic"]
                ?.toBooleanStrictOrNull()
                ?.let { prefs[NOTIFICATION_SHOW_SESSION_TRAFFIC] = it }
            map["notification_show_pinned_interface"]
                ?.toBooleanStrictOrNull()
                ?.let { prefs[NOTIFICATION_SHOW_PINNED_INTERFACE] = it }
            map["notification_field_order"]?.let { encoded ->
                prefs[NOTIFICATION_FIELD_ORDER] = encodeNotificationFieldOrder(decodeNotificationFieldOrder(encoded))
            }
            map["subscription_send_hwid"]?.toBooleanStrictOrNull()?.let { prefs[SUBSCRIPTION_SEND_HWID] = it }
            map["subscription_prefer_json"]?.toBooleanStrictOrNull()?.let { prefs[SUBSCRIPTION_PREFER_JSON] = it }
            map["app_update_checks_enabled"]?.toBooleanStrictOrNull()?.let { prefs[APP_UPDATE_CHECKS_ENABLED] = it }
            map["app_update_interval_hours"]?.toIntOrNull()?.let {
                prefs.remove(APP_UPDATE_INTERVAL_SECONDS)
                prefs[APP_UPDATE_INTERVAL_HOURS] = AppUpdateInterval.fromHours(it).hours
            }
            map["app_update_interval_seconds"]?.toIntOrNull()?.takeIf { UpdateInterval.isValid(it) }?.let { prefs[APP_UPDATE_INTERVAL_SECONDS] = it }
            map["geoip_url"]?.takeIf { it.isNotBlank() }?.let { prefs[GEOIP_URL] = it }
            map["geosite_url"]?.takeIf { it.isNotBlank() }?.let { prefs[GEOSITE_URL] = it }
            map["geo_data_update_interval_hours"]
                ?.toIntOrNull()
                ?.let(GeoDataUpdateInterval::normalize)
                ?.let {
                    prefs.remove(GEO_DATA_UPDATE_INTERVAL_SECONDS)
                    prefs[GEO_DATA_UPDATE_INTERVAL_HOURS] = it
                }
            map["geo_data_update_interval_seconds"]?.toIntOrNull()?.takeIf { UpdateInterval.isValid(it, allowManual = true) }?.let { prefs[GEO_DATA_UPDATE_INTERVAL_SECONDS] = it }
            map["geoip_update_interval_seconds"]?.toIntOrNull()?.takeIf { UpdateInterval.isValid(it) }?.let { prefs[GEOIP_UPDATE_INTERVAL_SECONDS] = it }
            map["geosite_update_interval_seconds"]?.toIntOrNull()?.takeIf { UpdateInterval.isValid(it) }?.let { prefs[GEOSITE_UPDATE_INTERVAL_SECONDS] = it }
            map["geoip_update_checks_enabled"]?.toBooleanStrictOrNull()?.let { prefs[GEOIP_UPDATE_CHECKS_ENABLED] = it }
            map["geosite_update_checks_enabled"]?.toBooleanStrictOrNull()?.let { prefs[GEOSITE_UPDATE_CHECKS_ENABLED] = it }
            map["latency_check_url"]?.takeIf { it.isNotBlank() }?.let { prefs[LATENCY_CHECK_URL] = it }
            map["latency_test_concurrency"]
                ?.toIntOrNull()
                ?.let(LatencyTestConcurrency::normalize)
                ?.let { prefs[LATENCY_TEST_CONCURRENCY] = it }
            map["default_ping_method"]?.let { prefs[DEFAULT_PING_METHOD] = PingMethod.fromValue(it).value }
            map["sort_outbounds_by_latency"]?.toBooleanStrictOrNull()?.let { prefs[SORT_OUTBOUNDS_BY_LATENCY] = it }
            map["show_both_latency_results"]
                ?.toBooleanStrictOrNull()
                ?.let { prefs[SHOW_BOTH_LATENCY_RESULTS] = it }
            map["routing_scope_order"]?.let { prefs[ROUTING_SCOPE_ORDER] = it }
            map["routing_rules"]?.takeIf { it.isNotBlank() }?.let { prefs[ROUTING_RULES] = it }
            map["routing_rules_version"]?.toIntOrNull()?.let { prefs[ROUTING_RULES_VERSION] = it }
            map["routing_rule_states"]?.takeIf { it.isNotBlank() }?.let { prefs[ROUTING_RULE_STATES] = it }
            map["routing_domain_strategy"]
                ?.let(SubscriptionRouting::normalizeDomainStrategy)
                ?.let { prefs[ROUTING_DOMAIN_STRATEGY] = it }
            map["routing_domain_matcher"]
                ?.let(SubscriptionRouting::normalizeDomainMatcher)
                ?.let { prefs[ROUTING_DOMAIN_MATCHER] = it }
            map["routing_fallback_outbound"]
                ?.let(SubscriptionRouting::normalizeFallbackOutboundTag)
                ?.let { prefs[ROUTING_FALLBACK_OUTBOUND] = it }
            map["provider_routing_rules"]?.takeIf { it.isNotBlank() }?.let { prefs[PROVIDER_ROUTING_RULES] = it }
            map["provider_routing_source_id"]?.toLongOrNull()?.let { prefs[PROVIDER_ROUTING_SOURCE_ID] = it }
            map["provider_routing_rules_version"]
                ?.toIntOrNull()
                ?.let { prefs[PROVIDER_ROUTING_RULES_VERSION] = it }
            map["provider_routing_domain_strategy"]
                ?.let(SubscriptionRouting::normalizeDomainStrategy)
                ?.let { prefs[PROVIDER_ROUTING_DOMAIN_STRATEGY] = it }
            map["provider_routing_domain_matcher"]
                ?.let(SubscriptionRouting::normalizeDomainMatcher)
                ?.let { prefs[PROVIDER_ROUTING_DOMAIN_MATCHER] = it }
            map["provider_routing_fallback_outbound"]
                ?.let(SubscriptionRouting::normalizeFallbackOutboundTag)
                ?.let { prefs[PROVIDER_ROUTING_FALLBACK_OUTBOUND] = it }
            map["deleted_default_routing_rule_ids"]
                ?.split(",")
                ?.map { it.trim().trim('[', ']') }
                ?.filter { it.isNotEmpty() }
                ?.toSet()
                ?.takeIf { it.isNotEmpty() }
                ?.let { prefs[DELETED_DEFAULT_ROUTING_RULE_IDS] = it }
            map["geo_data_base_url"]?.takeIf { it.isNotBlank() }?.let { legacyBaseUrl ->
                prefs[GEOIP_URL] = appendLegacyFileName(legacyBaseUrl, "geoip.dat")
                prefs[GEOSITE_URL] = appendLegacyFileName(legacyBaseUrl, "geosite.dat")
            }
            applySettingsDefaultChanges(
                preferences = prefs,
                sourceRevision = settingsDefaultsRevisionFromBackup(map, sourceBackupVersion),
            )
        }
    }

    private fun appendLegacyFileName(baseUrl: String, fileName: String): String = "${baseUrl.trim().trimEnd('/')}/$fileName"

    private fun decodeNotificationFieldOrder(encoded: String?): List<NotificationField> {
        val savedFields = encoded
            ?.split(',')
            ?.mapNotNull { value ->
                NotificationField.entries.firstOrNull { it.name == value.trim() }
            }
            .orEmpty()
        return (savedFields + NotificationSettings.DEFAULT_FIELD_ORDER).distinct()
    }

    private fun encodeNotificationFieldOrder(fields: List<NotificationField>): String = (fields + NotificationField.entries)
        .distinct()
        .joinToString(",") { it.name }

    private fun decodeRoutingRuleStates(encoded: String?): Map<String, Boolean> = runCatching {
        if (encoded.isNullOrBlank()) {
            emptyMap()
        } else {
            json.decodeFromString(kotlinx.serialization.builtins.MapSerializer(String.serializer(), Boolean.serializer()), encoded)
        }
    }.getOrDefault(emptyMap())

    private fun decodeRoutingRules(
        rulesEncoded: String?,
        rulesVersion: Int?,
        statesEncoded: String?,
        deletedDefaultRuleIds: Set<String>,
    ): List<RoutingRule> {
        val savedRules = runCatching {
            if (rulesEncoded.isNullOrBlank() || rulesVersion != CURRENT_ROUTING_RULES_VERSION) {
                null
            } else {
                json.decodeFromString(ListSerializer(RoutingRule.serializer()), rulesEncoded)
            }
        }.getOrNull()

        if (savedRules != null) {
            // Older releases could save a new rule twice, and the routing list crashes on repeated ids.
            return RoutingRuleCatalog.mergeWithDefaults(savedRules.distinctBy { it.id }, deletedDefaultRuleIds)
        }

        val stateOverrides = decodeRoutingRuleStates(statesEncoded)
        return defaultRoutingRules(stateOverrides, deletedDefaultRuleIds)
    }

    private fun encodeRoutingRules(rules: List<RoutingRule>): String = json.encodeToString(ListSerializer(RoutingRule.serializer()), rules)

    private fun decodeProviderRoutingRules(rulesEncoded: String?, rulesVersion: Int?): List<RoutingRule> = runCatching {
        if (rulesEncoded.isNullOrBlank() || rulesVersion != CURRENT_ROUTING_RULES_VERSION) {
            emptyList()
        } else {
            json.decodeFromString(ListSerializer(RoutingRule.serializer()), rulesEncoded)
        }
    }.getOrDefault(emptyList())

    private fun deletedDefaultRuleIds(rules: List<RoutingRule>): Set<String> {
        val presentRuleIds = rules.mapTo(mutableSetOf()) { it.id }
        return RoutingRuleCatalog.defaultIds().filterNotTo(mutableSetOf()) { it in presentRuleIds }
    }
}

/**
 * The Xray log level in effect, from the stored [current] value and [legacySaved], the level an
 * earlier version parked aside while it forced logging to `none` for as long as advanced options
 * were off. The parked level is the one the user actually picked, so it wins until a new choice
 * clears it; the level no longer depends on advanced options at all.
 */
internal fun resolveXrayLogLevel(current: String?, legacySaved: String?): XrayLogLevel = XrayLogLevel.fromValue(legacySaved ?: current)

internal fun defaultRoutingRules(
    stateOverrides: Map<String, Boolean>,
    deletedDefaultRuleIds: Set<String>,
): List<RoutingRule> = RoutingRuleCatalog.defaults()
    .filterNot { it.id in deletedDefaultRuleIds }
    .map { rule -> rule.copy(enabled = stateOverrides[rule.id] ?: rule.enabled) }
