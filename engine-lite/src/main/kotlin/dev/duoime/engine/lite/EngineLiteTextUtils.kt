// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.lite

private const val HIGH_SURROGATE_MIN: Int = 0xD800
private const val LOW_SURROGATE_MIN: Int = 0xDC00
private const val SUPPLEMENTARY_MIN: Int = 0x10000
private const val ASCII_UPPER_TO_LOWER_DELTA: Int = 'a'.code - 'A'.code

/** Pure-Kotlin ASCII lowercasing (locale-independent equivalent of `lowercase(Locale.ROOT)`). */
internal fun asciiLowercase(text: String): String {
    var firstUpper = -1
    for (i in text.indices) {
        if (text[i] in 'A'..'Z') {
            firstUpper = i
            break
        }
    }
    if (firstUpper < 0) return text
    val chars = CharArray(text.length)
    for (i in 0 until firstUpper) {
        chars[i] = text[i]
    }
    for (i in firstUpper until text.length) {
        val ch = text[i]
        chars[i] = if (ch in 'A'..'Z') (ch.code + ASCII_UPPER_TO_LOWER_DELTA).toChar() else ch
    }
    return chars.concatToString()
}

/** Pure-Kotlin equivalent of `String.codePointAt(index)`. */
internal fun codePointAtUtf16(text: CharSequence, index: Int): Int {
    val first = text[index]
    if (first.isHighSurrogate() && index + 1 < text.length) {
        val second = text[index + 1]
        if (second.isLowSurrogate()) {
            return SUPPLEMENTARY_MIN +
                ((first.code - HIGH_SURROGATE_MIN) shl 10) +
                (second.code - LOW_SURROGATE_MIN)
        }
    }
    return first.code
}

/** Pure-Kotlin equivalent of `Character.charCount(codePoint)`. */
internal fun utf16CharCount(codePoint: Int): Int = if (codePoint >= SUPPLEMENTARY_MIN) 2 else 1

/** Pure-Kotlin equivalent of `String.codePointCount(0, length)`. */
internal fun countCodePoints(text: CharSequence): Int {
    var count = 0
    var i = 0
    val len = text.length
    while (i < len) {
        val ch = text[i]
        i += if (ch.isHighSurrogate() && i + 1 < len && text[i + 1].isLowSurrogate()) 2 else 1
        count++
    }
    return count
}

/**
 * Pure-Kotlin exact equivalent of `CharSequence.offsetByCodePoints(startIndex, codePointOffset)`,
 * throwing [IndexOutOfBoundsException] if [startIndex] or the stepped offset falls out of bounds.
 */
internal fun utf16OffsetByCodePoints(text: CharSequence, startIndex: Int, codePointOffset: Int): Int {
    val len = text.length
    if (startIndex !in 0..len) {
        throw IndexOutOfBoundsException("startIndex $startIndex out of bounds for length $len")
    }
    var idx = startIndex
    var remaining = codePointOffset
    if (remaining >= 0) {
        while (remaining > 0 && idx < len) {
            val ch = text[idx]
            idx += if (ch.isHighSurrogate() && idx + 1 < len && text[idx + 1].isLowSurrogate()) 2 else 1
            remaining--
        }
    } else {
        while (remaining < 0 && idx > 0) {
            idx--
            if (text[idx].isLowSurrogate() && idx > 0 && text[idx - 1].isHighSurrogate()) {
                idx--
            }
            remaining++
        }
    }
    if (remaining != 0) {
        throw IndexOutOfBoundsException("codePointOffset $codePointOffset out of bounds from $startIndex (len=$len)")
    }
    return idx
}

/** Pure-Kotlin equivalent of `Character.isISOControl(ch)`. */
internal fun isIsoControlChar(ch: Char): Boolean = ch.code in 0x0000..0x001F || ch.code in 0x007F..0x009F
