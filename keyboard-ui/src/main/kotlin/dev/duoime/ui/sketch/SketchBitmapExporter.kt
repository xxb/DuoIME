// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.sketch

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Build
import androidx.compose.ui.graphics.toArgb
import dev.duoime.core.sketch.SketchRect
import dev.duoime.core.sketch.SketchShapeKind
import dev.duoime.core.sketch.SketchStroke
import dev.duoime.core.sketch.SketchTool
import dev.duoime.ui.theme.DuoThemePreset
import java.io.ByteArrayOutputStream

/**
 * Immutable snapshot captured on the Main thread for off-Main-thread whiteboard PNG export.
 *
 * [backgroundBitmap] is a software [Bitmap] reference that must never be mutated or recycled by
 * the exporter while Compose may still render the matching `ImageBitmap`.
 */
public data class SketchExportSnapshot(
    public val strokes: List<SketchStroke>,
    public val backgroundBitmap: Bitmap?,
    public val aspectRatio: Float
) {
    public val isEmpty: Boolean
        get() = strokes.isEmpty() && backgroundBitmap == null
}

/**
 * Compressed PNG output produced off the Main thread by [SketchBitmapExporter].
 */
public class RenderedSketchPng(
    public val pngBytes: ByteArray,
    public val widthPx: Int,
    public val heightPx: Int
)

/**
 * Off-Main-thread pure-Android software [Bitmap] compositor for whiteboard PNG export.
 *
 * Mirrors [SketchCanvas] stroke geometry, color tokens, snapped shapes, and arrow heads against
 * the active [DuoThemePreset] or [DuoSketchPalette] (respecting [DuoSketchPalette.exportPalette])
 * while preserving aspect ratio and letterbox margin strokes.
 */
public object SketchBitmapExporter {
    public const val DEFAULT_MAX_EXPORT_DIM_PX: Int = MAX_EXPORT_DIM_PX

    internal fun computeExportStrokeWidthPx(contentRect: SketchRect, strokeWidthFraction: Float): Float {
        val baseDim = minOf(contentRect.width, contentRect.height).coerceAtLeast(1f)
        return (baseDim * strokeWidthFraction).coerceIn(2.5f, 12f)
    }

    public fun renderWhiteboardBitmap(
        snapshot: SketchExportSnapshot,
        themePreset: DuoThemePreset,
        maxDimPx: Int = DEFAULT_MAX_EXPORT_DIM_PX
    ): Bitmap? = renderWhiteboardBitmap(
        snapshot = snapshot,
        palette = themePreset.toSketchPalette(),
        maxDimPx = maxDimPx
    )

