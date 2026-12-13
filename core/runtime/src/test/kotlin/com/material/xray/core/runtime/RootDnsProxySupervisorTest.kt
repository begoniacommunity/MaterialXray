package com.material.xray.core.runtime

import com.material.xray.core.connection.RootDnsProxyPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootDnsProxySupervisorTest {

    @Test
    fun `policy encoding emits sorted deterministic lines`() {
        val encoded = RootDnsProxyPolicy(
            active = true,
            port = 53_530,
            ipv6 = false,
            appUid = 10_200,
            otherVpnNetId = 105,
            profileIds = setOf(10, 0),
            bypassUids = setOf(10_200, 10_050),
        ).encode()

        assertEquals(
            """
            active=1
            port=53530
            ipv6=0
            app_uid=10200
            other_vpn_netid=105
            profile=0
            profile=10
            bypass=10050
            bypass=10200
            """.trimIndent() + "\n",
            encoded,
        )
    }

    @Test
    fun `SELinux dnsproxyd access command is read-only, checks app and system_server, and has valid syntax`() {
        val command = dnsProxySocketAccessCommand("u:r:untrusted_app:s0:c187,c256,c512,c768")

        assertTrue(command.contains("u:r:untrusted_app:s0:c187,c256,c512,c768"))
        assertTrue(command.contains("u:r:system_server:s0"))
        assertFalse("Must not patch device-wide SELinux policy", command.contains("allow domain"))
        assertFalse("Must not invoke sepolicy patch tools", command.contains("magiskpolicy"))
        assertEquals(0, shSyntaxCheck(command))
    }

    @Test
    fun `dnsProxyCleanupCommand has valid shell syntax with and without helper path`() {
        val withHelper = dnsProxyCleanupCommand("/data/app/lib/arm64/libmxraydns.so", persistedPid = 1234)
        assertTrue(withHelper.contains("libmxraydns.so"))
        assertTrue(withHelper.contains("cleanup"))
        assertTrue(withHelper.contains("/proc/1/mountinfo"))
        assertEquals(0, shSyntaxCheck(withHelper))

        val withoutHelper = dnsProxyCleanupCommand(null, persistedPid = null)
        assertTrue(withoutHelper.contains("umount -l /dev/socket/dnsproxyd"))
        assertEquals(0, shSyntaxCheck(withoutHelper))
    }

    private fun shSyntaxCheck(command: String): Int = ProcessBuilder("sh", "-c", "exec sh -n -c \"\$MXRAY_CMD\"")
        .apply { environment()["MXRAY_CMD"] = command }
        .start()
        .waitFor()
}
