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
public interface SketchStrokeListener {
    public fun onStrokeStarted(mode: SketchMode) {}

    public fun onStrokesChanged(mode: SketchMode) {}

    public fun onShapeSnapped(kind: SketchShapeKind) {}
}

/**
 * Hoisted, Compose-observable state holder for DuoIME's unified handwriting & whiteboard canvas.
 *
 * Lives outside `ComposeView` inside `KeyboardController` (or owned directly by an embedding host)
 * so Display swaps preserve active strokes seamlessly. Pass [pinnedMode] to lock an instance
 * strictly to [SketchMode.HANDWRITING] or [SketchMode.WHITEBOARD] so external whiteboard boards
 * can never be flipped into handwriting mode or wiped by handwriting scratchpad resets.
 */
@Stable
public class SketchBoardState(
    public val pinnedMode: SketchMode? = null
) {
    private var mutableMode by mutableStateOf(pinnedMode ?: SketchMode.HANDWRITING)

    public var mode: SketchMode
        get() = pinnedMode ?: mutableMode
        set(value) {
            if (pinnedMode == null) {
                mutableMode = value
            }
        }

    public var activeTool: SketchTool by mutableStateOf(SketchTool.PEN)
    public var activeColor: SketchColorId by mutableStateOf(SketchColorId.INK_PRIMARY)
    public val strokes: androidx.compose.runtime.snapshots.SnapshotStateList<SketchStroke> = mutableStateListOf()
    public var activeStroke: SketchStroke? by mutableStateOf(null)
        internal set
    public var backgroundImageBitmap: ImageBitmap? by mutableStateOf(null)
        internal set
    public var backgroundBitmap: Bitmap? = null
        private set
    public var backgroundWidthPx: Int by mutableIntStateOf(0)
        internal set
    public var backgroundHeightPx: Int by mutableIntStateOf(0)
        internal set
    public var lastCanvasAspect: Float by mutableFloatStateOf(DEFAULT_SKETCH_ASPECT)
        internal set
    public var blankCanvasAspect: Float? by mutableStateOf(null)
        internal set
    public var statusCode: SketchStatusCode? by mutableStateOf(null)
        internal set
    public var statusArg: Int by mutableIntStateOf(0)
        internal set
    public var statusIsError: Boolean by mutableStateOf(false)
        internal set
    public var statusNonce: Long by mutableLongStateOf(0L)
        private set
    public var boardResetGeneration: Long = 0L
        private set
    public var eraserCursorNorm: SketchPoint? by mutableStateOf(null)
        internal set
    public var lassoPreviewPoints: List<SketchPoint> by mutableStateOf(emptyList())
        internal set
    public var canUndo: Boolean by mutableStateOf(false)
        internal set

    public val effectiveTool: SketchTool
        get() = if (mode == SketchMode.HANDWRITING) SketchTool.PEN else activeTool

    public val effectiveColorId: SketchColorId
        get() = if (mode == SketchMode.HANDWRITING) SketchColorId.INK_PRIMARY else activeColor

    public val hasBackgroundImage: Boolean
        get() = backgroundImageBitmap != null && backgroundWidthPx > 0 && backgroundHeightPx > 0

    public val hasContent: Boolean
        get() = strokes.isNotEmpty() || activeStroke != null || hasBackgroundImage

    public val hasHandwritingStrokes: Boolean
        get() = strokes.any { it.originMode == SketchMode.HANDWRITING }

    public var strokeListener: SketchStrokeListener? = null

    public fun handwritingStrokesSnapshot(): List<SketchStroke> =
        strokes.filter { it.originMode == SketchMode.HANDWRITING }

    /**
     * Attaches or clears the whiteboard background image using a decoded software [Bitmap].
     *
     * Never recycles the previous or incoming bitmap so Compose never renders a recycled backing.
     */
    public fun setBackgroundBitmap(bitmap: Bitmap?) {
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
    public fun exportSnapshot(): SketchExportSnapshot = SketchExportSnapshot(
        strokes = strokes.filter { it.originMode == SketchMode.WHITEBOARD },
        backgroundBitmap = backgroundBitmap?.takeUnless { it.isRecycled },
        aspectRatio = resolveExportAspect()
    )

    public fun resolveExportAspect(): Float = blankCanvasAspect ?: lastCanvasAspect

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

    public fun beginStroke(normPoint: SketchPoint, contentWidthPx: Float = 0f, contentHeightPx: Float = 0f) {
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

    public fun moveStroke(normPoint: SketchPoint, contentWidthPx: Float = 0f, contentHeightPx: Float = 0f) {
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
        strokeListener?.onShapeSnapped(recognized.kind)
        return recognized.kind
    }

    public fun finishStroke() {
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

    public fun undo() {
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
    public fun undoLastHandwritingStroke(): Boolean {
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
    public fun clearHandwritingStrokesInteractive() {
        if (!hasHandwritingStrokes && activeStroke == null) return
        clearHandwritingStrokesSilent()
        showStatus(SketchStatusCode.BOARD_CLEARED)
        strokeListener?.onStrokesChanged(SketchMode.HANDWRITING)
    }

    public fun clearBoard() {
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
    public fun clearHandwritingStrokesSilent() {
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
    public fun clearStrokesSilent() {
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
    public fun clearAllSilent() {
        boardResetGeneration++
        backgroundBitmap = null
        backgroundImageBitmap = null
        backgroundWidthPx = 0
        backgroundHeightPx = 0
        clearStrokesSilent()
    }

    /** Cancels any in-flight stroke/eraser/lasso gesture without committing or modifying saved strokes. */
    public fun cancelActiveGesture() {
        cancelLiveGesture()
    }

    public fun showStatus(code: SketchStatusCode, arg: Int = 0, isError: Boolean = false) {
        statusCode = code
        statusArg = arg
        statusIsError = isError
        statusNonce++
    }

    public fun clearStatus() {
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
