// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.KeyAction
import dev.duoime.ui.R
import dev.duoime.ui.theme.DuoColorTokens
import dev.duoime.ui.theme.LocalDuoColors
import dev.duoime.ui.theme.LocalDuoDimensions
import dev.duoime.ui.theme.disabledTextColor
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private const val ARROW_HOLD_REPEAT_INITIAL_MS: Long = 340L
private const val ARROW_HOLD_REPEAT_INTERVAL_MS: Long = 65L
private const val OVERLAY_MARGIN_DP: Float = 4f
private const val OVERLAY_GAP_DP: Float = 4f
private const val OVERLAY_PAD_DP: Float = 5f
private const val OVERLAY_ABOVE_KEY_GAP_DP: Float = 6f
private const val MIN_CELL_WIDTH_DP: Float = 48f
private const val MAX_CELL_WIDTH_DP: Float = 62f
private const val MIN_CELL_HEIGHT_DP: Float = 36f
private const val MAX_CELL_HEIGHT_DP: Float = 52f
private const val CELL_HEIGHT_ANCHOR_RATIO: Float = 0.92f
private const val CENTER_DOT_RADIUS_RATIO: Float = 0.055f

/**
 * Pixel placement and cell geometry for the floating Inverted-T cursor overlay anchored above
 * the bottom-row `cursor_pad` key.
 */
@Immutable
data class CursorPadOverlayRect(
    val leftPx: Int,
    val topPx: Int,
    val widthPx: Int,
    val heightPx: Int,
    val cellWidthPx: Int,
    val cellHeightPx: Int,
    val gapPx: Int,
    val padPx: Int
)

/**
 * Optional bottom-row cursor D-pad expansion callbacks wired into [KeyGrid].
 */
@Immutable
data class KeyGridCursorCallbacks(
    val expanded: Boolean = false,
    val onTogglePad: () -> Unit = {},
    val onExpandPad: () -> Unit = {},
    val onDismissPad: () -> Unit = {}
)

/**
 * Pure-JVM layout computation anchoring the floating Inverted-T (`↑` / `← ↓ →`) cluster centered
 * immediately above [anchor] and clamped cleanly inside `(surfaceWidthPx, surfaceHeightPx)`.
 */
internal fun computeCursorInvertedTPadRect(
    surfaceWidthPx: Int,
    surfaceHeightPx: Int,
    anchor: KeySlotRect,
    density: Float
): CursorPadOverlayRect? {
    if (surfaceWidthPx <= 0 || surfaceHeightPx <= 0 || anchor.width <= 0f || anchor.height <= 0f) {
        return null
    }
    val d = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
    val margin = (OVERLAY_MARGIN_DP * d).roundToInt().coerceAtLeast(1)
    val gapPx = (OVERLAY_GAP_DP * d).roundToInt().coerceAtLeast(2)
    val padPx = (OVERLAY_PAD_DP * d).roundToInt().coerceAtLeast(2)

    val availW = (surfaceWidthPx - margin * 2).coerceAtLeast(3)
    val maxCellW = ((availW - gapPx * 2 - padPx * 2) / 3).coerceAtLeast(1)
    val cellW = anchor.width.coerceIn(MIN_CELL_WIDTH_DP * d, MAX_CELL_WIDTH_DP * d).roundToInt().coerceAtMost(maxCellW)

    val availH = (surfaceHeightPx - margin * 2).coerceAtLeast(2)
    val maxCellH = ((availH - gapPx - padPx * 2) / 2).coerceAtLeast(1)
    val desiredCellH = (anchor.height * CELL_HEIGHT_ANCHOR_RATIO).coerceIn(
        MIN_CELL_HEIGHT_DP * d,
        MAX_CELL_HEIGHT_DP * d
    )
    val cellH = desiredCellH.roundToInt().coerceAtMost(maxCellH)

    val widthPx = (cellW * 3 + gapPx * 2 + padPx * 2).coerceAtMost(surfaceWidthPx)
    val heightPx = (cellH * 2 + gapPx + padPx * 2).coerceAtMost(surfaceHeightPx)

    val minLeft = minOf(margin, (surfaceWidthPx - widthPx).coerceAtLeast(0))
    val maxLeft = (surfaceWidthPx - widthPx - margin).coerceAtLeast(minLeft)
    val centerX = (anchor.left + anchor.right) * 0.5f
    val leftPx = (centerX - widthPx * 0.5f).roundToInt().coerceIn(minLeft, maxLeft)

    val minTop = minOf(margin, (surfaceHeightPx - heightPx).coerceAtLeast(0))
    val maxTop = (surfaceHeightPx - heightPx - margin).coerceAtLeast(minTop)
    val topPx = (anchor.top - heightPx - OVERLAY_ABOVE_KEY_GAP_DP * d).roundToInt().coerceIn(minTop, maxTop)

    return CursorPadOverlayRect(
        leftPx = leftPx,
        topPx = topPx,
        widthPx = widthPx,
        heightPx = heightPx,
        cellWidthPx = cellW,
        cellHeightPx = cellH,
        gapPx = gapPx,
        padPx = padPx
    )
}

