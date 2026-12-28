/*
 * SPDX-License-Identifier: MIT
 * MIT License
 * Copyright (c) 2026 ShellDeck Contributors
 * Adapted for DuoIME by DuoIME Contributors (2026).
 */
package dev.duoime.engine.lite

/**
 * Suggestion and auto-correction lookup result for a lowercase English token.
 */
public data class EnglishSuggestionResult(
    val input: String,
    val isExactWord: Boolean,
    val suggestions: List<String>,
    val autoCorrection: String?
)

/**
 * Pure-Kotlin offline English + developer/CLI lexicon with prefix completion
 * and Damerau-Levenshtein (`<= 1`) + QWERTY-adjacency typo correction.
 */
public expect class EnglishLexicon {
    public val entryCount: Int

    public fun contains(word: String): Boolean
    public fun frequencyOf(word: String): Long
    public fun canonicalDisplayOf(word: String): String
    public fun isProtectedCliToken(word: String): Boolean
    public fun suggestPrefixCompletions(prefix: String, maxResults: Int = 5): List<String>
    public fun suggestT9Words(digits: String, maxResults: Int = 4): List<String>
    public fun suggest(rawToken: String, maxResults: Int = 5): EnglishSuggestionResult
    public fun resolveAutoCorrection(rawToken: String): String?

    public companion object {
        public fun empty(): EnglishLexicon
        public fun fromLines(lines: Sequence<String>): EnglishLexicon
    }
}
