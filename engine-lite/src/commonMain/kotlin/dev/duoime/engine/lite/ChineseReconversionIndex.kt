// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.lite

import dev.duoime.core.model.ChineseVariant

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
 */
public expect class ChineseReconversionIndex {
    public val indexedWordCount: Int

    public fun lookup(
        textBeforeCursor: String,
        selectedText: String,
        variant: ChineseVariant,
        maxCandidates: Int = 24
    ): ReconversionMatch?

    public companion object {
        public fun empty(): ChineseReconversionIndex
        public fun isHanzi(ch: Char): Boolean
        public fun fromLines(coreDictLines: Sequence<String>, s2tLines: Sequence<String>): ChineseReconversionIndex
    }
}
