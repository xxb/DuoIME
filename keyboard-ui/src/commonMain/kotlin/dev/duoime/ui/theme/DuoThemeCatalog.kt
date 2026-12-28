// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import dev.duoime.core.protocol.ExtensionThemeHint
import dev.duoime.ui.sketch.DuoDarkSketchPalette
import dev.duoime.ui.sketch.DuoEinkSketchPalette
import dev.duoime.ui.sketch.DuoSketchPalette
import dev.duoime.ui.sketch.toSketchPalette

/**
 * Grouping category for built-in curated DuoIME visual skins.
 */
public enum class DuoThemeCategory {
    DARK,
    LIGHT,
    EINK,
    DYNAMIC
}

/**
 * Metadata and preview swatches for a built-in curated DuoIME keyboard skin.
 */
@Immutable
public data class DuoThemeSkin(
    public val id: String,
    public val category: DuoThemeCategory,
    public val basePreset: DuoThemePreset,
    public val previewBackground: Color,
    public val previewKey: Color,
    public val previewAccent: Color
)

/**
 * Fully resolved keyboard visual bundle (behavioral [preset], keycap [colors], and matching
 * whiteboard [sketchPalette]).
 */
@Immutable
public data class DuoResolvedTheme(
    public val skinId: String,
    public val preset: DuoThemePreset,
    public val colors: DuoColorTokens,
    public val sketchPalette: DuoSketchPalette
)

/**
 * Curated eye-friendly built-in theme library for DuoIME, plus protocol [ExtensionThemeHint]
 * resolution for third-party apps.
 */
public object DuoThemeCatalog {
    public const val SKIN_MIDNIGHT: String = "midnight"
    public const val SKIN_CHARCOAL: String = "charcoal"
    public const val SKIN_NEON_GLASS: String = "neon_glass"
    public const val SKIN_NORD: String = "nord"
    public const val SKIN_WARM_ESPRESSO: String = "warm_espresso"
    public const val SKIN_FOREST_NIGHT: String = "forest_night"

    public const val SKIN_CLOUD_LIGHT: String = "cloud_light"
    public const val SKIN_PARCHMENT: String = "parchment"
    public const val SKIN_MATCHA_MIST: String = "matcha_mist"
    public const val SKIN_LAVENDER_FOG: String = "lavender_fog"

    public const val SKIN_EINK_MONO: String = "eink_mono"
    public const val SKIN_EINK_KALEIDO: String = "eink_kaleido"
    public const val SKIN_DYNAMIC: String = "dynamic"

