// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.handwriting

import dev.duoime.core.sketch.SketchPoint
import dev.duoime.core.sketch.SketchStroke
import dev.duoime.core.sketch.SketchTool
import kotlin.math.ceil

/**
 * Normalized crop window and target tensor dimensions computed purely on JVM from normalized
 * `[0..1] x [0..1]` strokes.
 */
public data class HandwritingRasterPlan(
    public val cropLeft: Float,
    public val cropTop: Float,
    public val cropWidth: Float,
    public val cropHeight: Float,
    public val safeAspectRatio: Float,
    public val scaledWidth: Int,
    public val tensorWidth: Int,
    public val targetHeight: Int = HandwritingEngineMetadata.INPUT_HEIGHT,
    public val strokeWidthAtTargetPx: Float
)

/**
 * NCHW FLOAT32 tensor (`[1, 3, height, width]`) ready for ONNX Runtime PP-OCRv5 inference.
 */
public class RasterizedHandwritingTensor(
    public val data: FloatArray,
    public val height: Int,
    public val width: Int,
    public val scaledWidth: Int
)

/**
 * Pure-JVM geometric framing, single-character thin/flat aspect-distortion guard, adaptive
 * width alignment, and PaddleX `RecResizeImg` BGR/NCHW normalization (`[-1, +1]` with `0.0f`
 * right-padding).
 */
public object HandwritingRasterMath {
    public const val MARGIN_FRACTION: Float = 0.18f
    private const val HORIZONTAL_LINE_MARGIN_FRACTION: Float = 0.08f
    private const val MIN_GLYPH_BOX_NORM: Float = 0.18f
    private const val MAX_SQUARE_FLOOR_NORM: Float = 0.45f
    private const val ISOLATED_GLYPH_MAX_WIDTH: Float = 0.65f
    private const val ISOLATED_GLYPH_MAX_STROKES: Int = 3
    private const val DEFAULT_ASPECT_RATIO: Float = 1.6f
    private const val MIN_STROKE_WIDTH_PX: Float = 2.5f
    private const val MAX_STROKE_WIDTH_PX: Float = 5.5f
    private const val STROKE_WIDTH_RATIO: Float = 0.085f

    /**
     * Filters canvas strokes to drawable handwriting ink (`PEN` and `ARROW` with points).
     */
    public fun filterDrawableStrokes(strokes: List<SketchStroke>): List<SketchStroke> = strokes.filter { stroke ->
        (stroke.tool == SketchTool.PEN || stroke.tool == SketchTool.ARROW) && stroke.points.isNotEmpty()
    }

    /**
     * Computes an aspect-safe crop and target PP-OCRv5 `[1, 3, 48, W]` tensor plan.
     *
     * Protects flat or narrow isolated glyphs (`一`, `丨`, `乙`, `1`, dots) against severe
     * vertical/horizontal stretching while preserving multi-character line aspect ratios.
     */
    public fun computePlan(
        strokes: List<SketchStroke>,
        aspectRatio: Float,
        targetHeight: Int = HandwritingEngineMetadata.INPUT_HEIGHT
    ): HandwritingRasterPlan? {
        val drawable = filterDrawableStrokes(strokes)
        if (drawable.isEmpty()) return null

        val safeAspect = sanitizeAspectRatio(aspectRatio)
        val bounds = computeIsotropicBounds(drawable, safeAspect) ?: return null
        val rawW = (bounds.maxX - bounds.minX).coerceAtLeast(0f)
        val rawH = (bounds.maxY - bounds.minY).coerceAtLeast(0f)
        val cx = (bounds.minX + bounds.maxX) * 0.5f
        val cy = (bounds.minY + bounds.maxY) * 0.5f

        val isIsolatedGlyph = rawW <= ISOLATED_GLYPH_MAX_WIDTH || drawable.size <= ISOLATED_GLYPH_MAX_STROKES
        val minCropH = if (rawH < MIN_GLYPH_BOX_NORM && isIsolatedGlyph) {
            maxOf(MIN_GLYPH_BOX_NORM, minOf(rawW * 0.85f, MAX_SQUARE_FLOOR_NORM))
        } else {
            MIN_GLYPH_BOX_NORM
        }
        val cropH = maxOf(rawH, minCropH)
        val minCropW = maxOf(MIN_GLYPH_BOX_NORM, minOf(cropH * 0.85f, MAX_SQUARE_FLOOR_NORM))
        val cropW = maxOf(rawW, minCropW)

        val padY = cropH * MARGIN_FRACTION
        val padX = maxOf(cropH * MARGIN_FRACTION, cropW * HORIZONTAL_LINE_MARGIN_FRACTION)
        val paddedW = cropW + padX * 2f
        val paddedH = cropH + padY * 2f

        val rawScaledW = ceil((paddedW / paddedH) * targetHeight.toFloat()).toInt().coerceAtLeast(1)
        val scaledW = rawScaledW.coerceIn(1, HandwritingEngineMetadata.MAX_INPUT_WIDTH)
        val tensorW = alignTensorWidth(scaledW)

        val minTargetDim = minOf(scaledW, targetHeight).toFloat()
        val strokeWidthPx = (minTargetDim * STROKE_WIDTH_RATIO).coerceIn(MIN_STROKE_WIDTH_PX, MAX_STROKE_WIDTH_PX)

        return HandwritingRasterPlan(
            cropLeft = cx - paddedW * 0.5f,
            cropTop = cy - paddedH * 0.5f,
            cropWidth = paddedW,
            cropHeight = paddedH,
            safeAspectRatio = safeAspect,
            scaledWidth = scaledW,
            tensorWidth = tensorW,
            targetHeight = targetHeight,
            strokeWidthAtTargetPx = strokeWidthPx
        )
    }

