/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 ShellDeck Contributors
 * Adapted for DuoIME
 */
package dev.duoime.ui.sketch

import dev.duoime.core.sketch.RecognizedSketchShape
import dev.duoime.core.sketch.SketchPoint
import dev.duoime.core.sketch.SketchShapeKind
import dev.duoime.core.sketch.SketchStroke
import dev.duoime.core.sketch.SketchTool
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

internal const val DEFAULT_ERASER_RADIUS_NORM = 0.032f

private const val MIN_SHAPE_POINTS = 5
private const val MIN_VISUAL_STROKE_LENGTH = 0.07f
private const val LINE_CHORD_TO_PATH_MIN = 0.92f
private const val LINE_PERP_TO_CHORD_MAX = 0.055f
private const val LINE_SNAP_ANGLE_DEG = 5.0
private const val CLOSED_MIN_BBOX_SPAN = 0.04f
private const val CLOSED_GAP_MIN = 0.06f
private const val CLOSED_GAP_DIAG_RATIO = 0.24f
private const val CLOSED_MIN_ISOPERIMETRIC = 0.20f
private const val CIRCLE_MIN_ISOPERIMETRIC = 0.45f
private const val CIRCLE_RESAMPLE_COUNT = 64
private const val CIRCLE_OUTPUT_POINTS = 48
private const val CIRCLE_RADIAL_RESIDUAL_MAX = 0.20f
private const val CIRCLE_MAX_RADIAL_RESIDUAL = 0.42f
private const val CIRCLE_CONFIDENT_MEAN_RESIDUAL = 0.11f
private const val CIRCLE_CONFIDENT_MAX_RESIDUAL = 0.23f
private const val CIRCLE_EQUALIZE_RATIO_MIN = 0.80f
private const val CIRCLE_EQUALIZE_RATIO_MAX = 1.25f
private const val CIRCLE_ASPECT_LIMIT = 2.6f
private const val CIRCLE_SHARP_CORNER_DEG = 118f
private const val RDP_DIAG_EPSILON_RATIO = 0.048f
private const val COLLINEAR_MERGE_DEG = 158f
private const val RECT_SNAP_AXIS_DEG = 12f
private const val RECT_MIN_EDGE_ABS = 0.03f
private const val RECT_MIN_EDGE_RATIO = 0.09f
private const val RECT_MIN_ANGLE_DEG = 65f
private const val RECT_MAX_ANGLE_DEG = 115f
private const val RECT_OPPOSITE_EDGE_MIN_RATIO = 0.78f
private const val RECT_PRE_SNAP_MAX_DIST_RATIO = 0.16f
private const val RECT_PRE_SNAP_MEAN_DIST_RATIO = 0.08f
private const val RECT_POST_SNAP_MAX_DIST_RATIO = 0.12f
private const val RECT_POST_SNAP_MEAN_DIST_RATIO = 0.06f
private const val TRIANGLE_MIN_EDGE_RATIO = 0.14f
private const val TRIANGLE_MIN_ANGLE_DEG = 15f
private const val TRIANGLE_MAX_ANGLE_DEG = 150f
private const val TRIANGLE_MAX_DIST_RATIO = 0.14f
private const val TRIANGLE_MEAN_DIST_RATIO = 0.068f
private const val TRIANGLE_MIN_HULL_AREA_RATIO = 0.78f
private const val TRIANGLE_MIN_LOOP_AREA_RATIO = 0.62f
private const val TRIANGLE_MAX_LOOP_AREA_RATIO = 1.30f
private const val MAX_HULL_VERTICES_FOR_EXACT_TRIANGLE = 28
private val TRIANGLE_PROGRESSIVE_RDP_RATIOS = floatArrayOf(0.055f, 0.072f, 0.090f, 0.108f, 0.120f)
private const val QUAD_GUARD_RDP_EPSILON_RATIO = 0.028f
private const val QUAD_GUARD_MAX_RDP_CORNERS = 8
private const val QUAD_MIN_EDGE_ABS = 0.025f
private const val QUAD_MIN_EDGE_RATIO = 0.08f
private const val QUAD_MIN_ANGLE_DEG = 20f
private const val QUAD_MAX_ANGLE_DEG = 152f
private const val QUAD_EDGE_SUPPORT_DIAG_RATIO = 0.035f
private const val QUAD_EDGE_SUPPORT_EDGE_RATIO = 0.30f
private const val QUAD_MAX_DIST_RATIO = 0.055f
private const val QUAD_MEAN_DIST_RATIO = 0.028f
private const val QUAD_TRI_MIN_MAX_DIST_RATIO = 0.045f
private const val QUAD_TRI_IMPROVEMENT_FACTOR = 1.75f
private const val QUAD_TRI_MIN_DELTA_RATIO = 0.032f
private const val TRAPEZOID_BEAT_TRI_MAX_DIST_RATIO = 0.070f
private const val TRAPEZOID_BEAT_TRI_MEAN_DIST_RATIO = 0.035f
private const val TRAPEZOID_MAX_ANGLE_DEG = 155f
private const val TRAPEZOID_PRE_SNAP_MAX_DIST_RATIO = 0.10f
private const val TRAPEZOID_PRE_SNAP_MEAN_DIST_RATIO = 0.05f
private const val TRAPEZOID_POST_SNAP_MAX_DIST_RATIO = 0.13f
private const val TRAPEZOID_POST_SNAP_MEAN_DIST_RATIO = 0.065f
private const val TRAPEZOID_BASE_PARALLEL_MAX_DEG = 22f
private const val TRAPEZOID_MIN_BASE_RATIO = 0.08f
private const val TRAPEZOID_MAX_BASE_RATIO = 0.78f
private const val TRAPEZOID_MIN_LEG_CONVERGENCE_DEG = 8f
private const val TRAPEZOID_MIN_HEIGHT_ABS = 0.03f
private const val TRAPEZOID_MIN_HEIGHT_RATIO = 0.14f
private const val TRAPEZOID_ISOSCELES_TOL_RATIO = 0.06f
private const val TRAPEZOID_RIGHT_LEG_TOL_RATIO = 0.07f
private val TAN_RECT_SNAP_AXIS_DEG = tan(dev.duoime.ui.util.degreesToRadians(RECT_SNAP_AXIS_DEG.toDouble())).toFloat()
private const val LASSO_FALLBACK_MIN_POINTS = 4
private const val LASSO_FALLBACK_MIN_PERIMETER = 0.06f
private const val LASSO_SUBDIVIDE_MAX_STEP = 0.04f

internal fun recognizeGeometricShape(
    points: List<SketchPoint>,
    aspect: Float = DEFAULT_SKETCH_ASPECT
): RecognizedSketchShape? = ShapeRecognizer.recognize(points, aspect)

internal fun resolveEraserCursorRadiusPx(
    contentWidthPx: Float,
    contentHeightPx: Float,
    radiusNorm: Float = DEFAULT_ERASER_RADIUS_NORM
): Float = (minOf(contentWidthPx, contentHeightPx) * radiusNorm).coerceIn(8f, 36f)

@Suppress("LongParameterList")
internal fun findStrokeIndicesHitByEraser(
    strokes: List<SketchStroke>,
    p0: SketchPoint,
    p1: SketchPoint,
    radiusNorm: Float = DEFAULT_ERASER_RADIUS_NORM,
    contentWidthPx: Float = 0f,
    contentHeightPx: Float = 0f
): Set<Int> {
    if (!isFinitePt(p0) || !isFinitePt(p1)) return emptySet()
    val hasViewport = contentWidthPx.isFinite() &&
        contentHeightPx.isFinite() &&
        contentWidthPx > 0f &&
        contentHeightPx > 0f
    val scaleX: Float
    val scaleY: Float
    val effectiveRadius: Float
    if (hasViewport) {
        val minDim = minOf(contentWidthPx, contentHeightPx)
        scaleX = contentWidthPx / minDim
        scaleY = contentHeightPx / minDim
        effectiveRadius = resolveEraserCursorRadiusPx(contentWidthPx, contentHeightPx, radiusNorm) / minDim
    } else {
        scaleX = 1f
        scaleY = 1f
        effectiveRadius = radiusNorm.coerceAtLeast(0.004f)
    }
    val sp0 = SketchPoint(p0.x * scaleX, p0.y * scaleY)
    val sp1 = SketchPoint(p1.x * scaleX, p1.y * scaleY)
    val hitIndices = LinkedHashSet<Int>()
    for (idx in strokes.indices) {
        if (isStrokeHitBySegment(strokes[idx], sp0, sp1, effectiveRadius, scaleX, scaleY)) {
            hitIndices.add(idx)
        }
    }
    return hitIndices
}

