// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import androidx.compose.runtime.Immutable
import dev.duoime.core.layout.KeySpec
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.KeyAction
import kotlin.math.abs

/**
 * Physical vertical flick direction detected relative to a pointer's `DOWN` origin.
 */
internal enum class KeyFlickDirection {
    NONE,
    UP,
    DOWN
}

/**
 * Semantic popup layer shown above an origin key during long-press or bidirectional vertical flick.
 */
internal enum class KeyPopupVariant {
    SECONDARY,
    TERTIARY
}

/**
 * Live armed preview popup state rendered above [keyIndex] without allocating in `DrawScope`.
 */
@Immutable
internal data class KeyFlickPopupState(
    val keyIndex: Int,
    val variant: KeyPopupVariant,
    val label: String
)

/**
 * Immutable context passed into [KeyGridFlickController.onPointerMove].
 */
internal data class KeyFlickContext(
    val hitMap: KeyGridHitMap,
    val density: Float,
    val reverseFlickDirection: Boolean = false,
    val suppressCharacterFlicks: Boolean = false
)

/**
 * Returns `true` when [key] is a character/digit/symbol key whose vertical flick and long-press
 * secondary popups should be bypassed while a chord modifier (`Ctrl`/`Alt`/`Meta`) is active.
 */
internal fun isCharacterFlickKey(key: KeySpec): Boolean = when (key.zone) {
    FeedbackZone.LETTER,
    FeedbackZone.DIGIT,
    FeedbackZone.SYMBOL -> true
    else -> false
}

/**
 * Newly armed vertical-flick transition metadata emitted once per logical direction transition.
 */
internal data class KeyFlickArmedFeedback(
    val originIdx: Int,
    val action: KeyAction,
    val label: String,
    val zone: FeedbackZone
)

/**
 * Side-effect summary returned from [KeyGridFlickController.onPointerMove].
 */
internal data class KeyFlickMoveResult(
    val cancelHold: Boolean = false,
    val newlyAborted: Boolean = false,
    val visualChanged: Boolean = false,
    val armedFeedback: KeyFlickArmedFeedback? = null,
    val motionSample: KeyFlickMotionSample? = null
) {
    val newlyArmed: Boolean
        get() = armedFeedback != null
}

/**
 * Release outcome resolved by [KeyGridFlickController.onPointerUp].
 */
internal sealed interface KeyFlickUpOutcome {
    data object NotTracked : KeyFlickUpOutcome

    data object Aborted : KeyFlickUpOutcome

    data class Armed(val originIdx: Int, val action: KeyAction) : KeyFlickUpOutcome

    data class PrimaryOrHold(val originIdx: Int) : KeyFlickUpOutcome
}

/**
 * Pure-JVM origin-key-locked bidirectional flick & sideways-abort controller for [KeyGrid]:
 * - Locks every `pointerId` strictly to its `DOWN` key (`originIdx`), preventing neighbor-key
 *   retargeting during vertical flicks or slight thumb drift.
 * - Continuously tracks signed vertical drag progress in `[-1f, 1f]` past a subtle deadzone so the
 *   UI renders smooth iPadOS-style in-keycap glide animations only for enabled directions.
 * - Detects vertical-dominant flicks (`abs(dy) >= thresholdPx && abs(dy) > abs(dx) * 1.15f`)
 *   against `thresholdPx = (keyHeight * 0.45f).coerceIn(12.dp, 22.dp)`, mapping logical UP to
 *   [KeySpec.resolveSecondaryAction] and logical DOWN to [KeySpec.resolveTertiaryAction] (swapped
 *   when [KeyFlickContext.reverseFlickDirection] is `true`).
 * - Disarms cleanly when the thumb slides back inside `thresholdPx * 0.7f` so release emits primary,
 *   and suppresses vertical flicks on character/digit/symbol keys while
 *   [KeyFlickContext.suppressCharacterFlicks] is `true` so chord shortcuts pass straight through.
 * - Aborts cleanly on far sideways slide (`!repeatable && armed == NONE && abs(dx) > keyWidth * 1.25f`)
 *   so the caller immediately clears the pressed highlight and hold timer without firing any neighbor key.
 */
