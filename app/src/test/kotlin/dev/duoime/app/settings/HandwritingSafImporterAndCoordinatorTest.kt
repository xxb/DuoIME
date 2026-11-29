// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.settings

import dev.duoime.engine.handwriting.HandwritingEngineMetadata
import dev.duoime.engine.handwriting.HandwritingImportFailureReason
import dev.duoime.engine.handwriting.HandwritingImportResult
import dev.duoime.engine.handwriting.HandwritingModelInfo
import dev.duoime.engine.handwriting.HandwritingModelSource
import dev.duoime.engine.handwriting.HandwritingStagingResult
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
                    val userModel = File(userDir, HandwritingEngineMetadata.MODEL_FILE_NAME)
                    val userDict = File(userDir, HandwritingEngineMetadata.DICT_FILE_NAME)
                    return if (userModel.isFile && userDict.isFile) {
                        HandwritingModelInfo(
                            source = HandwritingModelSource.USER_IMPORTED,
                            modelFile = userModel,
                            dictFile = userDict,
                            modelSizeBytes = userModel.length(),
                            dictLineCount = userDict.readLines().count { it.isNotEmpty() }
                        )
                    } else {
                        HandwritingModelInfo(
                            source = HandwritingModelSource.BUNDLED,
                            modelFile = bundledModel,
                            dictFile = bundledDict,
                            modelSizeBytes = bundledModel.length(),
                            dictLineCount = 15
                        )
                    }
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
