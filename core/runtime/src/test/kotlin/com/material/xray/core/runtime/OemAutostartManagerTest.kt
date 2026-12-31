package com.material.xray.core.runtime

import android.app.AppOpsManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OemAutostartManagerTest {
    @Test
    fun `maps OEM families to their current autostart settings`() {
        assertEquals("com.miui.securitycenter", oemAutostartTargets("Xiaomi").first().packageName)
        assertEquals("com.oplus.battery", oemAutostartTargets("realme").first().packageName)
        assertEquals("com.vivo.permissionmanager", oemAutostartTargets("vivo").first().packageName)
        assertEquals("com.hihonor.systemmanager", oemAutostartTargets("HONOR").first().packageName)
        assertEquals("mobilemanager://function/entry/AutoStart", oemAutostartTargets("asus").last().dataUri)
        assertEquals("com.samsung.android.lool", oemAutostartTargets("samsung").first().packageName)
        assertEquals("com.evenwell.powersaving.g3", oemAutostartTargets("HMD Global").first().packageName)
        assertEquals("com.transsion.phonemaster", oemAutostartTargets("Infinix Mobility Limited").first().packageName)
        assertEquals("com.letv.android.letvsafe", oemAutostartTargets("LeMobile").first().packageName)
        assertEquals("com.meizu.safe.security.SHOW_APPSEC", oemAutostartTargets("Meizu").first().action)
        assertTrue(oemAutostartTargets("Google").isEmpty())
    }

    @Test
    fun `Xiaomi hardware without the system security center has no MIUI autostart targets`() {
        for (manufacturer in listOf("Xiaomi", "Redmi", "POCO")) {
            assertTrue(oemAutostartTargets(manufacturer).installedTargets { false }.isEmpty())
            val targets = oemAutostartTargets(manufacturer).installedTargets { it == "com.miui.securitycenter" }
            assertEquals("com.miui.securitycenter", targets.single().packageName)
        }
    }

    @Test
    fun `only activities from installed OEM system packages are retained in priority order`() {
        val targets = oemAutostartTargets("OnePlus").installedTargets { it == "com.coloros.safecenter" }
        assertEquals(
            listOf(
                "com.coloros.safecenter.permission.startup.StartupAppListActivity",
                "com.coloros.safecenter.startupapp.StartupAppListActivity",
            ),
            targets.map { it.className },
        )
        assertTrue(oemAutostartTargets("OnePlus").installedTargets { false }.isEmpty())
        assertTrue(oemAutostartTargets("Google").installedTargets { true }.isEmpty())
    }

    @Test
    fun `builds and parses Xiaomi autostart app-op commands`() {
        val command = xiaomiAutostartGrantCommand("com.material.xray", userId = 10)
        assertTrue(command.contains("content query --user 10 --uri "))
        assertTrue(command.contains("content update --user 10 --uri "))
        assertTrue(command.contains("--bind userAccept:l:\$((accept | 16384))"))
        assertTrue(command.contains("--bind userPrompt:l:\$((prompt & ~16384))"))
        assertTrue(command.contains("--bind userReject:l:\$((reject & ~16384))"))
        assertTrue(command.contains("cmd appops set --user 10 com.material.xray 10008 allow"))
        assertTrue(command.endsWith("cmd appops get --user 10 com.material.xray 10008"))
        assertEquals(
            "cmd appops get --user 0 com.material.xray 10008",
            xiaomiAutostartCheckCommand("com.material.xray", userId = -1),
        )
        assertEquals(
            AppOpsManager.MODE_ALLOWED,
            parseXiaomiAutostartMode("MIUIOP(10008): allow; time=+1s ago"),
        )
        assertEquals(AppOpsManager.MODE_IGNORED, parseXiaomiAutostartMode("MIUIOP(10008): ignore"))
    }
}
