// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.voice.offline

import dev.duoime.core.voice.VoiceTranscriptPostProcessor
import java.nio.FloatBuffer

/**
 * Pure-JVM CTC greedy decoder (SenseVoice-Small) and NAT argmax decoder (Paraformer-zh).
 *
 * Intentionally returns raw cleaned text WITHOUT running Simplified-to-Traditional conversion so
 * strict single-pass OpenCC S2T remains owned solely by [VoiceTranscriptPostProcessor].
 */
public object VoiceTokenDecoder {
    private const val SENTENCEPIECE_SPACE: Char = '\u2581'
    private const val SENSE_VOICE_CONTROL_PREFIX_COUNT: Int = 4
    private const val BPE_CONTINUATION_SUFFIX: String = "@@"
    private val SPECIAL_TOKENS: Set<String> = setOf("<blank>", "<unk>", "<OOV>", "<s>", "</s>", "<pad>")
    private val TAG_TOKEN_REGEX: Regex = Regex("^<\\|[^|]+\\|>$")

    /**
     * Decodes SenseVoice-Small CTC output logits `[timeSteps, vocabSize]`:
     * 1. Argmax per frame `0 until timeSteps`.
     * 2. Collapse consecutive identical IDs and drop [blankId].
     * 3. Skip the first 4 control prefix tokens (`[lang, emo, event, itn]`).
     * 4. Replace SentencePiece `▁` (`U+2581`) with ASCII `' '`, strip control tags, and trim.
     */
    public fun decodeSenseVoiceCtc(
        logits: FloatArray,
        timeSteps: Int,
        vocabSize: Int,
        tokens: VoiceTokens,
        blankId: Int = 0
    ): String {
        if (timeSteps <= 0 || vocabSize <= 0) return ""
        if (logits.size.toLong() < timeSteps.toLong() * vocabSize.toLong()) return ""
        return decodeSenseVoiceCtc(FloatBuffer.wrap(logits), timeSteps, vocabSize, tokens, blankId)
    }

    /**
     * Streaming row-by-row overload reading `[timeSteps, vocabSize]` directly from [logitsBuffer]
     * using a single reusable `FloatArray(vocabSize)` (~100 KiB) instead of copying the full tensor
     * (~50 MiB on 30 s utterances) onto the JVM heap.
     */
    public fun decodeSenseVoiceCtc(
        logitsBuffer: FloatBuffer,
        timeSteps: Int,
        vocabSize: Int,
        tokens: VoiceTokens,
        blankId: Int = 0
    ): String {
        if (timeSteps <= 0 || vocabSize <= 0) return ""
        val fb = logitsBuffer.duplicate()
        val required = timeSteps.toLong() * vocabSize.toLong()
        if (fb.remaining().toLong() < required) return ""
        val row = FloatArray(vocabSize)
        val collapsed = ArrayList<Int>(timeSteps)
        var prevId = -1
        for (t in 0 until timeSteps) {
            fb.get(row)
            val bestId = argmaxRow(row, 0, vocabSize)
            if (bestId != prevId && bestId != blankId) {
                collapsed.add(bestId)
            }
            prevId = bestId
        }
        return decodeSenseVoiceTokenIds(collapsed, tokens)
    }

    internal fun decodeSenseVoiceTokenIds(tokenIds: List<Int>, tokens: VoiceTokens): String {
        if (tokenIds.size <= SENSE_VOICE_CONTROL_PREFIX_COUNT) return ""
        val sb = StringBuilder()
        for (i in SENSE_VOICE_CONTROL_PREFIX_COUNT until tokenIds.size) {
            val sym = tokens.tokenAt(tokenIds[i])
            if (sym.isEmpty() || sym in SPECIAL_TOKENS || TAG_TOKEN_REGEX.matches(sym)) continue
            sb.append(sym.replace(SENTENCEPIECE_SPACE, ' '))
        }
        return VoiceTranscriptPostProcessor.cleanRawTranscript(sb.toString())
    }

