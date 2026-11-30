// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.voice

import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.voice.VoiceErrorCode
import dev.duoime.core.voice.VoiceRecognizer
import dev.duoime.core.voice.VoiceRecognizerStatus
import dev.duoime.core.voice.VoiceTranscriptPostProcessor
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Thread-safe bounded PCM16 audio snapshot captured mid-turn for offline in-panel live preview.
 */
internal data class VoiceLiveAudioSnapshot(
    val pcm16: ShortArray,
    val totalSamplesCaptured: Int,
    val truncatedHead: Boolean
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VoiceLiveAudioSnapshot) return false
        return pcm16.contentEquals(other.pcm16) &&
            totalSamplesCaptured == other.totalSamplesCaptured &&
            truncatedHead == other.truncatedHead
    }

    override fun hashCode(): Int {
        var result = pcm16.contentHashCode()
        result = 31 * result + totalSamplesCaptured
        result = 31 * result + truncatedHead.hashCode()
        return result
    }
}

/**
 * Tuning thresholds governing offline rolling preview cadence, speech gating, and tail window size.
 */
internal data class VoiceLivePreviewConfig(
    val minFirstElapsedMs: Long = 500L,
    val normalIntervalMs: Long = 350L,
    val einkIntervalMs: Long = 1_200L,
    val minNewSpeechMs: Long = 150L,
    val pauseCatchUpSilenceMs: Long = 200L,
    val maxWindowSamples: Int = 10 * VoiceAudioMetrics.SAMPLE_RATE_HZ
)

/**
 * Pure-JVM cadence controller deciding when to launch the next single-flight offline rolling
 * preview inference pass during active recording.
 */
internal class VoiceLivePreviewScheduler(
    val config: VoiceLivePreviewConfig = VoiceLivePreviewConfig()
) {
    private var lastSubmittedSpeechMs: Long = 0L
    private var lastCompletedAtMs: Long = Long.MIN_VALUE
    private var disabledForTurn: Boolean = false
    private var inFlightTurnId: Long? = null

    fun reset() {
        lastSubmittedSpeechMs = 0L
        lastCompletedAtMs = Long.MIN_VALUE
        disabledForTurn = false
        inFlightTurnId = null
    }

    fun disableForTurn() {
        disabledForTurn = true
    }

    fun shouldLaunchPreview(progress: VoiceCaptureProgress, nowMs: Long, isEink: Boolean): Boolean {
        if (disabledForTurn || inFlightTurnId != null) return false
        if (!progress.speechDetected || progress.elapsedMs < config.minFirstElapsedMs) return false
        val minIntervalMs = if (isEink) config.einkIntervalMs else config.normalIntervalMs
        if (lastCompletedAtMs != Long.MIN_VALUE && (nowMs - lastCompletedAtMs) < minIntervalMs) {
            return false
        }
        val newSpeechMs = (progress.activeSpeechMs - lastSubmittedSpeechMs).coerceAtLeast(0L)
        return newSpeechMs >= config.minNewSpeechMs ||
            (newSpeechMs > 0L && progress.trailingSilenceMs >= config.pauseCatchUpSilenceMs)
    }

    fun markStarted(turnId: Long, activeSpeechMs: Long) {
        inFlightTurnId = turnId
        lastSubmittedSpeechMs = activeSpeechMs
    }

    fun markFinished(turnId: Long, nowMs: Long) {
        if (inFlightTurnId != turnId) return
        inFlightTurnId = null
        lastCompletedAtMs = nowMs
    }
}

internal fun formatLivePreviewDisplay(displayText: String, truncatedHead: Boolean): String {
    if (displayText.isBlank()) return ""
    return if (truncatedHead) "… $displayText" else displayText
}

/**
 * Host environment callbacks consumed by [VoiceLivePreviewCoordinator] during active recording.
 */
internal interface VoiceLivePreviewEnv {
    val scope: CoroutineScope
    val mainDispatcher: CoroutineDispatcher
    val computeDispatcher: CoroutineDispatcher

    fun monotonicClockMs(): Long

    fun s2tTransform(text: String): String

    fun isLivePreviewAllowed(turn: VoiceTurnSpec): Boolean

    fun isSessionStillRecording(turnId: Long, startSession: Long): Boolean

    fun isEinkTheme(): Boolean

    fun currentVariant(): ChineseVariant

    fun offlineRecognizer(): VoiceRecognizer

    fun onInterimText(turnId: Long, formattedText: String)
}

/**
 * Owns single-flight coroutine scheduling and execution of offline rolling live preview passes
 * while an audio capture turn is active.
 */
internal class VoiceLivePreviewCoordinator(
    private val env: VoiceLivePreviewEnv,
    private val scheduler: VoiceLivePreviewScheduler = VoiceLivePreviewScheduler()
) {
    private var job: Job? = null

    fun cancel() {
        job?.cancel()
        job = null
    }

    fun reset() {
        cancel()
        scheduler.reset()
    }

    fun warmUpIfEnabled(turn: VoiceTurnSpec) {
        if (env.isLivePreviewAllowed(turn)) {
            env.offlineRecognizer().warmUpSession()
        }
    }

    fun onRecordingProgress(turn: VoiceTurnSpec, captureHandle: VoiceCaptureHandle, progress: VoiceCaptureProgress) {
        if (!env.isLivePreviewAllowed(turn)) return
        if (!scheduler.shouldLaunchPreview(progress, env.monotonicClockMs(), env.isEinkTheme())) return
        scheduler.markStarted(turn.turnId, progress.activeSpeechMs)
        job = env.scope.launch(env.mainDispatcher) {
            runPass(turn, captureHandle)
        }
    }

    private suspend fun runPass(turn: VoiceTurnSpec, captureHandle: VoiceCaptureHandle) {
        val snapshot = captureHandle.readAudioSnapshot(scheduler.config.maxWindowSamples)
        if (snapshot == null ||
            VoiceAudioMetrics.samplesToDurationMs(snapshot.pcm16.size) < VoiceImeSessionHelper.MIN_UTTERANCE_MS
        ) {
            snapshot?.pcm16?.fill(0)
            scheduler.markFinished(turn.turnId, env.monotonicClockMs())
            return
        }
        try {
            val recognition = executeVoiceRecognition(
                env.offlineRecognizer(),
                snapshot.pcm16,
                turn.languageHint,
                env.currentVariant(),
                env.computeDispatcher
            )
            if (!env.isSessionStillRecording(turn.turnId, turn.startSession)) return
            if (!recognition.isSuccess) {
                if (recognition.errorCode == VoiceErrorCode.NO_MODEL ||
                    recognition.status == VoiceRecognizerStatus.MODEL_NOT_INSTALLED
                ) {
                    scheduler.disableForTurn()
                }
                return
            }
            val (canonical, displayRaw) = VoiceTranscriptPostProcessor.processRawTranscript(
                recognition.rawText,
                env.currentVariant(),
                env::s2tTransform
            )
            if (canonical.isEmpty() || displayRaw.isEmpty()) return
            env.onInterimText(turn.turnId, formatLivePreviewDisplay(displayRaw, snapshot.truncatedHead))
        } finally {
            snapshot.pcm16.fill(0)
            scheduler.markFinished(turn.turnId, env.monotonicClockMs())
        }
    }
}
