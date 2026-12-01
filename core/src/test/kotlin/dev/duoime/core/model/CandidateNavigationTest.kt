// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.model

import dev.duoime.core.layout.KeyCodes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CandidateNavigationTest {

    @Test
    fun keyCodesMapAsciiCharsKeysymsAndX11MasksToAndroidKeyEvents() {
        assertEquals(KeyCodes.KEYCODE_A to 0, KeyCodes.androidKeyCodeForChar('a'))
        assertEquals(KeyCodes.KEYCODE_Z to 0, KeyCodes.androidKeyCodeForChar('z'))
        assertEquals(KeyCodes.KEYCODE_C to KeyCodes.META_SHIFT_ON, KeyCodes.androidKeyCodeForChar('C'))
        assertEquals(KeyCodes.KEYCODE_0 to 0, KeyCodes.androidKeyCodeForChar('0'))
        assertEquals(KeyCodes.KEYCODE_9 to 0, KeyCodes.androidKeyCodeForChar('9'))
        assertEquals(KeyCodes.KEYCODE_SPACE to 0, KeyCodes.androidKeyCodeForChar(' '))
        assertEquals(KeyCodes.KEYCODE_ENTER to 0, KeyCodes.androidKeyCodeForChar('\n'))
        assertEquals(KeyCodes.KEYCODE_TAB to 0, KeyCodes.androidKeyCodeForChar('\t'))
        assertEquals(KeyCodes.KEYCODE_DEL to 0, KeyCodes.androidKeyCodeForChar('\b'))
        assertEquals(KeyCodes.KEYCODE_SLASH to 0, KeyCodes.androidKeyCodeForChar('/'))
        assertEquals(KeyCodes.KEYCODE_SLASH to KeyCodes.META_SHIFT_ON, KeyCodes.androidKeyCodeForChar('?'))
        assertEquals(KeyCodes.KEYCODE_2 to KeyCodes.META_SHIFT_ON, KeyCodes.androidKeyCodeForChar('@'))
        assertNull(KeyCodes.androidKeyCodeForChar('你'))

        assertEquals(KeyCodes.KEYCODE_DEL to 0, KeyCodes.androidKeyCodeForKeysym(KeyCodes.KEYSYM_BACKSPACE))
        assertEquals(KeyCodes.KEYCODE_TAB to 0, KeyCodes.androidKeyCodeForKeysym(KeyCodes.KEYSYM_TAB))
        assertEquals(KeyCodes.KEYCODE_ENTER to 0, KeyCodes.androidKeyCodeForKeysym(KeyCodes.KEYSYM_RETURN))
        assertEquals(KeyCodes.KEYCODE_ESCAPE to 0, KeyCodes.androidKeyCodeForKeysym(KeyCodes.KEYSYM_ESCAPE))
        assertEquals(KeyCodes.KEYCODE_SPACE to 0, KeyCodes.androidKeyCodeForKeysym(KeyCodes.KEYSYM_SPACE))
        assertEquals(KeyCodes.KEYCODE_C to 0, KeyCodes.androidKeyCodeForKeysym(KeyCodes.keysymForChar('c')))
        assertNull(KeyCodes.androidKeyCodeForKeysym(KeyCodes.keysymForChar('中')))

        assertEquals(
            KeyCodes.META_SHIFT_ON or KeyCodes.META_CTRL_ON or KeyCodes.META_ALT_ON or KeyCodes.META_META_ON,
            KeyCodes.x11MaskToAndroidMetaState(
                KeyCodes.MASK_SHIFT or KeyCodes.MASK_CONTROL or KeyCodes.MASK_ALT or KeyCodes.MASK_SUPER
            )
        )
        assertEquals(0, KeyCodes.x11MaskToAndroidMetaState(0))
    }

    @Test
    fun candidateNavActionsClassifyRepeatabilityAndValidateSubPageStep() {
        val repeatable = listOf(
            CandidateNavAction.MoveLeft,
            CandidateNavAction.MoveRight,
            CandidateNavAction.MoveUp,
            CandidateNavAction.MoveDown,
            CandidateNavAction.PagePrev,
            CandidateNavAction.PageNext,
            CandidateNavAction.SubPageStep(forward = true),
            CandidateNavAction.Backspace
        )
        val nonRepeatable = listOf(
            CandidateNavAction.CommitHighlighted,
            CandidateNavAction.Cancel,
            CandidateNavAction.Expand,
            CandidateNavAction.Collapse,
            CandidateNavAction.ToggleExpand
        )
        assertTrue(repeatable.all { it.isRepeatable })
        assertTrue(nonRepeatable.none { it.isRepeatable })

        assertEquals(5, CandidateNavAction.SubPageStep(forward = true).step)
        assertThrows(IllegalArgumentException::class.java) {
            CandidateNavAction.SubPageStep(forward = true, step = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            CandidateNavAction.SubPageStep(forward = false, step = -2)
        }
    }

    @Test
    fun gamepadKeymapSupportsDefaultsOverridesUnbindingAndNone() {
        assertTrue(GamepadKeymap.NONE.isEmpty)
        assertNull(GamepadKeymap.NONE.resolve(KeyCodes.KEYCODE_BUTTON_A))

        val def = GamepadKeymap.DEFAULT
        assertFalse(def.isEmpty)
        assertEquals(CandidateNavAction.MoveLeft, def.resolve(KeyCodes.KEYCODE_DPAD_LEFT))
        assertEquals(CandidateNavAction.MoveRight, def.resolve(KeyCodes.KEYCODE_DPAD_RIGHT))
        assertEquals(CandidateNavAction.MoveUp, def.resolve(KeyCodes.KEYCODE_DPAD_UP))
        assertEquals(CandidateNavAction.MoveDown, def.resolve(KeyCodes.KEYCODE_DPAD_DOWN))
        assertEquals(CandidateNavAction.CommitHighlighted, def.resolve(KeyCodes.KEYCODE_DPAD_CENTER))
        assertEquals(CandidateNavAction.CommitHighlighted, def.resolve(KeyCodes.KEYCODE_BUTTON_A))
        assertEquals(CandidateNavAction.Cancel, def.resolve(KeyCodes.KEYCODE_BUTTON_B))
        assertEquals(CandidateNavAction.Backspace, def.resolve(KeyCodes.KEYCODE_BUTTON_X))
        assertEquals(CandidateNavAction.ToggleExpand, def.resolve(KeyCodes.KEYCODE_BUTTON_Y))
        assertEquals(CandidateNavAction.PagePrev, def.resolve(KeyCodes.KEYCODE_BUTTON_L1))
        assertEquals(CandidateNavAction.PagePrev, def.resolve(KeyCodes.KEYCODE_PAGE_UP))
        assertEquals(CandidateNavAction.PageNext, def.resolve(KeyCodes.KEYCODE_BUTTON_R1))
        assertEquals(CandidateNavAction.PageNext, def.resolve(KeyCodes.KEYCODE_PAGE_DOWN))
        assertEquals(CandidateNavAction.SubPageStep(forward = false), def.resolve(KeyCodes.KEYCODE_BUTTON_L2))
        assertEquals(CandidateNavAction.SubPageStep(forward = true), def.resolve(KeyCodes.KEYCODE_BUTTON_R2))

        val customized = def.withOverrides(
            mapOf(
                KeyCodes.KEYCODE_BUTTON_A to CandidateNavAction.Cancel,
                KeyCodes.KEYCODE_BUTTON_B to CandidateNavAction.CommitHighlighted,
                KeyCodes.KEYCODE_BUTTON_Y to null,
                KeyCodes.KEYCODE_NUMPAD_ENTER to CandidateNavAction.CommitHighlighted
            )
        )
        assertEquals(CandidateNavAction.Cancel, customized.resolve(KeyCodes.KEYCODE_BUTTON_A))
        assertEquals(CandidateNavAction.CommitHighlighted, customized.resolve(KeyCodes.KEYCODE_BUTTON_B))
        assertNull(customized.resolve(KeyCodes.KEYCODE_BUTTON_Y))
        assertEquals(CandidateNavAction.CommitHighlighted, customized.resolve(KeyCodes.KEYCODE_NUMPAD_ENTER))

        val stripped = def.without(KeyCodes.KEYCODE_BUTTON_L2, KeyCodes.KEYCODE_BUTTON_R2)
        assertNull(stripped.resolve(KeyCodes.KEYCODE_BUTTON_L2))
        assertNull(stripped.resolve(KeyCodes.KEYCODE_BUTTON_R2))
        assertEquals(CandidateNavAction.CommitHighlighted, stripped.resolve(KeyCodes.KEYCODE_BUTTON_A))
    }

    @Test
    fun hostModifiersComputeFlagsAndAndroidMetaBitmask() {
        assertFalse(HostModifiers.NONE.anyActive)
        assertFalse(HostModifiers.NONE.hasChordModifier)
        assertEquals(0, HostModifiers.NONE.toAndroidMetaState())

        val shiftOnly = HostModifiers(shift = true)
        assertTrue(shiftOnly.anyActive)
        assertFalse(shiftOnly.hasChordModifier)
        assertEquals(KeyCodes.META_SHIFT_ON, shiftOnly.toAndroidMetaState())

        val chord = HostModifiers(ctrl = true, alt = true, shift = false, meta = true)
        assertTrue(chord.anyActive)
        assertTrue(chord.hasChordModifier)
        assertEquals(
            KeyCodes.META_CTRL_ON or KeyCodes.META_ALT_ON or KeyCodes.META_META_ON,
            chord.toAndroidMetaState()
        )
    }

    @Test
    fun candidateGridGeometryPacksDynamicSpansAndResolves2dVerticalMoves() {
        // 4-column T9 grid layout:
        // Row 0: [0:"一"(c0,s1), 1:"以"(c1,s1), 2:"你好吗"(c2,s2)]
        // Row 1: [3:"世界和平"(c0,s2), 4:"已"(c2,s1), 5:"意"(c3,s1)]
        // Row 2: [6:"一二三四五六七八"(c0,s4)]
        val texts = listOf("一", "以", "你好吗", "世界和平", "已", "意", "一二三四五六七八")
        val cells = CandidateGridGeometry.layoutCells(texts, columns = 4)
        assertEquals(
            listOf(
                CandidateGridCell(index = 0, row = 0, startColumn = 0, span = 1),
                CandidateGridCell(index = 1, row = 0, startColumn = 1, span = 1),
                CandidateGridCell(index = 2, row = 0, startColumn = 2, span = 2),
                CandidateGridCell(index = 3, row = 1, startColumn = 0, span = 2),
                CandidateGridCell(index = 4, row = 1, startColumn = 2, span = 1),
                CandidateGridCell(index = 5, row = 1, startColumn = 3, span = 1),
                CandidateGridCell(index = 6, row = 2, startColumn = 0, span = 4)
            ),
            cells
        )

        // MoveUp from row 0 hits top boundary -> null
        assertNull(CandidateGridGeometry.resolveVerticalTarget(texts, currentIndex = 0, deltaRows = -1, columns = 4))
        assertNull(CandidateGridGeometry.resolveVerticalTarget(texts, currentIndex = 2, deltaRows = -1, columns = 4))

        // MoveDown from row 0 -> row 1 nearest column midpoint
        assertEquals(
            3,
            CandidateGridGeometry.resolveVerticalTarget(texts, currentIndex = 0, deltaRows = 1, columns = 4)
        )
        assertEquals(
            3,
            CandidateGridGeometry.resolveVerticalTarget(texts, currentIndex = 1, deltaRows = 1, columns = 4)
        )
        assertEquals(
            4,
            CandidateGridGeometry.resolveVerticalTarget(texts, currentIndex = 2, deltaRows = 1, columns = 4)
        )

        // MoveDown from row 1 -> full-row cell on row 2
        assertEquals(
            6,
            CandidateGridGeometry.resolveVerticalTarget(texts, currentIndex = 5, deltaRows = 1, columns = 4)
        )
        // MoveDown from last row -> null
        assertNull(CandidateGridGeometry.resolveVerticalTarget(texts, currentIndex = 6, deltaRows = 1, columns = 4))

        // MoveUp from row 1 -> row 0
        assertEquals(
            2,
            CandidateGridGeometry.resolveVerticalTarget(texts, currentIndex = 5, deltaRows = -1, columns = 4)
        )
    }
}
