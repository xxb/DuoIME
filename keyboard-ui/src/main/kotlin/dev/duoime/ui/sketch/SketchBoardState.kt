/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 ShellDeck Contributors
 * Adapted for DuoIME
 */
package dev.duoime.ui.sketch

import android.graphics.Bitmap
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.duoime.core.sketch.SketchColorId
import dev.duoime.core.sketch.SketchMode
import dev.duoime.core.sketch.SketchPoint
import dev.duoime.core.sketch.SketchShapeKind
import dev.duoime.core.sketch.SketchStatusCode
import dev.duoime.core.sketch.SketchStroke
import dev.duoime.core.sketch.SketchTool
import kotlin.math.hypot

internal const val HOLD_SNAP_DELAY_MS = 420L
internal const val HOLD_SNAP_STILL_RADIUS_NORM = 0.015f
internal const val HOLD_SNAP_REVERT_DRAG_NORM = 0.025f

/**
 * Interactive stroke lifecycle hooks emitted by [SketchBoardState] so `KeyboardController` can
 * drive debounced offline handwriting recognition without coupling `:keyboard-ui` to coroutines.
 */
interface SketchStrokeListener {
    fun onStrokeStarted(mode: SketchMode) = Unit

    fun onStrokesChanged(mode: SketchMode) = Unit
}

/**
 * Hoisted, Compose-observable state holder for DuoIME's unified handwriting & whiteboard canvas.
 *
 * Lives outside `ComposeView` inside `KeyboardController` so Display 2 Overlay <-> Display 0
 * Inline swaps preserve active strokes seamlessly.
 */
@Stable
class SketchBoardState {
    var mode by mutableStateOf(SketchMode.HANDWRITING)
    var activeTool by mutableStateOf(SketchTool.PEN)
    var activeColor by mutableStateOf(SketchColorId.INK_PRIMARY)
    val strokes = mutableStateListOf<SketchStroke>()
    var activeStroke by mutableStateOf<SketchStroke?>(null)
        internal set
    var backgroundImageBitmap by mutableStateOf<ImageBitmap?>(null)
        internal set
    var backgroundBitmap: Bitmap? = null
        private set
    var backgroundWidthPx by mutableIntStateOf(0)
        internal set
    var backgroundHeightPx by mutableIntStateOf(0)
        internal set
    var lastCanvasAspect by mutableFloatStateOf(DEFAULT_SKETCH_ASPECT)
        internal set
    var blankCanvasAspect by mutableStateOf<Float?>(null)
        internal set
    var statusCode by mutableStateOf<SketchStatusCode?>(null)
        internal set
    var statusArg by mutableIntStateOf(0)
        internal set
    var statusIsError by mutableStateOf(false)
        internal set
    var statusNonce: Long by mutableLongStateOf(0L)
        private set
    var boardResetGeneration: Long = 0L
        private set
    var eraserCursorNorm by mutableStateOf<SketchPoint?>(null)
        internal set
    var lassoPreviewPoints by mutableStateOf<List<SketchPoint>>(emptyList())
        internal set
    var canUndo by mutableStateOf(false)
        internal set

    val effectiveTool: SketchTool
        get() = if (mode == SketchMode.HANDWRITING) SketchTool.PEN else activeTool

    val effectiveColorId: SketchColorId
        get() = if (mode == SketchMode.HANDWRITING) SketchColorId.INK_PRIMARY else activeColor

    val hasBackgroundImage: Boolean
        get() = backgroundImageBitmap != null && backgroundWidthPx > 0 && backgroundHeightPx > 0

    val hasContent: Boolean
        get() = strokes.isNotEmpty() || activeStroke != null || hasBackgroundImage

    val hasHandwritingStrokes: Boolean
        get() = strokes.any { it.originMode == SketchMode.HANDWRITING }

    var strokeListener: SketchStrokeListener? = null

    fun handwritingStrokesSnapshot(): List<SketchStroke> = strokes.filter { it.originMode == SketchMode.HANDWRITING }