    public val skins: List<DuoThemeSkin> = listOf(
        // Dark skins
        DuoThemeSkin(
            id = SKIN_MIDNIGHT,
            category = DuoThemeCategory.DARK,
            basePreset = DuoThemePreset.DARK,
            previewBackground = DuoDarkColors.keyboardBackground,
            previewKey = DuoDarkColors.keyBackground,
            previewAccent = DuoDarkColors.accentKeyBackground
        ),
        DuoThemeSkin(
            id = SKIN_CHARCOAL,
            category = DuoThemeCategory.DARK,
            basePreset = DuoThemePreset.DARK,
            previewBackground = DuoCharcoalColors.keyboardBackground,
            previewKey = DuoCharcoalColors.keyBackground,
            previewAccent = DuoCharcoalColors.preeditText
        ),
        DuoThemeSkin(
            id = SKIN_NEON_GLASS,
            category = DuoThemeCategory.DARK,
            basePreset = DuoThemePreset.DARK,
            previewBackground = DuoNeonGlassColors.keyboardBackground,
            previewKey = DuoNeonGlassColors.keyBackground,
            previewAccent = DuoNeonGlassColors.preeditText
        ),
        DuoThemeSkin(
            id = SKIN_NORD,
            category = DuoThemeCategory.DARK,
            basePreset = DuoThemePreset.DARK,
            previewBackground = DuoNordColors.keyboardBackground,
            previewKey = DuoNordColors.keyBackground,
            previewAccent = DuoNordColors.preeditText
        ),
        DuoThemeSkin(
            id = SKIN_WARM_ESPRESSO,
            category = DuoThemeCategory.DARK,
            basePreset = DuoThemePreset.DARK,
            previewBackground = DuoWarmEspressoColors.keyboardBackground,
            previewKey = DuoWarmEspressoColors.keyBackground,
            previewAccent = DuoWarmEspressoColors.accentKeyBackground
        ),
        DuoThemeSkin(
            id = SKIN_FOREST_NIGHT,
            category = DuoThemeCategory.DARK,
            basePreset = DuoThemePreset.DARK,
            previewBackground = DuoForestNightColors.keyboardBackground,
            previewKey = DuoForestNightColors.keyBackground,
            previewAccent = DuoForestNightColors.accentKeyBackground
        ),
        // Light skins
        DuoThemeSkin(
            id = SKIN_CLOUD_LIGHT,
            category = DuoThemeCategory.LIGHT,
            basePreset = DuoThemePreset.LIGHT,
            previewBackground = DuoLightColors.keyboardBackground,
            previewKey = DuoLightColors.keyBackground,
            previewAccent = DuoLightColors.accentKeyBackground
        ),
        DuoThemeSkin(
            id = SKIN_PARCHMENT,
            category = DuoThemeCategory.LIGHT,
            basePreset = DuoThemePreset.LIGHT,
            previewBackground = DuoParchmentColors.keyboardBackground,
            previewKey = DuoParchmentColors.keyBackground,
            previewAccent = DuoParchmentColors.accentKeyBackground
        ),
        DuoThemeSkin(
            id = SKIN_MATCHA_MIST,
            category = DuoThemeCategory.LIGHT,
            basePreset = DuoThemePreset.LIGHT,
            previewBackground = DuoMatchaMistColors.keyboardBackground,
            previewKey = DuoMatchaMistColors.keyBackground,
            previewAccent = DuoMatchaMistColors.accentKeyBackground
        ),
        DuoThemeSkin(
            id = SKIN_LAVENDER_FOG,
            category = DuoThemeCategory.LIGHT,
            basePreset = DuoThemePreset.LIGHT,
            previewBackground = DuoLavenderFogColors.keyboardBackground,
            previewKey = DuoLavenderFogColors.keyBackground,
            previewAccent = DuoLavenderFogColors.accentKeyBackground
        ),
        // E-Ink skins
        DuoThemeSkin(
            id = SKIN_EINK_MONO,
            category = DuoThemeCategory.EINK,
            basePreset = DuoThemePreset.EINK,
            previewBackground = DuoEinkColors.keyboardBackground,
            previewKey = DuoEinkColors.keyBackground,
            previewAccent = DuoEinkColors.accentKeyBackground
        ),
        DuoThemeSkin(
            id = SKIN_EINK_KALEIDO,
            category = DuoThemeCategory.EINK,
            basePreset = DuoThemePreset.EINK,
            previewBackground = DuoEinkKaleidoColors.keyboardBackground,
            previewKey = DuoEinkKaleidoColors.keyBackground,
            previewAccent = DuoEinkKaleidoColors.accentKeyBackground
        ),
        // System Material You dynamic skin
        DuoThemeSkin(
            id = SKIN_DYNAMIC,
            category = DuoThemeCategory.DYNAMIC,
            basePreset = DuoThemePreset.DARK,
            previewBackground = Color(0xFF1F2630),
            previewKey = Color(0xFF4F7CAC),
            previewAccent = Color(0xFF9AC6C5)
        )
    )

    private val skinsById: Map<String, DuoThemeSkin> = skins.associateBy { it.id }

    public fun skinById(id: String?): DuoThemeSkin? {
        val trimmed = id?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val normalized = buildString(trimmed.length) {
            for (ch in trimmed) {
                append(if (ch in 'A'..'Z') (ch.code + ('a'.code - 'A'.code)).toChar() else ch)
            }
        }
        return skinsById[normalized]
    }

    public fun defaultSkinIdForPreset(preset: DuoThemePreset): String = when (preset) {
        DuoThemePreset.DARK -> SKIN_MIDNIGHT
        DuoThemePreset.LIGHT -> SKIN_CLOUD_LIGHT
        DuoThemePreset.EINK -> SKIN_EINK_MONO
    }

    public fun skinsForCategory(category: DuoThemeCategory): List<DuoThemeSkin> =
        skins.filter { it.category == category }

