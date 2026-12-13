package com.material.xray.core.android.network

import android.Manifest
import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.material.xray.core.common.di.ApplicationScope
import com.material.xray.core.model.NetworkEnvironment
import com.material.xray.core.model.NetworkKind
import com.material.xray.core.model.normalizedWifiSsid
import com.material.xray.core.network.NetworkEnvironmentMonitor
import com.material.xray.core.network.PhysicalNetworkCandidate
import com.material.xray.core.network.preferredPhysicalNetwork
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.shareIn
import org.koin.core.annotation.Singleton

internal sealed interface NetworkMonitorEvent<out N, out C> {
    data object Publish : NetworkMonitorEvent<Nothing, Nothing>
    data class Lost<N>(val network: N) : NetworkMonitorEvent<N, Nothing>
    data class CapabilitiesChanged<N, C>(val network: N, val capabilities: C) : NetworkMonitorEvent<N, C>
    data object Refresh : NetworkMonitorEvent<Nothing, Nothing>
}

internal interface NetworkMonitorSession<N, C> {
    fun reregisterNetworkCallback()
    fun snapshot(cached: Map<N, C>): NetworkEnvironment
    fun unregisterAll()
}

internal class SerializedNetworkEnvironmentMonitor<N, C>(
    scope: CoroutineScope,
    workerDispatcher: CoroutineDispatcher,
    stopTimeoutMillis: Long = STOP_TIMEOUT_MILLIS,
    private val openSession: (onEvent: (NetworkMonitorEvent<N, C>) -> Unit) -> NetworkMonitorSession<N, C>?,
) : NetworkEnvironmentMonitor {
    private val serializedDispatcher = workerDispatcher.limitedParallelism(1)
    private val activeEvents = AtomicReference<Channel<NetworkMonitorEvent<N, C>>?>(null)

    override fun refresh() {
        activeEvents.get()?.trySend(NetworkMonitorEvent.Refresh)
    }

    override val environments = flow {
        val events = Channel<NetworkMonitorEvent<N, C>>(Channel.UNLIMITED)
        val capabilities = mutableMapOf<N, C>()
        var session: NetworkMonitorSession<N, C>? = null
        try {
            activeEvents.set(events)
            val activeSession = openSession { event -> events.trySend(event) } ?: run {
                emit(NetworkEnvironment())
                return@flow
            }
            session = activeSession
            currentCoroutineContext().ensureActive()
            emit(activeSession.snapshot(capabilities))
            for (first in events) {
                drainAndApply(first, events, activeSession, capabilities)
                emit(activeSession.snapshot(capabilities))
            }
        } finally {
            activeEvents.compareAndSet(events, null)
            events.close()
            session?.unregisterAll()
        }
    }.conflate().flowOn(serializedDispatcher).shareIn(scope, SharingStarted.WhileSubscribed(stopTimeoutMillis), replay = 1)

    private suspend fun drainAndApply(
        first: NetworkMonitorEvent<N, C>,
        events: Channel<NetworkMonitorEvent<N, C>>,
        session: NetworkMonitorSession<N, C>,
        capabilities: MutableMap<N, C>,
    ) {
        var current: NetworkMonitorEvent<N, C>? = first
        while (current != null) {
            when (current) {
                NetworkMonitorEvent.Publish -> Unit

                is NetworkMonitorEvent.Lost -> capabilities.remove(current.network)

                is NetworkMonitorEvent.CapabilitiesChanged -> capabilities[current.network] = current.capabilities

                NetworkMonitorEvent.Refresh -> {
                    capabilities.clear()
                    session.reregisterNetworkCallback()
                }
            }
            currentCoroutineContext().ensureActive()
            current = events.tryReceive().getOrNull()
        }
    }

    private companion object {
        const val STOP_TIMEOUT_MILLIS = 5_000L
    }
}

