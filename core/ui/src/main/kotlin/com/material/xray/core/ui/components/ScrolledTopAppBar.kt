package com.material.xray.core.ui.components

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.material3.TopAppBarState
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.material.xray.core.ui.R

/** Height of the app's top bars, which a navigation rail matches to continue their band. */
val AppTopBarHeight = 52.dp

/**
 * The current screen's top bar tint, for a navigation rail that sits beside the top bars and tints
 * a matching band at its own top so the bar appears to run the full width.
 *
 * It hands over the bar's live scroll state rather than a copied value, so a reader in the draw
 * phase sees the same fraction as the bar in the same frame and the two never drift apart.
 */
@Stable
class TopBarTint {
    internal var source by mutableStateOf<(() -> Float)?>(null)

    /** How far the current top bar has shifted to its scrolled colour, from 0 to 1. */
    val fraction: Float get() = source?.invoke() ?: 0f
}

/** `null` where nothing sits beside the top bars to follow their tint. */
val LocalTopBarTint = compositionLocalOf<TopBarTint?> { null }

/**
 * A pinned [TopAppBarScrollBehavior] whose [TopAppBarState.contentOffset] is clamped to `<= 0f`.
 *
 * Material 3's default `pinnedScrollBehavior` accumulates `consumed.y` unboundedly and derives
 * `overlappedFraction` from `abs(contentOffset)`. When a child like `pullToRefresh` consumes a
 * downward drag at the top of a list (positive `consumed.y`), `contentOffset` turns positive and
 * stays non-zero after release, tinting the top bar even though the list never scrolled.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun rememberPinnedTopAppBarScrollBehavior(
    state: TopAppBarState = rememberTopAppBarState(),
    canScroll: () -> Boolean = { true },
): TopAppBarScrollBehavior {
    val currentCanScroll by rememberUpdatedState(canScroll)
    val delegate = TopAppBarDefaults.pinnedScrollBehavior(
        state = state,
        canScroll = { currentCanScroll() },
    )
    return remember(delegate, state) {
        object : TopAppBarScrollBehavior by delegate {
            override val nestedScrollConnection: NestedScrollConnection = clampedPinnedNestedScrollConnection(
                state = state,
                canScroll = { currentCanScroll() },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
internal fun clampedPinnedNestedScrollConnection(
    state: TopAppBarState,
    canScroll: () -> Boolean = { true },
): NestedScrollConnection = object : NestedScrollConnection {
    override fun onPostScroll(
        consumed: Offset,
        available: Offset,
        source: NestedScrollSource,
    ): Offset {
        if (!canScroll()) return Offset.Zero
        if (consumed.y == 0f && available.y > 0f) {
            // Reset at the top edge to clear any accumulated floating-point drift.
            state.contentOffset = 0f
        } else {
            state.contentOffset = (state.contentOffset + consumed.y).coerceAtMost(0f)
        }
        return Offset.Zero
    }

    override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
        if (available.y > 0f) {
            state.contentOffset = 0f
        }
        return Velocity.Zero
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScrolledTopAppBar(
    title: String,
    scrollBehavior: TopAppBarScrollBehavior,
    showLogo: Boolean,
    modifier: Modifier = Modifier,
    navigationIcon: @Composable () -> Unit = {},
    highlighted: Boolean = false,
    actions: @Composable RowScope.() -> Unit = {},
) {
    ScrolledTopAppBar(
        title = { AppBarTitle(title, showLogo) },
        modifier = modifier,
        scrollBehavior = scrollBehavior,
        navigationIcon = navigationIcon,
        highlighted = highlighted,
        actions = actions,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScrolledTopAppBar(
    title: @Composable () -> Unit,
    scrollBehavior: TopAppBarScrollBehavior,
    modifier: Modifier = Modifier,
    navigationIcon: @Composable () -> Unit = {},
    highlighted: Boolean = false,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val surface = MaterialTheme.colorScheme.surface
    val scrolledSurface = MaterialTheme.colorScheme.surfaceContainer
    val overlappedFraction by remember(scrollBehavior) {
        derivedStateOf { scrollBehavior.state.overlappedFraction.coerceIn(0f, 1f) }
    }
    val targetFraction = if (highlighted) 1f else overlappedFraction
    // A pinned bar's overlap jumps straight between 0 and 1, so the tint is eased here once, the
    // way TopAppBar would ease it, and both the bar and a rail band read this one animated value.
    val animatedFraction = animateFloatAsState(
        targetValue = targetFraction,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "topBarTint",
    )
    val fraction = remember(animatedFraction) { { animatedFraction.value } }
    val containerColor = lerp(surface, scrolledSurface, targetFraction)
    val tint = LocalTopBarTint.current
    if (tint != null) {
        DisposableEffect(tint, fraction) {
            tint.source = fraction
            onDispose {
                if (tint.source === fraction) tint.source = null
            }
        }
    }
    val view = LocalView.current
    val window = remember(view) { view.context.findActivity()?.window }

    if (window != null && !view.isInEditMode) {
        val useDarkIcons = containerColor.luminance() > 0.5f
        SideEffect {
            WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = useDarkIcons
        }
        DisposableEffect(window, view) {
            val previousLightStatusBars = WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars
            onDispose {
                WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = previousLightStatusBars
            }
        }
    }

    TopAppBar(
        title = title,
        // The bar paints its own background in the draw phase instead of letting TopAppBar animate
        // the colour privately, so a rail band reading the same fraction matches it frame for frame.
        modifier = modifier.drawBehind { drawRect(lerp(surface, scrolledSurface, fraction())) },
        navigationIcon = navigationIcon,
        actions = actions,
        expandedHeight = AppTopBarHeight,
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = Color.Transparent,
            scrolledContainerColor = Color.Transparent,
        ),
        scrollBehavior = scrollBehavior,
        windowInsets = TopAppBarDefaults.windowInsets,
    )
}

@Composable
fun AppBarTitle(title: String, showLogo: Boolean, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AnimatedVisibility(
            visible = showLogo,
            enter = fadeIn(tween(180)) + expandHorizontally(tween(180), expandFrom = Alignment.Start) +
                slideInHorizontally(tween(180)) { -it },
            exit = fadeOut(tween(180)) + shrinkHorizontally(tween(180), shrinkTowards = Alignment.Start) +
                slideOutHorizontally(tween(180)) { -it },
        ) {
            Icon(
                painter = painterResource(R.drawable.material_xray_monochrome),
                contentDescription = null,
                tint = LocalContentColor.current,
                modifier = Modifier.padding(horizontal = 8.dp).size(24.dp),
            )
        }
        Text(title)
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
