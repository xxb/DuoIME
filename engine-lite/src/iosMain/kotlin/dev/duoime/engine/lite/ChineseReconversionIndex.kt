// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.lite

import dev.duoime.core.model.ChineseVariant

public actual class ChineseReconversionIndex private constructor(
    private val core: ChineseReconversionIndexCore
) {
    public actual val indexedWordCount: Int
        get() = core.indexedWordCount

    public actual fun lookup(
        textBeforeCursor: String,
        selectedText: String,
        variant: ChineseVariant,
        maxCandidates: Int
    ): ReconversionMatch? = core.lookup(textBeforeCursor, selectedText, variant, maxCandidates)

    public actual companion object {
        public actual fun empty(): ChineseReconversionIndex = ChineseReconversionIndex(
            ChineseReconversionIndexCore.empty()
        )

        public actual fun isHanzi(ch: Char): Boolean = ChineseReconversionIndexCore.isHanzi(ch)

        public actual fun fromLines(
            coreDictLines: Sequence<String>,
            s2tLines: Sequence<String>
        ): ChineseReconversionIndex = ChineseReconversionIndex(
            ChineseReconversionIndexCore.fromLines(coreDictLines, s2tLines)
        )
    }
}
