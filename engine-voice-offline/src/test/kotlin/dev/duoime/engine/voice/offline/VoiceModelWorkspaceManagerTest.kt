// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.voice.offline

import dev.duoime.core.model.catalog.InstalledModelManifest
import dev.duoime.core.model.catalog.InstalledModelManifestValidator
import dev.duoime.core.model.catalog.ModelCapability
import dev.duoime.core.model.catalog.VersionedModelStore
import dev.duoime.core.model.catalog.VoiceAdapterParams
import java.io.ByteArrayInputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
        val existingManifest = VoiceModelManifest(
            architecture = VoiceModelArchitecture.PARAFORMER,
            modelType = "paraformer",
            displayName = "Paraformer-zh",
            modelSizeBytes = 256L,
            vocabSize = 16,
            licenseId = VoiceModelLicenseId.APACHE_2_0,
            installedAtEpochMs = 1000L
        )
        userDir.mkdirs()
        File(userDir, VoiceOfflineEngineMetadata.MODEL_FILE_NAME).writeBytes(fakeOnnxBytes(256))
        File(userDir, VoiceOfflineEngineMetadata.TOKENS_FILE_NAME).writeText(fakeTokensText(16))
        File(userDir, VoiceOfflineEngineMetadata.MANIFEST_FILE_NAME).writeText(existingManifest.toJson())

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

    @Test
    fun versionedWorkspaceRetainsActivePlusOneAndSupportsRollback() {
        val workspaceRoot = tempFolder.newFolder("voice_versioned")
        fun installVer(version: String, modelSize: Int, vocabCount: Int, name: String) {
            val stage = VoiceModelWorkspaceManager.stageModelAndTokensStreams(
                modelStream = ByteArrayInputStream(fakeOnnxBytes(modelSize)),
                tokensStream = ByteArrayInputStream(fakeTokensText(vocabCount).toByteArray()),
                stageDir = tempFolder.newFolder("stage_$version")
            ) as VoiceModelStagingResult.Success
            val commit = VoiceModelWorkspaceManager.commitVersionedModel(
                workspaceRoot = workspaceRoot,
                staged = stage,
                modelId = "paraformer-zh",
                version = version
            ) { _, _ ->
                VoiceModelValidationResult.Valid(
                    VoiceModelManifest(
                        architecture = VoiceModelArchitecture.PARAFORMER,
                        modelType = "paraformer",
                        displayName = name,
                        modelSizeBytes = modelSize.toLong(),
                        vocabSize = vocabCount,
                        licenseId = VoiceModelLicenseId.APACHE_2_0,
                        installedAtEpochMs = 1000L
                    )
                )
            }
            assertTrue("Expected commit success for $version, got $commit", commit is VoiceModelImportResult.Success)
        }

        installVer("v1", 256, 16, "Paraformer-v1")
        installVer("v2", 384, 20, "Paraformer-v2")
        installVer("v3", 512, 24, "Paraformer-v3")

        val modelDir = File(workspaceRoot, "${VersionedModelStore.MODELS_DIR_NAME}/paraformer-zh")
        assertFalse("v1 should be pruned under active+1 retention", File(modelDir, "v1").exists())
        assertTrue("v2 must be retained for rollback", File(modelDir, "v2").isDirectory)
        assertTrue("v3 must be retained as active", File(modelDir, "v3").isDirectory)

        val activeV3 = VoiceModelInstaller.inspectWorkspaceRoot(workspaceRoot)
        assertTrue(activeV3.isInstalled)
        assertEquals("v3", activeV3.version)
        assertEquals("Paraformer-v3", activeV3.displayName)
        assertTrue(activeV3.canRollback)

        assertTrue(VoiceModelWorkspaceManager.rollbackToPrevious(workspaceRoot))
        val rolledBack = VoiceModelInstaller.inspectWorkspaceRoot(workspaceRoot)
        assertTrue(rolledBack.isInstalled)
        assertEquals("v2", rolledBack.version)
        assertEquals("Paraformer-v2", rolledBack.displayName)
        assertFalse(rolledBack.canRollback)
    }

    @Test
    fun legacyUserDirAutoMigratesWithoutShadowingNewerVersionedInstall() {
        val workspaceRoot = tempFolder.newFolder("voice_legacy_mig")
        val legacyUserDir = File(workspaceRoot, "user").apply { mkdirs() }
        val legacyManifest = VoiceModelManifest(
            architecture = VoiceModelArchitecture.PARAFORMER,
            modelType = "paraformer",
            displayName = "Legacy Paraformer",
            modelSizeBytes = 256L,
            vocabSize = 16,
            licenseId = VoiceModelLicenseId.APACHE_2_0,
            installedAtEpochMs = 1000L
        )
        File(legacyUserDir, VoiceOfflineEngineMetadata.MODEL_FILE_NAME).writeBytes(fakeOnnxBytes(256))
        File(legacyUserDir, VoiceOfflineEngineMetadata.TOKENS_FILE_NAME).writeText(fakeTokensText(16))
        File(legacyUserDir, VoiceOfflineEngineMetadata.MANIFEST_FILE_NAME).writeText(legacyManifest.toJson())

        val migrated = VoiceModelInstaller.inspectWorkspaceRoot(workspaceRoot, legacyUserDir)
        assertTrue(migrated.isInstalled)
        assertEquals("Legacy Paraformer", migrated.displayName)
        assertEquals(VersionedModelStore.LEGACY_MIGRATED_VERSION, migrated.version)
        assertFalse("Legacy user dir should be migrated cleanly", legacyUserDir.exists())

        // Install a newer versioned model, then recreate a stale legacy user/ folder and verify
        // inspectWorkspaceRoot never shadows the active versioned install.
        val newerStage = VoiceModelWorkspaceManager.stageModelAndTokensStreams(
            modelStream = ByteArrayInputStream(fakeOnnxBytes(512)),
            tokensStream = ByteArrayInputStream(fakeTokensText(24).toByteArray()),
            stageDir = tempFolder.newFolder("stage_newer")
        ) as VoiceModelStagingResult.Success
        val newerCommit = VoiceModelWorkspaceManager.commitVersionedModel(
            workspaceRoot = workspaceRoot,
            staged = newerStage,
            modelId = "paraformer-zh",
            version = "2026-01"
        ) { _, _ ->
            VoiceModelValidationResult.Valid(
                legacyManifest.copy(displayName = "Newer Paraformer", modelSizeBytes = 512L)
            )
        }
        assertTrue(newerCommit is VoiceModelImportResult.Success)

        legacyUserDir.mkdirs()
        File(legacyUserDir, VoiceOfflineEngineMetadata.MODEL_FILE_NAME).writeBytes(fakeOnnxBytes(256))
        File(legacyUserDir, VoiceOfflineEngineMetadata.TOKENS_FILE_NAME).writeText(fakeTokensText(16))
        File(legacyUserDir, VoiceOfflineEngineMetadata.MANIFEST_FILE_NAME).writeText(legacyManifest.toJson())

        val activeAfterStaleUser = VoiceModelInstaller.inspectWorkspaceRoot(workspaceRoot, legacyUserDir)
        assertTrue(activeAfterStaleUser.isInstalled)
        assertEquals("paraformer-zh", activeAfterStaleUser.modelId)
        assertEquals("2026-01", activeAfterStaleUser.version)
        assertEquals("Newer Paraformer", activeAfterStaleUser.displayName)
    }

    @Test
    fun unknownAdapterIdFailsClosedInVoiceModelInstaller() {
        val workspaceRoot = tempFolder.newFolder("voice_unknown_adapter")
        val modelBytes = fakeOnnxBytes(256)
        val shaFile = File(tempFolder.root, "tmp_voice_hash.onnx").apply { writeBytes(modelBytes) }
        val sha256 = VersionedModelStore.sha256Hex(shaFile)
        val futureDir = VersionedModelStore.versionDir(workspaceRoot, "future-asr", "1.0.0").apply { mkdirs() }
        File(futureDir, VoiceOfflineEngineMetadata.MODEL_FILE_NAME).writeBytes(modelBytes)
        File(futureDir, VoiceOfflineEngineMetadata.TOKENS_FILE_NAME).writeText(fakeTokensText(16))
        val futureManifest = InstalledModelManifest(
            modelId = "future-asr",
            version = "1.0.0",
            capability = ModelCapability.VOICE_OFFLINE,
            adapterId = "voice_future_adapter_v99",
            displayName = "Future ASR",
            licenseId = "apache_2_0",
            sha256 = sha256,
            modelSizeBytes = modelBytes.size.toLong(),
            installedAtEpochMs = 2000L,
            voiceParams = VoiceAdapterParams(
                melBins = 80,
                lfrWindowSize = 7,
                lfrWindowShift = 6,
                vocabSize = 16,
                hasCmvn = true
            )
        )
        File(futureDir, VersionedModelStore.MANIFEST_FILE_NAME).writeText(
            InstalledModelManifestValidator.encodeJson(futureManifest)
        )
        File(workspaceRoot, VersionedModelStore.POINTER_FILE_NAME).writeText(
            """{"schemaVersion":1,"activeModelId":"future-asr","activeVersion":"1.0.0","updatedAtEpochMs":2000}"""
        )

        val info = VoiceModelInstaller.inspectWorkspaceRoot(workspaceRoot)
        assertFalse("Unknown adapter must fail closed", info.isInstalled)
        assertEquals("voice_future_adapter_v99", info.incompatibleAdapterId)
        assertNull(info.modelFile)
    }
}
