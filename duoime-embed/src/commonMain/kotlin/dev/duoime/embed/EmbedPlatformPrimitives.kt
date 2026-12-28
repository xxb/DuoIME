// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

private const val ASCII_CASE_DELTA: Int = 'a'.code - 'A'.code

/** Pure-Kotlin ASCII-only (`A`..`Z` -> `a`..`z`) lowercasing for English tokens; non-ASCII chars are unchanged. */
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
    for (i in 0 until firstUpper) chars[i] = text[i]
    for (i in firstUpper until text.length) {
        val ch = text[i]
        chars[i] = if (ch in 'A'..'Z') (ch.code + ASCII_CASE_DELTA).toChar() else ch
    }
    return chars.concatToString()
}

/** Pure-Kotlin ASCII-only (`a`..`z` -> `A`..`Z`) uppercasing for English tokens; non-ASCII chars are unchanged. */
internal fun asciiUppercase(text: String): String {
    var firstLower = -1
    for (i in text.indices) {
        if (text[i] in 'a'..'z') {
            firstLower = i
            break
        }
    }
    if (firstLower < 0) return text
    val chars = CharArray(text.length)
    for (i in 0 until firstLower) chars[i] = text[i]
    for (i in firstLower until text.length) {
        val ch = text[i]
        chars[i] = if (ch in 'a'..'z') (ch.code - ASCII_CASE_DELTA).toChar() else ch
    }
    return chars.concatToString()
}

/** Pure-Kotlin equivalent of `Character.isISOControl(ch)`. */
internal fun isIsoControlChar(ch: Char): Boolean = ch.code in 0x0000..0x001F || ch.code in 0x007F..0x009F

/** Pure-Kotlin equivalent of `String.codePointCount(0, length)`. */
internal fun countUnicodeCodePoints(text: String): Int {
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

internal fun shouldResetComposingForSelection(
    isComposing: Boolean,
    newSelStart: Int,
    newSelEnd: Int,
    candidatesStart: Int,
    candidatesEnd: Int
): Boolean {
    if (!isComposing) return false
    if (candidatesStart < 0 || candidatesEnd < 0) return true
    val selOutsideStart = newSelStart < candidatesStart || newSelStart > candidatesEnd
    val selOutsideEnd = newSelEnd < candidatesStart || newSelEnd > candidatesEnd
    return selOutsideStart || selOutsideEnd
}