internal class KeyGridFlickController {
    private class PointerFlickState(
        val originIdx: Int,
        val downX: Float,
        val downY: Float,
        val originKey: KeySpec? = null
    ) {
        var armedDirection: KeyFlickDirection = KeyFlickDirection.NONE
        var armedVariant: KeyPopupVariant? = null
        var armedAction: KeyAction? = null
        var armedLabel: String? = null
        var signedProgress: Float = 0f
        var previewVariant: KeyPopupVariant? = null
        var previewLabel: String? = null
        var aborted: Boolean = false

        fun toMotionSample(): KeyFlickMotionSample? {
            val variant = previewVariant ?: return null
            if (abs(signedProgress) <= MOTION_VISUAL_EPSILON) return null
            return KeyFlickMotionSample(
                keyIndex = originIdx,
                variant = variant,
                signedProgress = signedProgress
            )
        }
    }

    private val pointers = LinkedHashMap<Long, PointerFlickState>(4)

    val activePointerCount: Int get() = pointers.size

    var activePopup: KeyFlickPopupState? = null
        private set

    fun onPointerDown(pointerId: Long, originIdx: Int, x: Float, y: Float, originKey: KeySpec? = null) {
        if (originIdx < 0) return
        pointers[pointerId] = PointerFlickState(
            originIdx = originIdx,
            downX = x,
            downY = y,
            originKey = originKey
        )
    }

    fun onPointerMove(
        pointerId: Long,
        x: Float,
        y: Float,
        ctx: KeyFlickContext,
        resolvePopupLabel: (KeySpec, KeyPopupVariant) -> String? = ::defaultFlickPopupLabel
    ): KeyFlickMoveResult {
        val state = pointers[pointerId] ?: return KeyFlickMoveResult()
        val originKey = resolveMovableOriginKey(state, ctx, x, y) ?: return KeyFlickMoveResult()
        val keyWidth = (ctx.hitMap.right(state.originIdx) - ctx.hitMap.left(state.originIdx)).coerceAtLeast(1f)
        val keyHeight = (ctx.hitMap.bottom(state.originIdx) - ctx.hitMap.top(state.originIdx)).coerceAtLeast(1f)
        val absDx = abs(x - state.downX)
        val dy = y - state.downY
        if (ctx.suppressCharacterFlicks && isCharacterFlickKey(originKey)) {
            return disarmOrAbortMove(state, absDx, keyWidth)
        }
        val thresholdPx = computeFlickThresholdPx(keyHeight, ctx.density)

        val (evalArmedDir, evalSignedProgress) = computeContinuousFlickProgress(
            dy = dy,
            absDx = absDx,
            keyHeightPx = keyHeight,
            density = ctx.density,
            currentlyArmedDir = state.armedDirection,
            thresholdPx = thresholdPx
        )
        if (abs(evalSignedProgress) <= MOTION_VISUAL_EPSILON) {
            return disarmOrAbortMove(state, absDx, keyWidth)
        }

        val rawDir = if (evalSignedProgress > 0f) KeyFlickDirection.UP else KeyFlickDirection.DOWN
        val logicalDir = resolveLogicalFlickDirection(rawDir, ctx.reverseFlickDirection)
        val variant = if (logicalDir == KeyFlickDirection.UP) KeyPopupVariant.SECONDARY else KeyPopupVariant.TERTIARY
        val action = when (variant) {
            KeyPopupVariant.SECONDARY -> originKey.resolveSecondaryAction()
            KeyPopupVariant.TERTIARY -> originKey.resolveTertiaryAction()
        }
        if (action == null) {
            val cleared = disarmAndClearMotion(state)
            if (cleared) refreshActivePopup()
            return KeyFlickMoveResult(
                cancelHold = evalArmedDir != KeyFlickDirection.NONE,
                newlyAborted = false,
                visualChanged = cleared
            )
        }

        val label = resolvePopupLabel(originKey, variant)
        if (evalArmedDir != KeyFlickDirection.NONE) {
            return applyArmedMove(state, originKey, rawDir, variant, action, label, evalSignedProgress)
        }
        return applyPreviewGlideMove(state, variant, label, evalSignedProgress)
    }

    private fun resolveMovableOriginKey(state: PointerFlickState, ctx: KeyFlickContext, x: Float, y: Float): KeySpec? {
        if (state.aborted || state.originIdx !in ctx.hitMap.keys.indices) return null
        if (!x.isFinite() || !y.isFinite()) return null
        val originKey = state.originKey ?: ctx.hitMap.keys[state.originIdx]
        return originKey.takeIf { it.enabled && !it.repeatable }
    }

