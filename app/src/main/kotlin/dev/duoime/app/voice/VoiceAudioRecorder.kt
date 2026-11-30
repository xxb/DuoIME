// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.log10
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Pure-JVM audio RMS dBFS and normalized meter utilities for 16 kHz mono PCM16 voice capture.
 */
internal object VoiceAudioMetrics {
    const val SAMPLE_RATE_HZ: Int = 16_000
    const val CHUNK_DURATION_MS: Long = 50L
    const val CHUNK_SAMPLES: Int = 800 // 50 ms at 16 kHz
    const val MAX_DURATION_MS: Long = 60_000L
    const val WARNING_DURATION_MS: Long = 50_000L
    const val MAX_SAMPLES: Int = 960_000 // 60 s * 16_000 Hz = 1.92 MiB
    const val SILENCE_THRESHOLD_DBFS: Float = -42f
    const val SILENCE_AUTO_STOP_MS: Long = 2_500L
    const val MIN_SPEECH_BEFORE_AUTO_STOP_MS: Long = 150L
    const val LIVE_PREVIEW_SPEECH_THRESHOLD_DBFS: Float = -50f
    const val LIVE_PREVIEW_MIN_SPEECH_MS: Long = 100L
    private const val MIN_DBFS: Float = -60f
    private const val METER_FLOOR_DBFS: Float = -54f
    private const val METER_CEIL_DBFS: Float = -6f
    private const val PCM16_FULL_SCALE: Double = 32768.0

    fun computeRmsDbfs(samples: ShortArray, offset: Int = 0, length: Int = samples.size - offset): Float {
        if (length <= 0 || offset < 0 || offset + length > samples.size) return MIN_DBFS
        var sumSquares = 0.0
        for (i in offset until (offset + length)) {
            val v = samples[i].toDouble()
            sumSquares += v * v
        }
        val rms = sqrt(sumSquares / length.toDouble())
        if (rms <= 1e-6) return MIN_DBFS
        val db = 20.0 * log10(rms / PCM16_FULL_SCALE)
        return db.toFloat().coerceIn(MIN_DBFS, 0f)
    }

    fun dbfsToNormalizedLevel(dbfs: Float): Float {
        if (!dbfs.isFinite()) return 0f
        return ((dbfs - METER_FLOOR_DBFS) / (METER_CEIL_DBFS - METER_FLOOR_DBFS)).coerceIn(0f, 1f)
    }

    fun samplesToDurationMs(sampleCount: Int, sampleRateHz: Int = SAMPLE_RATE_HZ): Long {
        if (sampleCount <= 0 || sampleRateHz <= 0) return 0L
        return (sampleCount.toLong() * 1_000L) / sampleRateHz.toLong()
    }
}

/**
 * Pure-JVM trailing-silence detector for optional 2.5s auto-stop in tap-to-toggle mode.
 *
 * Waits until speech (`>= silenceThresholdDbfs` for `>= minSpeechMs`) has been observed, then
 * triggers auto-stop after [silenceTimeoutMs] of continuous trailing silence — strictly disabled
 * when [autoStopEnabled] is `false` or while push-to-talk is held.
 */
internal class VoiceSilenceDetector(
    private val silenceThresholdDbfs: Float = VoiceAudioMetrics.SILENCE_THRESHOLD_DBFS,
    private val silenceTimeoutMs: Long = VoiceAudioMetrics.SILENCE_AUTO_STOP_MS,
    private val minSpeechMs: Long = VoiceAudioMetrics.MIN_SPEECH_BEFORE_AUTO_STOP_MS
) {
    private var consecutiveSpeechMs: Long = 0L
    private var speechDetected: Boolean = false
    private var trailingSilenceMs: Long = 0L

    val hasDetectedSpeech: Boolean
        get() = speechDetected

    fun onFrame(dbfs: Float, frameDurationMs: Long, autoStopEnabled: Boolean, isPushToTalk: Boolean): Boolean {
        if (frameDurationMs <= 0L) return false
        if (dbfs >= silenceThresholdDbfs) {
            consecutiveSpeechMs += frameDurationMs
            if (consecutiveSpeechMs >= minSpeechMs) {
                speechDetected = true
            }
            trailingSilenceMs = 0L
            return false
        }
        consecutiveSpeechMs = 0L
        if (!speechDetected || !autoStopEnabled || isPushToTalk) {
            trailingSilenceMs = 0L
            return false
        }
        trailingSilenceMs += frameDurationMs
        return trailingSilenceMs >= silenceTimeoutMs
    }

    fun reset() {
        consecutiveSpeechMs = 0L
        speechDetected = false
        trailingSilenceMs = 0L
    }
}

