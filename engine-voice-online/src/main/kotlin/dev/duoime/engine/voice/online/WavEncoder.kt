// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.voice.online

/**
 * Strictly in-memory 44-byte RIFF/WAVE encoder for 16 kHz mono PCM16 audio (zero disk writes).
 */
public object WavEncoder {
    public const val HEADER_SIZE_BYTES: Int = 44
    private const val CHANNELS_MONO: Int = 1
    private const val BITS_PER_SAMPLE_PCM16: Int = 16
    private const val BYTES_PER_SAMPLE_PCM16: Int = 2
    private const val PCM_FORMAT_TAG: Int = 1
    private const val FMT_CHUNK_SIZE: Int = 16
    private const val MAX_PCM_SAMPLES: Int = (Int.MAX_VALUE - HEADER_SIZE_BYTES) / BYTES_PER_SAMPLE_PCM16

    /**
     * Encodes [pcm16Samples] into a standard little-endian RIFF/WAVE `ByteArray` in memory.
     * Callers MUST zero the returned array (`bytes.fill(0)`) once upload completes, cancels, or fails.
     */
    public fun encodePcm16Mono(pcm16Samples: ShortArray, sampleRateHz: Int = 16_000): ByteArray {
        require(sampleRateHz > 0) { "sampleRateHz must be > 0, got $sampleRateHz" }
        require(pcm16Samples.size <= MAX_PCM_SAMPLES) { "PCM buffer exceeds WAV size bounds" }

        val dataBytes = pcm16Samples.size * BYTES_PER_SAMPLE_PCM16
        val riffChunkSize = 36 + dataBytes
        val byteRate = sampleRateHz * CHANNELS_MONO * BYTES_PER_SAMPLE_PCM16
        val blockAlign = CHANNELS_MONO * BYTES_PER_SAMPLE_PCM16

        val out = ByteArray(HEADER_SIZE_BYTES + dataBytes)
        writeAscii(out, 0, "RIFF")
        writeIntLe(out, 4, riffChunkSize)
        writeAscii(out, 8, "WAVE")
        writeAscii(out, 12, "fmt ")
        writeIntLe(out, 16, FMT_CHUNK_SIZE)
        writeShortLe(out, 20, PCM_FORMAT_TAG)
        writeShortLe(out, 22, CHANNELS_MONO)
        writeIntLe(out, 24, sampleRateHz)
        writeIntLe(out, 28, byteRate)
        writeShortLe(out, 32, blockAlign)
        writeShortLe(out, 34, BITS_PER_SAMPLE_PCM16)
        writeAscii(out, 36, "data")
        writeIntLe(out, 40, dataBytes)

        var offset = HEADER_SIZE_BYTES
        for (sample in pcm16Samples) {
            val v = sample.toInt()
            out[offset] = (v and 0xFF).toByte()
            out[offset + 1] = ((v ushr 8) and 0xFF).toByte()
            offset += 2
        }
        return out
    }

    private fun writeAscii(dest: ByteArray, offset: Int, text: String) {
        for (i in text.indices) {
            dest[offset + i] = text[i].code.toByte()
        }
    }

    private fun writeShortLe(dest: ByteArray, offset: Int, value: Int) {
        dest[offset] = (value and 0xFF).toByte()
        dest[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun writeIntLe(dest: ByteArray, offset: Int, value: Int) {
        dest[offset] = (value and 0xFF).toByte()
        dest[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        dest[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        dest[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }
}
