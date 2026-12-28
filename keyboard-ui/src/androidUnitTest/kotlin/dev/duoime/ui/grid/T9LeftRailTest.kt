// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import dev.duoime.core.layout.BuiltInLayouts
import dev.duoime.core.layout.resolveT9DynamicRailSymbols
import dev.duoime.core.model.FieldKind
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class T9LeftRailTest {

    @Test
    fun dynamicIdleSymbolsAdaptToFieldKindAndUsageCountsWhileSizingIdleRowsCleanly() {
        val t9Idle = BuiltInLayouts.t9(isComposing = false)
        val textSymbols = resolveT9DynamicRailSymbols(t9Idle, FieldKind.TEXT, emptyMap())
        val termSymbols = resolveT9DynamicRailSymbols(t9Idle, FieldKind.TERMINAL, emptyMap())
        assertTrue(textSymbols.size >= 12)
        assertFalse(textSymbols.contains("、"))
        assertFalse(textSymbols.contains("！"))
        assertEquals(listOf("/", "-", "_"), termSymbols.take(3))

        val promoted = resolveT9DynamicRailSymbols(t9Idle, FieldKind.TERMINAL, mapOf("|" to 6))
        assertEquals("|", promoted.first())

        assertEquals(MIN_T9_IDLE_ITEM_HEIGHT_DP, resolveT9IdleSymbolItemHeightDp(60f), 0.01f)
        assertEquals(MAX_T9_IDLE_ITEM_HEIGHT_DP, resolveT9IdleSymbolItemHeightDp(300f), 0.01f)
        assertEquals(134f / 3.35f, resolveT9IdleSymbolItemHeightDp(134f), 0.05f)

        val chipSemantics = SemanticsConfiguration().apply {
            applyT9IdleSymbolChipSemantics("/")
        }
        assertEquals(listOf("/"), chipSemantics[SemanticsProperties.ContentDescription])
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
                keyId = "t9_idle_dyn_/",
                tracker = tracker,
                minVisibleMsProvider = { 260L },
                onVisualChanged = { visualChanges++ }
            )
        }
        runCurrent()

        val shortPress = PressInteraction.Press(Offset.Zero)
        interactionSource.emit(shortPress)
        runCurrent()
        assertTrue(tracker.isStamped("t9_idle_dyn_/"))
        assertEquals(1, visualChanges)

        nowMs += 40L
        interactionSource.emit(PressInteraction.Release(shortPress))
        runCurrent()
        assertTrue(tracker.isStamped("t9_idle_dyn_/"))

        advanceTimeBy(219L)
        runCurrent()
        assertTrue(tracker.isStamped("t9_idle_dyn_/"))

        advanceTimeBy(1L)
        runCurrent()
        assertFalse(tracker.isStamped("t9_idle_dyn_/"))
        assertEquals(2, visualChanges)

        val cancelledPress = PressInteraction.Press(Offset.Zero)
        interactionSource.emit(cancelledPress)
        runCurrent()
        assertTrue(tracker.isStamped("t9_idle_dyn_/"))
        interactionSource.emit(PressInteraction.Cancel(cancelledPress))
        runCurrent()
        assertFalse(tracker.isStamped("t9_idle_dyn_/"))

        collectorJob.cancel()
        runCurrent()
    }
}
