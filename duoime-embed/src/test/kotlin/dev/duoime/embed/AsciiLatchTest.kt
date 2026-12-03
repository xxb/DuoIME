// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.InputSink
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.Language
import dev.duoime.core.model.ShiftState
import dev.duoime.core.model.SinkCapabilities
import dev.duoime.core.protocol.ExtensionActionType
import dev.duoime.core.protocol.ExtensionToolbarButton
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
class AsciiLatchTest {

    private class RecordingSink : InputSink {
        override val capabilities: SinkCapabilities = SinkCapabilities.STANDARD_IME
        val events = mutableListOf<String>()
        val committed = mutableListOf<String>()

        override fun commitText(text: CharSequence) {
            val s = text.toString()
            committed.add(s)
            events.add("commit:$s")
        }

        override fun setComposing(text: CharSequence?) {
            events.add("compose:${text ?: "<clear>"}")
        }

        override fun deleteBackward(count: Int) {
            events.add("del:$count")
        }

        override fun sendKey(keyCode: Int, metaState: Int) {
            events.add("key:$keyCode:$metaState")
        }

        override fun sendHostCommand(id: String, payload: String): Boolean {
            events.add("cmd:$id:$payload")
            return true
        }

        override fun performEditorAction(actionId: Int) {
            events.add("action:$actionId")
        }
    }

