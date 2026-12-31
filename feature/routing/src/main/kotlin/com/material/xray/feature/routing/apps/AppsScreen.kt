package com.material.xray.feature.routing.apps

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.LruCache
import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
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
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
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
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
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
import com.material.xray.core.database.entity.AppRouteAssignment
import com.material.xray.core.database.entity.AppRouteMode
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
                AppsInitialLoadingState(appLoadProgress = appLoadProgress)
                return@Column
            }

            if (routingPolicyControl == RoutingPolicyControl.SubscriptionProvider) {
                SubscriptionRoutingBanner(automaticRoutingProviderName)
            }

            var filterRowHeightPx by remember(density) { mutableIntStateOf(with(density) { 48.dp.roundToPx() }) }
            val listTopPadding = if (routeFilterChips.isNotEmpty()) {
                with(density) { filterRowHeightPx.toDp() }
            } else {
                0.dp
            }

            BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxWidth()) {
                val routeWidthLimit = ((maxWidth - 32.dp) * 0.45f).coerceAtLeast(28.dp)
                val currentVisibleApps = if (listMode == AppListMode.Recent) recentApps else apps
                AnimatedContent(
                    targetState = AppListViewSlice(listMode, routeFilter, currentVisibleApps),
                    transitionSpec = {
                        fadeIn(tween(LIST_TRANSITION_MS)) togetherWith fadeOut(tween(LIST_TRANSITION_MS))
                    },
                    contentKey = { slice -> slice.mode to slice.filter },
                    label = "appsListTransition",
                ) { slice ->
                    val mode = slice.mode
                    val visibleApps = slice.apps
                    val listState = rememberLazyListState()
                    LaunchedEffect(searchQuery) {
                        if (mode == AppListMode.Results) listState.scrollToItem(0)
                    }
                    val groupedApps = remember(visibleApps, mode, splitDefaultByProfile) {
                        visibleApps.groupBy { if (mode == AppListMode.All) it.listGroupKey(splitDefaultByProfile) else null }
                    }
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(top = listTopPadding, bottom = contentBottomPadding),
                    ) {
                        if (mode == AppListMode.All) {
                            // Keeps scroll anchored at the top when the first custom route inserts a new
                            // section above DefaultOutbound.
                            item(key = "listTopAnchor", contentType = "anchor") {}
                        }
                        if (mode == AppListMode.Recent) {
                            item(key = "recentHeading", contentType = "section") {
                                AppSectionHeading(stringResource(R.string.apps_recently_installed), showDivider = false)
                            }
                        }
                        if (visibleApps.isEmpty()) {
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
                                        Modifier.animateItem(
                                            fadeInSpec = tween(LIST_TRANSITION_MS),
                                            fadeOutSpec = tween(LIST_TRANSITION_MS),
                                            placementSpec = null,
                                        ),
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
                                    modifier = Modifier.animateItem(
                                        fadeInSpec = tween(LIST_TRANSITION_MS),
                                        fadeOutSpec = tween(LIST_TRANSITION_MS),
                                        placementSpec = null,
                                    ),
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
                if (routeFilterChips.isNotEmpty()) {
                    AppRouteFilterRow(
                        chips = routeFilterChips,
                        selectedFilter = routeFilter,
                        onSelectFilter = viewModel::selectRouteFilter,
                        onRowHeightChange = { filterRowHeightPx = it },
                        modifier = Modifier.align(Alignment.TopCenter),
                    )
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
        val providerAppRouting by viewModel.providerAppRouting.collectAsStateWithLifecycle()
        AppRouteEditor(
            app = app,
            routeOptions = routeOptions,
            alwaysProxiedAvailable = alwaysProxiedAvailable,
            effectiveDefaultOutbound = effectiveDefaultOutbound,
            routingPolicyControl = routingPolicyControl,
            automaticRoutingProviderName = automaticRoutingProviderName,
            providerManaged = providerAppRouting?.assignmentModeFor(app.packageName) != null,
            onDismiss = { editingApp = null },
            onSetRouteAssignment = viewModel::setAppRouteAssignment,
            onSwitchToManual = viewModel::switchToManualRouting,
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
                text = appRouteRowSummary(app, context),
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

@Composable
private fun appRouteRowSummary(app: AppItem, context: Context): String = when {
    app.routeKind == AppRouteKind.INHERIT_SERVER ->
        stringResource(R.string.apps_default_with_server, app.routeTitle.resolve(context))

    app.routeKind == AppRouteKind.SERVER && app.alwaysProxied ->
        stringResource(R.string.apps_server_without_rules, app.routeTitle.resolve(context))

    app.routeKind == AppRouteKind.DEFAULT && app.alwaysProxied ->
        stringResource(R.string.apps_proxy_without_rules)

    app.routeKind == AppRouteKind.DEFAULT ->
        stringResource(R.string.apps_route_proxy_title)

    app.routeKind == AppRouteKind.INHERIT ->
        stringResource(R.string.apps_filter_default)

    else -> app.routeTitle.resolve(context)
}

private val ConsumeHorizontalOverscroll = object : NestedScrollConnection {
    override fun onPostScroll(
        consumed: Offset,
        available: Offset,
        source: NestedScrollSource,
    ): Offset = Offset(x = available.x, y = 0f)

    override suspend fun onPostFling(
        consumed: Velocity,
        available: Velocity,
    ): Velocity = Velocity(x = available.x, y = 0f)
}

@Composable
private fun AppsInitialLoadingState(
    appLoadProgress: AppLoadProgress?,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier.fillMaxSize(),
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
}

@Composable
private fun AppRouteFilterRow(
    chips: List<AppRouteFilterChip>,
    selectedFilter: AppRouteFilter,
    onSelectFilter: (AppRouteFilter) -> Unit,
    onRowHeightChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val rowState = rememberLazyListState()
    val surfaceColor = MaterialTheme.colorScheme.surface
    val density = LocalDensity.current
    val labelLineHeight = MaterialTheme.typography.labelLarge.lineHeight
    val chipPillHeight = remember(density, labelLineHeight) {
        val textHeight = with(density) { if (labelLineHeight.isSp) labelLineHeight.toDp() else 20.dp }
        maxOf(FilterChipDefaults.Height, textHeight + 12.dp)
    }
    val fadeStops = remember(surfaceColor) {
        arrayOf(
            0f to surfaceColor,
            0.12f to surfaceColor.copy(alpha = 0.92f),
            0.25f to surfaceColor.copy(alpha = 0.74f),
            0.4f to surfaceColor.copy(alpha = 0.48f),
            0.55f to surfaceColor.copy(alpha = 0.24f),
            0.7f to surfaceColor.copy(alpha = 0.09f),
            0.85f to surfaceColor.copy(alpha = 0.02f),
            1f to surfaceColor.copy(alpha = 0f),
        )
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .drawBehind {
                val rowHeightPx = (size.height - ChipBottomFadeTail.toPx()).coerceAtLeast(0f)
                val bottomTouchInsetPx = ((rowHeightPx - chipPillHeight.toPx()) / 2f).coerceAtLeast(0f)
                val solidHeight = (rowHeightPx - bottomTouchInsetPx).coerceAtLeast(0f)
                if (solidHeight > 0f) {
                    drawRect(color = surfaceColor, size = Size(size.width, solidHeight))
                }
                if (size.height > solidHeight) {
                    drawRect(
                        brush = Brush.verticalGradient(
                            colorStops = fadeStops,
                            startY = solidHeight,
                            endY = size.height,
                        ),
                        topLeft = Offset(0f, solidHeight),
                        size = Size(size.width, size.height - solidHeight),
                    )
                }
            }
            .padding(bottom = ChipBottomFadeTail),
    ) {
        LazyRow(
            state = rowState,
            modifier = Modifier
                .fillMaxWidth()
                .onSizeChanged { onRowHeightChange(it.height) }
                .padding(horizontal = 16.dp)
                .nestedScroll(ConsumeHorizontalOverscroll)
                .horizontalScrollFadeEdges(rowState),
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
                    modifier = Modifier.animateItem(
                        fadeInSpec = tween(CHIP_ANIMATION_MS),
                        fadeOutSpec = tween(CHIP_ANIMATION_MS),
                        placementSpec = null,
                    ),
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = surfaceColor,
                    ),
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
}

@Composable
private fun Modifier.horizontalScrollFadeEdges(
    state: LazyListState,
    fadeWidth: Dp = 24.dp,
): Modifier {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    return graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithContent {
            drawContent()
            val length = fadeWidth.toPx().coerceAtMost(size.width / 2f)
            if (length <= 0f) return@drawWithContent
            val startFade = state.startScrollFadeFraction(length)
            val endFade = state.endScrollFadeFraction(length)
            val leftFade = if (rtl) endFade else startFade
            val rightFade = if (rtl) startFade else endFade
            if (leftFade > 0f) {
                drawRect(
                    brush = Brush.horizontalGradient(
                        0f to Color.Black.copy(alpha = 1f - leftFade),
                        1f to Color.Black,
                        startX = 0f,
                        endX = length,
                    ),
                    size = Size(length, size.height),
                    blendMode = BlendMode.DstIn,
                )
            }
            if (rightFade > 0f) {
                drawRect(
                    brush = Brush.horizontalGradient(
                        0f to Color.Black,
                        1f to Color.Black.copy(alpha = 1f - rightFade),
                        startX = size.width - length,
                        endX = size.width,
                    ),
                    topLeft = Offset(size.width - length, 0f),
                    size = Size(length, size.height),
                    blendMode = BlendMode.DstIn,
                )
            }
        }
}

private fun LazyListState.startScrollFadeFraction(fadeLengthPx: Float): Float {
    if (fadeLengthPx <= 0f) return 0f
    if (firstVisibleItemIndex > 0) return 1f
    return (firstVisibleItemScrollOffset / fadeLengthPx).coerceIn(0f, 1f)
}

private fun LazyListState.endScrollFadeFraction(fadeLengthPx: Float): Float {
    if (fadeLengthPx <= 0f) return 0f
    val info = layoutInfo
    val lastVisible = info.visibleItemsInfo.lastOrNull() ?: return 0f
    if (lastVisible.index < info.totalItemsCount - 1) return 1f
    val viewportEnd = info.viewportEndOffset - info.afterContentPadding
    val overflowPx = (lastVisible.offset + lastVisible.size - viewportEnd).coerceAtLeast(0)
    return (overflowPx / fadeLengthPx).coerceIn(0f, 1f)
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
    effectiveDefaultOutbound: XrayOutbound,
    routingPolicyControl: RoutingPolicyControl,
    automaticRoutingProviderName: String?,
    providerManaged: Boolean,
    onDismiss: () -> Unit,
    onSetRouteAssignment: (AppItem, AppRouteAssignment?) -> Unit,
    onSwitchToManual: () -> Unit,
) {
    val visibleRouteOptions = remember(routeOptions, app.routeKind, app.routeKey) {
        val appAssignedServerId = if (app.routeKind == AppRouteKind.SERVER || app.routeKind == AppRouteKind.INHERIT_SERVER) {
            app.routeKey.removePrefix("inherit_server:").removePrefix("server:").toLongOrNull()
        } else {
            null
        }
        val appHasMissingServer = appAssignedServerId != null &&
            routeOptions.none { it.kind == AppRouteKind.SERVER && it.serverId == appAssignedServerId }
        if (!appHasMissingServer && routeOptions.count { it.kind == AppRouteKind.SERVER } == 1) {
            routeOptions.filterNot { it.kind == AppRouteKind.SERVER }
        } else {
            routeOptions
        }
    }
    var pendingProviderCommit by remember(app.appKey) { mutableStateOf<PendingAppRouteCommit?>(null) }
    val currentOnSetRouteAssignment by rememberUpdatedState(onSetRouteAssignment)
    val currentOnDismiss by rememberUpdatedState(onDismiss)

    LaunchedEffect(routingPolicyControl) {
        if (routingPolicyControl == RoutingPolicyControl.User) {
            pendingProviderCommit?.let { commit ->
                pendingProviderCommit = null
                currentOnSetRouteAssignment(app, commit.assignment)
                currentOnDismiss()
            }
        }
    }

    if (pendingProviderCommit == null) {
        AppRoutePickerDialog(
            app = app,
            routeOptions = visibleRouteOptions,
            singleServerRouteHidden = visibleRouteOptions.size != routeOptions.size,
            rootRoutingAvailable = alwaysProxiedAvailable,
            effectiveDefaultOutbound = effectiveDefaultOutbound,
            onDismissWithoutChange = onDismiss,
            onCommitAndClose = { assignment ->
                // Only apps the provider assigns a route to need automatic updates turned off before editing.
                if (providerManaged) {
                    pendingProviderCommit = PendingAppRouteCommit(assignment)
                } else {
                    onSetRouteAssignment(app, assignment)
                    onDismiss()
                }
            },
        )
    } else {
        AutomaticRoutingDialog(
            providerName = automaticRoutingProviderName,
            onDismiss = {
                pendingProviderCommit = null
                onDismiss()
            },
            onSwitchToManual = onSwitchToManual,
        )
    }
}

private data class PendingAppRouteCommit(
    val assignment: AppRouteAssignment?,
)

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
            if (!alwaysProxiedAvailable) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.apps_bypass_all)) },
                    enabled = !isLoadingApps && hasLoadedApps,
                    onClick = {
                        closeMenu()
                        requestBulkAction(BulkAppRouteAction.BypassAllApps)
                    },
                )
            }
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

internal enum class AppRoutePickerMode {
    DefaultOutbound,
    Proxy,
    Direct,
    Block,
}

internal data class AppRoutePickerDraft(
    val mode: AppRoutePickerMode,
    val proxyFollowRoutingRules: Boolean,
    val serverOption: AppRouteOption,
) {
    val effectiveFollowRoutingRules: Boolean
        get() = when (mode) {
            AppRoutePickerMode.DefaultOutbound -> true
            AppRoutePickerMode.Proxy -> proxyFollowRoutingRules
            AppRoutePickerMode.Direct, AppRoutePickerMode.Block -> false
        }

    val followRoutingRulesEditable: Boolean
        get() = mode == AppRoutePickerMode.Proxy

    val serverSelectionEnabled: Boolean
        get() = mode == AppRoutePickerMode.DefaultOutbound || mode == AppRoutePickerMode.Proxy
}

internal data class AppRoutePickerState(
    val defaultOutboundOption: AppRouteOption,
    val defaultServerOption: AppRouteOption,
    val directOption: AppRouteOption,
    val blockOption: AppRouteOption,
    val allServerOptions: List<AppRouteOption>,
    val initialDraft: AppRoutePickerDraft,
    val showProxyMode: Boolean,
    val showBlockMode: Boolean,
    val showFollowRoutingRulesSwitch: Boolean,
    val showServerSection: Boolean,
)

internal fun resolveAppRoutePickerState(
    app: AppItem,
    routeOptions: List<AppRouteOption>,
    singleServerRouteHidden: Boolean,
    rootRoutingAvailable: Boolean,
    effectiveDefaultOutbound: XrayOutbound,
): AppRoutePickerState {
    val defaultOutboundOption = routeOptions.firstOrNull { it.kind == AppRouteKind.INHERIT }
        ?: AppsViewModel.defaultOutboundRouteOption(effectiveDefaultOutbound)
    val defaultServerOption = routeOptions.firstOrNull { it.kind == AppRouteKind.DEFAULT }
        ?: AppsViewModel.DEFAULT_ROUTE_OPTION
    val directOption = routeOptions.firstOrNull { it.kind == AppRouteKind.DIRECT }
        ?: AppsViewModel.DIRECT_ROUTE_OPTION
    val blockOption = routeOptions.firstOrNull { it.kind == AppRouteKind.BLOCK }
        ?: AppsViewModel.BLOCK_ROUTE_OPTION
    val allServerOptions = routeOptions.filter { it.kind == AppRouteKind.SERVER }
    val initialMode = app.resolvePickerMode()
    val initialServerOption = app.resolveActiveServerOption(
        allServerOptions = allServerOptions,
        defaultServerOption = defaultServerOption,
        singleServerRouteHidden = singleServerRouteHidden,
    )
    val initialDraft = AppRoutePickerDraft(
        mode = initialMode,
        proxyFollowRoutingRules = !app.alwaysProxied,
        serverOption = initialServerOption,
    )
    val showProxyMode = rootRoutingAvailable || initialMode == AppRoutePickerMode.Proxy
    val showBlockMode = rootRoutingAvailable || initialMode == AppRoutePickerMode.Block
    val showFollowRoutingRulesSwitch = rootRoutingAvailable
    val showServerSection = rootRoutingAvailable &&
        (allServerOptions.isNotEmpty() || initialServerOption.kind == AppRouteKind.SERVER)

    return AppRoutePickerState(
        defaultOutboundOption = defaultOutboundOption,
        defaultServerOption = defaultServerOption,
        directOption = directOption,
        blockOption = blockOption,
        allServerOptions = allServerOptions,
        initialDraft = initialDraft,
        showProxyMode = showProxyMode,
        showBlockMode = showBlockMode,
        showFollowRoutingRulesSwitch = showFollowRoutingRulesSwitch,
        showServerSection = showServerSection,
    )
}

internal fun resolveSelectedRouteAssignment(
    draft: AppRoutePickerDraft,
    rootRoutingAvailable: Boolean,
): AppRouteAssignment? = when (draft.mode) {
    AppRoutePickerMode.DefaultOutbound -> {
        val serverId = draft.serverOption.serverId
            .takeIf { rootRoutingAvailable && draft.serverOption.kind == AppRouteKind.SERVER }
        serverId?.let { AppRouteAssignment(mode = AppRouteMode.DefaultOutbound, serverId = it) }
    }

    AppRoutePickerMode.Proxy -> {
        val alwaysProxied = !draft.proxyFollowRoutingRules
        val serverId = draft.serverOption.serverId
            .takeIf { draft.serverOption.kind == AppRouteKind.SERVER }
        if (serverId != null) {
            AppRouteAssignment(mode = AppRouteMode.Server, serverId = serverId, alwaysProxied = alwaysProxied)
        } else {
            AppRouteAssignment(mode = AppRouteMode.DefaultSelected, alwaysProxied = alwaysProxied)
        }
    }

    AppRoutePickerMode.Direct -> AppRouteAssignment(mode = AppRouteMode.Direct)

    AppRoutePickerMode.Block -> AppRouteAssignment(mode = AppRouteMode.Block)
}

private fun AppItem.resolvePickerMode(): AppRoutePickerMode = when (routeKind) {
    AppRouteKind.INHERIT,
    AppRouteKind.INHERIT_SERVER,
    -> AppRoutePickerMode.DefaultOutbound

    AppRouteKind.DEFAULT,
    AppRouteKind.SERVER,
    -> AppRoutePickerMode.Proxy

    AppRouteKind.DIRECT -> AppRoutePickerMode.Direct

    AppRouteKind.BLOCK -> AppRoutePickerMode.Block
}

private fun AppItem.resolveActiveServerOption(
    allServerOptions: List<AppRouteOption>,
    defaultServerOption: AppRouteOption,
    singleServerRouteHidden: Boolean,
): AppRouteOption {
    val hasSpecificServer = (routeKind == AppRouteKind.SERVER || routeKind == AppRouteKind.INHERIT_SERVER) &&
        !singleServerRouteHidden
    if (!hasSpecificServer) return defaultServerOption
    val parsedServerId = routeKey
        .removePrefix("inherit_server:")
        .removePrefix("server:")
        .toLongOrNull()
    val canonicalKey = parsedServerId?.let(AppsViewModel::serverRouteKey) ?: routeKey
    return allServerOptions.firstOrNull { it.key == canonicalKey } ?: AppRouteOption(
        key = canonicalKey,
        title = routeTitle,
        description = routeDescription,
        kind = AppRouteKind.SERVER,
        serverId = parsedServerId,
    )
}

@Composable
private fun AppRoutePickerDialog(
    app: AppItem,
    routeOptions: List<AppRouteOption>,
    singleServerRouteHidden: Boolean,
    rootRoutingAvailable: Boolean,
    effectiveDefaultOutbound: XrayOutbound,
    onDismissWithoutChange: () -> Unit,
    onCommitAndClose: (AppRouteAssignment?) -> Unit,
) {
    val query = remember(app.appKey) { TextFieldState() }
    val state = remember(
        app,
        routeOptions,
        singleServerRouteHidden,
        rootRoutingAvailable,
        effectiveDefaultOutbound,
    ) {
        resolveAppRoutePickerState(
            app = app,
            routeOptions = routeOptions,
            singleServerRouteHidden = singleServerRouteHidden,
            rootRoutingAvailable = rootRoutingAvailable,
            effectiveDefaultOutbound = effectiveDefaultOutbound,
        )
    }
    var draft by remember(app.appKey) { mutableStateOf(state.initialDraft) }
    val serverOptions = rememberFilteredServerOptions(state.allServerOptions, query)
    val listState = rememberLazyListState()

    fun closeAndCommitIfChanged() {
        val initialAssignment = resolveSelectedRouteAssignment(state.initialDraft, rootRoutingAvailable)
        val finalAssignment = resolveSelectedRouteAssignment(draft, rootRoutingAvailable)
        if (finalAssignment == initialAssignment) {
            onDismissWithoutChange()
        } else {
            onCommitAndClose(finalAssignment)
        }
    }

    AppAlertDialog(
        onDismissRequest = ::closeAndCommitIfChanged,
        confirmButton = {
            TextButton(onClick = ::closeAndCommitIfChanged) {
                Text(stringResource(R.string.apps_close))
            }
        },
        title = { Text(stringResource(R.string.apps_route_title, app.name)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(SettingsFieldSpacing)) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 480.dp),
                ) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        appRouteModeItems(
                            state = state,
                            draft = draft,
                            onDraftChange = { draft = it },
                        )
                        if (state.showServerSection) {
                            appRouteServerItems(
                                state = state,
                                draft = draft,
                                serverOptions = serverOptions,
                                query = query,
                                onSelectServer = { draft = draft.copy(serverOption = it) },
                            )
                        }
                    }
                    ScrollFadeEdges(
                        fadeColor = AlertDialogDefaults.containerColor,
                        top = listState.canScrollBackward,
                        bottom = listState.canScrollForward,
                    )
                }
            }
        },
    )
}

