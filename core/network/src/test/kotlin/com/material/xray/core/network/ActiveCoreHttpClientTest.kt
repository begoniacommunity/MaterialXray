package com.material.xray.core.network

import java.io.File
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ActiveCoreHttpClientTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun `proxy cleanup runs off the caller thread after cancellation`() = runBlocking {
        val callerThread = Thread.currentThread()
        var cleanupThread: Thread? = null

        val cancelledJob = launch(start = CoroutineStart.UNDISPATCHED) {
            currentCoroutineContext().cancel()
            evictProxyConnections { cleanupThread = Thread.currentThread() }
        }
        cancelledJob.join()

        assertTrue(cleanupThread != null)
        assertTrue(cleanupThread !== callerThread)
    }

    @Test
    fun `accepts only the configured socket inside the private directory`() {
        val privateDir = File(temporary.root, "bin")
        val path = File(privateDir, "mxray-http.sock").path
        val config = config(path)

        assertEquals(path, privateHttpSocketPath(config, privateDir))
        assertNull(privateHttpSocketPath(config(File(temporary.root, "mxray-http.sock").path), privateDir))
        assertNull(privateHttpSocketPath(config(path, tag = "other-inbound"), privateDir))
        assertEquals(path, privateHttpSocketPath(config(path, tag = "other-inbound"), privateDir, inboundTag = "other-inbound"))
    }

    @Test
    fun `maps the core's working directory name for its socket back to the private directory`() {
        val privateDir = File(temporary.root, "bin")
        val config = config("/proc/self/cwd/sockets/mxray-http.sock", mode = "0660")

        assertEquals(File(privateDir, "sockets/mxray-http.sock").path, privateHttpSocketPath(config, privateDir))
        assertNull(privateHttpSocketPath(config("/proc/self/cwd/../mxray-http.sock", mode = "0660"), privateDir))
        assertNull(privateHttpSocketPath(config("/proc/self/cwd/sockets/mxray-http.sock", mode = "0600"), privateDir))
    }

    private fun config(path: String, tag: String = "mxray-http-in", mode: String = "0666"): String = buildJsonObject {
        put(
            "inbounds",
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("tag", tag)
                        put("listen", "$path,$mode")
                    },
                )
            },
        )
    }.toString()
}
