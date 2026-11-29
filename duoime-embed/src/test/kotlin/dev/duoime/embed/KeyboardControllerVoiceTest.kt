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

    private class OrderedVoiceSink : InputSink {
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
        controller.undoVoiceText(4)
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

        // Explicit keepPanelOpen = false closes voice panel after commit
        controller.commitVoiceText("再见", keepPanelOpen = false)
        advanceUntilIdle()
        assertEquals(KeyboardPanel.PRIMARY, controller.uiState.value.derived.panel)

        controller.close()
    }
}