internal fun findStrokeIndicesInsideLasso(
    strokes: List<SketchStroke>,
    lassoPoints: List<SketchPoint>,
    contentWidthPx: Float = 0f,
    contentHeightPx: Float = 0f
): Set<Int> {
    val cleanLasso = lassoPoints.filter(::isFinitePt)
    if (cleanLasso.isEmpty()) return emptySet()

    val perimeter = closedPolylineLength(cleanLasso)
    if (cleanLasso.size < LASSO_FALLBACK_MIN_POINTS || perimeter < LASSO_FALLBACK_MIN_PERIMETER) {
        val cx = cleanLasso.sumOf { it.x.toDouble() }.toFloat() / cleanLasso.size
        val cy = cleanLasso.sumOf { it.y.toDouble() }.toFloat() / cleanLasso.size
        val centroid = SketchPoint(cx, cy)
        return findStrokeIndicesHitByEraser(
            strokes = strokes,
            p0 = centroid,
            p1 = centroid,
            radiusNorm = DEFAULT_ERASER_RADIUS_NORM,
            contentWidthPx = contentWidthPx,
            contentHeightPx = contentHeightPx
        )
    }

    val hitIndices = LinkedHashSet<Int>()
    for (idx in strokes.indices) {
        if (isStrokeMostlyInsidePolygon(strokes[idx], cleanLasso)) {
            hitIndices.add(idx)
        }
    }
    return hitIndices
}

private data class Vec2(val x: Float, val y: Float)

private data class CircleFit(
    val shape: RecognizedSketchShape,
    val meanResidual: Float,
    val maxResidual: Float
)

private data class TriangleValidationContext(
    val body: List<Vec2>,
    val bboxDiag: Float,
    val hullArea: Float,
    val loopArea: Float
)

private data class EdgeFitError(
    val maxDist: Float,
    val meanDist: Float
)

private data class TrapezoidBasePair(
    val b0Start: Vec2,
    val b0End: Vec2,
    val b1Start: Vec2,
    val b1End: Vec2,
    val baseAngleDeg: Float
)

private data class TrapezoidCandidateFit(
    val corners: List<Vec2>,
    val preMaxDist: Float,
    val preMeanDist: Float,
    val postMeanDist: Float
)

private data class TriangleRecognition(
    val shape: RecognizedSketchShape,
    val minMaxDist: Float
)

private data class TrapezoidUvFrame(
    val u: Vec2,
    val v: Vec2,
    val v0: Float,
    val v1: Float
)

private data class TrapezoidBaseSpan(
    val u0a: Float,
    val u0b: Float,
    val u1a: Float,
    val u1b: Float
)

private data class WorldBounds(
    val minX: Float,
    val maxX: Float,
    val minY: Float,
    val maxY: Float
) {
    val width: Float get() = maxX - minX
    val height: Float get() = maxY - minY
    val diag: Float get() = hypot(width, height)
}

private data class ClosureTrimContext(
    val world: List<Vec2>,
    val cumLen: FloatArray,
    val diag: Float,
    val maxPrefixArc: Float,
    val maxSuffixArc: Float,
    val maxTotalArc: Float
) {
    val pathLen: Float get() = cumLen.last()
}

private fun sanitizeSceneAspect(rawAspect: Float): Float = if (rawAspect.isFinite() && rawAspect > 0.05f) {
    rawAspect.coerceIn(0.25f, 4.0f)
} else {
    DEFAULT_SKETCH_ASPECT
}

private fun closedPolylineLength(points: List<SketchPoint>): Float {
    if (points.size < 2) return 0f
    var sum = 0f
    for (i in points.indices) {
        val a = points[i]
        val b = points[(i + 1) % points.size]
        sum += hypot(b.x - a.x, b.y - a.y)
    }
    return sum
}

private fun isFinitePt(pt: SketchPoint): Boolean = pt.x.isFinite() && pt.y.isFinite()

@Suppress("LongParameterList")
private fun isStrokeHitBySegment(
    stroke: SketchStroke,
    p0: SketchPoint,
    p1: SketchPoint,
    radius: Float,
    scaleX: Float = 1f,
    scaleY: Float = 1f
): Boolean {
    val pts = stroke.points.filter(::isFinitePt).map { pt ->
        if (scaleX == 1f && scaleY == 1f) pt else SketchPoint(pt.x * scaleX, pt.y * scaleY)
    }
    if (pts.isEmpty()) return false
    if (pts.size == 1) {
        return pointToSegmentDist(pts[0], p0, p1) <= radius
    }
    if (stroke.tool == SketchTool.ARROW) {
        return segmentToSegmentDistance(pts.first(), pts.last(), p0, p1) <= radius
    }
    return (0 until pts.lastIndex).any { i ->
        segmentToSegmentDistance(pts[i], pts[i + 1], p0, p1) <= radius
    }
}

private fun isStrokeMostlyInsidePolygon(stroke: SketchStroke, polygon: List<SketchPoint>): Boolean {
    val samples = sampleStrokePointsForLasso(stroke)
    if (samples.isEmpty()) return false
    var insideCount = 0
    for (pt in samples) {
        if (isPointInPolygon(pt, polygon)) {
            insideCount += 1
        }
    }
    return insideCount * 2 >= samples.size
}

private fun sampleStrokePointsForLasso(stroke: SketchStroke): List<SketchPoint> {
    val raw = stroke.points.filter(::isFinitePt)
    if (raw.size <= 1) return raw
    val effectivePts = if (stroke.tool == SketchTool.ARROW) listOf(raw.first(), raw.last()) else raw
    val samples = ArrayList<SketchPoint>(effectivePts.size * 2)
    samples.add(effectivePts[0])
    val isClosedLoop = effectivePts.size > 2 &&
        hypot(effectivePts.last().x - effectivePts.first().x, effectivePts.last().y - effectivePts.first().y) < 1e-4f
    for (i in 0 until effectivePts.lastIndex) {
        appendSubdividedSegment(
            samples = samples,
            a = effectivePts[i],
            b = effectivePts[i + 1],
            skipEndpoint = isClosedLoop && i == effectivePts.lastIndex - 1
        )
    }
    return samples
}

private fun appendSubdividedSegment(
    samples: MutableList<SketchPoint>,
    a: SketchPoint,
    b: SketchPoint,
    skipEndpoint: Boolean
) {
    val segLen = hypot(b.x - a.x, b.y - a.y)
    val steps = max(2, (segLen / LASSO_SUBDIVIDE_MAX_STEP).roundToInt().coerceAtMost(12))
    for (s in 1 until steps) {
        val t = s.toFloat() / steps.toFloat()
        samples.add(SketchPoint(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t))
    }
    if (!skipEndpoint) {
        samples.add(b)
    }
}

private fun isPointInPolygon(pt: SketchPoint, polygon: List<SketchPoint>): Boolean {
    var inside = false
    var j = polygon.lastIndex
    for (i in polygon.indices) {
        val pi = polygon[i]
        val pj = polygon[j]
        val crossesY = (pi.y > pt.y) != (pj.y > pt.y)
        if (crossesY && pt.x < (pj.x - pi.x) * (pt.y - pi.y) / (pj.y - pi.y) + pi.x) {
            inside = !inside
        }
        j = i
    }
    return inside
}

private fun pointToSegmentDist(p: SketchPoint, a: SketchPoint, b: SketchPoint): Float =
    pointToVecSegmentDist(Vec2(p.x, p.y), Vec2(a.x, a.y), Vec2(b.x, b.y))

private fun pointToVecSegmentDist(p: Vec2, a: Vec2, b: Vec2): Float {
    val dx = b.x - a.x
    val dy = b.y - a.y
    val lenSq = dx * dx + dy * dy
    if (lenSq <= 1e-10f) return hypot(p.x - a.x, p.y - a.y)
    val t = (((p.x - a.x) * dx + (p.y - a.y) * dy) / lenSq).coerceIn(0f, 1f)
    return hypot(p.x - (a.x + dx * t), p.y - (a.y + dy * t))
}

private fun segmentToSegmentDistance(a0: SketchPoint, a1: SketchPoint, b0: SketchPoint, b1: SketchPoint): Float {
    if (segmentsIntersect(a0, a1, b0, b1)) return 0f
    val d1 = pointToSegmentDist(a0, b0, b1)
    val d2 = pointToSegmentDist(a1, b0, b1)
    val d3 = pointToSegmentDist(b0, a0, a1)
    val d4 = pointToSegmentDist(b1, a0, a1)
    return min(min(d1, d2), min(d3, d4))
}

private fun segmentsIntersect(a0: SketchPoint, a1: SketchPoint, b0: SketchPoint, b1: SketchPoint): Boolean {
    val d1 = crossSign(b0, b1, a0)
    val d2 = crossSign(b0, b1, a1)
    val d3 = crossSign(a0, a1, b0)
    val d4 = crossSign(a0, a1, b1)
    if (oppositeSigns(d1, d2) && oppositeSigns(d3, d4)) return true
    return isCollinearPointOnSeg(d1, b0, b1, a0) ||
        isCollinearPointOnSeg(d2, b0, b1, a1) ||
        isCollinearPointOnSeg(d3, a0, a1, b0) ||
        isCollinearPointOnSeg(d4, a0, a1, b1)
}

private fun oppositeSigns(u: Float, v: Float): Boolean = (u > 0f && v < 0f) || (u < 0f && v > 0f)

private fun isCollinearPointOnSeg(cross: Float, a: SketchPoint, b: SketchPoint, p: SketchPoint): Boolean =
    cross == 0f &&
        p.x in min(a.x, b.x) - 1e-5f..max(a.x, b.x) + 1e-5f &&
        p.y in min(a.y, b.y) - 1e-5f..max(a.y, b.y) + 1e-5f

private fun crossSign(o: SketchPoint, a: SketchPoint, b: SketchPoint): Float =
    (a.x - o.x) * (b.y - o.y) - (a.y - o.y) * (b.x - o.x)

