// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import dev.duoime.core.layout.BuiltInLayouts
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class KeyGridFlickMotionTest {

    private fun qwertyHitMap(includeNumberRow: Boolean = false, englishMode: Boolean = false): KeyGridHitMap =
        KeyGridGeometry.computeHitMap(
            layout = BuiltInLayouts.qwerty(
                includeNumberRow = includeNumberRow,
                englishMode = englishMode
            ),
            widthPx = 1000f,
            heightPx = 400f,
            horizontalGapPx = 8f,
            verticalGapPx = 8f
        )

    private fun centerOf(hitMap: KeyGridHitMap, idx: Int): Pair<Float, Float> =
        ((hitMap.left(idx) + hitMap.right(idx)) * 0.5f) to ((hitMap.top(idx) + hitMap.bottom(idx)) * 0.5f)

    @Test
    fun continuousProgressStaysZeroInDeadzoneAndInterpolatesSmoothlyToArmedHysteresis() {
        val density = 2f
        val keyHeightPx = 92f
        val thresholdPx = KeyGridFlickController.computeFlickThresholdPx(keyHeightPx, density)
        val deadzonePx = resolveFlickDeadzonePx(keyHeightPx, density)

        val (dirZero, progZero) = computeContinuousFlickProgress(
            dy = -deadzonePx * 0.8f,
            absDx = 0f,
            keyHeightPx = keyHeightPx,
            density = density,
            currentlyArmedDir = KeyFlickDirection.NONE,
            thresholdPx = thresholdPx
        )
        assertEquals(KeyFlickDirection.NONE, dirZero)
        assertEquals(0f, progZero, 0.001f)

        val midDy = -(deadzonePx + (thresholdPx - deadzonePx) * 0.5f)
        val (dirMid, progMid) = computeContinuousFlickProgress(
            dy = midDy,
            absDx = 0f,
            keyHeightPx = keyHeightPx,
            density = density,
            currentlyArmedDir = KeyFlickDirection.NONE,
            thresholdPx = thresholdPx
        )
        assertEquals(KeyFlickDirection.NONE, dirMid)
        assertEquals(0.5f, progMid, 0.02f)

        val (dirDownMid, progDownMid) = computeContinuousFlickProgress(
            dy = -midDy,
            absDx = 0f,
            keyHeightPx = keyHeightPx,
            density = density,
            currentlyArmedDir = KeyFlickDirection.NONE,
            thresholdPx = thresholdPx
        )
        assertEquals(KeyFlickDirection.NONE, dirDownMid)
        assertEquals(-0.5f, progDownMid, 0.02f)

        val (dirArmed, progArmed) = computeContinuousFlickProgress(
            dy = -thresholdPx * 1.05f,
            absDx = 0f,
            keyHeightPx = keyHeightPx,
            density = density,
            currentlyArmedDir = KeyFlickDirection.NONE,
            thresholdPx = thresholdPx
        )
        assertEquals(KeyFlickDirection.UP, dirArmed)
        assertEquals(1f, progArmed, 0.001f)

        // Hysteresis keeps armed UP locked at 1f inside [0.7x, 1.0x)
        val (dirHold, progHold) = computeContinuousFlickProgress(
            dy = -thresholdPx * 0.8f,
            absDx = 0f,
            keyHeightPx = keyHeightPx,
            density = density,
            currentlyArmedDir = KeyFlickDirection.UP,
            thresholdPx = thresholdPx
        )
        assertEquals(KeyFlickDirection.UP, dirHold)
        assertEquals(1f, progHold, 0.001f)
    }

    @Test
    fun deadDirectionEmitsZeroMotionWhileEnabledUpDownProduceContinuousSamples() {
        val hitMap = qwertyHitMap(includeNumberRow = true, englishMode = true)
        val controller = KeyGridFlickController()
        val ctx = KeyFlickContext(hitMap = hitMap, density = 2f, reverseFlickDirection = false)

        // digit_1 has secondary '!' (UP) and NO tertiary (DOWN)
        val digit1Idx = hitMap.keys.indexOfFirst { it.id == "digit_1" }
        val (d1x, d1y) = centerOf(hitMap, digit1Idx)
        val keyHeight = hitMap.bottom(digit1Idx) - hitMap.top(digit1Idx)
        val threshold = KeyGridFlickController.computeFlickThresholdPx(keyHeight, 2f)

        controller.onPointerDown(1L, digit1Idx, d1x, d1y)
        val deadDown = controller.onPointerMove(1L, d1x, d1y + threshold * 0.7f, ctx)
        assertFalse(deadDown.visualChanged)
        assertNull(controller.motionForKey(digit1Idx))
        assertNull(controller.activePreviewPopup())

        val partialUp = controller.onPointerMove(1L, d1x, d1y - threshold * 0.75f, ctx)
        assertTrue(partialUp.visualChanged)
        val upMotion = controller.motionForKey(digit1Idx)
        assertNotNull(upMotion)
        assertEquals(KeyPopupVariant.SECONDARY, upMotion!!.variant)
        assertTrue(upMotion.signedProgress > 0.4f && upMotion.signedProgress < 1f)
        val preview = controller.activePreviewPopup()
        assertNotNull(preview)
        assertEquals("!", preview!!.label)
        assertTrue(preview.absProgress >= FLICK_POPUP_MIN_PROGRESS)

        // Reversing maps UP drag -> TERTIARY motion on 'q'
        val qIdx = hitMap.keys.indexOfFirst { it.id == "key_q" }
        val (qx, qy) = centerOf(hitMap, qIdx)
        val revCtx = ctx.copy(reverseFlickDirection = true)
        controller.onPointerDown(2L, qIdx, qx, qy)
        controller.onPointerMove(2L, qx, qy - threshold * 0.75f, revCtx)
        val revMotion = controller.motionForKey(qIdx)
        assertNotNull(revMotion)
        assertEquals(KeyPopupVariant.TERTIARY, revMotion!!.variant)
        assertTrue(revMotion.signedProgress > 0.4f)
        assertEquals(KeyFlickUpOutcome.PrimaryOrHold(qIdx), controller.onPointerUp(2L))
    }

    @Test
    fun labelMotionAndSpringReturnAnimateWithinBoundsAndSettleCleanly() = runTest {
        val motion = computeFlickLabelMotion(
            variant = KeyPopupVariant.SECONDARY,
            absProgress = 1f,
            keyTop = 100f,
            keyHeight = 96f,
            primaryTop = 140f,
            primaryHeight = 32f,
            secondaryTop = 110f,
            secondaryHeight = 14f,
            density = 2f
        )
        assertEquals(0.70f, motion.primaryScale, 0.01f)
        assertEquals(0.15f, motion.primaryAlpha, 0.01f)
        assertEquals(1.08f, motion.incomingScale, 0.01f)
        assertEquals(1f, motion.incomingAlpha, 0.01f)

        var visualTicks = 0
        var virtualTimeNs = 0L
        val animator = KeycapFlickSpringAnimator(
            scope = this,
            onVisualChanged = { visualTicks++ },
            durationMs = 110L,
            clockNanos = {
                virtualTimeNs += 16_000_000L
                virtualTimeNs
            }
        )
        animator.startReturn(keyIndex = 3, variant = KeyPopupVariant.SECONDARY, startSignedProgress = 0.85f)
        assertTrue(animator.hasActiveAnimations)
        assertEquals(0.85f, animator.motionFor(3)!!.signedProgress, 0.01f)

        advanceTimeBy(160L)
        runCurrent()
        assertFalse(animator.hasActiveAnimations)
        assertNull(animator.motionFor(3))
        assertTrue(visualTicks >= 2)
    }
}
