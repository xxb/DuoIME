// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.voice.offline

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import android.content.Context
import dev.duoime.core.voice.VoiceEngineKind
import dev.duoime.core.voice.VoiceErrorCode
import dev.duoime.core.voice.VoiceLanguageHint
import dev.duoime.core.voice.VoiceRecognitionRequest
import dev.duoime.core.voice.VoiceRecognitionResult
import dev.duoime.core.voice.VoiceRecognizer
import dev.duoime.core.voice.VoiceRecognizerStatus
import java.io.File
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal interface VoiceInferenceSession : AutoCloseable {
    val metadata: VoiceOnnxMetadata
    val tokens: VoiceTokens

    fun inferChunk(lfrFeatures: LfrFeatures, languageHint: VoiceLanguageHint): String
}

/**
 * Lazy, single-flight offline ONNX ASR recognizer supporting both SenseVoice-Small
 * (`sense_voice_ctc`) and Paraformer-zh (`paraformer`) over a shared pure-Kotlin Kaldi Fbank +
 * LFR + CMVN frontend on `onnxruntime-android:1.23.2`.
 *
 * - **Zero cold-boot cost:** constructing [OnnxVoiceRecognizer] performs zero disk I/O and zero
 *   native ORT initialization; sessions load lazily on first [recognize] or explicit non-blocking
 *   [warmUpSession] (which uses [warmUpIdleUnloadMs], default 20 s, until first [recognize] extends
 *   to [idleUnloadMs], and honors [cancelWarmUp] by releasing both in-flight and completed
 *   warm-up-only sessions immediately on abort while preserving recognition-used sessions).
 * - **Memory-safe IME lifecycle:** automatically unloads the ~550 MiB ORT session after
 *   [idleUnloadMs] (default 90 s) of inactivity and immediately on [unloadSession] (e.g.
 *   `onTrimMemory` / `onLowMemory` / pre-delete), while keeping [reloadModel] lightweight without
 *   eagerly allocating native weights.
 * - **Strict single-pass S2T ownership:** returns cleaned raw text WITHOUT running OpenCC S2T so
 *   `VoiceTranscriptPostProcessor` remains the single owner of Simplified-to-Traditional output.
 * - **Audio input contract:** [recognize] strictly requires `16 kHz` mono PCM16 input matching
 *   [KaldiFbankExtractor.DEFAULT_SAMPLE_RATE_HZ]; mismatched sample rates fail closed with
 *   [VoiceErrorCode.RECOGNITION_FAILED].
 */
