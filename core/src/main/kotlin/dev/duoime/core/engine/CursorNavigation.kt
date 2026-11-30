// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.engine

import dev.duoime.core.layout.KeyCodes
import java.text.BreakIterator

/**
 * Text and selection window centered around the active editor cursor, using indices relative to
 * [text] (`0..text.length`) paired with [windowStartOffset] in the full editor document.
 */
data class CursorTextWindow(
    val text: CharSequence,
    val windowStartOffset: Int,
    val selectionStart: Int,
    val selectionEnd: Int
)

/**
 * Outcome resolved by [CursorNavigation.resolveMove] for a directional key press.
 */
sealed interface CursorMoveDecision {
    /** Move the editor cursor directly to absolute document offset [offset]. */
    data class SetSelection(val offset: Int) : CursorMoveDecision

    /** Cursor is already at an editor boundary; swallow the direction step so host focus never escapes. */
    data object ConsumeNoOp : CursorMoveDecision

    /** Not a navigable directional key or unsupported here; fall back to raw key event dispatch. */
    data object FallbackKeyEvent : CursorMoveDecision
}

/**
 * Outcome returned by [CursorNavigation.dispatchCursorMove].
 */
enum class CursorDispatchOutcome {
    /** Cursor selection was updated via `setSelection`. */
    MOVED,

    /** Boundary reached and safely swallowed; caller must NOT emit a raw `DPAD` key event. */
    CONSUMED_NOOP,

    /** Caller should fall back to `sendDownUpKeyEvent`. */
    FALLBACK_KEY
}

/**
 * Shared selection-navigation contract implemented by `:app` and `:duoime-embed` connection bridges.
 */
interface CursorNavigationBridge {
    fun getCursorTextWindow(maxAround: Int = CursorNavigation.SURROUNDING_WINDOW_CHARS): CursorTextWindow? = null

    fun getTextBeforeCursor(length: Int): CharSequence? = null

    fun getTextAfterCursor(length: Int): CharSequence? = null

    fun setSelection(start: Int, end: Int): Boolean = false
}

/**
 * Pure-JVM grapheme-aware cursor navigation over [CursorTextWindow].
 *
 * Uses `InputConnection.setSelection` semantics in standard editors so directional presses never
 * leak `KEYCODE_DPAD_*` into host `View.focusSearch` (which can steal focus out of the text field
 * and collapse the IME in apps like WeChat).
 */
object CursorNavigation {
    const val SURROUNDING_WINDOW_CHARS: Int = 1024
    private const val GRAPHEME_SLICE_RADIUS: Int = 256

    fun isDpadKeyCode(keyCode: Int): Boolean = keyCode in KeyCodes.KEYCODE_DPAD_UP..KeyCodes.KEYCODE_DPAD_RIGHT

    fun dispatchCursorMove(
        keyCode: Int,
        metaState: Int,
        rawKeys: Boolean,
        bridge: CursorNavigationBridge
    ): CursorDispatchOutcome {
        if (metaState != 0 || rawKeys || !isDpadKeyCode(keyCode)) {
            return CursorDispatchOutcome.FALLBACK_KEY
        }
        val window = bridge.getCursorTextWindow(SURROUNDING_WINDOW_CHARS)
        if (window != null) {
            return when (val decision = resolveMove(window, keyCode)) {
                is CursorMoveDecision.ConsumeNoOp -> CursorDispatchOutcome.CONSUMED_NOOP
                is CursorMoveDecision.SetSelection ->
                    if (bridge.setSelection(decision.offset, decision.offset)) {
                        CursorDispatchOutcome.MOVED
                    } else {
                        CursorDispatchOutcome.FALLBACK_KEY
                    }
                is CursorMoveDecision.FallbackKeyEvent -> CursorDispatchOutcome.FALLBACK_KEY
            }
        }
        val blockedAtBoundary = shouldConsumeBoundaryFallback(
            keyCode = keyCode,
            textBeforeCursor = bridge.getTextBeforeCursor(1),
            textAfterCursor = bridge.getTextAfterCursor(1)
        )
        return if (blockedAtBoundary) CursorDispatchOutcome.CONSUMED_NOOP else CursorDispatchOutcome.FALLBACK_KEY
    }

