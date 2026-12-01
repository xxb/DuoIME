// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.settings

import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.catalog.ModelCapability
import dev.duoime.core.model.catalog.VersionedActiveModel
import dev.duoime.core.model.catalog.VersionedModelStore
import dev.duoime.engine.handwriting.CtcPrefixBeamDecoder
import dev.duoime.engine.handwriting.HandwritingEngineMetadata
import dev.duoime.engine.handwriting.HandwritingImportFailureReason
import dev.duoime.engine.handwriting.HandwritingImportResult
import dev.duoime.engine.handwriting.HandwritingModelInfo
import dev.duoime.engine.handwriting.HandwritingModelSource
import dev.duoime.engine.handwriting.HandwritingStagingResult
import dev.duoime.engine.handwriting.HandwritingWorkspaceManager
import dev.duoime.engine.handwriting.PpOcrV5Dictionary
import dev.duoime.runtime.handwriting.HandwritingPickedDocument
import dev.duoime.runtime.handwriting.HandwritingS2tConverter
import dev.duoime.runtime.handwriting.HandwritingSafImporter
import dev.duoime.runtime.handwriting.HandwritingWorkspaceCoordinatorEngine
import dev.duoime.runtime.handwriting.HandwritingWorkspaceFeedback
import dev.duoime.runtime.handwriting.HandwritingWorkspaceHost
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HandwritingSafImporterAndCoordinatorTest {

    @Test
    fun safImporterAcceptsValidZipAndStandaloneOnnxAndRejectsTraversal() {
        val tmp = Files.createTempDirectory("duoime_hw_saf_test").toFile()
        try {
            val validOnnx = plausibleOnnxBytes(128)
            val validDict = (1..16).joinToString("\n") { "字$it" }.toByteArray(Charsets.UTF_8)

            // 1) Valid .zip with nested wrapper folder
            val zipBytes = buildZip(
                "ppocrv5/inference.onnx" to validOnnx,
                "ppocrv5/ppocrv5_dict.txt" to validDict
            )
            val stagedZip = HandwritingSafImporter.stageDocumentStream(
                inputStream = ByteArrayInputStream(zipBytes),
                stageDir = File(tmp, "stage_zip"),
                fallbackDictFile = null
            )
            assertTrue(
                "Expected valid zip staging success, got $stagedZip",
                stagedZip is HandwritingStagingResult.Success
            )
            val zipOk = stagedZip as HandwritingStagingResult.Success
            assertEquals(128L, zipOk.modelSizeBytes)
            assertEquals(16, zipOk.dictLineCount)

            // 2) Path traversal inside .zip is rejected
            val evilZip = buildZip(
                "../evil/inference.onnx" to validOnnx,
                "ppocrv5_dict.txt" to validDict
            )
            val stagedEvil = HandwritingSafImporter.stageDocumentStream(
                inputStream = ByteArrayInputStream(evilZip),
                stageDir = File(tmp, "stage_evil"),
                fallbackDictFile = null
            )
            assertTrue(stagedEvil is HandwritingStagingResult.Failure)
            assertEquals(
                HandwritingImportFailureReason.UNSAFE_PATH,
                (stagedEvil as HandwritingStagingResult.Failure).reason
            )

            // 3) Standalone .onnx paired with fallback dictionary succeeds
            val fallbackDict = File(tmp, "bundled_dict.txt").apply { writeBytes(validDict) }
            val stagedOnnx = HandwritingSafImporter.stageDocumentStream(
                inputStream = ByteArrayInputStream(validOnnx),
                stageDir = File(tmp, "stage_onnx"),
                fallbackDictFile = fallbackDict
            )
            assertTrue(stagedOnnx is HandwritingStagingResult.Success)
            assertEquals(128L, (stagedOnnx as HandwritingStagingResult.Success).modelSizeBytes)

            // 4) Zero-weights build: standalone .onnx without fallback dictionary fails with MISSING_DICTIONARY
            val missingDictOnnx = HandwritingSafImporter.stageDocumentStream(
                inputStream = ByteArrayInputStream(validOnnx),
                stageDir = File(tmp, "stage_no_dict"),
                fallbackDictFile = null
            )
            assertTrue(missingDictOnnx is HandwritingStagingResult.Failure)
            assertEquals(
                HandwritingImportFailureReason.MISSING_DICTIONARY,
                (missingDictOnnx as HandwritingStagingResult.Failure).reason
            )

            // 5) Paired multi-document .onnx + .txt selection succeeds without fallback dictionary
            val paired = HandwritingSafImporter.stagePickedDocuments(
                documents = listOf(
                    HandwritingPickedDocument(
                        "ppocrv5.onnx",
                        validOnnx.size.toLong()
                    ) { ByteArrayInputStream(validOnnx) },
                    HandwritingPickedDocument(
                        "ppocrv5_dict.txt",
                        validDict.size.toLong()
                    ) { ByteArrayInputStream(validDict) }
                ),
                stageDir = File(tmp, "stage_paired"),
                fallbackDictFile = null
            )
            assertTrue(
                "Expected paired .onnx + .txt staging success, got $paired",
                paired is HandwritingStagingResult.Success
            )
            assertEquals(16, (paired as HandwritingStagingResult.Success).dictLineCount)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun coordinatorEngineHandlesImportReloadValidationRollbackAndReset() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tmp = Files.createTempDirectory("duoime_hw_coord_test").toFile()
        try {
            val userDir = File(tmp, "hw/user")
            val bundledDir = File(tmp, "hw/bundled").apply { mkdirs() }
            val bundledModel = File(bundledDir, HandwritingEngineMetadata.MODEL_FILE_NAME).apply {
                writeBytes(plausibleOnnxBytes(100))
            }
            val bundledDict = File(bundledDir, HandwritingEngineMetadata.DICT_FILE_NAME).apply {
                writeText((1..15).joinToString("\n") { "字$it" })
            }

            var reloadCount = 0
            var failNextValidation = false
            val host = object : HandwritingWorkspaceHost {
                override fun userModelDir(): File = userDir

                override fun resolveActiveModel(): HandwritingModelInfo {
                    val active = VersionedModelStore.resolveActive(userDir.parentFile!!, ModelCapability.HANDWRITING)
                    if (active is VersionedActiveModel.Ready) {
                        val modelFile = File(active.modelDir, HandwritingEngineMetadata.MODEL_FILE_NAME)
                        val dictFile = File(active.modelDir, HandwritingEngineMetadata.DICT_FILE_NAME)
                        if (modelFile.isFile && dictFile.isFile) {
                            return HandwritingModelInfo(
                                source = HandwritingModelSource.USER_IMPORTED,
                                modelFile = modelFile,
                                dictFile = dictFile,
                                modelSizeBytes = modelFile.length(),
                                dictLineCount = active.manifest.handwritingParams?.dictLineCount ?: 0,
                                modelId = active.modelId,
                                version = active.version,
                                adapterId = active.manifest.adapterId,
                                canRollback = active.hasPrevious,
                                hasBundledFallback = true
                            )
                        }
                    }
                    return HandwritingModelInfo(
                        source = HandwritingModelSource.BUNDLED,
                        modelFile = bundledModel,
                        dictFile = bundledDict,
                        modelSizeBytes = bundledModel.length(),
                        dictLineCount = 15,
                        hasBundledFallback = true
                    )
                }

                override fun ensureFallbackDictionaryFile(): File = bundledDict

                override fun validateModel(modelFile: File, dictFile: File): String? =
                    if (failNextValidation) "Bad tensor shape" else null

                override fun notifyLiveRecognizerReload() {
                    reloadCount++
                }
            }

            val engine = HandwritingWorkspaceCoordinatorEngine(ioDispatcher = dispatcher)
            engine.refreshStatus(host)
            assertEquals(HandwritingModelSource.BUNDLED, engine.uiState.value.modelSource)
            assertFalse(engine.uiState.value.hasCustomModel)

            // Import valid custom .onnx -> succeeds & triggers live reload
            val customOnnx = plausibleOnnxBytes(200)
            val ok = engine.importStaged(host) { stageDir, fallbackDict ->
                HandwritingSafImporter.stageDocumentStream(ByteArrayInputStream(customOnnx), stageDir, fallbackDict)
            }
            assertTrue(ok is HandwritingImportResult.Success)
            assertEquals(1, reloadCount)
            assertEquals(HandwritingModelSource.USER_IMPORTED, engine.uiState.value.modelSource)
            assertEquals(200L, engine.uiState.value.modelSizeBytes)

            // Failing validation rolls back cleanly without clobbering prior custom model
            failNextValidation = true
            val failed = engine.importStaged(host) { stageDir, fallbackDict ->
                HandwritingSafImporter.stageDocumentStream(
                    ByteArrayInputStream(plausibleOnnxBytes(300)),
                    stageDir,
                    fallbackDict
                )
            }
            assertTrue(failed is HandwritingImportResult.Failure)
            assertTrue((failed as HandwritingImportResult.Failure).rolledBack)
            assertEquals(200L, engine.uiState.value.modelSizeBytes)
            assertEquals(1, reloadCount)

            // Reset restores bundled model & triggers live reload
            assertTrue(engine.resetToBundled(host))
            assertEquals(2, reloadCount)
            assertEquals(HandwritingModelSource.BUNDLED, engine.uiState.value.modelSource)
            assertTrue(engine.uiState.value.feedback is HandwritingWorkspaceFeedback.ResetComplete)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun runtimeBridgeSinglePassS2tPreservesNonIdempotentOpenCcPhrases() {
        // Non-idempotent OpenCC s2t phrases: single pass maps cleanly while a second pass would corrupt them.
        val xianyangOnce = HandwritingS2tConverter.transform("咸阳")
        val ganraoOnce = HandwritingS2tConverter.transform("干扰")
        assertEquals("咸陽", xianyangOnce)
        assertEquals("干擾", ganraoOnce)
        assertEquals("鹹陽", HandwritingS2tConverter.transform(xianyangOnce))
        assertEquals("幹擾", HandwritingS2tConverter.transform(ganraoOnce))

        // Verify CtcPrefixBeamDecoder using HandwritingS2tConverter.transform keeps single-pass output intact
        val dict = PpOcrV5Dictionary.fromLines(sequenceOf("\u3000", "咸", "阳", "干", "扰"))
        val numClasses = dict.numClasses
        val xianyangProbs = FloatArray(2 * numClasses).apply {
            this[0 * numClasses + 2] = 0.92f // 咸
            this[0 * numClasses + 0] = 0.08f
            this[1 * numClasses + 3] = 0.92f // 阳
            this[1 * numClasses + 0] = 0.08f
        }
        val xianyangDecoded = CtcPrefixBeamDecoder.decode(
            postSoftmaxProbs = xianyangProbs,
            timeSteps = 2,
            numClasses = numClasses,
            dictionary = dict,
            variant = ChineseVariant.TRADITIONAL,
            s2tTransform = HandwritingS2tConverter.transform
        )
        assertEquals("咸陽", xianyangDecoded.first().text)

        val ganraoProbs = FloatArray(2 * numClasses).apply {
            this[0 * numClasses + 4] = 0.92f // 干
            this[0 * numClasses + 0] = 0.08f
            this[1 * numClasses + 5] = 0.92f // 扰
            this[1 * numClasses + 0] = 0.08f
        }
        val ganraoDecoded = CtcPrefixBeamDecoder.decode(
            postSoftmaxProbs = ganraoProbs,
            timeSteps = 2,
            numClasses = numClasses,
            dictionary = dict,
            variant = ChineseVariant.TRADITIONAL,
            s2tTransform = HandwritingS2tConverter.transform
        )
        assertEquals("干擾", ganraoDecoded.first().text)
    }

    @Test
    fun safImporterBoundsSkippedMacOsxZipBombExcessEntriesAndTraversalDirs() {
        val tmp = Files.createTempDirectory("duoime_hw_saf_bomb_test").toFile()
        try {
            val validOnnx = plausibleOnnxBytes(128)
            val validDict = (1..16).joinToString("\n") { "字$it" }.toByteArray(Charsets.UTF_8)

            // 1) 1 MiB compressed-zero __MACOSX entry is bounded by 256 KiB total import cap
            val bombZip = buildZip(
                "__MACOSX/._bomb.bin" to ByteArray(1024 * 1024),
                "ppocrv5/inference.onnx" to validOnnx,
                "ppocrv5/ppocrv5_dict.txt" to validDict
            )
            val bombResult = HandwritingSafImporter.stageZipStream(
                inputStream = ByteArrayInputStream(bombZip),
                stageDir = File(tmp, "stage_bomb"),
                fallbackDictFile = null,
                maxTotalImportBytes = 256L * 1024L
            )
            assertTrue(
                "Expected failure on skipped zip bomb, got $bombResult",
                bombResult is HandwritingStagingResult.Failure
            )
            assertEquals(
                HandwritingImportFailureReason.TOTAL_SIZE_TOO_LARGE,
                (bombResult as HandwritingStagingResult.Failure).reason
            )

            // 2) > MAX_IMPORT_FILES skipped entries (including directories) fail with TOO_MANY_FILES
            val manySkippedEntries = (1..(HandwritingWorkspaceManager.MAX_IMPORT_FILES + 2)).map { idx ->
                if (idx % 2 == 0) {
                    "__MACOSX/dir_$idx/" to ByteArray(0)
                } else {
                    "__MACOSX/._junk_$idx" to ByteArray(8)
                }
            }.toTypedArray()
            val tooManyZip = buildZip(*manySkippedEntries)
            val tooManyResult = HandwritingSafImporter.stageZipStream(
                inputStream = ByteArrayInputStream(tooManyZip),
                stageDir = File(tmp, "stage_many"),
                fallbackDictFile = null
            )
            assertTrue(tooManyResult is HandwritingStagingResult.Failure)
            assertEquals(
                HandwritingImportFailureReason.TOO_MANY_FILES,
                (tooManyResult as HandwritingStagingResult.Failure).reason
            )

            // 3) Traversal directory entry is rejected as UNSAFE_PATH
            val traversalDirZip = buildZip(
                "../evil/" to ByteArray(0),
                "inference.onnx" to validOnnx,
                "ppocrv5_dict.txt" to validDict
            )
            val traversalDirResult = HandwritingSafImporter.stageZipStream(
                inputStream = ByteArrayInputStream(traversalDirZip),
                stageDir = File(tmp, "stage_traversal_dir"),
                fallbackDictFile = null
            )
            assertTrue(traversalDirResult is HandwritingStagingResult.Failure)
            assertEquals(
                HandwritingImportFailureReason.UNSAFE_PATH,
                (traversalDirResult as HandwritingStagingResult.Failure).reason
            )
        } finally {
            tmp.deleteRecursively()
        }
    }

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
}
