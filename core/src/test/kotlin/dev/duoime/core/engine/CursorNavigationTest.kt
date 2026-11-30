// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.engine

import dev.duoime.core.layout.KeyCodes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CursorNavigationTest {

    @Test
    fun leftAndRightStepByGraphemeClusterAndCollapseSelections() {
        val zwjFamily = "👨‍👩‍👧‍👦"
        val text = "a${zwjFamily}b"
        val familyEnd = 1 + zwjFamily.length

        // Step right from 0 -> 1 ('a'), then 1 -> familyEnd (skips full ZWJ cluster), then familyEnd -> end
        assertEquals(
            CursorMoveDecision.SetSelection(1),
            CursorNavigation.resolveMove(CursorTextWindow(text, 0, 0, 0), KeyCodes.KEYCODE_DPAD_RIGHT)
        )
        assertEquals(
            CursorMoveDecision.SetSelection(familyEnd),
            CursorNavigation.resolveMove(CursorTextWindow(text, 0, 1, 1), KeyCodes.KEYCODE_DPAD_RIGHT)
        )
        assertEquals(
            CursorMoveDecision.SetSelection(text.length),
            CursorNavigation.resolveMove(CursorTextWindow(text, 0, familyEnd, familyEnd), KeyCodes.KEYCODE_DPAD_RIGHT)
        )
        assertEquals(
            CursorMoveDecision.ConfirmWindowEnd,
            CursorNavigation.resolveMove(
                CursorTextWindow(text, 0, text.length, text.length),
                KeyCodes.KEYCODE_DPAD_RIGHT
            )
        )

        // Step left back across ZWJ cluster and stop at 0 with ConsumeNoOp
        assertEquals(
            CursorMoveDecision.SetSelection(familyEnd),
            CursorNavigation.resolveMove(
                CursorTextWindow(text, 0, text.length, text.length),
                KeyCodes.KEYCODE_DPAD_LEFT
            )
        )
        assertEquals(
            CursorMoveDecision.SetSelection(1),
            CursorNavigation.resolveMove(CursorTextWindow(text, 0, familyEnd, familyEnd), KeyCodes.KEYCODE_DPAD_LEFT)
        )
        assertEquals(
            CursorMoveDecision.SetSelection(0),
            CursorNavigation.resolveMove(CursorTextWindow(text, 0, 1, 1), KeyCodes.KEYCODE_DPAD_LEFT)
        )
        assertEquals(
            CursorMoveDecision.ConsumeNoOp,
            CursorNavigation.resolveMove(CursorTextWindow(text, 0, 0, 0), KeyCodes.KEYCODE_DPAD_LEFT)
        )

        // Selection collapses to minSel on LEFT and maxSel on RIGHT (even with backwards selection)
        assertEquals(
            CursorMoveDecision.SetSelection(1),
            CursorNavigation.resolveMove(CursorTextWindow(text, 0, familyEnd, 1), KeyCodes.KEYCODE_DPAD_LEFT)
        )
        assertEquals(
            CursorMoveDecision.SetSelection(familyEnd),
            CursorNavigation.resolveMove(CursorTextWindow(text, 0, familyEnd, 1), KeyCodes.KEYCODE_DPAD_RIGHT)
        )
    }

    @Test
    fun upAndDownPreserveHostVisualLinesForInteriorAndSwallowConfirmedDocumentEdges() {
        // Wrapped single-paragraph text (no '\n'): interior UP/DOWN must preserve host visual lines
        val wrapped = "The quick brown fox jumps over the lazy dog."
        assertEquals(
            CursorMoveDecision.FallbackKeyEvent,
            CursorNavigation.resolveMove(CursorTextWindow(wrapped, 0, 20, 20), KeyCodes.KEYCODE_DPAD_UP)
        )
        assertEquals(
            CursorMoveDecision.FallbackKeyEvent,
            CursorNavigation.resolveMove(CursorTextWindow(wrapped, 0, 20, 20), KeyCodes.KEYCODE_DPAD_DOWN)
        )
        assertEquals(
            CursorMoveDecision.ConsumeNoOp,
            CursorNavigation.resolveMove(CursorTextWindow(wrapped, 0, 0, 0), KeyCodes.KEYCODE_DPAD_UP)
        )
        assertEquals(
            CursorMoveDecision.ConfirmWindowEnd,
            CursorNavigation.resolveMove(
                CursorTextWindow(wrapped, 0, wrapped.length, wrapped.length),
                KeyCodes.KEYCODE_DPAD_DOWN
            )
        )

        // Multiline text with '\n' also delegates interior moves and selections to host layout navigation
        val multi = "abcde\nxy\n123456"
        assertEquals(
            CursorMoveDecision.FallbackKeyEvent,
            CursorNavigation.resolveMove(CursorTextWindow(multi, 0, 13, 13), KeyCodes.KEYCODE_DPAD_UP)
        )
        assertEquals(
            CursorMoveDecision.FallbackKeyEvent,
            CursorNavigation.resolveMove(CursorTextWindow(multi, 0, 2, 2), KeyCodes.KEYCODE_DPAD_UP)
        )
        assertEquals(
            CursorMoveDecision.FallbackKeyEvent,
            CursorNavigation.resolveMove(CursorTextWindow(multi, 0, 4, 4), KeyCodes.KEYCODE_DPAD_DOWN)
        )
        assertEquals(
            CursorMoveDecision.FallbackKeyEvent,
            CursorNavigation.resolveMove(CursorTextWindow(multi, 0, 11, 11), KeyCodes.KEYCODE_DPAD_DOWN)
        )
        assertEquals(
            CursorMoveDecision.FallbackKeyEvent,
            CursorNavigation.resolveMove(CursorTextWindow(multi, 0, 0, 4), KeyCodes.KEYCODE_DPAD_UP)
        )
        assertEquals(
            CursorMoveDecision.FallbackKeyEvent,
            CursorNavigation.resolveMove(
                CursorTextWindow(multi, 0, multi.length - 4, multi.length),
                KeyCodes.KEYCODE_DPAD_DOWN
            )
        )
        assertEquals(
            CursorMoveDecision.ConsumeNoOp,
            CursorNavigation.resolveMove(CursorTextWindow(multi, 0, 0, 0), KeyCodes.KEYCODE_DPAD_UP)
        )
        assertEquals(
            CursorMoveDecision.ConfirmWindowEnd,
            CursorNavigation.resolveMove(
                CursorTextWindow(multi, 0, multi.length, multi.length),
                KeyCodes.KEYCODE_DPAD_DOWN
            )
        )

        // Empty window confirms start boundary (UP/LEFT) and requests EOF check (DOWN/RIGHT)
        listOf(KeyCodes.KEYCODE_DPAD_UP, KeyCodes.KEYCODE_DPAD_LEFT).forEach { key ->
            assertEquals(
                CursorMoveDecision.ConsumeNoOp,
                CursorNavigation.resolveMove(CursorTextWindow("", 0, 0, 0), key)
            )
        }
        listOf(KeyCodes.KEYCODE_DPAD_DOWN, KeyCodes.KEYCODE_DPAD_RIGHT).forEach { key ->
            assertEquals(
                CursorMoveDecision.ConfirmWindowEnd,
                CursorNavigation.resolveMove(CursorTextWindow("", 0, 0, 0), key)
            )
        }
    }

    @Test
    fun bidirectionalAndRtlTextPreservesHostHorizontalNavigation() {
        assertFalse(CursorNavigation.containsBidiOrRtl("Hello 你好 👨‍👩‍👧‍👦"))
        assertTrue(CursorNavigation.containsBidiOrRtl("hello שלום"))
        assertTrue(CursorNavigation.containsBidiOrRtl("مرحبا"))
        assertTrue(CursorNavigation.containsBidiOrRtl("abc\u200Fdef"))
        assertTrue(CursorNavigation.containsBidiOrRtl("abc\u202Edef"))
        assertTrue(CursorNavigation.containsBidiOrRtl("abc\u2067def"))
        assertTrue(CursorNavigation.containsBidiOrRtl("\uD802\uDC00"))

        listOf("hello שלום", "مرحبا", "abc\u200Fdef", "abc\u2067def").forEach { sample ->
            val len = sample.length
            assertEquals(
                CursorMoveDecision.FallbackKeyEvent,
                CursorNavigation.resolveMove(CursorTextWindow(sample, 0, 0, 0), KeyCodes.KEYCODE_DPAD_LEFT)
            )
            assertEquals(
                CursorMoveDecision.FallbackKeyEvent,
                CursorNavigation.resolveMove(CursorTextWindow(sample, 0, len / 2, len / 2), KeyCodes.KEYCODE_DPAD_LEFT)
            )
            assertEquals(
                CursorMoveDecision.FallbackKeyEvent,
                CursorNavigation.resolveMove(
                    CursorTextWindow(sample, 0, len / 2, len / 2),
                    KeyCodes.KEYCODE_DPAD_RIGHT
                )
            )
            assertEquals(
                CursorMoveDecision.FallbackKeyEvent,
                CursorNavigation.resolveMove(CursorTextWindow(sample, 0, len, len), KeyCodes.KEYCODE_DPAD_RIGHT)
            )
        }

        val arabic = "مرحبا"
        assertEquals(
            CursorMoveDecision.ConsumeNoOp,
            CursorNavigation.resolveMove(CursorTextWindow(arabic, 0, 0, 0), KeyCodes.KEYCODE_DPAD_UP)
        )
        assertEquals(
            CursorMoveDecision.ConfirmWindowEnd,
            CursorNavigation.resolveMove(
                CursorTextWindow(arabic, 0, arabic.length, arabic.length),
                KeyCodes.KEYCODE_DPAD_DOWN
            )
        )
        assertEquals(
            CursorMoveDecision.FallbackKeyEvent,
            CursorNavigation.resolveMove(CursorTextWindow(arabic, 0, 2, 2), KeyCodes.KEYCODE_DPAD_UP)
        )
        assertEquals(
            CursorMoveDecision.FallbackKeyEvent,
            CursorNavigation.resolveMove(CursorTextWindow(arabic, 0, 2, 2), KeyCodes.KEYCODE_DPAD_DOWN)
        )
    }

    @Test
    fun windowStartOffsetAppliesToSelectionAndLeftEdgeWhenPaged() {
        val pagedInterior = CursorTextWindow(
            text = "hello world",
            windowStartOffset = 100,
            selectionStart = 6,
            selectionEnd = 6
        )
        assertEquals(
            CursorMoveDecision.SetSelection(105),
            CursorNavigation.resolveMove(pagedInterior, KeyCodes.KEYCODE_DPAD_LEFT)
        )
        assertEquals(
            CursorMoveDecision.SetSelection(107),
            CursorNavigation.resolveMove(pagedInterior, KeyCodes.KEYCODE_DPAD_RIGHT)
        )
        assertEquals(
            CursorMoveDecision.FallbackKeyEvent,
            CursorNavigation.resolveMove(pagedInterior, KeyCodes.KEYCODE_DPAD_UP)
        )
        assertEquals(
            CursorMoveDecision.FallbackKeyEvent,
            CursorNavigation.resolveMove(pagedInterior, KeyCodes.KEYCODE_DPAD_DOWN)
        )

        val pagedLeftEdge = CursorTextWindow(
            text = "world",
            windowStartOffset = 100,
            selectionStart = 0,
            selectionEnd = 0
        )
        assertEquals(
            CursorMoveDecision.FallbackKeyEvent,
            CursorNavigation.resolveMove(pagedLeftEdge, KeyCodes.KEYCODE_DPAD_LEFT)
        )
        assertEquals(
            CursorMoveDecision.FallbackKeyEvent,
            CursorNavigation.resolveMove(pagedLeftEdge, KeyCodes.KEYCODE_DPAD_UP)
        )

        // Non-directional key always falls back
        assertEquals(
            CursorMoveDecision.FallbackKeyEvent,
            CursorNavigation.resolveMove(pagedLeftEdge, KeyCodes.KEYCODE_ENTER)
        )
    }

    @Test
    fun boundaryFallbackGuardConsumesOnlyAtConfirmedEmptyEdgesWithCollapsedSelection() {
        assertTrue(CursorNavigation.shouldConsumeBoundaryFallback(KeyCodes.KEYCODE_DPAD_LEFT, "", "abc", true))
        assertTrue(CursorNavigation.shouldConsumeBoundaryFallback(KeyCodes.KEYCODE_DPAD_UP, "", null, true))
        assertFalse(CursorNavigation.shouldConsumeBoundaryFallback(KeyCodes.KEYCODE_DPAD_LEFT, "a", "", true))
        assertFalse(CursorNavigation.shouldConsumeBoundaryFallback(KeyCodes.KEYCODE_DPAD_LEFT, null, "", true))
        assertFalse(CursorNavigation.shouldConsumeBoundaryFallback(KeyCodes.KEYCODE_DPAD_LEFT, "", "שלום", true))
        assertTrue(CursorNavigation.shouldConsumeBoundaryFallback(KeyCodes.KEYCODE_DPAD_UP, "", "שלום", true))

        assertTrue(CursorNavigation.shouldConsumeBoundaryFallback(KeyCodes.KEYCODE_DPAD_RIGHT, "abc", "", true))
        assertTrue(CursorNavigation.shouldConsumeBoundaryFallback(KeyCodes.KEYCODE_DPAD_DOWN, null, "", true))
        assertFalse(CursorNavigation.shouldConsumeBoundaryFallback(KeyCodes.KEYCODE_DPAD_RIGHT, "", "x", true))
        assertFalse(CursorNavigation.shouldConsumeBoundaryFallback(KeyCodes.KEYCODE_DPAD_RIGHT, "", null, true))
        assertFalse(CursorNavigation.shouldConsumeBoundaryFallback(KeyCodes.KEYCODE_DPAD_RIGHT, "مرحبا", "", true))
        assertTrue(CursorNavigation.shouldConsumeBoundaryFallback(KeyCodes.KEYCODE_DPAD_DOWN, "مرحبا", "", true))

        // Active selection or unconfirmed selection state must never swallow any direction even with empty peeks
        listOf(
            KeyCodes.KEYCODE_DPAD_LEFT,
            KeyCodes.KEYCODE_DPAD_RIGHT,
            KeyCodes.KEYCODE_DPAD_UP,
            KeyCodes.KEYCODE_DPAD_DOWN
        ).forEach { key ->
            assertFalse(CursorNavigation.shouldConsumeBoundaryFallback(key, "", "", false))
        }

        var collapsed = false
        val nullWindowBridge = object : CursorNavigationBridge {
            override fun getCursorTextWindow(maxAround: Int): CursorTextWindow? = null
            override fun getTextBeforeCursor(length: Int): CharSequence = ""
            override fun getTextAfterCursor(length: Int): CharSequence = ""
            override fun hasCollapsedSelection(): Boolean = collapsed
        }

        // Select-all or unknown selection with null window preserves host fallback across all directions
        listOf(
            KeyCodes.KEYCODE_DPAD_LEFT,
            KeyCodes.KEYCODE_DPAD_RIGHT,
            KeyCodes.KEYCODE_DPAD_UP,
            KeyCodes.KEYCODE_DPAD_DOWN
        ).forEach { key ->
            assertEquals(
                CursorDispatchOutcome.FALLBACK_KEY,
                CursorNavigation.dispatchCursorMove(key, 0, false, nullWindowBridge)
            )
        }

        // Once collapsed selection is confirmed on empty doc, boundary fallback swallows safely
        collapsed = true
        assertEquals(
            CursorDispatchOutcome.CONSUMED_NOOP,
            CursorNavigation.dispatchCursorMove(KeyCodes.KEYCODE_DPAD_LEFT, 0, false, nullWindowBridge)
        )
        assertEquals(
            CursorDispatchOutcome.CONSUMED_NOOP,
            CursorNavigation.dispatchCursorMove(KeyCodes.KEYCODE_DPAD_UP, 0, false, nullWindowBridge)
        )
    }

    @Test
    fun dispatchCursorMoveStepsPagedLeftEdgeByGraphemeAndPreservesBidiFallback() {
        val pagedLeftEdge = CursorTextWindow(
            text = "world",
            windowStartOffset = 100,
            selectionStart = 0,
            selectionEnd = 0
        )
        val selectionCalls = mutableListOf<Pair<Int, Int>>()
        var beforeText: CharSequence? = "hello"
        val bridge = object : CursorNavigationBridge {
            override fun getCursorTextWindow(maxAround: Int): CursorTextWindow = pagedLeftEdge
            override fun getTextBeforeCursor(length: Int): CharSequence? = beforeText
            override fun setSelection(start: Int, end: Int): Boolean {
                selectionCalls += start to end
                return true
            }
        }

        // Regular ASCII before paged edge steps cleanly to offset 99 via setSelection
        assertEquals(
            CursorDispatchOutcome.MOVED,
            CursorNavigation.dispatchCursorMove(KeyCodes.KEYCODE_DPAD_LEFT, 0, false, bridge)
        )
        assertEquals(listOf(99 to 99), selectionCalls)

        // ZWJ emoji cluster before paged edge steps atomically by full cluster length (11 UTF-16 code units)
        selectionCalls.clear()
        val zwj = "👨‍👩‍👧‍👦"
        beforeText = "a$zwj"
        assertEquals(
            CursorDispatchOutcome.MOVED,
            CursorNavigation.dispatchCursorMove(KeyCodes.KEYCODE_DPAD_LEFT, 0, false, bridge)
        )
        assertEquals(listOf((100 - zwj.length) to (100 - zwj.length)), selectionCalls)

        // RTL text right before paged edge falls back to host visual bidi movement without calling setSelection
        selectionCalls.clear()
        beforeText = "שלום"
        assertEquals(
            CursorDispatchOutcome.FALLBACK_KEY,
            CursorNavigation.dispatchCursorMove(KeyCodes.KEYCODE_DPAD_LEFT, 0, false, bridge)
        )
        assertTrue("Bidi text before paged edge must not call setSelection", selectionCalls.isEmpty())

        // Long cluster filling the entire peek window falls back instead of slicing mid-cluster
        selectionCalls.clear()
        beforeText = "e" + "\u0301".repeat(32)
        assertEquals(
            CursorDispatchOutcome.FALLBACK_KEY,
            CursorNavigation.dispatchCursorMove(KeyCodes.KEYCODE_DPAD_LEFT, 0, false, bridge)
        )
        assertTrue("Truncated grapheme peek must fall back without setSelection", selectionCalls.isEmpty())
    }

    @Test
    fun dispatchCursorMoveConfirmsDocumentEndBeforeSwallowingRightAndDown() {
        val endWindow = CursorTextWindow(text = "hello", windowStartOffset = 0, selectionStart = 5, selectionEnd = 5)
        val selectionCalls = mutableListOf<Pair<Int, Int>>()
        var afterText: CharSequence? = ""
        val bridge = object : CursorNavigationBridge {
            override fun getCursorTextWindow(maxAround: Int): CursorTextWindow = endWindow
            override fun getTextAfterCursor(length: Int): CharSequence? = afterText
            override fun setSelection(start: Int, end: Int): Boolean {
                selectionCalls += start to end
                return true
            }
        }

        // Confirmed document end (after = "") swallows both RIGHT and DOWN without emitting keys
        assertEquals(
            CursorDispatchOutcome.CONSUMED_NOOP,
            CursorNavigation.dispatchCursorMove(KeyCodes.KEYCODE_DPAD_RIGHT, 0, false, bridge)
        )
        assertEquals(
            CursorDispatchOutcome.CONSUMED_NOOP,
            CursorNavigation.dispatchCursorMove(KeyCodes.KEYCODE_DPAD_DOWN, 0, false, bridge)
        )

        // Unconfirmed document end (after = null) preserves host navigation for both RIGHT and DOWN
        afterText = null
        assertEquals(
            CursorDispatchOutcome.FALLBACK_KEY,
            CursorNavigation.dispatchCursorMove(KeyCodes.KEYCODE_DPAD_RIGHT, 0, false, bridge)
        )
        assertEquals(
            CursorDispatchOutcome.FALLBACK_KEY,
            CursorNavigation.dispatchCursorMove(KeyCodes.KEYCODE_DPAD_DOWN, 0, false, bridge)
        )

        // Paged window with more text after cursor steps RIGHT by grapheme cluster and falls back for DOWN
        afterText = "world"
        assertEquals(
            CursorDispatchOutcome.MOVED,
            CursorNavigation.dispatchCursorMove(KeyCodes.KEYCODE_DPAD_RIGHT, 0, false, bridge)
        )
        assertEquals(listOf(6 to 6), selectionCalls)
        assertEquals(
            CursorDispatchOutcome.FALLBACK_KEY,
            CursorNavigation.dispatchCursorMove(KeyCodes.KEYCODE_DPAD_DOWN, 0, false, bridge)
        )

        // ZWJ emoji right after window end steps atomically across the full cluster
        selectionCalls.clear()
        val zwj = "👨‍👩‍👧‍👦"
        afterText = "${zwj}x"
        assertEquals(
            CursorDispatchOutcome.MOVED,
            CursorNavigation.dispatchCursorMove(KeyCodes.KEYCODE_DPAD_RIGHT, 0, false, bridge)
        )
        assertEquals(listOf((5 + zwj.length) to (5 + zwj.length)), selectionCalls)

        // Long cluster filling the right peek falls back rather than slicing mid-cluster
        selectionCalls.clear()
        afterText = "e" + "\u0301".repeat(32)
        assertEquals(
            CursorDispatchOutcome.FALLBACK_KEY,
            CursorNavigation.dispatchCursorMove(KeyCodes.KEYCODE_DPAD_RIGHT, 0, false, bridge)
        )
        assertTrue("Truncated right grapheme peek must not call setSelection", selectionCalls.isEmpty())

        // RTL text right after window end preserves host visual bidi movement
        selectionCalls.clear()
        afterText = "שלום"
        assertEquals(
            CursorDispatchOutcome.FALLBACK_KEY,
            CursorNavigation.dispatchCursorMove(KeyCodes.KEYCODE_DPAD_RIGHT, 0, false, bridge)
        )
        assertTrue("RTL text after window end must not call setSelection", selectionCalls.isEmpty())
    }
}
