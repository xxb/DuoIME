// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.InputSink
import dev.duoime.core.handwriting.HandwritingCandidate
import dev.duoime.core.handwriting.HandwritingRecognizer
import dev.duoime.core.handwriting.HandwritingRequest
import dev.duoime.core.handwriting.HandwritingResult
import dev.duoime.core.handwriting.HandwritingStatus
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.SinkCapabilities
import dev.duoime.core.sketch.SketchMode
import dev.duoime.core.sketch.SketchPoint
import dev.duoime.engine.lite.ChineseConverter
import dev.duoime.engine.lite.LiteBundledResources
import dev.duoime.engine.lite.LiteInputEngine
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class KeyboardControllerHandwritingTest {

    private class RecordingSink : InputSink {
        override val capabilities: SinkCapabilities = SinkCapabilities(composing = true)
        val committed: MutableList<String> = mutableListOf()
        val composingHistory: MutableList<String?> = mutableListOf()
        var deleteBackwardCount: Int = 0

        override fun setComposing(text: CharSequence?) {
            composingHistory += text?.toString()
        }

        override fun commitText(text: CharSequence) {
            committed += text.toString()
        }

        override fun deleteBackward(count: Int) {
            deleteBackwardCount += count
        }

        override fun sendKey(keyCode: Int, metaState: Int) = Unit

        override fun performEditorAction(actionId: Int) = Unit
    }

    private class FakeHandwritingRecognizer(
        var currentStatus: HandwritingStatus = HandwritingStatus.READY,
        private val onRecognize: suspend (HandwritingRequest) -> HandwritingResult
    ) : HandwritingRecognizer {
        var recognizeCalls: Int = 0
        var reloadCalls: Int = 0
        var closed: Boolean = false

        override val status: HandwritingStatus
            get() = currentStatus

        override suspend fun recognize(request: HandwritingRequest): HandwritingResult {
            recognizeCalls++
            return onRecognize(request)
        }

        override fun reloadModel(): HandwritingStatus {
            reloadCalls++
            return currentStatus
        }

        override fun close() {
            closed = true
        }
    }

    @Test
    fun lazyInitDebounceDecision2ACandidateCommitAndWhiteboardPreservation() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val factoryCalls = AtomicInteger(0)
        val fakeRecognizer = FakeHandwritingRecognizer { req ->
            HandwritingResult(
                candidates = listOf(
                    HandwritingCandidate("中国", 0.92f),
                    HandwritingCandidate("忠国", 0.05f)
                ),
                status = HandwritingStatus.READY
            )
        }
        val sink = RecordingSink()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                handwritingRecognizerFactory = {
                    factoryCalls.incrementAndGet()
                    fakeRecognizer
                },
                handwritingS2tTransform = { it.replace("国", "國") },
                handwritingDebounceMs = 500L
            ),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        // Zero cold-boot cost: recognizer factory NOT invoked on startup or opening SKETCH
        assertEquals(0, factoryCalls.get())
        controller.dispatchKeyAction(KeyAction.OpenPanel(KeyboardPanel.SKETCH))
        advanceUntilIdle()
        assertEquals(0, factoryCalls.get())

        // Draw a WHITEBOARD stroke first to verify handwriting commits never erase it
        controller.dispatchKeyAction(KeyAction.SetSketchMode(SketchMode.WHITEBOARD))
        advanceUntilIdle()
        controller.sketchBoardState.beginStroke(SketchPoint(0.1f, 0.2f))
        controller.sketchBoardState.moveStroke(SketchPoint(0.8f, 0.2f))
        controller.sketchBoardState.finishStroke()
        val whiteboardStrokeId = controller.sketchBoardState.strokes.single().id

        // Switch to HANDWRITING and write stroke 1
        controller.dispatchKeyAction(KeyAction.SetSketchMode(SketchMode.HANDWRITING))
        advanceUntilIdle()
        controller.sketchBoardState.beginStroke(SketchPoint(0.2f, 0.3f))
        controller.sketchBoardState.moveStroke(SketchPoint(0.6f, 0.7f))
        controller.sketchBoardState.finishStroke()

        // Before 500ms elapses, no recognition fires
        advanceTimeBy(300L)
        runCurrent()
        assertEquals(0, fakeRecognizer.recognizeCalls)

        // Starting stroke 2 cancels pending 500ms timer
        controller.sketchBoardState.beginStroke(SketchPoint(0.3f, 0.4f))
        advanceTimeBy(400L)
        runCurrent()
        assertEquals(0, fakeRecognizer.recognizeCalls)

        // Finish stroke 2 and let 500ms debounce fire
        controller.sketchBoardState.moveStroke(SketchPoint(0.7f, 0.8f))
        controller.sketchBoardState.finishStroke()
        advanceTimeBy(500L)
        advanceUntilIdle()

        assertEquals(1, factoryCalls.get())
        assertEquals(1, fakeRecognizer.recognizeCalls)
        val ui = controller.uiState.value
        assertEquals(listOf("中国", "忠国"), ui.snapshot.candidates.map { it.text })
        assertEquals(listOf("中国", "忠国"), ui.windowCandidates.map { it.text })
        // Decision 2A: host editor composing MUST remain untouched (isComposing=false, composingText="")
        assertFalse(ui.snapshot.isComposing)
        assertEquals("", ui.snapshot.composingText)
        assertTrue(
            "Decision 2A: handwriting must NEVER send non-null composing text to host editor",
            sink.composingHistory.none { !it.isNullOrEmpty() }
        )

        // Toggle Traditional variant -> re-triggers recognition & converts via handwritingS2tTransform
        controller.setVariant(ChineseVariant.TRADITIONAL)
        advanceUntilIdle()
        assertEquals(listOf("中國", "忠國"), controller.uiState.value.snapshot.candidates.map { it.text })

        // Expand DuoCandidatePanel and select candidate 1 ("忠國")
        controller.toggleCandidateExpand()
        advanceUntilIdle()
        assertTrue(controller.uiState.value.derived.candidatesExpanded)
        controller.selectWindowCandidate(1)
        advanceUntilIdle()

        assertEquals(listOf("忠國"), sink.committed)
        assertFalse(
            "Candidate panel must collapse after selection",
            controller.uiState.value.derived.candidatesExpanded
        )
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())
        assertEquals(
            "Only WHITEBOARD stroke must survive handwriting commit",
            listOf(whiteboardStrokeId),
            controller.sketchBoardState.strokes.map { it.id }
        )

        controller.close()
        advanceUntilIdle()
        assertTrue(fakeRecognizer.closed)
    }

    @Test
    fun staleRecognitionResultsAreDroppedWhenRevisionAdvances() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val firstGate = CompletableDeferred<HandwritingResult>()
        val callCount = AtomicInteger(0)
        val fakeRecognizer = FakeHandwritingRecognizer {
            if (callCount.incrementAndGet() == 1) {
                firstGate.await()
            } else {
                HandwritingResult(listOf(HandwritingCandidate("新", 0.9f)), HandwritingStatus.READY)
            }
        }
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                handwritingRecognizerFactory = { fakeRecognizer },
                handwritingDebounceMs = 500L
            ),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        advanceUntilIdle()

        controller.dispatchKeyAction(KeyAction.OpenPanel(KeyboardPanel.SKETCH))
        advanceUntilIdle()

        // Stroke 1 triggers recognition #1 which suspends on firstGate
        controller.sketchBoardState.beginStroke(SketchPoint(0.2f, 0.2f))
        controller.sketchBoardState.finishStroke()
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(1, callCount.get())

        // Stroke 2 starts before #1 finishes -> revision advances
        controller.sketchBoardState.beginStroke(SketchPoint(0.5f, 0.5f))
        controller.sketchBoardState.finishStroke()

        // Late completion of stale recognition #1 must be dropped
        firstGate.complete(HandwritingResult(listOf(HandwritingCandidate("旧", 0.99f)), HandwritingStatus.READY))
        runCurrent()
        assertTrue("Stale recognition result must be dropped", controller.uiState.value.snapshot.candidates.isEmpty())

        // Debounce completes for stroke 2 -> publishes fresh result "新"
        advanceTimeBy(500L)
        advanceUntilIdle()
        assertEquals(listOf("新"), controller.uiState.value.snapshot.candidates.map { it.text })
        controller.close()
    }

    @Test
    fun spaceCommitsTop1BackspaceUndoesStrokeThenDeletesAndPinyinComposingFlushesCleanly() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fakeRecognizer = FakeHandwritingRecognizer { req ->
            val label = if (req.strokes.size == 1) "一" else "二"
            HandwritingResult(listOf(HandwritingCandidate(label, 0.95f)), HandwritingStatus.READY)
        }
        val sink = RecordingSink()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                handwritingRecognizerFactory = { fakeRecognizer },
                handwritingDebounceMs = 500L
            ),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        // Start Pinyin composing ("ni") before opening SKETCH/HANDWRITING
        controller.dispatchKeyAction(KeyAction.Engine('n'.code))
        controller.dispatchKeyAction(KeyAction.Engine('i'.code))
        advanceUntilIdle()
        assertTrue("Pinyin should be composing before opening SKETCH", controller.uiState.value.snapshot.isComposing)

        // Opening SKETCH in HANDWRITING flushes stale Pinyin composing cleanly (#602)
        controller.dispatchKeyAction(KeyAction.OpenPanel(KeyboardPanel.SKETCH))
        advanceUntilIdle()
        assertFalse(controller.uiState.value.snapshot.isComposing)
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())
        assertTrue("Stale Pinyin composition should be flushed before handwriting", sink.committed.isNotEmpty())
        sink.committed.clear()

        // Draw 2 handwriting strokes -> recognized as "二"
        controller.sketchBoardState.beginStroke(SketchPoint(0.2f, 0.3f))
        controller.sketchBoardState.finishStroke()
        controller.sketchBoardState.beginStroke(SketchPoint(0.2f, 0.6f))
        controller.sketchBoardState.finishStroke()
        advanceTimeBy(500L)
        advanceUntilIdle()
        assertEquals(listOf("二"), controller.uiState.value.snapshot.candidates.map { it.text })

        // Backspace undoes last handwriting stroke (2 -> 1) and re-runs recognition -> "一"
        controller.dispatchKeyAction(KeyAction.Backspace)
        advanceTimeBy(500L)
        advanceUntilIdle()
        assertEquals(0, sink.deleteBackwardCount)
        assertEquals(1, controller.sketchBoardState.strokes.size)
        assertEquals(listOf("一"), controller.uiState.value.snapshot.candidates.map { it.text })

        // Space commits top-1 candidate "一" and clears handwriting strokes
        controller.dispatchKeyAction(KeyAction.Space)
        advanceUntilIdle()
        assertEquals(listOf("一"), sink.committed)
        assertTrue(controller.sketchBoardState.strokes.isEmpty())
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())

        // Backspace with empty canvas falls through to normal editor deleteBackward
        controller.dispatchKeyAction(KeyAction.Backspace)
        advanceUntilIdle()
        assertEquals(1, sink.deleteBackwardCount)

        controller.close()
    }

    @Test
    fun missingModelStatusPropagatesAndReloadModelRecovers() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fakeRecognizer = FakeHandwritingRecognizer(
            currentStatus = HandwritingStatus.MODEL_NOT_INSTALLED
        ) {
            HandwritingResult(emptyList(), HandwritingStatus.MODEL_NOT_INSTALLED)
        }
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                handwritingRecognizerFactory = { fakeRecognizer },
                handwritingDebounceMs = 500L
            ),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        advanceUntilIdle()

        controller.dispatchKeyAction(KeyAction.OpenPanel(KeyboardPanel.SKETCH))
        advanceUntilIdle()
        controller.sketchBoardState.beginStroke(SketchPoint(0.3f, 0.3f))
        controller.sketchBoardState.finishStroke()
        advanceTimeBy(500L)
        advanceUntilIdle()
        assertEquals(HandwritingStatus.MODEL_NOT_INSTALLED, controller.uiState.value.handwritingStatus)

        fakeRecognizer.currentStatus = HandwritingStatus.READY
        controller.reloadHandwritingModel()
        advanceUntilIdle()
        assertEquals(1, fakeRecognizer.reloadCalls)
        assertEquals(HandwritingStatus.READY, controller.uiState.value.handwritingStatus)
        controller.close()
    }

    @Test
    fun directTextCommitInHandwritingClearsCandidatesAndStrokesWhilePreservingWhiteboard() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fakeRecognizer = FakeHandwritingRecognizer {
            HandwritingResult(
                candidates = listOf(HandwritingCandidate("測", 0.9f), HandwritingCandidate("側", 0.08f)),
                status = HandwritingStatus.READY
            )
        }
        val sink = RecordingSink()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                handwritingRecognizerFactory = { fakeRecognizer },
                handwritingDebounceMs = 500L
            ),
            engineFactory = { LiteInputEngine.createDefault() },
            hostCallbacks = KeyboardHostCallbacks(readDirectPasteText = { "CLIP_TEXT" })
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        // 1) Draw a WHITEBOARD stroke, switch to HANDWRITING, and recognize candidates
        controller.dispatchKeyAction(KeyAction.OpenPanel(KeyboardPanel.SKETCH))
        controller.dispatchKeyAction(KeyAction.SetSketchMode(SketchMode.WHITEBOARD))
        advanceUntilIdle()
        controller.sketchBoardState.beginStroke(SketchPoint(0.1f, 0.2f))
        controller.sketchBoardState.moveStroke(SketchPoint(0.8f, 0.2f))
        controller.sketchBoardState.finishStroke()
        val whiteboardStrokeId = controller.sketchBoardState.strokes.single().id

        controller.dispatchKeyAction(KeyAction.SetSketchMode(SketchMode.HANDWRITING))
        advanceUntilIdle()
        controller.sketchBoardState.beginStroke(SketchPoint(0.3f, 0.5f))
        controller.sketchBoardState.finishStroke()
        advanceTimeBy(500L)
        advanceUntilIdle()
        assertEquals(listOf("測", "側"), controller.uiState.value.snapshot.candidates.map { it.text })

        // 2) Direct-text with keepPanelOpen=true (KeyAction.Newline) clears candidates & HANDWRITING strokes cleanly
        controller.toggleCandidateExpand()
        advanceUntilIdle()
        assertTrue(controller.uiState.value.derived.candidatesExpanded)

        controller.dispatchKeyAction(KeyAction.Newline)
        advanceUntilIdle()
        assertEquals(listOf("\n"), sink.committed)
        assertEquals(KeyboardPanel.SKETCH, controller.uiState.value.derived.panel)
        assertFalse(controller.uiState.value.derived.candidatesExpanded)
        assertTrue(
            "Direct-text commit keeping SKETCH open must clear stale handwriting candidates",
            controller.uiState.value.snapshot.candidates.isEmpty()
        )
        assertEquals(listOf(whiteboardStrokeId), controller.sketchBoardState.strokes.map { it.id })

        // 3) Draw again, recognize, then PasteLatestClipboard (closes SKETCH -> PRIMARY) and reopen SKETCH
        controller.sketchBoardState.beginStroke(SketchPoint(0.4f, 0.6f))
        controller.sketchBoardState.finishStroke()
        advanceTimeBy(500L)
        advanceUntilIdle()
        assertEquals(listOf("測", "側"), controller.uiState.value.snapshot.candidates.map { it.text })

        controller.dispatchKeyAction(KeyAction.PasteLatestClipboard)
        advanceUntilIdle()
        assertEquals(listOf("\n", "CLIP_TEXT"), sink.committed)
        assertEquals(KeyboardPanel.PRIMARY, controller.uiState.value.derived.panel)
        assertTrue(controller.uiState.value.snapshot.candidates.isEmpty())
        assertEquals(listOf(whiteboardStrokeId), controller.sketchBoardState.strokes.map { it.id })

        // Re-entering SKETCH must NOT resurrect stale handwriting candidates
        controller.dispatchKeyAction(KeyAction.OpenPanel(KeyboardPanel.SKETCH))
        advanceUntilIdle()
        assertTrue(
            "Re-entering SKETCH after PasteLatestClipboard must have zero stale candidates",
            controller.uiState.value.snapshot.candidates.isEmpty()
        )
        assertEquals(listOf(whiteboardStrokeId), controller.sketchBoardState.strokes.map { it.id })
        controller.close()
    }

    @Test
    fun newStrokeAndBackspaceImmediatelyInvalidateStaleHandwritingCandidates() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fakeRecognizer = FakeHandwritingRecognizer { req ->
            val label = if (req.strokes.size == 1) "一" else "二"
            HandwritingResult(
                candidates = listOf(HandwritingCandidate(label, 0.95f)),
                status = HandwritingStatus.READY
            )
        }
        val sink = RecordingSink()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                handwritingRecognizerFactory = { fakeRecognizer },
                handwritingDebounceMs = 500L
            ),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        controller.dispatchKeyAction(KeyAction.OpenPanel(KeyboardPanel.SKETCH))
        advanceUntilIdle()

        // 1) Draw stroke 1 -> recognize "一"
        controller.sketchBoardState.beginStroke(SketchPoint(0.2f, 0.3f))
        controller.sketchBoardState.moveStroke(SketchPoint(0.7f, 0.3f))
        controller.sketchBoardState.finishStroke()
        advanceTimeBy(500L)
        advanceUntilIdle()
        assertEquals(listOf("一"), controller.uiState.value.snapshot.candidates.map { it.text })

        // 2) Starting stroke 2 clears stale candidates IMMEDIATELY so pressing Space during debounce
        //    neither commits obsolete "一" nor discards the new ink
        controller.sketchBoardState.beginStroke(SketchPoint(0.2f, 0.6f))
        runCurrent()
        assertTrue(
            "Starting a new stroke must immediately invalidate displayed candidates",
            controller.uiState.value.snapshot.candidates.isEmpty()
        )
        controller.sketchBoardState.moveStroke(SketchPoint(0.7f, 0.6f))
        controller.sketchBoardState.finishStroke()
        runCurrent()
        assertTrue(
            "Candidates must remain cleared while new strokes wait for 500 ms debounce",
            controller.uiState.value.snapshot.candidates.isEmpty()
        )

        // Press Space mid-debounce (at 200ms)
        advanceTimeBy(200L)
        controller.dispatchKeyAction(KeyAction.Space)
        runCurrent()
        assertFalse(
            "Pressing Space during debounce must NOT commit obsolete candidate '一'",
            "一" in sink.committed
        )
        assertEquals(
            "Pressing Space during debounce must NOT discard the in-progress ink",
            2,
            controller.sketchBoardState.strokes.size
        )

        // Finish remaining debounce -> fresh 2-stroke candidate "二" appears
        advanceTimeBy(300L)
        advanceUntilIdle()
        assertEquals(listOf("二"), controller.uiState.value.snapshot.candidates.map { it.text })

        // 3) Expand candidates then press Backspace -> immediately clears stale candidates & collapses panel
        controller.toggleCandidateExpand()
        advanceUntilIdle()
        assertTrue(controller.uiState.value.derived.candidatesExpanded)

        controller.dispatchKeyAction(KeyAction.Backspace)
        runCurrent()
        assertEquals(0, sink.deleteBackwardCount)
        assertEquals(1, controller.sketchBoardState.strokes.size)
        assertFalse(controller.uiState.value.derived.candidatesExpanded)
        assertTrue(
            "Backspace must clear stale handwriting candidates immediately before debounce re-runs",
            controller.uiState.value.snapshot.candidates.isEmpty()
        )

        advanceTimeBy(500L)
        advanceUntilIdle()
        assertEquals(listOf("一"), controller.uiState.value.snapshot.candidates.map { it.text })
        controller.close()
    }

    @Test
    fun singlePassS2tInRecognizerPreservesNonIdempotentOpenCcPhrases() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val converter = LiteBundledResources.openResource(LiteBundledResources.S2T_RESOURCE).use {
            ChineseConverter.fromStream(it)
        }
        val fakeRecognizer = FakeHandwritingRecognizer { req ->
            val raw = listOf("咸阳", "干扰")
            val mapped = if (req.variant == ChineseVariant.TRADITIONAL) {
                raw.map { converter.toTraditional(it) }
            } else {
                raw
            }
            HandwritingResult(
                candidates = mapped.mapIndexed { idx, text -> HandwritingCandidate(text, 0.9f - idx * 0.1f) },
                status = HandwritingStatus.READY
            )
        }
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                handwritingRecognizerFactory = { fakeRecognizer },
                handwritingS2tTransform = null,
                handwritingDebounceMs = 500L
            ),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        advanceUntilIdle()

        controller.setVariant(ChineseVariant.TRADITIONAL)
        controller.dispatchKeyAction(KeyAction.OpenPanel(KeyboardPanel.SKETCH))
        advanceUntilIdle()
        controller.sketchBoardState.beginStroke(SketchPoint(0.2f, 0.5f))
        controller.sketchBoardState.finishStroke()
        advanceTimeBy(500L)
        advanceUntilIdle()

        assertEquals(
            "Single-pass OpenCC S2T must preserve non-idempotent phrases without double conversion",
            listOf("咸陽", "干擾"),
            controller.uiState.value.snapshot.candidates.map { it.text }
        )
        controller.close()
    }

    @Test
    fun coordinatorTraditionalTransformSortsDescendingAfterDedupAndPromotesHigherScore() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fakeRecognizer = FakeHandwritingRecognizer {
            HandwritingResult(
                candidates = listOf(
                    HandwritingCandidate("國", 0.20f),
                    HandwritingCandidate("甲", 0.50f),
                    HandwritingCandidate("国", 0.85f)
                ),
                status = HandwritingStatus.READY
            )
        }
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                handwritingRecognizerFactory = { fakeRecognizer },
                handwritingS2tTransform = { it.replace("国", "國") },
                handwritingDebounceMs = 500L
            ),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        advanceUntilIdle()

        controller.setVariant(ChineseVariant.TRADITIONAL)
        controller.dispatchKeyAction(KeyAction.OpenPanel(KeyboardPanel.SKETCH))
        advanceUntilIdle()
        controller.sketchBoardState.beginStroke(SketchPoint(0.3f, 0.4f))
        controller.sketchBoardState.finishStroke()
        advanceTimeBy(500L)
        advanceUntilIdle()

        assertEquals(
            "Higher-scoring S2T-merged candidate '國' (0.85) must promote to top-1 ahead of '甲' (0.50)",
            listOf("國", "甲"),
            controller.uiState.value.snapshot.candidates.map { it.text }
        )
        controller.close()
    }
}
