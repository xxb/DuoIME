// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime

import dev.duoime.core.engine.InputSink
import dev.duoime.core.handwriting.HandwritingCandidate
import dev.duoime.core.handwriting.HandwritingRecognizer
import dev.duoime.core.handwriting.HandwritingRequest
import dev.duoime.core.handwriting.HandwritingResult
import dev.duoime.core.handwriting.HandwritingStatus
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.GamepadKeymap
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.core.model.Language
import dev.duoime.core.model.SinkCapabilities
import dev.duoime.core.sketch.SketchPoint
import dev.duoime.engine.lite.LiteInputEngine
import dev.duoime.runtime.clipboard.ClipCandidate
import dev.duoime.runtime.clipboard.ClipboardHistoryStore
import dev.duoime.runtime.clipboard.InMemoryClipSignatureStore
import dev.duoime.runtime.clipboard.extractClipSignature
import dev.duoime.runtime.download.DuoImeModelDownloadCapabilities
import dev.duoime.runtime.engine.DuoImeEngineSessionFactory
import dev.duoime.runtime.handwriting.HandwritingWorkspaceCoordinator
import dev.duoime.runtime.handwriting.HandwritingWorkspaceCoordinatorConfig
import dev.duoime.runtime.rime.RimeWorkspaceCoordinator
import dev.duoime.runtime.rime.RimeWorkspaceCoordinatorConfig
import dev.duoime.runtime.settings.AppLanguage
import dev.duoime.runtime.settings.DuoImeSettings
import dev.duoime.runtime.settings.DuoImeSettingsStore
import dev.duoime.runtime.settings.EngineBackend
import dev.duoime.runtime.voice.DuoImeVoiceCapabilities
import dev.duoime.runtime.voice.VoicePermissionChannel
import dev.duoime.runtime.voice.VoiceWorkspaceCoordinator
import dev.duoime.runtime.voice.VoiceWorkspaceCoordinatorConfig
import dev.duoime.ui.sketch.SketchBoardState
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class HostWiringParityTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private class InMemorySettingsStore(initial: DuoImeSettings = DuoImeSettings()) : DuoImeSettingsStore {
        private var state = initial
        private val listeners = mutableListOf<(DuoImeSettings) -> Unit>()

        override fun load(): DuoImeSettings = state

        override fun save(settings: DuoImeSettings) {
            state = settings
            listeners.toList().forEach { it(settings) }
        }

        override fun observe(onChanged: (DuoImeSettings) -> Unit): AutoCloseable {
            listeners += onChanged
            return AutoCloseable { listeners -= onChanged }
        }
    }

    private class RecordingSink : InputSink {
        override val capabilities: SinkCapabilities = SinkCapabilities.STANDARD_IME
        val committed = mutableListOf<String>()

        override fun commitText(text: CharSequence) {
            committed += text.toString()
        }

        override fun setComposing(text: CharSequence?) = Unit

        override fun deleteBackward(count: Int) = Unit

        override fun sendKey(keyCode: Int, metaState: Int) = Unit

        override fun performEditorAction(action: Int) = Unit
    }

    private class FakeHandwritingRecognizer(
        private val onRecognize: suspend (HandwritingRequest) -> HandwritingResult
    ) : HandwritingRecognizer {
        override val status: HandwritingStatus = HandwritingStatus.READY

        override suspend fun recognize(request: HandwritingRequest): HandwritingResult = onRecognize(request)

        override fun reloadModel(): HandwritingStatus = HandwritingStatus.READY

        override fun close() = Unit
    }

    private fun buildRuntime(
        runtimeScope: CoroutineScope,
        dispatcher: CoroutineDispatcher,
        initialSettings: DuoImeSettings = DuoImeSettings(engineBackend = EngineBackend.LITE),
        recognizerFactory: (() -> HandwritingRecognizer)? = null
    ): DuoImeRuntime {
        val wsRoot = File(tempFolder.root, "rime_ws_${System.nanoTime()}").apply { mkdirs() }
        val clipFile = File(tempFolder.root, "clip_${System.nanoTime()}.json")
        val settingsStore = InMemorySettingsStore(initialSettings)
        val sigStore = InMemoryClipSignatureStore()
        var nowMillis = 1_000L
        val clipboardStore = ClipboardHistoryStore(
            storageFile = clipFile,
            clockMillis = {
                nowMillis += 10L
                nowMillis
            }
        )
        val sessionFactory = DuoImeEngineSessionFactory(
            rimeEngineCreator = { LiteInputEngine.createDefault() },
            liteEngineFactory = { LiteInputEngine.createDefault() },
            ioDispatcher = dispatcher
        )
        val rimeWorkspace = RimeWorkspaceCoordinator(
            RimeWorkspaceCoordinatorConfig(
                appContext = null,
                settingsStore = settingsStore,
                distributionVersion = "1.0.0-test",
                workspaceRoot = wsRoot,
                coordinatorScope = runtimeScope,
                ownsScope = false,
                engineSessionFactory = sessionFactory
            )
        )
        val hwWorkspace = HandwritingWorkspaceCoordinator(
            HandwritingWorkspaceCoordinatorConfig(
                appContext = null,
                coordinatorScope = runtimeScope,
                ownsScope = false,
                recognizerFactory = recognizerFactory ?: {
                    FakeHandwritingRecognizer { HandwritingResult(emptyList(), HandwritingStatus.READY) }
                }
            )
        )
        val voicePermissionChannel = VoicePermissionChannel()
        val voiceWorkspace = VoiceWorkspaceCoordinator(
            VoiceWorkspaceCoordinatorConfig(
                appContext = null,
                coordinatorScope = runtimeScope,
                ownsScope = false
            )
        )
        return DuoImeRuntime(
            DuoImeRuntimeComponents(
                appContext = null,
                config = DuoImeRuntimeConfig(
                    distributionVersion = "1.0.0-test",
                    rimeWorkspaceRoot = wsRoot,
                    clipboardStorageFile = clipFile,
                    voiceCapabilities = DuoImeVoiceCapabilities(),
                    modelDownloadCapabilities = DuoImeModelDownloadCapabilities()
                ),
                settingsStore = settingsStore,
                clipboardStore = clipboardStore,
                clipSignatureStore = sigStore,
                engineSessionFactory = sessionFactory,
                rimeWorkspace = rimeWorkspace,
                handwritingWorkspace = hwWorkspace,
                voicePermissionChannel = voicePermissionChannel,
                voiceWorkspace = voiceWorkspace,
                runtimeScope = runtimeScope,
                ownsScope = false
            )
        )
    }

    @Test
    fun createKeyboardControllerAutoWiresAllPersistenceAndClipboardCallbacksWithoutHostBoilerplate() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val runtimeScope = CoroutineScope(SupervisorJob() + dispatcher)
        val initialSettings = DuoImeSettings(
            engineBackend = EngineBackend.LITE,
            preferredLanguage = Language.CHINESE,
            chineseScheme = ChineseScheme.PINYIN_26,
            heightFraction = 0.75f,
            postureSchemes = mapOf(DuoImePostureKeys.PORTRAIT to ChineseScheme.PINYIN_26),
            symbolUsageCounts = mapOf("：" to 2)
        )
        val runtime = buildRuntime(runtimeScope, dispatcher, initialSettings)
        val externalBoard = SketchBoardState()
        val sink = RecordingSink()
        val observedPrefs = mutableListOf<KeyboardPrefs>()
        val observedPostures = mutableListOf<Pair<String, ChineseScheme>>()
        val observedSymbols = mutableListOf<String>()
        val observedHeights = mutableListOf<Float>()

        val controller = runtime.createKeyboardController(
            scope = this,
            sessionConfig = KeyboardSessionConfig(
                initialSettings = initialSettings,
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                initialOverlayMode = true,
                initialPostureKey = DuoImePostureKeys.PORTRAIT,
                languageMemoryKey = "host.terminal",
                externalWhiteboardBoard = externalBoard,
                gamepadKeymap = GamepadKeymap.NONE,
                hostCallbacks = dev.duoime.embed.KeyboardHostCallbacks(
                    onPrefsChanged = { observedPrefs += it },
                    onPostureSchemeChanged = { k, s -> observedPostures += k to s },
                    onSymbolUsed = { observedSymbols += it },
                    onHeightFractionChanged = { observedHeights += it }
                )
            )
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        // 1) Host customization hooks forwarded cleanly
        assertSame(externalBoard, controller.whiteboardBoardState)
        assertNotSame(externalBoard, controller.handwritingBoardState)
        assertEquals(GamepadKeymap.NONE, controller.gamepadKeymap)
        assertTrue(controller.uiState.value.isOverlayMode)
        assertEquals(DuoImePostureKeys.PORTRAIT, controller.uiState.value.activePostureKey)
        assertEquals(mapOf("：" to 2), controller.uiState.value.symbolUsageCounts)

        // 2) KeyboardPrefs auto-persisted + observer notified
        controller.setIncludeNumberRow(true)
        advanceUntilIdle()
        assertTrue(runtime.settingsStore.load().includeNumberRow)
        assertEquals(1, observedPrefs.size)
        assertTrue(observedPrefs.single().includeNumberRow)

        // 3) Per-posture scheme auto-persisted without mutating global chineseScheme
        controller.setChineseScheme(ChineseScheme.PINYIN_T9)
        advanceUntilIdle()
        assertEquals(ChineseScheme.PINYIN_T9, runtime.settingsStore.load().postureSchemes[DuoImePostureKeys.PORTRAIT])
        assertEquals(ChineseScheme.PINYIN_26, runtime.settingsStore.load().chineseScheme)
        assertEquals(listOf(DuoImePostureKeys.PORTRAIT to ChineseScheme.PINYIN_T9), observedPostures)

        // 4) Symbol usage auto-persisted
        controller.dispatchKeyAction(KeyAction.Text("："))
        advanceUntilIdle()
        assertEquals(3, runtime.settingsStore.load().symbolUsageCounts["："])
        assertEquals(listOf("："), observedSymbols)

        // 5) Height fraction auto-persisted
        controller.dispatchKeyAction(KeyAction.SetHeightFraction(0.90f, persist = true))
        advanceUntilIdle()
        assertEquals(0.90f, runtime.settingsStore.load().heightFraction, 0.001f)
        assertEquals(listOf(0.90f), observedHeights)

        // 6) Clipboard pin, direct paste, delete, clear all auto-wired into runtime.clipboardStore
        runtime.clipboardStore.addClip("alpha")
        val alphaId = runtime.clipboardStore.entries.value.first { it.text == "alpha" }.id
        controller.updateClipboardState(runtime.clipboardStore.entries.value, recordingEnabled = true)
        advanceUntilIdle()

        controller.dispatchKeyAction(KeyAction.ToggleClipboardPin(alphaId))
        advanceUntilIdle()
        assertTrue(runtime.clipboardStore.entries.value.first { it.id == alphaId }.pinned)

        runtime.clipboardStore.addClip("beta")
        val betaId = runtime.clipboardStore.entries.value.first { it.text == "beta" }.id
        controller.updateClipboardState(runtime.clipboardStore.entries.value, recordingEnabled = true)
        advanceUntilIdle()

        sink.committed.clear()
        controller.dispatchKeyAction(KeyAction.PasteLatestClipboard)
        advanceUntilIdle()
        assertEquals(listOf("beta"), sink.committed)

        controller.dispatchKeyAction(KeyAction.DeleteClipboardEntry(betaId))
        advanceUntilIdle()
        assertEquals(listOf("alpha"), runtime.clipboardStore.entries.value.map { it.text })

        runtime.clipboardStore.addClip("gamma")
        controller.dispatchKeyAction(KeyAction.ClearClipboard(includePinned = false))
        advanceUntilIdle()
        assertEquals(listOf("alpha"), runtime.clipboardStore.entries.value.map { it.text })

        controller.dispatchKeyAction(KeyAction.ClearClipboard(includePinned = true))
        advanceUntilIdle()
        assertTrue(runtime.clipboardStore.entries.value.isEmpty())

        // 7) deleteClipboardEntry pure-JVM overload suppresses active clip signature
        runtime.clipboardStore.addClip("secret-clip")
        val secretId = runtime.clipboardStore.entries.value.single().id
        val liveClip = ClipCandidate("secret-clip", isSensitive = false, timestampMillis = 42L)
        assertTrue(runtime.deleteClipboardEntry(secretId, clipReader = { liveClip }))
        assertTrue(runtime.clipboardStore.entries.value.isEmpty())
        assertEquals(
            extractClipSignature(liveClip.text, liveClip.timestampMillis),
            runtime.clipSignatureStore.read()
        )

        controller.close()
        runtime.close()
    }

    @Test
    fun autoWirePersistenceFalseAndRuntimeCloseGuardPreventUnexpectedWrites() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val runtimeScope = CoroutineScope(SupervisorJob() + dispatcher)
        val runtime = buildRuntime(runtimeScope, dispatcher)
        val sink = RecordingSink()
        val manualPrefs = mutableListOf<KeyboardPrefs>()

        val controller = runtime.createKeyboardController(
            scope = this,
            sessionConfig = KeyboardSessionConfig(
                initialSettings = runtime.settingsStore.load(),
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                autoWirePersistence = false,
                hostCallbacks = dev.duoime.embed.KeyboardHostCallbacks(
                    onPrefsChanged = { manualPrefs += it }
                )
            )
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        controller.setIncludeNumberRow(true)
        controller.dispatchKeyAction(KeyAction.Text("："))
        advanceUntilIdle()

        assertFalse(runtime.settingsStore.load().includeNumberRow)
        assertTrue(runtime.settingsStore.load().symbolUsageCounts.isEmpty())
        assertEquals(1, manualPrefs.size)
        controller.close()

        // Closing runtime guards auto-wired controller writes safely
        val wired = runtime.createKeyboardController(
            scope = this,
            sessionConfig = KeyboardSessionConfig(
                initialSettings = runtime.settingsStore.load(),
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher
            )
        )
        wired.attachSink(sink)
        advanceUntilIdle()

        runtime.close()
        wired.setIncludeNumberRow(true)
        wired.dispatchKeyAction(KeyAction.Text("："))
        advanceUntilIdle()

        assertFalse(runtime.settingsStore.load().includeNumberRow)
        assertTrue(runtime.settingsStore.load().symbolUsageCounts.isEmpty())
        wired.close()
    }

    @Test
    fun handwritingS2tPreservesSingleLayerByDefaultAndForwardsExplicitTransformOverride() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val runtimeScope = CoroutineScope(SupervisorJob() + dispatcher)

        // 1) Default handwritingS2tTransform = null preserves single-pass OpenCC S2T inside recognizer
        lateinit var runtimeA: DuoImeRuntime
        runtimeA = buildRuntime(
            runtimeScope = runtimeScope,
            dispatcher = dispatcher,
            recognizerFactory = {
                FakeHandwritingRecognizer { req ->
                    val raw = listOf("咸阳", "干扰")
                    val mapped = if (req.variant == ChineseVariant.TRADITIONAL) {
                        raw.map(runtimeA.s2tTransform)
                    } else {
                        raw
                    }
                    HandwritingResult(
                        candidates = mapped.mapIndexed { i, t -> HandwritingCandidate(t, 0.9f - i * 0.1f) },
                        status = HandwritingStatus.READY
                    )
                }
            }
        )
        val controllerA = runtimeA.createKeyboardController(
            scope = this,
            sessionConfig = KeyboardSessionConfig(
                initialSettings = DuoImeSettings(
                    engineBackend = EngineBackend.LITE,
                    chineseVariant = ChineseVariant.TRADITIONAL
                ),
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                handwritingDebounceMs = 50L
            )
        )
        advanceUntilIdle()
        controllerA.dispatchKeyAction(KeyAction.OpenPanel(KeyboardPanel.SKETCH))
        advanceUntilIdle()
        controllerA.handwritingBoardState.beginStroke(SketchPoint(0.2f, 0.5f))
        controllerA.handwritingBoardState.finishStroke()
        advanceTimeBy(60L)
        advanceUntilIdle()
        assertEquals(
            listOf("咸陽", "干擾"),
            controllerA.uiState.value.snapshot.candidates.map { it.text }
        )
        controllerA.close()
        runtimeA.close()

        // 2) Explicit handwritingS2tTransform = runtime.s2tTransform converts raw recognizer outputs
        val runtimeB = buildRuntime(
            runtimeScope = runtimeScope,
            dispatcher = dispatcher,
            recognizerFactory = {
                FakeHandwritingRecognizer {
                    HandwritingResult(
                        candidates = listOf(
                            HandwritingCandidate("咸阳", 0.9f),
                            HandwritingCandidate("干扰", 0.8f)
                        ),
                        status = HandwritingStatus.READY
                    )
                }
            }
        )
        val controllerB = runtimeB.createKeyboardController(
            scope = this,
            sessionConfig = KeyboardSessionConfig(
                initialSettings = DuoImeSettings(
                    engineBackend = EngineBackend.LITE,
                    chineseVariant = ChineseVariant.TRADITIONAL
                ),
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                handwritingS2tTransform = runtimeB.s2tTransform,
                handwritingDebounceMs = 50L
            )
        )
        advanceUntilIdle()
        controllerB.dispatchKeyAction(KeyAction.OpenPanel(KeyboardPanel.SKETCH))
        advanceUntilIdle()
        controllerB.handwritingBoardState.beginStroke(SketchPoint(0.2f, 0.5f))
        controllerB.handwritingBoardState.finishStroke()
        advanceTimeBy(60L)
        advanceUntilIdle()
        assertEquals(
            listOf("咸陽", "干擾"),
            controllerB.uiState.value.snapshot.candidates.map { it.text }
        )
        controllerB.close()
        runtimeB.close()
    }

    @Test
    fun postureSchemeCoordinatorDeduplicatesPersistsAndRestoresAcrossCanonicalPostures() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val runtimeScope = CoroutineScope(SupervisorJob() + dispatcher)
        val initialSettings = DuoImeSettings(
            engineBackend = EngineBackend.LITE,
            preferredLanguage = Language.CHINESE,
            chineseScheme = ChineseScheme.PINYIN_26
        )
        val runtime = buildRuntime(runtimeScope, dispatcher, initialSettings)
        val sink = RecordingSink()

        assertEquals(
            DuoImePostureKeys.DUAL_SCREEN,
            DuoImePostureKeys.resolve(isOverlay = true, isPortrait = true, isDualScreen = true)
        )
        assertEquals(
            DuoImePostureKeys.OVERLAY,
            DuoImePostureKeys.resolve(isOverlay = true, isPortrait = true, isDualScreen = false)
        )
        assertEquals(
            DuoImePostureKeys.PORTRAIT,
            DuoImePostureKeys.resolve(isOverlay = false, isPortrait = true, isDualScreen = false)
        )
        assertEquals(
            DuoImePostureKeys.LANDSCAPE,
            DuoImePostureKeys.resolve(isOverlay = false, isPortrait = false, isDualScreen = false)
        )

        val controller = runtime.createKeyboardController(
            scope = this,
            sessionConfig = KeyboardSessionConfig(
                initialSettings = initialSettings,
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                initialPostureKey = DuoImePostureKeys.PORTRAIT
            )
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        val coordinator = runtime.createPostureCoordinator(
            controller = controller,
            initialPostureKey = DuoImePostureKeys.PORTRAIT
        )
        assertEquals(DuoImePostureKeys.PORTRAIT, coordinator.activePostureKey)

        // Repeated identical posture (even with whitespace) deduplicates
        assertFalse(coordinator.onPostureChanged(" portrait "))
        assertEquals(ChineseScheme.PINYIN_26, controller.uiState.value.derived.effectiveChineseScheme)

        // User chooses T9 in portrait -> auto-persisted to settingsStore.postureSchemes["portrait"]
        controller.setChineseScheme(ChineseScheme.PINYIN_T9)
        advanceUntilIdle()
        assertEquals(ChineseScheme.PINYIN_T9, controller.uiState.value.derived.effectiveChineseScheme)
        assertEquals(ChineseScheme.PINYIN_T9, runtime.settingsStore.load().postureSchemes[DuoImePostureKeys.PORTRAIT])
        assertEquals(ChineseScheme.PINYIN_26, runtime.settingsStore.load().chineseScheme)

        // Switch to overlay -> uncustomized posture falls back to global PINYIN_26
        assertTrue(coordinator.onPostureChanged(DuoImePostureKeys.OVERLAY))
        advanceUntilIdle()
        assertEquals(DuoImePostureKeys.OVERLAY, controller.uiState.value.activePostureKey)
        assertEquals(ChineseScheme.PINYIN_26, controller.uiState.value.derived.effectiveChineseScheme)
        assertEquals(InputMode.PINYIN_26, controller.uiState.value.activeLayout.mode)

        // User chooses Xiaohe Shuangpin in overlay -> persisted independently
        controller.setChineseScheme(ChineseScheme.XIAOHE_SHUANGPIN)
        advanceUntilIdle()
        assertEquals(
            ChineseScheme.XIAOHE_SHUANGPIN,
            runtime.settingsStore.load().postureSchemes[DuoImePostureKeys.OVERLAY]
        )

        // Mid-word switch to portrait defers T9 until Space commits composition
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('n')))
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('i')))
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.isComposing)

        assertTrue(coordinator.onPostureChanged(DuoImePostureKeys.PORTRAIT))
        advanceUntilIdle()
        assertEquals(ChineseScheme.XIAOHE_SHUANGPIN, controller.uiState.value.derived.effectiveChineseScheme)

        controller.dispatchKeyAction(KeyAction.Space)
        advanceUntilIdle()
        assertFalse(controller.uiState.value.snapshot.isComposing)
        assertEquals(ChineseScheme.PINYIN_T9, controller.uiState.value.derived.effectiveChineseScheme)
        assertEquals(InputMode.PINYIN_T9, controller.uiState.value.activeLayout.mode)

        // Invalid delimiter posture key normalizes to null cleanly
        assertNull(coordinator.onPostureSchemeChanged("bad=key", ChineseScheme.PINYIN_T9))
        assertTrue(coordinator.onPostureChanged("bad;key"))
        assertNull(coordinator.activePostureKey)

        // AppLanguage.toLocale() contract
        assertNull(AppLanguage.SYSTEM.toLocale())
        assertEquals("zh-CN", AppLanguage.ZH_CN.toLocale()?.toLanguageTag())
        assertEquals("zh-TW", AppLanguage.ZH_TW.toLocale()?.toLanguageTag())
        assertEquals("en", AppLanguage.EN.toLocale()?.toLanguageTag())

        controller.close()
        runtime.close()
    }
}
