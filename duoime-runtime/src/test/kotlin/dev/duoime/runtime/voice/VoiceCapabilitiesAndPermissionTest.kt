// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.voice

import dev.duoime.core.voice.VoiceEngineKind
import dev.duoime.core.voice.VoiceErrorCode
import dev.duoime.core.voice.VoicePolishPreset
import dev.duoime.core.voice.VoiceRecognitionRequest
import dev.duoime.core.voice.VoiceRecognizer
import dev.duoime.core.voice.VoiceRecognizerStatus
import dev.duoime.runtime.download.DuoImeModelDownloadCapabilities
import dev.duoime.runtime.download.DuoImeVoiceDownloadCapability
import dev.duoime.runtime.download.ModelDownloadPhase
import dev.duoime.runtime.download.ModelDownloadUiState
import dev.duoime.runtime.settings.DuoImeSettings
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCapabilitiesAndPermissionTest {

    @Test
    fun capabilitiesClampOfflineModeAndDelegateOnlineMode() = runTest {
        val offlineCaps = DuoImeVoiceCapabilities()
        assertFalse(offlineCaps.isOnlineSupported)
        assertEquals(VoiceEngineKind.OFFLINE, offlineCaps.resolveEffectiveEngine(VoiceEngineKind.ONLINE))
        assertEquals(VoicePolishPreset.OFF, offlineCaps.resolveEffectivePolishPreset(VoicePolishPreset.CLEAN))

        val onlineCap = object : DuoImeOnlineVoiceCapability {
            override fun createRecognizer(settings: DuoImeSettings): VoiceRecognizer =
                UnconfiguredVoiceRecognizer(VoiceEngineKind.ONLINE)
        }
        val onlineCaps = DuoImeVoiceCapabilities(onlineCapability = onlineCap)
        assertTrue(onlineCaps.isOnlineSupported)
        assertEquals(VoiceEngineKind.ONLINE, onlineCaps.resolveEffectiveEngine(VoiceEngineKind.ONLINE))
        assertEquals(VoicePolishPreset.CONCISE, onlineCaps.resolveEffectivePolishPreset(VoicePolishPreset.CONCISE))
        assertNull(onlineCap.secretStore)
        assertNull(onlineCap.createTextPolisher(DuoImeSettings()))
        assertNull(onlineCap.validateEndpointUrl("https://api.example.com/v1", false))
        assertTrue(onlineCap.clearApiKeysOnRestore(clearStt = true, clearPolish = true))
        val sttTest = onlineCap.testSttConnection(DuoImeSettings())
        assertTrue(sttTest is VoiceEndpointTestResult.Failure)
        val polishTest = onlineCap.testPolishConnection(DuoImeSettings())
        assertTrue(polishTest is VoiceEndpointTestResult.Failure)
    }

    @Test
    fun unconfiguredRecognizerAndDownloadUiStateBehaveCleanly() = runTest {
        val offline = UnconfiguredVoiceRecognizer(VoiceEngineKind.OFFLINE)
        assertEquals(VoiceRecognizerStatus.MODEL_NOT_INSTALLED, offline.status)
        val offlineRes = offline.recognize(VoiceRecognitionRequest(shortArrayOf(1, 2, 3)))
        assertEquals(VoiceErrorCode.NO_MODEL, offlineRes.errorCode)
        assertFalse(offlineRes.isSuccess)

        val online = UnconfiguredVoiceRecognizer(VoiceEngineKind.ONLINE)
        assertEquals(VoiceRecognizerStatus.NOT_CONFIGURED, online.status)
        val onlineRes = online.recognize(VoiceRecognitionRequest(shortArrayOf(1, 2, 3)))
        assertEquals(VoiceErrorCode.NOT_CONFIGURED, onlineRes.errorCode)
        assertFalse(onlineRes.isSuccess)

        val idle = ModelDownloadUiState()
        assertFalse(idle.isBusy)
        assertTrue(idle.copy(phase = ModelDownloadPhase.DOWNLOADING).isBusy)
        assertTrue(idle.copy(phase = ModelDownloadPhase.INSTALLING).isBusy)
        assertEquals("SENSE_VOICE_SMALL", DuoImeVoiceDownloadCapability.MODEL_ID_SENSE_VOICE_SMALL)
        assertEquals("PARAFORMER_ZH", DuoImeVoiceDownloadCapability.MODEL_ID_PARAFORMER_ZH)
        assertNull(DuoImeModelDownloadCapabilities().handwritingDownloader)
    }

    @Test
    fun permissionHelpersAndIsolatedChannelsWorkWithoutGlobalState() {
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
            classifyVoicePermissionResult(
                granted = true,
                shouldShowRationaleBefore = false,
                shouldShowRationaleAfter = false
            )
        )
        assertEquals(
            VoicePermissionOutcome.Denied,
            classifyVoicePermissionResult(
                granted = false,
                shouldShowRationaleBefore = false,
                shouldShowRationaleAfter = false,
                hadPriorPrompt = false
            )
        )
        assertEquals(
            VoicePermissionOutcome.PermanentlyDenied,
            classifyVoicePermissionResult(
                granted = false,
                shouldShowRationaleBefore = false,
                shouldShowRationaleAfter = false,
                hadPriorPrompt = true
            )
        )

        val channelA = VoicePermissionChannel()
        val channelB = VoicePermissionChannel()
        channelA.deliver(VoicePermissionOutcome.Granted)
        assertTrue(channelA.hasPending())
        assertFalse(channelB.hasPending())
        assertEquals(VoicePermissionOutcome.Granted, channelA.consumePending())
        assertNull(channelA.consumePending())

        val handle = VoiceCaptureHandle()
        assertNull(handle.readAudioSnapshot(100))
        handle.attachSnapshotReader { maxSamples ->
            VoiceLiveAudioSnapshot(ShortArray(minOf(maxSamples, 64)) { 3 }, 64, maxSamples < 64)
        }
        assertEquals(32, handle.readAudioSnapshot(32)?.pcm16?.size)
        handle.requestStop()
        assertNull(handle.readAudioSnapshot(32))
    }
}
