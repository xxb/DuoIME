// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.EngineKeyEvent
import dev.duoime.core.engine.InputEngine
import dev.duoime.core.engine.InputSink
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyProcessResult
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.Language
import dev.duoime.core.model.SinkCapabilities
import dev.duoime.engine.lite.LiteInputEngine
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BackspaceHoldBrakeTest {

    private class RecordingSink : InputSink {
        override val capabilities: SinkCapabilities = SinkCapabilities.STANDARD_IME
        val committed = mutableListOf<String>()
        var deleteBackwardCalls: Int = 0
        val sentKeys = mutableListOf<Pair<Int, Int>>()

        override fun commitText(text: CharSequence) {
            committed.add(text.toString())
        }

        override fun setComposing(text: CharSequence?) = Unit

        override fun deleteBackward(count: Int) {
            deleteBackwardCalls += count
        }

        override fun sendKey(keyCode: Int, metaState: Int) {
            sentKeys.add(keyCode to metaState)
        }

        override fun performEditorAction(action: Int) = Unit
    }

    private class SyntheticConfirmedPrefixEngine : InputEngine {
        private var prefixActive = true
        private val _state = MutableStateFlow(
            EngineSnapshot(
                preedit = "妈",
                composingText = "妈",
                isComposing = true
            )
        )
        override val state: StateFlow<EngineSnapshot> = _state

        override fun onKey(event: EngineKeyEvent): KeyProcessResult {
            if (event.keysym == KeyCodes.KEYSYM_BACKSPACE && prefixActive) {
                prefixActive = false
                _state.value = EngineSnapshot.EMPTY
                return KeyProcessResult.Consumed
            }
            return KeyProcessResult.PassThrough
        }

        override fun selectCandidate(indexOnPage: Int): KeyProcessResult = KeyProcessResult.PassThrough

        override fun page(forward: Boolean): Boolean = false

        override fun setOption(name: String, on: Boolean) = Unit

        override fun selectSchema(id: String): Boolean = true

        override fun reset() {
            prefixActive = false
            _state.value = EngineSnapshot.EMPTY
        }
    }

    private fun typeChars(controller: KeyboardController, text: String) {
        for (ch in text) {
            controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(ch)))
        }
    }

    @Test
    fun fastTypingThenHoldBackspaceBrakesAtEmptyPreeditWithZeroDeleteBackward() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        // Fast queued keystrokes + Backspace hold starting before UI sees settled state
        typeChars(controller, "ni")
        controller.beginKeyHold(holdToken = 1L)
        repeat(5) {
            controller.dispatchKeyAction(KeyAction.Backspace)
        }
        advanceUntilIdle()

        assertFalse(controller.uiState.value.snapshot.isComposing)
        assertEquals(0, sink.deleteBackwardCalls)
        assertEquals(1L, controller.uiState.value.brakedHoldToken)

        controller.endKeyHold(holdToken = 1L)
        advanceUntilIdle()
        assertNull(controller.uiState.value.brakedHoldToken)
        controller.close()
    }

    @Test
    fun singleTapBackspaceAfterOtherThumbCommitsNeverBrakes() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        typeChars(controller, "ni")
        controller.beginKeyHold(holdToken = 2L)
        // Other thumb commits via Space while Backspace finger is down < 400ms
        controller.dispatchKeyAction(KeyAction.Space)
        // Single-tap lift dispatches endKeyHold BEFORE KeyAction.Backspace
        controller.endKeyHold(holdToken = 2L)
        controller.dispatchKeyAction(KeyAction.Backspace)
        advanceUntilIdle()

        assertEquals(1, sink.deleteBackwardCalls)
        assertNull(controller.uiState.value.brakedHoldToken)
        controller.close()
    }

    @Test
    fun idleBackspaceHoldDeletesCommittedTextContinuously() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        controller.beginKeyHold(holdToken = 3L)
        repeat(4) {
            controller.dispatchKeyAction(KeyAction.Backspace)
        }
        advanceUntilIdle()

        assertEquals(4, sink.deleteBackwardCalls)
        assertNull(controller.uiState.value.brakedHoldToken)
        controller.endKeyHold(holdToken = 3L)
        advanceUntilIdle()
        controller.close()
    }

    @Test
    fun litePartialPickPreservesCommittedHanziAndBrakesRemainingPreedit() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        typeChars(controller, "nihaoshijie")
        advanceUntilIdle()
        val partialIdx = controller.uiState.value.snapshot.candidates.indexOfFirst { it.text == "你好" }
        assertTrue(partialIdx >= 0)
        controller.selectCandidate(partialIdx)
        advanceUntilIdle()
        assertEquals(listOf("你好"), sink.committed)
        assertTrue(controller.uiState.value.snapshot.isComposing)

        controller.beginKeyHold(holdToken = 4L)
        repeat(16) {
            controller.dispatchKeyAction(KeyAction.Backspace)
        }
        advanceUntilIdle()

        assertFalse(controller.uiState.value.snapshot.isComposing)
        assertEquals(0, sink.deleteBackwardCalls)
        assertEquals(4L, controller.uiState.value.brakedHoldToken)
        controller.close()
    }

    @Test
    fun syntheticConfirmedPrefixEngineHoldBackspaceBrakesWithZeroDeleteBackward() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { SyntheticConfirmedPrefixEngine() }
        )
        controller.attachSink(sink)
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.isComposing)

        controller.beginKeyHold(holdToken = 5L)
        repeat(4) {
            controller.dispatchKeyAction(KeyAction.Backspace)
        }
        advanceUntilIdle()

        assertFalse(controller.uiState.value.snapshot.isComposing)
        assertEquals(0, sink.deleteBackwardCalls)
        assertEquals(5L, controller.uiState.value.brakedHoldToken)
        controller.close()
    }

    @Test
    fun ctrlModifiedNonPrimaryResetAndTrackerEvictionBehaveCleanly() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        // Ctrl+Backspace bypasses the composing brake and forwards keyCode=DEL with META_CTRL_ON
        typeChars(controller, "ni")
        controller.setHostModifiers(ctrl = true)
        controller.beginKeyHold(holdToken = 6L)
        controller.dispatchKeyAction(KeyAction.Backspace)
        advanceUntilIdle()
        assertTrue(sink.sentKeys.any { it.first == KeyCodes.KEYCODE_DEL && it.second != 0 })
        assertNull(controller.uiState.value.brakedHoldToken)
        controller.endKeyHold(holdToken = 6L)
        controller.setHostModifiers()

        // Non-primary panel (e.g. SYMBOL) bypasses the brake even if background pre-edit was empty
        controller.dispatchKeyAction(KeyAction.OpenPanel(KeyboardPanel.SYMBOL))
        controller.beginKeyHold(holdToken = 7L)
        repeat(2) {
            controller.dispatchKeyAction(KeyAction.Backspace)
        }
        advanceUntilIdle()
        assertEquals(2, sink.deleteBackwardCalls)
        assertNull(controller.uiState.value.brakedHoldToken)
        controller.endKeyHold(holdToken = 7L)
        controller.dispatchKeyAction(KeyAction.ClosePanel)

        // Reset and fresh EditorChanged clear active brakedHoldToken
        controller.setLanguage(Language.CHINESE)
        typeChars(controller, "ni")
        controller.beginKeyHold(holdToken = 8L)
        repeat(3) {
            controller.dispatchKeyAction(KeyAction.Backspace)
        }
        advanceUntilIdle()
        assertEquals(8L, controller.uiState.value.brakedHoldToken)
        controller.reset()
        advanceUntilIdle()
        assertNull(controller.uiState.value.brakedHoldToken)

        typeChars(controller, "ni")
        controller.beginKeyHold(holdToken = 9L)
        repeat(3) {
            controller.dispatchKeyAction(KeyAction.Backspace)
        }
        advanceUntilIdle()
        assertEquals(9L, controller.uiState.value.brakedHoldToken)
        controller.updateEditorContext(EditorContext(packageName = "other.app"), restarting = false)
        advanceUntilIdle()
        assertNull(controller.uiState.value.brakedHoldToken)
        controller.close()

        // Pure tracker cap check (MAX_ACTIVE_HOLDS = 16)
        val tracker = BackspaceHoldBrakeTracker()
        for (i in 1L..20L) {
            tracker.beginHold(holdToken = i, isComposing = true, isPrimaryPanel = true)
        }
        assertTrue(tracker.shouldBrakeBackspace(isComposing = false, isPrimaryPanel = true))
        assertEquals(20L, tracker.brakedHoldToken)
    }
}
