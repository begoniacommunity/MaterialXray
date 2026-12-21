package com.material.xray.core.data.repository

import com.material.xray.core.common.platform.AppBuildInfo
import com.material.xray.core.common.platform.JvmPlatformInfo
import com.material.xray.core.model.AppUpdate
import com.material.xray.core.network.DirectHttpClient
import java.io.File
import java.io.IOException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppUpdateRepositoryTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `failed check does not consume interval or clear previously found update`() = runTest {
        var currentTag = "v0.11.1"
        var failNetwork = false
        val repository = newRepository(
            currentVersion = "0.11.0",
            releaseTag = { currentTag },
            shouldFail = { failNetwork },
        )

        assertTrue(repository.isCheckDue(nowMillis = 1_000L, minimumIntervalMillis = 3_600_000L))
        failNetwork = true
        try {
            repository.checkForUpdate(nowMillis = 1_000L)
            org.junit.Assert.fail("Expected network failure")
        } catch (_: IOException) {
            // Expected.
        }
        // A failed check must leave the check due so the next resume or retry still runs.
        assertTrue(repository.isCheckDue(nowMillis = 2_000L, minimumIntervalMillis = 3_600_000L))

        failNetwork = false
        val firstUpdate = repository.checkForUpdate(nowMillis = 10_000L)
        assertEquals(AppUpdate("v0.11.1", apkUrl("v0.11.1")), firstUpdate)
        assertEquals(firstUpdate, repository.availableUpdate.first())
        assertFalse(repository.isCheckDue(nowMillis = 3_609_999L, minimumIntervalMillis = 3_600_000L))
        assertTrue(repository.isCheckDue(nowMillis = 3_610_000L, minimumIntervalMillis = 3_600_000L))

        // When a newer release ships later, a subsequent check updates the stored banner version and URL.
        currentTag = "v0.11.2"
        val newerUpdate = repository.checkForUpdate(nowMillis = 3_610_000L)
        assertEquals(AppUpdate("v0.11.2", apkUrl("v0.11.2")), newerUpdate)
        assertEquals(newerUpdate, repository.availableUpdate.first())
    }

    private fun newRepository(
        currentVersion: String,
        releaseTag: () -> String,
        shouldFail: () -> Boolean = { false },
    ): AppUpdateRepository {
        val store = PreferenceDataStores.appUpdate { File(folder.root, "app_update_${System.nanoTime()}.preferences_pb") }
        val client = OkHttpClient.Builder()
            .addInterceptor(
                Interceptor { chain ->
                    if (shouldFail()) throw IOException("Offline")
                    val body = if (chain.request().url.encodedPath == "/repositories/1208039570") {
                        REPOSITORY_JSON
                    } else {
                        val tag = releaseTag()
                        """{"tag_name":"$tag","assets":[{"browser_download_url":"${apkUrl(tag)}"}]}"""
                    }
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(body.toResponseBody())
                        .build()
                },
            )
            .build()
        val fetcher = GitHubReleaseFetcher(DirectHttpClient(client), JvmPlatformInfo)
        val buildInfo = object : AppBuildInfo {
            override val versionName: String = currentVersion
        }
        return AppUpdateRepository(store, fetcher, buildInfo)
    }

    private companion object {
        const val REPOSITORY_JSON = """{"id":1208039570,"full_name":"begoniacommunity/MaterialXray"}"""

        fun apkUrl(tag: String): String = "https://github.com/begoniacommunity/MaterialXray/releases/download/$tag/MaterialXray-$tag.apk"
    }
}
