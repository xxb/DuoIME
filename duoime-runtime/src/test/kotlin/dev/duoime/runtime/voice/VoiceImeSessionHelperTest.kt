// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.voice

import android.content.ComponentCallbacks2
import dev.duoime.core.engine.InputSink
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.SinkCapabilities
import dev.duoime.core.protocol.ExtensionConfig
import dev.duoime.core.voice.VoiceEngineKind
import dev.duoime.core.voice.VoiceErrorCode
import dev.duoime.core.voice.VoiceLanguageHint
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
import kotlinx.coroutines.test.advanceUntilIdle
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
        override fun commitText(text: CharSequence) {
            commits += text.toString()
        }
        override fun commitTextConfirmed(text: CharSequence): Boolean {
            commits += text.toString()
            return true
        }
        override fun setComposing(text: CharSequence?) = Unit
        override fun deleteBackward(count: Int) = Unit
        override fun sendKey(keyCode: Int, metaState: Int) = Unit
        override fun performEditorAction(action: Int) = Unit
    }

    private class FakeAudioCapture : VoiceAudioCapture {
        var nextCompletion: CompletableDeferred<VoiceCaptureResult>? = null
        var lastPcm: ShortArray? = null
        var recordCalls: Int = 0

        override suspend fun record(
            handle: VoiceCaptureHandle,
            autoStopOnSilence: () -> Boolean,
            isPushToTalk: () -> Boolean,
            onProgress: (VoiceCaptureProgress) -> Unit
        ): VoiceCaptureResult {
            recordCalls++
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
        override fun persistQuickSelection(
            engineKind: VoiceEngineKind?,
            languageHint: VoiceLanguageHint?,
            polishPreset: VoicePolishPreset?
        ) = Unit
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
        val helper: VoiceImeSessionHelper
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
        val helper = VoiceImeSessionHelper(
            scope = this,
            controller = controller,
            audioCapture = audio,
            platform = platform,
            callbacks = VoiceSessionCallbacks(
                settingsProvider = { settings },
                editorContextProvider = { editorContext },
                currentEditorSessionProvider = { 1L },
                isInputViewActiveProvider = { true },
                s2tTransform = { it },
                computeDispatcher = dispatcher,
                permissionChannel = channel
            ),
            mainDispatcher = dispatcher
        )
        helper.start()
        advanceUntilIdle()
        return TestHarness(controller, sink, audio, platform, channel, helper)
    }

    @Test
    fun recordsTranscribesAutoInsertsWipesPcmAndHandlesMutationGate() = runTest {
        val h = createHarness()
        h.controller.openPanel(KeyboardPanel.VOICE)
        advanceUntilIdle()
        assertEquals(VoicePhase.RECORDING, h.helper.state.value.phase)

        val pcm = h.audio.complete()
        advanceUntilIdle()
        assertEquals(listOf("你好世界"), h.sink.commits)
        assertTrue(pcm.all { it == 0.toShort() })
        assertEquals("你好世界", h.helper.state.value.lastAutoInsertedText)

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
    fun lockoutPermissionIsolationPolishFallbackAndTrimMemoryWorkCleanly() = runTest {
        // Host-disabled voice lockout blocks recording
        val locked = createHarness(
            editorContext = EditorContext(
                packageName = "dev.example.auth",
                fieldKind = FieldKind.TEXT,
                extension = ExtensionConfig(allowVoice = false)
            )
        )
        locked.controller.openPanel(KeyboardPanel.VOICE)
        advanceUntilIdle()
        assertEquals(VoiceLockoutReason.HOST_DISABLED, locked.helper.state.value.lockoutReason)
        assertEquals(0, locked.audio.recordCalls)
        locked.helper.close()
        locked.controller.close()

        // Two helpers with independent permission channels do not cross-deliver outcomes
        val h1 = createHarness(hasPermission = false)
        val h2 = createHarness(hasPermission = false)
        h1.controller.openPanel(KeyboardPanel.VOICE)
        h2.controller.openPanel(KeyboardPanel.VOICE)
        advanceUntilIdle()
        h1.platform.hasPermission = true
        h1.permissionChannel.deliver(VoicePermissionOutcome.Granted)
        advanceUntilIdle()
        assertEquals(VoicePhase.RECORDING, h1.helper.state.value.phase)
        assertEquals(VoicePhase.ERROR, h2.helper.state.value.phase)
        h1.helper.abortActiveSession(clearUndo = true)
        h1.helper.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        assertEquals(1, h1.platform.unloadCalls)
        h1.helper.close()
        h2.helper.close()
        h1.controller.close()
        h2.controller.close()

        // Online polish fallback delivers raw preview cleanly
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
        polished.controller.openPanel(KeyboardPanel.VOICE)
        advanceUntilIdle()
        polished.audio.complete()
        advanceUntilIdle()
        assertEquals(VoicePhase.PREVIEW, polished.helper.state.value.phase)
        assertEquals("你好世界", polished.helper.state.value.rawText)
        assertNull(polished.helper.state.value.polishedText)
        assertTrue(polished.helper.state.value.polishFellBackNotice)
        polished.helper.close()
        polished.controller.close()
    }
}
