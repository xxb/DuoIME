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
 * Sorted inclusive `[start, end]` ranges for Unicode 15.0 `R`, `AL`, `AN` bidi classes plus
 * explicit bidi embedding/override/isolate controls (`U+202A..U+202E`, `U+2066..U+2069`).
 * Excludes non-RTL characters inside RTL blocks such as `U+060C` (Arabic comma, `CS`) and
 * `U+06F0..U+06F9` (Extended Arabic-Indic digits, `EN`).
 */
private val RTL_AND_BIDI_RANGES: IntArray = intArrayOf(
    0x05BE, 0x05BE, 0x05C0, 0x05C0, 0x05C3, 0x05C3, 0x05C6, 0x05C6, 0x05D0, 0x05EA, 0x05EF, 0x05F4,
    0x0600, 0x0605, 0x0608, 0x0608, 0x060B, 0x060B, 0x060D, 0x060D, 0x061B, 0x064A, 0x0660, 0x0669,
    0x066B, 0x066F, 0x0671, 0x06D5, 0x06DD, 0x06DD, 0x06E5, 0x06E6, 0x06EE, 0x06EF, 0x06FA, 0x070D,
    0x070F, 0x0710, 0x0712, 0x072F, 0x074D, 0x07A5, 0x07B1, 0x07B1, 0x07C0, 0x07EA, 0x07F4, 0x07F5,
    0x07FA, 0x07FA, 0x07FE, 0x0815, 0x081A, 0x081A, 0x0824, 0x0824, 0x0828, 0x0828, 0x0830, 0x083E,
    0x0840, 0x0858, 0x085E, 0x085E, 0x0860, 0x086A, 0x0870, 0x088E, 0x0890, 0x0891, 0x08A0, 0x08C9,
    0x08E2, 0x08E2, 0x200F, 0x200F, 0x202A, 0x202E, 0x2066, 0x2069, 0xFB1D, 0xFB1D, 0xFB1F, 0xFB28,
    0xFB2A, 0xFB36, 0xFB38, 0xFB3C, 0xFB3E, 0xFB3E, 0xFB40, 0xFB41, 0xFB43, 0xFB44, 0xFB46, 0xFBC2,
    0xFBD3, 0xFD3D, 0xFD50, 0xFD8F, 0xFD92, 0xFDC7, 0xFDF0, 0xFDFC, 0xFE70, 0xFE74, 0xFE76, 0xFEFC,
    0x10800, 0x10805, 0x10808, 0x10808, 0x1080A, 0x10835, 0x10837, 0x10838, 0x1083C, 0x1083C,
    0x1083F, 0x10855, 0x10857, 0x1089E, 0x108A7, 0x108AF, 0x108E0, 0x108F2, 0x108F4, 0x108F5,
    0x108FB, 0x1091B, 0x10920, 0x10939, 0x1093F, 0x1093F, 0x10980, 0x109B7, 0x109BC, 0x109CF,
    0x109D2, 0x10A00, 0x10A10, 0x10A13, 0x10A15, 0x10A17, 0x10A19, 0x10A35, 0x10A40, 0x10A48,
    0x10A50, 0x10A58, 0x10A60, 0x10A9F, 0x10AC0, 0x10AE4, 0x10AEB, 0x10AF6, 0x10B00, 0x10B35,
    0x10B40, 0x10B55, 0x10B58, 0x10B72, 0x10B78, 0x10B91, 0x10B99, 0x10B9C, 0x10BA9, 0x10BAF,
    0x10C00, 0x10C48, 0x10C80, 0x10CB2, 0x10CC0, 0x10CF2, 0x10CFA, 0x10D23, 0x10D30, 0x10D39,
    0x10E60, 0x10E7E, 0x10E80, 0x10EA9, 0x10EAD, 0x10EAD, 0x10EB0, 0x10EB1, 0x10F00, 0x10F27,
    0x10F30, 0x10F45, 0x10F51, 0x10F59, 0x10F70, 0x10F81, 0x10F86, 0x10F89, 0x10FB0, 0x10FCB,
    0x10FE0, 0x10FF6, 0x1E800, 0x1E8C4, 0x1E8C7, 0x1E8CF, 0x1E900, 0x1E943, 0x1E94B, 0x1E94B,
    0x1E950, 0x1E959, 0x1E95E, 0x1E95F, 0x1EC71, 0x1ECB4, 0x1ED01, 0x1ED3D, 0x1EE00, 0x1EE03,
    0x1EE05, 0x1EE1F, 0x1EE21, 0x1EE22, 0x1EE24, 0x1EE24, 0x1EE27, 0x1EE27, 0x1EE29, 0x1EE32,
    0x1EE34, 0x1EE37, 0x1EE39, 0x1EE39, 0x1EE3B, 0x1EE3B, 0x1EE42, 0x1EE42, 0x1EE47, 0x1EE47,
    0x1EE49, 0x1EE49, 0x1EE4B, 0x1EE4B, 0x1EE4D, 0x1EE4F, 0x1EE51, 0x1EE52, 0x1EE54, 0x1EE54,
    0x1EE57, 0x1EE57, 0x1EE59, 0x1EE59, 0x1EE5B, 0x1EE5B, 0x1EE5D, 0x1EE5D, 0x1EE5F, 0x1EE5F,
    0x1EE61, 0x1EE62, 0x1EE64, 0x1EE64, 0x1EE67, 0x1EE6A, 0x1EE6C, 0x1EE72, 0x1EE74, 0x1EE77,
    0x1EE79, 0x1EE7C, 0x1EE7E, 0x1EE7E, 0x1EE80, 0x1EE89, 0x1EE8B, 0x1EE9B, 0x1EEA1, 0x1EEA3,
    0x1EEA5, 0x1EEA9, 0x1EEAB, 0x1EEBB
)

/**
 * Pure-Kotlin Unicode RTL / Arabic-Number / Bidi-control detector used by cursor navigation to
 * preserve host visual bidi movement whenever RTL or explicit bidi formatting controls appear.
 */
internal fun isRtlOrBidiControlCodePoint(codePoint: Int): Boolean {
    if (codePoint < 0x05BE) return false
    var lo = 0
    var hi = (RTL_AND_BIDI_RANGES.size ushr 1) - 1
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        val base = mid shl 1
        val start = RTL_AND_BIDI_RANGES[base]
        val end = RTL_AND_BIDI_RANGES[base + 1]
        when {
            codePoint < start -> hi = mid - 1
            codePoint > end -> lo = mid + 1
            else -> return true
        }
    }
    return false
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
