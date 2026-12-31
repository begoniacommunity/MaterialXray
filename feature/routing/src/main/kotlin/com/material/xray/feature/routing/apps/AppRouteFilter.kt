package com.material.xray.feature.routing.apps

import androidx.annotation.StringRes
import com.material.xray.core.model.XrayOutbound
import com.material.xray.core.ui.R
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

internal enum class AppRouteFilter(
    @param:StringRes val labelResource: Int,
    val rootfulOnly: Boolean = false,
) {
    All(R.string.apps_filter_all),
    Proxy(R.string.apps_route_proxy_title),
    Direct(R.string.apps_route_direct_title),
    Block(R.string.apps_route_block_title),
    DefaultOutbound(R.string.apps_filter_default),
    SpecificServer(R.string.apps_specific_server_section, rootfulOnly = true),
}

internal data class AppRouteFilterChip(
    val filter: AppRouteFilter,
    val count: Int,
)

internal data class AppListSnapshot(
    val listed: List<AppItem> = emptyList(),
    val searchMatched: List<AppItem> = emptyList(),
)

internal data class AppsFilteredListState(
    val routeFilter: AppRouteFilter = AppRouteFilter.All,
    val routeFilterChips: List<AppRouteFilterChip> = emptyList(),
    val recentApps: List<AppItem> = emptyList(),
    val apps: List<AppItem> = emptyList(),
)

internal class AppRouteFilterController(
    private val scope: CoroutineScope,
    useRootService: Flow<Boolean>,
    private val defaultOutbound: Flow<XrayOutbound> = flowOf(XrayOutbound.Proxy),
) {
    private val requestedFilter = MutableStateFlow(AppRouteFilter.All)

    val effectiveUseRootService: StateFlow<Boolean> = useRootService
        .stateIn(scope, SharingStarted.Eagerly, false)

    val routeFilter: StateFlow<AppRouteFilter> = combine(
        requestedFilter,
        effectiveUseRootService,
        defaultOutbound,
    ) { selected, rootAvailable, outbound ->
        resolveAppRouteFilter(selected = selected, useRootService = rootAvailable, defaultOutbound = outbound)
    }.stateIn(scope, SharingStarted.Eagerly, AppRouteFilter.All)

    init {
        scope.launch {
            combine(effectiveUseRootService, defaultOutbound, ::Pair).collect { (rootAvailable, outbound) ->
                requestedFilter.value = resolveAppRouteFilter(
                    selected = requestedFilter.value,
                    useRootService = rootAvailable,
                    defaultOutbound = outbound,
                )
            }
        }
    }

    fun select(filter: AppRouteFilter) {
        requestedFilter.value = selectAppRouteFilter(
            current = requestedFilter.value,
            clicked = filter,
            useRootService = effectiveUseRootService.value,
        )
    }

    fun observeFilteredState(
        snapshots: Flow<AppListSnapshot>,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
    ): StateFlow<AppsFilteredListState> = combine(
        snapshots,
        routeFilter,
        defaultOutbound,
    ) { snapshot, activeFilter, outbound ->
        AppsFilteredListState(
            routeFilter = activeFilter,
            routeFilterChips = buildAppRouteFilterChips(
                listedApps = snapshot.listed,
                countedApps = snapshot.searchMatched,
                selectedFilter = activeFilter,
                defaultOutbound = outbound,
            ),
            recentApps = snapshot.listed.recentlyInstalledForFilter(activeFilter, outbound),
            apps = snapshot.searchMatched.filterApps(activeFilter, outbound),
        )
    }.flowOn(dispatcher)
        .stateIn(scope, SharingStarted.Eagerly, AppsFilteredListState())
}

private fun AppRouteKind.isProxyRouted(defaultOutbound: XrayOutbound): Boolean = when (this) {
    AppRouteKind.DEFAULT,
    AppRouteKind.SERVER,
    -> true

    AppRouteKind.INHERIT,
    AppRouteKind.INHERIT_SERVER,
    -> defaultOutbound == XrayOutbound.Proxy

    AppRouteKind.DIRECT,
    AppRouteKind.BLOCK,
    -> false
}

private fun AppRouteKind.isDirectRouted(defaultOutbound: XrayOutbound): Boolean = when (this) {
    AppRouteKind.DIRECT -> true

    AppRouteKind.INHERIT,
    AppRouteKind.INHERIT_SERVER,
    -> defaultOutbound == XrayOutbound.Direct

    AppRouteKind.DEFAULT,
    AppRouteKind.SERVER,
    AppRouteKind.BLOCK,
    -> false
}

private fun AppRouteKind.isBlockRouted(defaultOutbound: XrayOutbound): Boolean = when (this) {
    AppRouteKind.BLOCK -> true

    AppRouteKind.INHERIT,
    AppRouteKind.INHERIT_SERVER,
    -> defaultOutbound == XrayOutbound.Block

    AppRouteKind.DEFAULT,
    AppRouteKind.SERVER,
    AppRouteKind.DIRECT,
    -> false
}

internal fun AppRouteFilter.matches(
    app: AppItem,
    defaultOutbound: XrayOutbound = XrayOutbound.Proxy,
): Boolean = when (this) {
    AppRouteFilter.All -> true
    AppRouteFilter.Proxy -> app.routeKind.isProxyRouted(defaultOutbound)
    AppRouteFilter.Direct -> app.routeKind.isDirectRouted(defaultOutbound)
    AppRouteFilter.Block -> app.routeKind.isBlockRouted(defaultOutbound)
    AppRouteFilter.DefaultOutbound -> app.listSection == AppListSection.DefaultOutbound
    AppRouteFilter.SpecificServer -> app.listSection == AppListSection.SpecificServer
}

