// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.rime

import java.text.Normalizer

/**
 * Pure-JVM decoder projecting T9 digit buffers (`2..9` + explicit `'`) into human-readable
 * Pinyin syllables aligned with the highlighted candidate's dictionary spelling comment when
 * available, falling back to deterministic DP segmentation over [T9PinyinSyllableTable] so raw
 * T9 digits (`2..9`) never surface in `EngineSnapshot.preedit`.
 */
internal object T9PreeditDecoder {
    private const val MAX_SYLLABLE_LENGTH: Int = 6
    private const val COST_EXACT_MULTI: Int = 10
    private const val COST_EXACT_SINGLE: Int = 18
    private const val COST_TRAILING_PREFIX: Int = 85
    private const val COST_SINGLE_FALLBACK_TAIL: Int = 95
    private const val COST_SINGLE_FALLBACK_MID: Int = 320
    private val COMBINING_MARKS_REGEX: Regex = Regex("\\p{Mn}+")

    private data class DecodePath(
        val cost: Int,
        val prefixCount: Int,
        val tokens: List<String>
    )

    fun defaultLetterForDigit(digit: Char): Char? = when (digit) {
        '2' -> 'a'
        '3' -> 'd'
        '4' -> 'g'
        '5' -> 'j'
        '6' -> 'm'
        '7' -> 'p'
        '8' -> 't'
        '9' -> 'w'
        else -> null
    }

    fun formatTail(
        rawDigits: String,
        lockedSyllables: List<String>,
        lockedCursorIndex: Int,
        highlightedComment: String? = null
    ): String {
        if (rawDigits.isEmpty()) return ""
        val trailingDelimiter = rawDigits.endsWith('\'')
        val safeCursor = lockedCursorIndex.coerceIn(0, rawDigits.length)
        val unlockedTail = rawDigits.substring(safeCursor).trim('\'')
        val parts = ArrayList<String>(lockedSyllables.size + 4)
        parts.addAll(lockedSyllables)
        if (unlockedTail.isNotEmpty()) {
            appendDecodedUnlockedTail(unlockedTail, lockedSyllables, highlightedComment, parts)
        }
        val joined = parts.joinToString("'")
        return if (trailingDelimiter && joined.isNotEmpty()) "$joined'" else joined
    }

    fun decodeMixedAsciiTail(asciiTail: String): String {
        val trimmed = asciiTail.trim()
        if (trimmed.isEmpty()) return ""
        val trailingDelimiter = trimmed.endsWith('\'')
        val parts = ArrayList<String>(4)
        for (rawPart in trimmed.split('\'', ' ')) {
            val part = rawPart.trim().lowercase()
            if (part.isEmpty()) continue
            if (part.all { it in '2'..'9' }) {
                parts.addAll(decodeDigitsToSyllables(part))
            } else {
                parts.add(replaceRemainingDigits(part))
            }
        }
        val joined = parts.joinToString("'")
        return if (trailingDelimiter && joined.isNotEmpty()) "$joined'" else joined
    }

    fun decodeDigitsToSyllables(digits: String): List<String> {
        val clean = digits.filter { it in '2'..'9' }
        val len = clean.length
        if (len == 0) return emptyList()
        val best = arrayOfNulls<DecodePath>(len + 1)
        best[len] = DecodePath(cost = 0, prefixCount = 0, tokens = emptyList())
        for (i in len - 1 downTo 0) {
            best[i] = pickBestDecodeStep(clean, i, len, best)
        }
        return best[0]?.tokens.orEmpty()
    }

    fun parseAlphabeticCommentSyllables(comment: String?): List<String> {
        if (comment.isNullOrBlank()) return emptyList()
        val normalized = Normalizer.normalize(comment.lowercase(), Normalizer.Form.NFD)
            .replace('ü', 'v')
            .replace("u\u0308", "v")
            .replace(COMBINING_MARKS_REGEX, "")
        val out = ArrayList<String>(4)
        for (raw in normalized.split(' ', '\'', '\t')) {
            val token = raw.trim()
            if (token.isNotEmpty() && token.all { it in 'a'..'z' }) {
                out.add(token)
            }
        }
        return out
    }

    private fun appendDecodedUnlockedTail(
        unlockedTail: String,
        lockedSyllables: List<String>,
        highlightedComment: String?,
        out: MutableList<String>
    ) {
        val commentSyllables = parseAlphabeticCommentSyllables(highlightedComment)
        val tailComment = stripLockedPrefix(commentSyllables, lockedSyllables)
        val chunks = unlockedTail.split('\'').filter { it.isNotEmpty() }
        var commentIdx = 0
        for ((chunkIdx, chunk) in chunks.withIndex()) {
            val isLastChunk = chunkIdx == chunks.lastIndex
            val (consumedPos, nextCommentIdx) = alignChunkWithComment(
                chunk = chunk,
                isLastChunk = isLastChunk,
                commentSyllables = tailComment,
                startCommentIdx = commentIdx,
                out = out
            )
            commentIdx = nextCommentIdx
            if (consumedPos < chunk.length) {
                out.addAll(decodeDigitsToSyllables(chunk.substring(consumedPos)))
            }
        }
    }

