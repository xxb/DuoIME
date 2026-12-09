// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.theme

import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.duoime.ui.sketch.DuoSketchPalette
import dev.duoime.ui.sketch.LocalDuoSketchPalette
import dev.duoime.ui.sketch.toSketchPalette

/**
 * Behavioral & default visual preset for DuoIME surfaces (decoupled from Material 3).
 *
 * Visual tokens ([DuoColorTokens], [DuoDimensionTokens], [DuoSketchPalette]) can be overridden
 * independently via [DuoTheme] while preserving the behavioral preset (for example, keeping
 * [EINK]'s animation-off and paged-candidate behavior with custom host colors or a dark export
 * sketch palette).
 */
public enum class DuoThemePreset {
    DARK,
    LIGHT,
    EINK;

    /** Whether ripples and continuous animations are disabled (true on [EINK]). */
    public val disableAnimations: Boolean
        get() = this == EINK

    /** Whether candidate browsing defaults to paged controls rather than continuous scroll. */
    public val defaultPagedCandidates: Boolean
        get() = this == EINK

    public fun toColorTokens(): DuoColorTokens = when (this) {
        DARK -> DuoDarkColors
        LIGHT -> DuoLightColors
        EINK -> DuoEinkColors
    }

    public companion object {
        public fun fromNameOrDefault(raw: String?, fallback: DuoThemePreset = DARK): DuoThemePreset {
            val normalized = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return fallback
            return entries.firstOrNull { it.name.equals(normalized, ignoreCase = true) } ?: fallback
        }
    }
}

/**
 * OLED-friendly minimalist color tokens for DuoIME (decoupled from Material 3).
 */
@Immutable
public data class DuoColorTokens(
    public val keyboardBackground: Color,
    public val barBackground: Color,
    public val keyBackground: Color,
    public val keyPressedBackground: Color,
    public val actionKeyBackground: Color,
    public val actionKeyPressedBackground: Color,
    public val accentKeyBackground: Color,
    public val accentKeyPressedBackground: Color,
    public val keyText: Color,
    public val keySecondaryText: Color,
    public val accentKeyText: Color,
    public val keyBorder: Color,
    public val chipBackground: Color,
    public val chipSelectedBackground: Color,
    public val chipText: Color,
    public val chipSelectedText: Color,
    public val preeditText: Color,
    public val divider: Color,
    public val disabledScrim: Color,
    public val warningBackground: Color,
    public val warningText: Color
)

/**
 * Shared muted foreground for disabled controls so brightened [DuoColorTokens.keySecondaryText]
 * (for readable keycap flick hints) never makes disabled buttons appear interactive.
 */
internal fun DuoColorTokens.disabledTextColor(): Color = keySecondaryText.copy(alpha = 0.45f)

/**
 * Applies a surface background only when [color] has positive alpha so hosts passing
 * [Color.Transparent] for [DuoColorTokens.keyboardBackground] or [DuoColorTokens.barBackground]
 * incur zero opaque fill or redundant draw node.
 */
internal fun Modifier.surfaceBackground(color: Color): Modifier = if (color.alpha > 0f) background(color) else this

@Immutable
public data class DuoDimensionTokens(
    public val keyCornerRadius: Dp = 8.dp,
    public val keyHorizontalGap: Dp = 4.dp,
    public val keyVerticalGap: Dp = 6.dp,
    public val gridHorizontalPadding: Dp = 6.dp,
    public val gridVerticalPadding: Dp = 6.dp,
    public val toolbarHeight: Dp = 52.dp,
    public val candidateBarHeight: Dp = 52.dp,
    public val syllableBarHeight: Dp = 50.dp,
    public val accessoryBarHeight: Dp = 40.dp
) {
    public val candidateFontSp: Float
        get() = (candidateBarHeight.value * 0.35f).coerceIn(16f, 25f)

    public val barButtonFontSp: Float
        get() = (candidateBarHeight.value * 0.30f).coerceIn(15f, 22f)

    public val preeditFontSp: Float
        get() = (candidateBarHeight.value * 0.25f).coerceIn(13f, 19f)

    public val toolbarFontSp: Float
        get() = (toolbarHeight.value * 0.25f).coerceIn(12f, 18f)

    internal val accessoryFontSp: Float
        get() = (accessoryBarHeight.value * 0.31f).coerceIn(12f, 15.5f)

    public val syllableFontSp: Float
        get() = (syllableBarHeight.value * 0.32f).coerceIn(14f, 21f)
}

