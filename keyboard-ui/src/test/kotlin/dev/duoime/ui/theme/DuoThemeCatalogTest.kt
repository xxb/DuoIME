// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import dev.duoime.core.protocol.ExtensionThemeHint
import dev.duoime.ui.sketch.toSketchPalette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DuoThemeCatalogTest {

    @Test
    fun allCuratedSkinsHaveUniqueIdsAndResolveCleanly() {
        val ids = DuoThemeCatalog.skins.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue("Expected at least 12 curated skins", DuoThemeCatalog.skins.size >= 12)

        for (skin in DuoThemeCatalog.skins) {
            assertNotNull(DuoThemeCatalog.skinById(skin.id))
            val resolved = DuoThemeCatalog.resolveSkin(skin.id, systemIsDark = true)
            assertEquals(skin.id, resolved.skinId)
            if (skin.category == DuoThemeCategory.EINK) {
                assertEquals(DuoThemePreset.EINK, resolved.preset)
                assertTrue(resolved.sketchPalette.isEink)
            } else if (skin.category != DuoThemeCategory.DYNAMIC) {
                assertEquals(skin.basePreset, resolved.preset)
                assertFalse(resolved.sketchPalette.isEink)
            }
        }
        assertNull(DuoThemeCatalog.skinById("nonexistent_skin"))
    }

    @Test
    fun dynamicSkinAdaptsToSystemDarkModeAndUsesDynamicProviderWhenAvailable() {
        val customDark = DuoDarkColors.copy(accentKeyBackground = Color(0xFF112233))
        val customLight = DuoLightColors.copy(accentKeyBackground = Color(0xFF445566))
        val provider: (Boolean) -> DuoColorTokens? = { isDark -> if (isDark) customDark else customLight }

        val resolvedDark = DuoThemeCatalog.resolveSkin(
            skinId = DuoThemeCatalog.SKIN_DYNAMIC,
            systemIsDark = true,
            dynamicColorsProvider = provider
        )
        assertEquals(DuoThemePreset.DARK, resolvedDark.preset)
        assertEquals(customDark, resolvedDark.colors)

        val resolvedLight = DuoThemeCatalog.resolveSkin(
            skinId = DuoThemeCatalog.SKIN_DYNAMIC,
            systemIsDark = false,
            dynamicColorsProvider = provider
        )
        assertEquals(DuoThemePreset.LIGHT, resolvedLight.preset)
        assertEquals(customLight, resolvedLight.colors)

        val fallbackLight = DuoThemeCatalog.resolveSkin(
            skinId = DuoThemeCatalog.SKIN_DYNAMIC,
            systemIsDark = false,
            dynamicColorsProvider = null
        )
        assertEquals(DuoThemePreset.LIGHT, fallbackLight.preset)
        assertEquals(DuoLightColors, fallbackLight.colors)
    }

    @Test
    fun hostThemeHintResolvesKnownSkinsPresetsAndHexColorOverridesSafely() {
        val fallback = DuoThemeCatalog.resolveSkin(DuoThemeCatalog.SKIN_MIDNIGHT)

        val bySkin = DuoThemeCatalog.resolveHostHint(
            hint = ExtensionThemeHint(preset = "light", skinId = DuoThemeCatalog.SKIN_PARCHMENT),
            systemIsDark = true,
            fallback = fallback
        )
        assertEquals(DuoThemeCatalog.SKIN_PARCHMENT, bySkin.skinId)
        assertEquals(DuoThemePreset.LIGHT, bySkin.preset)
        assertEquals(DuoParchmentColors, bySkin.colors)

        val byPresetOnly = DuoThemeCatalog.resolveHostHint(
            hint = ExtensionThemeHint(preset = "eink"),
            systemIsDark = true,
            fallback = fallback
        )
        assertEquals(DuoThemeCatalog.SKIN_EINK_MONO, byPresetOnly.skinId)
        assertEquals(DuoThemePreset.EINK, byPresetOnly.preset)

        // Custom host hex color overrides apply on non-EINK themes with readable accent/ink contrast
        val withColors = DuoThemeCatalog.resolveHostHint(
            hint = ExtensionThemeHint(
                preset = "dark",
                accentColorArgb = 0xFFFFD54FL,
                backgroundColorArgb = 0xFF101418L,
                surfaceColorArgb = 0xFF222A32L
            ),
            systemIsDark = true,
            fallback = fallback
        )
        assertEquals(Color(0xFF101418), withColors.colors.keyboardBackground)
        assertEquals(Color(0xFF222A32), withColors.colors.keyBackground)
        assertEquals(Color(0xFFFFD54F), withColors.colors.accentKeyBackground)
        // Bright yellow accent automatically picks dark text ink for contrast
        assertEquals(Color(0xFF14181F), withColors.colors.accentKeyText)

        // E-Ink host hint ignores color overrides to preserve monochrome clarity
        val einkHint = DuoThemeCatalog.resolveHostHint(
            hint = ExtensionThemeHint(
                skinId = DuoThemeCatalog.SKIN_EINK_MONO,
                accentColorArgb = 0xFFFF00FFL,
                backgroundColorArgb = 0xFF123456L
            ),
            systemIsDark = true,
            fallback = fallback
        )
        assertEquals(DuoEinkColors, einkHint.colors)
    }

    @Test
    fun hostOverridesPickWcagContrastRetunePressedFillsAndPreserveFallbackWhenUnchanged() {
        val customSketch = DuoThemePreset.DARK.toSketchPalette().copy(
            toolOverlayAccent = Color(0xFF00AAFF),
            exportPalette = DuoThemePreset.LIGHT.toSketchPalette()
        )
        val customFallback = DuoThemeCatalog.resolveSkin(DuoThemeCatalog.SKIN_MIDNIGHT).copy(
            sketchPalette = customSketch
        )

        // Unknown skin with no color overrides preserves custom fallback sketch/export palette untouched
        val unchanged = DuoThemeCatalog.resolveHostHint(
            hint = ExtensionThemeHint(skinId = "future_unknown_skin"),
            systemIsDark = true,
            fallback = customFallback
        )
        assertEquals(customFallback, unchanged)
        assertEquals(customSketch, unchanged.sketchPalette)

        // Mid-tone #AAAAAA (luminance ~0.40) picks dark ink via WCAG contrast ratio, not light ink
        val midTone = DuoThemeCatalog.resolveHostHint(
            hint = ExtensionThemeHint(preset = "dark", accentColorArgb = 0xFFAAAAAAL),
            systemIsDark = true,
            fallback = customFallback
        )
        assertEquals(Color(0xFF14181F), midTone.colors.accentKeyText)

        // Dark background + light white surface retunes pressed fills and keeps sketch ink contrasting against canvas
        val darkCanvasLightKeys = DuoThemeCatalog.resolveHostHint(
            hint = ExtensionThemeHint(preset = "dark", surfaceColorArgb = 0xFFFFFFFFL),
            systemIsDark = true,
            fallback = customFallback
        )
        assertEquals(Color(0xFF14181F), darkCanvasLightKeys.colors.keyText)
        assertTrue(
            "Pressed fill should stay bright enough for dark key text",
            darkCanvasLightKeys.colors.keyPressedBackground != DuoDarkColors.keyPressedBackground
        )
        assertTrue(
            "Pressed action fill should retune away from original dark fill",
            darkCanvasLightKeys.colors.actionKeyPressedBackground != DuoDarkColors.actionKeyPressedBackground
        )
        // Sketch canvas stays dark, so primary ink must remain light for readability
        assertEquals(Color(0xFFF5F7FA), darkCanvasLightKeys.sketchPalette.inkPrimary)

        // Background-only white override on dark theme retunes bar, key text, secondary text, and preedit >= 4.5:1
        val bgOnlyLight = DuoThemeCatalog.resolveHostHint(
            hint = ExtensionThemeHint(backgroundColorArgb = 0xFFFFFFFFL),
            systemIsDark = true,
            fallback = customFallback
        )
        val barLum = bgOnlyLight.colors.barBackground.luminance()
        for (barInk in listOf(
            bgOnlyLight.colors.preeditText,
            bgOnlyLight.colors.keyText,
            bgOnlyLight.colors.keySecondaryText
        )) {
            val lum = barInk.luminance()
            val contrast = (maxOf(lum, barLum) + 0.05f) / (minOf(lum, barLum) + 0.05f)
            assertTrue("Expected WCAG AA bar text contrast >= 4.5, got $contrast", contrast >= 4.5f)
        }

        // Background matching default cyan ink retunes all sketch accent inks to stay visible on canvas
        val cyanCanvas = DuoThemeCatalog.resolveHostHint(
            hint = ExtensionThemeHint(backgroundColorArgb = 0xFF7CC4FAL),
            systemIsDark = true,
            fallback = customFallback
        )
        val canvasLum = cyanCanvas.sketchPalette.canvasBackground.luminance()
        for (strokeColor in listOf(
            cyanCanvas.sketchPalette.inkPrimary,
            cyanCanvas.sketchPalette.accentCyan,
            cyanCanvas.sketchPalette.accentRed,
            cyanCanvas.sketchPalette.accentAmber,
            cyanCanvas.sketchPalette.toolOverlayAccent
        )) {
            val lum = strokeColor.luminance()
            val strokeContrast = (maxOf(lum, canvasLum) + 0.05f) / (minOf(lum, canvasLum) + 0.05f)
            assertTrue("Expected sketch stroke contrast >= 4.5, got $strokeContrast", strokeContrast >= 4.5f)
        }

        // Mid-gray #808080 surface on dark fallback keeps action and pressed fills >= 4.5:1 against shared keyText
        val midGraySurface = DuoThemeCatalog.resolveHostHint(
            hint = ExtensionThemeHint(surfaceColorArgb = 0xFF808080L),
            systemIsDark = true,
            fallback = customFallback
        )
        val keyInkLum = midGraySurface.colors.keyText.luminance()
        for (fill in listOf(
            midGraySurface.colors.keyBackground,
            midGraySurface.colors.keyPressedBackground,
            midGraySurface.colors.actionKeyBackground,
            midGraySurface.colors.actionKeyPressedBackground,
            midGraySurface.colors.barBackground
        )) {
            val fillLum = fill.luminance()
            val fillContrast = (maxOf(keyInkLum, fillLum) + 0.05f) / (minOf(keyInkLum, fillLum) + 0.05f)
            assertTrue("Expected key/action/bar fill contrast >= 4.5, got $fillContrast", fillContrast >= 4.5f)
        }

        // Mid-gray #808080 accent keeps accent pressed fill >= 4.5:1 against accentKeyText
        val midGrayAccent = DuoThemeCatalog.resolveHostHint(
            hint = ExtensionThemeHint(accentColorArgb = 0xFF808080L),
            systemIsDark = true,
            fallback = customFallback
        )
        val accentInkLum = midGrayAccent.colors.accentKeyText.luminance()
        val accentPressedLum = midGrayAccent.colors.accentKeyPressedBackground.luminance()
        val accentPressedContrast =
            (maxOf(accentInkLum, accentPressedLum) + 0.05f) / (minOf(accentInkLum, accentPressedLum) + 0.05f)
        assertTrue("Expected accent pressed contrast >= 4.5, got $accentPressedContrast", accentPressedContrast >= 4.5f)
    }
}
