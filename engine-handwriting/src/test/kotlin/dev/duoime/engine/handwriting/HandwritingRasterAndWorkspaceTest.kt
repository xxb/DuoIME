// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.handwriting

import ai.onnxruntime.OnnxJavaType
import dev.duoime.core.sketch.SketchMode
import dev.duoime.core.sketch.SketchPoint
import dev.duoime.core.sketch.SketchStroke
import dev.duoime.core.sketch.SketchTool
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HandwritingRasterAndWorkspaceTest {

    @Test
    fun thinFlatSingleGlyphsAreProtectedFromAspectDistortionAndPaddedWith18PercentMargin() {
        // Horizontal single stroke "一": wide x, flat y
        val horizontalStroke = SketchStroke(
            id = 1L,
            tool = SketchTool.PEN,
            points = listOf(SketchPoint(0.25f, 0.50f), SketchPoint(0.55f, 0.505f)),
            originMode = SketchMode.HANDWRITING
        )
        val horizPlan = HandwritingRasterMath.computePlan(listOf(horizontalStroke), aspectRatio = 1.6f)
        assertNotNull(horizPlan)
        horizPlan!!
        assertEquals(48, horizPlan.targetHeight)
        assertTrue("Flat '一' cropHeight must expand to avoid vertical stretch", horizPlan.cropHeight >= 0.40f)
        assertTrue("Flat '一' tensor width must be aligned to 32 and >= 64", horizPlan.tensorWidth % 32 == 0)
        assertTrue(horizPlan.tensorWidth >= 64)

        // Vertical single stroke "丨": narrow x, tall y
        val verticalStroke = SketchStroke(
            id = 2L,
            tool = SketchTool.PEN,
            points = listOf(SketchPoint(0.50f, 0.20f), SketchPoint(0.505f, 0.70f)),
            originMode = SketchMode.HANDWRITING
        )
        val vertPlan = HandwritingRasterMath.computePlan(listOf(verticalStroke), aspectRatio = 1.6f)
        assertNotNull(vertPlan)
        vertPlan!!
        assertTrue("Narrow '丨' cropWidth must expand to avoid horizontal stretch", vertPlan.cropWidth >= 0.40f)
        assertTrue(
            "Vertical stroke rendered width should stay proportional (not squished)",
            vertPlan.scaledWidth in 30..64
        )
        assertEquals(64, vertPlan.tensorWidth)

        // Single-point dot
        val dotStroke = SketchStroke(
            id = 3L,
            tool = SketchTool.PEN,
            points = listOf(SketchPoint(0.5f, 0.5f)),
            originMode = SketchMode.HANDWRITING
        )
        val dotPlan = HandwritingRasterMath.computePlan(listOf(dotStroke), aspectRatio = 1.6f)
        assertNotNull(dotPlan)
        assertEquals(64, dotPlan!!.tensorWidth)
    }

    @Test
    fun wideMultiCharLinePreservesAspectRatioAndClampsDynamicWidthTo960() {
        val strokes = (0 until 6).map { idx ->
            val x0 = 0.05f + idx * 0.14f
            SketchStroke(
                id = idx.toLong() + 1L,
                tool = SketchTool.PEN,
                points = listOf(SketchPoint(x0, 0.35f), SketchPoint(x0 + 0.10f, 0.65f)),
                originMode = SketchMode.HANDWRITING
            )
        }
        val plan = HandwritingRasterMath.computePlan(strokes, aspectRatio = 2.4f)!!
        assertTrue("Multi-char line should widen dynamically beyond 64", plan.tensorWidth > 128)
        assertEquals(0, plan.tensorWidth % 32)
        assertTrue(plan.tensorWidth <= HandwritingEngineMetadata.MAX_INPUT_WIDTH)
        assertEquals(960, HandwritingRasterMath.alignTensorWidth(1500))
        assertEquals(64, HandwritingRasterMath.alignTensorWidth(20))
    }

    @Test
    fun buildNormalizedNchwTensorUsesMinusOneBlackPlusOneWhiteAndZeroRightPadding() {
        val scaledW = 48
        val tensorW = 64
        val height = 48
        val pixels = IntArray(scaledW * height) { 0xFFFFFFFF.toInt() }
        // Paint top-left pixel pure black (#000000) and (x=1, y=0) mid-gray (128)
        pixels[0] = 0xFF000000.toInt()
        pixels[1] = 0xFF808080.toInt()

        val tensor = HandwritingRasterMath.buildNormalizedNchwTensor(
            argbPixels = pixels,
            scaledWidth = scaledW,
            tensorWidth = tensorW,
            targetHeight = height
        )

        assertEquals(3 * height * tensorW, tensor.data.size)
        val planeSize = height * tensorW
        for (c in 0 until 3) {
            val base = c * planeSize
            assertEquals("Black ink must normalize to -1.0f", -1.0f, tensor.data[base + 0], 1e-4f)
            assertEquals("White bg must normalize to +1.0f", 1.0f, tensor.data[base + 2], 1e-4f)
            assertEquals("Mid-gray must normalize near 0.0f", 0.0039f, tensor.data[base + 1], 0.01f)
            // Every right-padding column [scaledW until tensorW] MUST be strictly 0.0f
            for (x in scaledW until tensorW) {
                assertEquals(
                    "Right-pad column x=$x channel=$c must be 0.0f",
                    0.0f,
                    tensor.data[base + x],
                    0f
                )
            }
        }
    }

    @Test
    fun workspaceInstallerExtractsBundledModelPrefersUserModelAndResetsCleanly() {
        val tmpRoot = Files.createTempDirectory("duoime_hw_ws_test").toFile()
        try {
            val bundledRoot = File(tmpRoot, "no_backup/bundled")
            val userDir = File(tmpRoot, "files/user")
            val fakeOnnx = createPlausibleOnnxBytes(128)
            val fakeDict = (1..20).joinToString("\n") { "字$it" }.toByteArray(Charsets.UTF_8)
            val fakeManifest = """{"tag":"ppocrv5-test"}""".toByteArray(Charsets.UTF_8)

            val assets = FakeAssetSource(
                mapOf(
                    HandwritingEngineMetadata.MODEL_FILE_NAME to fakeOnnx,
                    HandwritingEngineMetadata.DICT_FILE_NAME to fakeDict,
                    HandwritingEngineMetadata.MANIFEST_FILE_NAME to fakeManifest
                )
            )

            // 1) First resolution extracts bundled assets into bundled/<hash>/
            val bundled = HandwritingWorkspaceInstaller.resolveActiveModelInternal(assets, bundledRoot, userDir)
            assertEquals(HandwritingModelSource.BUNDLED, bundled.source)
            assertTrue(bundled.isInstalled)
            assertEquals(20, bundled.dictLineCount)
            assertTrue(bundled.modelFile!!.parentFile!!.parentFile == bundledRoot)

            // 2) Staged custom user import takes priority over bundled
            val stageDir = File(tmpRoot, "stage_valid")
            val customOnnx = createPlausibleOnnxBytes(256)
            val customDict = (1..30).joinToString("\n") { "詞$it" }.toByteArray(Charsets.UTF_8)
            val staged = HandwritingWorkspaceManager.stageArchiveEntries(
                entries = sequenceOf(
                    HandwritingImportEntry("bundle/inference.onnx", customOnnx.size.toLong()) {
                        ByteArrayInputStream(customOnnx)
                    },
                    HandwritingImportEntry("bundle/ppocrv5_dict.txt", customDict.size.toLong()) {
                        ByteArrayInputStream(customDict)
                    }
                ),
                stageDir = stageDir
            )
            assertTrue("Expected staging success, got $staged", staged is HandwritingStagingResult.Success)
            val commitOk = HandwritingWorkspaceManager.commitStagedModel(
                userDir,
                staged as HandwritingStagingResult.Success
            )
            assertTrue(commitOk is HandwritingImportResult.Success)

            val activeUser = HandwritingWorkspaceInstaller.resolveActiveModelInternal(assets, bundledRoot, userDir)
            assertEquals(HandwritingModelSource.USER_IMPORTED, activeUser.source)
            assertEquals(256L, activeUser.modelSizeBytes)
            assertEquals(30, activeUser.dictLineCount)

            // 3) Failed validation rolls back automatically to previous custom model
            val badStageDir = File(tmpRoot, "stage_bad_val")
            val badOnnx = createPlausibleOnnxBytes(192)
            val badStaged = HandwritingWorkspaceManager.stageSingleOnnxStream(
                inputStream = ByteArrayInputStream(badOnnx),
                stageDir = badStageDir,
                fallbackDictFile = bundled.dictFile
            ) as HandwritingStagingResult.Success
            val commitFail = HandwritingWorkspaceManager.commitStagedModel(userDir, badStaged) { _, _ ->
                "Simulated ORT load rejection"
            }
            assertTrue(commitFail is HandwritingImportResult.Failure)
            assertTrue((commitFail as HandwritingImportResult.Failure).rolledBack)
            val afterRollback = HandwritingWorkspaceInstaller.resolveActiveModelInternal(assets, bundledRoot, userDir)
            assertEquals(HandwritingModelSource.USER_IMPORTED, afterRollback.source)
            assertEquals(256L, afterRollback.modelSizeBytes)

            // 4) Reset removes user model and falls back cleanly to bundled
            assertTrue(HandwritingWorkspaceManager.resetUserModel(userDir))
            val afterReset = HandwritingWorkspaceInstaller.resolveActiveModelInternal(assets, bundledRoot, userDir)
            assertEquals(HandwritingModelSource.BUNDLED, afterReset.source)
            assertEquals(128L, afterReset.modelSizeBytes)
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun workspaceStagingRejectsTraversalForbiddenFilesAndInvalidOnnx() {
        val tmpRoot = Files.createTempDirectory("duoime_hw_sec_test").toFile()
        try {
            val traversal = HandwritingWorkspaceManager.stageArchiveEntries(
                entries = sequenceOf(
                    HandwritingImportEntry(
                        "../escape.onnx",
                        100L
                    ) { ByteArrayInputStream(createPlausibleOnnxBytes(100)) }
                ),
                stageDir = File(tmpRoot, "s1")
            )
            assertEquals(
                HandwritingImportFailureReason.UNSAFE_PATH,
                (traversal as HandwritingStagingResult.Failure).reason
            )

            val forbidden = HandwritingWorkspaceManager.stageArchiveEntries(
                entries = sequenceOf(
                    HandwritingImportEntry("libevil.so", 16L) { ByteArrayInputStream(ByteArray(16)) }
                ),
                stageDir = File(tmpRoot, "s2")
            )
            assertEquals(
                HandwritingImportFailureReason.FORBIDDEN_FILE_TYPE,
                (forbidden as HandwritingStagingResult.Failure).reason
            )

            val fakeDictFile = File(tmpRoot, "dict.txt").apply {
                writeText((1..15).joinToString("\n") { "字$it" })
            }
            val htmlNotOnnx = HandwritingWorkspaceManager.stageSingleOnnxStream(
                inputStream = ByteArrayInputStream("<!DOCTYPE html><html>error</html>".repeat(4).toByteArray()),
                stageDir = File(tmpRoot, "s3"),
                fallbackDictFile = fakeDictFile
            )
            assertEquals(
                HandwritingImportFailureReason.INVALID_MODEL,
                (htmlNotOnnx as HandwritingStagingResult.Failure).reason
            )
            assertFalse(HandwritingWorkspaceManager.isPlausibleOnnxFile(File(tmpRoot, "nonexistent.onnx")))
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun onnxTensorContractValidationAcceptsPpOcrV5AndRejectsSchemaMismatches() {
        val ppOcrClasses = HandwritingEngineMetadata.EXPECTED_DICT_LINES + 2 // 18,385

        // Valid PP-OCRv5 dynamic batch/width & fixed height/channels/classes
        assertNull(
            OnnxHandwritingRecognizer.validateTensorContract(
                inputType = OnnxJavaType.FLOAT,
                inputShape = longArrayOf(-1L, 3L, 48L, -1L),
                outputType = OnnxJavaType.FLOAT,
                outputShape = longArrayOf(-1L, -1L, ppOcrClasses.toLong()),
                expectedNumClasses = ppOcrClasses
            )
        )
        // Valid static batch=1 + dynamic output class dim (deferred to smoke probe)
        assertNull(
            OnnxHandwritingRecognizer.validateTensorContract(
                inputType = OnnxJavaType.FLOAT,
                inputShape = longArrayOf(1L, 3L, 48L, -1L),
                outputType = OnnxJavaType.FLOAT,
                outputShape = longArrayOf(1L, -1L, -1L),
                expectedNumClasses = ppOcrClasses
            )
        )
        assertNull(
            OnnxHandwritingRecognizer.validateSmokeProbeOutput(
                outputType = OnnxJavaType.FLOAT,
                outputShape = longArrayOf(1L, 12L, ppOcrClasses.toLong()),
                expectedNumClasses = ppOcrClasses
            )
        )

        // Invalid input dtype / rank / channels / height / static width
        assertNotNull(
            OnnxHandwritingRecognizer.validateTensorContract(
                inputType = OnnxJavaType.INT64,
                inputShape = longArrayOf(-1L, 3L, 48L, -1L),
                outputType = OnnxJavaType.FLOAT,
                outputShape = longArrayOf(-1L, -1L, ppOcrClasses.toLong()),
                expectedNumClasses = ppOcrClasses
            )
        )
        assertNotNull(
            OnnxHandwritingRecognizer.validateTensorContract(
                inputType = OnnxJavaType.FLOAT,
                inputShape = longArrayOf(3L, 48L, -1L),
                outputType = OnnxJavaType.FLOAT,
                outputShape = longArrayOf(-1L, -1L, ppOcrClasses.toLong()),
                expectedNumClasses = ppOcrClasses
            )
        )
        assertNotNull(
            OnnxHandwritingRecognizer.validateTensorContract(
                inputType = OnnxJavaType.FLOAT,
                inputShape = longArrayOf(-1L, 1L, 48L, -1L),
                outputType = OnnxJavaType.FLOAT,
                outputShape = longArrayOf(-1L, -1L, ppOcrClasses.toLong()),
                expectedNumClasses = ppOcrClasses
            )
        )
        assertNotNull(
            OnnxHandwritingRecognizer.validateTensorContract(
                inputType = OnnxJavaType.FLOAT,
                inputShape = longArrayOf(-1L, 3L, 32L, -1L),
                outputType = OnnxJavaType.FLOAT,
                outputShape = longArrayOf(-1L, -1L, ppOcrClasses.toLong()),
                expectedNumClasses = ppOcrClasses
            )
        )
        assertNotNull(
            OnnxHandwritingRecognizer.validateTensorContract(
                inputType = OnnxJavaType.FLOAT,
                inputShape = longArrayOf(1L, 3L, 48L, 320L),
                outputType = OnnxJavaType.FLOAT,
                outputShape = longArrayOf(1L, -1L, ppOcrClasses.toLong()),
                expectedNumClasses = ppOcrClasses
            )
        )

        // Invalid output dtype / rank / zero time steps / vocab mismatch / smoke probe mismatch
        assertNotNull(
            OnnxHandwritingRecognizer.validateTensorContract(
                inputType = OnnxJavaType.FLOAT,
                inputShape = longArrayOf(-1L, 3L, 48L, -1L),
                outputType = OnnxJavaType.INT32,
                outputShape = longArrayOf(-1L, -1L, ppOcrClasses.toLong()),
                expectedNumClasses = ppOcrClasses
            )
        )
        assertNotNull(
            OnnxHandwritingRecognizer.validateTensorContract(
                inputType = OnnxJavaType.FLOAT,
                inputShape = longArrayOf(-1L, 3L, 48L, -1L),
                outputType = OnnxJavaType.FLOAT,
                outputShape = longArrayOf(-1L, ppOcrClasses.toLong()),
                expectedNumClasses = ppOcrClasses
            )
        )
        assertNotNull(
            OnnxHandwritingRecognizer.validateTensorContract(
                inputType = OnnxJavaType.FLOAT,
                inputShape = longArrayOf(-1L, 3L, 48L, -1L),
                outputType = OnnxJavaType.FLOAT,
                outputShape = longArrayOf(1L, 0L, ppOcrClasses.toLong()),
                expectedNumClasses = ppOcrClasses
            )
        )
        assertNotNull(
            OnnxHandwritingRecognizer.validateTensorContract(
                inputType = OnnxJavaType.FLOAT,
                inputShape = longArrayOf(-1L, 3L, 48L, -1L),
                outputType = OnnxJavaType.FLOAT,
                outputShape = longArrayOf(-1L, -1L, 6625L),
                expectedNumClasses = ppOcrClasses
            )
        )
        assertNotNull(
            OnnxHandwritingRecognizer.validateSmokeProbeOutput(
                outputType = OnnxJavaType.FLOAT,
                outputShape = longArrayOf(1L, 12L, 6625L),
                expectedNumClasses = ppOcrClasses
            )
        )
    }

    @Test
    fun workspaceStagingBoundsSkippedZipBombAndExcessiveEntryCount() {
        val tmpRoot = Files.createTempDirectory("duoime_hw_zip_bounds_test").toFile()
        try {
            // 1) Real ZipInputStream with 1 MiB compressed-zero __MACOSX entry stops early at 256 KiB cap
            val bombBaos = ByteArrayOutputStream()
            ZipOutputStream(bombBaos).use { zos ->
                zos.putNextEntry(ZipEntry("__MACOSX/._bomb.bin"))
                zos.write(ByteArray(1024 * 1024))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("inference.onnx"))
                zos.write(createPlausibleOnnxBytes(128))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("ppocrv5_dict.txt"))
                zos.write((1..16).joinToString("\n") { "字$it" }.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }

            var bytesDecompressed = 0L
            var closeEntryCalls = 0
            val bombResult = ZipInputStream(ByteArrayInputStream(bombBaos.toByteArray())).use { zis ->
                val entries = sequence {
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        yield(
                            HandwritingImportEntry(
                                relativePath = entry.name,
                                sizeBytes = entry.size,
                                openStream = {
                                    object : FilterInputStream(zis) {
                                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                                            val n = super.read(b, off, len)
                                            if (n > 0) bytesDecompressed += n
                                            return n
                                        }

                                        override fun close() = Unit
                                    }
                                }
                            )
                        )
                        closeEntryCalls++
                        zis.closeEntry()
                    }
                }
                HandwritingWorkspaceManager.stageArchiveEntries(
                    entries = entries,
                    stageDir = File(tmpRoot, "stage_bomb"),
                    maxTotalImportBytes = 256L * 1024L
                )
            }
            assertEquals(
                HandwritingImportFailureReason.TOTAL_SIZE_TOO_LARGE,
                (bombResult as HandwritingStagingResult.Failure).reason
            )
            assertEquals("Early failure must exit before zis.closeEntry() drains the bomb", 0, closeEntryCalls)
            assertTrue(
                "Decompression must halt promptly after crossing 256 KiB cap, got $bytesDecompressed bytes",
                bytesDecompressed <= 256L * 1024L + 32L * 1024L
            )

            // 2) > MAX_IMPORT_FILES skipped entries fail with TOO_MANY_FILES
            val manySkipped = (1..(HandwritingWorkspaceManager.MAX_IMPORT_FILES + 1)).asSequence().map { idx ->
                HandwritingImportEntry("__MACOSX/._entry_$idx", 4L) { ByteArrayInputStream(ByteArray(4)) }
            }
            val tooManyResult = HandwritingWorkspaceManager.stageArchiveEntries(
                entries = manySkipped,
                stageDir = File(tmpRoot, "stage_too_many")
            )
            assertEquals(
                HandwritingImportFailureReason.TOO_MANY_FILES,
                (tooManyResult as HandwritingStagingResult.Failure).reason
            )

            // 3) Traversal directory entry is rejected as UNSAFE_PATH
            val traversalDir = HandwritingWorkspaceManager.stageArchiveEntries(
                entries = sequenceOf(
                    HandwritingImportEntry("../escape_dir/", 0L) { ByteArrayInputStream(ByteArray(0)) }
                ),
                stageDir = File(tmpRoot, "stage_traversal_dir")
            )
            assertEquals(
                HandwritingImportFailureReason.UNSAFE_PATH,
                (traversalDir as HandwritingStagingResult.Failure).reason
            )
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    private fun createPlausibleOnnxBytes(size: Int): ByteArray = ByteArray(size) { idx ->
        when (idx) {
            0 -> 0x08.toByte() // protobuf field 1 (ir_version), varint
            1 -> 0x03.toByte() // ir_version = 3
            2 -> 0x12.toByte() // field 2 (producer_name), length-delimited
            3 -> 0x04.toByte()
            else -> 0x41.toByte()
        }
    }

    private class FakeAssetSource(
        private val files: Map<String, ByteArray>
    ) : HandwritingAssetSource {
        override fun list(): List<String> = files.keys.sorted()

        override fun open(fileName: String): InputStream = ByteArrayInputStream(files.getValue(fileName))
    }
}