private fun LazyListScope.appRouteModeItems(
    state: AppRoutePickerState,
    draft: AppRoutePickerDraft,
    onDraftChange: (AppRoutePickerDraft) -> Unit,
) {
    item(key = "mode:defaultOutbound", contentType = "routeOption") {
        RouteOptionRow(
            option = state.defaultOutboundOption,
            selected = draft.mode == AppRoutePickerMode.DefaultOutbound,
            onSelect = { onDraftChange(draft.copy(mode = AppRoutePickerMode.DefaultOutbound)) },
        )
    }
    if (state.showProxyMode) {
        item(key = "mode:proxy", contentType = "routeOption") {
            SelectableOptionRow(
                title = stringResource(R.string.apps_route_proxy_title),
                description = stringResource(R.string.apps_route_proxy_description),
                selected = draft.mode == AppRoutePickerMode.Proxy,
                onSelect = { onDraftChange(draft.copy(mode = AppRoutePickerMode.Proxy)) },
            )
        }
    }
    item(key = "mode:direct", contentType = "routeOption") {
        RouteOptionRow(
            option = state.directOption,
            selected = draft.mode == AppRoutePickerMode.Direct,
            onSelect = { onDraftChange(draft.copy(mode = AppRoutePickerMode.Direct)) },
        )
    }
    if (state.showBlockMode) {
        item(key = "mode:block", contentType = "routeOption") {
            RouteOptionRow(
                option = state.blockOption,
                selected = draft.mode == AppRoutePickerMode.Block,
                onSelect = { onDraftChange(draft.copy(mode = AppRoutePickerMode.Block)) },
            )
        }
    }
    if (state.showFollowRoutingRulesSwitch) {
        item(key = "followRulesDivider", contentType = "routeOptionDivider") {
            HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
        }
        item(key = "followRulesSwitch", contentType = "followRulesSwitch") {
            DialogSwitchRow(
                title = stringResource(R.string.apps_route_follow_rules_title),
                description = stringResource(R.string.apps_route_follow_rules_description),
                checked = draft.effectiveFollowRoutingRules,
                enabled = draft.followRoutingRulesEditable,
                onCheckedChange = { checked ->
                    onDraftChange(draft.copy(proxyFollowRoutingRules = checked))
                },
            )
        }
    }
}