    @Suppress("LongParameterList")
    private fun applyArmedMove(
        state: PointerFlickState,
        originKey: KeySpec,
        rawDir: KeyFlickDirection,
        variant: KeyPopupVariant,
        action: KeyAction,
        label: String?,
        signedProgress: Float
    ): KeyFlickMoveResult {
        val prevVariant = state.armedVariant
        val motionChanged = abs(state.signedProgress - signedProgress) > MOTION_VISUAL_EPSILON ||
            state.previewVariant != variant
        val changed = motionChanged ||
            state.armedDirection != rawDir ||
            state.armedVariant != variant ||
            state.armedAction != action ||
            state.armedLabel != label
        state.armedDirection = rawDir
        state.armedVariant = variant
        state.armedAction = action
        state.armedLabel = label
        state.signedProgress = signedProgress
        state.previewVariant = variant
        state.previewLabel = label
        val prevPopup = activePopup
        activePopup = label?.let { KeyFlickPopupState(state.originIdx, variant, it) } ?: findLatestPopup()
        val armedFeedback = if (prevVariant != variant) {
            KeyFlickArmedFeedback(
                originIdx = state.originIdx,
                action = action,
                label = label ?: originKey.label,
                zone = originKey.zone
            )
        } else {
            null
        }
        return KeyFlickMoveResult(
            cancelHold = true,
            newlyAborted = false,
            visualChanged = changed || prevPopup != activePopup,
            armedFeedback = armedFeedback,
            motionSample = state.toMotionSample()
        )
    }

    private fun applyPreviewGlideMove(
        state: PointerFlickState,
        variant: KeyPopupVariant,
        label: String?,
        signedProgress: Float
    ): KeyFlickMoveResult {
        val disarmed = disarm(state)
        val motionChanged = abs(state.signedProgress - signedProgress) > MOTION_VISUAL_EPSILON ||
            state.previewVariant != variant ||
            state.previewLabel != label
        state.signedProgress = signedProgress
        state.previewVariant = variant
        state.previewLabel = label
        if (disarmed) {
            refreshActivePopup()
        }
        return KeyFlickMoveResult(
            cancelHold = false,
            newlyAborted = false,
            visualChanged = disarmed || motionChanged,
            motionSample = state.toMotionSample()
        )
    }

    private fun disarmOrAbortMove(state: PointerFlickState, absDx: Float, keyWidth: Float): KeyFlickMoveResult {
        val cleared = disarmAndClearMotion(state)
        if (state.armedDirection == KeyFlickDirection.NONE && absDx > keyWidth * SIDEWAYS_ABORT_WIDTH_RATIO) {
            state.aborted = true
            refreshActivePopup()
            return KeyFlickMoveResult(cancelHold = true, newlyAborted = true, visualChanged = true)
        }
        if (cleared) {
            refreshActivePopup()
        }
        return KeyFlickMoveResult(visualChanged = cleared)
    }

    /**
     * Evaluates the release coordinates `(x, y)` before resolving [onPointerUp], ensuring fast
     * flicks that cross threshold on the `UP` frame arm properly and armed flicks that return
     * inside threshold (or drift diagonally/sideways) on the `UP` frame disarm/abort cleanly.
     */
    fun onPointerUp(
        pointerId: Long,
        x: Float,
        y: Float,
        ctx: KeyFlickContext,
        resolvePopupLabel: (KeySpec, KeyPopupVariant) -> String? = ::defaultFlickPopupLabel
    ): Pair<KeyFlickMoveResult, KeyFlickUpOutcome> {
        val moveResult = onPointerMove(pointerId, x, y, ctx, resolvePopupLabel)
        val lastMotion = pointers[pointerId]?.toMotionSample() ?: moveResult.motionSample
        val outcome = onPointerUp(pointerId)
        val enrichedMove = if (lastMotion != null && moveResult.motionSample == null) {
            moveResult.copy(motionSample = lastMotion)
        } else {
            moveResult
        }
        return enrichedMove to outcome
    }

    fun onPointerUp(pointerId: Long): KeyFlickUpOutcome {
        val state = pointers.remove(pointerId) ?: return KeyFlickUpOutcome.NotTracked
        val outcome = when {
            state.armedDirection != KeyFlickDirection.NONE && state.armedAction != null ->
                KeyFlickUpOutcome.Armed(state.originIdx, state.armedAction!!)
            state.aborted -> KeyFlickUpOutcome.Aborted
            else -> KeyFlickUpOutcome.PrimaryOrHold(state.originIdx)
        }
        refreshActivePopup()
        return outcome
    }

    fun onPointerCancel(pointerId: Long): Boolean {
        val removed = pointers.remove(pointerId) != null
        val prevPopup = activePopup
        refreshActivePopup()
        return removed || prevPopup != activePopup
    }

