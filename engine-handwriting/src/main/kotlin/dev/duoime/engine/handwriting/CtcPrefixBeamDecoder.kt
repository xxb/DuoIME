// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.handwriting

import dev.duoime.core.handwriting.HandwritingCandidate
import dev.duoime.core.model.ChineseVariant
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import kotlin.math.exp
import kotlin.math.ln

/**
 * Exact PaddleX `CTCLabelDecode(use_space_char=True)` 18,385-class vocabulary map:
 * - Class `0` -> CTC `<blank>` (`null`)
 * - Classes `1..entries.size` -> dictionary lines `0 until entries.size` (preserving `U+3000` at index `1`)
 * - Class `entries.size + 1` -> ASCII space `' '` (`18384` for the 18,383-line `ppocrv5_dict.txt`)
 */
public class PpOcrV5Dictionary(
    private val entries: List<String>
) {
    public val lineCount: Int
        get() = entries.size

    public val numClasses: Int
        get() = entries.size + 2

    public val spaceClassIndex: Int
        get() = entries.size + 1

    /**
     * Resolves a CTC output class index to its raw token, or `null` for CTC blank (`0`) or
     * out-of-range indices.
     */
    public fun tokenAt(classIndex: Int): String? = when {
        classIndex <= 0 -> null
        classIndex <= entries.size -> entries[classIndex - 1]
        classIndex == spaceClassIndex -> " "
        else -> null
    }

    public companion object {
        public fun fromLines(lines: Sequence<String>): PpOcrV5Dictionary {
            val tokens = ArrayList<String>(HandwritingEngineMetadata.EXPECTED_DICT_LINES)
            for (line in lines) {
                val stripped = line.trimEnd('\r', '\n')
                if (stripped.isNotEmpty()) {
                    tokens.add(stripped)
                }
            }
            return PpOcrV5Dictionary(tokens)
        }

        public fun fromStream(inputStream: InputStream): PpOcrV5Dictionary =
            BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8)).use { reader ->
                val tokens = ArrayList<String>(HandwritingEngineMetadata.EXPECTED_DICT_LINES)
                while (true) {
                    val line = reader.readLine() ?: break
                    val stripped = line.trimEnd('\r')
                    if (stripped.isNotEmpty()) {
                        tokens.add(stripped)
                    }
                }
                PpOcrV5Dictionary(tokens)
            }

        public fun fromFile(file: File): PpOcrV5Dictionary = file.inputStream().use(::fromStream)
    }
}

/**
 * Pure-JVM CTC prefix beam decoder for post-Softmax PP-OCRv5 outputs (`'fetch_name_0'`,
 * `[1, T, C]` where values are already probabilities in `[0f, 1f]` — NEVER re-applies Softmax).
 *
 * Features:
 * - Log-space prefix beam search with top-`M = 12` per-timestep pruning and `beamWidth = 20`.
 * - Single-character peak-frame top-K supplement (`prob >= 0.005f`) for rich cursive alternatives.
 * - Optional Simplified-to-Traditional transform when `variant == ChineseVariant.TRADITIONAL`,
 *   followed by order-preserving deduplication.
 */
public object CtcPrefixBeamDecoder {
    public const val DEFAULT_BEAM_WIDTH: Int = 20
    public const val DEFAULT_TOP_M_PER_FRAME: Int = 12
    public const val SINGLE_CHAR_SUPPLEMENT_MIN_PROB: Float = 0.005f
    private const val MIN_PROB_CLAMP: Double = 1e-12
    private const val NEG_INF: Double = Double.NEGATIVE_INFINITY
    private const val MIN_ACTIVE_TOKEN_PROB: Float = 1e-7f
    private const val PEAK_FRAME_MIN_NON_BLANK_PROB: Float = 0.05f
    private const val FALLBACK_SUPPLEMENT_RATIO: Double = 0.99

