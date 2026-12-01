// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.voice

import dev.duoime.app.BuildConfig
import dev.duoime.app.ime.ImeConnectionBridge
import dev.duoime.app.ime.InputConnectionSink
import dev.duoime.app.ime.SelectionState
import dev.duoime.core.engine.TrailingDeleteResult
import dev.duoime.core.voice.VoiceEngineKind
import dev.duoime.core.voice.VoiceErrorCode
import dev.duoime.core.voice.VoicePolishPreset
import dev.duoime.core.voice.VoiceRecognitionRequest
import dev.duoime.core.voice.VoiceRecognizerStatus
import dev.duoime.runtime.voice.UnconfiguredVoiceRecognizer
import dev.duoime.runtime.voice.VoiceAudioMetrics
import dev.duoime.runtime.voice.VoiceCaptureHandle
import dev.duoime.runtime.voice.VoiceLiveActivityTracker
import dev.duoime.runtime.voice.VoiceLiveAudioSnapshot
import dev.duoime.runtime.voice.VoicePermissionChannel
import dev.duoime.runtime.voice.VoicePermissionInitAction
import dev.duoime.runtime.voice.VoicePermissionOutcome
import dev.duoime.runtime.voice.VoiceSilenceDetector
import dev.duoime.runtime.voice.classifyVoicePermissionResult
import dev.duoime.runtime.voice.resolveVoicePermissionInitAction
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
        // Soft speech (-46 dBFS) does not falsely arm -42 dBFS auto-stop silence detector
        detector.reset()
        repeat(4) { detector.onFrame(-46f, 50L, autoStopEnabled = true, isPushToTalk = false) }
        assertFalse(detector.hasDetectedSpeech)

        // VoiceLiveActivityTracker triggers on softer speech (-46 dBFS >= -50 dBFS, 100ms)
        val activity = VoiceLiveActivityTracker()
        assertFalse(activity.hasDetectedSpeech)
        assertEquals(0L, activity.totalSpeechMs)
        assertEquals(0L, activity.silenceSinceSpeechMs)
        activity.onFrame(-55f, 50L)
        assertFalse(activity.hasDetectedSpeech)
        activity.onFrame(-46f, 50L)
        assertFalse(activity.hasDetectedSpeech)
        activity.onFrame(-46f, 50L)
        assertTrue(activity.hasDetectedSpeech)
        assertEquals(100L, activity.totalSpeechMs)
        assertEquals(0L, activity.silenceSinceSpeechMs)
        repeat(4) { activity.onFrame(-55f, 50L) }
        assertEquals(200L, activity.silenceSinceSpeechMs)
        activity.reset()
        assertFalse(activity.hasDetectedSpeech)
        assertEquals(0L, activity.totalSpeechMs)
        assertEquals(0L, activity.silenceSinceSpeechMs)
    }

    @Test
    fun captureHandleSnapshotReaderRespectsAttachDetachStopAndCancel() {
        val handle = VoiceCaptureHandle()
        assertNull(handle.readAudioSnapshot(16_000))

        handle.attachSnapshotReader { maxSamples ->
            VoiceLiveAudioSnapshot(
                pcm16 = ShortArray(minOf(maxSamples, 400)) { 7 },
                totalSamplesCaptured = 400,
                truncatedHead = maxSamples < 400
            )
        }
        val active = handle.readAudioSnapshot(200)
        assertEquals(200, active?.pcm16?.size)
        assertTrue(active?.truncatedHead == true)

        handle.detachSnapshotReader()
        assertNull(handle.readAudioSnapshot(200))

        handle.attachSnapshotReader { maxSamples ->
            VoiceLiveAudioSnapshot(ShortArray(maxSamples), maxSamples, false)
        }
        handle.requestStop()
        assertNull(handle.readAudioSnapshot(200))

        val cancelledHandle = VoiceCaptureHandle()
        cancelledHandle.attachSnapshotReader { maxSamples ->
            VoiceLiveAudioSnapshot(ShortArray(maxSamples), maxSamples, false)
        }
        cancelledHandle.requestCancel()
        assertNull(cancelledHandle.readAudioSnapshot(200))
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
            classifyVoicePermissionResult(
                granted = true,
                shouldShowRationaleBefore = false,
                shouldShowRationaleAfter = false
            )
        )
        // Android 11+ first-prompt Back/outside dismissal: rationale false before & after, no prior prompt -> Denied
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
            VoicePermissionOutcome.Denied,
            classifyVoicePermissionResult(
                granted = false,
                shouldShowRationaleBefore = false,
                shouldShowRationaleAfter = true,
                hadPriorPrompt = false
            )
        )
        // 2nd denial on Android 11+ (rationaleBefore=true, rationaleAfter=false) -> PermanentlyDenied
        assertEquals(
            VoicePermissionOutcome.PermanentlyDenied,
            classifyVoicePermissionResult(
                granted = false,
                shouldShowRationaleBefore = true,
                shouldShowRationaleAfter = false,
                hadPriorPrompt = true
            )
        )
        // Re-prompt after already permanently denied (hadPriorPrompt=true, rationaleAfter=false) -> PermanentlyDenied
        assertEquals(
            VoicePermissionOutcome.PermanentlyDenied,
            classifyVoicePermissionResult(
                granted = false,
                shouldShowRationaleBefore = false,
                shouldShowRationaleAfter = false,
                hadPriorPrompt = true
            )
        )

        val permissionChannel = VoicePermissionChannel()
        assertFalse(permissionChannel.hasPending())
        permissionChannel.deliver(VoicePermissionOutcome.Granted)
        assertTrue(permissionChannel.hasPending())
        assertEquals(VoicePermissionOutcome.Granted, permissionChannel.consumePending())
        assertNull(permissionChannel.consumePending())

        // VoiceCaptureHandle tracks stop/cancel synchronously before IO starts
        val stopHandle = VoiceCaptureHandle()
        assertFalse(stopHandle.isStopRequested)
        assertFalse(stopHandle.isCancelRequested)
        stopHandle.requestStop()
        assertTrue(stopHandle.isStopRequested)
        assertFalse(stopHandle.isCancelRequested)

        val cancelHandle = VoiceCaptureHandle()
        cancelHandle.requestCancel()
        assertTrue(cancelHandle.isStopRequested)
        assertTrue(cancelHandle.isCancelRequested)
    }

    @Test
    fun inputConnectionSinkDeleteTrailingTextIsAtomicAndSafeAgainstMismatch() {
        var textBefore: CharSequence? = "你好👨‍👩‍👧‍👦"
        var commitOk = true
        var deleteOk = true
        val surroundingDeletes = mutableListOf<Pair<Int, Int>>()
        val bridge = object : ImeConnectionBridge {
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean = commitOk
            override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean = true
            override fun finishComposingText(): Boolean = true
            override fun sendDownUpKeyEvent(keyCode: Int, metaState: Int): Boolean = true
            override fun performEditorAction(editorAction: Int): Boolean = true
            override fun performPrivateCommand(action: String, payload: String): Boolean = true
            override fun getTextBeforeCursor(length: Int): CharSequence? = textBefore?.takeLast(length)
            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                surroundingDeletes += beforeLength to afterLength
                return deleteOk
            }
        }
        var activeBridge: ImeConnectionBridge? = bridge
        val sink = InputConnectionSink(connectionProvider = { activeBridge })
        sink.onStartInput(0, 0)

        // commitTextConfirmed reflects ic.commitText result and null IC cleanly
        commitOk = false
        assertFalse(sink.commitTextConfirmed("rejected"))
        commitOk = true
        activeBridge = null
        assertFalse(sink.commitTextConfirmed("no-ic"))
        activeBridge = bridge
        assertTrue(sink.commitTextConfirmed("ok"))
        sink.onStartInput(0, 0)

        // Matching trailing ZWJ text -> single atomic deleteSurroundingText(utf16Length, 0)
        val zwj = "你好👨‍👩‍👧‍👦"
        assertEquals(TrailingDeleteResult.DELETED, sink.deleteTrailingText(zwj))
        assertEquals(listOf(zwj.length to 0), surroundingDeletes)

        // Mismatch, dead IC (getTextBeforeCursor == null), rejected deleteSurroundingText, or null IC -> ABORTED (never blind KEYCODE_DEL!)
        surroundingDeletes.clear()
        textBefore = "unrelated"
        assertEquals(TrailingDeleteResult.ABORTED, sink.deleteTrailingText(zwj))
        assertTrue(surroundingDeletes.isEmpty())

        textBefore = null
        assertEquals(TrailingDeleteResult.ABORTED, sink.deleteTrailingText(zwj))

        textBefore = zwj
        deleteOk = false
        assertEquals(TrailingDeleteResult.ABORTED, sink.deleteTrailingText(zwj))

        activeBridge = null
        assertEquals(TrailingDeleteResult.ABORTED, sink.deleteTrailingText(zwj))

        // Selection update distinguishes predicted commit echo from external move
        activeBridge = bridge
        sink.onStartInput(0, 0)
        sink.commitText("你好")
        val echo = sink.evaluateSelectionUpdate(false, 2, 2, SelectionState.NO_COMPOSING, SelectionState.NO_COMPOSING)
        assertFalse(echo.isExternalSelectionChange)
        val move = sink.evaluateSelectionUpdate(false, 0, 0, SelectionState.NO_COMPOSING, SelectionState.NO_COMPOSING)
        assertTrue(move.isExternalSelectionChange)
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
