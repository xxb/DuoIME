// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.ime

import dev.duoime.core.model.KeyboardPanel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InlineAutofillCoordinatorTest {

    @Test
    fun computeMetrics_scalesAcrossDensitiesAndClampsInvalidInputs() {
        val m1 = InlineAutofillPolicy.computeMetrics(1f)
        assertEquals(48, m1.minWidthPx)
        assertEquals(240, m1.maxWidthPx)
        assertEquals(32, m1.minHeightPx)
        assertEquals(40, m1.maxHeightPx)
        assertEquals(12, m1.chipHorizontalPaddingPx)
        assertEquals(6, m1.maxSuggestionCount)

        val m2 = InlineAutofillPolicy.computeMetrics(2f)
        assertEquals(96, m2.minWidthPx)
        assertEquals(480, m2.maxWidthPx)
        assertEquals(64, m2.minHeightPx)
        assertEquals(80, m2.maxHeightPx)
        assertEquals(24, m2.chipHorizontalPaddingPx)

        val m3 = InlineAutofillPolicy.computeMetrics(3f)
        assertEquals(144, m3.minWidthPx)
        assertEquals(720, m3.maxWidthPx)
        assertEquals(96, m3.minHeightPx)
        assertEquals(120, m3.maxHeightPx)
        assertEquals(36, m3.chipHorizontalPaddingPx)

        for (invalid in listOf(0f, -2f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            val clamped = InlineAutofillPolicy.computeMetrics(invalid)
            assertEquals(m1, clamped)
            assertTrue(clamped.minWidthPx in 1..clamped.maxWidthPx)
            assertTrue(clamped.minHeightPx in 1..clamped.maxHeightPx)
            assertTrue(clamped.chipHorizontalPaddingPx >= 1)
        }
    }

    @Test
    fun shouldShowStrip_respectsOverlayComposingDrawerAndPanel() {
        assertTrue(
            InlineAutofillPolicy.shouldShowStrip(
                hasItems = true,
                isOverlayMode = false,
                isComposing = false,
                drawerOpen = false,
                activePanel = KeyboardPanel.PRIMARY
            )
        )
        assertTrue(
            InlineAutofillPolicy.shouldShowStrip(
                hasItems = true,
                isOverlayMode = false,
                isComposing = false,
                drawerOpen = false,
                activePanel = KeyboardPanel.NUMBER
            )
        )

        assertFalse(
            InlineAutofillPolicy.shouldShowStrip(
                hasItems = false,
                isOverlayMode = false,
                isComposing = false,
                drawerOpen = false,
                activePanel = KeyboardPanel.PRIMARY
            )
        )
        assertFalse(
            InlineAutofillPolicy.shouldShowStrip(
                hasItems = true,
                isOverlayMode = true,
                isComposing = false,
                drawerOpen = false,
                activePanel = KeyboardPanel.PRIMARY
            )
        )
        assertFalse(
            InlineAutofillPolicy.shouldShowStrip(
                hasItems = true,
                isOverlayMode = false,
                isComposing = true,
                drawerOpen = false,
                activePanel = KeyboardPanel.PRIMARY
            )
        )
        assertFalse(
            InlineAutofillPolicy.shouldShowStrip(
                hasItems = true,
                isOverlayMode = false,
                isComposing = false,
                drawerOpen = true,
                activePanel = KeyboardPanel.PRIMARY
            )
        )

        val hiddenPanels = listOf(
            KeyboardPanel.SYMBOL,
            KeyboardPanel.CLIPBOARD,
            KeyboardPanel.SKETCH,
            KeyboardPanel.VOICE
        )
        for (hiddenPanel in hiddenPanels) {
            assertFalse(
                InlineAutofillPolicy.shouldShowStrip(
                    hasItems = true,
                    isOverlayMode = false,
                    isComposing = false,
                    drawerOpen = false,
                    activePanel = hiddenPanel
                )
            )
        }
    }

    @Test
    fun sessionTracker_preservesOrderAcrossOutOfOrderAndNullInflations() {
        val tracker = InlineAutofillSessionTracker<String>()
        val gen = tracker.beginResponse(3)

        assertEquals(listOf("third"), tracker.onItemInflated(gen, 2, "third"))
        assertEquals(listOf("first", "third"), tracker.onItemInflated(gen, 0, "first"))
        assertEquals(listOf("first", "second", "third"), tracker.onItemInflated(gen, 1, "second"))
        assertEquals(listOf("first", "second", "third"), tracker.items)

        val gen2 = tracker.beginResponse(3)
        assertTrue(tracker.items.isEmpty())
        assertEquals(listOf("c"), tracker.onItemInflated(gen2, 2, "c"))
        assertEquals(listOf("c"), tracker.onItemInflated(gen2, 1, null))
        assertEquals(listOf("a", "c"), tracker.onItemInflated(gen2, 0, "a"))
    }

    @Test
    fun sessionTracker_rejectsStaleGenerationsAndClearsImmediately() {
        val tracker = InlineAutofillSessionTracker<String>()
        val gen1 = tracker.beginResponse(2)
        assertEquals(listOf("item0"), tracker.onItemInflated(gen1, 0, "item0"))

        val gen2 = tracker.beginResponse(1)
        assertNull(tracker.onItemInflated(gen1, 1, "stale1"))
        assertTrue(tracker.items.isEmpty())

        assertEquals(listOf("fresh"), tracker.onItemInflated(gen2, 0, "fresh"))
        val clearedGen = tracker.clear()
        assertTrue(clearedGen > gen2)
        assertTrue(tracker.items.isEmpty())
        assertNull(tracker.onItemInflated(gen2, 0, "staleFresh"))

        tracker.beginResponse(0)
        assertTrue(tracker.items.isEmpty())
    }
}
