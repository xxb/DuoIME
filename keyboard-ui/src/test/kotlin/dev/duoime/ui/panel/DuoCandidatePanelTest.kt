// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.panel

import dev.duoime.core.layout.BuiltInLayouts
import dev.duoime.core.model.CandidateItem
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.WindowCandidateItem
import dev.duoime.ui.DuoKeyboardSurfaceState
import dev.duoime.ui.showsExpandedCandidates
import dev.duoime.ui.theme.DuoCharcoalColors
import dev.duoime.ui.theme.DuoEinkColors
import dev.duoime.ui.theme.DuoLightColors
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

    @Test
    fun expandedGridScrollTargetTracksHardwarePagedWindowAndFallbackCandidates() {
        val windowItems = listOf(
            WindowCandidateItem(globalIndex = 0, pageIndex = 0, indexOnPage = 0, text = "一", highlighted = false),
            WindowCandidateItem(globalIndex = 1, pageIndex = 0, indexOnPage = 1, text = "以", highlighted = false),
            WindowCandidateItem(globalIndex = 2, pageIndex = 1, indexOnPage = 0, text = "意", highlighted = true),
            WindowCandidateItem(globalIndex = 3, pageIndex = 1, indexOnPage = 1, text = "义", highlighted = false),
            WindowCandidateItem(globalIndex = 4, pageIndex = 2, indexOnPage = 0, text = "亿", highlighted = false)
        )
        // Prefers highlighted item on hardware-selected page
        assertEquals(
            2,
            resolveExpandedGridScrollTargetIndex(
                windowItems = windowItems,
                fallbackCandidatesCount = 2,
                pageIndex = 1,
                highlightedIndex = 0
            )
        )
        // Falls back to first item of target page when highlight flags are absent
        val unhighlighted = windowItems.map { it.copy(highlighted = false) }
        assertEquals(
            4,
            resolveExpandedGridScrollTargetIndex(
                windowItems = unhighlighted,
                fallbackCandidatesCount = 1,
                pageIndex = 2,
                highlightedIndex = 0
            )
        )
        // Fallback single-page candidates clamp highlighted index safely
        assertEquals(
            2,
            resolveExpandedGridScrollTargetIndex(
                windowItems = emptyList(),
                fallbackCandidatesCount = 3,
                pageIndex = 1,
                highlightedIndex = 5
            )
        )
        assertEquals(
            -1,
            resolveExpandedGridScrollTargetIndex(
                windowItems = emptyList(),
                fallbackCandidatesCount = 0,
                pageIndex = 0,
                highlightedIndex = 0
            )
        )
    }

    @Test
    fun expandedCandidateTileStyleUsesSoftBorderlessHierarchyAcrossThemes() {
        val themes = listOf(
            DuoCharcoalColors to false,
            DuoLightColors to false,
            DuoEinkColors to true
        )
        for ((colors, isEink) in themes) {
            val highlighted = resolveExpandedCandidateTileStyle(colors, highlighted = true, isEink = isEink)
            val regular = resolveExpandedCandidateTileStyle(colors, highlighted = false, isEink = isEink)
            assertTrue(highlighted.background.alpha in 0.10f..0.25f)
            assertTrue(regular.background.alpha in 0.04f..0.08f)
            assertTrue(highlighted.background.alpha > regular.background.alpha)
            assertEquals(colors.keyText, highlighted.textColor)
            assertTrue(highlighted.fontWeight > regular.fontWeight)
        }
    }
}