private object ShapeRecognizer {
    private val tan5Deg = tan(dev.duoime.ui.util.degreesToRadians(LINE_SNAP_ANGLE_DEG)).toFloat()

    fun recognize(points: List<SketchPoint>, aspect: Float): RecognizedSketchShape? {
        val safeAspect = sanitizeSceneAspect(aspect)
        val clean = points.filter(::isFinitePt)
        if (clean.size < MIN_SHAPE_POINTS) return null

        val world = clean.map { Vec2(it.x * safeAspect, it.y) }
        val pathLen = openPathLength(world)
        if (pathLen < MIN_VISUAL_STROKE_LENGTH) return null

        return tryRecognizeLine(world, pathLen, safeAspect)
            ?: tryRecognizeClosedShape(world, safeAspect)
    }

    private fun tryRecognizeClosedShape(world: List<Vec2>, safeAspect: Float): RecognizedSketchShape? {
        val body = trimClosureOvershoot(world)
        val bounds = computeBounds(body)
        val startEndDist = dist(body.first(), body.last())
        val maxGap = max(CLOSED_GAP_MIN, bounds.diag * CLOSED_GAP_DIAG_RATIO)
        if (startEndDist > maxGap || bounds.width < CLOSED_MIN_BBOX_SPAN || bounds.height < CLOSED_MIN_BBOX_SPAN) {
            return null
        }

        val closedLoop = closeWorldLoop(body)
        if (computeIsoperimetric(closedLoop) < CLOSED_MIN_ISOPERIMETRIC) return null

        val uniform = resampleClosedLoop(closedLoop, CIRCLE_RESAMPLE_COUNT)
        val rdpCorners = simplifyClosedPolygon(closedLoop, bounds.diag * RDP_DIAG_EPSILON_RATIO)
        val sharpCorners = countSharpCornerClusters(uniform)

        val circleFit = if (sharpCorners <= 1 && rdpCorners.size >= 5) {
            fitCircle(uniform, safeAspect)
        } else {
            null
        }
        if (circleFit != null && isConfidentCircleFit(circleFit)) {
            return circleFit.shape
        }

        return tryRecognizeClosedPolygon(closedLoop, body, rdpCorners, bounds.diag, safeAspect)
            ?: circleFit?.shape
    }

    private fun isConfidentCircleFit(fit: CircleFit): Boolean =
        fit.meanResidual <= CIRCLE_CONFIDENT_MEAN_RESIDUAL && fit.maxResidual <= CIRCLE_CONFIDENT_MAX_RESIDUAL

    private fun tryRecognizeClosedPolygon(
        closedLoop: List<Vec2>,
        body: List<Vec2>,
        rdpCorners: List<Vec2>,
        bboxDiag: Float,
        safeAspect: Float
    ): RecognizedSketchShape? {
        if (rdpCorners.size == 4) {
            tryRecognizeRectangle(rdpCorners, body, bboxDiag, safeAspect)?.let { return it }
        }
        if (rdpCorners.size !in 3..QUAD_GUARD_MAX_RDP_CORNERS) return null
        val triangle = tryRecognizeTriangleFromLoop(closedLoop, body, rdpCorners, bboxDiag, safeAspect)
        val quadCandidates = collectQuadCandidates(closedLoop, rdpCorners, bboxDiag)
        return tryRecognizeTrapezoid(quadCandidates, body, bboxDiag, safeAspect, triangle?.minMaxDist)
            ?: triangle?.shape
    }

    private fun shouldTrapezoidBeatTriangle(fit: TrapezoidCandidateFit, triMaxDist: Float, bboxDiag: Float): Boolean {
        if (fit.preMaxDist > TRAPEZOID_BEAT_TRI_MAX_DIST_RATIO * bboxDiag ||
            fit.preMeanDist > TRAPEZOID_BEAT_TRI_MEAN_DIST_RATIO * bboxDiag
        ) {
            return false
        }
        val requiredTriMax = max(
            QUAD_TRI_MIN_MAX_DIST_RATIO * bboxDiag,
            fit.preMaxDist * QUAD_TRI_IMPROVEMENT_FACTOR
        )
        return triMaxDist >= requiredTriMax &&
            triMaxDist - fit.preMaxDist >= QUAD_TRI_MIN_DELTA_RATIO * bboxDiag
    }

    private fun tryRecognizeLine(world: List<Vec2>, pathLen: Float, safeAspect: Float): RecognizedSketchShape? {
        val start = world.first()
        val end = world.last()
        val dx = end.x - start.x
        val dy = end.y - start.y
        val chordLen = hypot(dx, dy)
        if (chordLen <= 1e-4f || chordLen / pathLen < LINE_CHORD_TO_PATH_MIN) return null

        var maxPerp = 0f
        for (pt in world) {
            val perp = abs((pt.x - start.x) * dy - (pt.y - start.y) * dx) / chordLen
            if (perp > maxPerp) maxPerp = perp
        }
        if (maxPerp / chordLen > LINE_PERP_TO_CHORD_MAX) return null

        val snappedWorld = when {
            abs(dy) <= abs(dx) * tan5Deg -> {
                val midY = (start.y + end.y) * 0.5f
                listOf(Vec2(start.x, midY), Vec2(end.x, midY))
            }
            abs(dx) <= abs(dy) * tan5Deg -> {
                val midX = (start.x + end.x) * 0.5f
                listOf(Vec2(midX, start.y), Vec2(midX, end.y))
            }
            else -> listOf(start, end)
        }
        return RecognizedSketchShape(
            kind = SketchShapeKind.LINE,
            snappedPoints = snappedWorld.map { toNorm(it, safeAspect) }
        )
    }

    private fun fitCircle(uniform: List<Vec2>, safeAspect: Float): CircleFit? {
        if (computeIsoperimetric(uniform) < CIRCLE_MIN_ISOPERIMETRIC) return null
        val n = uniform.size.toFloat()
        val cx = uniform.sumOf { it.x.toDouble() }.toFloat() / n
        val cy = uniform.sumOf { it.y.toDouble() }.toFloat() / n
        var sumDxSq = 0.0
        var sumDySq = 0.0
        for (pt in uniform) {
            val dx = (pt.x - cx).toDouble()
            val dy = (pt.y - cy).toDouble()
            sumDxSq += dx * dx
            sumDySq += dy * dy
        }
        var rx = sqrt(2.0 * sumDxSq / n).toFloat()
        var ry = sqrt(2.0 * sumDySq / n).toFloat()
        if (rx < 0.02f || ry < 0.02f || max(rx / ry, ry / rx) > CIRCLE_ASPECT_LIMIT) return null

        val residuals = measureCircleResiduals(uniform, cx, cy, rx, ry)
        if (residuals.meanDist > CIRCLE_RADIAL_RESIDUAL_MAX || residuals.maxDist > CIRCLE_MAX_RADIAL_RESIDUAL) {
            return null
        }
        if (rx / ry in CIRCLE_EQUALIZE_RATIO_MIN..CIRCLE_EQUALIZE_RATIO_MAX) {
            val avg = (rx + ry) * 0.5f
            rx = avg
            ry = avg
        }
        return CircleFit(
            shape = RecognizedSketchShape(SketchShapeKind.CIRCLE, buildCirclePoints(cx, cy, rx, ry, safeAspect)),
            meanResidual = residuals.meanDist,
            maxResidual = residuals.maxDist
        )
    }

    private fun measureCircleResiduals(uniform: List<Vec2>, cx: Float, cy: Float, rx: Float, ry: Float): EdgeFitError {
        var sumResidual = 0f
        var maxResidual = 0f
        for (pt in uniform) {
            val err = abs(hypot((pt.x - cx) / rx, (pt.y - cy) / ry) - 1f)
            sumResidual += err
            if (err > maxResidual) maxResidual = err
        }
        return EdgeFitError(maxDist = maxResidual, meanDist = sumResidual / uniform.size.toFloat())
    }

    private fun buildCirclePoints(cx: Float, cy: Float, rx: Float, ry: Float, safeAspect: Float): List<SketchPoint> {
        val snapped = ArrayList<SketchPoint>(CIRCLE_OUTPUT_POINTS)
        val firstNorm = toNorm(Vec2(cx + rx, cy), safeAspect)
        snapped.add(firstNorm)
        for (i in 1 until CIRCLE_OUTPUT_POINTS - 1) {
            val theta = 2.0 * PI * i / (CIRCLE_OUTPUT_POINTS - 1).toDouble()
            val wx = cx + rx * cos(theta).toFloat()
            val wy = cy + ry * sin(theta).toFloat()
            snapped.add(toNorm(Vec2(wx, wy), safeAspect))
        }
        snapped.add(firstNorm)
        return snapped
    }