/**
 * Draws a crisp 4-way cross-arrow glyph centered inside the bottom-row `cursor_pad` key with zero
 * draw-phase object allocations.
 */
@Suppress("LongParameterList")
internal fun DrawScope.drawCursorPadCrossGlyph(
    left: Float,
    top: Float,
    width: Float,
    height: Float,
    tint: Color,
    activeTint: Color,
    activeDirection: CursorDirection
) {
    val span = minOf(width, height)
    if (span <= 4f) return
    val cx = left + width * 0.5f
    val cy = top + height * 0.5f
    val reach = (span * 0.30f).coerceIn(6f * density, 14f * density)
    val innerGap = (span * CENTER_DOT_RADIUS_RATIO * 1.4f).coerceIn(2f * density, 4.5f * density)
    val head = (reach * 0.34f).coerceAtLeast(2.2f * density)
    val baseStroke = (1.5f * density).coerceIn(1.5f, 3.6f)
    val activeStroke = baseStroke * 1.35f

    drawCircle(
        color = tint,
        radius = (span * CENTER_DOT_RADIUS_RATIO).coerceIn(1.5f * density, 2.8f * density),
        center = Offset(cx, cy)
    )

    drawArmArrow(
        cx = cx,
        cy = cy,
        dx = 0f,
        dy = -1f,
        innerGap = innerGap,
        reach = reach,
        head = head,
        color = if (activeDirection == CursorDirection.UP) activeTint else tint,
        strokeWidth = if (activeDirection == CursorDirection.UP) activeStroke else baseStroke
    )
    drawArmArrow(
        cx = cx,
        cy = cy,
        dx = 0f,
        dy = 1f,
        innerGap = innerGap,
        reach = reach,
        head = head,
        color = if (activeDirection == CursorDirection.DOWN) activeTint else tint,
        strokeWidth = if (activeDirection == CursorDirection.DOWN) activeStroke else baseStroke
    )
    drawArmArrow(
        cx = cx,
        cy = cy,
        dx = -1f,
        dy = 0f,
        innerGap = innerGap,
        reach = reach,
        head = head,
        color = if (activeDirection == CursorDirection.LEFT) activeTint else tint,
        strokeWidth = if (activeDirection == CursorDirection.LEFT) activeStroke else baseStroke
    )
    drawArmArrow(
        cx = cx,
        cy = cy,
        dx = 1f,
        dy = 0f,
        innerGap = innerGap,
        reach = reach,
        head = head,
        color = if (activeDirection == CursorDirection.RIGHT) activeTint else tint,
        strokeWidth = if (activeDirection == CursorDirection.RIGHT) activeStroke else baseStroke
    )
}

@Suppress("LongParameterList")
private fun DrawScope.drawArmArrow(
    cx: Float,
    cy: Float,
    dx: Float,
    dy: Float,
    innerGap: Float,
    reach: Float,
    head: Float,
    color: Color,
    strokeWidth: Float
) {
    val start = Offset(cx + dx * innerGap, cy + dy * innerGap)
    val tip = Offset(cx + dx * reach, cy + dy * reach)
    drawLine(color = color, start = start, end = tip, strokeWidth = strokeWidth, cap = StrokeCap.Round)
    val backX = tip.x - dx * head
    val backY = tip.y - dy * head
    val perpX = -dy * head * 0.85f
    val perpY = dx * head * 0.85f
    drawLine(
        color = color,
        start = tip,
        end = Offset(backX + perpX, backY + perpY),
        strokeWidth = strokeWidth,
        cap = StrokeCap.Round
    )
    drawLine(
        color = color,
        start = tip,
        end = Offset(backX - perpX, backY - perpY),
        strokeWidth = strokeWidth,
        cap = StrokeCap.Round
    )
}

/**
 * Draws a crisp centered geometric arrow for the floating Inverted-T buttons without allocating.
 */
