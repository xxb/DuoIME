// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.voice

import android.content.ComponentCallbacks2
import dev.duoime.core.engine.InputSink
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
import dev.duoime.runtime.settings.DuoImeSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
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
        override fun commitText(text: CharSequence) {
            commits += text.toString()
            events += "commit:$text"
        }
        override fun commitTextConfirmed(text: CharSequence): Boolean {
            commits += text.toString()
            events += "commit:$text"
            return true
        }
        override fun setComposing(text: CharSequence?) = Unit
        override fun deleteBackward(count: Int) = Unit
        override fun sendKey(keyCode: Int, metaState: Int) {
            events += "key:$keyCode:$metaState"
        }
        override fun performEditorAction(action: Int) {
            events += "editorAction:$action"
        }
    }

    private class FakeAudioCapture : VoiceAudioCapture {
        var nextCompletion: CompletableDeferred<VoiceCaptureResult>? = null
        var lastPcm: ShortArray? = null
        var recordCalls: Int = 0
        var lastIsPushToTalk: Boolean = false

        override suspend fun record(
            handle: VoiceCaptureHandle,
            autoStopOnSilence: () -> Boolean,
            isPushToTalk: () -> Boolean,
            onProgress: (VoiceCaptureProgress) -> Unit
        ): VoiceCaptureResult {
            recordCalls++
            lastIsPushToTalk = isPushToTalk()
            val deferred = CompletableDeferred<VoiceCaptureResult>()
            nextCompletion = deferred
            return deferred.await()
        }

        fun complete(durationMs: Long = 1_200L): ShortArray {
            val pcm = ShortArray(800) { 1024 }
            lastPcm = pcm
            nextCompletion!!.complete(VoiceCaptureResult.Completed(pcm, durationMs, VoiceStopReason.USER_STOPPED))
            return pcm
        }
    }

    private class StubRecognizer(
        override val kind: VoiceEngineKind = VoiceEngineKind.OFFLINE,
        var nextText: String = "你好世界"
    ) : VoiceRecognizer {
        override val status: VoiceRecognizerStatus = VoiceRecognizerStatus.READY
        override suspend fun recognize(request: VoiceRecognitionRequest): VoiceRecognitionResult =
            VoiceRecognitionResult(rawText = nextText, status = VoiceRecognizerStatus.READY)
        override fun reloadModel(): VoiceRecognizerStatus = status
        override fun unloadSession() = Unit
        override fun close() = Unit
    }

    private class FakePlatform(
        override val isOnlineFlavor: Boolean = false,
        var hasPermission: Boolean = true,
        val offline: StubRecognizer = StubRecognizer(),
        private val polisher: VoiceTextPolisher? = null
    ) : VoiceSessionPlatform {
        override val canOpenSettings: Boolean = true
        var permissionRequests: Int = 0
        var unloadCalls: Int = 0
        var reloadCalls: Int = 0
        var closed: Boolean = false

        override fun hasRecordAudioPermission(): Boolean = hasPermission
        override fun launchPermissionRequest(hadPriorPrompt: Boolean) {
            permissionRequests++
        }
        override fun openAppPermissionSettings() = Unit
        override fun openVoiceSettings() = Unit
        override fun resolveEffectiveEngine(requested: VoiceEngineKind): VoiceEngineKind =
            if (isOnlineFlavor) requested else VoiceEngineKind.OFFLINE
        override fun resolveEffectivePolishPreset(requested: VoicePolishPreset): VoicePolishPreset =
            if (isOnlineFlavor) requested else VoicePolishPreset.OFF
        override fun offlineRecognizer(): VoiceRecognizer = offline
        override fun onlineRecognizer(settings: DuoImeSettings): VoiceRecognizer? = null
        override fun textPolisher(settings: DuoImeSettings): VoiceTextPolisher? = polisher
        override fun unloadOfflineSessionIfLoaded() {
            unloadCalls++
        }
        override fun reloadOfflineModel(): VoiceRecognizerStatus {
            reloadCalls++
            return VoiceRecognizerStatus.READY
        }
        override fun closeResources() {
            closed = true
        }
    }

    private class TestHarness(
        val controller: KeyboardController,
        val sink: RecordingSink,
        val audio: FakeAudioCapture,
        val platform: FakePlatform,
        val permissionChannel: VoicePermissionChannel,
        val helper: VoiceImeSessionHelper,
        var sessionToken: Long = 1L
    )

    private fun TestScope.createHarness(
        settings: DuoImeSettings = DuoImeSettings(),
        isOnlineFlavor: Boolean = false,
        hasPermission: Boolean = true,
        editorContext: EditorContext = EditorContext(packageName = "dev.example.app", fieldKind = FieldKind.TEXT),
        polisher: VoiceTextPolisher? = null
    ): TestHarness {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        controller.attachSink(sink)
        controller.updateEditorContext(editorContext)
        val audio = FakeAudioCapture()
        val platform = FakePlatform(isOnlineFlavor = isOnlineFlavor, hasPermission = hasPermission, polisher = polisher)
        val channel = VoicePermissionChannel()
        var harnessRef: TestHarness? = null
        val helper = VoiceImeSessionHelper(
            scope = this,
            controller = controller,
            audioCapture = audio,
            platform = platform,
            callbacks = VoiceSessionCallbacks(
                settingsProvider = { settings },
                editorContextProvider = { editorContext },
                currentEditorSessionProvider = { harnessRef?.sessionToken ?: 1L },
                isInputViewActiveProvider = { true },
                s2tTransform = { it },
                computeDispatcher = dispatcher,
                permissionChannel = channel
            ),
            mainDispatcher = dispatcher
        )
        val harness = TestHarness(controller, sink, audio, platform, channel, helper)
        harnessRef = harness
        helper.start()
        advanceUntilIdle()
        return harness
    }

    @Test
    fun recordsInlineTranscribesAutoInsertsWipesPcmAndHandlesMutationGate() = runTest {
        val h = createHarness()
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        assertEquals(VoicePhase.RECORDING, h.helper.state.value.phase)
        assertFalse(h.audio.lastIsPushToTalk)
        assertEquals(KeyboardPanel.PRIMARY, h.controller.uiState.value.derived.panel)

        val pcm = h.audio.complete()
        runCurrent()
        advanceTimeBy(100L)
        runCurrent()
        assertEquals(listOf("你好世界"), h.sink.commits)
        assertTrue(pcm.all { it == 0.toShort() })
        assertEquals("你好世界", h.helper.state.value.lastAutoInsertedText)

        // Undo banner auto-dismisses after UNDO_BANNER_TIMEOUT_MS
        advanceTimeBy(VoiceImeSessionHelper.UNDO_BANNER_TIMEOUT_MS)
        runCurrent()
        assertNull(h.helper.state.value.lastAutoInsertedText)

        // Offline model mutation gate blocks offline recording while active and clears afterward
        assertTrue(h.helper.beginOfflineModelMutation())
        assertTrue(h.helper.isOfflineModelMutationInProgress())
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        assertEquals(VoiceErrorCode.RECOGNITION_FAILED, h.helper.state.value.errorCode)
        h.helper.endOfflineModelMutation()
        assertFalse(h.helper.isOfflineModelMutationInProgress())
        h.helper.onOfflineModelChanged()
        assertEquals(1, h.platform.reloadCalls)

        h.helper.close()
        assertTrue(h.platform.closed)
        h.controller.close()
    }

    @Suppress("DEPRECATION")
    @Test
    fun lockoutPermissionIsolationPolishDirectCommitAndTrimMemoryWorkCleanly() = runTest {
        // Host-disabled voice lockout blocks recording
        val locked = createHarness(
            editorContext = EditorContext(
                packageName = "dev.example.auth",
                fieldKind = FieldKind.TEXT,
                extension = ExtensionConfig(allowVoice = false)
            )
        )
        locked.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        assertEquals(VoiceLockoutReason.HOST_DISABLED, locked.helper.state.value.lockoutReason)
        assertEquals(0, locked.audio.recordCalls)
        locked.helper.close()
        locked.controller.close()

        // Spacebar PTT without permission shows inline error without launching permission prompt mid-hold
        val pttNoPerm = createHarness(hasPermission = false)
        pttNoPerm.helper.onUiAction(VoiceUiAction.StartPushToTalk)
        runCurrent()
        assertEquals(VoicePhase.ERROR, pttNoPerm.helper.state.value.phase)
        assertEquals(VoiceErrorCode.NO_PERMISSION, pttNoPerm.helper.state.value.errorCode)
        assertEquals(0, pttNoPerm.platform.permissionRequests)
        pttNoPerm.helper.close()
        pttNoPerm.controller.close()

        // Two helpers with independent permission channels show ready hint on grant without auto-starting
        val h1 = createHarness(hasPermission = false)
        val h2 = createHarness(hasPermission = false)
        h1.helper.onUiAction(VoiceUiAction.StartRecording)
        h2.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        assertEquals(1, h1.platform.permissionRequests)
        h1.platform.hasPermission = true
        h1.permissionChannel.deliver(VoicePermissionOutcome.Granted)
        runCurrent()
        assertEquals(VoicePhase.IDLE, h1.helper.state.value.phase)
        assertTrue(h1.helper.state.value.permissionGrantedNotice)
        assertEquals(0, h1.audio.recordCalls)
        assertEquals(VoicePhase.ERROR, h2.helper.state.value.phase)
        h1.helper.abortActiveSession(clearUndo = true)
        h1.helper.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        assertEquals(1, h1.platform.unloadCalls)
        h1.helper.close()
        h2.helper.close()
        h1.controller.close()
        h2.controller.close()

        // Online polish fallback commits raw directly without entering PREVIEW
        val failingPolisher = object : VoiceTextPolisher {
            override suspend fun polish(request: VoicePolishRequest): VoicePolishResult = VoicePolishResult(
                polishedText = null,
                targetVariantApplied = false,
                fellBackToRaw = true,
                errorCode = VoiceErrorCode.NETWORK_ERROR,
                errorDetail = "timeout"
            )
        }
        val polished = createHarness(
            settings = DuoImeSettings(voicePolishPreset = VoicePolishPreset.CLEAN),
            isOnlineFlavor = true,
            polisher = failingPolisher
        )
        polished.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        polished.audio.complete()
        runCurrent()
        assertEquals(VoicePhase.IDLE, polished.helper.state.value.phase)
        assertEquals(listOf("你好世界"), polished.sink.commits)
        assertEquals("你好世界", polished.helper.state.value.lastAutoInsertedText)
        polished.helper.close()
        polished.controller.close()
    }

    @Test
    fun busyTypingQueuePreservesStrictOrderAndDropsOnSessionChange() = runTest {
        val h = createHarness()
        h.helper.onUiAction(VoiceUiAction.StartPushToTalk)
        runCurrent()
        assertTrue(h.audio.lastIsPushToTalk)
        assertTrue(h.helper.state.value.isPushToTalkActive)

        // User types while voice is still recording/transcribing -> stops & buffers keys
        h.helper.onUiAction(VoiceUiAction.BufferKeyWhileBusy(KeyAction.Text("!")))
        h.helper.onUiAction(VoiceUiAction.BufferKeyWhileBusy(KeyAction.Text("?")))
        h.audio.complete()
        runCurrent()
        assertEquals(listOf("你好世界", "!", "?"), h.sink.commits)
        // Undo banner suppressed because user already typed after voice text
        assertNull(h.helper.state.value.lastAutoInsertedText)

        // Session change drops buffered keys without leaking into new editor
        h.sink.commits.clear()
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        h.helper.onUiAction(VoiceUiAction.BufferKeyWhileBusy(KeyAction.Text("x")))
        h.sessionToken = 2L
        h.helper.abortActiveSession(clearUndo = true)
        runCurrent()
        assertTrue(h.sink.commits.isEmpty())

        h.helper.close()
        h.controller.close()
    }

    @Test
    fun drawerOpenAndPanelSwitchAbortActiveRecording() = runTest {
        val h = createHarness()
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        assertEquals(VoicePhase.RECORDING, h.helper.state.value.phase)

        h.controller.toggleDrawer()
        runCurrent()
        assertEquals(VoicePhase.IDLE, h.helper.state.value.phase)

        // Starting recording while drawer is open closes drawer automatically
        assertTrue(h.controller.uiState.value.derived.drawerOpen)
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        assertFalse(h.controller.uiState.value.derived.drawerOpen)
        assertEquals(VoicePhase.RECORDING, h.helper.state.value.phase)

        // Switching to SYMBOL panel aborts recording cleanly
        h.controller.openPanel(KeyboardPanel.SYMBOL)
        runCurrent()
        assertEquals(VoicePhase.IDLE, h.helper.state.value.phase)

        h.helper.close()
        h.controller.close()
    }

    @Test
    fun bufferedKeysFlushBeforePendingSubmitEnterAndRespectActorSessionFence() = runTest {
        val sendCtx = EditorContext(
            packageName = "dev.example.chat",
            fieldKind = FieldKind.TEXT,
            imeOptions = EditorContext.IME_ACTION_SEND
        )
        val polishGate = CompletableDeferred<VoicePolishResult>()
        val h = createHarness(
            settings = DuoImeSettings(voicePolishPreset = VoicePolishPreset.CLEAN),
            isOnlineFlavor = true,
            editorContext = sendCtx,
            polisher = object : VoiceTextPolisher {
                override suspend fun polish(request: VoicePolishRequest): VoicePolishResult = polishGate.await()
            }
        )

        // Dictate -> type punctuation -> press Send during POLISHING -> commit order is voice, "!", SEND
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        h.audio.complete()
        runCurrent()
        assertEquals(VoicePhase.POLISHING, h.helper.state.value.phase)

        h.helper.onUiAction(VoiceUiAction.BufferKeyWhileBusy(KeyAction.Text("!")))
        h.helper.onUiAction(VoiceUiAction.SubmitEnter)
        polishGate.complete(VoicePolishResult(polishedText = "你好世界", targetVariantApplied = true))
        runCurrent()
        assertEquals(
            listOf("commit:你好世界", "commit:!", "editorAction:${EditorContext.IME_ACTION_SEND}"),
            h.sink.events
        )

        // Empty/too-short capture with buffered keys + pending Send flushes keys BEFORE SEND
        h.sink.events.clear()
        h.helper.onUiAction(VoiceUiAction.StartRecording)
        runCurrent()
        h.helper.onUiAction(VoiceUiAction.BufferKeyWhileBusy(KeyAction.Text("ok")))
        h.helper.onUiAction(VoiceUiAction.SubmitEnter)
        h.audio.complete(durationMs = 80L)
        runCurrent()
        assertEquals(
            listOf("commit:ok", "editorAction:${EditorContext.IME_ACTION_SEND}"),
            h.sink.events
        )

        // Mutation gate releases depth cleanly even when abort callback throws non-cancellation error
        val gate = VoiceOfflineMutationGate(h.platform, StandardTestDispatcher(testScheduler))
        var threw = false
        try {
            gate.begin(timeoutMs = 1_000L) { error("boom") }
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
        assertFalse("Mutation gate must not stay stuck after throw", gate.isInProgress())

        h.helper.close()
        h.controller.close()
    }
}
