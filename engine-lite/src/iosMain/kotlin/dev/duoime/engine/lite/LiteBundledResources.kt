// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.lite

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSBundle
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.stringWithContentsOfFile

/**
 * Apple/iOS [LiteBundledResources] resolving dictionary TSVs across `NSBundle.mainBundle`,
 * extension/test bundles (`NSBundle.allBundles`), and embedded frameworks (`NSBundle.allFrameworks`)
 * first, and falling back to the dictionaries compiled directly into `:engine-lite` (`IosBundledDictData`)
 * so `LiteInputEngine.createDefault()` works out of the box on iOS without manual host asset copying.
 */
public actual object LiteBundledResources {
    public actual const val CORE_DICT_RESOURCE: String = "duoime/dict/core_dict.tsv"
    public actual const val ENGLISH_WORDS_RESOURCE: String = "duoime/dict/en_words.tsv"
    public actual const val S2T_RESOURCE: String = "duoime/dict/s2t.tsv"

    private val sharedDefaultBundle: LiteDictionaryBundle by lazy {
        loadFromLines(
            coreDictLines = readBundleOrEmbeddedLines("core_dict", IosBundledDictData::coreDictLines),
            s2tLines = readBundleOrEmbeddedLines("s2t", IosBundledDictData::s2tLines),
            englishWordsLines = readBundleOrEmbeddedLines("en_words", IosBundledDictData::englishWordsLines)
        )
    }

    private val sharedEnglishLexicon: EnglishLexicon by lazy {
        EnglishLexicon.fromLines(readBundleOrEmbeddedLines("en_words", IosBundledDictData::englishWordsLines))
    }

    private val sharedReconversionIndex: ChineseReconversionIndex by lazy {
        ChineseReconversionIndex.fromLines(
            readBundleOrEmbeddedLines("core_dict", IosBundledDictData::coreDictLines),
            readBundleOrEmbeddedLines("s2t", IosBundledDictData::s2tLines)
        )
    }

    public actual fun defaultBundle(): LiteDictionaryBundle = sharedDefaultBundle

    public actual fun defaultEnglishLexicon(): EnglishLexicon = sharedEnglishLexicon

    public actual fun defaultReconversionIndex(): ChineseReconversionIndex = sharedReconversionIndex

    public actual fun loadFromLines(
        coreDictLines: Sequence<String>,
        s2tLines: Sequence<String>,
        englishWordsLines: Sequence<String>?
    ): LiteDictionaryBundle = LiteDictionaryBundle(
        pinyinDictionary = PinyinDictionary.fromLines(coreDictLines),
        chineseConverter = ChineseConverter.fromLines(s2tLines),
        englishLexicon = englishWordsLines?.let { EnglishLexicon.fromLines(it) } ?: EnglishLexicon.empty()
    )

    @OptIn(ExperimentalForeignApi::class)
    private fun readBundleOrEmbeddedLines(
        baseName: String,
        embeddedFallback: () -> Sequence<String>
    ): Sequence<String> {
        val bundles = (listOf(NSBundle.mainBundle) + NSBundle.allBundles + NSBundle.allFrameworks)
            .asSequence()
            .filterIsInstance<NSBundle>()
            .distinct()
        val path = bundles.firstNotNullOfOrNull { bundle ->
            bundle.pathForResource(baseName, ofType = "tsv", inDirectory = "duoime/dict")
                ?: bundle.pathForResource(baseName, ofType = "tsv")
        }
        if (path != null) {
            val content = NSString.stringWithContentsOfFile(path, encoding = NSUTF8StringEncoding, error = null)
            if (content != null) {
                return content.lineSequence()
            }
        }
        return embeddedFallback()
    }
}
