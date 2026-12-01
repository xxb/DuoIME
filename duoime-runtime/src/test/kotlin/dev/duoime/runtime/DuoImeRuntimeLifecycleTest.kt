// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime

import dev.duoime.core.engine.EngineKeyEvent
import dev.duoime.core.engine.InputEngine
import dev.duoime.core.handwriting.HandwritingRecognizer
import dev.duoime.core.handwriting.HandwritingRequest
import dev.duoime.core.handwriting.HandwritingResult
import dev.duoime.core.handwriting.HandwritingStatus
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.KeyProcessResult
import dev.duoime.core.voice.VoiceEngineKind
import dev.duoime.core.voice.VoicePolishPreset
import dev.duoime.core.voice.VoiceRecognizer
import dev.duoime.engine.rime.RimeUserDictEntry
import dev.duoime.engine.rime.RimeUserDictImportResult
import dev.duoime.runtime.clipboard.ClipCandidate
import dev.duoime.runtime.clipboard.ClipboardHistoryStore
import dev.duoime.runtime.clipboard.InMemoryClipSignatureStore
import dev.duoime.runtime.clipboard.extractClipSignature
import dev.duoime.runtime.download.DuoImeModelDownloadCapabilities
import dev.duoime.runtime.engine.ActiveEngineRuntime
import dev.duoime.runtime.engine.DuoImeEngineSessionFactory
import dev.duoime.runtime.engine.RimeUserDictImporter
import dev.duoime.runtime.handwriting.HandwritingWorkspaceCoordinator
import dev.duoime.runtime.handwriting.HandwritingWorkspaceCoordinatorConfig
import dev.duoime.runtime.host.DuoImeFileShareHost
import dev.duoime.runtime.host.DuoImeHostBridges
import dev.duoime.runtime.host.DuoImeSafPickKind
import dev.duoime.runtime.host.DuoImeSafPickerHost
import dev.duoime.runtime.rime.RimeWorkspaceCoordinator
import dev.duoime.runtime.rime.RimeWorkspaceCoordinatorConfig
import dev.duoime.runtime.settings.DuoImeSettings
import dev.duoime.runtime.settings.DuoImeSettingsStore
import dev.duoime.runtime.settings.EngineBackend
import dev.duoime.runtime.voice.DuoImeOnlineVoiceCapability
import dev.duoime.runtime.voice.DuoImeVoiceCapabilities
import dev.duoime.runtime.voice.UnconfiguredVoiceRecognizer
import dev.duoime.runtime.voice.VoicePermissionChannel
import dev.duoime.runtime.voice.VoicePermissionOutcome
import dev.duoime.runtime.voice.VoiceWorkspaceCoordinator
import dev.duoime.runtime.voice.VoiceWorkspaceCoordinatorConfig
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class DuoImeRuntimeLifecycleTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private class FakeSettingsStore : DuoImeSettingsStore {
        private var state = DuoImeSettings()
        override fun load(): DuoImeSettings = state
        override fun save(settings: DuoImeSettings) {
            state = settings
        }
        override fun observe(onChanged: (DuoImeSettings) -> Unit): AutoCloseable = AutoCloseable {}
    }

    private class StubEngine(val id: String) : InputEngine {
        private var closedFlag = false
        override val state: StateFlow<EngineSnapshot> = MutableStateFlow(EngineSnapshot.EMPTY)
        override val isClosed: Boolean get() = closedFlag
        override fun onKey(event: EngineKeyEvent): KeyProcessResult = KeyProcessResult.PassThrough
        override fun selectCandidate(indexOnPage: Int): KeyProcessResult = KeyProcessResult.PassThrough
        override fun page(forward: Boolean): Boolean = false
        override fun setOption(name: String, on: Boolean) = Unit
        override fun selectSchema(id: String): Boolean = true
        override fun reset() = Unit
        override fun close() {
            closedFlag = true
        }
    }

    private class StubRecognizer : HandwritingRecognizer {
        override val status: HandwritingStatus = HandwritingStatus.READY
        override suspend fun recognize(request: HandwritingRequest): HandwritingResult =
            HandwritingResult(emptyList(), HandwritingStatus.READY)
        override fun reloadModel(): HandwritingStatus = HandwritingStatus.READY
        override fun close() = Unit
    }

    private fun buildTestRuntime(
        runtimeScope: CoroutineScope,
        ownsScope: Boolean,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        bridges: DuoImeHostBridges = DuoImeHostBridges(),
        offlineImporter: RimeUserDictImporter? = null,
        voiceCapabilities: DuoImeVoiceCapabilities = DuoImeVoiceCapabilities()
    ): DuoImeRuntime {
        val wsRoot = File(tempFolder.root, "rime_ws_${System.nanoTime()}").apply { mkdirs() }
        val clipFile = File(tempFolder.root, "clip_${System.nanoTime()}.json")
        val settingsStore = FakeSettingsStore()
        val sigStore = InMemoryClipSignatureStore()
        val clipboardStore = ClipboardHistoryStore(storageFile = clipFile)
        val sessionFactory = DuoImeEngineSessionFactory(
            rimeEngineCreator = { StubEngine("rime") },
            liteEngineFactory = { StubEngine("lite") },
            offlineUserDictImporter = offlineImporter,
            ioDispatcher = dispatcher
        )
        val rimeWorkspace = RimeWorkspaceCoordinator(
            RimeWorkspaceCoordinatorConfig(
                appContext = null,
                settingsStore = settingsStore,
                distributionVersion = "1.2.3",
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
                recognizerFactory = { StubRecognizer() }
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
                    distributionVersion = "1.2.3",
                    rimeWorkspaceRoot = wsRoot,
                    clipboardStorageFile = clipFile,
                    hostBridges = bridges,
                    voiceCapabilities = voiceCapabilities,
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
                ownsScope = ownsScope
            )
        )
    }

    @Test
    fun hostBridgesDelegateSafPickFileSharingSketchCacheAndSettings() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val requestedPicks = mutableListOf<DuoImeSafPickKind>()
        val revokedUris = mutableListOf<String>()
        val sharedCalls = mutableListOf<Triple<String, String, String>>()
        var settingsOpened = 0

        val bridges = DuoImeHostBridges(
            safPickerHost = object : DuoImeSafPickerHost {
                override fun requestPick(kind: DuoImeSafPickKind): Boolean {
                    requestedPicks.add(kind)
                    return kind == DuoImeSafPickKind.SKETCH_BACKGROUND_PHOTO
                }
            },
            fileShareHost = object : DuoImeFileShareHost {
                override fun contentUriForFile(file: File): String = "content://host.app.fileprovider/${file.name}"
                override fun revokeReadUriPermission(contentUri: String) {
                    revokedUris.add(contentUri)
                }
                override fun shareContentUri(contentUri: String, mimeType: String, label: String): Boolean {
                    sharedCalls.add(Triple(contentUri, mimeType, label))
                    return true
                }
            },
            openSettings = { settingsOpened++ }
        )

        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val runtime = buildTestRuntime(scope, ownsScope = true, dispatcher = dispatcher, bridges = bridges)
        try {
            assertTrue(runtime.requestSafPick(DuoImeSafPickKind.SKETCH_BACKGROUND_PHOTO))
            assertFalse(runtime.requestSafPick(DuoImeSafPickKind.RIME_ZIP))
            assertEquals(
                listOf(DuoImeSafPickKind.SKETCH_BACKGROUND_PHOTO, DuoImeSafPickKind.RIME_ZIP),
                requestedPicks
            )

            assertTrue(runtime.openHostSettings())
            assertEquals(1, settingsOpened)

            val exportDir = tempFolder.newFolder("sketch_cache")
            val cache = runtime.createSketchCacheManager(exportDir)
            assertNotNull(cache)
            val cached = cache!!.writePng(byteArrayOf(1, 2, 3, 4))
            assertTrue(cached.contentUri.startsWith("content://host.app.fileprovider/"))
            assertTrue(runtime.shareContentUri(cached.contentUri, "image/png", "Sketch"))
            assertEquals(listOf(Triple(cached.contentUri, "image/png", "Sketch")), sharedCalls)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun controllerLifecycleStaleDetachGuardClipboardSuppressionAndCloseAreSafe() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val externalScope = CoroutineScope(SupervisorJob() + dispatcher)
        val importedBatches = mutableListOf<String>()
        val offlineImporter = object : RimeUserDictImporter {
            override fun importFile(dictName: String, textFile: File): RimeUserDictImportResult =
                RimeUserDictImportResult.Success(dictName, 1)
            override fun importText(dictName: String, text: String): RimeUserDictImportResult {
                importedBatches.add(dictName)
                return RimeUserDictImportResult.Success(dictName, 2)
            }
            override fun importEntries(
                dictName: String,
                entries: Iterable<RimeUserDictEntry>
            ): RimeUserDictImportResult = RimeUserDictImportResult.Success(dictName, entries.count())
        }
        val runtime = buildTestRuntime(
            runtimeScope = externalScope,
            ownsScope = false,
            dispatcher = dispatcher,
            offlineImporter = offlineImporter
        )

        val c1 = runtime.createKeyboardController(
            scope = this,
            sessionConfig = KeyboardSessionConfig(
                initialSettings = DuoImeSettings(engineBackend = EngineBackend.RIME),
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher
            )
        )
        advanceUntilIdle()
        assertEquals(ActiveEngineRuntime.RIME, runtime.engineStatus.value.activeRuntime)
        assertSame(c1, runtime.rimeWorkspace.attachedController)
        assertSame(c1, runtime.handwritingWorkspace.attachedController)

        // Create c2 replacing c1; stale detach(c1) must NOT clear c2 or reset engine status!
        val c2 = runtime.createKeyboardController(
            scope = this,
            sessionConfig = KeyboardSessionConfig(
                initialSettings = DuoImeSettings(engineBackend = EngineBackend.LITE),
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher
            )
        )
        advanceUntilIdle()
        assertEquals(ActiveEngineRuntime.LITE, runtime.engineStatus.value.activeRuntime)

        runtime.detachController(c1, resetEngineStatus = true)
        assertSame(c2, runtime.rimeWorkspace.attachedController)
        assertSame(c2, runtime.handwritingWorkspace.attachedController)
        assertEquals(ActiveEngineRuntime.LITE, runtime.engineStatus.value.activeRuntime)

        // Active detach(c2) detaches both coordinators and resets status cleanly.
        runtime.detachController(c2, resetEngineStatus = true)
        assertNull(runtime.rimeWorkspace.attachedController)
        assertNull(runtime.handwritingWorkspace.attachedController)
        assertEquals(ActiveEngineRuntime.NOT_RUNNING, runtime.engineStatus.value.activeRuntime)

        // Clipboard clear suppresses active system clip signature.
        runtime.clipboardStore.addClip("pinned-text")
        val id = runtime.clipboardStore.entries.value.single().id
        runtime.clipboardStore.togglePin(id)
        runtime.clipboardStore.addClip("unpinned-text")
        val activeClip = ClipCandidate("live-clip", isSensitive = false, timestampMillis = 99L)
        runtime.clearClipboardHistory(clipReader = { activeClip }, includePinned = false)
        assertEquals(listOf("pinned-text"), runtime.clipboardStore.entries.value.map { it.text })
        assertEquals(
            extractClipSignature(activeClip.text, activeClip.timestampMillis),
            runtime.clipSignatureStore.read()
        )

        // User-dict import delegates cleanly via runtime -> rimeWorkspace -> sessionFactory.
        val dictRes = runtime.importRimeUserDictText("词条\tci tiao\t1\n", dictName = "duoime_pinyin")
        assertEquals(RimeUserDictImportResult.Success("duoime_pinyin", 2), dictRes)
        assertEquals(listOf("duoime_pinyin"), importedBatches)

        // close() is idempotent, closes clipboard store, and preserves caller-owned externalScope.
        c1.close()
        c2.close()
        runtime.close()
        runtime.close()
        assertTrue(runtime.isClosed)
        assertTrue(externalScope.isActive)
        // Post-close clipboard mutation never throws RejectedExecutionException.
        runtime.clipboardStore.addClip("after-close-safe")
        assertFalse(runtime.openHostSettings())
    }

    @Test
    fun voiceCapabilitiesAndPermissionChannelCleanUpOnRuntimeClose() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        var onlineClosed = 0
        val onlineCap = object : DuoImeOnlineVoiceCapability {
            override fun createRecognizer(settings: DuoImeSettings): VoiceRecognizer =
                UnconfiguredVoiceRecognizer(VoiceEngineKind.ONLINE)

            override fun close() {
                onlineClosed++
            }
        }
        val runtime = buildTestRuntime(
            runtimeScope = scope,
            ownsScope = true,
            dispatcher = dispatcher,
            voiceCapabilities = DuoImeVoiceCapabilities(onlineCapability = onlineCap)
        )
        assertTrue(runtime.isOnlineVoiceSupported)
        assertEquals(VoiceEngineKind.ONLINE, runtime.voiceCapabilities.resolveEffectiveEngine(VoiceEngineKind.ONLINE))
        assertEquals(
            VoicePolishPreset.CLEAN,
            runtime.voiceCapabilities.resolveEffectivePolishPreset(VoicePolishPreset.CLEAN)
        )
        assertNull(runtime.modelDownloadCapabilities.handwritingDownloader)
        assertNull(runtime.modelDownloadCapabilities.voiceDownloader)

        runtime.voicePermissionChannel.deliver(VoicePermissionOutcome.Granted)
        assertTrue(runtime.voicePermissionChannel.hasPending())

        runtime.close()
        runtime.close()
        assertFalse(runtime.voicePermissionChannel.hasPending())
        assertEquals(1, onlineClosed)
        assertFalse(scope.isActive)
    }
}