internal fun DrawScope.drawDirectionArrowGlyph(direction: CursorDirection, tint: Color) {
    val span = minOf(size.width, size.height)
    if (span <= 4f || direction == CursorDirection.NONE) return
    val cx = size.width * 0.5f
    val cy = size.height * 0.5f
    val halfLen = (span * 0.24f).coerceIn(5f * density, 11f * density)
    val head = (halfLen * 0.62f).coerceAtLeast(3f * density)
    val strokeWidth = (1.8f * density).coerceIn(2f, 4f)

    val (dx, dy) = when (direction) {
        CursorDirection.UP -> 0f to -1f
        CursorDirection.DOWN -> 0f to 1f
        CursorDirection.LEFT -> -1f to 0f
        CursorDirection.RIGHT -> 1f to 0f
        CursorDirection.NONE -> return
    }
    val start = Offset(cx - dx * halfLen, cy - dy * halfLen)
    val tip = Offset(cx + dx * halfLen, cy + dy * halfLen)
    drawLine(color = tint, start = start, end = tip, strokeWidth = strokeWidth, cap = StrokeCap.Round)
    val backX = tip.x - dx * head
    val backY = tip.y - dy * head
    val perpX = -dy * head * 0.9f
    val perpY = dx * head * 0.9f
    drawLine(
        color = tint,
        start = tip,
        end = Offset(backX + perpX, backY + perpY),
        strokeWidth = strokeWidth,
        cap = StrokeCap.Round
    )
    drawLine(
        color = tint,
        start = tip,
        end = Offset(backX - perpX, backY - perpY),
        strokeWidth = strokeWidth,
        cap = StrokeCap.Round
    )
}

/**
 * Floating pure-Compose-Foundation Inverted-T directional pad (`↑` centered above `← ↓ →`).
 * The empty top-left and top-right corners do not intercept pointer events, so tapping outside
 * the 4 arrow buttons passes straight through to `KeyGrid` to close and type seamlessly.
 */
