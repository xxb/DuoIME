// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.settings

import dev.duoime.engine.voice.offline.VoiceInstalledModelInfo
import dev.duoime.engine.voice.offline.VoiceModelArchitecture
import dev.duoime.engine.voice.offline.VoiceModelImportFailureReason
import dev.duoime.engine.voice.offline.VoiceModelImportResult
import dev.duoime.engine.voice.offline.VoiceModelInstaller
import dev.duoime.engine.voice.offline.VoiceModelLicenseId
import dev.duoime.engine.voice.offline.VoiceModelManifest
import dev.duoime.engine.voice.offline.VoiceModelStagingResult
import dev.duoime.engine.voice.offline.VoiceModelValidationResult
import dev.duoime.runtime.rime.SafDocumentNode
import dev.duoime.runtime.rime.SafTreeNodeSource
import dev.duoime.runtime.voice.VoiceModelSafImporter
import dev.duoime.runtime.voice.VoicePickedDocument
import dev.duoime.runtime.voice.VoiceWorkspaceCoordinatorEngine
import dev.duoime.runtime.voice.VoiceWorkspaceFeedback
import dev.duoime.runtime.voice.VoiceWorkspaceHost
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceModelSafImporterAndCoordinatorTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private fun fakeOnnx(size: Int = 256): ByteArray = ByteArray(size) { idx ->
        when (idx) {
            0 -> 0x08.toByte()
            1 -> 0x07.toByte()
            else -> (idx and 0x7F).toByte()
        }
    }

    private fun fakeTokens(count: Int = 16): ByteArray =
        (0 until count).joinToString("\n") { "tok$it $it" }.toByteArray(Charsets.UTF_8)

    private fun zipBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                if (!name.endsWith("/")) {
                    zos.write(bytes)
                }
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test
    fun stageZipStreamExtractsValidBundleAndBlocksSkippedEntryBomb() {
        val validZip = zipBytes(
            listOf(
                "sense-voice/" to ByteArray(0),
                "__MACOSX/._model.int8.onnx" to ByteArray(16),
                "sense-voice/model.int8.onnx" to fakeOnnx(256),
                "sense-voice/tokens.txt" to fakeTokens(20)
            )
        )
        val ok = VoiceModelSafImporter.stageZipStream(
            ByteArrayInputStream(validZip),
            tempFolder.newFolder("zip_ok")
        )
        assertTrue("Expected success, got $ok", ok is VoiceModelStagingResult.Success)
        assertEquals(20, (ok as VoiceModelStagingResult.Success).vocabSize)

        val bombZip = zipBytes(
            listOf(
                "__MACOSX/._huge" to ByteArray(2048),
                "model.onnx" to fakeOnnx(128),
                "tokens.txt" to fakeTokens(16)
            )
        )
        val bomb = VoiceModelSafImporter.stageZipStream(
            inputStream = ByteArrayInputStream(bombZip),
            stageDir = tempFolder.newFolder("zip_bomb"),
            maxTotalImportBytes = 512L
        )
        assertTrue(bomb is VoiceModelStagingResult.Failure)
        assertEquals(
            VoiceModelImportFailureReason.TOTAL_SIZE_TOO_LARGE,
            (bomb as VoiceModelStagingResult.Failure).reason
        )
    }

    @Test
    fun stagePickedDocumentsSupportsTwoFilePairZipAndRejectsStandaloneOnnx() {
        val pair = VoiceModelSafImporter.stagePickedDocuments(
            documents = listOf(
                VoicePickedDocument("model.int8.onnx", 256L) { ByteArrayInputStream(fakeOnnx(256)) },
                VoicePickedDocument("tokens.txt", -1L) { ByteArrayInputStream(fakeTokens(18)) }
            ),
            stageDir = tempFolder.newFolder("pair_ok")
        )
        assertTrue("Expected success, got $pair", pair is VoiceModelStagingResult.Success)
        assertEquals(18, (pair as VoiceModelStagingResult.Success).vocabSize)

        val singleOnnx = VoiceModelSafImporter.stagePickedDocuments(
            documents = listOf(
                VoicePickedDocument("model.int8.onnx", 256L) { ByteArrayInputStream(fakeOnnx(256)) }
            ),
            stageDir = tempFolder.newFolder("single_onnx")
        )
        assertTrue(singleOnnx is VoiceModelStagingResult.Failure)
        assertEquals(
            VoiceModelImportFailureReason.MISSING_TOKENS,
            (singleOnnx as VoiceModelStagingResult.Failure).reason
        )

        val singleZipBytes = zipBytes(
            listOf("model.onnx" to fakeOnnx(256), "tokens.txt" to fakeTokens(14))
        )
        // Trickle 1-byte-at-a-time InputStream verifies partial-read safe ZIP magic sniffing
        val trickleStream = object : InputStream() {
            private var pos = 0
            override fun read(): Int = if (pos < singleZipBytes.size) singleZipBytes[pos++].toInt() and 0xFF else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= singleZipBytes.size) return -1
                b[off] = singleZipBytes[pos++]
                return 1
            }
        }
        val singleZip = VoiceModelSafImporter.stagePickedDocuments(
            documents = listOf(
                VoicePickedDocument("bundle.zip", singleZipBytes.size.toLong()) { trickleStream }
            ),
            stageDir = tempFolder.newFolder("single_zip")
        )
        assertTrue(
            "Expected trickle-stream ZIP import to succeed, got $singleZip",
            singleZip is VoiceModelStagingResult.Success
        )
    }

    @Test
    fun stageTreeNodesSupportsNestedSafFolderAndRejectsUnsafeNames() {
        val treeSource = object : SafTreeNodeSource {
            override fun listChildren(parentDocumentId: String): List<SafDocumentNode> = when (parentDocumentId) {
                "root" -> listOf(
                    SafDocumentNode("mac", "__MACOSX", isDirectory = true),
                    SafDocumentNode("sub", "paraformer-zh", isDirectory = true),
                    SafDocumentNode("ds", ".DS_Store", isDirectory = false, sizeBytes = 8)
                )
                "sub" -> listOf(
                    SafDocumentNode("m", "model.int8.onnx", isDirectory = false, sizeBytes = 256),
                    SafDocumentNode("t", "tokens.txt", isDirectory = false, sizeBytes = 128)
                )
                else -> emptyList()
            }

            override fun openStream(documentId: String): InputStream? = when (documentId) {
                "m" -> ByteArrayInputStream(fakeOnnx(256))
                "t" -> ByteArrayInputStream(fakeTokens(22))
                else -> null
            }
        }
        val ok = VoiceModelSafImporter.stageTreeNodes("root", treeSource, tempFolder.newFolder("tree_ok"))
        assertTrue("Expected tree success, got $ok", ok is VoiceModelStagingResult.Success)
        assertEquals(22, (ok as VoiceModelStagingResult.Success).vocabSize)

        val unsafeSource = object : SafTreeNodeSource {
            override fun listChildren(parentDocumentId: String): List<SafDocumentNode> = listOf(
                SafDocumentNode("bad", "../evil.onnx", isDirectory = false)
            )

            override fun openStream(documentId: String): InputStream? = null
        }
        val unsafe = VoiceModelSafImporter.stageTreeNodes("root", unsafeSource, tempFolder.newFolder("tree_bad"))
        assertTrue(unsafe is VoiceModelStagingResult.Failure)
        assertEquals(
            VoiceModelImportFailureReason.UNSAFE_PATH,
            (unsafe as VoiceModelStagingResult.Failure).reason
        )

        // Subdirectory count cap (> MAX_TREE_DIRS empty dirs) must fail cleanly
        val manyDirsSource = object : SafTreeNodeSource {
            override fun listChildren(parentDocumentId: String): List<SafDocumentNode> =
                if (parentDocumentId == "root") {
                    (0..VoiceModelSafImporter.MAX_TREE_DIRS).map { idx ->
                        SafDocumentNode("dir_$idx", "d$idx", isDirectory = true)
                    }
                } else {
                    emptyList()
                }

            override fun openStream(documentId: String): InputStream? = null
        }
        val tooManyDirs = VoiceModelSafImporter.stageTreeNodes(
            "root",
            manyDirsSource,
            tempFolder.newFolder("tree_many_dirs")
        )
        assertTrue(tooManyDirs is VoiceModelStagingResult.Failure)
        assertEquals(
            VoiceModelImportFailureReason.TOO_MANY_FILES,
            (tooManyDirs as VoiceModelStagingResult.Failure).reason
        )
    }

    @Test
    fun coordinatorEngineUnloadsBeforeMutatingRollsBackOnFailureAndRemovesCleanly() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engine = VoiceWorkspaceCoordinatorEngine(ioDispatcher = dispatcher)
        val userDir = File(tempFolder.root, "duoime/voice/user")
        val events = mutableListOf<String>()
        var nextValidation: VoiceModelValidationResult = VoiceModelValidationResult.Valid(
            VoiceModelManifest(
                architecture = VoiceModelArchitecture.SENSE_VOICE_CTC,
                modelType = "sense_voice_ctc",
                displayName = "SenseVoice-Small",
                modelSizeBytes = 256L,
                vocabSize = 16,
                licenseId = VoiceModelLicenseId.FUNASR_MODEL_LICENSE_V1_1,
                installedAtEpochMs = 1000L
            )
        )

        var allowMutation = true
        val host = object : VoiceWorkspaceHost {
            override fun userModelDir(): File = userDir

            override fun inspectInstalledModel(): VoiceInstalledModelInfo = VoiceModelInstaller.inspectModelDir(userDir)

            override fun validateModel(modelFile: File, tokensFile: File): VoiceModelValidationResult {
                events += "validate"
                return nextValidation
            }

            override suspend fun beginModelMutation(): Boolean {
                events += "beginMutation"
                return allowMutation
            }

            override fun endModelMutation() {
                events += "endMutation"
            }

            override fun notifyLiveOfflineModelChanged() {
                events += "reload"
            }
        }

        // 1. Initial status is uninstalled
        engine.refreshStatus(host)
        assertTrue(engine.uiState.value.loaded)
        assertFalse(engine.uiState.value.isInstalled)

        // 2. Successful import holds mutation guard across validate+swap and releases before reload
        val res1 = engine.importStaged(host) { stageDir ->
            VoiceModelSafImporter.stagePickedDocuments(
                listOf(
                    VoicePickedDocument("model.int8.onnx", 256L) { ByteArrayInputStream(fakeOnnx(256)) },
                    VoicePickedDocument("tokens.txt", -1L) { ByteArrayInputStream(fakeTokens(16)) }
                ),
                stageDir
            )
        }
        assertTrue(res1 is VoiceModelImportResult.Success)
        assertEquals(listOf("beginMutation", "validate", "endMutation", "reload"), events)
        assertTrue(engine.uiState.value.isInstalled)
        assertEquals("SenseVoice-Small", engine.uiState.value.displayName)
        assertEquals(VoiceModelLicenseId.FUNASR_MODEL_LICENSE_V1_1, engine.uiState.value.licenseId)
        assertTrue(engine.uiState.value.feedback is VoiceWorkspaceFeedback.Imported)

        // 3. Failed second import still releases mutation guard and preserves SenseVoice-Small
        events.clear()
        nextValidation = VoiceModelValidationResult.Invalid("smoke probe mismatch")
        val res2 = engine.importStaged(host) { stageDir ->
            VoiceModelSafImporter.stagePickedDocuments(
                listOf(
                    VoicePickedDocument("model.onnx", 512L) { ByteArrayInputStream(fakeOnnx(512)) },
                    VoicePickedDocument("tokens.txt", -1L) { ByteArrayInputStream(fakeTokens(24)) }
                ),
                stageDir
            )
        }
        assertTrue(res2 is VoiceModelImportResult.Failure)
        assertTrue((res2 as VoiceModelImportResult.Failure).rolledBack)
        assertEquals(listOf("beginMutation", "validate", "endMutation", "reload"), events)
        assertTrue(engine.uiState.value.isInstalled)
        assertEquals("SenseVoice-Small", engine.uiState.value.displayName)
        val failFeedback = engine.uiState.value.feedback as VoiceWorkspaceFeedback.Failed
        assertTrue(failFeedback.rolledBack)

        // 4. Busy unload timeout blocks removeModel cleanly without deleting files
        events.clear()
        allowMutation = false
        assertFalse(engine.removeModel(host))
        assertEquals(listOf("beginMutation"), events)
        assertTrue(engine.uiState.value.isInstalled)
        allowMutation = true

        // 5. Remove holds mutation guard across delete and releases before reload
        events.clear()
        assertTrue(engine.removeModel(host))
        assertEquals(listOf("beginMutation", "endMutation", "reload"), events)
        assertFalse(engine.uiState.value.isInstalled)
        assertEquals(VoiceWorkspaceFeedback.Removed, engine.uiState.value.feedback)
    }
}
