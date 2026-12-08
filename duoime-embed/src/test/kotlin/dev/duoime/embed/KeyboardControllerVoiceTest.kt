// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.InputSink
import dev.duoime.core.engine.TrailingDeleteResult
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.Language
import dev.duoime.core.model.QuickPin
import dev.duoime.core.model.SinkCapabilities
import dev.duoime.core.protocol.ExtensionConfig
import dev.duoime.core.voice.VoicePanelState
import dev.duoime.core.voice.VoicePhase
import dev.duoime.core.voice.VoiceUiAction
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
        var trailingDeleteResult: TrailingDeleteResult = TrailingDeleteResult.UNSUPPORTED,
        var commitAccepted: Boolean = true,
        var throwOnCommit: Boolean = false
    ) : InputSink {
        override val capabilities: SinkCapabilities = SinkCapabilities.STANDARD_IME
        val ops = mutableListOf<String>()

        override fun commitText(text: CharSequence) {
            ops += "commit:$text"
        }

        override fun commitTextConfirmed(text: CharSequence): Boolean {
            if (throwOnCommit) error("boom")
            if (!commitAccepted) return false
            ops += "commit:$text"
            return true
        }

        override fun setComposing(text: CharSequence?) {
            ops += "composing:${text ?: "<null>"}"
        }

        override fun deleteBackward(count: Int) {
            ops += "delete:$count"
        }

        override fun deleteTrailingText(expectedText: String): TrailingDeleteResult {
            if (trailingDeleteResult == TrailingDeleteResult.DELETED) {
                ops += "deleteTrailing:$expectedText"
            }
            return trailingDeleteResult
        }

        override fun sendKey(keyCode: Int, metaState: Int) {
            ops += "key:$keyCode"
        }

        override fun performEditorAction(action: Int) {
            ops += "editorAction:$action"
        }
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

        // Commit finalized transcript inline -> composing MUST flush BEFORE voice text
        sink.ops.clear()
        controller.commitVoiceText("你好世界")
        controller.undoVoiceText("你好世界")
        advanceUntilIdle()

        assertFalse(controller.uiState.value.snapshot.isComposing)
        assertEquals(KeyboardPanel.PRIMARY, controller.uiState.value.derived.panel)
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
        sink.trailingDeleteResult = TrailingDeleteResult.DELETED
        controller.undoVoiceText("你好世界")
        advanceUntilIdle()
        assertEquals(listOf("deleteTrailing:你好世界"), sink.ops)

        // ABORTED deleteTrailingText suppresses blind deleteBackward fallback completely
        sink.ops.clear()
        sink.trailingDeleteResult = TrailingDeleteResult.ABORTED
        controller.undoVoiceText("你好世界")
        advanceUntilIdle()
        assertTrue("Expected zero fallback deletes on ABORTED, got ${sink.ops}", sink.ops.isEmpty())

        // UNSUPPORTED fallback uses grapheme clusters (not raw code points!) for ZWJ emoji & combining accents
        sink.ops.clear()
        sink.trailingDeleteResult = TrailingDeleteResult.UNSUPPORTED
        assertEquals(1, countGraphemeClusters("👨‍👩‍👧‍👦"))
        assertEquals(1, countGraphemeClusters("e\u0301"))
        controller.undoVoiceText("hi👨‍👩‍👧‍👦e\u0301")
        advanceUntilIdle()
        assertEquals(listOf("delete:4"), sink.ops)

        // canExecute turning false mid-flush blocks BOTH composing flush writes AND voice commit + reports onResult(false)
        controller.closePanel()
        advanceUntilIdle()
        controller.dispatchKeyAction(KeyAction.Engine('n'.code))
        controller.dispatchKeyAction(KeyAction.Engine('i'.code))
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.isComposing)
        sink.ops.clear()
        var guardChecks = 0
        var commitResult: Boolean? = null
        controller.commitVoiceText(
            text = "blocked-mid-flush",
            // Passes initial pre-check, fails at flush sink write!
            canExecute = { ++guardChecks == 1 },
            onResult = { commitResult = it }
        )
        advanceUntilIdle()
        assertEquals(false, commitResult)
        assertTrue(
            "Expected zero leaked flush/voice writes when canExecute flips mid-flush, got ${sink.ops}",
            sink.ops.isEmpty()
        )

        // Detached (null) sink reports onResult(false) and never claims committed
        controller.detachSink(sink)
        commitResult = null
        controller.commitVoiceText("no-sink", onResult = { commitResult = it })
        advanceUntilIdle()
        assertEquals(false, commitResult)

        // Re-attach sink -> rejected commit (false) or throwing commit reports onResult(false)
        controller.attachSink(sink)
        controller.openPanel(KeyboardPanel.SKETCH)
        advanceUntilIdle()
        sink.commitAccepted = false
        commitResult = null
        controller.commitVoiceText("rejected", onResult = { commitResult = it })
        advanceUntilIdle()
        assertEquals(false, commitResult)

        sink.commitAccepted = true
        sink.throwOnCommit = true
        commitResult = null
        controller.commitVoiceText("throws", onResult = { commitResult = it })
        advanceUntilIdle()
        assertEquals(false, commitResult)

        // Accepted commit -> onResult(true) + explicit keepPanelOpen = false closes voice panel after commit
        sink.throwOnCommit = false
        commitResult = null
        controller.commitVoiceText("再见", keepPanelOpen = false, onResult = { commitResult = it })
        advanceUntilIdle()
        assertEquals(true, commitResult)
        assertEquals(KeyboardPanel.PRIMARY, controller.uiState.value.derived.panel)

        controller.close()
    }

    @Test
    fun embedInputConnectionSinkDeleteTrailingTextIsAtomicAndSafe() {
        var textBefore: CharSequence? = "你好👨‍👩‍👧‍👦"
        var commitResult = true
        var deleteResult = true
        val surroundingDeletes = mutableListOf<Pair<Int, Int>>()
        var keyEvents = 0
        val bridge = object : EmbedConnectionBridge {
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean = commitResult
            override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean = true
            override fun finishComposingText(): Boolean = true
            override fun sendDownUpKeyEvent(keyCode: Int, metaState: Int): Boolean {
                keyEvents++
                return true
            }
            override fun performEditorAction(editorAction: Int): Boolean = true
            override fun performPrivateCommand(action: String, payload: String): Boolean = true
            override fun getTextBeforeCursor(length: Int): CharSequence? = textBefore?.takeLast(length)
            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                surroundingDeletes += beforeLength to afterLength
                return deleteResult
            }
        }
        var activeBridge: EmbedConnectionBridge? = bridge
        val sink = EmbedInputConnectionSink(connectionProvider = { activeBridge })

        assertTrue(sink.commitTextConfirmed("ok"))
        commitResult = false
        assertFalse(sink.commitTextConfirmed("rejected"))
        commitResult = true
        activeBridge = null
        assertFalse(sink.commitTextConfirmed("null-ic"))
        activeBridge = bridge

        val zwj = "你好👨‍👩‍👧‍👦"
        assertEquals(TrailingDeleteResult.DELETED, sink.deleteTrailingText(zwj))
        assertEquals(listOf(zwj.length to 0), surroundingDeletes)

        // Mismatch, null getTextBeforeCursor, false deleteSurroundingText, or null IC all ABORT safely
        surroundingDeletes.clear()
        textBefore = "different"
        assertEquals(TrailingDeleteResult.ABORTED, sink.deleteTrailingText(zwj))
        textBefore = null
        assertEquals(TrailingDeleteResult.ABORTED, sink.deleteTrailingText(zwj))
        textBefore = zwj
        deleteResult = false
        assertEquals(TrailingDeleteResult.ABORTED, sink.deleteTrailingText(zwj))
        activeBridge = null
        assertEquals(TrailingDeleteResult.ABORTED, sink.deleteTrailingText(zwj))
        assertEquals(0, keyEvents)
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

    @Test
    fun newlineAndEnterActionsInPrimaryPanelAdaptToEditorAction() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = OrderedVoiceSink()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        controller.attachSink(sink)
        controller.updateEditorContext(
            EditorContext(
                inputType = EditorContext.TYPE_CLASS_TEXT or EditorContext.TYPE_TEXT_FLAG_MULTI_LINE,
                imeOptions = EditorContext.IME_ACTION_SEND
            )
        )
        advanceUntilIdle()
        assertEquals(KeyboardPanel.PRIMARY, controller.uiState.value.derived.panel)
        assertTrue(controller.uiState.value.editorContext.supportsNewline())

        sink.ops.clear()
        controller.dispatchKeyAction(KeyAction.Newline)
        advanceUntilIdle()
        assertEquals(listOf("commit:\n"), sink.ops)
        assertEquals(KeyboardPanel.PRIMARY, controller.uiState.value.derived.panel)

        sink.ops.clear()
        controller.dispatchKeyAction(KeyAction.Enter)
        advanceUntilIdle()
        assertEquals(listOf("editorAction:${EditorContext.IME_ACTION_SEND}"), sink.ops)

        controller.updateEditorContext(
            EditorContext(
                inputType = EditorContext.TYPE_CLASS_TEXT or EditorContext.TYPE_TEXT_FLAG_MULTI_LINE,
                imeOptions = EditorContext.IME_ACTION_UNSPECIFIED
            )
        )
        advanceUntilIdle()
        assertTrue(controller.uiState.value.editorContext.supportsNewline())
        sink.ops.clear()
        controller.dispatchKeyAction(KeyAction.Enter)
        advanceUntilIdle()
        assertEquals(listOf("key:${KeyCodes.KEYCODE_ENTER}"), sink.ops)

        // Unmerged embed ExtensionConfig.fieldKind and raw numeric inputType fail closed on supportsNewline()
        controller.updateEditorContext(
            EditorContext(
                inputType = EditorContext.TYPE_CLASS_TEXT or EditorContext.TYPE_TEXT_FLAG_MULTI_LINE,
                fieldKind = FieldKind.TEXT,
                extension = ExtensionConfig(fieldKind = FieldKind.URI)
            )
        )
        advanceUntilIdle()
        assertEquals(FieldKind.URI, controller.uiState.value.derived.fieldKind)
        assertFalse(controller.uiState.value.editorContext.supportsNewline())

        controller.updateEditorContext(
            EditorContext(inputType = EditorContext.TYPE_CLASS_NUMBER)
        )
        advanceUntilIdle()
        assertFalse(controller.uiState.value.editorContext.supportsNewline())

        controller.close()
    }

    @Test
    fun commitVoiceTextWithPostCommitActionRunsAtomicallyBeforeQueuedEventsAndHonorsGuard() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = OrderedVoiceSink()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        controller.attachSink(sink)
        controller.updateEditorContext(
            EditorContext(
                inputType = EditorContext.TYPE_CLASS_TEXT or EditorContext.TYPE_TEXT_FLAG_MULTI_LINE,
                imeOptions = EditorContext.IME_ACTION_SEND
            )
        )
        advanceUntilIdle()

        // 1. Backlogged commit + Enter followed immediately by Newline runs strictly commit -> Enter -> Newline
        sink.ops.clear()
        var firstResult: Boolean? = null
        controller.commitVoiceText(
            text = "第一条",
            postCommitAction = GuardedEditorAction.ENTER,
            onResult = { firstResult = it }
        )
        controller.dispatchKeyAction(KeyAction.Newline)
        advanceUntilIdle()
        assertEquals(true, firstResult)
        assertEquals(
            listOf("commit:第一条", "editorAction:${EditorContext.IME_ACTION_SEND}", "commit:\n"),
            sink.ops
        )

        // 2. Backlogged commit + Newline followed immediately by Enter runs strictly commit -> Newline -> Enter
        sink.ops.clear()
        var secondResult: Boolean? = null
        controller.commitVoiceText(
            text = "第一行",
            postCommitAction = GuardedEditorAction.NEWLINE,
            onResult = { secondResult = it }
        )
        controller.dispatchKeyAction(KeyAction.Enter)
        advanceUntilIdle()
        assertEquals(true, secondResult)
        assertEquals(
            listOf("commit:第一行", "commit:\n", "editorAction:${EditorContext.IME_ACTION_SEND}"),
            sink.ops
        )

        // 3. Rejected commit suppresses postCommitAction and reports onResult(false)
        sink.ops.clear()
        sink.commitAccepted = false
        var thirdResult: Boolean? = null
        controller.commitVoiceText(
            text = "被拒绝",
            postCommitAction = GuardedEditorAction.ENTER,
            onResult = { thirdResult = it }
        )
        advanceUntilIdle()
        assertEquals(false, thirdResult)
        assertTrue("Rejected commit must suppress postCommitAction: ${sink.ops}", sink.ops.isEmpty())

        // 4. Guard flipping false right after text commit suppresses postCommitAction cleanly
        sink.commitAccepted = true
        sink.ops.clear()
        var guardChecks = 0
        var fourthResult: Boolean? = null
        controller.commitVoiceText(
            text = "刚提交",
            canExecute = { ++guardChecks <= 2 },
            postCommitAction = GuardedEditorAction.ENTER,
            onResult = { fourthResult = it }
        )
        advanceUntilIdle()
        assertEquals(true, fourthResult)
        assertEquals(listOf("commit:刚提交"), sink.ops)

        controller.close()
    }

    @Test
    fun dispatchGuardedEditorActionFencesSinkAndPreservesComposingWhenGuardIsFalse() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = OrderedVoiceSink()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        controller.attachSink(sink)
        controller.updateEditorContext(
            EditorContext(
                inputType = EditorContext.TYPE_CLASS_TEXT or EditorContext.TYPE_TEXT_FLAG_MULTI_LINE,
                imeOptions = EditorContext.IME_ACTION_SEND
            )
        )
        advanceUntilIdle()

        // Start active Pinyin composing and verify false guard drops ZERO sink writes and keeps composing intact
        controller.dispatchKeyAction(KeyAction.Engine('n'.code))
        controller.dispatchKeyAction(KeyAction.Engine('i'.code))
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.isComposing)

        sink.ops.clear()
        var allow = true
        controller.dispatchGuardedEditorAction(GuardedEditorAction.ENTER) { allow }
        controller.dispatchGuardedEditorAction(GuardedEditorAction.NEWLINE) { allow }
        allow = false
        advanceUntilIdle()
        assertTrue("False guard must suppress Enter/Newline sink writes: ${sink.ops}", sink.ops.isEmpty())
        assertTrue(
            "False guard must preserve active engine composing state",
            controller.uiState.value.snapshot.isComposing
        )

        // With guard restored true, guarded Enter & Newline execute cleanly on the active editor
        controller.dispatchKeyAction(KeyAction.ClearPreedit)
        advanceUntilIdle()
        sink.ops.clear()
        allow = true
        controller.dispatchGuardedEditorAction(GuardedEditorAction.ENTER) { allow }
        controller.dispatchGuardedEditorAction(GuardedEditorAction.NEWLINE) { allow }
        advanceUntilIdle()
        assertEquals(listOf("editorAction:${EditorContext.IME_ACTION_SEND}", "commit:\n"), sink.ops)

        controller.close()
    }

    @Test
    fun dispatchGuardedEnterBlocksComposingCommitAndTerminalFlushWhenGuardFlips() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = OrderedVoiceSink()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        controller.attachSink(sink)
        controller.updateEditorContext(
            EditorContext(
                inputType = EditorContext.TYPE_CLASS_TEXT,
                imeOptions = EditorContext.IME_ACTION_SEND
            )
        )
        advanceUntilIdle()

        // 1. Standard Pinyin composing ("ni" -> CommitText): guard passes pre-checks (1 & 2), flips false at sink write (3)
        controller.dispatchKeyAction(KeyAction.Engine('n'.code))
        controller.dispatchKeyAction(KeyAction.Engine('i'.code))
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.isComposing)
        sink.ops.clear()
        var stdChecks = 0
        controller.dispatchGuardedEditorAction(GuardedEditorAction.ENTER) { ++stdChecks <= 2 }
        advanceUntilIdle()
        assertTrue("Guard flip before applyEngineResult must suppress commit: ${sink.ops}", sink.ops.isEmpty())
        assertFalse(
            "Standard engine must not retain stale composing state after blocked commit",
            controller.uiState.value.snapshot.isComposing
        )

        // 2. TERMINAL PINYIN_26 composing ("ni"): blocks BOTH initial pre-check=false AND late sink-write flip
        controller.dispatchKeyAction(KeyAction.ClearPreedit)
        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.TERMINAL))
        controller.setLanguage(Language.CHINESE)
        controller.dispatchKeyAction(KeyAction.Engine('n'.code))
        controller.dispatchKeyAction(KeyAction.Engine('i'.code))
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.isComposing)
        sink.ops.clear()
        controller.dispatchGuardedEditorAction(GuardedEditorAction.ENTER) { false }
        advanceUntilIdle()
        assertTrue("Pre-check false in terminal must suppress sink writes: ${sink.ops}", sink.ops.isEmpty())
        assertTrue("Pre-check false in terminal must preserve composing", controller.uiState.value.snapshot.isComposing)

        var term26Checks = 0
        controller.dispatchGuardedEditorAction(GuardedEditorAction.ENTER) { ++term26Checks <= 2 }
        advanceUntilIdle()
        assertTrue("Late guard flip in terminal PINYIN_26 must suppress commit: ${sink.ops}", sink.ops.isEmpty())
        assertFalse(
            "Terminal PINYIN_26 must not retain stale composing state after blocked commit",
            controller.uiState.value.snapshot.isComposing
        )

        // 3. TERMINAL PINYIN_T9 composing ("64" -> commitRawComposingLatin): blocks on late sink-write flip & keeps composing
        controller.dispatchKeyAction(KeyAction.ClearPreedit)
        controller.setChineseScheme(ChineseScheme.PINYIN_T9)
        controller.dispatchKeyAction(KeyAction.Engine('6'.code))
        controller.dispatchKeyAction(KeyAction.Engine('4'.code))
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.isComposing)
        sink.ops.clear()
        var termT9Checks = 0
        controller.dispatchGuardedEditorAction(GuardedEditorAction.ENTER) { ++termT9Checks <= 3 }
        advanceUntilIdle()
        assertTrue(
            "Late guard flip in terminal PINYIN_T9 must suppress raw Latin commit: ${sink.ops}",
            sink.ops.isEmpty()
        )
        assertTrue(
            "Late guard flip in terminal PINYIN_T9 must keep composing intact",
            controller.uiState.value.snapshot.isComposing
        )

        controller.close()
    }

    @Test
    fun tryInterceptKeyDuringVoiceRoutesBusyActionsAndClearsIdleBanner() {
        val events = mutableListOf<VoiceUiAction>()
        val busyChrome = HostChrome(
            voiceState = VoicePanelState(phase = VoicePhase.RECORDING),
            onVoiceEvent = { events += it }
        )

        assertTrue(tryInterceptKeyDuringVoice(busyChrome, KeyAction.Enter))
        assertTrue(tryInterceptKeyDuringVoice(busyChrome, KeyAction.Newline))
        assertTrue(tryInterceptKeyDuringVoice(busyChrome, KeyAction.Backspace))
        assertTrue(tryInterceptKeyDuringVoice(busyChrome, KeyAction.Text("a")))
        // Navigation bypasses voice buffering so drawer/panel switch aborts cleanly
        assertFalse(tryInterceptKeyDuringVoice(busyChrome, KeyAction.ToggleDrawer))
        assertEquals(
            listOf(
                VoiceUiAction.SubmitEnter,
                VoiceUiAction.SubmitNewline,
                VoiceUiAction.Cancel,
                VoiceUiAction.BufferKeyWhileBusy(KeyAction.Text("a"))
            ),
            events
        )

        // Idle post-insert banner dismisses on typing while letting the key dispatch through
        events.clear()
        val undoChrome = HostChrome(
            voiceState = VoicePanelState(phase = VoicePhase.IDLE, lastAutoInsertedText = "你好"),
            onVoiceEvent = { events += it }
        )
        assertFalse(tryInterceptKeyDuringVoice(undoChrome, KeyAction.Text("b")))
        assertEquals(listOf(VoiceUiAction.ClearUndoBanner), events)
    }

    @Test
    fun commitVoiceTextRunsPostCommitKeysBeforePostCommitActionAndFencesGuardedKeys() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = OrderedVoiceSink()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        controller.attachSink(sink)
        controller.updateEditorContext(
            EditorContext(
                inputType = EditorContext.TYPE_CLASS_TEXT or EditorContext.TYPE_TEXT_FLAG_MULTI_LINE,
                imeOptions = EditorContext.IME_ACTION_SEND
            )
        )
        advanceUntilIdle()

        // 1. postCommitKeys execute strictly between transcript commit and postCommitAction
        sink.ops.clear()
        controller.commitVoiceText(
            text = "你好",
            postCommitKeys = listOf(KeyAction.Text("!")),
            postCommitAction = GuardedEditorAction.ENTER
        )
        advanceUntilIdle()
        assertEquals(
            listOf("commit:你好", "commit:!", "editorAction:${EditorContext.IME_ACTION_SEND}"),
            sink.ops
        )

        // 2. Late guard flip at actor execution time blocks dispatchGuardedKeyAction
        sink.ops.clear()
        var sessionValid = true
        controller.dispatchGuardedKeyAction(KeyAction.Text("x")) { sessionValid }
        sessionValid = false
        advanceUntilIdle()
        assertTrue("Stale guarded key action must not leak: ${sink.ops}", sink.ops.isEmpty())

        controller.close()
    }
}
