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
 * Live preview popup state rendered above [keyIndex] without allocating in `DrawScope`.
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
    val reverseFlickDirection: Boolean = false
)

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
    val armedFeedback: KeyFlickArmedFeedback? = null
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
 * - Detects vertical-dominant flicks (`abs(dy) >= thresholdPx && abs(dy) > abs(dx) * 1.15f`)
 *   against `thresholdPx = (keyHeight * 0.45f).coerceIn(12.dp, 22.dp)`, mapping logical UP to
 *   [KeySpec.resolveSecondaryAction] and logical DOWN to [KeySpec.resolveTertiaryAction] (swapped
 *   when [KeyFlickContext.reverseFlickDirection] is `true`).
 * - Disarms cleanly when the thumb slides back inside `thresholdPx` so release emits the primary key.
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
        var aborted: Boolean = false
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
        val thresholdPx = computeFlickThresholdPx(keyHeight, ctx.density)
        val rawDir = if (dy < 0f) KeyFlickDirection.UP else KeyFlickDirection.DOWN
        val requiredDyPx = if (state.armedDirection == rawDir) thresholdPx * DISARM_THRESHOLD_RATIO else thresholdPx

        if (abs(dy) >= requiredDyPx && abs(dy) > absDx * VERTICAL_DOMINANCE_RATIO) {
            return handleVerticalFlick(
                state = state,
                originKey = originKey,
                rawDir = rawDir,
                reverseFlickDirection = ctx.reverseFlickDirection,
                resolvePopupLabel = resolvePopupLabel
            )
        }
        return disarmOrAbortMove(state, absDx, keyWidth)
    }

    private fun resolveMovableOriginKey(state: PointerFlickState, ctx: KeyFlickContext, x: Float, y: Float): KeySpec? {
        if (state.aborted || state.originIdx !in ctx.hitMap.keys.indices) return null
        if (!x.isFinite() || !y.isFinite()) return null
        val originKey = state.originKey ?: ctx.hitMap.keys[state.originIdx]
        return originKey.takeIf { it.enabled && !it.repeatable && it.action != KeyAction.ToggleCursorPad }
    }

    private fun disarmOrAbortMove(state: PointerFlickState, absDx: Float, keyWidth: Float): KeyFlickMoveResult {
        val disarmed = disarm(state)
        if (state.armedDirection == KeyFlickDirection.NONE && absDx > keyWidth * SIDEWAYS_ABORT_WIDTH_RATIO) {
            state.aborted = true
            refreshActivePopup()
            return KeyFlickMoveResult(cancelHold = true, newlyAborted = true, visualChanged = true)
        }
        if (disarmed) {
            refreshActivePopup()
        }
        return KeyFlickMoveResult(visualChanged = disarmed)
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
        val outcome = onPointerUp(pointerId)
        return moveResult to outcome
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

    private fun handleVerticalFlick(
        state: PointerFlickState,
        originKey: KeySpec,
        rawDir: KeyFlickDirection,
        reverseFlickDirection: Boolean,
        resolvePopupLabel: (KeySpec, KeyPopupVariant) -> String?
    ): KeyFlickMoveResult {
        val prevVariant = state.armedVariant
        val logicalDir = resolveLogicalFlickDirection(rawDir, reverseFlickDirection)
        val variant = if (logicalDir == KeyFlickDirection.UP) KeyPopupVariant.SECONDARY else KeyPopupVariant.TERTIARY
        val action = when (variant) {
            KeyPopupVariant.SECONDARY -> originKey.resolveSecondaryAction()
            KeyPopupVariant.TERTIARY -> originKey.resolveTertiaryAction()
        }
        if (action == null) {
            val disarmed = disarm(state)
            if (disarmed) refreshActivePopup()
            return KeyFlickMoveResult(cancelHold = true, newlyAborted = false, visualChanged = disarmed)
        }

        val label = resolvePopupLabel(originKey, variant)
        val changed = state.armedDirection != rawDir ||
            state.armedVariant != variant ||
            state.armedAction != action ||
            state.armedLabel != label
        state.armedDirection = rawDir
        state.armedVariant = variant
        state.armedAction = action
        state.armedLabel = label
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
            armedFeedback = armedFeedback
        )
    }

    private fun disarm(state: PointerFlickState): Boolean {
        if (state.armedDirection == KeyFlickDirection.NONE) return false
        state.armedDirection = KeyFlickDirection.NONE
        state.armedVariant = null
        state.armedAction = null
        state.armedLabel = null
        return true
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
