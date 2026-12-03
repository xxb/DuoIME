// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.EngineKeyEvent
import dev.duoime.core.engine.EngineOptions
import dev.duoime.core.engine.EngineSchemas
import dev.duoime.core.engine.InputEngine
import dev.duoime.core.engine.InputSink
import dev.duoime.core.handwriting.HandwritingCandidate
import dev.duoime.core.handwriting.HandwritingRecognizer
import dev.duoime.core.handwriting.HandwritingRequest
import dev.duoime.core.handwriting.HandwritingResult
import dev.duoime.core.handwriting.HandwritingStatus
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.CandidateItem
import dev.duoime.core.model.ClipboardPauseReason
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.ExtensionModifierLatch
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyProcessResult
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.Language
import dev.duoime.core.model.SinkCapabilities
import dev.duoime.core.protocol.ExtensionActionType
import dev.duoime.core.protocol.ExtensionToolbarButton
import dev.duoime.core.sketch.SketchMode
import dev.duoime.core.sketch.SketchPoint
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
class ComposingRoutingAndGuardedKeyTest {

    private companion object {
        private const val KEYCODE_MOVE_HOME = 122
        private const val KEYCODE_MOVE_END = 123
    }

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

        override fun sendHostCommand(id: String, payload: String): Boolean {
            events.add("host:$id:$payload")
            return true
        }
    }

    private class MultiPageFakeEngine : InputEngine {
        var composing = false
            private set
        var preedit = ""
            private set
        var currentPage = 0
            private set
        val appliedOptions = mutableMapOf<String, Boolean>()
        val selectedSchemas = mutableListOf<String>()
        private var currentSchema = EngineSchemas.PINYIN_26

        private val pages: List<List<CandidateItem>> = List(4) { page ->
            List(5) { idx -> CandidateItem(text = "词${page}_$idx", indexOnPage = idx) }
        }
        private val _state = MutableStateFlow(EngineSnapshot(schemaId = currentSchema))
        override val state: StateFlow<EngineSnapshot> = _state

        override fun onKey(event: EngineKeyEvent): KeyProcessResult {
            when (event.keysym) {
                KeyCodes.KEYSYM_BACKSPACE -> {
                    if (!composing || preedit.isEmpty()) return KeyProcessResult.PassThrough
                    preedit = preedit.dropLast(1)
                    if (preedit.isEmpty()) {
                        composing = false
                        currentPage = 0
                    }
                    publish()
                    return KeyProcessResult.Consumed
                }
                KeyCodes.KEYSYM_SPACE -> {
                    return selectCandidate(0)
                }
                KeyCodes.KEYSYM_RETURN -> {
                    if (!composing) return KeyProcessResult.PassThrough
                    val committed = preedit
                    composing = false
                    preedit = ""
                    currentPage = 0
                    publish()
                    return KeyProcessResult.CommitText(committed)
                }
                else -> {
                    val ch = event.keysym.toChar()
                    preedit += ch
                    composing = true
                    currentPage = 0
                    publish()
                    return KeyProcessResult.Consumed
                }
            }
        }

        override fun selectCandidate(indexOnPage: Int): KeyProcessResult {
            if (!composing) return KeyProcessResult.PassThrough
            val chosen = pages[currentPage].getOrNull(indexOnPage)?.text ?: return KeyProcessResult.PassThrough
            composing = false
            preedit = ""
            currentPage = 0
            publish()
            return KeyProcessResult.CommitText(chosen)
        }

        override fun page(forward: Boolean): Boolean {
            if (!composing) return false
            val next = if (forward) currentPage + 1 else currentPage - 1
            if (next !in pages.indices) return false
            currentPage = next
            publish()
            return true
        }

        override fun setOption(name: String, on: Boolean) {
            appliedOptions[name] = on
            if (name == EngineOptions.INCOGNITO && on && composing) {
                composing = false
                preedit = ""
                currentPage = 0
                publish()
            }
        }

        override fun selectSchema(id: String): Boolean {
            currentSchema = id
            selectedSchemas.add(id)
            publish()
            return true
        }

        override fun reset() {
            composing = false
            preedit = ""
            currentPage = 0
            publish()
        }

        private fun publish() {
            val mode = if (currentSchema == EngineSchemas.ENGLISH) InputMode.ENGLISH else InputMode.PINYIN_26
            _state.value = if (!composing) {
                EngineSnapshot(mode = mode, schemaId = currentSchema)
            } else {
                EngineSnapshot(
                    mode = mode,
                    schemaId = currentSchema,
                    preedit = preedit,
                    composingText = preedit,
                    candidates = pages[currentPage],
                    highlightedIndex = 0,
                    pageIndex = currentPage,
                    hasPrevPage = currentPage > 0,
                    hasNextPage = currentPage < pages.lastIndex,
                    isComposing = true
                )
            }
        }
    }

    private fun fakeHandwritingRecognizer(candidates: List<HandwritingCandidate>): HandwritingRecognizer =
        object : HandwritingRecognizer {
            override val status: HandwritingStatus = HandwritingStatus.READY
            override suspend fun recognize(request: HandwritingRequest): HandwritingResult =
                HandwritingResult(candidates, HandwritingStatus.READY)
            override fun reloadModel(): HandwritingStatus = HandwritingStatus.READY
            override fun close() = Unit
        }

    private fun startComposing(controller: KeyboardController, text: String = "ni") {
        for (ch in text) {
            controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(ch)))
        }
    }

    @Test
    fun codeKeyComposingPolicyCoversEscapeNavPagingEnterDelFlushAndModifiers() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val engine = MultiPageFakeEngine()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { engine }
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        // Open cursor pad + drawer -> DPAD/PAGE still route to composing candidates
        controller.dispatchKeyAction(KeyAction.ToggleCursorPad)
        controller.toggleDrawer()
        startComposing(controller, "ni")
        advanceUntilIdle()
        assertTrue(controller.uiState.value.derived.drawerOpen)
        assertTrue(controller.uiState.value.snapshot.isComposing)
        sink.events.clear()

        // 1) DPAD_RIGHT moves highlight; PAGE_DOWN/UP pages; zero sink leaks
        controller.dispatchKeyAction(KeyAction.Code(KeyCodes.KEYCODE_DPAD_RIGHT))
        controller.dispatchKeyAction(KeyAction.Code(KeyCodes.KEYCODE_PAGE_DOWN))
        advanceUntilIdle()
        assertEquals(1, controller.uiState.value.snapshot.pageIndex)
        assertTrue(sink.events.isEmpty())
        controller.dispatchKeyAction(KeyAction.Code(KeyCodes.KEYCODE_PAGE_UP))
        advanceUntilIdle()
        assertEquals(0, controller.uiState.value.snapshot.pageIndex)

        // Close drawer -> DPAD_DOWN expands, DPAD_UP collapses at top boundary
        controller.toggleDrawer()
        controller.dispatchKeyAction(KeyAction.Code(KeyCodes.KEYCODE_DPAD_DOWN))
        advanceUntilIdle()
        assertTrue(controller.uiState.value.derived.candidatesExpanded)
        controller.dispatchKeyAction(KeyAction.Code(KeyCodes.KEYCODE_DPAD_UP))
        advanceUntilIdle()
        assertFalse(controller.uiState.value.derived.candidatesExpanded)
        assertTrue(sink.events.isEmpty())

        // 2) ESC cancels composition cleanly and swallows raw ESC
        controller.dispatchKeyAction(KeyAction.Code(KeyCodes.KEYCODE_ESCAPE))
        advanceUntilIdle()
        assertFalse(controller.uiState.value.snapshot.isComposing)
        assertEquals(listOf("compose:<clear>"), sink.events)
        sink.events.clear()

        // Idle ESC passes through
        controller.dispatchKeyAction(KeyAction.Code(KeyCodes.KEYCODE_ESCAPE))
        advanceUntilIdle()
        assertEquals(listOf("key:${KeyCodes.KEYCODE_ESCAPE}:0"), sink.events)
        sink.events.clear()

        // 3) DEL routes to dispatchBackspace without engaging hold-brake
        startComposing(controller, "ni")
        advanceUntilIdle()
        sink.events.clear()
        controller.dispatchKeyAction(KeyAction.Code(KeyCodes.KEYCODE_DEL))
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.isComposing)
        assertEquals("n", controller.uiState.value.snapshot.preedit)
        assertNull(controller.uiState.value.brakedHoldToken)
        assertEquals(listOf("compose:n"), sink.events)

        // 4) TAB, HOME, END flush composition BEFORE sending key
        sink.events.clear()
        controller.dispatchKeyAction(KeyAction.Code(KeyCodes.KEYCODE_TAB))
        advanceUntilIdle()
        assertEquals(listOf("commit:词0_0", "compose:<clear>", "key:${KeyCodes.KEYCODE_TAB}:0"), sink.events)

        for (navKey in listOf(KEYCODE_MOVE_HOME, KEYCODE_MOVE_END)) {
            startComposing(controller, "ni")
            advanceUntilIdle()
            sink.events.clear()
            controller.dispatchKeyAction(KeyAction.Code(navKey))
            advanceUntilIdle()
            assertEquals(listOf("commit:词0_0", "compose:<clear>", "key:$navKey:0"), sink.events)
        }

        // 5) ENTER & NUMPAD_ENTER commit raw Latin in TERMINAL field
        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.TERMINAL))
        for (enterKey in listOf(KeyCodes.KEYCODE_ENTER, KeyCodes.KEYCODE_NUMPAD_ENTER)) {
            startComposing(controller, "ls")
            advanceUntilIdle()
            sink.events.clear()
            controller.dispatchKeyAction(KeyAction.Code(enterKey))
            advanceUntilIdle()
            assertEquals(listOf("commit:ls", "compose:<clear>"), sink.events)
        }

        // 6) Ctrl chord DISCARDS composition (zero commit leak); Shift-only FLUSHES (no candidate hijack)
        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.TEXT))
        startComposing(controller, "ni")
        advanceUntilIdle()
        sink.events.clear()
        controller.dispatchKeyAction(KeyAction.Code(KeyCodes.KEYCODE_DPAD_LEFT, metaState = KeyCodes.META_CTRL_ON))
        advanceUntilIdle()
        assertFalse(controller.uiState.value.snapshot.isComposing)
        assertEquals(
            listOf("compose:<clear>", "key:${KeyCodes.KEYCODE_DPAD_LEFT}:${KeyCodes.META_CTRL_ON}"),
            sink.events
        )

        startComposing(controller, "ni")
        advanceUntilIdle()
        sink.events.clear()
        controller.dispatchKeyAction(KeyAction.Code(KeyCodes.KEYCODE_DPAD_LEFT, metaState = KeyCodes.META_SHIFT_ON))
        advanceUntilIdle()
        assertEquals(
            listOf("commit:词0_0", "compose:<clear>", "key:${KeyCodes.KEYCODE_DPAD_LEFT}:${KeyCodes.META_SHIFT_ON}"),
            sink.events
        )

        controller.close()
        advanceUntilIdle()
    }

    @Test
    fun extensionSendKeyAndHostCommandShareUnifiedComposingPolicy() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val engine = MultiPageFakeEngine()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { engine }
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        val escBtn = ExtensionToolbarButton("esc", "ESC", ExtensionActionType.SEND_KEY, "${KeyCodes.KEYCODE_ESCAPE}")
        val rightBtn = ExtensionToolbarButton(
            "right",
            "→",
            ExtensionActionType.SEND_KEY,
            "${KeyCodes.KEYCODE_DPAD_RIGHT}"
        )
        val pgDnBtn = ExtensionToolbarButton(
            "pgdn",
            "PgDn",
            ExtensionActionType.SEND_KEY,
            "${KeyCodes.KEYCODE_PAGE_DOWN}"
        )
        val enterBtn = ExtensionToolbarButton("ret", "Ret", ExtensionActionType.SEND_KEY, "${KeyCodes.KEYCODE_ENTER}")
        val delBtn = ExtensionToolbarButton("del", "Del", ExtensionActionType.SEND_KEY, "${KeyCodes.KEYCODE_DEL}")
        val tabBtn = ExtensionToolbarButton("tab", "TAB", ExtensionActionType.SEND_KEY, "${KeyCodes.KEYCODE_TAB}")
        val ctrlBtn = ExtensionToolbarButton("ctrl", "CTRL", ExtensionActionType.MODIFIER, "ctrl")
        val tmuxBtn = ExtensionToolbarButton("tmux", "^B", ExtensionActionType.HOST_COMMAND, "tmux_prefix")

        // Composing: SEND_KEY DPAD/PGDN navigates/pages; ESC cancels
        startComposing(controller, "ni")
        advanceUntilIdle()
        sink.events.clear()
        controller.dispatchExtensionButton(rightBtn)
        controller.dispatchExtensionButton(pgDnBtn)
        advanceUntilIdle()
        assertEquals(1, controller.uiState.value.snapshot.pageIndex)
        assertTrue(sink.events.isEmpty())
        controller.dispatchExtensionButton(escBtn)
        advanceUntilIdle()
        assertFalse(controller.uiState.value.snapshot.isComposing)
        assertEquals(listOf("compose:<clear>"), sink.events)

        // Composing: SEND_KEY DEL -> Backspace; SEND_KEY TAB -> Flush + key
        startComposing(controller, "ni")
        advanceUntilIdle()
        sink.events.clear()
        controller.dispatchExtensionButton(delBtn)
        advanceUntilIdle()
        assertEquals("n", controller.uiState.value.snapshot.preedit)
        assertEquals(listOf("compose:n"), sink.events)

        sink.events.clear()
        controller.dispatchExtensionButton(tabBtn)
        advanceUntilIdle()
        assertEquals(listOf("commit:词0_0", "compose:<clear>", "key:${KeyCodes.KEYCODE_TAB}:0"), sink.events)

        // Composing: SEND_KEY ENTER in TERMINAL -> raw Latin commit
        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.TERMINAL))
        startComposing(controller, "pwd")
        advanceUntilIdle()
        sink.events.clear()
        controller.dispatchExtensionButton(enterBtn)
        advanceUntilIdle()
        assertEquals(listOf("commit:pwd", "compose:<clear>"), sink.events)

        // Composing: HOST_COMMAND flushes composition BEFORE host command
        startComposing(controller, "ni")
        advanceUntilIdle()
        sink.events.clear()
        controller.dispatchExtensionButton(tmuxBtn)
        advanceUntilIdle()
        assertEquals(listOf("commit:词0_0", "compose:<clear>", "host:tmux:tmux_prefix"), sink.events)

        // Composing: One-shot Ctrl modifier + SEND_KEY discards composition and clears one-shot
        startComposing(controller, "ni")
        advanceUntilIdle()
        sink.events.clear()
        controller.dispatchExtensionButton(ctrlBtn)
        controller.dispatchExtensionButton(rightBtn)
        advanceUntilIdle()
        assertEquals(ExtensionModifierLatch.OFF, controller.uiState.value.extensionModifiers.ctrl)
        assertEquals(
            listOf("compose:<clear>", "key:${KeyCodes.KEYCODE_DPAD_RIGHT}:${KeyCodes.META_CTRL_ON}"),
            sink.events
        )

        // Idle: SEND_KEY ESC/TAB/DPAD and HOST_COMMAND pass straight through
        sink.events.clear()
        controller.dispatchExtensionButton(escBtn)
        controller.dispatchExtensionButton(rightBtn)
        controller.dispatchExtensionButton(tabBtn)
        controller.dispatchExtensionButton(tmuxBtn)
        advanceUntilIdle()
        assertEquals(
            listOf(
                "key:${KeyCodes.KEYCODE_ESCAPE}:0",
                "key:${KeyCodes.KEYCODE_DPAD_RIGHT}:0",
                "key:${KeyCodes.KEYCODE_TAB}:0",
                "host:tmux:tmux_prefix"
            ),
            sink.events
        )

        controller.close()
        advanceUntilIdle()
    }

    @Test
    fun dispatchGuardedKeyCoversComposingHandwritingEmptyHandwritingIdleAndClosed() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val recognizer = fakeHandwritingRecognizer(
            listOf(HandwritingCandidate("大", 0.9f), HandwritingCandidate("天", 0.8f))
        )
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                handwritingRecognizerFactory = { recognizer },
                handwritingDebounceMs = 0L
            ),
            engineFactory = { MultiPageFakeEngine() }
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        val passThroughs = mutableListOf<String>()
        fun guarded(keyCode: Int, meta: Int = 0, tag: String) {
            controller.dispatchGuardedKey(keyCode, meta) { passThroughs.add(tag) }
        }

        // 1) Idle (even with drawer open) passes through every key
        controller.toggleDrawer()
        advanceUntilIdle()
        guarded(KeyCodes.KEYCODE_ESCAPE, tag = "idle_esc")
        guarded(KeyCodes.KEYCODE_DPAD_LEFT, tag = "idle_left")
        guarded(KeyCodes.KEYCODE_ENTER, tag = "idle_enter")
        guarded(KeyCodes.KEYCODE_DEL, tag = "idle_del")
        guarded(KeyCodes.KEYCODE_TAB, tag = "idle_tab")
        advanceUntilIdle()
        assertEquals(listOf("idle_esc", "idle_left", "idle_enter", "idle_del", "idle_tab"), passThroughs)
        controller.toggleDrawer()
        advanceUntilIdle()

        // 2) Composing: DPAD/PGDN/DEL/ENTER/ESC consumed; TAB flushes then passes through; Ctrl discards then passes
        passThroughs.clear()
        startComposing(controller, "ni")
        advanceUntilIdle()
        sink.events.clear()
        guarded(KeyCodes.KEYCODE_DPAD_RIGHT, tag = "cmp_right")
        guarded(KeyCodes.KEYCODE_PAGE_DOWN, tag = "cmp_pgdn")
        guarded(KeyCodes.KEYCODE_DEL, tag = "cmp_del")
        guarded(KeyCodes.KEYCODE_ESCAPE, tag = "cmp_esc")
        advanceUntilIdle()
        assertTrue(passThroughs.isEmpty())
        assertFalse(controller.uiState.value.snapshot.isComposing)
        assertEquals(listOf("compose:n", "compose:<clear>"), sink.events)

        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.TERMINAL))
        advanceUntilIdle()
        startComposing(controller, "ls")
        advanceUntilIdle()
        sink.events.clear()
        guarded(KeyCodes.KEYCODE_ENTER, tag = "cmp_term_enter")
        advanceUntilIdle()
        assertTrue(passThroughs.isEmpty())
        assertEquals(listOf("commit:ls", "compose:<clear>"), sink.events)

        startComposing(controller, "ni")
        advanceUntilIdle()
        sink.events.clear()
        guarded(KeyCodes.KEYCODE_TAB, tag = "cmp_tab")
        advanceUntilIdle()
        assertEquals(listOf("cmp_tab"), passThroughs)
        assertEquals(listOf("commit:词0_0", "compose:<clear>"), sink.events)

        passThroughs.clear()
        startComposing(controller, "ni")
        advanceUntilIdle()
        sink.events.clear()
        guarded(KeyCodes.KEYCODE_C, meta = KeyCodes.META_CTRL_ON, tag = "cmp_ctrl_c")
        advanceUntilIdle()
        assertEquals(listOf("cmp_ctrl_c"), passThroughs)
        assertEquals(listOf("compose:<clear>"), sink.events)

        // 3) Handwriting: empty panel + ESC passes through; with candidates ESC cancels & ENTER commits
        passThroughs.clear()
        controller.openPanel(KeyboardPanel.SKETCH)
        controller.dispatchKeyAction(KeyAction.SetSketchMode(SketchMode.HANDWRITING))
        advanceUntilIdle()
        guarded(KeyCodes.KEYCODE_ESCAPE, tag = "hw_empty_esc")
        advanceUntilIdle()
        assertEquals(listOf("hw_empty_esc"), passThroughs)

        passThroughs.clear()
        controller.sketchBoardState.beginStroke(SketchPoint(0.1f, 0.1f))
        controller.sketchBoardState.finishStroke()
        advanceUntilIdle()
        assertTrue(controller.sketchBoardState.hasHandwritingStrokes)
        sink.events.clear()
        guarded(KeyCodes.KEYCODE_ESCAPE, tag = "hw_cand_esc")
        advanceUntilIdle()
        assertTrue(passThroughs.isEmpty())
        assertFalse(controller.sketchBoardState.hasHandwritingStrokes)
        assertFalse(controller.isSelectionActive.value)

        controller.sketchBoardState.beginStroke(SketchPoint(0.2f, 0.2f))
        controller.sketchBoardState.finishStroke()
        advanceUntilIdle()
        sink.events.clear()
        guarded(KeyCodes.KEYCODE_DPAD_RIGHT, tag = "hw_cand_right")
        guarded(KeyCodes.KEYCODE_ENTER, tag = "hw_cand_enter")
        advanceUntilIdle()
        assertTrue(passThroughs.isEmpty())
        assertEquals(listOf("commit:天"), sink.events)

        // 4) Closed controller invokes onPassThrough synchronously
        controller.close()
        advanceUntilIdle()
        passThroughs.clear()
        guarded(KeyCodes.KEYCODE_ESCAPE, tag = "closed_esc")
        assertEquals(listOf("closed_esc"), passThroughs)
    }

    @Test
    fun zeroSwapTerminalPasswordPrivacyClearsCompositionDisablesLearningAndKeepsVoiceUnlocked() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val engine = MultiPageFakeEngine()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { engine }
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        // Compose in Chinese, then follow the documented terminal password transition:
        // dismiss pre-edit (ESC) -> setLanguage(ENGLISH) -> updateEditorContext(TERMINAL, incognito=true, restarting=true)
        startComposing(controller, "ni")
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.isComposing)
        sink.events.clear()
        engine.selectedSchemas.clear()

        controller.dispatchGuardedKey(KeyCodes.KEYCODE_ESCAPE)
        controller.setLanguage(Language.ENGLISH)
        controller.updateEditorContext(
            EditorContext(fieldKind = FieldKind.TERMINAL, incognito = true),
            restarting = true
        )
        advanceUntilIdle()

        assertFalse(controller.uiState.value.snapshot.isComposing)
        assertTrue("Expected zero commit leak in ${sink.events}", sink.events.none { it.startsWith("commit:") })
        assertEquals(listOf(EngineSchemas.ENGLISH), engine.selectedSchemas)
        assertEquals(Language.ENGLISH, controller.uiState.value.derived.effectiveLanguage)
        assertEquals(true, engine.appliedOptions[EngineOptions.INCOGNITO])
        assertEquals(ClipboardPauseReason.INCOGNITO, controller.uiState.value.clipboardState.pauseReason)
        assertFalse(controller.uiState.value.prefs.incognito)
        assertTrue(controller.uiState.value.derived.effectiveIncognito)

        // Voice stays unlocked under incognito (#80)
        controller.openPanel(KeyboardPanel.VOICE)
        advanceUntilIdle()
        assertEquals(KeyboardPanel.VOICE, controller.uiState.value.derived.panel)
        controller.closePanel()

        // Exiting terminal password prompt restores non-incognito and allows Chinese again cleanly
        controller.updateEditorContext(
            EditorContext(fieldKind = FieldKind.TERMINAL, incognito = false),
            restarting = true
        )
        controller.setLanguage(Language.CHINESE)
        advanceUntilIdle()
        assertEquals(false, engine.appliedOptions[EngineOptions.INCOGNITO])
        assertEquals(ClipboardPauseReason.NONE, controller.uiState.value.clipboardState.pauseReason)
        assertEquals(Language.CHINESE, controller.uiState.value.derived.effectiveLanguage)

        controller.close()
        advanceUntilIdle()
    }
}
