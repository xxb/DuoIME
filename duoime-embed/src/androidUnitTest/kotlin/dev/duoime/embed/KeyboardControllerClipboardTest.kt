// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.InputSink
import dev.duoime.core.model.ClipboardEntry
import dev.duoime.core.model.ClipboardPauseReason
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.core.model.SinkCapabilities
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
class KeyboardControllerClipboardTest {

    private class RecordingSink : InputSink {
        override val capabilities: SinkCapabilities = SinkCapabilities.STANDARD_IME
        val commits = mutableListOf<String>()
        val composing = mutableListOf<String?>()

        override fun commitText(text: CharSequence) {
            commits += text.toString()
        }

        override fun setComposing(text: CharSequence?) {
            composing += text?.toString()
        }

        override fun deleteBackward(count: Int) = Unit

        override fun sendKey(keyCode: Int, metaState: Int) = Unit

        override fun performEditorAction(actionId: Int) = Unit

        override fun sendHostCommand(id: String, payload: String): Boolean = false
    }

    @Test
    fun updateClipboardStateReflectsEntriesAndPauseReasonPrecedence() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        advanceUntilIdle()

        val sample = listOf(
            ClipboardEntry(id = "1", text = "pinned", pinned = true, createdAtMillis = 10L, updatedAtMillis = 10L),
            ClipboardEntry(id = "2", text = "recent", pinned = false, createdAtMillis = 20L, updatedAtMillis = 20L)
        )
        controller.updateClipboardState(sample, recordingEnabled = true)
        advanceUntilIdle()
        assertEquals(sample, controller.uiState.value.clipboardState.entries)
        assertEquals(ClipboardPauseReason.NONE, controller.uiState.value.clipboardState.pauseReason)
        assertFalse(controller.uiState.value.clipboardState.isPaused)

        // Incognito pauses with INCOGNITO
        controller.setIncognito(true)
        advanceUntilIdle()
        assertEquals(ClipboardPauseReason.INCOGNITO, controller.uiState.value.clipboardState.pauseReason)
        assertTrue(controller.uiState.value.clipboardState.isPaused)

        // Password overrides INCOGNITO -> PASSWORD_FIELD
        controller.updateEditorContext(EditorContext(isPassword = true, fieldKind = FieldKind.PASSWORD))
        advanceUntilIdle()
        assertEquals(ClipboardPauseReason.PASSWORD_FIELD, controller.uiState.value.clipboardState.pauseReason)

        // Disabled overrides PASSWORD_FIELD and INCOGNITO -> DISABLED
        controller.updateClipboardState(sample, recordingEnabled = false)
        advanceUntilIdle()
        assertEquals(ClipboardPauseReason.DISABLED, controller.uiState.value.clipboardState.pauseReason)

        // Re-enable in password field -> falls back to PASSWORD_FIELD
        controller.updateClipboardState(sample, recordingEnabled = true)
        advanceUntilIdle()
        assertEquals(ClipboardPauseReason.PASSWORD_FIELD, controller.uiState.value.clipboardState.pauseReason)

