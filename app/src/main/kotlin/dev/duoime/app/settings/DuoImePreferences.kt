// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.settings

import android.content.Context
import android.content.SharedPreferences
import dev.duoime.core.policy.DisplayPlacementPolicy
import dev.duoime.runtime.settings.DuoImeSettingsStore
import dev.duoime.runtime.settings.SharedPreferencesDuoImeSettingsStore
import kotlin.math.roundToInt

typealias EngineBackend = dev.duoime.runtime.settings.EngineBackend
typealias DuoImeSettings = dev.duoime.runtime.settings.DuoImeSettings

enum class LiveSettingsPlacementAction {
    NONE,
    SWAP_TOGGLED,
    RELEVANT_ENVIRONMENT_CHANGED
}

private fun hasThemeSettingsChanged(previous: DuoImeSettings, updated: DuoImeSettings): Boolean =
    updated.themePreset != previous.themePreset ||
        updated.themeFollowMode != previous.themeFollowMode ||
        updated.selectedSkinId != previous.selectedSkinId ||
        updated.darkSkinId != previous.darkSkinId ||
        updated.lightSkinId != previous.lightSkinId ||
        updated.allowHostThemeOverride != previous.allowHostThemeOverride ||
        updated.perAppSkinIds != previous.perAppSkinIds

internal fun resolveLiveSettingsAction(previous: DuoImeSettings, updated: DuoImeSettings): LiveSettingsPlacementAction =
    when {
        updated == previous -> LiveSettingsPlacementAction.NONE
        updated.swapToSameScreen != previous.swapToSameScreen -> LiveSettingsPlacementAction.SWAP_TOGGLED
        updated.heightFraction != previous.heightFraction ||
            hasThemeSettingsChanged(previous, updated) ||
            updated.pairedPeerDisplayId != previous.pairedPeerDisplayId ||
            updated.manualSystemImePin != previous.manualSystemImePin ||
            updated.perAppInlinePackages != previous.perAppInlinePackages ->
            LiveSettingsPlacementAction.RELEVANT_ENVIRONMENT_CHANGED
        else -> LiveSettingsPlacementAction.NONE
    }

/**
 * `:app` settings facade delegating persistence to `:duoime-runtime`'s
 * [SharedPreferencesDuoImeSettingsStore] while retaining standalone IME inline/overlay height
 * metrics helpers.
 */
