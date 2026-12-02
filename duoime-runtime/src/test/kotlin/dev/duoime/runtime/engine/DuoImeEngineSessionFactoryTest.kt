// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.engine

import dev.duoime.core.engine.EngineKeyEvent
import dev.duoime.core.engine.EngineSchemas
import dev.duoime.core.engine.InputEngine
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.KeyProcessResult
import dev.duoime.core.model.Language
import dev.duoime.embed.EngineIssue
import dev.duoime.embed.EngineIssueKind
import dev.duoime.embed.KeyboardController
import dev.duoime.embed.KeyboardControllerConfig
import dev.duoime.embed.KeyboardUiState
import dev.duoime.engine.rime.RimeEngineMetadata
import dev.duoime.engine.rime.RimeUserDictEntry
import dev.duoime.engine.rime.RimeUserDictImportFailureReason
import dev.duoime.engine.rime.RimeUserDictImportResult
import dev.duoime.runtime.settings.DuoImeSettings
import dev.duoime.runtime.settings.EngineBackend
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class DuoImeEngineSessionFactoryTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private class FakeInputEngine(
        private val onImportFile: ((String, File) -> RimeUserDictImportResult)? = null,
        private val onImportText: ((String, String) -> RimeUserDictImportResult)? = null,
        private val onImportEntries: ((String, Iterable<RimeUserDictEntry>) -> RimeUserDictImportResult)? = null
    ) : InputEngine, RimeUserDictImporter {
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

        override fun importFile(dictName: String, textFile: File): RimeUserDictImportResult =
            onImportFile?.invoke(dictName, textFile) ?: error("unexpected importFile")

        override fun importText(dictName: String, text: String): RimeUserDictImportResult =
            onImportText?.invoke(dictName, text) ?: error("unexpected importText")

        override fun importEntries(dictName: String, entries: Iterable<RimeUserDictEntry>): RimeUserDictImportResult =
            onImportEntries?.invoke(dictName, entries) ?: error("unexpected importEntries")
    }

    private class PlainLiteEngine : InputEngine {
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

    @Test
    fun schemaResolversMapBuiltInCustomAndFallbackModesCleanly() {
        val customRime = DuoImeSettings(
            engineBackend = EngineBackend.RIME,
            preferredLanguage = Language.CHINESE,
            chineseScheme = ChineseScheme.PINYIN_26,
            customRimeSchemaId = "custom_pinyin"
        )
        assertEquals("custom_pinyin", resolveInitialSchemaId(customRime))
        assertEquals("custom_pinyin", resolveModeSchemaIds(customRime)[InputMode.PINYIN_26])
        assertEquals("custom_pinyin", resolveSelectedRimeSchemaId(customRime))

        val liteCustom = customRime.copy(engineBackend = EngineBackend.LITE)
        assertEquals(EngineSchemas.PINYIN_26, resolveModeSchemaIds(liteCustom)[InputMode.PINYIN_26])

        val t9 = customRime.copy(chineseScheme = ChineseScheme.PINYIN_T9)
        assertEquals(EngineSchemas.T9_PINYIN, resolveInitialSchemaId(t9))
        assertEquals(RimeEngineMetadata.SCHEMA_T9_PINYIN, resolveSelectedRimeSchemaId(t9))

        val english = customRime.copy(preferredLanguage = Language.ENGLISH)
        assertEquals(EngineSchemas.ENGLISH, resolveInitialSchemaId(english))
    }

    @Test
    fun preparePublishesStatusInGenerationOrderAndSupportsFallbackAndReset() = runTest {
        val observed = mutableListOf<ActiveEngineStatus>()
        val loggedFailures = mutableListOf<Throwable>()
        var failPrimary = false
        val factory = DuoImeEngineSessionFactory(
            rimeEngineCreator = {
                if (failPrimary) error("native rime unavailable")
                FakeInputEngine()
            },
            liteEngineFactory = { PlainLiteEngine() },
            statusSink = { observed.add(it) },
            onRimeFailure = { loggedFailures.add(it) }
        )

        // Generation 1 starts, then Generation 2 supersedes before Gen 1 completes.
        val planGen1 = factory.prepare(DuoImeSettings(engineBackend = EngineBackend.RIME))
        val planGen2 = factory.prepare(DuoImeSettings(engineBackend = EngineBackend.LITE))
        assertEquals(ActiveEngineRuntime.STARTING, factory.status.value.activeRuntime)
        assertEquals(EngineBackend.LITE, factory.status.value.requestedBackend)
        assertNull(planGen2.fallbackFactory)

        // Completing stale gen 1 must not clobber gen 2's status.
        planGen1.primaryFactory()
        assertEquals(EngineBackend.LITE, factory.status.value.requestedBackend)
        assertEquals(ActiveEngineRuntime.STARTING, factory.status.value.activeRuntime)

        // Completing gen 2 transitions cleanly to LITE (non-fallback).
        planGen2.primaryFactory()
        assertEquals(ActiveEngineRuntime.LITE, factory.status.value.activeRuntime)
        assertFalse(factory.status.value.isFallback)

        // Generation 3: RIME fails -> logs failure, fallback runs -> LITE fallback status.
        failPrimary = true
        val planGen3 = factory.prepare(DuoImeSettings(engineBackend = EngineBackend.RIME))
        val err = runCatching { planGen3.primaryFactory() }.exceptionOrNull()
        assertNotNull(err)
        assertEquals(1, loggedFailures.size)

        val fallback = requireNotNull(planGen3.fallbackFactory)
        fallback()
        assertEquals(ActiveEngineRuntime.LITE, factory.status.value.activeRuntime)
        assertTrue(factory.status.value.isFallback)
        assertEquals(TAG_FALLBACK_LITE, factory.status.value.fallbackTag)

        // resetStatus advances generation and returns to NOT_RUNNING.
        factory.resetStatus()
        assertEquals(ActiveEngineRuntime.NOT_RUNNING, factory.status.value.activeRuntime)
        assertFalse(factory.status.value.isFallback)
        assertTrue(observed.size >= 5)
    }

    @Test
    fun cancellationExceptionDoesNotInvokeFailureLoggerAndSyncDeduplicates() = runTest {
        val logged = mutableListOf<Throwable>()
        val emitted = mutableListOf<ActiveEngineStatus>()
        val factory = DuoImeEngineSessionFactory(
            rimeEngineCreator = { throw CancellationException("cancelled") },
            statusSink = { emitted.add(it) },
            onRimeFailure = { logged.add(it) }
        )
        val plan = factory.prepare(DuoImeSettings(engineBackend = EngineBackend.RIME))
        val caught = runCatching { plan.primaryFactory() }.exceptionOrNull()
        assertTrue(caught is CancellationException)
        assertTrue(logged.isEmpty())

        val passthroughState = KeyboardUiState(
            isEngineReady = true,
            isUsingFallbackEngine = true,
            engineIssue = EngineIssue(EngineIssueKind.PERSISTENT, "$TAG_FALLBACK_PASSTHROUGH_PREFIX Boom")
        )
        factory.syncUiState(passthroughState)
        factory.syncUiState(passthroughState)
        assertEquals(ActiveEngineRuntime.PASS_THROUGH, factory.status.value.activeRuntime)
        assertTrue(factory.status.value.isFallback)
        // STARTING + single PASS_THROUGH transition
        assertEquals(2, emitted.size)
    }

    @Test
    fun userDictImportDelegatesToLiveEngineOfflineFallbackAndRetriesOnBusy() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val liveCalls = mutableListOf<String>()
        val offlineCalls = mutableListOf<String>()
        val sampleFile = tempFolder.newFile("user_dict.txt").apply {
            writeText("测试\tce shi\t1\n", Charsets.UTF_8)
        }

        val liveEngine = FakeInputEngine(
            onImportFile = { dict, file ->
                liveCalls.add("file:$dict:${file.name}")
                RimeUserDictImportResult.Success(dict, 2)
            },
            onImportText = { dict, text ->
                liveCalls.add("text:$dict:${text.trim()}")
                RimeUserDictImportResult.Success(dict, 1)
            },
            onImportEntries = { dict, entries ->
                liveCalls.add("entries:$dict:${entries.count()}")
                RimeUserDictImportResult.Success(dict, entries.count())
            }
        )

        var offlineReturnsBusy = false
        val offlineImporter = object : RimeUserDictImporter {
            override fun importFile(dictName: String, textFile: File): RimeUserDictImportResult {
                offlineCalls.add("file:$dictName")
                return if (offlineReturnsBusy) {
                    RimeUserDictImportResult.Failure(RimeUserDictImportFailureReason.WORKSPACE_BUSY, "busy")
                } else {
                    RimeUserDictImportResult.Success(dictName, 5)
                }
            }

            override fun importText(dictName: String, text: String): RimeUserDictImportResult {
                offlineCalls.add("text:$dictName")
                return if (offlineReturnsBusy) {
                    RimeUserDictImportResult.Failure(RimeUserDictImportFailureReason.WORKSPACE_BUSY, "busy")
                } else {
                    RimeUserDictImportResult.Success(dictName, 3)
                }
            }

            override fun importEntries(
                dictName: String,
                entries: Iterable<RimeUserDictEntry>
            ): RimeUserDictImportResult {
                offlineCalls.add("entries:$dictName")
                return RimeUserDictImportResult.Success(dictName, entries.count())
            }
        }

        val factory = DuoImeEngineSessionFactory(
            rimeEngineCreator = { liveEngine },
            liteEngineFactory = { PlainLiteEngine() },
            offlineUserDictImporter = offlineImporter,
            ioDispatcher = dispatcher
        )

        // 1) Offline path when controller is null
        val offlineText = factory.importUserDictText("你好\tni hao\t1\n")
        assertEquals(RimeUserDictImportResult.Success(RimeEngineMetadata.DEFAULT_USER_DICT_NAME, 3), offlineText)
        assertEquals(listOf("text:${RimeEngineMetadata.DEFAULT_USER_DICT_NAME}"), offlineCalls)

        // 2) Live controller with Rime-capable engine intercepts before offline path
        val liveController = KeyboardController(
            scope = backgroundScope,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { liveEngine }
        )
        advanceUntilIdle()
        try {
            val fileRes = factory.importUserDictFile(sampleFile, dictName = "custom_dict", controller = liveController)
            assertEquals(RimeUserDictImportResult.Success("custom_dict", 2), fileRes)
            val entriesRes = factory.importUserDictEntries(
                entries = listOf(RimeUserDictEntry("词条", "ci tiao", 4)),
                dictName = "custom_dict",
                controller = liveController
            )
            assertEquals(RimeUserDictImportResult.Success("custom_dict", 1), entriesRes)
            assertEquals(listOf("file:custom_dict:user_dict.txt", "entries:custom_dict:1"), liveCalls)
            assertEquals(1, offlineCalls.size)
        } finally {
            liveController.close()
        }

        // 3) Lite controller falls back to offline importer
        val liteController = KeyboardController(
            scope = backgroundScope,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { PlainLiteEngine() }
        )
        advanceUntilIdle()
        try {
            val liteFileRes = factory.importUserDictFile(sampleFile, controller = liteController)
            assertEquals(RimeUserDictImportResult.Success(RimeEngineMetadata.DEFAULT_USER_DICT_NAME, 5), liteFileRes)
            assertEquals(2, offlineCalls.size)
        } finally {
            liteController.close()
        }

        // 4) Offline WORKSPACE_BUSY returns busy when no live Rime engine is available
        offlineReturnsBusy = true
        val busyRes = factory.importUserDictText("忙碌\tmang lu\t1\n", controller = null)
        assertTrue(busyRes is RimeUserDictImportResult.Failure)
        assertEquals(
            RimeUserDictImportFailureReason.WORKSPACE_BUSY,
            (busyRes as RimeUserDictImportResult.Failure).reason
        )

        // 5) Missing offline importer returns NOT_INITIALIZED cleanly
        val bareFactory = DuoImeEngineSessionFactory(
            rimeEngineCreator = { liveEngine },
            offlineUserDictImporter = null,
            ioDispatcher = dispatcher
        )
        val uninitRes = bareFactory.importUserDictText("未初始化\twei chu shi hua\t1\n")
        assertTrue(uninitRes is RimeUserDictImportResult.Failure)
        assertEquals(
            RimeUserDictImportFailureReason.NOT_INITIALIZED,
            (uninitRes as RimeUserDictImportResult.Failure).reason
        )
    }

    @Test
    fun persistentLiteEngineFactoryRetainsLearnedPhrasesAcrossEngineRecreations() = runTest {
        val workspaceRoot = tempFolder.newFolder("rime_workspace")
        val directExecutor = java.util.concurrent.Executor { runnable -> runnable.run() }
        val liteFactory = DuoImeEngineSessionFactory.createPersistentLiteEngineFactory(
            workspaceRoot = workspaceRoot,
            asyncSaveExecutor = directExecutor
        )

        val engine1 = liteFactory()
        val committed = StringBuilder()
        try {
            assertTrue(engine1.selectSchema(EngineSchemas.PINYIN_26))
            for (ch in "ceshiciyu") {
                engine1.onKey(EngineKeyEvent(ch.code, 0))
            }
            var steps = 0
            while (engine1.state.value.isComposing && steps < 10) {
                val res = engine1.selectCandidate(0)
                if (res is KeyProcessResult.CommitText) {
                    committed.append(res.text)
                }
                steps++
            }
            assertFalse("Expected full pre-edit to commit within 10 selections", engine1.state.value.isComposing)
            assertTrue("Expected committed text", committed.isNotEmpty())
            val learningFile = File(workspaceRoot, "lite_user_learning.json")
            assertTrue("Expected persisted Lite learning file at ${learningFile.path}", learningFile.isFile)
        } finally {
            engine1.close()
        }

        val engine2 = liteFactory()
        try {
            assertTrue(engine2.selectSchema(EngineSchemas.PINYIN_26))
            for (ch in "ceshiciyu") {
                engine2.onKey(EngineKeyEvent(ch.code, 0))
            }
            val firstCandidate = engine2.state.value.candidates.firstOrNull()?.text
            assertEquals(committed.toString(), firstCandidate)
        } finally {
            engine2.close()
        }
    }
}
