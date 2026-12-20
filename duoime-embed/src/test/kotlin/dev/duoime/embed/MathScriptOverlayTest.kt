// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.EngineKeyEvent
import dev.duoime.core.engine.EngineSchemas
import dev.duoime.core.engine.InputEngine
import dev.duoime.core.engine.InputSink
import dev.duoime.core.engine.PassThroughEngine
import dev.duoime.core.engine.TrailingDeleteResult
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.layout.MathScriptCatalog
import dev.duoime.core.model.CandidateItem
import dev.duoime.core.model.CandidatePaging
import dev.duoime.core.model.ChineseVariant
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
import dev.duoime.core.model.SinkCapabilities
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MathScriptOverlayTest {

    private class BufferSink(
        override val capabilities: SinkCapabilities = SinkCapabilities.STANDARD_IME
    ) : InputSink {
        val text = StringBuilder()
        var composing: String? = null
        val operations = mutableListOf<String>()

        override fun setComposing(text: CharSequence?) {
            val next = text?.toString()
            composing = next
            operations += "composing:${next ?: "null"}"
        }

        override fun commitText(text: CharSequence) {
            val s = text.toString()
            this.text.append(s)
            operations += "commit:$s"
        }

        override fun deleteBackward(count: Int) {
            val toDelete = minOf(count, text.length)
            if (toDelete > 0) text.delete(text.length - toDelete, text.length)
            operations += "del:$count"
        }

        override fun replaceBackwardAndCommit(deleteCount: Int, replacement: CharSequence): Boolean {
            deleteBackward(deleteCount)
            if (replacement.isNotEmpty()) commitText(replacement)
            return true
        }

        override fun deleteTrailingText(expectedText: String): TrailingDeleteResult {
            val current = text.toString()
            if (!current.endsWith(expectedText)) return TrailingDeleteResult.ABORTED
            text.delete(text.length - expectedText.length, text.length)
            operations += "delTrailing:$expectedText"
            return TrailingDeleteResult.DELETED
        }

        override fun sendKey(keyCode: Int, metaState: Int) = Unit

        override fun performEditorAction(action: Int) = Unit

        fun currentText(): String = text.toString()
    }

    private class FakePinyin26Engine : InputEngine {
        private val _state = MutableStateFlow(EngineSnapshot.EMPTY)
        override val state: StateFlow<EngineSnapshot> = _state
        private var schemaId: String = EngineSchemas.PINYIN_26
        private val letters = StringBuilder()

        override fun onKey(event: EngineKeyEvent): KeyProcessResult {
            if (schemaId == EngineSchemas.ENGLISH) return KeyProcessResult.PassThrough
            val ch = KeyCodes.charForKeysym(event.keysym)
            if (ch != null && ch in 'a'..'z') {
                letters.append(ch)
                publish()
                return KeyProcessResult.Consumed
            }
            if (event.keysym == KeyCodes.KEYSYM_BACKSPACE && letters.isNotEmpty()) {
                letters.deleteCharAt(letters.length - 1)
                publish()
                return KeyProcessResult.Consumed
            }
            if (event.keysym == KeyCodes.KEYSYM_SPACE && letters.isNotEmpty()) {
                val top = currentCandidates().first()
                letters.clear()
                publish()
                return KeyProcessResult.CommitText(top)
            }
            return KeyProcessResult.PassThrough
        }

        override fun selectCandidate(indexOnPage: Int): KeyProcessResult {
            val text = currentCandidates().getOrNull(indexOnPage) ?: return KeyProcessResult.PassThrough
            letters.clear()
            publish()
            return KeyProcessResult.CommitText(text)
        }

        override fun page(forward: Boolean): Boolean = false

        override fun setOption(name: String, on: Boolean) = Unit

        override fun selectSchema(id: String): Boolean {
            schemaId = id
            letters.clear()
            publish()
            return true
        }

        override fun reset() {
            letters.clear()
            publish()
        }

        override fun close() = Unit

        private fun currentCandidates(): List<String> = when (letters.toString()) {
            "i" -> emptyList()
            "n" -> listOf("你", "年", "那")
            "ni" -> listOf("你", "尼")
            else -> if (letters.isEmpty()) emptyList() else listOf("词$letters", "字$letters")
        }

        private fun publish() {
            if (letters.isEmpty()) {
                _state.value = EngineSnapshot(
                    mode = if (schemaId == EngineSchemas.ENGLISH) InputMode.ENGLISH else InputMode.PINYIN_26,
                    schemaId = schemaId,
                    variant = ChineseVariant.SIMPLIFIED,
                    isComposing = false
                )
            } else {
                val cands = currentCandidates()
                _state.value = EngineSnapshot(
                    mode = InputMode.PINYIN_26,
                    schemaId = schemaId,
                    variant = ChineseVariant.SIMPLIFIED,
                    isComposing = true,
                    preedit = letters.toString(),
                    composingText = letters.toString(),
                    candidates = cands.mapIndexed { idx, text -> CandidateItem(text = text, indexOnPage = idx) },
                    highlightedIndex = 0
                )
            }
        }
    }

    private fun TestScope.createController(
        initialPrefs: KeyboardPrefs = KeyboardPrefs(language = Language.ENGLISH),
        engineFactory: suspend () -> InputEngine = { PassThroughEngine() }
    ): Pair<KeyboardController, BufferSink> {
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
        val sink = BufferSink()
        controller.attachSink(sink)
        advanceUntilIdle()
        return controller to sink
    }

    private fun TestScope.typeText(controller: KeyboardController, text: String) {
        text.forEach { ch ->
            controller.dispatchKeyAction(KeyAction.Text(ch.toString()))
        }
        advanceUntilIdle()
    }

    @Test
    fun englishPassiveExpressionsAndQuickPresetsConvertOnExplicitTap() = runTest {
        val (controller, sink) = createController(
            initialPrefs = KeyboardPrefs(language = Language.ENGLISH)
        )
        controller.updateConstraints(
            InputConstraints(kind = FieldKind.TEXT, candidatePagingOverride = CandidatePaging.SCROLL),
            restarting = false
        )
        advanceUntilIdle()

        // a^n -> aⁿ via window candidate
        typeText(controller, "a^n")
        assertEquals(listOf("ⁿ"), controller.uiState.value.snapshot.candidates.map { it.text })
        assertFalse(controller.uiState.value.isSelectionActive)
        controller.selectWindowCandidate(0)
        advanceUntilIdle()
        assertEquals("aⁿ", sink.currentText())

        // a_1 -> a₁
        typeText(controller, "a_1")
        assertEquals(listOf("₁"), controller.uiState.value.snapshot.candidates.map { it.text })
        controller.selectWindowCandidate(0)
        advanceUntilIdle()
        assertEquals("aⁿa₁", sink.currentText())

        // a_n+1 -> aₙ₊₁ (PAGED SelectCandidate)
        controller.updateConstraints(
            InputConstraints(kind = FieldKind.TEXT, candidatePagingOverride = CandidatePaging.PAGED),
            restarting = false
        )
        advanceUntilIdle()
        typeText(controller, "a_n+1")
        assertEquals(listOf("ₙ₊₁"), controller.uiState.value.snapshot.candidates.map { it.text })
        controller.selectCandidate(0)
        advanceUntilIdle()
        assertEquals("aⁿa₁aₙ₊₁", sink.currentText())

        // a^(n+1), 2^-1, 2^10
        typeText(controller, "a^(n+1)")
        assertEquals(listOf("⁽ⁿ⁺¹⁾"), controller.uiState.value.snapshot.candidates.map { it.text })
        controller.selectCandidate(0)
        advanceUntilIdle()
        typeText(controller, "2^-1")
        assertEquals(listOf("⁻¹"), controller.uiState.value.snapshot.candidates.map { it.text })
        controller.selectCandidate(0)
        advanceUntilIdle()
        typeText(controller, "2^10")
        assertEquals(listOf("¹⁰"), controller.uiState.value.snapshot.candidates.map { it.text })
        controller.selectCandidate(0)
        advanceUntilIdle()
        assertEquals("aⁿa₁aₙ₊₁a⁽ⁿ⁺¹⁾2⁻¹2¹⁰", sink.currentText())

        // Replacing ^(in clears passive English prefix tracking so no stale completions follow
        val beforeParen = sink.currentText()
        typeText(controller, "^(in")
        assertEquals(listOf("⁽ⁱⁿ"), controller.uiState.value.snapshot.candidates.map { it.text })
        controller.selectCandidate(0)
        advanceUntilIdle()
        assertEquals("$beforeParen⁽ⁱⁿ", sink.currentText())
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())

        // Quick presets right after ^ and _
        typeText(controller, "a^")
        assertEquals(MathScriptCatalog.QUICK_SUPERSCRIPTS, controller.uiState.value.snapshot.candidates.map { it.text })
        controller.selectCandidate(2) // ⁿ
        advanceUntilIdle()
        typeText(controller, "a_")
        assertEquals(MathScriptCatalog.QUICK_SUBSCRIPTS, controller.uiState.value.snapshot.candidates.map { it.text })
        controller.selectCandidate(0) // ₁
        advanceUntilIdle()
        assertTrue(sink.currentText().endsWith("aⁿa₁"))

        controller.close()
    }

    @Test
    fun doubleTriggerUnmappedCharsDelimitersAndBackspaceBehaveSafely() = runTest {
        val (controller, sink) = createController(initialPrefs = KeyboardPrefs(language = Language.ENGLISH))

        // Double trigger ^^ and ___ disarm cleanly
        typeText(controller, "^^")
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())
        typeText(controller, "___")
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())

        // Unmappable chars clear overlay
        typeText(controller, "a_b")
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())
        typeText(controller, "foo_bar")
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())
        typeText(controller, "a^q")
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())

        // Space, Enter, and comma pass through untouched without auto-replacing
        val startLen = sink.currentText().length
        typeText(controller, "a^n")
        assertEquals(listOf("ⁿ"), controller.uiState.value.snapshot.candidates.map { it.text })
        controller.dispatchKeyAction(KeyAction.Space)
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())
        assertEquals("a^n ", sink.currentText().substring(startLen))

        typeText(controller, "a_1,")
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())
        assertTrue(sink.currentText().endsWith("a_1,"))

        // Backspace trims ^12 -> ^1 -> ^ (quick presets) -> empty
        typeText(controller, "^12")
        assertEquals(listOf("¹²"), controller.uiState.value.snapshot.candidates.map { it.text })
        controller.dispatchKeyAction(KeyAction.Backspace)
        advanceUntilIdle()
        assertEquals(listOf("¹"), controller.uiState.value.snapshot.candidates.map { it.text })
        controller.dispatchKeyAction(KeyAction.Backspace)
        advanceUntilIdle()
        assertEquals(MathScriptCatalog.QUICK_SUPERSCRIPTS, controller.uiState.value.snapshot.candidates.map { it.text })
        controller.dispatchKeyAction(KeyAction.Backspace)
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())

        controller.close()
    }

    @Test
    fun chinese26SupportsPassiveDirectDigitsAndComposingInjectionAtIndexOne() = runTest {
        val (controller, sink) = createController(
            initialPrefs = KeyboardPrefs(language = Language.CHINESE),
            engineFactory = { FakePinyin26Engine() }
        )

        // Direct text a + ^ + 1 -> passive ¹
        typeText(controller, "a^1")
        assertEquals(listOf("¹"), controller.uiState.value.snapshot.candidates.map { it.text })
        controller.selectWindowCandidate(0)
        advanceUntilIdle()
        assertEquals("a¹", sink.currentText())

        // Composing a + ^ + n -> ⁿ injected at index 1 without displacing primary index 0 ("你")
        typeText(controller, "a^")
        assertEquals(MathScriptCatalog.QUICK_SUPERSCRIPTS, controller.uiState.value.snapshot.candidates.map { it.text })
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('n')))
        advanceUntilIdle()
        assertEquals(
            listOf("你", "ⁿ", "年", "那"),
            controller.uiState.value.snapshot.candidates.map { it.text }
        )
        assertEquals(
            listOf("你", "ⁿ", "年", "那"),
            controller.uiState.value.windowCandidates.map { it.text }
        )
        assertEquals(0, controller.uiState.value.snapshot.highlightedIndex)
        sink.operations.clear()
        controller.selectWindowCandidate(1)
        advanceUntilIdle()
        assertEquals("a¹aⁿ", sink.currentText())
        val clearIdx = sink.operations.indexOf("composing:null")
        val delIdx = sink.operations.indexOf("delTrailing:^")
        assertTrue("Expected composing clear before delTrailing, got ${sink.operations}", clearIdx in 0 until delIdx)

        // Pressing Space during composing commits Chinese primary candidate normally and clears overlay
        typeText(controller, "a^")
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('n')))
        advanceUntilIdle()
        controller.dispatchKeyAction(KeyAction.Space)
        advanceUntilIdle()
        assertEquals("a¹aⁿa^你", sink.currentText())
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())

        // Backspacing composing 'n' back to empty restores ^ quick presets
        typeText(controller, "a^")
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('n')))
        advanceUntilIdle()
        controller.dispatchKeyAction(KeyAction.Backspace)
        advanceUntilIdle()
        assertEquals(MathScriptCatalog.QUICK_SUPERSCRIPTS, controller.uiState.value.snapshot.candidates.map { it.text })

        // Long Pinyin after _ (>3 chars) clears overlay
        typeText(controller, "_")
        assertEquals(MathScriptCatalog.QUICK_SUBSCRIPTS, controller.uiState.value.snapshot.candidates.map { it.text })
        for (ch in "nihao") {
            controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar(ch)))
        }
        advanceUntilIdle()
        assertFalse(controller.uiState.value.snapshot.candidates.any { it.text.any { c -> c in "₀₁₂₃₄₅₆₇₈₉ₙᵢ" } })

        // Empty base candidates (e.g. bare 'i' in Pinyin): a_i injects ᵢ at index 0 in both views
        controller.dispatchKeyAction(KeyAction.ClearPreedit)
        advanceUntilIdle()
        typeText(controller, "a_")
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('i')))
        advanceUntilIdle()
        assertEquals(listOf("ᵢ"), controller.uiState.value.snapshot.candidates.map { it.text })
        assertEquals(listOf("ᵢ"), controller.uiState.value.windowCandidates.map { it.text })
        controller.selectWindowCandidate(0)
        advanceUntilIdle()
        assertTrue(sink.currentText().endsWith("aᵢ"))

        // Selecting a Chinese candidate past index 1 remaps back to engine index (2 -> "年") and clears overlay
        val beforeRemap = sink.currentText()
        typeText(controller, "a^")
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('n')))
        advanceUntilIdle()
        assertEquals(
            listOf("你", "ⁿ", "年", "那"),
            controller.uiState.value.windowCandidates.map { it.text }
        )
        controller.selectWindowCandidate(2)
        advanceUntilIdle()
        assertEquals("${beforeRemap}a^年", sink.currentText())
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())

        controller.close()
    }

    @Test
    fun suppressedInRestrictedFieldsAndRespectsSymbolPanelLock() = runTest {
        val (controller, sink) = createController(initialPrefs = KeyboardPrefs(language = Language.ENGLISH))

        for (restricted in listOf(FieldKind.PASSWORD, FieldKind.TERMINAL, FieldKind.URI, FieldKind.EMAIL)) {
            controller.updateEditorContext(
                EditorContext(fieldKind = restricted, isPassword = restricted == FieldKind.PASSWORD),
                restarting = false
            )
            controller.updateConstraints(InputConstraints(kind = restricted), restarting = false)
            advanceUntilIdle()
            typeText(controller, "a^n")
            assertTrue(
                "Expected no math script candidates in $restricted",
                controller.uiState.value.snapshot.candidates.isEmpty()
            )
        }

        // Back to TEXT: unlocked symbol panel commit closes to PRIMARY and arms quick presets
        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.TEXT), restarting = false)
        controller.updateConstraints(InputConstraints(kind = FieldKind.TEXT), restarting = false)
        controller.openPanel(KeyboardPanel.SYMBOL)
        advanceUntilIdle()
        controller.dispatchKeyAction(KeyAction.CommitPanelSymbol("^", keepOpen = false))
        advanceUntilIdle()
        assertEquals(KeyboardPanel.PRIMARY, controller.uiState.value.derived.panel)
        assertEquals(MathScriptCatalog.QUICK_SUPERSCRIPTS, controller.uiState.value.snapshot.candidates.map { it.text })
        controller.selectCandidate(2)
        advanceUntilIdle()
        assertTrue(sink.currentText().endsWith("ⁿ"))

        // Locked symbol panel stays open and does not arm quick presets
        controller.openPanel(KeyboardPanel.SYMBOL)
        controller.dispatchKeyAction(KeyAction.TogglePanelLock)
        advanceUntilIdle()
        controller.dispatchKeyAction(KeyAction.CommitPanelSymbol("^", keepOpen = false))
        advanceUntilIdle()
        assertEquals(KeyboardPanel.SYMBOL, controller.uiState.value.derived.panel)
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())

        controller.close()
    }
}
