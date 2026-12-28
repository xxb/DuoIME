/*
 * SPDX-License-Identifier: MIT
 * MIT License
 * Copyright (c) 2026 ShellDeck Contributors
 * Adapted for DuoIME by DuoIME Contributors (2026).
 */
package dev.duoime.engine.lite

import dev.duoime.core.model.ChineseVariant

/**
 * Single dictionary entry with frequency weight and space-delimited Pinyin key.
 */
public data class LexiconWord(
    val word: String,
    val frequency: Int,
    val pinyinKey: String
)

/**
 * Syllable-level Prefix Trie dictionary with Viterbi multi-word sentence composition.
 */
public expect class PinyinDictionary {
    public val entryCount: Int

    public fun query(
        tokens: List<SyllableToken>,
        variant: ChineseVariant,
        converter: ChineseConverter,
        learningStore: UserLearningStore? = null,
        maxCandidates: Int = 80
    ): List<LiteCandidate>

    public fun queryMultiPath(
        tokenPaths: List<List<SyllableToken>>,
        variant: ChineseVariant,
        converter: ChineseConverter,
        learningStore: UserLearningStore? = null,
        maxCandidates: Int = 80
    ): List<LiteCandidate>

    public companion object {
        public fun fromLines(lines: Sequence<String>): PinyinDictionary
    }
}
