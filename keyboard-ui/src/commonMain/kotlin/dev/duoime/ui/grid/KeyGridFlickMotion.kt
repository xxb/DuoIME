// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.withFrameNanos
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.pow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Live vertical flick interpolation sample for [keyIndex].
 *
 * [signedProgress] lies in `[-1f, 1f]`: positive for physical upward drag, negative for physical
 * downward drag. [variant] indicates which secondary/tertiary layer is gliding into center.
 */
@Immutable
internal data class KeyFlickMotionSample(
    val keyIndex: Int,
    val variant: KeyPopupVariant,
    val signedProgress: Float
) {
    val absProgress: Float
        get() = abs(signedProgress).coerceIn(0f, 1f)
}

/**
 * Live floating preview pill descriptor when drag crosses [FLICK_POPUP_MIN_PROGRESS] or locks.
 */
@Immutable
internal data class KeyFlickPreviewSample(
    val keyIndex: Int,
    val variant: KeyPopupVariant,
    val label: String,
    val absProgress: Float
)

/**
 * Keycap internal text transform metrics derived purely from vertical flick progress (`0f..1f`).
 */
@Immutable
internal data class FlickLabelMotion(
    val primaryScale: Float,
    val primaryAlpha: Float,
    val primaryOffsetY: Float,
    val secondaryFadeAlpha: Float,
    val incomingCenterY: Float,
    val incomingScale: Float,
    val incomingAlpha: Float
)

internal const val FLICK_DEADZONE_DP: Float = 5f
internal const val FLICK_DEADZONE_KEY_HEIGHT_RATIO: Float = 0.12f
internal const val FLICK_POPUP_MIN_PROGRESS: Float = 0.35f
internal const val FLICK_SPRING_RETURN_MS: Long = 110L
private const val NANOS_PER_MS: Long = 1_000_000L
private const val FRAME_STEP_MS: Long = 16L
private const val VISUAL_EPSILON: Float = 0.005f

internal fun resolveFlickDeadzonePx(keyHeightPx: Float, density: Float): Float {
    val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
    val safeHeight = if (keyHeightPx.isFinite()) keyHeightPx.coerceAtLeast(1f) else 1f
    return maxOf(FLICK_DEADZONE_DP * safeDensity, safeHeight * FLICK_DEADZONE_KEY_HEIGHT_RATIO)
}

/**
 * Evaluates vertical displacement ([dy]) against key geometry to produce:
 * - armed [KeyFlickDirection] (`NONE` while inside pre-threshold glide, or armed with `0.7x` hysteresis)
 * - continuous signed progress in `[-1f, 1f]` (`+` physical UP, `-` physical DOWN).
 */
@Suppress("LongParameterList")
internal fun computeContinuousFlickProgress(
    dy: Float,
    absDx: Float,
    keyHeightPx: Float,
    density: Float,
    currentlyArmedDir: KeyFlickDirection,
    thresholdPx: Float = KeyGridFlickController.computeFlickThresholdPx(keyHeightPx, density)
): Pair<KeyFlickDirection, Float> {
    if (!dy.isFinite() || !absDx.isFinite()) return KeyFlickDirection.NONE to 0f
    val absDy = abs(dy)
    val deadzonePx = resolveFlickDeadzonePx(keyHeightPx, density)
    if (absDy <= deadzonePx || absDy <= absDx * KeyGridFlickController.VERTICAL_DOMINANCE_RATIO) {
        return KeyFlickDirection.NONE to 0f
    }
    val rawDir = if (dy < 0f) KeyFlickDirection.UP else KeyFlickDirection.DOWN
    val sign = if (rawDir == KeyFlickDirection.UP) 1f else -1f
    val requiredPx = if (currentlyArmedDir == rawDir) {
        thresholdPx * KeyGridFlickController.DISARM_THRESHOLD_RATIO
    } else {
        thresholdPx
    }
    if (absDy >= requiredPx) {
        return rawDir to sign
    }
    val span = (thresholdPx - deadzonePx).coerceAtLeast(1f)
    val fraction = ((absDy - deadzonePx) / span).coerceIn(0f, 1f)
    return KeyFlickDirection.NONE to (sign * fraction)
}

/**
 * Pure-JVM keycap internal text motion calculator matching iPadOS/Deck continuous flick physics.
 */
