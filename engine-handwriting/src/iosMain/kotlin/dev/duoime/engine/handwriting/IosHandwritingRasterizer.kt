// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.duoime.engine.handwriting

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
import platform.CoreGraphics.CGContextDrawImage
import platform.CoreGraphics.CGContextFillEllipseInRect
import platform.CoreGraphics.CGContextFillRect
import platform.CoreGraphics.CGContextMoveToPoint
import platform.CoreGraphics.CGContextRef
import platform.CoreGraphics.CGContextRelease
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

/**
 * Native iOS CoreGraphics handwriting rasterizer rendering strokes strictly as pure monochrome
 * `#000000` ink on opaque `#FFFFFF` background with 2x supersampling, matching Android's
 * [HandwritingRasterMath] framing and PP-OCRv5 `[1, 3, 48, W]` NCHW contract.
 */
public object IosHandwritingRasterizer : HandwritingTensorRasterizer {
    private const val SUPERSAMPLE_SCALE: Int = 2
    private const val BYTES_PER_PIXEL: Int = 4
    private const val BITS_PER_COMPONENT: ULong = 8uL
    private const val DEFAULT_VISION_TARGET_HEIGHT_PX: Int = 128

    private val rgbaBitmapInfo: UInt =
        CGImageAlphaInfo.kCGImageAlphaPremultipliedLast.value or kCGBitmapByteOrder32Big

    /**
     * Rasterizes [strokes] into a `[1, 3, 48, W]` FLOAT32 NCHW tensor via CoreGraphics 2x
     * supersampling and high-quality downscaling, or returns `null` when no drawable strokes exist.
     */
    override fun rasterize(strokes: List<SketchStroke>, aspectRatio: Float): RasterizedHandwritingTensor? {
        val drawable = HandwritingRasterMath.filterDrawableStrokes(strokes)
        val plan = HandwritingRasterMath.computePlan(drawable, aspectRatio) ?: return null

        val hiImage = renderSupersampledCgImage(drawable, plan) ?: return null
        return try {
            downsampleCgImageToTensor(hiImage, plan)
        } finally {
            CGImageRelease(hiImage)
        }
    }

    /**
     * Rasterizes [strokes] into an upright monochrome [CGImageRef] suitable for Apple
     * `Vision.framework` (`VNImageRequestHandler`).
     *
     * **Memory ownership:** the caller owns the returned [CGImageRef] and MUST release it with
     * `CGImageRelease(...)` when done.
     */
    public fun rasterizeToCgImage(
        strokes: List<SketchStroke>,
        aspectRatio: Float,
        targetHeightPx: Int = DEFAULT_VISION_TARGET_HEIGHT_PX
    ): CGImageRef? {
        val safeHeight = targetHeightPx.coerceIn(HandwritingEngineMetadata.INPUT_HEIGHT, 512)
        val drawable = HandwritingRasterMath.filterDrawableStrokes(strokes)
        val plan = HandwritingRasterMath.computePlan(
            strokes = drawable,
            aspectRatio = aspectRatio,
            targetHeight = safeHeight
        ) ?: return null
        return renderSupersampledCgImage(drawable, plan)
    }

    private fun renderSupersampledCgImage(drawable: List<SketchStroke>, plan: HandwritingRasterPlan): CGImageRef? {
        val hiWidth = (plan.scaledWidth * SUPERSAMPLE_SCALE).coerceAtLeast(2)
        val hiHeight = (plan.targetHeight * SUPERSAMPLE_SCALE).coerceAtLeast(2)
        val colorSpace = CGColorSpaceCreateDeviceRGB() ?: return null
        var ctx: CGContextRef? = null
        return try {
            ctx = CGBitmapContextCreate(
                data = null,
                width = hiWidth.toULong(),
                height = hiHeight.toULong(),
                bitsPerComponent = BITS_PER_COMPONENT,
                bytesPerRow = (hiWidth * BYTES_PER_PIXEL).toULong(),
                space = colorSpace,
                bitmapInfo = rgbaBitmapInfo
            ) ?: return null

            CGContextSetAllowsAntialiasing(ctx, true)
            CGContextSetShouldAntialias(ctx, true)
            // Flip from CoreGraphics bottom-left origin to top-left sketch coordinate space.
            CGContextTranslateCTM(ctx, 0.0, hiHeight.toDouble())
            CGContextScaleCTM(ctx, 1.0, -1.0)

            CGContextSetRGBFillColor(ctx, 1.0, 1.0, 1.0, 1.0)
            CGContextFillRect(ctx, CGRectMake(0.0, 0.0, hiWidth.toDouble(), hiHeight.toDouble()))

            val strokeWidthHi = (plan.strokeWidthAtTargetPx * SUPERSAMPLE_SCALE.toFloat()).toDouble()
            CGContextSetRGBStrokeColor(ctx, 0.0, 0.0, 0.0, 1.0)
            CGContextSetRGBFillColor(ctx, 0.0, 0.0, 0.0, 1.0)
            CGContextSetLineCap(ctx, CGLineCap.kCGLineCapRound)
            CGContextSetLineJoin(ctx, CGLineJoin.kCGLineJoinRound)
            CGContextSetLineWidth(ctx, strokeWidthHi)

            drawAllStrokes(
                ctx = ctx,
                strokes = drawable,
                plan = plan,
                renderW = hiWidth.toFloat(),
                renderH = hiHeight.toFloat(),
                dotRadius = strokeWidthHi * 0.55
            )
            CGBitmapContextCreateImage(ctx)
        } finally {
            if (ctx != null) CGContextRelease(ctx)
            CGColorSpaceRelease(colorSpace)
        }
    }

