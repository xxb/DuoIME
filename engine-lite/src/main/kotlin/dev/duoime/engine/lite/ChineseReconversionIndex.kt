// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.lite

import dev.duoime.core.model.ChineseVariant
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader

/**
 * Post-commit Chinese reconversion match targeting either the currently selected Hanzi span or the
 * Hanzi phrase/character immediately before a collapsed cursor.
 */
public data class ReconversionMatch(
    val targetText: String,
    val isSelection: Boolean,
    val candidates: List<String>
)

/**
 * Pure-Kotlin reverse Pinyin & homophone lookup index backed by `core_dict.tsv` + `s2t.tsv`.
 *
 * Designed for iOS-style post-commit Chinese revision in standard text editors: when the user
 * places the cursor after committed Hanzi or selects committed Hanzi, this index resolves its
 * Pinyin syllable(s) and surfaces ranked homophone alternatives (in Simplified or Traditional).
 */
public class ChineseReconversionIndex private constructor(
    private val wordToPinyins: Map<String, List<String>>,
    private val pinyinToWords: Map<String, List<String>>,
    private val converter: ChineseConverter,
    private val tradToSimpChar: Map<Char, Char>,
    private val tradToSimpPhrase: Map<String, String>,
    private val maxTradPhraseLen: Int
) {
    public val indexedWordCount: Int
        get() = wordToPinyins.size

    public fun lookup(
        textBeforeCursor: String,
        selectedText: String,
        variant: ChineseVariant,
        maxCandidates: Int = DEFAULT_MAX_CANDIDATES
    ): ReconversionMatch? {
        val limit = maxCandidates.coerceAtLeast(0)
        if (limit == 0) return null
        val useTraditional = variant == ChineseVariant.TRADITIONAL
        if (selectedText.isNotEmpty()) {
            return lookupSelection(selectedText, useTraditional, limit)
        }
        return lookupBeforeCursor(textBeforeCursor, useTraditional, limit)
    }

    private fun lookupSelection(selectedText: String, useTraditional: Boolean, limit: Int): ReconversionMatch? {
        if (selectedText.length !in 1..MAX_SELECTION_LEN || !allHanzi(selectedText)) return null
        val simp = toSimplified(selectedText)
        val pinyins = resolvePinyinKeysForSpan(simp)
        if (pinyins.isEmpty()) return null
        val candidates = collectHomophones(pinyins, excludeDisplay = selectedText, useTraditional, limit)
        return candidates.takeIf { it.isNotEmpty() }?.let {
            ReconversionMatch(targetText = selectedText, isSelection = true, candidates = it)
        }
    }

    private fun lookupBeforeCursor(textBeforeCursor: String, useTraditional: Boolean, limit: Int): ReconversionMatch? {
        val tail = extractTrailingHanzi(textBeforeCursor, MAX_PHRASE_LEN)
        if (tail.isEmpty()) return null

        // 1. Prefer the longest known dictionary phrase (4..2 chars) ending at the cursor
        for (len in minOf(MAX_PHRASE_LEN, tail.length) downTo 2) {
            val span = tail.substring(tail.length - len)
            val pinyins = wordToPinyins[toSimplified(span)].orEmpty()
            if (pinyins.isEmpty()) continue
            val candidates = collectHomophones(pinyins, excludeDisplay = span, useTraditional, limit)
            if (candidates.isNotEmpty()) {
                return ReconversionMatch(targetText = span, isSelection = false, candidates = candidates)
            }
        }

        // 2. Recover 2-char homophone typos whose exact char pair isn't a dictionary word (e.g. "水国" -> "水果")
        if (tail.length >= 2) {
            val pairSpan = tail.substring(tail.length - 2)
            val pairPinyin = composePerCharPrimaryPinyin(toSimplified(pairSpan))
            if (pairPinyin != null) {
                val candidates = collectHomophones(listOf(pairPinyin), excludeDisplay = pairSpan, useTraditional, limit)
                if (candidates.isNotEmpty()) {
                    return ReconversionMatch(targetText = pairSpan, isSelection = false, candidates = candidates)
                }
            }
        }

        // 3. Single-character homophone fallback immediately before cursor
        val singleSpan = tail.substring(tail.length - 1)
        val singlePinyins = wordToPinyins[toSimplified(singleSpan)].orEmpty()
        if (singlePinyins.isEmpty()) return null
        val candidates = collectHomophones(singlePinyins, excludeDisplay = singleSpan, useTraditional, limit)
        return candidates.takeIf { it.isNotEmpty() }?.let {
            ReconversionMatch(targetText = singleSpan, isSelection = false, candidates = it)
        }
    }

    private fun resolvePinyinKeysForSpan(simplifiedSpan: String): List<String> {
        val direct = wordToPinyins[simplifiedSpan]
        if (!direct.isNullOrEmpty()) return direct
        return composePerCharPrimaryPinyin(simplifiedSpan)?.let { listOf(it) }.orEmpty()
    }

    private fun composePerCharPrimaryPinyin(simplifiedSpan: String): String? {
        if (simplifiedSpan.length < 2) return null
        val sb = StringBuilder(simplifiedSpan.length * 4)
        for (i in simplifiedSpan.indices) {
            val primary = wordToPinyins[simplifiedSpan[i].toString()]?.firstOrNull() ?: return null
            if (i > 0) sb.append(' ')
            sb.append(primary)
        }
        return sb.toString()
    }

    private fun collectHomophones(
        pinyinKeys: List<String>,
        excludeDisplay: String,
        useTraditional: Boolean,
        limit: Int
    ): List<String> {
        val out = ArrayList<String>(limit)
        val seen = HashSet<String>(limit * 2)
        seen.add(excludeDisplay)
        val excludeSimp = toSimplified(excludeDisplay)
        for (key in pinyinKeys) {
            appendHomophonesForKey(key, excludeSimp, useTraditional, limit, seen, out)
            if (out.size >= limit) break
        }
        return out
    }

    @Suppress("LongParameterList")
    private fun appendHomophonesForKey(
        pinyinKey: String,
        excludeSimp: String,
        useTraditional: Boolean,
        limit: Int,
        seen: HashSet<String>,
        out: ArrayList<String>
    ) {
        val words = pinyinToWords[pinyinKey] ?: return
        for (simpWord in words) {
            if (simpWord == excludeSimp) continue
            val display = if (useTraditional) converter.toTraditional(simpWord) else simpWord
            if (seen.add(display)) {
                out.add(display)
                if (out.size >= limit) return
            }
        }
    }

    private fun toSimplified(text: String): String {
        if (text.isEmpty() || (tradToSimpChar.isEmpty() && tradToSimpPhrase.isEmpty())) return text
        tradToSimpPhrase[text]?.let { return it }
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val matchedLen = matchLongestTradPhrase(text, i, sb)
            if (matchedLen > 0) {
                i += matchedLen
            } else {
                val ch = text[i]
                sb.append(tradToSimpChar[ch] ?: ch)
                i++
            }
        }
        return sb.toString()
    }

    private fun matchLongestTradPhrase(text: String, start: Int, out: StringBuilder): Int {
        val upper = minOf(maxTradPhraseLen, text.length - start)
        for (len in upper downTo 2) {
            val simp = tradToSimpPhrase[text.substring(start, start + len)]
            if (simp != null) {
                out.append(simp)
                return len
            }
        }
        return 0
    }

    private fun extractTrailingHanzi(text: String, maxLen: Int): String {
        if (text.isEmpty()) return ""
        var start = text.length
        while (start > 0 && text.length - start < maxLen && isHanzi(text[start - 1])) {
            start--
        }
        return text.substring(start)
    }

    private fun allHanzi(text: String): Boolean {
        for (ch in text) {
            if (!isHanzi(ch)) return false
        }
        return true
    }

    private data class WeightedPinyin(val pinyinKey: String, val frequency: Int)
    private data class WeightedWord(val word: String, val frequency: Int)

    public companion object {
        private const val DEFAULT_MAX_CANDIDATES: Int = 12
        private const val MAX_PHRASE_LEN: Int = 4
        private const val MAX_SELECTION_LEN: Int = 6
        private const val MAX_WORDS_PER_PINYIN: Int = 20
        private const val MAX_PINYINS_PER_WORD: Int = 4
        private const val INITIAL_WORD_CAPACITY: Int = 28_000
        private const val INITIAL_PINYIN_CAPACITY: Int = 18_000

        public fun isHanzi(ch: Char): Boolean = ch in '\u4E00'..'\u9FFF'

        public fun empty(): ChineseReconversionIndex = ChineseReconversionIndex(
            wordToPinyins = emptyMap(),
            pinyinToWords = emptyMap(),
            converter = ChineseConverter(),
            tradToSimpChar = emptyMap(),
            tradToSimpPhrase = emptyMap(),
            maxTradPhraseLen = 2
        )

        public fun fromStreams(coreDictStream: InputStream, s2tStream: InputStream): ChineseReconversionIndex {
            val rawWordToPinyins = HashMap<String, ArrayList<WeightedPinyin>>(INITIAL_WORD_CAPACITY)
            val rawPinyinToWords = HashMap<String, ArrayList<WeightedWord>>(INITIAL_PINYIN_CAPACITY)
            parseCoreDict(coreDictStream, rawWordToPinyins, rawPinyinToWords)

            val s2tLines = BufferedReader(InputStreamReader(s2tStream, Charsets.UTF_8)).use { it.readLines() }
            val converter = buildS2tConverter(s2tLines)
            val (tradCharMap, tradPhraseMap, maxTradLen) = buildT2sReverseMaps(s2tLines)

            val wordToPinyins = HashMap<String, List<String>>(rawWordToPinyins.size)
            for ((word, list) in rawWordToPinyins) {
                list.sortByDescending { it.frequency }
                wordToPinyins[word] = list.asSequence().map { it.pinyinKey }.distinct().take(MAX_PINYINS_PER_WORD).toList()
            }

            val pinyinToWords = HashMap<String, List<String>>(rawPinyinToWords.size)
            for ((py, list) in rawPinyinToWords) {
                list.sortByDescending { it.frequency }
                pinyinToWords[py] = list.asSequence().map { it.word }.distinct().take(MAX_WORDS_PER_PINYIN).toList()
            }

            return ChineseReconversionIndex(
                wordToPinyins = wordToPinyins,
                pinyinToWords = pinyinToWords,
                converter = converter,
                tradToSimpChar = tradCharMap,
                tradToSimpPhrase = tradPhraseMap,
                maxTradPhraseLen = maxTradLen
            )
        }

        private fun parseCoreDict(
            stream: InputStream,
            wordToPinyins: HashMap<String, ArrayList<WeightedPinyin>>,
            pinyinToWords: HashMap<String, ArrayList<WeightedWord>>
        ) {
            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).useLines { lines ->
                for (line in lines) {
                    val (py, word, freq) = parseCoreDictLine(line) ?: continue
                    wordToPinyins.getOrPut(word) { ArrayList(2) }.add(WeightedPinyin(py, freq))
                    pinyinToWords.getOrPut(py) { ArrayList(4) }.add(WeightedWord(word, freq))
                }
            }
        }

        private fun parseCoreDictLine(line: String): Triple<String, String, Int>? {
            if (line.isEmpty() || line[0] == '#') return null
            val tab1 = line.indexOf('\t')
            if (tab1 <= 0) return null
            val tab2 = line.indexOf('\t', tab1 + 1)
            if (tab2 <= tab1 + 1) return null
            val word = line.substring(tab1 + 1, tab2).trim()
            if (word.length !in 1..MAX_SELECTION_LEN || !word.all(::isHanzi)) return null
            val py = line.substring(0, tab1).trim()
            val freq = line.substring(tab2 + 1).trim().toIntOrNull() ?: return null
            return if (py.isEmpty()) null else Triple(py, word, freq)
        }

        private fun buildS2tConverter(lines: List<String>): ChineseConverter {
            val chars = HashMap<Char, String>(2600)
            val phrases = HashMap<String, String>(1024)
            var maxLen = 2
            for (line in lines) {
                if (line.isEmpty() || line[0] == '#') continue
                val tab = line.indexOf('\t')
                if (tab <= 0) continue
                val simp = line.substring(0, tab)
                val trad = line.substring(tab + 1).trim()
                if (simp.isEmpty() || trad.isEmpty()) continue
                if (simp.length == 1) {
                    chars[simp[0]] = trad
                } else {
                    phrases[simp] = trad
                    if (simp.length > maxLen) maxLen = simp.length
                }
            }
            return ChineseConverter(chars, phrases, maxLen)
        }

        private fun buildT2sReverseMaps(lines: List<String>): Triple<Map<Char, Char>, Map<String, String>, Int> {
            val tradCharMap = HashMap<Char, Char>(2600)
            val tradPhraseMap = HashMap<String, String>(1024)
            var maxLen = 2
            for (line in lines) {
                if (line.isEmpty() || line[0] == '#') continue
                val tab = line.indexOf('\t')
                if (tab <= 0) continue
                val simp = line.substring(0, tab)
                val trad = line.substring(tab + 1).trim()
                if (simp.isEmpty() || trad.isEmpty()) continue
                if (simp.length == 1 && trad.length == 1) {
                    tradCharMap.putIfAbsent(trad[0], simp[0])
                } else if (trad.length >= 2) {
                    tradPhraseMap.putIfAbsent(trad, simp)
                    if (trad.length > maxLen) maxLen = trad.length
                }
            }
            return Triple(tradCharMap, tradPhraseMap, maxLen)
        }
    }
}