@Suppress("LongParameterList")
public class OnnxVoiceRecognizer internal constructor(
    private val modelDirProvider: () -> File,
    private val intraOpThreads: Int = VoiceOfflineEngineMetadata.resolveDefaultIntraOpThreads(),
    private val idleUnloadMs: Long = VoiceOfflineEngineMetadata.DEFAULT_IDLE_UNLOAD_MS,
    private val warmUpIdleUnloadMs: Long = VoiceOfflineEngineMetadata.DEFAULT_WARM_UP_IDLE_UNLOAD_MS,
    private val reloadAwaitMs: Long = DEFAULT_UNLOAD_AWAIT_MS,
    private val sessionOpener: ((File, File) -> VoiceInferenceSession)? = null
) : VoiceRecognizer {
    public constructor(
        context: Context,
        intraOpThreads: Int = VoiceOfflineEngineMetadata.resolveDefaultIntraOpThreads(),
        idleUnloadMs: Long = VoiceOfflineEngineMetadata.DEFAULT_IDLE_UNLOAD_MS
    ) : this(
        modelDirProvider = {
            val appCtx = context.applicationContext
            VoiceModelInstaller.resolveActiveModelDir(appCtx)
                ?: File(VoiceModelInstaller.workspaceRootDir(appCtx), "uninstalled")
        },
        intraOpThreads = intraOpThreads,
        idleUnloadMs = idleUnloadMs
    )

    private val closed = AtomicBoolean(false)
    private val warmUpCancelled = AtomicBoolean(false)
    private val fbankExtractor = KaldiFbankExtractor()
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "duoime-voice-ort").apply { isDaemon = true }
    }
    private val inferenceDispatcher = executor.asCoroutineDispatcher()

    @Volatile
    private var currentStatus: VoiceRecognizerStatus = VoiceRecognizerStatus.INITIALIZING

    private var loadedSession: VoiceInferenceSession? = null
    private var idleUnloadFuture: ScheduledFuture<*>? = null
    private var sessionUsedByRecognition: Boolean = false

    override val kind: VoiceEngineKind = VoiceEngineKind.OFFLINE

    override val status: VoiceRecognizerStatus
        get() = currentStatus

    override suspend fun recognize(request: VoiceRecognitionRequest): VoiceRecognitionResult {
        if (closed.get()) {
            return VoiceRecognitionResult(
                rawText = "",
                status = currentStatus,
                errorCode = VoiceErrorCode.RECOGNITION_FAILED
            )
        }
        if (request.sampleRateHz != fbankExtractor.sampleRateHz) {
            return VoiceRecognitionResult(
                rawText = "",
                status = currentStatus,
                errorCode = VoiceErrorCode.RECOGNITION_FAILED,
                errorDetail = "Unsupported sample rate ${request.sampleRateHz} Hz " +
                    "(expected ${fbankExtractor.sampleRateHz} Hz)"
            )
        }
        return withContext(inferenceDispatcher) {
            recognizeOnWorker(request)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    override fun warmUpSession() {
        if (closed.get()) return
        warmUpCancelled.set(false)
        try {
            executor.execute {
                if (closed.get() || warmUpCancelled.get()) return@execute
                if (loadedSession != null) {
                    val delayMs = if (sessionUsedByRecognition) {
                        idleUnloadMs
                    } else {
                        minOf(idleUnloadMs, warmUpIdleUnloadMs)
                    }
                    if (!warmUpCancelled.get()) {
                        scheduleIdleUnloadLocked(delayMs)
                    }
                    return@execute
                }
                cancelIdleUnloadLocked()
                if (ensureSessionOnWorker() != null) {
                    sessionUsedByRecognition = false
                    if (warmUpCancelled.get()) {
                        closeLoadedSessionLocked()
                    } else {
                        scheduleIdleUnloadLocked(minOf(idleUnloadMs, warmUpIdleUnloadMs))
                    }
                }
            }
        } catch (_: Throwable) {
            // Executor already shut down or unavailable.
        }
    }

    @Suppress("TooGenericExceptionCaught")
    override fun cancelWarmUp() {
        warmUpCancelled.set(true)
        if (closed.get()) return
        try {
            executor.execute {
                if (!closed.get() && warmUpCancelled.get() && loadedSession != null && !sessionUsedByRecognition) {
                    closeLoadedSessionLocked()
                }
            }
        } catch (_: Throwable) {
            // Executor already shut down or unavailable.
        }
    }

    @Suppress("TooGenericExceptionCaught")
    override fun reloadModel(): VoiceRecognizerStatus {
        if (closed.get()) return currentStatus
        return try {
            executor.submit<VoiceRecognizerStatus> {
                closeLoadedSessionLocked()
                val info = VoiceModelInstaller.inspectModelDir(modelDirProvider())
                currentStatus = if (info.isInstalled) {
                    VoiceRecognizerStatus.READY
                } else {
                    VoiceRecognizerStatus.MODEL_NOT_INSTALLED
                }
                currentStatus
            }.get(reloadAwaitMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            // Leave currentStatus untouched while the queued reload drains behind active work.
            currentStatus
        } catch (_: RejectedExecutionException) {
            currentStatus
        } catch (_: Throwable) {
            currentStatus = VoiceRecognizerStatus.ERROR
            currentStatus
        }
    }

    /**
     * Non-blocking session unload safe for Android Main-thread IME lifecycle callbacks
     * (`onTrimMemory` / `onLowMemory`).
     */
    @Suppress("TooGenericExceptionCaught")
    override fun unloadSession() {
        if (closed.get()) return
        try {
            executor.execute {
                closeLoadedSessionLocked()
            }
        } catch (_: Throwable) {
            // Executor already shut down or unavailable.
        }
    }

    /**
     * Background-thread blocking unload awaiting completion of any in-flight ORT turn before
     * mutating or deleting model files on disk. Must NOT be invoked on the Android Main thread.
     */
    @Suppress("TooGenericExceptionCaught")
    public fun awaitSessionUnload(timeoutMs: Long = DEFAULT_UNLOAD_AWAIT_MS): Boolean {
        if (closed.get()) return true
        return try {
            executor.submit {
                closeLoadedSessionLocked()
            }.get(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Non-blocking shutdown safe for Android Main-thread `onDestroy()`. Enqueues native session
     * teardown before shutting down the single daemon worker so ORT closes cleanly off-thread.
     */
    @Suppress("TooGenericExceptionCaught")
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            executor.execute {
                closeLoadedSessionLocked()
            }
        } catch (_: Throwable) {
            // Best-effort native cleanup on shutdown.
        } finally {
            executor.shutdown()
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun recognizeOnWorker(request: VoiceRecognitionRequest): VoiceRecognitionResult {
        if (closed.get()) {
            return VoiceRecognitionResult(
                rawText = "",
                status = currentStatus,
                errorCode = VoiceErrorCode.RECOGNITION_FAILED
            )
        }
        cancelIdleUnloadLocked()
        val session = ensureSessionOnWorker()
            ?: return missingOrErrorResult()
        sessionUsedByRecognition = true

        return try {
            val text = runChunkedRecognition(session, request)
            currentStatus = VoiceRecognizerStatus.READY
            VoiceRecognitionResult(rawText = text, status = VoiceRecognizerStatus.READY)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Throwable) {
            VoiceRecognitionResult(
                rawText = "",
                status = VoiceRecognizerStatus.ERROR,
                errorCode = VoiceErrorCode.RECOGNITION_FAILED,
                errorDetail = err.message ?: err::class.simpleName
            )
        } finally {
            scheduleIdleUnloadLocked()
        }
    }

    private suspend fun runChunkedRecognition(
        session: VoiceInferenceSession,
        request: VoiceRecognitionRequest
    ): String {
        val metadata = session.metadata
        val maxChunkSamples = when (metadata.architecture) {
            VoiceModelArchitecture.SENSE_VOICE_CTC -> VoiceUtteranceChunker.SINGLE_PASS_MAX_SAMPLES
            // Paraformer's CIF token count U is dynamic and cannot be pre-sized via pinnedOutputs;
            // 15 s valley chunking keeps its transient [1, U, 8404] buffer small (~1-2.5 MiB).
            VoiceModelArchitecture.PARAFORMER -> VoiceUtteranceChunker.PARAFORMER_SINGLE_PASS_MAX_SAMPLES
        }
        val ranges = VoiceUtteranceChunker.splitRangesForInference(
            pcm16Samples = request.pcm16Samples,
            maxSinglePassSamples = maxChunkSamples
        )
        val chunkTexts = ArrayList<String>(ranges.size)
        for (range in ranges) {
            currentCoroutineContext().ensureActive()
            if (closed.get()) throw CancellationException("Voice recognizer closed")
            val fbank = fbankExtractor.extract(
                pcm16Samples = request.pcm16Samples,
                normalizeSamples = metadata.normalizeSamples,
                offset = range.first,
                length = range.last - range.first + 1
            )
            if (fbank.isEmpty) continue
            val lfr = LfrCmvnProcessor.applyLfr(
                fbank = fbank,
                windowSize = metadata.lfrWindowSize,
                windowShift = metadata.lfrWindowShift
            )
            if (lfr.isEmpty) continue
            if (metadata.hasCmvn) {
                LfrCmvnProcessor.applyCmvnInPlace(lfr, metadata.negMean, metadata.invStddev)
            }
            val decoded = session.inferChunk(lfr, request.languageHint)
            if (decoded.isNotEmpty()) {
                chunkTexts.add(decoded)
            }
        }
        return VoiceUtteranceChunker.joinChunkTranscripts(chunkTexts)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun ensureSessionOnWorker(): VoiceInferenceSession? {
        loadedSession?.let { return it }
        currentStatus = VoiceRecognizerStatus.INITIALIZING
        return try {
            VoiceModelWorkspaceManager.withLock {
                val info = VoiceModelInstaller.inspectModelDir(modelDirProvider())
                val modelFile = info.modelFile
                val tokensFile = info.tokensFile
                if (!info.isInstalled || modelFile == null || tokensFile == null) {
                    currentStatus = VoiceRecognizerStatus.MODEL_NOT_INSTALLED
                    return@withLock null
                }
                val opened = sessionOpener?.invoke(modelFile, tokensFile)
                    ?: openOrtSession(modelFile, tokensFile, intraOpThreads)
                loadedSession = opened
                currentStatus = VoiceRecognizerStatus.READY
                opened
            }
        } catch (_: Throwable) {
            closeLoadedSessionLocked()
            currentStatus = VoiceRecognizerStatus.ERROR
            null
        }
    }

    private fun missingOrErrorResult(): VoiceRecognitionResult {
        val errorCode = if (currentStatus == VoiceRecognizerStatus.MODEL_NOT_INSTALLED) {
            VoiceErrorCode.NO_MODEL
        } else {
            VoiceErrorCode.RECOGNITION_FAILED
        }
        return VoiceRecognitionResult(rawText = "", status = currentStatus, errorCode = errorCode)
    }

    private fun scheduleIdleUnloadLocked(delayMs: Long = idleUnloadMs) {
        cancelIdleUnloadLocked()
        if (closed.get() || loadedSession == null || delayMs <= 0L) return
        idleUnloadFuture = executor.schedule(
            { closeLoadedSessionLocked() },
            delayMs,
            TimeUnit.MILLISECONDS
        )
    }

    private fun cancelIdleUnloadLocked() {
        idleUnloadFuture?.cancel(false)
        idleUnloadFuture = null
    }

    @Suppress("TooGenericExceptionCaught")
    private fun closeLoadedSessionLocked() {
        cancelIdleUnloadLocked()
        sessionUsedByRecognition = false
        val session = loadedSession
        loadedSession = null
        if (session != null) {
            try {
                session.close()
            } catch (_: Throwable) {
                // Ignore native teardown failures.
            }
        }
    }

    public companion object {
        public const val DEFAULT_UNLOAD_AWAIT_MS: Long = 15_000L

        /**
         * Validates that [modelFile] and [tokensFile] load cleanly in ONNX Runtime, expose valid
         * SenseVoice-Small or Paraformer-zh tensor contracts, and pass a `[1, 10, 560]` smoke
         * probe matching `tokens.txt`.
         */
        public fun validateModelFiles(modelFile: File, tokensFile: File): VoiceModelValidationResult =
            VoiceOnnxContractValidator.validateModelFiles(modelFile, tokensFile)
    }
}

@Suppress("TooGenericExceptionCaught")
private fun openOrtSession(modelFile: File, tokensFile: File, intraOpThreads: Int): VoiceInferenceSession {
    val tokens = VoiceTokens.fromFile(tokensFile)
    val env = OrtEnvironment.getEnvironment()
    val session = OrtSession.SessionOptions().use { opts ->
        opts.setIntraOpNumThreads(intraOpThreads.coerceAtLeast(1))
        opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
        env.createSession(modelFile.absolutePath, opts)
    }
    return try {
        val metadata = VoiceOnnxMetadata.parse(session.metadata.customMetadata, session.inputNames, tokens)
            ?: throw IllegalStateException("Unsupported ONNX voice model metadata")
        val contractError = VoiceOnnxContractValidator.inspectSessionContract(session, metadata, tokens)
        if (contractError != null) {
            throw IllegalStateException(contractError)
        }
        OrtVoiceInferenceSession(session = session, metadata = metadata, tokens = tokens)
    } catch (err: Throwable) {
        runCatching { session.close() }
        throw err
    }
}

private class OrtVoiceInferenceSession(
    private val session: OrtSession,
    override val metadata: VoiceOnnxMetadata,
    override val tokens: VoiceTokens
) : VoiceInferenceSession {

    override fun inferChunk(lfrFeatures: LfrFeatures, languageHint: VoiceLanguageHint): String =
        when (metadata.architecture) {
            VoiceModelArchitecture.SENSE_VOICE_CTC -> inferSenseVoice(lfrFeatures, languageHint)
            VoiceModelArchitecture.PARAFORMER -> inferParaformer(lfrFeatures)
        }

    override fun close() {
        session.close()
    }

    private fun inferSenseVoice(lfr: LfrFeatures, languageHint: VoiceLanguageHint): String {
        val env = OrtEnvironment.getEnvironment()
        val langId = when (languageHint) {
            VoiceLanguageHint.AUTO -> metadata.langAutoId
            VoiceLanguageHint.CHINESE -> metadata.langZhId
            VoiceLanguageHint.ENGLISH -> metadata.langEnId
        }
        val outSteps = lfr.frameCount + VoiceOfflineEngineMetadata.SENSE_VOICE_PREFIX_FRAMES
        val vocabSize = metadata.vocabSize
        val directLogits = VoiceOnnxContractValidator.allocateDirectFloatBuffer(
            outSteps.toLong() * vocabSize.toLong()
        ) ?: return ""
        val logitsName = VoiceOnnxContractValidator.resolveLogitsOutputName(session.outputNames)
        val xShape = longArrayOf(1L, lfr.frameCount.toLong(), lfr.featureDim.toLong())
        val scalarShape = longArrayOf(1L)
        val outShape = longArrayOf(1L, outSteps.toLong(), vocabSize.toLong())
        val tensors = ArrayList<OnnxTensor>(5)
        return try {
            val xTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(lfr.data), xShape).also(tensors::add)
            val lenTensor = OnnxTensor.createTensor(env, IntBuffer.wrap(intArrayOf(lfr.frameCount)), scalarShape)
                .also(tensors::add)
            val langTensor = OnnxTensor.createTensor(env, IntBuffer.wrap(intArrayOf(langId)), scalarShape)
                .also(tensors::add)
            val itnTensor = OnnxTensor.createTensor(env, IntBuffer.wrap(intArrayOf(metadata.withItnId)), scalarShape)
                .also(tensors::add)
            // Pin SenseVoice's deterministic [1, T+4, V] logits into an off-heap direct ByteBuffer so
            // ORT writes in-place and decoding avoids OnnxTensor.getFloatBuffer()'s ~50 MiB heap copy.
            val pinnedLogits = OnnxTensor.createTensor(env, directLogits, outShape).also(tensors::add)
            val inputs = linkedMapOf(
                "x" to xTensor,
                "x_length" to lenTensor,
                "language" to langTensor,
                "text_norm" to itnTensor
            )
            session.run(inputs, Collections.singletonMap(logitsName, pinnedLogits)).use { result ->
                val outTensor = (result.get(logitsName).orElse(result.get(0))) as? OnnxTensor
                    ?: return ""
                val shape = outTensor.info.shape
                if (outTensor.info.type != OnnxJavaType.FLOAT ||
                    shape.size != 3 ||
                    shape[0] != 1L ||
                    shape[1] != outSteps.toLong() ||
                    shape[2] != vocabSize.toLong()
                ) {
                    return ""
                }
                directLogits.rewind()
                VoiceTokenDecoder.decodeSenseVoiceCtc(
                    logitsBuffer = directLogits,
                    timeSteps = outSteps,
                    vocabSize = vocabSize,
                    tokens = tokens,
                    blankId = metadata.blankId
                )
            }
        } finally {
            tensors.forEach { tensor -> runCatching { tensor.close() } }
        }
    }

    private fun inferParaformer(lfr: LfrFeatures): String {
        val env = OrtEnvironment.getEnvironment()
        val shape = longArrayOf(1L, lfr.frameCount.toLong(), lfr.featureDim.toLong())
        val scalarShape = longArrayOf(1L)
        val tensors = ArrayList<OnnxTensor>(2)
        return try {
            val speechTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(lfr.data), shape).also(tensors::add)
            val lenTensor = OnnxTensor.createTensor(env, IntBuffer.wrap(intArrayOf(lfr.frameCount)), scalarShape)
                .also(tensors::add)
            val inputs = linkedMapOf(
                "speech" to speechTensor,
                "speech_lengths" to lenTensor
            )
            session.run(inputs).use { result ->
                val logitsTensor = (result.get("logits").orElse(result.get(0))) as? OnnxTensor
                    ?: return ""
                val tokenNumOpt = result.get("token_num")
                val tokenNumTensor = (if (tokenNumOpt.isPresent) tokenNumOpt.get() else result.get(1))
                    as? OnnxTensor
                    ?: return ""
                decodeParaformerOutputs(logitsTensor, tokenNumTensor)
            }
        } catch (_: OrtException) {
            // Paraformer CIF can throw OrtException on pure silence (0 predicted tokens).
            ""
        } finally {
            tensors.forEach { tensor -> runCatching { tensor.close() } }
        }
    }

    private fun decodeParaformerOutputs(logitsTensor: OnnxTensor, tokenNumTensor: OnnxTensor): String {
        val shape = logitsTensor.info.shape
        if (logitsTensor.info.type != OnnxJavaType.FLOAT || shape.size != 3 || shape[0] != 1L) return ""
        val timeStepsLong = shape[1]
        val vocabSizeLong = shape[2]
        val tokenNum = readScalarInt(tokenNumTensor)
        if (timeStepsLong !in 1L..Int.MAX_VALUE.toLong() ||
            vocabSizeLong !in 1L..Int.MAX_VALUE.toLong() ||
            tokenNum <= 0
        ) {
            return ""
        }
        // Paraformer's CIF token count U is dynamic and unknown before session.run(), so pinnedOutputs
        // cannot pre-size logits; 15 s valley chunking in runChunkedRecognition caps this buffer to ~1-2.5 MiB.
        val fb = logitsTensor.floatBuffer.duplicate()
        fb.rewind()
        return VoiceTokenDecoder.decodeParaformerNat(
            logitsBuffer = fb,
            timeSteps = timeStepsLong.toInt(),
            vocabSize = vocabSizeLong.toInt(),
            tokenNum = tokenNum,
            tokens = tokens,
            eosId = metadata.eosId
        )
    }
}

private fun readScalarInt(tensor: OnnxTensor): Int = when (tensor.info.type) {
    OnnxJavaType.INT32 -> {
        val ib = tensor.intBuffer.duplicate()
        ib.rewind()
        if (ib.hasRemaining()) ib.get() else 0
    }
    OnnxJavaType.INT64 -> {
        val lb = tensor.longBuffer.duplicate()
        lb.rewind()
        if (lb.hasRemaining()) lb.get().toInt() else 0
    }
    else -> 0
}
