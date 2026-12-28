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

        // Default maxCandidates (80) must not truncate below 80 (regression guard for KMP expect defaults)
        val manyShi = (1..35).asSequence().map { idx -> "shi\t字$idx\t${1000 - idx}" }
        val shiDict = PinyinDictionary.fromLines(manyShi)
        val shiTokens = PinyinTokenizer.tokenizeQuanpin("shi")
        val results = shiDict.query(shiTokens, ChineseVariant.SIMPLIFIED, ChineseConverter())
        assertEquals(35, results.size)
    }
}
