// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import dev.duoime.core.layout.BuiltInLayouts
import dev.duoime.core.model.KeyAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpacebarScrubControllerTest {

    @Test
    fun tapBelowActivationSlopFallsThroughToSpace() {
        val emitted = mutableListOf<CursorDirection>()
        val controller = SpacebarScrubController { emitted += it }
        val density = 2f

        // Jitter below 18dp slop (36px at density=2) -> not scrubbing, release falls through to KeyAction.Space
        controller.onPointerDown(1L, keyIndex = 10, x = 200f, y = 300f)
        val jitter = controller.onPointerMove(1L, x = 232f, y = 301f, density = density, allowActivation = true)
        assertFalse(jitter.scrubbing)
        assertFalse(jitter.newlyActivated)
        assertFalse(controller.isScrubbingKey(10))
        assertFalse(controller.onPointerUp(1L, x = 234f, y = 301f, density = density))
        assertTrue(emitted.isEmpty())
    }

    @Test
    fun lightHorizontalThumbNudgesStayAtOneStepAndSmoothlyContinueOnIntentionalDrag() {
        val emitted = mutableListOf<CursorDirection>()
        val controller = SpacebarScrubController { emitted += it }

        // Pocket Duo standalone Display 2 Overlay / Display 0 Inline (PhysicalDisplayMetrics density = 2.0f)
        // Activation slop = 20dp (40px), 1st->2nd buffer = 28dp * 1.6 = 44.8dp (89.6px), steady step = 28dp (56px)
        val overlayDensity = 2f
        controller.onPointerDown(1L, keyIndex = 10, x = 200f, y = 300f)
        val activate = controller.onPointerMove(1L, x = 240f, y = 301f, density = overlayDensity)
        assertTrue(activate.scrubbing)
        assertTrue(activate.newlyActivated)
        assertTrue(controller.isScrubbingKey(10))
        assertEquals(listOf(CursorDirection.RIGHT), emitted)

        // Generous single-char nudge (+60dp total = 320px, +40dp past activation < 44.8dp buffer) -> still strictly 1 char
        val stillOne = controller.onPointerMove(1L, x = 320f, y = 301f, density = overlayDensity)
        assertTrue(stillOne.scrubbing)
        assertFalse(stillOne.newlyActivated)
        assertEquals(listOf(CursorDirection.RIGHT), emitted)

        // Intentional continuation past 2nd-step buffer (+66dp total = 332px -> +92px past anchor 240 >= 89.6px) -> 2 chars
        controller.onPointerMove(1L, x = 332f, y = 301f, density = overlayDensity)
        assertEquals(listOf(CursorDirection.RIGHT, CursorDirection.RIGHT), emitted)

        // Subsequent steps follow steady 28dp (56px) cadence (anchor=329.6 -> +56 = 385.6) -> 3rd char
        controller.onPointerMove(1L, x = 388f, y = 301f, density = overlayDensity)
        assertEquals(listOf(CursorDirection.RIGHT, CursorDirection.RIGHT, CursorDirection.RIGHT), emitted)
        assertTrue(controller.onPointerUp(1L, x = 388f, y = 301f, density = overlayDensity))
        assertFalse(controller.isScrubbingKey(10))

        // Pocket Duo ShellDeck Display 2 normalized density (~2.526f): 140px (~55dp) left nudge -> strictly 1 LEFT char (no 2-step overshoot!)
        emitted.clear()
        val shellDeckDensity = 960f / 380f
        controller.onPointerDown(2L, keyIndex = 10, x = 400f, y = 300f)
        controller.onPointerMove(2L, x = 348f, y = 300f, density = shellDeckDensity)
        controller.onPointerMove(2L, x = 260f, y = 300f, density = shellDeckDensity)
        assertEquals(listOf(CursorDirection.LEFT), emitted)
        assertTrue(controller.onPointerUp(2L, x = 260f, y = 300f, density = shellDeckDensity))
    }

    @Test
    fun directionReversalAppliesHysteresisFromTurningPointAndRearmsSingleStepBuffer() {
        val emitted = mutableListOf<CursorDirection>()
        val controller = SpacebarScrubController { emitted += it }
        val density = 2f
        // stepPx = 56px (28dp), secondStepPx = 89.6px (44.8dp), reversalPx = 75.6px (37.8dp)

        controller.onPointerDown(1L, keyIndex = 10, x = 200f, y = 300f)
        // Activate RIGHT at x = 240 (anchor = 240, peak = 240, stepsInDir = 1)
        controller.onPointerMove(1L, x = 240f, y = 300f, density = density)
        assertEquals(listOf(CursorDirection.RIGHT), emitted)

        // Thumb wobble LEFT by 35dp (70px -> x = 170) is below 37.8dp reversal hysteresis -> 0 spurious LEFT steps
        controller.onPointerMove(1L, x = 170f, y = 300f, density = density)
        assertEquals(listOf(CursorDirection.RIGHT), emitted)

        // Resuming RIGHT crosses anchor + 89.6 = 329.6 -> emits 2nd RIGHT step (anchor = 329.6, peak = 329.6, stepsInDir = 2)
        controller.onPointerMove(1L, x = 330f, y = 300f, density = density)
        assertEquals(listOf(CursorDirection.RIGHT, CursorDirection.RIGHT), emitted)

        // Drift almost a steady step further RIGHT (to x = 380, anchor stays 329.6, peak advances to 380)
        controller.onPointerMove(1L, x = 380f, y = 300f, density = density)
        assertEquals(listOf(CursorDirection.RIGHT, CursorDirection.RIGHT), emitted)

        // Reverse LEFT by 35dp from peak (70px -> x = 310 < 75.6px) -> absorbed by reversal hysteresis
        controller.onPointerMove(1L, x = 310f, y = 300f, density = density)
        assertEquals(listOf(CursorDirection.RIGHT, CursorDirection.RIGHT), emitted)

        // Reverse LEFT by 38dp from peak (76px -> x = 304 >= 75.6px) -> cleanly emits LEFT & re-arms 1-step buffer!
        // New anchor = 380 - 75.6 = 304.4, peak = 304, stepsInDir = 1
        controller.onPointerMove(1L, x = 304f, y = 300f, density = density)
        assertEquals(listOf(CursorDirection.RIGHT, CursorDirection.RIGHT, CursorDirection.LEFT), emitted)

        // Moving LEFT another 35dp (70px -> x = 234) stays inside 44.8dp buffer -> strictly 1 LEFT step
        controller.onPointerMove(1L, x = 234f, y = 300f, density = density)
        assertEquals(listOf(CursorDirection.RIGHT, CursorDirection.RIGHT, CursorDirection.LEFT), emitted)

        // Continuing LEFT past 89.6px buffer (304.4 - 89.6 = 214.8) -> emits 2nd LEFT step
        controller.onPointerMove(1L, x = 214f, y = 300f, density = density)
        assertEquals(
            listOf(CursorDirection.RIGHT, CursorDirection.RIGHT, CursorDirection.LEFT, CursorDirection.LEFT),
            emitted
        )

        // Reverse back RIGHT from left turning point (drift to 200 -> peak = 200, then +76px -> 276 >= 75.6px)
        controller.onPointerMove(1L, x = 200f, y = 300f, density = density)
        controller.onPointerMove(1L, x = 270f, y = 300f, density = density)
        assertEquals(4, emitted.size)
        controller.onPointerMove(1L, x = 276f, y = 300f, density = density)
        assertEquals(CursorDirection.RIGHT, emitted.last())
        assertEquals(5, emitted.size)
        assertTrue(controller.onPointerUp(1L, x = 276f, y = 300f, density = density))
    }

    @Test
    fun liftAfterScrubbingNeverEmitsOvershootStepsAndQuickFlickEmitsSingleStep() {
        val emitted = mutableListOf<CursorDirection>()
        val controller = SpacebarScrubController { emitted += it }
        val density = 2f

        // 1) Forward roll on lift after active scrub must NOT fire an extra step
        controller.onPointerDown(1L, keyIndex = 10, x = 200f, y = 300f)
        controller.onPointerMove(1L, x = 240f, y = 300f, density = density)
        controller.onPointerMove(1L, x = 320f, y = 300f, density = density) // +40dp past anchor, near 44.8dp boundary
        assertEquals(listOf(CursorDirection.RIGHT), emitted)
        // Thumb rolls +15dp further right on ACTION_UP (crosses 44.8dp boundary) -> 0 extra steps, Space suppressed
        assertTrue(controller.onPointerUp(1L, x = 350f, y = 300f, density = density))
        assertEquals(listOf(CursorDirection.RIGHT), emitted)
        assertFalse(controller.isScrubbingKey(10))

        // 2) Backward roll on lift after active scrub must NOT fire a spurious reversal step
        emitted.clear()
        controller.onPointerDown(2L, keyIndex = 10, x = 200f, y = 300f)
        controller.onPointerMove(2L, x = 240f, y = 300f, density = density)
        assertEquals(listOf(CursorDirection.RIGHT), emitted)
        assertTrue(controller.onPointerUp(2L, x = 140f, y = 300f, density = density))
        assertEquals(listOf(CursorDirection.RIGHT), emitted)

        // 3) Single-frame quick horizontal flick (no MOVE crossed slop) emits strictly 1 step and suppresses Space
        emitted.clear()
        controller.onPointerDown(3L, keyIndex = 10, x = 200f, y = 300f)
        assertTrue(controller.onPointerUp(3L, x = 248f, y = 300f, density = density))
        assertEquals(listOf(CursorDirection.RIGHT), emitted)
    }

    @Test
    fun t9SpaceVerticalZeroFlickBlocksScrubWhenNotAllowedAndNumpadSquareSpaceIsExcluded() {
        val emitted = mutableListOf<CursorDirection>()
        val controller = SpacebarScrubController { emitted += it }
        val density = 2f

        val qwertySpace = BuiltInLayouts.qwerty(englishMode = true)
            .rows
            .last()
            .keys
            .first { it.action == KeyAction.Space }
        val t9Space = BuiltInLayouts.t9(isComposing = false).rows.last().keys.first { it.action == KeyAction.Space }
        val numSpace = BuiltInLayouts.numberPad().rows[1].keys.first { it.id == "num_space" }
        assertTrue(isHorizontalSpacebarKey(qwertySpace))
        assertTrue(isHorizontalSpacebarKey(t9Space))
        assertFalse(isHorizontalSpacebarKey(numSpace))

        // Vertical dominant drag (even with absDx >= 20dp) does not activate horizontal scrub
        controller.onPointerDown(1L, keyIndex = 5, x = 200f, y = 300f)
        val vertMove = controller.onPointerMove(1L, x = 244f, y = 240f, density = density, allowActivation = true)
        assertFalse(vertMove.scrubbing)

        // Even with large dx, allowActivation=false (T9 vertical "0" flick armed) keeps scrub disabled
        val blockedMove = controller.onPointerMove(1L, x = 320f, y = 240f, density = density, allowActivation = false)
        assertFalse(blockedMove.scrubbing)
        assertFalse(
            controller.onPointerUp(1L, x = 320f, y = 240f, density = density, allowActivation = false)
        )
        assertTrue(emitted.isEmpty())

        // Cancel and cancelAll clear state cleanly
        controller.onPointerDown(2L, keyIndex = 5, x = 200f, y = 300f)
        controller.onPointerMove(2L, x = 244f, y = 300f, density = density, allowActivation = true)
        assertTrue(controller.isScrubbingKey(5))
        assertTrue(controller.onPointerCancel(2L))
        assertFalse(controller.isScrubbingKey(5))

        controller.onPointerDown(3L, keyIndex = 5, x = 200f, y = 300f)
        controller.onPointerMove(3L, x = 244f, y = 300f, density = density, allowActivation = true)
        assertTrue(controller.cancelAll())
        assertFalse(controller.isScrubbingKey(5))
    }

    @Test
    fun singleMoveCapAndLargeReverseJumpRemainBoundedAndConsistent() {
        val emitted = mutableListOf<CursorDirection>()
        val controller = SpacebarScrubController { emitted += it }
        val density = 2f

        // Activate RIGHT at 240, then jump +600dp (+1200px) in one frame -> capped at SPACEBAR_SCRUB_MAX_STEPS_PER_MOVE
        controller.onPointerDown(1L, keyIndex = 10, x = 200f, y = 300f)
        controller.onPointerMove(1L, x = 240f, y = 300f, density = density)
        emitted.clear()

        controller.onPointerMove(1L, x = 1440f, y = 300f, density = density)
        assertEquals(SPACEBAR_SCRUB_MAX_STEPS_PER_MOVE, emitted.size)
        assertTrue(emitted.all { it == CursorDirection.RIGHT })

        // Single-frame large reverse jump from settled state emits reversal + follow-up steps cleanly
        emitted.clear()
        controller.onPointerDown(2L, keyIndex = 10, x = 400f, y = 300f)
        controller.onPointerMove(2L, x = 440f, y = 300f, density = density) // activate RIGHT (anchor=440, peak=440)
        emitted.clear()

        // Jump -170px left to x = 270 -> consumes 75.6px reversal (LEFT #1, anchor=364.4) + 89.6px buffer (LEFT #2, anchor=274.8)
        controller.onPointerMove(2L, x = 270f, y = 300f, density = density)
        assertEquals(listOf(CursorDirection.LEFT, CursorDirection.LEFT), emitted)
        assertTrue(controller.onPointerUp(2L, x = 270f, y = 300f, density = density))
    }
}
