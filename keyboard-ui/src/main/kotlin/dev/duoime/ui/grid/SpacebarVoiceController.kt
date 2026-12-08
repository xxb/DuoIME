// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal const val SPACEBAR_VOICE_HOLD_THRESHOLD_MS: Long = 350L
internal const val SPACEBAR_VOICE_MOVE_SLOP_DP: Float = 18f
internal const val SPACEBAR_VOICE_CANCEL_ENTER_DP: Float = 48f
internal const val SPACEBAR_VOICE_CANCEL_EXIT_DP: Float = 36f

internal enum class SpacebarVoiceUpOutcome {
    NOT_TRACKED,
    RELEASED_BEFORE_ACTIVATION,
    COMMITTED,
    CANCELLED
}

/**
 * Pure-JVM push-to-talk gesture controller for horizontal spacebars in [KeyGrid]:
 * - Pressing spacebar while eligible starts a [holdThresholdMs] (`350 ms`) arming timer.
 * - Moving `>= 18 dp` in any direction before the timer fires cancels arming cleanly so
 *   horizontal cursor scrubbing (`SpacebarScrubController`) or T9 vertical `"0"` flicks win.
 * - Staying still for `350 ms` activates push-to-talk, locks out scrub/flick/hold for that
 *   pointer, and notifies [onActivated].
 * - While active, sliding upward `>= 48 dp` enters the cancel zone (with `36 dp` hysteresis to
 *   prevent thumb jitter); lifting in normal zone emits [SpacebarVoiceUpOutcome.COMMITTED] and
 *   lifting in cancel zone emits [SpacebarVoiceUpOutcome.CANCELLED].
 * - Any pointer cancellation, grid disable, or dispose while active ALWAYS triggers [onAborted] so
 *   recording can never stick open.
 */
@Suppress("LongParameterList")
internal class SpacebarVoiceController(
    private val scope: CoroutineScope,
    private val isStillEligible: () -> Boolean,
    private val onActivated: (pointerId: Long, keyIndex: Int) -> Unit,
    private val onCancelZoneChanged: (cancelling: Boolean) -> Unit,
    private val onAborted: () -> Unit,
    private val holdThresholdMs: Long = SPACEBAR_VOICE_HOLD_THRESHOLD_MS
) {
    private enum class Phase {
        IDLE,
        ARMING,
        ACTIVE
    }

    private var phase: Phase = Phase.IDLE
    private var trackedPointerId: Long = -1L
    private var trackedKeyIndex: Int = -1
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var armingJob: Job? = null

    var isCancelling: Boolean = false
        private set

    val isActive: Boolean
        get() = phase == Phase.ACTIVE

    val isArming: Boolean
        get() = phase == Phase.ARMING

    fun isTracking(pointerId: Long): Boolean = phase != Phase.IDLE && trackedPointerId == pointerId

    fun isActiveKey(keyIndex: Int): Boolean = phase == Phase.ACTIVE && trackedKeyIndex == keyIndex

    fun onPointerDown(pointerId: Long, keyIndex: Int, x: Float, y: Float, eligible: Boolean): Boolean {
        if (!eligible || keyIndex < 0 || !x.isFinite() || !y.isFinite()) return false
        if (phase == Phase.ACTIVE) return false
        cancelArmingOnly()
        phase = Phase.ARMING
        trackedPointerId = pointerId
        trackedKeyIndex = keyIndex
        downX = x
        downY = y
        isCancelling = false
        armingJob = scope.launch {
            delay(holdThresholdMs)
            if (isActive && phase == Phase.ARMING && trackedPointerId == pointerId) {
                if (!isStillEligible()) {
                    resetState()
                    return@launch
                }
                phase = Phase.ACTIVE
                armingJob = null
                onActivated(pointerId, keyIndex)
            }
        }
        return true
    }

    /**
     * Processes pointer movement. Returns `true` when [pointerId] is currently in active
     * push-to-talk mode and consumes the move event.
     */
    fun onPointerMove(pointerId: Long, x: Float, y: Float, density: Float): Boolean {
        if (phase == Phase.IDLE || trackedPointerId != pointerId) return false
        if (!x.isFinite() || !y.isFinite()) return phase == Phase.ACTIVE
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        if (phase == Phase.ARMING) {
            val slopPx = SPACEBAR_VOICE_MOVE_SLOP_DP * safeDensity
            if (abs(x - downX) >= slopPx || abs(y - downY) >= slopPx) {
                cancelArmingOnly()
            }
            return false
        }
        val upDeltaPx = downY - y
        val enterPx = SPACEBAR_VOICE_CANCEL_ENTER_DP * safeDensity
        val exitPx = SPACEBAR_VOICE_CANCEL_EXIT_DP * safeDensity
        if (!isCancelling && upDeltaPx >= enterPx) {
            isCancelling = true
            onCancelZoneChanged(true)
        } else if (isCancelling && upDeltaPx < exitPx) {
            isCancelling = false
            onCancelZoneChanged(false)
        }
        return true
    }

    fun onPointerUp(pointerId: Long): SpacebarVoiceUpOutcome {
        if (phase == Phase.IDLE || trackedPointerId != pointerId) {
            return SpacebarVoiceUpOutcome.NOT_TRACKED
        }
        if (phase == Phase.ARMING) {
            cancelArmingOnly()
            return SpacebarVoiceUpOutcome.RELEASED_BEFORE_ACTIVATION
        }
        val wasCancelling = isCancelling
        resetState()
        if (wasCancelling) {
            onCancelZoneChanged(false)
            return SpacebarVoiceUpOutcome.CANCELLED
        }
        onCancelZoneChanged(false)
        return SpacebarVoiceUpOutcome.COMMITTED
    }

    fun onPointerCancel(pointerId: Long): Boolean {
        if (phase == Phase.IDLE || trackedPointerId != pointerId) return false
        return abortTrackedPointer()
    }

    fun cancelAll(): Boolean {
        if (phase == Phase.IDLE) return false
        return abortTrackedPointer()
    }

    private fun abortTrackedPointer(): Boolean {
        val wasActive = phase == Phase.ACTIVE
        val wasCancelling = isCancelling
        resetState()
        if (wasCancelling) {
            onCancelZoneChanged(false)
        }
        if (wasActive) {
            onAborted()
        }
        return wasActive
    }

    private fun cancelArmingOnly() {
        armingJob?.cancel()
        armingJob = null
        if (phase == Phase.ARMING) {
            phase = Phase.IDLE
            trackedPointerId = -1L
            trackedKeyIndex = -1
            isCancelling = false
        }
    }

    private fun resetState() {
        armingJob?.cancel()
        armingJob = null
        phase = Phase.IDLE
        trackedPointerId = -1L
        trackedKeyIndex = -1
        isCancelling = false
    }
}
