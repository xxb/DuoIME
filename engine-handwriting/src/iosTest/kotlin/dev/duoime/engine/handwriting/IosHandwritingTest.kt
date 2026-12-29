// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.duoime.engine.handwriting

import dev.duoime.core.handwriting.HandwritingCandidate
import dev.duoime.core.handwriting.HandwritingRequest
import dev.duoime.core.handwriting.HandwritingStatus
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.sketch.SketchPoint
import dev.duoime.core.sketch.SketchStroke
import dev.duoime.core.sketch.SketchTool
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import platform.CoreGraphics.CGImageGetHeight
import platform.CoreGraphics.CGImageGetWidth
import platform.CoreGraphics.CGImageRelease

class IosHandwritingTest {

    @Test
    fun coreGraphicsRasterizerProducesNormalizedNchwTensorWithInkAndRightPadding() {
        val horizontalStroke = SketchStroke(
            id = 1L,
            tool = SketchTool.PEN,
            points = listOf(
                SketchPoint(0.20f, 0.50f),
                SketchPoint(0.50f, 0.50f),
                SketchPoint(0.80f, 0.50f)
            )
        )
        val tensor = IosHandwritingRasterizer.rasterize(listOf(horizontalStroke), aspectRatio = 1.6f)
        assertNotNull(tensor)
        assertEquals(HandwritingEngineMetadata.INPUT_HEIGHT, tensor.height)
        assertEquals(0, tensor.width % HandwritingEngineMetadata.WIDTH_ALIGNMENT)
        assertEquals(3 * tensor.height * tensor.width, tensor.data.size)

        // Active scaled region must contain dark ink (< -0.2f) and bright white background (> 0.9f)
        var darkPixels = 0
        var whitePixels = 0
        for (y in 0 until tensor.height) {
            for (x in 0 until tensor.scaledWidth) {
                val value = tensor.data[y * tensor.width + x]
                assertTrue(value in -1.01f..1.01f, "Expected normalized value in [-1, 1], got $value")
                if (value < -0.2f) darkPixels++
                if (value > 0.9f) whitePixels++
            }
            // Right-padding columns beyond scaledWidth must stay strictly 0.0f
            for (x in tensor.scaledWidth until tensor.width) {
                assertEquals(0f, tensor.data[y * tensor.width + x], 1e-6f)
            }
        }
        assertTrue(darkPixels > 0, "Expected dark ink pixels from CoreGraphics rasterizer")
        assertTrue(whitePixels > 0, "Expected white background pixels from CoreGraphics rasterizer")

        // Verify CGImageRef generation and deterministic release
        val cgImage = IosHandwritingRasterizer.rasterizeToCgImage(
            strokes = listOf(horizontalStroke),
            aspectRatio = 1.6f,
            targetHeightPx = 128
        )
        assertNotNull(cgImage)
        try {
            assertTrue(CGImageGetWidth(cgImage).toInt() > 0)
            assertEquals(256, CGImageGetHeight(cgImage).toInt())
        } finally {
            CGImageRelease(cgImage)
        }

        // Verify top-vs-bottom Y-orientation (tiny dot near top y=0.15f + wide bar near bottom y=0.85f
        // -> bottom half of [1, 3, 48, W] tensor must contain strictly more dark ink pixels than top half)
        val asymmetricStrokes = listOf(
            SketchStroke(id = 3L, tool = SketchTool.PEN, points = listOf(SketchPoint(0.50f, 0.15f))),
            SketchStroke(
                id = 4L,
                tool = SketchTool.PEN,
                points = listOf(SketchPoint(0.15f, 0.85f), SketchPoint(0.85f, 0.85f))
            )
        )
        val asymTensor = IosHandwritingRasterizer.rasterize(asymmetricStrokes, aspectRatio = 1.6f)
        assertNotNull(asymTensor)
        var topDark = 0
        var bottomDark = 0
        val midY = asymTensor.height / 2
        for (y in 0 until asymTensor.height) {
            for (x in 0 until asymTensor.scaledWidth) {
                if (asymTensor.data[y * asymTensor.width + x] < -0.2f) {
                    if (y < midY) topDark++ else bottomDark++
                }
            }
        }
        assertTrue(topDark > 0, "Expected dark ink in top half, got $topDark")
        assertTrue(
            bottomDark > topDark,
            "Expected bottom bar ($bottomDark dark px) > top dot ($topDark dark px); CTM Y-flip guard"
        )

        // Empty strokes return null cleanly
        assertNull(IosHandwritingRasterizer.rasterize(emptyList(), aspectRatio = 1.6f))
    }

