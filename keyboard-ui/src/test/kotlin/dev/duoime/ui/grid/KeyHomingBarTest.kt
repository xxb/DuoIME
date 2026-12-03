// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import androidx.compose.ui.graphics.Color
import dev.duoime.core.model.KeyboardPanel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyHomingBarTest {

    @Test
    fun isHomingBarKeyMatchesOnlyDesignatedAnchorKeysAndPanels() {
        assertTrue(isHomingBarKey("key_f", KeyboardPanel.PRIMARY))
        assertTrue(isHomingBarKey("key_j", KeyboardPanel.PRIMARY))
        assertTrue(isHomingBarKey("t9_5", KeyboardPanel.PRIMARY))
        assertTrue(isHomingBarKey("digit_5", KeyboardPanel.NUMBER))

        // QWERTY number-row digit_5 and Symbol panel digit_5 must never show Numpad homing bars
        assertFalse(isHomingBarKey("digit_5", KeyboardPanel.PRIMARY))
        assertFalse(isHomingBarKey("digit_5", KeyboardPanel.SYMBOL))
        assertFalse(isHomingBarKey("key_f", KeyboardPanel.SYMBOL))
        assertFalse(isHomingBarKey("key_g", KeyboardPanel.PRIMARY))
        assertFalse(isHomingBarKey("t9_2", KeyboardPanel.PRIMARY))
        assertFalse(isHomingBarKey("digit_4", KeyboardPanel.NUMBER))
    }

    @Test
    fun computeHomingBarRectEnforcesMinHeightBelow36DpAndCenters1DpBarBelowLabel() {
        for (density in listOf(1f, 2f, 3f)) {
            val belowThreshold = computeHomingBarRect(
                keyId = "key_f",
                panel = KeyboardPanel.PRIMARY,
                keyLeft = 10f * density,
                keyTop = 20f * density,
                keyWidth = 36f * density,
                keyHeight = 35.9f * density,
                primaryLabelBottom = 42f * density,
                density = density
            )
            assertNull("Expected null homing bar below 36dp at density=$density", belowThreshold)

            val atThreshold = computeHomingBarRect(
                keyId = "key_j",
                panel = KeyboardPanel.PRIMARY,
                keyLeft = 10f * density,
                keyTop = 20f * density,
                keyWidth = 40f * density,
                keyHeight = 36f * density,
                primaryLabelBottom = 44f * density,
                density = density
            )
            assertNotNull("Expected homing bar at 36dp key height for density=$density", atThreshold)
            val rect = atThreshold!!
            assertEquals(1f * density, rect.height, 0.01f)
            assertTrue(rect.width > 0f)
            val keyCenterX = 10f * density + (40f * density) * 0.5f
            val barCenterX = rect.left + rect.width * 0.5f
            assertEquals(keyCenterX, barCenterX, 0.05f)
            assertTrue(rect.top >= 44f * density + 0.5f * density - 0.01f)
            assertTrue(rect.top + rect.height <= 56f * density - 1f * density + 0.01f)
        }

        // Insufficient vertical clearance when primary label extends almost to bottom border
        assertNull(
            computeHomingBarRect(
                keyId = "t9_5",
                panel = KeyboardPanel.PRIMARY,
                keyLeft = 0f,
                keyTop = 0f,
                keyWidth = 80f,
                keyHeight = 80f,
                primaryLabelBottom = 79f,
                density = 2f
            )
        )
    }

    @Test
    fun resolveHomingBarColorKeepsSolidInkOnEinkAndMutedAlphaOnStandardThemes() {
        val secondary = Color(0xFFCBD5E1)
        assertEquals(secondary, resolveHomingBarColor(secondary, isEink = true))
        val nonEink = resolveHomingBarColor(secondary, isEink = false)
        assertTrue(nonEink.alpha < 0.7f && nonEink.alpha > 0.6f)
    }
}
