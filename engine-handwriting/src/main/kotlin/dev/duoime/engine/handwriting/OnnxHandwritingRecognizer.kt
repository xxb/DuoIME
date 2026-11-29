// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.handwriting

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import dev.duoime.core.handwriting.HandwritingRecognizer
import dev.duoime.core.handwriting.HandwritingRequest
import dev.duoime.core.handwriting.HandwritingResult
import dev.duoime.core.handwriting.HandwritingStatus
import java.io.File
import java.nio.FloatBuffer
import java.util.Collections
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * Lazy, single-flight offline PP-OCRv5 handwriting recognizer backed by `onnxruntime-android:1.23.2`.
 *
 * - **Zero cold-boot cost:** constructing [OnnxHandwritingRecognizer] performs zero disk I/O and
 *   zero native ORT initialization; assets are extracted and the ORT session is created lazily on
 *   the first [recognize] or [reloadModel] call on a dedicated background thread (`intraOpNumThreads = 2`).
 * - **Graceful degradation:** returns [HandwritingStatus.MODEL_NOT_INSTALLED] when no bundled or
 *   user-imported model exists.
 * - **Thread & lifetime safety:** all ORT session lifecycle (`create`, `run`, `close`) executes
 *   strictly on the dedicated single-thread executor to eliminate concurrent native UAF.
 */
