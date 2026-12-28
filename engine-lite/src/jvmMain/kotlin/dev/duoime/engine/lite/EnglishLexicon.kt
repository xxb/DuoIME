/*
 * SPDX-License-Identifier: MIT
 * MIT License
 * Copyright (c) 2026 ShellDeck Contributors
 * Adapted for DuoIME by DuoIME Contributors (2026).
 */
package dev.duoime.engine.lite

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader

public actual class EnglishLexicon private constructor(
    wordFreq: Map<String, Long>,
    canonicalDisplay: Map<String, String>,
    wordsByLength: Map<Int, List<EnglishLexiconCore.WordEntry>>,
    prefix2Buckets: Map<String, List<EnglishLexiconCore.WordEntry>>,
    maxFrequency: Long
) {
    private val core = EnglishLexiconCore(
        wordFreq = wordFreq,
        canonicalDisplay = canonicalDisplay,
        wordsByLength = wordsByLength,
        prefix2Buckets = prefix2Buckets,
        maxFrequency = maxFrequency
    )

    public actual val entryCount: Int
        get() = core.entryCount

    public actual fun contains(word: String): Boolean = core.contains(word)

    public actual fun frequencyOf(word: String): Long = core.frequencyOf(word)

    public actual fun canonicalDisplayOf(word: String): String = core.canonicalDisplayOf(word)

    public actual fun isProtectedCliToken(word: String): Boolean = core.isProtectedCliToken(word)

    public actual fun suggestPrefixCompletions(prefix: String, maxResults: Int): List<String> =
        core.suggestPrefixCompletions(prefix, maxResults)

    public actual fun suggestT9Words(digits: String, maxResults: Int): List<String> =
        core.suggestT9Words(digits, maxResults)

    public actual fun suggest(rawToken: String, maxResults: Int): EnglishSuggestionResult =
        core.suggest(rawToken, maxResults)

    public actual fun resolveAutoCorrection(rawToken: String): String? = core.resolveAutoCorrection(rawToken)

    public actual companion object {
        public actual fun empty(): EnglishLexicon = wrap(EnglishLexiconCore.empty())

        public actual fun fromLines(lines: Sequence<String>): EnglishLexicon = wrap(EnglishLexiconCore.fromLines(lines))

        public fun fromStream(inputStream: InputStream): EnglishLexicon =
            BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8)).useLines(::fromLines)

        private fun wrap(core: EnglishLexiconCore): EnglishLexicon = EnglishLexicon(
            wordFreq = core.wordFreq,
            canonicalDisplay = core.canonicalDisplay,
            wordsByLength = core.wordsByLength,
            prefix2Buckets = core.prefix2Buckets,
            maxFrequency = core.maxFrequency
        )
    }
}
