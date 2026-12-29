// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.duoime.engine.handwriting

import dev.duoime.core.handwriting.HandwritingCandidate
import dev.duoime.core.handwriting.HandwritingRecognizer
import dev.duoime.core.handwriting.HandwritingRequest
import dev.duoime.core.handwriting.HandwritingResult
import dev.duoime.core.handwriting.HandwritingStatus
import dev.duoime.core.model.ChineseVariant
import kotlin.concurrent.AtomicInt
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.useContents
import kotlinx.cinterop.value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.CoreGraphics.CGImageRelease
import platform.Foundation.NSError
import platform.Vision.VNImageRequestHandler
import platform.Vision.VNRecognizeTextRequest
import platform.Vision.VNRecognizedText
import platform.Vision.VNRecognizedTextObservation
import platform.Vision.VNRequestTextRecognitionLevelAccurate

/**
 * Offline, zero-download Apple `Vision.framework` handwriting recognizer implementing
 * [HandwritingRecognizer] for iOS (`zh-Hans`, `zh-Hant`, and `en-US`).
 *
 * Strokes are rasterized via [IosHandwritingRasterizer] onto a high-contrast monochrome surface,
 * recognized serially off the main thread with [VNRecognizeTextRequest], and post-processed via
 * [CtcPrefixBeamDecoder.postProcessCandidates] for consistent Traditional variant transform and
 * confidence-sorted deduplication across Android and iOS.
 */
