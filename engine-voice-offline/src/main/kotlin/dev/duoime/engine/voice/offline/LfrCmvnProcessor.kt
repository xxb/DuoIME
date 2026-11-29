// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.voice.offline

import kotlin.math.sqrt

/**
 * Row-major `[frameCount, featureDim]` Low-Frame-Rate (LFR) feature tensor ready for ONNX Runtime.
 */
public class LfrFeatures(
    public val data: FloatArray,
    public val frameCount: Int,
    public val featureDim: Int
) {
    public val isEmpty: Boolean
        get() = frameCount <= 0 || data.isEmpty()
}

/**
 * Applies FunASR / `sherpa-onnx` Low-Frame-Rate (LFR) stacking (`m = 7, n = 6`) and embedded CMVN
 * normalization `(lfr + neg_mean) * inv_stddev`.
 */
public object LfrCmvnProcessor {
    public const val DEFAULT_LFR_WINDOW_SIZE: Int = 7
    public const val DEFAULT_LFR_WINDOW_SHIFT: Int = 6

    /**
     * Applies LFR stacking matching `sherpa-onnx`'s `ApplyLFR` (`lfr.cc`):
     * - `outFrames = 1 + (inFrames - 1) / windowShift`
     * - `leftContext = (windowSize - 1) / 2` (`3` for `m = 7`)
     * - Window `i` gathers `j in 0 until windowSize` from clamped source frame
     *   `(i * windowShift - leftContext + j).coerceIn(0, inFrames - 1)`.
     */
    public fun applyLfr(
        fbank: FbankFeatures,
        windowSize: Int = DEFAULT_LFR_WINDOW_SIZE,
        windowShift: Int = DEFAULT_LFR_WINDOW_SHIFT
    ): LfrFeatures {
        require(windowSize >= 1 && windowShift >= 1) {
            "LFR windowSize ($windowSize) and windowShift ($windowShift) must be >= 1"
        }
        val inFrames = fbank.frameCount
        val melDim = fbank.numMelBins
        val featDim = windowSize * melDim
        if (inFrames <= 0 || melDim <= 0) {
            return LfrFeatures(FloatArray(0), 0, featDim)
        }
        val outFrames = 1 + (inFrames - 1) / windowShift
        val leftContext = (windowSize - 1) / 2
        val output = FloatArray(outFrames * featDim)
        val src = fbank.data

        for (outIdx in 0 until outFrames) {
            val center = outIdx * windowShift
            val outRowOffset = outIdx * featDim
            for (j in 0 until windowSize) {
                val srcFrame = (center - leftContext + j).coerceIn(0, inFrames - 1)
                src.copyInto(
                    destination = output,
                    destinationOffset = outRowOffset + j * melDim,
                    startIndex = srcFrame * melDim,
                    endIndex = (srcFrame + 1) * melDim
                )
            }
        }
        return LfrFeatures(output, outFrames, featDim)
    }

    /**
     * Applies embedded ONNX CMVN in place: `x[t, d] = (x[t, d] + negMean[d]) * invStddev[d]`.
     */
    public fun applyCmvnInPlace(features: LfrFeatures, negMean: FloatArray, invStddev: FloatArray) {
        if (features.isEmpty) return
        val featDim = features.featureDim
        require(negMean.size == featDim && invStddev.size == featDim) {
            "CMVN vector length mismatch: featDim=$featDim, negMean=${negMean.size}, invStddev=${invStddev.size}"
        }
        val data = features.data
        for (t in 0 until features.frameCount) {
            val rowOffset = t * featDim
            for (d in 0 until featDim) {
                val idx = rowOffset + d
                data[idx] = (data[idx] + negMean[d]) * invStddev[d]
            }
        }
    }
}

/**
 * Splits long (`30s..60s`) PCM16 utterances once at the lowest-RMS 200 ms energy valley near
 * `25s..30s`, keeping utterances `<= 30s` single-pass without needing an extra VAD ONNX model.
 */
public object VoiceUtteranceChunker {
    public const val SINGLE_PASS_MAX_SAMPLES: Int = 30 * KaldiFbankExtractor.DEFAULT_SAMPLE_RATE_HZ
    public const val PARAFORMER_SINGLE_PASS_MAX_SAMPLES: Int = 15 * KaldiFbankExtractor.DEFAULT_SAMPLE_RATE_HZ
    public const val SPLIT_SEARCH_START_SAMPLES: Int = 25 * KaldiFbankExtractor.DEFAULT_SAMPLE_RATE_HZ
    public const val SPLIT_SEARCH_END_SAMPLES: Int = 30 * KaldiFbankExtractor.DEFAULT_SAMPLE_RATE_HZ
    private const val VALLEY_SEARCH_SPAN_SAMPLES: Int = 5 * KaldiFbankExtractor.DEFAULT_SAMPLE_RATE_HZ
    private const val ENERGY_WINDOW_SAMPLES: Int = 3_200 // 200 ms at 16 kHz
    private const val ENERGY_STEP_SAMPLES: Int = 320 // 20 ms at 16 kHz

