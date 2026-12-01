// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.voice

import dev.duoime.runtime.voice.VoiceAudioMetrics
import dev.duoime.runtime.voice.VoiceCaptureProgress
import dev.duoime.runtime.voice.VoiceLiveAudioSnapshot
import dev.duoime.runtime.voice.VoiceLivePreviewConfig
import dev.duoime.runtime.voice.VoiceLivePreviewScheduler
import dev.duoime.runtime.voice.formatLivePreviewDisplay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceLivePreviewSchedulerTest {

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

        // Requires detected speech and minimum elapsed duration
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

        // Single-flight guard blocks concurrent passes; stale turnId cannot finish current turn
        scheduler.markStarted(turnId = 2L, activeSpeechMs = 350L)
        assertFalse(
            scheduler.shouldLaunchPreview(
                VoiceCaptureProgress(2_500L, -20f, 0.6f, speechDetected = true, activeSpeechMs = 900L),
                nowMs = 2_500L,
                isEink = false
            )
        )
        scheduler.markFinished(turnId = 1L, nowMs = 2_000L)
        assertFalse(
            scheduler.shouldLaunchPreview(
                VoiceCaptureProgress(2_500L, -20f, 0.6f, speechDetected = true, activeSpeechMs = 900L),
                nowMs = 2_500L,
                isEink = false
            )
        )

        scheduler.markFinished(turnId = 2L, nowMs = 2_000L)

        // Normal cooldown (1100ms) vs E-Ink cooldown (1800ms)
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

        // Skips redundant inference when no new speech occurred after last submission
        scheduler.markStarted(turnId = 2L, activeSpeechMs = 700L)
        scheduler.markFinished(turnId = 2L, nowMs = 3_800L)
        assertFalse(
            scheduler.shouldLaunchPreview(
                VoiceCaptureProgress(
                    6_000L,
                    -55f,
                    0f,
                    speechDetected = true,
                    activeSpeechMs = 700L,
                    trailingSilenceMs = 2_000L
                ),
                nowMs = 6_000L,
                isEink = false
            )
        )

        // Pause catch-up triggers on brief trailing speech (< 300ms new speech) once silence reaches 300ms
        assertFalse(
            scheduler.shouldLaunchPreview(
                VoiceCaptureProgress(
                    6_100L,
                    -55f,
                    0f,
                    speechDetected = true,
                    activeSpeechMs = 800L,
                    trailingSilenceMs = 250L
                ),
                nowMs = 6_100L,
                isEink = false
            )
        )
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

        // disableForTurn stays active until reset()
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
    fun defaultConfigPrioritizesLowLatencyWhileThrottlingEink() {
        val scheduler = VoiceLivePreviewScheduler()
        assertEquals(500L, scheduler.config.minFirstElapsedMs)
        assertEquals(350L, scheduler.config.normalIntervalMs)
        assertEquals(1_200L, scheduler.config.einkIntervalMs)
        assertEquals(150L, scheduler.config.minNewSpeechMs)
        assertEquals(200L, scheduler.config.pauseCatchUpSilenceMs)
        assertEquals(10 * VoiceAudioMetrics.SAMPLE_RATE_HZ, scheduler.config.maxWindowSamples)

        assertFalse(
            scheduler.shouldLaunchPreview(
                VoiceCaptureProgress(450L, -46f, 0.2f, speechDetected = true, activeSpeechMs = 150L),
                nowMs = 450L,
                isEink = false
            )
        )
        assertTrue(
            scheduler.shouldLaunchPreview(
                VoiceCaptureProgress(500L, -46f, 0.2f, speechDetected = true, activeSpeechMs = 150L),
                nowMs = 500L,
                isEink = false
            )
        )
        scheduler.markStarted(turnId = 1L, activeSpeechMs = 150L)
        scheduler.markFinished(turnId = 1L, nowMs = 600L)
        assertFalse(
            scheduler.shouldLaunchPreview(
                VoiceCaptureProgress(949L, -46f, 0.2f, speechDetected = true, activeSpeechMs = 300L),
                nowMs = 949L,
                isEink = false
            )
        )
        assertTrue(
            scheduler.shouldLaunchPreview(
                VoiceCaptureProgress(950L, -46f, 0.2f, speechDetected = true, activeSpeechMs = 300L),
                nowMs = 950L,
                isEink = false
            )
        )
        assertFalse(
            scheduler.shouldLaunchPreview(
                VoiceCaptureProgress(1_799L, -46f, 0.2f, speechDetected = true, activeSpeechMs = 300L),
                nowMs = 1_799L,
                isEink = true
            )
        )
        assertTrue(
            scheduler.shouldLaunchPreview(
                VoiceCaptureProgress(1_800L, -46f, 0.2f, speechDetected = true, activeSpeechMs = 300L),
                nowMs = 1_800L,
                isEink = true
            )
        )
    }

    @Test
    fun formatAndSnapshotEqualityBehaveCleanly() {
        assertEquals("", formatLivePreviewDisplay("", truncatedHead = false))
        assertEquals("", formatLivePreviewDisplay("   ", truncatedHead = true))
        assertEquals("今天天氣不錯", formatLivePreviewDisplay("今天天氣不錯", truncatedHead = false))
        assertEquals("… 今天天氣不錯", formatLivePreviewDisplay("今天天氣不錯", truncatedHead = true))

        val a = VoiceLiveAudioSnapshot(shortArrayOf(1, 2, 3), totalSamplesCaptured = 3, truncatedHead = false)
        val b = VoiceLiveAudioSnapshot(shortArrayOf(1, 2, 3), totalSamplesCaptured = 3, truncatedHead = false)
        val c = VoiceLiveAudioSnapshot(shortArrayOf(1, 2, 4), totalSamplesCaptured = 3, truncatedHead = true)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertNotEquals(a, c)
    }
}