    public fun resolveSkin(
        skinId: String?,
        systemIsDark: Boolean = false,
        fallbackPreset: DuoThemePreset = DuoThemePreset.DARK,
        dynamicColorsProvider: ((Boolean) -> DuoColorTokens?)? = null
    ): DuoResolvedTheme {
        val normalizedId = skinById(skinId)?.id ?: defaultSkinIdForPreset(fallbackPreset)
        if (normalizedId == SKIN_DYNAMIC) {
            val preset = if (systemIsDark) DuoThemePreset.DARK else DuoThemePreset.LIGHT
            val dynamicColors = dynamicColorsProvider?.invoke(systemIsDark)
                ?: if (systemIsDark) DuoDarkColors else DuoLightColors
            return DuoResolvedTheme(
                skinId = SKIN_DYNAMIC,
                preset = preset,
                colors = dynamicColors,
                sketchPalette = deriveSketchPalette(preset, dynamicColors)
            )
        }
        val colors = colorsForFixedSkin(normalizedId)
        val preset = skinById(normalizedId)?.basePreset ?: fallbackPreset
        val sketchPalette = sketchPaletteForFixedSkin(normalizedId, preset, colors)
        return DuoResolvedTheme(
            skinId = normalizedId,
            preset = preset,
            colors = colors,
            sketchPalette = sketchPalette
        )
    }

    /**
     * Resolves an optional third-party [ExtensionThemeHint] into a [DuoResolvedTheme], falling
     * back cleanly to [fallback] for any omitted or unrecognized fields.
     */
    public fun resolveHostHint(
        hint: ExtensionThemeHint,
        systemIsDark: Boolean,
        fallback: DuoResolvedTheme,
        dynamicColorsProvider: ((Boolean) -> DuoColorTokens?)? = null
    ): DuoResolvedTheme {
        val base = when {
            skinById(hint.skinId) != null -> resolveSkin(
                skinId = hint.skinId,
                systemIsDark = systemIsDark,
                fallbackPreset = fallback.preset,
                dynamicColorsProvider = dynamicColorsProvider
            )
            hint.preset != null -> {
                val hintedPreset = DuoThemePreset.fromNameOrDefault(hint.preset, fallback.preset)
                resolveSkin(
                    skinId = defaultSkinIdForPreset(hintedPreset),
                    systemIsDark = systemIsDark,
                    fallbackPreset = hintedPreset,
                    dynamicColorsProvider = dynamicColorsProvider
                )
            }
            else -> fallback
        }
        if (base.preset == DuoThemePreset.EINK) return base
        val tunedColors = applyHostColorOverrides(base.colors, hint)
        if (tunedColors == base.colors) return base
        return base.copy(
            colors = tunedColors,
            sketchPalette = deriveSketchPalette(base.preset, tunedColors)
        )
    }

    private fun colorsForFixedSkin(skinId: String): DuoColorTokens = when (skinId) {
        SKIN_CHARCOAL -> DuoCharcoalColors
        SKIN_NEON_GLASS -> DuoNeonGlassColors
        SKIN_NORD -> DuoNordColors
        SKIN_WARM_ESPRESSO -> DuoWarmEspressoColors
        SKIN_FOREST_NIGHT -> DuoForestNightColors
        SKIN_CLOUD_LIGHT -> DuoLightColors
        SKIN_PARCHMENT -> DuoParchmentColors
        SKIN_MATCHA_MIST -> DuoMatchaMistColors
        SKIN_LAVENDER_FOG -> DuoLavenderFogColors
        SKIN_EINK_MONO -> DuoEinkColors
        SKIN_EINK_KALEIDO -> DuoEinkKaleidoColors
        else -> DuoDarkColors
    }

    private fun sketchPaletteForFixedSkin(
        skinId: String,
        preset: DuoThemePreset,
        colors: DuoColorTokens
    ): DuoSketchPalette = when (skinId) {
        SKIN_EINK_MONO -> DuoEinkSketchPalette
        SKIN_EINK_KALEIDO -> DuoEinkSketchPalette.copy(
            toolOverlayAccent = Color(0xFF1B5E9E),
            accentCyan = Color(0xFF1B5E9E),
            accentRed = Color(0xFFB3261E),
            accentAmber = Color(0xFF9E5A00),
            exportPalette = DuoDarkSketchPalette
        )
        else -> deriveSketchPalette(preset, colors)
    }

