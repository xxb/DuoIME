// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.engine

import dev.duoime.core.util.codePointAtUtf16
import dev.duoime.core.util.utf16CharCount

/**
 * Pluggable grapheme-cluster boundary provider so [CursorNavigation] stays 100% pure Kotlin
 * while delegating to platform ICU/JDK `BreakIterator` on JVM/Android and a Unicode-aware
 * fallback on non-JVM targets.
 */
internal interface GraphemeBreakProvider {
    fun precedingBoundary(text: String, offset: Int): Int
    fun followingBoundary(text: String, offset: Int): Int
}

internal object GraphemeBreakProviders {
    val default: GraphemeBreakProvider = defaultPlatformGraphemeBreakProvider()
}

/**
 * Pure-Kotlin extended grapheme cluster boundary resolver handling CRLF, UTF-16 surrogate pairs,
 * combining marks, variation selectors, Fitzpatrick skin-tone modifiers, emoji ZWJ sequences,
 * keycap combining enclosing marks, and regional-indicator flag pairs.
 */
internal object PureKotlinGraphemeBreakProvider : GraphemeBreakProvider {
    private const val CR: Int = 0x000D
    private const val LF: Int = 0x000A
    private const val ZWJ: Int = 0x200D
    private const val COMBINING_KEYCAP: Int = 0x20E3
    private const val REGIONAL_START: Int = 0x1F1E6
    private const val REGIONAL_END: Int = 0x1F1FF
    private const val SKIN_TONE_START: Int = 0x1F3FB
    private const val SKIN_TONE_END: Int = 0x1F3FF
    private const val TAG_CHAR_START: Int = 0xE0020
    private const val TAG_CHAR_END: Int = 0xE007F

    override fun precedingBoundary(text: String, offset: Int): Int {
        if (offset <= 0 || text.isEmpty()) return 0
        val clamped = offset.coerceAtMost(text.length)
        var boundary = 0
        while (boundary < clamped) {
            val next = nextClusterEnd(text, boundary)
            if (next >= clamped) return boundary
            boundary = next
        }
        return boundary
    }

    override fun followingBoundary(text: String, offset: Int): Int {
        val len = text.length
        if (offset >= len || len == 0) return len
        val clamped = offset.coerceAtLeast(0)
        var boundary = 0
        while (boundary < len) {
            val next = nextClusterEnd(text, boundary)
            if (next > clamped) return next
            boundary = next
        }
        return len
    }

    private fun nextClusterEnd(text: String, start: Int): Int {
        val len = text.length
        if (start >= len) return len
        val firstCp = codePointAtUtf16(text, start)
        var idx = start + utf16CharCount(firstCp)
        if (firstCp == CR) {
            return if (idx < len && text[idx].code == LF) idx + 1 else idx
        }
        if (isControlCodePoint(firstCp)) {
            return idx
        }
        if (isRegionalIndicator(firstCp)) {
            if (idx < len && isRegionalIndicator(codePointAtUtf16(text, idx))) {
                idx += utf16CharCount(codePointAtUtf16(text, idx))
            }
            return consumeTrailingExtend(text, idx, baseIsPictographic = false)
        }
        return consumeTrailingExtend(text, idx, baseIsPictographic = isExtendedPictographicLike(firstCp))
    }

    private fun consumeTrailingExtend(text: String, startIdx: Int, baseIsPictographic: Boolean): Int {
        val len = text.length
        var idx = startIdx
        while (idx < len) {
            val cp = codePointAtUtf16(text, idx)
            when {
                cp == ZWJ -> {
                    idx += utf16CharCount(cp)
                    if (baseIsPictographic) {
                        idx = advancePastPictographicAfterZwj(text, idx)
                    }
                }
                isGraphemeExtend(cp) -> idx += utf16CharCount(cp)
                else -> return idx
            }
        }
        return idx
    }

    private fun advancePastPictographicAfterZwj(text: String, afterZwjIdx: Int): Int {
        if (afterZwjIdx >= text.length) return afterZwjIdx
        val joined = codePointAtUtf16(text, afterZwjIdx)
        return if (isExtendedPictographicLike(joined)) {
            afterZwjIdx + utf16CharCount(joined)
        } else {
            afterZwjIdx
        }
    }

    private fun isControlCodePoint(cp: Int): Boolean = cp in 0x0000..0x001F || cp in 0x007F..0x009F

    private fun isRegionalIndicator(cp: Int): Boolean = cp in REGIONAL_START..REGIONAL_END

    private fun isExtendedPictographicLike(cp: Int): Boolean = when (cp) {
        0x00A9,
        0x00AE,
        0x203C,
        0x2049,
        0x3030,
        0x303D,
        0x3297,
        0x3299 -> true
        in 0x2122..0x21AA,
        in 0x2300..0x27BF,
        in 0x2B00..0x2BFF,
        in 0x1F000..0x1FAFF -> true
        else -> false
    }

    private fun isGraphemeExtend(cp: Int): Boolean = isCombiningMark(cp) || isEmojiModifierOrSelector(cp)

    private fun isCombiningMark(cp: Int): Boolean = when (cp) {
        COMBINING_KEYCAP,
        0x05BF,
        0x05C1,
        0x05C2,
        0x05C4,
        0x05C5,
        0x05C7,
        0x0670 -> true
        in 0x0300..0x036F,
        in 0x0483..0x0489,
        in 0x0591..0x05BD,
        in 0x0610..0x061A,
        in 0x064B..0x065F,
        in 0x1AB0..0x1AFF,
        in 0x1DC0..0x1DFF,
        in 0x20D0..0x20FF,
        in 0xFE20..0xFE2F -> true
        else -> false
    }

    private fun isEmojiModifierOrSelector(cp: Int): Boolean = when (cp) {
        in 0xFE00..0xFE0F,
        in SKIN_TONE_START..SKIN_TONE_END,
        in 0xE0100..0xE01EF,
        in TAG_CHAR_START..TAG_CHAR_END -> true
        else -> false
    }
}
