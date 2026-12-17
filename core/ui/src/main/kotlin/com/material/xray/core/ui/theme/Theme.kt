package com.material.xray.core.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material.ripple.RippleAlpha
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RippleConfiguration
import androidx.compose.material3.RippleDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext

@Composable
fun MaterialXrayTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val colorScheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) {
                dynamicDarkColorScheme(context)
            } else {
                dynamicLightColorScheme(context)
            }
        }

        darkTheme -> DefaultBlueDarkColorScheme

        else -> DefaultBlueLightColorScheme
    }
    MaterialTheme(colorScheme = colorScheme) {
        CompositionLocalProvider(LocalRippleConfiguration provides FocusVisibleRippleConfiguration, content = content)
    }
}

// Material's 10% focus layer is too faint to follow across a room with a TV remote. Focus is only
// shown without touch, so this leaves phone taps unchanged.
const val FOCUSED_STATE_LAYER_ALPHA = 0.24f

// Android's monochrome Monet scheme uses an inverted high-contrast primaryContainer (bright light
// gray in dark mode, dark gray in light mode), which makes primaryContainer-tinted cards loud and
// hurts onSurface text contrast. Tone monochrome selections down toward secondaryContainer instead.
val ColorScheme.selectedCardContainer: Color
    get() = if (isMonochrome()) {
        lerp(surfaceContainer, secondaryContainer, MONOCHROME_SELECTION_BLEND)
    } else {
        primaryContainer.copy(alpha = SELECTION_CONTAINER_ALPHA)
    }

internal fun ColorScheme.isMonochrome(): Boolean = primary.isAchromatic() &&
    primaryContainer.isAchromatic() &&
    secondary.isAchromatic() &&
    secondaryContainer.isAchromatic()

private fun Color.isAchromatic(): Boolean = maxOf(red, green, blue) - minOf(red, green, blue) <= ACHROMATIC_CHANNEL_TOLERANCE

private const val SELECTION_CONTAINER_ALPHA = 0.55f
private const val MONOCHROME_SELECTION_BLEND = 0.65f
private const val ACHROMATIC_CHANNEL_TOLERANCE = 0.015f

private val FocusVisibleRippleConfiguration = RippleConfiguration(
    rippleAlpha = RippleAlpha(
        draggedAlpha = RippleDefaults.RippleAlpha.draggedAlpha,
        focusedAlpha = FOCUSED_STATE_LAYER_ALPHA,
        hoveredAlpha = RippleDefaults.RippleAlpha.hoveredAlpha,
        pressedAlpha = RippleDefaults.RippleAlpha.pressedAlpha,
    ),
)

private val DefaultBlueLightColorScheme = lightColorScheme(
    primary = Color(0xFF0B57D0),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD3E3FD),
    onPrimaryContainer = Color(0xFF041E49),
    secondary = Color(0xFF006A6A),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFF9CF1F1),
    onSecondaryContainer = Color(0xFF002020),
)

private val DefaultBlueDarkColorScheme = darkColorScheme(
    primary = Color(0xFFA8C7FA),
    onPrimary = Color(0xFF062E6F),
    primaryContainer = Color(0xFF0842A0),
    onPrimaryContainer = Color(0xFFD3E3FD),
    secondary = Color(0xFF80D4D4),
    onSecondary = Color(0xFF003737),
    secondaryContainer = Color(0xFF004F4F),
    onSecondaryContainer = Color(0xFF9CF1F1),
)
