// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.lite

/**
 * Immutable read-only dictionaries bundled inside `:engine-lite`.
 */
public data class LiteDictionaryBundle(
    val pinyinDictionary: PinyinDictionary,
    val chineseConverter: ChineseConverter,
    val englishLexicon: EnglishLexicon
)

/**
 * Bundled dictionary loader for `:engine-lite` across JVM/Android classpath and Apple/iOS hosts.
 */
public expect object LiteBundledResources {
    public val CORE_DICT_RESOURCE: String
    public val ENGLISH_WORDS_RESOURCE: String
    public val S2T_RESOURCE: String

    public fun defaultBundle(): LiteDictionaryBundle
    public fun defaultEnglishLexicon(): EnglishLexicon
    public fun defaultReconversionIndex(): ChineseReconversionIndex

    public fun loadFromLines(
        coreDictLines: Sequence<String>,
        s2tLines: Sequence<String>,
        englishWordsLines: Sequence<String>? = null
    ): LiteDictionaryBundle
}
