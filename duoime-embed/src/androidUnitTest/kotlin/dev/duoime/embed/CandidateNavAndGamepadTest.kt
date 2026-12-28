// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.EngineKeyEvent
import dev.duoime.core.engine.InputEngine
import dev.duoime.core.engine.InputSink
import dev.duoime.core.handwriting.HandwritingCandidate
import dev.duoime.core.handwriting.HandwritingRecognizer
import dev.duoime.core.handwriting.HandwritingRequest
import dev.duoime.core.handwriting.HandwritingResult
import dev.duoime.core.handwriting.HandwritingStatus
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.CandidateItem
import dev.duoime.core.model.CandidateNavAction
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.ExtensionModifierLatch
import dev.duoime.core.model.ExtensionModifierState
import dev.duoime.core.model.GamepadKeymap
import dev.duoime.core.model.HostModifiers
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyProcessResult
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.LangKeyPlacement
import dev.duoime.core.model.Language
import dev.duoime.core.model.SinkCapabilities
import dev.duoime.core.protocol.ExtensionConfig
import dev.duoime.core.sketch.SketchMode
import dev.duoime.core.sketch.SketchPoint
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
class CandidateNavAndGamepadTest {

    private class RecordingSink : InputSink {
        override val capabilities: SinkCapabilities = SinkCapabilities.STANDARD_IME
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

    private class MultiPageFakeEngine(
        private val mode: InputMode = InputMode.PINYIN_26,
        private val pageSize: Int = 5,
        totalPages: Int = 8
    ) : InputEngine {
        private var composing = false
        private var currentPage = 0
        private val pages: List<List<CandidateItem>> = List(totalPages) { page ->
            List(pageSize) { idx ->
                CandidateItem(text = "词${page}_$idx", indexOnPage = idx)
            }
        }
        private val _state = MutableStateFlow(EngineSnapshot.EMPTY)
        override val state: StateFlow<EngineSnapshot> = _state

        private fun publish() {
            if (!composing) {
                _state.value = EngineSnapshot.EMPTY.copy(mode = mode)
                return
            }
            _state.value = EngineSnapshot(
                mode = mode,
                preedit = "yi",
                composingText = "yi",
                candidates = pages[currentPage],
                highlightedIndex = 0,
                pageIndex = currentPage,
                hasPrevPage = currentPage > 0,
                hasNextPage = currentPage < pages.lastIndex,
                isComposing = true
            )
        }

        override fun onKey(event: EngineKeyEvent): KeyProcessResult {
            if (event.keysym == KeyCodes.KEYSYM_BACKSPACE) {
                if (!composing) return KeyProcessResult.PassThrough
                composing = false
                currentPage = 0
                publish()
                return KeyProcessResult.Consumed
            }
            composing = true
            currentPage = 0
            publish()
            return KeyProcessResult.Consumed
        }

        override fun selectCandidate(indexOnPage: Int): KeyProcessResult {
            if (!composing) return KeyProcessResult.PassThrough
            val chosen = pages.getOrNull(currentPage)?.getOrNull(indexOnPage)?.text
                ?: return KeyProcessResult.PassThrough
            composing = false
            currentPage = 0
            publish()
            return KeyProcessResult.CommitText(chosen)
        }

        override fun page(forward: Boolean): Boolean {
            if (!composing) return false
            val target = if (forward) currentPage + 1 else currentPage - 1
            if (target !in pages.indices) return false
            currentPage = target
            publish()
            return true
        }

        override fun setOption(name: String, on: Boolean) = Unit

        override fun selectSchema(id: String): Boolean = true

        override fun reset() {
            composing = false
            currentPage = 0
            publish()
        }
    }

    @Test
    fun dispatchNavPassesThroughWhenIdleAndEvaluatesAtomicallyInActorQueue() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { MultiPageFakeEngine() }
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        assertFalse(controller.isSelectionActive.value)
        assertFalse(controller.uiState.value.isSelectionActive)

        // Idle -> dispatchNav passes through without mutating sink
        var passThroughCount = 0
        controller.dispatchNav(CandidateNavAction.MoveRight) { passThroughCount++ }
        controller.dispatchNav(CandidateNavAction.CommitHighlighted) { passThroughCount++ }
        advanceUntilIdle()
        assertEquals(2, passThroughCount)
        assertTrue(sink.events.isEmpty())

