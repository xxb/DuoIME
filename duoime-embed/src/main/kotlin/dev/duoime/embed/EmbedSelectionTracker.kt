// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import androidx.compose.runtime.Immutable

/**
 * Snapshot of an editor's selection and composing span indices in UTF-16 code units.
 */
@Immutable
public data class SelectionState(
    public val selStart: Int,
    public val selEnd: Int,
    public val compStart: Int = NO_COMPOSING,
    public val compEnd: Int = NO_COMPOSING
) {
    public companion object {
        public const val NO_COMPOSING: Int = -1
    }
}

/**
 * Result of classifying an incoming `InputMethodService.onUpdateSelection` callback against
 * expected IME edits.
 */
@Immutable
public data class SelectionUpdateOutcome(
    public val shouldResetComposing: Boolean,
    public val isExternalSelectionChange: Boolean
)

private data class PredictedSelection(
    val state: SelectionState,
    val timestampMs: Long
)

/**
 * LatinIME-style deterministic expected-state queue correlating DuoIME's own `InputConnection`
 * writes against both asynchronous `InputMethodService.onUpdateSelection` callbacks (system IME)
 * and `ExtractedText` selection observations (embedded `DuoImeTextInputHost`).
 *
 * - Starts from `EditorInfo.initialSelStart`/`initialSelEnd` (or `UNKNOWN` if either is `-1`).
 * - Each composing-relevant write appends a predicted [SelectionState] computed in UTF-16 code
 *   units with its own timestamp; entries older than [PREDICTION_TTL_MS] are pruned individually
 *   so repeated writes never extend stale windows, and the queue is capped at [MAX_PREDICTIONS].
 * - Unpredictable edits (`KEYCODE_DEL`, `KEYCODE_ENTER`, arrow keys, editor actions) clear the
 *   queue and mark the baseline `UNKNOWN` until the next editor observation re-baselines.
 * - Coalesced editor updates matching a newer entry drop that entry and all older ones cleanly
 *   with zero counter drift.
 */