    /**
     * Attaches or clears the whiteboard background image using a decoded software [Bitmap].
     *
     * Never recycles the previous or incoming bitmap so Compose never renders a recycled backing.
     */
    fun setBackgroundBitmap(bitmap: Bitmap?) {
        boardResetGeneration++
        if (bitmap == null || bitmap.width <= 0 || bitmap.height <= 0 || bitmap.isRecycled) {
            backgroundBitmap = null
            backgroundImageBitmap = null
            backgroundWidthPx = 0
            backgroundHeightPx = 0
            if (strokes.isEmpty()) {
                blankCanvasAspect = null
            }
            return
        }
        backgroundBitmap = bitmap
        backgroundImageBitmap = bitmap.asImageBitmap()
        backgroundWidthPx = bitmap.width
        backgroundHeightPx = bitmap.height
        blankCanvasAspect = null
    }

    /**
     * Captures an immutable whiteboard snapshot (filtering out transient handwriting strokes)
     * for off-Main-thread PNG export via [SketchBitmapExporter].
     */
    fun exportSnapshot(): SketchExportSnapshot = SketchExportSnapshot(
        strokes = strokes.filter { it.originMode == SketchMode.WHITEBOARD },
        backgroundBitmap = backgroundBitmap?.takeUnless { it.isRecycled },
        aspectRatio = resolveExportAspect()
    )

    fun resolveExportAspect(): Float = blankCanvasAspect ?: lastCanvasAspect

    private val undoHistory = SketchUndoHistory(DEFAULT_SKETCH_UNDO_LIMIT)
    private var nextStrokeId: Long = 1L
    private var preEraseSnapshot: SketchUndoSnapshot? = null
    private var erasedAnyInGesture: Boolean = false
    private var erasedCountInGesture: Int = 0
    private var preSnapRawStroke: SketchStroke? = null
    private var snapAnchorPoint: SketchPoint? = null
    private var snappedDuringGesture: Boolean = false
    private var activeContentWidthPx: Float = 0f
    private var activeContentHeightPx: Float = 0f

    internal fun lockBlankCanvasAspectIfUnset(aspect: Float) {
        if (!aspect.isFinite() || aspect <= 0f) return
        if (!hasBackgroundImage && blankCanvasAspect == null) {
            blankCanvasAspect = aspect
            lastCanvasAspect = aspect
        }
    }

    fun beginStroke(normPoint: SketchPoint, contentWidthPx: Float = 0f, contentHeightPx: Float = 0f) {
        resetHoldSnapState()
        activeContentWidthPx = contentWidthPx
        activeContentHeightPx = contentHeightPx
        when (effectiveTool) {
            SketchTool.PEN,
            SketchTool.ARROW -> {
                eraserCursorNorm = null
                lassoPreviewPoints = emptyList()
                activeStroke = SketchStroke(
                    id = nextStrokeId++,
                    tool = effectiveTool,
                    colorId = effectiveColorId,
                    points = listOf(normPoint),
                    originMode = mode
                )
            }
            SketchTool.ERASER -> {
                activeStroke = null
                lassoPreviewPoints = emptyList()
                preEraseSnapshot = SketchUndoSnapshot(strokes.toList(), blankCanvasAspect)
                erasedAnyInGesture = false
                erasedCountInGesture = 0
                eraserCursorNorm = normPoint
                eraseSegmentImmediate(normPoint, normPoint)
            }
            SketchTool.LASSO -> {
                activeStroke = null
                eraserCursorNorm = null
                lassoPreviewPoints = listOf(normPoint)
            }
        }
        strokeListener?.onStrokeStarted(mode)
    }