        // Start composing -> isSelectionActive becomes true
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('y')))
        advanceUntilIdle()
        assertTrue(controller.isSelectionActive.value)

        // Suppressed panels and drawer clear isSelectionActive and pass nav through
        controller.toggleDrawer()
        advanceUntilIdle()
        assertFalse(controller.isSelectionActive.value)
        controller.dispatchNav(CandidateNavAction.MoveRight) { passThroughCount++ }
        advanceUntilIdle()
        assertEquals(3, passThroughCount)
        controller.toggleDrawer()
        advanceUntilIdle()
        assertTrue(controller.isSelectionActive.value)

        controller.openPanel(KeyboardPanel.SYMBOL)
        advanceUntilIdle()
        assertFalse(controller.isSelectionActive.value)
        controller.closePanel()
        advanceUntilIdle()
        assertTrue(controller.isSelectionActive.value)

        // Atomic FIFO queue race: queue CommitHighlighted + MoveRight back-to-back in one turn.
        // CommitHighlighted settles composition to idle; queued MoveRight MUST pass through!
        sink.events.clear()
        var postCommitPassedThrough = false
        controller.dispatchNav(CandidateNavAction.MoveRight) { error("Must not pass through while composing") }
        controller.dispatchNav(CandidateNavAction.CommitHighlighted) { error("Must not pass through while composing") }
        controller.dispatchNav(CandidateNavAction.MoveRight) { postCommitPassedThrough = true }
        advanceUntilIdle()

        assertEquals(listOf("commit:词0_1", "compose:<clear>"), sink.events)
        assertTrue("Queued nav after queued commit must atomically pass through", postCommitPassedThrough)
        assertFalse(controller.isSelectionActive.value)

        // Closed controller invokes onPassThrough immediately
        controller.close()
        advanceUntilIdle()
        var closedPassThrough = 0
        controller.dispatchNav(CandidateNavAction.MoveLeft) { closedPassThrough++ }
        controller.dispatchGamepadKey(KeyCodes.KEYCODE_DPAD_RIGHT) { closedPassThrough++ }
        assertEquals(2, closedPassThrough)
    }

    @Test
    fun semanticNavSupports2dMoveSubPageStepPagingExpandCollapseCancelAndBackspace() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { MultiPageFakeEngine(mode = InputMode.PINYIN_26, pageSize = 5, totalPages = 8) }
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        // Compose -> 5 candidates per page, 8 pages (each item text "词0_0" is 4 code points -> span 2 in 5-col grid)
        // Row 0 (5 cols): [0(c0,s2), 1(c2,s2)] -> col 4 cannot fit s2, so wraps!
        // Row 1 (5 cols): [2(c0,s2), 3(c2,s2)]
        // Row 2 (5 cols): [4(c0,s2), 5(c2,s2)]
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('y')))
        advanceUntilIdle()
        assertEquals(0, controller.uiState.value.windowCandidates.indexOfFirst { it.highlighted })

        // MoveRight across page boundary (5 steps -> global index 5 = page 1, index 0)
        repeat(5) { controller.dispatchNav(CandidateNavAction.MoveRight) }
        advanceUntilIdle()
        assertEquals(1, controller.uiState.value.snapshot.pageIndex)
        assertEquals(0, controller.uiState.value.snapshot.highlightedIndex)
        assertEquals(5, controller.uiState.value.windowCandidates.indexOfFirst { it.highlighted })

        // MoveLeft steps back to page 0, index 4
        controller.dispatchNav(CandidateNavAction.MoveLeft)
        advanceUntilIdle()
        assertEquals(0, controller.uiState.value.snapshot.pageIndex)
        assertEquals(4, controller.uiState.value.snapshot.highlightedIndex)
        assertEquals(4, controller.uiState.value.windowCandidates.indexOfFirst { it.highlighted })

        // SubPageStep forward(+5) -> global 9 (page 1, index 4); backward(-5) -> global 4
        controller.dispatchNav(CandidateNavAction.SubPageStep(forward = true, step = 5))
        advanceUntilIdle()
        assertEquals(9, controller.uiState.value.windowCandidates.indexOfFirst { it.highlighted })
        assertEquals(1, controller.uiState.value.snapshot.pageIndex)
        assertEquals(4, controller.uiState.value.snapshot.highlightedIndex)

        controller.dispatchNav(CandidateNavAction.SubPageStep(forward = false, step = 5))
        advanceUntilIdle()
        assertEquals(4, controller.uiState.value.windowCandidates.indexOfFirst { it.highlighted })

        // PageNext -> page 1 index 0; PagePrev -> page 0 index 0
        controller.dispatchNav(CandidateNavAction.PageNext)
        advanceUntilIdle()
        assertEquals(1, controller.uiState.value.snapshot.pageIndex)
        assertEquals(0, controller.uiState.value.snapshot.highlightedIndex)
        controller.dispatchNav(CandidateNavAction.PagePrev)
        advanceUntilIdle()
        assertEquals(0, controller.uiState.value.snapshot.pageIndex)
        assertEquals(0, controller.uiState.value.snapshot.highlightedIndex)

        // MoveDown while collapsed -> expands 4-row grid & prefetches >= 32 items
        assertFalse(controller.uiState.value.derived.candidatesExpanded)
        controller.dispatchNav(CandidateNavAction.MoveDown)
        advanceUntilIdle()
        assertTrue(controller.uiState.value.derived.candidatesExpanded)
        assertTrue(controller.uiState.value.windowCandidates.size >= 32)
        assertEquals(0, controller.uiState.value.windowCandidates.indexOfFirst { it.highlighted })

        // MoveDown again -> row 0 col 0 (index 0) moves to row 1 col 0 (index 2)
        controller.dispatchNav(CandidateNavAction.MoveDown)
        advanceUntilIdle()
        assertEquals(2, controller.uiState.value.windowCandidates.indexOfFirst { it.highlighted })

        // MoveUp -> returns to row 0 col 0 (index 0); MoveUp on row 0 -> collapses expanded panel
        controller.dispatchNav(CandidateNavAction.MoveUp)
        advanceUntilIdle()
        assertTrue(controller.uiState.value.derived.candidatesExpanded)
        assertEquals(0, controller.uiState.value.windowCandidates.indexOfFirst { it.highlighted })

        controller.dispatchNav(CandidateNavAction.MoveUp)
        advanceUntilIdle()
        assertFalse(controller.uiState.value.derived.candidatesExpanded)

        // Expand / Collapse / ToggleExpand
        controller.dispatchNav(CandidateNavAction.Expand)
        advanceUntilIdle()
        assertTrue(controller.uiState.value.derived.candidatesExpanded)
        controller.dispatchNav(CandidateNavAction.Collapse)
        advanceUntilIdle()
        assertFalse(controller.uiState.value.derived.candidatesExpanded)
        controller.dispatchNav(CandidateNavAction.ToggleExpand)
        advanceUntilIdle()
        assertTrue(controller.uiState.value.derived.candidatesExpanded)

        // Cancel clears composition without committing text and collapses expanded panel
        sink.events.clear()
        controller.dispatchNav(CandidateNavAction.Cancel)
        advanceUntilIdle()
        assertFalse(controller.isSelectionActive.value)
        assertFalse(controller.uiState.value.derived.candidatesExpanded)
        assertEquals(listOf("compose:<clear>"), sink.events)

        // Backspace deletes composing and returns to idle
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('y')))
        advanceUntilIdle()
        assertTrue(controller.isSelectionActive.value)
        controller.dispatchNav(CandidateNavAction.Backspace)
        advanceUntilIdle()
        assertFalse(controller.isSelectionActive.value)

        // Space after MoveRight commits locally highlighted candidate
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('y')))
        controller.dispatchNav(CandidateNavAction.MoveRight)
        controller.dispatchNav(CandidateNavAction.MoveRight)
        advanceUntilIdle()
        sink.events.clear()
        controller.dispatchKeyAction(KeyAction.Space)
        advanceUntilIdle()
        assertEquals(listOf("commit:词0_2", "compose:<clear>"), sink.events)
        controller.close()
    }

    @Test
    fun gamepadKeymapHonorsDefaultOverrideNoneAndExtensionGamepadPassthrough() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { MultiPageFakeEngine() }
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        // Idle -> default gamepad key passes through
        var passed = 0
        controller.dispatchGamepadKey(KeyCodes.KEYCODE_BUTTON_A) { passed++ }
        advanceUntilIdle()
        assertEquals(1, passed)

        // Composing -> default keymap routes DPAD_RIGHT + BUTTON_A
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('y')))
        advanceUntilIdle()
        sink.events.clear()
        controller.dispatchGamepadKey(KeyCodes.KEYCODE_DPAD_RIGHT) { passed++ }
        controller.dispatchGamepadKey(KeyCodes.KEYCODE_BUTTON_A) { passed++ }
        advanceUntilIdle()
        assertEquals(1, passed)
        assertEquals(listOf("commit:词0_1", "compose:<clear>"), sink.events)

        // GamepadKeymap.NONE disables gamepad interception while composing
        controller.setGamepadKeymap(GamepadKeymap.NONE)
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('y')))
        advanceUntilIdle()
        controller.dispatchGamepadKey(KeyCodes.KEYCODE_BUTTON_A) { passed++ }
        advanceUntilIdle()
        assertEquals(2, passed)
        assertTrue(controller.isSelectionActive.value)

        // Custom override remaps BUTTON_X to CommitHighlighted
        controller.setGamepadKeymap(
            GamepadKeymap.DEFAULT.withOverrides(
                mapOf(KeyCodes.KEYCODE_BUTTON_X to CandidateNavAction.CommitHighlighted)
            )
        )
        sink.events.clear()
        controller.dispatchGamepadKey(KeyCodes.KEYCODE_BUTTON_X) { passed++ }
        advanceUntilIdle()
        assertEquals(2, passed)
        assertEquals(listOf("commit:词0_0", "compose:<clear>"), sink.events)

        // ExtensionConfig.gamepadPassthrough = true disables interception even with DEFAULT keymap
        controller.setGamepadKeymap(GamepadKeymap.DEFAULT)
        controller.updateEditorContext(
            EditorContext(extension = ExtensionConfig(gamepadPassthrough = true)),
            restarting = false
        )
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('y')))
        advanceUntilIdle()
        assertTrue(controller.isSelectionActive.value)
        controller.dispatchGamepadKey(KeyCodes.KEYCODE_DPAD_RIGHT) { passed++ }
        controller.dispatchGamepadKey(KeyCodes.KEYCODE_BUTTON_A) { passed++ }
        advanceUntilIdle()
        assertEquals(4, passed)
        assertTrue(controller.isSelectionActive.value)
        controller.close()
    }

    @Test
    fun setHostModifiersBypassesCompositionCancelsPreeditAndEmitsSendKeyDirectly() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        // 1) Active Chinese composition ("ni") + Ctrl host modifier -> discards composition immediately,
        //    preserves CHINESE logical session while transiently projecting ASCII QWERTY, and tapping 'c'
        //    emits sendKey(KEYCODE_C, META_CTRL_ON) without committing "你".
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('n')))
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('i')))
        advanceUntilIdle()
        assertTrue(controller.isSelectionActive.value)

        sink.events.clear()
        controller.setHostModifiers(ctrl = true)
        advanceUntilIdle()
        assertEquals(Language.CHINESE, controller.uiState.value.derived.effectiveLanguage)
        assertEquals(InputMode.PINYIN_26, controller.uiState.value.derived.activeMode)
        assertEquals(InputMode.ENGLISH, controller.uiState.value.activeLayout.mode)
        assertEquals(Language.CHINESE, controller.uiState.value.prefs.language)
        assertFalse(controller.isSelectionActive.value)

        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('c')))
        advanceUntilIdle()

        assertEquals(HostModifiers(ctrl = true), controller.uiState.value.hostModifiers)
        assertFalse(controller.isSelectionActive.value)
        assertEquals(
            listOf("compose:<clear>", "key:${KeyCodes.KEYCODE_C}:${KeyCodes.META_CTRL_ON}"),
            sink.events
        )

        // 2) Combined Ctrl+Shift+a, Alt+Backspace, Meta+Enter, Ctrl+DpadLeft, Shift-only 'x', Ctrl+'/'
        sink.events.clear()
        controller.setHostModifiers(ctrl = true, shift = true)
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('a')))
        controller.setHostModifiers(alt = true)
        controller.dispatchKeyAction(KeyAction.Backspace)
        controller.setHostModifiers(meta = true)
        controller.dispatchKeyAction(KeyAction.Enter)
        controller.dispatchKeyAction(KeyAction.Space)
        controller.setHostModifiers(ctrl = true)
        controller.dispatchKeyAction(KeyAction.Code(KeyCodes.KEYCODE_DPAD_LEFT))
        controller.dispatchKeyAction(KeyAction.Text("/"))
        controller.setHostModifiers(shift = true)
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('x')))
        advanceUntilIdle()

        assertEquals(
            listOf(
                "key:${KeyCodes.KEYCODE_A}:${KeyCodes.META_CTRL_ON or KeyCodes.META_SHIFT_ON}",
                "key:${KeyCodes.KEYCODE_DEL}:${KeyCodes.META_ALT_ON}",
                "key:${KeyCodes.KEYCODE_ENTER}:${KeyCodes.META_META_ON}",
                "key:${KeyCodes.KEYCODE_SPACE}:${KeyCodes.META_META_ON}",
                "key:${KeyCodes.KEYCODE_DPAD_LEFT}:${KeyCodes.META_CTRL_ON}",
                "key:${KeyCodes.KEYCODE_SLASH}:${KeyCodes.META_CTRL_ON}",
                "key:${KeyCodes.KEYCODE_X}:${KeyCodes.META_SHIFT_ON}"
            ),
            sink.events
        )
        assertFalse("Host-modified keys must never start composition", controller.isSelectionActive.value)

        // 3) UI chrome actions still operate while host modifiers are held
        controller.toggleDrawer()
        advanceUntilIdle()
        assertTrue(controller.uiState.value.derived.drawerOpen)
        controller.toggleDrawer()
        advanceUntilIdle()
        assertFalse(controller.uiState.value.derived.drawerOpen)

        // 4) Clearing host modifiers immediately restores Chinese layout (both QWERTY and T9)
        controller.setHostModifiers()
        advanceUntilIdle()
        assertEquals(HostModifiers.NONE, controller.uiState.value.hostModifiers)
        assertEquals(Language.CHINESE, controller.uiState.value.derived.effectiveLanguage)
        assertEquals(InputMode.PINYIN_26, controller.uiState.value.activeLayout.mode)

        // T9 Chinese toggles cleanly between projected QWERTY and T9 on host Ctrl on/off
        controller.setChineseScheme(ChineseScheme.PINYIN_T9)
        advanceUntilIdle()
        assertEquals(InputMode.PINYIN_T9, controller.uiState.value.activeLayout.mode)
        controller.setHostModifiers(ctrl = true)
        advanceUntilIdle()
        assertEquals(Language.CHINESE, controller.uiState.value.derived.effectiveLanguage)
        assertEquals(InputMode.ENGLISH, controller.uiState.value.activeLayout.mode)
        controller.setHostModifiers()
        advanceUntilIdle()
        assertEquals(InputMode.PINYIN_T9, controller.uiState.value.activeLayout.mode)
        controller.setChineseScheme(ChineseScheme.PINYIN_26)

        // Shift-only host modifier does NOT project English QWERTY
        controller.setHostModifiers(shift = true)
        advanceUntilIdle()
        assertEquals(Language.CHINESE, controller.uiState.value.derived.effectiveLanguage)
        assertEquals(InputMode.PINYIN_26, controller.uiState.value.activeLayout.mode)
        controller.setHostModifiers()

        // Restores normal Chinese Pinyin composition
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('n')))
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('i')))
        advanceUntilIdle()
        assertEquals(HostModifiers.NONE, controller.uiState.value.hostModifiers)
        assertTrue(controller.isSelectionActive.value)
        assertEquals("你", controller.uiState.value.snapshot.candidates.first().text)

        // 5) buildSurfaceState sets chordModifierActive for host/extension chord modifiers, never Shift-only
        val shiftOnlySurface = buildSurfaceState(
            state = KeyboardUiState(hostModifiers = HostModifiers(shift = true)),
            chromePolicy = ChromePolicy.EMBED_DEFAULT,
            hostChrome = HostChrome.NONE,
            effectiveHostLangPlacement = LangKeyPlacement.GRID
        )
        assertFalse(shiftOnlySurface.chordModifierActive)
        val hostCtrlSurface = buildSurfaceState(
            state = KeyboardUiState(hostModifiers = HostModifiers(ctrl = true)),
            chromePolicy = ChromePolicy.EMBED_DEFAULT,
            hostChrome = HostChrome.NONE,
            effectiveHostLangPlacement = LangKeyPlacement.GRID
        )
        assertTrue(hostCtrlSurface.chordModifierActive)
        val extAltSurface = buildSurfaceState(
            state = KeyboardUiState(extensionModifiers = ExtensionModifierState(alt = ExtensionModifierLatch.ONE_SHOT)),
            chromePolicy = ChromePolicy.EMBED_DEFAULT,
            hostChrome = HostChrome.NONE,
            effectiveHostLangPlacement = LangKeyPlacement.GRID
        )
        assertTrue(extAltSurface.chordModifierActive)

        controller.close()
    }

    @Test
    fun handwritingCandidatesSupportSelectionActiveAndSemanticNavigation() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val fakeRecognizer = object : HandwritingRecognizer {
            override val status: HandwritingStatus = HandwritingStatus.READY

            override suspend fun recognize(request: HandwritingRequest): HandwritingResult = HandwritingResult(
                candidates = listOf(
                    HandwritingCandidate("大", 0.9f),
                    HandwritingCandidate("太", 0.8f),
                    HandwritingCandidate("天", 0.7f),
                    HandwritingCandidate("夫", 0.6f)
                ),
                status = HandwritingStatus.READY
            )

            override fun reloadModel(): HandwritingStatus = HandwritingStatus.READY

            override fun close() = Unit
        }
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                handwritingRecognizerFactory = { fakeRecognizer },
                handwritingDebounceMs = 0L
            ),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        // Open handwriting panel -> no candidates yet -> isSelectionActive is false
        controller.openPanel(KeyboardPanel.SKETCH)
        controller.dispatchKeyAction(KeyAction.SetSketchMode(SketchMode.HANDWRITING))
        advanceUntilIdle()
        assertFalse(controller.isSelectionActive.value)

        // Draw a stroke -> recognition yields candidates -> isSelectionActive becomes true
        controller.sketchBoardState.beginStroke(SketchPoint(0.1f, 0.1f))
        controller.sketchBoardState.moveStroke(SketchPoint(0.9f, 0.9f))
        controller.sketchBoardState.finishStroke()
        advanceUntilIdle()
        assertTrue(controller.isSelectionActive.value)
        assertEquals(0, controller.uiState.value.snapshot.highlightedIndex)

        // MoveRight twice -> highlights "天" (index 2); CommitHighlighted commits "天"
        controller.dispatchNav(CandidateNavAction.MoveRight)
        controller.dispatchNav(CandidateNavAction.MoveRight)
        advanceUntilIdle()
        assertEquals(2, controller.uiState.value.snapshot.highlightedIndex)
        assertEquals(2, controller.uiState.value.windowCandidates.indexOfFirst { it.highlighted })

        sink.events.clear()
        controller.dispatchNav(CandidateNavAction.CommitHighlighted)
        advanceUntilIdle()
        assertEquals(listOf("commit:天"), sink.events)
        assertFalse(controller.isSelectionActive.value)

        // Whiteboard mode always suppresses selection active
        controller.dispatchKeyAction(KeyAction.SetSketchMode(SketchMode.WHITEBOARD))
        advanceUntilIdle()
        assertFalse(controller.isSelectionActive.value)
        controller.close()
    }

    @Test
    fun gamepadKeySessionTrackerEnforcesSymmetricalDownUpRepeatAndJoystickRules() {
        val tracker = GamepadKeySessionTracker()

        val activeDefault = GamepadRoutingState(isSelectionActive = true, keymap = GamepadKeymap.DEFAULT)
        val idleDefault = GamepadRoutingState(isSelectionActive = false, keymap = GamepadKeymap.DEFAULT)

        // 1) Composing -> BUTTON_A consumed on down -> composition commits (idle) -> BUTTON_A STILL consumed on up!
        assertEquals(
            GamepadKeyDownDecision.DispatchNav(CandidateNavAction.CommitHighlighted),
            tracker.onKeyDown(deviceId = 7, keyCode = KeyCodes.KEYCODE_BUTTON_A, repeatCount = 0, state = activeDefault)
        )
        // Non-repeatable held repeat -> ConsumedNoOp (does not re-fire commit)
        assertEquals(
            GamepadKeyDownDecision.ConsumedNoOp,
            tracker.onKeyDown(deviceId = 7, keyCode = KeyCodes.KEYCODE_BUTTON_A, repeatCount = 1, state = activeDefault)
        )
        // Matching up on same device is consumed; second orphan up is not
        assertTrue(tracker.onKeyUp(deviceId = 7, keyCode = KeyCodes.KEYCODE_BUTTON_A))
        assertFalse(tracker.onKeyUp(deviceId = 7, keyCode = KeyCodes.KEYCODE_BUTTON_A))

        // 2) Idle -> BUTTON_A passes through on down AND repeats AND up (even if selection became active later)
        assertEquals(
            GamepadKeyDownDecision.PassThrough,
            tracker.onKeyDown(deviceId = 7, keyCode = KeyCodes.KEYCODE_BUTTON_A, repeatCount = 0, state = idleDefault)
        )
        assertEquals(
            GamepadKeyDownDecision.PassThrough,
            tracker.onKeyDown(deviceId = 7, keyCode = KeyCodes.KEYCODE_BUTTON_A, repeatCount = 1, state = activeDefault)
        )
        assertFalse(tracker.onKeyUp(deviceId = 7, keyCode = KeyCodes.KEYCODE_BUTTON_A))

        // 3) Repeatable action (DPAD_RIGHT) dispatches repeats while selection active, stops when idle
        assertEquals(
            GamepadKeyDownDecision.DispatchNav(CandidateNavAction.MoveRight),
            tracker.onKeyDown(
                deviceId = 3,
                keyCode = KeyCodes.KEYCODE_DPAD_RIGHT,
                repeatCount = 0,
                state = activeDefault
            )
        )
        assertEquals(
            GamepadKeyDownDecision.DispatchNav(CandidateNavAction.MoveRight),
            tracker.onKeyDown(
                deviceId = 3,
                keyCode = KeyCodes.KEYCODE_DPAD_RIGHT,
                repeatCount = 2,
                state = activeDefault
            )
        )
        assertEquals(
            GamepadKeyDownDecision.ConsumedNoOp,
            tracker.onKeyDown(deviceId = 3, keyCode = KeyCodes.KEYCODE_DPAD_RIGHT, repeatCount = 3, state = idleDefault)
        )
        // Separate device pressing same keyCode is isolated
        assertFalse(tracker.onKeyUp(deviceId = 9, keyCode = KeyCodes.KEYCODE_DPAD_RIGHT))
        assertTrue(tracker.onKeyUp(deviceId = 3, keyCode = KeyCodes.KEYCODE_DPAD_RIGHT))

        // 4) Passthrough flag bypasses even while composing
        assertEquals(
            GamepadKeyDownDecision.PassThrough,
            tracker.onKeyDown(
                deviceId = 3,
                keyCode = KeyCodes.KEYCODE_DPAD_LEFT,
                repeatCount = 0,
                state = activeDefault.copy(passthrough = true)
            )
        )

        // 5) External consumed (Back) + clear() on session boundary
        tracker.recordExternalConsumed(deviceId = 1, keyCode = KeyCodes.KEYCODE_BACK)
        assertTrue(tracker.isConsumed(deviceId = 1, keyCode = KeyCodes.KEYCODE_BACK))
        tracker.clear()
        assertFalse(tracker.onKeyUp(deviceId = 1, keyCode = KeyCodes.KEYCODE_BACK))

        // 6) Joystick motion source detection (SOURCE_JOYSTICK = 0x01000010, SOURCE_CLASS_JOYSTICK = 0x10)
        assertTrue(isJoystickMotionSource(0x01000010))
        assertTrue(isJoystickMotionSource(INPUT_SOURCE_CLASS_JOYSTICK))
        assertFalse(isJoystickMotionSource(0x00000401)) // SOURCE_GAMEPAD
        assertFalse(isJoystickMotionSource(0x00000201)) // SOURCE_DPAD
        assertFalse(isJoystickMotionSource(0x00001002)) // SOURCE_TOUCHSCREEN
    }

    @Test
    fun t9ExpandedGridUses4ColumnsFor2dNavigation() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { MultiPageFakeEngine(mode = InputMode.PINYIN_T9, pageSize = 8, totalPages = 5) }
        )
        advanceUntilIdle()
        controller.setChineseScheme(ChineseScheme.PINYIN_T9)
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('6')))
        advanceUntilIdle()

        // Expand via MoveDown, then step down 1 row (items are 4 chars -> span 2 in 4-col grid -> 2 per row -> row 1 starts at index 2)
        controller.dispatchNav(CandidateNavAction.MoveDown)
        controller.dispatchNav(CandidateNavAction.MoveDown)
        advanceUntilIdle()
        assertTrue(controller.uiState.value.derived.candidatesExpanded)
        assertEquals(2, controller.uiState.value.windowCandidates.indexOfFirst { it.highlighted })
        controller.close()
    }
}
