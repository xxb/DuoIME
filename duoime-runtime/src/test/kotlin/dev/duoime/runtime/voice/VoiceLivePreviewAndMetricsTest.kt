// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceLivePreviewAndMetricsTest {

    @Test
    fun audioMetricsAndDetectorsBehaveDeterministically() {
        val silence = ShortArray(800)
        assertEquals(-60f, VoiceAudioMetrics.computeRmsDbfs(silence), 0.01f)
        assertEquals(0f, VoiceAudioMetrics.dbfsToNormalizedLevel(-60f), 0.001f)
        assertEquals(0f, VoiceAudioMetrics.dbfsToNormalizedLevel(Float.NaN), 0.001f)

        val loud = ShortArray(800) { 28_000 }
        val loudDb = VoiceAudioMetrics.computeRmsDbfs(loud)
        assertTrue(loudDb > -3f)
        assertEquals(1f, VoiceAudioMetrics.dbfsToNormalizedLevel(loudDb), 0.001f)

        assertEquals(50L, VoiceAudioMetrics.samplesToDurationMs(800))
        assertEquals(60_000L, VoiceAudioMetrics.samplesToDurationMs(VoiceAudioMetrics.MAX_SAMPLES))
        assertEquals(0L, VoiceAudioMetrics.samplesToDurationMs(0))

        val detector = VoiceSilenceDetector(
            silenceThresholdDbfs = -42f,
            silenceTimeoutMs = 200L,
            minSpeechMs = 100L
        )
        assertFalse(detector.hasDetectedSpeech)
        assertFalse(detector.onFrame(-20f, 50L, autoStopEnabled = true, isPushToTalk = false))
        assertFalse(detector.onFrame(-20f, 50L, autoStopEnabled = true, isPushToTalk = false))
        assertTrue(detector.hasDetectedSpeech)
        // Push-to-talk disables silence auto-stop
        assertFalse(detector.onFrame(-55f, 250L, autoStopEnabled = true, isPushToTalk = true))
        // Normal tap-to-toggle triggers after 200ms trailing silence
        assertFalse(detector.onFrame(-55f, 150L, autoStopEnabled = true, isPushToTalk = false))
        assertTrue(detector.onFrame(-55f, 50L, autoStopEnabled = true, isPushToTalk = false))
        detector.reset()
        assertFalse(detector.hasDetectedSpeech)

        val activity = VoiceLiveActivityTracker()
        activity.onFrame(-46f, 50L)
        assertFalse(activity.hasDetectedSpeech)
        activity.onFrame(-46f, 50L)
        assertTrue(activity.hasDetectedSpeech)
        assertEquals(100L, activity.totalSpeechMs)
        activity.onFrame(-55f, 150L)
        assertEquals(150L, activity.silenceSinceSpeechMs)
        activity.reset()
        assertEquals(0L, activity.totalSpeechMs)
    }

    @Test
    fun schedulerEnforcesSpeechDelayCooldownEinkThrottlingAndTurnFencing() {
        val scheduler = VoiceLivePreviewScheduler(
            VoiceLivePreviewConfig(
                minFirstElapsedMs = 900L,
                normalIntervalMs = 1_100L,
                einkIntervalMs = 1_800L,
                minNewSpeechMs = 300L,
                pauseCatchUpSilenceMs = 300L
            )
        )

        assertFalse(
            scheduler.shouldLaunchPreview(
                VoiceCaptureProgress(1_000L, -55f, 0f, speechDetected = false, activeSpeechMs = 0L),
                nowMs = 1_000L,
                isEink = false
            )
        )
        assertFalse(
            scheduler.shouldLaunchPreview(
                VoiceCaptureProgress(850L, -20f, 0.6f, speechDetected = true, activeSpeechMs = 350L),
                nowMs = 850L,
                isEink = false
            )
        )
        assertTrue(
            scheduler.shouldLaunchPreview(
                VoiceCaptureProgress(900L, -20f, 0.6f, speechDetected = true, activeSpeechMs = 350L),
                nowMs = 900L,
                isEink = false
            )
        )

        scheduler.markStarted(turnId = 2L, activeSpeechMs = 350L)
        scheduler.markFinished(turnId = 1L, nowMs = 2_000L) // stale turn ignored
        assertFalse(
            scheduler.shouldLaunchPreview(
                VoiceCaptureProgress(2_500L, -20f, 0.6f, speechDetected = true, activeSpeechMs = 900L),
                nowMs = 2_500L,
                isEink = false
            )
        )
        scheduler.markFinished(turnId = 2L, nowMs = 2_000L)

        assertFalse(
            scheduler.shouldLaunchPreview(
                VoiceCaptureProgress(3_099L, -20f, 0.6f, speechDetected = true, activeSpeechMs = 700L),
                nowMs = 3_099L,
                isEink = false
            )
        )
        assertTrue(
            scheduler.shouldLaunchPreview(
                VoiceCaptureProgress(3_100L, -20f, 0.6f, speechDetected = true, activeSpeechMs = 700L),
                nowMs = 3_100L,
                isEink = false
            )
        )
        assertFalse(
            scheduler.shouldLaunchPreview(
                VoiceCaptureProgress(3_799L, -20f, 0.6f, speechDetected = true, activeSpeechMs = 700L),
                nowMs = 3_799L,
                isEink = true
            )
        )
        assertTrue(
            scheduler.shouldLaunchPreview(
                VoiceCaptureProgress(3_800L, -20f, 0.6f, speechDetected = true, activeSpeechMs = 700L),
                nowMs = 3_800L,
                isEink = true
            )
        )

        // Pause catch-up on brief trailing speech once silence reaches threshold
        scheduler.markStarted(turnId = 2L, activeSpeechMs = 700L)
        scheduler.markFinished(turnId = 2L, nowMs = 3_800L)
        assertTrue(
            scheduler.shouldLaunchPreview(
                VoiceCaptureProgress(
                    6_150L,
                    -55f,
                    0f,
                    speechDetected = true,
                    activeSpeechMs = 800L,
                    trailingSilenceMs = 300L
                ),
                nowMs = 6_150L,
                isEink = false
            )
        )

        scheduler.disableForTurn()
        assertFalse(
            scheduler.shouldLaunchPreview(
                VoiceCaptureProgress(7_500L, -20f, 0.6f, speechDetected = true, activeSpeechMs = 1_400L),
                nowMs = 7_500L,
                isEink = false
            )
        )
        scheduler.reset()
        assertTrue(
            scheduler.shouldLaunchPreview(
                VoiceCaptureProgress(950L, -20f, 0.6f, speechDetected = true, activeSpeechMs = 350L),
                nowMs = 950L,
                isEink = false
            )
        )
    }

    @Test
    fun formatAndSnapshotAndCompletedResultEqualityBehaveCleanly() {
        assertEquals("", formatLivePreviewDisplay("", truncatedHead = false))
        assertEquals("", formatLivePreviewDisplay("   ", truncatedHead = true))
        assertEquals("你好世界", formatLivePreviewDisplay("你好世界", truncatedHead = false))
        assertEquals("… 你好世界", formatLivePreviewDisplay("你好世界", truncatedHead = true))

        val s1 = VoiceLiveAudioSnapshot(shortArrayOf(1, 2, 3), totalSamplesCaptured = 3, truncatedHead = false)
        val s2 = VoiceLiveAudioSnapshot(shortArrayOf(1, 2, 3), totalSamplesCaptured = 3, truncatedHead = false)
        val s3 = VoiceLiveAudioSnapshot(shortArrayOf(1, 2, 4), totalSamplesCaptured = 3, truncatedHead = true)
        assertEquals(s1, s2)
        assertEquals(s1.hashCode(), s2.hashCode())
        assertNotEquals(s1, s3)

        val c1 = VoiceCaptureResult.Completed(shortArrayOf(5, 6), 100L, VoiceStopReason.USER_STOPPED)
        val c2 = VoiceCaptureResult.Completed(shortArrayOf(5, 6), 100L, VoiceStopReason.USER_STOPPED)
        assertEquals(c1, c2)
        assertEquals(c1.hashCode(), c2.hashCode())
    }
}