    /**
     * Decodes a flat `[timeSteps * numClasses]` post-Softmax probability buffer into ranked
     * [HandwritingCandidate]s.
     */
    @Suppress("LongParameterList")
    public fun decode(
        postSoftmaxProbs: FloatArray,
        timeSteps: Int,
        numClasses: Int,
        dictionary: PpOcrV5Dictionary,
        maxCandidates: Int = 20,
        variant: ChineseVariant = ChineseVariant.SIMPLIFIED,
        s2tTransform: ((String) -> String)? = null,
        beamWidth: Int = DEFAULT_BEAM_WIDTH,
        topMPerFrame: Int = DEFAULT_TOP_M_PER_FRAME
    ): List<HandwritingCandidate> {
        if (timeSteps <= 0 || numClasses <= 1 || maxCandidates <= 0) return emptyList()
        require(postSoftmaxProbs.size >= timeSteps * numClasses) {
            "Expected at least ${timeSteps * numClasses} probability floats, got ${postSoftmaxProbs.size}"
        }

        val effectiveClasses = minOf(numClasses, dictionary.numClasses)
        val beam = runPrefixBeamSearch(
            probs = postSoftmaxProbs,
            timeSteps = timeSteps,
            stride = numClasses,
            effectiveClasses = effectiveClasses,
            beamWidth = beamWidth.coerceAtLeast(1),
            topM = topMPerFrame.coerceAtLeast(1)
        )

        val rawCandidates = collectBeamCandidates(beam, dictionary)
        val supplemented = supplementSingleCharIfNeeded(
            base = rawCandidates,
            probs = postSoftmaxProbs,
            timeSteps = timeSteps,
            stride = numClasses,
            effectiveClasses = effectiveClasses,
            dictionary = dictionary,
            maxCandidates = maxCandidates
        )
        return postProcessCandidates(
            candidates = supplemented,
            variant = variant,
            s2tTransform = s2tTransform,
            maxCandidates = maxCandidates
        )
    }

    private class TokenPrefix(
        val tokens: IntArray
    ) {
        val lastToken: Int
            get() = if (tokens.isEmpty()) -1 else tokens[tokens.lastIndex]

        fun append(tokenId: Int): TokenPrefix {
            val next = IntArray(tokens.size + 1)
            tokens.copyInto(next)
            next[tokens.size] = tokenId
            return TokenPrefix(next)
        }

        override fun equals(other: Any?): Boolean = other is TokenPrefix && tokens.contentEquals(other.tokens)

        override fun hashCode(): Int = tokens.contentHashCode()
    }

    private class BeamScores(
        var logBlank: Double = NEG_INF,
        var logNonBlank: Double = NEG_INF
    ) {
        fun totalLogProb(): Double = logSumExp(logBlank, logNonBlank)
    }

    @Suppress("LongParameterList")
    private fun runPrefixBeamSearch(
        probs: FloatArray,
        timeSteps: Int,
        stride: Int,
        effectiveClasses: Int,
        beamWidth: Int,
        topM: Int
    ): List<Pair<TokenPrefix, Double>> {
        var current = HashMap<TokenPrefix, BeamScores>(beamWidth * 2).apply {
            put(TokenPrefix(IntArray(0)), BeamScores(logBlank = 0.0, logNonBlank = NEG_INF))
        }
        val topIndices = IntArray(topM)
        val topProbs = FloatArray(topM)

        for (t in 0 until timeSteps) {
            val rowOffset = t * stride
            val logBlank = safeLogProb(probs[rowOffset])
            val topCount = selectTopNonBlankTokens(
                probs = probs,
                rowOffset = rowOffset,
                effectiveClasses = effectiveClasses,
                outIndices = topIndices,
                outProbs = topProbs
            )
            val next = HashMap<TokenPrefix, BeamScores>(beamWidth * 4)
            expandBeamFrame(current, next, logBlank, topIndices, topProbs, topCount)
            current = pruneBeam(next, beamWidth)
        }

        return current.entries
            .map { (prefix, score) -> prefix to score.totalLogProb() }
            .sortedByDescending { it.second }
    }

    @Suppress("LongParameterList")
    private fun expandBeamFrame(
        current: Map<TokenPrefix, BeamScores>,
        next: MutableMap<TokenPrefix, BeamScores>,
        logBlank: Double,
        topIndices: IntArray,
        topProbs: FloatArray,
        topCount: Int
    ) {
        for ((prefix, scores) in current) {
            val total = scores.totalLogProb()
            val sameSlot = next.getOrPut(prefix) { BeamScores() }
            sameSlot.logBlank = logSumExp(sameSlot.logBlank, total + logBlank)
            for (i in 0 until topCount) {
                expandPrefixForToken(prefix, scores, total, sameSlot, next, topIndices[i], safeLogProb(topProbs[i]))
            }
        }
    }

