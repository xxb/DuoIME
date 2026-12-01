// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.InputEngine
import dev.duoime.core.engine.InputSink
import dev.duoime.core.handwriting.HandwritingCandidate
import dev.duoime.core.handwriting.HandwritingRecognizer
import dev.duoime.core.handwriting.HandwritingRequest
import dev.duoime.core.handwriting.HandwritingResult
import dev.duoime.core.handwriting.HandwritingStatus
import dev.duoime.core.model.CandidateGridGeometry
import dev.duoime.core.model.CandidateItem
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.DerivedKeyboardState
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.core.model.WindowCandidateItem
import dev.duoime.core.sketch.SketchMode
import dev.duoime.core.sketch.SketchStroke
import dev.duoime.ui.sketch.SketchBoardState
import dev.duoime.ui.sketch.SketchStrokeListener
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class HandwritingKeyOutcome {
    NOT_HANDLED,
    HANDLED_NO_PUBLISH,
    HANDLED_PUBLISH
}

/**
 * Coordinates lazy offline handwriting recognition, `500 ms` pen-lift debouncing, monotonic
 * revision staleness filtering, S/T conversion, and Decision `2A` (CandidateBar-only preview with
 * zero host editor composing text) for [KeyboardController].
 */
internal class HandwritingSessionCoordinator(
    private val scope: CoroutineScope,
    private val recognitionDispatcher: CoroutineDispatcher,
    private val sinkDispatcher: CoroutineDispatcher,
    private val recognizerFactory: (suspend () -> HandwritingRecognizer)?,
    private val s2tTransform: ((String) -> String)?,
    private val debounceMs: Long
) {
    private val revisionCounter = AtomicLong(0L)
    private val recognizerMutex = Mutex()
    private var recognizer: HandwritingRecognizer? = null
    private var activeJob: Job? = null

    var candidates: List<HandwritingCandidate> = emptyList()
        private set

    var highlightedIndex: Int = 0
        private set

    var status: HandwritingStatus = HandwritingStatus.READY
        private set

    var lastStrokes: List<SketchStroke> = emptyList()
        private set

    var lastAspectRatio: Float = 1.6f
        private set

    val hasCandidates: Boolean
        get() = candidates.isNotEmpty()

    fun attachBoardListener(boardState: SketchBoardState, onEvent: (ControllerEvent) -> Unit) {
        boardState.strokeListener = object : SketchStrokeListener {
            override fun onStrokeStarted(mode: SketchMode) {
                if (mode != SketchMode.HANDWRITING) return
                val rev = revisionCounter.incrementAndGet()
                onEvent(ControllerEvent.HandwritingStrokeStarted(rev))
            }

            override fun onStrokesChanged(mode: SketchMode) {
                if (mode != SketchMode.HANDWRITING) return
                val strokes = boardState.handwritingStrokesSnapshot()
                val aspect = boardState.resolveExportAspect()
                val rev = revisionCounter.incrementAndGet()
                onEvent(ControllerEvent.HandwritingStrokesChanged(rev, strokes, aspect))
            }
        }
    }

    fun isActiveInHandwriting(derived: DerivedKeyboardState): Boolean =
        derived.panel == KeyboardPanel.SKETCH && derived.sketchMode == SketchMode.HANDWRITING

    fun isShowingCandidates(derived: DerivedKeyboardState): Boolean =
        isActiveInHandwriting(derived) && candidates.isNotEmpty()

    fun clearCandidates(bumpRevision: Boolean = true) {
        if (bumpRevision) {
            revisionCounter.incrementAndGet()
        }
        cancelPendingRecognition()
        candidates = emptyList()
        highlightedIndex = 0
        lastStrokes = emptyList()
    }

    @Suppress("LongParameterList")
    suspend fun syncPanelTransition(
        engine: InputEngine,
        engineSinkDispatcher: EngineSinkDispatcher,
        before: DerivedKeyboardState,
        after: DerivedKeyboardState,
        boardState: SketchBoardState,
        variant: ChineseVariant,
        onResult: (Long, HandwritingResult) -> Unit
    ) {
        if (isActiveInHandwriting(after)) {
            if (engine.state.value.isComposing) {
                engineSinkDispatcher.flushComposition(engine)
            }
            if (!isActiveInHandwriting(before)) {
                val (existing, aspect) = withContext(sinkDispatcher) {
                    boardState.handwritingStrokesSnapshot() to boardState.resolveExportAspect()
                }
                if (existing.isNotEmpty()) {
                    val rev = revisionCounter.incrementAndGet()
                    scheduleRecognition(rev, existing, aspect, variant, immediate = false, onResult = onResult)
                }
            }
        } else if (isActiveInHandwriting(before) || hasCandidates || activeJob != null) {
            clearCandidates(bumpRevision = true)
        }
    }

    fun retriggerOnVariantChange(
        derived: DerivedKeyboardState,
        variant: ChineseVariant,
        onResult: (Long, HandwritingResult) -> Unit
    ) {
        if (!isActiveInHandwriting(derived) || lastStrokes.isEmpty()) return
        val rev = revisionCounter.incrementAndGet()
        scheduleRecognition(
            revision = rev,
            strokes = lastStrokes,
            aspectRatio = lastAspectRatio,
            variant = variant,
            immediate = true,
            onResult = onResult
        )
    }

    @Suppress("LongParameterList")
    suspend fun handleEvent(
        event: ControllerEvent,
        engine: InputEngine,
        engineSinkDispatcher: EngineSinkDispatcher,
        derived: DerivedKeyboardState,
        variant: ChineseVariant,
        onResult: (Long, HandwritingResult) -> Unit,
        collapseExpanded: () -> Unit
    ): Boolean = when (event) {
        is ControllerEvent.HandwritingStrokeStarted -> {
            cancelPendingRecognition()
            val cleared = if (candidates.isNotEmpty()) {
                candidates = emptyList()
                highlightedIndex = 0
                collapseExpanded()
                true
            } else {
                false
            }
            val flushed = if (engine.state.value.isComposing) {
                engineSinkDispatcher.flushComposition(engine)
                true
            } else {
                false
            }
            flushed || cleared
        }
        is ControllerEvent.HandwritingStrokesChanged -> handleStrokesChanged(
            event = event,
            engine = engine,
            engineSinkDispatcher = engineSinkDispatcher,
            derived = derived,
            variant = variant,
            onResult = onResult,
            collapseExpanded = collapseExpanded
        )
        is ControllerEvent.HandwritingRecognized -> applyResult(event.revision, event.result, derived)
        is ControllerEvent.ReloadHandwritingModel -> {
            reloadModel()
            true
        }
        else -> false
    }

    @Suppress("LongParameterList")
    suspend fun handleKeyAction(
        action: KeyAction,
        derived: DerivedKeyboardState,
        boardState: SketchBoardState,
        withSink: suspend ((InputSink) -> Unit) -> Unit,
        collapseExpanded: () -> Unit
    ): HandwritingKeyOutcome {
        if (!isActiveInHandwriting(derived)) return HandwritingKeyOutcome.NOT_HANDLED
        return when (action) {
            is KeyAction.Space -> {
                if (!hasCandidates) {
                    HandwritingKeyOutcome.NOT_HANDLED
                } else {
                    commitHighlighted(boardState, withSink, collapseExpanded)
                    HandwritingKeyOutcome.HANDLED_PUBLISH
                }
            }
            is KeyAction.Backspace -> {
                val hadCandidates = candidates.isNotEmpty()
                if (hadCandidates) {
                    candidates = emptyList()
                    highlightedIndex = 0
                    collapseExpanded()
                }
                val undone = withContext(sinkDispatcher) { boardState.undoLastHandwritingStroke() }
                if (undone) {
                    if (hadCandidates) {
                        HandwritingKeyOutcome.HANDLED_PUBLISH
                    } else {
                        HandwritingKeyOutcome.HANDLED_NO_PUBLISH
                    }
                } else {
                    clearCandidates(bumpRevision = true)
                    collapseExpanded()
                    HandwritingKeyOutcome.NOT_HANDLED
                }
            }
            is KeyAction.ClearPreedit -> {
                clearCandidates(bumpRevision = true)
                collapseExpanded()
                withContext(sinkDispatcher) { boardState.clearHandwritingStrokesSilent() }
                HandwritingKeyOutcome.HANDLED_PUBLISH
            }
            else -> HandwritingKeyOutcome.NOT_HANDLED
        }
    }

    fun moveHighlightHorizontal(delta: Int): Boolean {
        if (candidates.isEmpty() || delta == 0) return false
        val current = safeHighlightedIndex()
        val next = (current + delta).coerceIn(0, candidates.lastIndex)
        val changed = next != highlightedIndex
        highlightedIndex = next
        return changed
    }

    fun moveHighlightVertical(deltaRows: Int, columns: Int): VerticalNavResult {
        if (candidates.isEmpty() || deltaRows == 0) return VerticalNavResult.NO_OP
        val current = safeHighlightedIndex()
        val target = CandidateGridGeometry.resolveVerticalTarget(
            texts = candidates.map { it.text },
            currentIndex = current,
            deltaRows = deltaRows,
            columns = columns
        ) ?: return if (deltaRows < 0) VerticalNavResult.AT_TOP_BOUNDARY else VerticalNavResult.AT_BOTTOM_BOUNDARY
        highlightedIndex = target
        return VerticalNavResult.MOVED
    }

    suspend fun commitHighlighted(
        boardState: SketchBoardState,
        withSink: suspend ((InputSink) -> Unit) -> Unit,
        collapseExpanded: () -> Unit
    ): Boolean = commitCandidate(safeHighlightedIndex(), boardState, withSink, collapseExpanded)

    suspend fun commitCandidate(
        index: Int,
        boardState: SketchBoardState,
        withSink: suspend ((InputSink) -> Unit) -> Unit,
        collapseExpanded: () -> Unit
    ): Boolean {
        val text = candidates.getOrNull(index)?.text ?: return false
        clearCandidates(bumpRevision = true)
        collapseExpanded()
        withSink { it.commitText(text) }
        withContext(sinkDispatcher) { boardState.clearHandwritingStrokesSilent() }
        return true
    }

    fun effectiveSnapshot(
        baseSnapshot: EngineSnapshot,
        derived: DerivedKeyboardState,
        prefs: KeyboardPrefs
    ): EngineSnapshot {
        if (!isShowingCandidates(derived)) return baseSnapshot
        val safeHighlight = safeHighlightedIndex()
        return EngineSnapshot(
            mode = derived.activeMode,
            variant = prefs.variant,
            schemaId = HANDWRITING_SCHEMA_ID,
            preedit = "",
            composingText = "",
            candidates = candidates.mapIndexed { idx, cand ->
                CandidateItem(text = cand.text, comment = null, indexOnPage = idx)
            },
            highlightedIndex = safeHighlight,
            pageIndex = 0,
            hasPrevPage = false,
            hasNextPage = false,
            syllables = emptyList(),
            selectedSyllableIndex = -1,
            isComposing = false,
            lockedSyllables = emptyList()
        )
    }

    fun effectiveWindowCandidates(
        baseItems: List<WindowCandidateItem>,
        baseHasMore: Boolean,
        derived: DerivedKeyboardState
    ): Pair<List<WindowCandidateItem>, Boolean> {
        if (!isShowingCandidates(derived)) return baseItems to baseHasMore
        val safeHighlight = safeHighlightedIndex()
        val items = candidates.mapIndexed { idx, cand ->
            WindowCandidateItem(
                globalIndex = idx,
                pageIndex = 0,
                indexOnPage = idx,
                text = cand.text,
                comment = null,
                highlighted = idx == safeHighlight
            )
        }
        return items to false
    }

    private fun safeHighlightedIndex(): Int =
        if (candidates.isEmpty()) 0 else highlightedIndex.coerceIn(0, candidates.lastIndex)

    @Suppress("TooGenericExceptionCaught")
    suspend fun close() {
        clearCandidates(bumpRevision = true)
        recognizerMutex.withLock {
            val active = recognizer
            recognizer = null
            if (active != null) {
                try {
                    active.close()
                } catch (_: Throwable) {
                    // Best-effort teardown.
                }
            }
        }
    }

    @Suppress("LongParameterList")
    private suspend fun handleStrokesChanged(
        event: ControllerEvent.HandwritingStrokesChanged,
        engine: InputEngine,
        engineSinkDispatcher: EngineSinkDispatcher,
        derived: DerivedKeyboardState,
        variant: ChineseVariant,
        onResult: (Long, HandwritingResult) -> Unit,
        collapseExpanded: () -> Unit
    ): Boolean {
        if (event.revision != revisionCounter.get()) return false
        if (!isActiveInHandwriting(derived)) {
            clearCandidates(bumpRevision = false)
            return false
        }
        if (event.strokes.isEmpty()) {
            clearCandidates(bumpRevision = false)
            collapseExpanded()
            return true
        }
        val cleared = if (candidates.isNotEmpty()) {
            candidates = emptyList()
            highlightedIndex = 0
            collapseExpanded()
            true
        } else {
            false
        }
        val flushed = if (engine.state.value.isComposing) {
            engineSinkDispatcher.flushComposition(engine)
            true
        } else {
            false
        }
        scheduleRecognition(
            revision = event.revision,
            strokes = event.strokes,
            aspectRatio = event.aspectRatio,
            variant = variant,
            immediate = false,
            onResult = onResult
        )
        return flushed || cleared
    }

    private fun cancelPendingRecognition() {
        activeJob?.cancel()
        activeJob = null
    }

    @Suppress("LongParameterList")
    private fun scheduleRecognition(
        revision: Long,
        strokes: List<SketchStroke>,
        aspectRatio: Float,
        variant: ChineseVariant,
        immediate: Boolean,
        onResult: (Long, HandwritingResult) -> Unit
    ) {
        lastStrokes = strokes
        lastAspectRatio = aspectRatio
        cancelPendingRecognition()
        val waitMs = if (immediate) 0L else debounceMs.coerceAtLeast(0L)
        activeJob = scope.launch(recognitionDispatcher) {
            if (waitMs > 0L) {
                delay(waitMs)
            }
            if (revisionCounter.get() != revision) return@launch
            val rawResult = runRecognizerSafely(strokes, aspectRatio, variant)
            if (revisionCounter.get() != revision) return@launch
            val finalResult = applyTraditionalTransformIfNeeded(rawResult, variant)
            onResult(revision, finalResult)
        }
    }

    private fun applyResult(revision: Long, result: HandwritingResult, derived: DerivedKeyboardState): Boolean {
        if (revision != revisionCounter.get() || !isActiveInHandwriting(derived)) {
            return false
        }
        status = result.status
        candidates = result.candidates
        highlightedIndex = 0
        return true
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun reloadModel(): HandwritingStatus {
        val factory = recognizerFactory
        if (factory == null) {
            status = HandwritingStatus.MODEL_NOT_INSTALLED
            return status
        }
        return recognizerMutex.withLock {
            val active = recognizer ?: try {
                factory().also { recognizer = it }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                status = HandwritingStatus.ERROR
                return@withLock status
            }
            status = try {
                active.reloadModel()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                HandwritingStatus.ERROR
            }
            status
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun runRecognizerSafely(
        strokes: List<SketchStroke>,
        aspectRatio: Float,
        variant: ChineseVariant
    ): HandwritingResult {
        val active = ensureRecognizer()
            ?: return HandwritingResult(emptyList(), status)
        return try {
            active.recognize(
                HandwritingRequest(
                    strokes = strokes,
                    aspectRatio = aspectRatio,
                    variant = variant,
                    maxCandidates = HandwritingRequest.DEFAULT_MAX_CANDIDATES
                )
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            HandwritingResult(emptyList(), HandwritingStatus.ERROR)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun ensureRecognizer(): HandwritingRecognizer? {
        val factory = recognizerFactory
        if (factory == null) {
            status = HandwritingStatus.MODEL_NOT_INSTALLED
            return null
        }
        return recognizerMutex.withLock {
            recognizer ?: try {
                factory().also { recognizer = it }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                status = HandwritingStatus.ERROR
                null
            }
        }
    }

    private fun applyTraditionalTransformIfNeeded(
        result: HandwritingResult,
        variant: ChineseVariant,
        maxCandidates: Int = HandwritingRequest.DEFAULT_MAX_CANDIDATES
    ): HandwritingResult {
        val transform = s2tTransform
        if (variant != ChineseVariant.TRADITIONAL || transform == null || result.candidates.isEmpty()) {
            return result
        }
        val deduped = LinkedHashMap<String, Float>()
        for (cand in result.candidates) {
            val converted = transform(cand.text).trim().ifEmpty { cand.text }
            val existing = deduped[converted]
            if (existing == null || cand.score > existing) {
                deduped[converted] = cand.score
            }
        }
        return result.copy(
            candidates = deduped.entries
                .sortedByDescending { it.value }
                .take(maxCandidates)
                .map { (text, score) -> HandwritingCandidate(text, score) }
        )
    }

    companion object {
        const val HANDWRITING_SCHEMA_ID: String = "handwriting"
    }
}
