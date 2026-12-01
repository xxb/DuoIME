// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.handwriting

import dev.duoime.core.model.catalog.ModelCapability
import dev.duoime.core.model.catalog.VersionedActiveModel
import dev.duoime.core.model.catalog.VersionedModelStore
import dev.duoime.engine.handwriting.HandwritingEngineMetadata
import dev.duoime.engine.handwriting.HandwritingImportFailureReason
import dev.duoime.engine.handwriting.HandwritingImportResult
import dev.duoime.engine.handwriting.HandwritingModelInfo
import dev.duoime.engine.handwriting.HandwritingModelSource
import dev.duoime.engine.handwriting.HandwritingStagingResult
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class HandwritingSafAndCoordinatorTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private fun buildZip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun plausibleOnnxBytes(size: Int): ByteArray = ByteArray(size) { idx ->
        when (idx) {
            0 -> 0x08.toByte()
            1 -> 0x03.toByte()
            2 -> 0x12.toByte()
            3 -> 0x04.toByte()
            else -> 0x42.toByte()
        }
    }

    @Test
    fun safImporterAndS2tConverterPreserveSafetyAndSinglePassInvariants() {
        val mimeCopy = HandwritingSafImporter.importMimeTypes()
        mimeCopy[0] = "mutated/type"
        assertNotEquals("mutated/type", HandwritingSafImporter.IMPORT_MIME_TYPES[0])

        val validOnnx = plausibleOnnxBytes(128)
        val validDict = (1..16).joinToString("\n") { "字$it" }.toByteArray(Charsets.UTF_8)

        val zipRes = HandwritingSafImporter.stageDocumentStream(
            inputStream = ByteArrayInputStream(
                buildZip("nested/inference.onnx" to validOnnx, "nested/ppocrv5_dict.txt" to validDict)
            ),
            stageDir = File(tempFolder.root, "stage_zip"),
            fallbackDictFile = null
        )
        assertTrue(zipRes is HandwritingStagingResult.Success)

        val evilRes = HandwritingSafImporter.stageDocumentStream(
            inputStream = ByteArrayInputStream(
                buildZip("../escape.onnx" to validOnnx, "ppocrv5_dict.txt" to validDict)
            ),
            stageDir = File(tempFolder.root, "stage_evil"),
            fallbackDictFile = null
        )
        assertTrue(evilRes is HandwritingStagingResult.Failure)
        assertEquals(HandwritingImportFailureReason.UNSAFE_PATH, (evilRes as HandwritingStagingResult.Failure).reason)

        val pairedRes = HandwritingSafImporter.stagePickedDocuments(
            documents = listOf(
                HandwritingPickedDocument("model.onnx", validOnnx.size.toLong()) { ByteArrayInputStream(validOnnx) },
                HandwritingPickedDocument("dict.txt", validDict.size.toLong()) { ByteArrayInputStream(validDict) }
            ),
            stageDir = File(tempFolder.root, "stage_paired"),
            fallbackDictFile = null
        )
        assertTrue(pairedRes is HandwritingStagingResult.Success)

        // Single-pass OpenCC S2T invariant
        assertEquals("咸陽", HandwritingS2tConverter.toTraditional("咸阳"))
        assertEquals("干擾", HandwritingS2tConverter.transform("干扰"))
    }

    @Test
    fun lifecycleCoordinatorInstallsLocalVersionedModelsAndCancelsOwnedScopeOnClose() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = tempFolder.newFolder("hw_ws")
        val userDir = File(root, "user")
        val fallbackDict = File(root, "bundled_dict.txt").apply {
            writeText((1..24).joinToString("\n") { "字$it" }, Charsets.UTF_8)
        }
        val modelSrc = File(tempFolder.root, "src_model.onnx").apply {
            writeBytes(plausibleOnnxBytes(256))
        }
        val dictSrc = File(tempFolder.root, "src_dict.txt").apply {
            writeText((1..24).joinToString("\n") { "字$it" }, Charsets.UTF_8)
        }

        var reloadCalls = 0
        val host = object : HandwritingWorkspaceHost {
            override fun userModelDir(): File = userDir
            override fun resolveActiveModel(): HandwritingModelInfo {
                val active = VersionedModelStore.resolveActive(root, ModelCapability.HANDWRITING)
                if (active is VersionedActiveModel.Ready) {
                    val model = File(active.modelDir, HandwritingEngineMetadata.MODEL_FILE_NAME)
                    val dict = File(active.modelDir, HandwritingEngineMetadata.DICT_FILE_NAME)
                    if (model.isFile && dict.isFile) {
                        return HandwritingModelInfo(
                            source = HandwritingModelSource.USER_IMPORTED,
                            modelFile = model,
                            dictFile = dict,
                            modelSizeBytes = model.length(),
                            dictLineCount = 24,
                            hasBundledFallback = true
                        )
                    }
                }
                val model = File(userDir, HandwritingEngineMetadata.MODEL_FILE_NAME)
                val dict = File(userDir, HandwritingEngineMetadata.DICT_FILE_NAME)
                return if (model.isFile && dict.isFile) {
                    HandwritingModelInfo(
                        source = HandwritingModelSource.USER_IMPORTED,
                        modelFile = model,
                        dictFile = dict,
                        modelSizeBytes = model.length(),
                        dictLineCount = 24,
                        hasBundledFallback = true
                    )
                } else {
                    HandwritingModelInfo(
                        source = HandwritingModelSource.BUNDLED,
                        modelFile = null,
                        dictFile = fallbackDict,
                        hasBundledFallback = true
                    )
                }
            }
            override fun ensureFallbackDictionaryFile(): File = fallbackDict
            override fun validateModel(modelFile: File, dictFile: File): String? = null
            override fun notifyLiveRecognizerReload() {
                reloadCalls++
            }
        }

        val ownedScope = CoroutineScope(SupervisorJob() + dispatcher)
        val coordinator = HandwritingWorkspaceCoordinator(
            HandwritingWorkspaceCoordinatorConfig(
                appContext = null,
                coordinatorScope = ownedScope,
                ownsScope = true,
                customHost = host
            )
        )

        val localRes = coordinator.installLocalFiles(modelSrc, dictSrc)
        assertTrue(localRes is HandwritingImportResult.Success)
        assertEquals(1, reloadCalls)
        assertTrue(coordinator.uiState.value.hasCustomModel)

        val downloadedRes = coordinator.installDownloadedFiles(
            modelFile = modelSrc,
            dictFile = dictSrc,
            metadata = HandwritingVersionMetadata(
                modelId = "ppocrv5-mobile",
                version = "5.0.0",
                displayName = "PP-OCRv5 Mobile",
                licenseId = "Apache-2.0"
            )
        )
        assertTrue(downloadedRes is HandwritingImportResult.Success)
        assertEquals(2, reloadCalls)

        assertTrue(ownedScope.isActive)
        coordinator.close()
        assertFalse(ownedScope.isActive)
    }
}
