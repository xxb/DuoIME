// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.InputEngine
import dev.duoime.core.model.CandidateGridGeometry
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.DerivedKeyboardState
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.WindowCandidateItem

internal interface OverlayCandidateNavDelegate {
    val hasOverlayHighlight: Boolean

    fun clearOverlayHighlight()

    fun moveHorizontal(engine: InputEngine, delta: Int): Boolean

    fun moveVertical(engine: InputEngine, deltaRows: Int, columns: Int): VerticalNavResult?

    suspend fun commitHighlightedIfOverlay(engine: InputEngine): Boolean
}

internal object NoOpOverlayCandidateNavDelegate : OverlayCandidateNavDelegate {
    override val hasOverlayHighlight: Boolean = false

    override fun clearOverlayHighlight() = Unit

    override fun moveHorizontal(engine: InputEngine, delta: Int): Boolean = false

    override fun moveVertical(engine: InputEngine, deltaRows: Int, columns: Int): VerticalNavResult? = null

    override suspend fun commitHighlightedIfOverlay(engine: InputEngine): Boolean = false
}

internal class OverlayCandidateNavHooks(
    val candidateWindow: CandidateWindowTracker,
    val currentDerived: () -> DerivedKeyboardState,
    val buildDisplayedWindow: (EngineSnapshot, DerivedKeyboardState) -> List<WindowCandidateItem>,
    val resolveDisplayedItemTarget: (Int, EngineSnapshot, DerivedKeyboardState) -> Int?,
    val commitDisplayedIndex: suspend (InputEngine, Int) -> Boolean
)

/**
 * Coordinates directional highlight navigation (horizontal, 2D expanded grid vertical, sub-page
 * stepping, and Space/`CommitHighlighted` commit) across displayed composing candidates that
 * include injected Expressive or T9 English overlay items.
 */
