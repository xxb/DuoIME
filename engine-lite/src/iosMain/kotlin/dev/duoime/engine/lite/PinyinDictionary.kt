/*
 * SPDX-License-Identifier: MIT
 * MIT License
 * Copyright (c) 2026 ShellDeck Contributors
 * Adapted for DuoIME by DuoIME Contributors (2026).
 */
package dev.duoime.engine.lite

import dev.duoime.core.model.ChineseVariant

public actual class PinyinDictionary private constructor(
    private val core: PinyinDictionaryCore
) {
    public actual val entryCount: Int
        get() = core.entryCount

    public actual fun query(
        tokens: List<SyllableToken>,
        variant: ChineseVariant,
        converter: ChineseConverter,
        learningStore: UserLearningStore?,
        maxCandidates: Int
    ): List<LiteCandidate> = core.query(tokens, variant, converter, learningStore, maxCandidates)

    public actual fun queryMultiPath(
        tokenPaths: List<List<SyllableToken>>,
        variant: ChineseVariant,
        converter: ChineseConverter,
        learningStore: UserLearningStore?,
        maxCandidates: Int
    ): List<LiteCandidate> = core.queryMultiPath(tokenPaths, variant, converter, learningStore, maxCandidates)

    public actual companion object {
        public actual fun fromLines(lines: Sequence<String>): PinyinDictionary =
            PinyinDictionary(PinyinDictionaryCore.fromLines(lines))
    }
}