    private fun tryRecognizeTriangleFromLoop(
        closedLoop: List<Vec2>,
        body: List<Vec2>,
        rdpCorners: List<Vec2>,
        bboxDiag: Float,
        safeAspect: Float
    ): TriangleRecognition? {
        val hull = computeConvexHull(closedLoop)
        val hullArea = polygonArea(hull)
        if (hull.size < 3 || hullArea <= 1e-6f) return null

        val ctx = TriangleValidationContext(
            body = body,
            bboxDiag = bboxDiag,
            hullArea = hullArea,
            loopArea = polygonArea(closedLoop)
        )
        val candidates = collectTriangleCandidates(closedLoop, rdpCorners, hull, bboxDiag)
        var bestTri: List<Vec2>? = null
        var bestMeanErr = Float.POSITIVE_INFINITY
        var minTriMaxDist = Float.POSITIVE_INFINITY
        for (candidate in candidates) {
            val err = scoreTriangleCandidate(candidate, ctx) ?: continue
            if (err.maxDist < minTriMaxDist) minTriMaxDist = err.maxDist
            if (err.meanDist < bestMeanErr) {
                bestMeanErr = err.meanDist
                bestTri = candidate
            }
        }
        val chosen = bestTri ?: return null
        if (hasDistinctConvexQuadFit(closedLoop, body, rdpCorners, bboxDiag, minTriMaxDist)) {
            return null
        }
        val aligned = snapTriangleHorizontalBase(chosen, tan5Deg)
        val finalTri = if (aligned !== chosen && scoreTriangleCandidate(aligned, ctx) != null) aligned else chosen
        val snapped = (finalTri + finalTri.first()).map { toNorm(it, safeAspect) }
        return TriangleRecognition(
            shape = RecognizedSketchShape(SketchShapeKind.TRIANGLE, snapped),
            minMaxDist = minTriMaxDist
        )
    }

    private fun hasDistinctConvexQuadFit(
        closedLoop: List<Vec2>,
        body: List<Vec2>,
        rdpCorners: List<Vec2>,
        bboxDiag: Float,
        bestTriMaxDist: Float
    ): Boolean {
        if (bestTriMaxDist < QUAD_TRI_MIN_MAX_DIST_RATIO * bboxDiag) return false
        return collectQuadCandidates(closedLoop, rdpCorners, bboxDiag).any { quad ->
            isDistinctConvexQuad(quad, body, bboxDiag, bestTriMaxDist)
        }
    }

    private fun collectQuadCandidates(
        closedLoop: List<Vec2>,
        rdpCorners: List<Vec2>,
        bboxDiag: Float
    ): List<List<Vec2>> {
        val candidates = ArrayList<List<Vec2>>(2)
        extractQuadCandidate(rdpCorners)?.let(candidates::add)
        val finerRdp = simplifyClosedPolygon(closedLoop, bboxDiag * QUAD_GUARD_RDP_EPSILON_RATIO)
        extractQuadCandidate(finerRdp)?.let { quad ->
            if (quad != candidates.firstOrNull()) {
                candidates.add(quad)
            }
        }
        return candidates
    }

    private fun collectTriangleCandidates(
        closedLoop: List<Vec2>,
        rdpCorners: List<Vec2>,
        hull: List<Vec2>,
        bboxDiag: Float
    ): List<List<Vec2>> {
        val candidates = ArrayList<List<Vec2>>(8)
        appendTriangleCandidateFromPolygon(candidates, rdpCorners)
        for (ratio in TRIANGLE_PROGRESSIVE_RDP_RATIOS) {
            appendTriangleCandidateFromPolygon(candidates, simplifyClosedPolygon(closedLoop, bboxDiag * ratio))
        }
        findMaxAreaHullTriangle(hull)?.let(candidates::add)
        return candidates
    }

    private fun appendTriangleCandidateFromPolygon(target: MutableList<List<Vec2>>, polygon: List<Vec2>) {
        if (polygon.size == 3) {
            target.add(polygon)
        } else if (polygon.size in 4..8) {
            reducePolygonToTriangle(polygon)?.let(target::add)
        }
    }

    private fun scoreTriangleCandidate(corners: List<Vec2>, ctx: TriangleValidationContext): EdgeFitError? {
        if (corners.size != 3) return null
        val minEdge = max(0.03f, ctx.bboxDiag * TRIANGLE_MIN_EDGE_RATIO)
        for (i in corners.indices) {
            val prev = corners[(i + 2) % 3]
            val curr = corners[i]
            val next = corners[(i + 1) % 3]
            if (hypot(next.x - curr.x, next.y - curr.y) < minEdge) return null
            val angle = interiorAngleDeg(prev, curr, next)
            if (angle !in TRIANGLE_MIN_ANGLE_DEG..TRIANGLE_MAX_ANGLE_DEG) return null
        }
        val triArea = polygonArea(corners)
        if (triArea <= 1e-6f || triArea / ctx.hullArea < TRIANGLE_MIN_HULL_AREA_RATIO) return null
        val loopToTri = ctx.loopArea / triArea
        if (loopToTri !in TRIANGLE_MIN_LOOP_AREA_RATIO..TRIANGLE_MAX_LOOP_AREA_RATIO) return null

        val err = measurePolygonEdgeError(ctx.body, corners)
        return err.takeIf {
            it.maxDist <= TRIANGLE_MAX_DIST_RATIO * ctx.bboxDiag &&
                it.meanDist <= TRIANGLE_MEAN_DIST_RATIO * ctx.bboxDiag
        }
    }

    private fun tryRecognizeTrapezoid(
        candidates: List<List<Vec2>>,
        body: List<Vec2>,
        bboxDiag: Float,
        safeAspect: Float,
        competingTriMaxDist: Float?
    ): RecognizedSketchShape? {
        var best: TrapezoidCandidateFit? = null
        for (quad in candidates) {
            val fit = evaluateTrapezoidCandidate(quad, body, bboxDiag) ?: continue
            if (competingTriMaxDist != null && !shouldTrapezoidBeatTriangle(fit, competingTriMaxDist, bboxDiag)) {
                continue
            }
            if (best == null || fit.postMeanDist < best.postMeanDist) {
                best = fit
            }
        }
        val chosen = best ?: return null
        val snapped = (chosen.corners + chosen.corners.first()).map { toNorm(it, safeAspect) }
        return RecognizedSketchShape(SketchShapeKind.TRAPEZOID, snapped)
    }

    private fun tryRecognizeRectangle(
        corners: List<Vec2>,
        world: List<Vec2>,
        bboxDiag: Float,
        safeAspect: Float
    ): RecognizedSketchShape? {
        if (!hasValidRectangleCorners(corners, bboxDiag) || !hasBalancedOppositeEdges(corners)) return null
        if (!fitsPolygonEdges(world, corners, RECT_PRE_SNAP_MAX_DIST_RATIO, RECT_PRE_SNAP_MEAN_DIST_RATIO, bboxDiag)) {
            return null
        }
        val snappedCorners = snapRectangleCorners(ensureClockwise(corners))
        if (!fitsPolygonEdges(
                world,
                snappedCorners,
                RECT_POST_SNAP_MAX_DIST_RATIO,
                RECT_POST_SNAP_MEAN_DIST_RATIO,
                bboxDiag
            )
        ) {
            return null
        }
        val snapped = (snappedCorners + snappedCorners.first()).map { toNorm(it, safeAspect) }
        return RecognizedSketchShape(SketchShapeKind.RECTANGLE, snapped)
    }

    private fun hasValidRectangleCorners(corners: List<Vec2>, bboxDiag: Float): Boolean {
        val minEdge = max(RECT_MIN_EDGE_ABS, bboxDiag * RECT_MIN_EDGE_RATIO)
        var crossDir = 0f
        for (i in corners.indices) {
            val prev = corners[(i + 3) % 4]
            val curr = corners[i]
            val next = corners[(i + 1) % 4]
            if (hypot(next.x - curr.x, next.y - curr.y) < minEdge) return false
            if (interiorAngleDeg(prev, curr, next) !in RECT_MIN_ANGLE_DEG..RECT_MAX_ANGLE_DEG) return false
            val cross = crossVec2(prev, curr, next)
            if (abs(cross) < 1e-6f || (crossDir != 0f && cross * crossDir <= 0f)) return false
            if (crossDir == 0f) crossDir = cross
        }
        return true
    }

    private fun snapRectangleCorners(ordered: List<Vec2>): List<Vec2> {
        val allNearAxes = ordered.indices.all { i ->
            val a = ordered[i]
            val b = ordered[(i + 1) % 4]
            val deg = dev.duoime.ui.util.radiansToDegrees(
                atan2((b.y - a.y).toDouble(), (b.x - a.x).toDouble())
            ).toFloat()
            val mod90 = abs(deg % 90f)
            min(mod90, 90f - mod90) <= RECT_SNAP_AXIS_DEG
        }
        if (allNearAxes) {
            val bounds = computeBounds(ordered)
            return listOf(
                Vec2(bounds.minX, bounds.minY),
                Vec2(bounds.maxX, bounds.minY),
                Vec2(bounds.maxX, bounds.maxY),
                Vec2(bounds.minX, bounds.maxY)
            )
        }
        return fitRotatedRectangle(ordered)
    }

