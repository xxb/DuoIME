// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.duoime.ui.sketch

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toArgb
import dev.duoime.core.sketch.SketchRect
import dev.duoime.core.sketch.SketchShapeKind
import dev.duoime.core.sketch.SketchStroke
import dev.duoime.core.sketch.SketchTool
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.CoreGraphics.CGBitmapContextCreate
import platform.CoreGraphics.CGBitmapContextCreateImage
import platform.CoreGraphics.CGColorSpaceCreateDeviceRGB
import platform.CoreGraphics.CGColorSpaceRelease
import platform.CoreGraphics.CGContextAddLineToPoint
import platform.CoreGraphics.CGContextAddQuadCurveToPoint
import platform.CoreGraphics.CGContextBeginPath
import platform.CoreGraphics.CGContextClosePath
import platform.CoreGraphics.CGContextDrawImage
import platform.CoreGraphics.CGContextFillEllipseInRect
import platform.CoreGraphics.CGContextFillRect
import platform.CoreGraphics.CGContextMoveToPoint
import platform.CoreGraphics.CGContextRef
import platform.CoreGraphics.CGContextRelease
import platform.CoreGraphics.CGContextRestoreGState
import platform.CoreGraphics.CGContextSaveGState
import platform.CoreGraphics.CGContextScaleCTM
import platform.CoreGraphics.CGContextSetAllowsAntialiasing
import platform.CoreGraphics.CGContextSetInterpolationQuality
import platform.CoreGraphics.CGContextSetLineCap
import platform.CoreGraphics.CGContextSetLineJoin
import platform.CoreGraphics.CGContextSetLineWidth
import platform.CoreGraphics.CGContextSetRGBFillColor
import platform.CoreGraphics.CGContextSetRGBStrokeColor
import platform.CoreGraphics.CGContextSetShouldAntialias
import platform.CoreGraphics.CGContextStrokePath
import platform.CoreGraphics.CGContextTranslateCTM
import platform.CoreGraphics.CGImageAlphaInfo
import platform.CoreGraphics.CGImageRef
import platform.CoreGraphics.CGImageRelease
import platform.CoreGraphics.CGLineCap
import platform.CoreGraphics.CGLineJoin
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.kCGBitmapByteOrder32Big
import platform.CoreGraphics.kCGInterpolationHigh
import platform.UIKit.UIImage
import platform.UIKit.UIImagePNGRepresentation
import platform.posix.memcpy

public actual class PlatformBitmap internal constructor(
    internal val imageBitmap: ImageBitmap
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is PlatformBitmap && imageBitmap == other.imageBitmap)

    override fun hashCode(): Int = imageBitmap.hashCode()

    override fun toString(): String = "PlatformBitmap(${imageBitmap.width}x${imageBitmap.height})"
}

public actual fun platformBitmapFromImageBitmap(imageBitmap: ImageBitmap): PlatformBitmap = PlatformBitmap(imageBitmap)

internal actual fun PlatformBitmap.toComposeImageBitmap(): ImageBitmap = imageBitmap

internal actual fun PlatformBitmap.bitmapWidthPx(): Int = imageBitmap.width

internal actual fun PlatformBitmap.bitmapHeightPx(): Int = imageBitmap.height

internal actual fun PlatformBitmap.isBitmapRecycled(): Boolean = false

internal actual val isPlatformWhiteboardPngExportSupported: Boolean = true

private const val IOS_WHITEBOARD_BYTES_PER_PIXEL: Int = 4
private const val IOS_WHITEBOARD_BITS_PER_COMPONENT: ULong = 8uL
private val IosWhiteboardBitmapInfo: UInt =
    CGImageAlphaInfo.kCGImageAlphaPremultipliedLast.value or kCGBitmapByteOrder32Big