@Suppress("LongParameterList")
internal fun computeFlickLabelMotion(
    variant: KeyPopupVariant,
    absProgress: Float,
    keyTop: Float,
    keyHeight: Float,
    primaryTop: Float,
    primaryHeight: Float,
    secondaryTop: Float?,
    secondaryHeight: Float?,
    density: Float
): FlickLabelMotion {
    val p = absProgress.coerceIn(0f, 1f)
    val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
    val primaryScale = 1f - 0.30f * p
    val primaryAlpha = (1f - 0.85f * p).coerceIn(0.15f, 1f)
    val shiftDirection = if (variant == KeyPopupVariant.SECONDARY) 1f else -1f
    val primaryOffsetY = shiftDirection * 6f * safeDensity * p

    val secondaryFadeAlpha = when (variant) {
        KeyPopupVariant.TERTIARY -> (1f - p).coerceIn(0f, 1f)
        KeyPopupVariant.SECONDARY -> 0f
    }

    val startCenterY = when (variant) {
        KeyPopupVariant.SECONDARY -> if (secondaryTop != null && secondaryHeight != null) {
            secondaryTop + secondaryHeight * 0.5f
        } else {
            keyTop + keyHeight * 0.24f
        }
        KeyPopupVariant.TERTIARY -> keyTop + keyHeight - 4f * safeDensity
    }
    val targetCenterY = if (primaryHeight > 0f) {
        maxOf(keyTop + keyHeight * 0.5f, primaryTop + primaryHeight * 0.5f)
    } else {
        keyTop + keyHeight * 0.5f
    }
    val incomingCenterY = startCenterY + (targetCenterY - startCenterY) * p

    val startScale = if (variant == KeyPopupVariant.SECONDARY) 0.52f else 0.58f
    val thresholdPop = if (p >= 0.99f) {
        1.08f
    } else {
        1f + 0.08f * ((p - 0.85f) / 0.15f).coerceIn(0f, 1f)
    }
    val incomingScale = (startScale + (1f - startScale) * p) * thresholdPop
    val incomingAlpha = if (variant == KeyPopupVariant.SECONDARY) {
        1f
    } else {
        (p * 1.4f).coerceIn(0f, 1f)
    }

    return FlickLabelMotion(
        primaryScale = primaryScale,
        primaryAlpha = primaryAlpha,
        primaryOffsetY = primaryOffsetY,
        secondaryFadeAlpha = secondaryFadeAlpha,
        incomingCenterY = incomingCenterY,
        incomingScale = incomingScale,
        incomingAlpha = incomingAlpha
    )
}

/**
 * Smoothly returns released keycaps to `0f` over [durationMs] using `withFrameNanos` inside Compose
 * (and virtual coroutine delay fallback in JVM unit tests without a [MonotonicFrameClock]).
 */
internal class KeycapFlickSpringAnimator(
    private val scope: CoroutineScope,
    private val onVisualChanged: () -> Unit,
    private val durationMs: Long = FLICK_SPRING_RETURN_MS,
    private val clockNanos: () -> Long = dev.duoime.ui.util.DuoMonotonicClock::nowNanos
) {
    private data class SpringState(
        val variant: KeyPopupVariant,
        var signedProgress: Float,
        var job: Job? = null
    )

    private val entries = LinkedHashMap<Int, SpringState>(4)

    val hasActiveAnimations: Boolean
        get() = entries.isNotEmpty()

    fun motionFor(keyIndex: Int): KeyFlickMotionSample? {
        val state = entries[keyIndex] ?: return null
        return KeyFlickMotionSample(keyIndex, state.variant, state.signedProgress)
    }

    fun startReturn(keyIndex: Int, variant: KeyPopupVariant, startSignedProgress: Float) {
        if (keyIndex < 0 || !startSignedProgress.isFinite() || abs(startSignedProgress) <= VISUAL_EPSILON) {
            cancelKey(keyIndex)
            return
        }
        entries.remove(keyIndex)?.job?.cancel()
        val clampedStart = startSignedProgress.coerceIn(-1f, 1f)
        val safeDurationMs = durationMs.coerceAtLeast(1L)
        val state = SpringState(variant = variant, signedProgress = clampedStart)
        entries[keyIndex] = state
        onVisualChanged()

        state.job = scope.launch {
            val startNs = nextTimestampNs()
            val durationNs = safeDurationMs * NANOS_PER_MS
            while (isActive) {
                val nowNs = nextTimestampNs()
                val rawT = ((nowNs - startNs).toFloat() / durationNs.toFloat()).coerceIn(0f, 1f)
                val easedRemaining = (1f - rawT).pow(2)
                val nextProgress = clampedStart * easedRemaining
                val currentEntry = entries[keyIndex]
                if (currentEntry !== state) return@launch
                if (rawT >= 1f || abs(nextProgress) <= VISUAL_EPSILON) {
                    entries.remove(keyIndex)
                    onVisualChanged()
                    return@launch
                }
                currentEntry.signedProgress = nextProgress
                onVisualChanged()
            }
        }
    }

    fun cancelKey(keyIndex: Int): Boolean {
        val removed = entries.remove(keyIndex) ?: return false
        removed.job?.cancel()
        return true
    }

    fun cancelAll(): Boolean {
        if (entries.isEmpty()) return false
        entries.values.forEach { it.job?.cancel() }
        entries.clear()
        return true
    }

    private suspend fun nextTimestampNs(): Long {
        val frameClock = coroutineContext[MonotonicFrameClock]
        return if (frameClock != null) {
            withFrameNanos { it }
        } else {
            delay(FRAME_STEP_MS)
            clockNanos()
        }
    }
}
