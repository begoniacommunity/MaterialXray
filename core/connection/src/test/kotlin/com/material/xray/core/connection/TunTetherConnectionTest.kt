package com.material.xray.core.connection

import com.material.xray.core.common.log.LogBuffer
import com.material.xray.core.connection.routing.TunManager
import com.material.xray.core.model.RootConnectionBackend
import com.material.xray.core.xray.XrayState
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal data class TunTetherTestContext(
    val manager: ConnectionManager,
    val log: LogBuffer,
    val readState: () -> XrayState?,
    val refreshCalls: () -> Int,
    val restoredDynamicMode: () -> Boolean?,
)

class TunTetherConnectionTest {

    @Test
    fun `root TUN tether persists dynamic addrtype mode and disables polling`() = runTest {
        val context = ConnectionManagerTest.createTunTetherTestContext(
            dynamicLocalAddresses = true,
            routingResult = TunManager.RoutingResult(
                success = true,
                tetherDynamicLocalAddresses = true,
            ),
        )
        val settings = ConnectionManagerTest.runtimeSettings().copy(
            rootConnectionBackend = RootConnectionBackend.Tun,
            tunnelTetheredClients = true,
        )

        context.manager.connect(
            ConnectionManagerTest.server(),
            settings,
            preparation = ConnectionPreparation.ReusePreparedRuntime,
        )

        assertEquals(true, context.readState()?.tunTetherDynamicLocalAddresses)
        assertFalse(context.manager.needsLocalAddressPolling(RootConnectionBackend.Tun))
        assertTrue(
            context.log.entries.value.any {
                it.message == "Tether routing: kernel addrtype (no local-address polling)"
            },
        )
    }

    @Test
    fun `root TUN tether refreshes static local addresses without restarting xray`() = runTest {
        val context = ConnectionManagerTest.createTunTetherTestContext(
            dynamicLocalAddresses = false,
            routingResult = TunManager.RoutingResult(
                success = true,
                tetherDynamicLocalAddresses = false,
                tetherLocalAddressCount = 2,
            ),
            refreshTetherResult = TunManager.TetherAddressRefreshResult(
                success = true,
                added = listOf("192.168.44.1/32"),
                removed = listOf("10.122.1.2/32"),
            ),
        )
        val settings = ConnectionManagerTest.runtimeSettings().copy(
            rootConnectionBackend = RootConnectionBackend.Tun,
            tunnelTetheredClients = true,
        )

        context.manager.connect(
            ConnectionManagerTest.server(),
            settings,
            preparation = ConnectionPreparation.ReusePreparedRuntime,
        )
        val pid = context.readState()?.xrayPid

        assertTrue(context.manager.needsLocalAddressPolling(RootConnectionBackend.Tun))
        assertTrue(context.manager.refreshTetherAddresses(RootConnectionBackend.Tun))
        assertEquals(pid, context.readState()?.xrayPid)
        assertEquals(1, context.refreshCalls())
        assertTrue(
            context.log.entries.value.any {
                it.message == "TUN tether addresses changed: added=[192.168.44.1/32], removed=[10.122.1.2/32]"
            },
        )
        assertTrue(
            context.log.entries.value.any {
                it.message == "Tether addresses updated without restarting Xray"
            },
        )
    }

    @Test
    fun `failed root TUN tether refresh logs error and requests restart fallback`() = runTest {
        val context = ConnectionManagerTest.createTunTetherTestContext(
            dynamicLocalAddresses = false,
            routingResult = TunManager.RoutingResult(
                success = true,
                tetherDynamicLocalAddresses = false,
                tetherLocalAddressCount = 1,
            ),
            refreshTetherResult = TunManager.TetherAddressRefreshResult(
                success = false,
                error = "iptables failed",
            ),
        )
        val settings = ConnectionManagerTest.runtimeSettings().copy(
            rootConnectionBackend = RootConnectionBackend.Tun,
            tunnelTetheredClients = true,
        )

        context.manager.connect(
            ConnectionManagerTest.server(),
            settings,
            preparation = ConnectionPreparation.ReusePreparedRuntime,
        )

        assertFalse(context.manager.refreshTetherAddresses(RootConnectionBackend.Tun))
        assertTrue(
            context.log.entries.value.any {
                it.message == "TUN tether address update failed: iptables failed"
            },
        )
    }

    @Test
    fun `restored root TUN session restores dynamic tether mode`() = runTest {
        val context = ConnectionManagerTest.createTunTetherTestContext()
        val state = XrayState(
            rootConnectionBackend = RootConnectionBackend.Tun,
            tunName = "wlan1",
            tunTetherDynamicLocalAddresses = true,
        )

        assertTrue(context.manager.isRestorableRootRoutingAvailable(state, tunAvailable = true))
        assertEquals(true, context.restoredDynamicMode())
        assertFalse(context.manager.needsLocalAddressPolling(RootConnectionBackend.Tun))
    }
}