    /**
     * Decodes Paraformer-zh NAT output logits `[timeSteps, vocabSize]` up to [tokenNum], stopping
     * at [eosId] / `</s>`, dropping special tokens, merging `@@` English BPE subwords, and adding
     * clean ASCII/CJK spacing (matching `sherpa-onnx` `offline-recognizer-paraformer-impl.h`).
     */
    @Suppress("LongParameterList")
    public fun decodeParaformerNat(
        logits: FloatArray,
        timeSteps: Int,
        vocabSize: Int,
        tokenNum: Int,
        tokens: VoiceTokens,
        eosId: Int = VoiceOnnxMetadata.DEFAULT_PARAFORMER_EOS_ID
    ): String {
        val count = tokenNum.coerceIn(0, timeSteps)
        if (count <= 0 || vocabSize <= 0) return ""
        if (logits.size.toLong() < count.toLong() * vocabSize.toLong()) return ""
        return decodeParaformerNat(FloatBuffer.wrap(logits), timeSteps, vocabSize, tokenNum, tokens, eosId)
    }

    /**
     * Streaming row-by-row overload reading Paraformer NAT logits directly from [logitsBuffer]
     * with a single reusable `FloatArray(vocabSize)`.
     */
    @Suppress("LongParameterList")
    public fun decodeParaformerNat(
        logitsBuffer: FloatBuffer,
        timeSteps: Int,
        vocabSize: Int,
        tokenNum: Int,
        tokens: VoiceTokens,
        eosId: Int = VoiceOnnxMetadata.DEFAULT_PARAFORMER_EOS_ID
    ): String {
        val count = tokenNum.coerceIn(0, timeSteps)
        if (count <= 0 || vocabSize <= 0) return ""
        val fb = logitsBuffer.duplicate()
        val required = count.toLong() * vocabSize.toLong()
        if (fb.remaining().toLong() < required) return ""
        val row = FloatArray(vocabSize)
        val emitted = ArrayList<Int>(count)
        for (u in 0 until count) {
            fb.get(row)
            val bestId = argmaxRow(row, 0, vocabSize)
            if (bestId == eosId || tokens.tokenAt(bestId) == "</s>") break
            emitted.add(bestId)
        }
        return decodeParaformerTokenIds(emitted, tokens, eosId)
    }

    internal fun decodeParaformerTokenIds(
        tokenIds: List<Int>,
        tokens: VoiceTokens,
        eosId: Int = VoiceOnnxMetadata.DEFAULT_PARAFORMER_EOS_ID
    ): String {
        val pieces = ArrayList<String>(tokenIds.size)
        for (id in tokenIds) {
            if (id == eosId) break
            val sym = tokens.tokenAt(id)
            if (sym == "</s>") break
            if (sym.isEmpty() || sym in SPECIAL_TOKENS || TAG_TOKEN_REGEX.matches(sym)) continue
            pieces.add(sym)
        }
        return mergeParaformerTokens(pieces)
    }

    internal fun mergeParaformerTokens(pieces: List<String>): String {
        if (pieces.isEmpty()) return ""
        val sb = StringBuilder()
        var pendingBpeMerge = false
        var prevWasAscii = false

        for (raw in pieces) {
            val isContinuation = raw.endsWith(BPE_CONTINUATION_SUFFIX)
            val clean = if (isContinuation) raw.dropLast(BPE_CONTINUATION_SUFFIX.length) else raw
            if (clean.isEmpty()) continue
            val currentIsAscii = isAsciiToken(clean)
            if (sb.isNotEmpty() && !pendingBpeMerge && prevWasAscii && currentIsAscii) {
                sb.append(' ')
            }
            sb.append(clean)
            pendingBpeMerge = isContinuation
            prevWasAscii = currentIsAscii
        }
        return VoiceTranscriptPostProcessor.cleanRawTranscript(sb.toString())
    }

    private fun argmaxRow(data: FloatArray, offset: Int, length: Int): Int {
        var bestIdx = 0
        var bestVal = data[offset]
        for (i in 1 until length) {
            val v = data[offset + i]
            if (v > bestVal) {
                bestVal = v
                bestIdx = i
            }
        }
        return bestIdx
    }

    private fun isAsciiToken(token: String): Boolean =
        token.all { ch -> ch.code in 0x20..0x7E } && token.any { ch -> ch.isLetterOrDigit() }
}
