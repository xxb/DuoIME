// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.EngineKeyEvent
import dev.duoime.core.engine.EngineSchemas
import dev.duoime.core.engine.InputEngine
import dev.duoime.core.engine.InputSink
import dev.duoime.core.layout.ExpressiveCatalog
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.CandidateItem
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.InputConstraints
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyProcessResult
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.core.model.Language
import dev.duoime.core.model.SessionState
import dev.duoime.core.model.SinkCapabilities
import dev.duoime.core.model.WindowCandidateItem
import dev.duoime.core.model.deriveKeyboardState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ExpressiveCandidateOverlayTest {

    private class RecordingSink : InputSink {
        override val capabilities: SinkCapabilities = SinkCapabilities.STANDARD_IME
        val committed = mutableListOf<String>()

        override fun setComposing(text: CharSequence?) = Unit

        override fun commitText(text: CharSequence) {
            committed += text.toString()
        }

        override fun deleteBackward(count: Int) = Unit

        override fun sendKey(keyCode: Int, metaState: Int) = Unit

        override fun performEditorAction(action: Int) = Unit

        override fun sendHostCommand(id: String, payload: String): Boolean = true
    }

    private class FakeChineseEngine(
        initialSchema: String = EngineSchemas.PINYIN_26,
        private val wordsByInput: Map<String, List<String>> = emptyMap(),
        private val modeProvider: (String) -> InputMode = {
            if (it == EngineSchemas.T9_PINYIN) InputMode.PINYIN_T9 else InputMode.PINYIN_26
        }
    ) : InputEngine {
        private val _state = MutableStateFlow(EngineSnapshot.EMPTY)
        override val state: StateFlow<EngineSnapshot> = _state
        private var schemaId: String = initialSchema
        private val raw = StringBuilder()
        val selectedIndices = mutableListOf<Int>()

        override fun onKey(event: EngineKeyEvent): KeyProcessResult {
            if (event.keysym == KeyCodes.KEYSYM_SPACE && raw.isNotEmpty()) {
                return selectCandidate(0)
            }
            val ch = KeyCodes.charForKeysym(event.keysym) ?: return KeyProcessResult.PassThrough
            raw.append(ch)
            publish()
            return KeyProcessResult.Consumed
        }

        override fun selectCandidate(indexOnPage: Int): KeyProcessResult {
            selectedIndices += indexOnPage
            val text = _state.value.candidates.getOrNull(indexOnPage)?.text ?: return KeyProcessResult.PassThrough
            raw.clear()
            publish()
            return KeyProcessResult.CommitText(text)
        }

        override fun page(forward: Boolean): Boolean = false

        override fun setOption(name: String, on: Boolean) = Unit

        override fun selectSchema(id: String): Boolean {
            schemaId = id
            publish()
            return true
        }

        override fun reset() {
            raw.clear()
            publish()
        }

        override fun close() = Unit

        private fun publish() {
            val query = raw.toString()
            if (query.isEmpty()) {
                _state.value = EngineSnapshot.EMPTY
                return
            }
            val words = wordsByInput[query] ?: listOf("词一", "词二", "词三", "词四", "词五", "词六")
            _state.value = EngineSnapshot(
                mode = modeProvider(schemaId),
                schemaId = schemaId,
                preedit = query,
                composingText = query,
                candidates = words.mapIndexed { idx, word -> CandidateItem(word, indexOnPage = idx) },
                highlightedIndex = 0,
                isComposing = true
            )
        }
    }

    @Test
    fun expressiveCandidatesInsertAtOffset4NeverIndex0AndCommitUpdatesRecents() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val engine = FakeChineseEngine(
            wordsByInput = mapOf("kaixin" to listOf("开心", "开信", "开新", "凯心", "凯信", "楷心"))
        )
        val usedEmojis = mutableListOf<String>()
        val usedKaomoji = mutableListOf<String>()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                initialPrefs = KeyboardPrefs(language = Language.CHINESE, chineseScheme = ChineseScheme.PINYIN_26)
            ),
            engineFactory = { engine },
            hostCallbacks = KeyboardHostCallbacks(
                onEmojiUsed = { usedEmojis += it },
                onKaomojiUsed = { usedKaomoji += it }
            )
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        for (ch in "kaixin") {
            controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(ch)))
        }
        advanceUntilIdle()

        val snap = controller.uiState.value.snapshot
        assertEquals("开心", snap.candidates[0].text)
        assertEquals(0, snap.highlightedIndex)
        assertEquals(listOf("开心", "开信", "开新", "凯心"), snap.candidates.take(4).map { it.text })
        assertTrue(ExpressiveCatalog.isKnownEmoji(snap.candidates[4].text))
        assertTrue(snap.candidates.drop(4).any { ExpressiveCatalog.isKnownKaomoji(it.text) })

        // Tapping normal candidate after injected slice remaps cleanly to engine index 4 ("凯信")
        val kaixinIdx = snap.candidates.indexOfFirst { it.text == "凯信" }
        assertTrue(kaixinIdx >= 8)
        controller.selectCandidate(kaixinIdx)
        advanceUntilIdle()
        assertEquals(listOf(4), engine.selectedIndices)
        assertEquals(listOf("凯信"), sink.committed)

        // New composition: tapping injected emoji commits it, resets composing, records recent
        for (ch in "kaixin") {
            controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(ch)))
        }
        advanceUntilIdle()
        val emoji = controller.uiState.value.snapshot.candidates[4].text
        controller.selectWindowCandidate(4)
        advanceUntilIdle()
        assertEquals(listOf("凯信", emoji), sink.committed)
        assertEquals(listOf(emoji), controller.uiState.value.recentEmojis)
        assertEquals(listOf(emoji), usedEmojis)
        assertTrue(controller.uiState.value.symbolUsageCounts.isEmpty())

        // Spacebar always commits primary Chinese candidate when expressive items are present
        for (ch in "kaixin") {
            controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(ch)))
        }
        advanceUntilIdle()
        controller.dispatchKeyAction(KeyAction.Space)
        advanceUntilIdle()
        assertEquals(listOf("凯信", emoji, "开心"), sink.committed)
        assertEquals(1, engine.selectedIndices.count { it == 0 })

        // Tapping injected kaomoji records recentKaomoji
        for (ch in "kaixin") {
            controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(ch)))
        }
        advanceUntilIdle()
        val kaomojiIdx = controller.uiState.value.snapshot.candidates.indexOfFirst {
            ExpressiveCatalog.isKnownKaomoji(it.text)
        }
        val kaomoji = controller.uiState.value.snapshot.candidates[kaomojiIdx].text
        controller.selectCandidate(kaomojiIdx)
        advanceUntilIdle()
        assertEquals(listOf(kaomoji), controller.uiState.value.recentKaomoji)
        assertEquals(listOf(kaomoji), usedKaomoji)

        controller.close()
        advanceUntilIdle()
    }

    @Test
    fun t9EnglishAndExpressiveOverlaysChainWithExactIndexBijection() {
        val t9Overlay = T9EnglishOverlay()
        val expressiveOverlay = ExpressiveCandidateOverlay(isEmojiSupported = { true })
        val derived = deriveKeyboardState(
            KeyboardPrefs(language = Language.CHINESE, chineseScheme = ChineseScheme.PINYIN_T9),
            SessionState(),
            InputConstraints()
        )
        for (ch in "9434") t9Overlay.onT9EngineKey(KeyCodes.keysymForChar(ch))
        val rawSnap = EngineSnapshot(
            mode = InputMode.PINYIN_T9,
            schemaId = EngineSchemas.T9_PINYIN,
            preedit = "kai'xin",
            composingText = "kai'xin",
            candidates = listOf("开心", "开信", "开新", "凯心", "凯信").mapIndexed { i, t ->
                CandidateItem(t, indexOnPage = i)
            },
            highlightedIndex = 0,
            isComposing = true
        )
        val afterT9 = t9Overlay.augmentSnapshot(rawSnap, derived, suppressed = false)
        val afterBoth = expressiveOverlay.augmentSnapshot(
            baseSnap = afterT9,
            rawEngineSnap = rawSnap,
            derived = derived,
            editorContext = EditorContext(),
            recentEmojis = emptyList(),
            recentKaomoji = emptyList()
        )

        // [开心, 开信, <t9_en...>, <expressive...>, 开新, 凯心, 凯信]
        assertEquals("开心", afterBoth.candidates[0].text)
        val t9EnCount = afterT9.candidates.size - rawSnap.candidates.size
        assertTrue("Expected T9 English word injected for 9434", t9EnCount > 0)
        val expressiveCount = afterBoth.candidates.size - afterT9.candidates.size
        assertTrue("Expected expressive items injected", expressiveCount > 0)

        // Selecting a trailing Chinese word ("凯信") maps back through both layers to engine index 4
        val tailIdx = afterBoth.candidates.indexOfFirst { it.text == "凯信" }
        val exprRes = expressiveOverlay.resolvePageSelection(
            tailIdx,
            afterT9,
            rawSnap,
            derived,
            EditorContext(),
            emptyList(),
            emptyList()
        )
        assertTrue(exprRes is ExpressiveOverlaySelection.ForwardToPrevious)
        val remappedAfterExpr = (exprRes as ExpressiveOverlaySelection.ForwardToPrevious).index
        val t9Res = t9Overlay.resolvePageSelection(remappedAfterExpr, rawSnap, derived, suppressed = false)
        assertEquals(T9OverlaySelection.ForwardToEngine(4), t9Res)

        // Multi-page window bijection when page 0 has fewer than 4 items
        val shortWindow = listOf(
            WindowCandidateItem(0, 0, 0, "开心"),
            WindowCandidateItem(1, 0, 1, "开信"),
            WindowCandidateItem(2, 1, 0, "下一页词")
        )
        val shortRaw = rawSnap.copy(
            candidates = listOf(
                CandidateItem("开心", indexOnPage = 0),
                CandidateItem("开信", indexOnPage = 1)
            )
        )
        val augWindow = expressiveOverlay.augmentWindowCandidates(
            shortWindow,
            shortRaw,
            derived,
            EditorContext(),
            emptyList(),
            emptyList()
        )
        val nextPageIdx = augWindow.indexOfFirst { it.text == "下一页词" }
        assertEquals(
            ExpressiveOverlaySelection.ForwardToPrevious(2),
            expressiveOverlay.resolveWindowSelection(
                nextPageIdx,
                shortWindow,
                shortRaw,
                derived,
                EditorContext(),
                emptyList(),
                emptyList()
            )
        )
    }

    @Test
    fun suppressedInConstrainedFieldsEnglishModeAndConfirmedPrefixAndIncognitoDoesNotRecord() = runTest {
        val overlay = ExpressiveCandidateOverlay(isEmojiSupported = { true })
        val rawSnap = EngineSnapshot(
            mode = InputMode.PINYIN_26,
            schemaId = EngineSchemas.PINYIN_26,
            preedit = "kaixin",
            composingText = "kaixin",
            candidates = listOf(CandidateItem("开心", indexOnPage = 0)),
            isComposing = true
        )
        val blockedCases = listOf(
            deriveKeyboardState(KeyboardPrefs(language = Language.ENGLISH), SessionState()) to EditorContext(),
            deriveKeyboardState(KeyboardPrefs(), SessionState(panel = KeyboardPanel.SYMBOL)) to EditorContext(),
            deriveKeyboardState(
                KeyboardPrefs(),
                SessionState(),
                InputConstraints(kind = FieldKind.TERMINAL)
            ) to EditorContext(),
            deriveKeyboardState(
                KeyboardPrefs(),
                SessionState(),
                InputConstraints(kind = FieldKind.URI)
            ) to EditorContext(),
            deriveKeyboardState(
                KeyboardPrefs(),
                SessionState(),
                InputConstraints(kind = FieldKind.EMAIL)
            ) to EditorContext(),
            deriveKeyboardState(
                KeyboardPrefs(),
                SessionState(),
                InputConstraints(kind = FieldKind.NUMBER)
            ) to EditorContext(),
            deriveKeyboardState(
                KeyboardPrefs(),
                SessionState(),
                InputConstraints(kind = FieldKind.PASSWORD)
            ) to EditorContext(),
            deriveKeyboardState(KeyboardPrefs(), SessionState()) to EditorContext(isPassword = true)
        )
        for ((derived, ctx) in blockedCases) {
            assertEquals(rawSnap, overlay.augmentSnapshot(rawSnap, rawSnap, derived, ctx, emptyList(), emptyList()))
        }

        val normalDerived = deriveKeyboardState(KeyboardPrefs(), SessionState())
        val confirmedPrefixSnap = rawSnap.copy(preedit = "我kaixin", composingText = "我kaixin")
        assertEquals(
            confirmedPrefixSnap,
            overlay.augmentSnapshot(
                confirmedPrefixSnap,
                confirmedPrefixSnap,
                normalDerived,
                EditorContext(),
                emptyList(),
                emptyList()
            )
        )
        val lockedSnap = rawSnap.copy(lockedSyllables = listOf("kai"))
        assertEquals(
            lockedSnap,
            overlay.augmentSnapshot(lockedSnap, lockedSnap, normalDerived, EditorContext(), emptyList(), emptyList())
        )

        // Symbol panel commits in Incognito do NOT record recents or pollute symbolUsageCounts;
        // normal commits DO record recents without polluting symbolUsageCounts (even BMP ✨ or length-2 😂)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val emojiUsed = mutableListOf<String>()
        val symbolUsed = mutableListOf<String>()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                initialPrefs = KeyboardPrefs(incognito = true)
            ),
            hostCallbacks = KeyboardHostCallbacks(
                onEmojiUsed = { emojiUsed += it },
                onSymbolUsed = { symbolUsed += it }
            )
        )
        controller.attachSink(sink)
        controller.openPanel(KeyboardPanel.SYMBOL)
        controller.dispatchKeyAction(KeyAction.CommitPanelSymbol("✨", keepOpen = false))
        advanceUntilIdle()
        assertTrue(controller.uiState.value.recentEmojis.isEmpty())
        assertTrue(emojiUsed.isEmpty())
        assertTrue(controller.uiState.value.symbolUsageCounts.isEmpty())

        controller.setIncognito(false)
        controller.openPanel(KeyboardPanel.SYMBOL)
        controller.dispatchKeyAction(KeyAction.CommitPanelSymbol("✨", keepOpen = false))
        controller.dispatchKeyAction(KeyAction.CommitPanelSymbol("😂", keepOpen = false))
        controller.dispatchKeyAction(KeyAction.CommitPanelSymbol("¯\\_(ツ)_/¯", keepOpen = false))
        advanceUntilIdle()

        assertEquals(listOf("😂", "✨"), controller.uiState.value.recentEmojis)
        assertEquals(listOf("¯\\_(ツ)_/¯"), controller.uiState.value.recentKaomoji)
        assertEquals(listOf("✨", "😂"), emojiUsed)
        assertTrue("BMP/surrogate emojis must NOT pollute T9 punctuation rail", symbolUsed.isEmpty())
        assertTrue(controller.uiState.value.symbolUsageCounts.isEmpty())

        controller.close()
        advanceUntilIdle()
    }
}
