// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.voice.offline

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Pure-Kotlin iterative radix-2 Cooley-Tukey FFT (unnormalized forward transform `exp(-2πi k n / N)`)
 * used by [KaldiFbankExtractor] for 512-point power-spectrum computation with zero native binaries.
 */
public class Radix2Fft(
    public val size: Int
) {
    private val bitReversed: IntArray
    private val cosTable: FloatArray
    private val sinTable: FloatArray

    init {
        require(size >= 2 && (size and (size - 1)) == 0) {
            "FFT size must be a power of two >= 2, got $size"
        }
        val bits = Integer.numberOfTrailingZeros(size)
        bitReversed = IntArray(size) { i ->
            var x = i
            var rev = 0
            repeat(bits) {
                rev = (rev shl 1) or (x and 1)
                x = x ushr 1
            }
            rev
        }
        val half = size / 2
        cosTable = FloatArray(half)
        sinTable = FloatArray(half)
        for (k in 0 until half) {
            val angle = -2.0 * PI * k / size
            cosTable[k] = cos(angle).toFloat()
            sinTable[k] = sin(angle).toFloat()
        }
    }

    /**
     * Computes the forward FFT in place on [real] and [imag] (both length [size]).
     */
    public fun fftInPlace(real: FloatArray, imag: FloatArray) {
        require(real.size == size && imag.size == size) {
            "Expected buffers of length $size, got real=${real.size}, imag=${imag.size}"
        }
        for (i in 0 until size) {
            val j = bitReversed[i]
            if (j > i) {
                val tmpR = real[i]
                real[i] = real[j]
                real[j] = tmpR
                val tmpI = imag[i]
                imag[i] = imag[j]
                imag[j] = tmpI
            }
        }
        var len = 2
        while (len <= size) {
            val halfLen = len ushr 1
            val tableStep = size / len
            var blockStart = 0
            while (blockStart < size) {
                var tableIdx = 0
                for (j in 0 until halfLen) {
                    val u = blockStart + j
                    val v = u + halfLen
                    val wr = cosTable[tableIdx]
                    val wi = sinTable[tableIdx]
                    val tr = wr * real[v] - wi * imag[v]
                    val ti = wr * imag[v] + wi * real[v]
                    real[v] = real[u] - tr
                    imag[v] = imag[u] - ti
                    real[u] += tr
                    imag[u] += ti
                    tableIdx += tableStep
                }
                blockStart += len
            }
            len = len shl 1
        }
    }

    /**
     * Runs [fftInPlace] and writes the first `size / 2` power-spectrum bins (`re[k]^2 + im[k]^2`)
     * into [outPower] (matching `kaldi-native-fbank`'s `num_fft_bins = padded_window_size / 2`).
     */
    public fun computePowerSpectrum(real: FloatArray, imag: FloatArray, outPower: FloatArray) {
        val half = size ushr 1
        require(outPower.size >= half) { "outPower length ${outPower.size} < $half" }
        fftInPlace(real, imag)
        for (k in 0 until half) {
            val r = real[k]
            val im = imag[k]
            outPower[k] = r * r + im * im
        }
    }
}
