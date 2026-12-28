/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 ShellDeck Contributors
 * Adapted for DuoIME
 */
package dev.duoime.ui.sketch

import dev.duoime.core.sketch.ArrowHeadGeometry
import dev.duoime.core.sketch.SketchPoint
import dev.duoime.core.sketch.SketchRect
import dev.duoime.core.sketch.SketchStroke
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

internal const val MAX_DECODED_IMAGE_DIM_PX = 1600
internal const val MAX_EXPORT_DIM_PX = 1280
internal const val DEFAULT_SKETCH_ASPECT = 1.6f
internal const val IMAGE_PAD_FRACTION = 0.04f

internal data class ExifTransformSpec(
    val rotationDegrees: Float = 0f,
    val flipHorizontal: Boolean = false,
    val flipVertical: Boolean = false
) {
    val isIdentity: Boolean
        get() = rotationDegrees == 0f && !flipHorizontal && !flipVertical
}

internal data class SketchExportLayout(
    val widthPx: Int,
    val heightPx: Int,
    val contentRect: SketchRect
)

private data class NormStrokeBounds(
    val minX: Float,
    val maxX: Float,
    val minY: Float,
    val maxY: Float,
    val hasOutOfBounds: Boolean
)

internal fun computeBitmapInSampleSize(srcWidth: Int, srcHeight: Int, maxDimPx: Int = MAX_DECODED_IMAGE_DIM_PX): Int {
    if (srcWidth <= 0 || srcHeight <= 0 || maxDimPx <= 0) return 1
    var sampleSize = 1
    var sampledW = srcWidth
    var sampledH = srcHeight
    while (maxOf(sampledW, sampledH) > maxDimPx) {
        sampleSize *= 2
        sampledW = srcWidth / sampleSize
        sampledH = srcHeight / sampleSize
    }
    return sampleSize.coerceAtLeast(1)
}

internal fun computeScaledDimensions(srcWidth: Int, srcHeight: Int, maxDimPx: Int): Pair<Int, Int> {
    if (srcWidth <= 0 || srcHeight <= 0 || maxDimPx <= 0) return 1 to 1
    val longEdge = maxOf(srcWidth, srcHeight)
    if (longEdge <= maxDimPx) return srcWidth to srcHeight
    val scale = maxDimPx.toFloat() / longEdge.toFloat()
    val w = (srcWidth * scale).roundToInt().coerceIn(1, maxDimPx)
    val h = (srcHeight * scale).roundToInt().coerceIn(1, maxDimPx)
    return w to h
}

internal fun computeExportCanvasDimensions(
    bgWidth: Int?,
    bgHeight: Int?,
    fallbackAspect: Float = DEFAULT_SKETCH_ASPECT,
    maxDimPx: Int = MAX_EXPORT_DIM_PX
): Pair<Int, Int> {
    val safeMax = maxDimPx.coerceAtLeast(320)
    val aspect = when {
        bgWidth != null && bgHeight != null && bgWidth > 0 && bgHeight > 0 ->
            (bgWidth.toFloat() / bgHeight.toFloat()).coerceIn(0.45f, 2.25f)
        fallbackAspect.isFinite() && fallbackAspect > 0f -> fallbackAspect.coerceIn(0.55f, 2.0f)
        else -> DEFAULT_SKETCH_ASPECT
    }
    return if (aspect >= 1f) {
        safeMax to (safeMax / aspect).roundToInt().coerceIn(320, safeMax)
    } else {
        (safeMax * aspect).roundToInt().coerceIn(320, safeMax) to safeMax
    }
}

private const val EXIF_ORIENTATION_FLIP_HORIZONTAL: Int = 2
private const val EXIF_ORIENTATION_ROTATE_180: Int = 3
private const val EXIF_ORIENTATION_FLIP_VERTICAL: Int = 4
private const val EXIF_ORIENTATION_TRANSPOSE: Int = 5
private const val EXIF_ORIENTATION_ROTATE_90: Int = 6
private const val EXIF_ORIENTATION_TRANSVERSE: Int = 7
private const val EXIF_ORIENTATION_ROTATE_270: Int = 8

