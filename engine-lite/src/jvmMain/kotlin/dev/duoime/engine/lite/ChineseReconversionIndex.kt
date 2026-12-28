// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.lite

import dev.duoime.core.model.ChineseVariant
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader

public actual class ChineseReconversionIndex private constructor(
    wordToPinyins: Map<String, List<String>>,
    pinyinToWords: Map<String, List<String>>,
    converter: ChineseConverter,
    tradToSimpChar: Map<Char, Char>,
    tradToSimpPhrase: Map<String, String>,
    maxTradPhraseLen: Int
) {
    private val core = ChineseReconversionIndexCore(
        wordToPinyins = wordToPinyins,
        pinyinToWords = pinyinToWords,
        converter = converter,
        tradToSimpChar = tradToSimpChar,
        tradToSimpPhrase = tradToSimpPhrase,
        maxTradPhraseLen = maxTradPhraseLen
    )

    public actual val indexedWordCount: Int
        get() = core.indexedWordCount

    public actual fun lookup(
        textBeforeCursor: String,
        selectedText: String,
        variant: ChineseVariant,
        maxCandidates: Int
    ): ReconversionMatch? = core.lookup(textBeforeCursor, selectedText, variant, maxCandidates)

    public actual companion object {
        public actual fun empty(): ChineseReconversionIndex = wrap(ChineseReconversionIndexCore.empty())

        public actual fun isHanzi(ch: Char): Boolean = ChineseReconversionIndexCore.isHanzi(ch)

        public actual fun fromLines(
            coreDictLines: Sequence<String>,
            s2tLines: Sequence<String>
        ): ChineseReconversionIndex = wrap(ChineseReconversionIndexCore.fromLines(coreDictLines, s2tLines))

        public fun fromStreams(coreDictStream: InputStream, s2tStream: InputStream): ChineseReconversionIndex =
            BufferedReader(
                InputStreamReader(coreDictStream, Charsets.UTF_8)
            ).useLines { core ->
                BufferedReader(InputStreamReader(s2tStream, Charsets.UTF_8)).useLines { s2t ->
                    fromLines(core, s2t)
                }
            }

        private fun wrap(core: ChineseReconversionIndexCore): ChineseReconversionIndex = ChineseReconversionIndex(
            wordToPinyins = core.wordToPinyins,
            pinyinToWords = core.pinyinToWords,
            converter = core.converter,
            tradToSimpChar = core.tradToSimpChar,
            tradToSimpPhrase = core.tradToSimpPhrase,
            maxTradPhraseLen = core.maxTradPhraseLen
        )
    }
}