    fun moveStroke(normPoint: SketchPoint, contentWidthPx: Float = 0f, contentHeightPx: Float = 0f) {
        if (contentWidthPx > 0f && contentHeightPx > 0f) {
            activeContentWidthPx = contentWidthPx
            activeContentHeightPx = contentHeightPx
        }
        when (effectiveTool) {
            SketchTool.ERASER -> {
                val prev = eraserCursorNorm ?: normPoint
                eraserCursorNorm = normPoint
                eraseSegmentImmediate(prev, normPoint)
                return
            }
            SketchTool.LASSO -> {
                val last = lassoPreviewPoints.lastOrNull()
                if (last == null || hypot(normPoint.x - last.x, normPoint.y - last.y) > 0.005f) {
                    lassoPreviewPoints = lassoPreviewPoints + normPoint
                }
                return
            }
            SketchTool.PEN,
            SketchTool.ARROW -> Unit
        }

        val current = activeStroke ?: return
        when (current.tool) {
            SketchTool.PEN -> movePenStroke(current, normPoint)
            SketchTool.ARROW -> {
                val start = current.points.firstOrNull() ?: normPoint
                activeStroke = current.copy(points = listOf(start, normPoint))
            }
            SketchTool.ERASER,
            SketchTool.LASSO -> Unit
        }
    }

    /**
     * Attempts hold-to-snap geometric recognition on the live pen stroke.
     * Strictly disabled in [SketchMode.HANDWRITING] so pausing mid-character never distorts ink.
     */
    internal fun tryHoldSnapActiveStroke(aspect: Float = resolveExportAspect()): SketchShapeKind? {
        if (mode != SketchMode.WHITEBOARD || effectiveTool != SketchTool.PEN || preSnapRawStroke != null) {
            return null
        }
        val current = activeStroke ?: return null
        val recognized = recognizeGeometricShape(current.points, aspect) ?: return null
        preSnapRawStroke = current
        snapAnchorPoint = current.points.lastOrNull()
        snappedDuringGesture = true
        activeStroke = current.copy(
            points = recognized.snappedPoints,
            shapeKind = recognized.kind
        )
        showShapeSnappedStatus(recognized.kind)
        return recognized.kind
    }

    fun finishStroke() {
        when (effectiveTool) {
            SketchTool.ERASER -> finishEraserGesture()
            SketchTool.LASSO -> finishLassoGesture()
            SketchTool.PEN,
            SketchTool.ARROW -> finishDrawGesture()
        }
        activeContentWidthPx = 0f
        activeContentHeightPx = 0f
        if (strokes.isEmpty() && !hasBackgroundImage) {
            blankCanvasAspect = null
        }
        strokeListener?.onStrokesChanged(mode)
    }

    fun undo() {
        cancelLiveGesture()
        val restored = undoHistory.popSnapshot()
        if (restored != null) {
            strokes.clear()
            strokes.addAll(restored.strokes)
            blankCanvasAspect = when {
                hasBackgroundImage -> blankCanvasAspect
                strokes.isEmpty() -> null
                else -> restored.blankCanvasAspect
            }
            canUndo = undoHistory.canUndo
        } else if (strokes.isNotEmpty()) {
            strokes.removeAt(strokes.lastIndex)
            if (strokes.isEmpty() && !hasBackgroundImage) {
                blankCanvasAspect = null
            }
        }
        strokeListener?.onStrokesChanged(mode)
    }

    /**
     * Undoes ONLY the most recent [SketchMode.HANDWRITING] stroke while keeping all
     * [SketchMode.WHITEBOARD] strokes untouched. Returns `true` if a handwriting stroke was removed.
     */
    fun undoLastHandwritingStroke(): Boolean {
        cancelLiveGesture()
        val lastHwIdx = strokes.indexOfLast { it.originMode == SketchMode.HANDWRITING }
        if (lastHwIdx < 0) return false
        if (lastHwIdx == strokes.lastIndex && strokes.all { it.originMode == SketchMode.HANDWRITING }) {
            undo()
            return true
        }
        val removedId = strokes.removeAt(lastHwIdx).id
        if (strokes.isEmpty() && !hasBackgroundImage) {
            blankCanvasAspect = null
        }
        undoHistory.filterStrokes(
            predicate = { it.id != removedId },
            currentStrokes = strokes.toList(),
            currentBlankCanvasAspect = blankCanvasAspect
        )
        canUndo = undoHistory.canUndo
        strokeListener?.onStrokesChanged(SketchMode.HANDWRITING)
        return true
    }

