// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.icon

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private val DEFAULT_ICON_SIZE: Dp = 18.dp
private val ICON_STROKE_DP: Dp = 1.8.dp

/**
 * Pure Compose Foundation (zero Material 3) vector icons for [dev.duoime.ui.bar.DuoToolbar].
 * Every icon renders with rounded strokes tuned for OLED and high-contrast E-Ink displays.
 */
@Composable
internal fun DrawerIcon(tint: Color, modifier: Modifier = Modifier, iconSize: Dp = DEFAULT_ICON_SIZE) {
    Canvas(modifier = modifier.size(iconSize)) {
        val stroke = ICON_STROKE_DP.toPx()
        val xStart = size.width * 0.14f
        val xEnd = size.width * 0.86f
        for (yFrac in floatArrayOf(0.24f, 0.50f, 0.76f)) {
            val y = size.height * yFrac
            drawLine(
                color = tint,
                start = Offset(xStart, y),
                end = Offset(xEnd, y),
                strokeWidth = stroke,
                cap = StrokeCap.Round
            )
        }
    }
}

@Composable
internal fun ClipboardIcon(tint: Color, modifier: Modifier = Modifier, iconSize: Dp = DEFAULT_ICON_SIZE) {
    Canvas(modifier = modifier.size(iconSize)) {
        val stroke = ICON_STROKE_DP.toPx()
        val w = size.width
        val h = size.height
        val style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawRoundRect(
            color = tint,
            topLeft = Offset(w * 0.18f, h * 0.22f),
            size = Size(w * 0.64f, h * 0.68f),
            cornerRadius = CornerRadius(w * 0.10f, w * 0.10f),
            style = style
        )
        drawRoundRect(
            color = tint,
            topLeft = Offset(w * 0.34f, h * 0.10f),
            size = Size(w * 0.32f, h * 0.16f),
            cornerRadius = CornerRadius(w * 0.06f, w * 0.06f),
            style = style
        )
        drawLine(
            color = tint,
            start = Offset(w * 0.34f, h * 0.50f),
            end = Offset(w * 0.66f, h * 0.50f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
        drawLine(
            color = tint,
            start = Offset(w * 0.34f, h * 0.68f),
            end = Offset(w * 0.58f, h * 0.68f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
    }
}

@Composable
internal fun SwapScreenIcon(
    tint: Color,
    showActiveDot: Boolean = false,
    modifier: Modifier = Modifier,
    iconSize: Dp = DEFAULT_ICON_SIZE
) {
    Canvas(modifier = modifier.size(iconSize)) {
        val stroke = ICON_STROKE_DP.toPx()
        val w = size.width
        val h = size.height
        val style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
        // Upper display frame
        drawRoundRect(
            color = tint,
            topLeft = Offset(w * 0.12f, h * 0.10f),
            size = Size(w * 0.56f, h * 0.36f),
            cornerRadius = CornerRadius(w * 0.08f, w * 0.08f),
            style = style
        )
        // Lower paired display frame
        drawRoundRect(
            color = tint,
            topLeft = Offset(w * 0.32f, h * 0.54f),
            size = Size(w * 0.56f, h * 0.36f),
            cornerRadius = CornerRadius(w * 0.08f, w * 0.08f),
            style = style
        )
        // Swap diagonal arrows
        val upArrow = Path().apply {
            moveTo(w * 0.80f, h * 0.42f)
            lineTo(w * 0.80f, h * 0.22f)
            lineTo(w * 0.72f, h * 0.30f)
            moveTo(w * 0.80f, h * 0.22f)
            lineTo(w * 0.88f, h * 0.30f)
        }
        drawPath(path = upArrow, color = tint, style = style)
        val downArrow = Path().apply {
            moveTo(w * 0.20f, h * 0.58f)
            lineTo(w * 0.20f, h * 0.78f)
            lineTo(w * 0.12f, h * 0.70f)
            moveTo(w * 0.20f, h * 0.78f)
            lineTo(w * 0.28f, h * 0.70f)
        }
        drawPath(path = downArrow, color = tint, style = style)
        if (showActiveDot) {
            drawCircle(
                color = tint,
                radius = w * 0.10f,
                center = Offset(w * 0.60f, h * 0.72f)
            )
        }
    }
}

@Composable
internal fun DismissKeyboardIcon(tint: Color, modifier: Modifier = Modifier, iconSize: Dp = DEFAULT_ICON_SIZE) {
    Canvas(modifier = modifier.size(iconSize)) {
        val stroke = ICON_STROKE_DP.toPx()
        val w = size.width
        val h = size.height
        val style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
        // Compact keyboard outline
        drawRoundRect(
            color = tint,
            topLeft = Offset(w * 0.10f, h * 0.14f),
            size = Size(w * 0.80f, h * 0.44f),
            cornerRadius = CornerRadius(w * 0.08f, w * 0.08f),
            style = style
        )
        // Key dots inside outline
        for (xFrac in floatArrayOf(0.28f, 0.50f, 0.72f)) {
            drawCircle(color = tint, radius = stroke * 0.55f, center = Offset(w * xFrac, h * 0.30f))
        }
        drawLine(
            color = tint,
            start = Offset(w * 0.32f, h * 0.46f),
            end = Offset(w * 0.68f, h * 0.46f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
        // Downward chevron
        val chevron = Path().apply {
            moveTo(w * 0.32f, h * 0.72f)
            lineTo(w * 0.50f, h * 0.88f)
            lineTo(w * 0.68f, h * 0.72f)
        }
        drawPath(path = chevron, color = tint, style = style)
    }
}

@Composable
internal fun NumberRowIcon(tint: Color, modifier: Modifier = Modifier, iconSize: Dp = DEFAULT_ICON_SIZE) {
    Canvas(modifier = modifier.size(iconSize)) {
        val stroke = ICON_STROKE_DP.toPx()
        val w = size.width
        val h = size.height
        val style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
        // Top row of 3 distinct key caps representing number row
        val boxW = w * 0.22f
        val boxH = h * 0.26f
        for (xFrac in floatArrayOf(0.11f, 0.39f, 0.67f)) {
            drawRoundRect(
                color = tint,
                topLeft = Offset(w * xFrac, h * 0.16f),
                size = Size(boxW, boxH),
                cornerRadius = CornerRadius(w * 0.05f, w * 0.05f),
                style = style
            )
        }
        // Lower keyboard base lines
        drawLine(
            color = tint,
            start = Offset(w * 0.14f, h * 0.62f),
            end = Offset(w * 0.86f, h * 0.62f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
        drawLine(
            color = tint,
            start = Offset(w * 0.24f, h * 0.82f),
            end = Offset(w * 0.76f, h * 0.82f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
    }
}

@Composable
internal fun HeightIcon(tint: Color, modifier: Modifier = Modifier, iconSize: Dp = DEFAULT_ICON_SIZE) {
    Canvas(modifier = modifier.size(iconSize)) {
        val stroke = ICON_STROKE_DP.toPx()
        val w = size.width
        val h = size.height
        val style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawLine(
            color = tint,
            start = Offset(w * 0.20f, h * 0.14f),
            end = Offset(w * 0.80f, h * 0.14f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
        drawLine(
            color = tint,
            start = Offset(w * 0.20f, h * 0.86f),
            end = Offset(w * 0.80f, h * 0.86f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
        val arrows = Path().apply {
            moveTo(w * 0.50f, h * 0.28f)
            lineTo(w * 0.50f, h * 0.72f)
            moveTo(w * 0.34f, h * 0.42f)
            lineTo(w * 0.50f, h * 0.26f)
            lineTo(w * 0.66f, h * 0.42f)
            moveTo(w * 0.34f, h * 0.58f)
            lineTo(w * 0.50f, h * 0.74f)
            lineTo(w * 0.66f, h * 0.58f)
        }
        drawPath(path = arrows, color = tint, style = style)
    }
}

@Composable
internal fun SwitchImeIcon(tint: Color, modifier: Modifier = Modifier, iconSize: Dp = DEFAULT_ICON_SIZE) {
    Canvas(modifier = modifier.size(iconSize)) {
        val stroke = ICON_STROKE_DP.toPx()
        val w = size.width
        val h = size.height
        val radius = (minOf(w, h) * 0.40f)
        val center = Offset(w * 0.5f, h * 0.5f)
        val style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawCircle(color = tint, radius = radius, center = center, style = style)
        drawLine(
            color = tint,
            start = Offset(center.x - radius, center.y),
            end = Offset(center.x + radius, center.y),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
        drawLine(
            color = tint,
            start = Offset(center.x, center.y - radius),
            end = Offset(center.x, center.y + radius),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
        val leftMeridian = Path().apply {
            moveTo(center.x, center.y - radius)
            quadraticTo(center.x - radius * 0.58f, center.y, center.x, center.y + radius)
        }
        val rightMeridian = Path().apply {
            moveTo(center.x, center.y - radius)
            quadraticTo(center.x + radius * 0.58f, center.y, center.x, center.y + radius)
        }
        drawPath(path = leftMeridian, color = tint, style = style)
        drawPath(path = rightMeridian, color = tint, style = style)
    }
}

@Composable
internal fun ChevronDownIcon(tint: Color, modifier: Modifier = Modifier, iconSize: Dp = DEFAULT_ICON_SIZE) {
    Canvas(modifier = modifier.size(iconSize)) {
        val stroke = ICON_STROKE_DP.toPx()
        val w = size.width
        val h = size.height
        val style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val chevron = Path().apply {
            moveTo(w * 0.22f, h * 0.36f)
            lineTo(w * 0.50f, h * 0.66f)
            lineTo(w * 0.78f, h * 0.36f)
        }
        drawPath(path = chevron, color = tint, style = style)
    }
}

@Composable
internal fun ChevronUpIcon(tint: Color, modifier: Modifier = Modifier, iconSize: Dp = DEFAULT_ICON_SIZE) {
    Canvas(modifier = modifier.size(iconSize)) {
        val stroke = ICON_STROKE_DP.toPx()
        val w = size.width
        val h = size.height
        val style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val chevron = Path().apply {
            moveTo(w * 0.22f, h * 0.64f)
            lineTo(w * 0.50f, h * 0.34f)
            lineTo(w * 0.78f, h * 0.64f)
        }
        drawPath(path = chevron, color = tint, style = style)
    }
}

@Composable
internal fun PenIcon(tint: Color, modifier: Modifier = Modifier, iconSize: Dp = DEFAULT_ICON_SIZE) {
    Canvas(modifier = modifier.size(iconSize)) {
        val stroke = ICON_STROKE_DP.toPx()
        val w = size.width
        val h = size.height
        val style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val body = Path().apply {
            moveTo(w * 0.16f, h * 0.84f)
            lineTo(w * 0.24f, h * 0.58f)
            lineTo(w * 0.66f, h * 0.16f)
            lineTo(w * 0.84f, h * 0.34f)
            lineTo(w * 0.42f, h * 0.76f)
            close()
        }
        drawPath(path = body, color = tint, style = style)
        drawLine(
            color = tint,
            start = Offset(w * 0.56f, h * 0.26f),
            end = Offset(w * 0.74f, h * 0.44f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
    }
}

@Composable
internal fun MicIcon(tint: Color, modifier: Modifier = Modifier, iconSize: Dp = DEFAULT_ICON_SIZE) {
    Canvas(modifier = modifier.size(iconSize)) {
        val stroke = ICON_STROKE_DP.toPx()
        val w = size.width
        val h = size.height
        val style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
        // Microphone capsule
        val capsuleW = w * 0.32f
        val capsuleH = h * 0.48f
        drawRoundRect(
            color = tint,
            topLeft = Offset((w - capsuleW) * 0.5f, h * 0.10f),
            size = Size(capsuleW, capsuleH),
            cornerRadius = CornerRadius(capsuleW * 0.5f, capsuleW * 0.5f),
            style = style
        )
        // U-cradle arc around capsule
        drawArc(
            color = tint,
            startAngle = 0f,
            sweepAngle = 180f,
            useCenter = false,
            topLeft = Offset(w * 0.20f, h * 0.26f),
            size = Size(w * 0.60f, h * 0.48f),
            style = style
        )
        // Vertical stem & base
        drawLine(
            color = tint,
            start = Offset(w * 0.50f, h * 0.74f),
            end = Offset(w * 0.50f, h * 0.90f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
        drawLine(
            color = tint,
            start = Offset(w * 0.32f, h * 0.90f),
            end = Offset(w * 0.68f, h * 0.90f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
    }
}

@Composable
internal fun MicOffIcon(tint: Color, modifier: Modifier = Modifier, iconSize: Dp = DEFAULT_ICON_SIZE) {
    Canvas(modifier = modifier.size(iconSize)) {
        val stroke = ICON_STROKE_DP.toPx()
        val w = size.width
        val h = size.height
        val style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val capsuleW = w * 0.32f
        val capsuleH = h * 0.48f
        drawRoundRect(
            color = tint,
            topLeft = Offset((w - capsuleW) * 0.5f, h * 0.10f),
            size = Size(capsuleW, capsuleH),
            cornerRadius = CornerRadius(capsuleW * 0.5f, capsuleW * 0.5f),
            style = style
        )
        drawArc(
            color = tint,
            startAngle = 0f,
            sweepAngle = 180f,
            useCenter = false,
            topLeft = Offset(w * 0.20f, h * 0.26f),
            size = Size(w * 0.60f, h * 0.48f),
            style = style
        )
        drawLine(
            color = tint,
            start = Offset(w * 0.50f, h * 0.74f),
            end = Offset(w * 0.50f, h * 0.90f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
        drawLine(
            color = tint,
            start = Offset(w * 0.32f, h * 0.90f),
            end = Offset(w * 0.68f, h * 0.90f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
        // Diagonal mute slash
        drawLine(
            color = tint,
            start = Offset(w * 0.14f, h * 0.14f),
            end = Offset(w * 0.86f, h * 0.86f),
            strokeWidth = stroke * 1.15f,
            cap = StrokeCap.Round
        )
    }
}

@Composable
internal fun SettingsIcon(tint: Color, modifier: Modifier = Modifier, iconSize: Dp = DEFAULT_ICON_SIZE) {
    Canvas(modifier = modifier.size(iconSize)) {
        val stroke = ICON_STROKE_DP.toPx()
        val w = size.width
        val h = size.height
        val minDim = minOf(w, h)
        val center = Offset(w * 0.5f, h * 0.5f)
        val outerRingRadius = minDim * 0.28f
        val innerHubRadius = minDim * 0.10f
        val toothInnerRadius = outerRingRadius + stroke * 0.25f
        val toothOuterRadius = minDim * 0.42f
        val style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawCircle(color = tint, radius = outerRingRadius, center = center, style = style)
        drawCircle(color = tint, radius = innerHubRadius, center = center)
        for (i in 0 until SETTINGS_GEAR_TOOTH_COUNT) {
            val angle = i * (2.0 * PI / SETTINGS_GEAR_TOOTH_COUNT)
            val cosA = cos(angle).toFloat()
            val sinA = sin(angle).toFloat()
            drawLine(
                color = tint,
                start = Offset(center.x + toothInnerRadius * cosA, center.y + toothInnerRadius * sinA),
                end = Offset(center.x + toothOuterRadius * cosA, center.y + toothOuterRadius * sinA),
                strokeWidth = stroke,
                cap = StrokeCap.Round
            )
        }
    }
}

private const val SETTINGS_GEAR_TOOTH_COUNT: Int = 6

@Composable
internal fun DirectionalPadIcon(tint: Color, modifier: Modifier = Modifier, iconSize: Dp = DEFAULT_ICON_SIZE) {
    Canvas(modifier = modifier.size(iconSize)) {
        val stroke = ICON_STROKE_DP.toPx()
        val w = size.width
        val h = size.height
        val style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val arrows = Path().apply {
            // Up chevron
            moveTo(w * 0.36f, h * 0.28f)
            lineTo(w * 0.50f, h * 0.12f)
            lineTo(w * 0.64f, h * 0.28f)
            // Down chevron
            moveTo(w * 0.36f, h * 0.72f)
            lineTo(w * 0.50f, h * 0.88f)
            lineTo(w * 0.64f, h * 0.72f)
            // Left chevron
            moveTo(w * 0.28f, h * 0.36f)
            lineTo(w * 0.12f, h * 0.50f)
            lineTo(w * 0.28f, h * 0.64f)
            // Right chevron
            moveTo(w * 0.72f, h * 0.36f)
            lineTo(w * 0.88f, h * 0.50f)
            lineTo(w * 0.72f, h * 0.64f)
        }
        drawPath(path = arrows, color = tint, style = style)
        drawCircle(
            color = tint,
            radius = stroke * 0.75f,
            center = Offset(w * 0.50f, h * 0.50f)
        )
    }
}