internal actual fun renderPlatformWhiteboardPngBytes(
    snapshot: SketchExportSnapshot,
    palette: DuoSketchPalette
): ByteArray? {
    if (snapshot.isEmpty) return null
    val bgBitmap = snapshot.backgroundBitmap?.imageBitmap
    if (snapshot.strokes.isEmpty() && bgBitmap == null) return null

    val layout = computeSketchExportLayout(
        strokes = snapshot.strokes,
        bgWidth = bgBitmap?.width,
        bgHeight = bgBitmap?.height,
        fallbackAspect = snapshot.aspectRatio,
        maxDimPx = MAX_EXPORT_DIM_PX
    )
    val exportPalette = palette.resolvedExportPalette()
    val colorSpace = CGColorSpaceCreateDeviceRGB() ?: return null
    var ctx: CGContextRef? = null
    var outputImage: CGImageRef? = null
    return try {
        ctx = CGBitmapContextCreate(
            data = null,
            width = layout.widthPx.toULong(),
            height = layout.heightPx.toULong(),
            bitsPerComponent = IOS_WHITEBOARD_BITS_PER_COMPONENT,
            bytesPerRow = (layout.widthPx * IOS_WHITEBOARD_BYTES_PER_PIXEL).toULong(),
            space = colorSpace,
            bitmapInfo = IosWhiteboardBitmapInfo
        ) ?: return null

        CGContextSetAllowsAntialiasing(ctx, true)
        CGContextSetShouldAntialias(ctx, true)
        // Flip CoreGraphics coordinate origin to top-left matching Compose & Android SketchRect.
        CGContextTranslateCTM(ctx, 0.0, layout.heightPx.toDouble())
        CGContextScaleCTM(ctx, 1.0, -1.0)

        setFillColorArgb(ctx, exportPalette.canvasBackground.toArgb())
        CGContextFillRect(ctx, CGRectMake(0.0, 0.0, layout.widthPx.toDouble(), layout.heightPx.toDouble()))

        if (bgBitmap != null) {
            drawComposeBackgroundBitmap(ctx, bgBitmap, layout.contentRect)
        }
        for (stroke in snapshot.strokes) {
            drawIosExportStroke(ctx, stroke, layout.contentRect, exportPalette)
        }

        outputImage = CGBitmapContextCreateImage(ctx) ?: return null
        val uiImage = UIImage.imageWithCGImage(outputImage)
        val pngData = UIImagePNGRepresentation(uiImage) ?: return null
        val length = pngData.length.toInt()
        if (length <= 0) return null
        val bytes = ByteArray(length)
        val srcPtr = pngData.bytes ?: return null
        bytes.usePinned { pinned ->
            memcpy(pinned.addressOf(0), srcPtr, pngData.length)
        }
        bytes
    } finally {
        if (outputImage != null) CGImageRelease(outputImage)
        if (ctx != null) CGContextRelease(ctx)
        CGColorSpaceRelease(colorSpace)
    }
}

private fun drawComposeBackgroundBitmap(ctx: CGContextRef, imageBitmap: ImageBitmap, contentRect: SketchRect) {
    val w = imageBitmap.width
    val h = imageBitmap.height
    if (w <= 0 || h <= 0) return
    val argb = IntArray(w * h)
    imageBitmap.readPixels(argb)
    val rgba = ByteArray(w * h * IOS_WHITEBOARD_BYTES_PER_PIXEL)
    for (i in argb.indices) {
        val px = argb[i]
        val a = (px ushr 24) and 0xFF
        val r = ((px ushr 16) and 0xFF) * a / 255
        val g = ((px ushr 8) and 0xFF) * a / 255
        val b = (px and 0xFF) * a / 255
        val base = i * IOS_WHITEBOARD_BYTES_PER_PIXEL
        rgba[base] = r.toByte()
        rgba[base + 1] = g.toByte()
        rgba[base + 2] = b.toByte()
        rgba[base + 3] = a.toByte()
    }
    val colorSpace = CGColorSpaceCreateDeviceRGB() ?: return
    var bgCtx: CGContextRef? = null
    var bgImage: CGImageRef? = null
    try {
        rgba.usePinned { pinned ->
            bgCtx = CGBitmapContextCreate(
                data = pinned.addressOf(0),
                width = w.toULong(),
                height = h.toULong(),
                bitsPerComponent = IOS_WHITEBOARD_BITS_PER_COMPONENT,
                bytesPerRow = (w * IOS_WHITEBOARD_BYTES_PER_PIXEL).toULong(),
                space = colorSpace,
                bitmapInfo = IosWhiteboardBitmapInfo
            )
            bgImage = bgCtx?.let { CGBitmapContextCreateImage(it) }
        }
        val cgImg = bgImage ?: return
        CGContextSaveGState(ctx)
        // Undo top-left Y-flip locally so CGContextDrawImage paints background right-side-up.
        CGContextTranslateCTM(ctx, contentRect.left.toDouble(), contentRect.bottom.toDouble())
        CGContextScaleCTM(ctx, 1.0, -1.0)
        CGContextSetInterpolationQuality(ctx, kCGInterpolationHigh)
        CGContextDrawImage(
            ctx,
            CGRectMake(0.0, 0.0, contentRect.width.toDouble(), contentRect.height.toDouble()),
            cgImg
        )
        CGContextRestoreGState(ctx)
    } finally {
        if (bgImage != null) CGImageRelease(bgImage)
        if (bgCtx != null) CGContextRelease(bgCtx)
        CGColorSpaceRelease(colorSpace)
    }
}

private fun drawIosExportStroke(
    ctx: CGContextRef,
    stroke: SketchStroke,
    contentRect: SketchRect,
    palette: DuoSketchPalette
) {
    if (stroke.points.isEmpty()) return
    val baseDim = minOf(contentRect.width, contentRect.height).coerceAtLeast(1f)
    val widthPx = (baseDim * stroke.strokeWidthFraction).coerceIn(2.5f, 12f)
    val colorArgb = palette.colorFor(stroke.colorId).toArgb()
    when (stroke.tool) {
        SketchTool.PEN -> drawIosPenStroke(ctx, stroke, contentRect, colorArgb, widthPx)
        SketchTool.ARROW -> drawIosArrowStroke(ctx, stroke, contentRect, colorArgb, widthPx)
        SketchTool.ERASER,
        SketchTool.LASSO -> Unit
    }
}

