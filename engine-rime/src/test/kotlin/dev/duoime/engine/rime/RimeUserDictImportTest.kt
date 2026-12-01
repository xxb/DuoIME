// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.rime

import dev.duoime.core.engine.EngineOptions
import dev.duoime.core.model.ChineseVariant
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RimeUserDictImportTest {

    private class RecordingRawRimeCalls(
        private val failLoad: Boolean = false,
        private val failInit: Boolean = false
    ) : RawRimeCalls {
        var initCount: Int = 0
        var finalizeCount: Int = 0
        var nextSessionId: Long = 1L
        val activeSessions = LinkedHashSet<Long>()
        val lifecycleEvents = mutableListOf<String>()
        val importedPayloads = mutableListOf<Triple<String, String, String>>()
        var importReturnCode: Int = 3
        var failNextCreateSession: Boolean = false
        var cancelOnNextImport: Boolean = false

        override fun ensureLoaded() {
            if (failLoad) throw UnsatisfiedLinkError("libduoime_rime.so missing")
        }

        override fun nativeInitialize(
            sharedDataDir: String,
            userDataDir: String,
            prebuiltDataDir: String?,
            stagingDir: String?,
            distributionVersion: String
        ): Boolean {
            initCount++
            lifecycleEvents.add("init")
            return !failInit
        }

        override fun nativeFinalize() {
            finalizeCount++
            lifecycleEvents.add("finalize")
        }

        override fun nativeDeployWorkspace(): Boolean = true

        override fun nativeImportUserDict(dictName: String, textFilePath: String): Int {
            lifecycleEvents.add("import:$dictName:sessions=${activeSessions.size}")
            if (cancelOnNextImport) {
                cancelOnNextImport = false
                throw CancellationException("Simulated import cancellation")
            }
            val file = File(textFilePath)
            val content = if (file.isFile) file.readText(Charsets.UTF_8) else "<missing>"
            importedPayloads.add(Triple(dictName, textFilePath, content))
            return importReturnCode
        }

        override fun nativeCreateSession(): Long {
            if (failNextCreateSession) {
                failNextCreateSession = false
                lifecycleEvents.add("create:0")
                return 0L
            }
            val id = nextSessionId++
            activeSessions.add(id)
            lifecycleEvents.add("create:$id")
            return id
        }

        override fun nativeDestroySession(sessionId: Long): Boolean {
            lifecycleEvents.add("destroy:$sessionId")
            return activeSessions.remove(sessionId)
        }

        override fun nativeProcessKey(sessionId: Long, keysym: Int, mask: Int): Boolean = false

        override fun nativeGetCommitText(sessionId: Long): String? = null

        override fun nativeGetSnapshot(sessionId: Long): Array<Any?>? = null

        override fun nativeSelectCandidateOnCurrentPage(sessionId: Long, indexOnPage: Int): Boolean = false

        override fun nativeChangePage(sessionId: Long, backward: Boolean): Boolean = false

        override fun nativeSelectSchema(sessionId: Long, schemaId: String): Boolean {
            lifecycleEvents.add("selectSchema:$sessionId:$schemaId")
            return true
        }

        override fun nativeGetCurrentSchema(sessionId: Long): String? = RimeEngineMetadata.SCHEMA_PINYIN_26

        override fun nativeGetOption(sessionId: Long, optionName: String): Boolean = false

        override fun nativeSetOption(sessionId: Long, optionName: String, value: Boolean) {
            lifecycleEvents.add("setOption:$sessionId:$optionName=$value")
        }

        override fun nativeClearComposition(sessionId: Long) = Unit

        override fun nativeCommitComposition(sessionId: Long): Boolean = false

        override fun nativeGetSchemaList(): Array<String> = arrayOf(
            RimeEngineMetadata.SCHEMA_PINYIN_26,
            "DuoIME 26键拼音",
            "${RimeEngineMetadata.SCHEMA_PINYIN_26}${RimeEngineMetadata.INCOGNITO_SUFFIX}",
            "DuoIME 26键拼音 (无痕)"
        )

        override fun nativeGetVersion(): String = "1.18.0"
    }

    private fun tempWorkspace(): RimeWorkspacePaths {
        val root = Files.createTempDirectory("duoime-userdict-test").toFile()
        root.deleteOnExit()
        val stagingDir = File(root, "user/build").apply { mkdirs() }
        File(stagingDir, "default.yaml").writeText("deployed: true\n", Charsets.UTF_8)
        return RimeWorkspacePaths(
            sharedDir = File(root, "shared").apply { mkdirs() },
            userDir = File(root, "user").apply { mkdirs() },
            prebuiltDir = File(root, "shared/build").apply { mkdirs() },
            stagingDir = stagingDir,
            assetsUpdated = false
        )
    }

    @Test
    fun dictNameValidationAcceptsSafeNamesAndRejectsTraversalSuffixesAndMalformedUnicode() {
        assertNull(RimeUserDictFormat.validateDictName(RimeEngineMetadata.DEFAULT_USER_DICT_NAME))
        assertNull(RimeUserDictFormat.validateDictName("rime_ice"))
        assertNull(RimeUserDictFormat.validateDictName("custom-dict.v2"))
        assertNull(RimeUserDictFormat.validateDictName("自定义词库"))

        val invalidNames = listOf(
            "",
            ".",
            "..",
            ".hidden",
            "a..b",
            "../escape",
            "dir/dict",
            "dir\\dict",
            "C:dict",
            "dict name",
            "dict\tname",
            "dict\nname",
            "dict\u0000name",
            "dict*",
            "duoime_pinyin.userdb",
            "duoime_pinyin.USERDB",
            "duoime_pinyin.userdb.txt",
            "bad\uD800surrogate",
            "bad\uDC00surrogate",
            "a".repeat(RimeUserDictFormat.MAX_DICT_NAME_BYTES + 1)
        )
        for (name in invalidNames) {
            assertNotNull("Expected dictName '$name' to be rejected", RimeUserDictFormat.validateDictName(name))
        }
    }

    @Test
    fun entryFormattingAndTextNormalizationHandleUnicodeBomLineEndingsAndRejectBadInputs() {
        val formatted = RimeUserDictFormat.formatEntries(
            listOf(
                RimeUserDictEntry(text = "你好", code = " ni hao ", weight = 5),
                RimeUserDictEntry(text = "𠀀测试😀", code = "ce shi"),
                RimeUserDictEntry(text = "零权重", code = "ling", weight = 0)
            )
        )
        assertEquals("你好\tni hao\t5\n𠀀测试😀\tce shi\t1\n零权重\tling\t0\n", formatted)

        // Entries starting with '#' prepend "# no comment" so librime TsvReader keeps them.
        val hashFormatted = RimeUserDictFormat.formatEntries(
            listOf(RimeUserDictEntry(text = "#标签", code = "biao qian", weight = 2))
        )
        assertEquals("# no comment\n#标签\tbiao qian\t2\n", hashFormatted)

        assertEquals("", RimeUserDictFormat.formatEntries(emptyList()))

        val invalidEntries = listOf(
            RimeUserDictEntry(text = "   ", code = "ni hao"),
            RimeUserDictEntry(text = "你好", code = "   "),
            RimeUserDictEntry(text = "你\t好", code = "ni hao"),
            RimeUserDictEntry(text = "你\n好", code = "ni hao"),
            RimeUserDictEntry(text = "你好", code = "ni\thao"),
            RimeUserDictEntry(text = "你好", code = "ni\rhao"),
            RimeUserDictEntry(text = "你\u0000好", code = "ni hao"),
            RimeUserDictEntry(text = "bad\uD800", code = "ni hao"),
            RimeUserDictEntry(text = "你好", code = "ni hao", weight = -1)
        )
        for (bad in invalidEntries) {
            assertNotNull("Expected invalid entry $bad", RimeUserDictFormat.validateEntry(bad))
            assertTrue(runCatching { RimeUserDictFormat.formatEntries(listOf(bad)) }.isFailure)
        }

        // Text normalization strips leading BOM and normalizes CRLF/CR to LF.
        val normalized = RimeUserDictFormat.normalizeTextContent("\uFEFF# header\r\n你好\tni hao\t3\r世界\tshi jie\t2\r\n")
        assertEquals("# header\n你好\tni hao\t3\n世界\tshi jie\t2\n", normalized)
        assertTrue(runCatching { RimeUserDictFormat.normalizeTextContent("a\u0000b") }.isFailure)
        assertTrue(runCatching { RimeUserDictFormat.normalizeTextContent("a\uD800b") }.isFailure)
    }

    @Test
    fun refCountedBridgeGuardsImportUserDictAgainstUninitializedAndOverlapStates() {
        val raw = RecordingRawRimeCalls()
        val bridge = RefCountedRimeBridge(raw)
        val paths = tempWorkspace()
        val dictFile = File(paths.userDir.parentFile, "sample.txt").apply {
            writeText("你好\tni hao\t1\n", Charsets.UTF_8)
        }

        assertEquals(
            RimeUserDictImportCodes.ERR_NOT_INITIALIZED,
            bridge.importUserDict("duoime_pinyin", dictFile.absolutePath)
        )
        assertTrue(raw.importedPayloads.isEmpty())

        assertTrue(bridge.acquireRuntime(paths, "0.1.0"))
        assertEquals(3, bridge.importUserDict("duoime_pinyin", dictFile.absolutePath))
        assertEquals(1, raw.importedPayloads.size)

        // Second overlapping runtime blocks import without touching JNI.
        assertTrue(bridge.acquireRuntime(paths, "0.1.0"))
        assertEquals(
            RimeUserDictImportCodes.ERR_ACTIVE_SESSIONS,
            bridge.importUserDict("duoime_pinyin", dictFile.absolutePath)
        )
        assertEquals(1, raw.importedPayloads.size)

        bridge.releaseRuntime()
        bridge.releaseRuntime()
    }

    @Test
    fun offlineExecutorImportsFilesTextAndEntriesStripsBomCleansTempFilesAndHandlesErrors() {
        val raw = RecordingRawRimeCalls().apply { importReturnCode = 2 }
        val bridge = RefCountedRimeBridge(raw)
        val paths = tempWorkspace()
        val root = paths.userDir.parentFile!!

        // Non-BOM file is passed directly without creating temp copies.
        val plainFile = File(root, "plain.txt").apply {
            writeText("你好\tni hao\t5\n测试\tce shi\t2\n", Charsets.UTF_8)
        }
        val plainResult = RimeNativeExecutor.importUserDictFile(bridge, paths, "duoime_pinyin", plainFile)
        assertEquals(RimeUserDictImportResult.Success("duoime_pinyin", 2), plainResult)
        assertEquals(1, raw.initCount)
        assertEquals(1, raw.finalizeCount)
        assertEquals(0, bridge.activeInstanceCount)
        assertEquals(plainFile.absolutePath, raw.importedPayloads.last().second)

        // BOM-prefixed file is transparently stripped to a temp file and cleaned up afterward.
        val bomFile = File(root, "bom.txt").apply {
            writeBytes(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "世界\tshi jie\t4\n".toByteArray())
        }
        val bomResult = RimeNativeExecutor.importUserDictFile(bridge, paths, "duoime_pinyin", bomFile)
        assertEquals(RimeUserDictImportResult.Success("duoime_pinyin", 2), bomResult)
        assertFalse(raw.importedPayloads.last().second == bomFile.absolutePath)
        assertEquals("世界\tshi jie\t4\n", raw.importedPayloads.last().third)
        assertTrue(
            "Temporary import files must be deleted after import",
            root.listFiles().orEmpty().none { it.name.startsWith(".user_dict_import_") }
        )

        // Structured entries helper formats TSV, imports, and cleans temp file.
        val entriesResult = RimeNativeExecutor.importUserDictEntries(
            bridge = bridge,
            paths = paths,
            dictName = "rime_ice",
            entries = listOf(RimeUserDictEntry("词条", "ci tiao", 9))
        )
        assertEquals(RimeUserDictImportResult.Success("rime_ice", 2), entriesResult)
        assertEquals("词条\tci tiao\t9\n", raw.importedPayloads.last().third)
        assertTrue(root.listFiles().orEmpty().none { it.name.startsWith(".user_dict_import_") })

        // Validation errors reject BEFORE initializing native runtime.
        val initBeforeErrors = raw.initCount
        val badName = RimeNativeExecutor.importUserDictFile(bridge, paths, "../evil", plainFile)
        assertEquals(
            RimeUserDictImportFailureReason.INVALID_DICT_NAME,
            (badName as RimeUserDictImportResult.Failure).reason
        )
        val missingFile = RimeNativeExecutor.importUserDictFile(bridge, paths, "duoime_pinyin", File(root, "nope.txt"))
        assertEquals(
            RimeUserDictImportFailureReason.INVALID_TEXT_FILE,
            (missingFile as RimeUserDictImportResult.Failure).reason
        )
        val dirFile = RimeNativeExecutor.importUserDictFile(bridge, paths, "duoime_pinyin", root)
        assertEquals(
            RimeUserDictImportFailureReason.INVALID_TEXT_FILE,
            (dirFile as RimeUserDictImportResult.Failure).reason
        )
        val badEntries = RimeNativeExecutor.importUserDictEntries(
            bridge,
            paths,
            "duoime_pinyin",
            listOf(RimeUserDictEntry("bad\ttext", "code"))
        )
        assertEquals(
            RimeUserDictImportFailureReason.INVALID_ENTRIES,
            (badEntries as RimeUserDictImportResult.Failure).reason
        )
        assertEquals(initBeforeErrors, raw.initCount)

        // All native error codes map to distinct structured failure reasons.
        val codeToReason = listOf(
            RimeUserDictImportCodes.ERR_INVALID_ARGS to RimeUserDictImportFailureReason.INVALID_DICT_NAME,
            RimeUserDictImportCodes.ERR_NOT_INITIALIZED to RimeUserDictImportFailureReason.NOT_INITIALIZED,
            RimeUserDictImportCodes.ERR_ACTIVE_SESSIONS to RimeUserDictImportFailureReason.WORKSPACE_BUSY,
            RimeUserDictImportCodes.ERR_FILE_NOT_READABLE to RimeUserDictImportFailureReason.INVALID_TEXT_FILE,
            RimeUserDictImportCodes.ERR_API_UNAVAILABLE to RimeUserDictImportFailureReason.API_UNAVAILABLE,
            RimeUserDictImportCodes.ERR_NATIVE_FAILED to RimeUserDictImportFailureReason.NATIVE_IMPORT_FAILED
        )
        for ((code, expectedReason) in codeToReason) {
            raw.importReturnCode = code
            val res = RimeNativeExecutor.importUserDictFile(bridge, paths, "duoime_pinyin", plainFile)
            assertEquals(expectedReason, (res as RimeUserDictImportResult.Failure).reason)
            assertEquals(0, bridge.activeInstanceCount)
        }

        // Busy runtime returns WORKSPACE_BUSY without releasing active runtime.
        raw.importReturnCode = 1
        assertTrue(bridge.acquireRuntime(paths, "0.1.0"))
        val busyResult = RimeNativeExecutor.importUserDictFile(bridge, paths, "duoime_pinyin", plainFile)
        assertEquals(
            RimeUserDictImportFailureReason.WORKSPACE_BUSY,
            (busyResult as RimeUserDictImportResult.Failure).reason
        )
        assertEquals(1, bridge.activeInstanceCount)
        bridge.releaseRuntime()
        assertEquals(0, bridge.activeInstanceCount)

        // Failed nativeInitialize offline reports NOT_INITIALIZED cleanly.
        val failInitBridge = RefCountedRimeBridge(RecordingRawRimeCalls(failInit = true))
        val failInitRes = RimeNativeExecutor.importUserDictFile(failInitBridge, paths, "duoime_pinyin", plainFile)
        assertEquals(
            RimeUserDictImportFailureReason.NOT_INITIALIZED,
            (failInitRes as RimeUserDictImportResult.Failure).reason
        )
    }

    @Test(expected = UnsatisfiedLinkError::class)
    fun offlineImportPropagatesUnsatisfiedLinkErrorWhenNativeLibraryMissing() {
        val paths = tempWorkspace()
        val file = File(paths.userDir.parentFile, "entries.txt").apply {
            writeText("你好\tni hao\t1\n", Charsets.UTF_8)
        }
        val bridge = RefCountedRimeBridge(RecordingRawRimeCalls(failLoad = true))
        RimeNativeExecutor.importUserDictFile(bridge, paths, "duoime_pinyin", file)
    }

    @Test
    fun liveEngineTearsDownAndRestoresSessionAroundImportPreservingIncognitoAndHandlingFailures() {
        val raw = RecordingRawRimeCalls().apply { importReturnCode = 4 }
        val bridge = RefCountedRimeBridge(raw)
        val paths = tempWorkspace()
        val engine = RimeInputEngine(
            bridge = bridge,
            paths = paths,
            distributionVersion = "0.1.0",
            initialConfig = RimeInitialConfig(variant = ChineseVariant.TRADITIONAL, incognito = true),
            runNative = { block -> block() }
        )
        raw.lifecycleEvents.clear()

        // Empty batch returns Success(0) without tearing down session.
        assertEquals(
            RimeUserDictImportResult.Success("duoime_pinyin", 0),
            engine.importUserDictEntries("duoime_pinyin", emptyList())
        )
        assertTrue("Empty batch must not churn native session", raw.lifecycleEvents.isEmpty())

        // Active import destroys session -> imports with 0 live sessions -> creates new session + restores incognito & traditional.
        val res = engine.importUserDictEntries(
            dictName = RimeEngineMetadata.DEFAULT_USER_DICT_NAME,
            entries = listOf(RimeUserDictEntry("自訂詞", "zi ding ci", 8))
        )
        assertEquals(RimeUserDictImportResult.Success("duoime_pinyin", 4), res)
        assertEquals(
            listOf(
                "destroy:1",
                "import:duoime_pinyin:sessions=0",
                "create:2",
                "selectSchema:2:duoime_pinyin_26_incognito",
                "setOption:2:${EngineOptions.ASCII_MODE}=false",
                "setOption:2:${EngineOptions.TRADITIONALIZATION}=true"
            ),
            raw.lifecycleEvents
        )
        assertEquals("自訂詞\tzi ding ci\t8\n", raw.importedPayloads.last().third)
        assertFalse(engine.isClosed)

        // Overlapped runtime returns WORKSPACE_BUSY while restoring engine session cleanly without closing.
        assertTrue(bridge.acquireRuntime(paths, "0.1.0"))
        val overlapRes = engine.importUserDictText("duoime_pinyin", "测试\tce shi\t1\n")
        assertEquals(
            RimeUserDictImportFailureReason.WORKSPACE_BUSY,
            (overlapRes as RimeUserDictImportResult.Failure).reason
        )
        assertFalse(engine.isClosed)
        assertEquals(1, raw.activeSessions.size)
        bridge.releaseRuntime()

        // Cancellation closes engine cleanly so no sessionless engine or refcount leaks.
        raw.cancelOnNextImport = true
        val cancelErr = runCatching {
            engine.importUserDictText("duoime_pinyin", "取消\tqu xiao\t1\n")
        }.exceptionOrNull()
        assertTrue("Expected CancellationException, got $cancelErr", cancelErr is CancellationException)
        assertTrue(engine.isClosed)
        assertEquals(0, bridge.activeInstanceCount)
        assertTrue(raw.activeSessions.isEmpty())

        // Closed engine rejects subsequent imports cleanly without touching native bridge.
        val closedRes = engine.importUserDictEntries("duoime_pinyin", emptyList())
        assertEquals(
            RimeUserDictImportFailureReason.ENGINE_CLOSED,
            (closedRes as RimeUserDictImportResult.Failure).reason
        )

        // Failed session restoration after import closes engine and releases runtime refcount.
        val rawRestoreFail = RecordingRawRimeCalls().apply { importReturnCode = 1 }
        val restoreFailBridge = RefCountedRimeBridge(rawRestoreFail)
        val engine2 = RimeInputEngine(
            bridge = restoreFailBridge,
            paths = paths,
            distributionVersion = "0.1.0",
            runNative = { block -> block() }
        )
        rawRestoreFail.failNextCreateSession = true
        val restoreErr = runCatching {
            engine2.importUserDictText("duoime_pinyin", "恢复\thui fu\t1\n")
        }.exceptionOrNull()
        assertTrue(
            "Expected IllegalStateException on session restore failure, got $restoreErr",
            restoreErr is IllegalStateException
        )
        assertTrue(engine2.isClosed)
        assertEquals(0, restoreFailBridge.activeInstanceCount)
        assertTrue(rawRestoreFail.activeSessions.isEmpty())
    }
}
