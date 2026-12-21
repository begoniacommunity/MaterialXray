package com.material.xray.core.runtime

import com.material.xray.core.model.AppUpdate
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppUpdateInstallerTest {
    @Test
    fun resolveInstallDownloadUrlPrefersNewerReleaseOverCachedBannerUrl() = runTest {
        val cached = AppUpdate("v0.11.1", "https://github.com/begoniacommunity/MaterialXray/releases/download/v0.11.1/app.apk")
        val latestUrl = "https://github.com/begoniacommunity/MaterialXray/releases/download/v0.11.2/app.apk"

        val resolved = resolveInstallDownloadUrl(cached) {
            AppUpdate("v0.11.2", latestUrl)
        }

        assertEquals(latestUrl, resolved)
    }

    @Test
    fun resolveInstallDownloadUrlFallsBackToCachedUrlWhenRefreshFails() = runTest {
        val cachedUrl = "https://github.com/begoniacommunity/MaterialXray/releases/download/v0.11.1/app.apk"
        val cached = AppUpdate("v0.11.1", cachedUrl)

        val resolved = resolveInstallDownloadUrl(cached) {
            throw IOException("GitHub API rate limit")
        }

        assertEquals(cachedUrl, resolved)
    }

    @Test
    fun resolveInstallDownloadUrlRethrowsFailureWhenNoCachedUrlExists() = runTest {
        val cached = AppUpdate("v0.11.1", apkDownloadUrl = null)
        var failure: IOException? = null

        try {
            resolveInstallDownloadUrl(cached) {
                throw IOException("Offline")
            }
        } catch (error: IOException) {
            failure = error
        }

        assertEquals("Offline", failure?.message)
    }

    @Test
    fun resolveInstallDownloadUrlReturnsNullWhenAppIsAlreadyUpToDate() = runTest {
        val cached = AppUpdate("v0.11.1", "https://github.com/begoniacommunity/MaterialXray/releases/download/v0.11.1/app.apk")

        assertNull(resolveInstallDownloadUrl(cached) { null })
    }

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
