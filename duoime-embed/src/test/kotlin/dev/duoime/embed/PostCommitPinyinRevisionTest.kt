// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.CursorTextWindow
import dev.duoime.core.engine.EditorSurroundingText
import dev.duoime.core.engine.InputSink
import dev.duoime.core.engine.TrailingDeleteResult
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.core.model.Language
import dev.duoime.core.model.SinkCapabilities
import dev.duoime.engine.lite.LiteInputEngine
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PostCommitPinyinRevisionTest {

    private class MutableDocumentSink(
        override val capabilities: SinkCapabilities = SinkCapabilities.STANDARD_IME
    ) : InputSink {
        val doc = StringBuilder()
        var selStart: Int = 0
        var selEnd: Int = 0
        var abortTrailingDelete: Boolean = false
        var backspaces: Int = 0

        override fun commitText(text: CharSequence) {
            val lo = minOf(selStart, selEnd).coerceIn(0, doc.length)
            val hi = maxOf(selStart, selEnd).coerceIn(0, doc.length)
            doc.replace(lo, hi, text.toString())
            selStart = lo + text.length
            selEnd = selStart
        }

        override fun setComposing(text: CharSequence?) = Unit

        override fun deleteBackward(count: Int) {
            backspaces += count
            repeat(count) {
                val lo = minOf(selStart, selEnd).coerceIn(0, doc.length)
                val hi = maxOf(selStart, selEnd).coerceIn(0, doc.length)
                if (lo != hi) {
                    doc.delete(lo, hi)
                    selStart = lo
                    selEnd = lo
                } else if (lo > 0) {
                    doc.deleteCharAt(lo - 1)
                    selStart = lo - 1
                    selEnd = selStart
                }
            }
        }

        override fun deleteTrailingText(expectedText: String): TrailingDeleteResult {
            if (abortTrailingDelete) return TrailingDeleteResult.ABORTED
            if (selStart != selEnd || selStart < expectedText.length) return TrailingDeleteResult.ABORTED
            val actual = doc.substring(selStart - expectedText.length, selStart)
            if (actual != expectedText) return TrailingDeleteResult.ABORTED
            doc.delete(selStart - expectedText.length, selStart)
            selStart -= expectedText.length
            selEnd = selStart
            return TrailingDeleteResult.DELETED
        }

        override fun readSurroundingText(maxAround: Int): EditorSurroundingText? {
            if (!capabilities.composing) return null
            val win = CursorTextWindow(doc.toString(), 0, selStart, selEnd)
            return extractSurroundingTextFromWindow(win, maxAround)
        }

        override fun replaceSelectedText(expectedSelected: String, replacement: String): Boolean {
            if (!capabilities.composing) return false
            val lo = minOf(selStart, selEnd).coerceIn(0, doc.length)
            val hi = maxOf(selStart, selEnd).coerceIn(0, doc.length)
            if (doc.substring(lo, hi) != expectedSelected) return false
            commitText(replacement)
            return true
        }

        override fun sendKey(keyCode: Int, metaState: Int) = Unit

        override fun performEditorAction(action: Int) = Unit
    }

    private fun typeAsciiEngineKeys(controller: KeyboardController, text: String) {
        for (ch in text) {
            controller.dispatchKeyAction(KeyAction.Engine(ch.code))
        }
    }

    @Test
    fun immediateBackspaceUndoesCommittedChineseBackToPinyinAndDoesNotLoop() = runTest {
        val sink = MutableDocumentSink(SinkCapabilities.STANDARD_IME)
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = StandardTestDispatcher(testScheduler),
                sinkDispatcher = StandardTestDispatcher(testScheduler),
                initialPrefs = KeyboardPrefs(language = Language.CHINESE, chineseScheme = ChineseScheme.PINYIN_26)
            ),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        controller.attachSink(sink)
        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.TEXT))
        runCurrent()

        typeAsciiEngineKeys(controller, "quanli")
        runCurrent()
        assertTrue(controller.uiState.value.snapshot.isComposing)
        val firstCand = controller.uiState.value.snapshot.candidates.first().text
        controller.selectCandidate(0)
        runCurrent()
        assertFalse(controller.uiState.value.snapshot.isComposing)
        assertEquals(firstCand, sink.doc.toString())

        // Immediate Backspace reverts committed Chinese and restores Pinyin composition
        controller.dispatchKeyAction(KeyAction.Backspace)
        runCurrent()
        assertEquals("", sink.doc.toString())
        assertTrue("Expected composition restored after undo", controller.uiState.value.snapshot.isComposing)
        assertTrue(controller.uiState.value.snapshot.candidates.size >= 2)

        // Pick the alternate candidate -> commits alternate cleanly
        val secondCand = controller.uiState.value.snapshot.candidates[1].text
        controller.selectCandidate(1)
        runCurrent()
        assertEquals(secondCand, sink.doc.toString())

        // Undo again, then press a SECOND Backspace -> deletes pinyin letter normally without looping
        controller.dispatchKeyAction(KeyAction.Backspace)
        runCurrent()
        assertTrue(controller.uiState.value.snapshot.isComposing)
        val preeditAfterFirstUndo = controller.uiState.value.snapshot.preedit
        controller.dispatchKeyAction(KeyAction.Backspace)
        runCurrent()
        assertTrue(controller.uiState.value.snapshot.isComposing)
        assertTrue(controller.uiState.value.snapshot.preedit.length < preeditAfterFirstUndo.length)

        controller.close()
    }

    @Test
    fun undoCommitAbortsSafelyOnMismatchAndClearsOnInterveningInputOrTerminalEnter() = runTest {
        val sink = MutableDocumentSink(SinkCapabilities.STANDARD_IME)
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = StandardTestDispatcher(testScheduler),
                sinkDispatcher = StandardTestDispatcher(testScheduler),
                initialPrefs = KeyboardPrefs(language = Language.CHINESE, chineseScheme = ChineseScheme.PINYIN_26)
            ),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        controller.attachSink(sink)
        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.TEXT))
        runCurrent()

        // Commit Chinese, then simulate editor mismatch -> falls back to normal single-char delete
        typeAsciiEngineKeys(controller, "nihao")
        runCurrent()
        controller.selectCandidate(0)
        runCurrent()
        assertEquals("你好", sink.doc.toString())
        sink.abortTrailingDelete = true
        controller.dispatchKeyAction(KeyAction.Backspace)
        runCurrent()
        assertFalse(controller.uiState.value.snapshot.isComposing)
        assertEquals("你", sink.doc.toString())
        sink.abortTrailingDelete = false

        // Intervening punctuation clears pending undo -> Backspace deletes punctuation only
        sink.doc.clear()
        sink.selStart = 0
        sink.selEnd = 0
        typeAsciiEngineKeys(controller, "nihao")
        runCurrent()
        controller.selectCandidate(0)
        runCurrent()
        controller.dispatchKeyAction(KeyAction.Text("，"))
        runCurrent()
        controller.dispatchKeyAction(KeyAction.Backspace)
        runCurrent()
        assertFalse(controller.uiState.value.snapshot.isComposing)
        assertEquals("你好", sink.doc.toString())

        // Terminal field: immediate Backspace undoes commit via code-point backspaces, but Enter clears it
        val termSink = MutableDocumentSink(SinkCapabilities.TERMINAL)
        controller.attachSink(termSink)
        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.TERMINAL))
        controller.setLanguage(Language.CHINESE)
        runCurrent()
        typeAsciiEngineKeys(controller, "nihao")
        runCurrent()
        controller.selectCandidate(0)
        runCurrent()
        assertEquals("你好", termSink.doc.toString())
        controller.dispatchKeyAction(KeyAction.Backspace)
        runCurrent()
        assertEquals("", termSink.doc.toString())
        assertEquals(2, termSink.backspaces)
        assertTrue(controller.uiState.value.snapshot.isComposing)

        // Commit again, press Enter -> clears pending undo so Backspace does not re-open pinyin
        controller.selectCandidate(0)
        runCurrent()
        controller.dispatchKeyAction(KeyAction.Enter)
        runCurrent()
        controller.dispatchKeyAction(KeyAction.Backspace)
        runCurrent()
        assertFalse(controller.uiState.value.snapshot.isComposing)

        controller.close()
    }

    @Test
    fun postCommitReconversionReplacesCommittedChineseOnCursorOrSelectionAndStaysDisabledInTerminal() = runTest {
        val sink = MutableDocumentSink(SinkCapabilities.STANDARD_IME)
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = StandardTestDispatcher(testScheduler),
                sinkDispatcher = StandardTestDispatcher(testScheduler),
                initialPrefs = KeyboardPrefs(language = Language.CHINESE, chineseScheme = ChineseScheme.PINYIN_26)
            ),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        controller.attachSink(sink)
        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.TEXT))
        runCurrent()

        // Collapsed cursor placed after committed "我行使权利" -> reconversion offers "权力" passively
        sink.doc.append("我行使权利")
        sink.selStart = 5
        sink.selEnd = 5
        controller.onExternalSelectionChanged()
        runCurrent()

        val snap = controller.uiState.value.snapshot
        assertFalse(snap.isComposing)
        assertEquals(-1, snap.highlightedIndex)
        assertFalse("Passive reconversion must not hijack gamepad/D-pad selection", controller.isSelectionActive.value)
        val targetIdx = snap.candidates.indexOfFirst { it.text == "权力" }
        assertTrue("Expected '权力' in reconversion candidates: ${snap.candidates.map { it.text }}", targetIdx >= 0)

        // Tapping "权力" replaces "权利" in place
        controller.selectCandidate(targetIdx)
        runCurrent()
        assertEquals("我行使权力", sink.doc.toString())
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())

        // Explicit selection of "权力" -> tapping "权利" replaces selection in place
        sink.selStart = 3
        sink.selEnd = 5
        controller.onExternalSelectionChanged()
        runCurrent()
        val revertIdx = controller.uiState.value.snapshot.candidates.indexOfFirst { it.text == "权利" }
        assertTrue(revertIdx >= 0)
        controller.selectCandidate(revertIdx)
        runCurrent()
        assertEquals("我行使权利", sink.doc.toString())

        // Typing any key clears reconversion cleanly without interfering
        sink.selStart = 5
        sink.selEnd = 5
        controller.onExternalSelectionChanged()
        runCurrent()
        assertTrue(controller.uiState.value.snapshot.candidates.isNotEmpty())
        controller.dispatchKeyAction(KeyAction.Space)
        runCurrent()
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())
        assertEquals("我行使权利 ", sink.doc.toString())

        // Disabled in incognito, password, and terminal fields
        sink.doc.clear()
        sink.doc.append("权利")
        sink.selStart = 2
        sink.selEnd = 2
        controller.setIncognito(true)
        runCurrent()
        controller.onExternalSelectionChanged()
        runCurrent()
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())

        controller.setIncognito(false)
        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.TERMINAL))
        runCurrent()
        controller.onExternalSelectionChanged()
        runCurrent()
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())

        controller.close()
    }

    @Test
    fun embedInputConnectionSinkReadsSurroundingTextAndReplacesVerifiedSelection() {
        val doc = StringBuilder("今天权利")
        var selStart = 2
        var selEnd = 4
        val bridge = object : EmbedConnectionBridge {
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
                doc.replace(selStart, selEnd, text.toString())
                selStart += text.length
                selEnd = selStart
                return true
            }

            override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean = true

            override fun finishComposingText(): Boolean = true

            override fun sendDownUpKeyEvent(keyCode: Int, metaState: Int): Boolean = true

            override fun performEditorAction(editorAction: Int): Boolean = true

            override fun performPrivateCommand(action: String, payload: String): Boolean = true

            override fun getCursorTextWindow(maxAround: Int): CursorTextWindow =
                CursorTextWindow(doc.toString(), 0, selStart, selEnd)

            override fun readSelectionSnapshot(): EmbedSelectionSnapshot = EmbedSelectionSnapshot(selStart, selEnd)
        }
        val sink = EmbedInputConnectionSink(connectionProvider = { bridge })
        val surrounding = sink.readSurroundingText(8)
        assertEquals(
            EditorSurroundingText(textBeforeCursor = "今天", selectedText = "权利", textAfterCursor = ""),
            surrounding
        )

        // Mismatched expectedSelected aborts safely
        assertFalse(sink.replaceSelectedText("其他", "权力"))
        assertEquals("今天权利", doc.toString())

        // Exact selection replaces cleanly
        assertTrue(sink.replaceSelectedText("权利", "权力"))
        assertEquals("今天权力", doc.toString())
    }

    @Test
    fun numericEngineKeyCommitRestoresCleanPinyinAndSyllableMutationInvalidatesUndo() = runTest {
        val sink = MutableDocumentSink(SinkCapabilities.STANDARD_IME)
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = StandardTestDispatcher(testScheduler),
                sinkDispatcher = StandardTestDispatcher(testScheduler),
                initialPrefs = KeyboardPrefs(language = Language.CHINESE, chineseScheme = ChineseScheme.PINYIN_26)
            ),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        controller.attachSink(sink)
        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.TEXT))
        runCurrent()

        // Selecting candidate 1 via Engine('1') commits "你好" without recording '1' in undo raw keys
        typeAsciiEngineKeys(controller, "nihao")
        runCurrent()
        controller.dispatchKeyAction(KeyAction.Engine('1'.code))
        runCurrent()
        assertEquals("你好", sink.doc.toString())
        assertFalse(controller.uiState.value.snapshot.isComposing)

        // Immediate Backspace restores "ni'hao" composition cleanly without losing text
        controller.dispatchKeyAction(KeyAction.Backspace)
        runCurrent()
        assertEquals("", sink.doc.toString())
        assertTrue(controller.uiState.value.snapshot.isComposing)
        assertTrue(controller.uiState.value.snapshot.candidates.any { it.text == "你好" })

        // T9 explicit separator ("分词" apostrophe) is preserved faithfully across undo replay
        controller.reset()
        controller.setChineseScheme(ChineseScheme.PINYIN_T9)
        runCurrent()
        sink.doc.clear()
        sink.selStart = 0
        sink.selEnd = 0
        typeAsciiEngineKeys(controller, "94'26")
        runCurrent()
        val preeditWithSep = controller.uiState.value.snapshot.preedit
        assertTrue("Expected T9 preedit with explicit separator", preeditWithSep.contains("'"))
        controller.selectCandidate(0)
        runCurrent()
        assertTrue(sink.doc.isNotEmpty())
        controller.dispatchKeyAction(KeyAction.Backspace)
        runCurrent()
        assertEquals("", sink.doc.toString())
        assertEquals(preeditWithSep, controller.uiState.value.snapshot.preedit)

        // T9 syllable lock mutation invalidates undo so mismatched digit sequences are never replayed
        controller.reset()
        runCurrent()
        typeAsciiEngineKeys(controller, "64426")
        runCurrent()
        assertTrue(controller.uiState.value.snapshot.syllables.isNotEmpty())
        controller.selectSyllable(0)
        runCurrent()
        controller.selectCandidate(0)
        runCurrent()
        val committed = sink.doc.toString()
        assertTrue(committed.isNotEmpty())
        controller.dispatchKeyAction(KeyAction.Backspace)
        runCurrent()
        assertFalse(
            "Syllable-mutated commit must not replay raw digits on Backspace",
            controller.uiState.value.snapshot.isComposing
        )
        assertEquals(committed.length - 1, sink.doc.length)

        controller.close()
    }

    @Test
    fun embeddedTextInputHostObservesIdleSelectionAndReleasesGuardAfterReconversionRefresh() = runTest {
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = StandardTestDispatcher(testScheduler),
                sinkDispatcher = StandardTestDispatcher(testScheduler),
                initialPrefs = KeyboardPrefs(language = Language.CHINESE, chineseScheme = ChineseScheme.PINYIN_26)
            ),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        val doc = StringBuilder("权利 水国")
        var selStart = 0
        var selEnd = 0
        val bridge = object : EmbedConnectionBridge {
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
                val lo = minOf(selStart, selEnd).coerceIn(0, doc.length)
                val hi = maxOf(selStart, selEnd).coerceIn(0, doc.length)
                doc.replace(lo, hi, text.toString())
                selStart = lo + text.length
                selEnd = selStart
                return true
            }

            override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean = true

            override fun finishComposingText(): Boolean = true

            override fun sendDownUpKeyEvent(keyCode: Int, metaState: Int): Boolean = true

            override fun performEditorAction(editorAction: Int): Boolean = true

            override fun performPrivateCommand(action: String, payload: String): Boolean = true

            override fun getCursorTextWindow(maxAround: Int): CursorTextWindow =
                CursorTextWindow(doc.toString(), 0, selStart, selEnd)

            override fun getTextBeforeCursor(length: Int): CharSequence =
                doc.substring((selStart - length).coerceAtLeast(0), selStart)

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                val start = (selStart - beforeLength).coerceAtLeast(0)
                doc.delete(start, selStart)
                selStart = start
                selEnd = start
                return true
            }

            override fun readSelectionSnapshot(): EmbedSelectionSnapshot = EmbedSelectionSnapshot(selStart, selEnd)
        }
        val sink = EmbedInputConnectionSink(
            connectionProvider = { bridge },
            clockMs = { testScheduler.currentTime }
        ).apply { seedInitialSelection(0, 0) }
        val imeState = DuoImeState(controller = controller)
        val sessionJob = launch {
            interceptDuoTextInputSession(
                enabled = true,
                state = imeState,
                createBinding = { TextInputSessionBinding(EditorContext(fieldKind = FieldKind.TEXT), sink) },
                delegateToNext = { error("Must not delegate") },
                selectionPollIntervalMs = 50L,
                observeIdleSelection = true
            )
        }
        runCurrent()

        // Move cursor after "权利" while idle -> monitor surfaces "权力" automatically
        selStart = 2
        selEnd = 2
        advanceTimeBy(IDLE_SELECTION_POLL_INTERVAL_MS)
        runCurrent()
        assertTrue(
            "Expected idle embedded monitor to surface '权力': " +
                "${imeState.uiState.value.snapshot.candidates.map { it.text }}",
            imeState.uiState.value.snapshot.candidates.any { it.text == "权力" }
        )

        // Move cursor to "水国" while reconversion is visible -> refreshes to "水果" AND releases selection guard
        selStart = 5
        selEnd = 5
        advanceTimeBy(IDLE_SELECTION_POLL_INTERVAL_MS)
        runCurrent()
        val fruitIdx = imeState.uiState.value.snapshot.candidates.indexOfFirst { it.text == "水果" }
        assertTrue("Expected refreshed reconversion candidate '水果'", fruitIdx >= 0)
        assertFalse(
            "Selection guard must release after reconversion refresh settles",
            imeState.syncSessionSelectionIfComposing()
        )

        // Tapping refreshed candidate "水果" replaces "水国" in place
        controller.selectCandidate(fruitIdx)
        runCurrent()
        assertEquals("权利 水果", doc.toString())

        sessionJob.cancel()
        imeState.close()
        controller.close()
    }
}
