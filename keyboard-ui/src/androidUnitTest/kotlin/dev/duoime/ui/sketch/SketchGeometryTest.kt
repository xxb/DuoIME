/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 ShellDeck Contributors
 * Adapted for DuoIME
 */
package dev.duoime.ui.sketch

import dev.duoime.core.sketch.RecognizedSketchShape
import dev.duoime.core.sketch.SketchColorId
import dev.duoime.core.sketch.SketchPoint
import dev.duoime.core.sketch.SketchShapeKind
import dev.duoime.core.sketch.SketchStroke
import dev.duoime.core.sketch.SketchTool
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SketchGeometryTest {

    private fun samplePolyline(
        vertices: List<SketchPoint>,
        stepsPerEdge: Int = 8,
        close: Boolean = false
    ): List<SketchPoint> {
        val pts = ArrayList<SketchPoint>()
        val loop = if (close) vertices + vertices.first() else vertices
        for (i in 0 until loop.lastIndex) {
            val a = loop[i]
            val b = loop[i + 1]
            for (s in 0 until stepsPerEdge) {
                val t = s.toFloat() / stepsPerEdge.toFloat()
                pts.add(SketchPoint(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t))
            }
        }
        pts.add(loop.last())
        return pts
    }

    private fun sampleRoundedPolygon(
        vertices: List<SketchPoint>,
        cornerRadiusRatio: Float = 0.08f,
        stepsPerEdge: Int = 8,
        stepsPerCorner: Int = 5
    ): List<SketchPoint> {
        val pts = ArrayList<SketchPoint>()
        val n = vertices.size
        for (i in 0 until n) {
            val prev = vertices[(i - 1 + n) % n]
            val curr = vertices[i]
            val next = vertices[(i + 1) % n]
            val inEntry = SketchPoint(
                curr.x + (prev.x - curr.x) * cornerRadiusRatio,
                curr.y + (prev.y - curr.y) * cornerRadiusRatio
            )
            val outExit = SketchPoint(
                curr.x + (next.x - curr.x) * cornerRadiusRatio,
                curr.y + (next.y - curr.y) * cornerRadiusRatio
            )
            for (s in 0..stepsPerCorner) {
                val t = s.toFloat() / stepsPerCorner.toFloat()
                val omt = 1f - t
                pts.add(
                    SketchPoint(
                        omt * omt * inEntry.x + 2f * omt * t * curr.x + t * t * outExit.x,
                        omt * omt * inEntry.y + 2f * omt * t * curr.y + t * t * outExit.y
                    )
                )
            }
            val nextEntry = SketchPoint(
                next.x + (curr.x - next.x) * cornerRadiusRatio,
                next.y + (curr.y - next.y) * cornerRadiusRatio
            )
            for (s in 1 until stepsPerEdge) {
                val t = s.toFloat() / stepsPerEdge.toFloat()
                pts.add(
                    SketchPoint(
                        outExit.x + (nextEntry.x - outExit.x) * t,
                        outExit.y + (nextEntry.y - outExit.y) * t
                    )
                )
            }
        }
        pts.add(pts.first())
        return pts
    }

    private fun rotateWorld(verts: List<SketchPoint>, deg: Double, aspect: Float): List<SketchPoint> {
        val rad = Math.toRadians(deg)
        val cosA = cos(rad).toFloat()
        val sinA = sin(rad).toFloat()
        val cx = 0.5f * aspect
        val cy = 0.5f
        return verts.map { pt ->
            val wx = pt.x * aspect - cx
            val wy = pt.y - cy
            val rx = cx + wx * cosA - wy * sinA
            val ry = cy + wx * sinA + wy * cosA
            SketchPoint(rx / aspect, ry)
        }
    }

    private fun assertValidSnappedTrapezoid(
        label: String,
        result: RecognizedSketchShape?,
        aspect: Float
    ): List<Pair<Float, Float>> {
        assertNotNull("$label must be recognized as TRAPEZOID", result)
        assertEquals("$label expected TRAPEZOID", SketchShapeKind.TRAPEZOID, result!!.kind)
        val pts = result.snappedPoints
        assertEquals("$label must have 5 closed points", 5, pts.size)
        assertEquals(pts.first().x, pts.last().x, 1e-5f)
        assertEquals(pts.first().y, pts.last().y, 1e-5f)
        val world = pts.dropLast(1).map { it.x * aspect to it.y }
        val pair0Cross = parallelCross(world[0], world[1], world[3], world[2])
        val pair1Cross = parallelCross(world[1], world[2], world[0], world[3])
        assertTrue(
            "$label must have one strictly parallel opposite base pair (pair0=$pair0Cross, pair1=$pair1Cross)",
            min(pair0Cross, pair1Cross) < 1e-3f
        )
        return world
    }

    private fun parallelCross(
        a0: Pair<Float, Float>,
        a1: Pair<Float, Float>,
        b0: Pair<Float, Float>,
        b1: Pair<Float, Float>
    ): Float {
        val ax = a1.first - a0.first
        val ay = a1.second - a0.second
        val bx = b1.first - b0.first
        val by = b1.second - b0.second
        val mag = (hypot(ax, ay) * hypot(bx, by)).coerceAtLeast(1e-6f)
        return abs(ax * by - ay * bx) / mag
    }

    @Test
    fun recognizesHorizontalVerticalAndDiagonalLinesWithAxisSnapping() {
        val horizRaw = (0..10).map { i ->
            val t = i / 10f
            SketchPoint(0.20f + 0.50f * t, 0.40f + 0.03f * t)
        }
        val horiz = recognizeGeometricShape(horizRaw, aspect = 1.6f)
        assertNotNull(horiz)
        assertEquals(SketchShapeKind.LINE, horiz!!.kind)
        assertEquals(2, horiz.snappedPoints.size)
        assertEquals(horiz.snappedPoints[0].y, horiz.snappedPoints[1].y, 1e-5f)

        val vertRaw = (0..10).map { i ->
            val t = i / 10f
            SketchPoint(0.50f + 0.01f * t, 0.15f + 0.60f * t)
        }
        val vert = recognizeGeometricShape(vertRaw, aspect = 1.6f)
        assertNotNull(vert)
        assertEquals(SketchShapeKind.LINE, vert!!.kind)
        assertEquals(vert.snappedPoints[0].x, vert.snappedPoints[1].x, 1e-5f)

        val diagRaw = (0..10).map { i ->
            val t = i / 10f
            SketchPoint(0.20f + 0.25f * t, 0.20f + 0.40f * t)
        }
        val diag = recognizeGeometricShape(diagRaw, aspect = 1.6f)
        assertNotNull(diag)
        assertEquals(SketchShapeKind.LINE, diag!!.kind)
        assertTrue(abs(diag.snappedPoints[1].x - diag.snappedPoints[0].x) > 0.2f)
        assertTrue(abs(diag.snappedPoints[1].y - diag.snappedPoints[0].y) > 0.3f)
    }

    @Test
    fun recognizesAspectCompensatedCirclesAndPreservesWideOvals() {
        val aspect = 2.0f
        val circlePts = (0..36).map { i ->
            val theta = 2.0 * PI * i / 36.0
            val jitter = if (i % 3 == 0) 0.004f else -0.003f
            SketchPoint(
                x = 0.50f + (0.10f + jitter * 0.5f) * cos(theta).toFloat(),
                y = 0.50f + (0.20f + jitter) * sin(theta).toFloat()
            )
        }
        val recognizedCircle = recognizeGeometricShape(circlePts, aspect = aspect)
        assertNotNull(recognizedCircle)
        assertEquals(SketchShapeKind.CIRCLE, recognizedCircle!!.kind)
        assertEquals(48, recognizedCircle.snappedPoints.size)
        assertEquals(recognizedCircle.snappedPoints.first().x, recognizedCircle.snappedPoints.last().x, 1e-5f)
        assertEquals(recognizedCircle.snappedPoints.first().y, recognizedCircle.snappedPoints.last().y, 1e-5f)

        val spanVisualX = (
            recognizedCircle.snappedPoints.maxOf { it.x } -
                recognizedCircle.snappedPoints.minOf { it.x }
            ) * aspect
        val spanVisualY = recognizedCircle.snappedPoints.maxOf { it.y } -
            recognizedCircle.snappedPoints.minOf { it.y }
        assertEquals(spanVisualX, spanVisualY, 0.01f)

        val ovalPts = (0..36).map { i ->
            val theta = 2.0 * PI * i / 36.0
            SketchPoint(
                x = 0.50f + (0.36f / aspect) * cos(theta).toFloat(),
                y = 0.50f + 0.18f * sin(theta).toFloat()
            )
        }
        val recognizedOval = recognizeGeometricShape(ovalPts, aspect = aspect)
        assertNotNull(recognizedOval)
        assertEquals(SketchShapeKind.CIRCLE, recognizedOval!!.kind)
        val ovalVisX = (recognizedOval.snappedPoints.maxOf { it.x } - recognizedOval.snappedPoints.minOf { it.x }) *
            aspect
        val ovalVisY = recognizedOval.snappedPoints.maxOf { it.y } - recognizedOval.snappedPoints.minOf { it.y }
        assertTrue("Expected oval aspect ~2.0, got ${ovalVisX / ovalVisY}", ovalVisX / ovalVisY > 1.7f)
    }

    @Test
    fun recognizesRectanglesAndTrianglesIncludingMidEdgeStarts() {
        val rectVertices = listOf(
            SketchPoint(0.50f, 0.25f),
            SketchPoint(0.75f, 0.27f),
            SketchPoint(0.73f, 0.72f),
            SketchPoint(0.26f, 0.70f),
            SketchPoint(0.28f, 0.24f),
            SketchPoint(0.49f, 0.25f)
        )
        val recognizedRect = recognizeGeometricShape(samplePolyline(rectVertices, stepsPerEdge = 6), aspect = 1.6f)
        assertNotNull(recognizedRect)
        assertEquals(SketchShapeKind.RECTANGLE, recognizedRect!!.kind)
        assertEquals(5, recognizedRect.snappedPoints.size)
        val distinctXs = recognizedRect.snappedPoints.dropLast(1).map { (it.x * 1000f).toInt() }.toSet()
        val distinctYs = recognizedRect.snappedPoints.dropLast(1).map { (it.y * 1000f).toInt() }.toSet()
        assertEquals(2, distinctXs.size)
        assertEquals(2, distinctYs.size)

        val rotAngle = Math.toRadians(32.0)
        val cosA = cos(rotAngle).toFloat()
        val sinA = sin(rotAngle).toFloat()
        val rotatedRectVerts = listOf(-0.18f to -0.11f, 0.18f to -0.11f, 0.18f to 0.11f, -0.18f to 0.11f)
            .map { (ux, uy) ->
                SketchPoint((0.8f + ux * cosA - uy * sinA) / 1.6f, 0.5f + ux * sinA + uy * cosA)
            }
        val rotatedRect = recognizeGeometricShape(samplePolyline(rotatedRectVerts, close = true), aspect = 1.6f)
        assertEquals(SketchShapeKind.RECTANGLE, rotatedRect?.kind)

        val sloppyRectVerts = listOf(
            SketchPoint(0.29f, 0.25f),
            SketchPoint(0.71f, 0.26f),
            SketchPoint(0.75f, 0.72f),
            SketchPoint(0.25f, 0.71f)
        )
        val sloppyRect = recognizeGeometricShape(samplePolyline(sloppyRectVerts, close = true), aspect = 1.6f)
        assertEquals(SketchShapeKind.RECTANGLE, sloppyRect?.kind)

        val triVerts = listOf(
            SketchPoint(0.50f, 0.22f),
            SketchPoint(0.72f, 0.72f),
            SketchPoint(0.28f, 0.72f)
        )
        val recognizedTri = recognizeGeometricShape(samplePolyline(triVerts, stepsPerEdge = 7, close = true), 1.6f)
        assertEquals(SketchShapeKind.TRIANGLE, recognizedTri?.kind)
        assertEquals(4, recognizedTri?.snappedPoints?.size)
    }

    @Test
    fun recognizesEquilateralRightObtuseRoundedGapAndOvershootTriangles() {
        val aspect = 1.6f
        val eqTilted = listOf(SketchPoint(0.50f, 0.20f), SketchPoint(0.70f, 0.72f), SketchPoint(0.30f, 0.70f))
        val eqRes = recognizeGeometricShape(samplePolyline(eqTilted, stepsPerEdge = 9, close = true), aspect)
        assertEquals(SketchShapeKind.TRIANGLE, eqRes?.kind)
        assertEquals(4, eqRes?.snappedPoints?.size)

        val rightTri = listOf(SketchPoint(0.40f, 0.18f), SketchPoint(0.40f, 0.78f), SketchPoint(0.56f, 0.78f))
        assertEquals(
            SketchShapeKind.TRIANGLE,
            recognizeGeometricShape(samplePolyline(rightTri, stepsPerEdge = 9, close = true), aspect)?.kind
        )

        val obtuseTri = listOf(SketchPoint(0.15f, 0.65f), SketchPoint(0.50f, 0.45f), SketchPoint(0.85f, 0.65f))
        assertEquals(
            SketchShapeKind.TRIANGLE,
            recognizeGeometricShape(samplePolyline(obtuseTri, stepsPerEdge = 10, close = true), aspect)?.kind
        )

        val roundedTri = sampleRoundedPolygon(
            listOf(SketchPoint(0.50f, 0.18f), SketchPoint(0.74f, 0.76f), SketchPoint(0.26f, 0.76f)),
            cornerRadiusRatio = 0.11f
        )
        assertEquals(SketchShapeKind.TRIANGLE, recognizeGeometricShape(roundedTri, aspect)?.kind)

        val gappedTri = samplePolyline(
            listOf(
                SketchPoint(0.50f, 0.22f),
                SketchPoint(0.72f, 0.72f),
                SketchPoint(0.28f, 0.72f),
                SketchPoint(0.47f, 0.29f)
            ),
            stepsPerEdge = 8
        )
        assertEquals(SketchShapeKind.TRIANGLE, recognizeGeometricShape(gappedTri, aspect)?.kind)

        val overshootCrossing = samplePolyline(
            listOf(
                SketchPoint(0.49f, 0.23f),
                SketchPoint(0.73f, 0.72f),
                SketchPoint(0.27f, 0.72f),
                SketchPoint(0.51f, 0.20f),
                SketchPoint(0.55f, 0.30f)
            ),
            stepsPerEdge = 8
        )
        assertEquals(SketchShapeKind.TRIANGLE, recognizeGeometricShape(overshootCrossing, aspect)?.kind)

        val parallelOvershoot = samplePolyline(
            listOf(
                SketchPoint(0.50f, 0.22f),
                SketchPoint(0.72f, 0.72f),
                SketchPoint(0.28f, 0.72f),
                SketchPoint(0.49f, 0.22f),
                SketchPoint(0.53f, 0.31f)
            ),
            stepsPerEdge = 8
        )
        assertEquals(SketchShapeKind.TRIANGLE, recognizeGeometricShape(parallelOvershoot, aspect)?.kind)
    }

    @Test
    fun neverFalselySnapsCirclesEllipsesRectanglesOrScribblesToTriangle() {
        val aspect = 1.6f
        val wobblyCircle = (0..48).map { i ->
            val theta = 2.0 * PI * i / 48.0
            val rJitter = 1f + 0.09f * sin(3.0 * theta).toFloat()
            SketchPoint(
                0.50f + (0.20f / aspect) * rJitter * cos(theta).toFloat(),
                0.50f + 0.20f * rJitter * sin(theta).toFloat()
            )
        }
        assertEquals(SketchShapeKind.CIRCLE, recognizeGeometricShape(wobblyCircle, aspect)?.kind)

        val ellipsePts = (0..40).map { i ->
            val theta = 2.0 * PI * i / 40.0
            SketchPoint(
                0.50f + (0.38f / aspect) * cos(theta).toFloat(),
                0.50f + 0.18f * sin(theta).toFloat()
            )
        }
        assertEquals(SketchShapeKind.CIRCLE, recognizeGeometricShape(ellipsePts, aspect)?.kind)

        val squareVerts = listOf(
            SketchPoint(0.35f, 0.25f),
            SketchPoint(0.65f, 0.25f),
            SketchPoint(0.65f, 0.73f),
            SketchPoint(0.35f, 0.73f)
        )
        assertEquals(
            SketchShapeKind.RECTANGLE,
            recognizeGeometricShape(samplePolyline(squareVerts, close = true), aspect)?.kind
        )
        val roundedSquareRes = recognizeGeometricShape(
            sampleRoundedPolygon(squareVerts, cornerRadiusRatio = 0.16f),
            aspect
        )
        assertTrue(roundedSquareRes == null || roundedSquareRes.kind != SketchShapeKind.TRIANGLE)

        val starVerts = (0 until 10).map { i ->
            val r = if (i % 2 == 0) 0.26f else 0.10f
            val th = 2.0 * PI * i / 10.0 - PI / 2.0
            SketchPoint(0.50f + (r / aspect) * cos(th).toFloat(), 0.50f + r * sin(th).toFloat())
        }
        val starRes = recognizeGeometricShape(samplePolyline(starVerts, stepsPerEdge = 4, close = true), aspect)
        assertTrue(starRes == null || starRes.kind != SketchShapeKind.TRIANGLE)

        val closedWave = (0..36).map { i ->
            val th = 2.0 * PI * i / 36.0
            val r = 0.20f + 0.08f * sin(5.0 * th).toFloat()
            SketchPoint(0.50f + (r / aspect) * cos(th).toFloat(), 0.50f + r * sin(th).toFloat())
        }
        val waveRes = recognizeGeometricShape(closedWave, aspect)
        assertTrue(waveRes == null || waveRes.kind != SketchShapeKind.TRIANGLE)
    }

    @Test
    fun recognizesClassicTiltedNarrowAndUpsideDownTrapezoids() {
        val classicTrap = listOf(
            SketchPoint(0.35f, 0.28f),
            SketchPoint(0.65f, 0.28f),
            SketchPoint(0.80f, 0.72f),
            SketchPoint(0.20f, 0.72f)
        )
        val mediumRatioTrap = listOf(
            SketchPoint(0.296f, 0.28f),
            SketchPoint(0.704f, 0.28f),
            SketchPoint(0.80f, 0.72f),
            SketchPoint(0.20f, 0.72f)
        )
        for ((name, verts) in listOf("Classic 50%" to classicTrap, "Medium 68%" to mediumRatioTrap)) {
            val world = assertValidSnappedTrapezoid(
                name,
                recognizeGeometricShape(samplePolyline(verts, close = true), 1.6f),
                1.6f
            )
            assertEquals(2, world.map { (it.second * 1000f).toInt() }.toSet().size)
        }

        val tiltedIsoTrap = listOf(
            SketchPoint(0.36f, 0.29f),
            SketchPoint(0.66f, 0.31f),
            SketchPoint(0.80f, 0.73f),
            SketchPoint(0.20f, 0.71f)
        )
        val tiltedWorld = assertValidSnappedTrapezoid(
            "Tilted isosceles",
            recognizeGeometricShape(samplePolyline(tiltedIsoTrap, close = true), 1.6f),
            1.6f
        )
        val topPts = tiltedWorld.sortedBy { it.second }.take(2).sortedBy { it.first }
        val botPts = tiltedWorld.sortedBy { it.second }.drop(2).sortedBy { it.first }
        assertEquals(topPts[0].second, topPts[1].second, 1e-4f)
        assertEquals(botPts[0].second, botPts[1].second, 1e-4f)
        val leftLeg = hypot(botPts[0].first - topPts[0].first, botPts[0].second - topPts[0].second)
        val rightLeg = hypot(botPts[1].first - topPts[1].first, botPts[1].second - topPts[1].second)
        assertEquals(leftLeg, rightLeg, 1e-3f)

        val canonicalTrap = listOf(
            SketchPoint(0.45f, 0.30f),
            SketchPoint(0.55f, 0.30f),
            SketchPoint(0.80f, 0.70f),
            SketchPoint(0.20f, 0.70f)
        )
        val extraNarrowTrap = listOf(
            SketchPoint(0.464f, 0.28f),
            SketchPoint(0.536f, 0.28f),
            SketchPoint(0.80f, 0.72f),
            SketchPoint(0.20f, 0.72f)
        )
        val upsideDownTrap = listOf(
            SketchPoint(0.20f, 0.28f),
            SketchPoint(0.80f, 0.28f),
            SketchPoint(0.62f, 0.72f),
            SketchPoint(0.38f, 0.72f)
        )
        for (aspect in listOf(1.0f, 1.6f)) {
            assertValidSnappedTrapezoid(
                "Canonical narrow (aspect=$aspect)",
                recognizeGeometricShape(samplePolyline(canonicalTrap, close = true), aspect),
                aspect
            )
            assertValidSnappedTrapezoid(
                "Extra-narrow (aspect=$aspect)",
                recognizeGeometricShape(samplePolyline(extraNarrowTrap, close = true), aspect),
                aspect
            )
            assertValidSnappedTrapezoid(
                "Upside-down (aspect=$aspect)",
                recognizeGeometricShape(samplePolyline(upsideDownTrap, close = true), aspect),
                aspect
            )
        }
    }

    @Test
    fun recognizesRightRotatedWobblyAndMidEdgeTrapezoids() {
        val rightTrap = listOf(
            SketchPoint(0.30f, 0.25f),
            SketchPoint(0.40f, 0.25f),
            SketchPoint(0.75f, 0.72f),
            SketchPoint(0.30f, 0.72f)
        )
        for (aspect in listOf(1.0f, 1.6f)) {
            val rightWorld = assertValidSnappedTrapezoid(
                "Right trapezoid (aspect=$aspect)",
                recognizeGeometricShape(samplePolyline(rightTrap, close = true), aspect),
                aspect
            )
            val rtTop = rightWorld.sortedBy { it.second }.take(2).sortedBy { it.first }
            val rtBot = rightWorld.sortedBy { it.second }.drop(2).sortedBy { it.first }
            assertEquals(rtTop[0].first, rtBot[0].first, 1e-4f)
        }

        val canonicalTrap = listOf(
            SketchPoint(0.45f, 0.30f),
            SketchPoint(0.55f, 0.30f),
            SketchPoint(0.80f, 0.70f),
            SketchPoint(0.20f, 0.70f)
        )
        val rot30World = assertValidSnappedTrapezoid(
            "Rotated 30 deg",
            recognizeGeometricShape(samplePolyline(rotateWorld(canonicalTrap, 30.0, 1.6f), close = true), 1.6f),
            1.6f
        )
        assertTrue(rot30World.map { (it.second * 100f).toInt() }.toSet().size >= 3)

        val rot90World = assertValidSnappedTrapezoid(
            "Rotated 90 deg",
            recognizeGeometricShape(samplePolyline(rotateWorld(canonicalTrap, 90.0, 1.6f), close = true), 1.6f),
            1.6f
        )
        assertEquals(2, rot90World.map { (it.first * 1000f).toInt() }.toSet().size)

        val baseTrapPts = samplePolyline(canonicalTrap, stepsPerEdge = 10, close = true)
        val wobblyTrapPts = baseTrapPts.mapIndexed { idx, pt ->
            if (idx == 0 || idx == baseTrapPts.lastIndex) {
                pt
            } else {
                val jitter = 0.004f * sin(idx * 1.7).toFloat()
                SketchPoint(pt.x + jitter, pt.y + jitter * 0.7f)
            }
        }
        assertValidSnappedTrapezoid("Wobbly narrow", recognizeGeometricShape(wobblyTrapPts, 1.6f), 1.6f)

        val midBottomStart = listOf(
            SketchPoint(0.50f, 0.70f),
            SketchPoint(0.20f, 0.70f),
            SketchPoint(0.45f, 0.30f),
            SketchPoint(0.55f, 0.30f),
            SketchPoint(0.80f, 0.70f),
            SketchPoint(0.50f, 0.70f)
        )
        assertValidSnappedTrapezoid(
            "Mid-bottom-start",
            recognizeGeometricShape(samplePolyline(midBottomStart, stepsPerEdge = 7), 1.6f),
            1.6f
        )

        val arbitrationWobbleTrap = listOf(
            SketchPoint(0.42f, 0.28f),
            SketchPoint(0.58f, 0.28f),
            SketchPoint(0.80f, 0.70f),
            SketchPoint(0.50f, 0.70f),
            SketchPoint(0.35f, 0.76f),
            SketchPoint(0.20f, 0.70f)
        )
        assertValidSnappedTrapezoid(
            "Arbitration wobble",
            recognizeGeometricShape(samplePolyline(arbitrationWobbleTrap, stepsPerEdge = 6, close = true), 1.6f),
            1.6f
        )
    }

    @Test
    fun pinsRectangleCornerBoundaryAndRejectsParallelogramsRhombusesAndSquiggles() {
        val aspect = 1.6f
        val skewedRect70 = listOf(
            SketchPoint(0.475f, 0.28f),
            SketchPoint(0.750f, 0.28f),
            SketchPoint(0.650f, 0.72f),
            SketchPoint(0.375f, 0.72f)
        )
        assertEquals(
            SketchShapeKind.RECTANGLE,
            recognizeGeometricShape(samplePolyline(skewedRect70, close = true), aspect)?.kind
        )

        val skewedPara60 = listOf(
            SketchPoint(0.359f, 0.28f),
            SketchPoint(0.734f, 0.28f),
            SketchPoint(0.575f, 0.72f),
            SketchPoint(0.200f, 0.72f)
        )
        assertNull(recognizeGeometricShape(samplePolyline(skewedPara60, close = true), aspect))

        val rhombus = listOf(
            SketchPoint(0.50f, 0.26f),
            SketchPoint(0.78f, 0.50f),
            SketchPoint(0.50f, 0.74f),
            SketchPoint(0.22f, 0.50f)
        )
        assertNull(recognizeGeometricShape(samplePolyline(rhombus, close = true), aspect))

        val fig8 = (0..40).map { i ->
            val t = 2.0 * PI * i / 40.0
            SketchPoint(0.50f + 0.15f * sin(t).toFloat(), 0.50f + 0.22f * sin(2.0 * t).toFloat())
        }
        assertNull(recognizeGeometricShape(fig8, aspect))

        val squiggle = (0..24).map { i ->
            val t = i / 24f
            SketchPoint(0.15f + 0.65f * t, 0.50f + 0.12f * sin(t * 4.0 * PI).toFloat())
        }
        assertNull(recognizeGeometricShape(squiggle, aspect))

        val cCurve = (0..18).map { i ->
            val theta = Math.toRadians(50.0 + i * (260.0 / 18.0))
            SketchPoint(0.50f + 0.12f * cos(theta).toFloat(), 0.50f + 0.18f * sin(theta).toFloat())
        }
        assertNull(recognizeGeometricShape(cCurve, aspect))

        assertNull(recognizeGeometricShape(listOf(SketchPoint(0.5f, 0.5f), SketchPoint(0.52f, 0.52f)), aspect))
    }

    @Test
    fun recognizesWobblySideSingleRoundedApexAndOffsetGappedTriangles() {
        val aspect = 1.6f
        val a = SketchPoint(0.50f, 0.20f)
        val b = SketchPoint(0.74f, 0.74f)
        val c = SketchPoint(0.26f, 0.74f)

        val wobblySideTri = ArrayList<SketchPoint>()
        for (s in 0 until 12) {
            val t = s / 12f
            val bow = 0.014f * sin(PI * t).toFloat()
            wobblySideTri.add(SketchPoint(a.x + (b.x - a.x) * t + bow, a.y + (b.y - a.y) * t))
        }
        wobblySideTri.addAll(samplePolyline(listOf(b, c, a), stepsPerEdge = 10))
        assertEquals(SketchShapeKind.TRIANGLE, recognizeGeometricShape(wobblySideTri, aspect)?.kind)

        val offsetGappedVerts = listOf(
            SketchPoint(0.52f, 0.22f),
            SketchPoint(0.75f, 0.74f),
            SketchPoint(0.25f, 0.74f),
            SketchPoint(0.43f, 0.26f)
        )
        assertEquals(
            SketchShapeKind.TRIANGLE,
            recognizeGeometricShape(samplePolyline(offsetGappedVerts, stepsPerEdge = 9), aspect)?.kind
        )
        val rotatedOffsetGapped = rotateWorld(offsetGappedVerts, 90.0, aspect)
        assertEquals(
            SketchShapeKind.TRIANGLE,
            recognizeGeometricShape(samplePolyline(rotatedOffsetGapped, stepsPerEdge = 9), aspect)?.kind
        )
    }

    @Test
    fun segmentEraserHitsIntersectingStrokesAndMissesDistantOnes() {
        val strokes = listOf(
            SketchStroke(
                id = 1L,
                tool = SketchTool.PEN,
                colorId = SketchColorId.ACCENT_CYAN,
                points = listOf(SketchPoint(0.10f, 0.30f), SketchPoint(0.90f, 0.30f))
            ),
            SketchStroke(
                id = 2L,
                tool = SketchTool.PEN,
                colorId = SketchColorId.ACCENT_RED,
                points = listOf(SketchPoint(0.10f, 0.42f), SketchPoint(0.90f, 0.42f))
            ),
            SketchStroke(
                id = 3L,
                tool = SketchTool.PEN,
                colorId = SketchColorId.INK_PRIMARY,
                points = listOf(SketchPoint(0.50f, 0.28f))
            ),
            SketchStroke(
                id = 4L,
                tool = SketchTool.ARROW,
                colorId = SketchColorId.ACCENT_AMBER,
                points = listOf(SketchPoint(0.42f, 0.15f), SketchPoint(0.58f, 0.35f))
            )
        )

        val hits = findStrokeIndicesHitByEraser(
            strokes = strokes,
            p0 = SketchPoint(0.50f, 0.20f),
            p1 = SketchPoint(0.50f, 0.34f),
            radiusNorm = 0.032f
        )
        assertEquals(setOf(0, 2, 3), hits)
    }

    @Test
    fun lassoEraserSelectsHalfEnclosedStrokesAndFallsBackToPointEraserWhenTiny() {
        val strokes = listOf(
            SketchStroke(
                id = 1L,
                tool = SketchTool.PEN,
                colorId = SketchColorId.ACCENT_CYAN,
                points = listOf(SketchPoint(0.30f, 0.35f), SketchPoint(0.50f, 0.45f))
            ),
            SketchStroke(
                id = 2L,
                tool = SketchTool.PEN,
                colorId = SketchColorId.ACCENT_RED,
                points = listOf(SketchPoint(0.30f, 0.50f), SketchPoint(0.70f, 0.50f))
            ),
            SketchStroke(
                id = 3L,
                tool = SketchTool.PEN,
                colorId = SketchColorId.ACCENT_AMBER,
                points = listOf(SketchPoint(0.52f, 0.50f), SketchPoint(0.92f, 0.50f))
            )
        )
        val lassoPolygon = listOf(
            SketchPoint(0.20f, 0.20f),
            SketchPoint(0.60f, 0.20f),
            SketchPoint(0.60f, 0.60f),
            SketchPoint(0.20f, 0.60f)
        )
        assertEquals(setOf(0, 1), findStrokeIndicesInsideLasso(strokes, lassoPolygon))

        val fallbackHits = findStrokeIndicesInsideLasso(
            strokes = strokes,
            lassoPoints = listOf(SketchPoint(0.30f, 0.35f), SketchPoint(0.305f, 0.352f))
        )
        assertEquals(setOf(0), fallbackHits)
    }

    @Test
    fun undoHistoryEnforcesBoundedCapacityAndRestoresTwoStepSnapTransitions() {
        val history = SketchUndoHistory(maxDepth = 30)
        val stroke1 = SketchStroke(
            id = 1L,
            tool = SketchTool.PEN,
            colorId = SketchColorId.ACCENT_CYAN,
            points = listOf(SketchPoint(0.1f, 0.1f), SketchPoint(0.3f, 0.2f), SketchPoint(0.5f, 0.1f))
        )
        val snapped1 = stroke1.copy(
            points = listOf(SketchPoint(0.1f, 0.1f), SketchPoint(0.5f, 0.1f)),
            shapeKind = SketchShapeKind.LINE
        )

        history.pushSnapshot(emptyList(), null)
        history.pushSnapshot(listOf(stroke1), 1.6f)
        var current = listOf(snapped1)

        val popped1 = history.popSnapshot()!!
        current = popped1.strokes
        assertEquals(listOf(stroke1), current)
        assertEquals(1.6f, popped1.blankCanvasAspect ?: -1f, 1e-4f)
        val popped2 = history.popSnapshot()!!
        current = popped2.strokes
        assertTrue(current.isEmpty())
        assertNull(popped2.blankCanvasAspect)
        assertFalse(history.canUndo)

        for (i in 1..35) {
            history.pushSnapshot(
                listOf(
                    SketchStroke(
                        id = i.toLong(),
                        tool = SketchTool.PEN,
                        colorId = SketchColorId.INK_PRIMARY,
                        points = listOf(SketchPoint(i * 0.01f, 0.5f))
                    )
                ),
                1.6f
            )
        }
        assertEquals(30, history.size)
        val latest = history.popSnapshot()!!
        assertEquals(0.35f, latest.strokes.first().points.first().x, 1e-4f)
    }

    @Test
    fun aspectAwareEraserMatchesCircularCursorOnNonSquareCanvas() {
        // 800x200 content rect: visible circular cursor radius = max(8px, 200*0.032=6.4px) = 8px
        val contentW = 800f
        val contentH = 200f
        assertEquals(8f, resolveEraserCursorRadiusPx(contentW, contentH), 1e-4f)

        val center = SketchPoint(0.50f, 0.50f) // (400px, 100px)
        val strokes = listOf(
            // 0: 16px away horizontally (dxNorm = 16/800 = 0.02f) -> outside 8px cursor -> MUST MISS
            SketchStroke(
                id = 1L,
                tool = SketchTool.PEN,
                colorId = SketchColorId.INK_PRIMARY,
                points = listOf(SketchPoint(0.52f, 0.20f), SketchPoint(0.52f, 0.80f))
            ),
            // 1: 6px away horizontally (dxNorm = 6/800 = 0.0075f) -> inside 8px cursor -> MUST HIT
            SketchStroke(
                id = 2L,
                tool = SketchTool.PEN,
                colorId = SketchColorId.ACCENT_CYAN,
                points = listOf(SketchPoint(0.5075f, 0.20f), SketchPoint(0.5075f, 0.80f))
            ),
            // 2: 6px away vertically (dyNorm = 6/200 = 0.03f) -> inside 8px cursor -> MUST HIT
            SketchStroke(
                id = 3L,
                tool = SketchTool.PEN,
                colorId = SketchColorId.ACCENT_RED,
                points = listOf(SketchPoint(0.20f, 0.53f), SketchPoint(0.80f, 0.53f))
            ),
            // 3: 16px away vertically (dyNorm = 16/200 = 0.08f) -> outside 8px cursor -> MUST MISS
            SketchStroke(
                id = 4L,
                tool = SketchTool.PEN,
                colorId = SketchColorId.ACCENT_AMBER,
                points = listOf(SketchPoint(0.20f, 0.58f), SketchPoint(0.80f, 0.58f))
            )
        )

        val hits = findStrokeIndicesHitByEraser(
            strokes = strokes,
            p0 = center,
            p1 = center,
            radiusNorm = DEFAULT_ERASER_RADIUS_NORM,
            contentWidthPx = contentW,
            contentHeightPx = contentH
        )
        assertEquals(setOf(1, 2), hits)

        // Tiny-lasso tap fallback uses the same aspect-aware circular hit test
        val lassoTapHits = findStrokeIndicesInsideLasso(
            strokes = strokes,
            lassoPoints = listOf(center, SketchPoint(0.5005f, 0.5005f)),
            contentWidthPx = contentW,
            contentHeightPx = contentH
        )
        assertEquals(setOf(1, 2), lassoTapHits)
    }
}
