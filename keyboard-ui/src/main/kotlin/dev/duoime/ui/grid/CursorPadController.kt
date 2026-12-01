// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import androidx.compose.runtime.Immutable
import dev.duoime.core.layout.KeyCodes
import kotlin.math.abs
import kotlin.math.hypot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal const val CURSOR_PAD_ACTIVATION_SLOP_DP: Float = 14f
internal const val CURSOR_PAD_HORIZONTAL_STEP_DP: Float = 13f
internal const val CURSOR_PAD_VERTICAL_STEP_DP: Float = 20f
internal const val CURSOR_PAD_MAX_STEPS_PER_MOVE: Int = 6

/**
 * Cardinal direction steered by the bottom-row 4-way cursor D-pad or Inverted-T overlay.
 */
@Immutable
internal enum class CursorDirection(val keyCode: Int, val symbol: String) {
    NONE(keyCode = 0, symbol = ""),
    UP(keyCode = KeyCodes.KEYCODE_DPAD_UP, symbol = "↑"),
    DOWN(keyCode = KeyCodes.KEYCODE_DPAD_DOWN, symbol = "↓"),
    LEFT(keyCode = KeyCodes.KEYCODE_DPAD_LEFT, symbol = "←"),
    RIGHT(keyCode = KeyCodes.KEYCODE_DPAD_RIGHT, symbol = "→")
}

/**
 * Tunable hold delay for expanding the floating Inverted-T overlay from the bottom-row cursor key.
 */
@Immutable
internal data class CursorPadTimings(
    val longPressDelayMs: Long = 450L
)

private fun horizontalDir(dx: Float): CursorDirection = if (dx < 0f) CursorDirection.LEFT else CursorDirection.RIGHT

private fun verticalDir(dy: Float): CursorDirection = if (dy < 0f) CursorDirection.UP else CursorDirection.DOWN

/**
 * Callback bundle consumed by [CursorPadGestureController].
 */
internal data class CursorPadCallbacks(
    val onEmitStep: (CursorDirection) -> Unit,
    val onShortTap: () -> Unit,
    val onExpandPad: () -> Unit,
    val onDismissPad: () -> Unit,
    val onVisualChanged: () -> Unit
)

/**
 * Pure-JVM 1:1 incremental trackpad coordinator for the bottom-row `cursor_pad` key inside [KeyGrid]:
 * - **1:1 incremental slide**: once displacement from `DOWN` crosses [CURSOR_PAD_ACTIVATION_SLOP_DP],
 *   cancels long-press, closes any open Inverted-T popup, emits 1 initial step, and anchors the
 *   trackpad at `(x, y)`. Subsequent motion emits exact 1:1 steps per [CURSOR_PAD_HORIZONTAL_STEP_DP]
 *   / [CURSOR_PAD_VERTICAL_STEP_DP] while resetting the perpendicular axis anchor to eliminate diagonal
 *   jitter and allow instant direction reversal without crossing the origin.
 * - **Deliberate long-press (`>= 450ms` inside slop)**: expands the floating Inverted-T pad and
 *   locks out trackpad sliding for the remainder of that touch so finger lift jitter never dismisses
 *   the newly opened overlay.
 * - **Short tap (`< 14dp`, `< 450ms`)**: invokes [CursorPadCallbacks.onShortTap] so tapping an
 *   already-open pad dismisses it while tapping a collapsed key stays quiet.
 */
