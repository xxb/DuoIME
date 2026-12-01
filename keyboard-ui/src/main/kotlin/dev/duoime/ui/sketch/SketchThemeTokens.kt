// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.sketch

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import dev.duoime.core.sketch.SketchColorId
import dev.duoime.ui.theme.DuoThemePreset

/**
 * Theme-mapped canvas, grid, ink, and overlay palette for [DuoSketchPanel].
 *
 * Hosts can optionally provide an independent [exportPalette] so on-screen rendering (for example,
 * a high-contrast E-Ink display theme) can export rich dark or full-color PNGs via
 * [SketchBitmapExporter].
 */
@Immutable
public data class DuoSketchPalette(
    public val canvasBackground: Color,
    public val gridLine: Color,
    public val contentFrameBorder: Color,
    public val toolOverlayAccent: Color,
    public val inkPrimary: Color,
    public val accentCyan: Color,
    public val accentRed: Color,
    public val accentAmber: Color,
    public val isEink: Boolean,
    public val exportPalette: DuoSketchPalette? = null
) {
    public fun colorFor(colorId: SketchColorId): Color = when (colorId) {
        SketchColorId.INK_PRIMARY -> inkPrimary
        SketchColorId.ACCENT_CYAN -> accentCyan
        SketchColorId.ACCENT_RED -> accentRed
        SketchColorId.ACCENT_AMBER -> accentAmber
    }

    /**
     * Resolves the palette used for PNG/bitmap export: returns [exportPalette] when supplied,
     * falling back to `this`.
     */
    public fun resolvedExportPalette(): DuoSketchPalette = exportPalette ?: this
}

public val DuoDarkSketchPalette: DuoSketchPalette = DuoSketchPalette(
    canvasBackground = Color(0xFF0A0C10),
    gridLine = Color(0x38293140),
    contentFrameBorder = Color(0x733B475C),
    toolOverlayAccent = Color(0xFF7CC4FA),
    inkPrimary = Color(0xFFF3F6FB),
    accentCyan = Color(0xFF7CC4FA),
    accentRed = Color(0xFFF87171),
    accentAmber = Color(0xFFFBBF24),
    isEink = false
)

public val DuoLightSketchPalette: DuoSketchPalette = DuoSketchPalette(
    canvasBackground = Color(0xFFFFFFFF),
    gridLine = Color(0x40CBD5E1),
    contentFrameBorder = Color(0xFF94A3B8),
    toolOverlayAccent = Color(0xFF2563EB),
    inkPrimary = Color(0xFF111827),
    accentCyan = Color(0xFF0B7A88),
    accentRed = Color(0xFFB52A2A),
    accentAmber = Color(0xFF9C5D00),
    isEink = false
)

public val DuoEinkSketchPalette: DuoSketchPalette = DuoSketchPalette(
    canvasBackground = Color(0xFFFFFFFF),
    gridLine = Color(0xFFCCCCCC),
    contentFrameBorder = Color(0xFF000000),
    toolOverlayAccent = Color(0xFF000000),
    inkPrimary = Color(0xFF000000),
    accentCyan = Color(0xFF2B2B2B),
    accentRed = Color(0xFF555555),
    accentAmber = Color(0xFF777777),
    isEink = true
)

public val LocalDuoSketchPalette: ProvidableCompositionLocal<DuoSketchPalette> =
    staticCompositionLocalOf { DuoDarkSketchPalette }

/**
 * Resolves the concrete [DuoSketchPalette] for a [DuoThemePreset].
 */
public fun DuoThemePreset.toSketchPalette(): DuoSketchPalette = when (this) {
    DuoThemePreset.DARK -> DuoDarkSketchPalette
    DuoThemePreset.LIGHT -> DuoLightSketchPalette
    DuoThemePreset.EINK -> DuoEinkSketchPalette
}
