// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.voice

import android.content.ComponentCallbacks2
import dev.duoime.app.settings.DuoImeSettings
import dev.duoime.core.engine.InputSink
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.SinkCapabilities
import dev.duoime.core.protocol.ExtensionConfig
import dev.duoime.core.voice.VoiceEngineKind
import dev.duoime.core.voice.VoiceErrorCode
import dev.duoime.core.voice.VoiceLockoutReason
import dev.duoime.core.voice.VoicePhase
import dev.duoime.core.voice.VoicePolishPreset
import dev.duoime.core.voice.VoicePolishRequest
import dev.duoime.core.voice.VoicePolishResult
import dev.duoime.core.voice.VoiceRecognitionRequest
import dev.duoime.core.voice.VoiceRecognitionResult
import dev.duoime.core.voice.VoiceRecognizer
import dev.duoime.core.voice.VoiceRecognizerStatus
import dev.duoime.core.voice.VoiceTextPolisher
import dev.duoime.core.voice.VoiceUiAction
import dev.duoime.embed.KeyboardController
import dev.duoime.embed.KeyboardControllerConfig
import dev.duoime.engine.lite.LiteInputEngine
import dev.duoime.runtime.voice.VoiceAudioCapture
import dev.duoime.runtime.voice.VoiceCaptureHandle
import dev.duoime.runtime.voice.VoiceCaptureProgress
import dev.duoime.runtime.voice.VoiceCaptureResult
import dev.duoime.runtime.voice.VoiceImeSessionHelper
import dev.duoime.runtime.voice.VoiceLiveAudioSnapshot
import dev.duoime.runtime.voice.VoicePermissionChannel
import dev.duoime.runtime.voice.VoicePermissionOutcome
import dev.duoime.runtime.voice.VoiceSessionCallbacks
import dev.duoime.runtime.voice.VoiceSessionPlatform
import dev.duoime.runtime.voice.VoiceStopReason
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceImeSessionHelperTest {

    private class RecordingSink : InputSink {
        override val capabilities: SinkCapabilities = SinkCapabilities.STANDARD_IME
        val commits = mutableListOf<String>()
        val events = mutableListOf<String>()
        val deletes = mutableListOf<Int>()
        var acceptCommit: Boolean = true

        override fun commitText(text: CharSequence) {
            commits += text.toString()
            events += "commit:$text"
        }

        override fun commitTextConfirmed(text: CharSequence): Boolean {
            if (!acceptCommit) return false
            commits += text.toString()
            events += "commit:$text"
            return true
        }

        override fun setComposing(text: CharSequence?) = Unit

        override fun deleteBackward(count: Int) {
            deletes += count
        }

        override fun sendKey(keyCode: Int, metaState: Int) {
            events += "key:$keyCode:$metaState"
        }

        override fun performEditorAction(action: Int) {
            events += "editorAction:$action"
        }
    }

    private class FakeAudioCapture : VoiceAudioCapture {
        var nextCompletion: CompletableDeferred<VoiceCaptureResult>? = null
        var onRecordStarted: ((onProgress: (VoiceCaptureProgress) -> Unit) -> Unit)? = null
        var progressSink: ((VoiceCaptureProgress) -> Unit)? = null
        var recordCalls: Int = 0
        var activeRecords: Int = 0
        var maxConcurrentRecords: Int = 0
        val handles = mutableListOf<VoiceCaptureHandle>()
        var lastPcmDelivered: ShortArray? = null

        override suspend fun record(
            handle: VoiceCaptureHandle,
            autoStopOnSilence: () -> Boolean,
            isPushToTalk: () -> Boolean,
            onProgress: (VoiceCaptureProgress) -> Unit
        ): VoiceCaptureResult {
            recordCalls++
            handles += handle
            activeRecords++
            maxConcurrentRecords = maxOf(maxConcurrentRecords, activeRecords)
            progressSink = onProgress
            try {
                if (handle.isCancelRequested) return VoiceCaptureResult.Cancelled
                if (handle.isStopRequested) {
                    return VoiceCaptureResult.Completed(ShortArray(0), 0L, VoiceStopReason.USER_STOPPED)
                }
                val deferred = CompletableDeferred<VoiceCaptureResult>()
                nextCompletion = deferred
                onRecordStarted?.invoke(onProgress)
                return deferred.await()
            } finally {
                progressSink = null
                activeRecords--
            }
        }

        fun completeWithSpeech(durationMs: Long = 1_200L): ShortArray {
            val pcm = ShortArray(800) { 1234 }
            lastPcmDelivered = pcm
            nextCompletion?.complete(
                VoiceCaptureResult.Completed(
                    pcm16 = pcm,
                    durationMs = durationMs,
                    stopReason = VoiceStopReason.USER_STOPPED
                )
            )
            return pcm
        }
    }

    private class FakeVoiceRecognizer(
        override val kind: VoiceEngineKind = VoiceEngineKind.OFFLINE,
        var handler: suspend (VoiceRecognitionRequest) -> VoiceRecognitionResult = {
            VoiceRecognitionResult(rawText = "<|zh|><|withitn|>干扰测试")
        }
    ) : VoiceRecognizer {
        override val status: VoiceRecognizerStatus = VoiceRecognizerStatus.READY
        var recognizeCalls: Int = 0
        var warmUpCalls: Int = 0
        var unloadCalls: Int = 0
        var closeCalls: Int = 0

        override suspend fun recognize(request: VoiceRecognitionRequest): VoiceRecognitionResult {
            recognizeCalls++
            return handler(request)
        }

        override fun warmUpSession() {
            warmUpCalls++
        }

        override fun reloadModel(): VoiceRecognizerStatus = status

        override fun unloadSession() {
            unloadCalls++
        }

        override fun close() {
            closeCalls++
        }
    }

    private class FakePolisher(
        var handler: suspend (VoicePolishRequest) -> VoicePolishResult
    ) : VoiceTextPolisher {
        var calls: Int = 0

        override suspend fun polish(request: VoicePolishRequest): VoicePolishResult {
            calls++
            return handler(request)
        }
    }

    private class FakePlatform(
        override val isOnlineFlavor: Boolean = false,
        var hasPermission: Boolean = true,
        val offline: FakeVoiceRecognizer = FakeVoiceRecognizer(VoiceEngineKind.OFFLINE),
        val online: FakeVoiceRecognizer? = null,
        var polisher: FakePolisher? = null
    ) : VoiceSessionPlatform {
        override val canOpenSettings: Boolean = true
        var permissionRequests: Int = 0
        var appSettingsOpens: Int = 0
        var voiceSettingsOpens: Int = 0
        var unloadCalls: Int = 0
        var cancelWarmUpCalls: Int = 0
        var reloadCalls: Int = 0
        var reloadStatus: VoiceRecognizerStatus = VoiceRecognizerStatus.READY

        override fun hasRecordAudioPermission(): Boolean = hasPermission

        override fun launchPermissionRequest(hadPriorPrompt: Boolean) {
            permissionRequests++
        }

        override fun openAppPermissionSettings() {
            appSettingsOpens++
        }

        override fun openVoiceSettings() {
            voiceSettingsOpens++
        }

        override fun resolveEffectiveEngine(requested: VoiceEngineKind): VoiceEngineKind =
            if (isOnlineFlavor) requested else VoiceEngineKind.OFFLINE

        override fun resolveEffectivePolishPreset(requested: VoicePolishPreset): VoicePolishPreset =
            if (isOnlineFlavor) requested else VoicePolishPreset.OFF

        override fun offlineRecognizer(): VoiceRecognizer = offline

        override fun onlineRecognizer(settings: DuoImeSettings): VoiceRecognizer? = online

        override fun textPolisher(settings: DuoImeSettings): VoiceTextPolisher? = polisher

        override fun unloadOfflineSessionIfLoaded() {
            unloadCalls++
            offline.unloadSession()
        }

        override fun cancelOfflineWarmUpIfLoaded() {
            cancelWarmUpCalls++
            offline.cancelWarmUp()
        }

        override fun reloadOfflineModel(): VoiceRecognizerStatus {
            reloadCalls++
            offline.reloadModel()
            return reloadStatus
        }

        override fun closeResources() {
            offline.close()
        }
    }

    private class HarnessEnv(
        var settings: DuoImeSettings,
        var editorContext: EditorContext?,
        var sessionToken: Long,
        var inputViewActive: Boolean,
        val permissionChannel: VoicePermissionChannel = VoicePermissionChannel()
    )

    private class Harness(
        val controller: KeyboardController,
        val sink: RecordingSink,
        val audio: FakeAudioCapture,
        val platform: FakePlatform,
        val helper: VoiceImeSessionHelper,
        private val env: HarnessEnv
    ) {
        val permissionChannel: VoicePermissionChannel
            get() = env.permissionChannel
        var settings: DuoImeSettings
            get() = env.settings
            set(value) {
                env.settings = value
            }
        var editorContext: EditorContext?
            get() = env.editorContext
            set(value) {
                env.editorContext = value
            }
        var sessionToken: Long
            get() = env.sessionToken
            set(value) {
                env.sessionToken = value
            }
        var inputViewActive: Boolean
            get() = env.inputViewActive
            set(value) {
                env.inputViewActive = value
            }
    }

    private val nonIdempotentS2t: (String) -> String = { input ->
        if (input.contains("干扰")) input.replace("干扰", "干擾") else input.replace("干", "幹")
    }

    private fun TestScope.createHarness(
        settings: DuoImeSettings = DuoImeSettings(),
        isOnlineFlavor: Boolean = false,
        hasPermission: Boolean = true,
        onlineRecognizer: FakeVoiceRecognizer? = null,
        polisher: FakePolisher? = null,
        monotonicClockMs: () -> Long = { 0L }
    ): Harness {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        controller.attachSink(sink)
        val audio = FakeAudioCapture()
        val platform = FakePlatform(
            isOnlineFlavor = isOnlineFlavor,
            hasPermission = hasPermission,
            online = onlineRecognizer,
            polisher = polisher
        )
        val env = HarnessEnv(
            settings = settings,
            editorContext = EditorContext(packageName = "dev.example.notes", fieldKind = FieldKind.TEXT),
            sessionToken = 1L,
            inputViewActive = true
        )
        val helper = VoiceImeSessionHelper(
            scope = this,
            controller = controller,
            audioCapture = audio,
            platform = platform,
            callbacks = VoiceSessionCallbacks(
                settingsProvider = { env.settings },
                editorContextProvider = { env.editorContext },
                currentEditorSessionProvider = { env.sessionToken },
                isInputViewActiveProvider = { env.inputViewActive },
                s2tTransform = nonIdempotentS2t,
                computeDispatcher = dispatcher,
                monotonicClockMs = monotonicClockMs,
                permissionChannel = env.permissionChannel
            ),
            mainDispatcher = dispatcher
        )
        val harness = Harness(
            controller = controller,
            sink = sink,
            audio = audio,
            platform = platform,
            helper = helper,
            env = env
        )
        helper.start()
        advanceUntilIdle()
        return harness
    }

    @Test
    fun oneTapInlineStartAutoInsertsWipesPcmAndSupportsOneTapUndo() = runTest {
        val h = createHarness()
        h.audio.onRecordStarted = { onProgress ->
            onProgress(VoiceCaptureProgress(elapsedMs = 500L, dbfs = -18f, normalizedLevel = 0.75f))
        }

        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        assertEquals(VoicePhase.RECORDING, h.helper.state.value.phase)
        assertEquals(KeyboardPanel.PRIMARY, h.controller.uiState.value.derived.panel)
        assertEquals(1, h.audio.recordCalls)
        assertEquals(listOf(0.75f), h.helper.state.value.waveformLevels)

        // Complete speech -> auto-inserts cleaned transcript & zeroes PCM buffer
        val pcm = h.audio.completeWithSpeech(durationMs = 1_200L)
        runCurrent()
        assertTrue("PCM buffer MUST be wiped to zeros after recognition", pcm.all { it == 0.toShort() })
        assertEquals(listOf("干扰测试"), h.sink.commits)
        assertEquals(VoicePhase.IDLE, h.helper.state.value.phase)
        assertEquals("干扰测试", h.helper.state.value.lastAutoInsertedText)

        // 1-tap Undo deletes exact code point count and clears Undo pill idempotently
        h.helper.onUiAction(VoiceUiAction.UndoLastInsert)
        h.helper.onUiAction(VoiceUiAction.UndoLastInsert)
        runCurrent()
        assertEquals(listOf(4), h.sink.deletes)
        assertNull(h.helper.state.value.lastAutoInsertedText)

        h.helper.onDestroy()
        h.controller.close()
    }

    @Test
    fun twoPhasePolishDirectCommitsPolishedTextAndSkipsDoubleS2t() = runTest {
        val polishGate = CompletableDeferred<VoicePolishResult>()
        val polisher = FakePolisher { polishGate.await() }
        val h = createHarness(
            settings = DuoImeSettings(voicePolishPreset = VoicePolishPreset.CLEAN),
            isOnlineFlavor = true,
            polisher = polisher
        )
        h.controller.setVariant(ChineseVariant.TRADITIONAL)
        runCurrent()

        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        h.audio.completeWithSpeech()
        runCurrent()

        // Stage-1 raw shown in POLISHING phase with single-pass S2T applied (干擾, NOT 幹擾)
        assertEquals(VoicePhase.POLISHING, h.helper.state.value.phase)
        assertEquals("干擾测试", h.helper.state.value.rawText)
        assertTrue(h.sink.commits.isEmpty())

        // Live variant flip during POLISHING updates rawText without double-converting
        h.controller.setVariant(ChineseVariant.SIMPLIFIED)
        runCurrent()
        assertEquals("干扰测试", h.helper.state.value.rawText)
        h.controller.setVariant(ChineseVariant.TRADITIONAL)
        runCurrent()
        assertEquals("干擾测试", h.helper.state.value.rawText)

        // Stage-2 returns Traditional directly (targetVariantApplied = true) -> commits directly, skips S2T, strips trailing period!
        polishGate.complete(VoicePolishResult(polishedText = "干擾測試。", targetVariantApplied = true))
        runCurrent()
        assertEquals(VoicePhase.IDLE, h.helper.state.value.phase)
        assertEquals(listOf("干擾測試"), h.sink.commits)
        assertEquals("干擾測試", h.helper.state.value.lastAutoInsertedText)

        h.helper.onDestroy()
        h.controller.close()
    }

    @Test
    fun polishFailureFallsBackToRawDirectCommitWithZeroDataLoss() = runTest {
        val failingPolisher = FakePolisher { error("timeout") }
        val h = createHarness(
            settings = DuoImeSettings(voicePolishPreset = VoicePolishPreset.CLEAN),
            isOnlineFlavor = true,
            polisher = failingPolisher
        )
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        h.audio.completeWithSpeech()
        runCurrent()

        assertEquals(VoicePhase.IDLE, h.helper.state.value.phase)
        assertEquals(listOf("干扰测试"), h.sink.commits)
        assertEquals("干扰测试", h.helper.state.value.lastAutoInsertedText)

        h.helper.onDestroy()
        h.controller.close()
    }

    @Test
    fun lockoutAndSessionFencingAbortRecordingAndBlockCommitsWithZeroAudioOrNetwork() = runTest {
        val h = createHarness()

        // 1) Host allowVoice=false blocks recording on entry and flashes transient LOCKED_OUT notice
        h.editorContext = EditorContext(
            packageName = "dev.example.bank",
            extension = ExtensionConfig(allowVoice = false)
        )
        h.controller.updateEditorContext(h.editorContext!!)
        runCurrent()
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        assertEquals(VoiceLockoutReason.HOST_DISABLED, h.helper.state.value.lockoutReason)
        assertEquals(VoiceErrorCode.LOCKED_OUT, h.helper.state.value.errorCode)
        assertEquals(0, h.audio.recordCalls)

        // 2) Switching to normal field unlocks; password/terminal keep voice unlocked when user incognito is off;
        //    entering HOST_DISABLED mid-recording aborts immediately
        h.editorContext = EditorContext(packageName = "dev.example.notes", fieldKind = FieldKind.TEXT)
        h.controller.updateEditorContext(h.editorContext!!)
        runCurrent()
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        assertEquals(VoicePhase.RECORDING, h.helper.state.value.phase)
        assertEquals(1, h.audio.recordCalls)

        h.editorContext = EditorContext(
            packageName = "dev.example.login",
            isPassword = true,
            fieldKind = FieldKind.PASSWORD
        )
        h.helper.onEditorContextUpdated()
        assertEquals(VoiceLockoutReason.NONE, h.helper.state.value.lockoutReason)
        assertEquals(VoicePhase.RECORDING, h.helper.state.value.phase)

        h.editorContext = EditorContext(
            packageName = "com.vibessh",
            fieldKind = FieldKind.TERMINAL
        )
        h.helper.onEditorContextUpdated()
        assertEquals(VoiceLockoutReason.NONE, h.helper.state.value.lockoutReason)
        assertEquals(VoicePhase.RECORDING, h.helper.state.value.phase)

        h.editorContext = EditorContext(
            packageName = "dev.example.locked",
            extension = ExtensionConfig(allowVoice = false)
        )
        h.helper.onEditorContextUpdated()
        assertEquals(VoiceLockoutReason.HOST_DISABLED, h.helper.state.value.lockoutReason)
        assertEquals(VoicePhase.IDLE, h.helper.state.value.phase)
        assertTrue(h.audio.handles.last().isCancelRequested)
        h.controller.updateEditorContext(h.editorContext!!)
        runCurrent()
        assertTrue(h.sink.commits.isEmpty())

        // 3) Session token change mid-transcription drops stale transcript without committing
        val recGate = CompletableDeferred<VoiceRecognitionResult>()
        h.platform.offline.handler = { recGate.await() }
        h.editorContext = EditorContext(packageName = "dev.example.notes", fieldKind = FieldKind.TEXT)
        h.controller.updateEditorContext(h.editorContext!!)
        runCurrent()
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        h.audio.completeWithSpeech()
        runCurrent()
        assertEquals(VoicePhase.TRANSCRIBING, h.helper.state.value.phase)

        h.sessionToken++
        recGate.complete(VoiceRecognitionResult(rawText = "stale text"))
        runCurrent()
        assertTrue("Stale session transcript must never commit", h.sink.commits.isEmpty())

        h.helper.onDestroy()
        h.controller.close()
    }

    @Suppress("DEPRECATION")
    @Test
    fun permissionFlowAndTrimMemoryBehaveDeterministically() = runTest {
        val h = createHarness(hasPermission = false)

        // Starting tap-to-talk without permission shows NO_PERMISSION and requests once
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        assertEquals(VoicePhase.ERROR, h.helper.state.value.phase)
        assertEquals(VoiceErrorCode.NO_PERMISSION, h.helper.state.value.errorCode)
        assertEquals(1, h.platform.permissionRequests)

        // Permanent denial surfaces PERMISSION_PERMANENTLY_DENIED
        h.permissionChannel.deliver(VoicePermissionOutcome.PermanentlyDenied)
        runCurrent()
        assertEquals(VoiceErrorCode.PERMISSION_PERMANENTLY_DENIED, h.helper.state.value.errorCode)

        // Re-requesting & granting permission clears error and shows ready notice WITHOUT surprise auto-recording
        h.helper.onUiAction(VoiceUiAction.RequestPermission)
        h.platform.hasPermission = true
        h.permissionChannel.deliver(VoicePermissionOutcome.Granted)
        runCurrent()
        assertEquals(VoicePhase.IDLE, h.helper.state.value.phase)
        assertTrue(h.helper.state.value.permissionGrantedNotice)
        assertEquals(0, h.audio.recordCalls)

        // Explicit start after grant begins recording
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        assertEquals(VoicePhase.RECORDING, h.helper.state.value.phase)

        // Trim memory while RECORDING does not unload active session; when IDLE it unloads!
        h.helper.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        assertEquals(0, h.platform.unloadCalls)

        h.helper.abortActiveSession(clearUndo = true)
        h.helper.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        assertEquals(1, h.platform.unloadCalls)
        h.helper.onLowMemory()
        assertEquals(2, h.platform.unloadCalls)

        h.helper.onDestroy()
        h.controller.close()
    }

    @Test
    fun permissionActivityFocusLossRoundTripShowsReadyHintOnlyForSameUnlockedEditor() = runTest {
        val h = createHarness(hasPermission = false)
        val notesCtx = EditorContext(packageName = "dev.example.notes", fieldKind = FieldKind.TEXT)
        h.editorContext = notesCtx
        h.controller.updateEditorContext(notesCtx)
        runCurrent()

        // 1) Start tap-to-talk -> launches VoicePermissionActivity
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        assertEquals(1, h.platform.permissionRequests)

        // 2) VoicePermissionActivity takes foreground -> IME hides & finishes input
        h.inputViewActive = false
        h.sessionToken++
        h.helper.abortActiveSession(clearUndo = true)

        // 3) User taps Allow -> channel delivers Granted WHILE IME is still hidden!
        h.platform.hasPermission = true
        h.permissionChannel.deliver(VoicePermissionOutcome.Granted)
        runCurrent()
        assertTrue(h.permissionChannel.hasPending())
        assertEquals(0, h.audio.recordCalls)

        // 4) Target app regains focus -> consumes Granted and shows ready notice (no auto-start)
        h.sessionToken++
        h.controller.updateEditorContext(notesCtx, restarting = false)
        h.inputViewActive = true
        h.helper.onInputViewActive()
        runCurrent()

        assertEquals(KeyboardPanel.PRIMARY, h.controller.uiState.value.derived.panel)
        assertEquals(VoicePhase.IDLE, h.helper.state.value.phase)
        assertTrue(h.helper.state.value.permissionGrantedNotice)
        assertEquals(0, h.audio.recordCalls)

        // Notice auto-dismisses cleanly
        advanceTimeBy(VoiceImeSessionHelper.TRANSIENT_NOTICE_TIMEOUT_MS)
        runCurrent()
        assertFalse(h.helper.state.value.permissionGrantedNotice)

        // 5) Returning from App Settings after permanent denial clears stale error with no channel event
        h.platform.hasPermission = false
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        h.permissionChannel.deliver(VoicePermissionOutcome.PermanentlyDenied)
        runCurrent()
        assertEquals(VoiceErrorCode.PERMISSION_PERMANENTLY_DENIED, h.helper.state.value.errorCode)

        h.platform.hasPermission = true
        h.helper.onInputViewActive()
        assertEquals(VoicePhase.IDLE, h.helper.state.value.phase)
        assertNull(h.helper.state.value.errorCode)

        // 6) Switching to a DIFFERENT app while permission dialog was open does NOT show ready notice
        h.platform.hasPermission = false
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        h.inputViewActive = false
        h.sessionToken++
        h.platform.hasPermission = true
        h.permissionChannel.deliver(VoicePermissionOutcome.Granted)
        runCurrent()
        h.sessionToken++
        val otherApp = EditorContext(packageName = "dev.other.bank", fieldKind = FieldKind.TEXT)
        h.editorContext = otherApp
        h.controller.updateEditorContext(otherApp, restarting = false)
        h.inputViewActive = true
        h.helper.onInputViewActive()
        runCurrent()
        assertFalse(h.helper.state.value.permissionGrantedNotice)
        assertEquals(0, h.audio.recordCalls)

        h.helper.onDestroy()
        h.controller.close()
    }

    @Test
    fun preIoQuickStopSerializesAudioCaptureAndExternalSelectionClearsUndo() = runTest {
        val h = createHarness()
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        assertEquals(VoicePhase.RECORDING, h.helper.state.value.phase)

        // Cancel + immediate restart joins previous turn -> zero concurrent capture overlap
        h.helper.onUiAction(VoiceUiAction.Cancel)
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        assertEquals(2, h.audio.recordCalls)
        assertEquals(1, h.audio.maxConcurrentRecords)
        assertTrue(h.audio.handles[0].isCancelRequested)

        // Complete speech -> auto-insert arms Undo & records ASR latency; external cursor move clears both
        h.audio.completeWithSpeech()
        runCurrent()
        assertEquals("干扰测试", h.helper.state.value.lastAutoInsertedText)
        assertTrue((h.helper.state.value.recognitionLatencyMs ?: -1L) >= 0L)
        h.helper.onSelectionExternallyChanged()
        assertNull(h.helper.state.value.lastAutoInsertedText)
        assertNull(h.helper.state.value.recognitionLatencyMs)
        assertNull(h.helper.state.value.polishLatencyMs)

        // Quick Stop BEFORE coroutine dispatches into audioCapture.record() completes immediately (TOO_SHORT)
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        assertEquals(VoicePhase.RECORDING, h.helper.state.value.phase)
        h.helper.onUiAction(VoiceUiAction.StopRecording)
        runCurrent()
        assertEquals(VoicePhase.ERROR, h.helper.state.value.phase)
        assertEquals(VoiceErrorCode.TOO_SHORT, h.helper.state.value.errorCode)

        // Transient TOO_SHORT auto-dismisses after TRANSIENT_NOTICE_TIMEOUT_MS
        advanceTimeBy(VoiceImeSessionHelper.TRANSIENT_NOTICE_TIMEOUT_MS)
        runCurrent()
        assertEquals(VoicePhase.IDLE, h.helper.state.value.phase)
        assertNull(h.helper.state.value.errorCode)

        // Detached sink or rejected ic.commitText(false) does NOT arm "Inserted + Undo"
        h.controller.detachSink(h.sink)
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        h.audio.completeWithSpeech()
        runCurrent()
        assertNull(
            "Must NOT arm Undo when sink was detached and commit did not succeed",
            h.helper.state.value.lastAutoInsertedText
        )

        h.controller.attachSink(h.sink)
        h.sink.acceptCommit = false
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        h.audio.completeWithSpeech()
        runCurrent()
        assertNull(
            "Must NOT arm Undo when ic.commitText returned false",
            h.helper.state.value.lastAutoInsertedText
        )

        h.helper.onDestroy()
        h.controller.close()
    }

    @Test
    fun offlineModelReloadClearsStaleNoModelErrorAndUnloadsSession() = runTest {
        val h = createHarness()
        h.platform.offline.handler = {
            VoiceRecognitionResult(
                rawText = "",
                status = VoiceRecognizerStatus.MODEL_NOT_INSTALLED,
                errorCode = VoiceErrorCode.NO_MODEL
            )
        }
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        h.audio.completeWithSpeech()
        runCurrent()
        assertEquals(VoicePhase.ERROR, h.helper.state.value.phase)
        assertEquals(VoiceErrorCode.NO_MODEL, h.helper.state.value.errorCode)

        assertTrue(h.helper.beginOfflineModelMutation())
        assertEquals(1, h.platform.unloadCalls)
        assertTrue(h.helper.isOfflineModelMutationInProgress())

        val priorRecords = h.audio.recordCalls
        val priorRecognizes = h.platform.offline.recognizeCalls
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        assertEquals(priorRecords, h.audio.recordCalls)
        assertEquals(priorRecognizes, h.platform.offline.recognizeCalls)
        assertEquals(VoicePhase.ERROR, h.helper.state.value.phase)
        assertEquals(VoiceErrorCode.RECOGNITION_FAILED, h.helper.state.value.errorCode)

        h.helper.endOfflineModelMutation()
        assertTrue(!h.helper.isOfflineModelMutationInProgress())
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        assertEquals(priorRecords + 1, h.audio.recordCalls)
        h.audio.completeWithSpeech()
        runCurrent()
        assertEquals(VoiceErrorCode.NO_MODEL, h.helper.state.value.errorCode)

        h.platform.reloadStatus = VoiceRecognizerStatus.READY
        h.helper.onOfflineModelChanged()
        runCurrent()
        assertEquals(1, h.platform.reloadCalls)
        assertEquals(VoicePhase.IDLE, h.helper.state.value.phase)
        assertNull(h.helper.state.value.errorCode)

        h.helper.onDestroy()
        h.controller.close()
    }

    @Test
    fun offlineAsrPairsWithOnlineCustomPolishEarlyInsertRawAndLockoutBlocksOnline() = runTest {
        var capturedCustomPrompt: String? = null
        val polishGate = CompletableDeferred<VoicePolishResult>()
        val polisher = FakePolisher { req ->
            capturedCustomPrompt = req.customPrompt
            polishGate.await()
        }
        val onlineRecognizer = FakeVoiceRecognizer(VoiceEngineKind.ONLINE) {
            VoiceRecognitionResult(rawText = "should not run")
        }
        val h = createHarness(
            settings = DuoImeSettings(
                voiceEngineKind = VoiceEngineKind.OFFLINE,
                voicePolishPreset = VoicePolishPreset.CUSTOM,
                voicePolishCustomPrompt = "  Make bullet points  "
            ),
            isOnlineFlavor = true,
            polisher = polisher
        )
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        h.audio.completeWithSpeech()
        runCurrent()

        assertEquals(1, h.platform.offline.recognizeCalls)
        assertEquals(VoicePhase.POLISHING, h.helper.state.value.phase)
        assertEquals("干扰测试", h.helper.state.value.rawText)
        assertEquals("Make bullet points", capturedCustomPrompt)

        // Early "Insert raw" during POLISHING commits Stage-1 raw immediately
        h.helper.onUiAction(VoiceUiAction.InsertRaw)
        runCurrent()
        assertEquals(listOf("干扰测试"), h.sink.commits)
        polishGate.complete(VoicePolishResult(polishedText = "- 干扰测试", targetVariantApplied = true))
        runCurrent()
        assertEquals("Late polish result after InsertRaw must not overwrite state", 1, h.sink.commits.size)

        // Lockout hard-blocks BOTH Online STT & Online Polish
        val hOnline = createHarness(
            settings = DuoImeSettings(
                voiceEngineKind = VoiceEngineKind.ONLINE,
                voicePolishPreset = VoicePolishPreset.CLEAN,
                alwaysIncognito = true
            ),
            isOnlineFlavor = true,
            onlineRecognizer = onlineRecognizer,
            polisher = FakePolisher { VoicePolishResult("never", targetVariantApplied = true) }
        )
        hOnline.controller.setIncognito(true)
        runCurrent()
        hOnline.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        assertEquals(VoiceLockoutReason.INCOGNITO, hOnline.helper.state.value.lockoutReason)
        assertEquals(0, hOnline.audio.recordCalls)
        assertEquals(0, onlineRecognizer.recognizeCalls)
        assertEquals(0, hOnline.platform.polisher!!.calls)

        hOnline.helper.onDestroy()
        hOnline.controller.close()
        h.helper.onDestroy()
        h.controller.close()
    }

    @Test
    fun clearUndoBannerClearsNoticeWithoutLeavingPrimaryPanel() = runTest {
        val h = createHarness(
            settings = DuoImeSettings(voiceEngineKind = VoiceEngineKind.OFFLINE)
        )
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        h.audio.completeWithSpeech()
        runCurrent()

        assertEquals(listOf("干扰测试"), h.sink.commits)
        assertEquals("干扰测试", h.helper.state.value.lastAutoInsertedText)
        assertEquals(KeyboardPanel.PRIMARY, h.controller.uiState.value.derived.panel)

        h.helper.onUiAction(VoiceUiAction.ClearUndoBanner)
        runCurrent()
        assertNull(h.helper.state.value.lastAutoInsertedText)
        assertEquals(KeyboardPanel.PRIMARY, h.controller.uiState.value.derived.panel)
        assertEquals(VoicePhase.IDLE, h.helper.state.value.phase)

        h.helper.onDestroy()
        h.controller.close()
    }

    @Test
    fun recognitionAndPolishLatenciesAreMeasuredPreservedOnBannerAndClearedOnReset() = runTest {
        var nowMs = 1_000L
        val hAuto = createHarness(
            settings = DuoImeSettings(voiceEngineKind = VoiceEngineKind.OFFLINE),
            monotonicClockMs = { nowMs }
        )
        hAuto.platform.offline.handler = {
            nowMs += 420L
            VoiceRecognitionResult(rawText = "测试耗时")
        }

        hAuto.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        hAuto.audio.completeWithSpeech()
        runCurrent()

        assertEquals(420L, hAuto.helper.state.value.recognitionLatencyMs)
        assertNull(hAuto.helper.state.value.polishLatencyMs)
        assertEquals("测试耗时", hAuto.helper.state.value.lastAutoInsertedText)

        hAuto.helper.onUiAction(VoiceUiAction.ClearUndoBanner)
        runCurrent()
        assertNull(hAuto.helper.state.value.recognitionLatencyMs)
        assertNull(hAuto.helper.state.value.polishLatencyMs)
        hAuto.helper.onDestroy()
        hAuto.controller.close()

        // Polish flow measures ASR latency in POLISHING and adds Polish latency on direct commit
        var polishNowMs = 5_000L
        val polishGate = CompletableDeferred<VoicePolishResult>()
        val hPolish = createHarness(
            settings = DuoImeSettings(voicePolishPreset = VoicePolishPreset.CLEAN),
            isOnlineFlavor = true,
            polisher = FakePolisher { polishGate.await() },
            monotonicClockMs = { polishNowMs }
        )
        hPolish.platform.offline.handler = {
            polishNowMs += 315L
            VoiceRecognitionResult(rawText = "原文")
        }
        hPolish.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        hPolish.audio.completeWithSpeech()
        runCurrent()

        assertEquals(VoicePhase.POLISHING, hPolish.helper.state.value.phase)
        assertEquals(315L, hPolish.helper.state.value.recognitionLatencyMs)
        assertNull(hPolish.helper.state.value.polishLatencyMs)

        polishNowMs += 680L
        polishGate.complete(VoicePolishResult(polishedText = "潤飾結果", targetVariantApplied = true))
        runCurrent()
        assertEquals(VoicePhase.IDLE, hPolish.helper.state.value.phase)
        assertEquals(listOf("潤飾結果"), hPolish.sink.commits)
        assertEquals(315L, hPolish.helper.state.value.recognitionLatencyMs)
        assertEquals(680L, hPolish.helper.state.value.polishLatencyMs)

        hPolish.helper.onSelectionExternallyChanged()
        assertNull(hPolish.helper.state.value.recognitionLatencyMs)
        assertNull(hPolish.helper.state.value.polishLatencyMs)
        hPolish.helper.onDestroy()
        hPolish.controller.close()

        // Polish fallback keeps ASR latency and clears polishLatencyMs to null
        var fbNowMs = 9_000L
        val hFallback = createHarness(
            settings = DuoImeSettings(voicePolishPreset = VoicePolishPreset.CLEAN),
            isOnlineFlavor = true,
            polisher = FakePolisher {
                fbNowMs += 500L
                VoicePolishResult(polishedText = null, fellBackToRaw = true)
            },
            monotonicClockMs = { fbNowMs }
        )
        hFallback.platform.offline.handler = {
            fbNowMs += 210L
            VoiceRecognitionResult(rawText = "回退测试")
        }
        hFallback.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        hFallback.audio.completeWithSpeech()
        runCurrent()
        assertEquals(VoicePhase.IDLE, hFallback.helper.state.value.phase)
        assertEquals(listOf("回退测试"), hFallback.sink.commits)
        assertEquals(210L, hFallback.helper.state.value.recognitionLatencyMs)
        assertNull(hFallback.helper.state.value.polishLatencyMs)
        hFallback.helper.onDestroy()
        hFallback.controller.close()
    }

    @Test
    fun offlineLivePreviewStreamsRollingDraftSafelyAcrossModesAndCancellations() = runTest {
        var clockMs = 1_000L
        var capturedSnapshotPcm: ShortArray? = null
        val finalGate = CompletableDeferred<VoiceRecognitionResult>()
        var blockFinal = false

        val h = createHarness(
            settings = DuoImeSettings(voiceEngineKind = VoiceEngineKind.OFFLINE, voiceLivePreview = true),
            monotonicClockMs = { clockMs }
        )
        h.controller.setVariant(ChineseVariant.TRADITIONAL)
        h.platform.offline.handler = { req ->
            if (blockFinal) {
                finalGate.await()
            } else {
                clockMs += 150L
                assertTrue(req.pcm16Samples.size >= 6_400 || req.pcm16Samples.size == 800)
                VoiceRecognitionResult(rawText = "<|zh|>干扰测试")
            }
        }

        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        assertEquals(1, h.platform.offline.warmUpCalls)
        val handle = h.audio.handles.last()
        handle.attachSnapshotReader {
            ShortArray(6_400) { 42 }.also { capturedSnapshotPcm = it }
                .let { pcm -> VoiceLiveAudioSnapshot(pcm, totalSamplesCaptured = 300_000, truncatedHead = true) }
        }

        h.audio.progressSink?.invoke(
            VoiceCaptureProgress(1_000L, -18f, 0.7f, speechDetected = true, activeSpeechMs = 400L)
        )
        runCurrent()

        assertEquals(1, h.platform.offline.recognizeCalls)
        assertEquals("… 干擾测试", h.helper.state.value.interimText)
        assertTrue(h.sink.commits.isEmpty())
        assertTrue(capturedSnapshotPcm!!.all { it == 0.toShort() })

        blockFinal = true
        handle.detachSnapshotReader()
        h.audio.completeWithSpeech()
        runCurrent()
        assertEquals(VoicePhase.TRANSCRIBING, h.helper.state.value.phase)
        assertEquals("… 干擾测试", h.helper.state.value.interimText)

        finalGate.complete(VoiceRecognitionResult(rawText = "最终结果"))
        runCurrent()
        assertEquals(VoicePhase.IDLE, h.helper.state.value.phase)
        assertEquals("", h.helper.state.value.interimText)
        assertEquals(listOf("最终结果"), h.sink.commits)

        // Setting toggle OFF suppresses live preview and avoids pre-warm even in offline mode
        h.settings = h.settings.copy(voiceLivePreview = false)
        h.platform.offline.recognizeCalls = 0
        val warmUpsBeforeToggleOff = h.platform.offline.warmUpCalls
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        assertEquals(warmUpsBeforeToggleOff, h.platform.offline.warmUpCalls)
        h.audio.handles.last().attachSnapshotReader {
            VoiceLiveAudioSnapshot(ShortArray(6_400) { 5 }, 6_400, false)
        }
        h.audio.progressSink?.invoke(
            VoiceCaptureProgress(1_500L, -18f, 0.7f, speechDetected = true, activeSpeechMs = 500L)
        )
        runCurrent()
        assertEquals(0, h.platform.offline.recognizeCalls)
        assertEquals("", h.helper.state.value.interimText)
        h.helper.onUiAction(VoiceUiAction.Cancel)
        runCurrent()

        // NO_MODEL during live preview disables preview silently without failing active recording
        h.settings = h.settings.copy(voiceLivePreview = true)
        h.platform.offline.handler = {
            VoiceRecognitionResult(
                rawText = "",
                status = VoiceRecognizerStatus.MODEL_NOT_INSTALLED,
                errorCode = VoiceErrorCode.NO_MODEL
            )
        }
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        h.audio.handles.last().attachSnapshotReader {
            VoiceLiveAudioSnapshot(ShortArray(6_400) { 9 }, 6_400, false)
        }
        h.audio.progressSink?.invoke(
            VoiceCaptureProgress(1_000L, -18f, 0.7f, speechDetected = true, activeSpeechMs = 400L)
        )
        runCurrent()
        assertEquals(1, h.platform.offline.recognizeCalls)
        assertEquals(VoicePhase.RECORDING, h.helper.state.value.phase)
        assertEquals("", h.helper.state.value.interimText)
        clockMs += 2_500L
        h.audio.progressSink?.invoke(
            VoiceCaptureProgress(3_500L, -18f, 0.7f, speechDetected = true, activeSpeechMs = 1_000L)
        )
        runCurrent()
        assertEquals("NO_MODEL must mute further live previews for the turn", 1, h.platform.offline.recognizeCalls)

        // Cancelling mid-pass drops stale in-flight draft cleanly
        val previewGate = CompletableDeferred<VoiceRecognitionResult>()
        h.platform.offline.handler = { previewGate.await() }
        h.helper.onUiAction(VoiceUiAction.Cancel)
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        h.audio.handles.last().attachSnapshotReader {
            VoiceLiveAudioSnapshot(ShortArray(6_400) { 11 }, 6_400, false)
        }
        h.audio.progressSink?.invoke(
            VoiceCaptureProgress(1_200L, -18f, 0.7f, speechDetected = true, activeSpeechMs = 400L)
        )
        runCurrent()
        h.helper.onUiAction(VoiceUiAction.Cancel)
        previewGate.complete(VoiceRecognitionResult(rawText = "过期草稿"))
        runCurrent()
        assertEquals(VoicePhase.IDLE, h.helper.state.value.phase)
        assertEquals("", h.helper.state.value.interimText)
        assertTrue(h.platform.cancelWarmUpCalls >= 1)

        // Online engine NEVER invokes live preview even when voiceLivePreview = true
        val onlineRec = FakeVoiceRecognizer(VoiceEngineKind.ONLINE)
        val hOnline = createHarness(
            settings = DuoImeSettings(voiceEngineKind = VoiceEngineKind.ONLINE, voiceLivePreview = true),
            isOnlineFlavor = true,
            onlineRecognizer = onlineRec
        )
        hOnline.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        hOnline.audio.handles.last().attachSnapshotReader {
            VoiceLiveAudioSnapshot(ShortArray(6_400) { 3 }, 6_400, false)
        }
        hOnline.audio.progressSink?.invoke(
            VoiceCaptureProgress(1_500L, -18f, 0.7f, speechDetected = true, activeSpeechMs = 600L)
        )
        runCurrent()
        assertEquals(0, onlineRec.recognizeCalls)
        assertEquals(0, onlineRec.warmUpCalls)
        assertEquals(0, hOnline.platform.offline.recognizeCalls)
        assertEquals(0, hOnline.platform.offline.warmUpCalls)
        assertEquals("", hOnline.helper.state.value.interimText)

        hOnline.helper.onDestroy()
        hOnline.controller.close()
        h.helper.onDestroy()
        h.controller.close()
    }

    @Test
    fun anytimeVoiceSubmitStopsRecordingCommitsAndDispatchesAction() = runTest {
        val recGate = CompletableDeferred<VoiceRecognitionResult>()
        val h = createHarness(
            settings = DuoImeSettings(voiceEngineKind = VoiceEngineKind.OFFLINE)
        )
        val sendCtx = EditorContext(
            packageName = "dev.example.notes",
            fieldKind = FieldKind.TEXT,
            imeOptions = EditorContext.IME_ACTION_SEND
        )
        h.editorContext = sendCtx
        h.controller.updateEditorContext(sendCtx)
        h.platform.offline.handler = { recGate.await() }

        // 1. Tap Send while RECORDING + double-tap during TRANSCRIBING -> stops capture, commits once, sends ONCE
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        val recHandle = h.audio.handles.last()
        h.helper.onUiAction(VoiceUiAction.SubmitEnter)
        assertTrue("SubmitEnter during RECORDING must request capture stop", recHandle.isStopRequested)

        h.audio.completeWithSpeech()
        runCurrent()
        assertEquals(VoicePhase.TRANSCRIBING, h.helper.state.value.phase)
        h.helper.onUiAction(VoiceUiAction.SubmitEnter)

        recGate.complete(VoiceRecognitionResult(rawText = "明天见"))
        runCurrent()
        assertEquals(
            "SubmitEnter during recording must commit text then perform IME_ACTION_SEND once",
            listOf("commit:明天见", "editorAction:${EditorContext.IME_ACTION_SEND}"),
            h.sink.events
        )
        assertEquals(VoicePhase.IDLE, h.helper.state.value.phase)
        assertNull(h.helper.state.value.lastAutoInsertedText)

        // 2. Tap Send during RECORDING when no speech (< 200ms) -> resets cleanly to IDLE and sends directly
        h.sink.events.clear()
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        h.helper.onUiAction(VoiceUiAction.SubmitEnter)
        h.audio.nextCompletion?.complete(
            VoiceCaptureResult.Completed(ShortArray(100), 80L, VoiceStopReason.USER_STOPPED)
        )
        runCurrent()
        assertEquals(VoicePhase.IDLE, h.helper.state.value.phase)
        assertNull(h.helper.state.value.errorCode)
        assertEquals(listOf("editorAction:${EditorContext.IME_ACTION_SEND}"), h.sink.events)

        // 3. Tap Newline during RECORDING -> commits text and appends "\n"
        h.sink.events.clear()
        h.platform.offline.handler = { VoiceRecognitionResult(rawText = "第一行") }
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        h.helper.onUiAction(VoiceUiAction.SubmitNewline)
        h.audio.completeWithSpeech()
        runCurrent()
        assertEquals(listOf("commit:第一行", "commit:\n"), h.sink.events)

        h.helper.onDestroy()
        h.controller.close()
    }

    @Test
    fun anytimeVoiceSubmitHandlesPolishingBufferedKeysAndFailuresSafely() = runTest {
        val h = createHarness(
            settings = DuoImeSettings(voiceEngineKind = VoiceEngineKind.OFFLINE)
        )
        val sendCtx = EditorContext(
            packageName = "dev.example.notes",
            fieldKind = FieldKind.TEXT,
            imeOptions = EditorContext.IME_ACTION_SEND
        )
        h.editorContext = sendCtx
        h.controller.updateEditorContext(sendCtx)

        // 1. Hard recognition error clears queued SubmitEnter WITHOUT sending, while flushing buffered typing keys
        h.sink.events.clear()
        h.platform.offline.handler = {
            VoiceRecognitionResult(rawText = "", errorCode = VoiceErrorCode.RECOGNITION_FAILED)
        }
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        h.helper.onUiAction(VoiceUiAction.SubmitEnter)
        h.helper.onUiAction(VoiceUiAction.BufferKeyWhileBusy(KeyAction.Text("a")))
        h.audio.completeWithSpeech()
        runCurrent()
        assertEquals(VoicePhase.ERROR, h.helper.state.value.phase)
        assertEquals(listOf("commit:a"), h.sink.events)

        h.helper.onDestroy()
        h.controller.close()

        // 2. Tap Send while POLISHING waits for polish result then commits polished text + sends
        val polishGate = CompletableDeferred<VoicePolishResult>()
        val hPolish = createHarness(
            settings = DuoImeSettings(
                voiceEngineKind = VoiceEngineKind.ONLINE,
                voicePolishPreset = VoicePolishPreset.CLEAN
            ),
            isOnlineFlavor = true,
            onlineRecognizer = FakeVoiceRecognizer(VoiceEngineKind.ONLINE).apply {
                handler = { VoiceRecognitionResult(rawText = "那个你好") }
            },
            polisher = FakePolisher { polishGate.await() }
        )
        hPolish.editorContext = sendCtx
        hPolish.controller.updateEditorContext(sendCtx)
        hPolish.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        hPolish.audio.completeWithSpeech()
        runCurrent()
        assertEquals(VoicePhase.POLISHING, hPolish.helper.state.value.phase)
        hPolish.helper.onUiAction(VoiceUiAction.SubmitEnter)
        polishGate.complete(VoicePolishResult(polishedText = "你好。", targetVariantApplied = true))
        runCurrent()
        assertEquals(
            listOf("commit:你好", "editorAction:${EditorContext.IME_ACTION_SEND}"),
            hPolish.sink.events
        )
        assertEquals(VoicePhase.IDLE, hPolish.helper.state.value.phase)

        hPolish.helper.onDestroy()
        hPolish.controller.close()
    }

    @Test
    fun emptyCaptureSubmitIsFencedAtActorExecutionAndLockoutBlocksSubmit() = runTest {
        val h = createHarness(
            settings = DuoImeSettings(voiceEngineKind = VoiceEngineKind.OFFLINE)
        )
        val sendCtx = EditorContext(
            packageName = "dev.example.notes",
            fieldKind = FieldKind.TEXT,
            imeOptions = EditorContext.IME_ACTION_SEND
        )
        h.editorContext = sendCtx
        h.controller.updateEditorContext(sendCtx)
        h.platform.offline.handler = { VoiceRecognitionResult(rawText = "") }

        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        h.helper.onUiAction(VoiceUiAction.SubmitEnter)
        var prevPhase = h.helper.state.value.phase
        val raceJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            h.helper.state.collect { state ->
                if (prevPhase == VoicePhase.TRANSCRIBING && state.phase == VoicePhase.IDLE) {
                    h.sessionToken = 2L
                }
                prevPhase = state.phase
            }
        }
        h.audio.completeWithSpeech()
        runCurrent()
        raceJob.cancel()
        assertTrue("Stale empty-capture Send must be fenced at actor execution time", h.sink.events.isEmpty())

        // Incognito lockout blocks SubmitEnter and SubmitNewline in VoiceImeSessionHelper
        h.sink.events.clear()
        h.controller.setIncognito(true)
        runCurrent()
        assertEquals(VoiceLockoutReason.INCOGNITO, h.helper.state.value.lockoutReason)
        h.helper.onUiAction(VoiceUiAction.SubmitEnter)
        h.helper.onUiAction(VoiceUiAction.SubmitNewline)
        runCurrent()
        assertTrue("Incognito lockout must block SubmitEnter/SubmitNewline", h.sink.events.isEmpty())

        h.controller.setIncognito(false)
        val pwCtx = EditorContext(
            packageName = "dev.example.auth",
            isPassword = true,
            fieldKind = FieldKind.PASSWORD,
            imeOptions = EditorContext.IME_ACTION_SEND
        )
        h.editorContext = pwCtx
        h.controller.updateEditorContext(pwCtx)
        runCurrent()
        assertEquals(VoiceLockoutReason.NONE, h.helper.state.value.lockoutReason)

        val termCtx = EditorContext(
            packageName = "com.custom.ssh",
            fieldKind = FieldKind.TERMINAL
        )
        h.editorContext = termCtx
        h.controller.updateEditorContext(termCtx)
        runCurrent()
        assertEquals(VoiceLockoutReason.NONE, h.helper.state.value.lockoutReason)

        h.sink.events.clear()
        val hostDisabledCtx = EditorContext(
            packageName = "dev.example.bank",
            extension = ExtensionConfig(allowVoice = false)
        )
        h.editorContext = hostDisabledCtx
        h.controller.updateEditorContext(hostDisabledCtx)
        runCurrent()
        assertEquals(VoiceLockoutReason.HOST_DISABLED, h.helper.state.value.lockoutReason)
        h.helper.onUiAction(VoiceUiAction.SubmitEnter)
        h.helper.onUiAction(VoiceUiAction.SubmitNewline)
        runCurrent()
        assertTrue("Host lockout must block SubmitEnter/SubmitNewline", h.sink.events.isEmpty())

        h.helper.onDestroy()
        h.controller.close()
    }
}