    @Suppress("LongParameterList")
    private fun expandPrefixForToken(
        prefix: TokenPrefix,
        scores: BeamScores,
        totalLogProb: Double,
        sameSlot: BeamScores,
        next: MutableMap<TokenPrefix, BeamScores>,
        tokenId: Int,
        logToken: Double
    ) {
        if (tokenId == prefix.lastToken) {
            sameSlot.logNonBlank = logSumExp(sameSlot.logNonBlank, scores.logNonBlank + logToken)
            if (scores.logBlank > NEG_INF) {
                val extended = next.getOrPut(prefix.append(tokenId)) { BeamScores() }
                extended.logNonBlank = logSumExp(extended.logNonBlank, scores.logBlank + logToken)
            }
        } else {
            val extended = next.getOrPut(prefix.append(tokenId)) { BeamScores() }
            extended.logNonBlank = logSumExp(extended.logNonBlank, totalLogProb + logToken)
        }
    }

    private fun pruneBeam(candidates: Map<TokenPrefix, BeamScores>, beamWidth: Int): HashMap<TokenPrefix, BeamScores> {
        if (candidates.size <= beamWidth) {
            return HashMap(candidates)
        }
        val topEntries = candidates.entries
            .sortedByDescending { it.value.totalLogProb() }
            .take(beamWidth)
        val pruned = HashMap<TokenPrefix, BeamScores>(beamWidth * 2)
        for (entry in topEntries) {
            pruned[entry.key] = entry.value
        }
        return pruned
    }

    private fun selectTopNonBlankTokens(
        probs: FloatArray,
        rowOffset: Int,
        effectiveClasses: Int,
        outIndices: IntArray,
        outProbs: FloatArray
    ): Int {
        val k = outIndices.size
        var count = 0
        for (c in 1 until effectiveClasses) {
            val p = probs[rowOffset + c]
            if (p < MIN_ACTIVE_TOKEN_PROB) continue
            if (count < k) {
                insertDescending(outIndices, outProbs, count, c, p)
                count++
            } else if (p > outProbs[k - 1]) {
                insertDescending(outIndices, outProbs, k - 1, c, p)
            }
        }
        return count
    }

    private fun insertDescending(indices: IntArray, probs: FloatArray, insertLimit: Int, tokenId: Int, prob: Float) {
        var pos = insertLimit
        while (pos > 0 && probs[pos - 1] < prob) {
            probs[pos] = probs[pos - 1]
            indices[pos] = indices[pos - 1]
            pos--
        }
        indices[pos] = tokenId
        probs[pos] = prob
    }

    private fun collectBeamCandidates(
        beam: List<Pair<TokenPrefix, Double>>,
        dictionary: PpOcrV5Dictionary
    ): List<HandwritingCandidate> {
        val out = ArrayList<HandwritingCandidate>(beam.size)
        for ((prefix, logProb) in beam) {
            if (prefix.tokens.isEmpty()) continue
            val text = renderPrefixText(prefix.tokens, dictionary)
            if (text.isEmpty()) continue
            val score = exp(logProb).toFloat().coerceIn(0f, 1f)
            out.add(HandwritingCandidate(text = text, score = score))
        }
        return out
    }