    private fun alignChunkWithComment(
        chunk: String,
        isLastChunk: Boolean,
        commentSyllables: List<String>,
        startCommentIdx: Int,
        out: MutableList<String>
    ): Pair<Int, Int> {
        var pos = 0
        var cIdx = startCommentIdx
        while (pos < chunk.length && cIdx < commentSyllables.size) {
            val syl = commentSyllables[cIdx]
            val sylDigits = T9PinyinSyllableTable.toT9Digits(syl)
            val rem = chunk.substring(pos)
            when {
                sylDigits.isNotEmpty() && rem.startsWith(sylDigits) -> {
                    out.add(syl)
                    pos += sylDigits.length
                    cIdx++
                }
                isLastChunk && sylDigits.isNotEmpty() && sylDigits.startsWith(rem) -> {
                    out.add(syl.take(rem.length))
                    pos = chunk.length
                    cIdx++
                }
                else -> return pos to commentSyllables.size
            }
        }
        return pos to cIdx
    }

    private fun stripLockedPrefix(commentSyllables: List<String>, lockedSyllables: List<String>): List<String> {
        if (lockedSyllables.isEmpty() || commentSyllables.size < lockedSyllables.size) {
            return commentSyllables
        }
        for (i in lockedSyllables.indices) {
            if (commentSyllables[i] != lockedSyllables[i]) {
                return commentSyllables
            }
        }
        return commentSyllables.subList(lockedSyllables.size, commentSyllables.size)
    }

    private fun pickBestDecodeStep(digits: String, i: Int, len: Int, best: Array<DecodePath?>): DecodePath {
        val candidates = ArrayList<DecodePath>(6)
        collectExactMultiDigitCandidates(digits, i, len, best, candidates)
        exactSingleDigitCandidate(digits, i, best)?.let(candidates::add)
        trailingPrefixCandidate(digits, i, len)?.let(candidates::add)
        fallbackSingleDigitCandidate(digits, i, len, best)?.let(candidates::add)
        var winner: DecodePath? = null
        for (candidate in candidates) {
            if (winner == null || isBetterPath(candidate, winner)) {
                winner = candidate
            }
        }
        return winner ?: DecodePath(COST_SINGLE_FALLBACK_MID, 1, listOf(replaceRemainingDigits(digits.substring(i))))
    }

    private fun collectExactMultiDigitCandidates(
        digits: String,
        i: Int,
        len: Int,
        best: Array<DecodePath?>,
        out: MutableList<DecodePath>
    ) {
        val maxL = minOf(MAX_SYLLABLE_LENGTH, len - i)
        for (l in maxL downTo 2) {
            val sub = digits.substring(i, i + l)
            val exact = T9PinyinSyllableTable.exactByDigits[sub]?.firstOrNull() ?: continue
            val suffix = best[i + l] ?: continue
            out.add(DecodePath(COST_EXACT_MULTI + suffix.cost, suffix.prefixCount, listOf(exact) + suffix.tokens))
        }
    }

    private fun exactSingleDigitCandidate(digits: String, i: Int, best: Array<DecodePath?>): DecodePath? {
        val exact1 = T9PinyinSyllableTable.exactByDigits[digits.substring(i, i + 1)]?.firstOrNull() ?: return null
        val suffix1 = best[i + 1] ?: return null
        return DecodePath(COST_EXACT_SINGLE + suffix1.cost, suffix1.prefixCount, listOf(exact1) + suffix1.tokens)
    }

    private fun trailingPrefixCandidate(digits: String, i: Int, len: Int): DecodePath? {
        val tailLen = len - i
        if (tailLen !in 2 until MAX_SYLLABLE_LENGTH) return null
        val pref = T9PinyinSyllableTable.prefixByDigits[digits.substring(i, len)]?.firstOrNull() ?: return null
        return DecodePath(COST_TRAILING_PREFIX, 1, listOf(pref.take(tailLen)))
    }

    private fun fallbackSingleDigitCandidate(digits: String, i: Int, len: Int, best: Array<DecodePath?>): DecodePath? {
        val suffix1 = best[i + 1] ?: return null
        val sub1 = digits.substring(i, i + 1)
        val fallbackToken = T9PinyinSyllableTable.prefixByDigits[sub1]?.firstOrNull()?.take(1)
            ?: defaultLetterForDigit(sub1[0])?.toString()
            ?: sub1
        val stepCost = if (i + 1 == len) COST_SINGLE_FALLBACK_TAIL else COST_SINGLE_FALLBACK_MID
        return DecodePath(stepCost + suffix1.cost, 1 + suffix1.prefixCount, listOf(fallbackToken) + suffix1.tokens)
    }

    private fun isBetterPath(candidate: DecodePath, current: DecodePath): Boolean {
        if (candidate.cost != current.cost) return candidate.cost < current.cost
        if (candidate.prefixCount != current.prefixCount) return candidate.prefixCount < current.prefixCount
        if (candidate.tokens.size != current.tokens.size) return candidate.tokens.size < current.tokens.size
        val candFirstLen = candidate.tokens.firstOrNull()?.length ?: 0
        val curFirstLen = current.tokens.firstOrNull()?.length ?: 0
        return candFirstLen > curFirstLen
    }

    private fun replaceRemainingDigits(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            sb.append(defaultLetterForDigit(ch) ?: ch)
        }
        return sb.toString()
    }
}