    /**
     * Returns zero-copy `[start, endExclusive)` ranges for [pcm16Samples], splitting any segment
     * exceeding [maxSinglePassSamples] at its minimum-RMS 200 ms energy valley within the trailing
     * 5 s search window.
     */
    public fun splitRangesForInference(
        pcm16Samples: ShortArray,
        maxSinglePassSamples: Int = SINGLE_PASS_MAX_SAMPLES
    ): List<IntRange> {
        if (pcm16Samples.isEmpty()) return emptyList()
        val limit = maxSinglePassSamples.coerceAtLeast(ENERGY_WINDOW_SAMPLES * 2)
        if (pcm16Samples.size <= limit) {
            return listOf(0 until pcm16Samples.size)
        }
        val ranges = ArrayList<IntRange>(4)
        var start = 0
        while (pcm16Samples.size - start > limit) {
            val windowEnd = start + limit
            val windowStart = (windowEnd - VALLEY_SEARCH_SPAN_SAMPLES).coerceAtLeast(start + ENERGY_WINDOW_SAMPLES)
            val splitPoint = findLowestEnergySplitSample(pcm16Samples, windowStart, windowEnd)
            ranges.add(start until splitPoint)
            start = splitPoint
        }
        if (start < pcm16Samples.size) {
            ranges.add(start until pcm16Samples.size)
        }
        return ranges
    }

    /**
     * Splits [pcm16Samples] into 1 chunk (when `<= 30s`) or 2 chunks (when `> 30s`) at the
     * minimum-RMS 200 ms energy valley within `[25s, 30s]`.
     */
    public fun splitForInference(pcm16Samples: ShortArray): List<ShortArray> {
        if (pcm16Samples.size <= SINGLE_PASS_MAX_SAMPLES) {
            return listOf(pcm16Samples)
        }
        val splitPoint = findLowestEnergySplitSample(pcm16Samples)
        val first = pcm16Samples.copyOfRange(0, splitPoint)
        val second = pcm16Samples.copyOfRange(splitPoint, pcm16Samples.size)
        return listOf(first, second)
    }

    internal fun findLowestEnergySplitSample(
        pcm16Samples: ShortArray,
        searchStartSample: Int = SPLIT_SEARCH_START_SAMPLES,
        searchEndSample: Int = SPLIT_SEARCH_END_SAMPLES
    ): Int {
        val halfWindow = ENERGY_WINDOW_SAMPLES / 2
        val minCenter = searchStartSample.coerceIn(halfWindow, pcm16Samples.size - halfWindow)
        val maxCenter = searchEndSample.coerceIn(minCenter, pcm16Samples.size - halfWindow)

        var bestCenter = maxCenter
        var bestRms = Double.POSITIVE_INFINITY
        var center = minCenter
        while (center <= maxCenter) {
            val rms = computeWindowRms(pcm16Samples, center - halfWindow, ENERGY_WINDOW_SAMPLES)
            if (rms < bestRms) {
                bestRms = rms
                bestCenter = center
            }
            center += ENERGY_STEP_SAMPLES
        }
        return bestCenter
    }

    /**
     * Joins chunk transcripts cleanly, inserting a single ASCII space only when adjacent chunks
     * meet on ASCII word/digit characters.
     */
    public fun joinChunkTranscripts(parts: List<String>): String {
        val nonBlank = parts.map { it.trim() }.filter { it.isNotEmpty() }
        if (nonBlank.isEmpty()) return ""
        val sb = StringBuilder(nonBlank.first())
        for (i in 1 until nonBlank.size) {
            val next = nonBlank[i]
            val prevLast = sb.lastOrNull()
            val nextFirst = next.firstOrNull()
            if (prevLast != null && nextFirst != null && isAsciiWordChar(prevLast) && isAsciiWordChar(nextFirst)) {
                sb.append(' ')
            }
            sb.append(next)
        }
        return sb.toString()
    }

    private fun computeWindowRms(samples: ShortArray, offset: Int, length: Int): Double {
        var sumSq = 0.0
        for (i in offset until offset + length) {
            val v = samples[i].toDouble()
            sumSq += v * v
        }
        return sqrt(sumSq / length)
    }

    private fun isAsciiWordChar(ch: Char): Boolean = ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9'
}