    public fun renderWhiteboardBitmap(
        snapshot: SketchExportSnapshot,
        palette: DuoSketchPalette,
        maxDimPx: Int = DEFAULT_MAX_EXPORT_DIM_PX
    ): Bitmap? {
        if (snapshot.isEmpty) return null
        val bg = snapshot.backgroundBitmap?.takeUnless { it.isRecycled }
        if (snapshot.strokes.isEmpty() && bg == null) return null

        val layout = computeSketchExportLayout(
            strokes = snapshot.strokes,
            bgWidth = bg?.width,
            bgHeight = bg?.height,
            fallbackAspect = snapshot.aspectRatio,
            maxDimPx = maxDimPx
        )
        val exportPalette = palette.resolvedExportPalette()
        val output = Bitmap.createBitmap(layout.widthPx, layout.heightPx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        canvas.drawColor(exportPalette.canvasBackground.toArgb())

        if (bg != null) {
            drawBackgroundBitmap(canvas, bg, layout.contentRect)
        }
        for (stroke in snapshot.strokes) {
            drawStroke(canvas, stroke, layout.contentRect, exportPalette)
        }
        return output
    }

    public fun renderWhiteboardPng(
        snapshot: SketchExportSnapshot,
        themePreset: DuoThemePreset,
        maxDimPx: Int = DEFAULT_MAX_EXPORT_DIM_PX
    ): RenderedSketchPng? = renderWhiteboardPng(
        snapshot = snapshot,
        palette = themePreset.toSketchPalette(),
        maxDimPx = maxDimPx
    )

    public fun renderWhiteboardPng(
        snapshot: SketchExportSnapshot,
        palette: DuoSketchPalette,
        maxDimPx: Int = DEFAULT_MAX_EXPORT_DIM_PX
    ): RenderedSketchPng? {
        val bitmap = renderWhiteboardBitmap(snapshot, palette, maxDimPx) ?: return null
        return try {
            val width = bitmap.width
            val height = bitmap.height
            val baos = ByteArrayOutputStream(DEFAULT_PNG_BUFFER_BYTES)
            val compressed = bitmap.compress(Bitmap.CompressFormat.PNG, 100, baos)
            if (!compressed) return null
            RenderedSketchPng(
                pngBytes = baos.toByteArray(),
                widthPx = width,
                heightPx = height
            )
        } finally {
            bitmap.recycle()
        }
    }

    /** Renders [snapshot] off the Main thread directly into an in-process PNG [ByteArray]. */
    public fun renderWhiteboardPngBytes(
        snapshot: SketchExportSnapshot,
        themePreset: DuoThemePreset,
        maxDimPx: Int = DEFAULT_MAX_EXPORT_DIM_PX
    ): ByteArray? = renderWhiteboardPng(snapshot, themePreset, maxDimPx)?.pngBytes

    /** Renders [snapshot] off the Main thread directly into an in-process PNG [ByteArray]. */
    public fun renderWhiteboardPngBytes(
        snapshot: SketchExportSnapshot,
        palette: DuoSketchPalette,
        maxDimPx: Int = DEFAULT_MAX_EXPORT_DIM_PX
    ): ByteArray? = renderWhiteboardPng(snapshot, palette, maxDimPx)?.pngBytes

    /** Captures [boardState.exportSnapshot] and renders it directly into a PNG [ByteArray]. */
    public fun exportBoardPngBytes(
        boardState: SketchBoardState,
        themePreset: DuoThemePreset,
        maxDimPx: Int = DEFAULT_MAX_EXPORT_DIM_PX
    ): ByteArray? = renderWhiteboardPngBytes(boardState.exportSnapshot(), themePreset, maxDimPx)

    /** Captures [boardState.exportSnapshot] and renders it directly into a PNG [ByteArray]. */
    public fun exportBoardPngBytes(
        boardState: SketchBoardState,
        palette: DuoSketchPalette,
        maxDimPx: Int = DEFAULT_MAX_EXPORT_DIM_PX
    ): ByteArray? = renderWhiteboardPngBytes(boardState.exportSnapshot(), palette, maxDimPx)

    private fun drawBackgroundBitmap(canvas: Canvas, bg: Bitmap, contentRect: SketchRect) {
        val isHardware = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && bg.config == Bitmap.Config.HARDWARE
        val softwareCopy = if (isHardware) bg.copy(Bitmap.Config.ARGB_8888, false) else null
        val drawable = softwareCopy ?: bg
        try {
            val dst = RectF(contentRect.left, contentRect.top, contentRect.right, contentRect.bottom)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(drawable, null, dst, paint)
        } finally {
            softwareCopy?.recycle()
        }
    }

    private fun drawStroke(canvas: Canvas, stroke: SketchStroke, contentRect: SketchRect, palette: DuoSketchPalette) {
        if (stroke.points.isEmpty()) return
        val widthPx = computeExportStrokeWidthPx(contentRect, stroke.strokeWidthFraction)
        val colorArgb = palette.colorFor(stroke.colorId).toArgb()
        when (stroke.tool) {
            SketchTool.PEN -> drawPenStroke(canvas, stroke, contentRect, colorArgb, widthPx)
            SketchTool.ARROW -> drawArrowStroke(canvas, stroke, contentRect, colorArgb, widthPx)
            SketchTool.ERASER,
            SketchTool.LASSO -> Unit
        }
    }

    private fun drawPenStroke(
        canvas: Canvas,
        stroke: SketchStroke,
        contentRect: SketchRect,
        colorArgb: Int,
        widthPx: Float
    ) {
        if (stroke.points.size == 1) {
            val (cx, cy) = normalizedToViewportPoint(stroke.points[0], contentRect)
            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = colorArgb
                style = Paint.Style.FILL
            }
            canvas.drawCircle(cx, cy, widthPx * 0.55f, fillPaint)
            return
        }
        val paint = createStrokePaint(colorArgb, widthPx)
        if (stroke.shapeKind == SketchShapeKind.LINE) {
            val (sx, sy) = normalizedToViewportPoint(stroke.points.first(), contentRect)
            val (ex, ey) = normalizedToViewportPoint(stroke.points.last(), contentRect)
            canvas.drawLine(sx, sy, ex, ey, paint)
            return
        }
        val path = buildAndroidPenPath(stroke, contentRect)
        canvas.drawPath(path, paint)
    }

    private fun drawArrowStroke(
        canvas: Canvas,
        stroke: SketchStroke,
        contentRect: SketchRect,
        colorArgb: Int,
        widthPx: Float
    ) {
        if (stroke.points.size < 2) return
        val paint = createStrokePaint(colorArgb, widthPx)
        val (sx, sy) = normalizedToViewportPoint(stroke.points.first(), contentRect)
        val (ex, ey) = normalizedToViewportPoint(stroke.points.last(), contentRect)
        canvas.drawLine(sx, sy, ex, ey, paint)
        val headLen = (widthPx * 4.5f).coerceIn(12f, 36f)
        computeArrowHeadGeometry(sx, sy, ex, ey, headLengthPx = headLen)?.let { head ->
            canvas.drawLine(ex, ey, head.wing1X, head.wing1Y, paint)
            canvas.drawLine(ex, ey, head.wing2X, head.wing2Y, paint)
        }
    }

    private fun buildAndroidPenPath(stroke: SketchStroke, contentRect: SketchRect): Path {
        val path = Path()
        val (x0, y0) = normalizedToViewportPoint(stroke.points[0], contentRect)
        path.moveTo(x0, y0)
        if (stroke.shapeKind != null && stroke.points.size >= 3) {
            for (idx in 1 until stroke.points.size) {
                val (cx, cy) = normalizedToViewportPoint(stroke.points[idx], contentRect)
                path.lineTo(cx, cy)
            }
            path.close()
        } else {
            var prevX = x0
            var prevY = y0
            for (idx in 1 until stroke.points.size) {
                val (cx, cy) = normalizedToViewportPoint(stroke.points[idx], contentRect)
                path.quadTo(prevX, prevY, (prevX + cx) * 0.5f, (prevY + cy) * 0.5f)
                prevX = cx
                prevY = cy
            }
            path.lineTo(prevX, prevY)
        }
        return path
    }

    private fun createStrokePaint(colorArgb: Int, widthPx: Float): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colorArgb
        style = Paint.Style.STROKE
        strokeWidth = widthPx
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private const val DEFAULT_PNG_BUFFER_BYTES: Int = 64 * 1024
}
