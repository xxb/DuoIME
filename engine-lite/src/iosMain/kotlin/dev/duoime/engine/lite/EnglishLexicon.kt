/*
 * SPDX-License-Identifier: MIT
 * MIT License
 * Copyright (c) 2026 ShellDeck Contributors
 * Adapted for DuoIME by DuoIME Contributors (2026).
 */
package dev.duoime.engine.lite

public actual class EnglishLexicon private constructor(
    private val core: EnglishLexiconCore
) {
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
        public actual fun empty(): EnglishLexicon = EnglishLexicon(EnglishLexiconCore.empty())

        public actual fun fromLines(lines: Sequence<String>): EnglishLexicon =
            EnglishLexicon(EnglishLexiconCore.fromLines(lines))
    }
}
