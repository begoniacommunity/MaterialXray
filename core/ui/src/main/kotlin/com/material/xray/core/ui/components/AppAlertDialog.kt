package com.material.xray.core.ui.components

import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Aligns the whole title and its wrapped lines automatically from the presence of [icon]. */
@Composable
fun AppAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null,
    icon: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    properties: DialogProperties = DialogProperties(),
) {
    val centered = icon != null
    val alignedTitle: (@Composable () -> Unit)? = title?.let { titleContent ->
        {
            ProvideTextStyle(TextStyle(textAlign = if (centered) TextAlign.Center else TextAlign.Start)) {
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = if (centered) Alignment.Center else Alignment.CenterStart,
                ) {
                    titleContent()
                }
            }
        }
    }
    val backProgress = remember { Animatable(0f) }
    var swipeEdge by remember { mutableIntStateOf(BackEventCompat.EDGE_LEFT) }
    var touchDeltaY by remember { mutableFloatStateOf(0f) }
    val density = LocalDensity.current
    val maxShiftPx = with(density) { PredictiveBackMaxShift.toPx() }
    val minVerticalDragRangePx = with(density) { PredictiveBackMinVerticalDragRange.toPx() }
    val maxVerticalDragRangePx = with(density) { PredictiveBackMaxVerticalDragRange.toPx() }
    val predictiveModifier = modifier.graphicsLayer {
        val progress = backProgress.value
        if (progress > 0f) {
            val transform = computePredictiveBackTransform(
                progress = progress,
                swipeEdge = swipeEdge,
                widthPx = size.width,
                heightPx = size.height,
                touchDeltaYPx = touchDeltaY,
                maxShiftPx = maxShiftPx,
                minVerticalDragRangePx = minVerticalDragRangePx,
                maxVerticalDragRangePx = maxVerticalDragRangePx,
            )
            scaleX = transform.scale
            scaleY = transform.scale
            translationX = transform.translationX
            translationY = transform.translationY
        }
    }

    AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = {
            DialogPredictiveBackEffect(
                enabled = properties.dismissOnBackPress,
                progress = backProgress,
                onGestureUpdate = { edge, deltaY ->
                    swipeEdge = edge
                    touchDeltaY = deltaY
                },
                onDismiss = onDismissRequest,
            )
            confirmButton()
        },
        modifier = predictiveModifier,
        dismissButton = dismissButton,
        icon = icon,
        title = alignedTitle,
        text = text,
        properties = properties,
    )
}

@Composable
private fun DialogPredictiveBackEffect(
    enabled: Boolean,
    progress: Animatable<Float, AnimationVector1D>,
    onGestureUpdate: (swipeEdge: Int, touchDeltaY: Float) -> Unit,
    onDismiss: () -> Unit,
) {
    val view = LocalView.current
    val dialogWindow = remember(view) { (view.parent as? DialogWindowProvider)?.window }
    val resetScope = rememberCoroutineScope()
    var baseDim by remember(dialogWindow) { mutableStateOf<Float?>(null) }
    var resetJob by remember { mutableStateOf<Job?>(null) }

    PredictiveBackHandler(enabled = enabled) { backEvents ->
        resetJob?.cancel()
        val originalDim = baseDim ?: dialogWindow?.attributes?.dimAmount?.also { baseDim = it }
        var initialTouchY: Float? = null
        try {
            backEvents.collect { event ->
                val startY = initialTouchY ?: event.touchY.also { initialTouchY = it }
                onGestureUpdate(event.swipeEdge, event.touchY - startY)
                val clamped = event.progress.coerceIn(0f, 1f)
                progress.snapTo(clamped)
                if (dialogWindow != null && originalDim != null) {
                    val eased = PredictiveBackEasing.transform(clamped)
                    dialogWindow.setDimAmount(originalDim * (1f - DIALOG_SCRIM_FADE_FRACTION * eased))
                }
            }
            onDismiss()
        } catch (cancelled: CancellationException) {
            resetJob = resetScope.launch {
                progress.animateTo(0f, spring(stiffness = Spring.StiffnessMedium)) {
                    if (dialogWindow != null && originalDim != null) {
                        val eased = PredictiveBackEasing.transform(value)
                        dialogWindow.setDimAmount(originalDim * (1f - DIALOG_SCRIM_FADE_FRACTION * eased))
                    }
                }
            }
            throw cancelled
        }
    }
}

private const val DIALOG_SCRIM_FADE_FRACTION = 0.35f
