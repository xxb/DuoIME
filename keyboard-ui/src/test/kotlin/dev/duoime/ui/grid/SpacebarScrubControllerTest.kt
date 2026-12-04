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
    fun tapFallsThroughToSpaceWhileHorizontalScrubEmitsLeftRightAndSuppressesSpace() {
        val emitted = mutableListOf<CursorDirection>()
        val controller = SpacebarScrubController { emitted += it }
        val density = 2f

        // Small jitter below 14dp slop -> not scrubbing, release falls through to KeyAction.Space
        controller.onPointerDown(1L, keyIndex = 10, x = 200f, y = 300f)
        val jitter = controller.onPointerMove(1L, x = 212f, y = 301f, density = density, allowActivation = true)
        assertFalse(jitter.scrubbing)
        assertFalse(jitter.newlyActivated)
        assertFalse(controller.onPointerUp(1L, x = 214f, y = 301f, density = density))
        assertTrue(emitted.isEmpty())

        // Horizontal slide past 14dp activates scrub -> emits 1 RIGHT step, then incremental steps & instant reversal
        controller.onPointerDown(2L, keyIndex = 10, x = 200f, y = 300f)
        val firstMove = controller.onPointerMove(2L, x = 232f, y = 302f, density = density, allowActivation = true)
        assertTrue(firstMove.scrubbing)
        assertTrue(firstMove.newlyActivated)
        assertTrue(controller.isScrubbingKey(10))
        assertEquals(listOf(CursorDirection.RIGHT), emitted)

        // Move +25dp (at 12dp/step -> 2 more RIGHT steps)
        controller.onPointerMove(2L, x = 282f, y = 302f, density = density, allowActivation = true)
        assertEquals(listOf(CursorDirection.RIGHT, CursorDirection.RIGHT, CursorDirection.RIGHT), emitted)

        // Reverse immediately left without crossing origin (-13dp from anchor ~280)
        controller.onPointerMove(2L, x = 250f, y = 302f, density = density, allowActivation = true)
        assertEquals(CursorDirection.LEFT, emitted.last())

        // Lift returns true so KeyAction.Space is suppressed
        assertTrue(controller.onPointerUp(2L, x = 250f, y = 302f, density = density))
        assertFalse(controller.isScrubbingKey(10))
    }

    @Test
    fun t9SpaceVerticalZeroFlickBlocksScrubWhenNotAllowedAndNumpadSquareSpaceIsExcluded() {
        val emitted = mutableListOf<CursorDirection>()
        val controller = SpacebarScrubController { emitted += it }
        val density = 2f

        val t9Space = BuiltInLayouts.t9(isComposing = false).rows.last().keys.first { it.action == KeyAction.Space }
        val numSpace = BuiltInLayouts.numberPad().rows[1].keys.first { it.id == "num_space" }
        assertTrue(isHorizontalSpacebarKey(t9Space))
        assertFalse(isHorizontalSpacebarKey(numSpace))

        // Vertical dominant drag does not activate horizontal scrub
        controller.onPointerDown(1L, keyIndex = 5, x = 200f, y = 300f)
        val vertMove = controller.onPointerMove(1L, x = 210f, y = 240f, density = density, allowActivation = true)
        assertFalse(vertMove.scrubbing)

        // Even with large dx, allowActivation=false (vertical flick armed) keeps scrub disabled
        val blockedMove = controller.onPointerMove(1L, x = 260f, y = 240f, density = density, allowActivation = false)
        assertFalse(blockedMove.scrubbing)
        assertFalse(
            controller.onPointerUp(1L, x = 260f, y = 240f, density = density, allowActivation = false)
        )
        assertTrue(emitted.isEmpty())

        // Cancel clears state cleanly
        controller.onPointerDown(2L, keyIndex = 5, x = 200f, y = 300f)
        controller.onPointerMove(2L, x = 240f, y = 300f, density = density, allowActivation = true)
        assertTrue(controller.isScrubbingKey(5))
        assertTrue(controller.onPointerCancel(2L))
        assertFalse(controller.isScrubbingKey(5))
    }
}
