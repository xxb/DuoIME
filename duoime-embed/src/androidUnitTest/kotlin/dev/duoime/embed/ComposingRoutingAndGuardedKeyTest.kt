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
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.ClipboardPauseReason
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.ExtensionModifierLatch
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.HostModifiers
import dev.duoime.core.model.InputConstraints
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyProcessResult
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.core.model.Language
import dev.duoime.core.model.SessionState
import dev.duoime.core.model.SinkCapabilities
import dev.duoime.core.model.deriveKeyboardState
import dev.duoime.core.protocol.ExtensionActionType
import dev.duoime.core.protocol.ExtensionToolbarButton
import dev.duoime.core.sketch.SketchMode
import dev.duoime.core.sketch.SketchPoint
import dev.duoime.ui.sketch.SketchBoardState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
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

        // Voice runs inline without leaving PRIMARY under editor incognito (#80, #152)
        assertEquals(KeyboardPanel.PRIMARY, controller.uiState.value.derived.panel)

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

    @Test
    fun parseExtensionSendKeySpecSupportsNumericAndNamedOrCharChordsCleanly() {
        assertEquals(KeyCodes.KEYCODE_ESCAPE to 0, parseExtensionSendKeySpec("111"))
        assertEquals(KeyCodes.KEYCODE_B to KeyCodes.META_CTRL_ON, parseExtensionSendKeySpec("ctrl+b"))
        assertEquals(KeyCodes.KEYCODE_B to KeyCodes.META_CTRL_ON, parseExtensionSendKeySpec("CTRL+B"))
        assertEquals(KeyCodes.KEYCODE_B to KeyCodes.META_ALT_ON, parseExtensionSendKeySpec("alt+b"))
        assertEquals(KeyCodes.KEYCODE_1 to KeyCodes.META_CTRL_ON, parseExtensionSendKeySpec("ctrl+1"))
        assertEquals(KeyCodes.KEYCODE_7 to KeyCodes.META_ALT_ON, parseExtensionSendKeySpec("alt+7"))
        assertEquals(KeyCodes.KEYCODE_0 to KeyCodes.META_CTRL_ON, parseExtensionSendKeySpec("ctrl+0"))
        assertEquals(KeyCodes.KEYCODE_ESCAPE to KeyCodes.META_CTRL_ON, parseExtensionSendKeySpec("ctrl+111"))
        assertEquals(KeyCodes.KEYCODE_TAB to KeyCodes.META_SHIFT_ON, parseExtensionSendKeySpec("shift+tab"))
        assertEquals(
            KeyCodes.KEYCODE_C to (KeyCodes.META_CTRL_ON or KeyCodes.META_SHIFT_ON),
            parseExtensionSendKeySpec("ctrl+shift+c")
        )
        assertEquals(KeyCodes.KEYCODE_LEFT_BRACKET to KeyCodes.META_CTRL_ON, parseExtensionSendKeySpec("ctrl+["))
        assertEquals(
            KeyCodes.KEYCODE_EQUALS to (KeyCodes.META_CTRL_ON or KeyCodes.META_SHIFT_ON),
            parseExtensionSendKeySpec("ctrl++")
        )

        assertNull(parseExtensionSendKeySpec(""))
        assertNull(parseExtensionSendKeySpec("0"))
        assertNull(parseExtensionSendKeySpec("-1"))
        assertNull(parseExtensionSendKeySpec("foo"))
        assertNull(parseExtensionSendKeySpec("ctrl+"))
        assertNull(parseExtensionSendKeySpec("+b"))
        assertNull(parseExtensionSendKeySpec("foo+b"))
        assertNull(parseExtensionSendKeySpec("ctrl+unknown"))
    }

    @Test
    fun chordModifierActivationAndSendKeyChordsDiscardComposingAndPreserveChineseSession() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val engine = MultiPageFakeEngine()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { engine },
            hostCallbacks = KeyboardHostCallbacks(shouldStartAsciiLatch = { it == "/" })
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        val ctrlMod = ExtensionToolbarButton("ctrl", "CTRL", ExtensionActionType.MODIFIER, "ctrl")
        val altMod = ExtensionToolbarButton("alt", "ALT", ExtensionActionType.MODIFIER, "alt")
        val shiftMod = ExtensionToolbarButton("shift", "SHIFT", ExtensionActionType.MODIFIER, "shift")
        val ctrlBBtn = ExtensionToolbarButton("ctrl_b", "^B", ExtensionActionType.SEND_KEY, "ctrl+b")

        // 1a) Tapping CTRL while composing in Chinese 26-key discards pre-edit, keeps logical
        //     CHINESE session/schema untouched, transiently projects ASCII QWERTY (including ','/'.'),
        //     and restores Chinese QWERTY automatically after firing Ctrl+G.
        engine.selectedSchemas.clear()
        startComposing(controller, "ni")
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.isComposing)
        sink.events.clear()

        controller.dispatchExtensionButton(ctrlMod)
        advanceUntilIdle()
        assertFalse(controller.uiState.value.snapshot.isComposing)
        assertEquals(Language.CHINESE, controller.uiState.value.derived.effectiveLanguage)
        assertEquals(InputMode.PINYIN_26, controller.uiState.value.derived.activeMode)
        assertEquals(InputMode.ENGLISH, controller.uiState.value.activeLayout.mode)
        assertEquals(Language.CHINESE, controller.uiState.value.prefs.language)
        assertTrue(engine.selectedSchemas.isEmpty())
        assertEquals(listOf("compose:<clear>"), sink.events)

        // Projected ASCII QWERTY exposes ASCII comma so Ctrl+, dispatches KEYCODE_COMMA + META_CTRL_ON
        val projectedComma = controller.uiState.value.activeLayout.rows
            .flatMap { it.keys }
            .first { it.id == "comma" }
        assertEquals(",", projectedComma.label)
        sink.events.clear()
        controller.dispatchKeyAction(projectedComma.action)
        advanceUntilIdle()
        assertEquals(listOf("key:${KeyCodes.KEYCODE_COMMA}:${KeyCodes.META_CTRL_ON}"), sink.events)
        assertEquals(ExtensionModifierLatch.OFF, controller.uiState.value.extensionModifiers.ctrl)
        assertEquals(InputMode.PINYIN_26, controller.uiState.value.activeLayout.mode)

        // One-shot Ctrl + g sends Ctrl+G and stays in Chinese QWERTY
        controller.dispatchExtensionButton(ctrlMod)
        advanceUntilIdle()
        sink.events.clear()
        controller.dispatchKeyAction(KeyAction.Text("g"))
        advanceUntilIdle()
        assertEquals(listOf("key:${KeyCodes.KEYCODE_G}:${KeyCodes.META_CTRL_ON}"), sink.events)
        assertEquals(ExtensionModifierLatch.OFF, controller.uiState.value.extensionModifiers.ctrl)
        assertEquals(Language.CHINESE, controller.uiState.value.derived.effectiveLanguage)
        assertEquals(InputMode.PINYIN_26, controller.uiState.value.activeLayout.mode)

        // 1b) Tapping CTRL while asciiLatch is active clears asciiLatch and keeps CHINESE
        controller.dispatchKeyAction(KeyAction.Text("/"))
        advanceUntilIdle()
        assertTrue(controller.uiState.value.asciiLatchActive)
        controller.dispatchExtensionButton(ctrlMod)
        advanceUntilIdle()
        assertFalse(controller.uiState.value.asciiLatchActive)
        assertEquals(Language.CHINESE, controller.uiState.value.derived.effectiveLanguage)
        assertEquals(InputMode.ENGLISH, controller.uiState.value.activeLayout.mode)
        controller.dispatchExtensionButton(ctrlMod)
        controller.dispatchExtensionButton(ctrlMod)
        advanceUntilIdle()
        assertEquals(ExtensionModifierLatch.OFF, controller.uiState.value.extensionModifiers.ctrl)
        assertEquals(Language.CHINESE, controller.uiState.value.derived.effectiveLanguage)
        assertEquals(InputMode.PINYIN_26, controller.uiState.value.activeLayout.mode)

        // 2a) Tapping ALT in T9 Chinese projects ASCII QWERTY transiently without changing language or schema,
        //     then auto-restores T9 layout after Alt+B.
        controller.setChineseScheme(ChineseScheme.PINYIN_T9)
        advanceUntilIdle()
        engine.selectedSchemas.clear()
        startComposing(controller, "64")
        advanceUntilIdle()
        assertEquals(InputMode.PINYIN_T9, controller.uiState.value.derived.activeMode)
        assertEquals(InputMode.PINYIN_T9, controller.uiState.value.activeLayout.mode)
        sink.events.clear()

        controller.dispatchExtensionButton(altMod)
        advanceUntilIdle()
        assertFalse(controller.uiState.value.snapshot.isComposing)
        assertEquals(Language.CHINESE, controller.uiState.value.derived.effectiveLanguage)
        assertEquals(InputMode.PINYIN_T9, controller.uiState.value.derived.activeMode)
        assertEquals(InputMode.ENGLISH, controller.uiState.value.activeLayout.mode)
        assertEquals(ChineseScheme.PINYIN_T9, controller.uiState.value.prefs.chineseScheme)
        assertTrue(engine.selectedSchemas.isEmpty())
        assertEquals(listOf("compose:<clear>"), sink.events)

        sink.events.clear()
        controller.dispatchKeyAction(KeyAction.Text("b"))
        advanceUntilIdle()
        assertEquals(listOf("key:${KeyCodes.KEYCODE_B}:${KeyCodes.META_ALT_ON}"), sink.events)
        assertEquals(Language.CHINESE, controller.uiState.value.derived.effectiveLanguage)
        assertEquals(InputMode.PINYIN_T9, controller.uiState.value.derived.activeMode)
        assertEquals(InputMode.PINYIN_T9, controller.uiState.value.activeLayout.mode)

        // 2b) Locked CTRL in T9 keeps projected QWERTY across multiple shortcuts, then restores T9 on unlock
        controller.dispatchExtensionButton(ctrlMod, longPress = true)
        advanceUntilIdle()
        assertEquals(ExtensionModifierLatch.LOCKED, controller.uiState.value.extensionModifiers.ctrl)
        assertEquals(InputMode.ENGLISH, controller.uiState.value.activeLayout.mode)
        sink.events.clear()
        controller.dispatchKeyAction(KeyAction.Text("c"))
        controller.dispatchKeyAction(KeyAction.Text("d"))
        advanceUntilIdle()
        assertEquals(
            listOf(
                "key:${KeyCodes.KEYCODE_C}:${KeyCodes.META_CTRL_ON}",
                "key:${KeyCodes.KEYCODE_D}:${KeyCodes.META_CTRL_ON}"
            ),
            sink.events
        )
        assertEquals(ExtensionModifierLatch.LOCKED, controller.uiState.value.extensionModifiers.ctrl)
        assertEquals(InputMode.ENGLISH, controller.uiState.value.activeLayout.mode)
        controller.dispatchExtensionButton(ctrlMod)
        advanceUntilIdle()
        assertEquals(ExtensionModifierLatch.OFF, controller.uiState.value.extensionModifiers.ctrl)
        assertEquals(InputMode.PINYIN_T9, controller.uiState.value.activeLayout.mode)

        // 3) Shift-only extension modifier does NOT project English QWERTY over T9
        controller.dispatchExtensionButton(shiftMod)
        advanceUntilIdle()
        assertEquals(Language.CHINESE, controller.uiState.value.derived.effectiveLanguage)
        assertEquals(InputMode.PINYIN_T9, controller.uiState.value.activeLayout.mode)
        controller.dispatchExtensionButton(shiftMod)
        controller.dispatchExtensionButton(shiftMod)
        advanceUntilIdle()
        assertEquals(ExtensionModifierLatch.OFF, controller.uiState.value.extensionModifiers.shift)

        // 4a) Direct SEND_KEY "ctrl+b" (^B) while composing in T9 discards pre-edit, emits Ctrl+B,
        //     transiently projects English QWERTY without mutating language/schema, and restores T9
        //     automatically after the follow-up tmux command key (without adding META_CTRL_ON).
        startComposing(controller, "64")
        advanceUntilIdle()
        engine.selectedSchemas.clear()
        sink.events.clear()
        controller.dispatchExtensionButton(ctrlBBtn)
        advanceUntilIdle()
        assertFalse(controller.uiState.value.snapshot.isComposing)
        assertEquals(Language.CHINESE, controller.uiState.value.derived.effectiveLanguage)
        assertEquals(InputMode.PINYIN_T9, controller.uiState.value.derived.activeMode)
        assertEquals(InputMode.ENGLISH, controller.uiState.value.activeLayout.mode)
        assertTrue(engine.selectedSchemas.isEmpty())
        assertEquals(
            listOf("compose:<clear>", "key:${KeyCodes.KEYCODE_B}:${KeyCodes.META_CTRL_ON}"),
            sink.events
        )
        // Follow-up command key commits plain ASCII "c" and restores T9 immediately
        sink.events.clear()
        controller.dispatchKeyAction(KeyAction.Text("c"))
        advanceUntilIdle()
        assertEquals(listOf("commit:c"), sink.events)
        assertEquals(Language.CHINESE, controller.uiState.value.derived.effectiveLanguage)
        assertEquals(InputMode.PINYIN_T9, controller.uiState.value.activeLayout.mode)

        // 4b) In Chinese 26-key, ^B -> Shift -> "%" keeps transient English across Shift, emits "%"
        //     without triggering asciiLatch, restores Chinese 26-key, and subsequent key composes Chinese.
        controller.setChineseScheme(ChineseScheme.PINYIN_26)
        advanceUntilIdle()
        sink.events.clear()
        controller.dispatchExtensionButton(ctrlBBtn)
        advanceUntilIdle()
        assertEquals(InputMode.ENGLISH, controller.uiState.value.activeLayout.mode)
        controller.dispatchKeyAction(KeyAction.Shift)
        advanceUntilIdle()
        assertTrue(controller.uiState.value.derived.shifted)
        assertEquals(InputMode.ENGLISH, controller.uiState.value.activeLayout.mode)
        sink.events.clear()
        controller.dispatchKeyAction(KeyAction.Text("%"))
        advanceUntilIdle()
        assertEquals(listOf("commit:%"), sink.events)
        assertFalse(controller.uiState.value.derived.shifted)
        assertFalse(controller.uiState.value.asciiLatchActive)
        assertEquals(InputMode.PINYIN_26, controller.uiState.value.activeLayout.mode)

        // Next key resumes Chinese composition cleanly
        sink.events.clear()
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('n')))
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.isComposing)
        assertEquals(Language.CHINESE, controller.uiState.value.derived.effectiveLanguage)

        // 4c) Nested ^B -> ^B keeps transient English; ^B -> "/" does not trigger asciiLatch;
        //     ^B -> SYMBOL panel keeps panel and transient English until symbol commits;
        //     non-prefix SEND_KEY ("ctrl+c") does NOT project English.
        controller.dispatchExtensionButton(ctrlBBtn)
        controller.dispatchExtensionButton(ctrlBBtn)
        advanceUntilIdle()
        assertEquals(InputMode.ENGLISH, controller.uiState.value.activeLayout.mode)
        sink.events.clear()
        controller.dispatchKeyAction(KeyAction.Text("/"))
        advanceUntilIdle()
        assertEquals(listOf("commit:/"), sink.events)
        assertFalse(controller.uiState.value.asciiLatchActive)
        assertEquals(InputMode.PINYIN_26, controller.uiState.value.activeLayout.mode)

        controller.dispatchExtensionButton(ctrlBBtn)
        advanceUntilIdle()
        assertEquals(InputMode.ENGLISH, controller.uiState.value.activeLayout.mode)
        controller.openPanel(KeyboardPanel.SYMBOL)
        advanceUntilIdle()
        assertEquals(KeyboardPanel.SYMBOL, controller.uiState.value.derived.panel)
        sink.events.clear()
        controller.dispatchKeyAction(KeyAction.CommitPanelSymbol("[", keepOpen = false))
        advanceUntilIdle()
        assertEquals(listOf("commit:["), sink.events)
        assertEquals(KeyboardPanel.PRIMARY, controller.uiState.value.derived.panel)
        assertEquals(InputMode.PINYIN_26, controller.uiState.value.activeLayout.mode)

        // ^B followed by Space or Escape exits transient English cleanly
        controller.dispatchExtensionButton(ctrlBBtn)
        advanceUntilIdle()
        assertEquals(InputMode.ENGLISH, controller.uiState.value.activeLayout.mode)
        assertTrue(controller.prefixEnglishActive.value)
        controller.dispatchKeyAction(KeyAction.Space)
        advanceUntilIdle()
        assertEquals(InputMode.PINYIN_26, controller.uiState.value.activeLayout.mode)
        assertFalse(controller.prefixEnglishActive.value)

        // ^B while logical language is ALREADY English still propagates prefixEnglishActive -> chordModifierActive
        // so spacebar voice hold and spacebar cursor scrubbing stay suppressed until the follow-up command key.
        controller.setLanguage(Language.ENGLISH)
        advanceUntilIdle()
        assertEquals(Language.ENGLISH, controller.uiState.value.derived.effectiveLanguage)
        controller.dispatchExtensionButton(ctrlBBtn)
        advanceUntilIdle()
        assertTrue(controller.prefixEnglishActive.value)
        val englishPrefixSurface = buildSurfaceState(
            state = controller.uiState.value,
            chromePolicy = ChromePolicy.EMBED_DEFAULT,
            hostChrome = HostChrome.NONE,
            effectiveHostLangPlacement = dev.duoime.core.model.LangKeyPlacement.TOOLBAR,
            prefixEnglishActive = controller.prefixEnglishActive.value
        )
        assertTrue(englishPrefixSurface.chordModifierActive)
        controller.dispatchKeyAction(KeyAction.Space)
        advanceUntilIdle()
        assertFalse(controller.prefixEnglishActive.value)
        val englishClearedSurface = buildSurfaceState(
            state = controller.uiState.value,
            chromePolicy = ChromePolicy.EMBED_DEFAULT,
            hostChrome = HostChrome.NONE,
            effectiveHostLangPlacement = dev.duoime.core.model.LangKeyPlacement.TOOLBAR,
            prefixEnglishActive = controller.prefixEnglishActive.value
        )
        assertFalse(englishClearedSurface.chordModifierActive)
        controller.setLanguage(Language.CHINESE)
        advanceUntilIdle()

        val escBtn = ExtensionToolbarButton("esc", "ESC", ExtensionActionType.SEND_KEY, "${KeyCodes.KEYCODE_ESCAPE}")
        controller.dispatchExtensionButton(ctrlBBtn)
        advanceUntilIdle()
        assertEquals(InputMode.ENGLISH, controller.uiState.value.activeLayout.mode)
        controller.dispatchExtensionButton(escBtn)
        advanceUntilIdle()
        assertEquals(InputMode.PINYIN_26, controller.uiState.value.activeLayout.mode)

        // Non-prefix SEND_KEY "ctrl+c" discards composing and emits Ctrl+C WITHOUT projecting English
        val ctrlCBtn = ExtensionToolbarButton("ctrl_c", "^C", ExtensionActionType.SEND_KEY, "ctrl+c")
        startComposing(controller, "ni")
        advanceUntilIdle()
        sink.events.clear()
        controller.dispatchExtensionButton(ctrlCBtn)
        advanceUntilIdle()
        assertFalse(controller.uiState.value.snapshot.isComposing)
        assertEquals(InputMode.PINYIN_26, controller.uiState.value.activeLayout.mode)
        assertEquals(
            listOf("compose:<clear>", "key:${KeyCodes.KEYCODE_C}:${KeyCodes.META_CTRL_ON}"),
            sink.events
        )

        // 5) CTRL + Shift + c consumes one-shot Shift regardless of tap order while keeping Chinese
        controller.dispatchExtensionButton(ctrlMod)
        controller.dispatchKeyAction(KeyAction.Shift)
        advanceUntilIdle()
        assertTrue(controller.uiState.value.derived.shifted)
        sink.events.clear()
        controller.dispatchKeyAction(KeyAction.Text("C"))
        advanceUntilIdle()
        assertEquals(
            listOf("key:${KeyCodes.KEYCODE_C}:${KeyCodes.META_CTRL_ON or KeyCodes.META_SHIFT_ON}"),
            sink.events
        )
        assertFalse(controller.uiState.value.derived.shifted)
        assertEquals(Language.CHINESE, controller.uiState.value.derived.effectiveLanguage)

        controller.dispatchKeyAction(KeyAction.Shift)
        controller.dispatchExtensionButton(ctrlMod)
        advanceUntilIdle()
        assertTrue(controller.uiState.value.derived.shifted)
        sink.events.clear()
        controller.dispatchKeyAction(KeyAction.Text("C"))
        advanceUntilIdle()
        assertEquals(
            listOf("key:${KeyCodes.KEYCODE_C}:${KeyCodes.META_CTRL_ON or KeyCodes.META_SHIFT_ON}"),
            sink.events
        )
        assertFalse(controller.uiState.value.derived.shifted)
        assertEquals(Language.CHINESE, controller.uiState.value.derived.effectiveLanguage)

        // 6) SYMBOL panel stays open on CTRL tap and auto-closes after modified CommitPanelSymbol(!keepOpen)
        controller.openPanel(KeyboardPanel.SYMBOL)
        advanceUntilIdle()
        assertEquals(KeyboardPanel.SYMBOL, controller.uiState.value.derived.panel)
        controller.dispatchExtensionButton(ctrlMod)
        advanceUntilIdle()
        assertEquals(KeyboardPanel.SYMBOL, controller.uiState.value.derived.panel)
        sink.events.clear()
        controller.dispatchKeyAction(KeyAction.CommitPanelSymbol("]", keepOpen = false))
        advanceUntilIdle()
        assertEquals(listOf("key:${KeyCodes.KEYCODE_RIGHT_BRACKET}:${KeyCodes.META_CTRL_ON}"), sink.events)
        assertEquals(KeyboardPanel.PRIMARY, controller.uiState.value.derived.panel)
        assertEquals(Language.CHINESE, controller.uiState.value.derived.effectiveLanguage)

        // 7) Handwriting SKETCH panel: non-prefix direct SEND_KEY "ctrl+c" preserves SKETCH panel,
        //    whereas both "^B" ("ctrl+b") and latching CTRL close SKETCH to PRIMARY, clear strokes,
        //    project transient English QWERTY, and keep logical CHINESE.
        controller.openPanel(KeyboardPanel.SKETCH)
        controller.dispatchKeyAction(KeyAction.SetSketchMode(SketchMode.HANDWRITING))
        advanceUntilIdle()
        controller.sketchBoardState.beginStroke(SketchPoint(0.1f, 0.1f))
        controller.sketchBoardState.finishStroke()
        advanceUntilIdle()
        assertTrue(controller.sketchBoardState.hasHandwritingStrokes)

        sink.events.clear()
        controller.dispatchExtensionButton(ctrlCBtn)
        advanceUntilIdle()
        assertFalse(controller.sketchBoardState.hasHandwritingStrokes)
        assertEquals(KeyboardPanel.SKETCH, controller.uiState.value.derived.panel)
        assertEquals(Language.CHINESE, controller.uiState.value.derived.effectiveLanguage)
        assertEquals(listOf("key:${KeyCodes.KEYCODE_C}:${KeyCodes.META_CTRL_ON}"), sink.events)

        controller.sketchBoardState.beginStroke(SketchPoint(0.15f, 0.15f))
        controller.sketchBoardState.finishStroke()
        advanceUntilIdle()
        sink.events.clear()
        controller.dispatchExtensionButton(ctrlBBtn)
        advanceUntilIdle()
        assertFalse(controller.sketchBoardState.hasHandwritingStrokes)
        assertEquals(KeyboardPanel.PRIMARY, controller.uiState.value.derived.panel)
        assertEquals(Language.CHINESE, controller.uiState.value.derived.effectiveLanguage)
        assertEquals(InputMode.ENGLISH, controller.uiState.value.activeLayout.mode)
        assertEquals(listOf("key:${KeyCodes.KEYCODE_B}:${KeyCodes.META_CTRL_ON}"), sink.events)
        controller.dispatchKeyAction(KeyAction.Text("n"))
        advanceUntilIdle()
        assertEquals(InputMode.PINYIN_26, controller.uiState.value.activeLayout.mode)

        controller.openPanel(KeyboardPanel.SKETCH)
        controller.dispatchKeyAction(KeyAction.SetSketchMode(SketchMode.HANDWRITING))
        advanceUntilIdle()
        controller.sketchBoardState.beginStroke(SketchPoint(0.2f, 0.2f))
        controller.sketchBoardState.finishStroke()
        advanceUntilIdle()
        controller.dispatchExtensionButton(ctrlMod)
        advanceUntilIdle()
        assertFalse(controller.sketchBoardState.hasHandwritingStrokes)
        assertEquals(KeyboardPanel.PRIMARY, controller.uiState.value.derived.panel)
        assertEquals(Language.CHINESE, controller.uiState.value.derived.effectiveLanguage)
        assertEquals(InputMode.ENGLISH, controller.uiState.value.activeLayout.mode)

        // Clear Ctrl one-shot, then verify Clipboard and Voice panels also close to PRIMARY while staying Chinese
        controller.dispatchExtensionButton(ctrlMod)
        controller.dispatchExtensionButton(ctrlMod)
        advanceUntilIdle()
        controller.openPanel(KeyboardPanel.CLIPBOARD)
        advanceUntilIdle()
        assertEquals(KeyboardPanel.CLIPBOARD, controller.uiState.value.derived.panel)
        controller.dispatchExtensionButton(ctrlMod)
        advanceUntilIdle()
        assertEquals(KeyboardPanel.PRIMARY, controller.uiState.value.derived.panel)
        assertEquals(Language.CHINESE, controller.uiState.value.derived.effectiveLanguage)
        controller.dispatchExtensionButton(ctrlMod)
        controller.dispatchExtensionButton(ctrlMod)
        advanceUntilIdle()

        controller.close()
        advanceUntilIdle()
    }

    @Test
    fun guardedHardwareKeysApplyOnScreenExtensionModifiersAndPreserveChineseSession() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val engine = MultiPageFakeEngine()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { engine }
        )
        controller.attachSink(sink)
        controller.setChineseScheme(ChineseScheme.PINYIN_T9)
        advanceUntilIdle()

        val ctrlMod = ExtensionToolbarButton("ctrl", "CTRL", ExtensionActionType.MODIFIER, "ctrl")

        // 1) Hardware Ctrl+C while composing in T9 discards composing, invokes onPassThrough, and keeps T9 Chinese
        startComposing(controller, "64")
        advanceUntilIdle()
        sink.events.clear()
        var passed = 0
        controller.dispatchGuardedKey(KeyCodes.KEYCODE_C, KeyCodes.META_CTRL_ON) { passed++ }
        advanceUntilIdle()
        assertFalse(controller.uiState.value.snapshot.isComposing)
        assertEquals(1, passed)
        assertEquals(listOf("compose:<clear>"), sink.events)
        assertEquals(Language.CHINESE, controller.uiState.value.derived.effectiveLanguage)
        assertEquals(InputMode.PINYIN_T9, controller.uiState.value.activeLayout.mode)

        // 2) On-screen one-shot CTRL + standalone physical Shift (KEYCODE_SHIFT_LEFT=59) + physical C
        //    preserves CTRL across standalone Shift, then emits Ctrl+Shift+C via sink.sendKey,
        //    consumes one-shot CTRL, and restores T9 layout cleanly.
        controller.dispatchExtensionButton(ctrlMod)
        advanceUntilIdle()
        assertEquals(ExtensionModifierLatch.ONE_SHOT, controller.uiState.value.extensionModifiers.ctrl)
        assertEquals(InputMode.ENGLISH, controller.uiState.value.activeLayout.mode)

        sink.events.clear()
        passed = 0
        controller.dispatchGuardedKey(59, KeyCodes.META_SHIFT_ON) { passed++ }
        advanceUntilIdle()
        assertEquals(1, passed)
        assertEquals(ExtensionModifierLatch.ONE_SHOT, controller.uiState.value.extensionModifiers.ctrl)
        assertTrue(sink.events.isEmpty())

        passed = 0
        controller.dispatchGuardedKey(KeyCodes.KEYCODE_C, KeyCodes.META_SHIFT_ON) { passed++ }
        advanceUntilIdle()
        assertEquals(0, passed)
        assertEquals(
            listOf("key:${KeyCodes.KEYCODE_C}:${KeyCodes.META_SHIFT_ON or KeyCodes.META_CTRL_ON}"),
            sink.events
        )
        assertEquals(ExtensionModifierLatch.OFF, controller.uiState.value.extensionModifiers.ctrl)
        assertEquals(Language.CHINESE, controller.uiState.value.derived.effectiveLanguage)
        assertEquals(InputMode.PINYIN_T9, controller.uiState.value.activeLayout.mode)

        // 3) On-screen locked CTRL applies to repeated physical keys and remains locked
        controller.dispatchExtensionButton(ctrlMod, longPress = true)
        advanceUntilIdle()
        assertEquals(ExtensionModifierLatch.LOCKED, controller.uiState.value.extensionModifiers.ctrl)
        sink.events.clear()
        passed = 0
        controller.dispatchGuardedKey(KeyCodes.KEYCODE_C, 0) { passed++ }
        controller.dispatchGuardedKey(KeyCodes.KEYCODE_D, 0) { passed++ }
        advanceUntilIdle()
        assertEquals(0, passed)
        assertEquals(
            listOf(
                "key:${KeyCodes.KEYCODE_C}:${KeyCodes.META_CTRL_ON}",
                "key:${KeyCodes.KEYCODE_D}:${KeyCodes.META_CTRL_ON}"
            ),
            sink.events
        )
        assertEquals(ExtensionModifierLatch.LOCKED, controller.uiState.value.extensionModifiers.ctrl)
        assertEquals(InputMode.ENGLISH, controller.uiState.value.activeLayout.mode)

        controller.close()
        advanceUntilIdle()
    }

    @Test
    fun directChordInvalidatesPendingHandwritingRecognitionWhileKeepingSketchPanel() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val recognizer = fakeHandwritingRecognizer(listOf(HandwritingCandidate("一", 0.95f)))
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                handwritingRecognizerFactory = { recognizer },
                handwritingDebounceMs = 200L
            ),
            engineFactory = { MultiPageFakeEngine() }
        )
        controller.attachSink(sink)
        controller.openPanel(KeyboardPanel.SKETCH)
        controller.dispatchKeyAction(KeyAction.SetSketchMode(SketchMode.HANDWRITING))
        advanceUntilIdle()

        val ctrlCBtn = ExtensionToolbarButton("ctrl_c", "^C", ExtensionActionType.SEND_KEY, "ctrl+c")

        // 1) Direct non-prefix SEND_KEY "ctrl+c" while handwriting recognition is pending (before debounce elapses)
        controller.sketchBoardState.beginStroke(SketchPoint(0.1f, 0.5f))
        controller.sketchBoardState.finishStroke()
        runCurrent()
        assertTrue(controller.sketchBoardState.hasHandwritingStrokes)
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())

        sink.events.clear()
        controller.dispatchExtensionButton(ctrlCBtn)
        advanceUntilIdle()
        assertFalse(controller.sketchBoardState.hasHandwritingStrokes)
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())
        assertEquals(KeyboardPanel.SKETCH, controller.uiState.value.derived.panel)
        assertEquals(Language.CHINESE, controller.uiState.value.derived.effectiveLanguage)
        assertEquals(listOf("key:${KeyCodes.KEYCODE_C}:${KeyCodes.META_CTRL_ON}"), sink.events)

        // 2) Guarded hardware Ctrl+C while handwriting recognition is pending also invalidates stale work
        controller.sketchBoardState.beginStroke(SketchPoint(0.2f, 0.5f))
        controller.sketchBoardState.finishStroke()
        runCurrent()
        assertTrue(controller.sketchBoardState.hasHandwritingStrokes)

        var passed = 0
        controller.dispatchGuardedKey(KeyCodes.KEYCODE_C, KeyCodes.META_CTRL_ON) { passed++ }
        advanceUntilIdle()
        assertEquals(1, passed)
        assertFalse(controller.sketchBoardState.hasHandwritingStrokes)
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())
        assertEquals(KeyboardPanel.SKETCH, controller.uiState.value.derived.panel)
        assertEquals(Language.CHINESE, controller.uiState.value.derived.effectiveLanguage)

        controller.close()
        advanceUntilIdle()
    }

    @Test
    fun standaloneComposingKeyRouterDiscardsCompositionWithDefaultHooks() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val engine = MultiPageFakeEngine()
        val sinkDispatcher = EngineSinkDispatcher { block -> block(sink) }
        val handwriting = HandwritingSessionCoordinator(this, dispatcher, dispatcher, null, null, 0L)
        val sketchBoardState = SketchBoardState()
        val prefs = KeyboardPrefs()
        val constraints = InputConstraints()
        val router = createActorComposingKeyRouter(
            candidateNav = createActorCandidateNav(
                candidateWindow = CandidateWindowTracker(),
                handwriting = handwriting,
                sinkDispatcher = sinkDispatcher,
                sketchBoardState = sketchBoardState,
                sinkCoroutineDispatcher = dispatcher,
                hooks = CandidateNavHooks(
                    currentDerived = { deriveKeyboardState(prefs, SessionState(), constraints) },
                    currentPrefs = { prefs },
                    withSink = { block -> block(sink) },
                    toggleExpanded = {},
                    collapseExpanded = {},
                    publishState = {}
                )
            ),
            sinkDispatcher = sinkDispatcher,
            extensionModifierTracker = ExtensionModifierTracker(),
            sinkCoroutineDispatcher = dispatcher,
            currentConstraints = { constraints },
            currentEditorContext = { EditorContext() },
            withSink = { block -> block(sink) },
            publishState = {}
        )

        // 1) SEND_KEY chord ("ctrl+b") discards active pre-edit even when onChordShortcutEngaged is omitted
        engine.onKey(EngineKeyEvent(KeyCodes.keysymForChar('n')))
        assertTrue(engine.state.value.isComposing)
        sink.events.clear()
        router.dispatchExtensionButton(
            engine,
            ExtensionToolbarButton("ctrl_b", "^B", ExtensionActionType.SEND_KEY, "ctrl+b"),
            longPress = false,
            hostModifiers = HostModifiers.NONE,
            onSendText = { true }
        )
        assertFalse(engine.state.value.isComposing)
        assertEquals(listOf("compose:<clear>", "key:${KeyCodes.KEYCODE_B}:${KeyCodes.META_CTRL_ON}"), sink.events)

        // 2) GuardedKey with META_CTRL_ON discards active pre-edit
        engine.onKey(EngineKeyEvent(KeyCodes.keysymForChar('n')))
        assertTrue(engine.state.value.isComposing)
        sink.events.clear()
        var passed = false
        router.dispatchGuardedKey(engine, KeyCodes.KEYCODE_G, KeyCodes.META_CTRL_ON, HostModifiers.NONE) {
            passed = true
        }
        assertFalse(engine.state.value.isComposing)
        assertTrue(passed)
        assertEquals(listOf("compose:<clear>"), sink.events)

        // 3) MODIFIER ("ctrl") tap discards active pre-edit cleanly
        engine.onKey(EngineKeyEvent(KeyCodes.keysymForChar('n')))
        assertTrue(engine.state.value.isComposing)
        sink.events.clear()
        router.dispatchExtensionButton(
            engine,
            ExtensionToolbarButton("ctrl", "CTRL", ExtensionActionType.MODIFIER, "ctrl"),
            longPress = false,
            hostModifiers = HostModifiers.NONE,
            onSendText = { true }
        )
        assertFalse(engine.state.value.isComposing)
        assertEquals(listOf("compose:<clear>"), sink.events)
    }

    @Test
    fun extensionButtonLongPressDispatchesAlternateKeySubmitOrNoOpAndTogglesAccessoryPref() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engine = MultiPageFakeEngine()
        val sink = RecordingSink()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                initialPrefs = KeyboardPrefs(language = Language.ENGLISH)
            ),
            engineFactory = { engine }
        )
        controller.attachSink(sink)
        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.TERMINAL))
        advanceUntilIdle()

        val tabBtn = ExtensionToolbarButton(
            id = "tab",
            label = "Tab",
            actionType = ExtensionActionType.SEND_KEY,
            value = "${KeyCodes.KEYCODE_TAB}",
            longPressActionType = ExtensionActionType.SEND_KEY,
            longPressValue = "shift+tab"
        )
        val quickBtn = ExtensionToolbarButton(
            id = "quick_0",
            label = "/usage",
            actionType = ExtensionActionType.SEND_TEXT,
            value = "/usage",
            longPressSubmit = true
        )
        val plainBtn = ExtensionToolbarButton(
            id = "esc",
            label = "ESC",
            actionType = ExtensionActionType.SEND_KEY,
            value = "${KeyCodes.KEYCODE_ESCAPE}"
        )

        sink.events.clear()
        controller.dispatchExtensionButton(tabBtn, longPress = false)
        controller.dispatchExtensionButton(tabBtn, longPress = true)
        advanceUntilIdle()
        assertEquals(
            listOf(
                "key:${KeyCodes.KEYCODE_TAB}:0",
                "key:${KeyCodes.KEYCODE_TAB}:${KeyCodes.META_SHIFT_ON}"
            ),
            sink.events
        )

        sink.events.clear()
        controller.dispatchExtensionButton(quickBtn, longPress = false)
        controller.dispatchExtensionButton(quickBtn, longPress = true)
        advanceUntilIdle()
        assertEquals(
            listOf(
                "commit:/usage",
                "commit:/usage",
                "key:${KeyCodes.KEYCODE_ENTER}:0"
            ),
            sink.events
        )

        // Button without long-press action is a safe no-op on long-press
        sink.events.clear()
        controller.dispatchExtensionButton(plainBtn, longPress = true)
        advanceUntilIdle()
        assertTrue(sink.events.isEmpty())

        // ToggleHostAccessoryBar toggles persisted preference cleanly
        assertTrue(controller.uiState.value.derived.showHostAccessoryBar)
        controller.dispatchKeyAction(KeyAction.ToggleHostAccessoryBar)
        advanceUntilIdle()
        assertFalse(controller.uiState.value.derived.showHostAccessoryBar)
        controller.dispatchKeyAction(KeyAction.ToggleHostAccessoryBar)
        advanceUntilIdle()
        assertTrue(controller.uiState.value.derived.showHostAccessoryBar)

        controller.close()
        advanceUntilIdle()
    }
}