    private fun deriveSketchPalette(preset: DuoThemePreset, colors: DuoColorTokens): DuoSketchPalette {
        val base = preset.toSketchPalette()
        if (preset == DuoThemePreset.EINK) return base
        val canvas = colors.keyboardBackground
        val ink = contrastingInk(canvas)
        return base.copy(
            canvasBackground = canvas,
            gridLine = ink.copy(alpha = 0.14f),
            contentFrameBorder = ink.copy(alpha = 0.30f),
            toolOverlayAccent = ensureReadableAccent(colors.preeditText, canvas),
            inkPrimary = ink,
            accentCyan = ensureReadableAccent(base.accentCyan, canvas),
            accentRed = ensureReadableAccent(base.accentRed, canvas),
            accentAmber = ensureReadableAccent(base.accentAmber, canvas)
        )
    }

    private fun applyHostColorOverrides(base: DuoColorTokens, hint: ExtensionThemeHint): DuoColorTokens {
        var colors = base
        if (hint.backgroundColorArgb != null || hint.surfaceColorArgb != null) {
            colors = applySurfaceAndBackgroundOverrides(colors, hint)
        }
        hint.accentColorArgb?.let { argb ->
            colors = applyAccentOverride(colors, Color(argb.toInt()).copy(alpha = 1f))
        }
        return colors
    }

    private fun applySurfaceAndBackgroundOverrides(colors: DuoColorTokens, hint: ExtensionThemeHint): DuoColorTokens {
        val bg = hint.backgroundColorArgb?.let { Color(it.toInt()).copy(alpha = 1f) }
            ?: colors.keyboardBackground
        val surface = hint.surfaceColorArgb?.let { Color(it.toInt()).copy(alpha = 1f) }
            ?: if (contrastRatio(bg, colors.keyText) >= 4.5f) {
                colors.keyBackground
            } else {
                blendColors(bg, contrastingInk(bg), 0.06f)
            }
        val ink = contrastingInk(surface)
        val oppositeInk = if (ink == darkInk) lightInk else darkInk
        val barBg = ensureReadableFill(blendColors(bg, surface, 0.25f), surface, ink, oppositeInk, 0.08f)
        val actionBg = ensureReadableFill(blendColors(surface, bg, 0.25f), surface, ink, oppositeInk, 0.12f)
        val keyPressedBg = ensureReadableFill(blendColors(surface, ink, 0.16f), surface, ink, oppositeInk, 0.16f)
        val actionPressedBg = ensureReadableFill(blendColors(actionBg, ink, 0.16f), actionBg, ink, oppositeInk, 0.16f)
        val chipBg = blendColors(surface, bg, 0.2f)
        return colors.copy(
            keyboardBackground = bg,
            barBackground = barBg,
            keyBackground = surface,
            keyPressedBackground = keyPressedBg,
            actionKeyBackground = actionBg,
            actionKeyPressedBackground = actionPressedBg,
            chipBackground = chipBg,
            keyText = ink,
            chipText = contrastingInk(chipBg),
            keySecondaryText = ensureReadableSecondaryInk(ink, surface, barBg),
            keyBorder = blendColors(surface, ink, 0.18f),
            divider = blendColors(barBg, ink, 0.16f),
            preeditText = ensureReadableAccent(colors.preeditText, barBg)
        )
    }

    private fun applyAccentOverride(colors: DuoColorTokens, accent: Color): DuoColorTokens {
        val accentInk = contrastingInk(accent)
        val accentOppositeInk = if (accentInk == darkInk) lightInk else darkInk
        val accentPressedBg = ensureReadableFill(
            blendColors(accent, accentInk, 0.16f),
            accent,
            accentInk,
            accentOppositeInk,
            0.16f
        )
        return colors.copy(
            accentKeyBackground = accent,
            accentKeyPressedBackground = accentPressedBg,
            accentKeyText = accentInk,
            chipSelectedBackground = accent,
            chipSelectedText = accentInk,
            preeditText = ensureReadableAccent(accent, colors.barBackground)
        )
    }

