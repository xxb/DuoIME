/*
 * SPDX-License-Identifier: MIT
 * MIT License
 * Copyright (c) 2026 ShellDeck Contributors
 * Adapted for DuoIME by DuoIME Contributors (2026).
 */
package dev.duoime.engine.lite

import dev.duoime.core.model.ChineseVariant
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader

public actual class PinyinDictionary private constructor(
    private val root: TrieNode,
    public actual val entryCount: Int
) {
    private class TrieNode(val core: PinyinDictionaryCore)

    public actual fun query(
        tokens: List<SyllableToken>,
        variant: ChineseVariant,
        converter: ChineseConverter,
        learningStore: UserLearningStore?,
        maxCandidates: Int
    ): List<LiteCandidate> = root.core.query(tokens, variant, converter, learningStore, maxCandidates)

    public actual fun queryMultiPath(
        tokenPaths: List<List<SyllableToken>>,
        variant: ChineseVariant,
        converter: ChineseConverter,
        learningStore: UserLearningStore?,
        maxCandidates: Int
    ): List<LiteCandidate> = root.core.queryMultiPath(tokenPaths, variant, converter, learningStore, maxCandidates)

    public actual companion object {
        public actual fun fromLines(lines: Sequence<String>): PinyinDictionary {
            val core = PinyinDictionaryCore.fromLines(lines)
            return PinyinDictionary(TrieNode(core), core.entryCount)
        }

        public fun fromStream(inputStream: InputStream): PinyinDictionary =
            BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8)).useLines(::fromLines)
    }
}
