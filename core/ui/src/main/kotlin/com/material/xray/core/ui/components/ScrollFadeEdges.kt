package com.material.xray.core.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp

/**
 * Fades a scrolling list into the background at both ends, so content that is cut off looks cut off
 * rather than clipped.
 *
 * Overlays the list, so it belongs in the same [Box] and after the list in the composition order.
 * Defaults to the screen's surface colour; dialogs can supply their own container colour.
 */
@Composable
fun BoxScope.ScrollFadeEdges(modifier: Modifier = Modifier, fadeColor: Color = MaterialTheme.colorScheme.surface, bottom: Boolean = true, top: Boolean = true) {
    val topAlpha by animateFloatAsState(if (top) 1f else 0f, tween(180), label = "scrollTopFade")
    Box(modifier = modifier.matchParentSize()) {
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .height(12.dp)
                .graphicsLayer { alpha = topAlpha }
                .background(
                    Brush.verticalGradient(
                        0f to fadeColor,
                        0.25f to fadeColor.copy(alpha = 0.65f),
                        0.55f to fadeColor.copy(alpha = 0.24f),
                        0.8f to fadeColor.copy(alpha = 0.06f),
                        1f to fadeColor.copy(alpha = 0f),
                    ),
                ),
        )
        if (bottom) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(16.dp)
                    .background(
                        Brush.verticalGradient(
                            0f to fadeColor.copy(alpha = 0f),
                            0.2f to fadeColor.copy(alpha = 0.06f),
                            0.45f to fadeColor.copy(alpha = 0.24f),
                            0.75f to fadeColor.copy(alpha = 0.65f),
                            1f to fadeColor,
                        ),
                    ),
            )
        }
    }
}