public class IosVisionHandwritingRecognizer(
    private val s2tTransform: ((String) -> String)? = null,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
    private val targetHeightPx: Int = DEFAULT_VISION_TARGET_HEIGHT_PX,
    private val recognitionStrategy: ((HandwritingRequest) -> List<HandwritingCandidate>)? = null
) : HandwritingRecognizer {
    private val closed = AtomicInt(0)

    override val status: HandwritingStatus
        get() = HandwritingStatus.READY

    @Suppress("TooGenericExceptionCaught")
    override suspend fun recognize(request: HandwritingRequest): HandwritingResult {
        if (closed.value != 0) {
            return HandwritingResult(emptyList(), HandwritingStatus.READY)
        }
        val drawable = HandwritingRasterMath.filterDrawableStrokes(request.strokes)
        if (drawable.isEmpty() || request.maxCandidates <= 0) {
            return HandwritingResult(emptyList(), HandwritingStatus.READY)
        }
        val sanitizedRequest = request.copy(strokes = drawable)
        return withContext(dispatcher) {
            if (closed.value != 0) {
                return@withContext HandwritingResult(emptyList(), HandwritingStatus.READY)
            }
            try {
                val raw = recognitionStrategy?.invoke(sanitizedRequest) ?: recognizeWithVision(sanitizedRequest)
                val ranked = CtcPrefixBeamDecoder.postProcessCandidates(
                    candidates = raw,
                    variant = sanitizedRequest.variant,
                    s2tTransform = s2tTransform,
                    maxCandidates = sanitizedRequest.maxCandidates
                )
                HandwritingResult(candidates = ranked, status = HandwritingStatus.READY)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                HandwritingResult(emptyList(), HandwritingStatus.ERROR)
            }
        }
    }

    override fun reloadModel(): HandwritingStatus = HandwritingStatus.READY

    override fun close() {
        closed.compareAndSet(0, 1)
    }

    private fun recognizeWithVision(request: HandwritingRequest): List<HandwritingCandidate> {
        val cgImage = IosHandwritingRasterizer.rasterizeToCgImage(
            strokes = request.strokes,
            aspectRatio = request.aspectRatio,
            targetHeightPx = targetHeightPx
        ) ?: return emptyList()

        return try {
            val vnRequest = VNRecognizeTextRequest()
            vnRequest.recognitionLevel = VNRequestTextRecognitionLevelAccurate
            vnRequest.usesLanguageCorrection = true
            vnRequest.recognitionLanguages = resolveVisionLanguages(request.variant)

            val handler = VNImageRequestHandler(cGImage = cgImage, options = emptyMap<Any?, Any>())
            val succeeded = memScoped {
                val errPtr = alloc<ObjCObjectVar<NSError?>>()
                val ok = handler.performRequests(listOf(vnRequest), error = errPtr.ptr)
                ok && errPtr.value == null
            }
            if (!succeeded) {
                return emptyList()
            }
            extractCandidates(vnRequest.results, request.maxCandidates)
        } finally {
            CGImageRelease(cgImage)
        }
    }

    private fun extractCandidates(results: List<*>?, maxCandidates: Int): List<HandwritingCandidate> {
        val observations = results
            ?.filterIsInstance<VNRecognizedTextObservation>()
            .orEmpty()
        if (observations.isEmpty()) return emptyList()

        val sorted = observations.sortedBy { obs -> obs.boundingBox.useContents { origin.x } }
        val candidates = mutableListOf<HandwritingCandidate>()
        val topK = maxCandidates.coerceIn(1, MAX_VISION_CANDIDATES).toULong()

        if (sorted.size == 1) {
            appendObservationCandidates(sorted.first(), topK, weight = 1.0f, out = candidates)
            return candidates
        }

        buildCombinedObservationCandidate(sorted)?.let { candidates += it }
        for (obs in sorted) {
            appendObservationCandidates(obs, topK, weight = SECONDARY_OBSERVATION_WEIGHT, out = candidates)
        }
        return candidates
    }

    private fun buildCombinedObservationCandidate(
        observations: List<VNRecognizedTextObservation>
    ): HandwritingCandidate? {
        val pieces = mutableListOf<String>()
        var minConfidence = 1.0f
        for (obs in observations) {
            val best = obs.topCandidates(1uL).firstOrNull() as? VNRecognizedText ?: continue
            val piece = best.string.trim()
            if (piece.isNotEmpty()) {
                pieces += piece
                if (best.confidence < minConfidence) minConfidence = best.confidence
            }
        }
        val combined = joinVisionPieces(pieces)
        return combined
            .takeIf { it.isNotEmpty() }
            ?.let { HandwritingCandidate(text = it, score = minConfidence) }
    }

    private fun appendObservationCandidates(
        observation: VNRecognizedTextObservation,
        topK: ULong,
        weight: Float,
        out: MutableList<HandwritingCandidate>
    ) {
        for (item in observation.topCandidates(topK)) {
            val textObj = item as? VNRecognizedText ?: continue
            val clean = textObj.string.trim()
            if (clean.isNotEmpty()) {
                out += HandwritingCandidate(text = clean, score = textObj.confidence * weight)
            }
        }
    }

    public companion object {
        private const val DEFAULT_VISION_TARGET_HEIGHT_PX: Int = 128
        private const val MAX_VISION_CANDIDATES: Int = 10
        private const val SECONDARY_OBSERVATION_WEIGHT: Float = 0.85f

        /**
         * Resolves Apple Vision `recognitionLanguages` priority order for [variant].
         */
        public fun resolveVisionLanguages(variant: ChineseVariant): List<String> = when (variant) {
            ChineseVariant.SIMPLIFIED -> listOf("zh-Hans", "zh-Hant", "en-US")
            ChineseVariant.TRADITIONAL -> listOf("zh-Hant", "zh-Hans", "en-US")
        }
    }
}

private const val CJK_BOUNDARY_CHAR: Char = '\u2E80'

internal fun joinVisionPieces(pieces: List<String>): String {
    if (pieces.isEmpty()) return ""
    val sb = StringBuilder()
    for (piece in pieces) {
        if (piece.isEmpty()) continue
        if (sb.isNotEmpty()) {
            val prevChar = sb[sb.lastIndex]
            val nextChar = piece[0]
            if (prevChar < CJK_BOUNDARY_CHAR && nextChar < CJK_BOUNDARY_CHAR) {
                sb.append(' ')
            }
        }
        sb.append(piece)
    }
    return sb.toString()
}
