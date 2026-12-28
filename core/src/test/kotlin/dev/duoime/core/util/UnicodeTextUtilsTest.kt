// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.util

import dev.duoime.core.engine.JvmGraphemeBreakProvider
import dev.duoime.core.engine.PureKotlinGraphemeBreakProvider
import dev.duoime.core.protocol.ExtensionConfigParser
import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class UnicodeTextUtilsTest {

    @Test
    fun asciiLowercaseConvertsAsciiOnlyAndReusesAlreadyLowercaseInstance() {
        val alreadyLower = "nihao_123中文"
        assertSame(alreadyLower, asciiLowercase(alreadyLower))
        assertEquals("github_cli_v2", asciiLowercase("GitHub_CLI_V2"))
        assertEquals("abc\u0130中文😀", asciiLowercase("ABC\u0130中文😀"))
    }

    @Test
    fun utf16CodePointHelpersMatchJvmSemanticsAcrossBmpSurrogatesAndLoneSurrogates() {
        // Includes BMP, supplementary emoji, lone high/low surrogates, and reversed surrogates
        val samples = listOf(
            "",
            "abc",
            "你好世界",
            "a😀b🚀c",
            "\uD83D",
            "\uDE00",
            "\uDE00\uD83D",
            "x\uD83D\uDE00\uD83D"
        )
        for (sample in samples) {
            assertEquals(sample.codePointCount(0, sample.length), countCodePoints(sample))
            var idx = 0
            while (idx < sample.length) {
                val expectedCp = sample.codePointAt(idx)
                assertEquals(expectedCp, codePointAtUtf16(sample, idx))
                assertEquals(Character.charCount(expectedCp), utf16CharCount(expectedCp))
                idx += utf16CharCount(expectedCp)
            }
            val cpTotal = countCodePoints(sample)
            for (step in 0..cpTotal) {
                assertEquals(
                    sample.offsetByCodePoints(0, step),
                    utf16OffsetByCodePoints(sample, 0, step)
                )
                assertEquals(
                    sample.offsetByCodePoints(sample.length, -step),
                    utf16OffsetByCodePoints(sample, sample.length, -step)
                )
            }
        }
    }

    @Test
    fun rtlAndBidiControlDetectionCoversScriptsControlsAndExcludesLtrAndBom() {
        // Hebrew, Arabic, Arabic-Indic digits, ALM, Syriac, Thaana, NKo, RLM/RLO/RLI,
        // Arabic presentation forms A/B, Cypriot Syllabary (U+10800), and Adlam (U+1E900).
        val expectedTrue = listOf(
            0x05D0,
            0x0627,
            0x0661,
            0x061C,
            0x0710,
            0x0780,
            0x07CA,
            0x200F,
            0x202E,
            0x2067,
            0xFB50,
            0xFE70,
            0x10800,
            0x1E900
        )
        for (cp in expectedTrue) {
            assertTrue("Expected RTL/bidi true for U+${cp.toString(16)}", isRtlOrBidiControlCodePoint(cp))
        }

        // Latin, Greek, Cyrillic, Hanzi, Hiragana, Hangul, BOM (U+FEFF), Emoji,
        // plus non-RTL chars inside Arabic block: U+060C (CS), U+06F0..U+06F9 (EN), U+064B (NSM).
        val expectedFalse = listOf(
            'A'.code,
            'z'.code,
            '0'.code,
            0x03B1,
            0x0410,
            0x060C,
            0x064B,
            0x06F0,
            0x06F5,
            0x06F9,
            0x4E2D,
            0x3042,
            0xAC00,
            0xFEFF,
            0x1F600
        )
        for (cp in expectedFalse) {
            assertFalse("Expected RTL/bidi false for U+${cp.toString(16)}", isRtlOrBidiControlCodePoint(cp))
        }
    }

    @Test
    fun decodeBase64StrictHandlesStandardUrlSafePaddingAndMalformedInputs() {
        val payloads = listOf(
            byteArrayOf(1),
            byteArrayOf(1, 2),
            byteArrayOf(1, 2, 3),
            byteArrayOf(0xFB.toByte(), 0xEF.toByte(), 0xFF.toByte(), 0xFE.toByte()),
            """{"version":1,"hostName":"DuoIME+Test/中文😀"}""".encodeToByteArray()
        )
        for (payload in payloads) {
            val stdPadded = Base64.getEncoder().encodeToString(payload)
            val stdUnpadded = Base64.getEncoder().withoutPadding().encodeToString(payload)
            val urlPadded = Base64.getUrlEncoder().encodeToString(payload)
            val urlUnpadded = Base64.getUrlEncoder().withoutPadding().encodeToString(payload)

            assertArrayEquals(payload, decodeBase64Strict(stdPadded, 1024))
            assertArrayEquals(payload, decodeBase64Strict(stdUnpadded, 1024))
            assertArrayEquals(payload, decodeBase64Strict(urlPadded, 1024))
            assertArrayEquals(payload, decodeBase64Strict(urlUnpadded, 1024))
        }

        // Malformed / boundary rejections
        assertNull(decodeBase64Strict("", 1024))
        assertNull(decodeBase64Strict("A", 1024)) // len % 4 == 1
        assertNull(decodeBase64Strict("e3=", 1024)) // padding with len % 4 != 0
        assertNull(decodeBase64Strict("e=30", 1024)) // non-trailing padding
        assertNull(decodeBase64Strict("e===", 1024)) // > 2 pad chars
        assertNull(decodeBase64Strict("ab+_", 1024)) // mixed standard '+' and URL '_'
        assertNull(decodeBase64Strict("ab/-", 1024)) // mixed standard '/' and URL '-'
        assertNull(decodeBase64Strict("e30!", 1024)) // invalid char
        assertNull(decodeBase64Strict("e30=", 1)) // exceeds maxDecodedBytes (decodes to 2 bytes)
        assertArrayEquals("{}".encodeToByteArray(), decodeBase64Strict("e30=", 2))
    }

    @Test
    fun extensionConfigParserRejectsInvalidUtf8AndMixedBase64AndPreservesLiteralEmojiInPercentEncoding() {
        // Invalid UTF-8 sequences: overlong slash, truncated 3-byte char, UTF-16 surrogate in UTF-8
        assertNull(ExtensionConfigParser.parseFromPrivateImeOptions("dev.duoime.ext.v1=%7B%C0%AF%7D"))
        assertNull(ExtensionConfigParser.parseFromPrivateImeOptions("dev.duoime.ext.v1=%7B%E2%82%7D"))
        assertNull(ExtensionConfigParser.parseFromPrivateImeOptions("dev.duoime.ext.v1=%7B%ED%A0%80%7D"))
        // Base64 encoding invalid UTF-8 bytes
        val badUtf8B64 = Base64.getEncoder().encodeToString(byteArrayOf(0x7B, 0xFF.toByte(), 0x7D))
        assertNull(ExtensionConfigParser.parseFromPrivateImeOptions("dev.duoime.ext.v1=base64:$badUtf8B64"))
        // Mixed Base64 standard & URL alphabets
        assertNull(ExtensionConfigParser.parseFromPrivateImeOptions("dev.duoime.ext.v1=base64:eyJ2+_0="))

        // Literal supplementary emoji inside percent-encoded privateImeOptions survives intact
        val percentWithLiteralEmoji = "%7B%22version%22%3A1%2C%22hostName%22%3A%22Deck😀%22%7D"
        val parsed = ExtensionConfigParser.parseFromPrivateImeOptions("dev.duoime.ext.v1=$percentWithLiteralEmoji")
        assertNotNull(parsed)
        assertEquals("Deck😀", parsed!!.hostName)
    }

    @Test
    fun pureKotlinAndJvmGraphemeProvidersSegmentClustersAccurately() {
        val cases = listOf(
            "a👨‍👩‍👧‍👦b" to listOf(0, 1, 1 + "👨‍👩‍👧‍👦".length, 2 + "👨‍👩‍👧‍👦".length),
            "👩‍⚕️x" to listOf(0, "👩‍⚕️".length, "👩‍⚕️".length + 1),
            "❤️‍🔥x" to listOf(0, "❤️‍🔥".length, "❤️‍🔥".length + 1),
            "🏳️‍🌈x" to listOf(0, "🏳️‍🌈".length, "🏳️‍🌈".length + 1),
            "e\u0301x" to listOf(0, 2, 3),
            "👍🏽!" to listOf(0, "👍🏽".length, "👍🏽".length + 1),
            "🇺🇸🇯🇵" to listOf(0, 4, 8),
            "1\uFE0F\u20E3a" to listOf(0, 3, 4),
            "a\r\nb" to listOf(0, 1, 3, 4),
            "\t\u0301" to listOf(0, 1, 2),
            "a\u200Db" to listOf(0, 2, 3),
            "a\u200D\nb" to listOf(0, 2, 3, 4),
            "\n\u0301" to listOf(0, 1, 2),
            "\u0915\u093Ex" to listOf(0, 2, 3),
            "\u1100\u1161\u11A8!" to listOf(0, 3, 4),
            "\uAC00\u11A8!" to listOf(0, 2, 3)
        )
        for ((text, expectedBoundaries) in cases) {
            for (provider in listOf(PureKotlinGraphemeBreakProvider, JvmGraphemeBreakProvider)) {
                val forward = mutableListOf(0)
                var pos = 0
                while (pos < text.length) {
                    pos = provider.followingBoundary(text, pos)
                    forward += pos
                }
                assertEquals("Forward boundaries for '$text' ($provider)", expectedBoundaries, forward)

                val backward = mutableListOf(text.length)
                pos = text.length
                while (pos > 0) {
                    pos = provider.precedingBoundary(text, pos)
                    backward += pos
                }
                assertEquals(
                    "Backward boundaries for '$text' ($provider)",
                    expectedBoundaries.reversed(),
                    backward
                )
            }
        }
    }

    @Test
    fun utf16OffsetByCodePointsThrowsIndexOutOfBoundsIncludingIntMinValue() {
        val text = "a😀b"
        assertTrue(runCatching { utf16OffsetByCodePoints(text, 0, 4) }.exceptionOrNull() is IndexOutOfBoundsException)
        assertTrue(runCatching { utf16OffsetByCodePoints(text, 4, -4) }.exceptionOrNull() is IndexOutOfBoundsException)
        assertTrue(
            runCatching { utf16OffsetByCodePoints(text, 4, Int.MIN_VALUE) }
                .exceptionOrNull() is IndexOutOfBoundsException
        )
        assertTrue(runCatching { utf16OffsetByCodePoints(text, -1, 0) }.exceptionOrNull() is IndexOutOfBoundsException)
        assertTrue(runCatching { utf16OffsetByCodePoints(text, 5, 0) }.exceptionOrNull() is IndexOutOfBoundsException)
    }

    @Test
    fun graphemeClustersPublicApiHandlesClampedBoundsZwjAndLongCharSequences() {
        val emojiText = "a👨‍👩‍👧‍👦🇺🇸b"
        assertEquals(0, dev.duoime.core.engine.GraphemeClusters.count(""))
        assertEquals(4, dev.duoime.core.engine.GraphemeClusters.count(emojiText))
        assertEquals(0, dev.duoime.core.engine.GraphemeClusters.precedingBoundary(emojiText, -5))
        assertEquals(emojiText.length, dev.duoime.core.engine.GraphemeClusters.followingBoundary(emojiText, 999))
        val afterFamily = 1 + "👨‍👩‍👧‍👦".length
        assertEquals(1, dev.duoime.core.engine.GraphemeClusters.precedingBoundary(emojiText, afterFamily))
        assertEquals(afterFamily, dev.duoime.core.engine.GraphemeClusters.followingBoundary(emojiText, 1))

        // Long CharSequence (> 1024 chars) exercises bounded surrogate-aligned slicing around offset
        val prefix = "x".repeat(600)
        val suffix = "y".repeat(600)
        val longSeq: CharSequence = StringBuilder(prefix).append("👨‍👩‍👧‍👦").append(suffix)
        val famStart = prefix.length
        val famEnd = famStart + "👨‍👩‍👧‍👦".length
        assertEquals(famEnd, dev.duoime.core.engine.GraphemeClusters.followingBoundary(longSeq, famStart))
        assertEquals(famStart, dev.duoime.core.engine.GraphemeClusters.precedingBoundary(longSeq, famEnd))

        // Large 10,000-char single-pass O(N) cluster counting matches exact count
        val tenThousand = "a".repeat(10_000)
        assertEquals(10_000, dev.duoime.core.engine.GraphemeClusters.count(tenThousand))
        assertEquals(10_000, PureKotlinGraphemeBreakProvider.countClusters(tenThousand))
        assertEquals(4, PureKotlinGraphemeBreakProvider.countClusters(emojiText))
    }
}