    private fun fitRotatedRectangle(ordered: List<Vec2>): List<Vec2> {
        val edge0X = ordered[1].x - ordered[0].x
        val edge0Y = ordered[1].y - ordered[0].y
        val sumX = edge0X + (ordered[2].x - ordered[3].x)
        val sumY = edge0Y + (ordered[2].y - ordered[3].y)
        val sumLen = hypot(sumX, sumY)
        val u = if (sumLen > 1e-4f) {
            Vec2(sumX / sumLen, sumY / sumLen)
        } else {
            val edge0Len = hypot(edge0X, edge0Y).coerceAtLeast(1e-4f)
            Vec2(edge0X / edge0Len, edge0Y / edge0Len)
        }
        val v = Vec2(-u.y, u.x)
        val uLeft = 0.5f * (dotVec2(ordered[0], u) + dotVec2(ordered[3], u))
        val uRight = 0.5f * (dotVec2(ordered[1], u) + dotVec2(ordered[2], u))
        val vTop = 0.5f * (dotVec2(ordered[0], v) + dotVec2(ordered[1], v))
        val vBottom = 0.5f * (dotVec2(ordered[2], v) + dotVec2(ordered[3], v))
        return ensureClockwise(
            listOf(
                fromUv(uLeft, vTop, u, v),
                fromUv(uRight, vTop, u, v),
                fromUv(uRight, vBottom, u, v),
                fromUv(uLeft, vBottom, u, v)
            )
        )
    }

    private fun simplifyClosedPolygon(closedLoop: List<Vec2>, eps: Float): List<Vec2> {
        val loop = if (closedLoop.size > 1 && dist(closedLoop.first(), closedLoop.last()) < 1e-4f) {
            closedLoop.dropLast(1)
        } else {
            closedLoop
        }
        if (loop.size <= 3) return loop

        val cx = loop.sumOf { it.x.toDouble() }.toFloat() / loop.size
        val cy = loop.sumOf { it.y.toDouble() }.toFloat() / loop.size
        val anchorA = loop.indices.maxByOrNull { hypot(loop[it].x - cx, loop[it].y - cy) } ?: 0
        val anchorB = loop.indices.maxByOrNull { dist(loop[it], loop[anchorA]) } ?: 0
        if (anchorA == anchorB) return loop

        val rdp1 = rdpOpenChain(sliceCyclic(loop, anchorA, anchorB), eps)
        val rdp2 = rdpOpenChain(sliceCyclic(loop, anchorB, anchorA), eps)
        val combined = ArrayList<Vec2>(rdp1.size + rdp2.size)
        combined.addAll(rdp1.dropLast(1))
        combined.addAll(rdp2.dropLast(1))
        return mergeCollinearCyclic(combined, COLLINEAR_MERGE_DEG, eps * 0.4f)
    }

    private fun sliceCyclic(loop: List<Vec2>, startIdx: Int, endIdx: Int): List<Vec2> {
        val result = ArrayList<Vec2>(loop.size)
        var idx = startIdx
        result.add(loop[idx])
        while (idx != endIdx) {
            idx = (idx + 1) % loop.size
            result.add(loop[idx])
        }
        return result
    }

    private fun mergeCollinearCyclic(vertices: List<Vec2>, maxAngleDeg: Float, minEdgeLen: Float): List<Vec2> {
        val mutable = vertices.toMutableList()
        while (mutable.size > 3) {
            val dropIdx = findFirstCollinearIndex(mutable, maxAngleDeg, minEdgeLen)
            if (dropIdx < 0) break
            mutable.removeAt(dropIdx)
        }
        return mutable
    }

    private fun findFirstCollinearIndex(vertices: List<Vec2>, maxAngleDeg: Float, minEdgeLen: Float): Int {
        for (i in vertices.indices) {
            val prev = vertices[(i - 1 + vertices.size) % vertices.size]
            val curr = vertices[i]
            val next = vertices[(i + 1) % vertices.size]
            if (dist(prev, curr) < minEdgeLen || interiorAngleDeg(prev, curr, next) > maxAngleDeg) {
                return i
            }
        }
        return -1
    }

    private fun countSharpCornerClusters(uniform: List<Vec2>): Int {
        val n = uniform.size
        val step = 3
        val isSharp = BooleanArray(n) { i ->
            val prev = uniform[(i - step + n) % n]
            val next = uniform[(i + step) % n]
            interiorAngleDeg(prev, uniform[i], next) < CIRCLE_SHARP_CORNER_DEG
        }
        var clusters = 0
        for (i in 0 until n) {
            if (isSharp[i] && !isSharp[(i - 1 + n) % n]) {
                clusters += 1
            }
        }
        if (clusters > 1 && isSharp[0] && isSharp[n - 1]) {
            clusters -= 1
        }
        return clusters
    }

    private fun fitsPolygonEdges(
        world: List<Vec2>,
        corners: List<Vec2>,
        maxRatio: Float,
        meanRatio: Float,
        bboxDiag: Float
    ): Boolean {
        val err = measurePolygonEdgeError(world, corners)
        return err.maxDist <= maxRatio * bboxDiag && err.meanDist <= meanRatio * bboxDiag
    }

    private fun closeWorldLoop(world: List<Vec2>): List<Vec2> =
        if (dist(world.first(), world.last()) > 1e-4f) world + world.first() else world

    private fun resampleClosedLoop(closedLoop: List<Vec2>, count: Int): List<Vec2> {
        val totalLen = openPathLength(closedLoop).coerceAtLeast(1e-4f)
        val step = totalLen / count.toFloat()
        val result = ArrayList<Vec2>(count)
        result.add(closedLoop.first())
        var segIdx = 0
        var segPos = 0f
        var accDist = 0f
        while (result.size < count && segIdx < closedLoop.lastIndex) {
            val a = closedLoop[segIdx]
            val b = closedLoop[segIdx + 1]
            val segLen = dist(a, b)
            val needed = step - accDist
            if (segPos + needed <= segLen) {
                segPos += needed
                val t = if (segLen > 1e-6f) segPos / segLen else 0f
                result.add(Vec2(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t))
                accDist = 0f
            } else {
                accDist += segLen - segPos
                segIdx += 1
                segPos = 0f
            }
        }
        while (result.size < count) {
            result.add(closedLoop.last())
        }
        return result
    }

    private fun computeIsoperimetric(closedLoop: List<Vec2>): Float {
        val perim = openPathLength(closedLoop)
        if (perim <= 1e-4f) return 0f
        var signedArea2 = 0.0
        for (i in 0 until closedLoop.lastIndex) {
            val a = closedLoop[i]
            val b = closedLoop[i + 1]
            signedArea2 += a.x.toDouble() * b.y.toDouble() - b.x.toDouble() * a.y.toDouble()
        }
        val area = abs(signedArea2) * 0.5
        return (4.0 * PI * area / (perim * perim)).toFloat()
    }

    private fun openPathLength(pts: List<Vec2>): Float {
        var total = 0f
        for (i in 0 until pts.lastIndex) {
            total += dist(pts[i], pts[i + 1])
        }
        return total
    }

    private fun computeBounds(pts: List<Vec2>): WorldBounds {
        var minX = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (pt in pts) {
            if (pt.x < minX) minX = pt.x
            if (pt.x > maxX) maxX = pt.x
            if (pt.y < minY) minY = pt.y
            if (pt.y > maxY) maxY = pt.y
        }
        return WorldBounds(minX, maxX, minY, maxY)
    }

    private fun dist(a: Vec2, b: Vec2): Float = hypot(b.x - a.x, b.y - a.y)

    private fun toNorm(v: Vec2, safeAspect: Float): SketchPoint = SketchPoint(v.x / safeAspect, v.y)
}

private fun trimClosureOvershoot(world: List<Vec2>): List<Vec2> {
    if (world.size < MIN_SHAPE_POINTS + 2) return world
    val rawGap = hypot(world.last().x - world.first().x, world.last().y - world.first().y)
    if (rawGap <= 1e-4f) return world

    val cumLen = FloatArray(world.size)
    for (i in 1 until world.size) {
        cumLen[i] = cumLen[i - 1] + hypot(world[i].x - world[i - 1].x, world[i].y - world[i - 1].y)
    }
    val pathLen = cumLen.last()
    val diag = bboxDiagOf(world)
    if (pathLen < MIN_VISUAL_STROKE_LENGTH || diag < CLOSED_MIN_BBOX_SPAN) return world

    val ctx = ClosureTrimContext(
        world = world,
        cumLen = cumLen,
        diag = diag,
        maxPrefixArc = min(pathLen * 0.14f, diag * 0.20f),
        maxSuffixArc = min(pathLen * 0.18f, diag * 0.25f),
        maxTotalArc = min(pathLen * 0.22f, diag * 0.28f)
    )
    findClosureCrossingTrim(ctx)?.let { trimmed ->
        if (hasValidTrimmedBounds(trimmed)) return trimmed
    }
    findClosureClosestTrim(ctx, rawGap)?.let { trimmed ->
        if (hasValidTrimmedBounds(trimmed)) return trimmed
    }
    return world
}

private fun findClosureCrossingTrim(ctx: ClosureTrimContext): List<Vec2>? {
    val minCutArc = max(0.01f, ctx.diag * 0.02f)
    for (s in 0 until ctx.world.lastIndex) {
        if (ctx.cumLen[s + 1] > ctx.maxPrefixArc) break
        val inter = findLastCrossingForStartSeg(ctx, s, minCutArc)
        if (inter != null) return inter
    }
    return null
}

