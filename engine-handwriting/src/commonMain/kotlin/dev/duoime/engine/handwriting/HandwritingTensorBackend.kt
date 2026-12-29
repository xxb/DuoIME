// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.handwriting

import dev.duoime.core.handwriting.HandwritingRecognizer
import dev.duoime.core.handwriting.HandwritingRequest
import dev.duoime.core.handwriting.HandwritingResult
import dev.duoime.core.handwriting.HandwritingStatus
import dev.duoime.core.sketch.SketchStroke
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Flat `[timeSteps * numClasses]` post-Softmax probability buffer emitted by a tensor inference
 * backend (such as ONNX Runtime or Apple CoreML) for [CtcPrefixBeamDecoder].
 */
public class HandwritingLogitsOutput(
    public val postSoftmaxProbs: FloatArray,
    public val timeSteps: Int,
    public val numClasses: Int
)

/**
 * Pluggable platform rasterizer converting normalized sketch strokes into the PP-OCRv5
 * `[1, 3, 48, W]` FLOAT32 NCHW tensor contract.
 */
public fun interface HandwritingTensorRasterizer {
    public fun rasterize(strokes: List<SketchStroke>, aspectRatio: Float): RasterizedHandwritingTensor?
}

/**
 * Pluggable platform tensor inference backend (ONNX Runtime, CoreML, or test double) consumed by
 * [TensorHandwritingRecognizer] so every backend shares one [HandwritingRasterMath] +
 * [CtcPrefixBeamDecoder] pipeline.
 */
public interface HandwritingTensorInferenceBackend : AutoCloseable {
    public val status: HandwritingStatus
    public val dictionary: PpOcrV5Dictionary?
    public fun runInference(tensor: RasterizedHandwritingTensor): HandwritingLogitsOutput?
    public fun reload(): HandwritingStatus
}

/**
 * Thread-safe pure-Kotlin [HandwritingRecognizer] unifying stroke filtering, pluggable platform
 * rasterization, serialized backend inference/reload/close (preventing concurrent native UAF),
 * and [CtcPrefixBeamDecoder] ranking across Android and iOS.
 */
public class TensorHandwritingRecognizer(
    private val rasterizer: HandwritingTensorRasterizer,
    private val backend: HandwritingTensorInferenceBackend,
    private val s2tTransform: ((String) -> String)? = null,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1)
) : HandwritingRecognizer {
    private val backendLock = HandwritingPlatformLock()

    @Volatile
    private var closed: Boolean = false

    override val status: HandwritingStatus
        get() = backend.status

    @Suppress("TooGenericExceptionCaught")
    override suspend fun recognize(request: HandwritingRequest): HandwritingResult {
        if (closed) {
            return HandwritingResult(emptyList(), backend.status)
        }
        return withContext(dispatcher) {
            val drawable = HandwritingRasterMath.filterDrawableStrokes(request.strokes)
            if (drawable.isEmpty()) {
                return@withContext HandwritingResult(emptyList(), HandwritingStatus.READY)
            }
            val tensor = rasterizer.rasterize(drawable, request.aspectRatio)
                ?: return@withContext HandwritingResult(emptyList(), HandwritingStatus.READY)
            try {
                val (statusSnapshot, dict, logits) = handwritingSynchronized(backendLock) {
                    if (closed) {
                        return@handwritingSynchronized Triple(backend.status, null, null)
                    }
                    val currentStatus = backend.status
                    val currentDict = backend.dictionary
                    if (currentStatus != HandwritingStatus.READY || currentDict == null) {
                        return@handwritingSynchronized Triple(currentStatus, null, null)
                    }
                    Triple(HandwritingStatus.READY, currentDict, backend.runInference(tensor))
                }
                if (statusSnapshot != HandwritingStatus.READY || dict == null || logits == null) {
                    return@withContext HandwritingResult(emptyList(), statusSnapshot)
                }
                val candidates = CtcPrefixBeamDecoder.decode(
                    postSoftmaxProbs = logits.postSoftmaxProbs,
                    timeSteps = logits.timeSteps,
                    numClasses = logits.numClasses,
                    dictionary = dict,
                    maxCandidates = request.maxCandidates,
                    variant = request.variant,
                    s2tTransform = s2tTransform
                )
                HandwritingResult(candidates = candidates, status = HandwritingStatus.READY)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                HandwritingResult(emptyList(), HandwritingStatus.ERROR)
            }
        }
    }

    override fun reloadModel(): HandwritingStatus = handwritingSynchronized(backendLock) {
        if (closed) backend.status else backend.reload()
    }

    override fun close() {
        handwritingSynchronized(backendLock) {
            if (closed) return@handwritingSynchronized
            closed = true
            backend.close()
        }
    }
}
