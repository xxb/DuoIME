// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.panel

import dev.duoime.core.layout.BuiltInLayouts
import dev.duoime.core.model.CandidateItem
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.ui.DuoKeyboardSurfaceState
import dev.duoime.ui.showsExpandedCandidates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DuoCandidatePanelTest {

    @Test
    fun columnCountAndDynamicSpanRespectT9RailAndUnicodeCodePoints() {
        assertEquals(4, resolveCandidateGridColumns(hasT9Rail = true))
        assertEquals(5, resolveCandidateGridColumns(hasT9Rail = false))

        // Short 1..2 code points -> span 1 (including supplementary-plane surrogate pairs!)
        assertEquals(1, resolveCandidateGridSpan("你", columns = 4))
        assertEquals(1, resolveCandidateGridSpan("你好", columns = 5))
        assertEquals(1, resolveCandidateGridSpan("\uD840\uDC00\uD840\uDC01", columns = 4))

        // Medium 3..5 code points -> span 2
        assertEquals(2, resolveCandidateGridSpan("为什么", columns = 4))
        assertEquals(2, resolveCandidateGridSpan("输入法引擎", columns = 5))

        // Long 6..7 code points -> span 3
        assertEquals(3, resolveCandidateGridSpan("中华人民共和国", columns = 4))
        assertEquals(3, resolveCandidateGridSpan("一二三四五六", columns = 5))

        // 8+ code points -> full row span
        assertEquals(4, resolveCandidateGridSpan("一二三四五六七八", columns = 4))
        assertEquals(5, resolveCandidateGridSpan("一二三四五六七八九十", columns = 5))

        // Defensive clamping on small column counts
        assertEquals(1, resolveCandidateGridSpan("一二三四五六七八", columns = 1))
        assertEquals(2, resolveCandidateGridSpan("中华人民共和国", columns = 2))
        assertEquals(1, resolveCandidateGridSpan("你好", columns = 0))
    }

    @Test
    fun panelMetaActionsAndSurfaceExpandedVisibilityHoldAcrossStates() {
        assertEquals(
            listOf(KeyAction.CollapseCandidates, KeyAction.ClearPreedit, KeyAction.Backspace),
            DuoCandidatePanelMeta.bottomBarActions()
        )
        assertTrue(DuoCandidatePanelMeta.BACKSPACE_KEY_SPEC.repeatable)

        val base = DuoKeyboardSurfaceState(
            snapshot = EngineSnapshot(
                preedit = "ni",
                candidates = listOf(CandidateItem("你", indexOnPage = 0)),
                isComposing = true
            ),
            layout = BuiltInLayouts.t9(isComposing = true),
            isReady = true,
            heightFraction = 0.75f,
            isOverlayMode = false,
            candidatesExpanded = true
        )
        assertTrue(base.showsExpandedCandidates())
        assertFalse(base.copy(candidatesExpanded = false).showsExpandedCandidates())
        assertFalse(base.copy(drawerOpen = true).showsExpandedCandidates())
        assertFalse(base.copy(activePanel = KeyboardPanel.SYMBOL).showsExpandedCandidates())
        assertFalse(base.copy(activePanel = KeyboardPanel.CLIPBOARD).showsExpandedCandidates())
        assertFalse(base.copy(snapshot = EngineSnapshot.EMPTY).showsExpandedCandidates())
    }
}
