// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.duoime.ui.sketch

import androidx.compose.ui.graphics.toArgb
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
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.CoreGraphics.CGBitmapContextCreate
import platform.CoreGraphics.CGColorSpaceCreateDeviceRGB
import platform.CoreGraphics.CGColorSpaceRelease
import platform.CoreGraphics.CGContextDrawImage
import platform.CoreGraphics.CGContextRelease
import platform.CoreGraphics.CGImageAlphaInfo
import platform.CoreGraphics.CGImageGetHeight
import platform.CoreGraphics.CGImageGetWidth
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.kCGBitmapByteOrder32Big
import platform.Foundation.NSData
import platform.Foundation.create
import platform.UIKit.UIImage

class IosWhiteboardPngExportTest {

    @Test
    fun rendersValidPngWithExpectedPixelOrientationForWhiteboardSnapshot() {
        assertTrue(isPlatformWhiteboardPngExportSupported)

        val palette = DuoThemePreset.DARK.toSketchPalette()
        val emptySnapshot = SketchExportSnapshot(
            strokes = emptyList(),
            backgroundBitmap = null,
            aspectRatio = 1.6f
        )
        assertNull(renderPlatformWhiteboardPngBytes(emptySnapshot, palette))

        // Tiny top dot (y=0.15) + wide bottom line (y=0.85) + arrow to verify non-background stroke
        // rendering AND upright top-left Y-orientation in the decoded PNG pixels.
        val strokes = listOf(
            SketchStroke(
                id = 1L,
                tool = SketchTool.PEN,
                points = listOf(SketchPoint(0.50f, 0.15f))
            ),
            SketchStroke(
                id = 2L,
                tool = SketchTool.PEN,
                shapeKind = SketchShapeKind.LINE,
                points = listOf(SketchPoint(0.15f, 0.85f), SketchPoint(0.85f, 0.85f))
            ),
            SketchStroke(
                id = 3L,
                tool = SketchTool.ARROW,
                points = listOf(SketchPoint(0.20f, 0.75f), SketchPoint(0.80f, 0.75f))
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

        // Decode PNG back via UIImage + CoreGraphics and assert bottom half has strictly more
        // non-background ink pixels than top half (verifying CTM Y-orientation + stroke drawing).
        val nsData = pngBytes.usePinned { pinned ->
            NSData.create(bytes = pinned.addressOf(0), length = pngBytes.size.toULong())
        }
        val decoded = UIImage.imageWithData(nsData)
        assertNotNull(decoded)
        val cgImage = decoded.CGImage
        assertNotNull(cgImage)
        val width = CGImageGetWidth(cgImage).toInt()
        val height = CGImageGetHeight(cgImage).toInt()
        assertTrue(width > 0 && height > 0)

        val rgba = ByteArray(width * height * 4)
        val colorSpace = CGColorSpaceCreateDeviceRGB()
        assertNotNull(colorSpace)
        var ctx: platform.CoreGraphics.CGContextRef? = null
        try {
            rgba.usePinned { pinned ->
                ctx = CGBitmapContextCreate(
                    data = pinned.addressOf(0),
                    width = width.toULong(),
                    height = height.toULong(),
                    bitsPerComponent = 8uL,
                    bytesPerRow = (width * 4).toULong(),
                    space = colorSpace,
                    bitmapInfo = CGImageAlphaInfo.kCGImageAlphaPremultipliedLast.value or kCGBitmapByteOrder32Big
                )
                assertNotNull(ctx)
                CGContextDrawImage(ctx, CGRectMake(0.0, 0.0, width.toDouble(), height.toDouble()), cgImage)
            }
        } finally {
            if (ctx != null) CGContextRelease(ctx)
            CGColorSpaceRelease(colorSpace)
        }

        val bgArgb = palette.resolvedExportPalette().canvasBackground.toArgb()
        val bgR = (bgArgb ushr 16) and 0xFF
        val bgG = (bgArgb ushr 8) and 0xFF
        val bgB = bgArgb and 0xFF
        var topInk = 0
        var bottomInk = 0
        val midY = height / 2
        for (y in 0 until height) {
            for (x in 0 until width) {
                val base = (y * width + x) * 4
                val r = rgba[base].toInt() and 0xFF
                val g = rgba[base + 1].toInt() and 0xFF
                val b = rgba[base + 2].toInt() and 0xFF
                val diff = kotlin.math.abs(r - bgR) + kotlin.math.abs(g - bgG) + kotlin.math.abs(b - bgB)
                if (diff > 30) {
                    if (y < midY) topInk++ else bottomInk++
                }
            }
        }
        assertTrue(topInk > 0, "Expected rendered top dot stroke pixels, got $topInk")
        assertTrue(bottomInk > topInk, "Expected bottom line+arrow ($bottomInk px) > top dot ($topInk px)")
    }
}
