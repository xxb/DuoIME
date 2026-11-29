// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.voice.offline

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KaldiFbankAndLfrTest {

    private fun buildGoldenSignal1Sec(): ShortArray {
        val sr = 16_000
        return ShortArray(sr) { i ->
            val env = 0.4 + 0.6 * (i.toDouble() / sr.toDouble())
            val v = env * (
                8500.0 * sin(2.0 * PI * 337.0 * i / sr) +
                    4200.0 * sin(2.0 * PI * 1217.0 * i / sr + 0.3) +
                    2700.0 * cos(2.0 * PI * 2897.0 * i / sr)
                )
            v.roundToInt().toShort()
        }
    }

    @Test
    fun radix2FftMatchesDirectDftWithinFloatPrecision() {
        val n = 512
        val re = FloatArray(n) { i ->
            if (i < 400) (sin(2.0 * PI * 13.0 * i / n) + 0.5 * cos(2.0 * PI * 47.0 * i / n)).toFloat() else 0f
        }
        val im = FloatArray(n)
        val power = FloatArray(n / 2)
        val inputCopy = re.copyOf()

        Radix2Fft(n).computePowerSpectrum(re, im, power)

        var maxRelErr = 0.0
        for (k in listOf(0, 1, 13, 47, 128, 255)) {
            var dftRe = 0.0
            var dftIm = 0.0
            for (idx in 0 until 400) {
                val angle = -2.0 * PI * k * idx / n
                dftRe += inputCopy[idx] * cos(angle)
                dftIm += inputCopy[idx] * sin(angle)
            }
            val expectedPower = dftRe * dftRe + dftIm * dftIm
            val denom = maxOf(1.0, expectedPower)
            maxRelErr = maxOf(maxRelErr, abs(power[k].toDouble() - expectedPower) / denom)
        }
        assertTrue("Expected FFT power spectrum relative error < 1e-4, got $maxRelErr", maxRelErr < 1e-4)
    }

    private val extractor = KaldiFbankExtractor()

    @Test
    fun kaldiFbankMatchesDoublePrecisionGoldenReferenceWithin1e4() {
        val pcm = buildGoldenSignal1Sec()
        val fbank = extractor.extract(pcm, normalizeSamples = false)

        assertEquals(98, fbank.frameCount)
        assertEquals(80, fbank.numMelBins)
        assertEquals(98 * 80, fbank.data.size)

        // Independent double-precision direct-DFT Kaldi Fbank golden fixture
        val golden = mapOf(
            0 to listOf(
                0 to 12.685439f,
                4 to 11.192749f,
                12 to 20.370392f,
                23 to 10.892208f,
                39 to 11.795447f,
                55 to 13.591592f,
                68 to 11.580680f,
                79 to 11.439800f
            ),
            50 to listOf(
                0 to 13.783626f,
                4 to 12.282314f,
                12 to 21.473722f,
                23 to 11.995303f,
                39 to 12.910074f,
                55 to 14.691171f,
                68 to 12.671656f,
                79 to 12.532111f
            ),
            97 to listOf(
                0 to 13.188052f,
                4 to 12.820800f,
                12 to 22.133977f,
                23 to 13.116388f,
                39 to 13.633388f,
                55 to 14.987778f,
                68 to 12.226984f,
                79 to 11.818916f
            )
        )

        var maxAbsDiff = 0f
        for ((frameIdx, checks) in golden) {
            for ((binIdx, expected) in checks) {
                val actual = fbank.data[frameIdx * 80 + binIdx]
                val diff = abs(actual - expected)
                maxAbsDiff = maxOf(maxAbsDiff, diff)
                assertTrue(
                    "Frame $frameIdx bin $binIdx expected=$expected actual=$actual diff=$diff",
                    diff < 1e-4f
                )
            }
        }
        assertTrue("maxAbsDiff=$maxAbsDiff must be < 1e-4", maxAbsDiff < 1e-4f)
    }

    @Test
    fun normalizeSamplesShiftsLogMelByMinus2Ln32768() {
        val pcm = buildGoldenSignal1Sec()
        val raw = extractor.extract(pcm, normalizeSamples = false)
        val norm = extractor.extract(pcm, normalizeSamples = true)

        val expectedShift = (2.0 * ln(32768.0)).toFloat()
        val actualShift = raw.data[50 * 80 + 12] - norm.data[50 * 80 + 12]
        assertEquals(expectedShift, actualShift, 1e-3f)
    }

    @Test
    fun snipEdgesHandlesShortAudioAndExactBoundary() {
        assertEquals(0, extractor.extract(ShortArray(399)).frameCount)
        assertEquals(1, extractor.extract(ShortArray(400)).frameCount)
        assertEquals(1, extractor.extract(ShortArray(559)).frameCount)
        assertEquals(2, extractor.extract(ShortArray(560)).frameCount)
    }

    @Test
    fun lfrAppliesExactEdgeClampingAndCmvn() {
        // 10 frames of 80 bins where frame t has value (t + 1).toFloat() across all 80 bins
        val inFrames = 10
        val bins = 80
        val data = FloatArray(inFrames * bins) { idx -> (idx / bins + 1).toFloat() }
        val fbank = FbankFeatures(data = data, frameCount = inFrames, numMelBins = bins)

        val negMean = FloatArray(560) { -1.0f }
        val invStddev = FloatArray(560) { 0.5f }

        val lfr = LfrCmvnProcessor.applyLfr(fbank = fbank, windowSize = 7, windowShift = 6)
        LfrCmvnProcessor.applyCmvnInPlace(features = lfr, negMean = negMean, invStddev = invStddev)

        // outFrames = 1 + (10 - 1) / 6 = 2
        assertEquals(2, lfr.frameCount)
        assertEquals(560, lfr.featureDim)

        // Frame 0 center=0, leftContext=3 -> clamped source indices: [0, 0, 0, 0, 1, 2, 3]
        // Values before CMVN: [1, 1, 1, 1, 2, 3, 4]; after (x - 1) * 0.5: [0, 0, 0, 0, 0.5, 1.0, 1.5]
        val expectedFrame0Slots = floatArrayOf(0f, 0f, 0f, 0f, 0.5f, 1.0f, 1.5f)
        for (slot in 0 until 7) {
            assertEquals(expectedFrame0Slots[slot], lfr.data[slot * 80], 1e-6f)
        }

        // Frame 1 center=6, leftContext=3 -> clamped source indices: [3, 4, 5, 6, 7, 8, 9]
        // Values before CMVN: [4, 5, 6, 7, 8, 9, 10]; after (x - 1) * 0.5: [1.5, 2.0, 2.5, 3.0, 3.5, 4.0, 4.5]
        val expectedFrame1Slots = floatArrayOf(1.5f, 2.0f, 2.5f, 3.0f, 3.5f, 4.0f, 4.5f)
        for (slot in 0 until 7) {
            assertEquals(expectedFrame1Slots[slot], lfr.data[560 + slot * 80], 1e-6f)
        }
    }

    @Test
    fun chunkerKeepsUnder30sSinglePassAndSplits45sAtLowestEnergyValley() {
        val sr = 16_000
        val shortAudio = ShortArray(28 * sr) { 1000 }
        assertEquals(1, VoiceUtteranceChunker.splitForInference(shortAudio).size)
        assertEquals(1, VoiceUtteranceChunker.splitRangesForInference(shortAudio).size)

        // 45s audio with loud speech everywhere EXCEPT a quiet 400ms valley centered at 27.5s
        val longAudio = ShortArray(45 * sr) { i ->
            val sec = i.toDouble() / sr
            if (sec in 27.3..27.7) 10 else 8000
        }
        val chunks = VoiceUtteranceChunker.splitForInference(longAudio)
        val ranges = VoiceUtteranceChunker.splitRangesForInference(longAudio)
        assertEquals(2, chunks.size)
        assertEquals(2, ranges.size)
        val splitSec = chunks[0].size.toDouble() / sr
        assertTrue("Expected split inside valley [27.2s, 27.8s], got ${splitSec}s", splitSec in 27.2..27.8)
        assertEquals(longAudio.size, chunks[0].size + chunks[1].size)
        assertEquals(0 until chunks[0].size, ranges[0])
        assertEquals(chunks[0].size until longAudio.size, ranges[1])

        // Paraformer 15 s chunking splits 45 s audio into <= 15 s contiguous valley-split ranges
        val pfRanges = VoiceUtteranceChunker.splitRangesForInference(
            pcm16Samples = longAudio,
            maxSinglePassSamples = VoiceUtteranceChunker.PARAFORMER_SINGLE_PASS_MAX_SAMPLES
        )
        assertTrue("Expected >= 3 chunks for 45 s audio at 15 s cap, got ${pfRanges.size}", pfRanges.size >= 3)
        var cursor = 0
        for (range in pfRanges) {
            assertEquals(cursor, range.first)
            val len = range.last - range.first + 1
            assertTrue(
                "Each Paraformer chunk must be <= 15 s, got $len samples",
                len <= VoiceUtteranceChunker.PARAFORMER_SINGLE_PASS_MAX_SAMPLES
            )
            cursor = range.last + 1
        }
        assertEquals(longAudio.size, cursor)

        // Zero-copy slice extraction matches copied slice bit-for-bit
        val pcm = buildGoldenSignal1Sec()
        val sliceOffset = 3_200
        val sliceLength = 4_800
        val fromCopy = extractor.extract(pcm.copyOfRange(sliceOffset, sliceOffset + sliceLength))
        val fromRange = extractor.extract(pcm, offset = sliceOffset, length = sliceLength)
        assertEquals(fromCopy.frameCount, fromRange.frameCount)
        assertTrue(fromCopy.data.contentEquals(fromRange.data))
    }

    @Test
    fun joinChunkTranscriptsRespectsCjkVsAsciiBoundaries() {
        assertEquals("今天天气很好明天去公园", VoiceUtteranceChunker.joinChunkTranscripts(listOf("今天天气很好", "明天去公园")))
        assertEquals("hello world", VoiceUtteranceChunker.joinChunkTranscripts(listOf("hello", "world")))
        assertEquals("单段文本", VoiceUtteranceChunker.joinChunkTranscripts(listOf("", "  单段文本 ", "")))
    }
}
