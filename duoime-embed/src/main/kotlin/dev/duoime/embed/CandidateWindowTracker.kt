// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.InputEngine
import dev.duoime.core.model.CandidateGridGeometry
import dev.duoime.core.model.CandidateItem
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.KeyProcessResult
import dev.duoime.core.model.WindowCandidateItem

internal enum class VerticalNavResult {
    MOVED,
    AT_TOP_BOUNDARY,
    AT_BOTTOM_BOUNDARY,
    NO_OP
}

/**
 * Pure-Kotlin sorted `Int -> List<CandidateItem>` map preserving exact ascending-key ordering and
 * O(1) `lastKey()` semantics of `TreeMap` for the small page window (`<= 32` pages).
 */
internal class SortedIntPageMap<V> {
    internal data class Entry<V>(
        val key: Int,
        var value: V
    )

    private val entries = ArrayList<Entry<V>>(8)

    val size: Int
        get() = entries.size

    fun isEmpty(): Boolean = entries.isEmpty()

    fun clear() {
        entries.clear()
    }

    fun lastKey(): Int {
        if (entries.isEmpty()) throw NoSuchElementException("SortedIntPageMap is empty")
        return entries[entries.lastIndex].key
    }

    operator fun get(key: Int): V? {
        val idx = findIndex(key)
        return if (idx >= 0) entries[idx].value else null
    }

    operator fun set(key: Int, value: V) {
        val idx = findIndex(key)
        if (idx >= 0) {
            entries[idx].value = value
        } else {
            entries.add(-(idx + 1), Entry(key, value))
        }
    }

    operator fun iterator(): Iterator<Entry<V>> = entries.iterator()

    private fun findIndex(key: Int): Int {
        var lo = 0
        var hi = entries.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val midKey = entries[mid].key
            when {
                midKey < key -> lo = mid + 1
                midKey > key -> hi = mid - 1
                else -> return mid
            }
        }
        return -(lo + 1)
    }
}

/**
 * Pure-Kotlin multi-page candidate accumulator layered cleanly on top of the existing [InputEngine]
 * `page(forward)` + `selectCandidate(indexOnPage)` contract (zero changes to [InputEngine]).
 *
 * - Accumulates consecutive pages into [items] for smooth horizontal scrolling (`CandidatePaging.SCROLL`).
 * - Restores the backing engine page to its previous position after [loadMore] so `KeyAction.Space`
 *   always commits the primary candidate on page 0 rather than a pre-fetched trailing page.
 * - Tracks explicit local candidate highlight navigation (2D horizontal/vertical, sub-page, and
 *   page stepping) while preserving backwards-compatible engine highlight sync when idle.
 * - Steps `engine.page(...)` cleanly to `target.pageIndex` before delegating [selectWindowCandidate].
 */
