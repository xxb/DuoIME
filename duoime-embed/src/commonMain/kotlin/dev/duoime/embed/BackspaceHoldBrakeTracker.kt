// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.InputEngine

/**
 * Actor-side tracker for physical Backspace holds on the primary keyboard panel.
 *
 * When a hold begins while the engine is composing (`startedWhileComposing == true`), further
 * Backspace auto-repeat ticks are braked as soon as composition empties until the finger lifts
 * ([endHold]) or the session resets ([clear]), preventing accidental deletion of already-committed
 * text even when queued keystrokes sit ahead of UI snapshots.
 */
internal class BackspaceHoldBrakeTracker(
    private val maxEntries: Int = MAX_ACTIVE_HOLDS
) {
    private data class HoldEntry(
        val startedWhileComposing: Boolean,
        var braked: Boolean = false
    )

    private val activeHolds = LinkedHashMap<Long, HoldEntry>(4)

    var brakedHoldToken: Long? = null
        private set

    fun beginHold(holdToken: Long, isComposing: Boolean, isPrimaryPanel: Boolean) {
        if (activeHolds.size >= maxEntries && !activeHolds.containsKey(holdToken)) {
            val eldestKey = activeHolds.keys.firstOrNull()
            if (eldestKey != null) {
                activeHolds.remove(eldestKey)
                if (brakedHoldToken == eldestKey) {
                    brakedHoldToken = activeHolds.entries.lastOrNull { it.value.braked }?.key
                }
            }
        }
        activeHolds[holdToken] = HoldEntry(startedWhileComposing = isPrimaryPanel && isComposing)
    }

    fun shouldBrakeBackspace(isComposing: Boolean, isPrimaryPanel: Boolean): Boolean {
        if (!isPrimaryPanel) return false
        val latest = activeHolds.entries.lastOrNull() ?: return false
        if (!latest.value.startedWhileComposing) return false
        if (latest.value.braked || !isComposing) {
            latest.value.braked = true
            brakedHoldToken = latest.key
            return true
        }
        return false
    }

    fun onAfterBackspace(isComposing: Boolean, isPrimaryPanel: Boolean): Boolean {
        if (!isPrimaryPanel || isComposing) return false
        val latest = activeHolds.entries.lastOrNull() ?: return false
        if (!latest.value.startedWhileComposing) return false
        latest.value.braked = true
        brakedHoldToken = latest.key
        return true
    }

    fun endHold(holdToken: Long): Boolean {
        val prevBraked = brakedHoldToken
        activeHolds.remove(holdToken)
        if (brakedHoldToken == holdToken) {
            brakedHoldToken = activeHolds.entries.lastOrNull { it.value.braked }?.key
        }
        return prevBraked != brakedHoldToken
    }

    fun clear(): Boolean {
        val hadBraked = brakedHoldToken != null
        activeHolds.clear()
        brakedHoldToken = null
        return hadBraked
    }

    companion object {
        const val MAX_ACTIVE_HOLDS: Int = 16
    }
}

internal fun dispatchActorHoldEvent(
    event: ControllerEvent,
    brakeTracker: BackspaceHoldBrakeTracker,
    engine: InputEngine,
    isPrimaryPanel: Boolean,
    publishState: () -> Unit
): Boolean = when (event) {
    is ControllerEvent.BeginKeyHold -> {
        brakeTracker.beginHold(event.holdToken, engine.state.value.isComposing, isPrimaryPanel)
        true
    }
    is ControllerEvent.EndKeyHold -> {
        if (brakeTracker.endHold(event.holdToken)) publishState()
        true
    }
    else -> false
}

internal suspend fun dispatchActorBackspaceWithBrake(
    engine: InputEngine,
    sinkDispatcher: EngineSinkDispatcher,
    brakeTracker: BackspaceHoldBrakeTracker,
    isPrimaryPanel: Boolean,
    publishState: () -> Unit
) {
    if (brakeTracker.shouldBrakeBackspace(engine.state.value.isComposing, isPrimaryPanel)) {
        publishState()
        return
    }
    sinkDispatcher.dispatchBackspace(engine)
    brakeTracker.onAfterBackspace(engine.state.value.isComposing, isPrimaryPanel)
    publishState()
}
