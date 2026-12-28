// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.lite

import java.io.InputStream

/**
 * Immutable read-only dictionaries bundled inside `:engine-lite` JVM classpath resources.
 */
public data class LiteDictionaryBundle(
    val pinyinDictionary: PinyinDictionary,
    val chineseConverter: ChineseConverter,
    val englishLexicon: EnglishLexicon
)

/**
 * ClassLoader resource loader for bundled MIT/Apache-2.0 `:engine-lite` dictionaries.
 * Works identically across JVM tests, `:app`, and `:duoime-embed` without `AssetManager` coupling.
 */
public object LiteBundledResources {
    public const val CORE_DICT_RESOURCE: String = "duoime/dict/core_dict.tsv"
    public const val ENGLISH_WORDS_RESOURCE: String = "duoime/dict/en_words.tsv"
    public const val S2T_RESOURCE: String = "duoime/dict/s2t.tsv"

    private val sharedDefaultBundle: LiteDictionaryBundle by lazy { loadFromClasspath() }
    private val sharedEnglishLexicon: EnglishLexicon by lazy { loadEnglishLexiconFromClasspath() }
    private val sharedReconversionIndex: ChineseReconversionIndex by lazy { loadReconversionIndexFromClasspath() }

    /**
     * Returns the lazily cached immutable dictionary bundle loaded from classpath resources.
     *
     * **Threading:** The first invocation performs blocking classpath I/O and parses ~0.9 MB of
     * dictionary TSVs (~100–300 ms on Android, including initial APK zip scanning). **Never call
     * on the Android main thread** — prewarm on a background dispatcher (such as `Dispatchers.Default`).
     */
    public fun defaultBundle(): LiteDictionaryBundle = sharedDefaultBundle

    /**
     * Returns the lazily cached offline [EnglishLexicon] without loading the Chinese Pinyin
     * dictionary, suitable for passive English prediction and T9 English lookup under any engine.
     *
     * **Threading:** Never call on the Android main thread — invoke on a background/actor dispatcher.
     */
    public fun defaultEnglishLexicon(): EnglishLexicon = sharedEnglishLexicon

    /**
     * Loads a fresh [EnglishLexicon] from the bundled classpath resource.
     */
    public fun loadEnglishLexiconFromClasspath(classLoader: ClassLoader = defaultClassLoader()): EnglishLexicon =
        openResource(ENGLISH_WORDS_RESOURCE, classLoader).use { EnglishLexicon.fromStream(it) }

    /**
     * Returns the lazily cached offline [ChineseReconversionIndex] for post-commit Chinese
     * homophone reconversion under any engine (Rime or Lite).
     *
     * **Threading:** Never call on the Android main thread — invoke on a background/actor dispatcher.
     */
    public fun defaultReconversionIndex(): ChineseReconversionIndex = sharedReconversionIndex

    /**
     * Loads a fresh [ChineseReconversionIndex] from the bundled classpath resources.
     */
    public fun loadReconversionIndexFromClasspath(
        classLoader: ClassLoader = defaultClassLoader()
    ): ChineseReconversionIndex = openResource(CORE_DICT_RESOURCE, classLoader).use { core ->
        openResource(S2T_RESOURCE, classLoader).use { s2t ->
            ChineseReconversionIndex.fromStreams(core, s2t)
        }
    }

    /**
     * Loads a fresh [LiteDictionaryBundle] from the bundled classpath resources.
     *
     * **Threading:** Performs blocking classpath I/O and dictionary parsing (~100–300 ms on Android).
     * **Never call on the Android main thread.**
     */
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

    /**
     * Loads a [LiteDictionaryBundle] from caller-provided line sequences without JVM `InputStream`
     * dependencies, suitable for Kotlin Multiplatform hosts.
     */
    public fun loadFromLines(
        coreDictLines: Sequence<String>,
        s2tLines: Sequence<String>,
        englishWordsLines: Sequence<String>? = null
    ): LiteDictionaryBundle = LiteDictionaryBundle(
        pinyinDictionary = PinyinDictionary.fromLines(coreDictLines),
        chineseConverter = ChineseConverter.fromLines(s2tLines),
        englishLexicon = englishWordsLines?.let { EnglishLexicon.fromLines(it) } ?: EnglishLexicon.empty()
    )

    /**
     * Loads a [LiteDictionaryBundle] from caller-provided streams, guaranteeing all provided
     * streams are closed even if an earlier stream fails during parsing.
     */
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

    /**
     * Opens a bundled resource from the classpath, throwing [IllegalStateException] if missing.
     */
    public fun openResource(resourcePath: String, classLoader: ClassLoader = defaultClassLoader()): InputStream {
        val normalizedPath = resourcePath.removePrefix("/")
        return classLoader.getResourceAsStream(normalizedPath)
            ?: throw IllegalStateException("Missing bundled :engine-lite resource '$normalizedPath' on classpath")
    }

    private fun defaultClassLoader(): ClassLoader =
        LiteBundledResources::class.java.classLoader ?: ClassLoader.getSystemClassLoader()
}