    /**
     * Interactive handwriting clear used by the Handwriting bottom bar: clears ONLY transient
     * [SketchMode.HANDWRITING] strokes while preserving any [SketchMode.WHITEBOARD] art, shows the
     * cleared status banner, and notifies [strokeListener].
     */
    fun clearHandwritingStrokesInteractive() {
        if (!hasHandwritingStrokes && activeStroke == null) return
        clearHandwritingStrokesSilent()
        showStatus(SketchStatusCode.BOARD_CLEARED)
        strokeListener?.onStrokesChanged(SketchMode.HANDWRITING)
    }

    fun clearBoard() {
        boardResetGeneration++
        cancelLiveGesture()
        if (strokes.isNotEmpty()) {
            pushUndoSnapshot(strokes.toList(), blankCanvasAspect)
            strokes.clear()
            if (!hasBackgroundImage) {
                blankCanvasAspect = null
            }
            showStatus(SketchStatusCode.BOARD_CLEARED)
        } else if (hasBackgroundImage) {
            backgroundBitmap = null
            backgroundImageBitmap = null
            backgroundWidthPx = 0
            backgroundHeightPx = 0
            blankCanvasAspect = null
            showStatus(SketchStatusCode.BOARD_CLEARED)
        }
        strokeListener?.onStrokesChanged(mode)
    }

    /**
     * Silently removes ONLY transient strokes created in [SketchMode.HANDWRITING], scrubbing them
     * out of [SketchUndoHistory] as well while preserving all [SketchMode.WHITEBOARD] art and
     * background images intact.
     */
    fun clearHandwritingStrokesSilent() {
        cancelLiveGesture()
        strokes.removeAll { it.originMode == SketchMode.HANDWRITING }
        if (strokes.isEmpty() && !hasBackgroundImage) {
            blankCanvasAspect = null
        }
        undoHistory.filterStrokes(
            predicate = { it.originMode != SketchMode.HANDWRITING },
            currentStrokes = strokes.toList(),
            currentBlankCanvasAspect = blankCanvasAspect
        )
        canUndo = undoHistory.canUndo
        clearStatus()
    }

    /**
     * Silently clears strokes, undo stack, live gesture state, and status banners.
     */
    fun clearStrokesSilent() {
        cancelLiveGesture()
        strokes.clear()
        undoHistory.clear()
        canUndo = false
        if (!hasBackgroundImage) {
            blankCanvasAspect = null
        }
        clearStatus()
    }

    /**
     * Silently clears both strokes and any attached background image (used on fresh editor entry).
     */
    fun clearAllSilent() {
        boardResetGeneration++
        backgroundBitmap = null
        backgroundImageBitmap = null
        backgroundWidthPx = 0
        backgroundHeightPx = 0
        clearStrokesSilent()
    }

    fun showStatus(code: SketchStatusCode, arg: Int = 0, isError: Boolean = false) {
        statusCode = code
        statusArg = arg
        statusIsError = isError
        statusNonce++
    }

    fun clearStatus() {
        statusCode = null
        statusArg = 0
        statusIsError = false
    }

    private fun cancelLiveGesture() {
        activeStroke = null
        eraserCursorNorm = null
        lassoPreviewPoints = emptyList()
        preEraseSnapshot = null
        erasedAnyInGesture = false
        erasedCountInGesture = 0
        activeContentWidthPx = 0f
        activeContentHeightPx = 0f
        resetHoldSnapState()
    }

    private fun movePenStroke(current: SketchStroke, normPoint: SketchPoint) {
        val preSnap = preSnapRawStroke
        val anchor = snapAnchorPoint
        if (preSnap != null && anchor != null) {
            if (hypot(normPoint.x - anchor.x, normPoint.y - anchor.y) > HOLD_SNAP_REVERT_DRAG_NORM) {
                resetHoldSnapState()
                activeStroke = preSnap.copy(points = preSnap.points + normPoint, shapeKind = null)
            }
            return
        }
        val last = current.points.lastOrNull()
        if (last == null || hypot(normPoint.x - last.x, normPoint.y - last.y) > 0.004f) {
            activeStroke = current.copy(points = current.points + normPoint)
        }
    }

