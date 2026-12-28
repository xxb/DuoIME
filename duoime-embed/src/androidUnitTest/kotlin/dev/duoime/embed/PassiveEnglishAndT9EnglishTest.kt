// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.EngineKeyEvent
import dev.duoime.core.engine.EngineSchemas
import dev.duoime.core.engine.InputEngine
import dev.duoime.core.engine.InputSink
import dev.duoime.core.engine.PassThroughEngine
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.CandidateItem
import dev.duoime.core.model.CandidateNavAction
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.EngineSnapshot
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
import dev.duoime.core.protocol.ExtensionConfig
import dev.duoime.core.protocol.ExtensionToolbarButton
import dev.duoime.core.sketch.SketchMode
import dev.duoime.engine.lite.LiteInputEngine
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PassiveEnglishAndT9EnglishTest {

    private class RecordingSink : InputSink {
        override val capabilities: SinkCapabilities = SinkCapabilities.STANDARD_IME
        val committed = mutableListOf<String>()
        val composingUpdates = mutableListOf<String?>()
        val keys = mutableListOf<Pair<Int, Int>>()
        var backspaces: Int = 0

        override fun setComposing(text: CharSequence?) {
            composingUpdates += text?.toString()
        }

        override fun commitText(text: CharSequence) {
            committed += text.toString()
        }

        override fun deleteBackward(count: Int) {
            backspaces += count
        }

        override fun sendKey(keyCode: Int, metaState: Int) {
            keys += keyCode to metaState
        }

        override fun performEditorAction(action: Int) = Unit

        override fun sendHostCommand(id: String, payload: String): Boolean = true

        fun joinedText(): String = committed.joinToString("")
    }

    /**
     * Simulates a non-Lite T9 engine (such as Rime T9) that returns Chinese-only T9 candidates
     * so tests verify [T9EnglishOverlay] injects & resolves English T9 words cleanly.
     */
    private class FakeRimeT9Engine : InputEngine {
        private val _state = MutableStateFlow(EngineSnapshot.EMPTY)
        override val state: StateFlow<EngineSnapshot> = _state
        private var schemaId: String = EngineSchemas.T9_PINYIN
        private val digits = StringBuilder()
        val selectedIndices = mutableListOf<Int>()

        override fun onKey(event: EngineKeyEvent): KeyProcessResult {
            if (schemaId == EngineSchemas.ENGLISH) return KeyProcessResult.PassThrough
            val ch = KeyCodes.charForKeysym(event.keysym)
            if (ch != null && ch in '2'..'9') {
                digits.append(ch)
                publish()
                return KeyProcessResult.Consumed
            }
            if (event.keysym == KeyCodes.KEYSYM_BACKSPACE && digits.isNotEmpty()) {
                digits.deleteCharAt(digits.length - 1)
                publish()
                return KeyProcessResult.Consumed
            }
            return KeyProcessResult.PassThrough
        }

        override fun selectCandidate(indexOnPage: Int): KeyProcessResult {
            selectedIndices += indexOnPage
            val text = _state.value.candidates.getOrNull(indexOnPage)?.text ?: return KeyProcessResult.PassThrough
            digits.clear()
            publish()
            return KeyProcessResult.CommitText(text)
        }

        override fun page(forward: Boolean): Boolean = false

        override fun setOption(name: String, on: Boolean) = Unit

        override fun selectSchema(id: String): Boolean {
            schemaId = id
            digits.clear()
            publish()
            return true
        }

        override fun reset() {
            digits.clear()
            publish()
        }

        override fun close() = Unit

        private fun publish() {
            if (digits.isEmpty()) {
                _state.value = EngineSnapshot(
                    mode = if (schemaId == EngineSchemas.ENGLISH) InputMode.ENGLISH else InputMode.PINYIN_T9,
                    schemaId = schemaId,
                    variant = ChineseVariant.SIMPLIFIED,
                    isComposing = false
                )
            } else {
                _state.value = EngineSnapshot(
                    mode = InputMode.PINYIN_T9,
                    schemaId = schemaId,
                    variant = ChineseVariant.SIMPLIFIED,
                    isComposing = true,
                    preedit = digits.toString(),
                    composingText = digits.toString(),
                    candidates = listOf(
                        CandidateItem(text = "中一", indexOnPage = 0),
                        CandidateItem(text = "中二", indexOnPage = 1),
                        CandidateItem(text = "中三", indexOnPage = 2),
                        CandidateItem(text = "中四", indexOnPage = 3)
                    ),
                    highlightedIndex = 0,
                    pageIndex = 0
                )
            }
        }
    }

    private fun TestScope.createController(
        initialPrefs: KeyboardPrefs = KeyboardPrefs(language = Language.ENGLISH),
        engineFactory: suspend () -> InputEngine = { PassThroughEngine() }
    ): Pair<KeyboardController, RecordingSink> {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = KeyboardController(
            scope = this,
            engineFactory = engineFactory,
            config = KeyboardControllerConfig(
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                initialPrefs = initialPrefs
            )
        )
        val sink = RecordingSink()
        controller.attachSink(sink)
        advanceUntilIdle()
        return controller to sink
    }

    @Test
    fun passiveEnglishCommitsImmediatelyOffersSuffixOnlyAndNeverInterceptsTerminalKeys() = runTest {
        val (controller, sink) = createController(
            initialPrefs = KeyboardPrefs(language = Language.ENGLISH)
        )
        controller.updateEditorContext(
            EditorContext(fieldKind = FieldKind.TERMINAL),
            restarting = false
        )
        advanceUntilIdle()

        // Every keystroke commits immediately with zero pre-edit buffering
        listOf("d", "o", "c").forEach { controller.dispatchKeyAction(KeyAction.Text(it)) }
        advanceUntilIdle()

        assertEquals("doc", sink.joinedText())
        assertTrue("Passive English must never emit composing text", sink.composingUpdates.all { it == null })
        assertFalse(controller.uiState.value.snapshot.isComposing)
        assertFalse(
            "Passive English suggestions must never hijack DPAD/gamepad/Space/Enter selection",
            controller.isSelectionActive.value
        )

        val suggestions = controller.uiState.value.snapshot.candidates.map { it.text }
        val dockerIdx = suggestions.indexOf("docker")
        assertTrue("Expected 'docker' in passive completions: $suggestions", dockerIdx >= 0)

        // CandidateNav passes straight through untouched (Vim / terminal safety)
        var navPassedThrough = false
        controller.dispatchNav(CandidateNavAction.MoveRight) { navPassedThrough = true }
        advanceUntilIdle()
        assertTrue(navPassedThrough)

        // Tapping 'docker' appends ONLY suffix 'ker' with ZERO backspaces and clears strip
        controller.selectWindowCandidate(dockerIdx)
        advanceUntilIdle()
        assertEquals("docker", sink.joinedText())
        assertEquals(0, sink.backspaces)
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())

        // Space in terminal passes straight through without auto-correct
        listOf("t", "e", "h").forEach { controller.dispatchKeyAction(KeyAction.Text(it)) }
        controller.dispatchKeyAction(KeyAction.Space)
        advanceUntilIdle()
        assertEquals("dockerteh ", sink.joinedText())
        assertEquals(0, sink.backspaces)
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())

        controller.close()
    }

    @Test
    fun passiveEnglishPreservesPrefixCaseAndInvalidatesOnBackspaceModifiersAndEsc() = runTest {
        val (controller, sink) = createController(
            initialPrefs = KeyboardPrefs(language = Language.ENGLISH)
        )

        // TitleCase: "Doc" -> tap "Docker" commits "ker"
        listOf("D", "o", "c").forEach { controller.dispatchKeyAction(KeyAction.Text(it)) }
        advanceUntilIdle()
        val titleSuggestions = controller.uiState.value.snapshot.candidates.map { it.text }
        val titleDockerIdx = titleSuggestions.indexOf("Docker")
        assertTrue("Expected 'Docker' in $titleSuggestions", titleDockerIdx >= 0)
        controller.selectCandidate(titleDockerIdx)
        advanceUntilIdle()
        assertEquals("Docker", sink.joinedText())
        assertEquals(0, sink.backspaces)

        // ALL CAPS: "DOC" -> tap "DOCKER" commits "KER"
        controller.dispatchKeyAction(KeyAction.Space)
        listOf("D", "O", "C").forEach { controller.dispatchKeyAction(KeyAction.Text(it)) }
        advanceUntilIdle()
        val capsIdx = controller.uiState.value.snapshot.candidates.indexOfFirst { it.text == "DOCKER" }
        assertTrue(capsIdx >= 0)
        controller.selectCandidate(capsIdx)
        advanceUntilIdle()
        assertEquals("Docker DOCKER", sink.joinedText())

        // Backspace shrinks tracked prefix while passing Backspace through to sink
        controller.dispatchKeyAction(KeyAction.Space)
        listOf("d", "o", "c").forEach { controller.dispatchKeyAction(KeyAction.Text(it)) }
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.candidates.isNotEmpty())
        controller.dispatchKeyAction(KeyAction.Backspace)
        advanceUntilIdle()
        assertEquals(1, sink.backspaces)
        assertTrue(controller.uiState.value.snapshot.candidates.any { it.text.startsWith("do") })
        controller.dispatchKeyAction(KeyAction.Backspace)
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())

        // Chord modifier and Esc immediately clear passive suggestions
        controller.dispatchKeyAction(KeyAction.Space)
        listOf("d", "o", "c").forEach { controller.dispatchKeyAction(KeyAction.Text(it)) }
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.candidates.isNotEmpty())
        controller.setHostModifiers(HostModifiers(ctrl = true))
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())
        controller.setHostModifiers(HostModifiers.NONE)

        listOf("d", "o", "c").forEach { controller.dispatchKeyAction(KeyAction.Text(it)) }
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.candidates.isNotEmpty())
        controller.dispatchKeyAction(KeyAction.Code(KeyCodes.KEYCODE_ESCAPE))
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())

        // Extension button (e.g. terminal Esc/Tab) immediately clears passive suggestions
        listOf("d", "o", "c").forEach { controller.dispatchKeyAction(KeyAction.Text(it)) }
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.candidates.isNotEmpty())
        controller.dispatchExtensionButton(
            ExtensionToolbarButton(
                id = "esc",
                label = "Esc",
                actionType = ExtensionActionType.SEND_KEY,
                value = "ESC"
            )
        )
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())

        // Exempt non-alpha identifier ("foo_bar") suppresses suggestions until delimiter
        listOf("f", "o", "o", "_", "b", "a", "r").forEach { controller.dispatchKeyAction(KeyAction.Text(it)) }
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())

        controller.close()
    }

    @Test
    fun passiveEnglishIsSuppressedInPasswordFieldsAndUserIncognito() = runTest {
        val (controller, _) = createController(
            initialPrefs = KeyboardPrefs(language = Language.ENGLISH)
        )

        controller.updateEditorContext(
            EditorContext(fieldKind = FieldKind.PASSWORD, isPassword = true),
            restarting = false
        )
        advanceUntilIdle()
        listOf("d", "o", "c").forEach { controller.dispatchKeyAction(KeyAction.Text(it)) }
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())

        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.TEXT), restarting = false)
        controller.updateConstraints(InputConstraints(kind = FieldKind.TEXT), restarting = false)
        controller.dispatchKeyAction(KeyAction.ToggleIncognito)
        advanceUntilIdle()
        listOf("d", "o", "c").forEach { controller.dispatchKeyAction(KeyAction.Text(it)) }
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())

        controller.close()
    }

    @Test
    fun t9OverlayInjectsEnglishWordsForNonLiteEngineAndMapsShiftedSelectionsCorrectly() = runTest {
        val fakeRime = FakeRimeT9Engine()
        val (controller, sink) = createController(
            initialPrefs = KeyboardPrefs(language = Language.CHINESE, chineseScheme = ChineseScheme.PINYIN_T9),
            engineFactory = { fakeRime }
        )

        // Type 9434 ("wifi") on FakeRimeT9Engine
        listOf('9', '4', '3', '4').forEach { ch ->
            controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(ch)))
        }
        advanceUntilIdle()

        val cands = controller.uiState.value.snapshot.candidates.map { it.text }
        assertEquals("中一", cands[0])
        assertEquals("中二", cands[1])
        val wifiIdx = cands.indexOf("wifi")
        assertTrue("Expected 'wifi' injected at index 2..3: $cands", wifiIdx in 2..3)

        // Selecting a Chinese candidate AFTER 'wifi' maps back to the real engine index (2 -> "中三")
        val zhongSanDisplayedIdx = cands.indexOf("中三")
        assertTrue(zhongSanDisplayedIdx > wifiIdx)
        controller.selectWindowCandidate(zhongSanDisplayedIdx)
        advanceUntilIdle()
        assertEquals(listOf(2), fakeRime.selectedIndices)
        assertEquals("中三", sink.joinedText())

        // Type 9434 again and tap 'wifi' directly -> commits 'wifi' and clears Rime composition
        listOf('9', '4', '3', '4').forEach { ch ->
            controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(ch)))
        }
        advanceUntilIdle()
        val wifiIdx2 = controller.uiState.value.windowCandidates.indexOfFirst { it.text == "wifi" }
        assertTrue(wifiIdx2 in 2..3)
        controller.selectWindowCandidate(wifiIdx2)
        advanceUntilIdle()
        assertEquals("中三wifi", sink.joinedText())
        assertFalse(controller.uiState.value.snapshot.isComposing)

        controller.close()
    }

    @Test
    fun liteT9DoesNotDuplicateMixedEnglishCandidatesInOverlay() = runTest {
        val (controller, _) = createController(
            initialPrefs = KeyboardPrefs(language = Language.CHINESE, chineseScheme = ChineseScheme.PINYIN_T9),
            engineFactory = { LiteInputEngine.createDefault() }
        )

        listOf('9', '4', '3', '4').forEach { ch ->
            controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(ch)))
        }
        advanceUntilIdle()

        val wifiCount = controller.uiState.value.snapshot.candidates.count { it.text == "wifi" }
        assertEquals("Lite T9 + overlay must show 'wifi' exactly once", 1, wifiCount)

        controller.close()
    }

    @Test
    fun oneShotTemporaryEnglishFromT9ReturnsToT9OnWordBoundaryWithoutMutatingPrefs() = runTest {
        val (controller, sink) = createController(
            initialPrefs = KeyboardPrefs(language = Language.CHINESE, chineseScheme = ChineseScheme.PINYIN_T9),
            engineFactory = { LiteInputEngine.createDefault() }
        )

        assertEquals(InputMode.PINYIN_T9, controller.uiState.value.derived.activeMode)

        // Enter one-shot temporary English 26-key from T9
        controller.dispatchKeyAction(KeyAction.EnterOneShotEnglish)
        advanceUntilIdle()
        assertEquals(InputMode.ENGLISH, controller.uiState.value.derived.activeMode)
        assertTrue(controller.uiState.value.derived.oneShotEnglishFromT9)
        assertEquals(
            "One-shot English must not overwrite persisted prefs.language",
            Language.CHINESE,
            controller.uiState.value.prefs.language
        )

        // Typing "doc" + passive tap + Space commits "docker " and returns to T9
        listOf("d", "o", "c").forEach { controller.dispatchKeyAction(KeyAction.Text(it)) }
        advanceUntilIdle()
        val dockerIdx = controller.uiState.value.snapshot.candidates.indexOfFirst { it.text == "docker" }
        assertTrue(dockerIdx >= 0)
        controller.selectCandidate(dockerIdx)
        advanceUntilIdle()
        assertEquals("docker", sink.joinedText())
        assertEquals(InputMode.ENGLISH, controller.uiState.value.derived.activeMode)

        controller.dispatchKeyAction(KeyAction.Space)
        advanceUntilIdle()
        assertEquals("docker ", sink.joinedText())
        assertEquals(InputMode.PINYIN_T9, controller.uiState.value.derived.activeMode)
        assertFalse(controller.uiState.value.derived.oneShotEnglishFromT9)

        // Enter also exits one-shot English cleanly
        controller.dispatchKeyAction(KeyAction.EnterOneShotEnglish)
        advanceUntilIdle()
        assertEquals(InputMode.ENGLISH, controller.uiState.value.derived.activeMode)
        controller.dispatchKeyAction(KeyAction.Text("x"))
        controller.dispatchKeyAction(KeyAction.Enter)
        advanceUntilIdle()
        assertEquals(InputMode.PINYIN_T9, controller.uiState.value.derived.activeMode)
        assertFalse(controller.uiState.value.derived.oneShotEnglishFromT9)

        // Guarded hardware Escape also exits one-shot English back to T9
        controller.dispatchKeyAction(KeyAction.EnterOneShotEnglish)
        advanceUntilIdle()
        assertEquals(InputMode.ENGLISH, controller.uiState.value.derived.activeMode)
        var escPassedThrough = false
        controller.dispatchGuardedKey(KeyCodes.KEYCODE_ESCAPE) { escPassedThrough = true }
        advanceUntilIdle()
        assertTrue(escPassedThrough)
        assertEquals(InputMode.PINYIN_T9, controller.uiState.value.derived.activeMode)
        assertFalse(controller.uiState.value.derived.oneShotEnglishFromT9)

        // Extension toolbar SEND_KEY Escape button also exits one-shot English back to T9
        controller.dispatchKeyAction(KeyAction.EnterOneShotEnglish)
        advanceUntilIdle()
        assertEquals(InputMode.ENGLISH, controller.uiState.value.derived.activeMode)
        controller.dispatchExtensionButton(
            ExtensionToolbarButton(
                id = "esc",
                label = "ESC",
                actionType = ExtensionActionType.SEND_KEY,
                value = KeyCodes.KEYCODE_ESCAPE.toString()
            )
        )
        advanceUntilIdle()
        assertEquals(InputMode.PINYIN_T9, controller.uiState.value.derived.activeMode)
        assertFalse(controller.uiState.value.derived.oneShotEnglishFromT9)

        // Routed Enter via KeyAction.Code, GuardedKey, and ExtensionButton also exits one-shot English
        controller.dispatchKeyAction(KeyAction.EnterOneShotEnglish)
        advanceUntilIdle()
        controller.dispatchKeyAction(KeyAction.Code(KeyCodes.KEYCODE_ENTER))
        advanceUntilIdle()
        assertEquals(InputMode.PINYIN_T9, controller.uiState.value.derived.activeMode)

        controller.dispatchKeyAction(KeyAction.EnterOneShotEnglish)
        advanceUntilIdle()
        var enterPassedThrough = false
        controller.dispatchGuardedKey(KeyCodes.KEYCODE_ENTER) { enterPassedThrough = true }
        advanceUntilIdle()
        assertTrue(enterPassedThrough)
        assertEquals(InputMode.PINYIN_T9, controller.uiState.value.derived.activeMode)

        controller.dispatchKeyAction(KeyAction.EnterOneShotEnglish)
        advanceUntilIdle()
        controller.dispatchExtensionButton(
            ExtensionToolbarButton(
                id = "ret",
                label = "Ret",
                actionType = ExtensionActionType.SEND_KEY,
                value = KeyCodes.KEYCODE_ENTER.toString()
            )
        )
        advanceUntilIdle()
        assertEquals(InputMode.PINYIN_T9, controller.uiState.value.derived.activeMode)

        controller.close()
    }

    @Test
    fun t9OverlaySuppressesInjectionWhenConfirmedChinesePrefixRemainsInComposition() = runTest {
        // Engine that retains a confirmed Chinese prefix ("你好") in preedit after partial selection
        val confirmedPrefixEngine = object : InputEngine {
            private val _state = MutableStateFlow(EngineSnapshot.EMPTY)
            override val state: StateFlow<EngineSnapshot> = _state
            private var confirmedPrefix = ""
            private val tailDigits = StringBuilder()

            override fun onKey(event: EngineKeyEvent): KeyProcessResult {
                val ch = KeyCodes.charForKeysym(event.keysym)
                if (ch != null && ch in '2'..'9') {
                    tailDigits.append(ch)
                    publish()
                    return KeyProcessResult.Consumed
                }
                return KeyProcessResult.PassThrough
            }

            override fun selectCandidate(indexOnPage: Int): KeyProcessResult {
                confirmedPrefix += "你好"
                tailDigits.clear()
                publish()
                return KeyProcessResult.Consumed
            }

            override fun page(forward: Boolean): Boolean = false

            override fun setOption(name: String, on: Boolean) = Unit

            override fun selectSchema(id: String): Boolean = true

            override fun reset() {
                confirmedPrefix = ""
                tailDigits.clear()
                _state.value = EngineSnapshot.EMPTY
            }

            override fun close() = Unit

            private fun publish() {
                val preedit = confirmedPrefix + tailDigits.toString()
                _state.value = EngineSnapshot(
                    mode = InputMode.PINYIN_T9,
                    schemaId = EngineSchemas.T9_PINYIN,
                    variant = ChineseVariant.SIMPLIFIED,
                    isComposing = preedit.isNotEmpty(),
                    preedit = preedit,
                    composingText = preedit,
                    candidates = listOf(
                        CandidateItem(text = "词一", indexOnPage = 0),
                        CandidateItem(text = "词二", indexOnPage = 1)
                    ),
                    highlightedIndex = 0,
                    pageIndex = 0
                )
            }
        }
        val (controller, _) = createController(
            initialPrefs = KeyboardPrefs(language = Language.CHINESE, chineseScheme = ChineseScheme.PINYIN_T9),
            engineFactory = { confirmedPrefixEngine }
        )

        // Start composing and make a partial Chinese selection that leaves "你好" confirmed in preedit
        listOf('6', '4').forEach { controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(it))) }
        advanceUntilIdle()
        controller.selectCandidate(0)
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.isComposing)

        // Typing 9434 ("wifi") after confirmed Chinese prefix must NOT inject "wifi" (avoiding prefix loss)
        listOf('9', '4', '3', '4').forEach {
            controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(it)))
        }
        advanceUntilIdle()
        assertTrue(
            "Confirmed Chinese prefix composition must suppress T9 English overlay injection",
            controller.uiState.value.snapshot.candidates.none { it.text == "wifi" }
        )

        controller.close()
    }

    @Test
    fun t9OverlayPreservesDigitsAcrossCandidateExpandCollapseAndSuppressesAfterLimit() = runTest {
        val fakeRime = FakeRimeT9Engine()
        val (controller, _) = createController(
            initialPrefs = KeyboardPrefs(language = Language.CHINESE, chineseScheme = ChineseScheme.PINYIN_T9),
            engineFactory = { fakeRime }
        )

        // Type "64", expand & collapse candidate panel, then type "9434" -> combined digits "649434" != "wifi"
        listOf('6', '4').forEach { controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(it))) }
        advanceUntilIdle()
        controller.toggleCandidateExpand()
        controller.collapseCandidates()
        advanceUntilIdle()
        listOf('9', '4', '3', '4').forEach {
            controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(it)))
        }
        advanceUntilIdle()
        assertTrue(
            "Candidate expand/collapse must not forget earlier T9 digits and mis-match tail 'wifi'",
            controller.uiState.value.snapshot.candidates.none { it.text == "wifi" }
        )

        // Reset, then test guarded D-pad Right navigation during active T9 composition preserves digits
        controller.reset()
        advanceUntilIdle()
        listOf('6', '4').forEach { controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(it))) }
        advanceUntilIdle()
        controller.dispatchGuardedKey(KeyCodes.KEYCODE_DPAD_RIGHT)
        advanceUntilIdle()
        listOf('9', '4', '3', '4').forEach {
            controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(it)))
        }
        advanceUntilIdle()
        assertTrue(
            "Guarded D-pad navigation must not forget earlier T9 digits and mis-match tail 'wifi'",
            controller.uiState.value.snapshot.candidates.none { it.text == "wifi" }
        )

        // Reset, then exceed 24-digit tracking limit and type "9434" -> must stay suppressed for composition
        controller.reset()
        advanceUntilIdle()
        repeat(25) { controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('2'))) }
        listOf('9', '4', '3', '4').forEach {
            controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(it)))
        }
        advanceUntilIdle()
        assertTrue(
            "Exceeding T9 tracking limit must suppress injection for remainder of composition",
            controller.uiState.value.snapshot.candidates.none { it.text == "wifi" }
        )

        controller.close()
    }

    @Test
    fun candidateNavBackspaceUpdatesT9OverlayDigitBuffer() = runTest {
        val fakeRime = FakeRimeT9Engine()
        val (controller, _) = createController(
            initialPrefs = KeyboardPrefs(language = Language.CHINESE, chineseScheme = ChineseScheme.PINYIN_T9),
            engineFactory = { fakeRime }
        )

        listOf('9', '4', '3', '4').forEach { ch ->
            controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(ch)))
        }
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.candidates.any { it.text == "wifi" })

        // Backspace via CandidateNavAction must shrink the T9 overlay buffer so stale "wifi" disappears
        controller.dispatchNav(CandidateNavAction.Backspace)
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.isComposing)
        assertFalse(
            "Stale 'wifi' must disappear after CandidateNavAction.Backspace",
            controller.uiState.value.snapshot.candidates.any { it.text == "wifi" }
        )

        // Backspace via guarded KEYCODE_DEL must also shrink the T9 overlay buffer
        controller.reset()
        advanceUntilIdle()
        listOf('9', '4', '3', '4').forEach { ch ->
            controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(ch)))
        }
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.candidates.any { it.text == "wifi" })
        controller.dispatchGuardedKey(KeyCodes.KEYCODE_DEL)
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.isComposing)
        assertFalse(
            "Stale 'wifi' must disappear after guarded KEYCODE_DEL",
            controller.uiState.value.snapshot.candidates.any { it.text == "wifi" }
        )

        controller.close()
    }

    @Test
    fun handwritingCandidatesInEnglishModeKeepSelectionActive() {
        val prefs = KeyboardPrefs(language = Language.ENGLISH, preferredSketchMode = SketchMode.HANDWRITING)
        val derived = deriveKeyboardState(
            prefs = prefs,
            session = SessionState(panel = KeyboardPanel.SKETCH, sketchMode = SketchMode.HANDWRITING),
            constraints = InputConstraints()
        )
        val hwSnapshot = EngineSnapshot(
            mode = InputMode.ENGLISH,
            isComposing = false,
            candidates = listOf(CandidateItem(text = "中", indexOnPage = 0)),
            highlightedIndex = 0
        )
        assertTrue(
            "Handwriting candidates under English language must remain selectable via CandidateNav/Gamepad",
            isCandidateSelectionActive(hwSnapshot, emptyList(), derived)
        )
    }

    @Test
    fun externalSelectionChangeInvalidatesPassiveEnglishSuggestionsInEmbedState() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = KeyboardController(
            scope = this,
            engineFactory = { PassThroughEngine() },
            config = KeyboardControllerConfig(
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                initialPrefs = KeyboardPrefs(language = Language.ENGLISH)
            )
        )
        var selStart = 0
        var selEnd = 0
        val bridge = object : EmbedConnectionBridge {
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
                selStart += text.length
                selEnd = selStart
                return true
            }

            override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean = true

            override fun finishComposingText(): Boolean = true

            override fun sendDownUpKeyEvent(keyCode: Int, metaState: Int): Boolean = true

            override fun performEditorAction(editorAction: Int): Boolean = true

            override fun performPrivateCommand(action: String, payload: String): Boolean = true

            override fun readSelectionSnapshot(): EmbedSelectionSnapshot = EmbedSelectionSnapshot(selStart, selEnd)

            override fun setSelection(start: Int, end: Int): Boolean = true
        }
        val sink = EmbedInputConnectionSink(
            connectionProvider = { bridge },
            clockMs = { testScheduler.currentTime }
        ).apply { seedInitialSelection() }
        val imeState = DuoImeState(controller = controller)
        val sessionJob = launch {
            interceptDuoTextInputSession(
                enabled = true,
                state = imeState,
                createBinding = { TextInputSessionBinding(EditorContext(fieldKind = FieldKind.TEXT), sink) },
                delegateToNext = { error("Must not delegate") },
                selectionPollIntervalMs = 50L
            )
        }
        runCurrent()

        listOf("d", "o", "c").forEach { controller.dispatchKeyAction(KeyAction.Text(it)) }
        runCurrent()
        assertTrue(imeState.uiState.value.snapshot.candidates.any { it.text == "docker" })

        // Without external cursor move, sync returns false (suggestion tap remains valid)
        assertFalse(imeState.syncSessionSelectionIfComposing())

        // External cursor move away from "doc" (e.g. user taps offset 0) invalidates passive suggestions
        selStart = 0
        selEnd = 0
        assertTrue(imeState.syncSessionSelectionIfComposing())
        runCurrent()
        assertTrue(imeState.uiState.value.snapshot.candidates.isEmpty())

        sessionJob.cancel()
        imeState.close()
        controller.close()
    }

    @Test
    fun canonicalBrandCasingReplacesPrefixSafelyInStandardFieldsAndStaysZeroBackspaceInTerminal() = runTest {
        val textBuffer = StringBuilder()
        var abortTrailingDelete = false
        val standardSink = object : InputSink {
            override val capabilities: SinkCapabilities = SinkCapabilities.STANDARD_IME
            override fun commitText(text: CharSequence) {
                textBuffer.append(text)
            }
            override fun setComposing(text: CharSequence?) = Unit
            override fun deleteBackward(count: Int) {
                repeat(count) { if (textBuffer.isNotEmpty()) textBuffer.deleteCharAt(textBuffer.length - 1) }
            }
            override fun deleteTrailingText(expectedText: String): dev.duoime.core.engine.TrailingDeleteResult {
                if (abortTrailingDelete) return dev.duoime.core.engine.TrailingDeleteResult.ABORTED
                if (!textBuffer.endsWith(expectedText)) return dev.duoime.core.engine.TrailingDeleteResult.ABORTED
                textBuffer.delete(textBuffer.length - expectedText.length, textBuffer.length)
                return dev.duoime.core.engine.TrailingDeleteResult.DELETED
            }
            override fun sendKey(keyCode: Int, metaState: Int) = Unit
            override fun performEditorAction(action: Int) = Unit
        }
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = StandardTestDispatcher(testScheduler),
                sinkDispatcher = StandardTestDispatcher(testScheduler),
                initialPrefs = KeyboardPrefs(language = Language.ENGLISH)
            ),
            engineFactory = { PassThroughEngine() }
        )
        controller.attachSink(standardSink)
        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.TEXT))
        runCurrent()

        // Typing lowercase "iph" in standard editor suggests canonical "iPhone" and replaces prefix atomically
        listOf("i", "p", "h").forEach { controller.dispatchKeyAction(KeyAction.Text(it)) }
        runCurrent()
        val iphoneIdx = controller.uiState.value.snapshot.candidates.indexOfFirst { it.text == "iPhone" }
        assertTrue("Expected 'iPhone' suggestion in standard editor", iphoneIdx >= 0)
        controller.selectCandidate(iphoneIdx)
        runCurrent()
        assertEquals("iPhone", textBuffer.toString())

        // Exact lowercase "iphone" also offers canonical "iPhone" replacement in standard editor
        textBuffer.clear()
        listOf("i", "p", "h", "o", "n", "e").forEach { controller.dispatchKeyAction(KeyAction.Text(it)) }
        runCurrent()
        val exactIdx = controller.uiState.value.snapshot.candidates.indexOfFirst { it.text == "iPhone" }
        assertTrue("Expected exact canonical 'iPhone' suggestion", exactIdx >= 0)
        controller.selectCandidate(exactIdx)
        runCurrent()
        assertEquals("iPhone", textBuffer.toString())

        // Aborted trailing delete safely leaves text untouched
        textBuffer.clear()
        listOf("i", "p", "h").forEach { controller.dispatchKeyAction(KeyAction.Text(it)) }
        runCurrent()
        abortTrailingDelete = true
        controller.selectCandidate(0)
        runCurrent()
        assertEquals("iph", textBuffer.toString())

        // Terminal field surfaces canonical brand casing and replaces prefix ONLY on explicit suggestion tap
        val termSink = object : InputSink {
            override val capabilities: SinkCapabilities = SinkCapabilities.TERMINAL
            val buffer = StringBuilder()
            var backspaces: Int = 0
            override fun commitText(text: CharSequence) {
                buffer.append(text)
            }
            override fun setComposing(text: CharSequence?) = Unit
            override fun deleteBackward(count: Int) {
                backspaces += count
                repeat(count) { if (buffer.isNotEmpty()) buffer.deleteCharAt(buffer.length - 1) }
            }
            override fun sendKey(keyCode: Int, metaState: Int) = Unit
            override fun performEditorAction(action: Int) = Unit
        }
        controller.attachSink(termSink)
        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.TERMINAL))
        runCurrent()
        listOf("i", "p", "h").forEach { controller.dispatchKeyAction(KeyAction.Text(it)) }
        runCurrent()
        val termIphoneIdx = controller.uiState.value.snapshot.candidates.indexOfFirst { it.text == "iPhone" }
        assertTrue("Terminal lowercase 'iph' should show canonical 'iPhone'", termIphoneIdx >= 0)
        assertEquals(0, termSink.backspaces)
        controller.selectCandidate(termIphoneIdx)
        runCurrent()
        assertEquals("iPhone", termSink.buffer.toString())
        assertEquals(3, termSink.backspaces)

        // Terminal exact lowercase "iphone" also offers canonical "iPhone" on explicit tap
        termSink.buffer.clear()
        termSink.backspaces = 0
        controller.dispatchKeyAction(KeyAction.Space)
        runCurrent()
        termSink.buffer.clear()
        listOf("i", "p", "h", "o", "n", "e").forEach { controller.dispatchKeyAction(KeyAction.Text(it)) }
        runCurrent()
        val termExactIdx = controller.uiState.value.snapshot.candidates.indexOfFirst { it.text == "iPhone" }
        assertTrue("Terminal exact lowercase 'iphone' should offer canonical 'iPhone'", termExactIdx >= 0)
        controller.selectCandidate(termExactIdx)
        runCurrent()
        assertEquals("iPhone", termSink.buffer.toString())
        assertEquals(6, termSink.backspaces)

        // Terminal with matching prefix case "iPh" still completes with zero backspaces
        termSink.buffer.clear()
        termSink.backspaces = 0
        controller.dispatchKeyAction(KeyAction.Space)
        runCurrent()
        termSink.buffer.clear()
        listOf("i", "P", "h").forEach { controller.dispatchKeyAction(KeyAction.Text(it)) }
        runCurrent()
        val mixedIdx = controller.uiState.value.snapshot.candidates.indexOfFirst { it.text == "iPhone" }
        assertTrue("Terminal mixed 'iPh' should show zero-backspace 'iPhone'", mixedIdx >= 0)
        controller.selectCandidate(mixedIdx)
        runCurrent()
        assertEquals("iPhone", termSink.buffer.toString())
        assertEquals(0, termSink.backspaces)

        // Terminal normal lowercase prefix completion ("doc" -> "docker") stays strictly zero-backspace
        termSink.buffer.clear()
        termSink.backspaces = 0
        controller.dispatchKeyAction(KeyAction.Space)
        runCurrent()
        termSink.buffer.clear()
        listOf("d", "o", "c").forEach { controller.dispatchKeyAction(KeyAction.Text(it)) }
        runCurrent()
        val dockerIdx = controller.uiState.value.snapshot.candidates.indexOfFirst { it.text == "docker" }
        assertTrue("Expected 'docker' completion", dockerIdx >= 0)
        controller.selectCandidate(dockerIdx)
        runCurrent()
        assertEquals("docker", termSink.buffer.toString())
        assertEquals(0, termSink.backspaces)

        controller.close()
    }

    @Test
    fun passiveEnglishIsSuppressedAcrossConstraintsRawPasswordTypesAndNoSuggestionsFlag() = runTest {
        val (controller, _) = createController(
            initialPrefs = KeyboardPrefs(language = Language.ENGLISH)
        )

        // Direct updateConstraints with PASSWORD or noLearning=true suppresses passive English
        controller.updateConstraints(InputConstraints(kind = FieldKind.PASSWORD), restarting = false)
        advanceUntilIdle()
        listOf("d", "o", "c").forEach { controller.dispatchKeyAction(KeyAction.Text(it)) }
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())

        controller.updateConstraints(InputConstraints(kind = FieldKind.TEXT, noLearning = true), restarting = false)
        advanceUntilIdle()
        listOf("d", "o", "c").forEach { controller.dispatchKeyAction(KeyAction.Text(it)) }
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())

        // Raw password inputTypes (even without isPassword=true) suppress passive English
        val rawPasswordTypes = listOf(
            EditorContext.TYPE_CLASS_TEXT or EditorContext.TYPE_TEXT_VARIATION_PASSWORD,
            EditorContext.TYPE_CLASS_TEXT or EditorContext.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            EditorContext.TYPE_CLASS_TEXT or EditorContext.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            EditorContext.TYPE_CLASS_NUMBER or EditorContext.TYPE_NUMBER_VARIATION_PASSWORD
        )
        for (rawType in rawPasswordTypes) {
            controller.updateEditorContext(EditorContext(inputType = rawType), restarting = false)
            advanceUntilIdle()
            listOf("d", "o", "c").forEach { controller.dispatchKeyAction(KeyAction.Text(it)) }
            advanceUntilIdle()
            assertTrue(
                "Raw password inputType 0x${rawType.toString(16)} must suppress passive English",
                controller.uiState.value.snapshot.candidates.isEmpty()
            )
        }

        // Revealed password / no-suggestions fields (WebView/Flutter/React Native) suppress passive English
        val textNoSuggestions = EditorContext.TYPE_CLASS_TEXT or EditorContext.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        for (inputType in listOf(textNoSuggestions, textNoSuggestions or 0x000000a0)) {
            val mapped = EmbedEditorInfoMapper.buildEditorContext(
                packageName = "dev.example.auth",
                inputType = inputType,
                imeOptions = EditorContext.IME_ACTION_DONE
            )
            controller.updateEditorContext(mapped, restarting = false)
            advanceUntilIdle()
            listOf("d", "o", "c").forEach { controller.dispatchKeyAction(KeyAction.Text(it)) }
            advanceUntilIdle()
            assertTrue(
                "TYPE_TEXT_FLAG_NO_SUGGESTIONS (0x${inputType.toString(16)}) must suppress passive English",
                controller.uiState.value.snapshot.candidates.isEmpty()
            )
        }

        // Explicit DuoIME terminal extension preserves passive English on TYPE_TEXT_FLAG_NO_SUGGESTIONS
        // until incognito / noLearning / password activates
        val terminalExtCtx = EditorContext(
            inputType = textNoSuggestions,
            fieldKind = FieldKind.TERMINAL,
            extension = ExtensionConfig(fieldKind = FieldKind.TERMINAL)
        )
        controller.updateEditorContext(terminalExtCtx, restarting = false)
        advanceUntilIdle()
        listOf("d", "o", "c").forEach { controller.dispatchKeyAction(KeyAction.Text(it)) }
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.candidates.any { it.text == "docker" })

        for (suppressedCtx in listOf(
            terminalExtCtx.copy(incognito = true),
            terminalExtCtx.copy(extension = ExtensionConfig(fieldKind = FieldKind.TERMINAL, noLearning = true)),
            terminalExtCtx.copy(fieldKind = FieldKind.PASSWORD, isPassword = true)
        )) {
            controller.updateEditorContext(suppressedCtx, restarting = false)
            advanceUntilIdle()
            listOf("d", "o", "c").forEach { controller.dispatchKeyAction(KeyAction.Text(it)) }
            advanceUntilIdle()
            assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())
        }

        controller.close()
    }

    @Test
    fun restartingTransitionIntoPasswordOrTerminalPromptClearsPassiveSuggestionsWithoutResurrection() = runTest {
        val (controller, _) = createController(
            initialPrefs = KeyboardPrefs(language = Language.ENGLISH)
        )
        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.TERMINAL), restarting = false)
        advanceUntilIdle()

        // Active passive English suggestion in terminal ("doc" -> "docker")
        listOf("d", "o", "c").forEach { controller.dispatchKeyAction(KeyAction.Text(it)) }
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.candidates.any { it.text == "docker" })
        assertTrue(controller.uiState.value.windowCandidates.any { it.text == "docker" })

        // In-place restarting=true transition into terminal password prompt clears immediately
        controller.updateEditorContext(
            EditorContext(fieldKind = FieldKind.TERMINAL, incognito = true),
            restarting = true
        )
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())
        assertTrue(controller.uiState.value.windowCandidates.isEmpty())

        // Exiting back with restarting=true without typing must NOT resurrect stale "doc" prefix
        controller.updateEditorContext(
            EditorContext(fieldKind = FieldKind.TERMINAL, incognito = false),
            restarting = true
        )
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())
        assertTrue(controller.uiState.value.windowCandidates.isEmpty())

        // Same for TEXT -> PASSWORD in-place restarting=true transition
        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.TEXT), restarting = false)
        advanceUntilIdle()
        listOf("d", "o", "c").forEach { controller.dispatchKeyAction(KeyAction.Text(it)) }
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.candidates.any { it.text == "docker" })

        controller.updateEditorContext(
            EditorContext(fieldKind = FieldKind.PASSWORD, isPassword = true),
            restarting = true
        )
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())
        assertTrue(controller.uiState.value.windowCandidates.isEmpty())

        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.TEXT), restarting = true)
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())
        assertTrue(controller.uiState.value.windowCandidates.isEmpty())

        controller.close()
    }

    @Test
    fun manualChineseInPasswordFieldSuppressesT9OverlayAndLiteMixedEnglishSuggestions() = runTest {
        // 1) Non-Lite T9 (FakeRimeT9Engine): T9EnglishOverlay must not inject "wifi" in password field
        val fakeRime = FakeRimeT9Engine()
        val (rimeController, _) = createController(
            initialPrefs = KeyboardPrefs(language = Language.CHINESE, chineseScheme = ChineseScheme.PINYIN_T9),
            engineFactory = { fakeRime }
        )
        rimeController.updateEditorContext(
            EditorContext(fieldKind = FieldKind.PASSWORD, isPassword = true),
            restarting = false
        )
        advanceUntilIdle()
        rimeController.setLanguage(Language.CHINESE)
        advanceUntilIdle()
        listOf('9', '4', '3', '4').forEach { ch ->
            rimeController.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(ch)))
        }
        advanceUntilIdle()
        assertTrue(rimeController.uiState.value.snapshot.isComposing)
        assertTrue(rimeController.uiState.value.snapshot.candidates.any { it.text == "中一" })
        assertFalse(
            "T9EnglishOverlay must suppress 'wifi' in password field",
            rimeController.uiState.value.snapshot.candidates.any { it.text.equals("wifi", ignoreCase = true) }
        )
        assertFalse(
            "Window candidates must also suppress 'wifi' in password field",
            rimeController.uiState.value.windowCandidates.any { it.text.equals("wifi", ignoreCase = true) }
        )
        rimeController.close()

        // 2) LiteInputEngine: suppresses mixed-English in both T9 (9434) and 26-key (pyth) in password field
        val (liteController, _) = createController(
            initialPrefs = KeyboardPrefs(language = Language.CHINESE, chineseScheme = ChineseScheme.PINYIN_T9),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        liteController.updateEditorContext(
            EditorContext(fieldKind = FieldKind.PASSWORD, isPassword = true),
            restarting = false
        )
        advanceUntilIdle()
        liteController.setLanguage(Language.CHINESE)
        advanceUntilIdle()
        listOf('9', '4', '3', '4').forEach { ch ->
            liteController.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(ch)))
        }
        advanceUntilIdle()
        assertTrue(liteController.uiState.value.snapshot.candidates.isNotEmpty())
        assertFalse(
            "Lite T9 must suppress mixed English 'wifi' in password field",
            liteController.uiState.value.snapshot.candidates.any { it.text.equals("wifi", ignoreCase = true) }
        )

        liteController.reset()
        liteController.setChineseScheme(ChineseScheme.PINYIN_26)
        advanceUntilIdle()
        listOf('p', 'y', 't', 'h').forEach { ch ->
            liteController.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(ch)))
        }
        advanceUntilIdle()
        assertFalse(
            "Lite 26-key must suppress mixed English 'python' in password field",
            liteController.uiState.value.snapshot.candidates.any { it.text == "python" }
        )

        // Chinese Pinyin still produces normal Chinese candidates in password field
        liteController.reset()
        listOf('n', 'i', 'h', 'a', 'o').forEach { ch ->
            liteController.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(ch)))
        }
        advanceUntilIdle()
        assertTrue(liteController.uiState.value.snapshot.candidates.any { it.text == "你好" })

        liteController.close()
    }

    @Test
    fun restartingSuppressionToggleInvalidatesCachedCandidateWindowAndKeepsInterruptedT9Suppressed() = runTest {
        // 1) Lite 26-key: cached page-0 English candidates in CandidateWindowTracker must be invalidated
        //    when restarting=true toggles TYPE_TEXT_FLAG_NO_SUGGESTIONS on/off while on a later page
        val (liteController, liteSink) = createController(
            initialPrefs = KeyboardPrefs(language = Language.CHINESE, chineseScheme = ChineseScheme.PINYIN_26),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        val normalTextCtx = EditorContext(
            inputType = EditorContext.TYPE_CLASS_TEXT,
            fieldKind = FieldKind.TEXT
        )
        val noSuggestionsCtx = EditorContext(
            inputType = EditorContext.TYPE_CLASS_TEXT or EditorContext.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
            fieldKind = FieldKind.TEXT
        )
        liteController.updateEditorContext(normalTextCtx, restarting = false)
        advanceUntilIdle()

        // Type "shi" (which has multiple pages AND mixed English candidates like "ship"/"shift")
        listOf('s', 'h', 'i').forEach { ch ->
            liteController.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(ch)))
        }
        advanceUntilIdle()
        // Accumulate multiple pages and move onto page 1
        liteController.loadMoreCandidates()
        liteController.pageCandidates(forward = true)
        advanceUntilIdle()
        assertTrue(liteController.uiState.value.snapshot.pageIndex >= 1)
        val englishBefore = liteController.uiState.value.windowCandidates.filter { cand ->
            cand.text.all { it in 'a'..'z' || it in 'A'..'Z' }
        }
        assertTrue(
            "Expected mixed English candidates in accumulated window before suppression",
            englishBefore.isNotEmpty()
        )

        // Toggle TYPE_TEXT_FLAG_NO_SUGGESTIONS on via restarting=true -> cached page-0 English must vanish
        liteController.updateEditorContext(noSuggestionsCtx, restarting = true)
        advanceUntilIdle()
        val englishAfterSuppress = liteController.uiState.value.windowCandidates.filter { cand ->
            cand.text.all { it in 'a'..'z' || it in 'A'..'Z' }
        }
        assertTrue(
            "Cached English candidates must be invalidated from window on restarting suppression: $englishAfterSuppress",
            englishAfterSuppress.isEmpty()
        )
        val expectedWindowChoice = liteController.uiState.value.windowCandidates.first().text
        liteController.selectWindowCandidate(0)
        advanceUntilIdle()
        assertEquals(expectedWindowChoice, liteSink.joinedText())
        liteController.close()

        // 2) Non-Lite T9: typing digits while suppressed marks the composition suppressed until it ends,
        //    so re-enabling suggestions mid-composition via restarting=true must NOT match suffix "9434" -> "wifi"
        val fakeRime = FakeRimeT9Engine()
        val (rimeController, _) = createController(
            initialPrefs = KeyboardPrefs(language = Language.CHINESE, chineseScheme = ChineseScheme.PINYIN_T9),
            engineFactory = { fakeRime }
        )
        rimeController.updateEditorContext(noSuggestionsCtx, restarting = false)
        advanceUntilIdle()

        // Type "94" while suppressed
        listOf('9', '4').forEach { ch ->
            rimeController.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(ch)))
        }
        advanceUntilIdle()
        assertTrue(rimeController.uiState.value.snapshot.isComposing)

        // Remove TYPE_TEXT_FLAG_NO_SUGGESTIONS via restarting=true and type "9434" ("wifi")
        rimeController.updateEditorContext(normalTextCtx, restarting = true)
        advanceUntilIdle()
        listOf('9', '4', '3', '4').forEach { ch ->
            rimeController.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(ch)))
        }
        advanceUntilIdle()
        assertFalse(
            "Interrupted T9 composition must stay suppressed and never inject suffix 'wifi'",
            rimeController.uiState.value.snapshot.candidates.any { it.text.equals("wifi", ignoreCase = true) }
        )
        assertFalse(
            "Interrupted T9 window candidates must also omit suffix 'wifi'",
            rimeController.uiState.value.windowCandidates.any { it.text.equals("wifi", ignoreCase = true) }
        )

        // After ending composition and starting a fresh one, T9 English overlay works again
        rimeController.reset()
        advanceUntilIdle()
        listOf('9', '4', '3', '4').forEach { ch ->
            rimeController.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(ch)))
        }
        advanceUntilIdle()
        assertTrue(
            "Fresh T9 composition after re-enabling suggestions must restore 'wifi'",
            rimeController.uiState.value.snapshot.candidates.any { it.text.equals("wifi", ignoreCase = true) }
        )
        rimeController.close()
    }
}