private fun LazyListScope.appRouteServerItems(
    state: AppRoutePickerState,
    draft: AppRoutePickerDraft,
    serverOptions: List<AppRouteOption>,
    query: TextFieldState,
    onSelectServer: (AppRouteOption) -> Unit,
) {
    val serverEnabled = draft.serverSelectionEnabled
    val activeServer = draft.serverOption
    item(key = "serverDivider", contentType = "routeOptionDivider") {
        HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
    }
    item(key = "serverHeading", contentType = "serverHeading") {
        val headingAlpha by animateFloatAsState(
            targetValue = if (serverEnabled) 1f else 0.38f,
            animationSpec = tween(CHIP_ANIMATION_MS),
            label = "serverHeadingAlpha",
        )
        Text(
            stringResource(R.string.apps_route_specific_server_heading),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .alpha(headingAlpha)
                .padding(horizontal = 12.dp, vertical = 4.dp),
        )
    }
    item(key = "server:default", contentType = "routeOption") {
        RouteOptionRow(
            option = state.defaultServerOption,
            selected = activeServer.kind == AppRouteKind.DEFAULT,
            enabled = serverEnabled,
            onSelect = { onSelectServer(state.defaultServerOption) },
        )
    }
    if (activeServer.kind == AppRouteKind.SERVER &&
        state.allServerOptions.none { it.key == activeServer.key }
    ) {
        item(key = activeServer.key, contentType = "routeOption") {
            RouteOptionRow(
                option = activeServer,
                selected = true,
                enabled = serverEnabled,
                onSelect = { onSelectServer(activeServer) },
            )
        }
    }
    serverRoutePickerItems(
        serverOptions = serverOptions,
        query = query,
        showSearch = state.allServerOptions.size > 8,
        isSelected = { option -> option.key == activeServer.key },
        onSelect = onSelectServer,
        enabled = serverEnabled,
    )
}

@Composable
private fun DialogSwitchRow(
    title: String,
    description: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val contentAlpha by animateFloatAsState(
        targetValue = if (enabled) 1f else 0.38f,
        animationSpec = tween(CHIP_ANIMATION_MS),
        label = "dialogSwitchAlpha",
    )
    Row(
        modifier = Modifier
            .alpha(contentAlpha)
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(
                value = checked,
                enabled = enabled,
                interactionSource = null,
                indication = OptionFocusHighlight,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(text = title)
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = null,
        )
    }
}

@Composable
private fun RouteOptionRow(
    option: AppRouteOption,
    selected: Boolean,
    onSelect: () -> Unit,
    enabled: Boolean = true,
) {
    val context = LocalContext.current
    SelectableOptionRow(
        title = option.title.resolve(context),
        description = option.description.resolve(context),
        selected = selected,
        enabled = enabled,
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

private data class AppListViewSlice(
    val mode: AppListMode,
    val filter: AppRouteFilter,
    val apps: List<AppItem>,
)

private val ChipBottomFadeTail = 16.dp
private const val APP_ICON_CACHE_SIZE = 96
private const val LIST_TRANSITION_MS = 180
private const val CHIP_ANIMATION_MS = 180