public class OnnxHandwritingRecognizer(
    context: Context,
    private val s2tTransform: ((String) -> String)? = null,
    private val intraOpThreads: Int = HandwritingEngineMetadata.DEFAULT_INTRA_OP_THREADS
) : HandwritingRecognizer {
    private val appContext: Context = context.applicationContext
    private val closed = AtomicBoolean(false)
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "duoime-hw-ort").apply { isDaemon = true }
    }
    private val inferenceDispatcher = executor.asCoroutineDispatcher()

    @Volatile
    private var currentStatus: HandwritingStatus = HandwritingStatus.INITIALIZING

    private var loadedState: LoadedSessionState? = null
    private var initialized: Boolean = false

    override val status: HandwritingStatus
        get() = currentStatus

    override suspend fun recognize(request: HandwritingRequest): HandwritingResult {
        if (closed.get()) {
            return HandwritingResult(emptyList(), currentStatus)
        }
        return withContext(inferenceDispatcher) {
            recognizeOnWorker(request)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    override fun reloadModel(): HandwritingStatus {
        if (closed.get()) return currentStatus
        return try {
            executor.submit<HandwritingStatus> {
                reloadSessionOnWorker()
            }.get()
        } catch (_: Throwable) {
            currentStatus = HandwritingStatus.ERROR
            HandwritingStatus.ERROR
        }
    }

    @Suppress("TooGenericExceptionCaught")
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            val closeFuture = executor.submit {
                closeLoadedSessionLocked()
            }
            closeFuture.get(CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (_: Throwable) {
            // Best-effort native cleanup on shutdown.
        } finally {
            executor.shutdown()
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun recognizeOnWorker(request: HandwritingRequest): HandwritingResult {
        if (closed.get()) {
            return HandwritingResult(emptyList(), currentStatus)
        }
        val sessionState = ensureSessionOnWorker()
            ?: return HandwritingResult(emptyList(), currentStatus)

        val drawable = HandwritingRasterMath.filterDrawableStrokes(request.strokes)
        if (drawable.isEmpty()) {
            return HandwritingResult(emptyList(), HandwritingStatus.READY)
        }
        val tensor = HandwritingBitmapRasterizer.rasterize(drawable, request.aspectRatio)
            ?: return HandwritingResult(emptyList(), HandwritingStatus.READY)

        return try {
            val candidates = runInferenceLocked(sessionState, tensor, request)
            HandwritingResult(candidates = candidates, status = HandwritingStatus.READY)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            HandwritingResult(emptyList(), HandwritingStatus.ERROR)
        }
    }

    private fun runInferenceLocked(
        state: LoadedSessionState,
        tensor: RasterizedHandwritingTensor,
        request: HandwritingRequest
    ): List<dev.duoime.core.handwriting.HandwritingCandidate> {
        val env = OrtEnvironment.getEnvironment()
        val shape = longArrayOf(1L, 3L, tensor.height.toLong(), tensor.width.toLong())
        val buffer = FloatBuffer.wrap(tensor.data)
        return OnnxTensor.createTensor(env, buffer, shape).use { inputTensor ->
            val inputs = Collections.singletonMap(state.inputName, inputTensor)
            state.session.run(inputs).use { result ->
                val outValue = result.get(state.outputName).orElse(result.get(0))
                val outTensor = outValue as? OnnxTensor ?: return emptyList()
                val outShape = outTensor.info.shape
                if (outShape.size != 3 || outShape[1] <= 0L || outShape[2] <= 1L) {
                    return emptyList()
                }
                val timeSteps = outShape[1].toInt()
                val numClasses = outShape[2].toInt()
                val flatProbs = FloatArray(timeSteps * numClasses)
                val fb = outTensor.floatBuffer.duplicate()
                fb.rewind()
                fb.get(flatProbs)
                CtcPrefixBeamDecoder.decode(
                    postSoftmaxProbs = flatProbs,
                    timeSteps = timeSteps,
                    numClasses = numClasses,
                    dictionary = state.dictionary,
                    maxCandidates = request.maxCandidates,
                    variant = request.variant,
                    s2tTransform = s2tTransform
                )
            }
        }
    }

    private fun ensureSessionOnWorker(): LoadedSessionState? {
        if (!initialized) {
            reloadSessionOnWorker()
        }
        return loadedState
    }

    @Suppress("TooGenericExceptionCaught")
    private fun reloadSessionOnWorker(): HandwritingStatus {
        closeLoadedSessionLocked()
        initialized = true
        currentStatus = HandwritingStatus.INITIALIZING

        val info = try {
            HandwritingWorkspaceInstaller.resolveActiveModel(appContext)
        } catch (_: Throwable) {
            currentStatus = HandwritingStatus.ERROR
            return currentStatus
        }

        val modelFile = info.modelFile
        val dictFile = info.dictFile
        if (!info.isInstalled || modelFile == null || dictFile == null) {
            currentStatus = HandwritingStatus.MODEL_NOT_INSTALLED
            return currentStatus
        }

        return try {
            val dict = PpOcrV5Dictionary.fromFile(dictFile)
            val env = OrtEnvironment.getEnvironment()
            val session = OrtSession.SessionOptions().use { opts ->
                opts.setIntraOpNumThreads(intraOpThreads.coerceAtLeast(1))
                opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
                env.createSession(modelFile.absolutePath, opts)
            }
            val inputName = resolvePreferredName(session.inputNames, HandwritingEngineMetadata.INPUT_TENSOR_NAME)
            val outputName = resolvePreferredName(session.outputNames, HandwritingEngineMetadata.OUTPUT_TENSOR_NAME)
            loadedState = LoadedSessionState(
                session = session,
                dictionary = dict,
                inputName = inputName,
                outputName = outputName
            )
            currentStatus = HandwritingStatus.READY
            currentStatus
        } catch (_: Throwable) {
            closeLoadedSessionLocked()
            currentStatus = HandwritingStatus.ERROR
            currentStatus
        }
    }

    private fun resolvePreferredName(names: Set<String>, preferred: String): String =
        if (preferred in names) preferred else names.firstOrNull() ?: preferred

    @Suppress("TooGenericExceptionCaught")
    private fun closeLoadedSessionLocked() {
        val state = loadedState
        loadedState = null
        if (state != null) {
            try {
                state.session.close()
            } catch (_: Throwable) {
                // Ignore ORT session teardown errors.
            }
        }
    }

    private data class LoadedSessionState(
        val session: OrtSession,
        val dictionary: PpOcrV5Dictionary,
        val inputName: String,
        val outputName: String
    )

    public companion object {
        private const val CLOSE_TIMEOUT_SECONDS: Long = 2L

        /**
         * Validates that [modelFile] and [dictFile] load cleanly in ONNX Runtime and expose valid
         * input/output tensor contracts. Returns `null` on success or a diagnostic message on error.
         */
        @Suppress("TooGenericExceptionCaught")
        public fun validateModelFiles(modelFile: File, dictFile: File): String? {
            if (!HandwritingWorkspaceManager.isPlausibleOnnxFile(modelFile)) {
                return "Invalid ONNX model file"
            }
            return try {
                val dict = PpOcrV5Dictionary.fromFile(dictFile)
                if (dict.lineCount < 10) {
                    return "Dictionary contains too few entries (${dict.lineCount})"
                }
                verifyOnnxSessionTensors(modelFile)
            } catch (err: Throwable) {
                err.message ?: err::class.simpleName.orEmpty()
            }
        }

        private fun verifyOnnxSessionTensors(modelFile: File): String? {
            val env = OrtEnvironment.getEnvironment()
            return OrtSession.SessionOptions().use { opts ->
                opts.setIntraOpNumThreads(1)
                env.createSession(modelFile.absolutePath, opts).use { session ->
                    if (session.inputNames.isEmpty() || session.outputNames.isEmpty()) {
                        "ONNX model is missing required input/output tensors"
                    } else {
                        null
                    }
                }
            }
        }
    }
}