    fun resolveMove(window: CursorTextWindow, keyCode: Int): CursorMoveDecision {
        val text = window.text
        val len = text.length
        val baseOffset = window.windowStartOffset.coerceAtLeast(0)
        val rawStart = window.selectionStart.coerceIn(0, len)
        val rawEnd = window.selectionEnd.coerceIn(0, len)
        val minSel = minOf(rawStart, rawEnd)
        val maxSel = maxOf(rawStart, rawEnd)
        val hasSelection = rawStart != rawEnd

        return when (keyCode) {
            KeyCodes.KEYCODE_DPAD_LEFT -> resolveLeft(text, baseOffset, minSel, hasSelection)
            KeyCodes.KEYCODE_DPAD_RIGHT -> resolveRight(text, baseOffset, maxSel, hasSelection)
            KeyCodes.KEYCODE_DPAD_UP -> resolveUp(text, baseOffset, minSel)
            KeyCodes.KEYCODE_DPAD_DOWN -> resolveDown(text, baseOffset, maxSel)
            else -> CursorMoveDecision.FallbackKeyEvent
        }
    }

    /**
     * Fallback guard when an editor returns `null` for full surrounding/extracted snapshots: if
     * the 1-char peek before/after cursor is explicitly empty at the pressed boundary, consume
     * the step instead of injecting a raw `DPAD` key that could blur the input box.
     */
    fun shouldConsumeBoundaryFallback(
        keyCode: Int,
        textBeforeCursor: CharSequence?,
        textAfterCursor: CharSequence?
    ): Boolean = when (keyCode) {
        KeyCodes.KEYCODE_DPAD_LEFT, KeyCodes.KEYCODE_DPAD_UP ->
            textBeforeCursor != null && textBeforeCursor.isEmpty()
        KeyCodes.KEYCODE_DPAD_RIGHT, KeyCodes.KEYCODE_DPAD_DOWN ->
            textAfterCursor != null && textAfterCursor.isEmpty()
        else -> false
    }

    private fun resolveLeft(
        text: CharSequence,
        baseOffset: Int,
        minSel: Int,
        hasSelection: Boolean
    ): CursorMoveDecision {
        if (hasSelection) {
            return CursorMoveDecision.SetSelection(baseOffset + minSel)
        }
        if (minSel > 0) {
            val prev = previousGraphemeBoundary(text, minSel)
            return CursorMoveDecision.SetSelection(baseOffset + prev)
        }
        return if (baseOffset > 0) {
            CursorMoveDecision.SetSelection(baseOffset - 1)
        } else {
            CursorMoveDecision.ConsumeNoOp
        }
    }

    private fun resolveRight(
        text: CharSequence,
        baseOffset: Int,
        maxSel: Int,
        hasSelection: Boolean
    ): CursorMoveDecision {
        if (hasSelection) {
            return CursorMoveDecision.SetSelection(baseOffset + maxSel)
        }
        return if (maxSel < text.length) {
            val next = nextGraphemeBoundary(text, maxSel)
            CursorMoveDecision.SetSelection(baseOffset + next)
        } else {
            CursorMoveDecision.ConsumeNoOp
        }
    }

    private fun resolveUp(text: CharSequence, baseOffset: Int, anchor: Int): CursorMoveDecision {
        val curLineStart = findLineStart(text, anchor)
        if (curLineStart > 0) {
            val col = anchor - curLineStart
            val prevLineEnd = curLineEndBeforeBreak(text, curLineStart)
            val prevLineStart = findLineStart(text, prevLineEnd)
            val candidate = (prevLineStart + col).coerceAtMost(prevLineEnd)
            val snapped = snapToGraphemeBoundary(text, candidate, prevLineStart, prevLineEnd)
            return CursorMoveDecision.SetSelection(baseOffset + snapped)
        }
        if (baseOffset > 0) {
            return CursorMoveDecision.SetSelection(baseOffset)
        }
        return if (anchor > 0) {
            CursorMoveDecision.SetSelection(0)
        } else {
            CursorMoveDecision.ConsumeNoOp
        }
    }

