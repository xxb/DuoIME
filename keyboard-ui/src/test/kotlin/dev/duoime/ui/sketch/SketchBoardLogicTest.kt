/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 ShellDeck Contributors
 * Adapted for DuoIME
 */
package dev.duoime.ui.sketch

import android.media.ExifInterface
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.IntSize
import dev.duoime.core.layout.BuiltInLayouts
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.ToolbarMode
import dev.duoime.core.sketch.SketchColorId
import dev.duoime.core.sketch.SketchExportTarget
import dev.duoime.core.sketch.SketchMode
import dev.duoime.core.sketch.SketchPoint
import dev.duoime.core.sketch.SketchShapeKind
import dev.duoime.core.sketch.SketchStatusCode
import dev.duoime.core.sketch.SketchStroke
import dev.duoime.core.sketch.SketchTool
import dev.duoime.ui.DuoKeyboardSurfaceState
import dev.duoime.ui.HeaderSlotMode
import dev.duoime.ui.resolveHeaderSlotMode
import dev.duoime.ui.showsExpandedCandidates
import dev.duoime.ui.theme.DuoThemePreset
import kotlin.math.abs
import kotlin.math.hypot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SketchBoardLogicTest {

    @Test
    fun computeBitmapInSampleSizeAndScaledDimensionsCapWithinMaxDim() {
        assertEquals(1, computeBitmapInSampleSize(1600, 1200, maxDimPx = 1600))
        assertEquals(1, computeBitmapInSampleSize(800, 600, maxDimPx = 1600))
        assertEquals(2, computeBitmapInSampleSize(3200, 1800, maxDimPx = 1600))
        assertEquals(4, computeBitmapInSampleSize(4800, 3600, maxDimPx = 1600))
        assertEquals(1, computeBitmapInSampleSize(0, 0, maxDimPx = 1600))

        val (w, h) = computeScaledDimensions(3200, 1600, maxDimPx = 1600)
        assertEquals(1600, w)
        assertEquals(800, h)

        val (ew, eh) = computeExportCanvasDimensions(3000, 2000, fallbackAspect = 1.6f, maxDimPx = 1280)
        assertEquals(1280, maxOf(ew, eh))
        assertEquals(853, eh)

        val (pew, peh) = computeExportCanvasDimensions(1000, 2000, fallbackAspect = 1.6f, maxDimPx = 1280)
        assertEquals(1280, peh)
        assertEquals(640, pew)
    }

    @Test
    fun sketchContentRectCentersImageAndRoundTripsNormalizedPoints() {
        val viewportW = 300f
        val viewportH = 200f
        val rect = computeSketchContentRect(
            viewportW = viewportW,
            viewportH = viewportH,
            imageWidth = 1000,
            imageHeight = 2000,
            padFraction = 0.04f
        )
        assertEquals(92f, rect.width, 0.01f)
        assertEquals(184f, rect.height, 0.01f)
        assertEquals(104f, rect.left, 0.01f)
        assertEquals(8f, rect.top, 0.01f)

        val norm = viewportToNormalizedPoint(
            px = rect.left + rect.width * 0.25f,
            py = rect.top + rect.height * 0.75f,
            contentRect = rect,
            viewportW = viewportW,
            viewportH = viewportH
        )
        assertEquals(0.25f, norm.x, 0.001f)
        assertEquals(0.75f, norm.y, 0.001f)

        val expandedRect = computeSketchContentRect(
            viewportW = 1200f,
            viewportH = 800f,
            imageWidth = 1000,
            imageHeight = 2000,
            padFraction = 0.04f
        )
        val (expandedX, expandedY) = normalizedToViewportPoint(norm, expandedRect)
        assertEquals(expandedRect.left + expandedRect.width * 0.25f, expandedX, 0.05f)
        assertEquals(expandedRect.top + expandedRect.height * 0.75f, expandedY, 0.05f)
    }

    @Test
    fun blankCanvasAspectLocksOnFirstStrokeAndPreservesCircleAcrossViewports() {
        val fullDockRect = computeSketchContentRect(300f, 150f, null, null)
        assertEquals(0f, fullDockRect.left, 0.01f)
        assertEquals(0f, fullDockRect.top, 0.01f)
        assertEquals(300f, fullDockRect.width, 0.01f)
        assertEquals(150f, fullDockRect.height, 0.01f)

        val boardState = SketchBoardState().apply { mode = SketchMode.WHITEBOARD }
        assertNull(boardState.blankCanvasAspect)

        boardState.lockBlankCanvasAspectIfUnset(300f / 150f)
        assertEquals(2.0f, boardState.blankCanvasAspect ?: -1f, 0.001f)
        val dockRect = resolveLiveSketchContentRect(300f, 150f, null, null, boardState.blankCanvasAspect)

        val circleViewportPts = listOf(130f to 75f, 150f to 55f, 170f to 75f, 150f to 95f)
        boardState.beginStroke(
            viewportToNormalizedPoint(
                circleViewportPts.first().first,
                circleViewportPts.first().second,
                dockRect,
                300f,
                150f
            )
        )
        for ((px, py) in circleViewportPts.drop(1)) {
            boardState.moveStroke(viewportToNormalizedPoint(px, py, dockRect, 300f, 150f))
        }
        boardState.finishStroke()
        assertEquals(1, boardState.strokes.size)

        val expandedRect = resolveLiveSketchContentRect(900f, 300f, null, null, boardState.blankCanvasAspect)
        assertEquals(150f, expandedRect.left, 0.01f)
        assertEquals(600f, expandedRect.width, 0.01f)
        assertEquals(300f, expandedRect.height, 0.01f)

        val expandedPts = boardState.strokes.first().points.map { normalizedToViewportPoint(it, expandedRect) }
        assertEquals(80f, expandedPts.maxOf { it.first } - expandedPts.minOf { it.first }, 0.05f)
        assertEquals(80f, expandedPts.maxOf { it.second } - expandedPts.minOf { it.second }, 0.05f)

        boardState.lockBlankCanvasAspectIfUnset(900f / 300f)
        assertEquals(2.0f, boardState.resolveExportAspect(), 0.001f)
        boardState.beginStroke(viewportToNormalizedPoint(60f, 150f, expandedRect, 900f, 300f))
        boardState.moveStroke(viewportToNormalizedPoint(120f, 150f, expandedRect, 900f, 300f))
        boardState.finishStroke()
        assertEquals(2, boardState.strokes.size)
        assertTrue(boardState.strokes.last().points.first().x < 0f)

        val exportLayout = computeSketchExportLayout(
            strokes = boardState.strokes,
            bgWidth = null,
            bgHeight = null,
            fallbackAspect = boardState.resolveExportAspect(),
            maxDimPx = 1280
        )
        assertEquals(2.0f, exportLayout.contentRect.width / exportLayout.contentRect.height, 0.01f)

        boardState.undo()
        assertEquals(2.0f, boardState.blankCanvasAspect ?: -1f, 0.001f)
        boardState.undo()
        assertTrue(boardState.strokes.isEmpty())
        assertNull(boardState.blankCanvasAspect)

        // Aborted 1-point arrow tap must not lock aspect
        boardState.activeTool = SketchTool.ARROW
        boardState.lockBlankCanvasAspectIfUnset(3.0f)
        boardState.beginStroke(SketchPoint(0.5f, 0.5f))
        boardState.finishStroke()
        assertTrue(boardState.strokes.isEmpty())
        assertNull(boardState.blankCanvasAspect)

        // clearBoard unlocks blankCanvasAspect
        boardState.activeTool = SketchTool.PEN
        boardState.lockBlankCanvasAspectIfUnset(1.5f)
        boardState.beginStroke(SketchPoint(0.2f, 0.2f))
        boardState.finishStroke()
        assertEquals(1.5f, boardState.blankCanvasAspect ?: -1f, 0.001f)
        boardState.clearBoard()
        assertTrue(boardState.strokes.isEmpty())
        assertNull(boardState.blankCanvasAspect)
        assertEquals(SketchStatusCode.BOARD_CLEARED, boardState.statusCode)
    }

    @Test
    fun arrowHeadGeometryProducesSymmetricWingsAndRejectsZeroLength() {
        assertNull(computeArrowHeadGeometry(10f, 10f, 10f, 10f))
        assertNull(computeArrowHeadGeometry(Float.NaN, 0f, 20f, 20f))

        val geom = computeArrowHeadGeometry(0f, 100f, 100f, 100f, headLengthPx = 24f)
        assertNotNull(geom)
        geom!!
        assertTrue(geom.wing1X < 100f && geom.wing2X < 100f)
        assertEquals(geom.wing1X, geom.wing2X, 0.01f)
        assertEquals(100f, (geom.wing1Y + geom.wing2Y) * 0.5f, 0.01f)
        assertTrue(abs(geom.wing1Y - 100f) > 1f)
        assertEquals(24f, hypot(100f - geom.wing1X, 100f - geom.wing1Y), 0.1f)
    }

    @Test
    fun computeSketchExportLayoutPreservesLetterboxMarginStrokesWithoutCropping() {
        val strokes = listOf(
            SketchStroke(
                id = 1L,
                tool = SketchTool.ARROW,
                colorId = SketchColorId.ACCENT_RED,
                points = listOf(SketchPoint(-1.35f, 0.25f), SketchPoint(0.20f, 0.50f))
            ),
            SketchStroke(
                id = 2L,
                tool = SketchTool.PEN,
                colorId = SketchColorId.ACCENT_CYAN,
                points = listOf(SketchPoint(2.10f, -0.25f), SketchPoint(1.80f, 1.22f))
            )
        )
        val layout = computeSketchExportLayout(strokes, bgWidth = 1000, bgHeight = 2000, maxDimPx = 1280)
        assertTrue(maxOf(layout.widthPx, layout.heightPx) <= 1280)
        assertEquals(0.5f, layout.contentRect.width / layout.contentRect.height, 0.01f)
        assertTrue(layout.contentRect.left > 0f && layout.contentRect.top > 0f)
        for (stroke in strokes) {
            for (pt in stroke.points) {
                val (px, py) = normalizedToViewportPoint(pt, layout.contentRect)
                assertTrue(px in 0f..layout.widthPx.toFloat())
                assertTrue(py in 0f..layout.heightPx.toFloat())
            }
        }

        val tallLayout = computeSketchExportLayout(emptyList(), bgWidth = 100, bgHeight = 1600, maxDimPx = 1280)
        assertEquals(1280, tallLayout.heightPx)
        assertEquals(0.0625f, tallLayout.contentRect.width / tallLayout.contentRect.height, 0.001f)

        val panoLayout = computeSketchExportLayout(emptyList(), bgWidth = 3200, bgHeight = 100, maxDimPx = 1280)
        assertEquals(1280, panoLayout.widthPx)
        assertEquals(32.0f, panoLayout.contentRect.width / panoLayout.contentRect.height, 0.1f)
    }

    @Test
    fun resolveExifTransformSpecHandlesAllOrientations() {
        assertTrue(resolveExifTransformSpec(ExifInterface.ORIENTATION_UNDEFINED).isIdentity)
        assertTrue(resolveExifTransformSpec(ExifInterface.ORIENTATION_NORMAL).isIdentity)
        assertTrue(resolveExifTransformSpec(ExifInterface.ORIENTATION_FLIP_HORIZONTAL).flipHorizontal)
        assertEquals(180f, resolveExifTransformSpec(ExifInterface.ORIENTATION_ROTATE_180).rotationDegrees, 0.01f)
        assertTrue(resolveExifTransformSpec(ExifInterface.ORIENTATION_FLIP_VERTICAL).flipVertical)
        val transpose = resolveExifTransformSpec(ExifInterface.ORIENTATION_TRANSPOSE)
        assertEquals(270f, transpose.rotationDegrees, 0.01f)
        assertTrue(transpose.flipHorizontal)
        assertEquals(90f, resolveExifTransformSpec(ExifInterface.ORIENTATION_ROTATE_90).rotationDegrees, 0.01f)
        val transverse = resolveExifTransformSpec(ExifInterface.ORIENTATION_TRANSVERSE)
        assertEquals(90f, transverse.rotationDegrees, 0.01f)
        assertTrue(transverse.flipHorizontal)
        assertEquals(270f, resolveExifTransformSpec(ExifInterface.ORIENTATION_ROTATE_270).rotationDegrees, 0.01f)
    }

    @Test
    fun handwritingStrictlyDisablesHoldToSnapWhileWhiteboardEnablesSnapAndTwoStepUndo() {
        val board = SketchBoardState()
        assertEquals(SketchMode.HANDWRITING, board.mode)
        // Whiteboard tool/color preferences are preserved while HANDWRITING forces PEN + INK_PRIMARY
        board.activeTool = SketchTool.ARROW
        board.activeColor = SketchColorId.ACCENT_RED
        assertEquals(SketchTool.PEN, board.effectiveTool)
        assertEquals(SketchColorId.INK_PRIMARY, board.effectiveColorId)

        val horizLinePts = (0..10).map { i -> SketchPoint(0.15f + 0.65f * (i / 10f), 0.50f + 0.01f * (i / 10f)) }
        board.beginStroke(horizLinePts.first())
        for (pt in horizLinePts.drop(1)) {
            board.moveStroke(pt)
        }
        val anchor = GestureHoldAnchor(horizLinePts.first())
        assertFalse("HANDWRITING must never schedule hold-to-snap", anchor.canScheduleSnap(board))
        assertNull("HANDWRITING must never snap stroke", board.tryHoldSnapActiveStroke(1.6f))
        board.finishStroke()
        assertEquals(1, board.strokes.size)
        assertNull(board.strokes.first().shapeKind)
        assertEquals(SketchColorId.INK_PRIMARY, board.strokes.first().colorId)

        // Switching to WHITEBOARD restores user's chosen tool/color and enables PEN hold-to-snap
        board.mode = SketchMode.WHITEBOARD
        assertEquals(SketchTool.ARROW, board.effectiveTool)
        assertEquals(SketchColorId.ACCENT_RED, board.effectiveColorId)
        board.activeTool = SketchTool.PEN
        board.beginStroke(horizLinePts.first())
        for (pt in horizLinePts.drop(1)) {
            board.moveStroke(pt)
        }
        assertTrue("WHITEBOARD PEN must allow hold-to-snap", anchor.canScheduleSnap(board))
        assertEquals(SketchShapeKind.LINE, board.tryHoldSnapActiveStroke(1.6f))
        assertEquals(SketchStatusCode.SNAPPED_LINE, board.statusCode)
        board.finishStroke()
        assertEquals(2, board.strokes.size)
        assertEquals(SketchShapeKind.LINE, board.strokes.last().shapeKind)

        // First undo reverts snapped line back to raw freehand stroke; second undo removes stroke
        board.undo()
        assertEquals(2, board.strokes.size)
        assertNull(board.strokes.last().shapeKind)
        board.undo()
        assertEquals(1, board.strokes.size)
    }

    @Test
    fun themeTokensSurfaceHeaderSuppressionAndCapabilityGatedExportCallbacksBehaveCleanly() {
        val dark = DuoThemePreset.DARK.toSketchPalette()
        val light = DuoThemePreset.LIGHT.toSketchPalette()
        val eink = DuoThemePreset.EINK.toSketchPalette()
        assertEquals(Color(0xFF0A0C10), dark.canvasBackground)
        assertEquals(Color(0xFFF3F6FB), dark.colorFor(SketchColorId.INK_PRIMARY))
        assertEquals(Color(0xFFFFFFFF), light.canvasBackground)
        assertEquals(Color(0xFF111827), light.colorFor(SketchColorId.INK_PRIMARY))
        assertEquals(Color(0xFFFFFFFF), eink.canvasBackground)
        assertEquals(Color(0xFF000000), eink.colorFor(SketchColorId.INK_PRIMARY))
        assertTrue(eink.isEink)
        assertFalse(dark.isEink)
        assertEquals(dark, dark.resolvedExportPalette())
        assertEquals(eink, eink.resolvedExportPalette())

        // Independent exportPalette lets an E-Ink display theme export dark/color PNGs cleanly
        val einkWithDarkExport = DuoEinkSketchPalette.copy(exportPalette = DuoDarkSketchPalette)
        assertTrue(einkWithDarkExport.isEink)
        assertEquals(Color(0xFFFFFFFF), einkWithDarkExport.canvasBackground)
        assertEquals(DuoDarkSketchPalette, einkWithDarkExport.resolvedExportPalette())
        assertEquals(Color(0xFF0A0C10), einkWithDarkExport.resolvedExportPalette().canvasBackground)
        assertEquals(Color(0xFF7CC4FA), einkWithDarkExport.resolvedExportPalette().colorFor(SketchColorId.ACCENT_CYAN))

        // Zero dead/no-op export buttons when callbacks == NONE (M3-1)
        val m31WhiteboardActions = DuoSketchPanelMeta.visibleActions(SketchMode.WHITEBOARD, DuoSketchCallbacks.NONE)
        assertFalse(m31WhiteboardActions.any { it is KeyAction.RequestSketchExport })
        assertFalse(KeyAction.PasteSketchBackground in m31WhiteboardActions)
        assertFalse(KeyAction.PickSketchBackground in m31WhiteboardActions)

        // Capability-gated callbacks expose matching actions cleanly when supplied
        val fullCallbacks = DuoSketchCallbacks(
            onRequestExport = {},
            onPasteBackground = {},
            onPickBackground = {},
            canCommitImage = true
        )
        val m33WhiteboardActions = DuoSketchPanelMeta.visibleActions(SketchMode.WHITEBOARD, fullCallbacks)
        assertTrue(KeyAction.RequestSketchExport(SketchExportTarget.COMMIT_CONTENT) in m33WhiteboardActions)
        assertTrue(KeyAction.RequestSketchExport(SketchExportTarget.CLIPBOARD_PNG) in m33WhiteboardActions)
        assertTrue(KeyAction.RequestSketchExport(SketchExportTarget.SAVE_GALLERY) in m33WhiteboardActions)
        assertTrue(KeyAction.PasteSketchBackground in m33WhiteboardActions)
        assertTrue(KeyAction.PickSketchBackground in m33WhiteboardActions)

        // Header slot suppresses CandidateBar in WHITEBOARD while allowing it in HANDWRITING
        val composingSnap = EngineSnapshot(isComposing = true, preedit = "ni")
        val hwSurface = DuoKeyboardSurfaceState(
            snapshot = composingSnap,
            layout = BuiltInLayouts.qwerty(),
            isReady = true,
            heightFraction = 0.75f,
            isOverlayMode = false,
            activePanel = KeyboardPanel.SKETCH,
            sketchMode = SketchMode.HANDWRITING,
            candidatesExpanded = true,
            toolbarMode = ToolbarMode.FULL
        )
        assertEquals(HeaderSlotMode.CANDIDATES, hwSurface.resolveHeaderSlotMode())
        assertTrue(hwSurface.showsExpandedCandidates())

        val wbSurface = hwSurface.copy(sketchMode = SketchMode.WHITEBOARD)
        assertEquals(HeaderSlotMode.TOOLBAR, wbSurface.resolveHeaderSlotMode())
        assertFalse(wbSurface.showsExpandedCandidates())
    }

    @Test
    fun whiteboardToHandwritingClosePreservesWhiteboardStrokesAndScrubsUndoHistory() {
        val board = SketchBoardState()
        board.mode = SketchMode.WHITEBOARD
        board.lockBlankCanvasAspectIfUnset(1.8f)
        board.beginStroke(SketchPoint(0.1f, 0.2f))
        board.moveStroke(SketchPoint(0.6f, 0.2f))
        board.finishStroke()
        assertEquals(1, board.strokes.size)
        assertEquals(SketchMode.WHITEBOARD, board.strokes[0].originMode)

        // Switch to HANDWRITING and draw 2 strokes
        board.mode = SketchMode.HANDWRITING
        board.beginStroke(SketchPoint(0.2f, 0.5f))
        board.moveStroke(SketchPoint(0.5f, 0.6f))
        board.finishStroke()
        board.beginStroke(SketchPoint(0.3f, 0.7f))
        board.moveStroke(SketchPoint(0.7f, 0.7f))
        board.finishStroke()
        assertEquals(3, board.strokes.size)
        assertEquals(SketchMode.HANDWRITING, board.strokes[1].originMode)
        assertEquals(SketchMode.HANDWRITING, board.strokes[2].originMode)

        // Closing HANDWRITING clears ONLY HANDWRITING strokes while preserving WHITEBOARD art & aspect
        board.clearHandwritingStrokesSilent()
        assertEquals(1, board.strokes.size)
        assertEquals(SketchMode.WHITEBOARD, board.strokes.single().originMode)
        assertEquals(1.8f, board.blankCanvasAspect ?: -1f, 1e-4f)
        assertTrue(board.canUndo)

        // Undo in Whiteboard removes the WHITEBOARD stroke cleanly and never resurrects HANDWRITING strokes
        board.undo()
        assertTrue(board.strokes.isEmpty())
        assertNull(board.blankCanvasAspect)
        assertFalse(board.canUndo)
    }

    @Test
    fun statusNonceIncrementsOnRepeatedIdenticalStatuses() {
        val board = SketchBoardState()
        val initial = board.statusNonce
        board.showStatus(SketchStatusCode.SNAPPED_LINE)
        val afterFirst = board.statusNonce
        board.showStatus(SketchStatusCode.SNAPPED_LINE)
        val afterSecond = board.statusNonce
        assertEquals(SketchStatusCode.SNAPPED_LINE, board.statusCode)
        assertTrue(afterFirst > initial)
        assertTrue(afterSecond > afterFirst)
    }

    @Test
    fun undoRestoresBlankCanvasAspectAfterClearBoardAndAfterErasingLastStroke() {
        val board = SketchBoardState().apply { mode = SketchMode.WHITEBOARD }

        // 1) clearBoard() -> expand -> undo() restores locked blankCanvasAspect
        board.lockBlankCanvasAspectIfUnset(2.0f)
        board.beginStroke(SketchPoint(0.2f, 0.5f))
        board.moveStroke(SketchPoint(0.8f, 0.5f))
        board.finishStroke()
        assertEquals(2.0f, board.blankCanvasAspect ?: -1f, 1e-4f)

        board.clearBoard()
        assertTrue(board.strokes.isEmpty())
        assertNull(board.blankCanvasAspect)
        board.lastCanvasAspect = 0.95f

        board.undo()
        assertEquals(1, board.strokes.size)
        assertEquals(
            "Undo after clearBoard must restore original blankCanvasAspect",
            2.0f,
            board.blankCanvasAspect ?: -1f,
            1e-4f
        )

        // 2) Erase last stroke -> undo() restores locked blankCanvasAspect
        board.activeTool = SketchTool.ERASER
        board.beginStroke(SketchPoint(0.5f, 0.5f), contentWidthPx = 400f, contentHeightPx = 200f)
        board.finishStroke()
        assertTrue(board.strokes.isEmpty())
        assertNull(board.blankCanvasAspect)

        board.undo()
        assertEquals(1, board.strokes.size)
        assertEquals(
            "Undo after erasing last stroke must restore original blankCanvasAspect",
            2.0f,
            board.blankCanvasAspect ?: -1f,
            1e-4f
        )
    }

    @Test
    fun adaptiveSketchPanelLayoutMetricsGuaranteeDrawableCanvasAtCompactHeights() {
        for (availableDp in listOf(80f, 109f, 130f, 150f, 209f, 210f, 320f)) {
            for (isWhiteboard in listOf(false, true)) {
                val metrics = resolveSketchPanelLayoutMetrics(
                    availableHeightDp = availableDp,
                    isWhiteboard = isWhiteboard,
                    defaultVerticalPaddingDp = 6f
                )
                val chromeDp = metrics.totalChromeHeightDp(isWhiteboard)
                val canvasDp = availableDp - chromeDp
                assertTrue(
                    "Canvas height must stay >= 35% of ${availableDp}dp (isWhiteboard=$isWhiteboard, " +
                        "chrome=${chromeDp}dp, canvas=${canvasDp}dp)",
                    canvasDp >= availableDp * 0.35f - 0.01f
                )
                assertTrue(metrics.headerRowHeightDp > 0f && metrics.bottomBarHeightDp > 0f)
            }
        }
        // Standard height (>= 210dp) keeps comfortable default dimensions
        val normal = resolveSketchPanelLayoutMetrics(240f, isWhiteboard = true, defaultVerticalPaddingDp = 6f)
        assertEquals(34f, normal.headerRowHeightDp, 1e-4f)
        assertEquals(34f, normal.toolRowHeightDp, 1e-4f)
        assertEquals(44f, normal.bottomBarHeightDp, 1e-4f)
    }

    @Test
    fun twoPointDownUpArrowReleasePreservesLiftedEndpoint() {
        val board = SketchBoardState().apply {
            mode = SketchMode.WHITEBOARD
            activeTool = SketchTool.ARROW
        }
        val canvasSize = IntSize(400, 200)
        board.lockBlankCanvasAspectIfUnset(2.0f)
        val rect = resolveLiveSketchContentRect(400f, 200f, null, null, board.blankCanvasAspect)
        val downNorm = viewportToNormalizedPoint(80f, 50f, rect, 400f, 200f)
        board.beginStroke(downNorm, rect.width, rect.height)

        // Immediate lift at (320, 150) without intermediate move events must still commit a 2-point arrow
        processGestureRelease(board, Offset(320f, 150f), canvasSize)
        board.finishStroke()

        assertEquals(1, board.strokes.size)
        val arrow = board.strokes.single()
        assertEquals(SketchTool.ARROW, arrow.tool)
        assertEquals(2, arrow.points.size)
        assertEquals(0.20f, arrow.points[0].x, 0.001f)
        assertEquals(0.25f, arrow.points[0].y, 0.001f)
        assertEquals(0.80f, arrow.points[1].x, 0.001f)
        assertEquals(0.75f, arrow.points[1].y, 0.001f)
    }

    @Test
    fun handwritingUndoBoundaryPreservesWhiteboardStrokesWhenMixed() {
        val board = SketchBoardState()
        board.mode = SketchMode.WHITEBOARD
        board.beginStroke(SketchPoint(0.1f, 0.2f))
        board.moveStroke(SketchPoint(0.8f, 0.2f))
        board.finishStroke()
        val whiteboardStrokeId = board.strokes.single().id

        board.mode = SketchMode.HANDWRITING
        assertFalse(
            "Handwriting undo must stay disabled when only WHITEBOARD strokes exist",
            board.hasHandwritingStrokes
        )
        assertFalse(
            "undoLastHandwritingStroke must be a no-op when only WHITEBOARD strokes exist",
            board.undoLastHandwritingStroke()
        )
        assertEquals(listOf(whiteboardStrokeId), board.strokes.map { it.id })

        board.beginStroke(SketchPoint(0.3f, 0.5f))
        board.moveStroke(SketchPoint(0.6f, 0.7f))
        board.finishStroke()
        assertTrue(board.hasHandwritingStrokes)
        assertEquals(2, board.strokes.size)

        assertTrue(board.undoLastHandwritingStroke())
        assertFalse(board.hasHandwritingStrokes)
        assertEquals(
            "Undoing the sole HANDWRITING stroke must preserve existing WHITEBOARD stroke",
            listOf(whiteboardStrokeId),
            board.strokes.map { it.id }
        )
        assertFalse(board.undoLastHandwritingStroke())
        assertEquals(listOf(whiteboardStrokeId), board.strokes.map { it.id })
    }

    @Test
    fun exportSnapshotFiltersOutHandwritingStrokesAndAllowSendFallbackExposesSendAction() {
        val board = SketchBoardState()
        assertTrue(board.exportSnapshot().isEmpty)

        board.mode = SketchMode.HANDWRITING
        board.beginStroke(SketchPoint(0.2f, 0.3f))
        board.moveStroke(SketchPoint(0.6f, 0.7f))
        board.finishStroke()
        assertTrue(
            "Transient handwriting strokes alone must produce an empty whiteboard export snapshot",
            board.exportSnapshot().isEmpty
        )

        board.mode = SketchMode.WHITEBOARD
        board.beginStroke(SketchPoint(0.1f, 0.2f))
        board.moveStroke(SketchPoint(0.9f, 0.8f))
        board.finishStroke()
        val snapshot = board.exportSnapshot()
        assertFalse(snapshot.isEmpty)
        assertEquals(1, snapshot.strokes.size)
        assertEquals(SketchMode.WHITEBOARD, snapshot.strokes.single().originMode)

        val widthPx = SketchBitmapExporter.computeExportStrokeWidthPx(
            contentRect = dev.duoime.core.sketch.SketchRect(0f, 0f, 1000f, 600f),
            strokeWidthFraction = SketchStroke.DEFAULT_STROKE_WIDTH_FRACTION
        )
        assertEquals(6.6f, widthPx, 0.05f)

        // Decision 4A: allowSendFallback exposes Send button even when canCommitImage == false
        val fallbackOnlyCallbacks = DuoSketchCallbacks(
            onRequestExport = {},
            canCommitImage = false,
            allowSendFallback = true
        )
        val fallbackActions = DuoSketchPanelMeta.visibleActions(SketchMode.WHITEBOARD, fallbackOnlyCallbacks)
        assertTrue(KeyAction.RequestSketchExport(SketchExportTarget.COMMIT_CONTENT) in fallbackActions)
        assertTrue(KeyAction.RequestSketchExport(SketchExportTarget.CLIPBOARD_PNG) in fallbackActions)
        assertTrue(KeyAction.RequestSketchExport(SketchExportTarget.SAVE_GALLERY) in fallbackActions)

        val noSendCallbacks = DuoSketchCallbacks(
            onRequestExport = {},
            canCommitImage = false,
            allowSendFallback = false
        )
        val noSendActions = DuoSketchPanelMeta.visibleActions(SketchMode.WHITEBOARD, noSendCallbacks)
        assertFalse(KeyAction.RequestSketchExport(SketchExportTarget.COMMIT_CONTENT) in noSendActions)
        assertTrue(KeyAction.RequestSketchExport(SketchExportTarget.CLIPBOARD_PNG) in noSendActions)
        assertTrue(KeyAction.RequestSketchExport(SketchExportTarget.SAVE_GALLERY) in noSendActions)

        // All new M3-3 status codes update statusNonce cleanly
        for (code in SketchStatusCode.entries) {
            val prev = board.statusNonce
            board.showStatus(code)
            assertEquals(code, board.statusCode)
            assertTrue(board.statusNonce > prev)
        }
    }

    @Test
    fun boardResetGenerationIncrementsMonotonicallyOnClearAndBackgroundReplacement() {
        val board = SketchBoardState().apply { mode = SketchMode.WHITEBOARD }
        assertEquals(0L, board.boardResetGeneration)

        // Normal strokes and status updates do not advance boardResetGeneration
        board.beginStroke(SketchPoint(0.2f, 0.2f))
        board.moveStroke(SketchPoint(0.7f, 0.7f))
        board.finishStroke()
        board.showStatus(SketchStatusCode.BG_PASTED)
        assertEquals(0L, board.boardResetGeneration)

        // clearBoard() increments boardResetGeneration
        board.clearBoard()
        val afterClearBoard = board.boardResetGeneration
        assertTrue(afterClearBoard > 0L)

        // clearAllSilent() increments boardResetGeneration
        board.clearAllSilent()
        val afterClearAll = board.boardResetGeneration
        assertTrue(afterClearAll > afterClearBoard)

        // setBackgroundBitmap(...) increments boardResetGeneration
        board.setBackgroundBitmap(null)
        assertTrue(board.boardResetGeneration > afterClearAll)
    }

    @Test
    fun pinnedModeLocksBoardModeCancelActiveGestureAndFiresOnShapeSnapped() {
        val wbBoard = SketchBoardState(pinnedMode = SketchMode.WHITEBOARD)
        assertEquals(SketchMode.WHITEBOARD, wbBoard.pinnedMode)
        assertEquals(SketchMode.WHITEBOARD, wbBoard.mode)
        wbBoard.mode = SketchMode.HANDWRITING
        assertEquals("Pinned WHITEBOARD board must ignore mode mutation", SketchMode.WHITEBOARD, wbBoard.mode)
        wbBoard.activeTool = SketchTool.ARROW
        wbBoard.activeColor = SketchColorId.ACCENT_RED
        assertEquals(SketchTool.ARROW, wbBoard.effectiveTool)
        assertEquals(SketchColorId.ACCENT_RED, wbBoard.effectiveColorId)

        val hwBoard = SketchBoardState(pinnedMode = SketchMode.HANDWRITING)
        assertEquals(SketchMode.HANDWRITING, hwBoard.pinnedMode)
        assertEquals(SketchMode.HANDWRITING, hwBoard.mode)
        hwBoard.mode = SketchMode.WHITEBOARD
        assertEquals("Pinned HANDWRITING board must ignore mode mutation", SketchMode.HANDWRITING, hwBoard.mode)
        hwBoard.activeTool = SketchTool.ARROW
        hwBoard.activeColor = SketchColorId.ACCENT_RED
        assertEquals(SketchTool.PEN, hwBoard.effectiveTool)
        assertEquals(SketchColorId.INK_PRIMARY, hwBoard.effectiveColorId)

        // cancelActiveGesture drops only the in-flight stroke and preserves committed strokes
        wbBoard.activeTool = SketchTool.PEN
        wbBoard.beginStroke(SketchPoint(0.1f, 0.2f))
        wbBoard.moveStroke(SketchPoint(0.5f, 0.2f))
        wbBoard.finishStroke()
        assertEquals(1, wbBoard.strokes.size)

        wbBoard.beginStroke(SketchPoint(0.2f, 0.6f))
        wbBoard.moveStroke(SketchPoint(0.7f, 0.6f))
        assertNotNull(wbBoard.activeStroke)
        wbBoard.cancelActiveGesture()
        assertNull(wbBoard.activeStroke)
        assertEquals(1, wbBoard.strokes.size)

        // SketchStrokeListener.onShapeSnapped fires when tryHoldSnapActiveStroke snaps a shape
        val snapped = mutableListOf<SketchShapeKind>()
        wbBoard.strokeListener = object : SketchStrokeListener {
            override fun onShapeSnapped(kind: SketchShapeKind) {
                snapped += kind
            }
        }
        val horizLinePts = (0..10).map { i -> SketchPoint(0.15f + 0.65f * (i / 10f), 0.50f + 0.01f * (i / 10f)) }
        wbBoard.beginStroke(horizLinePts.first())
        for (pt in horizLinePts.drop(1)) {
            wbBoard.moveStroke(pt)
        }
        assertEquals(SketchShapeKind.LINE, wbBoard.tryHoldSnapActiveStroke(1.6f))
        assertEquals(listOf(SketchShapeKind.LINE), snapped)
    }

    @Test
    fun stripAndFullscreenChromeLayoutMetricsAndPngBytesExportCallbacksWorkCleanly() {
        // STRIP chrome keeps >= 55% canvas height across compact 64..100dp auxiliary strips
        for (stripHeightDp in listOf(64f, 72f, 84f, 100f)) {
            val metrics = resolveSketchPanelLayoutMetrics(
                availableHeightDp = stripHeightDp,
                isWhiteboard = true,
                chrome = SketchChrome.STRIP
            )
            assertEquals(0f, metrics.headerRowHeightDp, 1e-4f)
            assertEquals(0f, metrics.bottomBarHeightDp, 1e-4f)
            assertTrue(metrics.toolRowHeightDp > 0f)
            val chromeDp = metrics.totalChromeHeightDp(isWhiteboard = true, chrome = SketchChrome.STRIP)
            val canvasDp = stripHeightDp - chromeDp
            assertTrue(
                "STRIP canvas height must be >= 55% at ${stripHeightDp}dp (chrome=$chromeDp, canvas=$canvasDp)",
                canvasDp >= stripHeightDp * 0.55f - 0.01f
            )
        }

        // FULLSCREEN chrome hides header and conditionally omits bottom bar
        val fullscreenNoBottom = resolveSketchPanelLayoutMetrics(
            availableHeightDp = 240f,
            isWhiteboard = true,
            chrome = SketchChrome.FULLSCREEN,
            hasBottomBar = false
        )
        assertEquals(0f, fullscreenNoBottom.headerRowHeightDp, 1e-4f)
        assertEquals(0f, fullscreenNoBottom.bottomBarHeightDp, 1e-4f)
        assertTrue(fullscreenNoBottom.toolRowHeightDp > 0f)

        val fullscreenWithBottom = resolveSketchPanelLayoutMetrics(
            availableHeightDp = 120f,
            isWhiteboard = true,
            chrome = SketchChrome.FULLSCREEN,
            hasBottomBar = true
        )
        assertEquals(0f, fullscreenWithBottom.headerRowHeightDp, 1e-4f)
        assertTrue(fullscreenWithBottom.bottomBarHeightDp > 0f)
        val fsCanvas = 120f - fullscreenWithBottom.totalChromeHeightDp(
            isWhiteboard = true,
            chrome = SketchChrome.FULLSCREEN
        )
        assertTrue(fsCanvas >= 120f * 0.35f - 0.01f)

        // In-process PNG bytes export callback exposes PNG_BYTES action cleanly
        val bytesCallbacks = DuoSketchCallbacks(
            hostActions = listOf(SketchHostAction(id = "expand", label = "Full", onClick = {})),
            onShapeSnapped = {},
            onExportPngBytes = {}
        )
        assertTrue(bytesCallbacks.canExport)
        assertTrue(bytesCallbacks.canExportPngBytes)
        val actions = DuoSketchPanelMeta.visibleActions(SketchMode.WHITEBOARD, bytesCallbacks)
        assertTrue(KeyAction.RequestSketchExport(SketchExportTarget.PNG_BYTES) in actions)
        assertFalse(KeyAction.RequestSketchExport(SketchExportTarget.COMMIT_CONTENT) in actions)
        assertFalse(KeyAction.RequestSketchExport(SketchExportTarget.CLIPBOARD_PNG) in actions)

        // Empty and handwriting-only boards return null PNG bytes without touching Android Bitmap APIs
        val emptyBoard = SketchBoardState(pinnedMode = SketchMode.WHITEBOARD)
        assertNull(SketchBitmapExporter.exportBoardPngBytes(emptyBoard, DuoThemePreset.DARK))
        assertNull(SketchBitmapExporter.renderWhiteboardPngBytes(emptyBoard.exportSnapshot(), DuoDarkSketchPalette))

        val hwOnlyBoard = SketchBoardState(pinnedMode = SketchMode.HANDWRITING)
        hwOnlyBoard.beginStroke(SketchPoint(0.2f, 0.3f))
        hwOnlyBoard.moveStroke(SketchPoint(0.6f, 0.7f))
        hwOnlyBoard.finishStroke()
        assertNull(SketchBitmapExporter.exportBoardPngBytes(hwOnlyBoard, DuoThemePreset.EINK))
    }
}
