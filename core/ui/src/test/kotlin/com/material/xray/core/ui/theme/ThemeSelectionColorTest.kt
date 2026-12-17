package com.material.xray.core.ui.theme

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeSelectionColorTest {
    @Test
    fun `monochrome dark scheme tones selection down from bright primaryContainer`() {
        val monochromeDark = darkColorScheme(
            primary = Color(0xFFFFFFFF),
            onPrimary = Color(0xFF1B1B1B),
            primaryContainer = Color(0xFFD4D4D4),
            onPrimaryContainer = Color(0xFF000000),
            secondary = Color(0xFFC6C6C6),
            secondaryContainer = Color(0xFF474747),
            surface = Color(0xFF131313),
            surfaceContainer = Color(0xFF1F1F1F),
        )

        assertTrue(monochromeDark.isMonochrome())
        assertEquals(
            lerp(monochromeDark.surfaceContainer, monochromeDark.secondaryContainer, 0.65f),
            monochromeDark.selectedCardContainer,
        )
    }

    @Test
    fun `monochrome light scheme tones selection down from dark primaryContainer`() {
        val monochromeLight = lightColorScheme(
            primary = Color(0xFF000000),
            onPrimary = Color(0xFFE2E2E2),
            primaryContainer = Color(0xFF3B3B3B),
            onPrimaryContainer = Color(0xFFFFFFFF),
            secondary = Color(0xFF5E5E5E),
            secondaryContainer = Color(0xFFD4D4D4),
            surface = Color(0xFFF9F9F9),
            surfaceContainer = Color(0xFFEEEEEE),
        )

        assertTrue(monochromeLight.isMonochrome())
        assertEquals(
            lerp(monochromeLight.surfaceContainer, monochromeLight.secondaryContainer, 0.65f),
            monochromeLight.selectedCardContainer,
        )
    }

    @Test
    fun `chromatic scheme keeps primaryContainer selection tint`() {
        val chromaticDark = darkColorScheme(
            primary = Color(0xFFA8C7FA),
            primaryContainer = Color(0xFF0842A0),
            secondary = Color(0xFF80D4D4),
            secondaryContainer = Color(0xFF004F4F),
        )

        assertFalse(chromaticDark.isMonochrome())
        assertEquals(
            chromaticDark.primaryContainer.copy(alpha = 0.55f),
            chromaticDark.selectedCardContainer,
        )
    }
}
