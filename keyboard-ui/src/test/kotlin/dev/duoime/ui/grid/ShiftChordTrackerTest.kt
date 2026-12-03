// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import dev.duoime.core.layout.BuiltInLayouts
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.KeyAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShiftChordTrackerTest {

    @Test
    fun shiftHoldUpgradesLetterCaptureBeforeLayoutFlipAndPreservesReleaseAfterShiftLifts() {
        val layout = BuiltInLayouts.qwerty(shifted = false, englishMode = false)
        val hitMap = KeyGridGeometry.computeHitMap(layout, widthPx = 1000f, heightPx = 400f)
        val tracker = MultiTouchPointerTracker()
        tracker.reset(hitMap.size)
        val shiftTracker = ShiftChordTracker()

        val shiftIdx = hitMap.keys.indexOfFirst { it.id == "shift" }
        val tIdx = hitMap.keys.indexOfFirst { it.id == "key_t" }
        val shiftCenterX = (hitMap.left(shiftIdx) + hitMap.right(shiftIdx)) * 0.5f
        val shiftCenterY = (hitMap.top(shiftIdx) + hitMap.bottom(shiftIdx)) * 0.5f
        val tCenterX = (hitMap.left(tIdx) + hitMap.right(tIdx)) * 0.5f
        val tCenterY = (hitMap.top(tIdx) + hitMap.bottom(tIdx)) * 0.5f

        // 1) Shift down -> unshifted 't' down before layout flips -> captured KeySpec upgrades to "T"
        assertEquals(shiftIdx, tracker.onPointerDown(1L, shiftCenterX, shiftCenterY, hitMap))
        shiftTracker.onShiftPointerDown(1L)
        assertTrue(shiftTracker.isShiftHeldOnGrid)

        assertEquals(tIdx, tracker.onPointerDown(2L, tCenterX, tCenterY, hitMap))
        shiftTracker.onOtherKeyPointerDown()
        val rawT = hitMap.keys[tIdx]
        val resolvedT = shiftTracker.resolveKeyForTouchDown(rawT)
        assertEquals("T", resolvedT.label)
        assertEquals(KeyAction.Text("T"), resolvedT.action)
        assertEquals("t", resolvedT.tertiaryLabel)
        assertEquals(KeyAction.Engine(KeyCodes.keysymForChar('t')), resolvedT.resolveTertiaryAction())
        tracker.overrideCapturedKey(2L, resolvedT)

        // 2) Shift lifts first -> chordUsed == true; 't' still holds upgraded KeyAction.Text("T")
        assertEquals(true, shiftTracker.onShiftPointerUp(1L))
        assertEquals(shiftIdx, tracker.onPointerUp(1L))
        assertFalse(shiftTracker.isShiftHeldOnGrid)

        val capturedAfterShiftLift = tracker.capturedKeyForPointer(2L)
        assertEquals(KeyAction.Text("T"), capturedAfterShiftLift?.action)
        assertEquals(tIdx, tracker.onPointerUp(2L))

        // 3) Shift tap with no other key returns chordUsed == false
        shiftTracker.onShiftPointerDown(10L)
        assertEquals(false, shiftTracker.onShiftPointerUp(10L))
        assertNull(shiftTracker.onShiftPointerUp(10L))

        // 4) Cancel / cancelAll reset active Shift state cleanly
        shiftTracker.onShiftPointerDown(11L)
        assertTrue(shiftTracker.onShiftPointerCancel(11L))
        assertFalse(shiftTracker.isShiftHeldOnGrid)
        assertFalse(shiftTracker.cancelAll())

        shiftTracker.onShiftPointerDown(12L)
        shiftTracker.onOtherKeyPointerDown()
        assertTrue(shiftTracker.cancelAll())
        assertFalse(shiftTracker.isShiftHeldOnGrid)
        assertFalse(shiftTracker.chordUsed)
    }
}