internal class CursorPadGestureController(
    private val scope: CoroutineScope,
    private val callbacks: CursorPadCallbacks,
    private val timings: CursorPadTimings = CursorPadTimings()
) {
    var activePointerId: Long? = null
        private set

    var activeKeyIndex: Int = -1
        private set

    var activeDirection: CursorDirection = CursorDirection.NONE
        private set

    private var downX: Float = 0f
    private var downY: Float = 0f
    private var anchorX: Float = 0f
    private var anchorY: Float = 0f
    private var hasSlid: Boolean = false
    private var expandedOnHold: Boolean = false
    private var holdJob: Job? = null

    fun isTracking(pointerId: Long): Boolean = activePointerId == pointerId

    fun onPointerDown(pointerId: Long, keyIndex: Int, x: Float, y: Float) {
        resetTrackingState()
        activePointerId = pointerId
        activeKeyIndex = keyIndex
        downX = x
        downY = y
        anchorX = x
        anchorY = y
        holdJob = scope.launch {
            delay(timings.longPressDelayMs)
            if (isActive && activePointerId == pointerId && !hasSlid) {
                expandedOnHold = true
                callbacks.onExpandPad()
                callbacks.onVisualChanged()
            }
        }
    }

    fun onPointerMove(pointerId: Long, x: Float, y: Float, density: Float): Boolean {
        if (activePointerId != pointerId || expandedOnHold) return false
        if (!x.isFinite() || !y.isFinite()) return false
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        return if (!hasSlid) {
            handleInitialSlide(x, y, safeDensity)
        } else {
            emitIncrementalSteps(x, y, safeDensity)
        }
    }

    fun onPointerUp(pointerId: Long, x: Float? = null, y: Float? = null, density: Float = 1f): Boolean {
        if (activePointerId != pointerId) return false
        if (!expandedOnHold && x != null && y != null) {
            onPointerMove(pointerId, x, y, density)
        }
        val wasShortTap = !hasSlid && !expandedOnHold
        resetTrackingState()
        if (wasShortTap) {
            callbacks.onShortTap()
        }
        return true
    }

    fun onPointerCancel(pointerId: Long): Boolean {
        if (activePointerId != pointerId) return false
        resetTrackingState()
        return true
    }

    fun cancelAll(): Boolean {
        val hadState = activePointerId != null ||
            holdJob != null ||
            activeDirection != CursorDirection.NONE
        if (!hadState) return false
        resetTrackingState()
        return true
    }

    private fun handleInitialSlide(x: Float, y: Float, density: Float): Boolean {
        val dx = x - downX
        val dy = y - downY
        if (hypot(dx, dy) < CURSOR_PAD_ACTIVATION_SLOP_DP * density) {
            return false
        }
        hasSlid = true
        holdJob?.cancel()
        holdJob = null
        callbacks.onDismissPad()

        val initialDir = if (abs(dx) >= abs(dy)) horizontalDir(dx) else verticalDir(dy)
        activeDirection = initialDir
        anchorX = x
        anchorY = y
        callbacks.onEmitStep(initialDir)
        return true
    }

    private fun emitIncrementalSteps(x: Float, y: Float, density: Float): Boolean {
        val stepHPx = CURSOR_PAD_HORIZONTAL_STEP_DP * density
        val stepVPx = CURSOR_PAD_VERTICAL_STEP_DP * density
        var emitted = false

        for (step in 0 until CURSOR_PAD_MAX_STEPS_PER_MOVE) {
            val dx = x - anchorX
            val dy = y - anchorY
            val absDx = abs(dx)
            val absDy = abs(dy)
            if (absDx < stepHPx && absDy < stepVPx) break

            val horizontalWins = (absDx / stepHPx) >= (absDy / stepVPx)
            if (horizontalWins && absDx >= stepHPx) {
                val dir = horizontalDir(dx)
                anchorX += if (dir == CursorDirection.RIGHT) stepHPx else -stepHPx
                anchorY = y
                activeDirection = dir
                callbacks.onEmitStep(dir)
                emitted = true
            } else if (absDy >= stepVPx) {
                val dir = verticalDir(dy)
                anchorY += if (dir == CursorDirection.DOWN) stepVPx else -stepVPx
                anchorX = x
                activeDirection = dir
                callbacks.onEmitStep(dir)
                emitted = true
            } else {
                break
            }
        }
        return emitted
    }

    private fun resetTrackingState() {
        holdJob?.cancel()
        holdJob = null
        activePointerId = null
        activeKeyIndex = -1
        activeDirection = CursorDirection.NONE
        downX = 0f
        downY = 0f
        anchorX = 0f
        anchorY = 0f
        hasSlid = false
        expandedOnHold = false
    }
}
