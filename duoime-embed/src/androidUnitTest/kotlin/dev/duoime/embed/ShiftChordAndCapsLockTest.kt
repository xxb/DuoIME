// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.EngineKeyEvent
import dev.duoime.core.engine.EngineSchemas
import dev.duoime.core.engine.InputEngine
import dev.duoime.core.engine.InputSink
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.CandidateItem
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyProcessResult
import dev.duoime.core.model.Language
import dev.duoime.core.model.SessionState
import dev.duoime.core.model.ShiftState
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
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ShiftChordAndCapsLockTest {

    private class RecordingSink(
        override val capabilities: SinkCapabilities = SinkCapabilities.STANDARD_IME
    ) : InputSink {
        val events = mutableListOf<String>()

        override fun commitText(text: CharSequence) {
            events.add("commit:$text")
        }

        override fun setComposing(text: CharSequence?) {
            events.add("compose:${text ?: "<clear>"}")
        }

        override fun deleteBackward(count: Int) {
            events.add("delete:$count")
        }

        override fun sendKey(keyCode: Int, metaState: Int) {
            events.add("key:$keyCode:$metaState")
        }

        override fun performEditorAction(action: Int) {
            events.add("action:$action")
        }

        override fun sendHostCommand(id: String, payload: String): Boolean = true
    }

    /** Fake engine mirroring librime consuming ASCII letters only when lowercase, unlike Lite. */
    private class RimeStyleEngine : InputEngine {
        private var composing = ""
        private val _state = MutableStateFlow(EngineSnapshot(schemaId = EngineSchemas.PINYIN_26))
        override val state: StateFlow<EngineSnapshot> = _state

        override fun onKey(event: EngineKeyEvent): KeyProcessResult {
            val ch = event.keysym.toChar()
            if (event.keysym == KeyCodes.KEYSYM_SPACE && composing.isNotEmpty()) {
                val chosen = if (composing == "ni") "你" else composing
                composing = ""
                publish()
                return KeyProcessResult.CommitText(chosen)
            }
            if (ch in 'a'..'z') {
                composing += ch
                publish()
                return KeyProcessResult.Consumed
            }
            return KeyProcessResult.PassThrough
        }

        override fun selectCandidate(indexOnPage: Int): KeyProcessResult = KeyProcessResult.PassThrough
        override fun page(forward: Boolean): Boolean = false
        override fun setOption(name: String, on: Boolean) = Unit
        override fun selectSchema(id: String): Boolean = true
        override fun reset() {
            composing = ""
            publish()
        }

        private fun publish() {
            _state.value = if (composing.isEmpty()) {
                EngineSnapshot(mode = InputMode.PINYIN_26, schemaId = EngineSchemas.PINYIN_26)
            } else {
                EngineSnapshot(
                    mode = InputMode.PINYIN_26,
                    schemaId = EngineSchemas.PINYIN_26,
                    preedit = composing,
                    composingText = composing,
                    candidates = listOf(
                        CandidateItem(text = if (composing == "ni") "你" else composing, indexOnPage = 0)
                    ),
                    isComposing = true
                )
            }
        }
    }

    @Test
    fun shiftHoldTrackerEnforcesDoubleTap380msChordResetAndCancel() {
        var nowMs = 1_000L
        val tracker = ShiftHoldTracker(clockMs = { nowMs })

        // 1) Slow tap (> 380 ms): OFF -> ONCE -> OFF
        var s = tracker.onShiftHoldBegin(SessionState())
        assertTrue(s.shiftHeld)
        s = tracker.onShiftHoldEnd(s, chordUsed = false, cancelled = false)
        assertEquals(ShiftState.ONCE, s.shiftState)
        assertFalse(s.shiftHeld)

        nowMs += 400L
        s = tracker.onShiftHoldBegin(s)
        s = tracker.onShiftHoldEnd(s, chordUsed = false, cancelled = false)
        assertEquals(ShiftState.OFF, s.shiftState)

        // 2) Fast double-tap (<= 380 ms from first lift to second down): OFF -> ONCE -> LOCKED -> OFF
        nowMs += 500L
        s = tracker.onShiftHoldBegin(s)
        s = tracker.onShiftHoldEnd(s, chordUsed = false, cancelled = false)
        assertEquals(ShiftState.ONCE, s.shiftState)

        nowMs += 200L
        s = tracker.onShiftHoldBegin(s)
        nowMs += 500L // even holding the second tap longer still arms Caps Lock because second DOWN was <= 380ms
        s = tracker.onShiftHoldEnd(s, chordUsed = false, cancelled = false)
        assertEquals(ShiftState.LOCKED, s.shiftState)

        s = tracker.onShiftHoldBegin(s)
        s = tracker.onShiftHoldEnd(s, chordUsed = false, cancelled = false)
        assertEquals(ShiftState.OFF, s.shiftState)

        // 3) Chord hold: OFF -> shiftHeld -> end(chordUsed=true) -> OFF (never ONCE, never arms double-tap)
        s = tracker.onShiftHoldBegin(SessionState())
        assertTrue(s.shiftHeld)
        s = tracker.onShiftHoldEnd(s, chordUsed = true, cancelled = false)
        assertEquals(ShiftState.OFF, s.shiftState)
        assertFalse(s.shiftHeld)
        nowMs += 50L
        s = tracker.onShiftHoldBegin(s)
        s = tracker.onShiftHoldEnd(s, chordUsed = false, cancelled = false)
        assertEquals(ShiftState.ONCE, s.shiftState)

        // 4) Cancelled Shift clears shiftHeld without changing shiftState
        s = tracker.onShiftHoldBegin(SessionState())
        assertTrue(s.shiftHeld)
        s = tracker.onShiftHoldEnd(s, chordUsed = false, cancelled = true)
        assertEquals(ShiftState.OFF, s.shiftState)
        assertFalse(s.shiftHeld)
    }

    @Test
    fun chordedShiftDoubleTapCapsLockAndChineseUppercaseNormalizeIdenticallyAcrossEngines() = runTest {
        for (engineProvider in listOf<() -> InputEngine>(
            { LiteInputEngine.createDefault() },
            { RimeStyleEngine() }
        )) {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val sink = RecordingSink()
            val controller = KeyboardController(
                scope = this,
                config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
                engineFactory = engineProvider
            )
            controller.attachSink(sink)
            advanceUntilIdle()

            // 1) Hold Shift chord: type A, B while holding Shift -> release chord returns cleanly to OFF
            controller.beginShiftHold()
            advanceUntilIdle()
            assertTrue(controller.uiState.value.shifted)
            assertEquals(ShiftState.OFF, controller.uiState.value.derived.shiftState)
            controller.dispatchKeyAction(KeyAction.Text("A"))
            controller.dispatchKeyAction(KeyAction.Text("B"))
            controller.endShiftHold(chordUsed = true)
            advanceUntilIdle()
            assertFalse(controller.uiState.value.shifted)
            assertEquals(ShiftState.OFF, controller.uiState.value.derived.shiftState)
            assertEquals(listOf("commit:A", "commit:B"), sink.events)

            // 2) Chinese 26-key: ONCE + uppercase Engine('B') (or shifted layout Text) flushes preedit, commits direct uppercase, and consumes ONCE -> OFF
            sink.events.clear()
            controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('n')))
            controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('i')))
            controller.beginShiftHold()
            controller.endShiftHold(chordUsed = false)
            advanceUntilIdle()
            assertEquals(ShiftState.ONCE, controller.uiState.value.derived.shiftState)

            controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('B')))
            advanceUntilIdle()
            assertEquals(ShiftState.OFF, controller.uiState.value.derived.shiftState)
            assertFalse(controller.uiState.value.snapshot.isComposing)
            assertEquals(listOf("compose:n", "compose:ni", "commit:你", "compose:<clear>", "commit:B"), sink.events)

            // 3) Immediate tap after ONCE consumption enters ONCE (NOT LOCKED)
            controller.dispatchKeyAction(KeyAction.Shift)
            advanceUntilIdle()
            assertEquals(ShiftState.ONCE, controller.uiState.value.derived.shiftState)
            controller.dispatchKeyAction(KeyAction.Shift) // within 380ms on test clock -> LOCKED
            advanceUntilIdle()
            assertEquals(ShiftState.LOCKED, controller.uiState.value.derived.shiftState)
            assertEquals("CAPS", controller.uiState.value.activeLayout.rows[2].keys.first { it.id == "shift" }.label)

            // 4) LOCKED stays active across multiple Chinese uppercase letters until Shift tap exits
            sink.events.clear()
            controller.dispatchKeyAction(KeyAction.Text("X"))
            controller.dispatchKeyAction(KeyAction.Text("Y"))
            advanceUntilIdle()
            assertEquals(ShiftState.LOCKED, controller.uiState.value.derived.shiftState)
            assertEquals(listOf("commit:X", "commit:Y"), sink.events)

            controller.dispatchKeyAction(KeyAction.Shift)
            advanceUntilIdle()
            assertEquals(ShiftState.OFF, controller.uiState.value.derived.shiftState)

            // 5) EditorChanged(restarting = false) and Reset clear shiftHeld
            controller.beginShiftHold()
            advanceUntilIdle()
            assertTrue(controller.uiState.value.session.shiftHeld)
            controller.updateEditorContext(EditorContext(packageName = "dev.other"), restarting = false)
            advanceUntilIdle()
            assertFalse(controller.uiState.value.session.shiftHeld)

            controller.beginShiftHold()
            advanceUntilIdle()
            assertTrue(controller.uiState.value.session.shiftHeld)
            controller.reset()
            advanceUntilIdle()
            assertFalse(controller.uiState.value.session.shiftHeld)
            assertEquals(Language.CHINESE, controller.uiState.value.derived.effectiveLanguage)

            controller.close()
            advanceUntilIdle()
        }
    }
}
