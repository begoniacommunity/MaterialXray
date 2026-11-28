package com.material.xray.core.connection

import com.material.xray.core.model.Protocol
import com.material.xray.core.model.ServerConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionLifecycleTest {
    @Test
    fun `a failed attempt is published without another attempt`() = runTest {
        var attempts = 0
        var exhausted: ConnectionFailure? = null
        val failure = ConnectionFailure("connection failed", retryable = true)
        val lifecycle = lifecycle(
            runAttempt = {
                attempts++
                ConnectionAttemptOutcome.Failed
            },
            currentFailure = { failure },
            onExhausted = { exhausted = it },
        )

        assertEquals(ConnectionAttemptOutcome.Failed, lifecycle.connect(ConnectionRequest(server())))
        assertEquals(1, attempts)
        assertEquals(failure, exhausted)
    }

    @Test
    fun `waiting for network runs its own callback without exhausting as failure`() = runTest {
        var waited = 0
        var exhausted = 0
        val lifecycle = lifecycle(
            runAttempt = { ConnectionAttemptOutcome.WaitingForNetwork },
            onWaitingForNetwork = { waited++ },
            onExhausted = { exhausted++ },
        )

        assertEquals(ConnectionAttemptOutcome.WaitingForNetwork, lifecycle.connect(ConnectionRequest(server())))
        assertEquals(1, waited)
        assertEquals(0, exhausted)
    }

    @Test
    fun `serialized commands do not overlap`() = runTest {
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        val lifecycle = lifecycle(runAttempt = { ConnectionAttemptOutcome.Connected })

        val first = async {
            lifecycle.serialized {
                order += "first-start"
                firstStarted.complete(Unit)
                releaseFirst.await()
                order += "first-end"
            }
        }
        firstStarted.await()
        val second = async {
            lifecycle.serialized { order += "second" }
        }
        testScheduler.runCurrent()
        assertEquals(listOf("first-start"), order)

        releaseFirst.complete(Unit)
        first.await()
        second.await()
        assertEquals(listOf("first-start", "first-end", "second"), order)
    }

    @Test
    fun `latest commands discard superseded queued work`() = runTest {
        val blockerStarted = CompletableDeferred<Unit>()
        val releaseBlocker = CompletableDeferred<Unit>()
        val handled = mutableListOf<String>()
        val lifecycle = lifecycle(runAttempt = { ConnectionAttemptOutcome.Connected })

        lifecycle.launch {
            blockerStarted.complete(Unit)
            releaseBlocker.await()
        }
        blockerStarted.await()
        lifecycle.launchLatest { handled += "first" }
        lifecycle.launchLatest { handled += "second" }

        releaseBlocker.complete(Unit)
        runCurrent()

        assertEquals(listOf("second"), handled)
    }

    @Test
    fun `latest commands settle before running`() = runTest {
        val handled = mutableListOf<String>()
        val lifecycle = lifecycle(runAttempt = { ConnectionAttemptOutcome.Connected })

        lifecycle.launchLatest(200) { handled += "first" }
        advanceTimeBy(100)
        lifecycle.launchLatest(200) { handled += "second" }
        advanceTimeBy(199)
        runCurrent()
        assertTrue(handled.isEmpty())

        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf("second"), handled)
    }

    @Test
    fun `an unexpected command failure is reported instead of escaping the scope`() = runTest {
        val commandOrder = mutableListOf<String>()
        val failures = mutableListOf<Throwable>()
        val lifecycle = lifecycle(
            runAttempt = { ConnectionAttemptOutcome.Connected },
            onCommandFailure = { error ->
                commandOrder += "failure"
                failures += error
            },
        )

        lifecycle.launch { throw IllegalStateException("boom") }
        lifecycle.launch { commandOrder += "next" }
        runCurrent()

        assertEquals(listOf("failure", "next"), commandOrder)
        assertEquals(listOf("boom"), failures.map { it.message })
        assertTrue(backgroundScope.coroutineContext.job.isActive)
    }

    @Test
    fun `a requested command counts as busy until it and everything queued behind it finish`() = runTest {
        val releaseFirst = CompletableDeferred<Unit>()
        var idleCalls = 0
        lateinit var lifecycle: ConnectionLifecycle
        val busyWhenIdle = mutableListOf<Boolean>()
        lifecycle = lifecycle(
            runAttempt = { ConnectionAttemptOutcome.Connected },
            onIdle = {
                idleCalls++
                busyWhenIdle += lifecycle.isBusy
            },
        )

        assertFalse(lifecycle.isBusy)
        lifecycle.launch { releaseFirst.await() }
        assertTrue(lifecycle.isBusy)
        lifecycle.launchLatest(200) {}
        runCurrent()
        advanceTimeBy(300)
        runCurrent()
        assertTrue(lifecycle.isBusy)
        assertEquals(0, idleCalls)

        releaseFirst.complete(Unit)
        runCurrent()

        assertFalse(lifecycle.isBusy)
        assertEquals(1, idleCalls)
        assertEquals(listOf(false), busyWhenIdle)
    }

    @Test
    fun `a failed command still returns the lifecycle to idle`() = runTest {
        var idleCalls = 0
        val lifecycle = lifecycle(runAttempt = { ConnectionAttemptOutcome.Connected }, onIdle = { idleCalls++ })

        lifecycle.launch { throw IllegalStateException("boom") }
        runCurrent()

        assertFalse(lifecycle.isBusy)
        assertEquals(1, idleCalls)
    }

    private fun TestScope.lifecycle(
        runAttempt: suspend (ConnectionRequest) -> ConnectionAttemptOutcome,
        currentFailure: () -> ConnectionFailure = { ConnectionFailure("failed", retryable = true) },
        onWaitingForNetwork: suspend () -> Unit = {},
        onExhausted: (ConnectionFailure) -> Unit = {},
        onCommandFailure: suspend (Throwable) -> Unit = {},
        onIdle: () -> Unit = {},
    ) = ConnectionLifecycle(
        scope = backgroundScope,
        beforeCommand = {},
        afterCommand = {},
        runAttempt = runAttempt,
        currentFailure = currentFailure,
        onConnected = {},
        onWaitingForNetwork = onWaitingForNetwork,
        onExhausted = onExhausted,
        onCommandFailure = onCommandFailure,
        onIdle = onIdle,
    )

    private companion object {
        fun server() = ServerConfig(
            protocol = Protocol.VLESS,
            name = "Test",
            address = "192.0.2.1",
            port = 443,
            password = "test",
        )
    }
}
