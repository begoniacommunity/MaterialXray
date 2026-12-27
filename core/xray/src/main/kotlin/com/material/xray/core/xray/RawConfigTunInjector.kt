package com.material.xray.core.xray

import com.material.xray.core.model.FakeDnsSettings
import com.material.xray.core.model.NON_PROXY_OUTBOUND_PROTOCOLS
import com.material.xray.core.model.RoutingRule
import com.material.xray.core.model.SniffingMode
import com.material.xray.core.model.SubscriptionRouting
import com.material.xray.core.model.XrayLogLevel
import com.material.xray.core.model.XrayOutbound
import com.material.xray.core.model.XrayRuntimeSettings
import com.material.xray.core.model.toXrayRules
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal class RawConfigTunInjector(
    private val json: Json,
) {
    fun inject(
        rawJson: String,
        tunName: String,
        fwmark: Int,
        dnsServers: String,
        domesticDnsServers: String,
        preferProfileDns: Boolean = false,
        syntheticDnsAddress: String? = null,
        bootstrapDnsHosts: Map<String, List<String>> = emptyMap(),
        logLevel: XrayLogLevel,
        defaultOutbound: XrayOutbound,
        bypassLan: Boolean,
        allowIpv6: Boolean = false,
        routingRules: List<RoutingRule>,
        profileRoutingInsertIndex: Int = routingRules.size,
        routingDomainStrategy: String = SubscriptionRouting.DEFAULT_DOMAIN_STRATEGY,
        routingDomainMatcher: String? = null,
        appProxyRoutes: List<AppProxyRoute>,
        physicalInterface: String?,
        xrayApiEndpoint: XrayApiEndpoint = XrayApiEndpoint.UnixSocket(XRAY_API_SOCKET_NAME_PREFIX),
        xrayBufferSizeKiB: Int = XrayRuntimeSettings.DEFAULT_XRAY_BUFFER_SIZE_KIB,
        tunMtu: Int = XrayRuntimeSettings.DEFAULT_TUN_MTU,
        inbounds: List<XrayInbound>? = null,
        otherVpnDns: OtherVpnDns? = null,
        systemDnsServers: List<String> = emptyList(),
        sniffingMode: SniffingMode = SniffingMode.RouteOnly,
        fakeDnsIpv4Pool: String = FakeDnsSettings.DEFAULT_IPV4_POOL,
        fakeDnsIpv6Pool: String = FakeDnsSettings.DEFAULT_IPV6_POOL,
    ): String {
        val original = Json.parseToJsonElement(rawJson).jsonObject.toMutableMap()
        val profileDns = (original["dns"] as? JsonObject)?.takeIf { preferProfileDns }
            ?.withBootstrapDnsHosts(bootstrapDnsHosts)
        // The profile's own resolvers are left as written.
        val managedOtherVpnDns = otherVpnDns.takeIf { profileDns == null }
        val effectiveInbounds = inbounds ?: listOf(XrayInbound.Tun(tunName, TUN_INBOUND_TAG, tunMtu))
        val dnsProxyInbounds = effectiveInbounds.filterIsInstance<XrayInbound.DnsProxy>()
        val trafficInbounds = effectiveInbounds.filter { it !is XrayInbound.DnsProxy }
        val dataInboundTags = trafficInbounds.map { it.tag }
        val dnsProxyInboundTags = dnsProxyInbounds.map { it.tag }
        val hasTunnelInbound = trafficInbounds.any { it is XrayInbound.Tun || it is XrayInbound.Tproxy }
        val effectiveSniffingMode = when {
            sniffingMode != SniffingMode.FakeDns -> sniffingMode
            profileDns != null || !hasTunnelInbound -> SniffingMode.Override
            else -> SniffingMode.FakeDns
        }
        val fakeDnsEnabled = effectiveSniffingMode == SniffingMode.FakeDns
        original["inbounds"] = JsonArray(effectiveInbounds.map { it.toJson(effectiveSniffingMode) })

        val normalizedOutbounds = normalizeOutbounds(
            original["outbounds"] as? JsonArray,
            fwmark,
            physicalInterface,
            allowIpv6,
        )
        val proxyOutbound = normalizedOutbounds.proxy
        val proxyOutboundTag = requireNotNull(proxyOutbound["tag"]?.jsonPrimitive?.contentOrNull)
        val rawRouting = original["routing"] as? JsonObject
        val rawCatchAllTarget = rawRouting.defaultTcpRouteTarget()
        val defaultRouteTarget = rawCatchAllTarget
            ?: XrayRouteTarget.Outbound(proxyOutboundTag)
        val effectiveFallbackOutbound = rawCatchAllTarget.toFallbackOutbound(normalizedOutbounds.all, rawRouting) ?: defaultOutbound
        val proxyRouteTarget = if (defaultRouteTarget is XrayRouteTarget.Balancer && effectiveFallbackOutbound == XrayOutbound.Proxy) {
            defaultRouteTarget
        } else {
            XrayRouteTarget.Outbound(proxyOutboundTag)
        }

        val appProxyOutbounds = appProxyRoutes.filter { it.outboundTag != "proxy" }.map { route ->
            buildProxyOutbound(route.server, fwmark, physicalInterface, route.outboundTag, allowIpv6)
        }
        val managedOutboundTags = managedOutboundTags(appProxyRoutes)
        val unmanagedOutbounds = normalizedOutbounds.all.filterIndexed { index, outbound ->
            val tag = outbound["tag"]?.jsonPrimitive?.contentOrNull
            index != normalizedOutbounds.proxyIndex &&
                (tag == null || managedOutboundTags.none { managedTag -> managedTag.equals(tag, ignoreCase = true) })
        }

        original["outbounds"] = JsonArray(
            buildCoreOutbounds(
                defaultOutbound = defaultOutbound,
                proxyOutbound = proxyOutbound,
                directOutbound = buildDirectOutbound(fwmark, physicalInterface, allowIpv6),
                dnsOutbound = normalizedOutbounds.all.firstOrNull { outbound ->
                    profileDns != null &&
                        outbound["tag"]?.jsonPrimitive?.contentOrNull == "dns-out" &&
                        outbound["protocol"]?.jsonPrimitive?.contentOrNull == "dns"
                } ?: buildDnsOutbound(fwmark, physicalInterface, allowIpv6),
                blockOutbound = buildBlockOutbound(),
                appProxyOutbounds = appProxyOutbounds,
            ) + listOfNotNull(managedOtherVpnDns?.let { buildOtherVpnOutbound(it, allowIpv6) }) + unmanagedOutbounds,
        )
        original["log"] = buildLogConfig(logLevel)
        if (fakeDnsEnabled) {
            original["fakedns"] = buildFakeDns(fakeDnsIpv4Pool, fakeDnsIpv6Pool, allowIpv6)
        } else if (profileDns == null) {
            original.remove("fakedns")
        }
        original["dns"] = profileDns ?: buildDns(
            servers = dnsServers,
            domesticServers = domesticDnsServers,
            bootstrapHosts = bootstrapDnsHosts,
            routingRules = routingRules,
            bypassLan = bypassLan,
            allowIpv6 = allowIpv6,
            otherVpnDns = managedOtherVpnDns,
            systemDnsServers = systemDnsServers,
            fakeDnsEnabled = fakeDnsEnabled,
        )
        original["api"] = buildStatsApi(
            endpoint = xrayApiEndpoint,
            enableObservatory = original["observatory"] is JsonObject || original["burstObservatory"] is JsonObject,
        )
        original["stats"] = buildStatsConfig()
        original["policy"] = buildStatsPolicy(xrayBufferSizeKiB)
        original["routing"] = mergeRouting(
            generated = buildRouting(
                routingRules = routingRules,
                appProxyRoutes = appProxyRoutes.map { route ->
                    if (!route.applyRoutingRules && route.outboundTag == "proxy") {
                        route.copy(outboundTag = proxyOutboundTag)
                    } else {
                        route
                    }
                },
                bypassLan = bypassLan,
                dnsServers = dnsServers,
                domesticDnsServers = domesticDnsServers,
                syntheticDnsAddress = syntheticDnsAddress,
                domainStrategy = routingDomainStrategy,
                domainMatcher = routingDomainMatcher,
                defaultRouteTarget = defaultRouteTarget,
                proxyRouteTarget = proxyRouteTarget,
                fallbackOutbound = effectiveFallbackOutbound,
                allowIpv6 = allowIpv6,
                dataInboundTags = dataInboundTags,
                manageDns = profileDns == null,
                otherVpnDns = managedOtherVpnDns,
                systemDnsServers = systemDnsServers,
                fakeDnsEnabled = fakeDnsEnabled,
                fakeDnsIpv4Pool = fakeDnsIpv4Pool,
                fakeDnsIpv6Pool = fakeDnsIpv6Pool,
                dnsProxyInboundTags = dnsProxyInboundTags,
            ),
            raw = rawRouting,
            dataInboundTags = dataInboundTags,
            useProfileDns = profileDns != null,
            appProxyRoutes = appProxyRoutes,
            proxyOutboundTag = proxyOutboundTag,
            defaultRouteTarget = defaultRouteTarget,
            routingRules = routingRules,
            profileRoutingInsertIndex = profileRoutingInsertIndex,
            fakeDnsEnabled = fakeDnsEnabled,
        )

        return json.encodeToString(JsonObject.serializer(), JsonObject(original))
    }

    fun rawConfigDefaultOutbound(rawJson: String): XrayOutbound? = runCatching {
        val obj = json.parseToJsonElement(rawJson) as? JsonObject ?: return null
        val outbounds = (obj["outbounds"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        val routing = obj["routing"] as? JsonObject
        routing.defaultTcpRouteTarget().toFallbackOutbound(outbounds, routing)
    }.getOrNull()

    private fun mergeRouting(
        generated: JsonObject,
        raw: JsonObject?,
        dataInboundTags: List<String>,
        useProfileDns: Boolean,
        appProxyRoutes: List<AppProxyRoute>,
        proxyOutboundTag: String,
        defaultRouteTarget: XrayRouteTarget,
        routingRules: List<RoutingRule>,
        profileRoutingInsertIndex: Int,
        fakeDnsEnabled: Boolean,
    ): JsonObject {
        // Keep MX app rules from capturing the profile resolver's own requests. DNS interception
        // still feeds Xray's DNS outbound, including the synthetic resolver used by Android VPN.
        val generatedRules = (generated["rules"] as? JsonArray).orEmpty().map { rule ->
            if (!useProfileDns || "inboundTag" in rule.jsonObject) {
                rule
            } else {
                JsonObject(rule.jsonObject + ("inboundTag" to JsonArray(dataInboundTags.map(::JsonPrimitive))))
            }
        }
        val fallbackCount = appProxyRoutes.count { it.applyRoutingRules }
        val rawRules = (raw?.get("rules") as? JsonArray).orEmpty().flatMap { rawRule ->
            val original = rawRule as? JsonObject ?: return@flatMap listOf(rawRule to false)
            val isRoutineDefault = original.isRoutineDefaultRoute()
            val target = original.routeTarget()
            val targetsDefaultProxy = target == XrayRouteTarget.Outbound(proxyOutboundTag) ||
                (defaultRouteTarget is XrayRouteTarget.Balancer && target == defaultRouteTarget)
            val scoped = if (!isRoutineDefault && targetsDefaultProxy) {
                appProxyRoutes.filter { it.applyRoutingRules && it.outboundTag != "proxy" }.mapNotNull { route ->
                    val matchesInbound = when (val inboundTags = original["inboundTag"]) {
                        null -> true
                        is JsonArray -> inboundTags.any { (it as? JsonPrimitive)?.contentOrNull == route.inboundTag }
                        is JsonPrimitive -> inboundTags.contentOrNull == route.inboundTag
                        else -> false
                    }
                    val matcher = route.trafficMatcher(dataInboundTags)
                    // A group told apart by source address cannot also honor the rule's own source.
                    if (!matchesInbound || ("source" in matcher && "source" in original)) {
                        return@mapNotNull null
                    }
                    JsonObject(
                        original.toMutableMap().apply {
                            remove("balancerTag")
                            putAll(matcher)
                            put("outboundTag", JsonPrimitive(route.outboundTag))
                        },
                    )
                }
            } else {
                emptyList()
            }
            (scoped + original).map { it to isRoutineDefault }
        }
        val scopedProxyCount = appProxyRoutes.count { it.applyRoutingRules && it.outboundTag != "proxy" }
        fun expandedCount(rules: List<RoutingRule>): Int = rules.filter { it.enabled }.sumOf { rule ->
            rule.toXrayRules().size * (1 + if (rule.outboundTag == "proxy") scopedProxyCount else 0)
        }
        val infrastructureCount = generatedRules.size - fallbackCount - expandedCount(routingRules)
        val insertIndex = infrastructureCount + expandedCount(routingRules.take(profileRoutingInsertIndex.coerceIn(0, routingRules.size)))
        val (fallbackRules, profileRules) = rawRules.partition { it.second }
        return JsonObject(
            generated.toMutableMap().apply {
                if (raw != null) putAll(raw)
                if (fakeDnsEnabled) {
                    val mergedStrategy = (get("domainStrategy") as? JsonPrimitive)?.contentOrNull
                        ?: SubscriptionRouting.DEFAULT_DOMAIN_STRATEGY
                    put(
                        "domainStrategy",
                        JsonPrimitive(effectiveRoutingDomainStrategy(mergedStrategy, fakeDnsEnabled = true)),
                    )
                }
                put("rules", JsonArray(generatedRules.take(insertIndex) + profileRules.map { it.first } + generatedRules.drop(insertIndex) + fallbackRules.map { it.first }))
            },
        )
    }

    private fun XrayRouteTarget?.toFallbackOutbound(
        outbounds: List<JsonObject>,
        routing: JsonObject?,
        visitedTags: Set<String> = emptySet(),
    ): XrayOutbound? = when (this) {
        null -> null
        is XrayRouteTarget.Outbound -> resolveOutboundCategory(tag, outbounds, routing, visitedTags)
        is XrayRouteTarget.Balancer -> resolveBalancerCategory(tag, outbounds, routing, visitedTags)
    }

    private fun resolveOutboundCategory(
        tag: String,
        outbounds: List<JsonObject>,
        routing: JsonObject?,
        visitedTags: Set<String>,
    ): XrayOutbound? {
        val tagKey = tag.lowercase()
        if (tagKey in visitedTags) return null
        val outbound = outbounds.firstOrNull { it["tag"]?.jsonPrimitive?.contentOrNull == tag }
            ?: outbounds.firstOrNull { it["tag"]?.jsonPrimitive?.contentOrNull.equals(tag, ignoreCase = true) }
        val protocol = outbound?.get("protocol")?.jsonPrimitive?.contentOrNull?.lowercase()
        return when (protocol) {
            "blackhole",
            "block",
            -> XrayOutbound.Block

            "freedom",
            "direct",
            -> {
                val dialerTag = outbound.dialerProxyTag()
                if (dialerTag != null) {
                    resolveOutboundCategory(dialerTag, outbounds, routing, visitedTags + tagKey) ?: XrayOutbound.Direct
                } else {
                    XrayOutbound.Direct
                }
            }

            "dns",
            "loopback",
            -> null

            null -> when {
                tag.equals("direct", ignoreCase = true) -> XrayOutbound.Direct
                tag.equals("block", ignoreCase = true) -> XrayOutbound.Block
                else -> XrayOutbound.Proxy
            }

            else -> XrayOutbound.Proxy
        }
    }

    private fun resolveBalancerCategory(
        balancerTag: String,
        outbounds: List<JsonObject>,
        routing: JsonObject?,
        visitedTags: Set<String>,
    ): XrayOutbound {
        val balancer = (routing?.get("balancers") as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?.firstOrNull { it["tag"]?.jsonPrimitive?.contentOrNull == balancerTag }
            ?: return XrayOutbound.Proxy
        val selectors = (balancer["selector"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotEmpty) }
            .orEmpty()
        val fallbackTag = (balancer["fallbackTag"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
        val matchedTags = outbounds.mapNotNull { outbound ->
            outbound["tag"]?.jsonPrimitive?.contentOrNull?.takeIf { tag ->
                selectors.any(tag::startsWith) || tag == fallbackTag
            }
        }
        val categories = matchedTags
            .mapNotNull { resolveOutboundCategory(it, outbounds, routing, visitedTags) }
            .distinct()
        return categories.singleOrNull() ?: XrayOutbound.Proxy
    }

    private fun JsonObject.dialerProxyTag(): String? = (get("streamSettings") as? JsonObject)
        ?.let { it["sockopt"] as? JsonObject }
        ?.let { it["dialerProxy"] as? JsonPrimitive }
        ?.contentOrNull
        ?.takeIf(String::isNotBlank)
        ?: (get("proxySettings") as? JsonObject)
            ?.let { it["tag"] as? JsonPrimitive }
            ?.contentOrNull
            ?.takeIf(String::isNotBlank)

    private fun normalizeOutbounds(
        outbounds: JsonArray?,
        fwmark: Int,
        physicalInterface: String?,
        allowIpv6: Boolean,
    ): NormalizedOutbounds {
        val existingOutbounds = outbounds?.mapNotNull { it as? JsonObject }.orEmpty()
        val proxyIndex = proxyCandidateIndex(existingOutbounds)
        if (proxyIndex < 0) error("Raw JSON config has no proxy outbound")

        val normalized = existingOutbounds.mapIndexed { index, rawOutbound ->
            val obj = migrateLegacyOutbound(rawOutbound).toMutableMap()
            val stream = (obj["streamSettings"] as? JsonObject)?.toMutableMap() ?: mutableMapOf()
            // A chained outbound dials through another one, so its chain survives the app's options
            // and must not bind directly to a physical network interface.
            val dialerProxy = (stream["sockopt"] as? JsonObject)?.get("dialerProxy")
            val sockopt = buildSockopt(fwmark, physicalInterface.takeIf { dialerProxy == null }, allowIpv6)
            stream["sockopt"] = if (dialerProxy == null) sockopt else JsonObject(sockopt + ("dialerProxy" to dialerProxy))
            obj["streamSettings"] = JsonObject(stream)
            if (index == proxyIndex && obj["tag"]?.jsonPrimitive?.contentOrNull.isNullOrBlank()) {
                obj["tag"] = JsonPrimitive("proxy")
            }
            JsonObject(obj)
        }
        return NormalizedOutbounds(normalized, proxyIndex)
    }

    private fun proxyCandidateIndex(outbounds: List<JsonObject>): Int {
        val canonicalIndex = outbounds.indexOfFirst { outbound ->
            outbound["tag"]?.jsonPrimitive?.contentOrNull.equals("proxy", ignoreCase = true)
        }
        if (canonicalIndex >= 0) return canonicalIndex

        return outbounds.indexOfFirst { outbound ->
            outbound["protocol"]?.jsonPrimitive?.contentOrNull?.lowercase() !in NON_PROXY_OUTBOUND_PROTOCOLS
        }
    }

    private fun managedOutboundTags(appProxyRoutes: List<AppProxyRoute>) = buildSet {
        add("proxy")
        add("direct")
        add("dns-out")
        add("block")
        add(OTHER_VPN_OUTBOUND_TAG)
        appProxyRoutes.filter { it.outboundTag != "proxy" }.forEach { add(it.outboundTag) }
    }

    private fun JsonObject?.defaultTcpRouteTarget(): XrayRouteTarget? = (this?.get("rules") as? JsonArray)
        ?.mapNotNull { it as? JsonObject }
        ?.firstNotNullOfOrNull { rule -> rule.takeIf { it.isCatchAllTcpRoute() }?.routeTarget() }

    private fun JsonObject.isCatchAllTcpRoute(): Boolean {
        if (keys.any { it !in ROUTINE_DEFAULT_ROUTE_FIELDS }) return false
        if ((get("enabled") as? JsonPrimitive)?.booleanOrNull == false) return false
        val type = (get("type") as? JsonPrimitive)?.contentOrNull
        if (type != null && type != "field") return false

        val networks = when (val network = get("network")) {
            null -> return true
            is JsonPrimitive -> network.contentOrNull?.split(',').orEmpty()
            is JsonArray -> network.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            else -> return false
        }
        return networks.any { it.trim().equals("tcp", ignoreCase = true) }
    }

    private fun JsonObject.isRoutineDefaultRoute(): Boolean {
        if (keys.any { it !in ROUTINE_DEFAULT_ROUTE_FIELDS }) return false
        if ((get("enabled") as? JsonPrimitive)?.booleanOrNull == false) return false
        val networks = when (val network = get("network")) {
            is JsonPrimitive -> network.contentOrNull?.split(',').orEmpty()
            is JsonArray -> network.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.flatMap { it.split(',') }
            else -> return false
        }.map { it.trim().lowercase() }.toSet()
        return networks == setOf("tcp", "udp") && routeTarget() != null
    }

    private fun JsonObject.routeTarget(): XrayRouteTarget? {
        val outboundTag = (get("outboundTag") as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
        val balancerTag = (get("balancerTag") as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
        return when {
            outboundTag != null && balancerTag == null -> XrayRouteTarget.Outbound(outboundTag)
            balancerTag != null && outboundTag == null -> XrayRouteTarget.Balancer(balancerTag)
            else -> null
        }
    }

    private companion object {
        val ROUTINE_DEFAULT_ROUTE_FIELDS = setOf(
            "type",
            "id",
            "name",
            "__name__",
            "ruleTag",
            "enabled",
            "outboundTag",
            "balancerTag",
            "network",
        )
    }

    private data class NormalizedOutbounds(
        val all: List<JsonObject>,
        val proxyIndex: Int,
    ) {
        val proxy: JsonObject
            get() = all[proxyIndex]
    }
}
