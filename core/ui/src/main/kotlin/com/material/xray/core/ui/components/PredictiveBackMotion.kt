package com.material.xray.core.ui.components

import androidx.activity.BackEventCompat
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import kotlin.math.abs
import kotlin.math.sign

/** Android 15+ predictive back progress curve (`BackProgressAnimator` / Material 3 standard decelerate). */
val PredictiveBackEasing: Easing = CubicBezierEasing(0.1f, 0.1f, 0f, 1f)

/** Target scale at full predictive back progress for floating dialog surfaces. */
const val PREDICTIVE_BACK_MIN_SCALE = 0.85f

/** Upper bound on horizontal and vertical dialog shift so large tablet dialogs do not travel too far. */
val PredictiveBackMaxShift = 36.dp

/** Bounds on vertical finger travel mapped to full vertical dialog shift. */
val PredictiveBackMinVerticalDragRange = 200.dp
val PredictiveBackMaxVerticalDragRange = 400.dp

private const val UNCLIPPED_SHIFT_FACTOR = 0.95f

data class PredictiveBackTransform(
    val scale: Float,
    val translationX: Float,
    val translationY: Float,
)

/**
 * Computes Android 15+ predictive back scale and X/Y translation for a floating dialog surface.
 *
 * Horizontal translation pulls away from [swipeEdge], while vertical translation follows the
 * finger's vertical drag ([touchDeltaYPx]). Both shifts stay strictly within the surface's shrunk
 * bounds (`size * (1 - scale) / 2 * 0.95`) so the dialog never clips inside a wrapped window.
 */
fun computePredictiveBackTransform(
    progress: Float,
    swipeEdge: Int,
    widthPx: Float,
    heightPx: Float,
    touchDeltaYPx: Float,
    maxShiftPx: Float,
    minVerticalDragRangePx: Float,
    maxVerticalDragRangePx: Float,
): PredictiveBackTransform {
    val clamped = progress.coerceIn(0f, 1f)
    if (clamped == 0f) {
        return PredictiveBackTransform(scale = 1f, translationX = 0f, translationY = 0f)
    }
    val eased = PredictiveBackEasing.transform(clamped)
    val scale = lerp(1f, PREDICTIVE_BACK_MIN_SCALE, eased)
    val directionX = when (swipeEdge) {
        BackEventCompat.EDGE_LEFT -> 1f
        BackEventCompat.EDGE_RIGHT -> -1f
        else -> 0f
    }
    val halfShrinkFraction = (1f - PREDICTIVE_BACK_MIN_SCALE) / 2f * UNCLIPPED_SHIFT_FACTOR
    val fullShiftX = (widthPx * halfShrinkFraction).coerceAtMost(maxShiftPx).coerceAtLeast(0f)
    val fullShiftY = (heightPx * halfShrinkFraction).coerceAtMost(maxShiftPx).coerceAtLeast(0f)
    val verticalRange = heightPx.coerceIn(minVerticalDragRangePx, maxVerticalDragRangePx).coerceAtLeast(1f)
    val verticalRatio = (abs(touchDeltaYPx) / verticalRange).coerceIn(0f, 1f)

    return PredictiveBackTransform(
        scale = scale,
        translationX = directionX * fullShiftX * eased,
        translationY = sign(touchDeltaYPx) * PredictiveBackEasing.transform(verticalRatio) * fullShiftY * eased,
    )
}