@Singleton(binds = [NetworkEnvironmentMonitor::class])
class AndroidNetworkEnvironmentMonitor(
    private val context: Context,
    @ApplicationScope scope: CoroutineScope,
) : NetworkEnvironmentMonitor {
    private val delegate = SerializedNetworkEnvironmentMonitor(
        scope = scope,
        workerDispatcher = Dispatchers.IO,
        openSession = ::openSession,
    )

    override val environments = delegate.environments

    override fun refresh() = delegate.refresh()

    private fun openSession(
        onEvent: (NetworkMonitorEvent<Network, NetworkCapabilities>) -> Unit,
    ): NetworkMonitorSession<Network, NetworkCapabilities>? {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val callback = locationAware(
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    onEvent(NetworkMonitorEvent.Publish)
                }

                override fun onLost(network: Network) {
                    onEvent(NetworkMonitorEvent.Lost(network))
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    onEvent(NetworkMonitorEvent.CapabilitiesChanged(network, caps))
                }
            },
        )
        val defaultCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                onEvent(NetworkMonitorEvent.Publish)
            }

            override fun onLost(network: Network) {
                onEvent(NetworkMonitorEvent.Publish)
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                onEvent(NetworkMonitorEvent.Publish)
            }
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                onEvent(NetworkMonitorEvent.Publish)
            }
        }
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        var callbackRegistered = false
        var defaultCallbackRegistered = false
        var receiverRegistered = false
        fun cleanup() {
            if (callbackRegistered) {
                runCatching { manager.unregisterNetworkCallback(callback) }
                callbackRegistered = false
            }
            if (defaultCallbackRegistered) {
                runCatching { manager.unregisterNetworkCallback(defaultCallback) }
                defaultCallbackRegistered = false
            }
            if (receiverRegistered) {
                runCatching { context.unregisterReceiver(receiver) }
                receiverRegistered = false
            }
        }
        try {
            // ConnectivityManager and ContextCompat registration do not require the main thread, including on API 24.
            manager.registerNetworkCallback(request, callback)
            callbackRegistered = true
            manager.registerDefaultNetworkCallback(defaultCallback)
            defaultCallbackRegistered = true
            ContextCompat.registerReceiver(
                context,
                receiver,
                IntentFilter(LocationManager.MODE_CHANGED_ACTION),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
        } catch (error: Throwable) {
            cleanup()
            throw error
        }
        return object : NetworkMonitorSession<Network, NetworkCapabilities> {
            override fun reregisterNetworkCallback() {
                // Re-register to obtain fresh, non-redacted capabilities after a permission change.
                if (callbackRegistered) {
                    runCatching { manager.unregisterNetworkCallback(callback) }
                    callbackRegistered = false
                }
                manager.registerNetworkCallback(request, callback)
                callbackRegistered = true
            }

            override fun snapshot(cached: Map<Network, NetworkCapabilities>): NetworkEnvironment = snapshot(manager, cached)

            override fun unregisterAll() = cleanup()
        }
    }

    @Suppress("DEPRECATION")
    private fun snapshot(manager: ConnectivityManager, cached: Map<Network, NetworkCapabilities>): NetworkEnvironment {
        val candidates = manager.allNetworks.mapNotNull { network ->
            (cached[network] ?: manager.getNetworkCapabilities(network))?.let { network to it }
        }.filter { (_, caps) -> caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }
        val preferred = candidates.map { (network, caps) ->
            PhysicalNetworkCandidate(network.networkHandle, caps.networkKind(), false, true, caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
        }.preferredPhysicalNetwork(manager.activeNetwork?.networkHandle) ?: return NetworkEnvironment()
        val chosen = candidates.first { it.first.networkHandle == preferred.id }
        val (network, caps) = chosen
        val kind = caps.networkKind()
        val ssid = if (kind == NetworkKind.Wifi && canReadSsid()) {
            runCatching {
                val info = if (Build.VERSION.SDK_INT >= 29) cached[network]?.transportInfo as? WifiInfo else null
                normalizedWifiSsid(info?.ssid ?: context.getSystemService(WifiManager::class.java)?.connectionInfo?.ssid)
            }.getOrNull()
        } else {
            null
        }
        return NetworkEnvironment(kind, network.networkHandle, ssid)
    }

    fun canReadSsid(): Boolean = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED &&
        context.getSystemService(LocationManager::class.java)?.let(LocationManagerCompat::isLocationEnabled) == true &&
        canReadLocationInBackground()

    private fun canReadLocationInBackground(): Boolean {
        if (Build.VERSION.SDK_INT < 29 || ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED) return true
        val process = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(process)
        return process.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    private fun NetworkCapabilities.networkKind(): NetworkKind = when {
        hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkKind.Wifi
        hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkKind.Mobile
        else -> NetworkKind.Other
    }

    private fun locationAware(delegate: ConnectivityManager.NetworkCallback): ConnectivityManager.NetworkCallback = if (Build.VERSION.SDK_INT >= 31) {
        object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
            override fun onAvailable(network: Network) = delegate.onAvailable(network)
            override fun onLost(network: Network) = delegate.onLost(network)
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = delegate.onCapabilitiesChanged(network, networkCapabilities)
        }
    } else {
        delegate
    }
}
