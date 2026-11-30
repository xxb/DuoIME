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

internal const val CURSOR_PAD_DEADZONE_DP: Float = 10f
internal const val CURSOR_PAD_RETURN_CENTER_RATIO: Float = 0.72f
internal const val CURSOR_PAD_AXIS_SWITCH_HYSTERESIS: Float = 1.25f

/**
 * Cardinal direction steered by the bottom-row 4-way cursor D-pad or Inverted-T overlay.
 */
@Immutable
enum class CursorDirection(val keyCode: Int, val symbol: String) {
    NONE(keyCode = 0, symbol = ""),
    UP(keyCode = KeyCodes.KEYCODE_DPAD_UP, symbol = "↑"),
    DOWN(keyCode = KeyCodes.KEYCODE_DPAD_DOWN, symbol = "↓"),
    LEFT(keyCode = KeyCodes.KEYCODE_DPAD_LEFT, symbol = "←"),
    RIGHT(keyCode = KeyCodes.KEYCODE_DPAD_RIGHT, symbol = "→")
}

/**
 * Tunable hold and auto-repeat cadence timings for the bottom-row 4-way cursor D-pad key.
 */
@Immutable
data class CursorPadTimings(
    val longPressDelayMs: Long = 320L,
    val repeatInitialDelayMs: Long = 260L,
    val repeatIntervalMs: Long = 70L
)

/**
 * Pure-JVM directional resolver for 4-way joystick sliding on the cursor D-pad key:
 * - Engages once radial distance from `DOWN` reaches [deadzonePx].
 * - Pauses cleanly (`NONE`) when dragged back inside `deadzonePx * 0.72f`.
 * - Applies `1.25x` cross-axis hysteresis while actively steering to prevent jitter on diagonal drift.
 */
internal fun resolveCursorDirection(
    dx: Float,
    dy: Float,
    currentDirection: CursorDirection,
    deadzonePx: Float
): CursorDirection {
    if (!dx.isFinite() || !dy.isFinite()) return CursorDirection.NONE
    val safeDeadzone = if (deadzonePx.isFinite()) deadzonePx.coerceAtLeast(1f) else 1f
    val dist = hypot(dx, dy)
    val absDx = abs(dx)
    val absDy = abs(dy)
    if (currentDirection == CursorDirection.NONE) {
        if (dist < safeDeadzone) return CursorDirection.NONE
        return if (absDx >= absDy) horizontalDir(dx) else verticalDir(dy)
    }
    if (dist < safeDeadzone * CURSOR_PAD_RETURN_CENTER_RATIO) {
        return CursorDirection.NONE
    }
    return when (currentDirection) {
        CursorDirection.LEFT, CursorDirection.RIGHT ->
            if (absDy > absDx * CURSOR_PAD_AXIS_SWITCH_HYSTERESIS) verticalDir(dy) else horizontalDir(dx)
        CursorDirection.UP, CursorDirection.DOWN ->
            if (absDx > absDy * CURSOR_PAD_AXIS_SWITCH_HYSTERESIS) horizontalDir(dx) else verticalDir(dy)
        CursorDirection.NONE -> CursorDirection.NONE
    }
}

private fun horizontalDir(dx: Float): CursorDirection = if (dx < 0f) CursorDirection.LEFT else CursorDirection.RIGHT

private fun verticalDir(dy: Float): CursorDirection = if (dy < 0f) CursorDirection.UP else CursorDirection.DOWN

/**
 * Callback bundle consumed by [CursorPadGestureController].
 */
data class CursorPadCallbacks(
    val onEmitStep: (CursorDirection) -> Unit,
    val onTogglePad: () -> Unit,
    val onExpandPad: () -> Unit,
    val onDismissPad: () -> Unit,
    val onVisualChanged: () -> Unit
)

/**
 * Pure-JVM gesture coordinator for the bottom-row `cursor_pad` key inside [KeyGrid]:
 * - **4-way slide**: once pointer displacement exits the center deadzone, cancels long-press,
 *   collapses any open Inverted-T popup, emits the first DPAD cursor step immediately, and
 *   auto-repeats while deflected. Returning to the center deadzone pauses repeat cleanly without
 *   re-arming long-press expansion or toggling on release.
 * - **Long-press (`>= 320ms` inside deadzone without sliding)**: expands the floating Inverted-T
 *   pad while held and leaves it open on release.
 * - **Short tap**: toggles the floating Inverted-T pad open/closed on release.
 */
class CursorPadGestureController(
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
    private var hasSlid: Boolean = false
    private var expandedOnHold: Boolean = false
    private var holdJob: Job? = null
    private var repeatJob: Job? = null

    fun isTracking(pointerId: Long): Boolean = activePointerId == pointerId

    fun onPointerDown(pointerId: Long, keyIndex: Int, x: Float, y: Float) {
        resetTrackingState()
        activePointerId = pointerId
        activeKeyIndex = keyIndex
        downX = x
        downY = y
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
        if (activePointerId != pointerId) return false
        val deadzonePx = CURSOR_PAD_DEADZONE_DP * density.coerceAtLeast(1f)
        val nextDir = resolveCursorDirection(x - downX, y - downY, activeDirection, deadzonePx)
        if (nextDir == CursorDirection.NONE) {
            if (activeDirection == CursorDirection.NONE) return false
            activeDirection = CursorDirection.NONE
            repeatJob?.cancel()
            repeatJob = null
            return true
        }
        var visualChanged = false
        if (!hasSlid) {
            hasSlid = true
            holdJob?.cancel()
            holdJob = null
            callbacks.onDismissPad()
            visualChanged = true
        }
        if (nextDir != activeDirection) {
            activeDirection = nextDir
            startDirectionalSteps(pointerId, nextDir)
            visualChanged = true
        }
        return visualChanged
    }

    fun onPointerUp(pointerId: Long, x: Float? = null, y: Float? = null, density: Float = 1f): Boolean {
        if (activePointerId != pointerId) return false
        if (x != null && y != null) {
            onPointerMove(pointerId, x, y, density)
        }
        val shouldToggle = !hasSlid && !expandedOnHold
        resetTrackingState()
        if (shouldToggle) {
            callbacks.onTogglePad()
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
            repeatJob != null ||
            activeDirection != CursorDirection.NONE
        if (!hadState) return false
        resetTrackingState()
        return true
    }

    private fun startDirectionalSteps(pointerId: Long, direction: CursorDirection) {
        repeatJob?.cancel()
        callbacks.onEmitStep(direction)
        repeatJob = scope.launch {
            delay(timings.repeatInitialDelayMs)
            while (isActive && activePointerId == pointerId && activeDirection == direction) {
                callbacks.onEmitStep(direction)
                delay(timings.repeatIntervalMs)
            }
        }
    }

    private fun resetTrackingState() {
        holdJob?.cancel()
        holdJob = null
        repeatJob?.cancel()
        repeatJob = null
        activePointerId = null
        activeKeyIndex = -1
        activeDirection = CursorDirection.NONE
        downX = 0f
        downY = 0f
        hasSlid = false
        expandedOnHold = false
    }
}
