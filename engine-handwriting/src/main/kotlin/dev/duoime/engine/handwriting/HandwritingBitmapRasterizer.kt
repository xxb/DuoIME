// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.handwriting

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import dev.duoime.core.sketch.SketchStroke
import dev.duoime.core.sketch.SketchTool

/**
 * Android bitmap rasterizer rendering strokes strictly as pure monochrome `#000000` ink on opaque
 * `#FFFFFF` background regardless of DuoIME theme or stroke color, supersampled at 2x and
 * downscaled cleanly to PP-OCRv5's `H=48` BGR/NCHW FLOAT32 tensor contract.
 */
public object HandwritingBitmapRasterizer {
    private const val SUPERSAMPLE_SCALE: Int = 2

    /**
     * Rasterizes [strokes] into a `[1, 3, 48, W]` FLOAT32 NCHW tensor, or returns `null` when no
     * drawable strokes exist.
     */
    public fun rasterize(strokes: List<SketchStroke>, aspectRatio: Float): RasterizedHandwritingTensor? {
        val drawable = HandwritingRasterMath.filterDrawableStrokes(strokes)
        val plan = HandwritingRasterMath.computePlan(drawable, aspectRatio) ?: return null

        val hiWidth = (plan.scaledWidth * SUPERSAMPLE_SCALE).coerceAtLeast(2)
        val hiHeight = (plan.targetHeight * SUPERSAMPLE_SCALE).coerceAtLeast(2)
        val hiBitmap = Bitmap.createBitmap(hiWidth, hiHeight, Bitmap.Config.ARGB_8888)
        var scaledBitmap: Bitmap? = null
        try {
            val canvas = Canvas(hiBitmap)
            canvas.drawColor(Color.WHITE)

            val strokeWidthHi = plan.strokeWidthAtTargetPx * SUPERSAMPLE_SCALE.toFloat()
            val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                strokeWidth = strokeWidthHi
            }
            val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                style = Paint.Style.FILL
            }

            drawAllStrokes(
                canvas = canvas,
                strokes = drawable,
                plan = plan,
                renderW = hiWidth.toFloat(),
                renderH = hiHeight.toFloat(),
                strokePaint = strokePaint,
                dotPaint = dotPaint
            )

            scaledBitmap = Bitmap.createScaledBitmap(hiBitmap, plan.scaledWidth, plan.targetHeight, true)
            val pixels = IntArray(plan.scaledWidth * plan.targetHeight)
            scaledBitmap.getPixels(pixels, 0, plan.scaledWidth, 0, 0, plan.scaledWidth, plan.targetHeight)
            return HandwritingRasterMath.buildNormalizedNchwTensor(
                argbPixels = pixels,
                scaledWidth = plan.scaledWidth,
                tensorWidth = plan.tensorWidth,
                targetHeight = plan.targetHeight
            )
        } finally {
            if (scaledBitmap != null && scaledBitmap !== hiBitmap) {
                scaledBitmap.recycle()
            }
            hiBitmap.recycle()
        }
    }

    @Suppress("LongParameterList")
    private fun drawAllStrokes(
        canvas: Canvas,
        strokes: List<SketchStroke>,
        plan: HandwritingRasterPlan,
        renderW: Float,
        renderH: Float,
        strokePaint: Paint,
        dotPaint: Paint
    ) {
        val dotRadius = strokePaint.strokeWidth * 0.55f
        for (stroke in strokes) {
            if (stroke.points.isEmpty()) continue
            when (stroke.tool) {
                SketchTool.PEN -> drawPenStroke(
                    canvas,
                    stroke,
                    plan,
                    renderW,
                    renderH,
                    strokePaint,
                    dotPaint,
                    dotRadius
                )
                SketchTool.ARROW -> drawArrowStroke(canvas, stroke, plan, renderW, renderH, strokePaint)
                SketchTool.ERASER,
                SketchTool.LASSO -> Unit
            }
        }
    }

    @Suppress("LongParameterList")
    private fun drawPenStroke(
        canvas: Canvas,
        stroke: SketchStroke,
        plan: HandwritingRasterPlan,
        renderW: Float,
        renderH: Float,
        strokePaint: Paint,
        dotPaint: Paint,
        dotRadius: Float
    ) {
        if (stroke.points.size == 1) {
            val (x, y) = HandwritingRasterMath.mapPointToRenderSpace(stroke.points[0], plan, renderW, renderH)
            canvas.drawCircle(x, y, dotRadius, dotPaint)
            return
        }
        val path = Path()
        val (x0, y0) = HandwritingRasterMath.mapPointToRenderSpace(stroke.points[0], plan, renderW, renderH)
        path.moveTo(x0, y0)
        var prevX = x0
        var prevY = y0
        for (idx in 1 until stroke.points.size) {
            val (cx, cy) = HandwritingRasterMath.mapPointToRenderSpace(stroke.points[idx], plan, renderW, renderH)
            path.quadTo(prevX, prevY, (prevX + cx) * 0.5f, (prevY + cy) * 0.5f)
            prevX = cx
            prevY = cy
        }
        path.lineTo(prevX, prevY)
        canvas.drawPath(path, strokePaint)
    }

    @Suppress("LongParameterList")
    private fun drawArrowStroke(
        canvas: Canvas,
        stroke: SketchStroke,
        plan: HandwritingRasterPlan,
        renderW: Float,
        renderH: Float,
        strokePaint: Paint
    ) {
        if (stroke.points.size < 2) return
        val (sx, sy) = HandwritingRasterMath.mapPointToRenderSpace(stroke.points.first(), plan, renderW, renderH)
        val (ex, ey) = HandwritingRasterMath.mapPointToRenderSpace(stroke.points.last(), plan, renderW, renderH)
        canvas.drawLine(sx, sy, ex, ey, strokePaint)
    }
}
