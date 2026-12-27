package com.material.xray.feature.routing.apps

import com.material.xray.core.database.entity.AppRouteAssignment
import com.material.xray.core.database.entity.AppRouteMode
import com.material.xray.core.model.XrayOutbound
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppRoutePickerStateTest {

    @Test
    fun `untouched default app selects DefaultOutbound with locked ON rules and active server list`() {
        val options = rootRouteOptions(serverIds = listOf(1L, 2L))
        val state = resolveAppRoutePickerState(
            app = appItem(kind = AppRouteKind.INHERIT),
            routeOptions = options,
            singleServerRouteHidden = false,
            rootRoutingAvailable = true,
            effectiveDefaultOutbound = XrayOutbound.Proxy,
        )

        assertEquals(AppRoutePickerMode.DefaultOutbound, state.initialDraft.mode)
        assertTrue(state.initialDraft.effectiveFollowRoutingRules)
        assertFalse(state.initialDraft.followRoutingRulesEditable)
        assertTrue(state.initialDraft.serverSelectionEnabled)
        assertTrue(state.showProxyMode)
        assertTrue(state.showBlockMode)
        assertTrue(state.showFollowRoutingRulesSwitch)
        assertTrue(state.showServerSection)
        assertEquals(AppRouteKind.DEFAULT, state.initialDraft.serverOption.kind)
        assertNull(resolveSelectedRouteAssignment(state.initialDraft, rootRoutingAvailable = true))
    }

    @Test
    fun `default mode with specific server keeps DefaultOutbound mode and persists default_outbound serverId`() {
        val options = rootRouteOptions(serverIds = listOf(1L, 2L), defaultOutbound = XrayOutbound.Direct)
        val state = resolveAppRoutePickerState(
            app = appItem(kind = AppRouteKind.INHERIT_SERVER, routeKey = "inherit_server:2"),
            routeOptions = options,
            singleServerRouteHidden = false,
            rootRoutingAvailable = true,
            effectiveDefaultOutbound = XrayOutbound.Direct,
        )

        assertEquals(AppRoutePickerMode.DefaultOutbound, state.initialDraft.mode)
        assertTrue(state.initialDraft.effectiveFollowRoutingRules)
        assertFalse(state.initialDraft.followRoutingRulesEditable)
        assertTrue(state.initialDraft.serverSelectionEnabled)
        assertEquals("server:2", state.initialDraft.serverOption.key)
        assertEquals(
            AppRouteAssignment(mode = AppRouteMode.DefaultOutbound, serverId = 2L),
            resolveSelectedRouteAssignment(state.initialDraft, rootRoutingAvailable = true),
        )
    }

    @Test
    fun `proxy mode allows toggling follow routing rules and selecting default or specific server`() {
        val options = rootRouteOptions(serverIds = listOf(1L, 2L))
        val proxiedWithServer = resolveAppRoutePickerState(
            app = appItem(kind = AppRouteKind.SERVER, routeKey = "server:2"),
            routeOptions = options,
            singleServerRouteHidden = false,
            rootRoutingAvailable = true,
            effectiveDefaultOutbound = XrayOutbound.Proxy,
        )

        assertEquals(AppRoutePickerMode.Proxy, proxiedWithServer.initialDraft.mode)
        assertTrue(proxiedWithServer.initialDraft.effectiveFollowRoutingRules)
        assertTrue(proxiedWithServer.initialDraft.followRoutingRulesEditable)
        assertTrue(proxiedWithServer.initialDraft.serverSelectionEnabled)
        assertEquals(
            AppRouteAssignment(mode = AppRouteMode.Server, serverId = 2L, alwaysProxied = false),
            resolveSelectedRouteAssignment(proxiedWithServer.initialDraft, rootRoutingAvailable = true),
        )

        val rulesOffDraft = proxiedWithServer.initialDraft.copy(proxyFollowRoutingRules = false)
        assertFalse(rulesOffDraft.effectiveFollowRoutingRules)
        assertEquals(
            AppRouteAssignment(mode = AppRouteMode.Server, serverId = 2L, alwaysProxied = true),
            resolveSelectedRouteAssignment(rulesOffDraft, rootRoutingAvailable = true),
        )
    }

    @Test
    fun `direct and block modes lock follow routing rules OFF and disable server selection while keeping section visible`() {
        val options = rootRouteOptions(serverIds = listOf(1L, 2L))
        val state = resolveAppRoutePickerState(
            app = appItem(kind = AppRouteKind.INHERIT),
            routeOptions = options,
            singleServerRouteHidden = false,
            rootRoutingAvailable = true,
            effectiveDefaultOutbound = XrayOutbound.Proxy,
        )

        val directDraft = state.initialDraft.copy(mode = AppRoutePickerMode.Direct)
        assertFalse(directDraft.effectiveFollowRoutingRules)
        assertFalse(directDraft.followRoutingRulesEditable)
        assertFalse(directDraft.serverSelectionEnabled)
        assertTrue(state.showServerSection)
        assertEquals(
            AppRouteAssignment(mode = AppRouteMode.Direct),
            resolveSelectedRouteAssignment(directDraft, rootRoutingAvailable = true),
        )

        val blockDraft = state.initialDraft.copy(mode = AppRoutePickerMode.Block)
        assertFalse(blockDraft.effectiveFollowRoutingRules)
        assertFalse(blockDraft.followRoutingRulesEditable)
        assertFalse(blockDraft.serverSelectionEnabled)
        assertEquals(
            AppRouteAssignment(mode = AppRouteMode.Block),
            resolveSelectedRouteAssignment(blockDraft, rootRoutingAvailable = true),
        )
    }

    @Test
    fun `rootless mode shows only default outbound and direct without switch or server section`() {
        val rootlessOptions = listOf(
            AppsViewModel.defaultOutboundRouteOption(XrayOutbound.Proxy),
            AppsViewModel.DIRECT_ROUTE_OPTION,
        )
        val state = resolveAppRoutePickerState(
            app = appItem(kind = AppRouteKind.INHERIT),
            routeOptions = rootlessOptions,
            singleServerRouteHidden = false,
            rootRoutingAvailable = false,
            effectiveDefaultOutbound = XrayOutbound.Proxy,
        )

        assertFalse(state.showProxyMode)
        assertFalse(state.showBlockMode)
        assertFalse(state.showFollowRoutingRulesSwitch)
        assertFalse(state.showServerSection)
    }

    @Test
    fun `missing server option preserves server id and keeps server section visible`() {
        val options = rootRouteOptions(serverIds = listOf(1L, 2L))
        val state = resolveAppRoutePickerState(
            app = appItem(kind = AppRouteKind.SERVER, routeKey = "server:99"),
            routeOptions = options,
            singleServerRouteHidden = false,
            rootRoutingAvailable = true,
            effectiveDefaultOutbound = XrayOutbound.Proxy,
        )

        assertEquals(AppRoutePickerMode.Proxy, state.initialDraft.mode)
        assertTrue(state.showServerSection)
        assertEquals("server:99", state.initialDraft.serverOption.key)
        assertEquals(99L, state.initialDraft.serverOption.serverId)
    }

    private fun rootRouteOptions(
        serverIds: List<Long>,
        defaultOutbound: XrayOutbound = XrayOutbound.Proxy,
    ): List<AppRouteOption> = buildList {
        add(AppsViewModel.defaultOutboundRouteOption(defaultOutbound))
        add(AppsViewModel.DEFAULT_ROUTE_OPTION)
        add(AppsViewModel.DIRECT_ROUTE_OPTION)
        add(AppsViewModel.BLOCK_ROUTE_OPTION)
        serverIds.forEach { id ->
            add(
                AppRouteOption(
                    key = AppsViewModel.serverRouteKey(id),
                    title = AppRouteText.Raw("Server $id"),
                    description = AppRouteText.Raw("example.com:443"),
                    kind = AppRouteKind.SERVER,
                    serverId = id,
                ),
            )
        }
    }

    private fun appItem(
        kind: AppRouteKind,
        routeKey: String = kind.name.lowercase(),
        alwaysProxied: Boolean = false,
    ) = AppItem(
        appKey = "0:com.example.app",
        packageName = "com.example.app",
        name = "Example",
        uid = 10_001,
        icon = null,
        systemApp = false,
        profileId = 0,
        workProfile = false,
        routeKey = routeKey,
        routeKind = kind,
        alwaysProxied = alwaysProxied,
        customRouted = kind != AppRouteKind.INHERIT || alwaysProxied,
        routeTitle = AppRouteText.Raw("Example"),
        routeDescription = AppRouteText.Raw(""),
    )
}
