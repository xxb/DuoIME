// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.handwriting

import dev.duoime.core.handwriting.HandwritingCandidate
import dev.duoime.core.handwriting.HandwritingRequest
import dev.duoime.core.handwriting.HandwritingStatus
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.sketch.SketchPoint
import dev.duoime.core.sketch.SketchStroke
import dev.duoime.core.sketch.SketchTool
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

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
        assertNull(dict.tokenAt(0), "Class 0 must be CTC blank")
        assertEquals("\u3000", dict.tokenAt(1), "Class 1 must preserve U+3000 fullwidth space")
        assertEquals("你", dict.tokenAt(2))
        assertEquals("好", dict.tokenAt(3))
        assertEquals("龘", dict.tokenAt(18_383), "Class 18383 must map to last dict line")
        assertEquals(" ", dict.tokenAt(18_384), "Class 18384 must map to ASCII space")
        assertNull(dict.tokenAt(18_385))
    }

    @Test
    fun postSoftmaxCtcPrefixBeamMergesRepeatsSeparatesAcrossBlankAndPreservesSpaces() {
        val dict = PpOcrV5Dictionary.fromLines(sequenceOf("\u3000", "你", "好", "A"))
        val numClasses = dict.numClasses
        assertEquals(6, numClasses)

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

        assertTrue(candidates.isNotEmpty(), "Expected non-empty candidates")
        assertEquals("你好 AA", candidates.first().text)
        assertTrue(
            candidates.first().score > 0.2f,
            "Top-1 post-Softmax probability score should stay well above uniform floor"
        )
        for (i in 1 until candidates.size) {
            assertTrue(candidates[i - 1].score >= candidates[i].score)
        }
    }

    @Test
    fun singleCharPeakFrameTopKSupplementAddsDistinctAlternativesAboveThreshold() {
        val glyphs = listOf("一", "二", "三", "十", "工", "土", "干", "王", "千", "上", "下", "丁", "七", "九", "人")
        val dict = PpOcrV5Dictionary.fromLines((sequenceOf("\u3000") + glyphs.asSequence()))
        val numClasses = dict.numClasses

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
        assertTrue(texts.size >= 14, "Expected supplemented glyphs beyond topM=4, got $texts")
        assertTrue("九" in texts, "Expected '九' (prob=0.008 >= 0.005) supplemented")
        assertEquals(texts.size, texts.toSet().size, "Candidates must be deduplicated")
    }

    @Test
    fun traditionalVariantAppliesS2tTransformAndDeduplicatesCollisions() {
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
            1,
            tradCandidates.count { it.text == "中國" },
            "Simplified '中国' and native '中國' must deduplicate to single '中國'"
        )
    }

    @Test
    fun fullwidthSpaceIndex1NormalizesBetweenTokensAndTrimsStandaloneSpace() {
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
                scaledCandidates[i - 1].score >= scaledCandidates[i].score,
                "Expected descending confidence at $i: $scaledCandidates"
            )
        }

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
                zeroFallbackCandidates[i - 1].score >= zeroFallbackCandidates[i].score,
                "Expected descending confidence in zero-blank fallback at $i: $zeroFallbackCandidates"
            )
        }

        val colliding = listOf(
            HandwritingCandidate("中国", 0.50f),
            HandwritingCandidate("人民", 0.45f),
            HandwritingCandidate("中國", 0.60f)
        )
        val sorted = CtcPrefixBeamDecoder.postProcessCandidates(
            candidates = colliding,
            variant = ChineseVariant.TRADITIONAL,
            s2tTransform = { it.replace("国", "國") },
            maxCandidates = 10
        )
        assertEquals(listOf("中國", "人民"), sorted.map { it.text })
        assertEquals(0.60f, sorted.first().score, 1e-6f)
    }

    @Test
    fun tensorHandwritingRecognizerUnifiesRasterMathAndBeamDecoderAcrossPlatforms() = runTest {
        val dict = PpOcrV5Dictionary.fromText("\u3000\n你\n好\n")
        val numClasses = dict.numClasses
        val frames = listOf(
            frameProbs(numClasses, 2 to 0.90f, 0 to 0.10f),
            frameProbs(numClasses, 0 to 0.90f, 3 to 0.10f),
            frameProbs(numClasses, 3 to 0.88f, 0 to 0.12f)
        )
        var closeCount = 0
        val backend = object : HandwritingTensorInferenceBackend {
            override val status: HandwritingStatus = HandwritingStatus.READY
            override val dictionary: PpOcrV5Dictionary = dict
            override fun runInference(tensor: RasterizedHandwritingTensor): HandwritingLogitsOutput =
                HandwritingLogitsOutput(flattenFrames(frames), frames.size, numClasses)
            override fun reload(): HandwritingStatus = HandwritingStatus.READY
            override fun close() {
                closeCount++
            }
        }
        val stroke = SketchStroke(
            id = 1L,
            tool = SketchTool.PEN,
            points = listOf(SketchPoint(0.2f, 0.3f), SketchPoint(0.8f, 0.7f))
        )
        val plan = HandwritingRasterMath.computePlan(listOf(stroke), aspectRatio = 1.6f)
        assertNotNull(plan)

        val recognizer = TensorHandwritingRecognizer(
            rasterizer = { strokes, ratio ->
                val p = HandwritingRasterMath.computePlan(strokes, ratio) ?: return@TensorHandwritingRecognizer null
                val pixels = IntArray(p.scaledWidth * p.targetHeight) { 0xFFFFFFFF.toInt() }
                HandwritingRasterMath.buildNormalizedNchwTensor(pixels, p.scaledWidth, p.tensorWidth, p.targetHeight)
            },
            backend = backend
        )
        val result = recognizer.recognize(
            HandwritingRequest(
                strokes = listOf(stroke),
                aspectRatio = 1.6f,
                variant = ChineseVariant.SIMPLIFIED
            )
        )
        assertEquals(HandwritingStatus.READY, result.status)
        assertEquals("你好", result.candidates.first().text)

        // Close is idempotent
        recognizer.close()
        recognizer.close()
        assertEquals(1, closeCount)
    }

    private fun frameProbs(numClasses: Int, vararg pairs: Pair<Int, Float>): FloatArray {
        val arr = FloatArray(numClasses)
        for ((idx, prob) in pairs) {
            arr[idx] = prob
        }
        return arr
    }

    private fun flattenFrames(frames: List<FloatArray>): FloatArray {
        val stride = frames.first().size
        val out = FloatArray(frames.size * stride)
        frames.forEachIndexed { t, frame ->
            frame.copyInto(out, destinationOffset = t * stride)
        }
        return out
    }
}
