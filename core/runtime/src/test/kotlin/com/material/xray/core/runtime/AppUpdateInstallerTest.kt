package com.material.xray.core.runtime

import org.junit.Assert.assertEquals
import org.junit.Test

class AppUpdateInstallerTest {
    @Test
    fun rootInstallCommandQuotesPathsAndTargetsCurrentUser() {
        val command = rootInstallCommand("/data/user/0/com.material.xray/cache/update's.apk", userId = 0)

        assertEquals(
            "cp '/data/user/0/com.material.xray/cache/update'\\''s.apk' " +
                "'/data/local/tmp/MaterialXray-update.apk' && " +
                "chmod 0644 '/data/local/tmp/MaterialXray-update.apk' && " +
                "pm install -r --user 0 '/data/local/tmp/MaterialXray-update.apk'; " +
                "status=\$?; rm -f '/data/local/tmp/MaterialXray-update.apk'; test \$status -eq 0",
            command,
        )
    }

    @Test
    fun rootInstallCommandPreservesSecondaryUserIdAndClampsNegativeIds() {
        val secondary = rootInstallCommand("/data/user/10/com.material.xray/cache/update.apk", userId = 10)
        val clamped = rootInstallCommand("/data/user/0/com.material.xray/cache/update.apk", userId = -1)

        assertEquals(
            "cp '/data/user/10/com.material.xray/cache/update.apk' " +
                "'/data/local/tmp/MaterialXray-update.apk' && " +
                "chmod 0644 '/data/local/tmp/MaterialXray-update.apk' && " +
                "pm install -r --user 10 '/data/local/tmp/MaterialXray-update.apk'; " +
                "status=\$?; rm -f '/data/local/tmp/MaterialXray-update.apk'; test \$status -eq 0",
            secondary,
        )
        assertEquals(
            "cp '/data/user/0/com.material.xray/cache/update.apk' " +
                "'/data/local/tmp/MaterialXray-update.apk' && " +
                "chmod 0644 '/data/local/tmp/MaterialXray-update.apk' && " +
                "pm install -r --user 0 '/data/local/tmp/MaterialXray-update.apk'; " +
                "status=\$?; rm -f '/data/local/tmp/MaterialXray-update.apk'; test \$status -eq 0",
            clamped,
        )
    }
}
