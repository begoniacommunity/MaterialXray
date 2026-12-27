package com.material.xray.feature.routing.apps

import android.app.Application
import android.graphics.drawable.Drawable
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.material.xray.core.android.app.AppInventory
import com.material.xray.core.android.locale.localizedString
import com.material.xray.core.common.connection.PendingRoutingChange
import com.material.xray.core.data.repository.ProviderRoutingAvailability
import com.material.xray.core.data.repository.ProviderRoutingCoordinator
import com.material.xray.core.data.repository.ServerRepository
import com.material.xray.core.data.repository.SettingsRepository
import com.material.xray.core.data.repository.providerRoutingAvailability
import com.material.xray.core.data.repository.toSubscriptionAppRouting
import com.material.xray.core.database.dao.AppBypassDao
import com.material.xray.core.database.dao.SubscriptionDao
import com.material.xray.core.database.entity.AppBypassEntity
import com.material.xray.core.database.entity.AppRouteAssignment
import com.material.xray.core.database.entity.AppRouteMode
import com.material.xray.core.database.entity.ServerEntity
import com.material.xray.core.database.entity.SubscriptionEntity
import com.material.xray.core.database.entity.routeAssignment
import com.material.xray.core.database.entity.toAppBypassEntity
import com.material.xray.core.model.RootConnectionBackend
import com.material.xray.core.model.RoutingPolicyControl
import com.material.xray.core.model.SubscriptionAppRouting
import com.material.xray.core.model.XrayOutbound
import com.material.xray.core.model.appKey
import com.material.xray.core.model.endpointSummary
import com.material.xray.core.model.proxyOutboundCount
import com.material.xray.core.runtime.AlwaysOnVpnState
import com.material.xray.core.runtime.RoutingChangeManager
import com.material.xray.core.ui.R
import com.material.xray.core.ui.text.labelResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.koin.core.annotation.KoinViewModel

data class AppItem(
    val appKey: String,
    val packageName: String,
    val name: String,
    val uid: Int,
    val icon: Drawable?,
    val systemApp: Boolean,
    val profileId: Int,
    val workProfile: Boolean,
    val routeKey: String,
    val routeKind: AppRouteKind,
    val alwaysProxied: Boolean,
    val customRouted: Boolean,
    val routeTitle: AppRouteText,
    val routeDescription: AppRouteText,
    val firstInstallTime: Long = 0,
)

data class AppLoadProgress(val processed: Int, val total: Int)

sealed interface AppRouteText {
    data class Resource(
        @param:StringRes val resourceId: Int,
        val arguments: List<Any> = emptyList(),
    ) : AppRouteText

    data class PluralResource(
        @param:PluralsRes val resourceId: Int,
        val quantity: Int,
        val arguments: List<Any> = emptyList(),
    ) : AppRouteText

    data class Raw(val value: String) : AppRouteText
}

enum class AppRouteKind {
    INHERIT,
    DEFAULT,
    DIRECT,
    BYPASS,
    SERVER,
}

data class AppRouteOption(
    val key: String,
    val title: AppRouteText,
    val description: AppRouteText,
    val kind: AppRouteKind,
    val serverId: Long? = null,
    val subscriptionId: Long? = null,
    val subscriptionName: AppRouteText = AppRouteText.Raw(""),
)

private data class AppListFilters(
    val showSystemApps: Boolean,
    val showWorkProfileApps: Boolean,
)