internal fun List<AppItem>.filterApps(
    filter: AppRouteFilter,
    defaultOutbound: XrayOutbound = XrayOutbound.Proxy,
): List<AppItem> = if (filter == AppRouteFilter.All) {
    this
} else {
    filter { filter.matches(it, defaultOutbound) }
}

internal fun List<AppItem>.recentlyInstalledForFilter(
    filter: AppRouteFilter,
    defaultOutbound: XrayOutbound = XrayOutbound.Proxy,
): List<AppItem> = filterApps(filter, defaultOutbound).recentlyInstalled()

internal fun toggleAppRouteFilter(
    current: AppRouteFilter,
    clicked: AppRouteFilter,
): AppRouteFilter = if (clicked != AppRouteFilter.All && current == clicked) {
    AppRouteFilter.All
} else {
    clicked
}

internal fun resolveAppRouteFilter(
    selected: AppRouteFilter,
    useRootService: Boolean,
    defaultOutbound: XrayOutbound = XrayOutbound.Proxy,
): AppRouteFilter = when {
    selected.rootfulOnly && !useRootService -> AppRouteFilter.All
    selected == AppRouteFilter.Block && !useRootService && defaultOutbound != XrayOutbound.Block -> AppRouteFilter.All
    else -> selected
}

internal fun selectAppRouteFilter(
    current: AppRouteFilter,
    clicked: AppRouteFilter,
    useRootService: Boolean,
    defaultOutbound: XrayOutbound = XrayOutbound.Proxy,
): AppRouteFilter = resolveAppRouteFilter(
    selected = toggleAppRouteFilter(current = current, clicked = clicked),
    useRootService = useRootService,
    defaultOutbound = defaultOutbound,
)

internal fun buildAppRouteFilterChips(
    listedApps: List<AppItem>,
    countedApps: List<AppItem>,
    selectedFilter: AppRouteFilter,
    defaultOutbound: XrayOutbound = XrayOutbound.Proxy,
): List<AppRouteFilterChip> {
    if (listedApps.isEmpty()) return emptyList()

    val listedByKind = listedApps.groupingBy(AppItem::routeKind).eachCount()
    val countedByKind = if (countedApps === listedApps) {
        listedByKind
    } else {
        countedApps.groupingBy(AppItem::routeKind).eachCount()
    }
    val listedDefaultOutbound = listedByKind.countFor(AppRouteKind.INHERIT)
    val listedProxyCount = listedByKind.proxyCount(defaultOutbound)
    val listedDirectCount = listedByKind.directCount(defaultOutbound)
    val listedBlockCount = listedByKind.blockCount(defaultOutbound)
    val listedSpecificServerCount = listedByKind.specificServerCount()

    val defaultOutboundSubdivided = when (defaultOutbound) {
        XrayOutbound.Proxy -> listedProxyCount > listedDefaultOutbound
        XrayOutbound.Direct -> listedDirectCount > listedDefaultOutbound
        XrayOutbound.Block -> listedBlockCount > listedDefaultOutbound
    }

    return buildList {
        add(AppRouteFilterChip(AppRouteFilter.All, countedApps.size))
        add(AppRouteFilterChip(AppRouteFilter.Proxy, countedByKind.proxyCount(defaultOutbound)))
        add(AppRouteFilterChip(AppRouteFilter.Direct, countedByKind.directCount(defaultOutbound)))

        if (listedBlockCount > 0 || selectedFilter == AppRouteFilter.Block) {
            add(AppRouteFilterChip(AppRouteFilter.Block, countedByKind.blockCount(defaultOutbound)))
        }

        val showDefaultOutbound = (listedDefaultOutbound > 0 && defaultOutboundSubdivided) ||
            selectedFilter == AppRouteFilter.DefaultOutbound
        if (showDefaultOutbound) {
            add(AppRouteFilterChip(AppRouteFilter.DefaultOutbound, countedByKind.countFor(AppRouteKind.INHERIT)))
        }

        if (listedSpecificServerCount > 0 || selectedFilter == AppRouteFilter.SpecificServer) {
            add(AppRouteFilterChip(AppRouteFilter.SpecificServer, countedByKind.specificServerCount()))
        }
    }
}

private fun Map<AppRouteKind, Int>.proxyCount(defaultOutbound: XrayOutbound): Int = entries
    .sumOf { (kind, count) -> if (kind.isProxyRouted(defaultOutbound)) count else 0 }

private fun Map<AppRouteKind, Int>.directCount(defaultOutbound: XrayOutbound): Int = entries
    .sumOf { (kind, count) -> if (kind.isDirectRouted(defaultOutbound)) count else 0 }

private fun Map<AppRouteKind, Int>.blockCount(defaultOutbound: XrayOutbound): Int = entries
    .sumOf { (kind, count) -> if (kind.isBlockRouted(defaultOutbound)) count else 0 }

private fun Map<AppRouteKind, Int>.specificServerCount(): Int = countFor(AppRouteKind.SERVER) + countFor(AppRouteKind.INHERIT_SERVER)

private fun Map<AppRouteKind, Int>.countFor(kind: AppRouteKind): Int = this[kind] ?: 0
