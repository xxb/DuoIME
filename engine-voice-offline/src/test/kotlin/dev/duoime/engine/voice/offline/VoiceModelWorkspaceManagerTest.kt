// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.voice.offline

import java.io.ByteArrayInputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VoiceModelWorkspaceManagerTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private fun fakeOnnxBytes(size: Int = 256): ByteArray = ByteArray(size) { idx ->
        when (idx) {
            0 -> 0x08.toByte()
            1 -> 0x07.toByte()
            else -> (idx and 0x7F).toByte()
        }
    }

    private fun fakeTokensText(count: Int = 16): String = (0 until count).joinToString("\n") { "tok$it $it" }

    @Test
    fun stageArchiveEntriesNormalizesNestedSenseVoiceFilesAndIgnoresMacOsxMetadata() {
        val stageDir = tempFolder.newFolder("stage_ok")
        val entries = sequenceOf(
            VoiceModelImportEntry("__MACOSX/._model.int8.onnx", 16) { ByteArrayInputStream(ByteArray(16)) },
            VoiceModelImportEntry("sense-voice/model.int8.onnx", 256) { ByteArrayInputStream(fakeOnnxBytes()) },
            VoiceModelImportEntry("sense-voice/tokens.txt", -1) { ByteArrayInputStream(fakeTokensText().toByteArray()) }
        )

        val staged = VoiceModelWorkspaceManager.stageArchiveEntries(entries, stageDir)
        assertTrue("Expected success, got $staged", staged is VoiceModelStagingResult.Success)
        val success = staged as VoiceModelStagingResult.Success
        assertEquals(256L, success.modelSizeBytes)
        assertEquals(16, success.vocabSize)
        assertTrue(File(stageDir, VoiceOfflineEngineMetadata.MODEL_FILE_NAME).isFile)
        assertTrue(File(stageDir, VoiceOfflineEngineMetadata.TOKENS_FILE_NAME).isFile)
    }

    @Test
    fun stageArchiveEntriesRejectsPathTraversalForbiddenExtAndSkippedZipBomb() {
        val traversal = VoiceModelWorkspaceManager.stageArchiveEntries(
            sequenceOf(VoiceModelImportEntry("../evil.onnx", 64) { ByteArrayInputStream(fakeOnnxBytes()) }),
            tempFolder.newFolder("stage_trav")
        )
        assertTrue(traversal is VoiceModelStagingResult.Failure)
        assertEquals(
            VoiceModelImportFailureReason.UNSAFE_PATH,
            (traversal as VoiceModelStagingResult.Failure).reason
        )

        val forbidden = VoiceModelWorkspaceManager.stageArchiveEntries(
            sequenceOf(VoiceModelImportEntry("libhack.so", 16) { ByteArrayInputStream(ByteArray(16)) }),
            tempFolder.newFolder("stage_so")
        )
        assertTrue(forbidden is VoiceModelStagingResult.Failure)
        assertEquals(
            VoiceModelImportFailureReason.FORBIDDEN_FILE_TYPE,
            (forbidden as VoiceModelStagingResult.Failure).reason
        )

        // Skipped __MACOSX entry exceeding custom total budget MUST still be rejected!
        val skippedBomb = VoiceModelWorkspaceManager.stageArchiveEntries(
            entries = sequenceOf(
                VoiceModelImportEntry("__MACOSX/bomb.bin", -1) { ByteArrayInputStream(ByteArray(2048)) }
            ),
            stageDir = tempFolder.newFolder("stage_bomb"),
            maxTotalImportBytes = 512L
        )
        assertTrue(skippedBomb is VoiceModelStagingResult.Failure)
        assertEquals(
            VoiceModelImportFailureReason.TOTAL_SIZE_TOO_LARGE,
            (skippedBomb as VoiceModelStagingResult.Failure).reason
        )
    }

    @Test
    fun stageModelAndTokensStreamsValidatesOnnxHeaderAndTokens() {
        val ok = VoiceModelWorkspaceManager.stageModelAndTokensStreams(
            modelStream = ByteArrayInputStream(fakeOnnxBytes()),
            tokensStream = ByteArrayInputStream(fakeTokensText(20).toByteArray()),
            stageDir = tempFolder.newFolder("stage_pair_ok")
        )
        assertTrue(ok is VoiceModelStagingResult.Success)
        assertEquals(20, (ok as VoiceModelStagingResult.Success).vocabSize)

        val badHeader = VoiceModelWorkspaceManager.stageModelAndTokensStreams(
            modelStream = ByteArrayInputStream("<html>not onnx</html>".repeat(10).toByteArray()),
            tokensStream = ByteArrayInputStream(fakeTokensText(20).toByteArray()),
            stageDir = tempFolder.newFolder("stage_pair_bad")
        )
        assertTrue(badHeader is VoiceModelStagingResult.Failure)
        assertEquals(
            VoiceModelImportFailureReason.INVALID_MODEL,
            (badHeader as VoiceModelStagingResult.Failure).reason
        )
    }

    @Test
    fun commitStagedModelWritesManifestRollsBackOnValidationFailureAndRemovesCleanly() {
        val userDir = File(tempFolder.root, "duoime/voice/user")
        val firstStage = VoiceModelWorkspaceManager.stageModelAndTokensStreams(
            modelStream = ByteArrayInputStream(fakeOnnxBytes(256)),
            tokensStream = ByteArrayInputStream(fakeTokensText(16).toByteArray()),
            stageDir = tempFolder.newFolder("stage_1")
        ) as VoiceModelStagingResult.Success

        val firstManifest = VoiceModelManifest(
            architecture = VoiceModelArchitecture.PARAFORMER,
            modelType = "paraformer",
            displayName = "Paraformer-zh",
            modelSizeBytes = 256L,
            vocabSize = 16,
            licenseId = VoiceModelLicenseId.APACHE_2_0,
            installedAtEpochMs = 1000L
        )
        val firstCommit = VoiceModelWorkspaceManager.commitStagedModel(userDir, firstStage) { _, _ ->
            VoiceModelValidationResult.Valid(firstManifest)
        }
        assertTrue(firstCommit is VoiceModelImportResult.Success)

        val installed = VoiceModelInstaller.inspectModelDir(userDir)
        assertTrue(installed.isInstalled)
        assertEquals("Paraformer-zh", installed.displayName)
        assertEquals(VoiceModelLicenseId.APACHE_2_0, installed.licenseId)
        assertNotNull(installed.manifest)

        // Second commit validates staged files directly BEFORE touching userDir -> leaves firstManifest untouched
        val secondStage = VoiceModelWorkspaceManager.stageModelAndTokensStreams(
            modelStream = ByteArrayInputStream(fakeOnnxBytes(512)),
            tokensStream = ByteArrayInputStream(fakeTokensText(24).toByteArray()),
            stageDir = tempFolder.newFolder("stage_2")
        ) as VoiceModelStagingResult.Success

        var validatedPath: File? = null
        val failedCommit = VoiceModelWorkspaceManager.commitStagedModel(userDir, secondStage) { modelFile, _ ->
            validatedPath = modelFile
            VoiceModelValidationResult.Invalid("smoke probe failed")
        }
        assertNotNull(validatedPath)
        assertFalse(
            "Validation must run on isolated staged file before swapping into userDir",
            validatedPath!!.parentFile == userDir
        )
        assertTrue(failedCommit is VoiceModelImportResult.Failure)
        assertTrue((failedCommit as VoiceModelImportResult.Failure).rolledBack)

        val afterRollback = VoiceModelInstaller.inspectModelDir(userDir)
        assertTrue(afterRollback.isInstalled)
        assertEquals(256L, afterRollback.modelSizeBytes)
        assertEquals("Paraformer-zh", afterRollback.displayName)

        // Remove cleans up completely
        assertTrue(VoiceModelWorkspaceManager.removeUserModel(userDir))
        assertFalse(VoiceModelInstaller.inspectModelDir(userDir).isInstalled)
    }

    @Test
    fun swapValidatedStagePreservesExistingModelWhenBackupMoveFails() {
        val parent = tempFolder.newFolder("voice_parent")
        val userDir = File(parent, "user")
        val initialStage = VoiceModelWorkspaceManager.stageModelAndTokensStreams(
            modelStream = ByteArrayInputStream(fakeOnnxBytes(256)),
            tokensStream = ByteArrayInputStream(fakeTokensText(16).toByteArray()),
            stageDir = tempFolder.newFolder("stage_init")
        ) as VoiceModelStagingResult.Success
        val existingManifest = VoiceModelManifest(
            architecture = VoiceModelArchitecture.PARAFORMER,
            modelType = "paraformer",
            displayName = "Paraformer-zh",
            modelSizeBytes = 256L,
            vocabSize = 16,
            licenseId = VoiceModelLicenseId.APACHE_2_0,
            installedAtEpochMs = 1000L
        )
        assertTrue(
            VoiceModelWorkspaceManager.commitStagedModel(userDir, initialStage) { _, _ ->
                VoiceModelValidationResult.Valid(existingManifest)
            } is VoiceModelImportResult.Success
        )

        val replacementStage = tempFolder.newFolder("stage_replace").apply {
            File(this, VoiceOfflineEngineMetadata.MODEL_FILE_NAME).writeBytes(fakeOnnxBytes(512))
            File(this, VoiceOfflineEngineMetadata.TOKENS_FILE_NAME).writeText(fakeTokensText(24))
        }
        val replacementManifest = existingManifest.copy(displayName = "SenseVoice-Small", modelSizeBytes = 512L)

        // Simulate filesystem failure mid-backup (creates partial backup dir then throws)
        var capturedBackupDir: File? = null
        val result = VoiceModelWorkspaceManager.swapValidatedStageLocked(
            parent = parent,
            userModelDir = userDir,
            stagedDir = replacementStage,
            manifest = replacementManifest
        ) { src, dst ->
            if (src == userDir) {
                capturedBackupDir = dst
                dst.mkdirs()
                File(dst, "partial.tmp").writeText("partial")
                throw java.io.IOException("Simulated backup move failure")
            }
        }

        assertTrue(result is VoiceModelImportResult.Failure)
        assertTrue((result as VoiceModelImportResult.Failure).rolledBack)
        assertNotNull(capturedBackupDir)
        assertFalse("Partial backup directory should be cleaned up", capturedBackupDir!!.exists())
        val stillInstalled = VoiceModelInstaller.inspectModelDir(userDir)
        assertTrue("Existing model must remain untouched when backup creation fails", stillInstalled.isInstalled)
        assertEquals("Paraformer-zh", stillInstalled.displayName)
        assertEquals(256L, stillInstalled.modelSizeBytes)
    }

    @Test
    fun stageLocalModelFilesMovesVerifiedFilesIntoStageDirCleanly() {
        val dlDir = tempFolder.newFolder("dl_verified")
        val modelFile = File(dlDir, "model.int8.onnx").apply { writeBytes(fakeOnnxBytes(512)) }
        val tokensFile = File(dlDir, "tokens.txt").apply { writeText(fakeTokensText(32)) }
        val stageDir = File(tempFolder.root, "stage_local")

        val res = VoiceModelWorkspaceManager.stageLocalModelFiles(modelFile, tokensFile, stageDir)
        assertTrue("Expected staging success, got $res", res is VoiceModelStagingResult.Success)
        val ok = res as VoiceModelStagingResult.Success
        assertEquals(512L, ok.modelSizeBytes)
        assertEquals(32, ok.vocabSize)
        assertTrue(ok.modelFile.isFile)
        assertTrue(ok.tokensFile.isFile)
    }
}