    @Test
    fun visionRecognizerOrdersLanguagesDeduplicatesAppliesS2tAndClosesIdempotently() = runTest {
        assertEquals(
            listOf("zh-Hans", "zh-Hant", "en-US"),
            IosVisionHandwritingRecognizer.resolveVisionLanguages(ChineseVariant.SIMPLIFIED)
        )
        assertEquals(
            listOf("zh-Hant", "zh-Hans", "en-US"),
            IosVisionHandwritingRecognizer.resolveVisionLanguages(ChineseVariant.TRADITIONAL)
        )
        assertEquals("你好", joinVisionPieces(listOf("你", "好")))
        assertEquals("git status", joinVisionPieces(listOf("git", "status")))
        assertEquals("你好world", joinVisionPieces(listOf("你好", "world")))

        // Multi-line reading order (Vision bottom-left coords: higher midY = top line) even when
        // line 2 starts farther left than line 1, AND combined full line outranks partial fragment.
        val multiLineBoxes = listOf(
            VisionObservationBox(
                alternatives = listOf(HandwritingCandidate("世界", 0.25f)),
                minX = 0.05,
                midY = 0.25,
                height = 0.20
            ),
            VisionObservationBox(
                alternatives = listOf(HandwritingCandidate("好", 0.95f)),
                minX = 0.55,
                midY = 0.74,
                height = 0.20
            ),
            VisionObservationBox(
                alternatives = listOf(HandwritingCandidate("你", 0.90f)),
                minX = 0.20,
                midY = 0.76,
                height = 0.20
            )
        )
        val rankedMulti = rankVisionObservationBoxes(multiLineBoxes)
        assertEquals("你好世界", rankedMulti.first().text)
        assertTrue(
            rankedMulti.first().score > rankedMulti[1].score,
            "Combined full-line candidate must outrank single fragments: $rankedMulti"
        )

        val stroke = SketchStroke(
            id = 2L,
            tool = SketchTool.PEN,
            points = listOf(SketchPoint(0.25f, 0.25f), SketchPoint(0.75f, 0.75f))
        )
        var capturedRequest: HandwritingRequest? = null
        val recognizer = IosVisionHandwritingRecognizer(
            s2tTransform = { text -> text.replace("国", "國") },
            recognitionStrategy = { req ->
                capturedRequest = req
                listOf(
                    HandwritingCandidate("中国", 0.75f),
                    HandwritingCandidate("中國", 0.90f),
                    HandwritingCandidate("Hello", 0.40f)
                )
            }
        )
        assertEquals(HandwritingStatus.READY, recognizer.status)
        assertEquals(HandwritingStatus.READY, recognizer.reloadModel())

        // Empty strokes short-circuit without invoking strategy
        val emptyRes = recognizer.recognize(
            HandwritingRequest(emptyList(), aspectRatio = 1.5f, variant = ChineseVariant.SIMPLIFIED)
        )
        assertEquals(HandwritingStatus.READY, emptyRes.status)
        assertTrue(emptyRes.candidates.isEmpty())
        assertNull(capturedRequest)

        // Traditional variant applies S2T and deduplicates collisions keeping highest confidence
        val tradRes = recognizer.recognize(
            HandwritingRequest(listOf(stroke), aspectRatio = 1.5f, variant = ChineseVariant.TRADITIONAL)
        )
        assertEquals(HandwritingStatus.READY, tradRes.status)
        assertEquals(listOf("中國", "Hello"), tradRes.candidates.map { it.text })
        assertEquals(0.90f, tradRes.candidates.first().score, 1e-6f)
        assertNotNull(capturedRequest)

        // Idempotent close returns empty results without throwing
        recognizer.close()
        recognizer.close()
        val afterClose = recognizer.recognize(
            HandwritingRequest(listOf(stroke), aspectRatio = 1.5f, variant = ChineseVariant.SIMPLIFIED)
        )
        assertTrue(afterClose.candidates.isEmpty())
    }

    @Test
    fun realVisionFrameworkSmokeExecutesWithoutCrashOnIosSimulator() = runTest {
        val crossStrokes = listOf(
            SketchStroke(
                id = 10L,
                tool = SketchTool.PEN,
                points = listOf(SketchPoint(0.25f, 0.50f), SketchPoint(0.75f, 0.50f))
            ),
            SketchStroke(
                id = 11L,
                tool = SketchTool.PEN,
                points = listOf(SketchPoint(0.50f, 0.20f), SketchPoint(0.50f, 0.80f))
            )
        )
        val recognizer = IosVisionHandwritingRecognizer()
        try {
            val result = recognizer.recognize(
                HandwritingRequest(
                    strokes = crossStrokes,
                    aspectRatio = 1.2f,
                    variant = ChineseVariant.SIMPLIFIED,
                    maxCandidates = 5
                )
            )
            // Headless CI simulators may return empty candidates or READY; must never crash or throw.
            assertTrue(
                result.status == HandwritingStatus.READY || result.status == HandwritingStatus.ERROR,
                "Unexpected Vision status: ${result.status}"
            )
        } finally {
            recognizer.close()
        }
    }
}
