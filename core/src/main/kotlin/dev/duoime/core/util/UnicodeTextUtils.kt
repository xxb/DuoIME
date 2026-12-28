// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.util

private const val HIGH_SURROGATE_MIN: Int = 0xD800
private const val LOW_SURROGATE_MIN: Int = 0xDC00
private const val SUPPLEMENTARY_MIN: Int = 0x10000
private const val ASCII_UPPER_TO_LOWER_DELTA: Int = 'a'.code - 'A'.code

private const val BASE64_PAD: Char = '='
private const val BASE64_INVALID: Int = -1
private const val BASE64_TABLE_SIZE: Int = 128

private val BASE64_STD_DECODE: IntArray = buildBase64DecodeTable(char62 = '+', char63 = '/')
private val BASE64_URL_DECODE: IntArray = buildBase64DecodeTable(char62 = '-', char63 = '_')

private fun buildBase64DecodeTable(char62: Char, char63: Char): IntArray =
    IntArray(BASE64_TABLE_SIZE) { BASE64_INVALID }.apply {
        for (c in 'A'..'Z') this[c.code] = c.code - 'A'.code
        for (c in 'a'..'z') this[c.code] = c.code - 'a'.code + 26
        for (c in '0'..'9') this[c.code] = c.code - '0'.code + 52
        this[char62.code] = 62
        this[char63.code] = 63
    }

/**
 * Pure-Kotlin ASCII lowercasing (locale-independent equivalent of `lowercase(Locale.ROOT)` for
 * ASCII identifiers, pinyin tokens, MIME types, and protocol keywords).
 */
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

/** Pure-Kotlin equivalent of `Character.codePointAt(text, index)`. */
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
 * Pure-Kotlin exact equivalent of `String.offsetByCodePoints(startIndex, codePointOffset)`
 * supporting forward and backward offsets across UTF-16 surrogate pairs and throwing
 * [IndexOutOfBoundsException] if [startIndex] or the stepped offset falls out of bounds.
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

/**
 * Pure-Kotlin Unicode RTL / Arabic-Number / Bidi-control detector used by cursor navigation to
 * preserve host visual bidi movement whenever RTL or explicit bidi formatting controls appear.
 */
internal fun isRtlOrBidiControlCodePoint(codePoint: Int): Boolean {
    if (codePoint < 0x0590) return false
    return when (codePoint) {
        in 0x0590..0x08FF -> true // Hebrew, Arabic (+ ALM U+061C & Arabic-Indic digits), Syriac, Thaana, NKo, Samaritan, Mandaic
        0x200F -> true // RIGHT-TO-LEFT MARK
        in 0x202A..0x202E -> true // LRE, RLE, PDF, LRO, RLO
        in 0x2066..0x2069 -> true // LRI, RLI, FSI, PDI
        in 0xFB1D..0xFDFF -> true // Hebrew & Arabic Presentation Forms-A
        in 0xFE70..0xFEFC -> true // Arabic Presentation Forms-B (excludes U+FEFF BOM)
        in 0x10800..0x10FFF -> true // Supplementary RTL scripts (Cypriot, Aramaic, Phoenician, etc.)
        in 0x1E800..0x1EFFF -> true // Mende Kikakui, Adlam, Siyaq, Arabic Mathematical Alphabetic Symbols
        else -> false
    }
}

/**
 * Pure-Kotlin RFC 4648 Base64 & Base64URL decoder enforcing [maxDecodedBytes] before allocation.
 * Accepts padded or unpadded tokens matching a single alphabet (standard `+/`, or URL-safe `-_`)
 * and returns `null` on invalid characters, invalid lengths, mixed alphabets, or size overflow.
 */
internal fun decodeBase64Strict(raw: String, maxDecodedBytes: Int): ByteArray? {
    if (raw.isEmpty() || maxDecodedBytes < 0) return null
    val isUrlSafe = '-' in raw || '_' in raw
    val table = if (isUrlSafe) BASE64_URL_DECODE else BASE64_STD_DECODE
    val padCount = countTrailingBase64Padding(raw) ?: return null
    val dataLen = raw.length - padCount
    val rem = dataLen % 4
    if (dataLen == 0 || rem == 1) return null
    val decodedLen = (dataLen / 4) * 3 + when (rem) {
        2 -> 1
        3 -> 2
        else -> 0
    }
    if (decodedLen > maxDecodedBytes) return null
    return decodeBase64Groups(raw, dataLen, decodedLen, table)
}

private fun countTrailingBase64Padding(raw: String): Int? {
    val padStart = raw.indexOf(BASE64_PAD)
    if (padStart < 0) return 0
    if (raw.length % 4 != 0) return null
    val padCount = raw.length - padStart
    if (padCount > 2) return null
    for (i in padStart until raw.length) {
        if (raw[i] != BASE64_PAD) return null
    }
    return padCount
}

private fun decodeBase64Groups(raw: String, dataLen: Int, decodedLen: Int, table: IntArray): ByteArray? {
    val out = ByteArray(decodedLen)
    var inIdx = 0
    var outIdx = 0
    val fullEnd = (dataLen / 4) * 4
    while (inIdx < fullEnd) {
        val a = decodeBase64Char(raw[inIdx], table)
        val b = decodeBase64Char(raw[inIdx + 1], table)
        val c = decodeBase64Char(raw[inIdx + 2], table)
        val d = decodeBase64Char(raw[inIdx + 3], table)
        if ((a or b or c or d) < 0) return null
        val triple = (a shl 18) or (b shl 12) or (c shl 6) or d
        out[outIdx++] = (triple shr 16).toByte()
        out[outIdx++] = (triple shr 8).toByte()
        out[outIdx++] = triple.toByte()
        inIdx += 4
    }
    return if (decodeBase64Tail(raw, inIdx, dataLen, out, outIdx, table)) out else null
}

@Suppress("LongParameterList")
private fun decodeBase64Tail(
    raw: String,
    startIdx: Int,
    dataLen: Int,
    out: ByteArray,
    outIdx: Int,
    table: IntArray
): Boolean {
    val rem = dataLen - startIdx
    if (rem == 0) return true
    val a = decodeBase64Char(raw[startIdx], table)
    val b = decodeBase64Char(raw[startIdx + 1], table)
    if ((a or b) < 0) return false
    if (rem == 2) {
        out[outIdx] = ((a shl 2) or (b shr 4)).toByte()
        return true
    }
    val c = decodeBase64Char(raw[startIdx + 2], table)
    if (c < 0) return false
    out[outIdx] = ((a shl 2) or (b shr 4)).toByte()
    out[outIdx + 1] = (((b and 0x0F) shl 4) or (c shr 2)).toByte()
    return true
}

private fun decodeBase64Char(ch: Char, table: IntArray): Int {
    val code = ch.code
    return if (code < BASE64_TABLE_SIZE) table[code] else BASE64_INVALID
}