/**
 * Pure-JVM speech activity tracker decoupled from [VoiceSilenceDetector] so soft-spoken or
 * normal-gain voices still trigger offline rolling preview updates reliably without triggering
 * premature silence auto-stop.
 */
internal class VoiceLiveActivityTracker(
    private val speechThresholdDbfs: Float = VoiceAudioMetrics.LIVE_PREVIEW_SPEECH_THRESHOLD_DBFS,
    private val minSpeechMs: Long = VoiceAudioMetrics.LIVE_PREVIEW_MIN_SPEECH_MS
) {
    private var consecutiveSpeechMs: Long = 0L

    var hasDetectedSpeech: Boolean = false
        private set

    var totalSpeechMs: Long = 0L
        private set

    var silenceSinceSpeechMs: Long = 0L
        private set

    fun onFrame(dbfs: Float, frameDurationMs: Long) {
        if (frameDurationMs <= 0L) return
        if (dbfs >= speechThresholdDbfs) {
            totalSpeechMs += frameDurationMs
            silenceSinceSpeechMs = 0L
            consecutiveSpeechMs += frameDurationMs
            if (consecutiveSpeechMs >= minSpeechMs) {
                hasDetectedSpeech = true
            }
        } else {
            consecutiveSpeechMs = 0L
            silenceSinceSpeechMs = if (hasDetectedSpeech) silenceSinceSpeechMs + frameDurationMs else 0L
        }
    }

    fun reset() {
        consecutiveSpeechMs = 0L
        hasDetectedSpeech = false
        totalSpeechMs = 0L
        silenceSinceSpeechMs = 0L
    }
}

internal enum class VoiceStopReason {
    USER_STOPPED,
    SILENCE_TIMEOUT,
    MAX_DURATION_REACHED
}

internal data class VoiceCaptureProgress(
    val elapsedMs: Long,
    val dbfs: Float,
    val normalizedLevel: Float,
    val speechDetected: Boolean = false,
    val activeSpeechMs: Long = 0L,
    val trailingSilenceMs: Long = 0L
)

internal sealed interface VoiceCaptureResult {
    data class Completed(
        val pcm16: ShortArray,
        val durationMs: Long,
        val stopReason: VoiceStopReason
    ) : VoiceCaptureResult {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Completed) return false
            return pcm16.contentEquals(other.pcm16) &&
                durationMs == other.durationMs &&
                stopReason == other.stopReason
        }

        override fun hashCode(): Int {
            var result = pcm16.contentHashCode()
            result = 31 * result + durationMs.hashCode()
            result = 31 * result + stopReason.hashCode()
            return result
        }
    }

    data object Cancelled : VoiceCaptureResult

    data object Unavailable : VoiceCaptureResult
}

/**
 * Per-turn stop/cancel control handle created synchronously on the Main thread before dispatching
 * [VoiceAudioCapture.record] onto `Dispatchers.IO`.
 *
 * Prevents lost quick-stop / short-PTT releases before `Dispatchers.IO` starts, prevents flag
 * bleed across consecutive turns (`Redo`), and unblocks a blocking [AudioRecord.read] immediately
 * via `AudioRecord.stop()`.
 */
internal class VoiceCaptureHandle {
    private val stopRequested = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)
    private val recordLock = Any()
    private val snapshotLock = Any()
    private var activeRecord: AudioRecord? = null
    private var snapshotReader: ((Int) -> VoiceLiveAudioSnapshot?)? = null

    val isStopRequested: Boolean
        get() = stopRequested.get()

    val isCancelRequested: Boolean
        get() = cancelRequested.get()

    fun attachSnapshotReader(reader: (Int) -> VoiceLiveAudioSnapshot?) {
        synchronized(snapshotLock) { snapshotReader = reader }
    }

    fun detachSnapshotReader() {
        synchronized(snapshotLock) { snapshotReader = null }
    }

    fun readAudioSnapshot(maxSamples: Int): VoiceLiveAudioSnapshot? {
        if (cancelRequested.get() || stopRequested.get()) return null
        val reader = synchronized(snapshotLock) { snapshotReader } ?: return null
        return reader(maxSamples)
    }

    fun attach(record: AudioRecord) {
        synchronized(recordLock) { activeRecord = record }
        if (stopRequested.get() || cancelRequested.get()) {
            runCatching { record.stop() }
        }
    }

    fun detach(record: AudioRecord) {
        synchronized(recordLock) {
            if (activeRecord === record) activeRecord = null
        }
    }

    fun requestStop() {
        stopRequested.set(true)
        val record = synchronized(recordLock) { activeRecord }
        if (record != null) runCatching { record.stop() }
    }

    fun requestCancel() {
        cancelRequested.set(true)
        stopRequested.set(true)
        val record = synchronized(recordLock) { activeRecord }
        if (record != null) runCatching { record.stop() }
    }
}