class DuoImePreferences private constructor(
    private val store: SharedPreferencesDuoImeSettingsStore
) : DuoImeSettingsStore by store {

    internal constructor(prefs: SharedPreferences) : this(SharedPreferencesDuoImeSettingsStore(prefs))

    constructor(context: Context) : this(SharedPreferencesDuoImeSettingsStore(context))

    companion object {
        internal const val KEY_ENGINE_BACKEND: String = SharedPreferencesDuoImeSettingsStore.KEY_ENGINE_BACKEND
        internal const val KEY_THEME_PRESET: String = SharedPreferencesDuoImeSettingsStore.KEY_THEME_PRESET
        internal const val KEY_APP_LANGUAGE: String = SharedPreferencesDuoImeSettingsStore.KEY_APP_LANGUAGE
        internal const val KEY_DARK_THEME: String = SharedPreferencesDuoImeSettingsStore.KEY_DARK_THEME
        internal const val KEY_REVERSE_FLICK_DIRECTION: String =
            SharedPreferencesDuoImeSettingsStore.KEY_REVERSE_FLICK_DIRECTION
        internal const val KEY_PREFERRED_LANGUAGE: String = SharedPreferencesDuoImeSettingsStore.KEY_PREFERRED_LANGUAGE
        internal const val KEY_CHINESE_SCHEME: String = SharedPreferencesDuoImeSettingsStore.KEY_CHINESE_SCHEME
        internal const val KEY_CHINESE_VARIANT: String = SharedPreferencesDuoImeSettingsStore.KEY_CHINESE_VARIANT
        internal const val KEY_PREFERRED_SKETCH_MODE: String =
            SharedPreferencesDuoImeSettingsStore.KEY_PREFERRED_SKETCH_MODE
        internal const val KEY_LEGACY_INPUT_MODE: String = SharedPreferencesDuoImeSettingsStore.KEY_LEGACY_INPUT_MODE
        internal const val KEY_CUSTOM_RIME_SCHEMA_ID: String =
            SharedPreferencesDuoImeSettingsStore.KEY_CUSTOM_RIME_SCHEMA_ID
        internal const val KEY_CLIPBOARD_ENABLED: String = SharedPreferencesDuoImeSettingsStore.KEY_CLIPBOARD_ENABLED

        /**
         * Inline keyboard window height scale bounds interpolated linearly across
         * [DisplayPlacementPolicy.MIN_HEIGHT_FRACTION]..[DisplayPlacementPolicy.MAX_HEIGHT_FRACTION]
         * (`40%..100%`), ensuring every 1% step is strictly monotonic while staying readable at
         * `40%` and preserving editor visibility above at `100%`.
         */
        const val INLINE_MIN_HEIGHT_SCALE: Float = 0.26f
        const val INLINE_MAX_HEIGHT_SCALE: Float = 0.54f
        const val INLINE_SKETCH_MIN_HEIGHT_DP: Float = 260f
        const val INLINE_SKETCH_EXPANDED_HEIGHT_SCALE: Float = 0.78f
        const val INLINE_HEIGHT_SCALE: Float = INLINE_MAX_HEIGHT_SCALE

        private fun inlineHeightScaleForFraction(fraction: Float): Float {
            val clamped = DisplayPlacementPolicy.clampHeightFraction(fraction)
            val span = (DisplayPlacementPolicy.MAX_HEIGHT_FRACTION - DisplayPlacementPolicy.MIN_HEIGHT_FRACTION)
                .coerceAtLeast(0.01f)
            val t = ((clamped - DisplayPlacementPolicy.MIN_HEIGHT_FRACTION) / span).coerceIn(0f, 1f)
            return INLINE_MIN_HEIGHT_SCALE + (INLINE_MAX_HEIGHT_SCALE - INLINE_MIN_HEIGHT_SCALE) * t
        }

        fun inlineHeightPercentRange(presets: List<Float>): IntRange {
            val minPreset = presets.minOrNull() ?: DisplayPlacementPolicy.MIN_HEIGHT_FRACTION
            val maxPreset = presets.maxOrNull() ?: DisplayPlacementPolicy.MAX_HEIGHT_FRACTION
            val minPct = (inlineHeightScaleForFraction(minPreset) * 100f).roundToInt()
            val maxPct = (inlineHeightScaleForFraction(maxPreset) * 100f).roundToInt()
            return minPct..maxPct
        }

        fun overlayHeightPercentRange(presets: List<Float>): IntRange {
            val minPreset = DisplayPlacementPolicy.clampHeightFraction(
                presets.minOrNull() ?: DisplayPlacementPolicy.MIN_HEIGHT_FRACTION
            )
            val maxPreset = DisplayPlacementPolicy.clampHeightFraction(
                presets.maxOrNull() ?: DisplayPlacementPolicy.MAX_HEIGHT_FRACTION
            )
            return (minPreset * 100f).roundToInt()..(maxPreset * 100f).roundToInt()
        }

        /**
         * Computes a strictly monotonic inline keyboard height in pixels across `40%–100%` via
         * linear interpolation between `minInlinePx` (`min(150dp, 26% * h)`) and `maxInlinePx`
         * (`min(560dp, 54% * h)`).
         *
         * When [expanded] is `true` (temporary `[⛶]` sketch canvas expansion), inline height
         * expands to `78%` ([INLINE_SKETCH_EXPANDED_HEIGHT_SCALE]) instead of the `100%`
         * opposite-display overlay height so the host editor remains visible above the canvas.
         * When `!expanded && sketchActive`, raises the minimum height floor to
         * `min(260dp, maxInlinePx)` ([INLINE_SKETCH_MIN_HEIGHT_DP]) so unexpanded inline sketching
         * at `40%` height always retains comfortable drawing room without affecting regular typing.
         */
        fun computeInlineKeyboardHeightPx(
            windowHeightPx: Int,
            heightFraction: Float,
            density: Float,
            expanded: Boolean = false,
            sketchActive: Boolean = false
        ): Int {
            val safeDensity = density.coerceAtLeast(1f)
            val clampedFraction = DisplayPlacementPolicy.clampHeightFraction(heightFraction)
            val fallbackHeight = (280f * safeDensity).roundToInt()
            if (windowHeightPx <= 0) return fallbackHeight

            val minInlinePx = minOf(
                (150f * safeDensity).roundToInt(),
                (windowHeightPx * INLINE_MIN_HEIGHT_SCALE).roundToInt().coerceAtLeast(1)
            )
            if (expanded) {
                return (windowHeightPx * INLINE_SKETCH_EXPANDED_HEIGHT_SCALE)
                    .roundToInt()
                    .coerceAtLeast(minInlinePx)
            }
            val maxInlinePx = minOf(
                (560f * safeDensity).roundToInt(),
                (windowHeightPx * INLINE_MAX_HEIGHT_SCALE).roundToInt().coerceAtLeast(1)
            ).coerceAtLeast(minInlinePx)
            val span = (DisplayPlacementPolicy.MAX_HEIGHT_FRACTION - DisplayPlacementPolicy.MIN_HEIGHT_FRACTION)
                .coerceAtLeast(0.01f)
            val t = ((clampedFraction - DisplayPlacementPolicy.MIN_HEIGHT_FRACTION) / span).coerceIn(0f, 1f)
            val baseHeightPx = (minInlinePx + (maxInlinePx - minInlinePx) * t).roundToInt()
            return if (sketchActive) {
                val sketchFloorPx = minOf((INLINE_SKETCH_MIN_HEIGHT_DP * safeDensity).roundToInt(), maxInlinePx)
                maxOf(baseHeightPx, sketchFloorPx)
            } else {
                baseHeightPx
            }
        }
    }
}
