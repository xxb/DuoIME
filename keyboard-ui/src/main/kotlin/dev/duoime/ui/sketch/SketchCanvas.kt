/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 ShellDeck Contributors
 * Adapted for DuoIME
 */
package dev.duoime.ui.sketch

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.KeyAction
import dev.duoime.core.sketch.SketchMode
import dev.duoime.core.sketch.SketchPoint
import dev.duoime.core.sketch.SketchRect
import dev.duoime.core.sketch.SketchShapeKind
import dev.duoime.core.sketch.SketchStroke
import dev.duoime.core.sketch.SketchTool
import kotlin.math.hypot
import kotlin.math.roundToInt

private val SKETCH_SNAP_FEEDBACK_KEY = FeedbackKey(
    action = KeyAction.Custom("sketch_snap"),
    label = "",
    zone = FeedbackZone.ACTION
)

/**
 * Pure Compose Foundation drawing canvas for DuoIME's unified Handwriting & Whiteboard panel.
 *
 * Consumes pointer events directly via [awaitEachGesture] without stealing editor focus when
 * [inputEnabled] is `true`. Setting [inputEnabled] to `false` cancels any in-flight gesture and
 * renders the board read-only for single-active-editor gating. Hold-to-snap geometric recognition
 * is gated strictly to `boardState.mode == SketchMode.WHITEBOARD && boardState.effectiveTool == SketchTool.PEN`.
 */
@Composable
public fun SketchCanvas(
    boardState: SketchBoardState,
    onKeyPressDown: (FeedbackKey) -> Unit = {},
    modifier: Modifier = Modifier,
    onShapeSnapped: ((SketchShapeKind) -> Unit)? = null,
    inputEnabled: Boolean = true
) {
    val palette = LocalDuoSketchPalette.current
    val currentOnKeyPressDown by rememberUpdatedState(onKeyPressDown)
    val currentOnShapeSnapped by rememberUpdatedState(onShapeSnapped)
    val onSnapFeedback: (SketchShapeKind) -> Unit = { snappedKind ->
        currentOnKeyPressDown(SKETCH_SNAP_FEEDBACK_KEY)
        currentOnShapeSnapped?.invoke(snappedKind)
    }

    LaunchedEffect(boardState, inputEnabled) {
        if (!inputEnabled) {
            boardState.cancelActiveGesture()
        }
    }

    val pointerModifier = if (inputEnabled) {
        Modifier.pointerInput(boardState) {
            awaitEachGesture {
                trackSketchGesture(
                    boardState = boardState,
                    onSnapFeedback = onSnapFeedback,
                    canvasSizeProvider = { size }
                )
            }
        }
    } else {
        Modifier
    }

    Canvas(
        modifier = modifier
            .background(palette.canvasBackground)
            .clipToBounds()
            .onSizeChanged { canvasSize ->
                if (canvasSize.width > 0 &&
                    canvasSize.height > 0 &&
                    !boardState.hasBackgroundImage &&
                    boardState.blankCanvasAspect == null &&
                    boardState.strokes.isEmpty() &&
                    boardState.activeStroke == null
                ) {
                    boardState.lastCanvasAspect = canvasSize.width.toFloat() / canvasSize.height.toFloat()
                }
            }
            .then(pointerModifier)
    ) {
        if (size.width <= 1f || size.height <= 1f) return@Canvas

        drawDraftingGrid(palette.gridLine)
        val contentRect = resolveLiveSketchContentRect(
            viewportW = size.width,
            viewportH = size.height,
            imageWidth = boardState.backgroundWidthPx.takeIf { it > 0 },
            imageHeight = boardState.backgroundHeightPx.takeIf { it > 0 },
            lockedBlankAspect = boardState.blankCanvasAspect
        )
        drawBackgroundOrFrame(boardState, contentRect, palette.contentFrameBorder)

        for (stroke in boardState.strokes) {
            drawSketchStroke(stroke, contentRect, palette)
        }
        boardState.activeStroke?.let { live ->
            drawSketchStroke(live, contentRect, palette)
        }
        drawToolOverlay(boardState, contentRect, palette)
    }
}

