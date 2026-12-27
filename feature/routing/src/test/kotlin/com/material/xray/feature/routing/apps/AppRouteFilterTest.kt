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
    fun `matches covers all route kinds across proxy direct and block default outbounds`() {
        val proxyApp = app("Proxy", AppRouteKind.DEFAULT)
        val directApp = app("Direct", AppRouteKind.DIRECT)
        val blockApp = app("Block", AppRouteKind.BLOCK)
        val inheritApp = app("Inherit", AppRouteKind.INHERIT)
        val inheritServerApp = app("InheritServer", AppRouteKind.INHERIT_SERVER)
        val serverApp = app("Server", AppRouteKind.SERVER)
        val alwaysProxyApp = app("AlwaysProxy", AppRouteKind.DEFAULT, alwaysProxied = true)
        val allApps = listOf(
            proxyApp,
            directApp,
            blockApp,
            inheritApp,
            inheritServerApp,
            serverApp,
            alwaysProxyApp,
        )

        val expectedWithProxyDefault = mapOf(
            AppRouteFilter.All to allApps,
            AppRouteFilter.Proxy to listOf(proxyApp, inheritApp, inheritServerApp, serverApp, alwaysProxyApp),
            AppRouteFilter.Direct to listOf(directApp),
            AppRouteFilter.Block to listOf(blockApp),
            AppRouteFilter.DefaultOutbound to listOf(inheritApp),
            AppRouteFilter.SpecificServer to listOf(inheritServerApp, serverApp),
        )

        assertEquals(AppRouteFilter.entries.toSet(), expectedWithProxyDefault.keys)
        expectedWithProxyDefault.forEach { (filter, expected) ->
            assertEquals("Unexpected match for $filter (Proxy)", expected, allApps.filter { filter.matches(it, XrayOutbound.Proxy) })
        }

        assertEquals(
            listOf(proxyApp, serverApp, alwaysProxyApp),
            allApps.filter { AppRouteFilter.Proxy.matches(it, XrayOutbound.Direct) },
        )
        assertEquals(
            listOf(directApp, inheritApp, inheritServerApp),
            allApps.filter { AppRouteFilter.Direct.matches(it, XrayOutbound.Direct) },
        )
        assertEquals(
            listOf(blockApp),
            allApps.filter { AppRouteFilter.Block.matches(it, XrayOutbound.Direct) },
        )

        assertEquals(
            listOf(proxyApp, serverApp, alwaysProxyApp),
            allApps.filter { AppRouteFilter.Proxy.matches(it, XrayOutbound.Block) },
        )
        assertEquals(
            listOf(directApp),
            allApps.filter { AppRouteFilter.Direct.matches(it, XrayOutbound.Block) },
        )
        assertEquals(
            listOf(blockApp, inheritApp, inheritServerApp),
            allApps.filter { AppRouteFilter.Block.matches(it, XrayOutbound.Block) },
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
            combined.recentlyInstalledForFilter(AppRouteFilter.Direct).map { it.name },
        )
        assertEquals(
            combined,
            combined.filterApps(AppRouteFilter.All),
        )
    }

    @Test
    fun `buildAppRouteFilterChips omits default block and extra chips when only default and direct exist`() {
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
                AppRouteFilterChip(AppRouteFilter.Proxy, 2),
                AppRouteFilterChip(AppRouteFilter.Direct, 1),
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
                AppRouteFilterChip(AppRouteFilter.Proxy, 2),
                AppRouteFilterChip(AppRouteFilter.Direct, 2),
            ),
            chips,
        )
    }

    @Test
    fun `buildAppRouteFilterChips emits all active chips in mode order`() {
        val listed = listOf(
            app("Inherit1", AppRouteKind.INHERIT),
            app("Inherit2", AppRouteKind.INHERIT),
            app("InheritServer", AppRouteKind.INHERIT_SERVER),
            app("ProxyDefault", AppRouteKind.DEFAULT),
            app("AlwaysServer", AppRouteKind.SERVER, alwaysProxied = true),
            app("Direct", AppRouteKind.DIRECT),
            app("Block", AppRouteKind.BLOCK),
        )

        val chips = buildAppRouteFilterChips(
            listedApps = listed,
            countedApps = listed,
            selectedFilter = AppRouteFilter.All,
        )

        assertEquals(
            listOf(
                AppRouteFilterChip(AppRouteFilter.All, 7),
                AppRouteFilterChip(AppRouteFilter.Proxy, 5),
                AppRouteFilterChip(AppRouteFilter.Direct, 1),
                AppRouteFilterChip(AppRouteFilter.Block, 1),
                AppRouteFilterChip(AppRouteFilter.DefaultOutbound, 2),
                AppRouteFilterChip(AppRouteFilter.SpecificServer, 2),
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
            app("Ads", AppRouteKind.BLOCK),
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
                AppRouteFilterChip(AppRouteFilter.Proxy, 1),
                AppRouteFilterChip(AppRouteFilter.Direct, 1),
                AppRouteFilterChip(AppRouteFilter.Block, 0),
                AppRouteFilterChip(AppRouteFilter.DefaultOutbound, 1),
                AppRouteFilterChip(AppRouteFilter.SpecificServer, 0),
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
                AppRouteFilterChip(AppRouteFilter.Proxy, 1),
                AppRouteFilterChip(AppRouteFilter.Direct, 1),
                AppRouteFilterChip(AppRouteFilter.SpecificServer, 0),
            ),
            withMissingServer,
        )

        val withBlockSelected = buildAppRouteFilterChips(
            listedApps = listed,
            countedApps = listed,
            selectedFilter = AppRouteFilter.Block,
        )
        assertEquals(
            listOf(
                AppRouteFilterChip(AppRouteFilter.All, 2),
                AppRouteFilterChip(AppRouteFilter.Proxy, 1),
                AppRouteFilterChip(AppRouteFilter.Direct, 1),
                AppRouteFilterChip(AppRouteFilter.Block, 0),
            ),
            withBlockSelected,
        )
    }

    @Test
    fun `buildAppRouteFilterChips returns empty when listed apps is empty`() {
        assertEquals(
            emptyList<AppRouteFilterChip>(),
            buildAppRouteFilterChips(
                listedApps = emptyList(),
                countedApps = emptyList(),
                selectedFilter = AppRouteFilter.Proxy,
            ),
        )
    }

    @Test
    fun `toggleAppRouteFilter toggles selected non-All filter back to All`() {
        assertEquals(
            AppRouteFilter.All,
            toggleAppRouteFilter(current = AppRouteFilter.Proxy, clicked = AppRouteFilter.Proxy),
        )
        assertEquals(
            AppRouteFilter.All,
            toggleAppRouteFilter(current = AppRouteFilter.All, clicked = AppRouteFilter.All),
        )
        assertEquals(
            AppRouteFilter.Direct,
            toggleAppRouteFilter(current = AppRouteFilter.Proxy, clicked = AppRouteFilter.Direct),
        )
        assertEquals(
            AppRouteFilter.All,
            toggleAppRouteFilter(current = AppRouteFilter.Direct, clicked = AppRouteFilter.All),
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
            AppRouteFilter.Direct,
            resolveAppRouteFilter(selected = AppRouteFilter.Direct, useRootService = false),
        )

        assertEquals(
            AppRouteFilter.All,
            selectAppRouteFilter(
                current = AppRouteFilter.All,
                clicked = AppRouteFilter.SpecificServer,
                useRootService = false,
            ),
        )
        assertEquals(
            AppRouteFilter.SpecificServer,
            selectAppRouteFilter(
                current = AppRouteFilter.All,
                clicked = AppRouteFilter.SpecificServer,
                useRootService = true,
            ),
        )
        assertEquals(
            AppRouteFilter.Proxy,
            selectAppRouteFilter(
                current = AppRouteFilter.All,
                clicked = AppRouteFilter.Proxy,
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

        useRootService.value = false
        snapshots.value = AppListSnapshot(listed = rootlessListed, searchMatched = rootlessListed)
        runCurrent()

        assertEquals(AppRouteFilter.All, filteredState.value.routeFilter)
        assertEquals(listOf("Chrome", "Telegram", "Bank"), filteredState.value.apps.map(AppItem::name))
        assertEquals(listOf("Bank", "Telegram", "Chrome"), filteredState.value.recentApps.map(AppItem::name))
        assertEquals(
            listOf(
                AppRouteFilterChip(AppRouteFilter.All, 3),
                AppRouteFilterChip(AppRouteFilter.Proxy, 2),
                AppRouteFilterChip(AppRouteFilter.Direct, 1),
            ),
            filteredState.value.routeFilterChips,
        )

        useRootService.value = true
        snapshots.value = AppListSnapshot(listed = rootfulListed, searchMatched = rootfulListed)
        runCurrent()

        assertEquals(AppRouteFilter.All, filteredState.value.routeFilter)
        assertEquals(listOf("Chrome", "Telegram", "Bank"), filteredState.value.apps.map(AppItem::name))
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
