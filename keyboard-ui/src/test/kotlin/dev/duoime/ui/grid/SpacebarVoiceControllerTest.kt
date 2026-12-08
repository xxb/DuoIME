// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SpacebarVoiceControllerTest {

    @Test
    fun holdForThresholdActivatesAndReleaseCommits() = runTest {
        val activations = mutableListOf<Pair<Long, Int>>()
        val cancelZones = mutableListOf<Boolean>()
        var aborts = 0
        val controller = SpacebarVoiceController(
            scope = this,
            isStillEligible = { true },
            onActivated = { pid, idx -> activations += pid to idx },
            onCancelZoneChanged = { cancelZones += it },
            onAborted = { aborts++ }
        )

        assertTrue(controller.onPointerDown(pointerId = 1L, keyIndex = 3, x = 200f, y = 400f, eligible = true))
        assertTrue(controller.isArming)
        assertFalse(controller.isActive)

        advanceTimeBy(SPACEBAR_VOICE_HOLD_THRESHOLD_MS - 1L)
        runCurrent()
        assertTrue(activations.isEmpty())

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(listOf(1L to 3), activations)
        assertTrue(controller.isActive)
        assertTrue(controller.isActiveKey(3))

        assertEquals(SpacebarVoiceUpOutcome.COMMITTED, controller.onPointerUp(1L))
        assertFalse(controller.isActive)
        assertEquals(0, aborts)
        assertEquals(listOf(false), cancelZones)
    }

    @Test
    fun earlyLiftReturnsReleasedBeforeActivationWithoutStartingVoice() = runTest {
        var activated = 0
        val controller = SpacebarVoiceController(
            scope = this,
            isStillEligible = { true },
            onActivated = { _, _ -> activated++ },
            onCancelZoneChanged = {},
            onAborted = {}
        )

        assertTrue(controller.onPointerDown(pointerId = 2L, keyIndex = 1, x = 100f, y = 200f, eligible = true))
        advanceTimeBy(150L)
        assertEquals(SpacebarVoiceUpOutcome.RELEASED_BEFORE_ACTIVATION, controller.onPointerUp(2L))

        advanceTimeBy(500L)
        runCurrent()
        assertEquals(0, activated)
        assertFalse(controller.isActive)
    }

    @Test
    fun horizontalDragOrVerticalFlickBeforeThresholdCancelsArmingSoScrubOrT9ZeroWins() = runTest {
        var activated = 0
        val controller = SpacebarVoiceController(
            scope = this,
            isStillEligible = { true },
            onActivated = { _, _ -> activated++ },
            onCancelZoneChanged = {},
            onAborted = {}
        )

        // Horizontal drag >= 18dp (density 2f -> 36px) cancels arming
        assertTrue(controller.onPointerDown(pointerId = 1L, keyIndex = 0, x = 100f, y = 200f, eligible = true))
        assertFalse(controller.onPointerMove(pointerId = 1L, x = 136f, y = 200f, density = 2f))
        assertFalse(controller.isArming)
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(0, activated)

        // Vertical upward flick >= 18dp (T9 "0") cancels arming
        assertTrue(controller.onPointerDown(pointerId = 2L, keyIndex = 0, x = 100f, y = 200f, eligible = true))
        assertFalse(controller.onPointerMove(pointerId = 2L, x = 100f, y = 160f, density = 2f))
        assertFalse(controller.isArming)
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(0, activated)
    }

    @Test
    fun slideUpEntersCancelZoneWithHysteresisAndReleaseCancels() = runTest {
        val cancelTransitions = mutableListOf<Boolean>()
        val controller = SpacebarVoiceController(
            scope = this,
            isStillEligible = { true },
            onActivated = { _, _ -> },
            onCancelZoneChanged = { cancelTransitions += it },
            onAborted = {}
        )

        controller.onPointerDown(pointerId = 7L, keyIndex = 2, x = 200f, y = 500f, eligible = true)
        advanceTimeBy(SPACEBAR_VOICE_HOLD_THRESHOLD_MS)
        runCurrent()
        assertTrue(controller.isActive)

        // Move up 40dp (below 48dp threshold at density 2f -> 80px < 96px): stays normal
        assertTrue(controller.onPointerMove(pointerId = 7L, x = 200f, y = 420f, density = 2f))
        assertFalse(controller.isCancelling)

        // Move up 50dp (100px >= 96px): enters cancel zone
        assertTrue(controller.onPointerMove(pointerId = 7L, x = 200f, y = 400f, density = 2f))
        assertTrue(controller.isCancelling)
        assertEquals(listOf(true), cancelTransitions)

        // Small jitter down to 40dp (80px >= 72px exit threshold): stays in cancel zone
        assertTrue(controller.onPointerMove(pointerId = 7L, x = 200f, y = 420f, density = 2f))
        assertTrue(controller.isCancelling)

        // Slide back down to 30dp (60px < 72px): exits cancel zone
        assertTrue(controller.onPointerMove(pointerId = 7L, x = 200f, y = 440f, density = 2f))
        assertFalse(controller.isCancelling)
        assertEquals(listOf(true, false), cancelTransitions)

        // Re-enter cancel zone and release -> CANCELLED
        assertTrue(controller.onPointerMove(pointerId = 7L, x = 200f, y = 390f, density = 2f))
        assertEquals(SpacebarVoiceUpOutcome.CANCELLED, controller.onPointerUp(7L))
        assertFalse(controller.isActive)
        assertFalse(controller.isCancelling)
    }

    @Test
    fun systemCancelOrGridResetAlwaysAbortsActivePushToTalkNeverSticks() = runTest {
        var aborts = 0
        val cancelTransitions = mutableListOf<Boolean>()
        val controller = SpacebarVoiceController(
            scope = this,
            isStillEligible = { true },
            onActivated = { _, _ -> },
            onCancelZoneChanged = { cancelTransitions += it },
            onAborted = { aborts++ }
        )

        // Pointer cancel while active triggers abort
        controller.onPointerDown(pointerId = 9L, keyIndex = 1, x = 100f, y = 400f, eligible = true)
        advanceTimeBy(SPACEBAR_VOICE_HOLD_THRESHOLD_MS)
        runCurrent()
        assertTrue(controller.isActive)
        assertTrue(controller.onPointerCancel(9L))
        assertEquals(1, aborts)
        assertFalse(controller.isActive)
        // Idempotent second cancel does not double-abort
        assertFalse(controller.onPointerCancel(9L))
        assertEquals(1, aborts)

        // cancelAll() (e.g., grid disabled / disposed / layout reset) aborts active PTT and clears cancel state
        controller.onPointerDown(pointerId = 10L, keyIndex = 1, x = 100f, y = 400f, eligible = true)
        advanceTimeBy(SPACEBAR_VOICE_HOLD_THRESHOLD_MS)
        runCurrent()
        controller.onPointerMove(pointerId = 10L, x = 100f, y = 280f, density = 2f)
        assertTrue(controller.isCancelling)
        assertTrue(controller.cancelAll())
        assertEquals(2, aborts)
        assertFalse(controller.isActive)
        assertFalse(controller.isCancelling)
        assertEquals(listOf(true, false), cancelTransitions)
    }

    @Test
    fun ineligibleStateAtDownOrTimerFirePreventsActivation() = runTest {
        var eligibleNow = true
        var activated = 0
        val controller = SpacebarVoiceController(
            scope = this,
            isStillEligible = { eligibleNow },
            onActivated = { _, _ -> activated++ },
            onCancelZoneChanged = {},
            onAborted = {}
        )

        // Ineligible at down
        assertFalse(controller.onPointerDown(pointerId = 1L, keyIndex = 0, x = 100f, y = 200f, eligible = false))
        assertFalse(controller.isArming)

        // Becomes ineligible mid-arming (e.g., composing or chord modifier activated)
        assertTrue(controller.onPointerDown(pointerId = 2L, keyIndex = 0, x = 100f, y = 200f, eligible = true))
        eligibleNow = false
        advanceTimeBy(SPACEBAR_VOICE_HOLD_THRESHOLD_MS)
        runCurrent()
        assertEquals(0, activated)
        assertFalse(controller.isActive)
    }
}
