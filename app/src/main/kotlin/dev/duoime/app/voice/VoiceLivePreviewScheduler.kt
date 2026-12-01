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

internal typealias VoiceLiveAudioSnapshot = dev.duoime.runtime.voice.VoiceLiveAudioSnapshot
internal typealias VoiceLivePreviewConfig = dev.duoime.runtime.voice.VoiceLivePreviewConfig
internal typealias VoiceLivePreviewScheduler = dev.duoime.runtime.voice.VoiceLivePreviewScheduler

internal fun formatLivePreviewDisplay(displayText: String, truncatedHead: Boolean): String =
    dev.duoime.runtime.voice.formatLivePreviewDisplay(displayText, truncatedHead)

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