internal fun resolveExifTransformSpec(orientation: Int): ExifTransformSpec = when (orientation) {
    EXIF_ORIENTATION_FLIP_HORIZONTAL -> ExifTransformSpec(flipHorizontal = true)
    EXIF_ORIENTATION_ROTATE_180 -> ExifTransformSpec(rotationDegrees = 180f)
    EXIF_ORIENTATION_FLIP_VERTICAL -> ExifTransformSpec(flipVertical = true)
    EXIF_ORIENTATION_TRANSPOSE -> ExifTransformSpec(rotationDegrees = 270f, flipHorizontal = true)
    EXIF_ORIENTATION_ROTATE_90 -> ExifTransformSpec(rotationDegrees = 90f)
    EXIF_ORIENTATION_TRANSVERSE -> ExifTransformSpec(rotationDegrees = 90f, flipHorizontal = true)
    EXIF_ORIENTATION_ROTATE_270 -> ExifTransformSpec(rotationDegrees = 270f)
    else -> ExifTransformSpec()
}

/**
 * Computes export PNG dimensions and content rect that include `[0, 1] x [0, 1]` (the background
 * image or default canvas) plus any strokes drawn into letterbox margins outside `[0, 1]`,
 * preserving undistorted square-pixel aspect ratio within [maxDimPx].
 */
internal fun computeSketchExportLayout(
    strokes: List<SketchStroke>,
    bgWidth: Int?,
    bgHeight: Int?,
    fallbackAspect: Float = DEFAULT_SKETCH_ASPECT,
    maxDimPx: Int = MAX_EXPORT_DIM_PX
): SketchExportLayout {
    val safeMax = maxDimPx.coerceAtLeast(320)
    val hasBg = bgWidth != null && bgHeight != null && bgWidth > 0 && bgHeight > 0
    val unitW = resolveExportUnitWidth(hasBg, bgWidth, bgHeight, fallbackAspect)
    val bounds = collectNormStrokeBounds(strokes)
    val padFrac = when {
        bounds.hasOutOfBounds -> 0.04f
        hasBg -> IMAGE_PAD_FRACTION
        else -> 0.02f
    }
    val rawWorldW = (bounds.maxX - bounds.minX) * unitW
    val rawWorldH = bounds.maxY - bounds.minY
    val worldPad = padFrac * maxOf(rawWorldW, rawWorldH)
    var boundMinX = bounds.minX - worldPad / unitW
    var boundMaxX = bounds.maxX + worldPad / unitW
    var boundMinY = bounds.minY - worldPad
    var boundMaxY = bounds.maxY + worldPad
    var worldW = (boundMaxX - boundMinX) * unitW
    var worldH = boundMaxY - boundMinY

    val exportAspect = worldW / worldH
    if (exportAspect < 0.35f) {
        val targetW = worldH * 0.35f
        val extraNx = ((targetW - worldW) / unitW) * 0.5f
        boundMinX -= extraNx
        boundMaxX += extraNx
        worldW = targetW
    } else if (exportAspect > 2.85f) {
        val targetH = worldW / 2.85f
        val extraNy = (targetH - worldH) * 0.5f
        boundMinY -= extraNy
        boundMaxY += extraNy
        worldH = targetH
    }

    val scale = safeMax.toFloat() / maxOf(worldW, worldH)
    val outW = (worldW * scale).roundToInt().coerceIn(1, safeMax)
    val outH = (worldH * scale).roundToInt().coerceIn(1, safeMax)
    return SketchExportLayout(
        widthPx = outW,
        heightPx = outH,
        contentRect = SketchRect(
            left = (0f - boundMinX) * unitW * scale,
            top = (0f - boundMinY) * scale,
            width = unitW * scale,
            height = scale
        )
    )
}

private fun resolveExportUnitWidth(hasBg: Boolean, bgWidth: Int?, bgHeight: Int?, fallbackAspect: Float): Float = when {
    hasBg -> bgWidth!!.toFloat() / bgHeight!!.toFloat()
    fallbackAspect.isFinite() && fallbackAspect > 0f -> fallbackAspect
    else -> DEFAULT_SKETCH_ASPECT
}

private fun collectNormStrokeBounds(strokes: List<SketchStroke>): NormStrokeBounds {
    var minX = 0f
    var maxX = 1f
    var minY = 0f
    var maxY = 1f
    var hasOut = false
    for (stroke in strokes) {
        for (pt in stroke.points) {
            if (!pt.x.isFinite() || !pt.y.isFinite()) continue
            if (pt.x < 0f || pt.x > 1f || pt.y < 0f || pt.y > 1f) {
                hasOut = true
            }
            if (pt.x < minX) minX = pt.x
            if (pt.x > maxX) maxX = pt.x
            if (pt.y < minY) minY = pt.y
            if (pt.y > maxY) maxY = pt.y
        }
    }
    return NormStrokeBounds(minX, maxX, minY, maxY, hasOut)
}

