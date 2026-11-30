// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import dev.duoime.core.layout.BuiltInLayouts
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.LangKeyPlacement
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CursorPadControllerTest {

    @Test
    fun incrementalTrackpadSlidesOneToOneReversesCleanlyResetsDriftAndZeroRepeat() = runTest {
        val steps = mutableListOf<CursorDirection>()
        var shortTapCount = 0
        var expandCount = 0
        var dismissCount = 0
        var visualChanges = 0

        val controller = CursorPadGestureController(
            scope = this,
            callbacks = CursorPadCallbacks(
                onEmitStep = { steps += it },
                onShortTap = { shortTapCount++ },
                onExpandPad = { expandCount++ },
                onDismissPad = { dismissCount++ },
                onVisualChanged = { visualChanges++ }
            )
        )

        val density = 2f // slop = 28px, stepH = 26px, stepV = 40px
        val downX = 200f
        val downY = 200f
        controller.onPointerDown(pointerId = 1L, keyIndex = 5, x = downX, y = downY)
        assertTrue(controller.isTracking(1L))

        // Inside 14dp (28px) slop stays quiet
        assertFalse(controller.onPointerMove(1L, downX + 18f, downY - 14f, density))
        assertEquals(CursorDirection.NONE, controller.activeDirection)
        assertTrue(steps.isEmpty())

        // Cross 14dp left -> cancels hold, dismisses any open pad, emits 1 initial LEFT and anchors at x=168
        assertTrue(controller.onPointerMove(1L, downX - 32f, downY, density))
        assertEquals(CursorDirection.LEFT, controller.activeDirection)
        assertEquals(listOf(CursorDirection.LEFT), steps)
        assertEquals(1, dismissCount)

        // Holding stationary past 450ms NEVER expands and NEVER emits runaway auto-repeat steps
        advanceTimeBy(700L)
        runCurrent()
        assertEquals(0, expandCount)
        assertEquals(listOf(CursorDirection.LEFT), steps)

        // Slide further left by 52px (2 * 26px) with slight 10px vertical drift -> 2 more LEFT steps, 0 vertical noise
        steps.clear()
        assertTrue(controller.onPointerMove(1L, (downX - 32f) - 52f, downY + 10f, density))
        assertEquals(CursorDirection.LEFT, controller.activeDirection)
        assertEquals(listOf(CursorDirection.LEFT, CursorDirection.LEFT), steps)

        // Instant reversal: move right 26px from last anchor (still left of origin downX!) -> emits RIGHT immediately
        steps.clear()
        assertTrue(controller.onPointerMove(1L, (downX - 32f) - 26f, downY + 18f, density))
        assertEquals(CursorDirection.RIGHT, controller.activeDirection)
        assertEquals(listOf(CursorDirection.RIGHT), steps)

        // Move vertically down 40px after RIGHT anchored Y -> emits DOWN & resets horizontal anchor to eliminate jitter
        steps.clear()
        assertTrue(controller.onPointerMove(1L, (downX - 32f) - 26f + 12f, downY + 58f, density))
        assertEquals(CursorDirection.DOWN, controller.activeDirection)
        assertEquals(listOf(CursorDirection.DOWN), steps)

        // Release clears state and never calls shortTap or expand
        assertTrue(controller.onPointerUp(1L))
        assertFalse(controller.isTracking(1L))
        assertEquals(CursorDirection.NONE, controller.activeDirection)
        assertEquals(0, shortTapCount)
        assertEquals(0, expandCount)
        assertEquals(0, visualChanges)
    }

    @Test
    fun shortTapDoesNotExpandLongPressLocksSlideAndMicroFlickWorks() = runTest {
        val steps = mutableListOf<CursorDirection>()
        var shortTapCount = 0
        var expandCount = 0
        var dismissCount = 0
        var visualChanges = 0

        val controller = CursorPadGestureController(
            scope = this,
            callbacks = CursorPadCallbacks(
                onEmitStep = { steps += it },
                onShortTap = { shortTapCount++ },
                onExpandPad = { expandCount++ },
                onDismissPad = { dismissCount++ },
                onVisualChanged = { visualChanges++ }
            )
        )

        // 1) Short tap (< 14dp, < 450ms) triggers onShortTap cleanly without expanding on its own
        controller.onPointerDown(10L, 5, 100f, 100f)
        advanceTimeBy(150L)
        runCurrent()
        assertEquals(0, expandCount)
        assertTrue(controller.onPointerUp(10L, 108f, 104f, density = 2f))
        assertEquals(1, shortTapCount)
        assertEquals(0, expandCount)

        // 2) Deliberate hold >= 450ms expands pad and locks out subsequent slide/lift jitter on the same gesture
        controller.onPointerDown(20L, 5, 100f, 100f)
        advanceTimeBy(440L)
        runCurrent()
        assertEquals(0, expandCount)
        advanceTimeBy(15L)
        runCurrent()
        assertEquals(1, expandCount)
        assertEquals(1, visualChanges)
        // Post-expansion finger wiggle (even > 14dp) must NOT emit steps or dismiss the opened pad
        assertFalse(controller.onPointerMove(20L, 160f, 100f, density = 2f))
        assertTrue(controller.onPointerUp(20L, 165f, 100f, density = 2f))
        assertTrue(steps.isEmpty())
        assertEquals(0, dismissCount)
        assertEquals(1, shortTapCount)

        // 3) Fast micro-flick on UP frame emits 1 single step cleanly without triggering shortTap
        controller.onPointerDown(30L, 5, 100f, 100f)
        assertTrue(controller.onPointerUp(30L, 140f, 102f, density = 2f))
        assertEquals(listOf(CursorDirection.RIGHT), steps)
        assertEquals(1, shortTapCount)
        assertEquals(1, dismissCount)

        // 4) Pointer cancel clears hold timer before expansion
        controller.onPointerDown(40L, 5, 100f, 100f)
        assertTrue(controller.onPointerCancel(40L))
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(1, expandCount)
    }

    @Test
    fun invertedTPadPlacementStaysInBoundsAcrossDisplaysCompactHeightsAndLayouts() {
        val layouts = buildList {
            for (placement in LangKeyPlacement.entries) {
                add(BuiltInLayouts.qwerty(langKeyPlacement = placement))
                add(BuiltInLayouts.qwerty(includeNumberRow = true, langKeyPlacement = placement))
                add(BuiltInLayouts.t9(langKeyPlacement = placement))
            }
        }
        val surfaceBoxes = listOf(
            Triple(1920, 420, 2.5f),
            Triple(1280, 460, 2f),
            Triple(1280, 220, 2f),
            Triple(360, 180, 1f)
        )
        for (layout in layouts) {
            for ((w, h, density) in surfaceBoxes) {
                val hitMap = KeyGridGeometry.computeHitMap(
                    layout = layout,
                    widthPx = w.toFloat(),
                    heightPx = h.toFloat(),
                    horizontalGapPx = 4f * density,
                    verticalGapPx = 5f * density
                )
                val cursorIdx = hitMap.keys.indexOfFirst { it.action == KeyAction.ToggleCursorPad }
                assertTrue("Expected cursor_pad key in ${layout.id}", cursorIdx >= 0)
                val anchor = KeySlotRect(
                    left = hitMap.left(cursorIdx),
                    top = hitMap.top(cursorIdx),
                    right = hitMap.right(cursorIdx),
                    bottom = hitMap.bottom(cursorIdx)
                )
                val rect = computeCursorInvertedTPadRect(w, h, anchor, density)
                assertNotNull("Expected valid Inverted-T rect for ${layout.id} in ${w}x$h", rect)
                requireNotNull(rect)
                assertTrue(rect.cellWidthPx > 0 && rect.cellHeightPx > 0)
                assertTrue("Left out of bounds in ${w}x$h: $rect", rect.leftPx >= 0)
                assertTrue("Top out of bounds in ${w}x$h: $rect", rect.topPx >= 0)
                assertTrue("Right overflow in ${w}x$h: $rect", rect.leftPx + rect.widthPx <= w)
                assertTrue("Bottom overflow in ${w}x$h: $rect", rect.topPx + rect.heightPx <= h)
            }
        }
    }
}
