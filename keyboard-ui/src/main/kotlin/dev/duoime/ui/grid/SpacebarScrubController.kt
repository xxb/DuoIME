// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import androidx.compose.runtime.Immutable
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.layout.KeySpec
import dev.duoime.core.model.KeyAction
import kotlin.math.abs

/**
 * Cardinal cursor navigation direction emitted by horizontal spacebar cursor scrubbing.
 */
@Immutable
internal enum class CursorDirection(val keyCode: Int, val symbol: String) {
    NONE(keyCode = 0, symbol = ""),
    UP(keyCode = KeyCodes.KEYCODE_DPAD_UP, symbol = "↑"),
    DOWN(keyCode = KeyCodes.KEYCODE_DPAD_DOWN, symbol = "↓"),
    LEFT(keyCode = KeyCodes.KEYCODE_DPAD_LEFT, symbol = "←"),
    RIGHT(keyCode = KeyCodes.KEYCODE_DPAD_RIGHT, symbol = "→")
}

internal const val SPACEBAR_SCRUB_ACTIVATION_SLOP_DP: Float = 14f
internal const val SPACEBAR_SCRUB_STEP_DP: Float = 12f
internal const val SPACEBAR_SCRUB_DOMINANCE_RATIO: Float = 1.15f
internal const val SPACEBAR_SCRUB_MAX_STEPS_PER_MOVE: Int = 6

/**
 * Side-effect summary returned from [SpacebarScrubController.onPointerMove].
 */
internal data class SpacebarScrubMoveResult(
    val scrubbing: Boolean = false,
    val newlyActivated: Boolean = false
)

/**
 * Pure-JVM predicate matching horizontal primary-grid spacebars eligible for left/right cursor
 * scrubbing (excluding the compact square `num_space` key on [KeyboardPanel.NUMBER]).
 */
internal fun isHorizontalSpacebarKey(key: KeySpec): Boolean =
    key.enabled && key.action == KeyAction.Space && key.id != "num_space"

/**
 * Pure-JVM 1:1 horizontal cursor scrub controller for horizontal spacebar keys in [KeyGrid]:
 * - Preserves normal `Space` tap and vertical T9 `"0"` flicks while displacement stays below
 *   [SPACEBAR_SCRUB_ACTIVATION_SLOP_DP] or vertical-dominant.
 * - Once horizontal-dominant drag crosses slop while `allowActivation == true`, locks into
 *   cursor-scrub mode, emits 1 initial `LEFT`/`RIGHT` step, suppresses `KeyAction.Space` on lift,
 *   and steps incrementally every [SPACEBAR_SCRUB_STEP_DP] with instant reversal (zero origin crossing).
 */
internal class SpacebarScrubController(
    private val onEmitStep: (CursorDirection) -> Unit
) {
    private class PointerScrubState(
        val keyIndex: Int,
        val downX: Float,
        val downY: Float
    ) {
        var anchorX: Float = downX
        var scrubbing: Boolean = false
    }

    private val pointers = HashMap<Long, PointerScrubState>(2)

    fun isTracking(pointerId: Long): Boolean = pointerId in pointers

    fun isScrubbing(pointerId: Long): Boolean = pointers[pointerId]?.scrubbing == true

    fun isScrubbingKey(keyIndex: Int): Boolean = pointers.values.any { it.scrubbing && it.keyIndex == keyIndex }

    fun onPointerDown(pointerId: Long, keyIndex: Int, x: Float, y: Float) {
        if (keyIndex < 0 || !x.isFinite() || !y.isFinite()) return
        pointers[pointerId] = PointerScrubState(keyIndex = keyIndex, downX = x, downY = y)
    }

    fun onPointerMove(
        pointerId: Long,
        x: Float,
        y: Float,
        density: Float,
        allowActivation: Boolean = true
    ): SpacebarScrubMoveResult {
        val state = pointers[pointerId] ?: return SpacebarScrubMoveResult()
        if (!x.isFinite() || !y.isFinite()) return SpacebarScrubMoveResult(scrubbing = state.scrubbing)
        val safeDensity = sanitizeDensity(density)
        if (!state.scrubbing) {
            if (!shouldActivateScrub(state, x, y, safeDensity, allowActivation)) {
                return SpacebarScrubMoveResult()
            }
            activateScrub(state, x)
            return SpacebarScrubMoveResult(scrubbing = true, newlyActivated = true)
        }
        emitScrubStepsToX(state, x, stepPxForDensity(safeDensity))
        return SpacebarScrubMoveResult(scrubbing = true, newlyActivated = false)
    }

    fun onPointerUp(pointerId: Long, x: Float, y: Float, density: Float, allowActivation: Boolean = true): Boolean {
        val state = pointers.remove(pointerId) ?: return false
        if (!x.isFinite() || !y.isFinite()) return state.scrubbing
        val safeDensity = sanitizeDensity(density)
        if (!state.scrubbing) {
            if (!shouldActivateScrub(state, x, y, safeDensity, allowActivation)) return false
            activateScrub(state, x)
            return true
        }
        emitScrubStepsToX(state, x, stepPxForDensity(safeDensity))
        return true
    }

    private fun sanitizeDensity(density: Float): Float = if (density.isFinite()) density.coerceAtLeast(1f) else 1f

    private fun stepPxForDensity(safeDensity: Float): Float = (SPACEBAR_SCRUB_STEP_DP * safeDensity).coerceAtLeast(1f)

    private fun shouldActivateScrub(
        state: PointerScrubState,
        x: Float,
        y: Float,
        safeDensity: Float,
        allowActivation: Boolean
    ): Boolean {
        if (!allowActivation) return false
        val absDx = abs(x - state.downX)
        val absDy = abs(y - state.downY)
        val slopPx = SPACEBAR_SCRUB_ACTIVATION_SLOP_DP * safeDensity
        return absDx >= slopPx && absDx > absDy * SPACEBAR_SCRUB_DOMINANCE_RATIO
    }

    private fun activateScrub(state: PointerScrubState, x: Float) {
        state.scrubbing = true
        state.anchorX = x
        val dir = if (x - state.downX < 0f) CursorDirection.LEFT else CursorDirection.RIGHT
        onEmitStep(dir)
    }

    private fun emitScrubStepsToX(state: PointerScrubState, x: Float, stepPx: Float) {
        for (step in 0 until SPACEBAR_SCRUB_MAX_STEPS_PER_MOVE) {
            val dx = x - state.anchorX
            if (abs(dx) < stepPx) break
            val dir = if (dx < 0f) CursorDirection.LEFT else CursorDirection.RIGHT
            state.anchorX += if (dir == CursorDirection.RIGHT) stepPx else -stepPx
            onEmitStep(dir)
        }
    }

    fun onPointerCancel(pointerId: Long): Boolean = pointers.remove(pointerId) != null

    fun cancelAll(): Boolean {
        if (pointers.isEmpty()) return false
        pointers.clear()
        return true
    }
}
