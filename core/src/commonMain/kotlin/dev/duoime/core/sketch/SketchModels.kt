/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 ShellDeck Contributors
 * Adapted for DuoIME
 */
package dev.duoime.core.sketch

/**
 * Normalized point in sketch board coordinates (`[0, 1] x [0, 1]`).
 */
public data class SketchPoint(
    val x: Float,
    val y: Float
)

/**
 * Active drawing tool inside the unified sketch canvas.
 */
public enum class SketchTool {
    PEN,
    ARROW,
    ERASER,
    LASSO
}

/**
 * Theme-mapped ink color token identifier. Concrete RGB colors are resolved per
 * `DuoThemePreset` (`DARK` / `LIGHT` / `EINK`) inside `:keyboard-ui`.
 */
public enum class SketchColorId {
    INK_PRIMARY,
    ACCENT_CYAN,
    ACCENT_RED,
    ACCENT_AMBER
}

/**
 * Geometric shape kinds recognized by Whiteboard hold-to-snap.
 */
public enum class SketchShapeKind {
    LINE,
    CIRCLE,
    RECTANGLE,
    TRIANGLE,
    TRAPEZOID
}

/**
 * Parameterized geometric shape produced when a freehand pen stroke snaps on hold.
 */
public data class RecognizedSketchShape(
    val kind: SketchShapeKind,
    val snappedPoints: List<SketchPoint>
)

/**
 * Single immutable stroke on the unified sketch canvas.
 */
public data class SketchStroke(
    val id: Long = 0L,
    val tool: SketchTool = SketchTool.PEN,
    val colorId: SketchColorId = SketchColorId.INK_PRIMARY,
    val points: List<SketchPoint>,
    val strokeWidthFraction: Float = DEFAULT_STROKE_WIDTH_FRACTION,
    val shapeKind: SketchShapeKind? = null,
    val originMode: SketchMode = SketchMode.WHITEBOARD
) {
    val isSnapped: Boolean get() = shapeKind != null

    public companion object {
        public const val DEFAULT_STROKE_WIDTH_FRACTION: Float = 0.011f
    }
}

/**
 * Axis-aligned bounding rectangle in pixel or normalized coordinates.
 */
public data class SketchRect(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float
) {
    val right: Float get() = left + width
    val bottom: Float get() = top + height
    val centerX: Float get() = left + width * 0.5f
    val centerY: Float get() = top + height * 0.5f
}

/**
 * Wing coordinates for rendering an arrow head in pixel coordinates.
 */
public data class ArrowHeadGeometry(
    val wing1X: Float,
    val wing1Y: Float,
    val wing2X: Float,
    val wing2Y: Float
)

/**
 * Operating mode for the unified [dev.duoime.core.model.KeyboardPanel.SKETCH] panel.
 */
public enum class SketchMode {
    HANDWRITING,
    WHITEBOARD
}

/**
 * Whiteboard export destinations wired via capability-gated host callbacks (implemented in M3-3).
 */
public enum class SketchExportTarget {
    COMMIT_CONTENT,
    CLIPBOARD_PNG,
    SAVE_GALLERY,
    PNG_BYTES
}

/**
 * Typed, locale-neutral status notification emitted by the sketch canvas and formatted via
 * localized string resources in `:keyboard-ui`.
 */
public enum class SketchStatusCode {
    SNAPPED_LINE,
    SNAPPED_CIRCLE,
    SNAPPED_RECTANGLE,
    SNAPPED_TRIANGLE,
    SNAPPED_TRAPEZOID,
    ERASED_STROKES,
    BOARD_CLEARED,
    EXPORT_EMPTY,
    EXPORT_SENT,
    EXPORT_COPIED,
    EXPORT_COPIED_FALLBACK,
    EXPORT_SAVED_GALLERY,
    EXPORT_SHARED,
    EXPORT_FAILED,
    BG_PASTED,
    BG_IMPORTED,
    BG_NO_CLIPBOARD_IMAGE,
    BG_LOAD_FAILED
}
