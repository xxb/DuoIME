// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.sketch

import dev.duoime.core.sketch.SketchPoint
import dev.duoime.core.sketch.SketchShapeKind
import dev.duoime.core.sketch.SketchStroke
import dev.duoime.core.sketch.SketchTool
import dev.duoime.ui.theme.DuoThemePreset
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IosWhiteboardPngExportTest {

    @Test
    fun rendersValidPngHeaderForMultiStrokeWhiteboardSnapshot() {
        assertTrue(isPlatformWhiteboardPngExportSupported)

        val palette = DuoThemePreset.DARK.toSketchPalette()
        val emptySnapshot = SketchExportSnapshot(
            strokes = emptyList(),
            backgroundBitmap = null,
            aspectRatio = 1.6f
        )
        assertNull(renderPlatformWhiteboardPngBytes(emptySnapshot, palette))

        val strokes = listOf(
            SketchStroke(
                id = 1L,
                tool = SketchTool.PEN,
                points = listOf(
                    SketchPoint(0.15f, 0.25f),
                    SketchPoint(0.45f, 0.55f),
                    SketchPoint(0.75f, 0.30f)
                )
            ),
            SketchStroke(
                id = 2L,
                tool = SketchTool.PEN,
                shapeKind = SketchShapeKind.LINE,
                points = listOf(SketchPoint(0.20f, 0.70f), SketchPoint(0.80f, 0.70f))
            ),
            SketchStroke(
                id = 3L,
                tool = SketchTool.ARROW,
                points = listOf(SketchPoint(0.20f, 0.85f), SketchPoint(0.85f, 0.20f))
            )
        )
        val snapshot = SketchExportSnapshot(
            strokes = strokes,
            backgroundBitmap = null,
            aspectRatio = 1.6f
        )
        val pngBytes = renderPlatformWhiteboardPngBytes(snapshot, palette)
        assertNotNull(pngBytes)
        assertTrue(pngBytes.size > 64, "Expected non-trivial encoded PNG payload, got ${pngBytes.size} bytes")

        val expectedPngMagic = byteArrayOf(
            0x89.toByte(),
            0x50,
            0x4E,
            0x47,
            0x0D,
            0x0A,
            0x1A,
            0x0A
        )
        assertContentEquals(expectedPngMagic, pngBytes.copyOfRange(0, 8))
    }
}
