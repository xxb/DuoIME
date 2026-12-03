// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import androidx.compose.ui.graphics.Color
import dev.duoime.core.model.KeyboardPanel

internal const val MIN_HOMING_BAR_KEY_HEIGHT_DP: Float = 36f
private const val HOMING_BAR_ALPHA_NON_EINK: Float = 0.65f
private const val HOMING_BAR_HEIGHT_DP: Float = 1f
private const val HOMING_BAR_MIN_WIDTH_DP: Float = 10f
private const val HOMING_BAR_MAX_WIDTH_DP: Float = 18f
private const val HOMING_BAR_MIN_FIT_WIDTH_DP: Float = 4f
private const val HOMING_BAR_WIDTH_RATIO: Float = 0.30f
private const val HOMING_BAR_SIDE_PAD_DP: Float = 8f
private const val HOMING_BAR_BOTTOM_MARGIN_DP: Float = 2.5f
private const val HOMING_BAR_MIN_LABEL_GAP_DP: Float = 0.5f
private const val HOMING_BAR_MIN_BORDER_GAP_DP: Float = 1f

/**
 * Pure-JVM predicate matching physical blind-typing anchor keys (`key_f`, `key_j`, `t9_5` on
 * [KeyboardPanel.PRIMARY], and Numpad `digit_5` strictly on [KeyboardPanel.NUMBER]).
 */
internal fun isHomingBarKey(keyId: String, panel: KeyboardPanel): Boolean = when (keyId) {
    "key_f", "key_j", "t9_5" -> panel == KeyboardPanel.PRIMARY
    "digit_5" -> panel == KeyboardPanel.NUMBER
    else -> false
}

internal data class HomingBarRect(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float
)

/**
 * Computes the centered `1 dp` tactile homing bar rectangle below [primaryLabelBottom] for
 * anchor keys, returning `null` when [keyHeight] is under `36 dp` or clearance is insufficient.
 */
@Suppress("LongParameterList")
internal fun computeHomingBarRect(
    keyId: String,
    panel: KeyboardPanel,
    keyLeft: Float,
    keyTop: Float,
    keyWidth: Float,
    keyHeight: Float,
    primaryLabelBottom: Float,
    density: Float
): HomingBarRect? {
    if (!isHomingBarKey(keyId, panel)) return null
    val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
    if (!keyHeight.isFinite() || !keyWidth.isFinite() || keyHeight < MIN_HOMING_BAR_KEY_HEIGHT_DP * safeDensity) {
        return null
    }
    val barHeight = (HOMING_BAR_HEIGHT_DP * safeDensity).coerceAtLeast(1f)
    val maxAllowedWidth = (keyWidth - HOMING_BAR_SIDE_PAD_DP * safeDensity).coerceAtLeast(0f)
    val barWidth = minOf(
        (keyWidth * HOMING_BAR_WIDTH_RATIO).coerceIn(
            HOMING_BAR_MIN_WIDTH_DP * safeDensity,
            HOMING_BAR_MAX_WIDTH_DP * safeDensity
        ),
        maxAllowedWidth
    )
    if (barWidth < HOMING_BAR_MIN_FIT_WIDTH_DP * safeDensity) return null
    val barLeft = keyLeft + (keyWidth - barWidth) * 0.5f
    val idealTop = keyTop + keyHeight - HOMING_BAR_BOTTOM_MARGIN_DP * safeDensity - barHeight
    val minTop = primaryLabelBottom + HOMING_BAR_MIN_LABEL_GAP_DP * safeDensity
    val barTop = maxOf(idealTop, minTop)
    if (barTop + barHeight > keyTop + keyHeight - HOMING_BAR_MIN_BORDER_GAP_DP * safeDensity) {
        return null
    }
    return HomingBarRect(
        left = barLeft,
        top = barTop,
        width = barWidth,
        height = barHeight
    )
}

internal fun resolveHomingBarColor(secondaryColor: Color, isEink: Boolean): Color =
    if (isEink) secondaryColor else secondaryColor.copy(alpha = HOMING_BAR_ALPHA_NON_EINK)
