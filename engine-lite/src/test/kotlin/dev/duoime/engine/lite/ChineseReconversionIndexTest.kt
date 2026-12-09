// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.lite

import dev.duoime.core.model.ChineseVariant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

class ChineseReconversionIndexTest {

    companion object {
        private lateinit var index: ChineseReconversionIndex

        @JvmStatic
        @BeforeClass
        fun setUpClass() {
            index = LiteBundledResources.defaultReconversionIndex()
            assertTrue(
                "Expected non-empty reverse index, got ${index.indexedWordCount}",
                index.indexedWordCount > 10_000
            )
        }
    }

    @Test
    fun `collapsed cursor reconverts known phrase, typo pair, and single hanzi`() {
        val phrase = index.lookup(
            textBeforeCursor = "我今天行使权利",
            selectedText = "",
            variant = ChineseVariant.SIMPLIFIED
        )
        assertNotNull(phrase)
        assertEquals("权利", phrase!!.targetText)
        assertFalse(phrase.isSelection)
        assertTrue("Expected '权力' in ${phrase.candidates}", "权力" in phrase.candidates)
        assertFalse("Must exclude original text", "权利" in phrase.candidates)

        // 2-char typo pair not in dictionary ("水国") resolves via per-char pinyin ("shui guo") to "水果"
        val typoPair = index.lookup(
            textBeforeCursor = "去买水国",
            selectedText = "",
            variant = ChineseVariant.SIMPLIFIED
        )
        assertNotNull(typoPair)
        assertEquals("水国", typoPair!!.targetText)
        assertTrue("Expected '水果' in ${typoPair.candidates}", "水果" in typoPair.candidates)

        // Single-char fallback when trailing char doesn't form a phrase with homophones
        val single = index.lookup(
            textBeforeCursor = "abc买",
            selectedText = "",
            variant = ChineseVariant.SIMPLIFIED
        )
        assertNotNull(single)
        assertEquals("买", single!!.targetText)
        assertTrue("Expected '卖' in ${single.candidates}", "卖" in single.candidates)
    }

    @Test
    fun `explicit hanzi selection and traditional chinese variant reconvert accurately`() {
        val selected = index.lookup(
            textBeforeCursor = "行使",
            selectedText = "权利",
            variant = ChineseVariant.SIMPLIFIED
        )
        assertNotNull(selected)
        assertEquals("权利", selected!!.targetText)
        assertTrue(selected.isSelection)
        assertTrue("权力" in selected.candidates)

        val trad = index.lookup(
            textBeforeCursor = "行使權利",
            selectedText = "",
            variant = ChineseVariant.TRADITIONAL
        )
        assertNotNull(trad)
        assertEquals("權利", trad!!.targetText)
        assertTrue("Expected Traditional '權力' in ${trad.candidates}", "權力" in trad.candidates)
        assertFalse("權利" in trad.candidates)
    }

    @Test
    fun `non-hanzi and empty contexts return null`() {
        assertNull(index.lookup("hello world", "", ChineseVariant.SIMPLIFIED))
        assertNull(index.lookup("你好 ", "", ChineseVariant.SIMPLIFIED))
        assertNull(index.lookup("", "hello", ChineseVariant.SIMPLIFIED))
        assertNull(index.lookup("", "你好!", ChineseVariant.SIMPLIFIED))
        assertNull(index.lookup("", "", ChineseVariant.SIMPLIFIED))
    }
}