    private fun downsampleCgImageToTensor(
        sourceImage: CGImageRef,
        plan: HandwritingRasterPlan
    ): RasterizedHandwritingTensor? {
        val dstW = plan.scaledWidth
        val dstH = plan.targetHeight
        val rgbaBytes = ByteArray(dstW * dstH * BYTES_PER_PIXEL)
        val colorSpace = CGColorSpaceCreateDeviceRGB() ?: return null
        var ctx: CGContextRef? = null
        val rendered = try {
            rgbaBytes.usePinned { pinned ->
                ctx = CGBitmapContextCreate(
                    data = pinned.addressOf(0),
                    width = dstW.toULong(),
                    height = dstH.toULong(),
                    bitsPerComponent = BITS_PER_COMPONENT,
                    bytesPerRow = (dstW * BYTES_PER_PIXEL).toULong(),
                    space = colorSpace,
                    bitmapInfo = rgbaBitmapInfo
                )
                val targetCtx = ctx ?: return@usePinned false
                CGContextSetRGBFillColor(targetCtx, 1.0, 1.0, 1.0, 1.0)
                CGContextFillRect(targetCtx, CGRectMake(0.0, 0.0, dstW.toDouble(), dstH.toDouble()))
                CGContextSetInterpolationQuality(targetCtx, kCGInterpolationHigh)
                CGContextDrawImage(targetCtx, CGRectMake(0.0, 0.0, dstW.toDouble(), dstH.toDouble()), sourceImage)
                true
            }
        } finally {
            if (ctx != null) CGContextRelease(ctx)
            CGColorSpaceRelease(colorSpace)
        }
        if (!rendered) return null

        val argbPixels = IntArray(dstW * dstH)
        for (i in argbPixels.indices) {
            val base = i * BYTES_PER_PIXEL
            val r = rgbaBytes[base].toInt() and 0xFF
            val g = rgbaBytes[base + 1].toInt() and 0xFF
            val b = rgbaBytes[base + 2].toInt() and 0xFF
            val a = rgbaBytes[base + 3].toInt() and 0xFF
            argbPixels[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }
        return HandwritingRasterMath.buildNormalizedNchwTensor(
            argbPixels = argbPixels,
            scaledWidth = plan.scaledWidth,
            tensorWidth = plan.tensorWidth,
            targetHeight = plan.targetHeight
        )
    }

    @Suppress("LongParameterList")
    private fun drawAllStrokes(
        ctx: CGContextRef,
        strokes: List<SketchStroke>,
        plan: HandwritingRasterPlan,
        renderW: Float,
        renderH: Float,
        dotRadius: Double
    ) {
        for (stroke in strokes) {
            if (stroke.points.isEmpty()) continue
            when (stroke.tool) {
                SketchTool.PEN -> drawPenStroke(ctx, stroke, plan, renderW, renderH, dotRadius)
                SketchTool.ARROW -> drawArrowStroke(ctx, stroke, plan, renderW, renderH)
                SketchTool.ERASER,
                SketchTool.LASSO -> Unit
            }
        }
    }

    @Suppress("LongParameterList")
    private fun drawPenStroke(
        ctx: CGContextRef,
        stroke: SketchStroke,
        plan: HandwritingRasterPlan,
        renderW: Float,
        renderH: Float,
        dotRadius: Double
    ) {
        if (stroke.points.size == 1) {
            val (x, y) = HandwritingRasterMath.mapPointToRenderSpace(stroke.points[0], plan, renderW, renderH)
            CGContextFillEllipseInRect(
                ctx,
                CGRectMake(x.toDouble() - dotRadius, y.toDouble() - dotRadius, dotRadius * 2.0, dotRadius * 2.0)
            )
            return
        }
        CGContextBeginPath(ctx)
        val (x0, y0) = HandwritingRasterMath.mapPointToRenderSpace(stroke.points[0], plan, renderW, renderH)
        CGContextMoveToPoint(ctx, x0.toDouble(), y0.toDouble())
        var prevX = x0.toDouble()
        var prevY = y0.toDouble()
        for (idx in 1 until stroke.points.size) {
            val (cx, cy) = HandwritingRasterMath.mapPointToRenderSpace(stroke.points[idx], plan, renderW, renderH)
            val dx = cx.toDouble()
            val dy = cy.toDouble()
            CGContextAddQuadCurveToPoint(ctx, prevX, prevY, (prevX + dx) * 0.5, (prevY + dy) * 0.5)
            prevX = dx
            prevY = dy
        }
        CGContextAddLineToPoint(ctx, prevX, prevY)
        CGContextStrokePath(ctx)
    }

    private fun drawArrowStroke(
        ctx: CGContextRef,
        stroke: SketchStroke,
        plan: HandwritingRasterPlan,
        renderW: Float,
        renderH: Float
    ) {
        if (stroke.points.size < 2) return
        val (sx, sy) = HandwritingRasterMath.mapPointToRenderSpace(stroke.points.first(), plan, renderW, renderH)
        val (ex, ey) = HandwritingRasterMath.mapPointToRenderSpace(stroke.points.last(), plan, renderW, renderH)
        CGContextBeginPath(ctx)
        CGContextMoveToPoint(ctx, sx.toDouble(), sy.toDouble())
        CGContextAddLineToPoint(ctx, ex.toDouble(), ey.toDouble())
        CGContextStrokePath(ctx)
    }
}
