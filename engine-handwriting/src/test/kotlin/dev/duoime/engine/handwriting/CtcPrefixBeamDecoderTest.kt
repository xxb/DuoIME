// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.handwriting

import dev.duoime.core.handwriting.HandwritingCandidate
import dev.duoime.core.model.ChineseVariant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CtcPrefixBeamDecoderTest {

    @Test
    fun dictionaryMapsExact18385ClassesIncludingBlankFullwidthSpaceLastEntryAndAsciiSpace() {
        val lines = List(HandwritingEngineMetadata.EXPECTED_DICT_LINES) { idx ->
            when (idx) {
                0 -> "\u3000"
                1 -> "你"
                2 -> "好"
                HandwritingEngineMetadata.EXPECTED_DICT_LINES - 1 -> "龘"
                else -> "c$idx"
            }
        }
        val dict = PpOcrV5Dictionary.fromLines(lines.asSequence())

        assertEquals(18_383, dict.lineCount)
        assertEquals(18_385, dict.numClasses)
        assertNull("Class 0 must be CTC blank", dict.tokenAt(0))
        assertEquals("Class 1 must preserve U+3000 fullwidth space", "\u3000", dict.tokenAt(1))
        assertEquals("你", dict.tokenAt(2))
        assertEquals("好", dict.tokenAt(3))
        assertEquals("Class 18383 must map to last dict line", "龘", dict.tokenAt(18_383))
        assertEquals("Class 18384 must map to ASCII space", " ", dict.tokenAt(18_384))
        assertNull(dict.tokenAt(18_385))
    }

    @Test
    fun postSoftmaxCtcPrefixBeamMergesRepeatsSeparatesAcrossBlankAndPreservesSpaces() {
        // Indices: 0=blank, 1=U+3000, 2="你", 3="好", 4="A", 5=" "(space)
        val dict = PpOcrV5Dictionary.fromLines(sequenceOf("\u3000", "你", "好", "A"))
        val numClasses = dict.numClasses // 6
        assertEquals(6, numClasses)

        // Timesteps: "你" (merge 2 frames), blank, "好", space(5), "A", blank, "A" -> "你好 A" or "你好 AA"
        val frames = listOf(
            frameProbs(numClasses, 2 to 0.86f, 3 to 0.08f, 0 to 0.06f),
            frameProbs(numClasses, 2 to 0.84f, 0 to 0.16f),
            frameProbs(numClasses, 0 to 0.90f, 3 to 0.10f),
            frameProbs(numClasses, 3 to 0.88f, 2 to 0.07f, 0 to 0.05f),
            frameProbs(numClasses, 5 to 0.82f, 0 to 0.18f),
            frameProbs(numClasses, 4 to 0.85f, 0 to 0.15f),
            frameProbs(numClasses, 0 to 0.92f, 4 to 0.08f),
            frameProbs(numClasses, 4 to 0.87f, 0 to 0.13f)
        )
        val flat = flattenFrames(frames)

        val candidates = CtcPrefixBeamDecoder.decode(
            postSoftmaxProbs = flat,
            timeSteps = frames.size,
            numClasses = numClasses,
            dictionary = dict,
            maxCandidates = 10
        )

        assertTrue("Expected non-empty candidates", candidates.isNotEmpty())
        assertEquals("你好 AA", candidates.first().text)
        assertTrue(
            "Top-1 post-Softmax probability score should stay well above uniform floor",
            candidates.first().score > 0.2f
        )
        // Verify candidate ordering is strictly descending by confidence score
        for (i in 1 until candidates.size) {
            assertTrue(candidates[i - 1].score >= candidates[i].score)
        }
    }

    @Test
    fun singleCharPeakFrameTopKSupplementAddsDistinctAlternativesAboveThreshold() {
        // 0=blank, 1="\u3000", 2..16 = 15 distinct CJK glyphs, 17=' '
        val glyphs = listOf("一", "二", "三", "十", "工", "土", "干", "王", "千", "上", "下", "丁", "七", "九", "人")
        val dict = PpOcrV5Dictionary.fromLines((sequenceOf("\u3000") + glyphs.asSequence()))
        val numClasses = dict.numClasses

        // Frame 0: blank; Frame 1: peak frame with 14 glyphs >= 0.005f and 1 glyph (index 16 = "人") below 0.005f
        val peakMap = linkedMapOf(
            0 to 0.05f,
            2 to 0.55f,
            3 to 0.09f,
            4 to 0.06f,
            5 to 0.045f,
            6 to 0.035f,
            7 to 0.030f,
            8 to 0.025f,
            9 to 0.020f,
            10 to 0.018f,
            11 to 0.016f,
            12 to 0.014f,
            13 to 0.012f,
            14 to 0.010f,
            15 to 0.008f,
            16 to 0.002f
        )
        val frames = listOf(
            frameProbs(numClasses, 0 to 0.99f, 2 to 0.01f),
            frameProbs(numClasses, *peakMap.entries.map { it.key to it.value }.toTypedArray()),
            frameProbs(numClasses, 0 to 0.99f, 2 to 0.01f)
        )

        // Use narrow beam topM=4 so supplement MUST supply glyphs ranked 5..14
        val candidates = CtcPrefixBeamDecoder.decode(
            postSoftmaxProbs = flattenFrames(frames),
            timeSteps = frames.size,
            numClasses = numClasses,
            dictionary = dict,
            maxCandidates = 16,
            beamWidth = 4,
            topMPerFrame = 4
        )

        val texts = candidates.map { it.text }
        assertEquals("一", texts.first())
        assertTrue("Expected supplemented glyphs beyond topM=4, got $texts", texts.size >= 14)
        assertTrue("Expected '九' (prob=0.008 >= 0.005) supplemented", "九" in texts)
        assertEquals("Candidates must be deduplicated", texts.size, texts.toSet().size)
    }

    @Test
    fun traditionalVariantAppliesS2tTransformAndDeduplicatesCollisions() {
        // 0=blank, 1="\u3000", 2="国", 3="國", 4="中", 5=" "
        val dict = PpOcrV5Dictionary.fromLines(sequenceOf("\u3000", "国", "國", "中"))
        val numClasses = dict.numClasses
        val frames = listOf(
            frameProbs(numClasses, 4 to 0.90f, 0 to 0.10f),
            frameProbs(numClasses, 2 to 0.55f, 3 to 0.35f, 0 to 0.10f)
        )
        val s2t: (String) -> String = { text -> text.replace("国", "國") }

        val simpCandidates = CtcPrefixBeamDecoder.decode(
            postSoftmaxProbs = flattenFrames(frames),
            timeSteps = frames.size,
            numClasses = numClasses,
            dictionary = dict,
            variant = ChineseVariant.SIMPLIFIED,
            s2tTransform = s2t
        )
        assertEquals(listOf("中国", "中國"), simpCandidates.take(2).map { it.text })

        val tradCandidates = CtcPrefixBeamDecoder.decode(
            postSoftmaxProbs = flattenFrames(frames),
            timeSteps = frames.size,
            numClasses = numClasses,
            dictionary = dict,
            variant = ChineseVariant.TRADITIONAL,
            s2tTransform = s2t
        )
        assertEquals("中國", tradCandidates.first().text)
        assertEquals(
            "Simplified '中国' and native '中國' must deduplicate to single '中國'",
            1,
            tradCandidates.count { it.text == "中國" }
        )
    }

    @Test
    fun fullwidthSpaceIndex1NormalizesBetweenTokensAndTrimsStandaloneSpace() {
        // 0=blank, 1="\u3000", 2="A", 3="B", 4=" "
        val dict = PpOcrV5Dictionary.fromLines(sequenceOf("\u3000", "A", "B"))
        val numClasses = dict.numClasses
        val frames = listOf(
            frameProbs(numClasses, 2 to 0.90f, 0 to 0.10f),
            frameProbs(numClasses, 1 to 0.90f, 0 to 0.10f),
            frameProbs(numClasses, 3 to 0.90f, 0 to 0.10f)
        )
        val candidates = CtcPrefixBeamDecoder.decode(
            postSoftmaxProbs = flattenFrames(frames),
            timeSteps = frames.size,
            numClasses = numClasses,
            dictionary = dict
        )
        assertEquals("A B", candidates.first().text)
    }

    @Test
    fun supplementScalingAndPostProcessDedupGuaranteeDescendingConfidenceOrdering() {
        // 1) Low other-frame blank product: unscaled supplemental prob would exceed beam top-1,
        //    but blank-product scaling keeps supplemental candidates on the exact CTC probability scale.
        val glyphs = listOf("一", "二", "三", "十", "工", "土", "干")
        val dict = PpOcrV5Dictionary.fromLines(sequenceOf("\u3000") + glyphs.asSequence())
        val numClasses = dict.numClasses
        val lowBlankFrames = listOf(
            frameProbs(numClasses, 0 to 0.25f, 2 to 0.75f),
            frameProbs(
                numClasses,
                0 to 0.05f,
                2 to 0.30f,
                3 to 0.20f,
                4 to 0.15f,
                5 to 0.12f,
                6 to 0.08f,
                7 to 0.06f,
                8 to 0.04f
            ),
            frameProbs(numClasses, 0 to 0.25f, 2 to 0.75f)
        )
        val scaledCandidates = CtcPrefixBeamDecoder.decode(
            postSoftmaxProbs = flattenFrames(lowBlankFrames),
            timeSteps = lowBlankFrames.size,
            numClasses = numClasses,
            dictionary = dict,
            maxCandidates = 10,
            beamWidth = 2,
            topMPerFrame = 2
        )
        assertTrue(scaledCandidates.size >= 6)
        for (i in 1 until scaledCandidates.size) {
            assertTrue(
                "Expected descending confidence at $i: $scaledCandidates",
                scaledCandidates[i - 1].score >= scaledCandidates[i].score
            )
        }

        // 2) Zero other-frame blank product falls back cleanly below base.last().score while staying descending
        val zeroBlankFrames = listOf(
            frameProbs(numClasses, 2 to 1.0f),
            frameProbs(
                numClasses,
                0 to 0.10f,
                2 to 0.40f,
                3 to 0.20f,
                4 to 0.15f,
                5 to 0.10f,
                6 to 0.05f
            )
        )
        val zeroFallbackCandidates = CtcPrefixBeamDecoder.decode(
            postSoftmaxProbs = flattenFrames(zeroBlankFrames),
            timeSteps = zeroBlankFrames.size,
            numClasses = numClasses,
            dictionary = dict,
            maxCandidates = 8,
            beamWidth = 2,
            topMPerFrame = 2
        )
        assertTrue(zeroFallbackCandidates.isNotEmpty())
        for (i in 1 until zeroFallbackCandidates.size) {
            assertTrue(
                "Expected descending confidence in zero-blank fallback at $i: $zeroFallbackCandidates",
                zeroFallbackCandidates[i - 1].score >= zeroFallbackCandidates[i].score
            )
        }

        // 3) Post-process dedup promotes a higher-scoring S2T-merged candidate to top-1 BEFORE truncation
        val merged = CtcPrefixBeamDecoder.postProcessCandidates(
            candidates = listOf(
                HandwritingCandidate("國", 0.25f),
                HandwritingCandidate("甲", 0.50f),
                HandwritingCandidate("乙", 0.40f),
                HandwritingCandidate("国", 0.75f)
            ),
            variant = ChineseVariant.TRADITIONAL,
            s2tTransform = { it.replace("国", "國") },
            maxCandidates = 2
        )
        assertEquals(listOf("國", "甲"), merged.map { it.text })
        assertEquals(0.75f, merged[0].score, 1e-6f)
        assertEquals(0.50f, merged[1].score, 1e-6f)
    }

    private fun frameProbs(numClasses: Int, vararg entries: Pair<Int, Float>): FloatArray {
        val row = FloatArray(numClasses)
        for ((idx, prob) in entries) {
            row[idx] = prob
        }
        return row
    }

    private fun flattenFrames(frames: List<FloatArray>): FloatArray {
        val stride = frames.first().size
        val flat = FloatArray(frames.size * stride)
        frames.forEachIndexed { t, row ->
            row.copyInto(flat, destinationOffset = t * stride)
        }
        return flat
    }
}
