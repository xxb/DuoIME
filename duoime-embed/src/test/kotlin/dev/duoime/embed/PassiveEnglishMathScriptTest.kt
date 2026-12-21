// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.InputEngine
import dev.duoime.core.engine.InputSink
import dev.duoime.core.engine.PassThroughEngine
import dev.duoime.core.engine.TrailingDeleteResult
import dev.duoime.core.layout.MathScriptCatalog
import dev.duoime.core.model.CandidatePaging
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.InputConstraints
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.core.model.Language
import dev.duoime.core.model.SinkCapabilities
import dev.duoime.core.protocol.ExtensionConfig
import dev.duoime.engine.lite.LiteInputEngine
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PassiveEnglishMathScriptTest {

    private class BufferSink(
        override val capabilities: SinkCapabilities = SinkCapabilities.STANDARD_IME,
        private val trailingDeleteSupported: Boolean = true
    ) : InputSink {
        val text = StringBuilder()

        override fun setComposing(text: CharSequence?) = Unit

        override fun commitText(text: CharSequence) {
            this.text.append(text)
        }

        override fun deleteBackward(count: Int) {
            val toDelete = minOf(count, text.length)
            if (toDelete > 0) text.delete(text.length - toDelete, text.length)
        }

        override fun replaceBackwardAndCommit(deleteCount: Int, replacement: CharSequence): Boolean {
            deleteBackward(deleteCount)
            if (replacement.isNotEmpty()) commitText(replacement)
            return true
        }

        override fun deleteTrailingText(expectedText: String): TrailingDeleteResult {
            if (!trailingDeleteSupported) return TrailingDeleteResult.UNSUPPORTED
            val current = text.toString()
            if (!current.endsWith(expectedText)) return TrailingDeleteResult.ABORTED
            text.delete(text.length - expectedText.length, text.length)
            return TrailingDeleteResult.DELETED
        }

        override fun sendKey(keyCode: Int, metaState: Int) = Unit

        override fun performEditorAction(action: Int) = Unit

        fun currentText(): String = text.toString()
    }

    private fun TestScope.createController(
        initialPrefs: KeyboardPrefs = KeyboardPrefs(language = Language.ENGLISH),
        sinkCapabilities: SinkCapabilities = SinkCapabilities.STANDARD_IME,
        trailingDeleteSupported: Boolean = true,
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
        val sink = BufferSink(
            capabilities = sinkCapabilities,
            trailingDeleteSupported = trailingDeleteSupported
        )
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
    fun shorthandAndPowerPrioritySuggestionsWorkInTextAndTerminalAndUnsupportedFallback() = runTest {
        val (textController, textSink) = createController(
            initialPrefs = KeyboardPrefs(language = Language.ENGLISH),
            trailingDeleteSupported = false
        )
        textController.updateConstraints(
            InputConstraints(kind = FieldKind.TEXT, candidatePagingOverride = CandidatePaging.SCROLL),
            restarting = false
        )
        advanceUntilIdle()

        // a1 -> [a₁, a¹] (replaces only "1" even when deleteTrailingText returns UNSUPPORTED)
        typeText(textController, "a1")
        assertEquals(listOf("a₁", "a¹"), textController.uiState.value.snapshot.candidates.map { it.text })
        assertFalse(textController.uiState.value.isSelectionActive)
        textController.selectWindowCandidate(0)
        advanceUntilIdle()
        assertEquals("a₁", textSink.currentText())

        // a2, a3, a10, H2, CO2
        typeText(textController, "a2")
        assertEquals(listOf("a₂", "a²"), textController.uiState.value.snapshot.candidates.map { it.text })
        textController.selectWindowCandidate(0)
        advanceUntilIdle()
        typeText(textController, "a3")
        assertEquals(listOf("a₃", "a³"), textController.uiState.value.snapshot.candidates.map { it.text })
        textController.selectWindowCandidate(0)
        advanceUntilIdle()
        typeText(textController, "a10")
        assertEquals(listOf("a₁₀", "a¹⁰"), textController.uiState.value.snapshot.candidates.map { it.text })
        textController.selectWindowCandidate(0)
        advanceUntilIdle()
        typeText(textController, "H2")
        assertEquals(listOf("H₂", "H²"), textController.uiState.value.snapshot.candidates.map { it.text })
        textController.selectWindowCandidate(0)
        advanceUntilIdle()
        typeText(textController, "CO2")
        assertEquals(listOf("CO₂", "CO²"), textController.uiState.value.snapshot.candidates.map { it.text })
        textController.selectWindowCandidate(0)
        advanceUntilIdle()
        assertEquals("a₁a₂a₃a₁₀H₂CO₂", textSink.currentText())

        // Power/unit priority: x2 -> [x², x₂], m2 -> [m², m₂], cm3 -> [cm³, cm₃] (PAGED mode)
        textController.updateConstraints(
            InputConstraints(kind = FieldKind.TEXT, candidatePagingOverride = CandidatePaging.PAGED),
            restarting = false
        )
        advanceUntilIdle()
        typeText(textController, "x2")
        assertEquals(listOf("x²", "x₂"), textController.uiState.value.snapshot.candidates.map { it.text })
        textController.selectCandidate(0)
        advanceUntilIdle()
        typeText(textController, "m2")
        assertEquals(listOf("m²", "m₂"), textController.uiState.value.snapshot.candidates.map { it.text })
        textController.selectCandidate(0)
        advanceUntilIdle()
        typeText(textController, "cm3")
        assertEquals(listOf("cm³", "cm₃"), textController.uiState.value.snapshot.candidates.map { it.text })
        textController.selectCandidate(0)
        advanceUntilIdle()
        assertEquals("a₁a₂a₃a₁₀H₂CO₂x²m²cm³", textSink.currentText())
        textController.close()

        // Non-composing terminal (e.g. ShellDeck): shorthand a1 and explicit a^n work cleanly
        val (termController, termSink) = createController(
            initialPrefs = KeyboardPrefs(language = Language.ENGLISH),
            sinkCapabilities = SinkCapabilities.TERMINAL
        )
        termController.updateEditorContext(
            EditorContext(
                fieldKind = FieldKind.TERMINAL,
                inputType = EmbedEditorInfoMapper.TYPE_CLASS_TEXT or
                    EmbedEditorInfoMapper.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
                extension = ExtensionConfig(fieldKind = FieldKind.TERMINAL)
            ),
            restarting = false
        )
        termController.updateConstraints(InputConstraints(kind = FieldKind.TERMINAL), restarting = false)
        advanceUntilIdle()

        typeText(termController, "a1")
        assertEquals(listOf("a₁", "a¹"), termController.uiState.value.snapshot.candidates.map { it.text })
        termController.selectWindowCandidate(0)
        advanceUntilIdle()
        assertEquals("a₁", termSink.currentText())

        typeText(termController, "a^n")
        assertEquals(listOf("aⁿ"), termController.uiState.value.snapshot.candidates.map { it.text })
        termController.selectWindowCandidate(0)
        advanceUntilIdle()
        assertEquals("a₁aⁿ", termSink.currentText())
        termController.close()
    }

    @Test
    fun explicitScriptExpressionsQuickPresetsAndNoStaleEnglishCompletionsWorkCleanly() = runTest {
        val (controller, sink) = createController(initialPrefs = KeyboardPrefs(language = Language.ENGLISH))

        // a^n, a^(n+1), 2^10, 10^-3, a_n+1, (a+b)^2
        typeText(controller, "a^n")
        assertEquals(listOf("aⁿ"), controller.uiState.value.snapshot.candidates.map { it.text })
        controller.selectCandidate(0)
        advanceUntilIdle()

        typeText(controller, "a^(n+1)")
        assertEquals(listOf("a⁽ⁿ⁺¹⁾"), controller.uiState.value.snapshot.candidates.map { it.text })
        controller.selectCandidate(0)
        advanceUntilIdle()

        typeText(controller, "2^10")
        assertEquals(listOf("2¹⁰"), controller.uiState.value.snapshot.candidates.map { it.text })
        controller.selectCandidate(0)
        advanceUntilIdle()

        typeText(controller, "10^-3")
        assertEquals(listOf("10⁻³"), controller.uiState.value.snapshot.candidates.map { it.text })
        controller.selectCandidate(0)
        advanceUntilIdle()

        typeText(controller, "a_n+1")
        assertEquals(listOf("aₙ₊₁"), controller.uiState.value.snapshot.candidates.map { it.text })
        controller.selectCandidate(0)
        advanceUntilIdle()

        typeText(controller, "(a+b)^2")
        assertEquals(listOf("²"), controller.uiState.value.snapshot.candidates.map { it.text })
        controller.selectCandidate(0)
        advanceUntilIdle()
        assertEquals("aⁿa⁽ⁿ⁺¹⁾2¹⁰10⁻³aₙ₊₁(a+b)²", sink.currentText())

        // Quick presets keep base prefix
        typeText(controller, "a^")
        assertEquals(
            MathScriptCatalog.QUICK_SUPERSCRIPTS.map { "a$it" },
            controller.uiState.value.snapshot.candidates.map { it.text }
        )
        controller.selectCandidate(2)
        advanceUntilIdle()
        typeText(controller, "a_")
        assertEquals(
            MathScriptCatalog.QUICK_SUBSCRIPTS.map { "a$it" },
            controller.uiState.value.snapshot.candidates.map { it.text }
        )
        controller.selectCandidate(0)
        advanceUntilIdle()
        assertTrue(sink.currentText().endsWith("aⁿa₁"))

        // Replacing ^(in clears tracking so no stale English "information" completion follows
        val beforeParen = sink.currentText()
        typeText(controller, "^(in")
        assertEquals(listOf("⁽ⁱⁿ"), controller.uiState.value.snapshot.candidates.map { it.text })
        controller.selectCandidate(0)
        advanceUntilIdle()
        assertEquals("$beforeParen⁽ⁱⁿ", sink.currentText())
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())

        controller.close()
    }

    @Test
    fun noiseGuardsDelimitersBackspaceAndPassiveEligibilityParityHold() = runTest {
        val (controller, sink) = createController(initialPrefs = KeyboardPrefs(language = Language.ENGLISH))

        // Noise guards produce zero suggestions
        for (token in listOf("foo_bar", "user_name", "python3", "2026", "a1b", "a_b", "a^q", "^^", "___")) {
            controller.dispatchKeyAction(KeyAction.Space)
            typeText(controller, token)
            assertTrue(
                "Expected no suggestions for '$token', got ${controller.uiState.value.snapshot.candidates}",
                controller.uiState.value.snapshot.candidates.isEmpty()
            )
        }

        // Delimiters pass straight through without auto-replacing
        val beforeDelim = sink.currentText()
        typeText(controller, "a1 ")
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())
        typeText(controller, "a1,")
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())
        typeText(controller, "a^n ")
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())
        assertEquals("${beforeDelim}a1 a1,a^n ", sink.currentText())

        // Backspace shrinks a12 -> a1 -> a and a^12 -> a^1 -> a^ -> a
        typeText(controller, "a12")
        assertEquals(listOf("a₁₂", "a¹²"), controller.uiState.value.snapshot.candidates.map { it.text })
        controller.dispatchKeyAction(KeyAction.Backspace)
        advanceUntilIdle()
        assertEquals(listOf("a₁", "a¹"), controller.uiState.value.snapshot.candidates.map { it.text })
        controller.dispatchKeyAction(KeyAction.Backspace)
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())

        controller.dispatchKeyAction(KeyAction.Space)
        typeText(controller, "a^12")
        assertEquals(listOf("a¹²"), controller.uiState.value.snapshot.candidates.map { it.text })
        controller.dispatchKeyAction(KeyAction.Backspace)
        advanceUntilIdle()
        assertEquals(listOf("a¹"), controller.uiState.value.snapshot.candidates.map { it.text })
        controller.dispatchKeyAction(KeyAction.Backspace)
        advanceUntilIdle()
        assertEquals(
            MathScriptCatalog.QUICK_SUPERSCRIPTS.map { "a$it" },
            controller.uiState.value.snapshot.candidates.map { it.text }
        )
        controller.dispatchKeyAction(KeyAction.Backspace)
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())

        // Suppressed in PASSWORD, incognito, noLearning, and no-suggestions fields
        controller.updateEditorContext(
            EditorContext(fieldKind = FieldKind.PASSWORD, isPassword = true),
            restarting = false
        )
        advanceUntilIdle()
        typeText(controller, "a1")
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())

        controller.updateEditorContext(
            EditorContext(
                fieldKind = FieldKind.TEXT,
                inputType = EmbedEditorInfoMapper.TYPE_CLASS_TEXT or
                    EmbedEditorInfoMapper.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            ),
            restarting = false
        )
        advanceUntilIdle()
        typeText(controller, "a1")
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())

        controller.updateEditorContext(
            EditorContext(fieldKind = FieldKind.TEXT, incognito = true),
            restarting = false
        )
        advanceUntilIdle()
        typeText(controller, "a1")
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())

        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.TEXT), restarting = false)
        controller.dispatchKeyAction(KeyAction.ToggleIncognito)
        advanceUntilIdle()
        typeText(controller, "a1")
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())
        controller.close()

        // Chinese T9 stays strictly pass-through (no special-casing), while one-shot English supports a1
        val (t9Controller, t9Sink) = createController(
            initialPrefs = KeyboardPrefs(language = Language.CHINESE, chineseScheme = ChineseScheme.PINYIN_T9),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        typeText(t9Controller, "a1")
        assertTrue(t9Controller.uiState.value.snapshot.candidates.isEmpty())
        t9Controller.dispatchKeyAction(KeyAction.EnterOneShotEnglish)
        advanceUntilIdle()
        typeText(t9Controller, "a1")
        assertEquals(listOf("a₁", "a¹"), t9Controller.uiState.value.snapshot.candidates.map { it.text })
        t9Controller.selectWindowCandidate(0)
        advanceUntilIdle()
        assertEquals("a1a₁", t9Sink.currentText())
        t9Controller.close()

        // Chinese 26-key stays strictly pass-through (no special-casing)
        val (cn26Controller, _) = createController(
            initialPrefs = KeyboardPrefs(language = Language.CHINESE, chineseScheme = ChineseScheme.PINYIN_26),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        typeText(cn26Controller, "a1")
        assertTrue(cn26Controller.uiState.value.snapshot.candidates.isEmpty())
        cn26Controller.close()
    }
}