    fun cancelAll() {
        pointers.clear()
        activePopup = null
    }

    fun armedDirectionFor(pointerId: Long): KeyFlickDirection =
        pointers[pointerId]?.armedDirection ?: KeyFlickDirection.NONE

    fun isPointerAborted(pointerId: Long): Boolean = pointers[pointerId]?.aborted == true

    fun motionForKey(keyIndex: Int): KeyFlickMotionSample? {
        var latest: KeyFlickMotionSample? = null
        for (entry in pointers.values) {
            if (!entry.aborted && entry.originIdx == keyIndex) {
                entry.toMotionSample()?.let { latest = it }
            }
        }
        return latest
    }

    fun activePreviewPopup(): KeyFlickPreviewSample? {
        val armed = activePopup
        if (armed != null) {
            return KeyFlickPreviewSample(
                keyIndex = armed.keyIndex,
                variant = armed.variant,
                label = armed.label,
                absProgress = 1f
            )
        }
        var latest: KeyFlickPreviewSample? = null
        for (entry in pointers.values) {
            val variant = entry.previewVariant ?: continue
            val label = entry.previewLabel ?: continue
            val progress = abs(entry.signedProgress).coerceIn(0f, 1f)
            if (!entry.aborted && progress >= FLICK_POPUP_MIN_PROGRESS) {
                latest = KeyFlickPreviewSample(
                    keyIndex = entry.originIdx,
                    variant = variant,
                    label = label,
                    absProgress = progress
                )
            }
        }
        return latest
    }

    private fun disarm(state: PointerFlickState): Boolean {
        if (state.armedDirection == KeyFlickDirection.NONE) return false
        state.armedDirection = KeyFlickDirection.NONE
        state.armedVariant = null
        state.armedAction = null
        state.armedLabel = null
        return true
    }

    private fun disarmAndClearMotion(state: PointerFlickState): Boolean {
        val hadArmed = disarm(state)
        val hadMotion = abs(state.signedProgress) > MOTION_VISUAL_EPSILON || state.previewVariant != null
        state.signedProgress = 0f
        state.previewVariant = null
        state.previewLabel = null
        return hadArmed || hadMotion
    }

    private fun refreshActivePopup() {
        activePopup = findLatestPopup()
    }

    private fun findLatestPopup(): KeyFlickPopupState? {
        var latest: KeyFlickPopupState? = null
        for (entry in pointers.values) {
            val variant = entry.armedVariant
            val label = entry.armedLabel
            if (!entry.aborted && entry.armedDirection != KeyFlickDirection.NONE && variant != null && label != null) {
                latest = KeyFlickPopupState(entry.originIdx, variant, label)
            }
        }
        return latest
    }

    companion object {
        const val MIN_FLICK_THRESHOLD_DP: Float = 12f
        const val MAX_FLICK_THRESHOLD_DP: Float = 22f
        const val KEY_HEIGHT_FLICK_RATIO: Float = 0.45f
        const val DISARM_THRESHOLD_RATIO: Float = 0.7f
        const val VERTICAL_DOMINANCE_RATIO: Float = 1.15f
        const val SIDEWAYS_ABORT_WIDTH_RATIO: Float = 1.25f
        private const val MOTION_VISUAL_EPSILON: Float = 0.005f

        fun computeFlickThresholdPx(keyHeightPx: Float, density: Float): Float {
            val safeDensity = density.coerceAtLeast(1f)
            val minPx = MIN_FLICK_THRESHOLD_DP * safeDensity
            val maxPx = MAX_FLICK_THRESHOLD_DP * safeDensity
            val safeHeight = if (keyHeightPx.isFinite()) keyHeightPx.coerceAtLeast(1f) else minPx
            return (safeHeight * KEY_HEIGHT_FLICK_RATIO).coerceIn(minPx, maxPx)
        }

        fun resolveLogicalFlickDirection(
            rawDirection: KeyFlickDirection,
            reverseFlickDirection: Boolean
        ): KeyFlickDirection = when {
            rawDirection == KeyFlickDirection.NONE -> KeyFlickDirection.NONE
            !reverseFlickDirection -> rawDirection
            rawDirection == KeyFlickDirection.UP -> KeyFlickDirection.DOWN
            else -> KeyFlickDirection.UP
        }
    }
}

internal fun defaultFlickPopupLabel(key: KeySpec, variant: KeyPopupVariant): String? = when (variant) {
    KeyPopupVariant.SECONDARY -> key.secondaryLabel
    KeyPopupVariant.TERTIARY -> key.tertiaryLabel
}
