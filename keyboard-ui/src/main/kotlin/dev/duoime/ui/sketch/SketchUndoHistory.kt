/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 ShellDeck Contributors
 * Adapted for DuoIME
 */
package dev.duoime.ui.sketch

import androidx.compose.runtime.Immutable
import dev.duoime.core.sketch.SketchStroke

internal const val DEFAULT_SKETCH_UNDO_LIMIT = 30

/**
 * Immutable snapshot stored in [SketchUndoHistory], pairing strokes with the locked blank-canvas
 * aspect ratio active at that point in history.
 */
@Immutable
internal data class SketchUndoSnapshot(
    val strokes: List<SketchStroke>,
    val blankCanvasAspect: Float? = null
)

/**
 * Bounded multi-step undo stack storing immutable [SketchUndoSnapshot] entries.
 */
internal class SketchUndoHistory(
    private val maxDepth: Int = DEFAULT_SKETCH_UNDO_LIMIT
) {
    private val snapshots = ArrayDeque<SketchUndoSnapshot>()

    val canUndo: Boolean
        get() = snapshots.isNotEmpty()

    val size: Int
        get() = snapshots.size

    fun pushSnapshot(strokes: List<SketchStroke>, blankCanvasAspect: Float? = null) {
        pushSnapshot(SketchUndoSnapshot(strokes = strokes.toList(), blankCanvasAspect = blankCanvasAspect))
    }

    fun pushSnapshot(snapshot: SketchUndoSnapshot) {
        val copy = snapshot.copy(strokes = snapshot.strokes.toList())
        if (snapshots.lastOrNull() == copy) return
        val cap = maxDepth.coerceAtLeast(1)
        while (snapshots.size >= cap) {
            snapshots.removeFirst()
        }
        snapshots.addLast(copy)
    }

    fun popSnapshot(): SketchUndoSnapshot? = snapshots.removeLastOrNull()

    /**
     * Filters every stored snapshot by [predicate] (e.g. stripping transient `HANDWRITING` strokes),
     * deduplicates consecutive identical [SketchUndoSnapshot] entries, and trims trailing
     * [SketchUndoSnapshot] entries equal to the post-filter snapshot (including
     * [currentBlankCanvasAspect]) so subsequent Undo never resurrects removed strokes or performs
     * a no-op.
     */
    fun filterStrokes(
        predicate: (SketchStroke) -> Boolean,
        currentStrokes: List<SketchStroke>,
        currentBlankCanvasAspect: Float? = null
    ) {
        val compacted = ArrayList<SketchUndoSnapshot>(snapshots.size)
        for (snap in snapshots) {
            val filtered = snap.strokes.filter(predicate)
            val aspect = if (filtered.isEmpty()) null else snap.blankCanvasAspect
            val next = SketchUndoSnapshot(strokes = filtered, blankCanvasAspect = aspect)
            if (compacted.lastOrNull() != next) {
                compacted.add(next)
            }
        }
        val currentSnapshot = SketchUndoSnapshot(
            strokes = currentStrokes,
            blankCanvasAspect = if (currentStrokes.isEmpty()) null else currentBlankCanvasAspect
        )
        while (compacted.isNotEmpty() && compacted.last() == currentSnapshot) {
            compacted.removeAt(compacted.lastIndex)
        }
        snapshots.clear()
        snapshots.addAll(compacted)
    }

    fun clear() {
        snapshots.clear()
    }
}