    /**
     * Rounds [scaledWidth] up to a multiple of `32` clamped within `[64, 960]`.
     */
    public fun alignTensorWidth(scaledWidth: Int): Int {
        val align = HandwritingEngineMetadata.WIDTH_ALIGNMENT
        val clamped = scaledWidth.coerceIn(1, HandwritingEngineMetadata.MAX_INPUT_WIDTH)
        val aligned = ((clamped + align - 1) / align) * align
        return aligned.coerceIn(HandwritingEngineMetadata.MIN_INPUT_WIDTH, HandwritingEngineMetadata.MAX_INPUT_WIDTH)
    }

    /**
     * Maps a normalized `[0..1]` sketch point into target raster coordinates `(x, y)` for a
     * surface of dimensions `renderWidth x renderHeight`.
     */
    public fun mapPointToRenderSpace(
        point: SketchPoint,
        plan: HandwritingRasterPlan,
        renderWidth: Float,
        renderHeight: Float
    ): Pair<Float, Float> {
        val isoX = point.x * plan.safeAspectRatio
        val isoY = point.y
        val rx = ((isoX - plan.cropLeft) / plan.cropWidth) * renderWidth
        val ry = ((isoY - plan.cropTop) / plan.cropHeight) * renderHeight
        return rx to ry
    }

    /**
     * Builds a PaddleX `RecResizeImg`-compliant `[1, 3, targetHeight, tensorWidth]` FLOAT32 NCHW
     * tensor from ARGB pixels (`scaledWidth * targetHeight`):
     * - Pixel range `[0 until scaledWidth]` is normalized `(gray / 255f - 0.5f) / 0.5f` (`[-1, +1]`)
     *   identically across B, G, R planes (monochrome black ink on opaque white background).
     * - Right-padding columns `[scaledWidth until tensorWidth]` are strictly `0.0f`.
     */
    public fun buildNormalizedNchwTensor(
        argbPixels: IntArray,
        scaledWidth: Int,
        tensorWidth: Int,
        targetHeight: Int = HandwritingEngineMetadata.INPUT_HEIGHT
    ): RasterizedHandwritingTensor {
        require(scaledWidth in 1..tensorWidth) {
            "Invalid scaledWidth=$scaledWidth for tensorWidth=$tensorWidth"
        }
        require(targetHeight > 0) { "Invalid targetHeight=$targetHeight" }
        require(argbPixels.size >= scaledWidth * targetHeight) {
            "Expected at least ${scaledWidth * targetHeight} ARGB pixels, got ${argbPixels.size}"
        }

        val planeSize = targetHeight * tensorWidth
        val tensor = FloatArray(3 * planeSize)
        val gOffset = planeSize
        val rOffset = planeSize * 2

        for (y in 0 until targetHeight) {
            val srcRow = y * scaledWidth
            val dstRow = y * tensorWidth
            for (x in 0 until scaledWidth) {
                val argb = argbPixels[srcRow + x]
                val r = (argb ushr 16) and 0xFF
                val g = (argb ushr 8) and 0xFF
                val b = argb and 0xFF
                val gray = (r * 299 + g * 587 + b * 114) / 1000f
                val norm = (gray / 255f - 0.5f) / 0.5f
                val idx = dstRow + x
                tensor[idx] = norm
                tensor[gOffset + idx] = norm
                tensor[rOffset + idx] = norm
            }
        }
        return RasterizedHandwritingTensor(
            data = tensor,
            height = targetHeight,
            width = tensorWidth,
            scaledWidth = scaledWidth
        )
    }

    private fun sanitizeAspectRatio(aspectRatio: Float): Float = if (aspectRatio.isFinite() && aspectRatio > 0.05f) {
        aspectRatio.coerceIn(0.25f, 6.0f)
    } else {
        DEFAULT_ASPECT_RATIO
    }

    private data class IsotropicBounds(
        val minX: Float,
        val maxX: Float,
        val minY: Float,
        val maxY: Float
    )

    private fun computeIsotropicBounds(strokes: List<SketchStroke>, safeAspect: Float): IsotropicBounds? {
        var minX = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var foundAny = false

        for (stroke in strokes) {
            for (pt in stroke.points) {
                if (!pt.x.isFinite() || !pt.y.isFinite()) continue
                val ix = pt.x * safeAspect
                val iy = pt.y
                if (ix < minX) minX = ix
                if (ix > maxX) maxX = ix
                if (iy < minY) minY = iy
                if (iy > maxY) maxY = iy
                foundAny = true
            }
        }
        return if (foundAny) IsotropicBounds(minX, maxX, minY, maxY) else null
    }
}