        // Leave password field while user incognito still ON -> falls back to INCOGNITO
        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.TEXT))
        advanceUntilIdle()
        assertEquals(ClipboardPauseReason.INCOGNITO, controller.uiState.value.clipboardState.pauseReason)

        // Turn off incognito in normal text field -> NONE
        controller.setIncognito(false)
        advanceUntilIdle()
        assertEquals(ClipboardPauseReason.NONE, controller.uiState.value.clipboardState.pauseReason)

        // Normal terminal editor allows clipboard recording unless incognito/noLearning is active
        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.TERMINAL))
        advanceUntilIdle()
        assertEquals(ClipboardPauseReason.NONE, controller.uiState.value.clipboardState.pauseReason)

        // Editor-forced incognito / terminal noLearning -> INCOGNITO
        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.TERMINAL, incognito = true))
        advanceUntilIdle()
        assertEquals(ClipboardPauseReason.INCOGNITO, controller.uiState.value.clipboardState.pauseReason)

        controller.close()
    }

    @Test
    fun commitClipboardEntryFlushesCompositionRespectsKeepOpenAndLockAndDispatchesMutations() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val toggledPins = mutableListOf<String>()
        val deletedIds = mutableListOf<String>()
        val clearedFlags = mutableListOf<Boolean>()

        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                initialPrefs = KeyboardPrefs()
            ),
            engineFactory = { LiteInputEngine.createDefault() },
            hostCallbacks = KeyboardHostCallbacks(
                onToggleClipboardPin = { toggledPins += it },
                onDeleteClipboardEntry = { deletedIds += it },
                onClearClipboard = { clearedFlags += it }
            )
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        // Start composing Chinese, then open CLIPBOARD and tap an entry (keepOpen = false) ->
        // flushes active composition first, commits clipboard text, and closes panel to PRIMARY.
        controller.dispatchKeyAction(KeyAction.Engine('n'.code))
        controller.dispatchKeyAction(KeyAction.Engine('i'.code))
        controller.openPanel(KeyboardPanel.CLIPBOARD)
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.isComposing)
        assertEquals(KeyboardPanel.CLIPBOARD, controller.uiState.value.derived.panel)

        controller.dispatchKeyAction(KeyAction.CommitClipboardEntry(id = "c1", text = "CLIP_ONE", keepOpen = false))
        advanceUntilIdle()
        assertFalse(controller.uiState.value.snapshot.isComposing)
        assertEquals(KeyboardPanel.PRIMARY, controller.uiState.value.derived.panel)
        assertTrue("Active composition should flush before clipboard text", sink.commits.size >= 2)
        assertEquals("CLIP_ONE", sink.commits.last())

        // Long-press (keepOpen = true) while unlocked keeps CLIPBOARD panel open
        controller.openPanel(KeyboardPanel.CLIPBOARD)
        advanceUntilIdle()
        controller.dispatchKeyAction(KeyAction.CommitClipboardEntry(id = "c2", text = "CLIP_TWO", keepOpen = true))
        advanceUntilIdle()
        assertEquals(KeyboardPanel.CLIPBOARD, controller.uiState.value.derived.panel)
        assertEquals("CLIP_TWO", sink.commits.last())

        // Locking panel keeps CLIPBOARD open even on normal tap (keepOpen = false)
        controller.togglePanelLock()
        advanceUntilIdle()
        assertTrue(controller.uiState.value.derived.panelLocked)
        controller.dispatchKeyAction(KeyAction.CommitClipboardEntry(id = "c3", text = "CLIP_THREE", keepOpen = false))
        advanceUntilIdle()
        assertEquals(KeyboardPanel.CLIPBOARD, controller.uiState.value.derived.panel)
        assertEquals("CLIP_THREE", sink.commits.last())

        // Forced NUMBER field returns to NUMBER when unlocked CLIPBOARD commits
        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.NUMBER))
        controller.openPanel(KeyboardPanel.CLIPBOARD)
        advanceUntilIdle()
        assertEquals(KeyboardPanel.CLIPBOARD, controller.uiState.value.derived.panel)
        controller.dispatchKeyAction(KeyAction.CommitClipboardEntry(id = "c4", text = "42", keepOpen = false))
        advanceUntilIdle()
        assertEquals(KeyboardPanel.NUMBER, controller.uiState.value.derived.panel)
        assertEquals("42", sink.commits.last())

        // Host clipboard mutation callbacks dispatch cleanly on sinkDispatcher
        controller.dispatchKeyAction(KeyAction.ToggleClipboardPin("p1"))
        controller.dispatchKeyAction(KeyAction.DeleteClipboardEntry("d1"))
        controller.dispatchKeyAction(KeyAction.ClearClipboard(includePinned = false))
        controller.dispatchKeyAction(KeyAction.ClearClipboard(includePinned = true))
        advanceUntilIdle()
        assertEquals(listOf("p1"), toggledPins)
        assertEquals(listOf("d1"), deletedIds)
        assertEquals(listOf(false, true), clearedFlags)

        controller.close()
    }

    @Test
    fun pasteLatestClipboardPrefersLiveHostTextFallsBackToHistoryAndOpensPanelWhenEmpty() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        var liveClipboardText: String? = "LIVE_DIRECT_CLIP"
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { LiteInputEngine.createDefault() },
            hostCallbacks = KeyboardHostCallbacks(readDirectPasteText = { liveClipboardText })
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        // 1) Live clipboard text present -> flushes active composition and commits directly without opening panel
        controller.dispatchKeyAction(KeyAction.Engine('n'.code))
        controller.dispatchKeyAction(KeyAction.Engine('i'.code))
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.isComposing)

        controller.dispatchKeyAction(KeyAction.PasteLatestClipboard)
        advanceUntilIdle()
        assertFalse(controller.uiState.value.snapshot.isComposing)
        assertEquals(KeyboardPanel.PRIMARY, controller.uiState.value.derived.panel)
        assertEquals("LIVE_DIRECT_CLIP", sink.commits.last())

        // 2) Live clipboard null -> falls back to newest entry by updatedAtMillis even when older entry is pinned first
        liveClipboardText = null
        controller.updateClipboardState(
            entries = listOf(
                ClipboardEntry(
                    id = "p1",
                    text = "OLDER_PINNED",
                    pinned = true,
                    createdAtMillis = 10L,
                    updatedAtMillis = 100L
                ),
                ClipboardEntry(
                    id = "u1",
                    text = "NEWEST_UNPINNED",
                    pinned = false,
                    createdAtMillis = 20L,
                    updatedAtMillis = 500L
                ),
                ClipboardEntry(
                    id = "u2",
                    text = "OLDER_UNPINNED",
                    pinned = false,
                    createdAtMillis = 15L,
                    updatedAtMillis = 200L
                )
            ),
            recordingEnabled = true
        )
        controller.dispatchKeyAction(KeyAction.PasteLatestClipboard)
        advanceUntilIdle()
        assertEquals("NEWEST_UNPINNED", sink.commits.last())
        assertEquals(KeyboardPanel.PRIMARY, controller.uiState.value.derived.panel)

        // 3) Both live clipboard and history empty -> opens CLIPBOARD panel
        controller.updateClipboardState(entries = emptyList(), recordingEnabled = true)
        val commitsBefore = sink.commits.size
        controller.dispatchKeyAction(KeyAction.PasteLatestClipboard)
        advanceUntilIdle()
        assertEquals(commitsBefore, sink.commits.size)
        assertEquals(KeyboardPanel.CLIPBOARD, controller.uiState.value.derived.panel)

        controller.close()
    }
}