internal class GestureHoldAnchor(
    initialPoint: SketchPoint,
    private val clockMs: () -> Long = dev.duoime.ui.util.DuoMonotonicClock::nowMillis
) {
    var anchorPoint: SketchPoint = initialPoint
    var anchorStartMs: Long = clockMs()
    var evaluatedAtAnchor: Boolean = false

    fun canScheduleSnap(boardState: SketchBoardState): Boolean {
        val pointCount = boardState.activeStroke?.points?.size ?: 0
        return boardState.mode == SketchMode.WHITEBOARD &&
            boardState.effectiveTool == SketchTool.PEN &&
            !evaluatedAtAnchor &&
            pointCount >= 5
    }

    fun remainingWaitMs(): Long = (anchorStartMs + HOLD_SNAP_DELAY_MS - clockMs()).coerceAtLeast(1L)

    fun evaluateHoldElapsed(): Boolean = !evaluatedAtAnchor && clockMs() - anchorStartMs >= HOLD_SNAP_DELAY_MS

    fun updatePosition(pt: SketchPoint) {
        if (hypot(pt.x - anchorPoint.x, pt.y - anchorPoint.y) > HOLD_SNAP_STILL_RADIUS_NORM) {
            anchorPoint = pt
            anchorStartMs = clockMs()
            evaluatedAtAnchor = false
        }
    }
}

private fun resolveCanvasPointAndRect(
    boardState: SketchBoardState,
    position: Offset,
    w: Float,
    h: Float
): Pair<SketchPoint, SketchRect> {
    val rect = resolveLiveSketchContentRect(
        viewportW = w,
        viewportH = h,
        imageWidth = boardState.backgroundWidthPx.takeIf { it > 0 },
        imageHeight = boardState.backgroundHeightPx.takeIf { it > 0 },
        lockedBlankAspect = boardState.blankCanvasAspect
    )
    return viewportToNormalizedPoint(position.x, position.y, rect, w, h) to rect
}

private suspend fun AwaitPointerEventScope.trackSketchGesture(
    boardState: SketchBoardState,
    onSnapFeedback: (SketchShapeKind) -> Unit,
    canvasSizeProvider: () -> IntSize
) {
    val down = awaitFirstDown(requireUnconsumed = false)
    down.consume()

    val initSize = canvasSizeProvider()
    val initW = initSize.width.toFloat().coerceAtLeast(1f)
    val initH = initSize.height.toFloat().coerceAtLeast(1f)
    if (!boardState.hasBackgroundImage) {
        boardState.lockBlankCanvasAspectIfUnset(initW / initH)
    }
    val (downNorm, initRect) = resolveCanvasPointAndRect(boardState, down.position, initW, initH)
    boardState.beginStroke(downNorm, initRect.width, initRect.height)

    val hold = GestureHoldAnchor(downNorm)
    try {
        while (true) {
            val event = if (hold.canScheduleSnap(boardState)) {
                withTimeoutOrNull(hold.remainingWaitMs()) { awaitPointerEvent() }
            } else {
                awaitPointerEvent()
            }
            if (event == null) {
                attemptHoldSnap(boardState, hold, onSnapFeedback)
                continue
            }
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            change.consume()
            if (change.pressed) {
                processGestureMove(boardState, change, hold, onSnapFeedback, canvasSizeProvider())
            } else {
                processGestureRelease(boardState, change, canvasSizeProvider())
                break
            }
        }
    } finally {
        boardState.finishStroke()
    }
}

private fun attemptHoldSnap(
    boardState: SketchBoardState,
    hold: GestureHoldAnchor,
    onSnapFeedback: (SketchShapeKind) -> Unit
) {
    hold.evaluatedAtAnchor = true
    boardState.tryHoldSnapActiveStroke(boardState.resolveExportAspect())?.let(onSnapFeedback)
}

