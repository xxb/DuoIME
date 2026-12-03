// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.InputEngine
import dev.duoime.core.model.DerivedKeyboardState
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.Language
import dev.duoime.core.model.SessionState
import dev.duoime.core.model.ShiftState

/**
 * Actor-side tracker for Shift chord holds and double-tap Caps Lock (`380 ms` first lift -> second
 * touch down, matching [ExtensionModifierTracker]).
 */
internal class ShiftHoldTracker(
    private val clockMs: () -> Long = { System.nanoTime() / NANOS_PER_MS }
) {
    private var lastTapLiftMs: Long = 0L
    private var armedDoubleTap: Boolean = false

    fun onShiftHoldBegin(session: SessionState): SessionState {
        val nowMs = clockMs()
        armedDoubleTap = session.shiftState == ShiftState.ONCE &&
            lastTapLiftMs > 0L &&
            (nowMs - lastTapLiftMs) <= DOUBLE_TAP_WINDOW_MS
        return if (session.shiftState == ShiftState.OFF && !session.shiftHeld) {
            session.copy(shiftHeld = true)
        } else {
            session
        }
    }

    fun onShiftHoldEnd(session: SessionState, chordUsed: Boolean, cancelled: Boolean): SessionState {
        val wasArmed = armedDoubleTap
        armedDoubleTap = false
        if (cancelled) {
            lastTapLiftMs = 0L
            return if (session.shiftHeld) session.copy(shiftHeld = false) else session
        }
        if (chordUsed) {
            lastTapLiftMs = 0L
            return session.copy(shiftState = ShiftState.OFF, shiftHeld = false)
        }
        return resolveShiftTapTransition(session, wasArmed, clockMs())
    }

    fun onDirectShiftTap(session: SessionState): SessionState {
        val nowMs = clockMs()
        val withinWindow = session.shiftState == ShiftState.ONCE &&
            lastTapLiftMs > 0L &&
            (nowMs - lastTapLiftMs) <= DOUBLE_TAP_WINDOW_MS
        armedDoubleTap = false
        return resolveShiftTapTransition(session, withinWindow, nowMs)
    }

    fun reset() {
        lastTapLiftMs = 0L
        armedDoubleTap = false
    }

    private fun resolveShiftTapTransition(session: SessionState, armLockFromOnce: Boolean, nowMs: Long): SessionState =
        when (session.shiftState) {
            ShiftState.OFF -> {
                lastTapLiftMs = nowMs
                session.copy(shiftState = ShiftState.ONCE, shiftHeld = false)
            }
            ShiftState.ONCE -> {
                lastTapLiftMs = 0L
                val next = if (armLockFromOnce) ShiftState.LOCKED else ShiftState.OFF
                session.copy(shiftState = next, shiftHeld = false)
            }
            ShiftState.LOCKED -> {
                lastTapLiftMs = 0L
                session.copy(shiftState = ShiftState.OFF, shiftHeld = false)
            }
        }

    internal companion object {
        const val DOUBLE_TAP_WINDOW_MS: Long = 380L
        private const val NANOS_PER_MS: Long = 1_000_000L
    }
}

@Suppress("LongParameterList")
internal fun handleActorHoldOrShiftEvent(
    event: ControllerEvent,
    backspaceHoldBrake: BackspaceHoldBrakeTracker,
    shiftHoldTracker: ShiftHoldTracker,
    engine: InputEngine,
    isPrimaryPanel: Boolean,
    currentSession: SessionState,
    onUpdateSession: (SessionState) -> Unit,
    onPublish: () -> Unit
): Boolean = when (event) {
    is ControllerEvent.BeginKeyHold,
    is ControllerEvent.EndKeyHold -> {
        dispatchActorHoldEvent(event, backspaceHoldBrake, engine, isPrimaryPanel, onPublish)
        true
    }
    is ControllerEvent.ShiftHoldBegin -> {
        val updated = shiftHoldTracker.onShiftHoldBegin(currentSession)
        if (updated != currentSession) {
            onUpdateSession(updated)
            onPublish()
        }
        true
    }
    is ControllerEvent.ShiftHoldEnd -> {
        val updated = shiftHoldTracker.onShiftHoldEnd(currentSession, event.chordUsed, event.cancelled)
        if (updated != currentSession) {
            onUpdateSession(updated)
            onPublish()
        }
        true
    }
    else -> false
}

/**
 * Actor authority rule for Chinese 26-key uppercase consistency: on [KeyboardPanel.PRIMARY] in
 * [Language.CHINESE], any unmodified uppercase `A..Z` arriving via [KeyAction.Engine] (such as a
 * grid/actor race, swipe-down, or hardware key) is normalized into direct text so Lite and Rime
 * both flush active Pinyin and commit the uppercase ASCII letter identically.
 */
internal fun resolveDirectOrChineseUppercaseText(
    action: KeyAction,
    derived: DerivedKeyboardState
): Pair<String, Boolean>? {
    resolveDirectTextAction(action)?.let { return it }
    if (action !is KeyAction.Engine || action.mask != 0) return null
    if (derived.panel != KeyboardPanel.PRIMARY || derived.effectiveLanguage != Language.CHINESE) return null
    val code = action.keysym
    return if (code in 'A'.code..'Z'.code) code.toChar().toString() to false else null
}
