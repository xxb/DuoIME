// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.ime

import android.view.InputDevice
import android.view.KeyEvent
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.CandidateNavAction
import dev.duoime.core.model.GamepadKeymap
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.sketch.SketchMode
import dev.duoime.embed.GamepadKeyDownDecision
import dev.duoime.embed.GamepadKeySessionTracker
import dev.duoime.embed.GamepadRoutingState
import dev.duoime.embed.INPUT_SOURCE_CLASS_JOYSTICK
import dev.duoime.embed.isJoystickMotionSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    @Test
    fun coreKeyCodesAndJoystickSourceConstantsMatchAndroidSdkExactly() {
        assertEquals(KeyEvent.KEYCODE_0, KeyCodes.KEYCODE_0)
        assertEquals(KeyEvent.KEYCODE_9, KeyCodes.KEYCODE_9)
        assertEquals(KeyEvent.KEYCODE_A, KeyCodes.KEYCODE_A)
        assertEquals(KeyEvent.KEYCODE_Z, KeyCodes.KEYCODE_Z)
        assertEquals(KeyEvent.KEYCODE_DPAD_CENTER, KeyCodes.KEYCODE_DPAD_CENTER)
        assertEquals(KeyEvent.KEYCODE_PAGE_UP, KeyCodes.KEYCODE_PAGE_UP)
        assertEquals(KeyEvent.KEYCODE_PAGE_DOWN, KeyCodes.KEYCODE_PAGE_DOWN)
        assertEquals(KeyEvent.KEYCODE_BUTTON_A, KeyCodes.KEYCODE_BUTTON_A)
        assertEquals(KeyEvent.KEYCODE_BUTTON_B, KeyCodes.KEYCODE_BUTTON_B)
        assertEquals(KeyEvent.KEYCODE_BUTTON_X, KeyCodes.KEYCODE_BUTTON_X)
        assertEquals(KeyEvent.KEYCODE_BUTTON_Y, KeyCodes.KEYCODE_BUTTON_Y)
        assertEquals(KeyEvent.KEYCODE_BUTTON_L1, KeyCodes.KEYCODE_BUTTON_L1)
        assertEquals(KeyEvent.KEYCODE_BUTTON_R1, KeyCodes.KEYCODE_BUTTON_R1)
        assertEquals(KeyEvent.KEYCODE_BUTTON_L2, KeyCodes.KEYCODE_BUTTON_L2)
        assertEquals(KeyEvent.KEYCODE_BUTTON_R2, KeyCodes.KEYCODE_BUTTON_R2)
        assertEquals(KeyEvent.KEYCODE_NUMPAD_ENTER, KeyCodes.KEYCODE_NUMPAD_ENTER)
        assertEquals(KeyEvent.META_SHIFT_ON, KeyCodes.META_SHIFT_ON)
        assertEquals(KeyEvent.META_ALT_ON, KeyCodes.META_ALT_ON)
        assertEquals(KeyEvent.META_CTRL_ON, KeyCodes.META_CTRL_ON)
        assertEquals(KeyEvent.META_META_ON, KeyCodes.META_META_ON)

        assertEquals(InputDevice.SOURCE_CLASS_JOYSTICK, INPUT_SOURCE_CLASS_JOYSTICK)
        assertTrue(isJoystickMotionSource(InputDevice.SOURCE_JOYSTICK))
        assertFalse(isJoystickMotionSource(InputDevice.SOURCE_GAMEPAD))
        assertFalse(isJoystickMotionSource(InputDevice.SOURCE_DPAD))
        assertFalse(isJoystickMotionSource(InputDevice.SOURCE_TOUCHSCREEN))
    }

    @Test
    fun serviceGamepadRoutingPairsDownUpSymmetricallyAndHonorsPassthrough() {
        val tracker = GamepadKeySessionTracker()
        assertEquals(
            GamepadKeyDownDecision.DispatchNav(CandidateNavAction.PageNext),
            tracker.onKeyDown(
                deviceId = 1,
                keyCode = KeyEvent.KEYCODE_BUTTON_R1,
                repeatCount = 0,
                state = GamepadRoutingState(isSelectionActive = true, keymap = GamepadKeymap.DEFAULT)
            )
        )
        assertTrue(tracker.onKeyUp(deviceId = 1, keyCode = KeyEvent.KEYCODE_BUTTON_R1))

        assertEquals(
            GamepadKeyDownDecision.PassThrough,
            tracker.onKeyDown(
                deviceId = 1,
                keyCode = KeyEvent.KEYCODE_BUTTON_A,
                repeatCount = 0,
                state = GamepadRoutingState(
                    isSelectionActive = true,
                    keymap = GamepadKeymap.DEFAULT,
                    passthrough = true
                )
            )
        )
        assertFalse(tracker.onKeyUp(deviceId = 1, keyCode = KeyEvent.KEYCODE_BUTTON_A))
    }
}
