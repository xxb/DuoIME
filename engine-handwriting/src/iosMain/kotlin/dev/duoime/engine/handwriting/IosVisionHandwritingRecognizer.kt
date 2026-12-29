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
import kotlin.math.abs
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
 * recognized serially off the main thread with [VNRecognizeTextRequest], ordered top-to-bottom
 * by visual line then left-to-right, and post-processed via [CtcPrefixBeamDecoder.postProcessCandidates]
 * for consistent Traditional variant transform and confidence-sorted deduplication.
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
            val errorMsg: String? = memScoped {
                val errPtr = alloc<ObjCObjectVar<NSError?>>()
                val ok = handler.performRequests(listOf(vnRequest), error = errPtr.ptr)
                val err = errPtr.value
                when {
                    err != null -> err.localizedDescription
                    !ok -> "VNImageRequestHandler.performRequests returned false"
                    else -> null
                }
            }
            if (errorMsg != null) {
                error("Vision handwriting recognition failed: $errorMsg")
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

        val topK = maxCandidates.coerceIn(1, MAX_VISION_CANDIDATES).toULong()
        val entries = observations.map { obs ->
            val (minX, midY, boxHeight) = obs.boundingBox.useContents {
                Triple(origin.x, origin.y + size.height * 0.5, size.height)
            }
            val alternatives = obs.topCandidates(topK)
                .mapNotNull { it as? VNRecognizedText }
                .mapNotNull { textObj ->
                    textObj.string.trim().takeIf { it.isNotEmpty() }?.let {
                        HandwritingCandidate(text = it, score = textObj.confidence)
                    }
                }
            VisionObservationBox(
                alternatives = alternatives,
                minX = minX,
                midY = midY,
                height = boxHeight
            )
        }.filter { it.alternatives.isNotEmpty() }

        return rankVisionObservationBoxes(entries)
    }

    public companion object {
        private const val DEFAULT_VISION_TARGET_HEIGHT_PX: Int = 128
        private const val MAX_VISION_CANDIDATES: Int = 10

        /**
         * Resolves Apple Vision `recognitionLanguages` priority order for [variant].
         */
        public fun resolveVisionLanguages(variant: ChineseVariant): List<String> = when (variant) {
            ChineseVariant.SIMPLIFIED -> listOf("zh-Hans", "zh-Hant", "en-US")
            ChineseVariant.TRADITIONAL -> listOf("zh-Hant", "zh-Hans", "en-US")
        }
    }
}

internal data class VisionObservationBox(
    val alternatives: List<HandwritingCandidate>,
    val minX: Double,
    val midY: Double,
    val height: Double
)

private const val CJK_BOUNDARY_CHAR: Char = '\u2E80'
private const val LINE_GROUP_VERTICAL_TOLERANCE: Double = 0.55
private const val SECONDARY_FRAGMENT_RATIO: Float = 0.85f

internal fun rankVisionObservationBoxes(boxes: List<VisionObservationBox>): List<HandwritingCandidate> {
    if (boxes.isEmpty()) return emptyList()
    val ordered = orderVisionBoxesReadingOrder(boxes)
    if (ordered.size == 1) {
        return ordered.first().alternatives
    }
    val pieces = ordered.mapNotNull { it.alternatives.firstOrNull() }
    if (pieces.isEmpty()) return emptyList()

    val combinedText = joinVisionPieces(pieces.map { it.text })
    val meanConfidence = (pieces.sumOf { it.score.toDouble() } / pieces.size.toDouble())
        .toFloat()
        .coerceIn(0f, 1f)
    val fragmentCap = meanConfidence * SECONDARY_FRAGMENT_RATIO

    val out = mutableListOf<HandwritingCandidate>()
    if (combinedText.isNotEmpty()) {
        out += HandwritingCandidate(text = combinedText, score = meanConfidence)
    }
    for (box in ordered) {
        for (alt in box.alternatives) {
            out += HandwritingCandidate(
                text = alt.text,
                score = minOf(alt.score * SECONDARY_FRAGMENT_RATIO, fragmentCap)
            )
        }
    }
    return out
}

internal fun orderVisionBoxesReadingOrder(boxes: List<VisionObservationBox>): List<VisionObservationBox> {
    if (boxes.size <= 1) return boxes
    // Vision uses normalized bottom-left coordinates (higher midY = visually higher line).
    val topToBottom = boxes.sortedByDescending { it.midY }
    val lines = mutableListOf<MutableList<VisionObservationBox>>()
    for (box in topToBottom) {
        val targetLine = lines.firstOrNull { line ->
            val lineMidY = line.sumOf { it.midY } / line.size.toDouble()
            val refHeight = maxOf(box.height, line.maxOf { it.height }).coerceAtLeast(0.01)
            abs(box.midY - lineMidY) <= refHeight * LINE_GROUP_VERTICAL_TOLERANCE
        }
        if (targetLine != null) {
            targetLine += box
        } else {
            lines += mutableListOf(box)
        }
    }
    return lines.flatMap { line -> line.sortedBy { it.minX } }
}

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