    private fun finishDrawGesture() {
        val finished = activeStroke
        val rawPreSnap = preSnapRawStroke
        val wasSnapped = snappedDuringGesture
        activeStroke = null
        resetHoldSnapState()
        if (finished != null &&
            finished.points.isNotEmpty() &&
            !(finished.tool == SketchTool.ARROW && finished.points.size < 2)
        ) {
            val baseSnapshot = strokes.toList()
            pushUndoSnapshot(baseSnapshot, if (baseSnapshot.isEmpty()) null else blankCanvasAspect)
            if (wasSnapped && rawPreSnap != null) {
                pushUndoSnapshot(baseSnapshot + rawPreSnap, blankCanvasAspect)
            }
            strokes.add(finished)
        }
    }

    private fun finishEraserGesture() {
        eraserCursorNorm = null
        if (erasedAnyInGesture) {
            preEraseSnapshot?.let(::pushUndoSnapshot)
            showStatus(SketchStatusCode.ERASED_STROKES, arg = erasedCountInGesture)
        }
        preEraseSnapshot = null
        erasedAnyInGesture = false
        erasedCountInGesture = 0
    }

    private fun finishLassoGesture() {
        val loop = lassoPreviewPoints
        lassoPreviewPoints = emptyList()
        if (loop.isEmpty()) return
        val hits = findStrokeIndicesInsideLasso(
            strokes = strokes,
            lassoPoints = loop,
            contentWidthPx = activeContentWidthPx,
            contentHeightPx = activeContentHeightPx
        )
        if (hits.isNotEmpty()) {
            pushUndoSnapshot(strokes.toList(), blankCanvasAspect)
            removeIndicesDescending(hits)
            showStatus(SketchStatusCode.ERASED_STROKES, arg = hits.size)
        }
    }

    private fun eraseSegmentImmediate(p0: SketchPoint, p1: SketchPoint) {
        val hits = findStrokeIndicesHitByEraser(
            strokes = strokes,
            p0 = p0,
            p1 = p1,
            radiusNorm = DEFAULT_ERASER_RADIUS_NORM,
            contentWidthPx = activeContentWidthPx,
            contentHeightPx = activeContentHeightPx
        )
        if (hits.isEmpty()) return
        erasedAnyInGesture = true
        erasedCountInGesture += hits.size
        removeIndicesDescending(hits)
    }

    private fun removeIndicesDescending(indices: Set<Int>) {
        for (idx in indices.sortedDescending()) {
            if (idx in strokes.indices) {
                strokes.removeAt(idx)
            }
        }
    }

    private fun pushUndoSnapshot(snapshotStrokes: List<SketchStroke>, snapshotAspect: Float?) {
        pushUndoSnapshot(SketchUndoSnapshot(snapshotStrokes, snapshotAspect))
    }

    private fun pushUndoSnapshot(snapshot: SketchUndoSnapshot) {
        undoHistory.pushSnapshot(snapshot)
        canUndo = undoHistory.canUndo
    }

    private fun resetHoldSnapState() {
        preSnapRawStroke = null
        snapAnchorPoint = null
        snappedDuringGesture = false
    }

    private fun showShapeSnappedStatus(kind: SketchShapeKind) {
        val code = when (kind) {
            SketchShapeKind.LINE -> SketchStatusCode.SNAPPED_LINE
            SketchShapeKind.CIRCLE -> SketchStatusCode.SNAPPED_CIRCLE
            SketchShapeKind.RECTANGLE -> SketchStatusCode.SNAPPED_RECTANGLE
            SketchShapeKind.TRIANGLE -> SketchStatusCode.SNAPPED_TRIANGLE
            SketchShapeKind.TRAPEZOID -> SketchStatusCode.SNAPPED_TRAPEZOID
        }
        showStatus(code)
    }
}
