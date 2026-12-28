// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.lite

import java.io.InputStream

/**
 * ClassLoader resource loader for bundled MIT/Apache-2.0 `:engine-lite` dictionaries.
 * Works identically across JVM tests, `:app`, and `:duoime-embed` without `AssetManager` coupling.
 */
public actual object LiteBundledResources {
    public actual const val CORE_DICT_RESOURCE: String = "duoime/dict/core_dict.tsv"
    public actual const val ENGLISH_WORDS_RESOURCE: String = "duoime/dict/en_words.tsv"
    public actual const val S2T_RESOURCE: String = "duoime/dict/s2t.tsv"

    private val sharedDefaultBundle: LiteDictionaryBundle by lazy { loadFromClasspath() }
    private val sharedEnglishLexicon: EnglishLexicon by lazy { loadEnglishLexiconFromClasspath() }
    private val sharedReconversionIndex: ChineseReconversionIndex by lazy { loadReconversionIndexFromClasspath() }

    public actual fun defaultBundle(): LiteDictionaryBundle = sharedDefaultBundle

    public actual fun defaultEnglishLexicon(): EnglishLexicon = sharedEnglishLexicon

    public fun loadEnglishLexiconFromClasspath(classLoader: ClassLoader = defaultClassLoader()): EnglishLexicon =
        openResource(ENGLISH_WORDS_RESOURCE, classLoader).use { EnglishLexicon.fromStream(it) }

    public actual fun defaultReconversionIndex(): ChineseReconversionIndex = sharedReconversionIndex

    public fun loadReconversionIndexFromClasspath(
        classLoader: ClassLoader = defaultClassLoader()
    ): ChineseReconversionIndex = openResource(CORE_DICT_RESOURCE, classLoader).use { core ->
        openResource(S2T_RESOURCE, classLoader).use { s2t ->
            ChineseReconversionIndex.fromStreams(core, s2t)
        }
    }

    public fun loadFromClasspath(classLoader: ClassLoader = defaultClassLoader()): LiteDictionaryBundle {
        val dict = openResource(CORE_DICT_RESOURCE, classLoader).use { PinyinDictionary.fromStream(it) }
        val converter = openResource(S2T_RESOURCE, classLoader).use { ChineseConverter.fromStream(it) }
        val lexicon = openResource(ENGLISH_WORDS_RESOURCE, classLoader).use { EnglishLexicon.fromStream(it) }
        return LiteDictionaryBundle(
            pinyinDictionary = dict,
            chineseConverter = converter,
            englishLexicon = lexicon
        )
    }

    public actual fun loadFromLines(
        coreDictLines: Sequence<String>,
        s2tLines: Sequence<String>,
        englishWordsLines: Sequence<String>?
    ): LiteDictionaryBundle = LiteDictionaryBundle(
        pinyinDictionary = PinyinDictionary.fromLines(coreDictLines),
        chineseConverter = ChineseConverter.fromLines(s2tLines),
        englishLexicon = englishWordsLines?.let { EnglishLexicon.fromLines(it) } ?: EnglishLexicon.empty()
    )

    public fun loadFromStreams(
        coreDictStream: InputStream,
        s2tStream: InputStream,
        englishWordsStream: InputStream? = null
    ): LiteDictionaryBundle = coreDictStream.use { core ->
        s2tStream.use { s2t ->
            loadWithOptionalEnglish(core, s2t, englishWordsStream)
        }
    }

    private fun loadWithOptionalEnglish(
        coreDictStream: InputStream,
        s2tStream: InputStream,
        englishWordsStream: InputStream?
    ): LiteDictionaryBundle = if (englishWordsStream != null) {
        englishWordsStream.use { en -> parseBundle(coreDictStream, s2tStream, en) }
    } else {
        parseBundle(coreDictStream, s2tStream, null)
    }

    private fun parseBundle(
        coreDictStream: InputStream,
        s2tStream: InputStream,
        englishWordsStream: InputStream?
    ): LiteDictionaryBundle = LiteDictionaryBundle(
        pinyinDictionary = PinyinDictionary.fromStream(coreDictStream),
        chineseConverter = ChineseConverter.fromStream(s2tStream),
        englishLexicon = englishWordsStream?.let { EnglishLexicon.fromStream(it) } ?: EnglishLexicon.empty()
    )

    public fun openResource(resourcePath: String, classLoader: ClassLoader = defaultClassLoader()): InputStream {
        val normalizedPath = resourcePath.removePrefix("/")
        return classLoader.getResourceAsStream(normalizedPath)
            ?: throw IllegalStateException("Missing bundled :engine-lite resource '$normalizedPath' on classpath")
    }

    private fun defaultClassLoader(): ClassLoader =
        LiteBundledResources::class.java.classLoader ?: ClassLoader.getSystemClassLoader()
}
