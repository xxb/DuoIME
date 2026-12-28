// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.lite

import dev.duoime.core.model.ChineseVariant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CommonEngineLiteTest {

    @Test
    fun dictionariesConverterReconversionAndLearningStoreRunOnAllKmpTargets() {
        val coreLines = sequenceOf(
            "ni hao\t你好\t9000",
            "ni\t你\t8000",
            "hao\t好\t7000",
            "shui guo\t水果\t6000",
            "shui guo\t水国\t100"
        )
        val s2tLines = sequenceOf(
            "国\t國",
            "后\t後"
        )
        val enLines = sequenceOf(
            "hello\t10000",
            "GitHub\t5000"
        )

        val bundle = LiteBundledResources.loadFromLines(coreLines, s2tLines, enLines)
        assertTrue(bundle.pinyinDictionary.entryCount >= 5)
        assertEquals("水國", bundle.chineseConverter.toTraditional("水国"))
        assertEquals("GitHub", bundle.englishLexicon.canonicalDisplayOf("github"))
        assertTrue(bundle.englishLexicon.suggestPrefixCompletions("hel").contains("hello"))

        val reconv = ChineseReconversionIndex.fromLines(coreLines, s2tLines)
        val match = reconv.lookup("水国", "", ChineseVariant.SIMPLIFIED)
        assertNotNull(match)
        assertTrue("水果" in match.candidates)

        val storage = InMemoryUserLearningStorage()
        val store = UserLearningStore(storage)
        store.recordCommit("ni hao", "你好", nowMs = 100L)
        assertTrue(store.getBoost("ni hao", "你好") > 0L)
        val reloaded = UserLearningStore(storage)
        assertTrue(reloaded.getBoost("ni hao", "你好") > 0L)
        assertFalse(isIsoControlChar('a'))
        assertTrue(isIsoControlChar('\u0007'))

        // Default limits parity: PinyinDictionary=80, EnglishLexicon=3, ChineseReconversionIndex=12
        val manyShi = (1..35).asSequence().map { idx -> "shi\t字$idx\t${1000 - idx}" }
        val shiDict = PinyinDictionary.fromLines(manyShi)
        val shiTokens = PinyinTokenizer.tokenizeQuanpin("shi")
        assertEquals(35, shiDict.query(shiTokens, ChineseVariant.SIMPLIFIED, ChineseConverter()).size)

        val manyEn = (1..6).asSequence().map { idx -> "test${'a' + idx}\t${1000 - idx}" }
        val enLex = EnglishLexicon.fromLines(manyEn)
        assertEquals(3, enLex.suggestPrefixCompletions("test").size)
        assertEquals(3, enLex.suggest("test").suggestions.size)

        val manyHomophones = (1..20).asSequence().map { idx -> "shi\t${(0x4E00 + idx).toChar()}\t${1000 - idx}" }
        val bigReconv = ChineseReconversionIndex.fromLines(manyHomophones, emptySequence())
        val reconvMatch = bigReconv.lookup("\u4E01", "", ChineseVariant.SIMPLIFIED)
        assertNotNull(reconvMatch)
        assertEquals(12, reconvMatch.candidates.size)
    }

    @Test
    fun bundledDefaultDictionariesAreNonEmptyOnAllKmpTargets() {
        val defaultBundle = LiteBundledResources.defaultBundle()
        assertTrue(defaultBundle.pinyinDictionary.entryCount > 10_000)
        assertTrue(defaultBundle.englishLexicon.entryCount > 10_000)
        assertEquals("國", defaultBundle.chineseConverter.toTraditional("国"))
        assertTrue(LiteBundledResources.defaultEnglishLexicon().entryCount > 10_000)
        assertTrue(LiteBundledResources.defaultReconversionIndex().indexedWordCount > 10_000)
    }
}