@Suppress("LongParameterList")
internal fun computeSketchContentRect(
    viewportW: Float,
    viewportH: Float,
    imageWidth: Int?,
    imageHeight: Int?,
    padFraction: Float = IMAGE_PAD_FRACTION,
    fallbackAspect: Float? = null
): SketchRect {
    if (!viewportW.isFinite() || !viewportH.isFinite() || viewportW <= 0f || viewportH <= 0f) {
        return SketchRect(0f, 0f, 0f, 0f)
    }
    val hasImage = imageWidth != null && imageHeight != null && imageWidth > 0 && imageHeight > 0
    val contentAspect = when {
        hasImage -> imageWidth!!.toFloat() / imageHeight!!.toFloat()
        fallbackAspect != null && fallbackAspect.isFinite() && fallbackAspect > 0f -> fallbackAspect
        else -> return SketchRect(0f, 0f, viewportW, viewportH)
    }
    val safePad = padFraction.coerceIn(0f, 0.25f)
    val availW = (viewportW * (1f - 2f * safePad)).coerceAtLeast(1f)
    val availH = (viewportH * (1f - 2f * safePad)).coerceAtLeast(1f)
    val availAspect = availW / availH
    val drawW: Float
    val drawH: Float
    if (contentAspect >= availAspect) {
        drawW = availW
        drawH = availW / contentAspect
    } else {
        drawH = availH
        drawW = availH * contentAspect
    }
    return SketchRect(
        left = (viewportW - drawW) * 0.5f,
        top = (viewportH - drawH) * 0.5f,
        width = drawW,
        height = drawH
    )
}

internal fun resolveLiveSketchContentRect(
    viewportW: Float,
    viewportH: Float,
    imageWidth: Int?,
    imageHeight: Int?,
    lockedBlankAspect: Float?
): SketchRect {
    val hasImage = imageWidth != null && imageHeight != null && imageWidth > 0 && imageHeight > 0
    val fallbackAspect = if (!hasImage) {
        lockedBlankAspect?.takeIf { it.isFinite() && it > 0f }
            ?: (viewportW / viewportH).takeIf { it.isFinite() && it > 0f }
    } else {
        null
    }
    return computeSketchContentRect(
        viewportW = viewportW,
        viewportH = viewportH,
        imageWidth = imageWidth,
        imageHeight = imageHeight,
        padFraction = if (hasImage) IMAGE_PAD_FRACTION else 0f,
        fallbackAspect = fallbackAspect
    )
}

internal fun viewportToNormalizedPoint(
    px: Float,
    py: Float,
    contentRect: SketchRect,
    viewportW: Float,
    viewportH: Float
): SketchPoint {
    val safeX = if (px.isFinite()) px.coerceIn(0f, viewportW.coerceAtLeast(1f)) else 0f
    val safeY = if (py.isFinite()) py.coerceIn(0f, viewportH.coerceAtLeast(1f)) else 0f
    val rectW = contentRect.width.coerceAtLeast(1f)
    val rectH = contentRect.height.coerceAtLeast(1f)
    return SketchPoint(
        x = (safeX - contentRect.left) / rectW,
        y = (safeY - contentRect.top) / rectH
    )
}

internal fun normalizedToViewportPoint(point: SketchPoint, contentRect: SketchRect): Pair<Float, Float> {
    val x = contentRect.left + point.x * contentRect.width
    val y = contentRect.top + point.y * contentRect.height
    return x to y
}

@Suppress("LongParameterList")
internal fun computeArrowHeadGeometry(
    startX: Float,
    startY: Float,
    endX: Float,
    endY: Float,
    headLengthPx: Float = 24f,
    headAngleDeg: Double = 28.0
): ArrowHeadGeometry? {
    if (!startX.isFinite() || !startY.isFinite() || !endX.isFinite() || !endY.isFinite()) {
        return null
    }
    val dx = endX - startX
    val dy = endY - startY
    val len = hypot(dx, dy)
    if (!len.isFinite() || len < 1f) return null
    val effectiveHeadLen = minOf(headLengthPx.coerceAtLeast(4f), len * 0.45f).coerceAtLeast(5f)
    val angle = atan2(dy.toDouble(), dx.toDouble())
    val rad = dev.duoime.ui.util.degreesToRadians(headAngleDeg)
    val wing1X = endX - (effectiveHeadLen * cos(angle - rad)).toFloat()
    val wing1Y = endY - (effectiveHeadLen * sin(angle - rad)).toFloat()
    val wing2X = endX - (effectiveHeadLen * cos(angle + rad)).toFloat()
    val wing2Y = endY - (effectiveHeadLen * sin(angle + rad)).toFloat()
    return ArrowHeadGeometry(wing1X, wing1Y, wing2X, wing2Y)
}
