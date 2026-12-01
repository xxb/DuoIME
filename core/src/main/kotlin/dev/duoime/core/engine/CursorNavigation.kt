// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.engine

import dev.duoime.core.layout.KeyCodes
import java.text.BreakIterator

/**
 * Text and selection window centered around the active editor cursor, using indices relative to
 * [text] (`0..text.length`) paired with [windowStartOffset] in the full editor document.
 */
public data class CursorTextWindow(
    val text: CharSequence,
    val windowStartOffset: Int,
    val selectionStart: Int,
    val selectionEnd: Int
)

/**
 * Outcome resolved by [CursorNavigation.resolveMove] for a directional key press.
 */
public sealed interface CursorMoveDecision {
    /** Move the editor cursor directly to absolute document offset [offset]. */
    public data class SetSelection(val offset: Int) : CursorMoveDecision

    /** Cursor is already at an editor boundary; swallow the direction step so host focus never escapes. */
    public data object ConsumeNoOp : CursorMoveDecision

    /** Cursor sits at the end of [CursorTextWindow]; confirm document end via `getTextAfterCursor`. */
    public data object ConfirmWindowEnd : CursorMoveDecision

    /** Not a navigable directional key or unsupported here; fall back to raw key event dispatch. */
    public data object FallbackKeyEvent : CursorMoveDecision
}

/**
 * Outcome returned by [CursorNavigation.dispatchCursorMove].
 */
public enum class CursorDispatchOutcome {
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
public interface CursorNavigationBridge {
    public fun getCursorTextWindow(maxAround: Int = CursorNavigation.SURROUNDING_WINDOW_CHARS): CursorTextWindow? = null

    public fun getTextBeforeCursor(length: Int): CharSequence? = null

    public fun getTextAfterCursor(length: Int): CharSequence? = null

    public fun setSelection(start: Int, end: Int): Boolean = false

    /**
     * Returns `true` only when the editor explicitly confirms a collapsed selection (zero selected
     * range); returns `false` when text is selected or selection state cannot be established.
     */
    public fun hasCollapsedSelection(): Boolean = false
}

/**
 * Pure-JVM grapheme-aware cursor navigation over [CursorTextWindow].
 *
 * Uses `InputConnection.setSelection` semantics in standard editors so directional presses never
 * leak `KEYCODE_DPAD_*` into host `View.focusSearch` (which can steal focus out of the text field
 * and collapse the IME in apps like WeChat).
 */
public object CursorNavigation {
    public const val SURROUNDING_WINDOW_CHARS: Int = 1024
    private const val GRAPHEME_SLICE_RADIUS: Int = 256
    private const val BOUNDARY_PEEK_CHARS: Int = 32
    private const val MIN_RTL_OR_BIDI_CODE_POINT: Int = 0x0590
    private const val BIDI_EMBED_START: Int = 0x202A
    private const val BIDI_EMBED_END: Int = 0x202E
    private const val BIDI_ISOLATE_START: Int = 0x2066
    private const val BIDI_ISOLATE_END: Int = 0x2069

    public fun isDpadKeyCode(keyCode: Int): Boolean = keyCode in KeyCodes.KEYCODE_DPAD_UP..KeyCodes.KEYCODE_DPAD_RIGHT

