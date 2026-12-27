package com.material.xray.feature.routing.apps

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.LruCache
import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.material.xray.core.android.platform.readClipboardText
import com.material.xray.core.model.RoutingPolicyControl
import com.material.xray.core.model.XrayOutbound
import com.material.xray.core.ui.R
import com.material.xray.core.ui.components.AppAlertDialog
import com.material.xray.core.ui.components.OptionFocusHighlight
import com.material.xray.core.ui.components.ScrollFadeEdges
import com.material.xray.core.ui.components.SelectableOptionRow
import com.material.xray.core.ui.components.SettingsFieldSpacing
import com.material.xray.core.ui.components.ToolbarAction
import com.material.xray.core.ui.text.labelResource
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppBypassContent(active: Boolean, modifier: Modifier = Modifier, viewModel: AppsViewModel = koinViewModel(), contentBottomPadding: Dp = 16.dp, searching: Boolean = false) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val filteredListState by viewModel.filteredListState.collectAsStateWithLifecycle()
    val apps = filteredListState.apps
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val listMode = when {
        !searching -> AppListMode.All
        searchQuery.isBlank() -> AppListMode.Recent
        else -> AppListMode.Results
    }
    val recentApps = filteredListState.recentApps
    val hasWorkProfileApps by viewModel.hasWorkProfileApps.collectAsStateWithLifecycle()
    val showWorkProfileApps by viewModel.showWorkProfileApps.collectAsStateWithLifecycle()
    val showAdvancedOptions by viewModel.showAdvancedOptions.collectAsStateWithLifecycle()
    val effectiveDefaultOutbound by viewModel.effectiveDefaultOutbound.collectAsStateWithLifecycle()
    val profileNames by viewModel.profileNames.collectAsStateWithLifecycle()
    val splitDefaultByProfile = hasWorkProfileApps && showWorkProfileApps
    val isLoadingApps by viewModel.isLoadingApps.collectAsStateWithLifecycle()
    val hasLoadedApps by viewModel.hasLoadedApps.collectAsStateWithLifecycle()
    val appLoadProgress by viewModel.appLoadProgress.collectAsStateWithLifecycle()
    val routeFilter = filteredListState.routeFilter
    val routeFilterChips = filteredListState.routeFilterChips
    val routingPolicyControl by viewModel.routingPolicyControl.collectAsStateWithLifecycle()
    val automaticRoutingProviderName by viewModel.automaticRoutingProviderName.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val density = LocalDensity.current
    val iconSize = 40.dp
    val iconPixelSize = remember(density) { with(density) { iconSize.roundToPx() } }
    val iconCache = remember(iconPixelSize) { LruCache<String, ImageBitmap>(APP_ICON_CACHE_SIZE) }
    var editingApp by remember { mutableStateOf<AppItem?>(null) }
    val pullToRefreshState = rememberPullToRefreshState()
    val showInitialLoading = isLoadingApps && !hasLoadedApps

    val currentActive by rememberUpdatedState(active)
    LaunchedEffect(active) {
        if (active) viewModel.onVisible()
    }
    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START && currentActive) {
                viewModel.onVisible()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val isRefreshing = isLoadingApps && !showInitialLoading
    // On TV, focus scrolls the list as if it were dragged, which reads as a pull that never ends at the
    // top. Without touch the header's refresh button does the job.
    Box(
        modifier = modifier
            .fillMaxSize()
            .pullToRefresh(
                isRefreshing = isRefreshing,
                state = pullToRefreshState,
                enabled = LocalInputModeManager.current.inputMode == InputMode.Touch,
                onRefresh = { if (!isLoadingApps) viewModel.refreshApps() },
            ),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            if (showInitialLoading) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CircularProgressIndicator()
                        Text(
                            text = appLoadProgress?.let { progress ->
                                stringResource(R.string.apps_loading_progress, progress.processed, progress.total)
                            } ?: stringResource(R.string.apps_finding_apps),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                return@Column
            }

            if (routingPolicyControl == RoutingPolicyControl.SubscriptionProvider) {
                SubscriptionRoutingBanner(automaticRoutingProviderName)
            }

            if (routeFilterChips.isNotEmpty()) {
                AppRouteFilterRow(
                    chips = routeFilterChips,
                    selectedFilter = routeFilter,
                    onSelectFilter = viewModel::selectRouteFilter,
                )
            }

            BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxWidth()) {
                val routeWidthLimit = ((maxWidth - 32.dp) * 0.45f).coerceAtLeast(28.dp)
                val currentVisibleApps = if (listMode == AppListMode.Recent) recentApps else apps
                AnimatedContent(
                    targetState = AppListViewSlice(listMode, routeFilter, currentVisibleApps),
                    transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(180)) },
                    contentKey = { slice -> slice.mode to slice.filter },
                    label = "appsListTransition",
                ) { slice ->
                    val listState = rememberLazyListState()
                    LaunchedEffect(searchQuery) { listState.scrollToItem(0) }
                    val groupedApps = remember(slice.apps, slice.mode, splitDefaultByProfile) {
                        slice.apps.groupBy { if (slice.mode == AppListMode.All) it.listGroupKey(splitDefaultByProfile) else null }
                    }
                    LazyColumn(state = listState, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = contentBottomPadding)) {
                        if (slice.mode == AppListMode.All) {
                            item(key = "listTopAnchor", contentType = "anchor") {}
                        }
                        if (slice.mode == AppListMode.Recent) {
                            item(key = "recentHeading", contentType = "section") {
                                AppSectionHeading(stringResource(R.string.apps_recently_installed), showDivider = false)
                            }
                        }
                        if (slice.apps.isEmpty()) {
                            item(key = "empty", contentType = "empty") {
                                Text(
                                    stringResource(R.string.apps_no_results),
                                    modifier = Modifier.fillMaxWidth().padding(24.dp),
                                    textAlign = TextAlign.Center,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        groupedApps.forEach { (group, sectionApps) ->
                            if (group != null) {
                                item(key = group.itemKey, contentType = "section") {
                                    AppSectionHeading(
                                        appGroupHeadingTitle(group, showAdvancedOptions, profileNames, effectiveDefaultOutbound),
                                        Modifier.animateItem(fadeInSpec = tween(180), fadeOutSpec = tween(180), placementSpec = null),
                                    )
                                }
                            }
                            items(
                                items = sectionApps,
                                key = { it.appKey },
                                contentType = { "app" },
                            ) { app ->
                                AppBypassRow(
                                    app = app,
                                    iconCache = iconCache,
                                    iconSize = iconSize,
                                    iconPixelSize = iconPixelSize,
                                    routeWidthLimit = routeWidthLimit,
                                    modifier = Modifier.animateItem(fadeInSpec = tween(180), fadeOutSpec = tween(180), placementSpec = null),
                                    onClick = {
                                        focusManager.clearFocus(force = true)
                                        keyboard?.hide()
                                        editingApp = app
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
        PullToRefreshDefaults.Indicator(
            state = pullToRefreshState,
            isRefreshing = isRefreshing,
            modifier = Modifier.align(Alignment.TopCenter),
        )
    }

    editingApp?.let { app ->
        val routeOptions by viewModel.routeOptions.collectAsStateWithLifecycle()
        val alwaysProxiedAvailable by viewModel.alwaysProxiedAvailable.collectAsStateWithLifecycle()
        val appSpecificServerNoteShown by viewModel.appSpecificServerNoteShown.collectAsStateWithLifecycle()
        val providerAppRouting by viewModel.providerAppRouting.collectAsStateWithLifecycle()
        AppRouteEditor(
            app = app,
            routeOptions = routeOptions,
            alwaysProxiedAvailable = alwaysProxiedAvailable,
            appSpecificServerNoteShown = appSpecificServerNoteShown,
            routingPolicyControl = routingPolicyControl,
            automaticRoutingProviderName = automaticRoutingProviderName,
            providerManaged = providerAppRouting?.assignmentModeFor(app.packageName) != null,
            onAppChange = { editingApp = it },
            onSetRoute = viewModel::setAppRoute,
            onAlwaysProxiedChange = viewModel::setAlwaysProxied,
            onSwitchToManual = viewModel::switchToManualRouting,
            onAcknowledgeServerNote = viewModel::setAppSpecificServerNoteShown,
        )
    }
}

@Composable
private fun AppBypassRow(
    app: AppItem,
    iconCache: LruCache<String, ImageBitmap>,
    iconSize: Dp,
    iconPixelSize: Int,
    routeWidthLimit: Dp,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 72.dp)
            .semantics(mergeDescendants = true) {}
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        rememberAppIconBitmap(iconCache, app, iconPixelSize)?.let { bitmap ->
            Image(
                bitmap = bitmap,
                contentDescription = null,
                modifier = Modifier.padding(end = 4.dp).size(iconSize),
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(app.name, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = app.packageName,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.widthIn(max = routeWidthLimit).width(IntrinsicSize.Max),
        ) {
            Text(
                text = when {
                    app.alwaysProxied && app.routeKind == AppRouteKind.SERVER ->
                        stringResource(R.string.apps_always_proxied_with_server, app.routeTitle.resolve(context))
                    app.alwaysProxied -> stringResource(R.string.apps_route_always_proxied_title)
                    else -> app.routeTitle.resolve(context)
                },
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.End,
                modifier = Modifier.weight(1f, fill = false),
            )
            Icon(
                imageVector = Icons.Default.ArrowDropDown,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
        }
    }
}

private data class AppListViewSlice(
    val mode: AppListMode,
    val filter: AppRouteFilter,
    val apps: List<AppItem>,
)

@Composable
private fun AppRouteFilterRow(
    chips: List<AppRouteFilterChip>,
    selectedFilter: AppRouteFilter,
    onSelectFilter: (AppRouteFilter) -> Unit,
) {
    val rowState = rememberLazyListState()
    LazyRow(
        state = rowState,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .nestedScroll(ConsumeHorizontalOverscroll)
            .horizontalScrollFadeEdges(rowState, fadeWidth = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(
            items = chips,
            key = { it.filter.name },
            contentType = { "routeFilterChip" },
        ) { chip ->
            val selected = chip.filter == selectedFilter
            val label = stringResource(chip.filter.labelResource)
            FilterChip(
                selected = selected,
                onClick = { onSelectFilter(chip.filter) },
                modifier = Modifier.animateItem(placementSpec = null),
                label = {
                    Text(
                        text = stringResource(R.string.apps_filter_chip_with_count, label, chip.count),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
            )
        }
    }
}

private object ConsumeHorizontalOverscroll : NestedScrollConnection {
    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset = Offset(x = available.x, y = 0f)

    override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity = Velocity(x = available.x, y = 0f)
}

private fun Modifier.horizontalScrollFadeEdges(
    state: LazyListState,
    fadeWidth: Dp,
): Modifier = this
    .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
    .drawWithContent {
        drawContent()
        val fadePx = fadeWidth.toPx().coerceAtMost(size.width / 2f)
        if (fadePx <= 0f || size.width <= 0f) return@drawWithContent
        val startFade = startScrollFadeFraction(state, fadePx)
        val endFade = endScrollFadeFraction(state, fadePx)
        val leftFade = if (layoutDirection == LayoutDirection.Rtl) endFade else startFade
        val rightFade = if (layoutDirection == LayoutDirection.Rtl) startFade else endFade
        if (leftFade > 0f) {
            val leftPx = fadePx * leftFade
            drawRect(
                brush = Brush.horizontalGradient(
                    0f to Color.Transparent,
                    1f to Color.Black,
                    startX = 0f,
                    endX = leftPx,
                ),
                size = size.copy(width = leftPx),
                blendMode = BlendMode.DstIn,
            )
        }
        if (rightFade > 0f) {
            val rightPx = fadePx * rightFade
            drawRect(
                brush = Brush.horizontalGradient(
                    0f to Color.Black,
                    1f to Color.Transparent,
                    startX = size.width - rightPx,
                    endX = size.width,
                ),
                topLeft = Offset(size.width - rightPx, 0f),
                size = size.copy(width = rightPx),
                blendMode = BlendMode.DstIn,
            )
        }
    }

private fun startScrollFadeFraction(state: LazyListState, fadePx: Float): Float {
    if (!state.canScrollBackward) return 0f
    if (state.firstVisibleItemIndex > 0) return 1f
    return (state.firstVisibleItemScrollOffset / fadePx).coerceIn(0f, 1f)
}

private fun endScrollFadeFraction(state: LazyListState, fadePx: Float): Float {
    if (!state.canScrollForward) return 0f
    val layoutInfo = state.layoutInfo
    val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull() ?: return 0f
    if (lastVisible.index < layoutInfo.totalItemsCount - 1) return 1f
    val remainingPx = (lastVisible.offset + lastVisible.size - layoutInfo.viewportEndOffset).coerceAtLeast(0)
    return (remainingPx / fadePx).coerceIn(0f, 1f)
}

@Composable
private fun rememberAppIconBitmap(
    iconCache: LruCache<String, ImageBitmap>,
    app: AppItem,
    iconPixelSize: Int,
): ImageBitmap? = remember(app.appKey, app.icon, iconPixelSize) {
    val drawable = app.icon ?: return@remember null
    val cacheKey = "${app.appKey}:${System.identityHashCode(drawable)}"
    iconCache.get(cacheKey) ?: drawable.toBitmap(iconPixelSize, iconPixelSize).asImageBitmap().also {
        iconCache.put(cacheKey, it)
    }
}

@Composable
private fun appGroupHeadingTitle(
    group: AppListGroupKey,
    showAdvancedOptions: Boolean,
    profileNames: Map<Int, String>,
    defaultOutbound: XrayOutbound,
): String {
    val sectionTitle = if (group.section == AppListSection.DefaultOutbound) {
        stringResource(
            R.string.apps_route_default_outbound_with_mode,
            stringResource(defaultOutbound.labelResource),
        )
    } else {
        stringResource(group.section.titleResource)
    }
    val profileId = group.profileId ?: return sectionTitle
    return if (showAdvancedOptions) {
        val profileName = profileNames[profileId] ?: stringResource(
            if (group.workProfile) R.string.apps_work_profile_short_label else R.string.apps_personal_profile_label,
        )
        stringResource(R.string.apps_section_with_profile, sectionTitle, profileName, profileId)
    } else {
        val profileName = stringResource(
            if (group.workProfile) R.string.apps_work_profile_label else R.string.apps_personal_profile_label,
        )
        stringResource(R.string.apps_section_with_profile_simple, sectionTitle, profileName)
    }
}

@Composable
private fun AppSectionHeading(title: String, modifier: Modifier = Modifier, showDivider: Boolean = true) {
    Row(
        modifier = modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        if (showDivider) HorizontalDivider(modifier = Modifier.weight(1f))
    }
}

@Composable
private fun AppRouteEditor(
    app: AppItem,
    routeOptions: List<AppRouteOption>,
    alwaysProxiedAvailable: Boolean,
    appSpecificServerNoteShown: Boolean,
    routingPolicyControl: RoutingPolicyControl,
    automaticRoutingProviderName: String?,
    providerManaged: Boolean,
    onAppChange: (AppItem?) -> Unit,
    onSetRoute: (AppItem, AppRouteOption) -> Unit,
    onAlwaysProxiedChange: (AppItem, Boolean) -> Unit,
    onSwitchToManual: () -> Unit,
    onAcknowledgeServerNote: () -> Unit,
) {
    val visibleRouteOptions = remember(routeOptions) {
        if (routeOptions.count { it.kind == AppRouteKind.SERVER } == 1) {
            routeOptions.filterNot { it.kind == AppRouteKind.SERVER }
        } else {
            routeOptions
        }
    }
    var pendingProviderEdit by remember { mutableStateOf<ProviderManagedAppEdit?>(null) }
    var pendingSpecificServerRoute by remember { mutableStateOf<AppRouteSelection?>(null) }

    fun applyRouteSelection(target: AppItem, option: AppRouteOption) {
        onSetRoute(target, option)
        onAppChange(target.withSelectedRoute(option))
    }

    fun selectRoute(target: AppItem, option: AppRouteOption) {
        if (option.kind == AppRouteKind.SERVER && !appSpecificServerNoteShown) {
            pendingSpecificServerRoute = AppRouteSelection(target, option)
        } else {
            applyRouteSelection(target, option)
        }
    }

    fun applyAlwaysProxied(target: AppItem, enabled: Boolean) {
        onAlwaysProxiedChange(target, enabled)
        val proxied = target.routeKind == AppRouteKind.DEFAULT || target.routeKind == AppRouteKind.SERVER
        onAppChange(
            if (proxied || !enabled) {
                target.copy(alwaysProxied = enabled)
            } else {
                target.copy(alwaysProxied = true).withSelectedRoute(AppsViewModel.DEFAULT_ROUTE_OPTION)
            },
        )
    }

    fun applyEdit(edit: ProviderManagedAppEdit) {
        when (edit) {
            is ProviderManagedAppEdit.Route -> selectRoute(edit.app, edit.option)
            is ProviderManagedAppEdit.AlwaysProxied -> applyAlwaysProxied(edit.app, edit.enabled)
        }
    }

    // Only apps the provider assigns a route to need automatic updates turned off before editing.
    fun requestEdit(edit: ProviderManagedAppEdit) {
        if (providerManaged) {
            pendingProviderEdit = edit
        } else {
            applyEdit(edit)
        }
    }

    LaunchedEffect(routingPolicyControl) {
        if (routingPolicyControl == RoutingPolicyControl.User) {
            pendingProviderEdit?.let { edit ->
                pendingProviderEdit = null
                applyEdit(edit)
            }
        }
    }

    AppRoutePickerDialog(
        app = app,
        routeOptions = visibleRouteOptions,
        singleServerRouteHidden = visibleRouteOptions.size != routeOptions.size,
        showAlwaysProxied = alwaysProxiedAvailable,
        onDismiss = { onAppChange(null) },
        onAlwaysProxiedChange = { enabled -> requestEdit(ProviderManagedAppEdit.AlwaysProxied(app, enabled)) },
        onSelect = { option -> requestEdit(ProviderManagedAppEdit.Route(app, option)) },
    )

    if (pendingProviderEdit != null) {
        AutomaticRoutingDialog(
            providerName = automaticRoutingProviderName,
            onDismiss = { pendingProviderEdit = null },
            onSwitchToManual = onSwitchToManual,
        )
    }

    pendingSpecificServerRoute?.let { selection ->
        SpecificServerRouteNoteDialog(
            onDismiss = { pendingSpecificServerRoute = null },
            onConfirm = {
                onAcknowledgeServerNote()
                applyRouteSelection(selection.app, selection.option)
                pendingSpecificServerRoute = null
            },
        )
    }
}

@Composable
private fun SubscriptionRoutingBanner(providerName: String?) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Default.Info,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = providerName?.let {
                    stringResource(R.string.apps_routing_managed_by_provider, it)
                } ?: stringResource(R.string.apps_routing_managed_by_selected_subscription),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
internal fun appRoutingToolbarActions(viewModel: AppsViewModel = koinViewModel()): List<ToolbarAction> {
    val context = LocalContext.current
    val resources = LocalResources.current
    val coroutineScope = rememberCoroutineScope()
    val showSystemApps by viewModel.showSystemApps.collectAsStateWithLifecycle()
    val showWorkProfileApps by viewModel.showWorkProfileApps.collectAsStateWithLifecycle()
    val hasWorkProfileApps by viewModel.hasWorkProfileApps.collectAsStateWithLifecycle()
    val isLoadingApps by viewModel.isLoadingApps.collectAsStateWithLifecycle()
    val hasLoadedApps by viewModel.hasLoadedApps.collectAsStateWithLifecycle()
    val routeOptions by viewModel.routeOptions.collectAsStateWithLifecycle()
    val alwaysProxiedAvailable by viewModel.alwaysProxiedAvailable.collectAsStateWithLifecycle()
    val routingPolicyControl by viewModel.routingPolicyControl.collectAsStateWithLifecycle()
    val automaticRoutingProviderName by viewModel.automaticRoutingProviderName.collectAsStateWithLifecycle()
    var pendingBulkAction by remember { mutableStateOf<BulkAppRouteAction?>(null) }
    var pendingAutomaticBulkAction by remember { mutableStateOf<BulkAppRouteAction?>(null) }
    var pendingImportPreview by remember { mutableStateOf<AppClipboardImportPreview.Ready?>(null) }
    var pendingAutomaticImportPreview by remember { mutableStateOf<AppClipboardImportPreview.Ready?>(null) }
    var pendingExportSummary by remember { mutableStateOf<AppClipboardExportSummary?>(null) }

    LaunchedEffect(routingPolicyControl) {
        if (routingPolicyControl == RoutingPolicyControl.User) {
            pendingAutomaticBulkAction?.let { action ->
                pendingAutomaticBulkAction = null
                pendingBulkAction = action
            }
            pendingAutomaticImportPreview?.let { preview ->
                pendingAutomaticImportPreview = null
                pendingImportPreview = preview
            }
        }
    }

    fun requestBulkAction(action: BulkAppRouteAction) {
        if (routingPolicyControl == RoutingPolicyControl.SubscriptionProvider) {
            pendingAutomaticBulkAction = action
        } else {
            pendingBulkAction = action
        }
    }

    fun requestImportFromClipboard() {
        val rawText = context.readClipboardText()
        if (rawText == null) {
            Toast.makeText(context, R.string.apps_import_clipboard_empty, Toast.LENGTH_SHORT).show()
            return
        }
        coroutineScope.launch {
            when (val preview = viewModel.prepareClipboardImport(rawText)) {
                AppClipboardImportPreview.EmptyClipboard -> {
                    Toast.makeText(context, R.string.apps_import_clipboard_empty, Toast.LENGTH_SHORT).show()
                }

                is AppClipboardImportPreview.NoMatchingInstalledApps -> {
                    Toast.makeText(context, R.string.apps_import_no_matching_apps, Toast.LENGTH_SHORT).show()
                }

                is AppClipboardImportPreview.Ready -> {
                    if (routingPolicyControl == RoutingPolicyControl.SubscriptionProvider) {
                        pendingAutomaticImportPreview = preview
                    } else {
                        pendingImportPreview = preview
                    }
                }
            }
        }
    }

    val actions = listOf(
        ToolbarAction("refreshApps", R.drawable.refresh_24px, stringResource(R.string.apps_refresh), enabled = !isLoadingApps, onClick = viewModel::refreshApps),
        ToolbarAction("appsMenu", R.drawable.more_horiz_24px, stringResource(R.string.apps_routing_menu), menu = { closeMenu ->
            DropdownMenuItem(
                text = { Text(stringResource(R.string.apps_reset_to_defaults)) },
                enabled = !isLoadingApps,
                onClick = {
                    closeMenu()
                    requestBulkAction(BulkAppRouteAction.ResetToDefaults)
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.apps_bypass_all)) },
                enabled = !isLoadingApps && hasLoadedApps,
                onClick = {
                    closeMenu()
                    requestBulkAction(BulkAppRouteAction.BypassAllApps)
                },
            )
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text(stringResource(R.string.apps_import_from_clipboard)) },
                enabled = !isLoadingApps && hasLoadedApps,
                onClick = {
                    closeMenu()
                    requestImportFromClipboard()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.apps_export_to_clipboard)) },
                enabled = !isLoadingApps && hasLoadedApps,
                onClick = {
                    closeMenu()
                    coroutineScope.launch {
                        pendingExportSummary = viewModel.prepareClipboardExport()
                    }
                },
            )
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text(stringResource(R.string.apps_show_system)) },
                trailingIcon = {
                    Checkbox(
                        checked = showSystemApps,
                        onCheckedChange = null,
                    )
                },
                onClick = {
                    closeMenu()
                    viewModel.setShowSystemApps(!showSystemApps)
                },
            )
            if (hasWorkProfileApps) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.apps_show_work_profile)) },
                    trailingIcon = {
                        Checkbox(
                            checked = showWorkProfileApps,
                            onCheckedChange = null,
                        )
                    },
                    onClick = {
                        closeMenu()
                        viewModel.setShowWorkProfileApps(!showWorkProfileApps)
                    },
                )
            }
        }),
    )

    if (pendingAutomaticBulkAction != null || pendingAutomaticImportPreview != null) {
        AutomaticRoutingDialog(
            providerName = automaticRoutingProviderName,
            onDismiss = {
                pendingAutomaticBulkAction = null
                pendingAutomaticImportPreview = null
            },
            onSwitchToManual = {
                viewModel.switchToManualRouting()
            },
        )
    }

    pendingBulkAction?.let { action ->
        BulkAppRouteConfirmationDialog(
            action = action,
            onDismiss = { pendingBulkAction = null },
            onConfirm = {
                when (action) {
                    BulkAppRouteAction.ResetToDefaults -> viewModel.resetAllToDefault()
                    BulkAppRouteAction.BypassAllApps -> viewModel.bypassAllApps()
                }
                pendingBulkAction = null
            },
        )
    }

    pendingImportPreview?.let { preview ->
        ImportAppRoutesDialog(
            preview = preview,
            routeOptions = routeOptions,
            alwaysProxiedAvailable = alwaysProxiedAvailable,
            onDismiss = { pendingImportPreview = null },
            onConfirm = { action, proxyOption, alwaysProxied, replaceOtherApps ->
                val packages = preview.matchedPackages
                pendingImportPreview = null
                coroutineScope.launch {
                    if (
                        viewModel.importAppRoutes(
                            matchedPackages = packages.toSet(),
                            action = action,
                            proxyOption = proxyOption,
                            alwaysProxied = alwaysProxied,
                            replaceOtherApps = replaceOtherApps,
                        )
                    ) {
                        Toast.makeText(
                            context,
                            resources.getQuantityString(R.plurals.apps_import_success, packages.size, packages.size),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            },
        )
    }

    pendingExportSummary?.let { summary ->
        ExportAppRoutesDialog(
            summary = summary,
            onDismiss = { pendingExportSummary = null },
            onConfirm = { category ->
                val packages = summary.packagesFor(category)
                val exported = formatAppClipboardExport(packages)
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                clipboard?.setPrimaryClip(
                    ClipData.newPlainText(
                        resources.getString(R.string.apps_export_clipboard_label),
                        exported,
                    ),
                )
                Toast.makeText(
                    context,
                    resources.getQuantityString(R.plurals.apps_export_success, packages.size, packages.size),
                    Toast.LENGTH_SHORT,
                ).show()
                pendingExportSummary = null
            },
        )
    }
    return actions
}

private enum class BulkAppRouteAction {
    ResetToDefaults,
    BypassAllApps,
}

private sealed interface ProviderManagedAppEdit {
    val app: AppItem

    data class Route(override val app: AppItem, val option: AppRouteOption) : ProviderManagedAppEdit
    data class AlwaysProxied(override val app: AppItem, val enabled: Boolean) : ProviderManagedAppEdit
}

private data class AppRouteSelection(
    val app: AppItem,
    val option: AppRouteOption,
)

private fun AppItem.withSelectedRoute(option: AppRouteOption): AppItem {
    val forceProxy = alwaysProxied && (option.kind == AppRouteKind.DEFAULT || option.kind == AppRouteKind.SERVER)
    return copy(
        routeKey = option.key,
        routeKind = option.kind,
        alwaysProxied = forceProxy,
        customRouted = option.kind != AppRouteKind.INHERIT || forceProxy,
        routeTitle = option.title,
        routeDescription = option.description,
    )
}

@Composable
private fun AutomaticRoutingDialog(
    providerName: String?,
    onDismiss: () -> Unit,
    onSwitchToManual: () -> Unit,
) {
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(R.string.apps_routing_automatic_title),
                modifier = Modifier.fillMaxWidth(),
            )
        },
        text = {
            Text(
                providerName?.let {
                    stringResource(R.string.apps_routing_automatic_provider_description, it)
                } ?: stringResource(R.string.apps_routing_automatic_selected_subscription_description),
            )
        },
        confirmButton = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onDismiss,
                    shape = CircleShape,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.apps_leave_as_is))
                }
                OutlinedButton(
                    onClick = onSwitchToManual,
                    shape = CircleShape,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.apps_switch_to_manual_mode))
                }
            }
        },
    )
}