@KoinViewModel
class AppsViewModel(
    private val context: Application,
    private val appBypassDao: AppBypassDao,
    subscriptionDao: SubscriptionDao,
    private val serverRepository: ServerRepository,
    private val settingsRepository: SettingsRepository,
    alwaysOnVpnState: AlwaysOnVpnState,
    private val providerRoutingCoordinator: ProviderRoutingCoordinator,
    private val routingChangeManager: RoutingChangeManager,
    private val appInventory: AppInventory,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery

    private val _showSystemApps = MutableStateFlow(false)
    val showSystemApps: StateFlow<Boolean> = _showSystemApps

    private val _showWorkProfileApps = MutableStateFlow(true)
    val showWorkProfileApps: StateFlow<Boolean> = _showWorkProfileApps

    private val _isLoadingApps = MutableStateFlow(true)
    val isLoadingApps: StateFlow<Boolean> = _isLoadingApps
    private val _appLoadProgress = MutableStateFlow<AppLoadProgress?>(null)
    val appLoadProgress: StateFlow<AppLoadProgress?> = _appLoadProgress
    private var loadAppsJob: Job? = null
    private var loadAppsRunId = 0L
    private var routingRefreshJob: Job? = null
    private val routeWriteMutex = Mutex()

    val effectiveDefaultOutbound: StateFlow<XrayOutbound> = combine(
        settingsRepository.defaultOutbound,
        settingsRepository.routingFallbackOutbound,
    ) { defaultOutbound, fallbackOutbound ->
        fallbackOutbound ?: defaultOutbound
    }.stateIn(viewModelScope, SharingStarted.Eagerly, XrayOutbound.Proxy)

    private val routeFilterController = AppRouteFilterController(
        scope = viewModelScope,
        useRootService = combine(
            settingsRepository.useRootService,
            alwaysOnVpnState.active,
        ) { useRootService, alwaysOnVpn -> useRootService && !alwaysOnVpn },
        defaultOutbound = effectiveDefaultOutbound,
    )
    private val effectiveUseRootService: StateFlow<Boolean> = routeFilterController.effectiveUseRootService
    val alwaysProxiedAvailable: StateFlow<Boolean> = effectiveUseRootService

    val appSpecificServerNoteShown: StateFlow<Boolean> = settingsRepository.appSpecificServerNoteShown
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    private val selectedSubscription: StateFlow<SubscriptionEntity?> = combine(
        settingsRepository.lastServerId,
        serverRepository.observeAll(),
        subscriptionDao.observeAll(),
    ) { selectedServerId, servers, subscriptions ->
        val subscriptionId = servers.firstOrNull { it.id == selectedServerId }?.subscriptionId
        subscriptions.firstOrNull { it.id == subscriptionId }
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        null,
    )
    private val selectedProviderRouting: StateFlow<ProviderRoutingAvailability?> = selectedSubscription
        .map { it?.providerRoutingAvailability() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val routingPolicyControl: StateFlow<RoutingPolicyControl> = combine(
        settingsRepository.routingPolicyControl,
        selectedProviderRouting,
    ) { policy, provider ->
        if (policy == RoutingPolicyControl.SubscriptionProvider && provider?.appRoutingProvided == true) {
            RoutingPolicyControl.SubscriptionProvider
        } else {
            RoutingPolicyControl.User
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), RoutingPolicyControl.User)
    val automaticRoutingProviderName: StateFlow<String?> = selectedProviderRouting
        .map { it?.providerName }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** The provider's app routing while it is in control, used to tell which apps it manages. */
    val providerAppRouting: StateFlow<SubscriptionAppRouting?> = combine(
        routingPolicyControl,
        selectedSubscription,
    ) { policy, subscription ->
        subscription?.toSubscriptionAppRouting()?.takeIf { policy == RoutingPolicyControl.SubscriptionProvider }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private val bypassedApps = appBypassDao.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val installedApps = MutableStateFlow<List<AppItem>>(emptyList())
    val hasLoadedApps: StateFlow<Boolean> = installedApps
        .map { it.isNotEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)
    private val _hasWorkProfileApps = MutableStateFlow(false)
    val hasWorkProfileApps: StateFlow<Boolean> = _hasWorkProfileApps
    private val _profileNames = MutableStateFlow<Map<Int, String>>(emptyMap())
    val profileNames: StateFlow<Map<Int, String>> = _profileNames
    val showAdvancedOptions: StateFlow<Boolean> = settingsRepository.showAdvancedOptions
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val routeOptions: StateFlow<List<AppRouteOption>> = combine(
        serverRepository.observeAll(),
        settingsRepository.showAdvancedOptions,
        effectiveUseRootService,
        settingsRepository.rootConnectionBackend,
        effectiveDefaultOutbound,
    ) { servers, showAdvancedOptions, useRootService, rootConnectionBackend, defaultOutbound ->
        val defaultOutboundOption = defaultOutboundRouteOption(defaultOutbound)
        if (!useRootService) {
            return@combine listOf(defaultOutboundOption, DIRECT_ROUTE_OPTION)
        }
        buildList {
            add(defaultOutboundOption)
            add(DEFAULT_ROUTE_OPTION)
            add(DIRECT_ROUTE_OPTION)
            if (showAdvancedOptions && rootConnectionBackend == RootConnectionBackend.Tun) add(BYPASS_ROUTE_OPTION)
            servers.forEach { server -> add(server.toRouteOption()) }
        }
    }.combine(subscriptionDao.observeAll()) { options, subscriptions ->
        val byId = subscriptions.associateBy { it.id }
        options.map { option ->
            val subscription = byId[option.subscriptionId]
            val name = if (subscription?.isLocal == true) AppRouteText.Resource(R.string.home_local_group_name) else AppRouteText.Raw(subscription?.name.orEmpty())
            option.copy(subscriptionName = name)
        }
    }
        // Building a route option parses each server's config JSON.
        .flowOn(defaultDispatcher)
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            listOf(defaultOutboundRouteOption(XrayOutbound.Proxy), DIRECT_ROUTE_OPTION),
        )

    private val appListFilters = combine(
        _showSystemApps,
        _showWorkProfileApps,
    ) { showSystemApps, showWorkProfileApps ->
        AppListFilters(
            showSystemApps = showSystemApps,
            showWorkProfileApps = showWorkProfileApps,
        )
    }

    private val resolvedInstalledApps: StateFlow<List<AppItem>> = combine(
        installedApps,
        bypassedApps,
        routeOptions,
        effectiveUseRootService,
        effectiveDefaultOutbound,
    ) { installed, assignments, options, useRootService, defaultOutbound ->
        val defaultOutboundOption = defaultOutboundRouteOption(defaultOutbound)
        val assignmentByApp = assignments.associateBy { appKey(it.profileId, it.packageName) }
        val serverOptionsById = options
            .filter { it.kind == AppRouteKind.SERVER && it.serverId != null }
            .associateBy { requireNotNull(it.serverId) }
        installed.map { app ->
            val assignment = assignmentByApp[app.appKey]
            val option = app.resolveRouteOption(assignment, defaultOutboundOption, serverOptionsById, useRootService)
            app.copy(
                routeKey = option.key,
                routeKind = option.kind,
                alwaysProxied = useRootService && assignment?.routeAssignment()?.alwaysProxied == true,
                customRouted = option.kind != AppRouteKind.INHERIT ||
                    (useRootService && assignment?.routeAssignment()?.alwaysProxied == true),
                routeTitle = option.title,
                routeDescription = option.description,
            )
        }
    }
        // Joining assignments over every installed app is linear in the size of the app list;
        // keep it off the main dispatcher.
        .flowOn(defaultDispatcher)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val listedApps: StateFlow<List<AppItem>> = combine(
        resolvedInstalledApps,
        appListFilters,
    ) { resolved, filters ->
        resolved
            .filter { filters.showSystemApps || !it.systemApp }
            .filter { filters.showWorkProfileApps || !it.workProfile }
            .sortedWith(AppListComparator)
    }
        .flowOn(defaultDispatcher)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val appListSnapshot: StateFlow<AppListSnapshot> = combine(
        listedApps,
        _searchQuery,
        _profileNames,
    ) { apps, searchQuery, names ->
        val query = searchQuery.trim()
        val matched = if (query.isEmpty()) {
            apps
        } else {
            apps.filter {
                it.name.contains(query, ignoreCase = true) ||
                    it.packageName.contains(query, ignoreCase = true) ||
                    names[it.profileId]?.contains(query, ignoreCase = true) == true ||
                    context.localizedString(if (it.workProfile) R.string.apps_work_profile_label else R.string.apps_personal_profile_label)
                        .contains(query, ignoreCase = true)
            }
        }
        AppListSnapshot(listed = apps, searchMatched = matched)
    }.flowOn(defaultDispatcher)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AppListSnapshot())

    internal val filteredListState: StateFlow<AppsFilteredListState> = routeFilterController.observeFilteredState(
        snapshots = appListSnapshot,
        dispatcher = defaultDispatcher,
    )

    val recentApps: StateFlow<List<AppItem>> = filteredListState
        .map { it.recentApps }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val apps: StateFlow<List<AppItem>> = filteredListState
        .map { it.apps }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun refreshApps() {
        refreshProviderRouting()
        loadApps()
    }

    fun onVisible() {
        refreshProviderRouting()
        if (installedApps.value.isEmpty() && loadAppsJob?.isActive != true) loadApps()
    }

    private fun loadApps() {
        loadAppsJob?.cancel()
        val runId = ++loadAppsRunId
        loadAppsJob = viewModelScope.launch {
            _isLoadingApps.value = true
            _appLoadProgress.value = null
            try {
                val useRoot = settingsRepository.useRootService.first()
                val snapshot = appInventory.loadSnapshotWithProgress(includeRootProfileNames = useRoot) { processed, total ->
                    if (loadAppsRunId == runId) {
                        _appLoadProgress.value = AppLoadProgress(processed, total)
                    }
                }
                _hasWorkProfileApps.value = snapshot.profileIds.size > 1
                _profileNames.value = snapshot.profileNames
                val defaultOption = defaultOutboundRouteOption(effectiveDefaultOutbound.value)
                val apps = snapshot.apps
                    .filterNot { it.packageName == context.packageName }
                    .map { app ->
                        AppItem(
                            appKey = app.appKey,
                            packageName = app.packageName,
                            name = app.name,
                            uid = app.uid,
                            icon = app.icon,
                            systemApp = app.systemApp,
                            profileId = app.profileId,
                            workProfile = app.workProfile,
                            routeKey = defaultOption.key,
                            routeKind = defaultOption.kind,
                            alwaysProxied = false,
                            customRouted = false,
                            routeTitle = defaultOption.title,
                            routeDescription = defaultOption.description,
                            firstInstallTime = app.firstInstallTime,
                        )
                    }
                    .sortedBy { it.name.lowercase() }
                installedApps.value = apps
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Package metadata is optional UI data; keep the previous snapshot on failure.
            } finally {
                if (loadAppsRunId == runId) {
                    loadAppsJob = null
                    _isLoadingApps.value = false
                    _appLoadProgress.value = null
                }
            }
        }
    }

    private fun refreshProviderRouting() {
        if (routingRefreshJob?.isActive == true) return
        routingRefreshJob = viewModelScope.launch {
            try {
                providerRoutingCoordinator.refreshSelectedServer()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Provider refresh is best-effort; the persisted routing remains usable.
            } finally {
                routingRefreshJob = null
            }
        }
    }

    fun setAppRoute(app: AppItem, option: AppRouteOption) {
        viewModelScope.launch {
            routeWriteMutex.withLock {
                val current = appBypassDao.getAll().firstOrNull { it.profileId == app.profileId && it.packageName == app.packageName }
                if (option.kind == AppRouteKind.INHERIT) {
                    if (current != null) {
                        appBypassDao.delete(app.profileId, app.packageName)
                        routingChangeManager.markPendingChanges(PendingRoutingChange.APP_ROUTING)
                    }
                    return@withLock
                }
                val latestAlwaysProxied = current?.routeAssignment()?.alwaysProxied ?: app.alwaysProxied
                val assignment = option.toRouteAssignment()?.copy(
                    alwaysProxied = latestAlwaysProxied && (option.kind == AppRouteKind.DEFAULT || option.kind == AppRouteKind.SERVER),
                ) ?: return@withLock
                appBypassDao.upsert(
                    assignment.toAppBypassEntity(
                        packageName = app.packageName,
                        profileId = app.profileId,
                        uid = app.uid,
                        manual = true,
                    ),
                )
                routingChangeManager.markPendingChanges(PendingRoutingChange.APP_ROUTING)
            }
        }
    }

    fun setAlwaysProxied(app: AppItem, enabled: Boolean) {
        viewModelScope.launch {
            routeWriteMutex.withLock {
                val current = appBypassDao.getAll().firstOrNull { it.profileId == app.profileId && it.packageName == app.packageName }
                val currentRoute = current?.routeAssignment() ?: AppRouteAssignment(AppRouteMode.DefaultSelected)
                // Always proxied only means something for a proxied app, so ticking it on another
                // route proxies the app through the selected server too.
                val route = when {
                    currentRoute.mode == AppRouteMode.DefaultSelected || currentRoute.mode == AppRouteMode.Server -> currentRoute
                    enabled -> AppRouteAssignment(AppRouteMode.DefaultSelected)
                    else -> return@withLock
                }
                appBypassDao.upsert(
                    route.copy(alwaysProxied = enabled).toAppBypassEntity(
                        packageName = app.packageName,
                        profileId = app.profileId,
                        uid = app.uid,
                        manual = route.mode == AppRouteMode.Server || enabled,
                    ),
                )
                routingChangeManager.markPendingChanges(PendingRoutingChange.APP_ROUTING)
            }
        }
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun setShowSystemApps(show: Boolean) {
        _showSystemApps.value = show
    }

    fun setShowWorkProfileApps(show: Boolean) {
        _showWorkProfileApps.value = show
    }

    internal fun selectRouteFilter(filter: AppRouteFilter) = routeFilterController.select(filter)

    fun setAppSpecificServerNoteShown() {
        viewModelScope.launch {
            settingsRepository.setAppSpecificServerNoteShown(true)
        }
    }

    fun switchToManualRouting() {
        viewModelScope.launch {
            settingsRepository.setRoutingPolicyControl(RoutingPolicyControl.User)
        }
    }

    fun bypassAllApps() {
        viewModelScope.launch {
            routeWriteMutex.withLock {
                val apps = installedApps.value
                if (apps.isEmpty()) return@withLock
                val target = buildBypassAllAssignments(apps.toInstalledRecords())
                if (appBypassDao.replaceAllWith { target }) {
                    routingChangeManager.markPendingChanges(PendingRoutingChange.APP_ROUTING)
                }
            }
        }
    }

    fun resetAllToDefault() {
        viewModelScope.launch {
            routeWriteMutex.withLock {
                if (appBypassDao.replaceAllWith { emptyList() }) {
                    routingChangeManager.markPendingChanges(PendingRoutingChange.APP_ROUTING)
                }
            }
        }
    }

    internal suspend fun prepareClipboardImport(rawClipboard: String): AppClipboardImportPreview {
        val installedPackages = installedApps.value.mapTo(mutableSetOf()) { it.packageName }
        return withContext(defaultDispatcher) {
            matchClipboardImport(parseAppClipboardList(rawClipboard), installedPackages)
        }
    }

    internal suspend fun prepareClipboardExport(): AppClipboardExportSummary {
        val apps = resolvedInstalledApps.first { it.isNotEmpty() || installedApps.value.isEmpty() }
        val defaultOutbound = effectiveDefaultOutbound.value
        return withContext(defaultDispatcher) {
            buildAppClipboardExportSummary(apps, defaultOutbound)
        }
    }

    internal suspend fun importAppRoutes(
        matchedPackages: Set<String>,
        action: AppClipboardImportAction,
        proxyOption: AppRouteOption,
        alwaysProxied: Boolean,
        replaceOtherApps: Boolean,
    ): Boolean = viewModelScope.async {
        routeWriteMutex.withLock {
            val apps = installedApps.value
            if (apps.isEmpty() || matchedPackages.isEmpty()) return@withLock false
            val useRootService = effectiveUseRootService.first()
            val targetAssignment = resolveImportTargetAssignment(
                action = action,
                proxyOption = proxyOption,
                alwaysProxied = alwaysProxied,
                useRootService = useRootService,
                defaultOutbound = effectiveDefaultOutbound.value,
            )
            val records = apps.toInstalledRecords()
            val changed = appBypassDao.replaceAllWith { current ->
                buildImportedAppAssignments(
                    installedApps = records,
                    currentAssignments = current,
                    matchedPackages = matchedPackages,
                    targetAssignment = targetAssignment,
                    replaceOtherApps = replaceOtherApps,
                )
            }
            if (changed) {
                routingChangeManager.markPendingChanges(PendingRoutingChange.APP_ROUTING)
            }
            true
        }
    }.await()

    private fun AppItem.resolveRouteOption(
        assignment: AppBypassEntity?,
        defaultOutboundOption: AppRouteOption,
        serverOptionsById: Map<Long, AppRouteOption>,
        useRootService: Boolean,
    ): AppRouteOption {
        if (assignment == null) return defaultOutboundOption
        if (!useRootService) {
            return when (assignment.routeAssignment()) {
                AppRouteAssignment(AppRouteMode.Direct),
                AppRouteAssignment(AppRouteMode.Bypass),
                -> DIRECT_ROUTE_OPTION

                else -> defaultOutboundOption
            }
        }
        return when (val routeAssignment = assignment.routeAssignment()) {
            AppRouteAssignment(AppRouteMode.Direct) -> DIRECT_ROUTE_OPTION

            AppRouteAssignment(AppRouteMode.Bypass) -> BYPASS_ROUTE_OPTION

            AppRouteAssignment(AppRouteMode.DefaultOutbound) -> defaultOutboundOption

            AppRouteAssignment(AppRouteMode.DefaultSelected) -> DEFAULT_ROUTE_OPTION

            else -> {
                val serverId = routeAssignment.serverId ?: return defaultOutboundOption
                serverOptionsById[serverId] ?: AppRouteOption(
                    key = serverRouteKey(serverId),
                    title = AppRouteText.Resource(R.string.apps_route_missing_server_title),
                    description = AppRouteText.Resource(R.string.apps_route_missing_server_description),
                    kind = AppRouteKind.SERVER,
                    serverId = serverId,
                )
            }
        }
    }

    private fun ServerEntity.toRouteOption(): AppRouteOption {
        val config = runCatching { serverRepository.parseConfig(this) }.getOrNull()
        val outboundCount = config?.proxyOutboundCount()
        val description = when {
            outboundCount != null -> AppRouteText.PluralResource(
                resourceId = R.plurals.apps_server_multiconnect_summary,
                quantity = outboundCount,
                arguments = listOf(outboundCount),
            )

            config != null -> AppRouteText.Raw(config.endpointSummary())

            else -> AppRouteText.Resource(
                R.string.apps_server_endpoint_unknown,
                listOf(protocol.lowercase(java.util.Locale.ROOT)),
            )
        }
        return AppRouteOption(
            key = serverRouteKey(id),
            title = AppRouteText.Raw(name),
            description = description,
            kind = AppRouteKind.SERVER,
            serverId = id,
            subscriptionId = subscriptionId,
        )
    }

    companion object {
        private const val INHERIT_ROUTE_KEY = "inherit"
        private const val DEFAULT_ROUTE_KEY = "default"
        private const val DIRECT_ROUTE_KEY = "direct"
        private const val BYPASS_ROUTE_KEY = "bypass"

        val INHERIT_ROUTE_OPTION = AppRouteOption(
            key = INHERIT_ROUTE_KEY,
            title = AppRouteText.Resource(R.string.apps_route_default_outbound_title),
            description = AppRouteText.Resource(R.string.apps_route_default_outbound_description),
            kind = AppRouteKind.INHERIT,
        )
        val DEFAULT_ROUTE_OPTION = AppRouteOption(
            key = DEFAULT_ROUTE_KEY,
            title = AppRouteText.Resource(R.string.apps_route_default_server_title),
            description = AppRouteText.Resource(R.string.apps_route_default_server_description),
            kind = AppRouteKind.DEFAULT,
        )
        val DIRECT_ROUTE_OPTION = AppRouteOption(
            key = DIRECT_ROUTE_KEY,
            title = AppRouteText.Resource(R.string.apps_route_not_proxied_title),
            description = AppRouteText.Resource(R.string.apps_route_not_proxied_description),
            kind = AppRouteKind.DIRECT,
        )
        val BYPASS_ROUTE_OPTION = AppRouteOption(
            key = BYPASS_ROUTE_KEY,
            title = AppRouteText.Resource(R.string.apps_route_bypass_tun_title),
            description = AppRouteText.Resource(R.string.apps_route_bypass_tun_description),
            kind = AppRouteKind.BYPASS,
        )

        fun defaultOutboundRouteOption(outbound: XrayOutbound): AppRouteOption = AppRouteOption(
            key = INHERIT_ROUTE_KEY,
            title = AppRouteText.Resource(
                R.string.apps_route_default_outbound_with_mode,
                listOf(AppRouteText.Resource(outbound.labelResource)),
            ),
            description = AppRouteText.Resource(R.string.apps_route_default_outbound_description),
            kind = AppRouteKind.INHERIT,
        )

        fun serverRouteKey(serverId: Long): String = "server:$serverId"

        private fun AppRouteOption.toRouteAssignment(): AppRouteAssignment? = when (kind) {
            AppRouteKind.INHERIT -> AppRouteAssignment(AppRouteMode.DefaultOutbound)
            AppRouteKind.DEFAULT -> AppRouteAssignment(AppRouteMode.DefaultSelected)
            AppRouteKind.DIRECT -> AppRouteAssignment(AppRouteMode.Direct)
            AppRouteKind.BYPASS -> AppRouteAssignment(AppRouteMode.Bypass)
            AppRouteKind.SERVER -> serverId?.let { AppRouteAssignment(AppRouteMode.Server, it) }
        }
    }
}
