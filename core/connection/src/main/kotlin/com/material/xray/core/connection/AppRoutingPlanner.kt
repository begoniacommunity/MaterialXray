package com.material.xray.core.connection

import com.material.xray.core.common.log.LogBuffer
import com.material.xray.core.common.log.LogSource
import com.material.xray.core.connection.routing.TunManager
import com.material.xray.core.data.app.AppInventorySource
import com.material.xray.core.data.repository.ServerRepository
import com.material.xray.core.database.dao.AppBypassDao
import com.material.xray.core.database.entity.AppRouteAssignment
import com.material.xray.core.database.entity.AppRouteMode
import com.material.xray.core.database.entity.routeAssignment
import com.material.xray.core.model.ServerConfig
import com.material.xray.core.model.appKey
import com.material.xray.core.model.isApplicationUid
import com.material.xray.core.model.profileIdForUid
import com.material.xray.core.xray.AppProxyRoute
import com.material.xray.core.xray.ServerAddressResolver

data class AppRoutingPlan(
    val directUids: Set<Int>,
    val blockedUids: Set<Int> = emptySet(),
    val proxyRoutes: List<AppProxyRoute>,
    val tunRoutes: List<TunManager.AppTunRoute>,
    val proxyServerIds: List<Long>,
    val routeProfileIds: Set<Int>,
)

interface RoutingPlanBuilder {
    suspend fun build(
        baseRouteTable: Int,
        includeProxyRoutes: Boolean,
        includeTunRoutes: Boolean = true,
        includeDefaultSelectedRoute: Boolean = true,
        defaultProxyServer: ServerConfig? = null,
        allowIpv6: Boolean = false,
    ): AppRoutingPlan
}