    @Test
    fun backToBackSlashAndPinyinKeysCommitAsciiImmediatelyWithoutFlippingLayoutOrLanguage() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val hookCalls = mutableListOf<String>()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { LiteInputEngine.createDefault() },
            hostCallbacks = KeyboardHostCallbacks(
                shouldStartAsciiLatch = { text ->
                    hookCalls.add(text)
                    true
                }
            )
        )
        controller.attachSink(sink)
        advanceUntilIdle()
        val beforeLayoutId = controller.uiState.value.activeLayout.id

        // Queue '/', 'c', 'o' back-to-back in one frame without advancing scheduler in between
        controller.dispatchKeyAction(KeyAction.Text("/"))
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('c')))
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('o')))
        advanceUntilIdle()

        assertTrue(controller.uiState.value.asciiLatchActive)
        assertEquals(Language.CHINESE, controller.uiState.value.derived.effectiveLanguage)
        assertEquals(beforeLayoutId, controller.uiState.value.activeLayout.id)
        assertFalse(controller.uiState.value.snapshot.isComposing)
        assertEquals(listOf("/"), hookCalls)
        assertEquals(listOf("/", "c", "o"), sink.committed)

        // Shifted letter / ShiftState.ONCE consumes one-shot shift and stays latched
        controller.dispatchKeyAction(KeyAction.Shift)
        advanceUntilIdle()
        assertEquals(ShiftState.ONCE, controller.uiState.value.derived.shiftState)
        controller.dispatchKeyAction(KeyAction.Text("D"))
        advanceUntilIdle()
        assertEquals(ShiftState.OFF, controller.uiState.value.derived.shiftState)
        assertTrue(controller.uiState.value.asciiLatchActive)
        assertEquals("D", sink.committed.last())

        controller.close()
        advanceUntilIdle()
    }

    @Test
    fun punctuationMappingFlushedComposingHookOrderAndBackspaceDepthWorkCleanly() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val hookCalls = mutableListOf<String>()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { LiteInputEngine.createDefault() },
            hostCallbacks = KeyboardHostCallbacks(
                shouldStartAsciiLatch = { text ->
                    hookCalls.add("hook:$text:${sink.committed.joinToString("")}")
                    true
                }
            )
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        // Non-'/'/'@' direct text never invokes shouldStartAsciiLatch
        controller.dispatchKeyAction(KeyAction.Text("x"))
        advanceUntilIdle()
        assertTrue(hookCalls.isEmpty())
        assertFalse(controller.uiState.value.asciiLatchActive)
        sink.committed.clear()
        sink.events.clear()

        // Active composing flushes BEFORE shouldStartAsciiLatch("@") runs
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('n')))
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('i')))
        controller.dispatchKeyAction(KeyAction.Text("@"))
        advanceUntilIdle()
        assertTrue(controller.uiState.value.asciiLatchActive)
        assertEquals(listOf("hook:@:你@"), hookCalls)

        // @src/foo.kt + all full-width punctuation mappings -> ASCII while depth counts non-whitespace
        sink.committed.clear()
        for (ch in listOf("s", "r", "c")) {
            controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(ch[0])))
        }
        controller.dispatchKeyAction(KeyAction.Text("/"))
        for (ch in listOf("f", "o", "o")) {
            controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(ch[0])))
        }
        controller.dispatchKeyAction(KeyAction.Text("。"))
        for (ch in listOf("k", "t")) {
            controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(ch[0])))
        }
        advanceUntilIdle()
        assertEquals("@src/foo.kt", "@" + sink.committed.joinToString(""))

        sink.committed.clear()
        for (punct in listOf("。", "，", "？", "！", "：", "；", "（", "）")) {
            controller.dispatchKeyAction(KeyAction.Text(punct))
        }
        advanceUntilIdle()
        assertEquals(listOf(".", ",", "?", "!", ":", ";", "(", ")"), sink.committed)

        // Depth test on fresh latch: "/" (1) + "a" (2) + "~/" (4) -> 3 Backspaces stay latched, 4th clears
        controller.dispatchKeyAction(KeyAction.ClearPreedit)
        controller.dispatchKeyAction(KeyAction.Text("/"))
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('a')))
        controller.dispatchKeyAction(KeyAction.Text("~/"))
        advanceUntilIdle()
        assertTrue(controller.uiState.value.asciiLatchActive)
        repeat(3) {
            controller.dispatchKeyAction(KeyAction.Backspace)
            advanceUntilIdle()
            assertTrue("Backspace ${it + 1} should remain latched", controller.uiState.value.asciiLatchActive)
        }
        controller.dispatchKeyAction(KeyAction.Backspace)
        advanceUntilIdle()
        assertFalse("4th Backspace returning to start must clear latch", controller.uiState.value.asciiLatchActive)

        controller.close()
        advanceUntilIdle()
    }

    @Test
    fun tabAndLeftRightKeepUnknownDepthWhileRestartingPreservesAndDelimitersClear() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { LiteInputEngine.createDefault() },
            hostCallbacks = KeyboardHostCallbacks(shouldStartAsciiLatch = { true })
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        // Tab marks depth null (unknown) so repeated Backspace stays latched until whitespace
        controller.dispatchKeyAction(KeyAction.Text("/"))
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('c')))
        controller.dispatchKeyAction(KeyAction.Code(KeyCodes.KEYCODE_TAB))
        advanceUntilIdle()
        assertTrue(controller.uiState.value.asciiLatchActive)
        repeat(5) {
            controller.dispatchKeyAction(KeyAction.Backspace)
            advanceUntilIdle()
            assertTrue(controller.uiState.value.asciiLatchActive)
        }
        controller.dispatchKeyAction(KeyAction.Code(KeyCodes.KEYCODE_DPAD_LEFT))
        controller.dispatchKeyAction(KeyAction.Code(KeyCodes.KEYCODE_DPAD_RIGHT))
        controller.dispatchKeyAction(KeyAction.Code(KeyCodes.KEYCODE_TAB, metaState = KeyCodes.META_SHIFT_ON))
        advanceUntilIdle()
        assertTrue(controller.uiState.value.asciiLatchActive)

        // EditorChanged(restarting = true) preserves latch when eligible (both TEXT & Chinese TERMINAL)
        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.TEXT, incognito = true), true)
        advanceUntilIdle()
        assertTrue(controller.uiState.value.asciiLatchActive)

        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.TERMINAL), false)
        controller.setLanguage(Language.CHINESE)
        controller.dispatchKeyAction(KeyAction.Text("/"))
        advanceUntilIdle()
        assertTrue(controller.uiState.value.asciiLatchActive)
        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.TERMINAL, incognito = false), true)
        advanceUntilIdle()
        assertTrue(controller.uiState.value.asciiLatchActive)
        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.TEXT), false)
        advanceUntilIdle()

        // Check representative clear triggers
        val clearTriggers: List<() -> Unit> = listOf(
            { controller.dispatchKeyAction(KeyAction.Space) },
            { controller.dispatchKeyAction(KeyAction.Text(" ")) },
            { controller.dispatchKeyAction(KeyAction.Text("\t")) },
            { controller.dispatchKeyAction(KeyAction.Text("\n")) },
            { controller.dispatchKeyAction(KeyAction.Enter) },
            { controller.dispatchKeyAction(KeyAction.ClearPreedit) },
            { controller.dispatchKeyAction(KeyAction.Code(KeyCodes.KEYCODE_ESCAPE)) },
            { controller.dispatchGuardedKey(KeyCodes.KEYCODE_ESCAPE) {} },
            { controller.dispatchKeyAction(KeyAction.Code(KeyCodes.KEYCODE_DPAD_UP)) },
            { controller.dispatchKeyAction(KeyAction.Code(KeyCodes.KEYCODE_DPAD_DOWN)) },
            { controller.dispatchKeyAction(KeyAction.Code(KeyCodes.KEYCODE_MOVE_HOME)) },
            { controller.dispatchKeyAction(KeyAction.Code(KeyCodes.KEYCODE_MOVE_END)) },
            { controller.dispatchKeyAction(KeyAction.Code(KeyCodes.KEYCODE_PAGE_UP)) },
            { controller.dispatchKeyAction(KeyAction.Code(KeyCodes.KEYCODE_PAGE_DOWN)) },
            {
                controller.dispatchExtensionButton(
                    ExtensionToolbarButton("ctrl", "CTRL", ExtensionActionType.MODIFIER, "ctrl")
                )
                controller.dispatchExtensionButton(
                    ExtensionToolbarButton("w", "W", ExtensionActionType.SEND_TEXT, "w")
                )
            },
            {
                controller.setHostModifiers(ctrl = true)
                controller.dispatchKeyAction(KeyAction.Text("w"))
            },
            { controller.updateEditorContext(EditorContext(fieldKind = FieldKind.TEXT), restarting = false) },
            { controller.reset() }
        )
        for (trigger in clearTriggers) {
            controller.setHostModifiers(ctrl = false)
            controller.setLanguage(Language.CHINESE)
            controller.dispatchKeyAction(KeyAction.Text("/"))
            advanceUntilIdle()
            assertTrue(controller.uiState.value.asciiLatchActive)
            trigger()
            advanceUntilIdle()
            assertFalse("Expected latch cleared", controller.uiState.value.asciiLatchActive)
        }

        controller.close()
        advanceUntilIdle()
    }

    @Test
    fun t9LockedSymbolPanelLanguageOrSchemeSwitchAndDefaultHookRespectInvariants() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val hookCalls = mutableListOf<String>()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { LiteInputEngine.createDefault() },
            hostCallbacks = KeyboardHostCallbacks(
                shouldStartAsciiLatch = { text ->
                    hookCalls += text
                    true
                }
            )
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        // 1) T9 Chinese never starts ASCII latch
        controller.setChineseScheme(ChineseScheme.PINYIN_T9)
        controller.dispatchKeyAction(KeyAction.Text("/"))
        controller.dispatchKeyAction(KeyAction.Text("@"))
        advanceUntilIdle()
        assertFalse(controller.uiState.value.asciiLatchActive)
        assertTrue(hookCalls.isEmpty())

        // 2) Unlocked symbol-panel '/' auto-closes back to QWERTY PRIMARY and starts latch;
        //    locked symbol-panel '/' stays on SYMBOL and does not latch
        controller.setChineseScheme(ChineseScheme.PINYIN_26)
        controller.openPanel(KeyboardPanel.SYMBOL)
        controller.dispatchKeyAction(KeyAction.CommitPanelSymbol("/", keepOpen = false))
        advanceUntilIdle()
        assertEquals(KeyboardPanel.PRIMARY, controller.uiState.value.derived.panel)
        assertTrue(controller.uiState.value.asciiLatchActive)

        // Scheme switch clears latch
        controller.selectChineseSchemeSwitchCheck()
        advanceUntilIdle()
        assertFalse(controller.uiState.value.asciiLatchActive)

        controller.setChineseScheme(ChineseScheme.PINYIN_26)
        controller.openPanel(KeyboardPanel.SYMBOL)
        controller.togglePanelLock()
        controller.dispatchKeyAction(KeyAction.CommitPanelSymbol("/", keepOpen = false))
        advanceUntilIdle()
        assertEquals(KeyboardPanel.SYMBOL, controller.uiState.value.derived.panel)
        assertFalse(controller.uiState.value.asciiLatchActive)
        controller.closePanel()

        // Language switch clears latch
        controller.dispatchKeyAction(KeyAction.Text("/"))
        advanceUntilIdle()
        assertTrue(controller.uiState.value.asciiLatchActive)
        controller.toggleLanguage()
        advanceUntilIdle()
        assertFalse(controller.uiState.value.asciiLatchActive)
        controller.close()

        // 3) Default KeyboardHostCallbacks keeps standalone IME unlatched
        val standalone = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        standalone.attachSink(sink)
        advanceUntilIdle()
        standalone.dispatchKeyAction(KeyAction.Text("/"))
        standalone.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('n')))
        advanceUntilIdle()
        assertFalse(standalone.uiState.value.asciiLatchActive)
        assertTrue(standalone.uiState.value.snapshot.isComposing)
        standalone.close()
        advanceUntilIdle()
    }

    private fun KeyboardController.selectChineseSchemeSwitchCheck() {
        setChineseScheme(ChineseScheme.XIAOHE_SHUANGPIN)
    }
}
