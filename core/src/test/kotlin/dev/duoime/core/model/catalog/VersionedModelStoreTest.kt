// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.model.catalog

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VersionedModelStoreTest {

    private fun manifestFor(
        id: String,
        ver: String,
        adapterId: String = ModelCatalog.ADAPTER_HANDWRITING_PPOCRV5,
        capability: ModelCapability = ModelCapability.HANDWRITING,
        size: Long = 100L
    ): InstalledModelManifest = InstalledModelManifest(
        modelId = id,
        version = ver,
        capability = capability,
        adapterId = adapterId,
        displayName = "$id-$ver",
        licenseId = ModelCatalog.LICENSE_APACHE_2_0,
        sha256 = "a".repeat(64),
        modelSizeBytes = size,
        installedAtEpochMs = 1_764_500_000_000L,
        handwritingParams = if (capability == ModelCapability.HANDWRITING) {
            HandwritingAdapterParams(48, 0, postSoftmax = true, dictLineCount = 20)
        } else {
            null
        },
        voiceParams = if (capability == ModelCapability.VOICE_OFFLINE) {
            VoiceAdapterParams(80, 7, 6, vocabSize = 20, hasCmvn = true)
        } else {
            null
        }
    )

    @Test
    fun installPrunesOlderVersionsRetainingActivePlusOneAndSupportsRollback() {
        val root = Files.createTempDirectory("duoime_ver_store").toFile()
        try {
            val hwRoot = File(root, "handwriting")
            listOf("v1", "v2", "v3").forEach { ver ->
                val staged = File(root, "stage_$ver").apply {
                    mkdirs()
                    File(this, "inference.onnx").writeText("model-$ver")
                }
                val res = VersionedModelStore.installVersioned(
                    capabilityRoot = hwRoot,
                    stagedDir = staged,
                    manifest = manifestFor("ppocrv5-mobile-rec", ver, size = 100L + ver[1].digitToInt())
                )
                assertTrue(res is VersionedInstallOutcome.Success)
            }

            // Active = v3, Previous = v2, v1 pruned!
            assertFalse(VersionedModelStore.versionDir(hwRoot, "ppocrv5-mobile-rec", "v1").exists())
            assertTrue(VersionedModelStore.versionDir(hwRoot, "ppocrv5-mobile-rec", "v2").isDirectory)
            assertTrue(VersionedModelStore.versionDir(hwRoot, "ppocrv5-mobile-rec", "v3").isDirectory)

            val active = VersionedModelStore.resolveActive(hwRoot, ModelCapability.HANDWRITING)
            assertTrue(active is VersionedActiveModel.Ready)
            active as VersionedActiveModel.Ready
            assertEquals("v3", active.version)
            assertTrue(active.hasPrevious)
            assertEquals("model-v3", File(active.modelDir, "inference.onnx").readText())

            // Rollback switches cleanly back to v2 and prunes v3
            val rolled = VersionedModelStore.rollbackToPrevious(hwRoot, ModelCapability.HANDWRITING)
            assertTrue(rolled is VersionedActiveModel.Ready)
            rolled as VersionedActiveModel.Ready
            assertEquals("v2", rolled.version)
            assertFalse(rolled.hasPrevious)
            assertFalse(VersionedModelStore.versionDir(hwRoot, "ppocrv5-mobile-rec", "v3").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun legacyUserDirMigratesOnceAndNeverShadowsNewerVersionedInstall() {
        val root = Files.createTempDirectory("duoime_ver_legacy").toFile()
        try {
            val voiceRoot = File(root, "voice")
            val legacyDir = File(voiceRoot, "user").apply {
                mkdirs()
                File(this, "model.onnx").writeText("legacy-model")
                File(this, "tokens.txt").writeText("<blank> 0\na 1\n")
            }

            val migrated = VersionedModelStore.migrateLegacyUserDir(
                capabilityRoot = voiceRoot,
                legacyUserDir = legacyDir,
                expectedCapability = ModelCapability.VOICE_OFFLINE
            ) { dir ->
                manifestFor(
                    id = "legacy-voice",
                    ver = VersionedModelStore.LEGACY_MIGRATED_VERSION,
                    adapterId = ModelCatalog.ADAPTER_VOICE_SENSEVOICE_CTC,
                    capability = ModelCapability.VOICE_OFFLINE,
                    size = File(dir, "model.onnx").length()
                )
            }
            assertTrue(migrated)
            assertFalse(legacyDir.exists())
            val resolved = VersionedModelStore.resolveActive(voiceRoot, ModelCapability.VOICE_OFFLINE)
            assertTrue(resolved is VersionedActiveModel.Ready)
            assertEquals("legacy-voice", (resolved as VersionedActiveModel.Ready).modelId)

            // Install newer catalog version
            val newerStage = File(root, "stage_new").apply {
                mkdirs()
                File(this, "model.onnx").writeText("new-model")
            }
            assertTrue(
                VersionedModelStore.installVersioned(
                    voiceRoot,
                    newerStage,
                    manifestFor(
                        id = "paraformer-zh",
                        ver = "2023-09-14-int8",
                        adapterId = ModelCatalog.ADAPTER_VOICE_PARAFORMER,
                        capability = ModelCapability.VOICE_OFFLINE,
                        size = 200L
                    )
                ) is VersionedInstallOutcome.Success
            )

            // Even if a stale user/ directory reappears, active.json wins and cleans stale dir
            legacyDir.mkdirs()
            File(legacyDir, "model.onnx").writeText("stale-shadow")
            val secondMigrate = VersionedModelStore.migrateLegacyUserDir(
                capabilityRoot = voiceRoot,
                legacyUserDir = legacyDir,
                expectedCapability = ModelCapability.VOICE_OFFLINE
            ) { error("Must not rebuild manifest when active.json exists") }
            assertFalse(secondMigrate)
            assertFalse(legacyDir.exists())
            val activeNow = VersionedModelStore.resolveActive(voiceRoot, ModelCapability.VOICE_OFFLINE)
            assertEquals("paraformer-zh", (activeNow as VersionedActiveModel.Ready).modelId)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun unknownAdapterIdInPersistedManifestFailsClosedAsIncompatible() {
        val root = Files.createTempDirectory("duoime_ver_incompat").toFile()
        try {
            val hwRoot = File(root, "hw")
            val verDir = VersionedModelStore.versionDir(hwRoot, "future-ocr", "1.0.0").apply { mkdirs() }
            val futureManifest = manifestFor("future-ocr", "1.0.0", adapterId = "future-vit-v9")
            File(verDir, VersionedModelStore.MANIFEST_FILE_NAME).writeText(
                InstalledModelManifestValidator.encodeJson(futureManifest)
            )
            val ptr = ActiveModelPointer(
                activeModelId = "future-ocr",
                activeVersion = "1.0.0",
                updatedAtEpochMs = 1L
            )
            val ptrJson = kotlinx.serialization.json.Json.encodeToString(ActiveModelPointer.serializer(), ptr)
            File(hwRoot, VersionedModelStore.POINTER_FILE_NAME).writeText(ptrJson)

            val active = VersionedModelStore.resolveActive(hwRoot, ModelCapability.HANDWRITING)
            assertTrue(active is VersionedActiveModel.Incompatible)
            assertEquals("future-vit-v9", (active as VersionedActiveModel.Incompatible).adapterId)
        } finally {
            root.deleteRecursively()
        }
    }
}