class AppRoutingPlanner(
    private val appBypassDao: AppBypassDao,
    private val serverRepository: ServerRepository,
    private val appInventory: AppInventorySource,
    private val serverAddressResolver: ServerAddressResolver,
    private val log: LogBuffer,
    private val bypassCaptivePortal: suspend () -> Boolean = { true },
) : RoutingPlanBuilder {
    override suspend fun build(
        baseRouteTable: Int,
        includeProxyRoutes: Boolean,
        includeTunRoutes: Boolean,
        includeDefaultSelectedRoute: Boolean,
        defaultProxyServer: ServerConfig?,
        allowIpv6: Boolean,
    ): AppRoutingPlan {
        val appSnapshot = appInventory.loadRoutingSnapshot()
        val assignments = appBypassDao.getAll()
        val installedAppsByKey = appSnapshot.apps.associateBy { it.appKey }
        val assignmentsWithUid = assignments.mapNotNull { assignment ->
            val currentUid = installedAppsByKey[appKey(assignment.profileId, assignment.packageName)]?.uid
            val uid = currentUid?.takeIf { it > 0 } ?: assignment.uid
            if (isApplicationUid(uid)) RoutedAppAssignment(assignment.routeAssignment(), uid) else null
        }
        val assignmentUids = assignmentsWithUid
            .map { it.uid }
            .toSet()
        val autoBypassUids = if (bypassCaptivePortal()) {
            appSnapshot.captivePortalLoginUids
                .asSequence()
                .filter { isApplicationUid(it) && it !in assignmentUids }
                .toSet()
        } else {
            emptySet()
        }
        val routeProfileIds = (appSnapshot.profileIds + (assignmentUids + autoBypassUids).map(::profileIdForUid)).ifEmpty { setOf(0) }

        val directUids = assignmentsWithUid.directUids() + autoBypassUids
        val blockedUids = assignmentsWithUid.blockedUids()

        if (!includeTunRoutes) {
            return emptyPlan(directUids, blockedUids, routeProfileIds)
        }

        val defaultProxyUids = assignmentsWithUid
            .filter { it.route.mode == AppRouteMode.DefaultSelected && !it.route.alwaysProxied }
            .map { it.uid }
            .filter { it > 0 }
            .toSet()
        val alwaysProxiedUids = assignmentsWithUid
            .filter { it.route.mode == AppRouteMode.DefaultSelected && it.route.alwaysProxied }
            .map { it.uid }
            .toSet()

        val proxyAssignments = assignmentsWithUid.proxyAssignments()

        if (defaultProxyUids.isEmpty() && alwaysProxiedUids.isEmpty() && proxyAssignments.isEmpty()) {
            return emptyPlan(directUids, blockedUids, routeProfileIds)
        }

        return buildProxyRoutingPlan(
            directUids = directUids,
            blockedUids = blockedUids,
            routeProfileIds = routeProfileIds,
            baseRouteTable = baseRouteTable,
            includeProxyRoutes = includeProxyRoutes,
            includeDefaultSelectedRoute = includeDefaultSelectedRoute,
            defaultProxyServer = defaultProxyServer,
            defaultProxyUids = defaultProxyUids,
            alwaysProxiedUids = alwaysProxiedUids,
            proxyAssignments = proxyAssignments,
            allowIpv6 = allowIpv6,
        )
    }

    private suspend fun buildProxyRoutingPlan(
        directUids: Set<Int>,
        blockedUids: Set<Int>,
        routeProfileIds: Set<Int>,
        baseRouteTable: Int,
        includeProxyRoutes: Boolean,
        includeDefaultSelectedRoute: Boolean,
        defaultProxyServer: ServerConfig?,
        defaultProxyUids: Set<Int>,
        alwaysProxiedUids: Set<Int>,
        proxyAssignments: Map<ServerProxyRouteKey, List<RoutedAppAssignment>>,
        allowIpv6: Boolean,
    ): AppRoutingPlan {
        val routeBuilder = AppProxyRouteBuilder(baseRouteTable)

        if (includeDefaultSelectedRoute && defaultProxyUids.isNotEmpty()) {
            addDefaultProxyRoute(routeBuilder, defaultProxyUids, includeProxyRoutes, defaultProxyServer)
        }
        if (alwaysProxiedUids.isNotEmpty()) {
            addAlwaysProxiedRoute(routeBuilder, alwaysProxiedUids, includeProxyRoutes, defaultProxyServer)
        }

        var routeCapReached = false
        for ((serverRoute, assignments) in proxyAssignments) {
            if (routeBuilder.tunRouteCount >= MAX_APP_PROXY_ROUTES) {
                routeCapReached = true
                break
            }
            addServerProxyRoute(routeBuilder, serverRoute, assignments, includeProxyRoutes, allowIpv6)
        }
        if (routeCapReached) {
            log.append(
                LogSource.APP,
                "Only the first $MAX_APP_PROXY_ROUTES app proxy server groups can be active at once; extra groups are ignored",
            )
        }

        return AppRoutingPlan(
            directUids = directUids,
            blockedUids = blockedUids,
            proxyRoutes = routeBuilder.proxyRoutes,
            tunRoutes = routeBuilder.tunRoutes,
            proxyServerIds = routeBuilder.proxyServerIds,
            routeProfileIds = routeProfileIds,
        )
    }

    private fun addDefaultProxyRoute(
        routeBuilder: AppProxyRouteBuilder,
        defaultProxyUids: Set<Int>,
        includeProxyRoutes: Boolean,
        defaultProxyServer: ServerConfig?,
    ) {
        val routeIndex = routeBuilder.addTunRoute(DEFAULT_SELECTED_CONFIG_ROUTE_ID, defaultProxyUids)
        if (!includeProxyRoutes) return

        val activeServer = defaultProxyServer
        if (activeServer == null) {
            log.append(LogSource.APP, "Skipping default selected config app route: active server is not ready")
            routeBuilder.removeLastTunRoute()
            return
        }

        routeBuilder.proxyRoutes += AppProxyRoute(
            inboundTag = DEFAULT_SELECTED_CONFIG_INBOUND_TAG,
            routeIndex = routeIndex,
            outboundTag = DEFAULT_SELECTED_CONFIG_OUTBOUND_TAG,
            server = activeServer,
            applyRoutingRules = true,
        )
    }

    private fun addAlwaysProxiedRoute(
        routeBuilder: AppProxyRouteBuilder,
        uids: Set<Int>,
        includeProxyRoutes: Boolean,
        defaultProxyServer: ServerConfig?,
    ) {
        val routeIndex = routeBuilder.addTunRoute(ALWAYS_PROXIED_ROUTE_ID, uids)
        if (!includeProxyRoutes) return
        val activeServer = defaultProxyServer
        if (activeServer == null) {
            log.append(LogSource.APP, "Skipping always proxied app route: active server is not ready")
            routeBuilder.removeLastTunRoute()
            return
        }
        routeBuilder.proxyRoutes += AppProxyRoute(
            inboundTag = ALWAYS_PROXIED_INBOUND_TAG,
            routeIndex = routeIndex,
            outboundTag = DEFAULT_SELECTED_CONFIG_OUTBOUND_TAG,
            server = activeServer,
        )
    }

    private suspend fun addServerProxyRoute(
        routeBuilder: AppProxyRouteBuilder,
        key: ServerProxyRouteKey,
        assignments: List<RoutedAppAssignment>,
        includeProxyRoutes: Boolean,
        allowIpv6: Boolean,
    ) {
        val serverId = key.serverId
        val uids = assignments.map { it.uid }.filter { it > 0 }.toSet()
        if (uids.isEmpty()) return
        val routeKey = when {
            key.alwaysProxied -> -serverId
            key.inheritDefaultFallback -> DEFAULT_OUTBOUND_SERVER_ROUTE_OFFSET + serverId
            else -> serverId
        }
        val routeIndex = routeBuilder.addTunRoute(routeKey, uids)

        if (!includeProxyRoutes) return

        val serverEntity = serverRepository.getById(serverId)
        if (serverEntity == null) {
            log.append(LogSource.APP, "Skipping app route for missing server id=$serverId")
            routeBuilder.removeLastTunRoute()
            return
        }

        val parsedServerResult = runCatching { serverRepository.parseConfig(serverEntity) }
        if (parsedServerResult.isFailure) {
            log.append(
                LogSource.APP,
                "Skipping app route for ${serverEntity.name}: ${parsedServerResult.exceptionOrNull()?.message}",
            )
            routeBuilder.removeLastTunRoute()
            return
        }

        routeBuilder.proxyRoutes += buildServerProxyRoute(
            key = key,
            routeIndex = routeIndex,
            parsedServer = parsedServerResult.getOrThrow(),
            allowIpv6 = allowIpv6,
        )
    }

    private suspend fun buildServerProxyRoute(
        key: ServerProxyRouteKey,
        routeIndex: Int,
        parsedServer: ServerConfig,
        allowIpv6: Boolean,
    ): AppProxyRoute {
        val resolvedServer = serverAddressResolver.resolve(parsedServer, allowIpv6)
        if (resolvedServer.attempted && resolvedServer.selectedAddress == null) {
            val unresolvedHost = resolvedServer.unresolvedHosts.firstOrNull() ?: parsedServer.address
            error("Could not resolve $unresolvedHost for app route ${parsedServer.name}")
        }
        val routedServer = resolvedServer.server
        val serverId = key.serverId

        val inboundTag = when {
            key.alwaysProxied -> "app-in-forced-$serverId"
            key.inheritDefaultFallback -> "app-in-default-$serverId"
            else -> "app-in-$serverId"
        }
        val outboundTag = when {
            key.alwaysProxied -> "app-proxy-forced-$serverId"
            key.inheritDefaultFallback -> "app-proxy-default-$serverId"
            else -> "app-proxy-$serverId"
        }

        return AppProxyRoute(
            inboundTag = inboundTag,
            routeIndex = routeIndex,
            outboundTag = outboundTag,
            server = routedServer,
            applyRoutingRules = !key.alwaysProxied,
            inheritDefaultFallback = key.inheritDefaultFallback && !key.alwaysProxied,
        )
    }

    private fun emptyPlan(
        directUids: Set<Int>,
        blockedUids: Set<Int>,
        routeProfileIds: Set<Int>,
    ): AppRoutingPlan = AppRoutingPlan(
        directUids = directUids,
        blockedUids = blockedUids,
        proxyRoutes = emptyList(),
        tunRoutes = emptyList(),
        proxyServerIds = emptyList(),
        routeProfileIds = routeProfileIds,
    )

    private fun List<RoutedAppAssignment>.directUids(): Set<Int> = filter {
        it.route.mode == AppRouteMode.Direct || it.route.mode == AppRouteMode.Bypass
    }
        .map { it.uid }
        .filter { it > 0 }
        .toSet()

    private fun List<RoutedAppAssignment>.blockedUids(): Set<Int> = filter {
        it.route.mode == AppRouteMode.Block
    }
        .map { it.uid }
        .filter { it > 0 }
        .toSet()

    private fun List<RoutedAppAssignment>.proxyAssignments(): Map<ServerProxyRouteKey, List<RoutedAppAssignment>> = filter {
        it.uid > 0 &&
            it.route.serverId != null &&
            (it.route.mode == AppRouteMode.Server || it.route.mode == AppRouteMode.DefaultOutbound)
    }
        .groupBy { assignment ->
            val inheritDefault = assignment.route.mode == AppRouteMode.DefaultOutbound
            ServerProxyRouteKey(
                serverId = requireNotNull(assignment.route.serverId),
                alwaysProxied = !inheritDefault && assignment.route.alwaysProxied,
                inheritDefaultFallback = inheritDefault,
            )
        }
        .toSortedMap(
            compareBy<ServerProxyRouteKey> { it.serverId }
                .thenBy { it.inheritDefaultFallback }
                .thenBy { it.alwaysProxied },
        )

    private class AppProxyRouteBuilder(
        private val baseRouteTable: Int,
    ) {
        val proxyRoutes = mutableListOf<AppProxyRoute>()
        val tunRoutes = mutableListOf<TunManager.AppTunRoute>()
        val proxyServerIds = mutableListOf<Long>()

        val tunRouteCount: Int get() = tunRoutes.size

        fun removeLastTunRoute() {
            proxyServerIds.removeLastItem()
            tunRoutes.removeLastItem()
        }

        fun addTunRoute(routeKey: Long, uids: Set<Int>): Int {
            val routeIndex = tunRoutes.size + 1
            proxyServerIds += routeKey
            tunRoutes += TunManager.AppTunRoute(
                index = routeIndex,
                routeTable = TunManager.appRouteTable(baseRouteTable, routeIndex),
                uids = uids,
            )
            return routeIndex
        }

        private fun <T> MutableList<T>.removeLastItem() {
            if (isNotEmpty()) removeAt(lastIndex)
        }
    }

    private data class RoutedAppAssignment(
        val route: AppRouteAssignment,
        val uid: Int,
    )

    private data class ServerProxyRouteKey(
        val serverId: Long,
        val alwaysProxied: Boolean,
        val inheritDefaultFallback: Boolean,
    )

    companion object {
        private const val MAX_APP_PROXY_ROUTES = 64
        private const val DEFAULT_SELECTED_CONFIG_ROUTE_ID = Long.MIN_VALUE
        private const val ALWAYS_PROXIED_ROUTE_ID = Long.MIN_VALUE + 1
        internal const val DEFAULT_OUTBOUND_SERVER_ROUTE_OFFSET = 1L shl 61
        private const val DEFAULT_SELECTED_CONFIG_INBOUND_TAG = "app-in-default-selected"
        private const val ALWAYS_PROXIED_INBOUND_TAG = "app-in-always-proxied"
        private const val DEFAULT_SELECTED_CONFIG_OUTBOUND_TAG = "proxy"
    }
}
