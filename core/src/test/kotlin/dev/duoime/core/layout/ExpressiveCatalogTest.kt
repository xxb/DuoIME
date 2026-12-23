// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.layout

import dev.duoime.core.model.SymbolTabId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExpressiveCatalogTest {

    @Test
    fun emojiAndKaomojiCatalogsHaveZeroDuplicatesAndSafeCounts() {
        val emojis = ExpressiveCatalog.allEmojis
        assertEquals(7, ExpressiveCatalog.emojiSections.size)
        assertTrue("Expected curated emoji catalog >= 250, got ${emojis.size}", emojis.size >= 250)
        val emojiDuplicates = emojis.groupingBy { it }.eachCount().filter { it.value > 1 }
        assertTrue("Duplicate emojis found: $emojiDuplicates", emojiDuplicates.isEmpty())

        val kaomoji = ExpressiveCatalog.allKaomoji
        assertEquals(6, ExpressiveCatalog.kaomojiSections.size)
        assertTrue("Expected curated kaomoji catalog >= 90, got ${kaomoji.size}", kaomoji.size >= 90)
        val kaomojiDuplicates = kaomoji.groupingBy { it }.eachCount().filter { it.value > 1 }
        assertTrue("Duplicate kaomoji found: $kaomojiDuplicates", kaomojiDuplicates.isEmpty())

        // All 3 styles requested: concise, cute Japanese, long action kaomoji
        assertTrue(kaomoji.containsAll(listOf("^_^", "QAQ", "Orz", "(｡･ω･｡)", "(=^･ω･^=)", "¯\\_(ツ)_/¯")))
        assertTrue(kaomoji.contains("(╯°□°）╯︵ ┻━┻"))
        assertTrue(kaomoji.contains("ε=ε=ε=┏(゜ロ゜;)┛"))
    }

    @Test
    fun kaomojiUsesOnlyBmpGlyphSafeCharacters() {
        val forbiddenRanges = listOf(
            // Combining Diacritical Marks
            0x0300..0x036F,
            // Arabic
            0x0600..0x06FF,
            // Kannada
            0x0C80..0x0CFF,
            // Thai
            0x0E00..0x0E7F,
            // Tibetan
            0x0F00..0x0FFF,
            // Burmese
            0x1000..0x109F,
            // Cherokee
            0x13A0..0x13FF,
            // Hangul Compatibility Jamo
            0x3130..0x318F,
            // Hangul
            0xAC00..0xD7AF
        )
        for (item in ExpressiveCatalog.allKaomoji) {
            for (ch in item) {
                assertFalse("Surrogate found in kaomoji '$item'", ch.isSurrogate())
                for (range in forbiddenRanges) {
                    assertFalse(
                        "Tofu-prone char U+${ch.code.toString(16)} found in kaomoji '$item'",
                        ch.code in range
                    )
                }
            }
        }
    }

    @Test
    fun adaptiveSpansMapEmojisAndKaomojiCleanly() {
        assertEquals(1, ExpressiveCatalog.resolveSymbolTileSpan(SymbolTabId.EMOJI, "😂", columns = 6))
        assertEquals(1, ExpressiveCatalog.resolveSymbolTileSpan(SymbolTabId.COMMON, "，", columns = 6))
        assertEquals(2, ExpressiveCatalog.resolveSymbolTileSpan(SymbolTabId.KAOMOJI, "^_^", columns = 6))
        assertEquals(2, ExpressiveCatalog.resolveSymbolTileSpan(SymbolTabId.KAOMOJI, "(￣▽￣)", columns = 6))
        assertEquals(3, ExpressiveCatalog.resolveSymbolTileSpan(SymbolTabId.KAOMOJI, "(╯°□°）╯︵ ┻━┻", columns = 6))
        assertEquals(
            6,
            ExpressiveCatalog.resolveSymbolTileSpan(SymbolTabId.KAOMOJI, "☆*:.｡.o(≧▽≦)o.｡.:*☆", columns = 6)
        )
    }

    @Test
    fun recentExpressiveHelpersMaintainMruOrderDeduplicateAndCap() {
        val initial = listOf("😄", "😂", "invalid_emoji", "👍")
        val sanitized = ExpressiveCatalog.sanitizeRecentExpressive(
            initial,
            ExpressiveCatalog.MAX_RECENT_EMOJIS,
            ExpressiveCatalog::isKnownEmoji
        )
        assertEquals(listOf("😄", "😂", "👍"), sanitized)

        val bumped = ExpressiveCatalog.recordRecentExpressive(
            sanitized,
            "👍",
            ExpressiveCatalog.MAX_RECENT_EMOJIS,
            ExpressiveCatalog::isKnownEmoji
        )
        assertEquals(listOf("👍", "😄", "😂"), bumped)

        val unknownIgnored = ExpressiveCatalog.recordRecentExpressive(
            bumped,
            "not-in-catalog",
            ExpressiveCatalog.MAX_RECENT_EMOJIS,
            ExpressiveCatalog::isKnownEmoji
        )
        assertEquals(bumped, unknownIgnored)

        var capped = emptyList<String>()
        for (emoji in ExpressiveCatalog.allEmojis.take(30)) {
            capped = ExpressiveCatalog.recordRecentExpressive(
                capped,
                emoji,
                ExpressiveCatalog.MAX_RECENT_EMOJIS,
                ExpressiveCatalog::isKnownEmoji
            )
        }
        assertEquals(ExpressiveCatalog.MAX_RECENT_EMOJIS, capped.size)
        assertEquals(ExpressiveCatalog.allEmojis[29], capped.first())
    }

    @Test
    fun triggerCatalogMatchesWordsPinyinsMetaKeywordsRecentsAndFilters() {
        // Simplified & Traditional words
        val happySimp = ExpressiveTriggerCatalog.matchCandidates(listOf("开心"), "kai'xin")
        assertTrue(happySimp.contains("😄"))
        assertTrue(happySimp.contains("(≧▽≦)"))

        val happyTrad = ExpressiveTriggerCatalog.matchCandidates(listOf("開心"), "kai'xin")
        assertEquals(happySimp, happyTrad)

        val likeTrad = ExpressiveTriggerCatalog.matchCandidates(listOf("點讚"), "dian'zan")
        assertTrue(likeTrad.contains("👍"))

        val shrug = ExpressiveTriggerCatalog.matchCandidates(listOf("摊手"), "tan'shou")
        assertTrue(shrug.contains("¯\\_(ツ)_/¯"))

        val speechless = ExpressiveTriggerCatalog.matchCandidates(listOf("无语"), "wu'yu")
        assertTrue(speechless.contains("😑"))

        // Pinyin / shorthand triggers
        assertTrue(ExpressiveTriggerCatalog.matchCandidates(listOf("无匹配"), "xiaoku").contains("😂"))
        assertTrue(ExpressiveTriggerCatalog.matchCandidates(listOf("无匹配"), "xianzhuo").contains("(╯°□°）╯︵ ┻━┻"))
        assertTrue(ExpressiveTriggerCatalog.matchCandidates(listOf("无匹配"), "qaq").contains("QAQ"))
        assertTrue(ExpressiveTriggerCatalog.matchCandidates(listOf("无匹配"), "tan'shou").contains("¯\\_(ツ)_/¯"))

        // Meta keywords prioritize recents
        val metaKaomoji = ExpressiveTriggerCatalog.matchCandidates(
            topCandidateTexts = listOf("颜文字"),
            rawPreedit = "yan'wen'zi",
            recentKaomoji = listOf("ʕ•ᴥ•ʔ", "Orz")
        )
        assertEquals("ʕ•ᴥ•ʔ", metaKaomoji[0])
        assertEquals("Orz", metaKaomoji[1])
        assertEquals(4, metaKaomoji.size)

        val metaYwz = ExpressiveTriggerCatalog.matchCandidates(
            topCandidateTexts = listOf("原文"),
            rawPreedit = "ywz",
            recentKaomoji = listOf("QAQ")
        )
        assertEquals("QAQ", metaYwz[0])

        val metaEmoji = ExpressiveTriggerCatalog.matchCandidates(
            topCandidateTexts = listOf("表情"),
            rawPreedit = "biao'qing",
            recentEmojis = listOf("🐱", "☕")
        )
        assertEquals("🐱", metaEmoji[0])
        assertEquals("☕", metaEmoji[1])

        // Full sentences do NOT trigger
        assertTrue(ExpressiveTriggerCatalog.matchCandidates(listOf("我很开心"), "wo'hen'kai'xin").isEmpty())

        // Recent boosting, isEmojiSupported filtering, existingTexts dedup, maxResults cap
        val boosted = ExpressiveTriggerCatalog.matchCandidates(
            topCandidateTexts = listOf("开心"),
            rawPreedit = "kaixin",
            recentEmojis = listOf("🥳"),
            recentKaomoji = listOf("(*^▽^*)"),
            existingTexts = setOf("😄"),
            isEmojiSupported = { it != "😊" },
            maxResults = 3
        )
        assertEquals(3, boosted.size)
        assertEquals("🥳", boosted[0])
        assertFalse(boosted.contains("😄"))
        assertFalse(boosted.contains("😊"))
        assertTrue(boosted.contains("(*^▽^*)"))
    }

    @Test
    fun allTriggerCatalogReferencesExistInExpressiveCatalog() {
        val (emojis, kaomoji) = ExpressiveTriggerCatalog.allReferencedItems()
        assertTrue(emojis.isNotEmpty())
        assertTrue(kaomoji.isNotEmpty())
        val missingEmojis = emojis.filterNot(ExpressiveCatalog::isKnownEmoji)
        val missingKaomoji = kaomoji.filterNot(ExpressiveCatalog::isKnownKaomoji)
        assertTrue("Unknown trigger emojis: $missingEmojis", missingEmojis.isEmpty())
        assertTrue("Unknown trigger kaomoji: $missingKaomoji", missingKaomoji.isEmpty())
    }
}
