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
            CursorMoveDecision.ConsumeNoOp,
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
    fun upAndDownNavigateMultilinePreserveColumnSnapGraphemesAndClampEdges() {
        val multi = "abcde\nxy\n123456"
        // Line 0: 0..5 ("abcde"), Line 1: 6..8 ("xy"), Line 2: 9..15 ("123456")

        // From col 4 on line 2 ('5', index 13) -> UP to line 1 clamps to end of "xy" (index 8)
        assertEquals(
            CursorMoveDecision.SetSelection(8),
            CursorNavigation.resolveMove(CursorTextWindow(multi, 0, 13, 13), KeyCodes.KEYCODE_DPAD_UP)
        )
        // UP from line 1 col 2 (index 8) -> line 0 col 2 (index 2)
        assertEquals(
            CursorMoveDecision.SetSelection(2),
            CursorNavigation.resolveMove(CursorTextWindow(multi, 0, 8, 8), KeyCodes.KEYCODE_DPAD_UP)
        )
        // UP from first line middle (index 2) -> index 0; UP at 0 -> ConsumeNoOp
        assertEquals(
            CursorMoveDecision.SetSelection(0),
            CursorNavigation.resolveMove(CursorTextWindow(multi, 0, 2, 2), KeyCodes.KEYCODE_DPAD_UP)
        )
        assertEquals(
            CursorMoveDecision.ConsumeNoOp,
            CursorNavigation.resolveMove(CursorTextWindow(multi, 0, 0, 0), KeyCodes.KEYCODE_DPAD_UP)
        )

        // DOWN from line 0 col 4 (index 4) -> line 1 end (index 8); DOWN from last line middle -> end -> ConsumeNoOp
        assertEquals(
            CursorMoveDecision.SetSelection(8),
            CursorNavigation.resolveMove(CursorTextWindow(multi, 0, 4, 4), KeyCodes.KEYCODE_DPAD_DOWN)
        )
        assertEquals(
            CursorMoveDecision.SetSelection(multi.length),
            CursorNavigation.resolveMove(CursorTextWindow(multi, 0, 11, 11), KeyCodes.KEYCODE_DPAD_DOWN)
        )
        assertEquals(
            CursorMoveDecision.ConsumeNoOp,
            CursorNavigation.resolveMove(
                CursorTextWindow(multi, 0, multi.length, multi.length),
                KeyCodes.KEYCODE_DPAD_DOWN
            )
        )

        // Snapping inside surrogate/ZWJ cluster on target line never splits emoji
        val emojiLines = "a😀z\n1234"
        // '😀' is at indices 1..3; index 4 is '\n'. From line 1 col 2 (index 7, middle of emoji on line 0) -> snaps!
        val upFromCol2 = CursorNavigation.resolveMove(CursorTextWindow(emojiLines, 0, 7, 7), KeyCodes.KEYCODE_DPAD_UP)
        assertTrue(upFromCol2 is CursorMoveDecision.SetSelection)
        val snappedOffset = (upFromCol2 as CursorMoveDecision.SetSelection).offset
        assertTrue(
            "Snapped offset $snappedOffset must not split surrogate pair",
            snappedOffset == 1 || snappedOffset == 3
        )
    }

    @Test
    fun windowStartOffsetAppliesToSelectionAndLeftEdgeWhenPaged() {
        val window = CursorTextWindow(text = "world", windowStartOffset = 100, selectionStart = 0, selectionEnd = 0)
        assertEquals(
            CursorMoveDecision.SetSelection(99),
            CursorNavigation.resolveMove(window, KeyCodes.KEYCODE_DPAD_LEFT)
        )
        assertEquals(
            CursorMoveDecision.SetSelection(101),
            CursorNavigation.resolveMove(window, KeyCodes.KEYCODE_DPAD_RIGHT)
        )
        assertEquals(
            CursorMoveDecision.SetSelection(100),
            CursorNavigation.resolveMove(window, KeyCodes.KEYCODE_DPAD_UP)
        )

        // Non-directional key always falls back
        assertEquals(
            CursorMoveDecision.FallbackKeyEvent,
            CursorNavigation.resolveMove(window, KeyCodes.KEYCODE_ENTER)
        )
    }

    @Test
    fun boundaryFallbackGuardConsumesOnlyAtConfirmedEmptyEdges() {
        assertTrue(CursorNavigation.shouldConsumeBoundaryFallback(KeyCodes.KEYCODE_DPAD_LEFT, "", "abc"))
        assertTrue(CursorNavigation.shouldConsumeBoundaryFallback(KeyCodes.KEYCODE_DPAD_UP, "", null))
        assertFalse(CursorNavigation.shouldConsumeBoundaryFallback(KeyCodes.KEYCODE_DPAD_LEFT, "a", ""))
        assertFalse(CursorNavigation.shouldConsumeBoundaryFallback(KeyCodes.KEYCODE_DPAD_LEFT, null, ""))

        assertTrue(CursorNavigation.shouldConsumeBoundaryFallback(KeyCodes.KEYCODE_DPAD_RIGHT, "abc", ""))
        assertTrue(CursorNavigation.shouldConsumeBoundaryFallback(KeyCodes.KEYCODE_DPAD_DOWN, null, ""))
        assertFalse(CursorNavigation.shouldConsumeBoundaryFallback(KeyCodes.KEYCODE_DPAD_RIGHT, "", "x"))
        assertFalse(CursorNavigation.shouldConsumeBoundaryFallback(KeyCodes.KEYCODE_DPAD_RIGHT, "", null))
    }
}
