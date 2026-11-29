// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.voice.offline

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln

/**
 * Row-major `[frameCount, numMelBins]` natural-log Mel filterbank feature matrix.
 */
public class FbankFeatures(
    public val data: FloatArray,
    public val frameCount: Int,
    public val numMelBins: Int
) {
    public val isEmpty: Boolean
        get() = frameCount <= 0 || data.isEmpty()
}

private class MelFilterBin(
    val firstFftBin: Int,
    val weights: FloatArray
)

private class FbankScratchBuffers(
    frameLength: Int,
    fftSize: Int
) {
    val frame: FloatArray = FloatArray(frameLength)
    val real: FloatArray = FloatArray(fftSize)
    val imag: FloatArray = FloatArray(fftSize)
    val power: FloatArray = FloatArray(fftSize ushr 1)
}

/**
 * Pure-Kotlin Kaldi-compatible 80-bin log-Mel filterbank extractor matching `kaldi-native-fbank`
 * as used by `sherpa-onnx` SenseVoice-Small and Paraformer-zh models:
 *
 * - Sample rate: `16 kHz` mono, `frameLength = 400` (25 ms), `frameShift = 160` (10 ms),
 *   `snipEdges = true`, `dither = 0f`.
 * - Sample scaling: raw PCM16 cast directly to `Float` in `[-32768f, 32767f]` (`normalizeSamples = false`,
 *   matching ONNX metadata `normalize_samples = 0`).
 * - Per-frame order: DC mean removal -> Kaldi pre-emphasis `0.97f` (`d[0] *= 0.03f`) ->
 *   Hamming window (`0.54 - 0.46 * cos(2πn / 399)`) -> zero-pad to `512` ->
 *   512-pt power spectrum (`re^2 + im^2`, bins `0..255`).
 * - 80 HTK Mel bins (`20..8000 Hz`, `1127 * ln(1 + f / 700)`, unnormalized triangle height `1.0`),
 *   natural logarithm `ln(max(energy, FLT_EPSILON))`.
 */
