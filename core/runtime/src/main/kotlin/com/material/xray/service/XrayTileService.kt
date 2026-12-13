package com.material.xray.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.material.xray.core.android.locale.localizedString
import com.material.xray.core.common.connection.ConnectionStateCoordinator
import com.material.xray.core.data.repository.ServerRepository
import com.material.xray.core.data.repository.SettingsRepository
import com.material.xray.core.database.DatabaseOpenChecker
import com.material.xray.core.model.ConnectionState
import com.material.xray.core.runtime.AlwaysOnVpnState
import com.material.xray.core.runtime.RoutingChangeManager
import com.material.xray.core.ui.R
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject

class XrayTileService(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : TileService() {

    private val settingsRepo: SettingsRepository by inject()

    private val serverRepository: ServerRepository by inject()

    private val connectionStateCoordinator: ConnectionStateCoordinator by inject()

    private val alwaysOnVpnState: AlwaysOnVpnState by inject()

    private val routingChangeManager: RoutingChangeManager by inject()

    private val databaseOpenChecker: DatabaseOpenChecker by inject()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var listeningJob: Job? = null

    override fun onTileAdded() {
        super.onTileAdded()
        refreshTile()
    }

    override fun onStartListening() {
        super.onStartListening()
        listeningJob?.cancel()
        listeningJob = scope.launch {
            combine(
                connectionStateCoordinator.state,
                settingsRepo.lastServerId,
                alwaysOnVpnState.active,
            ) { state, selectedServerId, alwaysOnVpn ->
                TileSnapshot(state, hasSelectedServer = selectedServerId >= 0, alwaysOnVpn = alwaysOnVpn)
            }.collect { snapshot ->
                updateTile(snapshot)
            }
        }
    }

    override fun onStopListening() {
        listeningJob?.cancel()
        listeningJob = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        when (connectionStateCoordinator.state.value) {
            is ConnectionState.Connected if alwaysOnVpnState.active.value -> Unit

            is ConnectionState.Connected,
            is ConnectionState.WaitingForNetwork,
            -> {
                XrayService.disconnect(this)
                updateTile(
                    TileSnapshot(
                        state = ConnectionState.Disconnecting,
                        hasSelectedServer = true,
                        alwaysOnVpn = false,
                    ),
                )
            }

            is ConnectionState.Connecting,
            ConnectionState.ApplyingRoutingChanges,
            ConnectionState.UpdatingRoutingData,
            is ConnectionState.Disconnecting,
            -> Unit

            else -> scope.launch { connectSelectedServer() }
        }
    }

    override fun onDestroy() {
        listeningJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun refreshTile() {
        scope.launch {
            updateTile(
                TileSnapshot(
                    state = connectionStateCoordinator.state.value,
                    hasSelectedServer = settingsRepo.lastServerId.first() >= 0,
                    alwaysOnVpn = alwaysOnVpnState.active.value,
                ),
            )
        }
    }

    private suspend fun connectSelectedServer() {
        if (!databaseOpenChecker.canRead()) {
            // MainActivity shows the recovery screen for an unreadable database.
            openApp()
            return
        }
        val serverConfig = withContext(ioDispatcher) {
            val selectedServerId = settingsRepo.lastServerId.first()
            if (selectedServerId < 0) return@withContext null

            val serverEntity = serverRepository.getById(selectedServerId) ?: return@withContext null
            runCatching { serverRepository.parseConfig(serverEntity) }.getOrNull()
        }
        if (serverConfig == null) {
            updateTile(
                TileSnapshot(
                    state = connectionStateCoordinator.state.value,
                    hasSelectedServer = false,
                    alwaysOnVpn = alwaysOnVpnState.active.value,
                ),
            )
            return
        }

        routingChangeManager.clearPendingChanges()
        try {
            XrayService.connect(this, serverConfig)
        } catch (_: IllegalStateException) {
            // Some OEM system UIs skip the foreground-service start allowance a tile click grants,
            // so connecting is left to the app.
            openApp()
            return
        }
        updateTile(
            TileSnapshot(
                state = ConnectionState.Connecting,
                hasSelectedServer = true,
                alwaysOnVpn = alwaysOnVpnState.active.value,
            ),
        )
    }

    private fun openApp() {
        val intent = packageManager.getLaunchIntentForPackage(packageName)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
        } else {
            // The Intent overload only throws from API 34, which takes the branch above.
            @Suppress("DEPRECATION")
            @SuppressLint("StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(intent)
        }
    }

    private fun updateTile(snapshot: TileSnapshot) {
        qsTile?.run {
            label = snapshot.label()
            icon = Icon.createWithResource(
                applicationContext,
                R.drawable.material_xray_monochrome,
            )
            state = snapshot.tileState()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                stateDescription = snapshot.stateDescription()
            }
            updateTile()
        }
    }

    private fun TileSnapshot.label(): String {
        val serverName = when (state) {
            is ConnectionState.Connected -> state.serverName
            is ConnectionState.WaitingForNetwork -> state.serverName
            else -> null
        }
        return serverName
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: localizedString(R.string.app_name)
    }

    private fun TileSnapshot.tileState(): Int = when {
        state is ConnectionState.Connected || state is ConnectionState.WaitingForNetwork -> Tile.STATE_ACTIVE
        !hasSelectedServer -> Tile.STATE_UNAVAILABLE
        state.isTransitioning() -> Tile.STATE_UNAVAILABLE
        else -> Tile.STATE_INACTIVE
    }

    private fun TileSnapshot.stateDescription(): String = when {
        state is ConnectionState.Connected && alwaysOnVpn -> localizedString(R.string.tile_state_connected_always_on)
        state is ConnectionState.Connected -> localizedString(R.string.tile_state_connected)
        state is ConnectionState.WaitingForNetwork -> localizedString(R.string.tile_state_waiting_for_network)
        !hasSelectedServer -> localizedString(R.string.tile_state_no_server_selected)
        state is ConnectionState.Connecting -> localizedString(R.string.tile_state_connecting)
        state is ConnectionState.ApplyingRoutingChanges -> localizedString(R.string.tile_state_applying_routing_changes)
        state is ConnectionState.UpdatingRoutingData -> localizedString(R.string.tile_state_updating_routing_data)
        state is ConnectionState.RestartRequired -> localizedString(R.string.tile_state_restart_required)
        state is ConnectionState.InterfaceBusy -> localizedString(R.string.tile_state_interface_busy)
        state is ConnectionState.Disconnecting -> localizedString(R.string.tile_state_disconnecting)
        state is ConnectionState.Error -> localizedString(R.string.tile_state_connection_error)
        else -> localizedString(R.string.tile_state_disconnected)
    }

    private fun ConnectionState.isTransitioning(): Boolean = this is ConnectionState.Connecting ||
        this is ConnectionState.ApplyingRoutingChanges ||
        this is ConnectionState.UpdatingRoutingData ||
        this is ConnectionState.Disconnecting

    private data class TileSnapshot(
        val state: ConnectionState,
        val hasSelectedServer: Boolean,
        val alwaysOnVpn: Boolean,
    )

    companion object {
        fun requestStateRefresh(context: Context) {
            runCatching {
                requestListeningState(
                    context,
                    ComponentName(context, XrayTileService::class.java),
                )
            }
        }
    }
}
