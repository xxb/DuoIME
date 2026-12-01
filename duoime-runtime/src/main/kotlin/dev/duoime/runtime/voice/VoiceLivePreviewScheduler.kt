// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.voice

/**
 * Thread-safe bounded PCM16 audio snapshot captured mid-turn for offline in-panel live preview.
 */
public data class VoiceLiveAudioSnapshot(
    public val pcm16: ShortArray,
    public val totalSamplesCaptured: Int,
    public val truncatedHead: Boolean
) {
    public override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VoiceLiveAudioSnapshot) return false
        return pcm16.contentEquals(other.pcm16) &&
            totalSamplesCaptured == other.totalSamplesCaptured &&
            truncatedHead == other.truncatedHead
    }

    public override fun hashCode(): Int {
        var result = pcm16.contentHashCode()
        result = 31 * result + totalSamplesCaptured
        result = 31 * result + truncatedHead.hashCode()
        return result
    }
}

/**
 * Tuning thresholds governing offline rolling preview cadence, speech gating, and tail window size.
 */
public data class VoiceLivePreviewConfig(
    public val minFirstElapsedMs: Long = 500L,
    public val normalIntervalMs: Long = 350L,
    public val einkIntervalMs: Long = 1_200L,
    public val minNewSpeechMs: Long = 150L,
    public val pauseCatchUpSilenceMs: Long = 200L,
    public val maxWindowSamples: Int = 10 * VoiceAudioMetrics.SAMPLE_RATE_HZ
)

/**
 * Pure-JVM cadence controller deciding when to launch the next single-flight offline rolling
 * preview inference pass during active recording.
 */
public class VoiceLivePreviewScheduler(
    public val config: VoiceLivePreviewConfig = VoiceLivePreviewConfig()
) {
    private var lastSubmittedSpeechMs: Long = 0L
    private var lastCompletedAtMs: Long = Long.MIN_VALUE
    private var disabledForTurn: Boolean = false
    private var inFlightTurnId: Long? = null

    public fun reset() {
        lastSubmittedSpeechMs = 0L
        lastCompletedAtMs = Long.MIN_VALUE
        disabledForTurn = false
        inFlightTurnId = null
    }

    public fun disableForTurn() {
        disabledForTurn = true
    }

    public fun shouldLaunchPreview(progress: VoiceCaptureProgress, nowMs: Long, isEink: Boolean): Boolean {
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

    public fun markStarted(turnId: Long, activeSpeechMs: Long) {
        inFlightTurnId = turnId
        lastSubmittedSpeechMs = activeSpeechMs
    }

    public fun markFinished(turnId: Long, nowMs: Long) {
        if (inFlightTurnId != turnId) return
        inFlightTurnId = null
        lastCompletedAtMs = nowMs
    }
}

public fun formatLivePreviewDisplay(displayText: String, truncatedHead: Boolean): String {
    if (displayText.isBlank()) return ""
    return if (truncatedHead) "… $displayText" else displayText
}