    private fun ensureReadableSecondaryInk(ink: Color, surface: Color, barBg: Color): Color {
        val muted = blendColors(ink, surface, 0.24f)
        return if (contrastRatio(muted, surface) >= 4.5f && contrastRatio(muted, barBg) >= 4.5f) {
            muted
        } else {
            ink
        }
    }

    private val darkInk: Color = Color(0xFF14181F)
    private val lightInk: Color = Color(0xFFF5F7FA)

    private fun contrastingInk(background: Color): Color =
        if (contrastRatio(background, darkInk) >= contrastRatio(background, lightInk)) {
            darkInk
        } else {
            lightInk
        }

    private fun ensureReadableFill(
        candidate: Color,
        base: Color,
        ink: Color,
        oppositeInk: Color,
        fallbackBlend: Float
    ): Color = if (contrastRatio(candidate, ink) >= 4.5f) {
        candidate
    } else {
        blendColors(base, oppositeInk, fallbackBlend)
    }

    private fun contrastRatio(a: Color, b: Color): Float {
        val lumA = a.luminance()
        val lumB = b.luminance()
        return (maxOf(lumA, lumB) + 0.05f) / (minOf(lumA, lumB) + 0.05f)
    }

    private fun ensureReadableAccent(accent: Color, barBg: Color): Color {
        if (contrastRatio(accent, barBg) >= 4.5f) return accent
        val target = contrastingInk(barBg)
        val medium = blendColors(accent, target, 0.45f)
        if (contrastRatio(medium, barBg) >= 4.5f) return medium
        val strong = blendColors(accent, target, 0.72f)
        return if (contrastRatio(strong, barBg) >= 4.5f) strong else target
    }

    private fun blendColors(a: Color, b: Color, ratio: Float): Color {
        val t = ratio.coerceIn(0f, 1f)
        val inv = 1f - t
        return Color(
            red = a.red * inv + b.red * t,
            green = a.green * inv + b.green * t,
            blue = a.blue * inv + b.blue * t,
            alpha = 1f
        )
    }
}

public val DuoCharcoalColors: DuoColorTokens = DuoColorTokens(
    keyboardBackground = Color(0xFF1F2026),
    barBackground = Color(0xFF26272F),
    keyBackground = Color(0xFF3A3C45),
    keyPressedBackground = Color(0xFF565966),
    actionKeyBackground = Color(0xFF2B2D35),
    actionKeyPressedBackground = Color(0xFF474A57),
    accentKeyBackground = Color(0xFF2E3B4E),
    accentKeyPressedBackground = Color(0xFF123E45),
    keyText = Color(0xFFF3F5F8),
    keySecondaryText = Color(0xFFB4BAC5),
    accentKeyText = Color(0xFFF3F5F8),
    keyBorder = Color(0xFF343640),
    chipBackground = Color(0xFF2B2D35),
    chipSelectedBackground = Color(0xFF00F59B),
    chipText = Color(0xFFD8DEE6),
    chipSelectedText = Color(0xFF0D1117),
    preeditText = Color(0xFF39C5CF),
    divider = Color(0xFF343640),
    disabledScrim = Color(0x660D1117),
    warningBackground = Color(0xFF4A3508),
    warningText = Color(0xFFFFB000)
)

public val DuoNeonGlassColors: DuoColorTokens = DuoColorTokens(
    keyboardBackground = Color(0xFF0C0A1A),
    barBackground = Color(0xFF15122A),
    keyBackground = Color(0xFF2A1B44),
    keyPressedBackground = Color(0xFF5A256E),
    actionKeyBackground = Color(0xFF141E35),
    actionKeyPressedBackground = Color(0xFF184563),
    accentKeyBackground = Color(0xFF0F354D),
    accentKeyPressedBackground = Color(0xFF165B7A),
    keyText = Color(0xFFFFF4FC),
    keySecondaryText = Color(0xFFD9C0E8),
    accentKeyText = Color(0xFFDCF6FF),
    keyBorder = Color(0x578AF3FF),
    chipBackground = Color(0xFF18223A),
    chipSelectedBackground = Color(0xFF1CE8FF),
    chipText = Color(0xFFDCF6FF),
    chipSelectedText = Color(0xFF05131E),
    preeditText = Color(0xFFFF80D5),
    divider = Color(0x4700E0FF),
    disabledScrim = Color(0x6604030A),
    warningBackground = Color(0xFF4A3508),
    warningText = Color(0xFFFFB000)
)

