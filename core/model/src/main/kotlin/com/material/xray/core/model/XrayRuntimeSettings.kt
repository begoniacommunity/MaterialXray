package com.material.xray.core.model

data class XrayRuntimeSettings(
    val tunName: String,
    val fwmark: Int,
    val routeTable: Int,
    val useRootService: Boolean,
    val rootConnectionBackend: RootConnectionBackend = RootConnectionBackend.default,
    val dnsServers: String,
    val domesticDnsServers: String,
    val preferProfileDns: Boolean = false,
    val sniffingMode: SniffingMode = SniffingMode.default,
    val fakeDnsIpv4Pool: String = FakeDnsSettings.DEFAULT_IPV4_POOL,
    val fakeDnsIpv6Pool: String = FakeDnsSettings.DEFAULT_IPV6_POOL,
    val logLevel: XrayLogLevel,
    val defaultOutbound: XrayOutbound,
    val bypassLan: Boolean,
    val bypassCaptivePortal: Boolean = true,
    val tunnelTetheredClients: Boolean = false,
    val otherVpnMode: OtherVpnMode = OtherVpnMode.default,
    val allowIpv6: Boolean,
    val routingRules: List<RoutingRule>,
    val profileRoutingInsertIndex: Int? = null,
    val xrayBufferSizeKiB: Int = DEFAULT_XRAY_BUFFER_SIZE_KIB,
    /** Passed to the core as GOMAXPROCS; 0 leaves it to Go, which uses every CPU core. */
    val xrayGoMaxProcs: Int = DEFAULT_XRAY_GOMAXPROCS,
    val tunMtu: Int = DEFAULT_TUN_MTU,
    val routingDomainStrategy: String = SubscriptionRouting.DEFAULT_DOMAIN_STRATEGY,
    val routingDomainMatcher: String? = null,
    val routingFallbackOutbound: XrayOutbound? = null,
    val routeMxrayTrafficThroughXray: Boolean = true,
    /** Whether the device's traffic goes through the core; off leaves only [localProxy] to start. */
    val deviceTunnel: Boolean = true,
    val localProxy: LocalProxySettings? = null,
) {
    /** Whether there is anything to start: the tunnel, the local proxy, or both. */
    val hasTrafficSource: Boolean
        get() = deviceTunnel || localProxy != null

    companion object {
        const val DEFAULT_XRAY_BUFFER_SIZE_KIB = 64
        const val MIN_XRAY_BUFFER_SIZE_KIB = 1
        const val MAX_XRAY_BUFFER_SIZE_KIB = 10_240
        const val DEFAULT_XRAY_GOMAXPROCS = 0
        const val MIN_XRAY_GOMAXPROCS = 0
        const val MAX_XRAY_GOMAXPROCS = 64
        const val DEFAULT_TUN_MTU = 1500
        const val MIN_TUN_MTU = 1280
        const val MAX_TUN_MTU = 1500
        const val DEFAULT_XRAY_MEMORY_RESTART_THRESHOLD_MIB = 200
        const val MIN_XRAY_MEMORY_RESTART_THRESHOLD_MIB = 64
        const val MAX_XRAY_MEMORY_RESTART_THRESHOLD_MIB = 32_768

        fun isValidXrayBufferSizeKiB(value: Int): Boolean = value in MIN_XRAY_BUFFER_SIZE_KIB..MAX_XRAY_BUFFER_SIZE_KIB

        fun normalizeXrayBufferSizeKiB(value: Int?): Int = value
            ?.takeIf(::isValidXrayBufferSizeKiB)
            ?: DEFAULT_XRAY_BUFFER_SIZE_KIB

        fun isValidXrayGoMaxProcs(value: Int): Boolean = value in MIN_XRAY_GOMAXPROCS..MAX_XRAY_GOMAXPROCS

        fun normalizeXrayGoMaxProcs(value: Int?): Int = value?.takeIf(::isValidXrayGoMaxProcs) ?: DEFAULT_XRAY_GOMAXPROCS

        fun isValidTunMtu(value: Int): Boolean = value in MIN_TUN_MTU..MAX_TUN_MTU

        fun normalizeTunMtu(value: Int?): Int = value?.takeIf(::isValidTunMtu) ?: DEFAULT_TUN_MTU

        fun isValidXrayMemoryRestartThresholdMiB(value: Int): Boolean = value in MIN_XRAY_MEMORY_RESTART_THRESHOLD_MIB..MAX_XRAY_MEMORY_RESTART_THRESHOLD_MIB

        fun normalizeXrayMemoryRestartThresholdMiB(value: Int?): Int = value
            ?.takeIf(::isValidXrayMemoryRestartThresholdMiB)
            ?: DEFAULT_XRAY_MEMORY_RESTART_THRESHOLD_MIB

        fun shouldRestartForMemory(residentMemoryMiB: Long?, thresholdMiB: Int): Boolean = residentMemoryMiB != null && residentMemoryMiB > thresholdMiB
    }
}