private fun findLastCrossingForStartSeg(ctx: ClosureTrimContext, s: Int, minCutArc: Float): List<Vec2>? {
    val world = ctx.world
    val cumLen = ctx.cumLen
    val pathLen = ctx.pathLen
    for (e in world.lastIndex - 1 downTo s + 3) {
        if (pathLen - cumLen[e] > ctx.maxSuffixArc) break
        if (cumLen[s] + (pathLen - cumLen[e + 1]) > ctx.maxTotalArc) continue
        val inter = segmentIntersectionPoint(world[s], world[s + 1], world[e], world[e + 1]) ?: continue
        val cutPrefix = cumLen[s] + hypot(inter.x - world[s].x, inter.y - world[s].y)
        val cutSuffix = pathLen - cumLen[e] - hypot(inter.x - world[e].x, inter.y - world[e].y)
        val cutTotal = cutPrefix + cutSuffix
        if (cutTotal in minCutArc..ctx.maxTotalArc) {
            return buildCrossingLoop(world, s, e, inter)
        }
    }
    return null
}

private fun buildCrossingLoop(world: List<Vec2>, s: Int, e: Int, inter: Vec2): List<Vec2>? {
    val out = ArrayList<Vec2>(e - s + 2)
    out.add(inter)
    for (k in s + 1..e) {
        val pt = world[k]
        val prev = out.last()
        if (hypot(pt.x - prev.x, pt.y - prev.y) > 1e-5f) {
            out.add(pt)
        }
    }
    val endPrev = out.last()
    if (hypot(inter.x - endPrev.x, inter.y - endPrev.y) > 1e-5f) {
        out.add(inter)
    }
    return out.takeIf { it.size >= MIN_SHAPE_POINTS }
}

private fun findClosureClosestTrim(ctx: ClosureTrimContext, rawGap: Float): List<Vec2>? {
    val world = ctx.world
    val cumLen = ctx.cumLen
    var bestD = rawGap
    var bestI = 0
    var bestJ = world.lastIndex
    for (i in 0 until world.size - MIN_SHAPE_POINTS) {
        if (cumLen[i] > ctx.maxPrefixArc) break
        val match = findBestTailIndexForStart(ctx, i, bestD)
        if (match != null) {
            bestJ = match.first
            bestD = match.second
            bestI = i
        }
    }
    val minImprove = max(0.015f, ctx.diag * 0.03f)
    if (bestD >= rawGap * 0.60f || rawGap - bestD <= minImprove) return null
    return world.subList(bestI, bestJ + 1).takeIf { it.size >= MIN_SHAPE_POINTS }
}

private fun findBestTailIndexForStart(ctx: ClosureTrimContext, i: Int, currentBest: Float): Pair<Int, Float>? {
    val world = ctx.world
    val cumLen = ctx.cumLen
    val pathLen = ctx.pathLen
    var bestD = currentBest
    var bestJ = -1
    for (j in world.lastIndex downTo i + MIN_SHAPE_POINTS - 1) {
        val tailArc = pathLen - cumLen[j]
        if (tailArc > ctx.maxSuffixArc) break
        if (cumLen[i] + tailArc > ctx.maxTotalArc) continue
        val d = hypot(world[j].x - world[i].x, world[j].y - world[i].y)
        if (d < bestD) {
            bestD = d
            bestJ = j
        }
    }
    return if (bestJ >= 0) bestJ to bestD else null
}

private fun hasValidTrimmedBounds(pts: List<Vec2>): Boolean {
    var minX = Float.POSITIVE_INFINITY
    var maxX = Float.NEGATIVE_INFINITY
    var minY = Float.POSITIVE_INFINITY
    var maxY = Float.NEGATIVE_INFINITY
    for (pt in pts) {
        if (pt.x < minX) minX = pt.x
        if (pt.x > maxX) maxX = pt.x
        if (pt.y < minY) minY = pt.y
        if (pt.y > maxY) maxY = pt.y
    }
    return (maxX - minX) >= CLOSED_MIN_BBOX_SPAN && (maxY - minY) >= CLOSED_MIN_BBOX_SPAN
}

private fun bboxDiagOf(pts: List<Vec2>): Float {
    var minX = Float.POSITIVE_INFINITY
    var maxX = Float.NEGATIVE_INFINITY
    var minY = Float.POSITIVE_INFINITY
    var maxY = Float.NEGATIVE_INFINITY
    for (pt in pts) {
        if (pt.x < minX) minX = pt.x
        if (pt.x > maxX) maxX = pt.x
        if (pt.y < minY) minY = pt.y
        if (pt.y > maxY) maxY = pt.y
    }
    return hypot(maxX - minX, maxY - minY)
}

private fun segmentIntersectionPoint(a0: Vec2, a1: Vec2, b0: Vec2, b1: Vec2): Vec2? {
    val rx = a1.x - a0.x
    val ry = a1.y - a0.y
    val sx = b1.x - b0.x
    val sy = b1.y - b0.y
    val denom = rx * sy - ry * sx
    if (abs(denom) <= 1e-8f) return null
    val qpx = b0.x - a0.x
    val qpy = b0.y - a0.y
    val t = (qpx * sy - qpy * sx) / denom
    val u = (qpx * ry - qpy * rx) / denom
    if (t !in 0f..1f || u !in 0f..1f) return null
    return Vec2(a0.x + t * rx, a0.y + t * ry)
}

private fun computeConvexHull(points: List<Vec2>): List<Vec2> {
    val sorted = points.sortedWith(compareBy<Vec2> { it.x }.thenBy { it.y })
    if (sorted.size < 3) return sorted
    val lower = ArrayList<Vec2>(sorted.size)
    for (pt in sorted) {
        while (lower.size >= 2 && crossVec2(lower[lower.size - 2], lower.last(), pt) <= 1e-6f) {
            lower.removeAt(lower.lastIndex)
        }
        lower.add(pt)
    }
    val upper = ArrayList<Vec2>(sorted.size)
    for (idx in sorted.lastIndex downTo 0) {
        val pt = sorted[idx]
        while (upper.size >= 2 && crossVec2(upper[upper.size - 2], upper.last(), pt) <= 1e-6f) {
            upper.removeAt(upper.lastIndex)
        }
        upper.add(pt)
    }
    val hull = ArrayList<Vec2>(lower.size + upper.size)
    hull.addAll(lower.dropLast(1))
    hull.addAll(upper.dropLast(1))
    return prunePolygonToSize(hull, MAX_HULL_VERTICES_FOR_EXACT_TRIANGLE)
}

private fun reducePolygonToTriangle(vertices: List<Vec2>): List<Vec2>? = when {
    vertices.size < 3 -> null
    vertices.size == 3 -> vertices
    else -> prunePolygonToSize(vertices, 3)
}

private fun extractQuadCandidate(corners: List<Vec2>): List<Vec2>? = when (corners.size) {
    4 -> corners
    in 5..QUAD_GUARD_MAX_RDP_CORNERS -> prunePolygonToQuadByChordError(corners).takeIf { it.size == 4 }
    else -> null
}

private fun prunePolygonToQuadByChordError(vertices: List<Vec2>): List<Vec2> {
    if (vertices.size <= 4) return vertices
    val mutable = vertices.toMutableList()
    while (mutable.size > 4) {
        val bestIdx = findMinChordErrorVertex(mutable)
        mutable.removeAt(bestIdx)
    }
    return mutable
}

private fun findMinChordErrorVertex(vertices: List<Vec2>): Int {
    var bestIdx = 0
    var bestErr = Float.POSITIVE_INFINITY
    for (i in vertices.indices) {
        val prev = vertices[(i - 1 + vertices.size) % vertices.size]
        val next = vertices[(i + 1) % vertices.size]
        val err = pointToVecSegmentDist(vertices[i], prev, next)
        if (err < bestErr) {
            bestErr = err
            bestIdx = i
        }
    }
    return bestIdx
}

private fun isDistinctConvexQuad(quad: List<Vec2>, body: List<Vec2>, bboxDiag: Float, bestTriMaxDist: Float): Boolean {
    if (!hasValidConvexQuadGeometry(quad, bboxDiag)) return false
    if (!allEdgesSupportedByOpenStroke(quad, body, bboxDiag)) return false
    val quadErr = measurePolygonEdgeError(body, quad)
    if (quadErr.maxDist > QUAD_MAX_DIST_RATIO * bboxDiag ||
        quadErr.meanDist > QUAD_MEAN_DIST_RATIO * bboxDiag
    ) {
        return false
    }
    val requiredTriMax = max(QUAD_TRI_MIN_MAX_DIST_RATIO * bboxDiag, quadErr.maxDist * QUAD_TRI_IMPROVEMENT_FACTOR)
    return bestTriMaxDist >= requiredTriMax &&
        bestTriMaxDist - quadErr.maxDist >= QUAD_TRI_MIN_DELTA_RATIO * bboxDiag
}

private fun hasBalancedOppositeEdges(corners: List<Vec2>): Boolean {
    if (corners.size != 4) return false
    val e0 = hypot(corners[1].x - corners[0].x, corners[1].y - corners[0].y)
    val e1 = hypot(corners[2].x - corners[1].x, corners[2].y - corners[1].y)
    val e2 = hypot(corners[3].x - corners[2].x, corners[3].y - corners[2].y)
    val e3 = hypot(corners[0].x - corners[3].x, corners[0].y - corners[3].y)
    val pairA = min(e0, e2) / max(e0, e2).coerceAtLeast(1e-6f)
    val pairB = min(e1, e3) / max(e1, e3).coerceAtLeast(1e-6f)
    return pairA >= RECT_OPPOSITE_EDGE_MIN_RATIO && pairB >= RECT_OPPOSITE_EDGE_MIN_RATIO
}

