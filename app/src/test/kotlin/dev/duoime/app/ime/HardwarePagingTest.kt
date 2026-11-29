// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.ime

import android.view.KeyEvent
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.sketch.SketchMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HardwarePagingTest {

    @Test
    fun hardwareShoulderAndPageKeysPageCandidatesOnlyWhileComposingOutsideSymbolPanel() {
        for (panel in listOf(KeyboardPanel.PRIMARY, KeyboardPanel.NUMBER)) {
            assertEquals(
                false,
                resolveHardwareCandidatePageDirection(
                    KeyEvent.KEYCODE_BUTTON_L1,
                    isComposing = true,
                    activePanel = panel
                )
            )
            assertEquals(
                false,
                resolveHardwareCandidatePageDirection(KeyEvent.KEYCODE_PAGE_UP, isComposing = true, activePanel = panel)
            )
            assertEquals(
                true,
                resolveHardwareCandidatePageDirection(
                    KeyEvent.KEYCODE_BUTTON_R1,
                    isComposing = true,
                    activePanel = panel
                )
            )
            assertEquals(
                true,
                resolveHardwareCandidatePageDirection(
                    KeyEvent.KEYCODE_PAGE_DOWN,
                    isComposing = true,
                    activePanel = panel
                )
            )
            assertNull(
                resolveHardwareCandidatePageDirection(
                    KeyEvent.KEYCODE_VOLUME_UP,
                    isComposing = true,
                    activePanel = panel
                )
            )
        }

        // Idle (not composing) -> always pass through (null)
        for (key in listOf(
            KeyEvent.KEYCODE_BUTTON_L1,
            KeyEvent.KEYCODE_BUTTON_R1,
            KeyEvent.KEYCODE_PAGE_UP,
            KeyEvent.KEYCODE_PAGE_DOWN
        )) {
            assertNull(
                resolveHardwareCandidatePageDirection(key, isComposing = false, activePanel = KeyboardPanel.PRIMARY)
            )
            // Active SYMBOL or CLIPBOARD panel -> pass through (null) even while composing
            assertNull(
                resolveHardwareCandidatePageDirection(key, isComposing = true, activePanel = KeyboardPanel.SYMBOL)
            )
            assertNull(
                resolveHardwareCandidatePageDirection(key, isComposing = true, activePanel = KeyboardPanel.CLIPBOARD)
            )
            // SKETCH + WHITEBOARD suppresses CandidateBar -> pass through (null); HANDWRITING keeps paging
            assertNull(
                resolveHardwareCandidatePageDirection(
                    key,
                    isComposing = true,
                    activePanel = KeyboardPanel.SKETCH,
                    sketchMode = SketchMode.WHITEBOARD
                )
            )
        }
        assertEquals(
            true,
            resolveHardwareCandidatePageDirection(
                KeyEvent.KEYCODE_BUTTON_R1,
                isComposing = true,
                activePanel = KeyboardPanel.SKETCH,
                sketchMode = SketchMode.HANDWRITING
            )
        )
    }

    @Test
    fun hardwarePagingPassesThroughAtFirstPageLastPageAndSinglePageBoundaries() {
        // First page (hasPrevPage = false, hasNextPage = true): backward keys pass through, forward pages
        assertNull(
            resolveHardwareCandidatePageDirection(
                KeyEvent.KEYCODE_BUTTON_L1,
                isComposing = true,
                activePanel = KeyboardPanel.PRIMARY,
                hasPrevPage = false,
                hasNextPage = true
            )
        )
        assertNull(
            resolveHardwareCandidatePageDirection(
                KeyEvent.KEYCODE_PAGE_UP,
                isComposing = true,
                activePanel = KeyboardPanel.PRIMARY,
                hasPrevPage = false,
                hasNextPage = true
            )
        )
        assertEquals(
            true,
            resolveHardwareCandidatePageDirection(
                KeyEvent.KEYCODE_BUTTON_R1,
                isComposing = true,
                activePanel = KeyboardPanel.PRIMARY,
                hasPrevPage = false,
                hasNextPage = true
            )
        )
        assertEquals(
            true,
            resolveHardwareCandidatePageDirection(
                KeyEvent.KEYCODE_PAGE_DOWN,
                isComposing = true,
                activePanel = KeyboardPanel.PRIMARY,
                hasPrevPage = false,
                hasNextPage = true
            )
        )

        // Last page (hasPrevPage = true, hasNextPage = false): backward pages, forward keys pass through
        assertEquals(
            false,
            resolveHardwareCandidatePageDirection(
                KeyEvent.KEYCODE_BUTTON_L1,
                isComposing = true,
                activePanel = KeyboardPanel.PRIMARY,
                hasPrevPage = true,
                hasNextPage = false
            )
        )
        assertEquals(
            false,
            resolveHardwareCandidatePageDirection(
                KeyEvent.KEYCODE_PAGE_UP,
                isComposing = true,
                activePanel = KeyboardPanel.PRIMARY,
                hasPrevPage = true,
                hasNextPage = false
            )
        )
        assertNull(
            resolveHardwareCandidatePageDirection(
                KeyEvent.KEYCODE_BUTTON_R1,
                isComposing = true,
                activePanel = KeyboardPanel.PRIMARY,
                hasPrevPage = true,
                hasNextPage = false
            )
        )
        assertNull(
            resolveHardwareCandidatePageDirection(
                KeyEvent.KEYCODE_PAGE_DOWN,
                isComposing = true,
                activePanel = KeyboardPanel.PRIMARY,
                hasPrevPage = true,
                hasNextPage = false
            )
        )

        // Single candidate page (hasPrevPage = false, hasNextPage = false): all 4 keys pass through
        for (key in listOf(
            KeyEvent.KEYCODE_BUTTON_L1,
            KeyEvent.KEYCODE_BUTTON_R1,
            KeyEvent.KEYCODE_PAGE_UP,
            KeyEvent.KEYCODE_PAGE_DOWN
        )) {
            assertNull(
                resolveHardwareCandidatePageDirection(
                    key,
                    isComposing = true,
                    activePanel = KeyboardPanel.PRIMARY,
                    hasPrevPage = false,
                    hasNextPage = false
                )
            )
        }
    }

    @Test
    fun backKeyEnforcesCandidatesDrawerPanelOverlayPriorityAndForcedPanelBase() {
        // 1. Expanded candidates outranks drawer, panel, and overlay
        assertEquals(
            BackKeyAction.COLLAPSE_CANDIDATES,
            resolveBackKeyAction(
                KeyEvent.KEYCODE_BACK,
                candidatesExpanded = true,
                overlayShowing = true,
                drawerOpen = true,
                activePanel = KeyboardPanel.SKETCH
            )
        )
        assertEquals(
            BackKeyAction.COLLAPSE_CANDIDATES,
            resolveBackKeyAction(KeyEvent.KEYCODE_BACK, candidatesExpanded = true, overlayShowing = false)
        )
        // 2. Quick drawer outranks secondary panel and overlay
        assertEquals(
            BackKeyAction.CLOSE_DRAWER,
            resolveBackKeyAction(
                KeyEvent.KEYCODE_BACK,
                candidatesExpanded = false,
                overlayShowing = true,
                drawerOpen = true,
                activePanel = KeyboardPanel.SKETCH
            )
        )
        // 3. Secondary panel (SKETCH / SYMBOL / CLIPBOARD) closes back to base before dismissing overlay
        assertEquals(
            BackKeyAction.CLOSE_PANEL,
            resolveBackKeyAction(
                KeyEvent.KEYCODE_BACK,
                candidatesExpanded = false,
                overlayShowing = true,
                drawerOpen = false,
                activePanel = KeyboardPanel.SKETCH
            )
        )
        assertEquals(
            BackKeyAction.CLOSE_PANEL,
            resolveBackKeyAction(
                KeyEvent.KEYCODE_BACK,
                candidatesExpanded = false,
                overlayShowing = true,
                drawerOpen = false,
                activePanel = KeyboardPanel.VOICE
            )
        )
        assertNull(
            resolveHardwareCandidatePageDirection(
                KeyEvent.KEYCODE_BUTTON_R1,
                isComposing = true,
                activePanel = KeyboardPanel.VOICE
            )
        )
        assertEquals(
            BackKeyAction.CLOSE_PANEL,
            resolveBackKeyAction(
                KeyEvent.KEYCODE_BACK,
                candidatesExpanded = false,
                overlayShowing = false,
                drawerOpen = false,
                activePanel = KeyboardPanel.SKETCH,
                forcedPanel = KeyboardPanel.NUMBER
            )
        )
        // When already on forced base panel (NUMBER), Back falls through to overlay/pass-through cleanly
        assertEquals(
            BackKeyAction.DISMISS_OVERLAY,
            resolveBackKeyAction(
                KeyEvent.KEYCODE_BACK,
                candidatesExpanded = false,
                overlayShowing = true,
                drawerOpen = false,
                activePanel = KeyboardPanel.NUMBER,
                forcedPanel = KeyboardPanel.NUMBER
            )
        )
        assertEquals(
            BackKeyAction.PASS_THROUGH,
            resolveBackKeyAction(
                KeyEvent.KEYCODE_BACK,
                candidatesExpanded = false,
                overlayShowing = false,
                drawerOpen = false,
                activePanel = KeyboardPanel.NUMBER,
                forcedPanel = KeyboardPanel.NUMBER
            )
        )
        // 4. Primary panel with overlay showing -> dismiss overlay; otherwise pass through
        assertEquals(
            BackKeyAction.DISMISS_OVERLAY,
            resolveBackKeyAction(KeyEvent.KEYCODE_BACK, candidatesExpanded = false, overlayShowing = true)
        )
        assertEquals(
            BackKeyAction.PASS_THROUGH,
            resolveBackKeyAction(KeyEvent.KEYCODE_BACK, candidatesExpanded = false, overlayShowing = false)
        )
        assertEquals(
            BackKeyAction.PASS_THROUGH,
            resolveBackKeyAction(KeyEvent.KEYCODE_SPACE, candidatesExpanded = true, overlayShowing = true)
        )
    }
}
