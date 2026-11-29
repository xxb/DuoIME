// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.InputSink
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.QuickPin
import dev.duoime.core.model.SinkCapabilities
import dev.duoime.core.voice.VoicePanelState
import dev.duoime.engine.lite.LiteInputEngine
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class KeyboardControllerVoiceTest {

    private class OrderedVoiceSink(
        var supportsAtomicTrailingDelete: Boolean = false
    ) : InputSink {
        override val capabilities: SinkCapabilities = SinkCapabilities.STANDARD_IME
        val ops = mutableListOf<String>()

        override fun commitText(text: CharSequence) {
            ops += "commit:$text"
        }

        override fun setComposing(text: CharSequence?) {
            ops += "composing:${text ?: "<null>"}"
        }

        override fun deleteBackward(count: Int) {
            ops += "delete:$count"
        }

        override fun deleteTrailingText(expectedText: String): Boolean {
            if (!supportsAtomicTrailingDelete) return false
            ops += "deleteTrailing:$expectedText"
            return true
        }

        override fun sendKey(keyCode: Int, metaState: Int) = Unit

        override fun performEditorAction(action: Int) = Unit
    }

    @Test
    fun hostChromeGatesVoiceStrictlyBehindCapabilityHookAndEmbedDefaultsHideVoice() {
        assertFalse(HostChrome.NONE.canUseVoice)
        assertFalse(HostChrome(voiceState = VoicePanelState(available = true), onVoiceEvent = null).canUseVoice)
        assertFalse(HostChrome(voiceState = VoicePanelState.UNAVAILABLE, onVoiceEvent = {}).canUseVoice)
        assertTrue(HostChrome(voiceState = VoicePanelState(available = true), onVoiceEvent = {}).canUseVoice)

        assertTrue(QuickPin.VOICE in ChromePolicy.APP_DEFAULT_PINS)
        assertFalse(QuickPin.VOICE in ChromePolicy.EMBED_DEFAULT_PINS)
    }

    @Test
    fun commitVoiceTextFlushesActiveComposingFirstAndUndoExecutesInStrictFifoOrder() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = OrderedVoiceSink()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        // Start composing in Pinyin ("n" + "i")
        controller.dispatchKeyAction(KeyAction.Engine('n'.code))
        controller.dispatchKeyAction(KeyAction.Engine('i'.code))
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.isComposing)

        // Open voice panel and commit finalized transcript -> composing MUST flush BEFORE voice text
        controller.openPanel(KeyboardPanel.VOICE)
        advanceUntilIdle()
        assertEquals(KeyboardPanel.VOICE, controller.uiState.value.derived.panel)

        sink.ops.clear()
        controller.commitVoiceText("你好世界")
        controller.undoVoiceText("你好世界")
        advanceUntilIdle()

        assertFalse(controller.uiState.value.snapshot.isComposing)
        assertEquals(KeyboardPanel.VOICE, controller.uiState.value.derived.panel)
        val voiceCommitIndex = sink.ops.indexOf("commit:你好世界")
        val clearComposingIndex = sink.ops.indexOf("composing:<null>")
        val deleteIndex = sink.ops.indexOf("delete:4")
        assertTrue("Expected voice text commit in ${sink.ops}", voiceCommitIndex >= 0)
        assertTrue(
            "Expected composing flush before voice commit in ${sink.ops}",
            clearComposingIndex in 0 until voiceCommitIndex
        )
        assertTrue("Expected undo delete after voice commit in ${sink.ops}", deleteIndex > voiceCommitIndex)

        // Atomic deleteTrailingText suppresses fallback KEYCODE_DEL deleteBackward
        sink.ops.clear()
        sink.supportsAtomicTrailingDelete = true
        controller.undoVoiceText("你好世界")
        advanceUntilIdle()
        assertEquals(listOf("deleteTrailing:你好世界"), sink.ops)

        // canExecute = false blocks both commitVoiceText and undoVoiceText atomically inside withSink
        sink.ops.clear()
        var allowWrite = false
        controller.commitVoiceText("blocked", canExecute = { allowWrite })
        controller.undoVoiceText("blocked", canExecute = { allowWrite })
        advanceUntilIdle()
        assertTrue("Expected zero sink mutations when canExecute returns false, got ${sink.ops}", sink.ops.isEmpty())

        // Explicit keepPanelOpen = false closes voice panel after commit
        allowWrite = true
        controller.commitVoiceText("再见", keepPanelOpen = false, canExecute = { allowWrite })
        advanceUntilIdle()
        assertEquals(KeyboardPanel.PRIMARY, controller.uiState.value.derived.panel)

        controller.close()
    }

    @Test
    fun embedSelectionTrackerDistinguishesOwnCommitEchoFromExternalCursorMove() {
        var nowMs = 1_000L
        val tracker = EmbedSelectionTracker(clockMs = { nowMs })
        tracker.onStartInput(initialSelStart = 5, initialSelEnd = 5)

        // Our own voice commit predicts (9, 9) -> echo MUST NOT count as external selection change
        tracker.recordCommitText("你好世界")
        val ownEcho = tracker.evaluateSelectionUpdate(
            isComposing = false,
            newSelStart = 9,
            newSelEnd = 9,
            candidatesStart = SelectionState.NO_COMPOSING,
            candidatesEnd = SelectionState.NO_COMPOSING
        )
        assertFalse(ownEcho.shouldResetComposing)
        assertFalse(ownEcho.isExternalSelectionChange)

        // Duplicate callback at identical baseline (9, 9) -> still NOT external
        val dupEcho = tracker.evaluateSelectionUpdate(
            isComposing = false,
            newSelStart = 9,
            newSelEnd = 9,
            candidatesStart = SelectionState.NO_COMPOSING,
            candidatesEnd = SelectionState.NO_COMPOSING
        )
        assertFalse(dupEcho.isExternalSelectionChange)

        // External tap moving cursor to (2, 2) -> IS external selection change!
        nowMs += 50L
        val externalTap = tracker.evaluateSelectionUpdate(
            isComposing = false,
            newSelStart = 2,
            newSelEnd = 2,
            candidatesStart = SelectionState.NO_COMPOSING,
            candidatesEnd = SelectionState.NO_COMPOSING
        )
        assertTrue(externalTap.isExternalSelectionChange)
    }
}