internal fun processGestureRelease(boardState: SketchBoardState, releasePosition: Offset, curSize: IntSize) {
    val (curNorm, curRect) = resolveCanvasPointAndRect(
        boardState = boardState,
        position = releasePosition,
        w = curSize.width.toFloat().coerceAtLeast(1f),
        h = curSize.height.toFloat().coerceAtLeast(1f)
    )
    boardState.moveStroke(curNorm, curRect.width, curRect.height)
}

private fun processGestureRelease(boardState: SketchBoardState, change: PointerInputChange, curSize: IntSize) {
    processGestureRelease(boardState, change.position, curSize)
}

private fun processGestureMove(
    boardState: SketchBoardState,
    change: PointerInputChange,
    hold: GestureHoldAnchor,
    onSnapFeedback: (SketchShapeKind) -> Unit,
    curSize: IntSize
) {
    val (curNorm, curRect) = resolveCanvasPointAndRect(
        boardState = boardState,
        position = change.position,
        w = curSize.width.toFloat().coerceAtLeast(1f),
        h = curSize.height.toFloat().coerceAtLeast(1f)
    )
    hold.updatePosition(curNorm)
    if (hold.canScheduleSnap(boardState) && hold.evaluateHoldElapsed()) {
        attemptHoldSnap(boardState, hold, onSnapFeedback)
    }
    boardState.moveStroke(curNorm, curRect.width, curRect.height)
}

private fun DrawScope.drawDraftingGrid(gridColor: Color) {
    val stepX = (size.width / 6f).coerceAtLeast(18f)
    val stepY = (size.height / 4f).coerceAtLeast(18f)
    var gx = stepX
    while (gx < size.width) {
        drawLine(gridColor, Offset(gx, 0f), Offset(gx, size.height), strokeWidth = 1f)
        gx += stepX
    }
    var gy = stepY
    while (gy < size.height) {
        drawLine(gridColor, Offset(0f, gy), Offset(size.width, gy), strokeWidth = 1f)
        gy += stepY
    }
}

private fun DrawScope.drawBackgroundOrFrame(
    boardState: SketchBoardState,
    contentRect: SketchRect,
    frameBorderColor: Color
) {
    val imgBmp = boardState.backgroundImageBitmap
    if (imgBmp != null && boardState.hasBackgroundImage) {
        drawImage(
            image = imgBmp,
            dstOffset = IntOffset(contentRect.left.roundToInt(), contentRect.top.roundToInt()),
            dstSize = IntSize(
                contentRect.width.roundToInt().coerceAtLeast(1),
                contentRect.height.roundToInt().coerceAtLeast(1)
            )
        )
    } else if (isLetterboxedFrame(contentRect, size)) {
        drawRect(
            color = frameBorderColor,
            topLeft = Offset(contentRect.left, contentRect.top),
            size = Size(contentRect.width, contentRect.height),
            style = Stroke(width = 1f)
        )
    }
}

private fun isLetterboxedFrame(rect: SketchRect, viewport: Size): Boolean =
    rect.left > 1f || rect.top > 1f || rect.width < viewport.width - 1f || rect.height < viewport.height - 1f

private fun DrawScope.drawToolOverlay(
    boardState: SketchBoardState,
    contentRect: SketchRect,
    palette: DuoSketchPalette
) {
    val accent = palette.toolOverlayAccent
    boardState.eraserCursorNorm?.let { pt ->
        val (cx, cy) = normalizedToViewportPoint(pt, contentRect)
        val radiusPx = resolveEraserCursorRadiusPx(contentRect.width, contentRect.height)
        drawCircle(
            color = accent,
            radius = radiusPx,
            center = Offset(cx, cy),
            style = Stroke(width = 1.6f)
        )
    }
    val lasso = boardState.lassoPreviewPoints
    if (lasso.size >= 2) {
        val path = Path()
        val (x0, y0) = normalizedToViewportPoint(lasso[0], contentRect)
        path.moveTo(x0, y0)
        for (i in 1 until lasso.size) {
            val (px, py) = normalizedToViewportPoint(lasso[i], contentRect)
            path.lineTo(px, py)
        }
        path.close()
        if (!palette.isEink) {
            drawPath(path = path, color = accent.copy(alpha = 0.08f))
        }
        drawPath(
            path = path,
            color = accent,
            style = Stroke(
                width = 1.6f,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f)
            )
        )
    }
}