    private fun resolveDown(text: CharSequence, baseOffset: Int, anchor: Int): CursorMoveDecision {
        val len = text.length
        val curLineStart = findLineStart(text, anchor)
        val curLineEnd = findLineEnd(text, anchor)
        if (curLineEnd < len && text[curLineEnd] == '\n') {
            val col = anchor - curLineStart
            val nextLineStart = curLineEnd + 1
            val nextLineEnd = findLineEnd(text, nextLineStart)
            val candidate = (nextLineStart + col).coerceAtMost(nextLineEnd)
            val snapped = snapToGraphemeBoundary(text, candidate, nextLineStart, nextLineEnd)
            return CursorMoveDecision.SetSelection(baseOffset + snapped)
        }
        return if (anchor < len) {
            CursorMoveDecision.SetSelection(baseOffset + len)
        } else {
            CursorMoveDecision.ConsumeNoOp
        }
    }

    private fun findLineStart(text: CharSequence, offset: Int): Int {
        var idx = offset.coerceIn(0, text.length)
        while (idx > 0 && text[idx - 1] != '\n') {
            idx--
        }
        return idx
    }

    private fun findLineEnd(text: CharSequence, offset: Int): Int {
        var idx = offset.coerceIn(0, text.length)
        val len = text.length
        while (idx < len && text[idx] != '\n') {
            idx++
        }
        return idx
    }

    private fun curLineEndBeforeBreak(text: CharSequence, lineStart: Int): Int {
        val beforeLf = (lineStart - 1).coerceAtLeast(0)
        return if (beforeLf > 0 && text[beforeLf - 1] == '\r') beforeLf - 1 else beforeLf
    }

    private fun previousGraphemeBoundary(text: CharSequence, offset: Int): Int {
        if (offset <= 0 || text.isEmpty()) return 0
        val (slice, sliceStart) = graphemeSliceAround(text, offset)
        val local = (offset - sliceStart).coerceIn(0, slice.length)
        val iterator = BreakIterator.getCharacterInstance().apply { setText(slice) }
        val prev = iterator.preceding(local)
        return if (prev == BreakIterator.DONE) {
            (offset - 1).coerceAtLeast(0)
        } else {
            sliceStart + prev
        }
    }

    private fun nextGraphemeBoundary(text: CharSequence, offset: Int): Int {
        val len = text.length
        if (offset >= len || len == 0) return len
        val (slice, sliceStart) = graphemeSliceAround(text, offset)
        val local = (offset - sliceStart).coerceIn(0, slice.length)
        val iterator = BreakIterator.getCharacterInstance().apply { setText(slice) }
        val next = iterator.following(local)
        return if (next == BreakIterator.DONE) {
            (offset + 1).coerceAtMost(len)
        } else {
            sliceStart + next
        }
    }

    private fun snapToGraphemeBoundary(text: CharSequence, candidate: Int, minBound: Int, maxBound: Int): Int {
        val clamped = candidate.coerceIn(minBound, maxBound)
        if (clamped == minBound || clamped == maxBound || text.isEmpty()) return clamped
        val (slice, sliceStart) = graphemeSliceAround(text, clamped)
        val local = (clamped - sliceStart).coerceIn(0, slice.length)
        val iterator = BreakIterator.getCharacterInstance().apply { setText(slice) }
        if (iterator.isBoundary(local)) return clamped
        val prev = iterator.preceding(local)
        if (prev != BreakIterator.DONE) {
            val absPrev = sliceStart + prev
            if (absPrev >= minBound) return absPrev
        }
        val next = iterator.following(local)
        return if (next != BreakIterator.DONE) {
            (sliceStart + next).coerceAtMost(maxBound)
        } else {
            clamped
        }
    }

    private fun graphemeSliceAround(text: CharSequence, offset: Int): Pair<String, Int> {
        val len = text.length
        if (len <= GRAPHEME_SLICE_RADIUS * 2) {
            return text.toString() to 0
        }
        var start = (offset - GRAPHEME_SLICE_RADIUS).coerceAtLeast(0)
        while (start > 0 && Character.isLowSurrogate(text[start])) {
            start--
        }
        var end = (offset + GRAPHEME_SLICE_RADIUS).coerceAtMost(len)
        while (end < len && Character.isLowSurrogate(text[end])) {
            end++
        }
        return text.subSequence(start, end).toString() to start
    }
}