internal class OverlayCandidateNavController(
    private val hooks: OverlayCandidateNavHooks
) : OverlayCandidateNavDelegate {
    private data class CompositionKey(
        val mode: InputMode,
        val variant: ChineseVariant,
        val schemaId: String,
        val preedit: String,
        val selectedSyllableIndex: Int,
        val syllables: List<String>,
        val lockedSyllables: List<String>
    )

    private var highlightedIndex: Int? = null
    private var lastCompositionKey: CompositionKey? = null

    override val hasOverlayHighlight: Boolean
        get() = highlightedIndex != null

    override fun clearOverlayHighlight() {
        highlightedIndex = null
        lastCompositionKey = null
    }

    fun syncHighlightBounds(rawEngineSnap: EngineSnapshot, displayedSize: Int) {
        val current = highlightedIndex ?: return
        val key = compositionKey(rawEngineSnap)
        if (!rawEngineSnap.isComposing || key != lastCompositionKey || current !in 0 until displayedSize) {
            highlightedIndex = null
            lastCompositionKey = null
        }
    }

    fun projectSnapshotHighlight(snapshot: EngineSnapshot): EngineSnapshot {
        val current = highlightedIndex ?: return snapshot
        if (snapshot.pageIndex != 0 || current !in snapshot.candidates.indices) return snapshot
        return if (snapshot.highlightedIndex == current) snapshot else snapshot.copy(highlightedIndex = current)
    }

    fun projectWindowHighlight(items: List<WindowCandidateItem>): List<WindowCandidateItem> {
        val current = highlightedIndex ?: return items
        if (current !in items.indices) return items
        return items.map { item ->
            val shouldHighlight = item.globalIndex == current
            if (item.highlighted == shouldHighlight) item else item.copy(highlighted = shouldHighlight)
        }
    }

    override fun moveHorizontal(engine: InputEngine, delta: Int): Boolean {
        val derived = hooks.currentDerived()
        val rawSnap = engine.state.value
        val baseItems = hooks.candidateWindow.items
        if (baseItems.isEmpty() || delta == 0 || !rawSnap.isComposing) {
            highlightedIndex = null
            return false
        }
        var displayed = hooks.buildDisplayedWindow(rawSnap, derived)
        if (displayed.size == baseItems.size) {
            highlightedIndex = null
            return false
        }
        val currentIdx = currentHighlightedDisplayedIndex(displayed)
        val desiredIdx = currentIdx + delta
        var prefetched = 0
        while (desiredIdx >= displayed.size && hooks.candidateWindow.hasMore && prefetched < MAX_NAV_PREFETCH_STEPS) {
            val prevSize = hooks.candidateWindow.items.size
            if (!hooks.candidateWindow.loadMore(engine) || hooks.candidateWindow.items.size <= prevSize) break
            prefetched++
            displayed = hooks.buildDisplayedWindow(engine.state.value, derived)
        }
        val targetIdx = desiredIdx.coerceIn(0, displayed.lastIndex)
        applyDisplayedHighlight(engine, targetIdx, engine.state.value, derived)
        return true
    }

    override fun moveVertical(engine: InputEngine, deltaRows: Int, columns: Int): VerticalNavResult? {
        val derived = hooks.currentDerived()
        val rawSnap = engine.state.value
        val baseItems = hooks.candidateWindow.items
        if (baseItems.isEmpty() || deltaRows == 0 || !rawSnap.isComposing) {
            highlightedIndex = null
            return null
        }
        var displayed = hooks.buildDisplayedWindow(rawSnap, derived)
        if (displayed.size == baseItems.size) {
            highlightedIndex = null
            return null
        }
        val currentIdx = currentHighlightedDisplayedIndex(displayed)
        var target = CandidateGridGeometry.resolveVerticalTarget(
            texts = displayed.map { it.text },
            currentIndex = currentIdx,
            deltaRows = deltaRows,
            columns = columns
        )
        if (target == null && deltaRows > 0 && hooks.candidateWindow.hasMore) {
            target = prefetchVerticalTarget(engine, currentIdx, deltaRows, columns, derived)
        }
        if (target == null) {
            return if (deltaRows < 0) VerticalNavResult.AT_TOP_BOUNDARY else VerticalNavResult.AT_BOTTOM_BOUNDARY
        }
        applyDisplayedHighlight(engine, target, engine.state.value, derived)
        return VerticalNavResult.MOVED
    }

    override suspend fun commitHighlightedIfOverlay(engine: InputEngine): Boolean {
        val idx = highlightedIndex ?: return false
        highlightedIndex = null
        return hooks.commitDisplayedIndex(engine, idx)
    }

    private fun prefetchVerticalTarget(
        engine: InputEngine,
        currentIdx: Int,
        deltaRows: Int,
        columns: Int,
        derived: DerivedKeyboardState
    ): Int? {
        var prefetched = 0
        while (hooks.candidateWindow.hasMore && prefetched < MAX_VERTICAL_PREFETCH_STEPS) {
            val prevSize = hooks.candidateWindow.items.size
            if (!hooks.candidateWindow.loadMore(engine) || hooks.candidateWindow.items.size <= prevSize) break
            prefetched++
            val displayed = hooks.buildDisplayedWindow(engine.state.value, derived)
            val target = CandidateGridGeometry.resolveVerticalTarget(
                texts = displayed.map { it.text },
                currentIndex = currentIdx,
                deltaRows = deltaRows,
                columns = columns
            )
            if (target != null) return target
        }
        return null
    }

    private fun currentHighlightedDisplayedIndex(displayed: List<WindowCandidateItem>): Int {
        val currentOverlay = highlightedIndex
        if (currentOverlay != null && currentOverlay in displayed.indices) return currentOverlay
        val existing = displayed.indexOfFirst { it.highlighted }
        return if (existing >= 0) existing else 0
    }

    private fun applyDisplayedHighlight(
        engine: InputEngine,
        targetIdx: Int,
        rawSnap: EngineSnapshot,
        derived: DerivedKeyboardState
    ) {
        val engineGlobalIdx = hooks.resolveDisplayedItemTarget(targetIdx, rawSnap, derived)
        if (engineGlobalIdx == null) {
            hooks.candidateWindow.focusPageForOverlay(engine, targetPage = 0)
            highlightedIndex = targetIdx
            lastCompositionKey = compositionKey(rawSnap)
        } else {
            highlightedIndex = null
            lastCompositionKey = null
            hooks.candidateWindow.setHighlightGlobalIndex(engine, engineGlobalIdx)
        }
    }

    private fun compositionKey(snapshot: EngineSnapshot): CompositionKey = CompositionKey(
        mode = snapshot.mode,
        variant = snapshot.variant,
        schemaId = snapshot.schemaId,
        preedit = snapshot.preedit,
        selectedSyllableIndex = snapshot.selectedSyllableIndex,
        syllables = snapshot.syllables,
        lockedSyllables = snapshot.lockedSyllables
    )

    private companion object {
        private const val MAX_NAV_PREFETCH_STEPS: Int = 4
        private const val MAX_VERTICAL_PREFETCH_STEPS: Int = 2
    }
}

@Suppress("LongParameterList")
internal fun resolveOverlayTargetEngineIndex(
    displayedIndex: Int,
    baseWindowItems: List<WindowCandidateItem>,
    rawSnap: EngineSnapshot,
    derived: DerivedKeyboardState,
    t9Overlay: T9EnglishOverlay,
    expressiveOverlay: ExpressiveCandidateOverlay,
    editorContext: dev.duoime.core.model.EditorContext,
    recentEmojis: List<String>,
    recentKaomoji: List<String>,
    englishSuppressed: Boolean
): Int? {
    val page0TriggerTexts = baseWindowItems.asSequence()
        .filter { it.pageIndex == 0 }
        .take(2)
        .map { it.text }
        .toList()
    val t9Items = t9Overlay.augmentWindowCandidates(baseWindowItems, rawSnap, derived, englishSuppressed)
    val exprSel = expressiveOverlay.resolveWindowSelection(
        globalIndex = displayedIndex,
        baseWindowItemsBeforeExpressive = t9Items,
        rawEngineSnap = rawSnap,
        derived = derived,
        editorContext = editorContext,
        recentEmojis = recentEmojis,
        recentKaomoji = recentKaomoji,
        page0TriggerTexts = page0TriggerTexts
    )
    if (exprSel !is ExpressiveOverlaySelection.ForwardToPrevious) return null
    if (derived.activeMode != InputMode.PINYIN_T9) return exprSel.index
    val t9Sel = t9Overlay.resolveWindowSelection(exprSel.index, baseWindowItems, rawSnap, derived, englishSuppressed)
    return (t9Sel as? T9OverlaySelection.ForwardToEngine)?.engineIndex
}
