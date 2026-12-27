package com.material.xray.core.database.entity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppRouteAssignmentTest {
    @Test
    fun routeAssignmentParsesPersistedModes() {
        assertEquals(AppRouteAssignment(AppRouteMode.Bypass), entity(excluded = true).routeAssignment())
        assertEquals(AppRouteAssignment(AppRouteMode.Direct), entity(routeMode = "direct").routeAssignment())
        assertEquals(AppRouteAssignment(AppRouteMode.Block), entity(routeMode = "block").routeAssignment())
        assertEquals(
            AppRouteAssignment(AppRouteMode.DefaultSelected, alwaysProxied = true),
            entity(routeMode = "always_proxied").routeAssignment(),
        )
        assertEquals(
            AppRouteAssignment(AppRouteMode.Server, 42, alwaysProxied = true),
            entity(serverId = 42, alwaysProxied = true).routeAssignment(),
        )
        assertEquals(
            AppRouteAssignment(AppRouteMode.DefaultOutbound),
            entity(routeMode = "default_outbound").routeAssignment(),
        )
        assertEquals(
            AppRouteAssignment(AppRouteMode.DefaultOutbound, 42),
            entity(serverId = 42, routeMode = "default_outbound").routeAssignment(),
        )
        assertEquals(AppRouteAssignment(AppRouteMode.Server, 42), entity(serverId = 42).routeAssignment())
        assertEquals(
            AppRouteAssignment(AppRouteMode.DefaultSelected),
            entity(routeMode = "default_selected").routeAssignment(),
        )
        assertEquals(AppRouteAssignment(AppRouteMode.DefaultSelected), entity(routeMode = null).routeAssignment())
    }

    @Test
    fun toAppBypassEntityPreservesPersistedValues() {
        val server = AppRouteAssignment(AppRouteMode.Server, 42)
            .toAppBypassEntity(packageName = "pkg", profileId = 10, uid = 123, manual = true)

        assertFalse(server.excluded)
        assertEquals(42L, server.serverId)
        assertEquals("server", server.routeMode)
        assertFalse(server.alwaysProxied)

        val forcedServer = AppRouteAssignment(AppRouteMode.Server, 42, alwaysProxied = true)
            .toAppBypassEntity(packageName = "pkg", profileId = 10, uid = 123, manual = true)
        assertTrue(forcedServer.alwaysProxied)

        val bypass = AppRouteAssignment(AppRouteMode.Bypass)
            .toAppBypassEntity(packageName = "pkg", profileId = 0, uid = 123, manual = false)

        assertTrue(bypass.excluded)
        assertNull(bypass.serverId)
        assertEquals("bypass", bypass.routeMode)
        assertFalse(bypass.manual)

        val block = AppRouteAssignment(AppRouteMode.Block, serverId = 42, alwaysProxied = true)
            .toAppBypassEntity(packageName = "pkg", profileId = 0, uid = 123, manual = true)
        assertFalse(block.excluded)
        assertNull(block.serverId)
        assertEquals("block", block.routeMode)
        assertFalse(block.alwaysProxied)

        val defaultWithServer = AppRouteAssignment(AppRouteMode.DefaultOutbound, serverId = 42, alwaysProxied = true)
            .toAppBypassEntity(packageName = "pkg", profileId = 0, uid = 123, manual = true)
        assertFalse(defaultWithServer.excluded)
        assertEquals(42L, defaultWithServer.serverId)
        assertEquals("default_outbound", defaultWithServer.routeMode)
        assertFalse(defaultWithServer.alwaysProxied)
    }

    private fun entity(
        excluded: Boolean = false,
        serverId: Long? = null,
        routeMode: String? = null,
        manual: Boolean = true,
        alwaysProxied: Boolean = false,
    ): AppBypassEntity = AppBypassEntity(
        packageName = "pkg",
        uid = 123,
        excluded = excluded,
        serverId = serverId,
        routeMode = routeMode,
        manual = manual,
        alwaysProxied = alwaysProxied,
    )
}