private fun ensureClockwise(corners: List<Vec2>): List<Vec2> {
    var area2 = 0f
    for (i in corners.indices) {
        val a = corners[i]
        val b = corners[(i + 1) % corners.size]
        area2 += a.x * b.y - b.x * a.y
    }
    return if (area2 >= 0f) corners else corners.reversed()
}

private fun evaluateTrapezoidCandidate(quad: List<Vec2>, body: List<Vec2>, bboxDiag: Float): TrapezoidCandidateFit? {
    if (!hasValidConvexQuadGeometry(quad, bboxDiag, TRAPEZOID_MAX_ANGLE_DEG)) return null
    if (!allEdgesSupportedByOpenStroke(quad, body, bboxDiag)) return null
    val preErr = measurePolygonEdgeError(body, quad)
    if (preErr.maxDist > TRAPEZOID_PRE_SNAP_MAX_DIST_RATIO * bboxDiag ||
        preErr.meanDist > TRAPEZOID_PRE_SNAP_MEAN_DIST_RATIO * bboxDiag
    ) {
        return null
    }
    val bestPair = findBestTrapezoidBasePair(ensureClockwise(quad), bboxDiag) ?: return null
    return snapTrapezoidCorners(bestPair, body, bboxDiag, preErr)
}

private fun findBestTrapezoidBasePair(ordered: List<Vec2>, bboxDiag: Float): TrapezoidBasePair? {
    val pair0 = evaluateTrapezoidBasePair(ordered[0], ordered[1], ordered[3], ordered[2], bboxDiag)
    val pair1 = evaluateTrapezoidBasePair(ordered[1], ordered[2], ordered[0], ordered[3], bboxDiag)
    return when {
        pair0 == null -> pair1
        pair1 == null -> pair0
        pair0.baseAngleDeg <= pair1.baseAngleDeg -> pair0
        else -> pair1
    }
}

private fun evaluateTrapezoidBasePair(
    b0Start: Vec2,
    b0End: Vec2,
    b1Start: Vec2,
    b1End: Vec2,
    bboxDiag: Float
): TrapezoidBasePair? {
    val b0x = b0End.x - b0Start.x
    val b0y = b0End.y - b0Start.y
    val b1x = b1End.x - b1Start.x
    val b1y = b1End.y - b1Start.y
    val len0 = hypot(b0x, b0y)
    val len1 = hypot(b1x, b1y)
    val longBase = max(len0, len1)
    if (longBase <= 1e-5f) return null
    if (min(len0, len1) / longBase !in TRAPEZOID_MIN_BASE_RATIO..TRAPEZOID_MAX_BASE_RATIO) return null

    val baseAngleDeg = vectorAngleDeg(b0x, b0y, b1x, b1y)
    val legAngleDeg = vectorAngleDeg(
        b1Start.x - b0Start.x,
        b1Start.y - b0Start.y,
        b1End.x - b0End.x,
        b1End.y - b0End.y
    )
    if (baseAngleDeg > TRAPEZOID_BASE_PARALLEL_MAX_DEG || legAngleDeg < TRAPEZOID_MIN_LEG_CONVERGENCE_DEG) {
        return null
    }
    val sumX = b0x + b1x
    val sumY = b0y + b1y
    val sumLen = hypot(sumX, sumY)
    if (sumLen <= 1e-5f) return null
    val v = Vec2(-sumY / sumLen, sumX / sumLen)
    val v0 = 0.5f * (dotVec2(b0Start, v) + dotVec2(b0End, v))
    val v1 = 0.5f * (dotVec2(b1Start, v) + dotVec2(b1End, v))
    val minHeight = max(TRAPEZOID_MIN_HEIGHT_ABS, bboxDiag * TRAPEZOID_MIN_HEIGHT_RATIO)
    if (abs(v1 - v0) < minHeight) return null

    return TrapezoidBasePair(b0Start, b0End, b1Start, b1End, baseAngleDeg)
}

private fun snapTrapezoidCorners(
    pair: TrapezoidBasePair,
    body: List<Vec2>,
    bboxDiag: Float,
    preErr: EdgeFitError
): TrapezoidCandidateFit? {
    val u = resolveTrapezoidAxis(pair) ?: return null
    val v = Vec2(-u.y, u.x)
    val span = TrapezoidBaseSpan(
        u0a = dotVec2(pair.b0Start, u),
        u0b = dotVec2(pair.b0End, u),
        u1a = dotVec2(pair.b1Start, u),
        u1b = dotVec2(pair.b1End, u)
    )
    val v0 = 0.5f * (dotVec2(pair.b0Start, v) + dotVec2(pair.b0End, v))
    val v1 = 0.5f * (dotVec2(pair.b1Start, v) + dotVec2(pair.b1End, v))
    val minEdge = max(QUAD_MIN_EDGE_ABS, bboxDiag * QUAD_MIN_EDGE_RATIO)
    val minHeight = max(TRAPEZOID_MIN_HEIGHT_ABS, bboxDiag * TRAPEZOID_MIN_HEIGHT_RATIO)
    if (span.u0b - span.u0a < minEdge || span.u1b - span.u1a < minEdge || abs(v1 - v0) < minHeight) {
        return null
    }

    val frame = TrapezoidUvFrame(u = u, v = v, v0 = v0, v1 = v1)
    tryPolishTrapezoidQuad(frame, span, minEdge)?.let { polished ->
        fitsTrapezoidPostSnap(body, polished, bboxDiag)?.let { err ->
            return TrapezoidCandidateFit(polished, preErr.maxDist, preErr.meanDist, err.meanDist)
        }
    }
    val baseQuad = buildTrapezoidFromUv(frame, span)
    val baseErr = fitsTrapezoidPostSnap(body, baseQuad, bboxDiag) ?: return null
    return TrapezoidCandidateFit(baseQuad, preErr.maxDist, preErr.meanDist, baseErr.meanDist)
}

private fun resolveTrapezoidAxis(pair: TrapezoidBasePair): Vec2? {
    val sumX = (pair.b0End.x - pair.b0Start.x) + (pair.b1End.x - pair.b1Start.x)
    val sumY = (pair.b0End.y - pair.b0Start.y) + (pair.b1End.y - pair.b1Start.y)
    val sumLen = hypot(sumX, sumY)
    if (sumLen <= 1e-5f) return null
    val ux = sumX / sumLen
    val uy = sumY / sumLen
    return when {
        abs(uy) <= abs(ux) * TAN_RECT_SNAP_AXIS_DEG -> Vec2(if (ux >= 0f) 1f else -1f, 0f)
        abs(ux) <= abs(uy) * TAN_RECT_SNAP_AXIS_DEG -> Vec2(0f, if (uy >= 0f) 1f else -1f)
        else -> Vec2(ux, uy)
    }
}

private fun tryPolishTrapezoidQuad(frame: TrapezoidUvFrame, span: TrapezoidBaseSpan, minEdge: Float): List<Vec2>? {
    val len0 = span.u0b - span.u0a
    val len1 = span.u1b - span.u1a
    val longLen = max(len0, len1)
    val mid0 = 0.5f * (span.u0a + span.u0b)
    val mid1 = 0.5f * (span.u1a + span.u1b)
    if (abs(mid0 - mid1) <= TRAPEZOID_ISOSCELES_TOL_RATIO * longLen) {
        val mid = 0.5f * (mid0 + mid1)
        return buildTrapezoidFromUv(
            frame,
            TrapezoidBaseSpan(mid - 0.5f * len0, mid + 0.5f * len0, mid - 0.5f * len1, mid + 0.5f * len1)
        )
    }
    return tryPolishRightTrapezoid(frame, span, longLen, minEdge)
}

private fun tryPolishRightTrapezoid(
    frame: TrapezoidUvFrame,
    span: TrapezoidBaseSpan,
    longLen: Float,
    minEdge: Float
): List<Vec2>? {
    val rightTol = TRAPEZOID_RIGHT_LEG_TOL_RATIO * longLen
    val diffA = abs(span.u0a - span.u1a)
    val diffB = abs(span.u0b - span.u1b)
    return when {
        diffA <= rightTol && diffA <= diffB -> {
            val alignedA = 0.5f * (span.u0a + span.u1a)
            if (span.u0b - alignedA >= minEdge && span.u1b - alignedA >= minEdge) {
                buildTrapezoidFromUv(frame, span.copy(u0a = alignedA, u1a = alignedA))
            } else {
                null
            }
        }
        diffB <= rightTol -> {
            val alignedB = 0.5f * (span.u0b + span.u1b)
            if (alignedB - span.u0a >= minEdge && alignedB - span.u1a >= minEdge) {
                buildTrapezoidFromUv(frame, span.copy(u0b = alignedB, u1b = alignedB))
            } else {
                null
            }
        }
        else -> null
    }
}

private fun buildTrapezoidFromUv(frame: TrapezoidUvFrame, span: TrapezoidBaseSpan): List<Vec2> = ensureClockwise(
    listOf(
        fromUv(span.u0a, frame.v0, frame.u, frame.v),
        fromUv(span.u0b, frame.v0, frame.u, frame.v),
        fromUv(span.u1b, frame.v1, frame.u, frame.v),
        fromUv(span.u1a, frame.v1, frame.u, frame.v)
    )
)

