// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.ime

import dev.duoime.core.engine.CursorTextWindow
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.SinkCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InputConnectionSinkTest {

    private class FakeBridge : ImeConnectionBridge {
        val log = mutableListOf<String>()
        var window: CursorTextWindow? = null
        var beforeCursor: CharSequence? = null
        var afterCursor: CharSequence? = null
        var acceptSetSelection: Boolean = true
        var acceptDeleteSurrounding: Boolean = true
        var acceptTextAsKeyEvents: Boolean = true
        var collapsedSelection: Boolean = false

        override fun getCursorTextWindow(maxAround: Int): CursorTextWindow? = window

        override fun getTextBeforeCursor(length: Int): CharSequence? = beforeCursor

        override fun getTextAfterCursor(length: Int): CharSequence? = afterCursor

        override fun hasCollapsedSelection(): Boolean = collapsedSelection

        override fun setSelection(start: Int, end: Int): Boolean {
            log.add("setSelection:$start:$end")
            if (acceptSetSelection) {
                window = window?.let { w ->
                    w.copy(selectionStart = start - w.windowStartOffset, selectionEnd = end - w.windowStartOffset)
                }
            }
            return acceptSetSelection
        }

        override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
            log.add("commit:$text:$newCursorPosition")
            return true
        }

        override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
            log.add("compose:$text:$newCursorPosition")
            return true
        }

        override fun finishComposingText(): Boolean {
            log.add("finishComposing")
            return true
        }

        override fun sendDownUpKeyEvent(keyCode: Int, metaState: Int): Boolean {
            log.add("key:$keyCode:$metaState")
            return true
        }

        override fun sendTextAsKeyEvents(text: CharSequence): Boolean {
            log.add("keyText:$text")
            return acceptTextAsKeyEvents
        }

        override fun performEditorAction(editorAction: Int): Boolean {
            log.add("editorAction:$editorAction")
            return true
        }

        override fun performPrivateCommand(action: String, payload: String): Boolean {
            log.add("privateCmd:$action:$payload")
            return true
        }

        override fun commitContent(uri: String, mime: String, label: String?): Boolean {
            log.add("commitContent:$uri:$mime:${label.orEmpty()}")
            return true
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            log.add("deleteSurrounding:$beforeLength:$afterLength")
            return acceptDeleteSurrounding
        }
    }

    @Test
    fun dispatchDownUpKeyEventsAlwaysSendsActionUpWhenActionDownReturnsFalse() {
        val events = mutableListOf<String>()
        val resultWhenDownFalse = dispatchDownUpKeyEvents(
            sendDown = {
                events.add("DOWN")
                false
            },
            sendUp = {
                events.add("UP")
                true
            }
        )
        assertFalse("Combined result must reflect failed DOWN", resultWhenDownFalse)
        assertEquals("ACTION_UP must still be dispatched when ACTION_DOWN returns false", listOf("DOWN", "UP"), events)

        events.clear()
        val resultWhenBothTrue = dispatchDownUpKeyEvents(
            sendDown = {
                events.add("DOWN")
                true
            },
            sendUp = {
                events.add("UP")
                true
            }
        )
        assertTrue(resultWhenBothTrue)
        assertEquals(listOf("DOWN", "UP"), events)
    }

    @Test
    fun composingLifecycleClearsOnBackspaceAndFlushesOldConnectionExactlyOnceAcrossRapidSwitch() {
        val bridgeA = FakeBridge()
        var current: ImeConnectionBridge? = bridgeA
        val sink = InputConnectionSink({ current })

        // Start composing then backspace to empty -> clears composing text cleanly without committing pinyin
        sink.setComposing("ni'hao")
        sink.setComposing(null)
        assertEquals(listOf("compose:ni'hao:1", "compose::1", "finishComposing"), bridgeA.log)

        // Commit replaces composing span so subsequent clear is a clean no-op
        bridgeA.log.clear()
        sink.setComposing("ni'hao")
        sink.commitText("你好")
        sink.setComposing(null)
        assertEquals(listOf("compose:ni'hao:1", "commit:你好:1"), bridgeA.log)

        // Start A, compose, then rapid onFinishInputView + onFinishInput + onStartInput(B) -> A gets finish ONCE
        bridgeA.log.clear()
        sink.setComposing("shi'jie")
        val bridgeB = FakeBridge()
        sink.finishComposingOnEditorSwitch(bridgeA)
        sink.finishComposingOnEditorSwitch(bridgeA)
        current = bridgeB
        sink.onStartInput(0, 0)
        assertEquals(listOf("compose:shi'jie:1", "finishComposing"), bridgeA.log)
        assertTrue("New connection B must not receive A's finishComposingText", bridgeB.log.isEmpty())
    }

    @Test
    fun selectionTrackerThroughSinkHandlesRapidCommitComposeDelRepeatAndExternalTap() {
        var nowMs = 1_000L
        val bridge = FakeBridge()
        val sink = InputConnectionSink(connectionProvider = { bridge }, clockMs = { nowMs })
        sink.onStartInput(initialSelStart = 0, initialSelEnd = 0)

        // (a) Rapid commit ("你") + immediate compose ("h") + stale (-1) echo from commit -> NO reset
        sink.commitText("你")
        nowMs += 20L
        sink.setComposing("h")
        nowMs += 15L
        assertFalse(
            "Stale echo from commitText must match queued prediction without reset",
            sink.shouldResetOnSelectionUpdate(
                isComposing = true,
                newSelStart = 1,
                newSelEnd = 1,
                candidatesStart = -1,
                candidatesEnd = -1
            )
        )
        assertFalse(
            "Echo from setComposing must match queued prediction without reset",
            sink.shouldResetOnSelectionUpdate(
                isComposing = true,
                newSelStart = 2,
                newSelEnd = 2,
                candidatesStart = 1,
                candidatesEnd = 2
            )
        )

        // (b) External cursor tap outside composing range -> RESET
        nowMs += 50L
        assertTrue(
            "External tap outside composing range must reset",
            sink.shouldResetOnSelectionUpdate(
                isComposing = true,
                newSelStart = 0,
                newSelEnd = 0,
                candidatesStart = 1,
                candidatesEnd = 2
            )
        )
        sink.markComposingExternallyCleared()
        bridge.log.clear()
        sink.setComposing(null)
        assertTrue("Clearing externally-dropped composing must be a no-op", bridge.log.isEmpty())

        // (c) 50x KEYCODE_DEL repeat followed by re-baseline + compose + tap -> resets without window extension
        repeat(50) {
            nowMs += 55L
            sink.deleteBackward(1)
        }
        assertFalse(sink.shouldResetOnSelectionUpdate(false, 0, 0, -1, -1))
        sink.setComposing("a")
        nowMs += 10L
        assertTrue(
            "Tap after 50x DEL + compose must reset immediately",
            sink.shouldResetOnSelectionUpdate(true, 0, 0, -1, -1)
        )
    }

    @Test
    fun deleteBackwardUsesKeycodeDelUniformlyAndRespectsCapabilitiesAndNullIc() {
        val bridge = FakeBridge()
        var current: ImeConnectionBridge? = bridge
        val sink = InputConnectionSink({ current })

        sink.deleteBackward(2)
        sink.deleteBackward(0)
        sink.performEditorAction(3)
        assertEquals(
            listOf("key:${KeyCodes.KEYCODE_DEL}:0", "key:${KeyCodes.KEYCODE_DEL}:0", "editorAction:3"),
            bridge.log
        )

        bridge.log.clear()
        sink.updateCapabilities(SinkCapabilities.TERMINAL)
        sink.setComposing("ls")
        sink.commitText("ls")
        sink.deleteBackward(1)
        sink.sendKey(KeyCodes.KEYCODE_ENTER)
        sink.sendHostCommand("board", "open")
        assertTrue(
            sink.commitImage("content://dev.duoime.app.fileprovider/sketch_exports/s1.png", "image/png", "Sketch")
        )
        assertFalse(sink.commitImage("", "image/png", "Sketch"))
        assertFalse(sink.commitImage("content://s1", "", "Sketch"))
        assertEquals(
            listOf(
                "commit:ls:1",
                "key:${KeyCodes.KEYCODE_DEL}:0",
                "key:${KeyCodes.KEYCODE_ENTER}:0",
                "privateCmd:dev.duoime.cmd.board:open",
                "commitContent:content://dev.duoime.app.fileprovider/sketch_exports/s1.png:image/png:Sketch"
            ),
            bridge.log
        )

        current = null
        sink.commitText("ignored")
        sink.setComposing("ignored")
        sink.deleteBackward(1)
        sink.sendKey(KeyCodes.KEYCODE_ENTER)
        sink.performEditorAction(6)
        assertFalse(sink.commitImage("content://s1", "image/png", "Sketch"))
    }

    @Test
    fun dpadNavigationClearsStaleSelectionPredictionWindow() {
        var nowMs = 1_000L
        val bridge = FakeBridge()
        val sink = InputConnectionSink(connectionProvider = { bridge }, clockMs = { nowMs })
        sink.onStartInput(initialSelStart = 0, initialSelEnd = 0)

        // Commit queues prediction (1, 1, -1, -1); DPAD_LEFT clears both baseline and stale predictions
        sink.commitText("你")
        nowMs += 10L
        sink.sendKey(KeyCodes.KEYCODE_DPAD_LEFT)
        assertEquals(listOf("commit:你:1", "key:${KeyCodes.KEYCODE_DPAD_LEFT}:0"), bridge.log)

        // Re-baseline after cursor move, start composing, then verify pre-DPAD (1, 1, -1, -1) was cleared
        assertFalse(sink.shouldResetOnSelectionUpdate(isComposing = false, 0, 0, -1, -1))
        sink.setComposing("a")
        nowMs += 10L
        assertTrue(
            "Pre-DPAD (1, 1, -1, -1) commit prediction must be cleared by DPAD navigation",
            sink.shouldResetOnSelectionUpdate(
                isComposing = true,
                newSelStart = 1,
                newSelEnd = 1,
                candidatesStart = -1,
                candidatesEnd = -1
            )
        )
    }

    @Test
    fun dpadInStandardEditorUsesSetSelectionAndSwallowsBoundariesWithoutLeakingKeyEvents() {
        val bridge = FakeBridge().apply {
            window = CursorTextWindow(text = "你好", windowStartOffset = 0, selectionStart = 1, selectionEnd = 1)
        }
        val sink = InputConnectionSink(connectionProvider = { bridge })

        // Standard editor: LEFT moves 1 -> 0 via setSelection, second LEFT & UP at 0 are swallowed cleanly
        sink.sendKey(KeyCodes.KEYCODE_DPAD_LEFT)
        sink.sendKey(KeyCodes.KEYCODE_DPAD_LEFT)
        sink.sendKey(KeyCodes.KEYCODE_DPAD_UP)
        assertEquals(listOf("setSelection:0:0"), bridge.log)

        // Interior DPAD_DOWN falls back to host visual-line navigation; DPAD_DOWN at document end is swallowed
        bridge.log.clear()
        sink.sendKey(KeyCodes.KEYCODE_DPAD_DOWN)
        assertEquals(listOf("key:${KeyCodes.KEYCODE_DPAD_DOWN}:0"), bridge.log)

        // Unconfirmed EOF (afterCursor = null) preserves host navigation at window end; confirmed EOF ("") swallows
        bridge.log.clear()
        bridge.window = CursorTextWindow(text = "你好", windowStartOffset = 0, selectionStart = 2, selectionEnd = 2)
        bridge.afterCursor = null
        sink.sendKey(KeyCodes.KEYCODE_DPAD_DOWN)
        sink.sendKey(KeyCodes.KEYCODE_DPAD_RIGHT)
        assertEquals(
            listOf("key:${KeyCodes.KEYCODE_DPAD_DOWN}:0", "key:${KeyCodes.KEYCODE_DPAD_RIGHT}:0"),
            bridge.log
        )

        bridge.log.clear()
        bridge.afterCursor = ""
        sink.sendKey(KeyCodes.KEYCODE_DPAD_DOWN)
        sink.sendKey(KeyCodes.KEYCODE_DPAD_RIGHT)
        assertTrue("Confirmed document-end DPAD_DOWN/RIGHT must be swallowed cleanly", bridge.log.isEmpty())

        // RTL text preserves host visual horizontal navigation even at logical boundary
        bridge.log.clear()
        bridge.window = CursorTextWindow(text = "مرحبا", windowStartOffset = 0, selectionStart = 0, selectionEnd = 0)
        sink.sendKey(KeyCodes.KEYCODE_DPAD_LEFT)
        assertEquals(listOf("key:${KeyCodes.KEYCODE_DPAD_LEFT}:0"), bridge.log)

        // Modified shortcut (Shift+Left) still sends raw key event
        bridge.log.clear()
        sink.sendKey(KeyCodes.KEYCODE_DPAD_LEFT, metaState = KeyCodes.MASK_SHIFT)
        assertEquals(listOf("key:${KeyCodes.KEYCODE_DPAD_LEFT}:${KeyCodes.MASK_SHIFT}"), bridge.log)

        // Terminal (rawKeys = true) still receives raw DPAD key events
        bridge.log.clear()
        sink.updateCapabilities(SinkCapabilities.TERMINAL)
        sink.sendKey(KeyCodes.KEYCODE_DPAD_LEFT)
        assertEquals(listOf("key:${KeyCodes.KEYCODE_DPAD_LEFT}:0"), bridge.log)

        // Null window with unconfirmed/selected range (e.g. Select All) preserves raw DPAD fallback
        bridge.log.clear()
        sink.updateCapabilities(SinkCapabilities.STANDARD_IME)
        bridge.window = null
        bridge.beforeCursor = ""
        bridge.afterCursor = ""
        bridge.collapsedSelection = false
        sink.sendKey(KeyCodes.KEYCODE_DPAD_LEFT)
        sink.sendKey(KeyCodes.KEYCODE_DPAD_RIGHT)
        assertEquals(
            listOf("key:${KeyCodes.KEYCODE_DPAD_LEFT}:0", "key:${KeyCodes.KEYCODE_DPAD_RIGHT}:0"),
            bridge.log
        )

        // Confirmed collapsed selection at left boundary with null window swallows DPAD_LEFT safely
        bridge.log.clear()
        bridge.collapsedSelection = true
        bridge.afterCursor = "abc"
        sink.sendKey(KeyCodes.KEYCODE_DPAD_LEFT)
        assertTrue("Boundary fallback must swallow DPAD_LEFT without sending raw KeyEvent", bridge.log.isEmpty())
    }

    @Test
    fun replaceBackwardAndCommitKeepsTerminalDeletesAndReplacementOnSameKeyEventQueue() {
        val bridge = FakeBridge()
        val sink = InputConnectionSink(connectionProvider = { bridge })
        sink.updateCapabilities(SinkCapabilities.TERMINAL)

        // In TYPE_NULL terminals, deletes and printable ASCII replacement both travel on the KeyEvent queue
        assertTrue(sink.replaceBackwardAndCommit(deleteCount = 2, replacement = "iOS"))
        assertEquals(
            listOf(
                "key:${KeyCodes.KEYCODE_DEL}:0",
                "key:${KeyCodes.KEYCODE_DEL}:0",
                "keyText:iOS"
            ),
            bridge.log
        )

        // When sendTextAsKeyEvents returns false (e.g. non-ASCII), falls back to commitText after deletes
        bridge.log.clear()
        bridge.acceptTextAsKeyEvents = false
        assertTrue(sink.replaceBackwardAndCommit(deleteCount = 2, replacement = "NixOS"))
        assertEquals(
            listOf(
                "key:${KeyCodes.KEYCODE_DEL}:0",
                "key:${KeyCodes.KEYCODE_DEL}:0",
                "keyText:NixOS",
                "commit:NixOS:1"
            ),
            bridge.log
        )

        // In standard composing editors, uses deleteSurroundingText + commitText on the InputConnection queue
        bridge.log.clear()
        sink.updateCapabilities(SinkCapabilities.STANDARD_IME)
        assertTrue(sink.replaceBackwardAndCommit(deleteCount = 5, replacement = "NixOS"))
        assertEquals(
            listOf("deleteSurrounding:5:0", "commit:NixOS:1"),
            bridge.log
        )
    }
}
