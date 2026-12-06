// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import dev.duoime.core.layout.BuiltInLayouts
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class KeyGridFlickTest {

    private fun qwertyHitMap(
        includeNumberRow: Boolean = false,
        shifted: Boolean = false,
        englishMode: Boolean = false,
        variant: ChineseVariant = ChineseVariant.SIMPLIFIED
    ): KeyGridHitMap = KeyGridGeometry.computeHitMap(
        layout = BuiltInLayouts.qwerty(
            includeNumberRow = includeNumberRow,
            shifted = shifted,
            englishMode = englishMode,
            variant = variant
        ),
        widthPx = 1000f,
        heightPx = 400f,
        horizontalGapPx = 8f,
        verticalGapPx = 8f
    )

    private fun centerOf(hitMap: KeyGridHitMap, idx: Int): Pair<Float, Float> =
        ((hitMap.left(idx) + hitMap.right(idx)) * 0.5f) to ((hitMap.top(idx) + hitMap.bottom(idx)) * 0.5f)

    @Test
    fun bidirectionalUpAndDownFlickEmitsSecondaryAndTertiaryAndRespectsReverseToggle() {
        val hitMap = qwertyHitMap(includeNumberRow = false, shifted = false, englishMode = false)
        val qIdx = hitMap.keys.indexOfFirst { it.id == "key_q" }
        val (qx, qy) = centerOf(hitMap, qIdx)
        val controller = KeyGridFlickController()
        val normalCtx = KeyFlickContext(hitMap = hitMap, density = 2f, reverseFlickDirection = false)
        val upperQEngineAction = KeyAction.Engine(KeyCodes.keysymForChar('Q'))

        // Default orientation: flick UP -> secondary ("1")
        controller.onPointerDown(1L, qIdx, qx, qy)
        val upRes = controller.onPointerMove(1L, qx + 4f, qy - 50f, normalCtx)
        assertTrue(upRes.cancelHold)
        assertFalse(upRes.newlyAborted)
        assertTrue(upRes.visualChanged)
        assertEquals(KeyFlickDirection.UP, controller.armedDirectionFor(1L))
        assertEquals(KeyFlickPopupState(qIdx, KeyPopupVariant.SECONDARY, "1"), controller.activePopup)
        assertEquals(KeyFlickUpOutcome.Armed(qIdx, KeyAction.Text("1")), controller.onPointerUp(1L))
        assertNull(controller.activePopup)

        // Default orientation: flick DOWN -> tertiary ("Q", Engine keysym in Chinese mode)
        controller.onPointerDown(2L, qIdx, qx, qy)
        val downRes = controller.onPointerMove(2L, qx - 3f, qy + 50f, normalCtx)
        assertTrue(downRes.cancelHold)
        assertEquals(KeyFlickDirection.DOWN, controller.armedDirectionFor(2L))
        assertEquals(KeyFlickPopupState(qIdx, KeyPopupVariant.TERTIARY, "Q"), controller.activePopup)
        assertEquals(KeyFlickUpOutcome.Armed(qIdx, upperQEngineAction), controller.onPointerUp(2L))
        assertNull(controller.activePopup)

        // Reversed orientation: flick DOWN -> secondary ("1"), flick UP -> tertiary ("Q")
        val reversedCtx = normalCtx.copy(reverseFlickDirection = true)
        controller.onPointerDown(3L, qIdx, qx, qy)
        controller.onPointerMove(3L, qx, qy + 50f, reversedCtx)
        assertEquals(KeyFlickPopupState(qIdx, KeyPopupVariant.SECONDARY, "1"), controller.activePopup)
        assertEquals(KeyFlickUpOutcome.Armed(qIdx, KeyAction.Text("1")), controller.onPointerUp(3L))

        controller.onPointerDown(4L, qIdx, qx, qy)
        controller.onPointerMove(4L, qx, qy - 50f, reversedCtx)
        assertEquals(KeyFlickPopupState(qIdx, KeyPopupVariant.TERTIARY, "Q"), controller.activePopup)
        assertEquals(KeyFlickUpOutcome.Armed(qIdx, upperQEngineAction), controller.onPointerUp(4L))

        // English mode routes tertiary directly via KeyAction.Text
        val enMap = qwertyHitMap(englishMode = true)
        val enQIdx = enMap.keys.indexOfFirst { it.id == "key_q" }
        val (eqx, eqy) = centerOf(enMap, enQIdx)
        val enCtx = KeyFlickContext(hitMap = enMap, density = 2f, reverseFlickDirection = false)
        controller.onPointerDown(5L, enQIdx, eqx, eqy)
        controller.onPointerMove(5L, eqx, eqy + 50f, enCtx)
        assertEquals(KeyFlickUpOutcome.Armed(enQIdx, KeyAction.Text("Q")), controller.onPointerUp(5L))
    }

    @Test
    fun shiftedAndNumberRowLayoutsHandleTertiaryAndUndefinedSecondaryDirectionsCleanly() {
        val shiftedMap = qwertyHitMap(includeNumberRow = true, shifted = true, englishMode = true)
        val qIdx = shiftedMap.keys.indexOfFirst { it.id == "key_q" }
        val (qx, qy) = centerOf(shiftedMap, qIdx)
        val controller = KeyGridFlickController()
        val ctx = KeyFlickContext(hitMap = shiftedMap, density = 2f, reverseFlickDirection = false)

        // With number row enabled, 'Q' has secondary symbol "`" on UP flick
        controller.onPointerDown(1L, qIdx, qx, qy)
        val upRes = controller.onPointerMove(1L, qx, qy - 50f, ctx)
        assertTrue(upRes.cancelHold)
        assertEquals(KeyFlickDirection.UP, controller.armedDirectionFor(1L))
        assertEquals(KeyFlickPopupState(qIdx, KeyPopupVariant.SECONDARY, "`"), controller.activePopup)
        assertEquals(KeyFlickUpOutcome.Armed(qIdx, KeyAction.Text("`")), controller.onPointerUp(1L))

        // Enter has no secondaryLabel -> UP flick disarms cleanly & release commits primary
        val enterIdx = shiftedMap.keys.indexOfFirst { it.id == "enter" }
        val (ex, ey) = centerOf(shiftedMap, enterIdx)
        controller.onPointerDown(10L, enterIdx, ex, ey)
        val enterUpRes = controller.onPointerMove(10L, ex, ey - 50f, ctx)
        assertTrue(enterUpRes.cancelHold)
        assertEquals(KeyFlickDirection.NONE, controller.armedDirectionFor(10L))
        assertNull(controller.activePopup)
        assertEquals(KeyFlickUpOutcome.PrimaryOrHold(enterIdx), controller.onPointerUp(10L))

        // Shifted English 'Q' flick DOWN emits lowercase tertiary "q"
        controller.onPointerDown(2L, qIdx, qx, qy)
        controller.onPointerMove(2L, qx, qy + 50f, ctx)
        assertEquals(KeyFlickPopupState(qIdx, KeyPopupVariant.TERTIARY, "q"), controller.activePopup)
        assertEquals(KeyFlickUpOutcome.Armed(qIdx, KeyAction.Text("q")), controller.onPointerUp(2L))

        // mode_sym ("符号") has secondary OpenPanel(NUMBER) on UP, no tertiary on DOWN
        val symIdx = shiftedMap.keys.indexOfFirst { it.id == "mode_sym" }
        val (sx, sy) = centerOf(shiftedMap, symIdx)
        controller.onPointerDown(3L, symIdx, sx, sy)
        controller.onPointerMove(3L, sx, sy - 50f, ctx)
        assertEquals(KeyFlickPopupState(symIdx, KeyPopupVariant.SECONDARY, "123"), controller.activePopup)
        assertEquals(
            KeyFlickUpOutcome.Armed(symIdx, KeyAction.OpenPanel(KeyboardPanel.NUMBER)),
            controller.onPointerUp(3L)
        )
    }

    @Test
    fun releasePositionEvaluatesFastFlickArmingDisarmOnReturnAndDiagonalDriftAbort() {
        val hitMap = qwertyHitMap(englishMode = true)
        val qIdx = hitMap.keys.indexOfFirst { it.id == "key_q" }
        val (qx, qy) = centerOf(hitMap, qIdx)
        val qWidth = hitMap.right(qIdx) - hitMap.left(qIdx)
        val controller = KeyGridFlickController()
        val ctx = KeyFlickContext(hitMap = hitMap, density = 2f, reverseFlickDirection = false)

        // 1) Fast flick crossing threshold only on the UP frame (no intermediate MOVE) -> arms & commits "1"
        controller.onPointerDown(1L, qIdx, qx, qy)
        val (fastMove, fastOutcome) = controller.onPointerUp(1L, qx, qy - 52f, ctx)
        assertTrue(fastMove.cancelHold)
        assertEquals(KeyFlickUpOutcome.Armed(qIdx, KeyAction.Text("1")), fastOutcome)
        assertNull(controller.activePopup)

        // 2) Armed flick returning inside threshold on the UP frame -> disarms & commits primary key
        controller.onPointerDown(2L, qIdx, qx, qy)
        controller.onPointerMove(2L, qx, qy - 52f, ctx)
        assertEquals(KeyFlickDirection.UP, controller.armedDirectionFor(2L))
        val (_, returnOutcome) = controller.onPointerUp(2L, qx, qy - 4f, ctx)
        assertEquals(KeyFlickUpOutcome.PrimaryOrHold(qIdx), returnOutcome)
        assertNull(controller.activePopup)

        // 3) Armed vertical flick drifting diagonally (absDy >= threshold but failing 1.15x vertical dominance)
        //    must disarm immediately, and dragging further sideways (> 1.25 * keyWidth) must abort cleanly!
        controller.onPointerDown(3L, qIdx, qx, qy)
        controller.onPointerMove(3L, qx, qy - 52f, ctx)
        assertEquals(KeyFlickDirection.UP, controller.armedDirectionFor(3L))
        val diagDisarm = controller.onPointerMove(3L, qx + 60f, qy - 52f, ctx)
        assertTrue("Diagonal drift past 1.15x cone must disarm", diagDisarm.visualChanged)
        assertFalse(diagDisarm.newlyAborted)
        assertEquals(KeyFlickDirection.NONE, controller.armedDirectionFor(3L))
        assertNull(controller.activePopup)

        val diagAbort = controller.onPointerMove(3L, qx + qWidth * 1.4f, qy - 52f, ctx)
        assertTrue("Continued diagonal drag past 1.25*keyWidth must abort", diagAbort.newlyAborted)
        assertTrue(diagAbort.cancelHold)
        assertEquals(KeyFlickUpOutcome.Aborted, controller.onPointerUp(3L))
    }

    @Test
    fun allowLongPressFalseBadgesDoNotFireLiteralTextOnVerticalFlick() {
        val tradMap = qwertyHitMap(variant = ChineseVariant.TRADITIONAL)
        val langIdx = tradMap.keys.indexOfFirst { it.id == "mode_lang" }
        assertEquals("繁", tradMap.keys[langIdx].secondaryLabel)
        assertFalse(tradMap.keys[langIdx].allowLongPress)
        assertNull(tradMap.keys[langIdx].resolveSecondaryAction())

        val (lx, ly) = centerOf(tradMap, langIdx)
        val controller = KeyGridFlickController()
        val tradCtx = KeyFlickContext(hitMap = tradMap, density = 2f, reverseFlickDirection = false)
        controller.onPointerDown(1L, langIdx, lx, ly)
        controller.onPointerMove(1L, lx, ly - 52f, tradCtx)
        assertEquals(KeyFlickDirection.NONE, controller.armedDirectionFor(1L))
        assertNull(controller.activePopup)
        assertEquals(KeyFlickUpOutcome.PrimaryOrHold(langIdx), controller.onPointerUp(1L))

        // Composing T9 digit key ("2" hint with allowLongPress = false) also ignores vertical flick
        val t9CompMap = KeyGridGeometry.computeHitMap(BuiltInLayouts.t9(isComposing = true), 1000f, 400f, 8f, 8f)
        val t9TwoIdx = t9CompMap.keys.indexOfFirst { it.id == "t9_2" }
        assertEquals("2", t9CompMap.keys[t9TwoIdx].secondaryLabel)
        assertFalse(t9CompMap.keys[t9TwoIdx].allowLongPress)
        val (tx, ty) = centerOf(t9CompMap, t9TwoIdx)
        val t9Ctx = KeyFlickContext(hitMap = t9CompMap, density = 2f, reverseFlickDirection = false)
        controller.onPointerDown(2L, t9TwoIdx, tx, ty)
        controller.onPointerMove(2L, tx, ty - 52f, t9Ctx)
        assertEquals(KeyFlickDirection.NONE, controller.armedDirectionFor(2L))
        assertNull(controller.activePopup)
        assertEquals(KeyFlickUpOutcome.PrimaryOrHold(t9TwoIdx), controller.onPointerUp(2L))
    }

    @Test
    fun dragBackInsideThresholdDisarmsCleanlyAndCommitsPrimaryKey() {
        val hitMap = qwertyHitMap()
        val qIdx = hitMap.keys.indexOfFirst { it.id == "key_q" }
        val (qx, qy) = centerOf(hitMap, qIdx)
        val controller = KeyGridFlickController()
        val ctx = KeyFlickContext(hitMap = hitMap, density = 2f, reverseFlickDirection = false)

        controller.onPointerDown(1L, qIdx, qx, qy)
        controller.onPointerMove(1L, qx, qy - 52f, ctx)
        assertEquals(KeyFlickDirection.UP, controller.armedDirectionFor(1L))
        assertEquals("1", controller.activePopup?.label)

        // Slide thumb back toward origin key inside threshold -> disarms popup cleanly
        val backRes = controller.onPointerMove(1L, qx, qy - 8f, ctx)
        assertTrue(backRes.visualChanged)
        assertFalse(backRes.newlyAborted)
        assertEquals(KeyFlickDirection.NONE, controller.armedDirectionFor(1L))
        assertNull(controller.activePopup)
        assertEquals(KeyFlickUpOutcome.PrimaryOrHold(qIdx), controller.onPointerUp(1L))
    }

    @Test
    fun originLockedMoveNeverRetargetsNeighborRowsAndFarSidewaysSlideAbortsAndUnhighlights() {
        val hitMap = qwertyHitMap()
        val qIdx = hitMap.keys.indexOfFirst { it.id == "key_q" }
        val aIdx = hitMap.keys.indexOfFirst { it.id == "key_a" }
        val (qx, qy) = centerOf(hitMap, qIdx)
        val (ax, ay) = centerOf(hitMap, aIdx)
        val qWidth = hitMap.right(qIdx) - hitMap.left(qIdx)

        val tracker = MultiTouchPointerTracker()
        tracker.reset(hitMap.size)
        val flicks = KeyGridFlickController()
        val ctx = KeyFlickContext(hitMap = hitMap, density = 2f, reverseFlickDirection = false)

        // 1) Press 'q' and move vertically onto neighbor row 'a' -> tracker stays locked on 'q', never hits 'a'
        assertEquals(qIdx, tracker.onPointerDown(1L, qx, qy, hitMap))
        flicks.onPointerDown(1L, qIdx, qx, qy)
        assertEquals(qIdx, tracker.onPointerMove(1L, ax, ay, hitMap))
        assertTrue(tracker.isKeyPressed(qIdx))
        assertFalse(tracker.isKeyPressed(aIdx))
        flicks.onPointerMove(1L, ax, ay, ctx)
        assertEquals(
            KeyFlickUpOutcome.Armed(qIdx, KeyAction.Engine(KeyCodes.keysymForChar('Q'))),
            flicks.onPointerUp(1L)
        )
        assertEquals(qIdx, tracker.onPointerUp(1L))

        // 2) Press 'q' and slide sideways past 1.25 * keyWidth -> aborts, clears press highlight, emits nothing
        assertEquals(qIdx, tracker.onPointerDown(2L, qx, qy, hitMap))
        flicks.onPointerDown(2L, qIdx, qx, qy)
        val abortRes = flicks.onPointerMove(2L, qx + qWidth * 1.35f, qy + 5f, ctx)
        assertTrue(abortRes.newlyAborted)
        assertTrue(abortRes.cancelHold)
        assertTrue(abortRes.visualChanged)
        assertTrue(flicks.isPointerAborted(2L))
        tracker.onPointerCancel(2L)
        assertFalse("Aborted key must immediately clear press highlight", tracker.isKeyPressed(qIdx))
        assertEquals(KeyFlickUpOutcome.Aborted, flicks.onPointerUp(2L))
    }

    @Test
    fun flickAfterLongPressCancelsHoldAndMultiTouchRolloverAndBackspaceRepeatStayIntact() = runTest {
        val hitMap = qwertyHitMap()
        val qIdx = hitMap.keys.indexOfFirst { it.id == "key_q" }
        val pIdx = hitMap.keys.indexOfFirst { it.id == "key_p" }
        val bsIdx = hitMap.keys.indexOfFirst { it.id == "backspace" }
        val (qx, qy) = centerOf(hitMap, qIdx)
        val (px, py) = centerOf(hitMap, pIdx)
        val (bx, by) = centerOf(hitMap, bsIdx)

        val repeatActions = mutableListOf<KeyAction>()
        val holds = KeyHoldController(
            scope = this,
            onRepeatAction = { repeatActions += it },
            onVisualChanged = {}
        )
        val flicks = KeyGridFlickController()
        val ctx = KeyFlickContext(hitMap = hitMap, density = 2f, reverseFlickDirection = false)

        // 1) Long-press fires secondary popup "1" at 380ms, then user flicks DOWN -> cancels hold, shows "Q"
        flicks.onPointerDown(1L, qIdx, qx, qy)
        holds.onKeyDown(1L, qIdx, hitMap.keys[qIdx])
        advanceTimeBy(390L)
        runCurrent()
        assertEquals(qIdx, holds.activePopupKeyIndex)

        val overrideRes = flicks.onPointerMove(1L, qx, qy + 52f, ctx)
        assertTrue(overrideRes.cancelHold)
        holds.cancelPointer(1L)
        assertEquals(-1, holds.activePopupKeyIndex)
        assertEquals(KeyFlickPopupState(qIdx, KeyPopupVariant.TERTIARY, "Q"), flicks.activePopup)
        assertEquals(
            KeyFlickUpOutcome.Armed(qIdx, KeyAction.Engine(KeyCodes.keysymForChar('Q'))),
            flicks.onPointerUp(1L)
        )

        // 2) Two-thumb rollover: finger 1 flicks 'q' UP ("1"), finger 2 taps 'p' concurrently
        flicks.onPointerDown(10L, qIdx, qx, qy)
        holds.onKeyDown(10L, qIdx, hitMap.keys[qIdx])
        flicks.onPointerMove(10L, qx, qy - 50f, ctx)
        holds.cancelPointer(10L)

        flicks.onPointerDown(20L, pIdx, px, py)
        holds.onKeyDown(20L, pIdx, hitMap.keys[pIdx])
        assertEquals(KeyFlickPopupState(qIdx, KeyPopupVariant.SECONDARY, "1"), flicks.activePopup)
        assertEquals(KeyFlickUpOutcome.PrimaryOrHold(pIdx), flicks.onPointerUp(20L))
        assertEquals(KeyAction.Engine(KeyCodes.keysymForChar('p')), holds.onKeyUp(20L, hitMap.keys[pIdx]))
        assertEquals(KeyFlickPopupState(qIdx, KeyPopupVariant.SECONDARY, "1"), flicks.activePopup)
        assertEquals(KeyFlickUpOutcome.Armed(qIdx, KeyAction.Text("1")), flicks.onPointerUp(10L))
        assertNull(flicks.activePopup)

        // 3) Repeatable Backspace ignores vertical flick & sideways slide so auto-repeat never aborts
        flicks.onPointerDown(30L, bsIdx, bx, by)
        holds.onKeyDown(30L, bsIdx, hitMap.keys[bsIdx])
        val bsMove = flicks.onPointerMove(30L, bx - 250f, by - 60f, ctx)
        assertFalse(bsMove.cancelHold)
        assertFalse(bsMove.newlyAborted)
        advanceTimeBy(400L + 55L * 2 + 10L)
        runCurrent()
        assertEquals(3, repeatActions.size)
        assertEquals(KeyFlickUpOutcome.PrimaryOrHold(bsIdx), flicks.onPointerUp(30L))
        assertNull(holds.onKeyUp(30L, hitMap.keys[bsIdx]))
    }

    @Test
    fun flickControllerUsesTouchDownOriginKeyAcrossMidTouchShiftAndT9LayoutFlips() {
        val shiftedMap = qwertyHitMap(includeNumberRow = false, shifted = true, englishMode = true)
        val unshiftedMap = qwertyHitMap(includeNumberRow = false, shifted = false, englishMode = true)
        val qIdx = shiftedMap.keys.indexOfFirst { it.id == "key_q" }
        val (qx, qy) = centerOf(shiftedMap, qIdx)
        val flicks = KeyGridFlickController()

        // 1) Start touch on shifted 'Q' (tertiary = lowercase 'q'), then flip layout to unshifted mid-hold
        flicks.onPointerDown(1L, qIdx, qx, qy, originKey = shiftedMap.keys[qIdx])
        val unshiftedCtx = KeyFlickContext(hitMap = unshiftedMap, density = 2f, reverseFlickDirection = false)
        flicks.onPointerMove(1L, qx, qy + 52f, unshiftedCtx)
        assertEquals(KeyPopupVariant.TERTIARY, flicks.activePopup?.variant)
        assertEquals("q", flicks.activePopup?.label)
        assertEquals(KeyFlickUpOutcome.Armed(qIdx, KeyAction.Text("q")), flicks.onPointerUp(1L))

        // 2) Start touch on idle t9_space (secondary = "0"), then flick UP after layout flips to composing
        val idleT9 = KeyGridGeometry.computeHitMap(BuiltInLayouts.t9(isComposing = false), 1000f, 400f, 8f, 8f)
        val compT9 = KeyGridGeometry.computeHitMap(BuiltInLayouts.t9(isComposing = true), 1000f, 400f, 8f, 8f)
        val spaceIdx = idleT9.keys.indexOfFirst { it.id == "t9_space" }
        val (sx, sy) = centerOf(idleT9, spaceIdx)
        flicks.onPointerDown(2L, spaceIdx, sx, sy, originKey = idleT9.keys[spaceIdx])
        val compCtx = KeyFlickContext(hitMap = compT9, density = 2f, reverseFlickDirection = false)
        flicks.onPointerMove(2L, sx, sy - 52f, compCtx)
        assertEquals(KeyPopupVariant.SECONDARY, flicks.activePopup?.variant)
        assertEquals("0", flicks.activePopup?.label)
        assertEquals(KeyFlickUpOutcome.Armed(spaceIdx, KeyAction.Text("0")), flicks.onPointerUp(2L))
    }

    @Test
    fun flickHysteresisAndArmedFeedbackFireOncePerLogicalTransitionAndSkipNoOpKeys() {
        val hitMap = qwertyHitMap(includeNumberRow = false, shifted = false, englishMode = true)
        val qIdx = hitMap.keys.indexOfFirst { it.id == "key_q" }
        val (qx, qy) = centerOf(hitMap, qIdx)
        val keyHeight = hitMap.bottom(qIdx) - hitMap.top(qIdx)
        val thresholdPx = KeyGridFlickController.computeFlickThresholdPx(keyHeight, density = 2f)
        val controller = KeyGridFlickController()
        val ctx = KeyFlickContext(hitMap = hitMap, density = 2f, reverseFlickDirection = false)

        // 1) Below 1.0x threshold does not arm
        controller.onPointerDown(1L, qIdx, qx, qy)
        val below = controller.onPointerMove(1L, qx, qy - thresholdPx * 0.85f, ctx)
        assertFalse(below.newlyArmed)
        assertNull(below.armedFeedback)
        assertEquals(KeyFlickDirection.NONE, controller.armedDirectionFor(1L))

        // 2) Crossing >= 1.0x arms once with expected armedFeedback metadata
        val armUp = controller.onPointerMove(1L, qx, qy - thresholdPx * 1.05f, ctx)
        assertTrue(armUp.newlyArmed)
        assertEquals(
            KeyFlickArmedFeedback(qIdx, KeyAction.Text("1"), "1", FeedbackZone.LETTER),
            armUp.armedFeedback
        )

        // 3) Jitter within [0.7x, 1.0x) keeps armed state and does not re-fire armedFeedback
        val jitterKeep = controller.onPointerMove(1L, qx, qy - thresholdPx * 0.78f, ctx)
        assertFalse(jitterKeep.newlyArmed)
        assertNull(jitterKeep.armedFeedback)
        assertEquals(KeyFlickDirection.UP, controller.armedDirectionFor(1L))
        assertEquals(KeyFlickPopupState(qIdx, KeyPopupVariant.SECONDARY, "1"), controller.activePopup)

        // 4) Retreating < 0.7x disarms cleanly; re-crossing >= 1.0x fires once again
        val disarmMove = controller.onPointerMove(1L, qx, qy - thresholdPx * 0.65f, ctx)
        assertFalse(disarmMove.newlyArmed)
        assertTrue(disarmMove.visualChanged)
        assertEquals(KeyFlickDirection.NONE, controller.armedDirectionFor(1L))
        val reArm = controller.onPointerMove(1L, qx, qy - thresholdPx * 1.05f, ctx)
        assertTrue(reArm.newlyArmed)
        assertEquals(KeyAction.Text("1"), reArm.armedFeedback?.action)

        // 5) Direct swing UP -> DOWN: opposite at 0.8x disarms (never arms at 0.7x), at 1.05x arms DOWN once
        val swingMid = controller.onPointerMove(1L, qx, qy + thresholdPx * 0.80f, ctx)
        assertFalse(swingMid.newlyArmed)
        assertEquals(KeyFlickDirection.NONE, controller.armedDirectionFor(1L))
        val swingArmDown = controller.onPointerMove(1L, qx, qy + thresholdPx * 1.05f, ctx)
        assertTrue(swingArmDown.newlyArmed)
        assertEquals(
            KeyFlickArmedFeedback(qIdx, KeyAction.Text("Q"), "Q", FeedbackZone.LETTER),
            swingArmDown.armedFeedback
        )
        assertEquals(KeyFlickUpOutcome.Armed(qIdx, KeyAction.Text("Q")), controller.onPointerUp(1L))

        // 6) Respects reverseFlickDirection (logical SECONDARY on DOWN flick)
        val revCtx = ctx.copy(reverseFlickDirection = true)
        controller.onPointerDown(2L, qIdx, qx, qy)
        val revArm = controller.onPointerMove(2L, qx, qy + thresholdPx * 1.1f, revCtx)
        assertTrue(revArm.newlyArmed)
        assertEquals(KeyAction.Text("1"), revArm.armedFeedback?.action)
        assertEquals(KeyFlickUpOutcome.Armed(qIdx, KeyAction.Text("1")), controller.onPointerUp(2L))

        // 7) No-op directions (number row digit DOWN has no tertiary; newline has no secondary/tertiary)
        val numRowMap = qwertyHitMap(includeNumberRow = true, shifted = false, englishMode = true)
        val digit1Idx = numRowMap.keys.indexOfFirst { it.id == "digit_1" }
        val (d1x, d1y) = centerOf(numRowMap, digit1Idx)
        val numCtx = KeyFlickContext(hitMap = numRowMap, density = 2f, reverseFlickDirection = false)
        controller.onPointerDown(3L, digit1Idx, d1x, d1y)
        val noOpDown = controller.onPointerMove(3L, d1x, d1y + 60f, numCtx)
        assertFalse(noOpDown.newlyArmed)
        assertEquals(KeyFlickUpOutcome.PrimaryOrHold(digit1Idx), controller.onPointerUp(3L))

        val newlineIdx = hitMap.keys.indexOfFirst { it.action == KeyAction.Newline }
        val (nx, ny) = centerOf(hitMap, newlineIdx)
        controller.onPointerDown(4L, newlineIdx, nx, ny)
        val newlineMove = controller.onPointerMove(4L, nx, ny - 60f, ctx)
        assertFalse(newlineMove.newlyArmed)
        assertEquals(KeyFlickUpOutcome.PrimaryOrHold(newlineIdx), controller.onPointerUp(4L))
    }

    @Test
    fun numberRowShiftedSymbolsChinesePunctuationAndAsciiDownFlicksWorkIncludingReversed() {
        val cnNumMap = KeyGridGeometry.computeHitMap(
            layout = BuiltInLayouts.qwerty(
                includeNumberRow = true,
                shifted = false,
                englishMode = false,
                chineseSwipeDownLowercaseAscii = true
            ),
            widthPx = 1000f,
            heightPx = 500f,
            horizontalGapPx = 8f,
            verticalGapPx = 8f
        )
        val controller = KeyGridFlickController()
        val normalCtx = KeyFlickContext(hitMap = cnNumMap, density = 2f, reverseFlickDirection = false)
        val revCtx = normalCtx.copy(reverseFlickDirection = true)

        // Number-row '1' UP -> '!' (DOWN when reversed)
        val digit1Idx = cnNumMap.keys.indexOfFirst { it.id == "digit_1" }
        val (d1x, d1y) = centerOf(cnNumMap, digit1Idx)
        controller.onPointerDown(1L, digit1Idx, d1x, d1y)
        val d1Arm = controller.onPointerMove(1L, d1x, d1y - 60f, normalCtx)
        assertEquals(KeyAction.Text("!"), d1Arm.armedFeedback?.action)
        assertEquals(KeyFlickUpOutcome.Armed(digit1Idx, KeyAction.Text("!")), controller.onPointerUp(1L))
        controller.onPointerDown(2L, digit1Idx, d1x, d1y)
        controller.onPointerMove(2L, d1x, d1y + 60f, revCtx)
        assertEquals(KeyFlickUpOutcome.Armed(digit1Idx, KeyAction.Text("!")), controller.onPointerUp(2L))

        // Chinese '，' and '。' support BOTH upward (secondary) and downward (tertiary) flicks to ',' and '.'
        val commaIdx = cnNumMap.keys.indexOfFirst { it.id == "comma" }
        val periodIdx = cnNumMap.keys.indexOfFirst { it.id == "period" }
        val (cmx, cmy) = centerOf(cnNumMap, commaIdx)
        val (px, py) = centerOf(cnNumMap, periodIdx)
        controller.onPointerDown(3L, commaIdx, cmx, cmy)
        controller.onPointerMove(3L, cmx, cmy - 60f, normalCtx)
        assertEquals(KeyFlickPopupState(commaIdx, KeyPopupVariant.SECONDARY, ","), controller.activePopup)
        assertEquals(KeyFlickUpOutcome.Armed(commaIdx, KeyAction.Text(",")), controller.onPointerUp(3L))

        controller.onPointerDown(31L, commaIdx, cmx, cmy)
        controller.onPointerMove(31L, cmx, cmy + 60f, normalCtx)
        assertEquals(KeyFlickPopupState(commaIdx, KeyPopupVariant.TERTIARY, ","), controller.activePopup)
        assertEquals(KeyFlickUpOutcome.Armed(commaIdx, KeyAction.Text(",")), controller.onPointerUp(31L))

        controller.onPointerDown(4L, periodIdx, px, py)
        controller.onPointerMove(4L, px, py - 60f, normalCtx)
        assertEquals(KeyFlickPopupState(periodIdx, KeyPopupVariant.SECONDARY, "."), controller.activePopup)
        assertEquals(KeyFlickUpOutcome.Armed(periodIdx, KeyAction.Text(".")), controller.onPointerUp(4L))

        controller.onPointerDown(41L, periodIdx, px, py)
        controller.onPointerMove(41L, px, py - 60f, revCtx)
        assertEquals(KeyFlickPopupState(periodIdx, KeyPopupVariant.TERTIARY, "."), controller.activePopup)
        assertEquals(KeyFlickUpOutcome.Armed(periodIdx, KeyAction.Text(".")), controller.onPointerUp(41L))

        // Opt-in Chinese QWERTY 'q' swipe-down -> lowercase ASCII Text("q") (UP when reversed)
        val qIdx = cnNumMap.keys.indexOfFirst { it.id == "key_q" }
        val (qx, qy) = centerOf(cnNumMap, qIdx)
        controller.onPointerDown(5L, qIdx, qx, qy)
        val qArm = controller.onPointerMove(5L, qx, qy + 60f, normalCtx)
        assertTrue(qArm.newlyArmed)
        assertEquals("q", qArm.armedFeedback?.label)
        assertEquals(KeyFlickPopupState(qIdx, KeyPopupVariant.TERTIARY, "q"), controller.activePopup)
        assertEquals(KeyFlickUpOutcome.Armed(qIdx, KeyAction.Text("q")), controller.onPointerUp(5L))
        controller.onPointerDown(6L, qIdx, qx, qy)
        controller.onPointerMove(6L, qx, qy - 60f, revCtx)
        assertEquals(KeyFlickUpOutcome.Armed(qIdx, KeyAction.Text("q")), controller.onPointerUp(6L))
    }

    @Test
    fun suppressCharacterFlicksBypassesLetterDigitPunctuationFlicksIncludingReversedWhilePreservingActionFlickAndAbort() {
        val hitMap = qwertyHitMap(includeNumberRow = false, shifted = false, englishMode = true)
        val gIdx = hitMap.keys.indexOfFirst { it.id == "key_g" }
        val (gx, gy) = centerOf(hitMap, gIdx)
        val gWidth = hitMap.right(gIdx) - hitMap.left(gIdx)
        val controller = KeyGridFlickController()

        // 1) With suppressCharacterFlicks = true (normal and reversed), vertical drag on 'g' never arms '&' or 'G'
        for (reversed in listOf(false, true)) {
            val ctx = KeyFlickContext(
                hitMap = hitMap,
                density = 2f,
                reverseFlickDirection = reversed,
                suppressCharacterFlicks = true
            )
            controller.onPointerDown(1L, gIdx, gx, gy)
            val downRes = controller.onPointerMove(1L, gx, gy + 55f, ctx)
            assertFalse(downRes.newlyArmed)
            assertNull(downRes.armedFeedback)
            assertNull(downRes.motionSample)
            assertEquals(KeyFlickDirection.NONE, controller.armedDirectionFor(1L))
            assertNull(controller.activePopup)
            assertEquals(KeyFlickUpOutcome.PrimaryOrHold(gIdx), controller.onPointerUp(1L))

            controller.onPointerDown(2L, gIdx, gx, gy)
            val upRes = controller.onPointerMove(2L, gx, gy - 55f, ctx)
            assertFalse(upRes.newlyArmed)
            assertNull(upRes.armedFeedback)
            assertNull(upRes.motionSample)
            assertEquals(KeyFlickDirection.NONE, controller.armedDirectionFor(2L))
            assertNull(controller.activePopup)
            assertEquals(KeyFlickUpOutcome.PrimaryOrHold(gIdx), controller.onPointerUp(2L))
        }

        val suppressedCtx = KeyFlickContext(
            hitMap = hitMap,
            density = 2f,
            reverseFlickDirection = false,
            suppressCharacterFlicks = true
        )

        // 2) Digit-row and punctuation flicks are also suppressed under suppressCharacterFlicks = true
        val numRowMap = qwertyHitMap(includeNumberRow = true, shifted = false, englishMode = false)
        val numSuppressedCtx = KeyFlickContext(
            hitMap = numRowMap,
            density = 2f,
            reverseFlickDirection = false,
            suppressCharacterFlicks = true
        )
        val digit1Idx = numRowMap.keys.indexOfFirst { it.id == "digit_1" }
        val (d1x, d1y) = centerOf(numRowMap, digit1Idx)
        controller.onPointerDown(3L, digit1Idx, d1x, d1y)
        assertFalse(controller.onPointerMove(3L, d1x, d1y - 55f, numSuppressedCtx).newlyArmed)
        assertEquals(KeyFlickUpOutcome.PrimaryOrHold(digit1Idx), controller.onPointerUp(3L))

        val commaIdx = numRowMap.keys.indexOfFirst { it.id == "comma" }
        val (cmx, cmy) = centerOf(numRowMap, commaIdx)
        controller.onPointerDown(4L, commaIdx, cmx, cmy)
        assertFalse(controller.onPointerMove(4L, cmx, cmy - 55f, numSuppressedCtx).newlyArmed)
        assertEquals(KeyFlickUpOutcome.PrimaryOrHold(commaIdx), controller.onPointerUp(4L))

        // 3) Far sideways drag still aborts cleanly when suppressCharacterFlicks = true
        controller.onPointerDown(5L, gIdx, gx, gy)
        val abortRes = controller.onPointerMove(5L, gx + gWidth * 1.4f, gy, suppressedCtx)
        assertTrue(abortRes.newlyAborted)
        assertEquals(KeyFlickUpOutcome.Aborted, controller.onPointerUp(5L))

        // 4) Mid-touch transition from unsuppressed (armed on '&') to suppressed cleanly disarms
        val normalCtx = KeyFlickContext(hitMap = hitMap, density = 2f, suppressCharacterFlicks = false)
        controller.onPointerDown(6L, gIdx, gx, gy)
        val armedRes = controller.onPointerMove(6L, gx, gy - 55f, normalCtx)
        assertTrue(armedRes.newlyArmed)
        assertEquals(KeyFlickPopupState(gIdx, KeyPopupVariant.SECONDARY, "&"), controller.activePopup)
        val disarmedRes = controller.onPointerMove(6L, gx, gy - 55f, suppressedCtx)
        assertTrue(disarmedRes.visualChanged)
        assertNull(controller.activePopup)
        assertEquals(KeyFlickDirection.NONE, controller.armedDirectionFor(6L))
        assertEquals(KeyFlickUpOutcome.PrimaryOrHold(gIdx), controller.onPointerUp(6L))

        // 5) Non-character action key (mode_sym -> OpenPanel(NUMBER)) keeps flicking
        val symIdx = hitMap.keys.indexOfFirst { it.id == "mode_sym" }
        val (sx, sy) = centerOf(hitMap, symIdx)
        controller.onPointerDown(7L, symIdx, sx, sy)
        val symMove = controller.onPointerMove(7L, sx, sy - 55f, suppressedCtx)
        assertTrue(symMove.newlyArmed)
        assertEquals(
            KeyFlickUpOutcome.Armed(symIdx, KeyAction.OpenPanel(KeyboardPanel.NUMBER)),
            controller.onPointerUp(7L)
        )
    }
}
