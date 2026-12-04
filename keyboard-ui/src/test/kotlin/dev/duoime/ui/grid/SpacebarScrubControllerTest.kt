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
    fun lightHorizontalThumbNudgesStepPredictablyByOneToTwoCharacters() {
        val emitted = mutableListOf<CursorDirection>()
        val controller = SpacebarScrubController { emitted += it }

        // Pocket Duo standalone Display 2 Overlay / Display 0 Inline (PhysicalDisplayMetrics density = 2.0f)
        // Activation slop = 18dp (36px), step = 26dp (52px)
        val overlayDensity = 2f
        controller.onPointerDown(1L, keyIndex = 10, x = 200f, y = 300f)
        val activate = controller.onPointerMove(1L, x = 236f, y = 301f, density = overlayDensity)
        assertTrue(activate.scrubbing)
        assertTrue(activate.newlyActivated)
        assertTrue(controller.isScrubbingKey(10))
        assertEquals(listOf(CursorDirection.RIGHT), emitted)

        // Light ~6mm nudge (+40dp total = 280px, +22dp past activation) -> still strictly 1 char
        val stillOne = controller.onPointerMove(1L, x = 280f, y = 301f, density = overlayDensity)
        assertTrue(stillOne.scrubbing)
        assertFalse(stillOne.newlyActivated)
        assertEquals(listOf(CursorDirection.RIGHT), emitted)

        // Light ~10mm nudge (+62dp total = 324px, +44dp past activation -> crosses 1*26dp, stays below 2*26dp) -> 2 chars
        controller.onPointerMove(1L, x = 324f, y = 301f, density = overlayDensity)
        assertEquals(listOf(CursorDirection.RIGHT, CursorDirection.RIGHT), emitted)

        // Continuing past 2nd step (+70dp total = 340px) -> 3rd char
        controller.onPointerMove(1L, x = 340f, y = 301f, density = overlayDensity)
        assertEquals(listOf(CursorDirection.RIGHT, CursorDirection.RIGHT, CursorDirection.RIGHT), emitted)
        assertTrue(controller.onPointerUp(1L, x = 340f, y = 301f, density = overlayDensity))
        assertFalse(controller.isScrubbingKey(10))

        // Pocket Duo ShellDeck Display 2 normalized density (~2.526f): 140px (~55dp) left nudge -> strictly 2 LEFT chars
        emitted.clear()
        val shellDeckDensity = 960f / 380f
        controller.onPointerDown(2L, keyIndex = 10, x = 400f, y = 300f)
        controller.onPointerMove(2L, x = 354f, y = 300f, density = shellDeckDensity)
        controller.onPointerMove(2L, x = 260f, y = 300f, density = shellDeckDensity)
        assertEquals(listOf(CursorDirection.LEFT, CursorDirection.LEFT), emitted)
        assertTrue(controller.onPointerUp(2L, x = 260f, y = 300f, density = shellDeckDensity))
    }

    @Test
    fun directionReversalAppliesHysteresisFromTurningPointAndStepsCleanlyAfterward() {
        val emitted = mutableListOf<CursorDirection>()
        val controller = SpacebarScrubController { emitted += it }
        val density = 2f
        // stepPx = 52px (26dp), reversalPx = 65px (32.5dp)

        controller.onPointerDown(1L, keyIndex = 10, x = 200f, y = 300f)
        // Activate RIGHT at x = 236 (anchor = 236, peak = 236)
        controller.onPointerMove(1L, x = 236f, y = 300f, density = density)
        assertEquals(listOf(CursorDirection.RIGHT), emitted)

        // Thumb wobble LEFT by 26dp (52px -> x = 184) is below 32.5dp reversal hysteresis -> 0 spurious LEFT steps
        controller.onPointerMove(1L, x = 184f, y = 300f, density = density)
        assertEquals(listOf(CursorDirection.RIGHT), emitted)

        // Resuming RIGHT crosses anchor + 52 = 288 -> emits 2nd RIGHT step (anchor = 288, peak = 288)
        controller.onPointerMove(1L, x = 288f, y = 300f, density = density)
        assertEquals(listOf(CursorDirection.RIGHT, CursorDirection.RIGHT), emitted)

        // Drift almost a full step further RIGHT (+24dp = 48px -> x = 336, anchor stays 288, peak advances to 336)
        controller.onPointerMove(1L, x = 336f, y = 300f, density = density)
        assertEquals(listOf(CursorDirection.RIGHT, CursorDirection.RIGHT), emitted)

        // Reverse LEFT by 30dp from peak (60px -> x = 276 < 65px) -> absorbed by reversal hysteresis
        controller.onPointerMove(1L, x = 276f, y = 300f, density = density)
        assertEquals(listOf(CursorDirection.RIGHT, CursorDirection.RIGHT), emitted)

        // Reverse LEFT by 33dp from peak (66px -> x = 270 >= 65px) -> cleanly emits LEFT without crossing origin
        // New anchor = 336 - 65 = 271, peak = 270
        controller.onPointerMove(1L, x = 270f, y = 300f, density = density)
        assertEquals(listOf(CursorDirection.RIGHT, CursorDirection.RIGHT, CursorDirection.LEFT), emitted)

        // Continuing LEFT by another 26dp from new anchor (271 - 52 = 219) -> emits 2nd LEFT step at normal cadence
        controller.onPointerMove(1L, x = 219f, y = 300f, density = density)
        assertEquals(
            listOf(CursorDirection.RIGHT, CursorDirection.RIGHT, CursorDirection.LEFT, CursorDirection.LEFT),
            emitted
        )

        // Reverse back RIGHT from left turning point (drift to 190 -> peak = 190, then +66px -> 256 >= 65px)
        controller.onPointerMove(1L, x = 190f, y = 300f, density = density)
        controller.onPointerMove(1L, x = 250f, y = 300f, density = density)
        assertEquals(4, emitted.size)
        controller.onPointerMove(1L, x = 256f, y = 300f, density = density)
        assertEquals(CursorDirection.RIGHT, emitted.last())
        assertEquals(5, emitted.size)
        assertTrue(controller.onPointerUp(1L, x = 256f, y = 300f, density = density))
    }

    @Test
    fun liftAfterScrubbingNeverEmitsOvershootStepsAndQuickFlickEmitsSingleStep() {
        val emitted = mutableListOf<CursorDirection>()
        val controller = SpacebarScrubController { emitted += it }
        val density = 2f

        // 1) Forward roll on lift after active scrub must NOT fire an extra step
        controller.onPointerDown(1L, keyIndex = 10, x = 200f, y = 300f)
        controller.onPointerMove(1L, x = 236f, y = 300f, density = density)
        controller.onPointerMove(1L, x = 282f, y = 300f, density = density) // +23dp past anchor, near boundary
        assertEquals(listOf(CursorDirection.RIGHT), emitted)
        // Thumb rolls +15dp further right on ACTION_UP (crosses 26dp boundary) -> 0 extra steps, Space suppressed
        assertTrue(controller.onPointerUp(1L, x = 312f, y = 300f, density = density))
        assertEquals(listOf(CursorDirection.RIGHT), emitted)
        assertFalse(controller.isScrubbingKey(10))

        // 2) Backward roll on lift after active scrub must NOT fire a spurious reversal step
        emitted.clear()
        controller.onPointerDown(2L, keyIndex = 10, x = 200f, y = 300f)
        controller.onPointerMove(2L, x = 236f, y = 300f, density = density)
        assertEquals(listOf(CursorDirection.RIGHT), emitted)
        assertTrue(controller.onPointerUp(2L, x = 150f, y = 300f, density = density))
        assertEquals(listOf(CursorDirection.RIGHT), emitted)

        // 3) Single-frame quick horizontal flick (no MOVE crossed slop) emits strictly 1 step and suppresses Space
        emitted.clear()
        controller.onPointerDown(3L, keyIndex = 10, x = 200f, y = 300f)
        assertTrue(controller.onPointerUp(3L, x = 244f, y = 300f, density = density))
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

        // Vertical dominant drag (even with absDx >= 18dp) does not activate horizontal scrub
        controller.onPointerDown(1L, keyIndex = 5, x = 200f, y = 300f)
        val vertMove = controller.onPointerMove(1L, x = 240f, y = 240f, density = density, allowActivation = true)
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
        controller.onPointerMove(2L, x = 240f, y = 300f, density = density, allowActivation = true)
        assertTrue(controller.isScrubbingKey(5))
        assertTrue(controller.onPointerCancel(2L))
        assertFalse(controller.isScrubbingKey(5))

        controller.onPointerDown(3L, keyIndex = 5, x = 200f, y = 300f)
        controller.onPointerMove(3L, x = 240f, y = 300f, density = density, allowActivation = true)
        assertTrue(controller.cancelAll())
        assertFalse(controller.isScrubbingKey(5))
    }

    @Test
    fun singleMoveCapAndLargeReverseJumpRemainBoundedAndConsistent() {
        val emitted = mutableListOf<CursorDirection>()
        val controller = SpacebarScrubController { emitted += it }
        val density = 2f

        // Activate RIGHT at 236, then jump +600dp (+1200px) in one frame -> capped at SPACEBAR_SCRUB_MAX_STEPS_PER_MOVE
        controller.onPointerDown(1L, keyIndex = 10, x = 200f, y = 300f)
        controller.onPointerMove(1L, x = 236f, y = 300f, density = density)
        emitted.clear()

        controller.onPointerMove(1L, x = 1436f, y = 300f, density = density)
        assertEquals(SPACEBAR_SCRUB_MAX_STEPS_PER_MOVE, emitted.size)
        assertTrue(emitted.all { it == CursorDirection.RIGHT })

        // Single-frame large reverse jump from settled state emits reversal + follow-up steps cleanly
        emitted.clear()
        controller.onPointerDown(2L, keyIndex = 10, x = 400f, y = 300f)
        controller.onPointerMove(2L, x = 436f, y = 300f, density = density) // activate RIGHT (anchor=436, peak=436)
        emitted.clear()

        // Jump -140px left to x = 296 -> consumes 65px reversal (LEFT #1, anchor=371) + 52px step (LEFT #2, anchor=319)
        controller.onPointerMove(2L, x = 296f, y = 300f, density = density)
        assertEquals(listOf(CursorDirection.LEFT, CursorDirection.LEFT), emitted)
        assertTrue(controller.onPointerUp(2L, x = 296f, y = 300f, density = density))
    }
}
