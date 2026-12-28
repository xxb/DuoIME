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
 * extension/test bundles (`NSBundle.allBundles`), and embedded frameworks (`NSBundle.allFrameworks`),
 * gracefully falling back to empty dictionaries when absent.
 */
public actual object LiteBundledResources {
    public actual const val CORE_DICT_RESOURCE: String = "duoime/dict/core_dict.tsv"
    public actual const val ENGLISH_WORDS_RESOURCE: String = "duoime/dict/en_words.tsv"
    public actual const val S2T_RESOURCE: String = "duoime/dict/s2t.tsv"

    private val sharedDefaultBundle: LiteDictionaryBundle by lazy {
        loadFromLines(
            coreDictLines = readBundleLines("core_dict"),
            s2tLines = readBundleLines("s2t"),
            englishWordsLines = readBundleLines("en_words")
        )
    }

    private val sharedEnglishLexicon: EnglishLexicon by lazy {
        EnglishLexicon.fromLines(readBundleLines("en_words"))
    }

    private val sharedReconversionIndex: ChineseReconversionIndex by lazy {
        ChineseReconversionIndex.fromLines(readBundleLines("core_dict"), readBundleLines("s2t"))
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
    private fun readBundleLines(baseName: String): Sequence<String> {
        val bundles = (listOf(NSBundle.mainBundle) + NSBundle.allBundles + NSBundle.allFrameworks)
            .asSequence()
            .filterIsInstance<NSBundle>()
            .distinct()
        val path = bundles.firstNotNullOfOrNull { bundle ->
            bundle.pathForResource(baseName, ofType = "tsv", inDirectory = "duoime/dict")
                ?: bundle.pathForResource(baseName, ofType = "tsv")
        } ?: return emptySequence()
        val content = NSString.stringWithContentsOfFile(path, encoding = NSUTF8StringEncoding, error = null)
            ?: return emptySequence()
        return content.lineSequence()
    }
}