internal class CandidateWindowTracker(
    private val maxPages: Int = MAX_WINDOW_PAGES
) {
    private data class CompositionKey(
        val mode: InputMode,
        val variant: ChineseVariant,
        val schemaId: String,
        val preedit: String,
        val selectedSyllableIndex: Int,
        val syllables: List<String>,
        val lockedSyllables: List<String>
    )

    private val pages = SortedIntPageMap<List<CandidateItem>>()
    private var lastKey: CompositionKey? = null
    private var exhausted: Boolean = false
    private var highlightedPageIndex: Int = 0
    private var highlightedIndexOnPage: Int = 0
    private var localHighlightActive: Boolean = false

    var items: List<WindowCandidateItem> = emptyList()
        private set

    var hasMore: Boolean = false
        private set

    val hasLocalHighlight: Boolean
        get() = localHighlightActive && items.isNotEmpty()

    val highlightedGlobalIndex: Int
        get() = items.indexOfFirst { it.highlighted }

    fun clearLocalHighlight() {
        localHighlightActive = false
    }

    /**
     * Projects local candidate highlight onto [base] so `CandidatePaging.PAGED`, `SCROLL`, and
     * expanded `DuoCandidatePanel` render the exact same highlighted item.
     */
    fun effectiveSnapshot(base: EngineSnapshot): EngineSnapshot {
        if (!localHighlightActive || items.isEmpty()) return base
        if (highlightedPageIndex != base.pageIndex) return base
        if (highlightedIndexOnPage !in base.candidates.indices) return base
        return if (base.highlightedIndex == highlightedIndexOnPage) {
            base
        } else {
            base.copy(highlightedIndex = highlightedIndexOnPage)
        }
    }

    fun syncWithSnapshot(snapshot: EngineSnapshot, forceReset: Boolean = false) {
        if (!snapshot.isComposing && snapshot.candidates.isEmpty()) {
            reset()
            return
        }
        val key = compositionKey(snapshot)
        if (forceReset || key != lastKey || pages.isEmpty()) {
            resetForSnapshot(snapshot, key)
        } else {
            mergeSameCompositionSnapshot(snapshot)
        }
    }

    private fun resetForSnapshot(snapshot: EngineSnapshot, key: CompositionKey) {
        pages.clear()
        lastKey = key
        exhausted = false
        localHighlightActive = false
        highlightedPageIndex = snapshot.pageIndex
        highlightedIndexOnPage = snapshot.highlightedIndex
        if (snapshot.candidates.isNotEmpty()) {
            pages[snapshot.pageIndex] = snapshot.candidates
        }
        hasMore = snapshot.hasNextPage && pages.size < maxPages
        rebuildItems()
    }

    private fun mergeSameCompositionSnapshot(snapshot: EngineSnapshot) {
        val highlightChanged = adoptEngineHighlightIfNotLocal(snapshot)
        if (snapshot.candidates.isEmpty()) {
            if (highlightChanged) rebuildItems()
            return
        }
        pages[snapshot.pageIndex] = snapshot.candidates
        if (snapshot.pageIndex >= pages.lastKey()) {
            hasMore = !exhausted && snapshot.hasNextPage && pages.size < maxPages
        }
        if (localHighlightActive && !hasTrackedHighlightInPages()) {
            localHighlightActive = false
            highlightedPageIndex = snapshot.pageIndex
            highlightedIndexOnPage = snapshot.highlightedIndex
        }
        rebuildItems()
    }

    private fun adoptEngineHighlightIfNotLocal(snapshot: EngineSnapshot): Boolean {
        if (localHighlightActive) return false
        val changed = highlightedPageIndex != snapshot.pageIndex ||
            highlightedIndexOnPage != snapshot.highlightedIndex
        highlightedPageIndex = snapshot.pageIndex
        highlightedIndexOnPage = snapshot.highlightedIndex
        return changed
    }

    fun loadMore(engine: InputEngine): Boolean {
        if (!hasMore || pages.isEmpty()) return false
        val restorePage = engine.state.value.pageIndex
        val highestLoaded = pages.lastKey()
        if (!stepEngineToPage(engine, highestLoaded)) {
            exhausted = true
            hasMore = false
            stepEngineToPage(engine, restorePage)
            return if (localHighlightActive) false else refreshHighlightFrom(engine.state.value, forceRebuild = false)
        }
        val paged = engine.page(forward = true)
        val nextSnap = engine.state.value
        val added = if (paged && nextSnap.pageIndex > highestLoaded && nextSnap.candidates.isNotEmpty()) {
            pages[nextSnap.pageIndex] = nextSnap.candidates
            hasMore = nextSnap.hasNextPage && pages.size < maxPages
            if (!hasMore) exhausted = true
            true
        } else {
            exhausted = true
            hasMore = false
            false
        }
        // Keep the backing engine on its prior page (e.g. page 0) so Space always commits primary.
        stepEngineToPage(engine, restorePage)
        if (localHighlightActive) {
            if (added) rebuildItems()
            return added
        }
        val highlightChanged = refreshHighlightFrom(engine.state.value, forceRebuild = added)
        return added || highlightChanged
    }

    fun prefetchAtLeast(engine: InputEngine, minItems: Int = 32, maxLoadSteps: Int = 6): Boolean {
        if (minItems <= 0 || maxLoadSteps <= 0) return false
        var changed = false
        var steps = 0
        while (items.size < minItems && hasMore && steps < maxLoadSteps) {
            val prevSize = items.size
            val prevHasMore = hasMore
            if (!loadMore(engine)) {
                if (hasMore != prevHasMore) changed = true
                break
            }
            changed = true
            steps++
            if (items.size <= prevSize) break
        }
        return changed
    }

    fun moveHighlightHorizontal(engine: InputEngine, delta: Int): Boolean {
        if (items.isEmpty() || delta == 0) return false
        val currentIdx = currentHighlightedIndexOrZero()
        val desiredIdx = currentIdx + delta
        var prefetched = 0
        while (desiredIdx >= items.size && hasMore && prefetched < MAX_NAV_PREFETCH_STEPS) {
            val prevSize = items.size
            if (!loadMore(engine) || items.size <= prevSize) break
            prefetched++
        }
        val targetIdx = desiredIdx.coerceIn(0, items.lastIndex)
        return setHighlightGlobalIndex(engine, targetIdx)
    }

    fun moveHighlightVertical(engine: InputEngine, deltaRows: Int, columns: Int): VerticalNavResult {
        if (items.isEmpty() || deltaRows == 0) return VerticalNavResult.NO_OP
        val currentIdx = currentHighlightedIndexOrZero()
        var target = CandidateGridGeometry.resolveVerticalTarget(
            texts = items.map { it.text },
            currentIndex = currentIdx,
            deltaRows = deltaRows,
            columns = columns
        )
        if (target == null && deltaRows > 0 && hasMore) {
            var prefetched = 0
            while (target == null && hasMore && prefetched < MAX_VERTICAL_PREFETCH_STEPS) {
                val prevSize = items.size
                if (!loadMore(engine) || items.size <= prevSize) break
                prefetched++
                target = CandidateGridGeometry.resolveVerticalTarget(
                    texts = items.map { it.text },
                    currentIndex = currentIdx,
                    deltaRows = deltaRows,
                    columns = columns
                )
            }
        }
        if (target == null) {
            return if (deltaRows < 0) VerticalNavResult.AT_TOP_BOUNDARY else VerticalNavResult.AT_BOTTOM_BOUNDARY
        }
        setHighlightGlobalIndex(engine, target)
        return VerticalNavResult.MOVED
    }

    fun stepSubPage(engine: InputEngine, forward: Boolean, step: Int): Boolean =
        moveHighlightHorizontal(engine, if (forward) step else -step)

    fun stepPage(engine: InputEngine, forward: Boolean): Boolean {
        if (items.isEmpty()) {
            if (!engine.page(forward)) return false
            syncWithSnapshot(engine.state.value)
            return true
        }
        if (engine.state.value.pageIndex != highlightedPageIndex) {
            stepEngineToPage(engine, highlightedPageIndex)
        }
        if (!engine.page(forward)) return false
        val snap = engine.state.value
        if (snap.candidates.isNotEmpty()) {
            pages[snap.pageIndex] = snap.candidates
            val highestPage = pages.lastKey()
            if (snap.pageIndex >= highestPage) {
                hasMore = !exhausted && snap.hasNextPage && pages.size < maxPages
            }
        }
        highlightedPageIndex = snap.pageIndex
        highlightedIndexOnPage = snap.highlightedIndex.coerceIn(0, (snap.candidates.size - 1).coerceAtLeast(0))
        localHighlightActive = true
        rebuildItems()
        return true
    }

    fun commitHighlighted(engine: InputEngine): KeyProcessResult {
        if (items.isEmpty()) return KeyProcessResult.PassThrough
        val targetIdx = currentHighlightedIndexOrZero()
        return selectWindowCandidate(engine, targetIdx)
    }

    fun selectWindowCandidate(engine: InputEngine, globalIndex: Int): KeyProcessResult {
        val target = items.getOrNull(globalIndex) ?: return KeyProcessResult.PassThrough
        if (!stepEngineToPage(engine, target.pageIndex)) {
            return KeyProcessResult.PassThrough
        }
        val result = engine.selectCandidate(target.indexOnPage)
        syncWithSnapshot(engine.state.value, forceReset = true)
        return result
    }

    fun reset() {
        pages.clear()
        lastKey = null
        exhausted = false
        localHighlightActive = false
        highlightedPageIndex = 0
        highlightedIndexOnPage = 0
        items = emptyList()
        hasMore = false
    }

    private fun currentHighlightedIndexOrZero(): Int {
        val current = items.indexOfFirst { it.highlighted }
        return if (current >= 0) current else 0
    }

    private fun hasTrackedHighlightInPages(): Boolean {
        val pageItems = pages[highlightedPageIndex] ?: return false
        return pageItems.any { it.indexOnPage == highlightedIndexOnPage }
    }

    fun focusPageForOverlay(engine: InputEngine, targetPage: Int = 0) {
        if (engine.state.value.pageIndex != targetPage) {
            stepEngineToPage(engine, targetPage)
        }
        localHighlightActive = false
    }

    internal fun setHighlightGlobalIndex(engine: InputEngine, globalIndex: Int): Boolean {
        val target = items.getOrNull(globalIndex) ?: return false
        val changed = !localHighlightActive ||
            target.pageIndex != highlightedPageIndex ||
            target.indexOnPage != highlightedIndexOnPage
        if (engine.state.value.pageIndex != target.pageIndex) {
            stepEngineToPage(engine, target.pageIndex)
        }
        highlightedPageIndex = target.pageIndex
        highlightedIndexOnPage = target.indexOnPage
        localHighlightActive = true
        rebuildItems()
        return changed
    }

    private fun refreshHighlightFrom(snapshot: EngineSnapshot, forceRebuild: Boolean): Boolean {
        val changed = highlightedPageIndex != snapshot.pageIndex ||
            highlightedIndexOnPage != snapshot.highlightedIndex
        highlightedPageIndex = snapshot.pageIndex
        highlightedIndexOnPage = snapshot.highlightedIndex
        if (forceRebuild || changed) {
            rebuildItems()
        }
        return changed
    }

    private fun stepEngineToPage(engine: InputEngine, targetPage: Int): Boolean {
        var safety = 0
        while (engine.state.value.pageIndex != targetPage && safety++ < maxPages + 2) {
            val forward = targetPage > engine.state.value.pageIndex
            if (!engine.page(forward)) return false
        }
        return engine.state.value.pageIndex == targetPage
    }

    private fun rebuildItems() {
        val built = ArrayList<WindowCandidateItem>()
        var globalIdx = 0
        for ((pageIdx, pageItems) in pages) {
            for (cand in pageItems) {
                built.add(
                    WindowCandidateItem(
                        globalIndex = globalIdx++,
                        pageIndex = pageIdx,
                        indexOnPage = cand.indexOnPage,
                        text = cand.text,
                        comment = cand.comment,
                        highlighted = pageIdx == highlightedPageIndex && cand.indexOnPage == highlightedIndexOnPage
                    )
                )
            }
        }
        items = built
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

    companion object {
        const val MAX_WINDOW_PAGES: Int = 32
        private const val MAX_NAV_PREFETCH_STEPS: Int = 4
        private const val MAX_VERTICAL_PREFETCH_STEPS: Int = 2
    }
}