@Suppress("LongParameterList")
public class KaldiFbankExtractor(
    public val sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ,
    public val frameLength: Int = DEFAULT_FRAME_LENGTH,
    public val frameShift: Int = DEFAULT_FRAME_SHIFT,
    public val numMelBins: Int = DEFAULT_NUM_MEL_BINS,
    public val lowFreqHz: Double = DEFAULT_LOW_FREQ_HZ,
    public val highFreqHz: Double = DEFAULT_HIGH_FREQ_HZ,
    public val preEmphasis: Float = DEFAULT_PRE_EMPHASIS
) {
    private val fftSize: Int = nextPowerOfTwo(frameLength)
    private val fft: Radix2Fft = Radix2Fft(fftSize)
    private val hammingWindow: FloatArray = FloatArray(frameLength) { n ->
        (HAMMING_ALPHA - HAMMING_BETA * cos(2.0 * PI * n / (frameLength - 1))).toFloat()
    }
    private val melBins: Array<MelFilterBin> = buildHtkMelFilterbank(
        sampleRateHz = sampleRateHz,
        fftSize = fftSize,
        numMelBins = numMelBins,
        lowFreqHz = lowFreqHz,
        highFreqHz = if (highFreqHz <= 0.0) sampleRateHz / 2.0 else highFreqHz
    )

    /**
     * Extracts `[numFrames, numMelBins]` log-Mel features from 16 kHz mono PCM16 [pcm16Samples]
     * over `[offset, offset + length)` without copying the caller's audio buffer.
     *
     * When [normalizeSamples] is `false` (default for SenseVoice & Paraformer `normalize_samples=0`),
     * PCM shorts are cast directly to `Float` in `[-32768f, 32767f]`.
     */
    public fun extract(
        pcm16Samples: ShortArray,
        normalizeSamples: Boolean = false,
        offset: Int = 0,
        length: Int = pcm16Samples.size - offset
    ): FbankFeatures {
        val safeOffset = offset.coerceIn(0, pcm16Samples.size)
        val safeLength = length.coerceIn(0, pcm16Samples.size - safeOffset)
        val frameCount = computeFrameCount(safeLength)
        if (frameCount == 0) {
            return FbankFeatures(FloatArray(0), 0, numMelBins)
        }
        val output = FloatArray(frameCount * numMelBins)
        val scratch = FbankScratchBuffers(frameLength = frameLength, fftSize = fftSize)
        val scale = if (normalizeSamples) PCM16_INV_SCALE else 1.0f

        for (frameIdx in 0 until frameCount) {
            val start = safeOffset + frameIdx * frameShift
            loadAndWindowFrame(pcm16Samples, start, scale, scratch)
            fft.computePowerSpectrum(scratch.real, scratch.imag, scratch.power)
            computeLogMelBins(scratch.power, output, frameIdx * numMelBins)
        }
        return FbankFeatures(output, frameCount, numMelBins)
    }

    public fun computeFrameCount(sampleCount: Int): Int =
        if (sampleCount < frameLength) 0 else 1 + (sampleCount - frameLength) / frameShift

    private fun loadAndWindowFrame(pcm16Samples: ShortArray, start: Int, scale: Float, scratch: FbankScratchBuffers) {
        val frame = scratch.frame
        var sum = 0.0
        for (i in 0 until frameLength) {
            val v = pcm16Samples[start + i].toFloat() * scale
            frame[i] = v
            sum += v.toDouble()
        }
        val mean = (sum / frameLength).toFloat()
        for (i in 0 until frameLength) {
            frame[i] -= mean
        }
        if (preEmphasis != 0.0f) {
            for (i in frameLength - 1 downTo 1) {
                frame[i] -= preEmphasis * frame[i - 1]
            }
            frame[0] *= (1.0f - preEmphasis)
        }
        for (i in 0 until frameLength) {
            scratch.real[i] = frame[i] * hammingWindow[i]
        }
        scratch.real.fill(0.0f, frameLength, fftSize)
        scratch.imag.fill(0.0f)
    }

    private fun computeLogMelBins(power: FloatArray, output: FloatArray, outOffset: Int) {
        for (b in 0 until numMelBins) {
            val bin = melBins[b]
            val weights = bin.weights
            val first = bin.firstFftBin
            var energy = 0.0f
            for (i in weights.indices) {
                energy += weights[i] * power[first + i]
            }
            val safeEnergy = if (energy < FLT_EPSILON) FLT_EPSILON else energy
            output[outOffset + b] = ln(safeEnergy)
        }
    }

    public companion object {
        public const val DEFAULT_SAMPLE_RATE_HZ: Int = 16_000
        public const val DEFAULT_FRAME_LENGTH: Int = 400
        public const val DEFAULT_FRAME_SHIFT: Int = 160
        public const val DEFAULT_NUM_MEL_BINS: Int = 80
        public const val DEFAULT_LOW_FREQ_HZ: Double = 20.0
        public const val DEFAULT_HIGH_FREQ_HZ: Double = 8_000.0
        public const val DEFAULT_PRE_EMPHASIS: Float = 0.97f
        internal const val FLT_EPSILON: Float = 1.1920929E-7f
        private const val PCM16_INV_SCALE: Float = 1.0f / 32_768.0f
        private const val HAMMING_ALPHA: Double = 0.54
        private const val HAMMING_BETA: Double = 0.46
        private const val HTK_MEL_SCALE: Double = 1127.0
        private const val HTK_MEL_CORNER_HZ: Double = 700.0

        internal fun hzToHtkMel(freqHz: Double): Double = HTK_MEL_SCALE * ln(1.0 + freqHz / HTK_MEL_CORNER_HZ)

        private fun nextPowerOfTwo(value: Int): Int {
            var p = 1
            while (p < value) p = p shl 1
            return p
        }

        private fun buildHtkMelFilterbank(
            sampleRateHz: Int,
            fftSize: Int,
            numMelBins: Int,
            lowFreqHz: Double,
            highFreqHz: Double
        ): Array<MelFilterBin> {
            val numFftBins = fftSize ushr 1
            val fftBinWidth = sampleRateHz.toDouble() / fftSize.toDouble()
            val melLow = hzToHtkMel(lowFreqHz)
            val melHigh = hzToHtkMel(highFreqHz)
            val melDelta = (melHigh - melLow) / (numMelBins + 1).toDouble()

            return Array(numMelBins) { b ->
                val leftMel = melLow + b * melDelta
                val centerMel = melLow + (b + 1) * melDelta
                val rightMel = melLow + (b + 2) * melDelta
                buildSingleMelBin(numFftBins, fftBinWidth, leftMel, centerMel, rightMel)
            }
        }

        private fun buildSingleMelBin(
            numFftBins: Int,
            fftBinWidth: Double,
            leftMel: Double,
            centerMel: Double,
            rightMel: Double
        ): MelFilterBin {
            var firstBin = -1
            var lastBin = -1
            val rawWeights = FloatArray(numFftBins)
            for (k in 0 until numFftBins) {
                val m = hzToHtkMel(k * fftBinWidth)
                if (m <= leftMel || m >= rightMel) continue
                val weight = if (m <= centerMel) {
                    (m - leftMel) / (centerMel - leftMel)
                } else {
                    (rightMel - m) / (rightMel - centerMel)
                }.toFloat()
                if (weight <= 0.0f) continue
                if (firstBin < 0) firstBin = k
                lastBin = k
                rawWeights[k] = weight
            }
            return if (firstBin < 0) {
                MelFilterBin(0, FloatArray(0))
            } else {
                MelFilterBin(firstBin, rawWeights.copyOfRange(firstBin, lastBin + 1))
            }
        }
    }
}