/**
 * Pure-JVM testable audio capture boundary implemented in production by [AndroidVoiceAudioRecorder].
 */
internal interface VoiceAudioCapture {
    suspend fun record(
        handle: VoiceCaptureHandle,
        autoStopOnSilence: () -> Boolean,
        isPushToTalk: () -> Boolean,
        onProgress: (VoiceCaptureProgress) -> Unit
    ): VoiceCaptureResult
}

/**
 * Zero-disk in-memory 16 kHz mono PCM16 [AudioRecord] capture bounded to 60 seconds (`1.92 MiB`).
 *
 * - Serializes capture turns with a [Mutex] so two [AudioRecord] sessions can never overlap.
 * - Prefers [MediaRecorder.AudioSource.VOICE_RECOGNITION] and falls back to [MediaRecorder.AudioSource.MIC].
 * - Emits 50 ms RMS dBFS levels and enforces optional 2.5s trailing-silence auto-stop.
 * - Always stops/releases `AudioRecord` and zeroes (`fill(0)`) internal PCM buffers on completion,
 *   cancellation, or error.
 */
internal class AndroidVoiceAudioRecorder(
    context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : VoiceAudioCapture {
    private val appContext: Context = context.applicationContext
    private val recordMutex = Mutex()

    @Suppress("TooGenericExceptionCaught")
    override suspend fun record(
        handle: VoiceCaptureHandle,
        autoStopOnSilence: () -> Boolean,
        isPushToTalk: () -> Boolean,
        onProgress: (VoiceCaptureProgress) -> Unit
    ): VoiceCaptureResult = recordMutex.withLock {
        if (handle.isCancelRequested) return@withLock VoiceCaptureResult.Cancelled
        if (handle.isStopRequested) {
            return@withLock VoiceCaptureResult.Completed(ShortArray(0), 0L, VoiceStopReason.USER_STOPPED)
        }
        withContext(ioDispatcher) {
            runLockedCapture(handle, autoStopOnSilence, isPushToTalk, onProgress)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun kotlinx.coroutines.CoroutineScope.runLockedCapture(
        handle: VoiceCaptureHandle,
        autoStopOnSilence: () -> Boolean,
        isPushToTalk: () -> Boolean,
        onProgress: (VoiceCaptureProgress) -> Unit
    ): VoiceCaptureResult {
        if (handle.isCancelRequested) return VoiceCaptureResult.Cancelled
        if (handle.isStopRequested) return VoiceCaptureResult.Completed(ShortArray(0), 0L, VoiceStopReason.USER_STOPPED)
        if (!hasRecordAudioPermission()) return VoiceCaptureResult.Unavailable

        val audioRecord = createAudioRecord() ?: return VoiceCaptureResult.Unavailable
        val pcmBuffer = ShortArray(VoiceAudioMetrics.MAX_SAMPLES)
        val chunk = ShortArray(VoiceAudioMetrics.CHUNK_SAMPLES)
        val bufferLock = Any()
        var publishedSamples = 0
        var bufferLive = true
        val cancelHook = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) handle.requestCancel()
        }
        return try {
            audioRecord.startRecording()
            if (audioRecord.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                VoiceCaptureResult.Unavailable
            } else {
                handle.attach(audioRecord)
                handle.attachSnapshotReader { maxSamples ->
                    synchronized(bufferLock) {
                        if (!bufferLive || publishedSamples <= 0) return@attachSnapshotReader null
                        val count = minOf(publishedSamples, maxSamples.coerceAtLeast(1))
                        val start = publishedSamples - count
                        VoiceLiveAudioSnapshot(
                            pcm16 = pcmBuffer.copyOfRange(start, publishedSamples),
                            totalSamplesCaptured = publishedSamples,
                            truncatedHead = start > 0
                        )
                    }
                }
                readCaptureLoop(
                    audioRecord = audioRecord,
                    handle = handle,
                    pcmBuffer = pcmBuffer,
                    chunk = chunk,
                    isCoroutineActive = { isActive },
                    autoStopOnSilence = autoStopOnSilence,
                    isPushToTalk = isPushToTalk,
                    onSamplesPublished = { total -> synchronized(bufferLock) { publishedSamples = total } },
                    onProgress = onProgress
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            if (handle.isCancelRequested) VoiceCaptureResult.Cancelled else VoiceCaptureResult.Unavailable
        } finally {
            cancelHook?.dispose()
            handle.detachSnapshotReader()
            handle.detach(audioRecord)
            releaseAudioRecordSafely(audioRecord)
            synchronized(bufferLock) {
                bufferLive = false
                pcmBuffer.fill(0)
            }
            chunk.fill(0)
        }
    }

    @Suppress("LongParameterList")
    private fun readCaptureLoop(
        audioRecord: AudioRecord,
        handle: VoiceCaptureHandle,
        pcmBuffer: ShortArray,
        chunk: ShortArray,
        isCoroutineActive: () -> Boolean,
        autoStopOnSilence: () -> Boolean,
        isPushToTalk: () -> Boolean,
        onSamplesPublished: (Int) -> Unit,
        onProgress: (VoiceCaptureProgress) -> Unit
    ): VoiceCaptureResult {
        val silenceDetector = VoiceSilenceDetector()
        val liveActivity = VoiceLiveActivityTracker()
        var totalSamples = 0
        var stopReason = VoiceStopReason.USER_STOPPED

        while (shouldContinueCapture(isCoroutineActive, handle, totalSamples, pcmBuffer.size)) {
            val read = audioRecord.read(chunk, 0, minOf(chunk.size, pcmBuffer.size - totalSamples))
            if (handle.isCancelRequested || !isCoroutineActive()) return VoiceCaptureResult.Cancelled
            if (read <= 0) {
                if (handle.isStopRequested) break
                if (read < 0) return VoiceCaptureResult.Unavailable
                continue
            }

            chunk.copyInto(pcmBuffer, destinationOffset = totalSamples, startIndex = 0, endIndex = read)
            totalSamples += read
            onSamplesPublished(totalSamples)
            val dbfs = VoiceAudioMetrics.computeRmsDbfs(chunk, 0, read)
            val frameMs = VoiceAudioMetrics.samplesToDurationMs(read)
            liveActivity.onFrame(dbfs, frameMs)
            val shouldAutoStop = silenceDetector.onFrame(dbfs, frameMs, autoStopOnSilence(), isPushToTalk())
            onProgress(
                VoiceCaptureProgress(
                    elapsedMs = VoiceAudioMetrics.samplesToDurationMs(totalSamples),
                    dbfs = dbfs,
                    normalizedLevel = VoiceAudioMetrics.dbfsToNormalizedLevel(dbfs),
                    speechDetected = liveActivity.hasDetectedSpeech,
                    activeSpeechMs = liveActivity.totalSpeechMs,
                    trailingSilenceMs = liveActivity.silenceSinceSpeechMs
                )
            )
            if (totalSamples >= pcmBuffer.size) {
                stopReason = VoiceStopReason.MAX_DURATION_REACHED
                break
            }
            if (shouldAutoStop) {
                stopReason = VoiceStopReason.SILENCE_TIMEOUT
                break
            }
        }
        return buildCaptureResult(handle, isCoroutineActive, pcmBuffer, totalSamples, stopReason)
    }

    private fun shouldContinueCapture(
        isCoroutineActive: () -> Boolean,
        handle: VoiceCaptureHandle,
        totalSamples: Int,
        maxSamples: Int
    ): Boolean =
        isCoroutineActive() && !handle.isStopRequested && !handle.isCancelRequested && totalSamples < maxSamples

    private fun buildCaptureResult(
        handle: VoiceCaptureHandle,
        isCoroutineActive: () -> Boolean,
        pcmBuffer: ShortArray,
        totalSamples: Int,
        stopReason: VoiceStopReason
    ): VoiceCaptureResult = if (handle.isCancelRequested || !isCoroutineActive()) {
        VoiceCaptureResult.Cancelled
    } else {
        VoiceCaptureResult.Completed(
            pcm16 = pcmBuffer.copyOf(totalSamples),
            durationMs = VoiceAudioMetrics.samplesToDurationMs(totalSamples),
            stopReason = stopReason
        )
    }

    private fun releaseAudioRecordSafely(audioRecord: AudioRecord) {
        runCatching {
            if (audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                audioRecord.stop()
            }
        }
        runCatching { audioRecord.release() }
    }

    private fun hasRecordAudioPermission(): Boolean = ContextCompat.checkSelfPermission(
        appContext,
        Manifest.permission.RECORD_AUDIO
    ) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(): AudioRecord? {
        val minBufBytes = AudioRecord.getMinBufferSize(
            VoiceAudioMetrics.SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBufBytes <= 0) return null
        val targetBufBytes = maxOf(minBufBytes * 2, VoiceAudioMetrics.CHUNK_SAMPLES * 2 * 4)

        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        for (source in sources) {
            val candidate = runCatching {
                AudioRecord(
                    source,
                    VoiceAudioMetrics.SAMPLE_RATE_HZ,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    targetBufBytes
                )
            }.getOrNull()
            if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) {
                return candidate
            }
            runCatching { candidate?.release() }
        }
        return null
    }
}