public val DuoNordColors: DuoColorTokens = DuoColorTokens(
    keyboardBackground = Color(0xFF242933),
    barBackground = Color(0xFF2B303C),
    keyBackground = Color(0xFF3B4252),
    keyPressedBackground = Color(0xFF4C566A),
    actionKeyBackground = Color(0xFF313744),
    actionKeyPressedBackground = Color(0xFF434C5E),
    accentKeyBackground = Color(0xFF5E81AC),
    accentKeyPressedBackground = Color(0xFF81A1C1),
    keyText = Color(0xFFECEFF4),
    keySecondaryText = Color(0xFFC8D0DF),
    accentKeyText = Color(0xFFECEFF4),
    keyBorder = Color(0xFF434C5E),
    chipBackground = Color(0xFF333A48),
    chipSelectedBackground = Color(0xFF5E81AC),
    chipText = Color(0xFFE5E9F0),
    chipSelectedText = Color(0xFFECEFF4),
    preeditText = Color(0xFF88C0D0),
    divider = Color(0xFF3B4252),
    disabledScrim = Color(0x661C2028),
    warningBackground = Color(0xFF4A3A1E),
    warningText = Color(0xFFEBCB8B)
)

public val DuoWarmEspressoColors: DuoColorTokens = DuoColorTokens(
    keyboardBackground = Color(0xFF161210),
    barBackground = Color(0xFF1E1916),
    keyBackground = Color(0xFF2D2621),
    keyPressedBackground = Color(0xFF463B33),
    actionKeyBackground = Color(0xFF241E1A),
    actionKeyPressedBackground = Color(0xFF3A3029),
    accentKeyBackground = Color(0xFFA66B32),
    accentKeyPressedBackground = Color(0xFFC2833E),
    keyText = Color(0xFFF5EDE4),
    keySecondaryText = Color(0xFFCDBFB0),
    accentKeyText = Color(0xFFFFFBF5),
    keyBorder = Color(0xFF3B312B),
    chipBackground = Color(0xFF26201C),
    chipSelectedBackground = Color(0xFFC2833E),
    chipText = Color(0xFFEBDED0),
    chipSelectedText = Color(0xFF161210),
    preeditText = Color(0xFFE6B87A),
    divider = Color(0xFF312823),
    disabledScrim = Color(0x66100C0A),
    warningBackground = Color(0xFF463014),
    warningText = Color(0xFFF5C97B)
)

public val DuoForestNightColors: DuoColorTokens = DuoColorTokens(
    keyboardBackground = Color(0xFF0F1714),
    barBackground = Color(0xFF15201B),
    keyBackground = Color(0xFF1F2F28),
    keyPressedBackground = Color(0xFF314A3F),
    actionKeyBackground = Color(0xFF192620),
    actionKeyPressedBackground = Color(0xFF283D34),
    accentKeyBackground = Color(0xFF2F7D5B),
    accentKeyPressedBackground = Color(0xFF3D9970),
    keyText = Color(0xFFECF6F0),
    keySecondaryText = Color(0xFFB5CFC1),
    accentKeyText = Color(0xFFFFFFFF),
    keyBorder = Color(0xFF2A3E35),
    chipBackground = Color(0xFF1A2822),
    chipSelectedBackground = Color(0xFF3D9970),
    chipText = Color(0xFFDCEEE4),
    chipSelectedText = Color(0xFF0A1410),
    preeditText = Color(0xFF7CD4A6),
    divider = Color(0xFF22332C),
    disabledScrim = Color(0x66090F0C),
    warningBackground = Color(0xFF3E3012),
    warningText = Color(0xFFF2D086)
)