@Composable
private fun SpecificServerRouteNoteDialog(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.apps_specific_server_routing_title)) },
        text = {
            Text(stringResource(R.string.apps_specific_server_routing_description))
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.apps_ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.apps_cancel))
            }
        },
    )
}

@Composable
private fun BulkAppRouteConfirmationDialog(
    action: BulkAppRouteAction,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val title = when (action) {
        BulkAppRouteAction.ResetToDefaults -> stringResource(R.string.apps_reset_to_defaults_title)
        BulkAppRouteAction.BypassAllApps -> stringResource(R.string.apps_bypass_all_title)
    }
    val description = when (action) {
        BulkAppRouteAction.ResetToDefaults -> stringResource(R.string.apps_reset_to_defaults_description)
        BulkAppRouteAction.BypassAllApps -> stringResource(R.string.apps_bypass_all_description)
    }

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(description) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.apps_ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.apps_cancel))
            }
        },
    )
}

@Composable
private fun AppRoutePickerDialog(
    app: AppItem,
    routeOptions: List<AppRouteOption>,
    singleServerRouteHidden: Boolean,
    showAlwaysProxied: Boolean,
    onDismiss: () -> Unit,
    onAlwaysProxiedChange: (Boolean) -> Unit,
    onSelect: (AppRouteOption) -> Unit,
) {
    val query = remember(app.appKey) { TextFieldState() }
    val presetOptions = remember(routeOptions) { routeOptions.filter { it.kind != AppRouteKind.SERVER } }
    val allServerOptions = remember(routeOptions) { routeOptions.filter { it.kind == AppRouteKind.SERVER } }
    val serverOptions = rememberFilteredServerOptions(allServerOptions, query)

    AppAlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.apps_close))
            }
        },
        title = { Text(stringResource(R.string.apps_route_title, app.name)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(SettingsFieldSpacing)) {
                Box(modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                    LazyColumn(modifier = Modifier.fillMaxWidth()) {
                        items(
                            items = presetOptions,
                            key = { it.key },
                            contentType = { "routeOption" },
                        ) { option ->
                            RouteOptionRow(
                                option = option,
                                selected = option.key == app.routeKey ||
                                    (singleServerRouteHidden && app.routeKind == AppRouteKind.SERVER && option.kind == AppRouteKind.DEFAULT),
                                onSelect = { onSelect(option) },
                            )
                        }
                        if (showAlwaysProxied) {
                            item(key = "alwaysProxied", contentType = "alwaysProxied") {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable(
                                            interactionSource = null,
                                            indication = OptionFocusHighlight,
                                        ) { onAlwaysProxiedChange(!app.alwaysProxied) }
                                        .padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Checkbox(checked = app.alwaysProxied, onCheckedChange = null)
                                    Column(modifier = Modifier.padding(start = 8.dp)) {
                                        Text(stringResource(R.string.apps_route_always_proxied_title))
                                        Text(
                                            stringResource(R.string.apps_route_always_proxied_description),
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                }
                            }
                        }
                        if (allServerOptions.isNotEmpty()) {
                            item(contentType = "routeOptionDivider") {
                                HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
                            }
                            item(key = "serverHeading", contentType = "serverHeading") {
                                Text(
                                    stringResource(R.string.apps_route_specific_server_heading),
                                    style = MaterialTheme.typography.titleSmall,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                                )
                            }
                        }
                        serverRoutePickerItems(
                            serverOptions = serverOptions,
                            query = query,
                            showSearch = allServerOptions.isNotEmpty() && routeOptions.size > 8,
                            isSelected = { option ->
                                option.key == app.routeKey ||
                                    (singleServerRouteHidden && app.routeKind == AppRouteKind.SERVER && option.kind == AppRouteKind.DEFAULT)
                            },
                            onSelect = onSelect,
                        )
                    }
                    ScrollFadeEdges(fadeColor = AlertDialogDefaults.containerColor)
                }
            }
        },
    )
}

@Composable
private fun RouteOptionRow(
    option: AppRouteOption,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    val context = LocalContext.current
    SelectableOptionRow(
        title = option.title.resolve(context),
        description = option.description.resolve(context),
        selected = selected,
        onSelect = onSelect,
    )
}

internal fun AppRouteText.resolve(context: Context): String = when (this) {
    is AppRouteText.Resource -> context.getString(
        resourceId,
        *arguments.map { arg -> if (arg is AppRouteText) arg.resolve(context) else arg }.toTypedArray(),
    )

    is AppRouteText.PluralResource -> context.resources.getQuantityString(
        resourceId,
        quantity,
        *arguments.map { arg -> if (arg is AppRouteText) arg.resolve(context) else arg }.toTypedArray(),
    )

    is AppRouteText.Raw -> value
}

private enum class AppListMode { All, Recent, Results }

private const val APP_ICON_CACHE_SIZE = 96
