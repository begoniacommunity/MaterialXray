package com.material.xray.core.android.network

import com.material.xray.core.model.NetworkEnvironment
import com.material.xray.core.model.NetworkKind
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AndroidNetworkEnvironmentMonitorTest {

    @Test
    fun `registration, callbacks, broadcast events, refresh, and cleanup run on the background worker`() {
        val workerThread = AtomicReference<Thread>()
        withRealWorker(
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, WORKER_THREAD_NAME).also(workerThread::set)
            },
        ) { workerDispatcher, monitorScope ->
            val callerThread = Thread.currentThread()
            val openThread = CompletableDeferred<Thread>()
            val reregisterThread = CompletableDeferred<Thread>()
            val unregisterThread = CompletableDeferred<Thread>()
            val snapshotThreads = CopyOnWriteArrayList<Thread>()
            val onEventRef = AtomicReference<((NetworkMonitorEvent<String, String>) -> Unit)?>(null)
            val snapshotGate = AtomicReference<CountDownLatch?>(null)
            val gateTimedOut = AtomicBoolean(false)
            val currentEnvironment = AtomicReference(NetworkEnvironment(NetworkKind.Wifi, 1L, "Initial"))

            val monitor = SerializedNetworkEnvironmentMonitor<String, String>(
                scope = monitorScope,
                workerDispatcher = workerDispatcher,
                stopTimeoutMillis = 0L,
                openSession = { onEvent ->
                    openThread.complete(Thread.currentThread())
                    onEventRef.set(onEvent)
                    object : NetworkMonitorSession<String, String> {
                        override fun reregisterNetworkCallback() {
                            reregisterThread.complete(Thread.currentThread())
                        }

                        override fun snapshot(cached: Map<String, String>): NetworkEnvironment {
                            snapshotGate.getAndSet(null)?.let { gate ->
                                if (!gate.await(5, TimeUnit.SECONDS)) {
                                    gateTimedOut.set(true)
                                }
                            }
                            snapshotThreads += Thread.currentThread()
                            return currentEnvironment.get()
                        }

                        override fun unregisterAll() {
                            unregisterThread.complete(Thread.currentThread())
                        }
                    }
                },
            )

            val received = Channel<NetworkEnvironment>(Channel.UNLIMITED)
            val collector = launch { monitor.environments.collect { received.trySend(it) } }

            assertEquals(NetworkEnvironment(NetworkKind.Wifi, 1L, "Initial"), received.receive())
            assertEquals(workerThread.get(), openThread.await())
            assertNotEquals(callerThread, openThread.await())

            // Simulate BroadcastReceiver.onReceive firing on the caller/main thread: it must return immediately without running snapshot synchronously.
            val broadcastGate = CountDownLatch(1)
            snapshotGate.set(broadcastGate)
            currentEnvironment.set(NetworkEnvironment(NetworkKind.Wifi, 1L, "AfterBroadcast"))
            checkNotNull(onEventRef.get()).invoke(NetworkMonitorEvent.Publish)
            broadcastGate.countDown()
            assertEquals(NetworkEnvironment(NetworkKind.Wifi, 1L, "AfterBroadcast"), received.receive())

            // Refresh called from the caller/main thread must also dispatch off-thread.
            val refreshGate = CountDownLatch(1)
            snapshotGate.set(refreshGate)
            currentEnvironment.set(NetworkEnvironment(NetworkKind.Wifi, 1L, "AfterRefresh"))
            monitor.refresh()
            refreshGate.countDown()
            assertEquals(NetworkEnvironment(NetworkKind.Wifi, 1L, "AfterRefresh"), received.receive())
            assertEquals(workerThread.get(), reregisterThread.await())
            assertNotEquals(callerThread, reregisterThread.await())

            collector.cancelAndJoin()
            assertEquals(workerThread.get(), unregisterThread.await())
            assertNotEquals(callerThread, unregisterThread.await())
            assertFalse(gateTimedOut.get())
            assertTrue(snapshotThreads.size >= 3)
            assertTrue(snapshotThreads.all { it != callerThread && it == workerThread.get() })
        }
    }

    @Test
    fun `concurrent callbacks and refresh requests are serialized without overlapping snapshots`() = withRealWorker(
        Executors.newFixedThreadPool(4),
    ) { workerDispatcher, monitorScope ->
        val activeOperations = AtomicInteger(0)
        val overlapDetected = AtomicBoolean(false)
        val mutationError = AtomicReference<Throwable?>(null)
        val unregistered = CompletableDeferred<Unit>()
        val onEventRef = AtomicReference<((NetworkMonitorEvent<String, String>) -> Unit)?>(null)

        fun <T> guardSerialized(block: () -> T): T {
            if (activeOperations.incrementAndGet() > 1) {
                overlapDetected.set(true)
            }
            return try {
                block()
            } finally {
                activeOperations.decrementAndGet()
            }
        }

        val monitor = SerializedNetworkEnvironmentMonitor<String, String>(
            scope = monitorScope,
            workerDispatcher = workerDispatcher,
            stopTimeoutMillis = 0L,
            openSession = { onEvent ->
                onEventRef.set(onEvent)
                object : NetworkMonitorSession<String, String> {
                    override fun reregisterNetworkCallback() {
                        guardSerialized { Thread.yield() }
                    }

                    override fun snapshot(cached: Map<String, String>): NetworkEnvironment = guardSerialized {
                        val ssid = try {
                            var found: String? = null
                            for ((key, value) in cached) {
                                if (key == "sentinel") found = value
                            }
                            found
                        } catch (error: Throwable) {
                            mutationError.compareAndSet(null, error)
                            null
                        }
                        NetworkEnvironment(NetworkKind.Wifi, cached.size.toLong(), ssid)
                    }

                    override fun unregisterAll() {
                        guardSerialized { unregistered.complete(Unit) }
                    }
                }
            },
        )

        val emitted = Channel<NetworkEnvironment>(Channel.UNLIMITED)
        val collector = launch { monitor.environments.collect { emitted.trySend(it) } }
        emitted.receive()
        val onEvent = checkNotNull(onEventRef.get())

        val producers = List(4) { producerIndex ->
            launch(Dispatchers.Default) {
                repeat(40) { step ->
                    val key = "net-$producerIndex-$step"
                    onEvent(NetworkMonitorEvent.CapabilitiesChanged(key, "caps-$step"))
                    onEvent(NetworkMonitorEvent.Publish)
                    if (step % 5 == 0) monitor.refresh()
                    onEvent(NetworkMonitorEvent.Lost(key))
                }
            }
        }
        producers.joinAll()

        onEvent(NetworkMonitorEvent.CapabilitiesChanged("sentinel", "done"))
        var latest = emitted.receive()
        while (latest.ssid != "done") {
            latest = emitted.receive()
        }

        collector.cancelAndJoin()
        unregistered.await()
        assertFalse(overlapDetected.get())
        assertNull(mutationError.get())
    }

    @Test
    fun `capabilities cache updates on capabilities changed, clears on refresh, and removes on lost`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var onEvent: ((NetworkMonitorEvent<String, String>) -> Unit)? = null
        var reregisterCount = 0
        val observedCaches = mutableListOf<Map<String, String>>()

        val monitor = SerializedNetworkEnvironmentMonitor<String, String>(
            scope = backgroundScope,
            workerDispatcher = dispatcher,
            openSession = { send ->
                onEvent = send
                object : NetworkMonitorSession<String, String> {
                    override fun reregisterNetworkCallback() {
                        reregisterCount++
                    }

                    override fun snapshot(cached: Map<String, String>): NetworkEnvironment {
                        observedCaches += cached.toMap()
                        val ssid = cached["wifi"]
                        return if (ssid != null) {
                            NetworkEnvironment(NetworkKind.Wifi, 1L, ssid)
                        } else {
                            NetworkEnvironment()
                        }
                    }

                    override fun unregisterAll() = Unit
                }
            },
        )

        val emitted = mutableListOf<NetworkEnvironment>()
        val collector = launch { monitor.environments.collect { emitted += it } }
        runCurrent()
        assertEquals(listOf(NetworkEnvironment()), emitted)

        checkNotNull(onEvent).invoke(NetworkMonitorEvent.CapabilitiesChanged("wifi", "HomeWifi"))
        runCurrent()
        assertEquals(NetworkEnvironment(NetworkKind.Wifi, 1L, "HomeWifi"), emitted.last())
        assertEquals(mapOf("wifi" to "HomeWifi"), observedCaches.last())

        monitor.refresh()
        runCurrent()
        assertEquals(1, reregisterCount)
        assertEquals(emptyMap<String, String>(), observedCaches.last())
        assertEquals(NetworkEnvironment(), emitted.last())

        checkNotNull(onEvent).invoke(NetworkMonitorEvent.CapabilitiesChanged("wifi", "OfficeWifi"))
        runCurrent()
        assertEquals(NetworkEnvironment(NetworkKind.Wifi, 1L, "OfficeWifi"), emitted.last())

        checkNotNull(onEvent).invoke(NetworkMonitorEvent.Lost("wifi"))
        runCurrent()
        assertEquals(emptyMap<String, String>(), observedCaches.last())
        assertEquals(NetworkEnvironment(), emitted.last())

        collector.cancel()
        runCurrent()
    }

    @Test
    fun `refresh while inactive is a no-op and resubscribing after WhileSubscribed timeout restores monitoring`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var openCount = 0
        var reregisterCount = 0
        var unregisterCount = 0
        var snapshotCount = 0
        var latestEnvironment = NetworkEnvironment(NetworkKind.Wifi, 1L, "First")
        val sessionEvents = mutableListOf<(NetworkMonitorEvent<String, String>) -> Unit>()

        val monitor = SerializedNetworkEnvironmentMonitor<String, String>(
            scope = backgroundScope,
            workerDispatcher = dispatcher,
            stopTimeoutMillis = 5_000L,
            openSession = { send ->
                openCount++
                sessionEvents += send
                object : NetworkMonitorSession<String, String> {
                    override fun reregisterNetworkCallback() {
                        reregisterCount++
                    }

                    override fun snapshot(cached: Map<String, String>): NetworkEnvironment {
                        snapshotCount++
                        return latestEnvironment
                    }

                    override fun unregisterAll() {
                        unregisterCount++
                    }
                }
            },
        )

        // Calling refresh before any subscriber exists must safely no-op.
        monitor.refresh()
        runCurrent()
        assertEquals(0, openCount)
        assertEquals(0, reregisterCount)

        val emitted1 = mutableListOf<NetworkEnvironment>()
        val collector1 = launch { monitor.environments.collect { emitted1 += it } }
        runCurrent()
        assertEquals(1, openCount)
        assertEquals(listOf(NetworkEnvironment(NetworkKind.Wifi, 1L, "First")), emitted1)

        // Unsubscribing keeps the upstream active until the 5s WhileSubscribed timeout elapses.
        collector1.cancel()
        advanceTimeBy(4_000L)
        runCurrent()
        assertEquals(0, unregisterCount)
        monitor.refresh()
        runCurrent()
        assertEquals(1, reregisterCount)

        // Reaching the timeout unregisters callbacks; subsequent refresh and late callbacks safely no-op.
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1, unregisterCount)
        val snapshotsAfterStop = snapshotCount
        monitor.refresh()
        sessionEvents.first().invoke(NetworkMonitorEvent.Publish)
        runCurrent()
        assertEquals(1, reregisterCount)
        assertEquals(snapshotsAfterStop, snapshotCount)

        // Re-subscribing opens a fresh session and restores refresh handling.
        latestEnvironment = NetworkEnvironment(NetworkKind.Mobile, 2L, null)
        val emitted2 = mutableListOf<NetworkEnvironment>()
        val collector2 = launch { monitor.environments.collect { emitted2 += it } }
        runCurrent()
        assertEquals(2, openCount)
        assertEquals(NetworkEnvironment(NetworkKind.Mobile, 2L, null), emitted2.last())

        monitor.refresh()
        runCurrent()
        assertEquals(2, reregisterCount)

        collector2.cancel()
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(2, unregisterCount)
    }

    @Test
    fun `unavailable connectivity service emits default offline environment without crashing`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val monitor = SerializedNetworkEnvironmentMonitor<String, String>(
            scope = backgroundScope,
            workerDispatcher = dispatcher,
            openSession = { null },
        )

        val emitted = mutableListOf<NetworkEnvironment>()
        val collector = launch { monitor.environments.collect { emitted += it } }
        runCurrent()

        monitor.refresh()
        runCurrent()

        assertEquals(listOf(NetworkEnvironment()), emitted)
        collector.cancel()
        runCurrent()
    }

    private fun withRealWorker(
        executor: ExecutorService,
        block: suspend CoroutineScope.(workerDispatcher: CoroutineDispatcher, monitorScope: CoroutineScope) -> Unit,
    ) {
        val workerDispatcher = executor.asCoroutineDispatcher()
        val monitorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            runBlocking {
                withTimeout(5_000L) {
                    block(workerDispatcher, monitorScope)
                }
            }
        } finally {
            monitorScope.cancel()
            workerDispatcher.close()
            executor.shutdownNow()
        }
    }

    private companion object {
        const val WORKER_THREAD_NAME = "network-monitor-worker"
    }
}
