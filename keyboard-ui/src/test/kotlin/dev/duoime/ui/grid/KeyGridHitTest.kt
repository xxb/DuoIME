// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import dev.duoime.core.layout.BuiltInLayouts
import dev.duoime.core.layout.KeyRowSpec
import dev.duoime.core.layout.KeySpec
import dev.duoime.core.layout.LayoutSpec
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.LangKeyPlacement
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyGridHitTest {

    @Test
    fun singleTapHitsExpectedKeysAndFallsBackInGaps() {
        val layout = BuiltInLayouts.qwerty()
        val hitMap = KeyGridGeometry.computeHitMap(
            layout = layout,
            widthPx = 1000f,
            heightPx = 400f,
            horizontalGapPx = 10f,
            verticalGapPx = 10f
        )

        // Row 0 has 10 keys (q..p); top-left hits 'q' (index 0), top-right hits 'p' (index 9)
        assertEquals(0, KeyGridGeometry.hitTestIndex(hitMap, 20f, 20f))
        assertEquals("q", hitMap.keys[0].label)
        assertEquals(9, KeyGridGeometry.hitTestIndex(hitMap, 980f, 20f))
        assertEquals("p", hitMap.keys[9].label)

        // Point inside gap between key 0 and key 1 still resolves to a valid adjacent key (never drops)
        val gapX = (hitMap.right(0) + hitMap.left(1)) * 0.5f
        val midY = (hitMap.top(0) + hitMap.bottom(0)) * 0.5f
        val gapHit = KeyGridGeometry.hitTestIndex(hitMap, gapX, midY)
        assertTrue("Expected gap tap to hit key 0 or 1, got $gapHit", gapHit == 0 || gapHit == 1)

        // Points outside grid bounds return -1
        assertEquals(-1, KeyGridGeometry.hitTestIndex(hitMap, -1f, 50f))
        assertEquals(-1, KeyGridGeometry.hitTestIndex(hitMap, 50f, -5f))
        assertEquals(-1, KeyGridGeometry.hitTestIndex(hitMap, 1001f, 50f))
        assertEquals(-1, KeyGridGeometry.hitTestIndex(hitMap, 50f, 405f))
        assertEquals(-1, KeyGridGeometry.hitTestIndex(hitMap, Float.NaN, 50f))
    }

    @Test
    fun multiTouchTracksDistinctPointerIdsIndependentlyAndCancelsCleanly() {
        val hitMap = KeyGridGeometry.computeHitMap(
            layout = BuiltInLayouts.qwerty(),
            widthPx = 1000f,
            heightPx = 400f,
            horizontalGapPx = 6f,
            verticalGapPx = 6f
        )
        val tracker = MultiTouchPointerTracker()
        tracker.reset(hitMap.size)

        // Thumb 1 presses 'q' (index 0); Thumb 2 rolls over onto 'p' (index 9)
        val idx1 = tracker.onPointerDown(pointerId = 101L, x = 25f, y = 25f, hitMap = hitMap)
        val idx2 = tracker.onPointerDown(pointerId = 202L, x = 975f, y = 25f, hitMap = hitMap)
        assertEquals(0, idx1)
        assertEquals(9, idx2)
        assertEquals(2, tracker.activePointerCount)
        assertTrue(tracker.isKeyPressed(0))
        assertTrue(tracker.isKeyPressed(9))

        // Pointer 1 releases 'q' while Pointer 2 remains pressed on 'p'
        assertEquals(0, tracker.onPointerUp(pointerId = 101L))
        assertFalse(tracker.isKeyPressed(0))
        assertTrue(tracker.isKeyPressed(9))
        assertEquals(1, tracker.activePointerCount)

        // Pointer 2 is canceled (e.g., gesture interrupt) -> clears pressed visual and subsequent up returns -1
        tracker.onPointerCancel(pointerId = 202L)
        assertFalse(tracker.isKeyPressed(9))
        assertEquals(0, tracker.activePointerCount)
        assertEquals(-1, tracker.onPointerUp(pointerId = 202L))

        // Two pointers pressing the same key keep pressed state until both release
        tracker.onPointerDown(pointerId = 301L, x = 25f, y = 25f, hitMap = hitMap)
        tracker.onPointerDown(pointerId = 302L, x = 30f, y = 30f, hitMap = hitMap)
        assertTrue(tracker.isKeyPressed(0))
        assertEquals(0, tracker.onPointerUp(301L))
        assertTrue(tracker.isKeyPressed(0))
        tracker.cancelAll()
        assertFalse(tracker.isKeyPressed(0))
        assertEquals(0, tracker.activePointerCount)
    }

    @Test
    fun nearSquareSecondaryDisplayGeometryScalesProportionallyWithoutOverlap() {
        val layouts = listOf(
            BuiltInLayouts.qwerty(includeNumberRow = false),
            BuiltInLayouts.qwerty(includeNumberRow = true),
            BuiltInLayouts.t9(),
            BuiltInLayouts.symbolsV0()
        )
        // Secondary near-square display dimensions (1280x960, 960x1280, 1240x1080) at 60%/75%/90% height
        val screenBoxes = listOf(
            1280f to (960f * 0.60f),
            1280f to (960f * 0.90f),
            960f to (1280f * 0.75f),
            1240f to (1080f * 0.90f)
        )

        for (layout in layouts) {
            for ((w, h) in screenBoxes) {
                val hitMap = KeyGridGeometry.computeHitMap(
                    layout = layout,
                    widthPx = w,
                    heightPx = h,
                    horizontalGapPx = 6f,
                    verticalGapPx = 8f
                )
                assertTrue(hitMap.size > 0)
                for (i in 0 until hitMap.size) {
                    val left = hitMap.left(i)
                    val top = hitMap.top(i)
                    val right = hitMap.right(i)
                    val bottom = hitMap.bottom(i)
                    assertTrue("Positive width expected for ${layout.id} key $i", right > left)
                    assertTrue("Positive height expected for ${layout.id} key $i", bottom > top)
                    assertTrue("Rect within horizontal bounds", left >= 0f && right <= w + 0.01f)
                    assertTrue("Rect within vertical bounds", top >= 0f && bottom <= h + 0.01f)

                    // Center point of every key must hit that exact key
                    val cx = (left + right) * 0.5f
                    val cy = (top + bottom) * 0.5f
                    assertEquals(i, KeyGridGeometry.hitTestIndex(hitMap, cx, cy))
                }

                // Verify zero overlapping key rectangles
                for (i in 0 until hitMap.size) {
                    for (j in i + 1 until hitMap.size) {
                        val overlapX = hitMap.left(i) < hitMap.right(j) - 0.01f &&
                            hitMap.right(i) > hitMap.left(j) + 0.01f
                        val overlapY = hitMap.top(i) < hitMap.bottom(j) - 0.01f &&
                            hitMap.bottom(i) > hitMap.top(j) + 0.01f
                        assertFalse(
                            "Overlap between key $i and $j in ${layout.id} (${w}x$h)",
                            overlapX && overlapY
                        )
                    }
                }
            }
        }
    }

    @Test
    fun labelVerticalPlacementNeverOverlapsPrimaryAndSecondaryAcrossCompactAndTallKeys() {
        // Compact key heights matching 1280x960 secondary display (48px, 60px, 75px, 90px) and tall 150px
        val keyHeights = listOf(48f, 60f, 75f, 90f, 150f)
        val primaryH = 26f
        val secondaryH = 14f
        for (h in keyHeights) {
            val placement = KeyGridGeometry.computeLabelVerticalPlacement(
                keyTop = 10f,
                keyHeight = h,
                primaryHeight = primaryH,
                secondaryHeight = secondaryH
            )
            if (placement.secondaryTop != null) {
                val secBottom = placement.secondaryTop!! + secondaryH
                assertTrue(
                    "Secondary bottom ($secBottom) must stay above primary top (${placement.primaryTop}) for h=$h",
                    secBottom <= placement.primaryTop - 1.99f
                )
                assertTrue(
                    "Primary bottom must stay inside key height for h=$h",
                    placement.primaryTop + primaryH <= 10f + h + 0.01f
                )
            }
        }

        // Below 36dp key height (e.g. 68px at 320dpi/density=2) cleanly omits secondary label instead of colliding
        val tight = KeyGridGeometry.computeLabelVerticalPlacement(
            keyTop = 0f,
            keyHeight = 68f,
            primaryHeight = 30f,
            secondaryHeight = 16f,
            density = 2f
        )
        assertEquals(null, tight.secondaryTop)
        assertEquals(19f, tight.primaryTop, 0.01f)
    }

    @Test
    fun t9TrackGridAlignsSlotSymbolBottomRowAndRowSpan2EnterWithZeroDrift() {
        val width = 1000f
        val height = 400f
        val hGap = 8f
        val vGap = 10f
        val expectedColW = (width - hGap * 4f) / 5f
        val expectedRowH = (height - vGap * 3f) / 4f

        for (placement in LangKeyPlacement.entries) {
            val layout = BuiltInLayouts.t9(langKeyPlacement = placement)
            val hitMap = KeyGridGeometry.computeHitMap(layout, width, height, hGap, vGap)

            val slot = hitMap.slots[BuiltInLayouts.T9_LEFT_SLOT_ID]
            assertNotNull("Expected t9_left_slot for $placement", slot)
            requireNotNull(slot)
            assertEquals(0f, slot.left, 0.01f)
            assertEquals(0f, slot.top, 0.01f)
            assertEquals(expectedColW, slot.right, 0.01f)
            assertEquals(expectedRowH * 3f + vGap * 2f, slot.bottom, 0.01f)

            // Slot is NOT in hitMap.keys and hitTestIndex inside slot returns -1
            assertTrue(hitMap.keys.none { it.id == BuiltInLayouts.T9_LEFT_SLOT_ID })
            assertEquals(-1, KeyGridGeometry.hitTestIndex(hitMap, slot.width * 0.5f, slot.height * 0.5f))

            // Row 3 [符号] aligns pixel-exact under t9_left_slot with ZERO drift in BOTH GRID and HOST
            val symIdx = hitMap.keys.indexOfFirst { it.id == "t9_sym" }
            assertTrue(symIdx >= 0)
            assertEquals(slot.left, hitMap.left(symIdx), 0.01f)
            assertEquals(slot.right, hitMap.right(symIdx), 0.01f)
            assertEquals(expectedRowH * 3f + vGap * 3f, hitMap.top(symIdx), 0.01f)
            assertEquals(height, hitMap.bottom(symIdx), 0.01f)

            // Row 3 [123] starts pixel-exact at Col 1 left; [t9_space] ends pixel-exact at Col 3 right
            val numIdx = hitMap.keys.indexOfFirst { it.id == "t9_num" }
            val spaceIdx = hitMap.keys.indexOfFirst { it.id == "t9_space" }
            assertTrue(numIdx >= 0 && spaceIdx >= 0)
            assertTrue(hitMap.keys.none { it.id == BuiltInLayouts.CURSOR_PAD_KEY_ID })
            val col1Left = expectedColW + hGap
            val col1Right = expectedColW * 2f + hGap
            val col2Left = expectedColW * 2f + hGap * 2f
            val col3Right = expectedColW * 4f + hGap * 3f
            assertEquals(col1Left, hitMap.left(numIdx), 0.01f)
            assertEquals(col3Right, hitMap.right(spaceIdx), 0.01f)
            if (placement != LangKeyPlacement.GRID) {
                assertEquals(col1Right, hitMap.right(numIdx), 0.01f)
                assertEquals(col2Left, hitMap.left(spaceIdx), 0.01f)
            }

            // Col 4 Row 2 is dedicated Newline (rowSpan=1) directly above Row 3 Enter (rowSpan=1) with zero drift
            val newlineIdx = hitMap.keys.indexOfFirst { it.id == "newline" }
            assertTrue(newlineIdx >= 0)
            assertEquals(col3Right + hGap, hitMap.left(newlineIdx), 0.01f)
            assertEquals(width, hitMap.right(newlineIdx), 0.01f)
            assertEquals(expectedRowH * 2f + vGap * 2f, hitMap.top(newlineIdx), 0.01f)
            assertEquals(expectedRowH * 3f + vGap * 2f, hitMap.bottom(newlineIdx), 0.01f)

            val enterIdx = hitMap.keys.indexOfFirst { it.id == "enter" }
            assertTrue(enterIdx >= 0)
            assertEquals(col3Right + hGap, hitMap.left(enterIdx), 0.01f)
            assertEquals(width, hitMap.right(enterIdx), 0.01f)
            assertEquals(expectedRowH * 3f + vGap * 3f, hitMap.top(enterIdx), 0.01f)
            assertEquals(height, hitMap.bottom(enterIdx), 0.01f)
            assertTrue(abs((hitMap.bottom(enterIdx) - hitMap.top(enterIdx)) - expectedRowH) < 0.05f)
        }
    }

    @Test
    fun fitPrimaryFontSpDownscalesWideLabelsToMinimumWithoutShrinkingFittingLabels() {
        // Label fits at base size -> unchanged
        val untouched = fitPrimaryFontSp(
            baseFontSp = 18f,
            maxWidthPx = 60f,
            measureWidthPx = { sp -> sp * 2.0f }
        )
        assertEquals(18f, untouched, 0.001f)

        // Wide multi-char label (e.g. "换行" / "Shift") steps down cleanly until it fits inside maxWidthPx
        val fitted = fitPrimaryFontSp(
            baseFontSp = 20f,
            maxWidthPx = 42f,
            measureWidthPx = { sp -> sp * 3.0f }
        )
        assertEquals(14f, fitted, 0.001f)

        // Extreme narrow key floors cleanly at 9sp
        val floored = fitPrimaryFontSp(
            baseFontSp = 18f,
            maxWidthPx = 15f,
            measureWidthPx = { sp -> sp * 4.0f }
        )
        assertEquals(9f, floored, 0.001f)
    }

    @Test
    fun disabledKeysReturnMinusOneOnDirectTapAndAreSkippedByGapFallback() {
        val numPad = BuiltInLayouts.numberPad(FieldKind.NUMBER)
        val hitMap = KeyGridGeometry.computeHitMap(numPad, 1000f, 400f, 8f, 8f)
        val backIdx = hitMap.keys.indexOfFirst { it.id == "num_back" }
        assertTrue(backIdx >= 0)
        assertFalse(hitMap.keys[backIdx].enabled)

        // Direct tap on disabled [返回] returns -1 (does not fall back to neighbor)
        val cx = (hitMap.left(backIdx) + hitMap.right(backIdx)) * 0.5f
        val cy = (hitMap.top(backIdx) + hitMap.bottom(backIdx)) * 0.5f
        assertEquals(-1, KeyGridGeometry.hitTestIndex(hitMap, cx, cy))

        // Gap between [符号] and disabled [返回] resolves to enabled [符号], never disabled [返回]
        val symIdx = hitMap.keys.indexOfFirst { it.id == "num_sym" }
        val gapX = (hitMap.right(symIdx) + hitMap.left(backIdx)) * 0.5f
        assertEquals(symIdx, KeyGridGeometry.hitTestIndex(hitMap, gapX, cy))
    }

    @Test
    fun canPreserveActivePointersKeepsShiftAndT9RolloverAcrossLayoutFlipsAndGuardsIncompatibleChanges() {
        val t9Idle = KeyGridGeometry.computeHitMap(BuiltInLayouts.t9(isComposing = false), 1000f, 400f, 8f, 10f)
        val t9Comp = KeyGridGeometry.computeHitMap(BuiltInLayouts.t9(isComposing = true), 1000f, 400f, 8f, 10f)
        val qwerty = KeyGridGeometry.computeHitMap(BuiltInLayouts.qwerty(), 1000f, 400f, 8f, 10f)
        val enShifted = KeyGridGeometry.computeHitMap(
            BuiltInLayouts.qwerty(shifted = true, englishMode = true),
            1000f,
            400f,
            8f,
            10f
        )
        val enUnshifted = KeyGridGeometry.computeHitMap(
            BuiltInLayouts.qwerty(shifted = false, englishMode = true),
            1000f,
            400f,
            8f,
            10f
        )
        val pinyinShifted = KeyGridGeometry.computeHitMap(
            BuiltInLayouts.qwerty(shifted = true, englishMode = false),
            1000f,
            400f,
            8f,
            10f
        )
        val pinyinUnshifted = KeyGridGeometry.computeHitMap(
            BuiltInLayouts.qwerty(shifted = false, englishMode = false),
            1000f,
            400f,
            8f,
            10f
        )

        val backspaceIdx = t9Comp.keys.indexOfFirst { it.id == "backspace" }
        val t9Digit4Idx = t9Idle.keys.indexOfFirst { it.id == "t9_4" }
        val t9Key1Idx = t9Idle.keys.indexOfFirst { it.id == "t9_1" }
        val t9SpaceIdx = t9Idle.keys.indexOfFirst { it.id == "t9_space" }
        val t9BangIdx = t9Idle.keys.indexOfFirst { it.id == "t9_bang" }
        val enHIdx = enShifted.keys.indexOfFirst { it.id == "key_h" }
        val pinyinHIdx = pinyinShifted.keys.indexOfFirst { it.id == "key_h" }
        assertTrue(backspaceIdx >= 0 && t9Digit4Idx >= 0 && t9Key1Idx >= 0 && t9SpaceIdx >= 0 && t9BangIdx >= 0)
        assertTrue(enHIdx >= 0 && pinyinHIdx >= 0)

        // Held letter 'h' survives Shift case flip (qwerty_en_shift -> qwerty_en and pinyin_shift -> pinyin)
        assertTrue(KeyGridGeometry.canPreserveActivePointers(enShifted, enUnshifted, listOf(enHIdx)))
        assertTrue(KeyGridGeometry.canPreserveActivePointers(pinyinShifted, pinyinUnshifted, listOf(pinyinHIdx)))

        // Held Backspace, digits, space, and t9_1 survive t9_idle <-> t9_comp because touch-down KeySpec is captured
        assertTrue(KeyGridGeometry.canPreserveActivePointers(t9Comp, t9Idle, listOf(backspaceIdx)))
        assertTrue(KeyGridGeometry.canPreserveActivePointers(t9Idle, t9Comp, listOf(t9Digit4Idx)))
        assertTrue(KeyGridGeometry.canPreserveActivePointers(t9Idle, t9Comp, listOf(t9SpaceIdx)))
        assertTrue(KeyGridGeometry.canPreserveActivePointers(t9Idle, t9Comp, listOf(t9Key1Idx)))

        // Key whose id changes (t9_bang <-> t9_clear) resets cleanly
        assertFalse(KeyGridGeometry.canPreserveActivePointers(t9Idle, t9Comp, listOf(t9BangIdx)))

        // Panel change, repeatable change, enabled -> false, size/dimension change, and empty indices reset cleanly
        val primaryLayout = LayoutSpec(
            id = "p1",
            mode = InputMode.ENGLISH,
            panel = KeyboardPanel.PRIMARY,
            rows = listOf(KeyRowSpec(listOf(KeySpec(id = "k", label = "k", action = KeyAction.Text("k")))))
        )
        val numberLayout = primaryLayout.copy(id = "p2", panel = KeyboardPanel.NUMBER)
        val repeatableLayout = primaryLayout.copy(
            id = "p3",
            rows = listOf(
                KeyRowSpec(
                    listOf(KeySpec(id = "k", label = "k", action = KeyAction.Text("k"), repeatable = true))
                )
            )
        )
        val disabledLayout = primaryLayout.copy(
            id = "p4",
            rows = listOf(
                KeyRowSpec(
                    listOf(KeySpec(id = "k", label = "k", action = KeyAction.Text("k"), enabled = false))
                )
            )
        )
        val mapPrimary = KeyGridGeometry.computeHitMap(primaryLayout, 400f, 100f)
        val mapNumber = KeyGridGeometry.computeHitMap(numberLayout, 400f, 100f)
        val mapRepeatable = KeyGridGeometry.computeHitMap(repeatableLayout, 400f, 100f)
        val mapDisabled = KeyGridGeometry.computeHitMap(disabledLayout, 400f, 100f)
        val mapResized = KeyGridGeometry.computeHitMap(primaryLayout, 500f, 100f)

        assertFalse(KeyGridGeometry.canPreserveActivePointers(mapPrimary, mapNumber, listOf(0)))
        assertFalse(KeyGridGeometry.canPreserveActivePointers(mapPrimary, mapRepeatable, listOf(0)))
        assertFalse(KeyGridGeometry.canPreserveActivePointers(mapPrimary, mapDisabled, listOf(0)))
        assertFalse(KeyGridGeometry.canPreserveActivePointers(mapPrimary, mapResized, listOf(0)))
        assertFalse(KeyGridGeometry.canPreserveActivePointers(t9Idle, qwerty, listOf(t9Digit4Idx)))
        assertFalse(KeyGridGeometry.canPreserveActivePointers(t9Idle, t9Comp, emptyList()))
    }

    @Test
    fun fastShiftRolloverThPreservesHeldSecondFingerAndCapturedKeySpec() {
        val shiftedMap = KeyGridGeometry.computeHitMap(
            BuiltInLayouts.qwerty(shifted = true, englishMode = true),
            widthPx = 1000f,
            heightPx = 400f,
            horizontalGapPx = 8f,
            verticalGapPx = 10f
        )
        val unshiftedMap = KeyGridGeometry.computeHitMap(
            BuiltInLayouts.qwerty(shifted = false, englishMode = true),
            widthPx = 1000f,
            heightPx = 400f,
            horizontalGapPx = 8f,
            verticalGapPx = 10f
        )
        val tIdx = shiftedMap.keys.indexOfFirst { it.id == "key_t" }
        val hIdx = shiftedMap.keys.indexOfFirst { it.id == "key_h" }
        assertTrue(tIdx >= 0 && hIdx >= 0)

        val tracker = MultiTouchPointerTracker()
        tracker.reset(shiftedMap.size)

        // Thumb 1 presses 'T', thumb 2 lands on 'H' before 'T' lifts
        val tx = (shiftedMap.left(tIdx) + shiftedMap.right(tIdx)) * 0.5f
        val ty = (shiftedMap.top(tIdx) + shiftedMap.bottom(tIdx)) * 0.5f
        val hx = (shiftedMap.left(hIdx) + shiftedMap.right(hIdx)) * 0.5f
        val hy = (shiftedMap.top(hIdx) + shiftedMap.bottom(hIdx)) * 0.5f
        assertEquals(tIdx, tracker.onPointerDown(1L, tx, ty, shiftedMap))
        assertEquals(hIdx, tracker.onPointerDown(2L, hx, hy, shiftedMap))
        assertEquals(KeyAction.Text("T"), tracker.capturedKeyForPointer(1L)?.action)
        assertEquals(KeyAction.Text("H"), tracker.capturedKeyForPointer(2L)?.action)

        // Thumb 1 lifts 'T' -> one-shot Shift consumes -> layout flips to unshifted
        assertEquals(tIdx, tracker.onPointerUp(1L))
        assertNull(tracker.capturedKeyForPointer(1L))
        assertTrue(
            KeyGridGeometry.canPreserveActivePointers(
                previous = shiftedMap,
                next = unshiftedMap,
                activeKeyIndices = tracker.activeKeyIndices()
            )
        )
        assertTrue(tracker.isKeyPressed(hIdx))
        assertEquals(KeyAction.Text("H"), tracker.capturedKeyForPointer(2L)?.action)

        // When thumb 2 lifts after layout flip, captured touch-down KeySpec is still available and then cleared
        val capturedBeforeUp = tracker.capturedKeyForPointer(2L)
        assertEquals(hIdx, tracker.onPointerUp(2L))
        assertEquals(KeyAction.Text("H"), capturedBeforeUp?.action)
        assertNull(tracker.capturedKeyForPointer(2L))
        assertFalse(tracker.isKeyPressed(hIdx))
    }

    @Test
    fun topRightPunctuationHintAndCalmLangTogglePaletteBehaveCleanlyAcrossAllThemes() {
        val cnBottom = BuiltInLayouts.qwerty(englishMode = false, langKeyPlacement = LangKeyPlacement.GRID)
            .rows.last().keys.associateBy { it.id }
        val enBottom = BuiltInLayouts.qwerty(englishMode = true, langKeyPlacement = LangKeyPlacement.GRID)
            .rows.last().keys.associateBy { it.id }

        // Top-right corner hint applies strictly to Chinese 26-key '，' and '。'
        assertTrue(KeyGridGeometry.isTopRightSecondaryHint(cnBottom.getValue("comma")))
        assertTrue(KeyGridGeometry.isTopRightSecondaryHint(cnBottom.getValue("period")))
        assertFalse(KeyGridGeometry.isTopRightSecondaryHint(enBottom.getValue("comma")))
        assertFalse(KeyGridGeometry.isTopRightSecondaryHint(enBottom.getValue("period")))
        assertFalse(KeyGridGeometry.isTopRightSecondaryHint(cnBottom.getValue("mode_sym")))

        val cornerPos = KeyGridGeometry.computeTopRightHintPlacement(
            keyLeft = 100f,
            keyTop = 200f,
            keyWidth = 80f,
            keyHeight = 100f,
            hintWidth = 10f,
            hintHeight = 20f,
            density = 2f
        )
        assertNotNull(cornerPos)
        requireNotNull(cornerPos)
        assertTrue("Hint X must sit in right half of keycap: ${cornerPos.x}", cornerPos.x > 140f)
        assertTrue("Hint X + width must stay inside keycap right edge", cornerPos.x + 10f < 180f)
        assertTrue("Hint Y must sit near top edge of keycap: ${cornerPos.y}", cornerPos.y in 201f..215f)
        assertNull(
            KeyGridGeometry.computeTopRightHintPlacement(
                keyLeft = 0f,
                keyTop = 0f,
                keyWidth = 8f,
                keyHeight = 8f,
                hintWidth = 12f,
                hintHeight = 12f,
                density = 2f
            )
        )

        // Calm language toggle key never paints solid chipSelectedBackground plate (Dark / Light / E-Ink)
        val cnLangKey = cnBottom.getValue("mode_lang")
        val enLangKey = enBottom.getValue("mode_lang")
        val shiftedKey = BuiltInLayouts.qwerty(shifted = true).rows[2].keys.first { it.id == "shift" }
        val themes = listOf(
            dev.duoime.ui.theme.DuoDarkColors to false,
            dev.duoime.ui.theme.DuoLightColors to false,
            dev.duoime.ui.theme.DuoEinkColors to true
        )
        for ((colors, isEink) in themes) {
            assertEquals(colors.actionKeyBackground, resolveKeyFillColor(cnLangKey, pressed = false, colors = colors))
            assertEquals(colors.actionKeyBackground, resolveKeyFillColor(enLangKey, pressed = false, colors = colors))
            assertEquals(
                colors.actionKeyPressedBackground,
                resolveKeyFillColor(cnLangKey, pressed = true, colors = colors)
            )
            assertEquals(colors.keyText, resolveKeyTextColor(cnLangKey, colors))
            assertEquals(colors.keySecondaryText, resolveKeySecondaryTextColor(cnLangKey, colors))
            // Transient Shift modifier still uses solid highlight fill
            assertEquals(
                colors.chipSelectedBackground,
                resolveKeyFillColor(shiftedKey, pressed = false, colors = colors)
            )
            assertEquals(colors.chipSelectedText, resolveKeyTextColor(shiftedKey, colors))

            val cnStyled = buildLangToggleStyledLabel(
                label = "中/EN",
                chineseActive = true,
                enabled = true,
                colors = colors,
                isEink = isEink
            )
            assertEquals("中/EN", cnStyled.text)
            assertEquals(3, cnStyled.spanStyles.size)
            val expectedActiveColor = if (isEink) colors.keyText else colors.preeditText
            assertEquals(expectedActiveColor, cnStyled.spanStyles[0].item.color)
            assertTrue(cnStyled.spanStyles[0].item.fontWeight != cnStyled.spanStyles[2].item.fontWeight)

            val enStyled = buildLangToggleStyledLabel(
                label = "中/EN",
                chineseActive = false,
                enabled = true,
                colors = colors,
                isEink = isEink
            )
            assertEquals(expectedActiveColor, enStyled.spanStyles[2].item.color)
            assertTrue(enStyled.spanStyles[2].item.fontWeight != enStyled.spanStyles[0].item.fontWeight)
        }
    }
}