@Suppress("LongParameterList")
@Composable
internal fun CursorInvertedTPad(
    rect: CursorPadOverlayRect,
    enabled: Boolean,
    onKeyAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit,
    onKeyRepeat: (FeedbackKey) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalDuoColors.current
    val density = LocalDensity.current
    val dockPath = remember { Path() }

    val cellWidthDp = with(density) { rect.cellWidthPx.toDp() }
    val cellHeightDp = with(density) { rect.cellHeightPx.toDp() }
    val gapDp = with(density) { rect.gapPx.toDp() }
    val padDp = with(density) { rect.padPx.toDp() }

    Column(
        modifier = modifier
            .drawBehind {
                val w = size.width
                val h = size.height
                val sideInset = rect.cellWidthPx.toFloat() + rect.gapPx.toFloat()
                val shoulderY = (rect.padPx + rect.cellHeightPx + rect.gapPx * 0.5f).coerceIn(0f, h)
                val capLeft = sideInset.coerceIn(0f, w * 0.5f)
                val capRight = (w - sideInset).coerceIn(capLeft, w)
                dockPath.reset()
                dockPath.moveTo(capLeft, 0f)
                dockPath.lineTo(capRight, 0f)
                dockPath.lineTo(capRight, shoulderY)
                dockPath.lineTo(w, shoulderY)
                dockPath.lineTo(w, h)
                dockPath.lineTo(0f, h)
                dockPath.lineTo(0f, shoulderY)
                dockPath.lineTo(capLeft, shoulderY)
                dockPath.close()
                drawPath(path = dockPath, color = colors.barBackground)
                drawPath(
                    path = dockPath,
                    color = colors.keyBorder,
                    style = Stroke(width = 1.5.dp.toPx(), join = StrokeJoin.Round)
                )
            }
            .padding(horizontal = padDp, vertical = padDp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(gapDp)
    ) {
        CursorArrowKey(
            direction = CursorDirection.UP,
            cellWidthDp = cellWidthDp,
            cellHeightDp = cellHeightDp,
            enabled = enabled,
            colors = colors,
            onKeyAction = onKeyAction,
            onKeyPressDown = onKeyPressDown,
            onKeyRepeat = onKeyRepeat
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(gapDp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CursorArrowKey(
                direction = CursorDirection.LEFT,
                cellWidthDp = cellWidthDp,
                cellHeightDp = cellHeightDp,
                enabled = enabled,
                colors = colors,
                onKeyAction = onKeyAction,
                onKeyPressDown = onKeyPressDown,
                onKeyRepeat = onKeyRepeat
            )
            CursorArrowKey(
                direction = CursorDirection.DOWN,
                cellWidthDp = cellWidthDp,
                cellHeightDp = cellHeightDp,
                enabled = enabled,
                colors = colors,
                onKeyAction = onKeyAction,
                onKeyPressDown = onKeyPressDown,
                onKeyRepeat = onKeyRepeat
            )
            CursorArrowKey(
                direction = CursorDirection.RIGHT,
                cellWidthDp = cellWidthDp,
                cellHeightDp = cellHeightDp,
                enabled = enabled,
                colors = colors,
                onKeyAction = onKeyAction,
                onKeyPressDown = onKeyPressDown,
                onKeyRepeat = onKeyRepeat
            )
        }
    }
}

private class ArrowKeyHoldState {
    var repeatJob: Job? = null
}

@Suppress("LongParameterList")
@Composable
private fun CursorArrowKey(
    direction: CursorDirection,
    cellWidthDp: Dp,
    cellHeightDp: Dp,
    enabled: Boolean,
    colors: DuoColorTokens,
    onKeyAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit,
    onKeyRepeat: (FeedbackKey) -> Unit
) {
    val dimensions = LocalDuoDimensions.current
    val desc = stringResource(cursorDirectionDescRes(direction))
    val currentDesc = rememberUpdatedState(desc)
    val currentOnKeyAction = rememberUpdatedState(onKeyAction)
    val currentOnKeyPressDown = rememberUpdatedState(onKeyPressDown)
    val currentOnKeyRepeat = rememberUpdatedState(onKeyRepeat)
    val scope = rememberCoroutineScope()
    val holdState = remember { ArrowKeyHoldState() }
    var pressed by remember { mutableStateOf(false) }

    DisposableEffect(holdState, enabled) {
        if (!enabled) {
            holdState.repeatJob?.cancel()
            holdState.repeatJob = null
            pressed = false
        }
        onDispose {
            holdState.repeatJob?.cancel()
            holdState.repeatJob = null
            pressed = false
        }
    }

    val shape = RoundedCornerShape(dimensions.keyCornerRadius)
    val bg = when {
        !enabled -> colors.actionKeyBackground
        pressed -> colors.actionKeyPressedBackground
        else -> colors.actionKeyBackground
    }
    val fg = if (enabled) colors.keyText else colors.disabledTextColor()
    val gestureModifier = if (enabled) {
        Modifier.pointerInput(direction) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = true).consume()
                pressed = true
                val label = currentDesc.value
                val feedback = FeedbackKey(KeyAction.Code(direction.keyCode), label, FeedbackZone.ACTION)
                currentOnKeyPressDown.value(feedback)
                currentOnKeyAction.value(KeyAction.Code(direction.keyCode))
                holdState.repeatJob?.cancel()
                holdState.repeatJob = scope.launch {
                    delay(ARROW_HOLD_REPEAT_INITIAL_MS)
                    while (isActive) {
                        currentOnKeyRepeat.value(feedback)
                        currentOnKeyAction.value(KeyAction.Code(direction.keyCode))
                        delay(ARROW_HOLD_REPEAT_INTERVAL_MS)
                    }
                }
                try {
                    waitForUpOrCancellation()?.consume()
                } finally {
                    holdState.repeatJob?.cancel()
                    holdState.repeatJob = null
                    pressed = false
                }
            }
        }
    } else {
        Modifier
    }

    Box(
        modifier = Modifier
            .size(width = cellWidthDp, height = cellHeightDp)
            .clip(shape)
            .background(bg)
            .border(width = 1.dp, color = colors.keyBorder, shape = shape)
            .semantics {
                role = Role.Button
                contentDescription = desc
                if (enabled) {
                    onClick(label = desc) {
                        val action = KeyAction.Code(direction.keyCode)
                        currentOnKeyPressDown.value(FeedbackKey(action, desc, FeedbackZone.ACTION))
                        currentOnKeyAction.value(action)
                        true
                    }
                } else {
                    disabled()
                }
            }
            .then(gestureModifier),
        contentAlignment = Alignment.Center
    ) {
        androidx.compose.foundation.Canvas(modifier = Modifier.fillMaxSize()) {
            drawDirectionArrowGlyph(direction = direction, tint = fg)
        }
    }
}

@StringRes
private fun cursorDirectionDescRes(direction: CursorDirection): Int = when (direction) {
    CursorDirection.UP -> R.string.duo_cursor_up
    CursorDirection.DOWN -> R.string.duo_cursor_down
    CursorDirection.LEFT -> R.string.duo_cursor_left
    CursorDirection.RIGHT -> R.string.duo_cursor_right
    CursorDirection.NONE -> R.string.duo_cursor_pad
}
