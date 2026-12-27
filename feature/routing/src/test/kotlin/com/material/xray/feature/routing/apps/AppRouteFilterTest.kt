package com.material.xray.feature.routing.apps

import com.material.xray.core.model.XrayOutbound
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AppRouteFilterTest {

    @Test
    fun `matches covers all route sections across proxy direct and block default outbounds`() {
        val defaultServerApp = app("DefaultServer", AppRouteKind.DEFAULT)
        val directApp = app("Direct", AppRouteKind.DIRECT)
        val bypassApp = app("Bypass", AppRouteKind.BYPASS)
        val inheritApp = app("Inherit", AppRouteKind.INHERIT)
        val serverApp = app("Server", AppRouteKind.SERVER)
        val alwaysDefaultApp = app("AlwaysDefault", AppRouteKind.DEFAULT, alwaysProxied = true)
        val alwaysServerApp = app("AlwaysServer", AppRouteKind.SERVER, alwaysProxied = true)
        val allApps = listOf(
            defaultServerApp,
            directApp,
            bypassApp,
            inheritApp,
            serverApp,
            alwaysDefaultApp,
            alwaysServerApp,
        )

        val expectedWithProxyDefault = mapOf(
            AppRouteFilter.All to allApps,
            AppRouteFilter.Proxied to listOf(defaultServerApp, inheritApp, serverApp, alwaysDefaultApp, alwaysServerApp),
            AppRouteFilter.NotProxied to listOf(directApp),
            AppRouteFilter.DefaultOutbound to listOf(inheritApp),
            AppRouteFilter.DefaultServer to listOf(defaultServerApp),
            AppRouteFilter.AlwaysProxied to listOf(alwaysDefaultApp, alwaysServerApp),
            AppRouteFilter.SpecificServer to listOf(serverApp),
            AppRouteFilter.BypassTun to listOf(bypassApp),
        )

        assertEquals(AppRouteFilter.entries.toSet(), expectedWithProxyDefault.keys)
        expectedWithProxyDefault.forEach { (filter, expected) ->
            assertEquals("Unexpected match for $filter (Proxy)", expected, allApps.filter { filter.matches(it, XrayOutbound.Proxy) })
        }

        assertEquals(
            listOf(defaultServerApp, serverApp, alwaysDefaultApp, alwaysServerApp),
            allApps.filter { AppRouteFilter.Proxied.matches(it, XrayOutbound.Direct) },
        )
        assertEquals(
            listOf(directApp, inheritApp),
            allApps.filter { AppRouteFilter.NotProxied.matches(it, XrayOutbound.Direct) },
        )
        assertEquals(
            listOf(defaultServerApp, serverApp, alwaysDefaultApp, alwaysServerApp),
            allApps.filter { AppRouteFilter.Proxied.matches(it, XrayOutbound.Block) },
        )
        assertEquals(
            listOf(directApp),
            allApps.filter { AppRouteFilter.NotProxied.matches(it, XrayOutbound.Block) },
        )
    }

    @Test
    fun `filterApps narrows apps before recentlyInstalled applies the five-item limit`() {
        val newerDefaultApps = (10L..14L).map { installTime ->
            app("Default$installTime", AppRouteKind.INHERIT, firstInstallTime = installTime)
        }
        val olderDirectApps = (1L..6L).map { installTime ->
            app("Direct$installTime", AppRouteKind.DIRECT, firstInstallTime = installTime)
        }
        val combined = newerDefaultApps + olderDirectApps

        assertEquals(
            listOf("Direct6", "Direct5", "Direct4", "Direct3", "Direct2"),
            combined.recentlyInstalledForFilter(AppRouteFilter.NotProxied).map { it.name },
        )
        assertEquals(
            combined,
            combined.filterApps(AppRouteFilter.All),
        )
    }

    @Test
    fun `buildAppRouteFilterChips omits default and unused extra chips when only default and direct exist`() {
        val listed = listOf(
            app("Browser", AppRouteKind.INHERIT),
            app("Messenger", AppRouteKind.INHERIT),
            app("Bank", AppRouteKind.DIRECT),
        )

        val chips = buildAppRouteFilterChips(
            listedApps = listed,
            countedApps = listed,
            selectedFilter = AppRouteFilter.All,
        )

        assertEquals(
            listOf(
                AppRouteFilterChip(AppRouteFilter.All, 3),
                AppRouteFilterChip(AppRouteFilter.Proxied, 2),
                AppRouteFilterChip(AppRouteFilter.NotProxied, 1),
            ),
            chips,
        )
    }

    @Test
    fun `buildAppRouteFilterChips supports whitelist setup with direct default outbound`() {
        val listed = listOf(
            app("Telegram", AppRouteKind.DEFAULT),
            app("YouTube", AppRouteKind.DEFAULT),
            app("Browser", AppRouteKind.INHERIT),
            app("Bank", AppRouteKind.INHERIT),
        )

        val chips = buildAppRouteFilterChips(
            listedApps = listed,
            countedApps = listed,
            selectedFilter = AppRouteFilter.All,
            defaultOutbound = XrayOutbound.Direct,
        )

        assertEquals(
            listOf(
                AppRouteFilterChip(AppRouteFilter.All, 4),
                AppRouteFilterChip(AppRouteFilter.Proxied, 2),
                AppRouteFilterChip(AppRouteFilter.NotProxied, 2),
            ),
            chips,
        )
    }

    @Test
    fun `buildAppRouteFilterChips emits all rootful chips in picker order with aggregated proxied count`() {
        val listed = listOf(
            app("Inherit1", AppRouteKind.INHERIT),
            app("Inherit2", AppRouteKind.INHERIT),
            app("DefaultServer", AppRouteKind.DEFAULT),
            app("AlwaysDefault", AppRouteKind.DEFAULT, alwaysProxied = true),
            app("AlwaysServer", AppRouteKind.SERVER, alwaysProxied = true),
            app("Server", AppRouteKind.SERVER),
            app("Direct", AppRouteKind.DIRECT),
            app("Bypass", AppRouteKind.BYPASS),
        )

        val chips = buildAppRouteFilterChips(
            listedApps = listed,
            countedApps = listed,
            selectedFilter = AppRouteFilter.All,
        )

        assertEquals(
            listOf(
                AppRouteFilterChip(AppRouteFilter.All, 8),
                AppRouteFilterChip(AppRouteFilter.Proxied, 6),
                AppRouteFilterChip(AppRouteFilter.NotProxied, 1),
                AppRouteFilterChip(AppRouteFilter.DefaultOutbound, 2),
                AppRouteFilterChip(AppRouteFilter.DefaultServer, 1),
                AppRouteFilterChip(AppRouteFilter.AlwaysProxied, 2),
                AppRouteFilterChip(AppRouteFilter.SpecificServer, 1),
                AppRouteFilterChip(AppRouteFilter.BypassTun, 1),
            ),
            chips,
        )
    }

    @Test
    fun `buildAppRouteFilterChips keeps chip visibility from listed apps while counting search matches`() {
        val listed = listOf(
            app("Chrome", AppRouteKind.INHERIT),
            app("Telegram", AppRouteKind.SERVER),
            app("Sber", AppRouteKind.DIRECT),
            app("VpnService", AppRouteKind.BYPASS),
        )
        val searchMatched = listOf(
            app("Chrome", AppRouteKind.INHERIT),
            app("Sber", AppRouteKind.DIRECT),
        )

        val chips = buildAppRouteFilterChips(
            listedApps = listed,
            countedApps = searchMatched,
            selectedFilter = AppRouteFilter.SpecificServer,
        )

        assertEquals(
            listOf(
                AppRouteFilterChip(AppRouteFilter.All, 2),
                AppRouteFilterChip(AppRouteFilter.Proxied, 1),
                AppRouteFilterChip(AppRouteFilter.NotProxied, 1),
                AppRouteFilterChip(AppRouteFilter.DefaultOutbound, 1),
                AppRouteFilterChip(AppRouteFilter.SpecificServer, 0),
                AppRouteFilterChip(AppRouteFilter.BypassTun, 0),
            ),
            chips,
        )
    }

    @Test
    fun `buildAppRouteFilterChips keeps selected chip visible even when its count becomes zero`() {
        val listed = listOf(
            app("Browser", AppRouteKind.INHERIT),
            app("Bank", AppRouteKind.DIRECT),
        )

        val withMissingServer = buildAppRouteFilterChips(
            listedApps = listed,
            countedApps = listed,
            selectedFilter = AppRouteFilter.SpecificServer,
        )
        assertEquals(
            listOf(
                AppRouteFilterChip(AppRouteFilter.All, 2),
                AppRouteFilterChip(AppRouteFilter.Proxied, 1),
                AppRouteFilterChip(AppRouteFilter.NotProxied, 1),
                AppRouteFilterChip(AppRouteFilter.SpecificServer, 0),
            ),
            withMissingServer,
        )

        val withDefaultSelected = buildAppRouteFilterChips(
            listedApps = listed,
            countedApps = listed,
            selectedFilter = AppRouteFilter.DefaultOutbound,
        )
        assertEquals(
            listOf(
                AppRouteFilterChip(AppRouteFilter.All, 2),
                AppRouteFilterChip(AppRouteFilter.Proxied, 1),
                AppRouteFilterChip(AppRouteFilter.NotProxied, 1),
                AppRouteFilterChip(AppRouteFilter.DefaultOutbound, 1),
            ),
            withDefaultSelected,
        )
    }

    @Test
    fun `buildAppRouteFilterChips returns empty when listed apps is empty`() {
        assertEquals(
            emptyList<AppRouteFilterChip>(),
            buildAppRouteFilterChips(
                listedApps = emptyList(),
                countedApps = emptyList(),
                selectedFilter = AppRouteFilter.Proxied,
            ),
        )
    }

    @Test
    fun `toggleAppRouteFilter toggles selected non-All filter back to All`() {
        assertEquals(
            AppRouteFilter.All,
            toggleAppRouteFilter(current = AppRouteFilter.Proxied, clicked = AppRouteFilter.Proxied),
        )
        assertEquals(
            AppRouteFilter.All,
            toggleAppRouteFilter(current = AppRouteFilter.All, clicked = AppRouteFilter.All),
        )
        assertEquals(
            AppRouteFilter.NotProxied,
            toggleAppRouteFilter(current = AppRouteFilter.Proxied, clicked = AppRouteFilter.NotProxied),
        )
        assertEquals(
            AppRouteFilter.All,
            toggleAppRouteFilter(current = AppRouteFilter.NotProxied, clicked = AppRouteFilter.All),
        )
    }

    @Test
    fun `resolveAppRouteFilter and selectAppRouteFilter reset rootful filters in rootless mode`() {
        val afterRootDisabled = resolveAppRouteFilter(
            selected = AppRouteFilter.SpecificServer,
            useRootService = false,
        )
        assertEquals(AppRouteFilter.All, afterRootDisabled)
        assertEquals(
            AppRouteFilter.All,
            resolveAppRouteFilter(selected = afterRootDisabled, useRootService = true),
        )
        assertEquals(
            AppRouteFilter.NotProxied,
            resolveAppRouteFilter(selected = AppRouteFilter.NotProxied, useRootService = false),
        )

        assertEquals(
            AppRouteFilter.All,
            selectAppRouteFilter(
                current = AppRouteFilter.All,
                clicked = AppRouteFilter.BypassTun,
                useRootService = false,
            ),
        )
        assertEquals(
            AppRouteFilter.BypassTun,
            selectAppRouteFilter(
                current = AppRouteFilter.All,
                clicked = AppRouteFilter.BypassTun,
                useRootService = true,
            ),
        )
        assertEquals(
            AppRouteFilter.Proxied,
            selectAppRouteFilter(
                current = AppRouteFilter.All,
                clicked = AppRouteFilter.Proxied,
                useRootService = false,
            ),
        )
    }

    @Test
    fun `AppRouteFilterController resets rootful filter permanently and updates state eagerly when root turns off`() = runTest {
        val useRootService = MutableStateFlow(true)
        val defaultOutbound = MutableStateFlow(XrayOutbound.Proxy)
        val rootfulListed = listOf(
            app("Chrome", AppRouteKind.INHERIT, firstInstallTime = 1L),
            app("Telegram", AppRouteKind.SERVER, firstInstallTime = 2L),
            app("Bank", AppRouteKind.DIRECT, firstInstallTime = 3L),
        )
        val rootlessListed = listOf(
            app("Chrome", AppRouteKind.INHERIT, firstInstallTime = 1L),
            app("Telegram", AppRouteKind.INHERIT, firstInstallTime = 2L),
            app("Bank", AppRouteKind.DIRECT, firstInstallTime = 3L),
        )
        val snapshots = MutableStateFlow(
            AppListSnapshot(listed = rootfulListed, searchMatched = rootfulListed),
        )
        val controller = AppRouteFilterController(
            scope = backgroundScope,
            useRootService = useRootService,
            defaultOutbound = defaultOutbound,
        )
        val filteredState = controller.observeFilteredState(
            snapshots = snapshots,
            dispatcher = StandardTestDispatcher(testScheduler),
        )
        runCurrent()

        controller.select(AppRouteFilter.SpecificServer)
        runCurrent()

        assertEquals(AppRouteFilter.SpecificServer, filteredState.value.routeFilter)
        assertEquals(listOf("Telegram"), filteredState.value.apps.map(AppItem::name))
        assertEquals(listOf("Telegram"), filteredState.value.recentApps.map(AppItem::name))

        // Simulate disabling root while no UI collector is attached to filteredState.
        useRootService.value = false
        snapshots.value = AppListSnapshot(listed = rootlessListed, searchMatched = rootlessListed)
        runCurrent()

        assertEquals(AppRouteFilter.All, filteredState.value.routeFilter)
        assertEquals(listOf("Chrome", "Telegram", "Bank"), filteredState.value.apps.map(AppItem::name))
        assertEquals(listOf("Bank", "Telegram", "Chrome"), filteredState.value.recentApps.map(AppItem::name))
        assertEquals(
            listOf(
                AppRouteFilterChip(AppRouteFilter.All, 3),
                AppRouteFilterChip(AppRouteFilter.Proxied, 2),
                AppRouteFilterChip(AppRouteFilter.NotProxied, 1),
            ),
            filteredState.value.routeFilterChips,
        )

        // Re-enabling root keeps All because the init collector cleared the rootful selection.
        useRootService.value = true
        snapshots.value = AppListSnapshot(listed = rootfulListed, searchMatched = rootfulListed)
        runCurrent()

        assertEquals(AppRouteFilter.All, filteredState.value.routeFilter)
        assertEquals(listOf("Chrome", "Telegram", "Bank"), filteredState.value.apps.map(AppItem::name))
    }

    @Test
    fun `AppRouteFilterController ignores rootful selection while root is off and keeps All when root returns`() = runTest {
        val useRootService = MutableStateFlow(false)
        val rootlessListed = listOf(
            app("Chrome", AppRouteKind.INHERIT, firstInstallTime = 1L),
            app("Bank", AppRouteKind.DIRECT, firstInstallTime = 2L),
        )
        val rootfulListed = listOf(
            app("Chrome", AppRouteKind.INHERIT, firstInstallTime = 1L),
            app("VpnService", AppRouteKind.BYPASS, firstInstallTime = 2L),
        )
        val snapshots = MutableStateFlow(
            AppListSnapshot(listed = rootlessListed, searchMatched = rootlessListed),
        )
        val controller = AppRouteFilterController(
            scope = backgroundScope,
            useRootService = useRootService,
        )
        val filteredState = controller.observeFilteredState(
            snapshots = snapshots,
            dispatcher = StandardTestDispatcher(testScheduler),
        )
        runCurrent()

        controller.select(AppRouteFilter.BypassTun)
        runCurrent()
        assertEquals(AppRouteFilter.All, filteredState.value.routeFilter)

        useRootService.value = true
        snapshots.value = AppListSnapshot(listed = rootfulListed, searchMatched = rootfulListed)
        runCurrent()

        assertEquals(AppRouteFilter.All, filteredState.value.routeFilter)
        assertEquals(listOf("Chrome", "VpnService"), filteredState.value.apps.map(AppItem::name))
    }

    private fun app(
        name: String,
        kind: AppRouteKind,
        alwaysProxied: Boolean = false,
        firstInstallTime: Long = 0L,
    ) = AppItem(
        appKey = "0:$name",
        packageName = "com.example.${name.lowercase()}",
        name = name,
        uid = 10_000,
        icon = null,
        systemApp = false,
        profileId = 0,
        workProfile = false,
        routeKey = kind.name,
        routeKind = kind,
        alwaysProxied = alwaysProxied,
        customRouted = kind != AppRouteKind.INHERIT || alwaysProxied,
        routeTitle = AppRouteText.Raw(name),
        routeDescription = AppRouteText.Raw(""),
        firstInstallTime = firstInstallTime,
    )
}
