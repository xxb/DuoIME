// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.voice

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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceWorkspaceAndSafTest {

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
    fun safImporterDefensivelyCopiesMimeTypesValidatesZipPairsAndTreeCaps() {
        val mimes = VoiceModelSafImporter.importMimeTypes()
        assertEquals(VoiceModelSafImporter.IMPORT_MIME_TYPES, mimes.toList())
        mimes[0] = "mutated/type"
        assertEquals(VoiceModelSafImporter.IMPORT_MIME_TYPES.first(), VoiceModelSafImporter.importMimeTypes().first())

        val validZip = zipBytes(
            listOf(
                "sense-voice/model.int8.onnx" to fakeOnnx(256),
                "sense-voice/tokens.txt" to fakeTokens(20)
            )
        )
        val okZip = VoiceModelSafImporter.stageZipStream(
            ByteArrayInputStream(validZip),
            tempFolder.newFolder("zip_ok")
        )
        assertTrue(okZip is VoiceModelStagingResult.Success)
        assertEquals(20, (okZip as VoiceModelStagingResult.Success).vocabSize)

        val pair = VoiceModelSafImporter.stagePickedDocuments(
            documents = listOf(
                VoicePickedDocument("model.int8.onnx", 256L) { ByteArrayInputStream(fakeOnnx(256)) },
                VoicePickedDocument("tokens.txt", -1L) { ByteArrayInputStream(fakeTokens(18)) }
            ),
            stageDir = tempFolder.newFolder("pair_ok")
        )
        assertTrue(pair is VoiceModelStagingResult.Success)

        val unsafeSource = object : SafTreeNodeSource {
            override fun listChildren(parentDocumentId: String): List<SafDocumentNode> = listOf(
                SafDocumentNode("bad", "../evil.onnx", isDirectory = false)
            )

            override fun openStream(documentId: String): InputStream? = null
        }
        val unsafe = VoiceModelSafImporter.stageTreeNodes("root", unsafeSource, tempFolder.newFolder("tree_bad"))
        assertEquals(VoiceModelImportFailureReason.UNSAFE_PATH, (unsafe as VoiceModelStagingResult.Failure).reason)
    }

    @Test
    fun coordinatorEngineAndLifecycleCoordinatorManageMutationRollbackAndScopeClose() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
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
        val host = object : VoiceWorkspaceHost {
            override fun userModelDir(): File = userDir
            override fun inspectInstalledModel(): VoiceInstalledModelInfo = VoiceModelInstaller.inspectModelDir(userDir)
            override fun validateModel(modelFile: File, tokensFile: File): VoiceModelValidationResult {
                events += "validate"
                return nextValidation
            }
            override suspend fun beginModelMutation(): Boolean {
                events += "begin"
                return true
            }
            override fun endModelMutation() {
                events += "end"
            }
            override fun notifyLiveOfflineModelChanged() {
                events += "reload"
            }
        }

        val ownedScope = CoroutineScope(SupervisorJob() + dispatcher)
        val coordinator = VoiceWorkspaceCoordinator(
            VoiceWorkspaceCoordinatorConfig(
                appContext = null,
                coordinatorScope = ownedScope,
                ownsScope = true,
                customHost = host,
                ioDispatcher = dispatcher
            )
        )
        coordinator.refreshStatus()
        advanceUntilIdle()
        assertTrue(coordinator.uiState.value.loaded)
        assertFalse(coordinator.uiState.value.isInstalled)

        val localDir = tempFolder.newFolder("dl_model")
        val modelFile = File(localDir, "model.int8.onnx").apply { writeBytes(fakeOnnx(256)) }
        val tokensFile = File(localDir, "tokens.txt").apply { writeBytes(fakeTokens(16)) }
        val installRes = coordinator.installDownloadedFiles(modelFile, tokensFile)
        assertTrue(installRes is VoiceModelImportResult.Success)
        assertEquals(listOf("begin", "validate", "end", "reload"), events)
        assertTrue(coordinator.uiState.value.isInstalled)

        // Invalid second install rolls back cleanly (fresh staged files since stageLocalModelFiles may move inputs)
        events.clear()
        nextValidation = VoiceModelValidationResult.Invalid("smoke probe failed")
        val localDir2 = tempFolder.newFolder("dl_model_2")
        val modelFile2 = File(localDir2, "model.onnx").apply { writeBytes(fakeOnnx(512)) }
        val tokensFile2 = File(localDir2, "tokens.txt").apply { writeBytes(fakeTokens(24)) }
        val failRes = coordinator.installDownloadedFiles(modelFile2, tokensFile2)
        assertTrue("Expected rolledBack=true, got $failRes", (failRes as VoiceModelImportResult.Failure).rolledBack)
        assertTrue(coordinator.uiState.value.isInstalled)

        coordinator.removeModel()
        advanceUntilIdle()
        assertFalse(coordinator.uiState.value.isInstalled)
        assertEquals(VoiceWorkspaceFeedback.Removed, coordinator.uiState.value.feedback)

        coordinator.close()
        assertFalse(ownedScope.isActive)
    }
}
