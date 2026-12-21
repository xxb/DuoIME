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
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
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

    @Test
    fun terminalNonAsciiReplacementDefersCommitAfterDeleteWhileAsciiStaysImmediate() = runTest {
        val events = mutableListOf<Pair<String, Long>>()
        val buffer = StringBuilder()
        val sink = object : InputSink {
            override val capabilities: SinkCapabilities = SinkCapabilities.TERMINAL

            override fun setComposing(text: CharSequence?) = Unit

            override fun commitText(text: CharSequence) {
                events += "commit:$text" to testScheduler.currentTime
                buffer.append(text)
            }

            override fun commitTextConfirmed(text: CharSequence): Boolean {
                events += "commitConfirmed:$text" to testScheduler.currentTime
                buffer.append(text)
                return true
            }

            override fun deleteBackward(count: Int) {
                events += "delete:$count" to testScheduler.currentTime
                val toDelete = minOf(count, buffer.length)
                if (toDelete > 0) buffer.delete(buffer.length - toDelete, buffer.length)
            }

            override fun replaceBackwardAndCommit(deleteCount: Int, replacement: CharSequence): Boolean {
                events += "replaceBackward:$deleteCount:$replacement" to testScheduler.currentTime
                val toDelete = minOf(deleteCount, buffer.length)
                if (toDelete > 0) buffer.delete(buffer.length - toDelete, buffer.length)
                if (replacement.isNotEmpty()) buffer.append(replacement)
                return true
            }

            override fun sendKey(keyCode: Int, metaState: Int) = Unit

            override fun performEditorAction(action: Int) = Unit
        }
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
        controller.attachSink(sink)
        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.TERMINAL), restarting = false)
        runCurrent()

        // a1 -> a₁: clears strip and deletes "1" at t0, commits "₁" only after base delay
        typeText(controller, "a1")
        events.clear()
        val t0 = testScheduler.currentTime
        controller.selectWindowCandidate(0)
        runCurrent()
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())
        assertEquals(listOf("delete:1" to t0), events)
        assertEquals("a", buffer.toString())

        advanceTimeBy(TERMINAL_NON_ASCII_BASE_DELAY_MS - 1)
        runCurrent()
        assertEquals("a", buffer.toString())

        advanceTimeBy(1)
        runCurrent()
        assertEquals(
            listOf("delete:1" to t0, "commitConfirmed:₁" to (t0 + TERMINAL_NON_ASCII_BASE_DELAY_MS)),
            events
        )
        assertEquals("a₁", buffer.toString())
        assertTrue(events.none { it.first.startsWith("replaceBackward:") })

        // a^n -> aⁿ: deleteCount=2 delays by resolveTerminalNonAsciiCommitDelayMs(2) (60ms)
        typeText(controller, "a^n")
        events.clear()
        val t1 = testScheduler.currentTime
        controller.selectWindowCandidate(0)
        runCurrent()
        assertEquals(listOf("delete:2" to t1), events)
        assertEquals("a₁a", buffer.toString())
        val twoDeleteDelay = resolveTerminalNonAsciiCommitDelayMs(2)
        assertEquals(60L, twoDeleteDelay)
        advanceTimeBy(twoDeleteDelay)
        runCurrent()
        assertEquals(listOf("delete:2" to t1, "commitConfirmed:ⁿ" to (t1 + twoDeleteDelay)), events)
        assertEquals("a₁aⁿ", buffer.toString())

        // ASCII terminal replacement ("iph" -> "iPhone") stays synchronous with 0ms delay
        typeText(controller, "iph")
        events.clear()
        val t2 = testScheduler.currentTime
        val iphoneIdx = controller.uiState.value.snapshot.candidates.indexOfFirst { it.text == "iPhone" }
        assertTrue("Expected 'iPhone' suggestion for 'iph'", iphoneIdx >= 0)
        controller.selectWindowCandidate(iphoneIdx)
        runCurrent()
        assertEquals(listOf("replaceBackward:3:iPhone" to t2), events)
        assertTrue(buffer.toString().endsWith("iPhone"))

        // Detaching sink mid-delay prevents committing stale replacement to a detached sink
        typeText(controller, "a1")
        events.clear()
        val beforeDetach = buffer.toString()
        controller.selectWindowCandidate(0)
        runCurrent()
        assertEquals(beforeDetach.dropLast(1), buffer.toString())
        controller.detachSink(sink)
        advanceUntilIdle()
        assertEquals(beforeDetach.dropLast(1), buffer.toString())
        assertTrue(events.none { it.first.startsWith("commitConfirmed:") })

        controller.close()
    }

    @Test
    fun terminalDeferredReplacementAbortsOnEditorSwitchOrResetWithReusedSink() = runTest {
        val editorABuffer = StringBuilder()
        val editorBBuffer = StringBuilder()
        var activeBuffer = editorABuffer
        var rejectConfirm = false
        val reusedSink = object : InputSink {
            override val capabilities: SinkCapabilities = SinkCapabilities.TERMINAL

            override fun setComposing(text: CharSequence?) = Unit

            override fun commitText(text: CharSequence) {
                activeBuffer.append(text)
            }

            override fun commitTextConfirmed(text: CharSequence): Boolean {
                if (rejectConfirm) return false
                activeBuffer.append(text)
                return true
            }

            override fun deleteBackward(count: Int) {
                val toDelete = minOf(count, activeBuffer.length)
                if (toDelete > 0) activeBuffer.delete(activeBuffer.length - toDelete, activeBuffer.length)
            }

            override fun sendKey(keyCode: Int, metaState: Int) = Unit

            override fun performEditorAction(action: Int) = Unit
        }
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
        controller.attachSink(reusedSink)
        controller.updateEditorContext(
            EditorContext(fieldKind = FieldKind.TERMINAL, packageName = "dev.shelldeck.app"),
            restarting = false
        )
        runCurrent()

        // Editor A: tap a₁, then switch active connection & editor context mid-delay without detaching sink
        typeText(controller, "a1")
        controller.selectWindowCandidate(0)
        runCurrent()
        assertEquals("a", editorABuffer.toString())
        activeBuffer = editorBBuffer
        controller.updateEditorContext(
            EditorContext(fieldKind = FieldKind.TERMINAL, packageName = "dev.other.term"),
            restarting = false
        )
        advanceUntilIdle()
        assertEquals("", editorBBuffer.toString())

        // Editor B: tap a₁, then call reset() mid-delay -> replacement must not commit into Editor B
        typeText(controller, "a1")
        controller.selectWindowCandidate(0)
        runCurrent()
        assertEquals("a", editorBBuffer.toString())
        controller.reset()
        advanceUntilIdle()
        assertEquals("a", editorBBuffer.toString())

        // Multi-backspace selection echoes (onExternalSelectionChanged) do not abort deferred a^n -> aⁿ
        editorBBuffer.clear()
        typeText(controller, "a^n")
        controller.selectWindowCandidate(0)
        runCurrent()
        assertEquals("a", editorBBuffer.toString())
        controller.onExternalSelectionChanged()
        advanceUntilIdle()
        assertEquals("aⁿ", editorBBuffer.toString())

        // Rejected commitTextConfirmed after deferred delete returns cleanly without throwing
        editorBBuffer.clear()
        typeText(controller, "a1")
        rejectConfirm = true
        controller.selectWindowCandidate(0)
        runCurrent()
        assertEquals("a", editorBBuffer.toString())
        advanceUntilIdle()
        assertEquals("a", editorBBuffer.toString())

        controller.close()
    }

    @Test
    fun sequenceTermSuggestionsWorkForAnBnSnTnInTextAndTerminalAndRespectSuppression() = runTest {
        val (textController, textSink) = createController(initialPrefs = KeyboardPrefs(language = Language.ENGLISH))

        // "an" keeps #1 English completion ("and") followed by aₙ, aⁿ within 6 items
        typeText(textController, "an")
        val anCandidates = textController.uiState.value.snapshot.candidates.map { it.text }
        assertEquals("and", anCandidates[0])
        assertEquals("aₙ", anCandidates[1])
        assertEquals("aⁿ", anCandidates[2])
        assertTrue(anCandidates.size <= 6)
        textController.selectCandidate(1)
        advanceUntilIdle()
        assertEquals("aₙ", textSink.currentText())

        typeText(textController, "an")
        textController.selectCandidate(2)
        advanceUntilIdle()
        assertEquals("aₙaⁿ", textSink.currentText())

        // "bn" -> [bₙ, bⁿ]
        typeText(textController, "bn")
        assertEquals(listOf("bₙ", "bⁿ"), textController.uiState.value.snapshot.candidates.map { it.text })
        textController.selectCandidate(0)
        advanceUntilIdle()
        typeText(textController, "bn")
        textController.selectCandidate(1)
        advanceUntilIdle()
        assertEquals("aₙaⁿbₙbⁿ", textSink.currentText())

        // "Sn" -> Sₙ at index 0; "sn" -> Sₙ after index 0 (replaces full "sn")
        typeText(textController, "Sn")
        assertEquals("Sₙ", textController.uiState.value.snapshot.candidates.first().text)
        textController.selectCandidate(0)
        advanceUntilIdle()
        typeText(textController, "sn")
        val snCandidates = textController.uiState.value.snapshot.candidates.map { it.text }
        val snIdx = snCandidates.indexOf("Sₙ")
        assertTrue("Expected 'Sₙ' after index 0 in $snCandidates", snIdx > 0)
        textController.selectCandidate(snIdx)
        advanceUntilIdle()

        // "Tn" / "tn" -> [Tₙ]
        typeText(textController, "Tn")
        assertEquals(listOf("Tₙ"), textController.uiState.value.snapshot.candidates.map { it.text })
        textController.selectCandidate(0)
        advanceUntilIdle()
        typeText(textController, "tn")
        assertEquals(listOf("Tₙ"), textController.uiState.value.snapshot.candidates.map { it.text })
        textController.selectCandidate(0)
        advanceUntilIdle()
        assertEquals("aₙaⁿbₙbⁿSₙSₙTₙTₙ", textSink.currentText())

        // Negative guards: non-matching casings and longer words never emit sequence scripts
        for (token in listOf("An", "AN", "BN", "SN", "TN", "and")) {
            textController.dispatchKeyAction(KeyAction.Space)
            typeText(textController, token)
            val cands = textController.uiState.value.snapshot.candidates.map { it.text }
            assertTrue(
                "Expected no sequence script for '$token', got $cands",
                cands.none { it.contains('ₙ') || it.contains('ⁿ') }
            )
        }
        assertSequenceTermsSuppressed(textController)
        textController.close()

        // Terminal field with DuoIME extension supports an, bn, Sn, Tn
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
        advanceUntilIdle()
        for ((typed, label) in listOf("an" to "aₙ", "bn" to "bₙ", "Sn" to "Sₙ", "Tn" to "Tₙ")) {
            typeText(termController, typed)
            val idx = termController.uiState.value.snapshot.candidates.indexOfFirst { it.text == label }
            assertTrue("Expected '$label' for '$typed' in terminal", idx >= 0)
            termController.selectWindowCandidate(idx)
            advanceUntilIdle()
        }
        assertEquals("aₙbₙSₙTₙ", termSink.currentText())
        termController.close()

        // Chinese T9 and 26-key stay strictly pass-through
        for (scheme in listOf(ChineseScheme.PINYIN_T9, ChineseScheme.PINYIN_26)) {
            val (cnController, _) = createController(
                initialPrefs = KeyboardPrefs(language = Language.CHINESE, chineseScheme = scheme),
                engineFactory = { LiteInputEngine.createDefault() }
            )
            for (token in listOf("an", "bn", "Sn", "Tn")) {
                typeText(cnController, token)
                assertTrue(cnController.uiState.value.snapshot.candidates.isEmpty())
            }
            cnController.close()
        }
    }

    private fun TestScope.assertSequenceTermsSuppressed(controller: KeyboardController) {
        controller.updateEditorContext(
            EditorContext(fieldKind = FieldKind.PASSWORD, isPassword = true),
            restarting = false
        )
        advanceUntilIdle()
        for (token in listOf("an", "bn", "Sn", "Tn")) {
            typeText(controller, token)
            assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())
        }
        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.TEXT), restarting = false)
        controller.dispatchKeyAction(KeyAction.ToggleIncognito)
        advanceUntilIdle()
        for (token in listOf("an", "bn", "Sn", "Tn")) {
            typeText(controller, token)
            assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())
        }
    }
}
