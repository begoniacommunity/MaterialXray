package com.material.xray.service

import com.material.xray.core.connection.VPN_SERVICE_INTERFACE_LABEL
import com.material.xray.core.model.PingMethod
import com.material.xray.core.model.RootConnectionBackend
import com.material.xray.core.xray.TproxyCompatibility
import com.material.xray.core.xray.XrayState
import com.material.xray.core.xray.XrayStateReadResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class XrayServiceModeTest {

    @Test
    fun `ordinary active ping uses end-to-end HTTP probing`() {
        assertEquals(
            PingMethod.Httping,
            activePingMethod(hasEditedRuntimeConfig = false, proxyOutboundCount = null),
        )
    }

    @Test
    fun `edited and multi-outbound configs do not probe a potentially different server`() {
        assertNull(activePingMethod(hasEditedRuntimeConfig = true, proxyOutboundCount = null))
        assertNull(activePingMethod(hasEditedRuntimeConfig = false, proxyOutboundCount = 2))
    }

    @Test
    fun `always-on VPN forces Android VpnService when root service is available`() {
        assertFalse(
            shouldUseRootService(
                requested = true,
                available = true,
                alwaysOnVpn = true,
            ),
        )
    }

    @Test
    fun `root service is used when requested and available outside always-on VPN`() {
        assertTrue(
            shouldUseRootService(
                requested = true,
                available = true,
                alwaysOnVpn = false,
            ),
        )
    }

    @Test
    fun `root TPROXY falls back to IPv4 when dual stack is unavailable`() {
        assertFalse(
            effectiveTproxyIpv6(
                requested = true,
                useRootService = true,
                backend = RootConnectionBackend.Tproxy,
                compatibility = TproxyCompatibility.Supported(ipv6 = false),
            ),
        )
        assertTrue(
            effectiveTproxyIpv6(
                requested = true,
                useRootService = false,
                backend = RootConnectionBackend.Tproxy,
                compatibility = TproxyCompatibility.Supported(ipv6 = false),
            ),
        )
    }

    @Test
    fun `passive monitoring verifies stable root route`() {
        assertTrue(
            shouldVerifyRootRoute(
                passiveHealthMonitoringEnabled = true,
                networkChanged = false,
                networkCallbacksAvailable = true,
            ),
        )
    }

    @Test
    fun `disabled passive monitoring retains network change fallback`() {
        assertTrue(
            shouldVerifyRootRoute(
                passiveHealthMonitoringEnabled = false,
                networkChanged = true,
                networkCallbacksAvailable = true,
            ),
        )
        assertTrue(
            shouldVerifyRootRoute(
                passiveHealthMonitoringEnabled = false,
                networkChanged = false,
                networkCallbacksAvailable = false,
            ),
        )
    }

    @Test
    fun `disabled passive monitoring skips stable periodic root verification`() {
        assertFalse(
            shouldVerifyRootRoute(
                passiveHealthMonitoringEnabled = false,
                networkChanged = false,
                networkCallbacksAvailable = true,
            ),
        )
    }

    @Test
    fun `package recovery only runs root cleanup for root runtimes`() {
        assertTrue(
            shouldCleanRecordedRootRuntime(
                XrayState(physicalInterface = "wlan0"),
                connectIfMissing = true,
            ),
        )
        assertFalse(
            shouldCleanRecordedRootRuntime(
                XrayState(physicalInterface = VPN_SERVICE_INTERFACE_LABEL),
                connectIfMissing = true,
            ),
        )
        assertFalse(shouldCleanRecordedRootRuntime(null, connectIfMissing = true))
    }

    @Test
    fun `unreadable state needs root cleanup only when root is available`() = runTest {
        assertTrue(mayHaveRootRuntime(false, XrayStateReadResult.Unreadable, isRootShellAvailable = { true }))
        assertFalse(mayHaveRootRuntime(false, XrayStateReadResult.Unreadable, isRootShellAvailable = { false }))
    }

    @Test
    fun `readable state decides root cleanup without asking for root`() = runTest {
        val noRootCheck: suspend () -> Boolean = { error("root must not be checked") }

        assertTrue(mayHaveRootRuntime(true, XrayStateReadResult.Absent, noRootCheck))
        assertTrue(mayHaveRootRuntime(false, XrayStateReadResult.Present(XrayState(physicalInterface = "wlan0")), noRootCheck))
        assertFalse(
            mayHaveRootRuntime(
                false,
                XrayStateReadResult.Present(XrayState(physicalInterface = VPN_SERVICE_INTERFACE_LABEL)),
                noRootCheck,
            ),
        )
        assertFalse(mayHaveRootRuntime(false, XrayStateReadResult.Absent, noRootCheck))
    }

    @Test
    fun `exhausted root retarget pauses whenever either physical network or route is missing`() {
        assertTrue(shouldPauseForMissingNetwork(hasPhysicalNetwork = false, hasPhysicalRoute = false))
        assertTrue(shouldPauseForMissingNetwork(hasPhysicalNetwork = false, hasPhysicalRoute = true))
        assertTrue(shouldPauseForMissingNetwork(hasPhysicalNetwork = true, hasPhysicalRoute = false))
        assertFalse(shouldPauseForMissingNetwork(hasPhysicalNetwork = true, hasPhysicalRoute = true))
    }

    @Test
    fun `resuming from waiting retries briefly on interface mismatch then proceeds`() {
        assertTrue(shouldRetryWaitingNetworkMatch(attempt = 1, androidInterfaceName = "wlan0", routeDevice = "rmnet_data0"))
        assertTrue(shouldRetryWaitingNetworkMatch(attempt = 2, androidInterfaceName = "wlan0", routeDevice = "rmnet_data0"))
        assertFalse(shouldRetryWaitingNetworkMatch(attempt = 3, androidInterfaceName = "wlan0", routeDevice = "rmnet_data0"))
        assertFalse(shouldRetryWaitingNetworkMatch(attempt = 1, androidInterfaceName = "wlan0", routeDevice = "wlan0"))
        assertFalse(shouldRetryWaitingNetworkMatch(attempt = 1, androidInterfaceName = null, routeDevice = "rmnet_data0"))
    }

    @Test
    fun `rootless captive portal bypass skips explicitly assigned packages and respects toggle`() {
        val portals = setOf("com.google.android.captiveportallogin", "com.android.captiveportallogin")
        assertEquals(
            setOf("com.android.captiveportallogin"),
            rootlessCaptivePortalBypassPackages(
                bypassCaptivePortal = true,
                portalPackages = portals,
                assignedPackages = setOf("com.google.android.captiveportallogin"),
            ),
        )
        assertEquals(
            emptySet<String>(),
            rootlessCaptivePortalBypassPackages(
                bypassCaptivePortal = false,
                portalPackages = portals,
                assignedPackages = emptySet(),
            ),
        )
    }
}
