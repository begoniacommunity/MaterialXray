package com.material.xray.feature.routing.apps

import org.junit.Assert.assertEquals
import org.junit.Test

class AppListSectionTest {
    @Test
    fun `always proxied with a server stays in the always proxied group`() {
        assertEquals(AppListSection.AlwaysProxied, app("Server", AppRouteKind.SERVER, alwaysProxied = true).listSection)
        assertEquals(AppListSection.AlwaysProxied, app("Default", alwaysProxied = true).listSection)
        assertEquals(AppListSection.SpecificServer, app("Server", AppRouteKind.SERVER).listSection)
    }

    @Test
    fun `changed groups follow picker order with defaults last`() {
        val apps = listOf(
            app("Default"),
            app("Server", AppRouteKind.SERVER),
            app("Always", alwaysProxied = true),
            app("Bypass", AppRouteKind.BYPASS),
            app("Direct", AppRouteKind.DIRECT),
        )
        assertEquals(listOf("Direct", "Bypass", "Always", "Server", "Default"), apps.sortedBy { it.listSection.ordinal }.map { it.name })
    }

    @Test
    fun `recent apps use install time rather than route priority and exclude unknown dates`() {
        val apps = (1..7).map { app("App$it", firstInstallTime = it.toLong()) } + app("Unknown", AppRouteKind.DIRECT)
        assertEquals(listOf("App7", "App6", "App5", "App4", "App3"), apps.recentlyInstalled().map { it.name })
    }

    @Test
    fun `default section splits by profile with primary before work when work profile exists`() {
        val apps = listOf(
            app("Beta", profileId = 10, workProfile = true),
            app("Alpha", profileId = 10, workProfile = true),
            app("Zeta", profileId = 0, workProfile = false),
            app("Gamma", profileId = 0, workProfile = false),
        ).sortedWith(AppListComparator)

        assertEquals(listOf("Gamma", "Zeta", "Alpha", "Beta"), apps.map { it.name })
        val groups = apps.groupBy { it.listGroupKey(splitDefaultByProfile = true) }
        assertEquals(
            listOf(
                AppListGroupKey(AppListSection.Default, profileId = 0, workProfile = false),
                AppListGroupKey(AppListSection.Default, profileId = 10, workProfile = true),
            ),
            groups.keys.toList(),
        )
        assertEquals(
            listOf(AppListGroupKey(AppListSection.Default)),
            apps.groupBy { it.listGroupKey(splitDefaultByProfile = false) }.keys.toList(),
        )
    }

    @Test
    fun `shared route categories keep primary profile apps ahead of work profile apps`() {
        val apps = listOf(
            app("AlphaWork", AppRouteKind.DIRECT, profileId = 10, workProfile = true),
            app("ZetaPersonal", AppRouteKind.DIRECT, profileId = 0, workProfile = false),
            app("BetaWork", AppRouteKind.DIRECT, profileId = 10, workProfile = true),
            app("AlphaPersonal", AppRouteKind.DIRECT, profileId = 0, workProfile = false),
        ).sortedWith(AppListComparator)

        assertEquals(listOf("AlphaPersonal", "ZetaPersonal", "AlphaWork", "BetaWork"), apps.map { it.name })
        assertEquals(
            listOf(AppListGroupKey(AppListSection.NotProxied)),
            apps.groupBy { it.listGroupKey(splitDefaultByProfile = true) }.keys.toList(),
        )
    }

    private fun app(
        name: String,
        kind: AppRouteKind = AppRouteKind.DEFAULT,
        alwaysProxied: Boolean = false,
        firstInstallTime: Long = 0,
        profileId: Int = 0,
        workProfile: Boolean = false,
    ) = AppItem(
        appKey = "$profileId:$name",
        packageName = name,
        name = name,
        uid = profileId * 100000 + 10000,
        icon = null,
        systemApp = false,
        profileId = profileId,
        workProfile = workProfile,
        routeKey = kind.name,
        routeKind = kind,
        alwaysProxied = alwaysProxied,
        customRouted = kind != AppRouteKind.DEFAULT || alwaysProxied,
        routeTitle = AppRouteText.Raw("Route"),
        routeDescription = AppRouteText.Raw(""),
        firstInstallTime = firstInstallTime,
    )
}