    @Suppress("LongParameterList")
    private fun supplementSingleCharIfNeeded(
        base: List<HandwritingCandidate>,
        probs: FloatArray,
        timeSteps: Int,
        stride: Int,
        effectiveClasses: Int,
        dictionary: PpOcrV5Dictionary,
        maxCandidates: Int
    ): List<HandwritingCandidate> {
        val top1 = base.firstOrNull()?.text
        val isSingleCharContext = top1 == null || top1.codePointCount(0, top1.length) == 1
        if (!isSingleCharContext || base.size >= maxCandidates) return base

        val peakFrame = findPeakNonBlankFrame(probs, timeSteps, stride)
        if (peakFrame < 0) return base

        val rowOffset = peakFrame * stride
        val rawExtras = ArrayList<Pair<String, Float>>()
        var maxExtraProb = 0f
        for (c in 1 until effectiveClasses) {
            val prob = probs[rowOffset + c]
            if (prob < SINGLE_CHAR_SUPPLEMENT_MIN_PROB) continue
            val token = normalizeEmittedText(dictionary.tokenAt(c).orEmpty())
            if (token.isNotEmpty()) {
                val clamped = prob.coerceIn(0f, 1f)
                rawExtras.add(token to clamped)
                if (clamped > maxExtraProb) maxExtraProb = clamped
            }
        }
        if (rawExtras.isEmpty()) return base

        val otherFramesBlankProd = computeOtherFramesBlankProduct(probs, timeSteps, stride, peakFrame)
        val fallbackCeiling = ((base.lastOrNull()?.score ?: 1f).toDouble() * FALLBACK_SUPPLEMENT_RATIO)
        val maxExtraDenom = maxExtraProb.toDouble().coerceAtLeast(MIN_PROB_CLAMP)
        val extras = rawExtras.map { (token, prob) ->
            val scaled = if (otherFramesBlankProd > 0.0) {
                (prob.toDouble() * otherFramesBlankProd).toFloat().coerceIn(0f, 1f)
            } else {
                (fallbackCeiling * (prob.toDouble() / maxExtraDenom)).toFloat().coerceIn(0f, 1f)
            }
            HandwritingCandidate(text = token, score = scaled)
        }.sortedByDescending { it.score }
        return base + extras
    }

    private fun computeOtherFramesBlankProduct(probs: FloatArray, timeSteps: Int, stride: Int, peakFrame: Int): Double {
        var product = 1.0
        for (t in 0 until timeSteps) {
            if (t != peakFrame) {
                product *= probs[t * stride].coerceIn(0f, 1f).toDouble()
            }
        }
        return product
    }

    private fun findPeakNonBlankFrame(probs: FloatArray, timeSteps: Int, stride: Int): Int {
        var bestFrame = -1
        var bestNonBlankMass = PEAK_FRAME_MIN_NON_BLANK_PROB
        for (t in 0 until timeSteps) {
            val blankProb = probs[t * stride].coerceIn(0f, 1f)
            val nonBlankMass = 1f - blankProb
            if (nonBlankMass >= bestNonBlankMass) {
                bestNonBlankMass = nonBlankMass
                bestFrame = t
            }
        }
        return bestFrame
    }

    internal fun postProcessCandidates(
        candidates: List<HandwritingCandidate>,
        variant: ChineseVariant,
        s2tTransform: ((String) -> String)?,
        maxCandidates: Int
    ): List<HandwritingCandidate> {
        val deduped = LinkedHashMap<String, Float>()
        val applyTrad = variant == ChineseVariant.TRADITIONAL && s2tTransform != null
        for (cand in candidates) {
            val normalized = normalizeEmittedText(cand.text)
            if (normalized.isEmpty()) continue
            val finalText = if (applyTrad) {
                normalizeEmittedText(s2tTransform!!.invoke(normalized)).ifEmpty { normalized }
            } else {
                normalized
            }
            val existing = deduped[finalText]
            if (existing == null || cand.score > existing) {
                deduped[finalText] = cand.score
            }
        }
        return deduped.entries
            .sortedByDescending { it.value }
            .take(maxCandidates)
            .map { (text, score) -> HandwritingCandidate(text = text, score = score) }
    }

    private fun renderPrefixText(tokens: IntArray, dictionary: PpOcrV5Dictionary): String {
        val sb = StringBuilder(tokens.size)
        for (id in tokens) {
            val tok = dictionary.tokenAt(id) ?: continue
            sb.append(tok)
        }
        return normalizeEmittedText(sb.toString())
    }

    private fun normalizeEmittedText(raw: String): String {
        if (raw.isEmpty()) return ""
        val sb = StringBuilder(raw.length)
        var prevSpace = false
        for (ch in raw) {
            val mapped = if (ch == '\u3000') ' ' else ch
            if (mapped == ' ') {
                if (sb.isNotEmpty() && !prevSpace) {
                    sb.append(' ')
                    prevSpace = true
                }
            } else {
                sb.append(mapped)
                prevSpace = false
            }
        }
        return sb.toString().trim()
    }

    private fun safeLogProb(prob: Float): Double = ln(prob.toDouble().coerceAtLeast(MIN_PROB_CLAMP))

    private fun logSumExp(a: Double, b: Double): Double = when {
        a == NEG_INF -> b
        b == NEG_INF -> a
        a >= b -> a + ln(1.0 + exp(b - a))
        else -> b + ln(1.0 + exp(a - b))
    }
}
