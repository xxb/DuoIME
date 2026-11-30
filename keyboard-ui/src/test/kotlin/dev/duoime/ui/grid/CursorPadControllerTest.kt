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
    fun slideBeyondDeadzoneEmitsStepsRepeatsSteersLivePausesAtCenterAndDoesNotToggleOnRelease() = runTest {
        val steps = mutableListOf<CursorDirection>()
        var toggleCount = 0
        var expandCount = 0
        var dismissCount = 0
        var visualChanges = 0

        val controller = CursorPadGestureController(
            scope = this,
            callbacks = CursorPadCallbacks(
                onEmitStep = { steps += it },
                onTogglePad = { toggleCount++ },
                onExpandPad = { expandCount++ },
                onDismissPad = { dismissCount++ },
                onVisualChanged = { visualChanges++ }
            )
        )

        val density = 2f
        val downX = 200f
        val downY = 200f
        controller.onPointerDown(pointerId = 1L, keyIndex = 5, x = downX, y = downY)
        assertTrue(controller.isTracking(1L))

        // Inside deadzone (< 10dp = 20px) stays NONE
        assertFalse(controller.onPointerMove(1L, downX + 10f, downY - 8f, density))
        assertEquals(CursorDirection.NONE, controller.activeDirection)
        assertTrue(steps.isEmpty())

        // Slide left past deadzone -> dismisses open pad, emits LEFT immediately, cancels long-press
        assertTrue(controller.onPointerMove(1L, downX - 28f, downY, density))
        assertEquals(CursorDirection.LEFT, controller.activeDirection)
        assertEquals(listOf(CursorDirection.LEFT), steps)
        assertEquals(1, dismissCount)

        // Advance past longPressDelayMs (320ms) and repeat cadence (260ms + 2 * 70ms) -> repeats LEFT, never expands
        advanceTimeBy(410L)
        runCurrent()
        assertEquals(0, expandCount)
        assertEquals(
            listOf(CursorDirection.LEFT, CursorDirection.LEFT, CursorDirection.LEFT, CursorDirection.LEFT),
            steps
        )

        // Steer upward past 1.25x axis hysteresis while held -> emits UP immediately & repeats UP
        steps.clear()
        assertTrue(controller.onPointerMove(1L, downX - 10f, downY - 40f, density))
        assertEquals(CursorDirection.UP, controller.activeDirection)
        assertEquals(listOf(CursorDirection.UP), steps)
        advanceTimeBy(340L)
        runCurrent()
        assertEquals(listOf(CursorDirection.UP, CursorDirection.UP, CursorDirection.UP), steps)

        // Return inside return-center deadzone past longPressDelayMs -> pauses repeat WITHOUT expanding popup
        steps.clear()
        assertTrue(controller.onPointerMove(1L, downX + 5f, downY - 6f, density))
        assertEquals(CursorDirection.NONE, controller.activeDirection)
        advanceTimeBy(400L)
        runCurrent()
        assertTrue(steps.isEmpty())
        assertEquals(0, expandCount)

        // Deflect DOWN and RIGHT smoothly -> emits DOWN then RIGHT
        assertTrue(controller.onPointerMove(1L, downX, downY + 30f, density))
        assertEquals(CursorDirection.DOWN, controller.activeDirection)
        assertTrue(controller.onPointerMove(1L, downX + 45f, downY + 5f, density))
        assertEquals(CursorDirection.RIGHT, controller.activeDirection)
        assertEquals(listOf(CursorDirection.DOWN, CursorDirection.RIGHT), steps)

        // Release after slide -> stops repeat and NEVER toggles Inverted-T popup
        assertTrue(controller.onPointerUp(1L))
        assertFalse(controller.isTracking(1L))
        assertEquals(CursorDirection.NONE, controller.activeDirection)
        assertEquals(0, toggleCount)
        assertEquals(0, visualChanges)
        steps.clear()
        advanceTimeBy(500L)
        runCurrent()
        assertTrue("No leaked repeat ticks after release", steps.isEmpty())
    }

    @Test
    fun shortTapTogglesPadLongPressExpandsAndCancelStopsTimers() = runTest {
        val steps = mutableListOf<CursorDirection>()
        var toggleCount = 0
        var expandCount = 0
        var dismissCount = 0

        val controller = CursorPadGestureController(
            scope = this,
            callbacks = CursorPadCallbacks(
                onEmitStep = { steps += it },
                onTogglePad = { toggleCount++ },
                onExpandPad = { expandCount++ },
                onDismissPad = { dismissCount++ },
                onVisualChanged = {}
            )
        )

        // 1) Short tap inside deadzone toggles pad once on release
        controller.onPointerDown(10L, 5, 100f, 100f)
        advanceTimeBy(120L)
        runCurrent()
        assertEquals(0, expandCount)
        assertTrue(controller.onPointerUp(10L, 104f, 102f, density = 2f))
        assertEquals(1, toggleCount)
        assertEquals(0, expandCount)

        // 2) Long press >= 320ms expands pad immediately; subsequent release keeps it expanded
        controller.onPointerDown(20L, 5, 100f, 100f)
        advanceTimeBy(325L)
        runCurrent()
        assertEquals(1, expandCount)
        assertTrue(controller.onPointerUp(20L))
        assertEquals("Release after long-press expansion must NOT re-toggle closed", 1, toggleCount)

        // 3) Fast flick on UP frame emits 1 single step without toggling pad or leaking repeats
        controller.onPointerDown(30L, 5, 100f, 100f)
        assertTrue(controller.onPointerUp(30L, 140f, 102f, density = 2f))
        assertEquals(listOf(CursorDirection.RIGHT), steps)
        assertEquals(1, toggleCount)
        advanceTimeBy(400L)
        runCurrent()
        assertEquals(1, steps.size)

        // 4) Pointer cancel clears hold timer before expansion and stops repeat jobs
        controller.onPointerDown(40L, 5, 100f, 100f)
        assertTrue(controller.onPointerCancel(40L))
        advanceTimeBy(400L)
        runCurrent()
        assertEquals(1, expandCount)
        assertEquals(1, toggleCount)
        assertEquals(1, dismissCount)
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
