// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.ui.theme.DuoThemePreset
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class KeycapStampTrackerTest {

    @Test
    fun shortTapStaysStampedUntilMinVisibleDurationThenExpires() = runTest {
        var nowMs = 1_000L
        var visualChanges = 0
        val tracker = KeycapStampTracker(
            scope = this,
            onVisualChanged = { visualChanges++ },
            clockMs = { nowMs }
        )

        assertTrue(tracker.onPointerDown(1L, "key_a", minVisibleMs = 260L))
        assertTrue(tracker.isStamped("key_a"))
        assertTrue(tracker.hasActiveStamps)

        nowMs += 60L // released after 60 ms -> 200 ms remaining
        assertFalse(tracker.onPointerUp(1L, minVisibleMs = 260L))
        assertTrue(tracker.isStamped("key_a"))
        assertEquals(0, visualChanges)

        advanceTimeBy(199L)
        runCurrent()
        assertTrue(tracker.isStamped("key_a"))
        assertEquals(0, visualChanges)

        advanceTimeBy(1L)
        runCurrent()
        assertFalse(tracker.isStamped("key_a"))
        assertFalse(tracker.hasActiveStamps)
        assertEquals(1, visualChanges)
    }

    @Test
    fun longPressClearsSynchronouslyOnLiftWithoutSchedulingTimer() = runTest {
        var nowMs = 5_000L
        var visualChanges = 0
        val tracker = KeycapStampTracker(
            scope = this,
            onVisualChanged = { visualChanges++ },
            clockMs = { nowMs }
        )

        assertTrue(tracker.onPointerDown(1L, "key_q", minVisibleMs = 260L))
        nowMs += 300L
        assertTrue(tracker.onPointerUp(1L, minVisibleMs = 260L))
        assertFalse(tracker.isStamped("key_q"))
        assertFalse(tracker.hasActiveStamps)

        advanceTimeBy(500L)
        runCurrent()
        assertEquals(0, visualChanges)
    }

    @Test
    fun rapidRetapMultiTouchSameKeyAndDistinctKeysWorkCleanly() = runTest {
        var nowMs = 100L
        var visualChanges = 0
        val tracker = KeycapStampTracker(
            scope = this,
            onVisualChanged = { visualChanges++ },
            clockMs = { nowMs }
        )

        // Rapid re-tap on same key_id cancels first timer and extends from second touch
        tracker.onPointerDown(1L, "key_a", minVisibleMs = 260L)
        nowMs += 40L
        tracker.onPointerUp(1L, minVisibleMs = 260L) // expires at t=360
        advanceTimeBy(100L)
        nowMs += 100L
        tracker.onPointerDown(2L, "key_a", minVisibleMs = 260L)
        nowMs += 40L
        tracker.onPointerUp(2L, minVisibleMs = 260L) // expires at t=500

        advanceTimeBy(120L) // t=360: old timer was cancelled -> still stamped!
        runCurrent()
        assertTrue(tracker.isStamped("key_a"))
        assertEquals(0, visualChanges)

        advanceTimeBy(100L) // t=500: second timer fires
        runCurrent()
        assertFalse(tracker.isStamped("key_a"))
        assertEquals(1, visualChanges)

        // Two simultaneous pointers on the same key_id + distinct pointer on key_b
        tracker.onPointerDown(10L, "space", minVisibleMs = 260L)
        tracker.onPointerDown(11L, "space", minVisibleMs = 260L)
        tracker.onPointerDown(12L, "key_b", minVisibleMs = 260L)
        nowMs += 300L
        assertFalse(tracker.onPointerUp(10L, minVisibleMs = 260L))
        assertTrue("Second held pointer keeps space stamped", tracker.isStamped("space"))
        assertTrue(tracker.onPointerUp(11L, minVisibleMs = 260L))
        assertFalse(tracker.isStamped("space"))
        assertTrue(tracker.isStamped("key_b"))
        tracker.onPointerCancel(12L)
        assertFalse(tracker.hasActiveStamps)
    }

    @Test
    fun zeroDurationDisablesStampingAndThemeResolutionGatesStrictlyOnEink() {
        assertEquals(
            KeyboardPrefs.DEFAULT_EINK_KEYCAP_STAMP_MS,
            resolveEffectiveEinkKeycapStampMs(DuoThemePreset.EINK, KeyboardPrefs.DEFAULT_EINK_KEYCAP_STAMP_MS)
        )
        assertEquals(0L, resolveEffectiveEinkKeycapStampMs(DuoThemePreset.EINK, 0L))
        assertEquals(0L, resolveEffectiveEinkKeycapStampMs(DuoThemePreset.DARK, 260L))
        assertEquals(0L, resolveEffectiveEinkKeycapStampMs(DuoThemePreset.LIGHT, 260L))

        val noOpTracker = KeycapStampTracker(
            scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Job()),
            onVisualChanged = {}
        )
        assertFalse(noOpTracker.onPointerDown(1L, "key_a", minVisibleMs = 0L))
        assertFalse(noOpTracker.hasActiveStamps)
        assertFalse(noOpTracker.isStamped("key_a"))

        // Border width clamps to min(2.dp, min(hGap, vGap) / 2)
        assertEquals(4f, computeKeycapStampBorderWidthPx(hGapPx = 8f, vGapPx = 12f, density = 2f), 0.001f)
        assertEquals(2f, computeKeycapStampBorderWidthPx(hGapPx = 4f, vGapPx = 12f, density = 2f), 0.001f)
        assertEquals(0f, computeKeycapStampBorderWidthPx(hGapPx = 0f, vGapPx = 8f, density = 2f), 0.001f)
    }

    @Test
    fun lifecycleHideCancelsPendingStampsAndAllowsSubsequentTapsAfterResume() = runTest {
        var nowMs = 1_000L
        var visualChanges = 0
        val tracker = KeycapStampTracker(
            scope = this,
            onVisualChanged = { visualChanges++ },
            clockMs = { nowMs }
        )
        val lifecycleOwner = object : androidx.lifecycle.LifecycleOwner {
            val registry = LifecycleRegistry.createUnsafe(this)
            override val lifecycle: Lifecycle
                get() = registry
        }
        lifecycleOwner.registry.currentState = Lifecycle.State.RESUMED
        val observer = bindKeycapStampLifecycle(lifecycleOwner.lifecycle) {
            if (tracker.clearAll()) {
                visualChanges++
            }
        }

        tracker.onPointerDown(1L, "key_a", minVisibleMs = 260L)
        nowMs += 40L
        tracker.onPointerUp(1L, minVisibleMs = 260L)
        assertTrue(tracker.hasActiveStamps)

        // Overlay / IME hide drives Lifecycle.State.CREATED -> ON_PAUSE clears stamps & cancels timer
        lifecycleOwner.registry.currentState = Lifecycle.State.CREATED
        assertFalse(tracker.hasActiveStamps)
        assertFalse(tracker.isStamped("key_a"))
        assertEquals(1, visualChanges)

        // Cancelled timer never fires again after hide
        advanceTimeBy(400L)
        runCurrent()
        assertEquals(1, visualChanges)

        // Resuming allows normal stamping again
        lifecycleOwner.registry.currentState = Lifecycle.State.RESUMED
        assertTrue(tracker.onPointerDown(2L, "key_b", minVisibleMs = 260L))
        nowMs += 50L
        tracker.onPointerUp(2L, minVisibleMs = 260L)
        advanceTimeBy(210L)
        runCurrent()
        assertFalse(tracker.isStamped("key_b"))
        assertEquals(2, visualChanges)

        lifecycleOwner.lifecycle.removeObserver(observer)
    }
}