public class EmbedSelectionTracker(
    private val clockMs: () -> Long = { System.nanoTime() / NANOS_PER_MS }
) {
    private var baseline: SelectionState? = null
    private val predictions = ArrayDeque<PredictedSelection>()

    public val pendingPredictionCount: Int
        get() = predictions.size

    public val isBaselineKnown: Boolean
        get() = baseline != null

    public fun onStartInput(initialSelStart: Int, initialSelEnd: Int) {
        predictions.clear()
        baseline = if (initialSelStart >= 0 && initialSelEnd >= 0) {
            SelectionState(
                selStart = initialSelStart,
                selEnd = initialSelEnd,
                compStart = SelectionState.NO_COMPOSING,
                compEnd = SelectionState.NO_COMPOSING
            )
        } else {
            null
        }
    }

    public fun recordSetComposing(text: CharSequence) {
        val nowMs = clockMs()
        pruneExpired(nowMs)
        val prev = latestKnownState() ?: return
        val compStart = resolveEditOrigin(prev)
        val compEnd = compStart + text.length
        enqueuePrediction(
            state = SelectionState(
                selStart = compEnd,
                selEnd = compEnd,
                compStart = compStart,
                compEnd = compEnd
            ),
            nowMs = nowMs
        )
    }

    public fun recordCommitText(text: CharSequence) {
        val nowMs = clockMs()
        pruneExpired(nowMs)
        val prev = latestKnownState() ?: return
        val origin = resolveEditOrigin(prev)
        val nextSel = origin + text.length
        enqueuePrediction(
            state = SelectionState(
                selStart = nextSel,
                selEnd = nextSel,
                compStart = SelectionState.NO_COMPOSING,
                compEnd = SelectionState.NO_COMPOSING
            ),
            nowMs = nowMs
        )
    }

    public fun recordClearComposing() {
        val nowMs = clockMs()
        pruneExpired(nowMs)
        val prev = latestKnownState() ?: return
        val origin = resolveEditOrigin(prev)
        enqueuePrediction(
            state = SelectionState(
                selStart = origin,
                selEnd = origin,
                compStart = SelectionState.NO_COMPOSING,
                compEnd = SelectionState.NO_COMPOSING
            ),
            nowMs = nowMs
        )
    }

    public fun recordFinishComposing() {
        val nowMs = clockMs()
        pruneExpired(nowMs)
        val prev = latestKnownState() ?: return
        enqueuePrediction(
            state = SelectionState(
                selStart = prev.selStart,
                selEnd = prev.selEnd,
                compStart = SelectionState.NO_COMPOSING,
                compEnd = SelectionState.NO_COMPOSING
            ),
            nowMs = nowMs
        )
    }

    public fun recordUnpredictableEdit() {
        predictions.clear()
        baseline = null
    }

    public fun clearPredictions() {
        predictions.clear()
    }

    /**
     * Processes an incoming `InputMethodService.onUpdateSelection` event and returns `true` iff
     * the callback represents an external cursor/text change that should reset active composition.
     */
    public fun onUpdateSelection(
        isComposing: Boolean,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int
    ): Boolean = evaluateSelectionUpdate(
        isComposing = isComposing,
        newSelStart = newSelStart,
        newSelEnd = newSelEnd,
        candidatesStart = candidatesStart,
        candidatesEnd = candidatesEnd
    ).shouldResetComposing

    /**
     * Processes an incoming `InputMethodService.onUpdateSelection` event and distinguishes our own
     * predicted echoes (and initial/unchanged baselines) from genuine external cursor/text edits.
     */
    public fun evaluateSelectionUpdate(
        isComposing: Boolean,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int
    ): SelectionUpdateOutcome {
        val nowMs = clockMs()
        pruneExpired(nowMs)
        val reported = SelectionState(
            selStart = newSelStart,
            selEnd = newSelEnd,
            compStart = candidatesStart,
            compEnd = candidatesEnd
        )
        val matchIdx = predictions.indexOfFirst { it.state == reported }
        if (matchIdx >= 0) {
            repeat(matchIdx + 1) { predictions.removeFirst() }
            baseline = reported
            return SelectionUpdateOutcome(shouldResetComposing = false, isExternalSelectionChange = false)
        }
        val currentBaseline = baseline
        if (currentBaseline == null) {
            baseline = reported
            return SelectionUpdateOutcome(shouldResetComposing = false, isExternalSelectionChange = false)
        }
        if (!isComposing && predictions.isEmpty() && currentBaseline == reported) {
            return SelectionUpdateOutcome(shouldResetComposing = false, isExternalSelectionChange = false)
        }
        baseline = reported
        predictions.clear()
        val shouldReset = EmbedEditorInfoMapper.shouldResetComposingOnSelectionUpdate(
            isComposing = isComposing,
            newSelStart = newSelStart,
            newSelEnd = newSelEnd,
            candidatesStart = candidatesStart,
            candidatesEnd = candidatesEnd
        )
        return SelectionUpdateOutcome(shouldResetComposing = shouldReset, isExternalSelectionChange = true)
    }

    /**
     * Evaluates an `ExtractedText` selection observation (where Android `candidatesStart`/
     * `candidatesEnd` are unavailable) and returns `true` iff the editor selection diverged from
     * our baseline and all unexpired predictions while [isComposing] is active.
     */
    public fun onObservedSelection(isComposing: Boolean, selStart: Int, selEnd: Int): Boolean {
        val nowMs = clockMs()
        pruneExpired(nowMs)
        if (selStart < 0 || selEnd < 0) return false
        val matchIdx = predictions.indexOfFirst {
            it.state.selStart == selStart && it.state.selEnd == selEnd
        }
        if (matchIdx >= 0) {
            val matched = predictions[matchIdx].state
            repeat(matchIdx + 1) { predictions.removeFirst() }
            baseline = matched
            return false
        }
        val currentBaseline = baseline
        if (currentBaseline == null) {
            baseline = SelectionState(selStart = selStart, selEnd = selEnd)
            return false
        }
        if (currentBaseline.selStart == selStart && currentBaseline.selEnd == selEnd) {
            return false
        }
        baseline = SelectionState(selStart = selStart, selEnd = selEnd)
        predictions.clear()
        return isComposing
    }

    private fun latestKnownState(): SelectionState? = predictions.lastOrNull()?.state ?: baseline

    private fun resolveEditOrigin(prev: SelectionState): Int =
        if (prev.compStart >= 0) prev.compStart else minOf(prev.selStart, prev.selEnd)

    private fun pruneExpired(nowMs: Long) {
        while (predictions.isNotEmpty()) {
            val age = nowMs - predictions.first().timestampMs
            if (age >= PREDICTION_TTL_MS || age < 0L) {
                predictions.removeFirst()
            } else {
                break
            }
        }
    }

    private fun enqueuePrediction(state: SelectionState, nowMs: Long) {
        while (predictions.size >= MAX_PREDICTIONS) {
            predictions.removeFirst()
        }
        predictions.addLast(PredictedSelection(state = state, timestampMs = nowMs))
    }

    public companion object {
        public const val PREDICTION_TTL_MS: Long = 1_000L
        public const val MAX_PREDICTIONS: Int = 16
        private const val NANOS_PER_MS: Long = 1_000_000L
    }
}
