// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import dev.duoime.core.layout.KeySpec
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.FeedbackKeyBounds
import dev.duoime.core.model.KeyAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Pure-JVM hold-gesture coordinator for [KeyGrid]:
 * - Drives auto-repeat for repeatable keys (e.g. Backspace) after [repeatInitialDelayMs] every
 *   [repeatIntervalMs].
 * - Drives long-press secondary symbol preview + commit after [longPressDelayMs] for keys that
 *   declare a secondary symbol/action.
 *
 * Designed to be owned by the single `pointerInput` key grid (no per-key gesture coroutines).
 */
@Suppress("LongParameterList")
internal class KeyHoldController(
    private val scope: CoroutineScope,
    private val onRepeatAction: (KeyAction) -> Unit,
    private val onVisualChanged: () -> Unit,
    private val timings: KeyHoldTimings = KeyHoldTimings(),
    private val onRepeatFeedback: (FeedbackKey) -> Unit = {},
    private val isHoldBraked: (Long) -> Boolean = { false },
    private val onLongPressed: (Long) -> Unit = {}
) {
    private class ActiveHold(
        val keyIndex: Int,
        val key: KeySpec,
        val feedbackBounds: FeedbackKeyBounds? = null,
        val holdToken: Long = 0L
    ) {
        var job: Job? = null
        var repeated: Boolean = false
        var longPressed: Boolean = false
    }

    private val holds = HashMap<Long, ActiveHold>(4)

    var activePopupKeyIndex: Int = -1
        private set

    var activePopupLabel: String? = null
        private set

    @Suppress("LongParameterList")
    fun onKeyDown(
        pointerId: Long,
        keyIndex: Int,
        key: KeySpec,
        popupLabel: String? = key.secondaryLabel,
        feedbackBounds: FeedbackKeyBounds? = null,
        holdToken: Long = 0L
    ) {
        cancelPointer(pointerId)
        if (!key.enabled) return
        val secondaryAction = if (key.repeatable) null else key.resolveSecondaryAction()
        if (!key.repeatable && secondaryAction == null) {
            return
        }
        val entry = ActiveHold(
            keyIndex = keyIndex,
            key = key,
            feedbackBounds = feedbackBounds,
            holdToken = holdToken
        )
        holds[pointerId] = entry
        entry.job = scope.launch {
            if (key.repeatable) {
                delay(timings.repeatInitialDelayMs)
                while (isActive && holds[pointerId] === entry) {
                    if (entry.holdToken != 0L && isHoldBraked(entry.holdToken)) {
                        break
                    }
                    entry.repeated = true
                    onRepeatFeedback(FeedbackKey(key.action, key.label, key.zone, entry.feedbackBounds))
                    onRepeatAction(key.action)
                    delay(timings.repeatIntervalMs)
                }
            } else {
                delay(timings.longPressDelayMs)
                if (isActive && holds[pointerId] === entry) {
                    entry.longPressed = true
                    activePopupKeyIndex = keyIndex
                    activePopupLabel = popupLabel
                    onLongPressed(pointerId)
                    onVisualChanged()
                }
            }
        }
    }

    fun onKeyChanged(pointerId: Long, newKeyIndex: Int) {
        val current = holds[pointerId] ?: return
        if (current.keyIndex != newKeyIndex) {
            cancelPointer(pointerId)
        }
    }

    /**
     * Resolves the action to emit on pointer release for [pointerId], using the [KeySpec] captured
     * at touch-down when present so mid-touch layout refreshes never mutate held press/long-press
     * intent, returning `null` when a repeatable hold already emitted repeat ticks (preventing an
     * extra duplicate action on lift), or falling back to primary [KeySpec.action] when
     * [suppressSecondary] is `true`.
     */
    fun onKeyUp(pointerId: Long, releasedKey: KeySpec, suppressSecondary: Boolean = false): KeyAction? {
        val entry = holds.remove(pointerId)
        entry?.job?.cancel()
        if (entry != null && activePopupKeyIndex == entry.keyIndex) {
            clearPopup()
        }
        val effectiveKey = entry?.key ?: releasedKey
        if (!effectiveKey.enabled) return null
        return when {
            entry == null -> effectiveKey.action
            entry.repeated -> null
            entry.longPressed && !suppressSecondary -> effectiveKey.resolveSecondaryAction() ?: effectiveKey.action
            else -> effectiveKey.action
        }
    }

    fun cancelPointer(pointerId: Long) {
        val entry = holds.remove(pointerId) ?: return
        entry.job?.cancel()
        if (activePopupKeyIndex == entry.keyIndex) {
            clearPopup()
        }
    }

    fun cancelAll() {
        for (entry in holds.values) {
            entry.job?.cancel()
        }
        holds.clear()
        if (activePopupKeyIndex >= 0) {
            clearPopup()
        }
    }

    private fun clearPopup() {
        activePopupKeyIndex = -1
        activePopupLabel = null
        onVisualChanged()
    }
}

internal data class KeyHoldTimings(
    val repeatInitialDelayMs: Long = 400L,
    val repeatIntervalMs: Long = 55L,
    val longPressDelayMs: Long = 380L
)
