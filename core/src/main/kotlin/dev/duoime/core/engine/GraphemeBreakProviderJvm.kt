// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.engine

import java.text.BreakIterator

/**
 * JVM/Android [GraphemeBreakProvider] delegating directly to platform `BreakIterator` to preserve
 * exact ICU/JDK grapheme cluster segmentation.
 */
internal object JvmGraphemeBreakProvider : GraphemeBreakProvider {
    override fun precedingBoundary(text: String, offset: Int): Int {
        if (offset <= 0 || text.isEmpty()) return 0
        val local = offset.coerceIn(0, text.length)
        val iterator = BreakIterator.getCharacterInstance().apply { setText(text) }
        val prev = iterator.preceding(local)
        return if (prev == BreakIterator.DONE) (local - 1).coerceAtLeast(0) else prev
    }

    override fun followingBoundary(text: String, offset: Int): Int {
        val len = text.length
        if (offset >= len || len == 0) return len
        val local = offset.coerceIn(0, len)
        val iterator = BreakIterator.getCharacterInstance().apply { setText(text) }
        val next = iterator.following(local)
        return if (next == BreakIterator.DONE) (local + 1).coerceAtMost(len) else next
    }
}

internal fun defaultPlatformGraphemeBreakProvider(): GraphemeBreakProvider = JvmGraphemeBreakProvider
