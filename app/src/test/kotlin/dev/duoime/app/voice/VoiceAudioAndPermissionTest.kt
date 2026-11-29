// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.voice

import dev.duoime.app.BuildConfig
import dev.duoime.core.voice.VoiceEngineKind
import dev.duoime.core.voice.VoiceErrorCode
import dev.duoime.core.voice.VoicePolishPreset
import dev.duoime.core.voice.VoiceRecognitionRequest
import dev.duoime.core.voice.VoiceRecognizerStatus
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceAudioAndPermissionTest {

    @Test
    fun audioMetricsComputeRmsDbfsNormalizedLevelAndDurationAccurately() {
        val silence = ShortArray(800) { 0 }
        assertEquals(-60f, VoiceAudioMetrics.computeRmsDbfs(silence), 0.01f)
        assertEquals(0f, VoiceAudioMetrics.dbfsToNormalizedLevel(-60f), 0.001f)

        val loud = ShortArray(800) { Short.MAX_VALUE }
        val loudDb = VoiceAudioMetrics.computeRmsDbfs(loud)
        assertTrue("Expected near 0 dBFS for full-scale PCM, got $loudDb", loudDb > -0.1f && loudDb <= 0f)
        assertEquals(1f, VoiceAudioMetrics.dbfsToNormalizedLevel(loudDb), 0.001f)

        val mid = ShortArray(800) { 2048 } // ~ -24 dBFS
        val midDb = VoiceAudioMetrics.computeRmsDbfs(mid)
        assertTrue("Expected ~-24 dBFS, got $midDb", midDb in -25f..-23f)
        val normMid = VoiceAudioMetrics.dbfsToNormalizedLevel(midDb)
        assertTrue("Expected mid normalized level in (0.5, 0.7), got $normMid", normMid in 0.5f..0.7f)

        assertEquals(50L, VoiceAudioMetrics.samplesToDurationMs(800))
        assertEquals(60_000L, VoiceAudioMetrics.samplesToDurationMs(VoiceAudioMetrics.MAX_SAMPLES))
    }

    @Test
    fun silenceDetectorAutoStopsAfterTrailingSilenceOnlyInTapToToggleMode() {
        val detector = VoiceSilenceDetector(
            silenceThresholdDbfs = -42f,
            silenceTimeoutMs = 2_500L,
            minSpeechMs = 150L
        )

        // Initial silence before speaking never triggers auto-stop
        repeat(60) {
            assertFalse(detector.onFrame(-55f, 50L, autoStopEnabled = true, isPushToTalk = false))
        }
        assertFalse(detector.hasDetectedSpeech)

        // 150ms of speech arms the silence detector
        repeat(3) {
            assertFalse(detector.onFrame(-20f, 50L, autoStopEnabled = true, isPushToTalk = false))
        }
        assertTrue(detector.hasDetectedSpeech)

        // 2450ms of silence is not enough; 2500ms triggers auto-stop
        repeat(49) {
            assertFalse(detector.onFrame(-50f, 50L, autoStopEnabled = true, isPushToTalk = false))
        }
        assertTrue(detector.onFrame(-50f, 50L, autoStopEnabled = true, isPushToTalk = false))

        // Disabled autoStop or active push-to-talk suppresses trailing-silence stop
        detector.reset()
        repeat(3) { detector.onFrame(-18f, 50L, autoStopEnabled = true, isPushToTalk = true) }
        repeat(80) {
            assertFalse(detector.onFrame(-55f, 50L, autoStopEnabled = true, isPushToTalk = true))
        }
        repeat(80) {
            assertFalse(detector.onFrame(-55f, 50L, autoStopEnabled = false, isPushToTalk = false))
        }
    }

    @Test
    fun permissionHelpersAndBridgeClassifyAndDeliverOutcomesCleanly() {
        assertEquals(
            VoicePermissionInitAction.ALREADY_GRANTED,
            resolveVoicePermissionInitAction(launchedRequest = false, alreadyGranted = true)
        )
        assertEquals(
            VoicePermissionInitAction.LAUNCH_REQUEST,
            resolveVoicePermissionInitAction(launchedRequest = false, alreadyGranted = false)
        )
        assertEquals(
            VoicePermissionInitAction.WAIT_FOR_RESULT,
            resolveVoicePermissionInitAction(launchedRequest = true, alreadyGranted = false)
        )

        assertEquals(
            VoicePermissionOutcome.Granted,
            classifyVoicePermissionResult(granted = true, shouldShowRationaleAfter = false)
        )
        assertEquals(
            VoicePermissionOutcome.Denied,
            classifyVoicePermissionResult(granted = false, shouldShowRationaleAfter = true)
        )
        assertEquals(
            VoicePermissionOutcome.PermanentlyDenied,
            classifyVoicePermissionResult(granted = false, shouldShowRationaleAfter = false)
        )

        VoicePermissionBridge.clear()
        assertFalse(VoicePermissionBridge.hasPending())
        VoicePermissionBridge.deliver(VoicePermissionOutcome.Granted)
        assertTrue(VoicePermissionBridge.hasPending())
        assertEquals(VoicePermissionOutcome.Granted, VoicePermissionBridge.consumePending())
        assertNull(VoicePermissionBridge.consumePending())
    }

    @Test
    fun unconfiguredRecognizerAndFlavorBridgeMatchActiveBuildFlavor() = runTest {
        val offlineRec = UnconfiguredVoiceRecognizer(VoiceEngineKind.OFFLINE)
        assertEquals(VoiceRecognizerStatus.MODEL_NOT_INSTALLED, offlineRec.status)
        val offlineRes = offlineRec.recognize(VoiceRecognitionRequest(shortArrayOf(1, 2, 3)))
        assertEquals("", offlineRes.rawText)
        assertEquals(VoiceErrorCode.NO_MODEL, offlineRes.errorCode)
        assertFalse(offlineRes.isSuccess)

        val onlineRec = UnconfiguredVoiceRecognizer(VoiceEngineKind.ONLINE)
        assertEquals(VoiceRecognizerStatus.NOT_CONFIGURED, onlineRec.status)
        val onlineRes = onlineRec.recognize(VoiceRecognitionRequest(shortArrayOf(1, 2, 3)))
        assertEquals("", onlineRes.rawText)
        assertEquals(VoiceErrorCode.NOT_CONFIGURED, onlineRes.errorCode)
        assertFalse(onlineRes.isSuccess)

        assertEquals(BuildConfig.VOICE_ONLINE_ENABLED, VoiceFlavorBridge.isOnlineFlavor)
        if (BuildConfig.VOICE_ONLINE_ENABLED) {
            assertEquals(VoiceEngineKind.ONLINE, VoiceFlavorBridge.resolveEffectiveEngine(VoiceEngineKind.ONLINE))
            assertEquals(
                VoicePolishPreset.CLEAN,
                VoiceFlavorBridge.resolveEffectivePolishPreset(VoicePolishPreset.CLEAN)
            )
        } else {
            assertEquals(VoiceEngineKind.OFFLINE, VoiceFlavorBridge.resolveEffectiveEngine(VoiceEngineKind.ONLINE))
            assertEquals(VoicePolishPreset.OFF, VoiceFlavorBridge.resolveEffectivePolishPreset(VoicePolishPreset.CLEAN))
        }
    }
}