public val DuoParchmentColors: DuoColorTokens = DuoColorTokens(
    keyboardBackground = Color(0xFFEFE8D9),
    barBackground = Color(0xFFF6F1E6),
    keyBackground = Color(0xFFFAF6EC),
    keyPressedBackground = Color(0xFFD5C9B0),
    actionKeyBackground = Color(0xFFE4DBC8),
    actionKeyPressedBackground = Color(0xFFD5C9B0),
    accentKeyBackground = Color(0xFF1D5B4C),
    accentKeyPressedBackground = Color(0xFF16473B),
    keyText = Color(0xFF2B2520),
    keySecondaryText = Color(0xFF62594E),
    accentKeyText = Color(0xFFFAF6EC),
    keyBorder = Color(0xFFC9BEA6),
    chipBackground = Color(0xFFE4DBC8),
    chipSelectedBackground = Color(0xFF1D5B4C),
    chipText = Color(0xFF2B2520),
    chipSelectedText = Color(0xFFFAF6EC),
    preeditText = Color(0xFF9A4320),
    divider = Color(0xFFC9BEA6),
    disabledScrim = Color(0x44EAE2D2),
    warningBackground = Color(0xFFF3E6CC),
    warningText = Color(0xFF7D4E00)
)

public val DuoMatchaMistColors: DuoColorTokens = DuoColorTokens(
    keyboardBackground = Color(0xFFE6EEE4),
    barBackground = Color(0xFFF1F6F0),
    keyBackground = Color(0xFFF9FCF8),
    keyPressedBackground = Color(0xFFC9DEC6),
    actionKeyBackground = Color(0xFFD8E4D5),
    actionKeyPressedBackground = Color(0xFFC2D5BE),
    accentKeyBackground = Color(0xFF387554),
    accentKeyPressedBackground = Color(0xFF2B5E42),
    keyText = Color(0xFF1D2B22),
    keySecondaryText = Color(0xFF4F6355),
    accentKeyText = Color(0xFFFFFFFF),
    keyBorder = Color(0xFFBFCEBC),
    chipBackground = Color(0xFFDCE7D9),
    chipSelectedBackground = Color(0xFF387554),
    chipText = Color(0xFF1D2B22),
    chipSelectedText = Color(0xFFFFFFFF),
    preeditText = Color(0xFF2B6144),
    divider = Color(0xFFC5D4C2),
    disabledScrim = Color(0x44E6EEE4),
    warningBackground = Color(0xFFF5E8C8),
    warningText = Color(0xFF754D00)
)

public val DuoLavenderFogColors: DuoColorTokens = DuoColorTokens(
    keyboardBackground = Color(0xFFEAE7F2),
    barBackground = Color(0xFFF4F2F9),
    keyBackground = Color(0xFFFBFAFE),
    keyPressedBackground = Color(0xFFD4CDE8),
    actionKeyBackground = Color(0xFFDFDBEC),
    actionKeyPressedBackground = Color(0xFFCBC4E0),
    accentKeyBackground = Color(0xFF5B4FA3),
    accentKeyPressedBackground = Color(0xFF4A3F8C),
    keyText = Color(0xFF221F33),
    keySecondaryText = Color(0xFF57526E),
    accentKeyText = Color(0xFFFFFFFF),
    keyBorder = Color(0xFFC8C2DA),
    chipBackground = Color(0xFFE2DEF0),
    chipSelectedBackground = Color(0xFF5B4FA3),
    chipText = Color(0xFF221F33),
    chipSelectedText = Color(0xFFFFFFFF),
    preeditText = Color(0xFF4D4191),
    divider = Color(0xFFCDC7DF),
    disabledScrim = Color(0x44EAE7F2),
    warningBackground = Color(0xFFF5E9CE),
    warningText = Color(0xFF744B00)
)

public val DuoEinkKaleidoColors: DuoColorTokens = DuoEinkColors.copy(
    actionKeyBackground = Color(0xFFEBEBEB),
    accentKeyBackground = Color(0xFF1B5E9E),
    accentKeyPressedBackground = Color(0xFF124270),
    accentKeyText = Color(0xFFFFFFFF),
    chipSelectedBackground = Color(0xFF1B5E9E),
    chipSelectedText = Color(0xFFFFFFFF),
    preeditText = Color(0xFF1B5E9E),
    warningBackground = Color(0xFFF5ECD8),
    warningText = Color(0xFF6B3E00)
)
