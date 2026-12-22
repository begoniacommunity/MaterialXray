package com.material.xray.feature.routing.apps

import androidx.annotation.StringRes
import com.material.xray.core.ui.R
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

internal enum class AppRouteFilter(
    @param:StringRes val labelResource: Int,
    val rootfulOnly: Boolean = false,
) {
    All(R.string.apps_filter_all),
    Proxied(R.string.apps_filter_proxied),
    NotProxied(R.string.apps_route_not_proxied_title),
    DefaultServer(R.string.apps_filter_default_server, rootfulOnly = true),
    AlwaysProxied(R.string.apps_route_always_proxied_title, rootfulOnly = true),
    SpecificServer(R.string.apps_specific_server_section, rootfulOnly = true),
    BypassTun(R.string.apps_route_bypass_tun_title, rootfulOnly = true),
    DefaultOutbound(R.string.apps_route_default_outbound_title, rootfulOnly = true),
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
) {
    private val requestedFilter = MutableStateFlow(AppRouteFilter.All)

    val effectiveUseRootService: StateFlow<Boolean> = useRootService
        .stateIn(scope, SharingStarted.Eagerly, false)

    val routeFilter: StateFlow<AppRouteFilter> = combine(
        requestedFilter,
        effectiveUseRootService,
    ) { selected, rootAvailable ->
        resolveAppRouteFilter(selected = selected, useRootService = rootAvailable)
    }.stateIn(scope, SharingStarted.Eagerly, AppRouteFilter.All)

    init {
        scope.launch {
            effectiveUseRootService.collect { rootAvailable ->
                requestedFilter.value = resolveAppRouteFilter(
                    selected = requestedFilter.value,
                    useRootService = rootAvailable,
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
    ) { snapshot, activeFilter ->
        AppsFilteredListState(
            routeFilter = activeFilter,
            routeFilterChips = buildAppRouteFilterChips(
                listedApps = snapshot.listed,
                countedApps = snapshot.searchMatched,
                selectedFilter = activeFilter,
            ),
            recentApps = snapshot.listed.recentlyInstalledForFilter(activeFilter),
            apps = snapshot.searchMatched.filterApps(activeFilter),
        )
    }.flowOn(dispatcher)
        .stateIn(scope, SharingStarted.Eagerly, AppsFilteredListState())
}

private val optionalSectionFilters = listOf(
    AppRouteFilter.AlwaysProxied to AppListSection.AlwaysProxied,
    AppRouteFilter.SpecificServer to AppListSection.SpecificServer,
    AppRouteFilter.BypassTun to AppListSection.Bypass,
    AppRouteFilter.DefaultOutbound to AppListSection.DefaultOutbound,
)

private val AppListSection.isProxied: Boolean
    get() = this == AppListSection.Default ||
        this == AppListSection.AlwaysProxied ||
        this == AppListSection.SpecificServer

internal fun AppRouteFilter.matches(app: AppItem): Boolean = when (this) {
    AppRouteFilter.All -> true
    AppRouteFilter.Proxied -> app.listSection.isProxied
    AppRouteFilter.NotProxied -> app.listSection == AppListSection.NotProxied
    AppRouteFilter.DefaultServer -> app.listSection == AppListSection.Default
    AppRouteFilter.AlwaysProxied -> app.listSection == AppListSection.AlwaysProxied
    AppRouteFilter.SpecificServer -> app.listSection == AppListSection.SpecificServer
    AppRouteFilter.BypassTun -> app.listSection == AppListSection.Bypass
    AppRouteFilter.DefaultOutbound -> app.listSection == AppListSection.DefaultOutbound
}

internal fun List<AppItem>.filterApps(filter: AppRouteFilter): List<AppItem> = if (filter == AppRouteFilter.All) {
    this
} else {
    filter(filter::matches)
}

internal fun List<AppItem>.recentlyInstalledForFilter(filter: AppRouteFilter): List<AppItem> = filterApps(filter).recentlyInstalled()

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
): AppRouteFilter = if (selected.rootfulOnly && !useRootService) {
    AppRouteFilter.All
} else {
    selected
}

internal fun selectAppRouteFilter(
    current: AppRouteFilter,
    clicked: AppRouteFilter,
    useRootService: Boolean,
): AppRouteFilter = resolveAppRouteFilter(
    selected = toggleAppRouteFilter(current = current, clicked = clicked),
    useRootService = useRootService,
)

internal fun buildAppRouteFilterChips(
    listedApps: List<AppItem>,
    countedApps: List<AppItem>,
    selectedFilter: AppRouteFilter,
): List<AppRouteFilterChip> {
    if (listedApps.isEmpty()) return emptyList()

    val listedBySection = listedApps.groupingBy(AppItem::listSection).eachCount()
    val countedBySection = if (countedApps === listedApps) {
        listedBySection
    } else {
        countedApps.groupingBy(AppItem::listSection).eachCount()
    }
    val hasOtherProxiedRoutes = listedBySection.countFor(AppListSection.AlwaysProxied) > 0 ||
        listedBySection.countFor(AppListSection.SpecificServer) > 0
    val proxiedCount = countedBySection.countFor(AppListSection.Default) +
        countedBySection.countFor(AppListSection.AlwaysProxied) +
        countedBySection.countFor(AppListSection.SpecificServer)

    return buildList {
        add(AppRouteFilterChip(AppRouteFilter.All, countedApps.size))
        add(AppRouteFilterChip(AppRouteFilter.Proxied, proxiedCount))
        add(AppRouteFilterChip(AppRouteFilter.NotProxied, countedBySection.countFor(AppListSection.NotProxied)))

        val showDefaultServer = (listedBySection.countFor(AppListSection.Default) > 0 && hasOtherProxiedRoutes) ||
            selectedFilter == AppRouteFilter.DefaultServer
        if (showDefaultServer) {
            add(AppRouteFilterChip(AppRouteFilter.DefaultServer, countedBySection.countFor(AppListSection.Default)))
        }

        optionalSectionFilters.forEach { (filter, section) ->
            if (listedBySection.countFor(section) > 0 || selectedFilter == filter) {
                add(AppRouteFilterChip(filter, countedBySection.countFor(section)))
            }
        }
    }
}

private fun Map<AppListSection, Int>.countFor(section: AppListSection): Int = this[section] ?: 0