private fun DrawScope.drawSketchStroke(stroke: SketchStroke, contentRect: SketchRect, palette: DuoSketchPalette) {
    if (stroke.points.isEmpty()) return
    val baseDim = minOf(contentRect.width, contentRect.height).coerceAtLeast(1f)
    val widthPx = (baseDim * stroke.strokeWidthFraction).coerceIn(2.5f, 12f)
    val color = palette.colorFor(stroke.colorId)

    when (stroke.tool) {
        SketchTool.PEN -> drawPenStroke(stroke, contentRect, color, widthPx)
        SketchTool.ARROW -> drawArrowStroke(stroke, contentRect, color, widthPx)
        SketchTool.ERASER,
        SketchTool.LASSO -> Unit
    }
}

private fun DrawScope.drawArrowStroke(stroke: SketchStroke, contentRect: SketchRect, color: Color, widthPx: Float) {
    if (stroke.points.size < 2) return
    val (sx, sy) = normalizedToViewportPoint(stroke.points.first(), contentRect)
    val (ex, ey) = normalizedToViewportPoint(stroke.points.last(), contentRect)
    drawLine(
        color = color,
        start = Offset(sx, sy),
        end = Offset(ex, ey),
        strokeWidth = widthPx,
        cap = StrokeCap.Round
    )
    val headLen = (widthPx * 4.5f).coerceIn(12f, 36f)
    computeArrowHeadGeometry(sx, sy, ex, ey, headLengthPx = headLen)?.let { head ->
        drawLine(
            color = color,
            start = Offset(ex, ey),
            end = Offset(head.wing1X, head.wing1Y),
            strokeWidth = widthPx,
            cap = StrokeCap.Round
        )
        drawLine(
            color = color,
            start = Offset(ex, ey),
            end = Offset(head.wing2X, head.wing2Y),
            strokeWidth = widthPx,
            cap = StrokeCap.Round
        )
    }
}

private fun DrawScope.drawPenStroke(stroke: SketchStroke, contentRect: SketchRect, color: Color, widthPx: Float) {
    if (stroke.points.size == 1) {
        val (cx, cy) = normalizedToViewportPoint(stroke.points[0], contentRect)
        drawCircle(color = color, radius = widthPx * 0.55f, center = Offset(cx, cy))
        return
    }
    if (stroke.shapeKind == SketchShapeKind.LINE) {
        val (sx, sy) = normalizedToViewportPoint(stroke.points.first(), contentRect)
        val (ex, ey) = normalizedToViewportPoint(stroke.points.last(), contentRect)
        drawLine(
            color = color,
            start = Offset(sx, sy),
            end = Offset(ex, ey),
            strokeWidth = widthPx,
            cap = StrokeCap.Round
        )
        return
    }
    val path = buildPenPath(stroke, contentRect)
    drawPath(
        path = path,
        color = color,
        style = Stroke(width = widthPx, cap = StrokeCap.Round, join = StrokeJoin.Round)
    )
}

private fun buildPenPath(stroke: SketchStroke, contentRect: SketchRect): Path {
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
            path.quadraticTo(prevX, prevY, (prevX + cx) * 0.5f, (prevY + cy) * 0.5f)
            prevX = cx
            prevY = cy
        }
        path.lineTo(prevX, prevY)
    }
    return path
}