private fun drawIosPenStroke(
    ctx: CGContextRef,
    stroke: SketchStroke,
    contentRect: SketchRect,
    colorArgb: Int,
    widthPx: Float
) {
    if (stroke.points.size == 1) {
        val (cx, cy) = normalizedToViewportPoint(stroke.points[0], contentRect)
        val radius = (widthPx * 0.55f).toDouble()
        setFillColorArgb(ctx, colorArgb)
        CGContextFillEllipseInRect(
            ctx,
            CGRectMake(cx.toDouble() - radius, cy.toDouble() - radius, radius * 2.0, radius * 2.0)
        )
        return
    }
    configureStroke(ctx, colorArgb, widthPx)
    if (stroke.shapeKind == SketchShapeKind.LINE) {
        val (sx, sy) = normalizedToViewportPoint(stroke.points.first(), contentRect)
        val (ex, ey) = normalizedToViewportPoint(stroke.points.last(), contentRect)
        CGContextBeginPath(ctx)
        CGContextMoveToPoint(ctx, sx.toDouble(), sy.toDouble())
        CGContextAddLineToPoint(ctx, ex.toDouble(), ey.toDouble())
        CGContextStrokePath(ctx)
        return
    }
    CGContextBeginPath(ctx)
    val (x0, y0) = normalizedToViewportPoint(stroke.points[0], contentRect)
    CGContextMoveToPoint(ctx, x0.toDouble(), y0.toDouble())
    if (stroke.shapeKind != null && stroke.points.size >= 3) {
        for (idx in 1 until stroke.points.size) {
            val (cx, cy) = normalizedToViewportPoint(stroke.points[idx], contentRect)
            CGContextAddLineToPoint(ctx, cx.toDouble(), cy.toDouble())
        }
        CGContextClosePath(ctx)
    } else {
        var prevX = x0.toDouble()
        var prevY = y0.toDouble()
        for (idx in 1 until stroke.points.size) {
            val (cx, cy) = normalizedToViewportPoint(stroke.points[idx], contentRect)
            val dx = cx.toDouble()
            val dy = cy.toDouble()
            CGContextAddQuadCurveToPoint(ctx, prevX, prevY, (prevX + dx) * 0.5, (prevY + dy) * 0.5)
            prevX = dx
            prevY = dy
        }
        CGContextAddLineToPoint(ctx, prevX, prevY)
    }
    CGContextStrokePath(ctx)
}

private fun drawIosArrowStroke(
    ctx: CGContextRef,
    stroke: SketchStroke,
    contentRect: SketchRect,
    colorArgb: Int,
    widthPx: Float
) {
    if (stroke.points.size < 2) return
    configureStroke(ctx, colorArgb, widthPx)
    val (sx, sy) = normalizedToViewportPoint(stroke.points.first(), contentRect)
    val (ex, ey) = normalizedToViewportPoint(stroke.points.last(), contentRect)
    CGContextBeginPath(ctx)
    CGContextMoveToPoint(ctx, sx.toDouble(), sy.toDouble())
    CGContextAddLineToPoint(ctx, ex.toDouble(), ey.toDouble())
    val headLen = (widthPx * 4.5f).coerceIn(12f, 36f)
    computeArrowHeadGeometry(sx, sy, ex, ey, headLengthPx = headLen)?.let { head ->
        CGContextMoveToPoint(ctx, ex.toDouble(), ey.toDouble())
        CGContextAddLineToPoint(ctx, head.wing1X.toDouble(), head.wing1Y.toDouble())
        CGContextMoveToPoint(ctx, ex.toDouble(), ey.toDouble())
        CGContextAddLineToPoint(ctx, head.wing2X.toDouble(), head.wing2Y.toDouble())
    }
    CGContextStrokePath(ctx)
}

private fun configureStroke(ctx: CGContextRef, colorArgb: Int, widthPx: Float) {
    val a = ((colorArgb ushr 24) and 0xFF) / 255.0
    val r = ((colorArgb ushr 16) and 0xFF) / 255.0
    val g = ((colorArgb ushr 8) and 0xFF) / 255.0
    val b = (colorArgb and 0xFF) / 255.0
    CGContextSetRGBStrokeColor(ctx, r, g, b, a)
    CGContextSetLineWidth(ctx, widthPx.toDouble())
    CGContextSetLineCap(ctx, CGLineCap.kCGLineCapRound)
    CGContextSetLineJoin(ctx, CGLineJoin.kCGLineJoinRound)
}

private fun setFillColorArgb(ctx: CGContextRef, colorArgb: Int) {
    val a = ((colorArgb ushr 24) and 0xFF) / 255.0
    val r = ((colorArgb ushr 16) and 0xFF) / 255.0
    val g = ((colorArgb ushr 8) and 0xFF) / 255.0
    val b = (colorArgb and 0xFF) / 255.0
    CGContextSetRGBFillColor(ctx, r, g, b, a)
}
