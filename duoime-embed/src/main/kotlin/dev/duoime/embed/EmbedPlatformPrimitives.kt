// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

private const val ASCII_CASE_DELTA: Int = 'a'.code - 'A'.code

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
    for (i in 0 until firstUpper) chars[i] = text[i]
    for (i in firstUpper until text.length) {
        val ch = text[i]
        chars[i] = if (ch in 'A'..'Z') (ch.code + ASCII_CASE_DELTA).toChar() else ch
    }
    return chars.concatToString()
}

/** Pure-Kotlin ASCII uppercasing (locale-independent equivalent of `uppercase(Locale.ROOT)`). */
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
