package com.material.xray.feature.routing.apps

import com.material.xray.core.ui.R

internal enum class AppListSection(val titleResource: Int) {
    Proxy(R.string.apps_route_proxy_title),
    SpecificServer(R.string.apps_specific_server_section),
    Direct(R.string.apps_route_direct_title),
    Block(R.string.apps_route_block_title),
    DefaultOutbound(R.string.apps_filter_default),
}

internal data class AppListGroupKey(
    val section: AppListSection,
    val profileId: Int? = null,
    val workProfile: Boolean = false,
) {
    val itemKey: String
        get() = if (profileId != null) "section:$section:$profileId" else "section:$section"
}

internal val AppItem.listSection: AppListSection
    get() = when (routeKind) {
        AppRouteKind.DEFAULT -> AppListSection.Proxy
        AppRouteKind.SERVER, AppRouteKind.INHERIT_SERVER -> AppListSection.SpecificServer
        AppRouteKind.DIRECT -> AppListSection.Direct
        AppRouteKind.BLOCK -> AppListSection.Block
        AppRouteKind.INHERIT -> AppListSection.DefaultOutbound
    }

internal fun AppItem.listGroupKey(splitDefaultByProfile: Boolean): AppListGroupKey = if (splitDefaultByProfile && listSection == AppListSection.DefaultOutbound) {
    AppListGroupKey(section = listSection, profileId = profileId, workProfile = workProfile)
} else {
    AppListGroupKey(section = listSection)
}

internal val AppListComparator: Comparator<AppItem> = compareBy<AppItem> { it.listSection.ordinal }
    .thenBy { it.workProfile }
    .thenBy { it.profileId }
    .thenBy { it.name.lowercase() }
    .thenBy { it.packageName }

internal fun List<AppItem>.recentlyInstalled(): List<AppItem> = filter { it.firstInstallTime > 0 }
    .sortedWith(compareByDescending<AppItem> { it.firstInstallTime }.thenBy { it.name.lowercase() }.thenBy { it.appKey })
    .take(5)
