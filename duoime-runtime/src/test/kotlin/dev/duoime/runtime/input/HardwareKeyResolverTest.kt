// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.input

import android.view.KeyEvent
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.sketch.SketchMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HardwareKeyResolverTest {

    @Test
    fun backKeyEnforcesCandidatesDrawerPanelOverlayPriorityAndForcedBase() {
        assertEquals(
            BackKeyAction.COLLAPSE_CANDIDATES,
            HardwareKeyResolver.resolveBackKeyAction(
                KeyEvent.KEYCODE_BACK,
                HardwareBackKeyState(
                    candidatesExpanded = true,
                    overlayShowing = true,
                    drawerOpen = true,
                    activePanel = KeyboardPanel.SKETCH
                )
            )
        )
        assertEquals(
            BackKeyAction.CLOSE_DRAWER,
            HardwareKeyResolver.resolveBackKeyAction(
                KeyEvent.KEYCODE_BACK,
                HardwareBackKeyState(
                    overlayShowing = true,
                    drawerOpen = true,
                    activePanel = KeyboardPanel.SKETCH
                )
            )
        )
        assertEquals(
            BackKeyAction.CLOSE_PANEL,
            HardwareKeyResolver.resolveBackKeyAction(
                KeyEvent.KEYCODE_BACK,
                HardwareBackKeyState(
                    overlayShowing = true,
                    activePanel = KeyboardPanel.SYMBOL
                )
            )
        )
        assertEquals(
            BackKeyAction.DISMISS_OVERLAY,
            HardwareKeyResolver.resolveBackKeyAction(
                KeyEvent.KEYCODE_BACK,
                HardwareBackKeyState(
                    overlayShowing = true,
                    activePanel = KeyboardPanel.NUMBER,
                    forcedPanel = KeyboardPanel.NUMBER
                )
            )
        )
        assertEquals(
            BackKeyAction.PASS_THROUGH,
            HardwareKeyResolver.resolveBackKeyAction(
                KeyEvent.KEYCODE_SPACE,
                HardwareBackKeyState(candidatesExpanded = true, overlayShowing = true)
            )
        )
    }

    @Test
    fun candidatePagingHandlesActiveComposingPanelsAndPageBoundaries() {
        assertEquals(
            false,
            HardwareKeyResolver.resolveCandidatePageDirection(
                KeyEvent.KEYCODE_BUTTON_L1,
                HardwareCandidatePagingState(isComposing = true, activePanel = KeyboardPanel.PRIMARY)
            )
        )
        assertEquals(
            true,
            HardwareKeyResolver.resolveCandidatePageDirection(
                KeyEvent.KEYCODE_BUTTON_R1,
                HardwareCandidatePagingState(
                    isComposing = true,
                    activePanel = KeyboardPanel.SKETCH,
                    sketchMode = SketchMode.HANDWRITING
                )
            )
        )
        assertNull(
            HardwareKeyResolver.resolveCandidatePageDirection(
                KeyEvent.KEYCODE_BUTTON_R1,
                HardwareCandidatePagingState(
                    isComposing = true,
                    activePanel = KeyboardPanel.SKETCH,
                    sketchMode = SketchMode.WHITEBOARD
                )
            )
        )
        assertNull(
            HardwareKeyResolver.resolveCandidatePageDirection(
                KeyEvent.KEYCODE_PAGE_UP,
                HardwareCandidatePagingState(isComposing = true, hasPrevPage = false, hasNextPage = true)
            )
        )
        assertNull(
            HardwareKeyResolver.resolveCandidatePageDirection(
                KeyEvent.KEYCODE_PAGE_DOWN,
                HardwareCandidatePagingState(isComposing = true, hasPrevPage = true, hasNextPage = false)
            )
        )
        assertNull(
            HardwareKeyResolver.resolveCandidatePageDirection(
                KeyEvent.KEYCODE_BUTTON_L1,
                HardwareCandidatePagingState(isComposing = false)
            )
        )
    }
}
