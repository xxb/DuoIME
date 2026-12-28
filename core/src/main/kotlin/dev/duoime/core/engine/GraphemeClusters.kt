// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.engine

/**
 * Pure-Kotlin grapheme-cluster utilities backed by the active platform [GraphemeBreakProvider]
 * (ICU/JDK `BreakIterator` on JVM/Android; UAX #29 fallback on non-JVM targets).
 */
public object GraphemeClusters {
    private const val GRAPHEME_SLICE_RADIUS: Int = 256

    /** Returns the number of extended grapheme clusters in [text] in a single O(N) pass. */
    public fun count(text: CharSequence): Int {
        if (text.isEmpty()) return 0
        return GraphemeBreakProviders.default.countClusters(text.toString())
    }

    /** Returns the UTF-16 index of the grapheme cluster boundary preceding [offset]. */
    public fun precedingBoundary(text: CharSequence, offset: Int): Int {
        if (offset <= 0 || text.isEmpty()) return 0
        val clamped = offset.coerceAtMost(text.length)
        val (slice, sliceStart) = graphemeSliceAround(text, clamped)
        val local = (clamped - sliceStart).coerceIn(0, slice.length)
        return sliceStart + GraphemeBreakProviders.default.precedingBoundary(slice, local)
    }

    /** Returns the UTF-16 index of the grapheme cluster boundary following [offset]. */
    public fun followingBoundary(text: CharSequence, offset: Int): Int {
        val len = text.length
        if (offset >= len || len == 0) return len
        val clamped = offset.coerceAtLeast(0)
        val (slice, sliceStart) = graphemeSliceAround(text, clamped)
        val local = (clamped - sliceStart).coerceIn(0, slice.length)
        return sliceStart + GraphemeBreakProviders.default.followingBoundary(slice, local)
    }

    private fun graphemeSliceAround(text: CharSequence, offset: Int): Pair<String, Int> {
        val len = text.length
        if (len <= GRAPHEME_SLICE_RADIUS * 2) {
            return text.toString() to 0
        }
        var start = (offset - GRAPHEME_SLICE_RADIUS).coerceAtLeast(0)
        while (start > 0 && text[start].isLowSurrogate()) {
            start--
        }
        var end = (offset + GRAPHEME_SLICE_RADIUS).coerceAtMost(len)
        while (end < len && text[end].isLowSurrogate()) {
            end++
        }
        return text.subSequence(start, end).toString() to start
    }
}