private fun fitsTrapezoidPostSnap(body: List<Vec2>, corners: List<Vec2>, bboxDiag: Float): EdgeFitError? {
    val err = measurePolygonEdgeError(body, corners)
    return err.takeIf {
        it.maxDist <= TRAPEZOID_POST_SNAP_MAX_DIST_RATIO * bboxDiag &&
            it.meanDist <= TRAPEZOID_POST_SNAP_MEAN_DIST_RATIO * bboxDiag
    }
}

private fun dotVec2(a: Vec2, b: Vec2): Float = a.x * b.x + a.y * b.y

private fun fromUv(pu: Float, pv: Float, u: Vec2, v: Vec2): Vec2 = Vec2(pu * u.x + pv * v.x, pu * u.y + pv * v.y)

private fun vectorAngleDeg(ax: Float, ay: Float, bx: Float, by: Float): Float {
    val mag = hypot(ax, ay) * hypot(bx, by)
    if (mag <= 1e-6f) return 180f
    val cosTheta = ((ax * bx + ay * by) / mag).coerceIn(-1f, 1f)
    return dev.duoime.ui.util.radiansToDegrees(acos(cosTheta.toDouble())).toFloat()
}

private fun hasValidConvexQuadGeometry(
    quad: List<Vec2>,
    bboxDiag: Float,
    maxAngleDeg: Float = QUAD_MAX_ANGLE_DEG
): Boolean {
    if (quad.size != 4) return false
    val minEdge = max(QUAD_MIN_EDGE_ABS, bboxDiag * QUAD_MIN_EDGE_RATIO)
    var crossDir = 0f
    for (i in 0 until 4) {
        val prev = quad[(i + 3) % 4]
        val curr = quad[i]
        val next = quad[(i + 1) % 4]
        if (hypot(next.x - curr.x, next.y - curr.y) < minEdge) return false
        if (interiorAngleDeg(prev, curr, next) !in QUAD_MIN_ANGLE_DEG..maxAngleDeg) return false
        val cross = crossVec2(prev, curr, next)
        if (abs(cross) < 1e-6f || (crossDir != 0f && cross * crossDir <= 0f)) return false
        if (crossDir == 0f) crossDir = cross
    }
    return true
}

private fun allEdgesSupportedByOpenStroke(quad: List<Vec2>, body: List<Vec2>, bboxDiag: Float): Boolean {
    if (body.size < 2) return false
    val diagLimit = QUAD_EDGE_SUPPORT_DIAG_RATIO * bboxDiag
    for (i in quad.indices) {
        val a = quad[i]
        val b = quad[(i + 1) % quad.size]
        val edgeLen = hypot(b.x - a.x, b.y - a.y)
        val midpoint = Vec2((a.x + b.x) * 0.5f, (a.y + b.y) * 0.5f)
        val maxAllowed = min(diagLimit, edgeLen * QUAD_EDGE_SUPPORT_EDGE_RATIO)
        if (distanceToOpenPolyline(midpoint, body) > maxAllowed) return false
    }
    return true
}

private fun distanceToOpenPolyline(point: Vec2, polyline: List<Vec2>): Float {
    var best = Float.POSITIVE_INFINITY
    for (i in 0 until polyline.lastIndex) {
        val d = pointToVecSegmentDist(point, polyline[i], polyline[i + 1])
        if (d < best) best = d
    }
    return best
}

private fun measurePolygonEdgeError(world: List<Vec2>, corners: List<Vec2>): EdgeFitError {
    var maxDist = 0f
    var sumDist = 0f
    for (pt in world) {
        val best = distanceToClosedPolygon(pt, corners)
        if (best > maxDist) maxDist = best
        sumDist += best
    }
    return EdgeFitError(maxDist = maxDist, meanDist = sumDist / world.size.coerceAtLeast(1))
}

private fun distanceToClosedPolygon(pt: Vec2, corners: List<Vec2>): Float {
    var best = Float.POSITIVE_INFINITY
    for (i in corners.indices) {
        val d = pointToVecSegmentDist(pt, corners[i], corners[(i + 1) % corners.size])
        if (d < best) best = d
    }
    return best
}

private fun interiorAngleDeg(prev: Vec2, curr: Vec2, next: Vec2): Float {
    val ux = prev.x - curr.x
    val uy = prev.y - curr.y
    val vx = next.x - curr.x
    val vy = next.y - curr.y
    val mag = hypot(ux, uy) * hypot(vx, vy)
    if (mag <= 1e-6f) return 180f
    val cosTheta = ((ux * vx + uy * vy) / mag).coerceIn(-1f, 1f)
    return dev.duoime.ui.util.radiansToDegrees(acos(cosTheta.toDouble())).toFloat()
}

private fun prunePolygonToSize(vertices: List<Vec2>, maxSize: Int): List<Vec2> {
    if (vertices.size <= maxSize) return vertices
    val mutable = vertices.toMutableList()
    while (mutable.size > maxSize && mutable.size > 3) {
        mutable.removeAt(findMinAreaVertexIndex(mutable))
    }
    return mutable
}

private fun findMinAreaVertexIndex(vertices: List<Vec2>): Int {
    var bestIdx = 0
    var bestArea2 = Float.POSITIVE_INFINITY
    for (i in vertices.indices) {
        val prev = vertices[(i - 1 + vertices.size) % vertices.size]
        val next = vertices[(i + 1) % vertices.size]
        val area2 = abs(crossVec2(prev, vertices[i], next))
        if (area2 < bestArea2) {
            bestArea2 = area2
            bestIdx = i
        }
    }
    return bestIdx
}

private fun findMaxAreaHullTriangle(hull: List<Vec2>): List<Vec2>? {
    if (hull.size < 3) return null
    if (hull.size == 3) return hull
    var bestArea2 = 0f
    var bestTri: List<Vec2>? = null
    for (i in 0 until hull.size - 2) {
        for (j in i + 1 until hull.size - 1) {
            val k = bestThirdHullVertex(hull, i, j)
            val area2 = abs(crossVec2(hull[i], hull[j], hull[k]))
            if (area2 > bestArea2) {
                bestArea2 = area2
                bestTri = listOf(hull[i], hull[j], hull[k])
            }
        }
    }
    return bestTri
}

private fun bestThirdHullVertex(hull: List<Vec2>, i: Int, j: Int): Int {
    var bestK = j + 1
    var bestArea2 = abs(crossVec2(hull[i], hull[j], hull[bestK]))
    for (k in j + 2 until hull.size) {
        val area2 = abs(crossVec2(hull[i], hull[j], hull[k]))
        if (area2 > bestArea2) {
            bestArea2 = area2
            bestK = k
        }
    }
    return bestK
}

private fun snapTriangleHorizontalBase(corners: List<Vec2>, tanMaxTilt: Float): List<Vec2> {
    if (corners.size != 3) return corners
    for (i in 0 until 3) {
        val j = (i + 1) % 3
        val dx = corners[j].x - corners[i].x
        val dy = corners[j].y - corners[i].y
        if (abs(dx) > 1e-4f && abs(dy) <= abs(dx) * tanMaxTilt) {
            val midY = (corners[i].y + corners[j].y) * 0.5f
            val updated = corners.toMutableList()
            updated[i] = Vec2(corners[i].x, midY)
            updated[j] = Vec2(corners[j].x, midY)
            return updated
        }
    }
    return corners
}

private fun polygonArea(vertices: List<Vec2>): Float {
    if (vertices.size < 3) return 0f
    var signedArea2 = 0.0
    for (i in vertices.indices) {
        val a = vertices[i]
        val b = vertices[(i + 1) % vertices.size]
        signedArea2 += a.x.toDouble() * b.y.toDouble() - b.x.toDouble() * a.y.toDouble()
    }
    return (abs(signedArea2) * 0.5).toFloat()
}

private fun crossVec2(o: Vec2, a: Vec2, b: Vec2): Float = (a.x - o.x) * (b.y - o.y) - (a.y - o.y) * (b.x - o.x)

private fun rdpOpenChain(points: List<Vec2>, epsilon: Float): List<Vec2> {
    if (points.size <= 2) return points
    val keep = BooleanArray(points.size)
    keep[0] = true
    keep[points.lastIndex] = true
    val stack = ArrayDeque<Pair<Int, Int>>()
    stack.addLast(0 to points.lastIndex)
    while (stack.isNotEmpty()) {
        val (start, end) = stack.removeLast()
        if (end - start <= 1) continue
        val (bestIdx, maxDist) = findFarthestPointOnSegment(points, start, end)
        if (bestIdx > start && maxDist > epsilon) {
            keep[bestIdx] = true
            stack.addLast(start to bestIdx)
            stack.addLast(bestIdx to end)
        }
    }
    return points.indices.filter { keep[it] }.map { points[it] }
}

private fun findFarthestPointOnSegment(points: List<Vec2>, start: Int, end: Int): Pair<Int, Float> {
    val a = points[start]
    val b = points[end]
    var maxDist = -1f
    var bestIdx = -1
    for (i in start + 1 until end) {
        val d = pointToVecSegmentDist(points[i], a, b)
        if (d > maxDist) {
            maxDist = d
            bestIdx = i
        }
    }
    return bestIdx to maxDist
}
