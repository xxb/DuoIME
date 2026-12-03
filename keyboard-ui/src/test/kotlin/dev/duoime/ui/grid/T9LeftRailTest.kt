// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import dev.duoime.core.model.FieldKind
import dev.duoime.ui.R
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class T9LeftRailTest {

    @Test
    fun idlePagesAlwaysProvideThreeSymbolsAndDistinctTerminalCliPageTwo() {
        assertEquals(listOf("，", "。", "？"), resolveT9IdleSymbols(page = 0, fieldKind = FieldKind.TEXT))
        assertEquals(listOf("，", "。", "？"), resolveT9IdleSymbols(page = 0, fieldKind = FieldKind.TERMINAL))

        val normalPageTwo = resolveT9IdleSymbols(page = 1, fieldKind = FieldKind.TEXT)
        val terminalPageTwo = resolveT9IdleSymbols(page = 1, fieldKind = FieldKind.TERMINAL)
        assertEquals(3, normalPageTwo.size)
        assertEquals(listOf("：", "；", "…"), normalPageTwo)
        assertEquals(3, terminalPageTwo.size)
        assertEquals(listOf("/", "-", "_"), terminalPageTwo)

        // Out-of-range page numbers normalize cleanly to page 0
        assertEquals(0, normalizeT9IdleSymbolPage(-1))
        assertEquals(0, normalizeT9IdleSymbolPage(2))
        assertEquals("1/2", formatT9IdlePageToggleLabel(0))
        assertEquals("2/2", formatT9IdlePageToggleLabel(1))
    }

    @Test
    fun talkBackStringResourcesAndSemanticsReflectPageAndFieldKind() {
        val textP0Res = resolveT9RailPageToggleDescRes(page = 0, fieldKind = FieldKind.TEXT)
        val termP0Res = resolveT9RailPageToggleDescRes(page = 0, fieldKind = FieldKind.TERMINAL)
        val textP1Res = resolveT9RailPageToggleDescRes(page = 1, fieldKind = FieldKind.TEXT)

        assertEquals(R.string.duo_t9_rail_page_toggle_to_more, textP0Res)
        assertEquals(R.string.duo_t9_rail_page_toggle_to_cli, termP0Res)
        assertEquals(R.string.duo_t9_rail_page_toggle_to_primary, textP1Res)
        assertNotEquals(textP0Res, termP0Res)

        val chipSemantics = SemanticsConfiguration().apply {
            applyT9IdleSymbolChipSemantics("/")
        }
        assertEquals(listOf("/"), chipSemantics[SemanticsProperties.ContentDescription])

        val toggleSemantics = SemanticsConfiguration().apply {
            applyT9RailPageToggleSemantics("Terminal symbols, page 1 of 2")
        }
        assertEquals(
            listOf("Terminal symbols, page 1 of 2"),
            toggleSemantics[SemanticsProperties.ContentDescription]
        )
    }

    @Test
    fun interactionSourceStampsReuse260MsMinVisibleRetentionAndClearCleanly() = runTest {
        var nowMs = 1_000L
        var visualChanges = 0
        val tracker = KeycapStampTracker(
            scope = this,
            onVisualChanged = { visualChanges++ },
            clockMs = { nowMs }
        )
        val interactionSource = MutableInteractionSource()
        val collectorJob = launch {
            collectInteractionSourceStamps(
                interactionSource = interactionSource,
                keyId = "t9_idle_p0_0",
                tracker = tracker,
                minVisibleMsProvider = { 260L },
                onVisualChanged = { visualChanges++ }
            )
        }
        runCurrent()

        // Short tap retains stamp until max(upTime, downTime + 260 ms)
        val shortPress = PressInteraction.Press(Offset.Zero)
        interactionSource.emit(shortPress)
        runCurrent()
        assertTrue(tracker.isStamped("t9_idle_p0_0"))
        assertEquals(1, visualChanges)

        nowMs += 40L
        interactionSource.emit(PressInteraction.Release(shortPress))
        runCurrent()
        assertTrue(tracker.isStamped("t9_idle_p0_0"))

        advanceTimeBy(219L)
        runCurrent()
        assertTrue(tracker.isStamped("t9_idle_p0_0"))

        advanceTimeBy(1L)
        runCurrent()
        assertFalse(tracker.isStamped("t9_idle_p0_0"))
        assertEquals(2, visualChanges)

        // Cancelled press clears immediately
        val cancelledPress = PressInteraction.Press(Offset.Zero)
        interactionSource.emit(cancelledPress)
        runCurrent()
        assertTrue(tracker.isStamped("t9_idle_p0_0"))
        interactionSource.emit(PressInteraction.Cancel(cancelledPress))
        runCurrent()
        assertFalse(tracker.isStamped("t9_idle_p0_0"))

        collectorJob.cancel()
        runCurrent()
    }
}