    public fun dispatchCursorMove(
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
                is CursorMoveDecision.ConfirmWindowEnd -> resolveAtWindowEnd(window, keyCode, bridge)
                is CursorMoveDecision.SetSelection ->
                    if (bridge.setSelection(decision.offset, decision.offset)) {
                        CursorDispatchOutcome.MOVED
                    } else {
                        CursorDispatchOutcome.FALLBACK_KEY
                    }
                is CursorMoveDecision.FallbackKeyEvent ->
                    if (keyCode == KeyCodes.KEYCODE_DPAD_LEFT) {
                        resolvePagedLeftAcrossWindowEdge(window, bridge)
                    } else {
                        CursorDispatchOutcome.FALLBACK_KEY
                    }
            }
        }
        val hasCollapsed = bridge.hasCollapsedSelection()
        if (!hasCollapsed) {
            return CursorDispatchOutcome.FALLBACK_KEY
        }
        val blockedAtBoundary = shouldConsumeBoundaryFallback(
            keyCode = keyCode,
            textBeforeCursor = bridge.getTextBeforeCursor(BOUNDARY_PEEK_CHARS),
            textAfterCursor = bridge.getTextAfterCursor(BOUNDARY_PEEK_CHARS),
            hasCollapsedSelection = hasCollapsed
        )
        return if (blockedAtBoundary) CursorDispatchOutcome.CONSUMED_NOOP else CursorDispatchOutcome.FALLBACK_KEY
    }

    public fun resolveMove(window: CursorTextWindow, keyCode: Int): CursorMoveDecision {
        val text = window.text
        val len = text.length
        val baseOffset = window.windowStartOffset.coerceAtLeast(0)
        val rawStart = window.selectionStart.coerceIn(0, len)
        val rawEnd = window.selectionEnd.coerceIn(0, len)
        val minSel = minOf(rawStart, rawEnd)
        val maxSel = maxOf(rawStart, rawEnd)
        val hasSelection = rawStart != rawEnd

        return when (keyCode) {
            // Preserve host visual bidi navigation when RTL/bidi runs are present (visual edges may differ
            // from logical 0/len bounds, so avoid logical stepping or logical boundary swallowing there).
            KeyCodes.KEYCODE_DPAD_LEFT ->
                if (containsBidiOrRtl(text)) {
                    CursorMoveDecision.FallbackKeyEvent
                } else {
                    resolveLeft(text, baseOffset, minSel, hasSelection)
                }
            KeyCodes.KEYCODE_DPAD_RIGHT ->
                if (containsBidiOrRtl(text)) {
                    CursorMoveDecision.FallbackKeyEvent
                } else {
                    resolveRight(text, baseOffset, maxSel, hasSelection)
                }
            KeyCodes.KEYCODE_DPAD_UP -> resolveUp(baseOffset, minSel, hasSelection)
            KeyCodes.KEYCODE_DPAD_DOWN -> resolveDown(len, maxSel, hasSelection)
            else -> CursorMoveDecision.FallbackKeyEvent
        }
    }

    /**
     * Fallback guard when an editor returns `null` for full surrounding/extracted snapshots: if
     * the peek before/after cursor is explicitly empty at the pressed boundary, consume the step
     * instead of injecting a raw `DPAD` key that could blur the input box.
     */
    public fun shouldConsumeBoundaryFallback(
        keyCode: Int,
        textBeforeCursor: CharSequence?,
        textAfterCursor: CharSequence?,
        hasCollapsedSelection: Boolean
    ): Boolean {
        if (!hasCollapsedSelection) return false
        return when (keyCode) {
            KeyCodes.KEYCODE_DPAD_LEFT -> isConfirmedEdgeWithoutBidi(textBeforeCursor, textAfterCursor)
            KeyCodes.KEYCODE_DPAD_RIGHT -> isConfirmedEdgeWithoutBidi(textAfterCursor, textBeforeCursor)
            KeyCodes.KEYCODE_DPAD_UP -> textBeforeCursor?.isEmpty() == true
            KeyCodes.KEYCODE_DPAD_DOWN -> textAfterCursor?.isEmpty() == true
            else -> false
        }
    }

    private fun isConfirmedEdgeWithoutBidi(edgeText: CharSequence?, oppositeText: CharSequence?): Boolean =
        edgeText != null && edgeText.isEmpty() && (oppositeText == null || !containsBidiOrRtl(oppositeText))

    internal fun containsBidiOrRtl(text: CharSequence): Boolean {
        var index = 0
        val length = text.length
        while (index < length) {
            val codePoint = Character.codePointAt(text, index)
            if (isRtlOrBidiControl(codePoint)) return true
            index += Character.charCount(codePoint)
        }
        return false
    }

    private fun isRtlOrBidiControl(codePoint: Int): Boolean {
        if (codePoint < MIN_RTL_OR_BIDI_CODE_POINT) return false
        if (codePoint in BIDI_EMBED_START..BIDI_EMBED_END || codePoint in BIDI_ISOLATE_START..BIDI_ISOLATE_END) {
            return true
        }
        return when (Character.getDirectionality(codePoint)) {
            Character.DIRECTIONALITY_RIGHT_TO_LEFT,
            Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC,
            Character.DIRECTIONALITY_ARABIC_NUMBER -> true
            else -> false
        }
    }

    private fun resolvePagedLeftAcrossWindowEdge(
        window: CursorTextWindow,
        bridge: CursorNavigationBridge
    ): CursorDispatchOutcome {
        val baseOffset = window.windowStartOffset.coerceAtLeast(0)
        val rawStart = window.selectionStart.coerceIn(0, window.text.length)
        val rawEnd = window.selectionEnd.coerceIn(0, window.text.length)
        if (baseOffset <= 0 || rawStart != 0 || rawEnd != 0 || containsBidiOrRtl(window.text)) {
            return CursorDispatchOutcome.FALLBACK_KEY
        }
        val before = bridge.getTextBeforeCursor(BOUNDARY_PEEK_CHARS)
        if (before.isNullOrEmpty() || containsBidiOrRtl(before)) {
            return CursorDispatchOutcome.FALLBACK_KEY
        }
        val prevBoundary = previousGraphemeBoundary(before, before.length)
        if ((prevBoundary <= 0 && before.length >= BOUNDARY_PEEK_CHARS) || prevBoundary >= before.length) {
            return CursorDispatchOutcome.FALLBACK_KEY
        }
        val step = before.length - prevBoundary
        val target = (baseOffset - step).coerceAtLeast(0)
        return if (bridge.setSelection(target, target)) {
            CursorDispatchOutcome.MOVED
        } else {
            CursorDispatchOutcome.FALLBACK_KEY
        }
    }

    private fun resolveAtWindowEnd(
        window: CursorTextWindow,
        keyCode: Int,
        bridge: CursorNavigationBridge
    ): CursorDispatchOutcome {
        val after = bridge.getTextAfterCursor(BOUNDARY_PEEK_CHARS) ?: return CursorDispatchOutcome.FALLBACK_KEY
        if (after.isEmpty()) return CursorDispatchOutcome.CONSUMED_NOOP
        if (keyCode != KeyCodes.KEYCODE_DPAD_RIGHT || containsBidiOrRtl(after)) {
            return CursorDispatchOutcome.FALLBACK_KEY
        }
        val nextBoundary = nextGraphemeBoundary(after, 0)
        if (nextBoundary <= 0 || (nextBoundary >= after.length && after.length >= BOUNDARY_PEEK_CHARS)) {
            return CursorDispatchOutcome.FALLBACK_KEY
        }
        val target = window.windowStartOffset.coerceAtLeast(0) + window.text.length + nextBoundary
        return if (bridge.setSelection(target, target)) {
            CursorDispatchOutcome.MOVED
        } else {
            CursorDispatchOutcome.FALLBACK_KEY
        }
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
            // Cannot inspect surrogate/ZWJ/bidi characters before baseOffset; since document offset > 0,
            // raw DPAD_LEFT stays inside the editor rather than leaving via View.focusSearch.
            CursorMoveDecision.FallbackKeyEvent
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
            CursorMoveDecision.ConfirmWindowEnd
        }
    }

    private fun resolveUp(baseOffset: Int, minSel: Int, hasSelection: Boolean): CursorMoveDecision =
        if (!hasSelection && baseOffset == 0 && minSel == 0) {
            CursorMoveDecision.ConsumeNoOp
        } else {
            CursorMoveDecision.FallbackKeyEvent
        }

    private fun resolveDown(textLength: Int, maxSel: Int, hasSelection: Boolean): CursorMoveDecision =
        if (!hasSelection && maxSel >= textLength) {
            CursorMoveDecision.ConfirmWindowEnd
        } else {
            CursorMoveDecision.FallbackKeyEvent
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