private const val MIN_ADAPTIVE_HEADER_HEIGHT_DP: Float = 40f
private const val MIN_ADAPTIVE_SYLLABLE_HEIGHT_DP: Float = 34f
private const val MIN_ADAPTIVE_ACCESSORY_HEIGHT_DP: Float = 34f
private const val MAX_ADAPTIVE_HEADER_HEIGHT_DP: Float = 76f
private const val MAX_ADAPTIVE_SYLLABLE_HEIGHT_DP: Float = 64f
private const val MAX_ADAPTIVE_ACCESSORY_HEIGHT_DP: Float = 54f
private const val ADAPTIVE_SYLLABLE_ROW_RATIO: Float = 0.85f
internal const val ADAPTIVE_ACCESSORY_ROW_RATIO: Float = 0.78f

/**
 * Scales the top header ([DuoDimensionTokens.toolbarHeight] == [DuoDimensionTokens.candidateBarHeight])
 * and T9 [DuoDimensionTokens.syllableBarHeight] proportionally to the rendered key row height inside
 * [availableHeightDp] (accounting for dividers, grid padding, and inter-row `keyVerticalGap`),
 * clamped within `40..76.dp` (header) and `34..64.dp` (syllable rail).
 *
 * Compact-mode trade-off: unbounded [DuoDefaultDimensions] (`52/52/50.dp`) and standard `>= 360.dp`
 * layouts preserve `>= 48.dp` inner header touch targets (with T9's `0.85x` syllable rail staying
 * near `48.dp` and reaching `>= 48.dp` inner height on taller surfaces), whereas compact T9 heights
 * (`< 320.dp`) relax smoothly down to `40.dp` header (`36.dp` inner chip height) and `34.dp` syllable
 * rail (`32.dp` inner chip height) so `KeyGridGeometry` key rows degrade gracefully to `38.5.dp`
 * (at `260.dp`) rather than collapsing.
 */
@Suppress("LongParameterList")
internal fun resolveAdaptiveDimensions(
    availableHeightDp: Float,
    keyRowCount: Int,
    hasSyllableRail: Boolean,
    base: DuoDimensionTokens = DuoDefaultDimensions,
    hasHeader: Boolean = true,
    hasAccessoryBar: Boolean = false
): DuoDimensionTokens {
    val safeHeight = if (availableHeightDp.isFinite()) availableHeightDp else 0f
    val safeRows = keyRowCount.coerceAtLeast(1)
    val overheadDp = (if (hasHeader) 1f else 0f) +
        (if (hasAccessoryBar) 1f else 0f) +
        (if (hasSyllableRail) 1f else 0f) +
        base.gridVerticalPadding.value * 2f +
        base.keyVerticalGap.value * (safeRows - 1)
    val rowUnits = safeRows.toFloat() +
        (if (hasHeader) 1f else 0f) +
        (if (hasAccessoryBar) ADAPTIVE_ACCESSORY_ROW_RATIO else 0f) +
        (if (hasSyllableRail) ADAPTIVE_SYLLABLE_ROW_RATIO else 0f)
    val targetRowDp = (safeHeight - overheadDp).coerceAtLeast(1f) / rowUnits
    val headerHeight = targetRowDp.coerceIn(MIN_ADAPTIVE_HEADER_HEIGHT_DP, MAX_ADAPTIVE_HEADER_HEIGHT_DP).dp
    val syllableHeight = (targetRowDp * ADAPTIVE_SYLLABLE_ROW_RATIO)
        .coerceIn(MIN_ADAPTIVE_SYLLABLE_HEIGHT_DP, MAX_ADAPTIVE_SYLLABLE_HEIGHT_DP)
        .dp
    val accessoryHeight = (targetRowDp * ADAPTIVE_ACCESSORY_ROW_RATIO)
        .coerceIn(MIN_ADAPTIVE_ACCESSORY_HEIGHT_DP, MAX_ADAPTIVE_ACCESSORY_HEIGHT_DP)
        .dp
    return base.copy(
        toolbarHeight = headerHeight,
        candidateBarHeight = headerHeight,
        syllableBarHeight = syllableHeight,
        accessoryBarHeight = accessoryHeight
    )
}

public val DuoDarkColors: DuoColorTokens = DuoColorTokens(
    keyboardBackground = Color(0xFF0A0C10),
    barBackground = Color(0xFF11141B),
    keyBackground = Color(0xFF1B202A),
    keyPressedBackground = Color(0xFF2D4B7A),
    actionKeyBackground = Color(0xFF232936),
    actionKeyPressedBackground = Color(0xFF36455E),
    accentKeyBackground = Color(0xFF2B6CB0),
    accentKeyPressedBackground = Color(0xFF3B82F6),
    keyText = Color(0xFFF3F6FB),
    keySecondaryText = Color(0xFFCBD5E1),
    accentKeyText = Color(0xFFFFFFFF),
    keyBorder = Color(0xFF293140),
    chipBackground = Color(0xFF1C222E),
    chipSelectedBackground = Color(0xFF2B6CB0),
    chipText = Color(0xFFE2E8F0),
    chipSelectedText = Color(0xFFFFFFFF),
    preeditText = Color(0xFF7CC4FA),
    divider = Color(0xFF222836),
    disabledScrim = Color(0x66000000),
    warningBackground = Color(0xFF3B2508),
    warningText = Color(0xFFFFE0A3)
)

