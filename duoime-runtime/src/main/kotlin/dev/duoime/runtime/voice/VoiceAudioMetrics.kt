// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.voice

import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Pure-JVM audio RMS dBFS and normalized meter utilities for 16 kHz mono PCM16 voice capture.
 */
public object VoiceAudioMetrics {
    public const val SAMPLE_RATE_HZ: Int = 16_000
    public const val CHUNK_DURATION_MS: Long = 50L
    public const val CHUNK_SAMPLES: Int = 800 // 50 ms at 16 kHz
    public const val MAX_DURATION_MS: Long = 60_000L
    public const val WARNING_DURATION_MS: Long = 50_000L
    public const val MAX_SAMPLES: Int = 960_000 // 60 s * 16_000 Hz = 1.92 MiB
    public const val SILENCE_THRESHOLD_DBFS: Float = -42f
    public const val SILENCE_AUTO_STOP_MS: Long = 2_500L
    public const val MIN_SPEECH_BEFORE_AUTO_STOP_MS: Long = 150L
    public const val LIVE_PREVIEW_SPEECH_THRESHOLD_DBFS: Float = -50f
    public const val LIVE_PREVIEW_MIN_SPEECH_MS: Long = 100L
    private const val MIN_DBFS: Float = -60f
    private const val METER_FLOOR_DBFS: Float = -54f
    private const val METER_CEIL_DBFS: Float = -6f
    private const val PCM16_FULL_SCALE: Double = 32768.0

    public fun computeRmsDbfs(samples: ShortArray, offset: Int = 0, length: Int = samples.size - offset): Float {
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

    public fun dbfsToNormalizedLevel(dbfs: Float): Float {
        if (!dbfs.isFinite()) return 0f
        return ((dbfs - METER_FLOOR_DBFS) / (METER_CEIL_DBFS - METER_FLOOR_DBFS)).coerceIn(0f, 1f)
    }

    public fun samplesToDurationMs(sampleCount: Int, sampleRateHz: Int = SAMPLE_RATE_HZ): Long {
        if (sampleCount <= 0 || sampleRateHz <= 0) return 0L
        return (sampleCount.toLong() * 1_000L) / sampleRateHz.toLong()
    }
}

/**
 * Pure-JVM trailing-silence detector for optional 2.5s auto-stop in tap-to-toggle mode.
 *
 * Waits until speech (`>= silenceThresholdDbfs` for `>= minSpeechMs`) has been observed, then
 * triggers auto-stop after [silenceTimeoutMs] of continuous trailing silence — strictly disabled
 * when `autoStopEnabled` is `false` or while push-to-talk is held.
 */
public class VoiceSilenceDetector(
    private val silenceThresholdDbfs: Float = VoiceAudioMetrics.SILENCE_THRESHOLD_DBFS,
    private val silenceTimeoutMs: Long = VoiceAudioMetrics.SILENCE_AUTO_STOP_MS,
    private val minSpeechMs: Long = VoiceAudioMetrics.MIN_SPEECH_BEFORE_AUTO_STOP_MS
) {
    private var consecutiveSpeechMs: Long = 0L
    private var speechDetected: Boolean = false
    private var trailingSilenceMs: Long = 0L

    public val hasDetectedSpeech: Boolean
        get() = speechDetected

    public fun onFrame(dbfs: Float, frameDurationMs: Long, autoStopEnabled: Boolean, isPushToTalk: Boolean): Boolean {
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

    public fun reset() {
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
public class VoiceLiveActivityTracker(
    private val speechThresholdDbfs: Float = VoiceAudioMetrics.LIVE_PREVIEW_SPEECH_THRESHOLD_DBFS,
    private val minSpeechMs: Long = VoiceAudioMetrics.LIVE_PREVIEW_MIN_SPEECH_MS
) {
    private var consecutiveSpeechMs: Long = 0L

    public var hasDetectedSpeech: Boolean = false
        private set

    public var totalSpeechMs: Long = 0L
        private set

    public var silenceSinceSpeechMs: Long = 0L
        private set

    public fun onFrame(dbfs: Float, frameDurationMs: Long) {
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

    public fun reset() {
        consecutiveSpeechMs = 0L
        hasDetectedSpeech = false
        totalSpeechMs = 0L
        silenceSinceSpeechMs = 0L
    }
}

public enum class VoiceStopReason {
    USER_STOPPED,
    SILENCE_TIMEOUT,
    MAX_DURATION_REACHED
}

public data class VoiceCaptureProgress(
    public val elapsedMs: Long,
    public val dbfs: Float,
    public val normalizedLevel: Float,
    public val speechDetected: Boolean = false,
    public val activeSpeechMs: Long = 0L,
    public val trailingSilenceMs: Long = 0L
)

public sealed interface VoiceCaptureResult {
    public data class Completed(
        public val pcm16: ShortArray,
        public val durationMs: Long,
        public val stopReason: VoiceStopReason
    ) : VoiceCaptureResult {
        public override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Completed) return false
            return pcm16.contentEquals(other.pcm16) &&
                durationMs == other.durationMs &&
                stopReason == other.stopReason
        }

        public override fun hashCode(): Int {
            var result = pcm16.contentHashCode()
            result = 31 * result + durationMs.hashCode()
            result = 31 * result + stopReason.hashCode()
            return result
        }
    }

    public data object Cancelled : VoiceCaptureResult

    public data object Unavailable : VoiceCaptureResult
}
