// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.layout.KeySpec
import dev.duoime.core.model.KeyAction
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OrderedKeyDispatcherTest {

    private fun letterAction(ch: Char): KeyAction = KeyAction.Engine(KeyCodes.keysymForChar(ch))

    private fun keySpec(action: KeyAction, repeatable: Boolean = false, enabled: Boolean = true): KeySpec = KeySpec(
        id = "k_${action.hashCode()}",
        label = "k",
        action = action,
        repeatable = repeatable,
        enabled = enabled
    )

    @Test
    fun twoAndThreeKeyRolloverEmitInTouchDownOrder() = runTest {
        val dispatched = mutableListOf<KeyAction>()
        val dispatcher = OrderedKeyDispatcher(
            scope = this,
            onDispatch = dispatched::add,
            clockMs = { testScheduler.currentTime }
        )

        // Two-key rollover: A down, B down, B up, A up -> A, B
        dispatcher.onPointerDown(1L)
        advanceTimeBy(20L)
        dispatcher.onPointerDown(2L)
        advanceTimeBy(30L)
        dispatcher.onPointerUp(2L, letterAction('b'))
        assertTrue(dispatched.isEmpty())

        advanceTimeBy(20L)
        dispatcher.onPointerUp(1L, letterAction('a'))
        assertEquals(listOf(letterAction('a'), letterAction('b')), dispatched)

        // Three-key rollover: A down, B down, C down, C up, B up, A up -> A, B, C
        dispatched.clear()
        dispatcher.onPointerDown(1L)
        advanceTimeBy(15L)
        dispatcher.onPointerDown(2L)
        advanceTimeBy(15L)
        dispatcher.onPointerDown(3L)
        advanceTimeBy(10L)
        dispatcher.onPointerUp(3L, letterAction('c'))
        advanceTimeBy(10L)
        dispatcher.onPointerUp(2L, letterAction('b'))
        assertTrue(dispatched.isEmpty())

        advanceTimeBy(10L)
        dispatcher.onPointerUp(1L, letterAction('a'))
        assertEquals(listOf(letterAction('a'), letterAction('b'), letterAction('c')), dispatched)
    }

    @Test
    fun shared200msTimeoutFlushesBufferedFromFirstUpAndNeverDropsLateBlocker() = runTest {
        val dispatched = mutableListOf<KeyAction>()
        val dispatcher = OrderedKeyDispatcher(
            scope = this,
            onDispatch = dispatched::add,
            clockMs = { testScheduler.currentTime }
        )

        // t=0: A down; t=30: B down; t=50: B up (deadline = 250)
        dispatcher.onPointerDown(1L)
        advanceTimeBy(30L)
        dispatcher.onPointerDown(2L)
        advanceTimeBy(20L)
        dispatcher.onPointerUp(2L, letterAction('b'))
        runCurrent()
        assertTrue(dispatched.isEmpty())

        // t=100: C down; t=120: C up -> must NOT extend deadline beyond t=250
        advanceTimeBy(50L)
        dispatcher.onPointerDown(3L)
        advanceTimeBy(20L)
        dispatcher.onPointerUp(3L, letterAction('c'))
        runCurrent()
        assertTrue(dispatched.isEmpty())

        // t=249: still buffered
        advanceTimeBy(129L)
        runCurrent()
        assertTrue(dispatched.isEmpty())

        // t=250: shared deadline flushes [B, C]
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(listOf(letterAction('b'), letterAction('c')), dispatched)

        // t=310: late A lifts -> still commits cleanly instead of being dropped
        advanceTimeBy(60L)
        dispatcher.onPointerUp(1L, letterAction('a'))
        assertEquals(listOf(letterAction('b'), letterAction('c'), letterAction('a')), dispatched)
    }

    @Test
    fun restingThumbFlickArmedAndLongPressSkipBlockingWithoutDroppingBlocker() = runTest {
        val dispatched = mutableListOf<KeyAction>()
        val dispatcher = OrderedKeyDispatcher(
            scope = this,
            onDispatch = dispatched::add,
            clockMs = { testScheduler.currentTime }
        )

        // 1) Resting thumb >= 380ms at B up -> B commits immediately, late A still commits on lift
        dispatcher.onPointerDown(1L)
        advanceTimeBy(360L)
        dispatcher.onPointerDown(2L)
        advanceTimeBy(20L) // t=380 -> elapsed 380ms
        dispatcher.onPointerUp(2L, letterAction('b'))
        assertEquals(listOf(letterAction('b')), dispatched)
        dispatcher.onPointerUp(1L, letterAction('a'))
        assertEquals(listOf(letterAction('b'), letterAction('a')), dispatched)

        // 2) Flick-armed A does not block B; A later commits flick action
        dispatched.clear()
        dispatcher.onPointerDown(1L)
        dispatcher.setPointerFlickArmed(1L, armed = true)
        advanceTimeBy(20L)
        dispatcher.onPointerDown(2L)
        advanceTimeBy(20L)
        dispatcher.onPointerUp(2L, letterAction('b'))
        assertEquals(listOf(letterAction('b')), dispatched)
        dispatcher.onPointerUp(1L, KeyAction.Text("1"))
        assertEquals(listOf(letterAction('b'), KeyAction.Text("1")), dispatched)

        // 3) Long-pressed A does not block B; A later commits secondary symbol
        dispatched.clear()
        dispatcher.onPointerDown(1L)
        dispatcher.markPointerLongPressed(1L)
        advanceTimeBy(20L)
        dispatcher.onPointerDown(2L)
        advanceTimeBy(20L)
        dispatcher.onPointerUp(2L, letterAction('b'))
        assertEquals(listOf(letterAction('b')), dispatched)
        dispatcher.onPointerUp(1L, KeyAction.Text("@"))
        assertEquals(listOf(letterAction('b'), KeyAction.Text("@")), dispatched)
    }

    @Test
    fun abortedOrCancelledBlockerDrainsBufferedEntriesImmediately() = runTest {
        val dispatched = mutableListOf<KeyAction>()
        val dispatcher = OrderedKeyDispatcher(
            scope = this,
            onDispatch = dispatched::add,
            clockMs = { testScheduler.currentTime }
        )

        dispatcher.onPointerDown(1L)
        dispatcher.onPointerDown(2L)
        dispatcher.onPointerDown(3L)
        dispatcher.onPointerUp(2L, letterAction('b'))
        dispatcher.onPointerUp(3L, letterAction('c'))
        assertTrue(dispatched.isEmpty())

        // Sideways abort or cancel on A immediately drains B, C
        dispatcher.onPointerCancelled(1L)
        assertEquals(listOf(letterAction('b'), letterAction('c')), dispatched)

        // Timer job was cancelled; advancing time emits nothing further
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(listOf(letterAction('b'), letterAction('c')), dispatched)
    }

    @Test
    fun backspacePreFlushEnterSpaceShiftAndNonGridBarriersFlushBeforeExecuting() = runTest {
        val trace = mutableListOf<Any>()
        val dispatcher = OrderedKeyDispatcher(
            scope = this,
            onDispatch = { trace += it },
            clockMs = { testScheduler.currentTime }
        )

        // 1) Backspace touch-down calls onBarrierDown() BEFORE beginKeyHold(token)
        dispatcher.onPointerDown(1L) // A still held
        dispatcher.onPointerDown(2L)
        dispatcher.onPointerUp(2L, letterAction('b'))
        assertTrue(trace.isEmpty())

        dispatcher.onBarrierDown()
        trace += "beginKeyHold:1"
        trace += "endKeyHold:1"
        dispatcher.onPointerUp(3L, KeyAction.Backspace)
        assertEquals(
            listOf<Any>(
                letterAction('b'),
                "beginKeyHold:1",
                "endKeyHold:1",
                KeyAction.Backspace
            ),
            trace
        )
        dispatcher.onPointerCancelled(1L)

        // 2) Enter / Space / Shift flush buffered letters before barrier action
        for (barrier in listOf(KeyAction.Enter, KeyAction.Space, KeyAction.Shift)) {
            trace.clear()
            dispatcher.onPointerDown(1L)
            dispatcher.onPointerDown(2L)
            dispatcher.onPointerUp(2L, letterAction('b'))
            dispatcher.onBarrierDown()
            dispatcher.onPointerUp(3L, barrier)
            assertEquals(listOf<Any>(letterAction('b'), barrier), trace)
            dispatcher.onPointerCancelled(1L)
        }

        // 3) Non-grid surface callback barrier flush before candidate pick / rail tap
        trace.clear()
        dispatcher.onPointerDown(1L)
        dispatcher.onPointerDown(2L)
        dispatcher.onPointerUp(2L, letterAction('b'))
        dispatcher.flushBuffered()
        trace += "selectCandidate:0"
        assertEquals(listOf<Any>(letterAction('b'), "selectCandidate:0"), trace)
    }

    @Test
    fun flushOnHideResetDisableDisposeNeverDropsCompletedTapsAndIsReentrantSafe() = runTest {
        val dispatched = mutableListOf<KeyAction>()
        lateinit var dispatcher: OrderedKeyDispatcher
        dispatcher = OrderedKeyDispatcher(
            scope = this,
            onDispatch = { action ->
                dispatched += action
                // Re-entrant flush while dispatching must never throw or duplicate
                dispatcher.flushBuffered()
            },
            clockMs = { testScheduler.currentTime }
        )

        dispatcher.onPointerDown(1L)
        dispatcher.onPointerDown(2L)
        dispatcher.onPointerDown(3L)
        dispatcher.onPointerUp(2L, letterAction('b'))
        dispatcher.onPointerUp(3L, letterAction('c'))

        // Layout reset / disable / hide / dispose invokes flushBuffered()
        dispatcher.flushBuffered()
        assertEquals(listOf(letterAction('b'), letterAction('c')), dispatched)

        // Unreleased pointer 1 is now detached and must not stall later taps
        dispatcher.onPointerDown(4L)
        dispatcher.onPointerUp(4L, letterAction('d'))
        assertEquals(listOf(letterAction('b'), letterAction('c'), letterAction('d')), dispatched)

        // Static typing-key classification excludes repeatable and non-typing keys
        assertTrue(OrderedKeyDispatcher.isTypingKey(keySpec(letterAction('a'))))
        assertTrue(OrderedKeyDispatcher.isTypingKey(keySpec(KeyAction.Text("!"))))
        assertFalse(OrderedKeyDispatcher.isTypingKey(keySpec(letterAction('a'), repeatable = true)))
        assertFalse(OrderedKeyDispatcher.isTypingKey(keySpec(KeyAction.Backspace, repeatable = true)))
        assertFalse(OrderedKeyDispatcher.isTypingKey(keySpec(KeyAction.Space)))
        assertFalse(OrderedKeyDispatcher.isTypingKey(keySpec(KeyAction.Enter)))
    }
}