public val DuoLightColors: DuoColorTokens = DuoColorTokens(
    keyboardBackground = Color(0xFFECEFF4),
    barBackground = Color(0xFFF7F9FC),
    keyBackground = Color(0xFFFFFFFF),
    keyPressedBackground = Color(0xFFCCE0FF),
    actionKeyBackground = Color(0xFFD8DEE9),
    actionKeyPressedBackground = Color(0xFFBAC7DD),
    accentKeyBackground = Color(0xFF2563EB),
    accentKeyPressedBackground = Color(0xFF1D4ED8),
    keyText = Color(0xFF111827),
    keySecondaryText = Color(0xFF374151),
    accentKeyText = Color(0xFFFFFFFF),
    keyBorder = Color(0xFFD1D5DB),
    chipBackground = Color(0xFFE5E9F0),
    chipSelectedBackground = Color(0xFF2563EB),
    chipText = Color(0xFF1F2937),
    chipSelectedText = Color(0xFFFFFFFF),
    preeditText = Color(0xFF1D4ED8),
    divider = Color(0xFFD1D5DB),
    disabledScrim = Color(0x44FFFFFF),
    warningBackground = Color(0xFFFFF4D6),
    warningText = Color(0xFF664400)
)

public val DuoEinkColors: DuoColorTokens = DuoColorTokens(
    keyboardBackground = Color(0xFFFFFFFF),
    barBackground = Color(0xFFFFFFFF),
    keyBackground = Color(0xFFFFFFFF),
    keyPressedBackground = Color(0xFFCCCCCC),
    actionKeyBackground = Color(0xFFFFFFFF),
    actionKeyPressedBackground = Color(0xFFCCCCCC),
    accentKeyBackground = Color(0xFF000000),
    accentKeyPressedBackground = Color(0xFF333333),
    keyText = Color(0xFF000000),
    keySecondaryText = Color(0xFF1F1F1F),
    accentKeyText = Color(0xFFFFFFFF),
    keyBorder = Color(0xFF000000),
    chipBackground = Color(0xFFFFFFFF),
    chipSelectedBackground = Color(0xFF000000),
    chipText = Color(0xFF000000),
    chipSelectedText = Color(0xFFFFFFFF),
    preeditText = Color(0xFF000000),
    divider = Color(0xFF000000),
    disabledScrim = Color(0x33000000),
    warningBackground = Color(0xFFFFFFFF),
    warningText = Color(0xFF000000)
)

public val DuoDefaultDimensions: DuoDimensionTokens = DuoDimensionTokens()

public val LocalDuoThemePreset: ProvidableCompositionLocal<DuoThemePreset> =
    staticCompositionLocalOf { DuoThemePreset.DARK }
public val LocalDuoColors: ProvidableCompositionLocal<DuoColorTokens> =
    staticCompositionLocalOf { DuoDarkColors }
public val LocalDuoDimensions: ProvidableCompositionLocal<DuoDimensionTokens> =
    staticCompositionLocalOf { DuoDefaultDimensions }

@Composable
public fun DuoTheme(
    preset: DuoThemePreset = DuoThemePreset.DARK,
    colors: DuoColorTokens = preset.toColorTokens(),
    dimensions: DuoDimensionTokens = DuoDefaultDimensions,
    sketchPalette: DuoSketchPalette = preset.toSketchPalette(),
    content: @Composable () -> Unit
) {
    CompositionLocalProvider(
        LocalDuoThemePreset provides preset,
        LocalDuoColors provides colors,
        LocalDuoDimensions provides dimensions,
        LocalDuoSketchPalette provides sketchPalette,
        content = content
    )
}

@Composable
public fun DuoTheme(
    darkTheme: Boolean,
    colors: DuoColorTokens = if (darkTheme) DuoDarkColors else DuoLightColors,
    dimensions: DuoDimensionTokens = DuoDefaultDimensions,
    sketchPalette: DuoSketchPalette = (if (darkTheme) DuoThemePreset.DARK else DuoThemePreset.LIGHT)
        .toSketchPalette(),
    content: @Composable () -> Unit
) {
    DuoTheme(
        preset = if (darkTheme) DuoThemePreset.DARK else DuoThemePreset.LIGHT,
        colors = colors,
        dimensions = dimensions,
        sketchPalette = sketchPalette,
        content = content
    )
}
