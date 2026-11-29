/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 ShellDeck Contributors
 * Adapted for DuoIME
 */
package dev.duoime.ui.sketch

import dev.duoime.core.sketch.SketchStroke

internal const val DEFAULT_SKETCH_UNDO_LIMIT = 30

/**
 * Bounded multi-step undo stack storing immutable stroke list snapshots.
 */
class SketchUndoHistory(
    private val maxDepth: Int = DEFAULT_SKETCH_UNDO_LIMIT
) {
    private val snapshots = ArrayDeque<List<SketchStroke>>()

    val canUndo: Boolean
        get() = snapshots.isNotEmpty()

    val size: Int
        get() = snapshots.size

    fun pushSnapshot(strokes: List<SketchStroke>) {
        val copy = strokes.toList()
        if (snapshots.lastOrNull() == copy) return
        val cap = maxDepth.coerceAtLeast(1)
        while (snapshots.size >= cap) {
            snapshots.removeFirst()
        }
        snapshots.addLast(copy)
    }

    fun popSnapshot(): List<SketchStroke>? = snapshots.removeLastOrNull()

    fun clear() {
        snapshots.clear()
    }
}
