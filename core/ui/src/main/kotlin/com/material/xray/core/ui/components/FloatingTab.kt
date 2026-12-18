package com.material.xray.core.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt

data class FloatingTab(val label: String, @DrawableRes val icon: Int)

/** Space above the selector's outer margin, included in the panel's measured fading area. */
val FloatingTabFadeHeight = 32.dp

/** FloatingToolbar-style tabs: the selected background and icon grow together with the pager. */
@Composable
fun FloatingTabRow(tabs: List<FloatingTab>, pagerState: PagerState, onSelected: (Int) -> Unit, modifier: Modifier = Modifier) {
    val dragging by pagerState.interactionSource.collectIsDraggedAsState()
    var gestureInProgress by remember(pagerState) { mutableStateOf(false) }
    var pendingTargetPage by remember(pagerState) { mutableStateOf<Int?>(null) }
    LaunchedEffect(dragging) {
        if (dragging) {
            gestureInProgress = true
            pendingTargetPage = null
        }
    }
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.isScrollInProgress to pagerState.settledPage }.collect { (scrolling, settled) ->
            if (!scrolling) {
                gestureInProgress = false
                if (pendingTargetPage == settled) pendingTargetPage = null
            }
        }
    }
    // Keep following a swipe through its settling fling. Programmatic changes animate each
    // tab's target independently, so skipped tabs never become selected along the way.
    val followPager = dragging || gestureInProgress
    val colors = MaterialTheme.colorScheme
    val surfaceColor = colors.surface
    val fadeBrush = remember(surfaceColor) {
        Brush.verticalGradient(
            0f to surfaceColor.copy(alpha = 0f),
            0.15f to surfaceColor.copy(alpha = 0.02f),
            0.3f to surfaceColor.copy(alpha = 0.09f),
            0.45f to surfaceColor.copy(alpha = 0.24f),
            0.6f to surfaceColor.copy(alpha = 0.48f),
            0.75f to surfaceColor.copy(alpha = 0.74f),
            0.88f to surfaceColor.copy(alpha = 0.92f),
            1f to surfaceColor,
        )
    }
    val density = LocalDensity.current
    val labelLineHeight = MaterialTheme.typography.labelLarge.lineHeight
    val tabHeight = remember(density, labelLineHeight) {
        val textHeight = with(density) { if (labelLineHeight.isSp) labelLineHeight.toDp() else 20.dp }
        maxOf(48.dp, textHeight + 16.dp)
    }
    val panelHeight = FloatingTabFadeHeight + 16.dp + 8.dp + tabHeight
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(panelHeight)
            .onSizeChanged { viewportSize = it }
            .drawBehind { drawRect(brush = fadeBrush) }
            .padding(top = FloatingTabFadeHeight)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .clip(CircleShape)
                .background(colors.surfaceContainerHigh)
                .horizontalScroll(rememberScrollState())
                .selectableGroup()
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tabs.forEachIndexed { index, tab ->
                FloatingTabItem(
                    index = index,
                    tab = tab,
                    tabHeight = tabHeight,
                    pagerState = pagerState,
                    followPager = followPager,
                    pendingTargetPage = pendingTargetPage,
                    viewportSize = viewportSize,
                    onClick = {
                        gestureInProgress = false
                        if (index != pagerState.settledPage || pagerState.isScrollInProgress) {
                            pendingTargetPage = index
                        }
                        onSelected(index)
                    },
                )
            }
        }
    }
}

@Composable
private fun FloatingTabItem(
    index: Int,
    tab: FloatingTab,
    tabHeight: Dp,
    pagerState: PagerState,
    followPager: Boolean,
    pendingTargetPage: Int?,
    viewportSize: IntSize,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val labelStyle = MaterialTheme.typography.labelLarge
    val unselectedColor = colors.onSurfaceVariant
    val selectedColor = colors.onSecondaryContainer
    val selectedContainerColor = colors.secondaryContainer
    val bringIntoView = remember { BringIntoViewRequester() }
    LaunchedEffect(pagerState, index, viewportSize) {
        snapshotFlow { !pagerState.isScrollInProgress && pagerState.settledPage == index }
            .collect { settled -> if (settled) bringIntoView.bringIntoView() }
    }
    val targetPage = if (followPager) pagerState.targetPage else pendingTargetPage ?: pagerState.targetPage
    val selectedPage = if (followPager) pagerState.currentPage else targetPage
    val animatedFraction = animateFloatAsState(
        targetValue = if (index == targetPage) 1f else 0f,
        animationSpec = if (followPager) snap() else TabSelectionSpring,
        label = "floatingTabSelection:$index",
    )
    // Read animated and pager-offset fractions only inside layout/draw modifiers so neither swipe
    // nor tab-tap frames recompose the tab row or its text.
    val fraction: () -> Float = {
        if (followPager) {
            floatingTabSelectionFraction(
                index = index,
                pagerPosition = pagerState.currentPage + pagerState.currentPageOffsetFraction,
                targetPage = targetPage,
                followPager = true,
            )
        } else {
            animatedFraction.value
        }
    }
    Row(
        modifier = Modifier
            .height(tabHeight)
            .clip(CircleShape)
            .bringIntoViewRequester(bringIntoView)
            .drawBehind {
                val alpha = fraction()
                if (alpha > 0f) drawRect(selectedContainerColor.copy(alpha = alpha))
            }
            .selectable(selected = selectedPage == index, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .layout { measurable, constraints ->
                    val width = (26.dp.toPx() * fraction()).roundToInt().coerceAtLeast(0)
                    val placeable = measurable.measure(constraints)
                    layout(width, placeable.height) {
                        placeable.placeRelative(0, 0)
                    }
                }
                .clip(RectangleShape),
        ) {
            Icon(
                painter = painterResource(tab.icon),
                contentDescription = null,
                tint = selectedColor,
                modifier = Modifier.requiredSize(20.dp).graphicsLayer { alpha = fraction() },
            )
        }
        BasicText(
            text = tab.label,
            style = labelStyle,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = { lerp(unselectedColor, selectedColor, fraction()) },
        )
    }
}

/** Matches a snappy swipe glide without huge per-frame jumps or a long sub-pixel tail. */
fun tabScrollAnimationSpec() = spring<Float>(
    dampingRatio = Spring.DampingRatioNoBouncy,
    stiffness = TAB_SCROLL_STIFFNESS,
    visibilityThreshold = 1f,
)

private const val TAB_SCROLL_STIFFNESS = 750f

private val TabSelectionSpring = spring<Float>(
    dampingRatio = Spring.DampingRatioNoBouncy,
    stiffness = TAB_SCROLL_STIFFNESS,
)

internal fun floatingTabSelectionFraction(index: Int, pagerPosition: Float, targetPage: Int, followPager: Boolean): Float = when {
    followPager -> (1f - abs(pagerPosition - index)).coerceIn(0f, 1f)
    index == targetPage -> 1f
    else -> 0f
}
