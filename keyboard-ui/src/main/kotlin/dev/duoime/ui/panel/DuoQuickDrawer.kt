// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.panel

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.LangKeyPlacement
import dev.duoime.core.model.Language
import dev.duoime.core.model.QuickPin
import dev.duoime.core.model.ToolbarMode
import dev.duoime.core.policy.DisplayPlacementPolicy
import dev.duoime.ui.R
import dev.duoime.ui.bar.DEFAULT_TOOLBAR_PINS
import dev.duoime.ui.theme.DuoColorTokens
import dev.duoime.ui.theme.DuoThemePreset
import dev.duoime.ui.theme.LocalDuoColors
import dev.duoime.ui.theme.LocalDuoDimensions
import dev.duoime.ui.theme.LocalDuoThemePreset
import kotlin.math.abs
import kotlin.math.roundToInt

internal const val HEIGHT_RESIZE_STEP: Float = 0.02f
internal const val HEIGHT_SLIDER_THUMB_RADIUS_DP: Float = 8f

/**
 * Pure-JVM helpers for [DuoHeightResizeControl] quantization, stepping, and drag track mapping.
 */
internal fun quantizeHeightFraction(fraction: Float): Float {
    val clamped = DisplayPlacementPolicy.clampHeightFraction(fraction)
    val roundedPct = (clamped * 100f).roundToInt()
    return DisplayPlacementPolicy.clampHeightFraction(roundedPct / 100f)
}

internal fun stepHeightFraction(current: Float, delta: Float): Float =
    quantizeHeightFraction(DisplayPlacementPolicy.clampHeightFraction(current) + delta)

internal fun heightFractionFromTrackX(xPx: Float, widthPx: Float, padXPx: Float = 0f): Float {
    if (!xPx.isFinite() || !widthPx.isFinite() || !padXPx.isFinite() || widthPx <= 0f) {
        return DisplayPlacementPolicy.DEFAULT_HEIGHT_FRACTION
    }
    val safePad = padXPx.coerceIn(0f, widthPx * 0.5f)
    val trackWidth = (widthPx - safePad * 2f).coerceAtLeast(1f)
    val ratio = ((xPx - safePad) / trackWidth).coerceIn(0f, 1f)
    val span = DisplayPlacementPolicy.MAX_HEIGHT_FRACTION - DisplayPlacementPolicy.MIN_HEIGHT_FRACTION
    return quantizeHeightFraction(DisplayPlacementPolicy.MIN_HEIGHT_FRACTION + ratio * span)
}

internal fun heightTrackRatio(fraction: Float): Float {
    val clamped = DisplayPlacementPolicy.clampHeightFraction(fraction)
    val span = (DisplayPlacementPolicy.MAX_HEIGHT_FRACTION - DisplayPlacementPolicy.MIN_HEIGHT_FRACTION)
        .coerceAtLeast(0.01f)
    return ((clamped - DisplayPlacementPolicy.MIN_HEIGHT_FRACTION) / span).coerceIn(0f, 1f)
}

/**
 * Immutable render state for the slim [DuoQuickDrawer] mounted in-place over the keypad area.
 */
@Immutable
data class DuoQuickDrawerState(
    val activeChineseScheme: ChineseScheme,
    val variant: ChineseVariant,
    val includeNumberRow: Boolean,
    val heightFraction: Float,
    val isOverlayMode: Boolean,
    val canToggleLanguage: Boolean = true,
    val canSwapScreen: Boolean = true,
    val canSwitchIme: Boolean = true,
    val effectiveLanguage: Language = Language.CHINESE,
    val langKeyPlacement: LangKeyPlacement = LangKeyPlacement.TOOLBAR,
    val toolbarPins: List<QuickPin> = DEFAULT_TOOLBAR_PINS,
    val toolbarMode: ToolbarMode = ToolbarMode.FULL
)

internal fun DuoQuickDrawerState.showsLanguageControls(): Boolean = langKeyPlacement != LangKeyPlacement.TOOLBAR

internal fun DuoQuickDrawerState.showsSwapScreenTile(): Boolean =
    canSwapScreen && !(toolbarMode == ToolbarMode.FULL && QuickPin.SWAP_SCREEN in toolbarPins)

/**
 * Pure-JVM action metadata for [DuoQuickDrawer] verified by zero-duplication invariant tests.
 */
object DuoQuickDrawerMeta {
    fun visibleActions(state: DuoQuickDrawerState): List<KeyAction> = buildList {
        if (state.showsLanguageControls() && state.canToggleLanguage) {
            if (state.langKeyPlacement == LangKeyPlacement.GRID) {
                add(KeyAction.ToggleLanguage)
            }
            val target26 = if (state.activeChineseScheme == ChineseScheme.XIAOHE_SHUANGPIN) {
                ChineseScheme.XIAOHE_SHUANGPIN
            } else {
                ChineseScheme.PINYIN_26
            }
            add(KeyAction.SelectChineseScheme(target26))
            add(KeyAction.SelectChineseScheme(ChineseScheme.PINYIN_T9))
            add(KeyAction.SwitchVariant)
        }
        add(
            KeyAction.SetHeightFraction(
                DisplayPlacementPolicy.clampHeightFraction(state.heightFraction),
                persist = true
            )
        )
        add(KeyAction.ToggleNumberRow)
        if (state.showsSwapScreenTile()) add(KeyAction.SwapScreen)
        if (state.canSwitchIme) add(KeyAction.SwitchIme)
    }
}

/**
 * Pure Compose Foundation (zero Material 3) slim quick-settings drawer replacing the keypad area
 * when `drawerOpen == true`:
 * - Omits language/scheme/variant rows when `langKeyPlacement == TOOLBAR` (already on toolbar).
 * - Omits `SwapScreen` when pinned on an active `FULL` toolbar, and removes the Incognito tile.
 * - Mounts [DuoHeightResizeControl] for live continuous height adjustment (`40%..95%`) + utility tiles.
 */
@Composable
fun DuoQuickDrawer(
    state: DuoQuickDrawerState,
    onAction: (KeyAction) -> Unit,
    modifier: Modifier = Modifier,
    onKeyPressDown: (FeedbackKey) -> Unit = {}
) {
    val colors = LocalDuoColors.current
    val dimensions = LocalDuoDimensions.current

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.keyboardBackground)
            .padding(
                horizontal = dimensions.gridHorizontalPadding,
                vertical = dimensions.gridVerticalPadding
            ),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (state.showsLanguageControls()) {
            DrawerLanguageRow(
                state = state,
                colors = colors,
                onAction = onAction,
                onKeyPressDown = onKeyPressDown,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            )
        }

        DuoHeightResizeControl(
            heightFraction = state.heightFraction,
            onAction = onAction,
            onKeyPressDown = onKeyPressDown,
            modifier = Modifier
                .fillMaxWidth()
                .height(42.dp)
        )

        DrawerUtilityRow(
            state = state,
            onAction = onAction,
            onKeyPressDown = onKeyPressDown,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        )
    }
}

@Composable
private fun DrawerLanguageRow(
    state: DuoQuickDrawerState,
    colors: DuoColorTokens,
    onAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (state.langKeyPlacement == LangKeyPlacement.GRID) {
            DrawerActionTile(
                label = if (state.effectiveLanguage == Language.CHINESE) "中/英·中" else "中/英·英",
                selected = state.effectiveLanguage == Language.CHINESE,
                enabled = state.canToggleLanguage,
                modifier = Modifier.weight(1f),
                onClick = {
                    onKeyPressDown(FeedbackKey(KeyAction.ToggleLanguage, "中/英", FeedbackZone.TOOLBAR))
                    onAction(KeyAction.ToggleLanguage)
                }
            )
        }
        SchemeSegmentedRow(
            state = state,
            colors = colors,
            onAction = onAction,
            onKeyPressDown = onKeyPressDown,
            modifier = Modifier.weight(1.6f)
        )
        DrawerActionTile(
            label = if (state.variant == ChineseVariant.TRADITIONAL) "简/繁·繁" else "简/繁·简",
            selected = state.variant == ChineseVariant.TRADITIONAL,
            enabled = state.canToggleLanguage,
            modifier = Modifier.weight(1f),
            onClick = {
                onKeyPressDown(FeedbackKey(KeyAction.SwitchVariant, "简/繁", FeedbackZone.TOOLBAR))
                onAction(KeyAction.SwitchVariant)
            }
        )
    }
}

/**
 * Pure Compose Foundation (zero Material 3) continuous keyboard height control bar:
 * `[-] [draggable/tap-to-seek slider] [XX%] [+] [75%]`.
 * Emits `SetHeightFraction(f, persist = false)` during drag and `persist = true` on release/tap/step.
 */
@Composable
internal fun DuoHeightResizeControl(
    heightFraction: Float,
    onAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalDuoColors.current
    val dimensions = LocalDuoDimensions.current
    val clamped = DisplayPlacementPolicy.clampHeightFraction(heightFraction)
    val pct = (clamped * 100f).roundToInt()
    val decDesc = stringResource(R.string.duo_drawer_height_decrease)
    val incDesc = stringResource(R.string.duo_drawer_height_increase)
    val resetDesc = stringResource(R.string.duo_drawer_height_reset)
    val sliderDesc = stringResource(R.string.duo_drawer_height_slider)
    val corner = RoundedCornerShape(dimensions.keyCornerRadius)
    val isDefault = abs(clamped - DisplayPlacementPolicy.DEFAULT_HEIGHT_FRACTION) < 0.005f

    Row(
        modifier = modifier
            .clip(corner)
            .background(colors.barBackground)
            .border(width = 1.dp, color = colors.keyBorder, shape = corner)
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        HeightStepButton(
            label = "−",
            description = decDesc,
            enabled = clamped > DisplayPlacementPolicy.MIN_HEIGHT_FRACTION + 0.001f,
            selected = false,
            colors = colors,
            onClick = {
                val next = stepHeightFraction(clamped, -HEIGHT_RESIZE_STEP)
                val action = KeyAction.SetHeightFraction(next, persist = true)
                onKeyPressDown(FeedbackKey(action, "−", FeedbackZone.TOOLBAR))
                onAction(action)
            }
        )

        HeightDragTrack(
            heightFraction = clamped,
            sliderDescription = sliderDesc,
            colors = colors,
            onAction = onAction,
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
        )

        BasicText(
            text = "$pct%",
            maxLines = 1,
            style = TextStyle(
                color = colors.keyText,
                fontSize = dimensions.toolbarFontSp.sp,
                fontWeight = FontWeight.SemiBold
            )
        )

        HeightStepButton(
            label = "+",
            description = incDesc,
            enabled = clamped < DisplayPlacementPolicy.MAX_HEIGHT_FRACTION - 0.001f,
            selected = false,
            colors = colors,
            onClick = {
                val next = stepHeightFraction(clamped, HEIGHT_RESIZE_STEP)
                val action = KeyAction.SetHeightFraction(next, persist = true)
                onKeyPressDown(FeedbackKey(action, "+", FeedbackZone.TOOLBAR))
                onAction(action)
            }
        )

        HeightStepButton(
            label = "75%",
            description = resetDesc,
            enabled = !isDefault,
            selected = isDefault,
            colors = colors,
            onClick = {
                val action = KeyAction.SetHeightFraction(
                    DisplayPlacementPolicy.DEFAULT_HEIGHT_FRACTION,
                    persist = true
                )
                onKeyPressDown(FeedbackKey(action, "75%", FeedbackZone.TOOLBAR))
                onAction(action)
            }
        )
    }
}

@Composable
private fun HeightDragTrack(
    heightFraction: Float,
    sliderDescription: String,
    colors: DuoColorTokens,
    onAction: (KeyAction) -> Unit,
    modifier: Modifier = Modifier
) {
    val currentOnAction = rememberUpdatedState(onAction)
    val density = LocalDensity.current
    val padXPx = with(density) { HEIGHT_SLIDER_THUMB_RADIUS_DP.dp.toPx() }
    val ratio = heightTrackRatio(heightFraction)

    Canvas(
        modifier = modifier
            .semantics { contentDescription = sliderDescription }
            .pointerInput(padXPx) {
                awaitPointerEventScope {
                    var activePointerId: Long? = null
                    while (true) {
                        val event = awaitPointerEvent()
                        val widthPx = size.width.toFloat().coerceAtLeast(1f)
                        for (change in event.changes) {
                            val pid = change.id.value
                            if (change.pressed && !change.previousPressed && activePointerId == null) {
                                activePointerId = pid
                                change.consume()
                                val next = heightFractionFromTrackX(change.position.x, widthPx, padXPx)
                                currentOnAction.value(KeyAction.SetHeightFraction(next, persist = false))
                            } else if (activePointerId == pid) {
                                change.consume()
                                val next = heightFractionFromTrackX(change.position.x, widthPx, padXPx)
                                if (change.pressed) {
                                    currentOnAction.value(KeyAction.SetHeightFraction(next, persist = false))
                                } else {
                                    activePointerId = null
                                    currentOnAction.value(KeyAction.SetHeightFraction(next, persist = true))
                                }
                            }
                        }
                    }
                }
            }
    ) {
        val trackHeight = 6.dp.toPx()
        val thumbRadius = HEIGHT_SLIDER_THUMB_RADIUS_DP.dp.toPx()
        val padX = thumbRadius
        val trackWidth = (size.width - padX * 2f).coerceAtLeast(1f)
        val centerY = size.height * 0.5f
        val trackTop = centerY - trackHeight * 0.5f
        val trackRadius = CornerRadius(trackHeight * 0.5f, trackHeight * 0.5f)
        val thumbX = padX + trackWidth * ratio

        drawRoundRect(
            color = colors.keyBackground,
            topLeft = Offset(padX, trackTop),
            size = Size(trackWidth, trackHeight),
            cornerRadius = trackRadius
        )
        drawRoundRect(
            color = colors.keyBorder,
            topLeft = Offset(padX, trackTop),
            size = Size(trackWidth, trackHeight),
            cornerRadius = trackRadius,
            style = Stroke(width = 1.dp.toPx())
        )
        val activeWidth = (thumbX - padX).coerceAtLeast(0f)
        if (activeWidth > 0f) {
            drawRoundRect(
                color = colors.chipSelectedBackground,
                topLeft = Offset(padX, trackTop),
                size = Size(activeWidth, trackHeight),
                cornerRadius = trackRadius
            )
        }
        drawCircle(
            color = colors.chipSelectedBackground,
            radius = thumbRadius,
            center = Offset(thumbX, centerY)
        )
        drawCircle(
            color = colors.keyBorder,
            radius = thumbRadius,
            center = Offset(thumbX, centerY),
            style = Stroke(width = 1.5.dp.toPx())
        )
    }
}

@Suppress("LongParameterList")
@Composable
private fun HeightStepButton(
    label: String,
    description: String,
    enabled: Boolean,
    selected: Boolean,
    colors: DuoColorTokens,
    onClick: () -> Unit
) {
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val shape = RoundedCornerShape(6.dp)
    val bg = when {
        selected -> colors.chipSelectedBackground
        else -> colors.chipBackground
    }
    val fg = when {
        selected -> colors.chipSelectedText
        !enabled -> colors.keySecondaryText
        else -> colors.chipText
    }
    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = 34.dp)
            .fillMaxHeight()
            .clip(shape)
            .background(bg)
            .border(width = 1.dp, color = colors.keyBorder, shape = shape)
            .semantics {
                role = Role.Button
                contentDescription = description
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                enabled = enabled,
                onClick = onClick
            )
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = label,
            maxLines = 1,
            style = TextStyle(
                color = fg,
                fontSize = LocalDuoDimensions.current.toolbarFontSp.sp,
                fontWeight = FontWeight.SemiBold
            )
        )
    }
}

@Composable
private fun DrawerUtilityRow(
    state: DuoQuickDrawerState,
    onAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        DrawerActionTile(
            label = if (state.includeNumberRow) "数字行 · 开" else "数字行 · 关",
            selected = state.includeNumberRow,
            enabled = true,
            modifier = Modifier.weight(1f),
            onClick = {
                onKeyPressDown(FeedbackKey(KeyAction.ToggleNumberRow, "数字行", FeedbackZone.TOOLBAR))
                onAction(KeyAction.ToggleNumberRow)
            }
        )
        if (state.showsSwapScreenTile()) {
            DrawerActionTile(
                label = if (state.isOverlayMode) "换屏 · 异屏" else "换屏 · 同屏",
                selected = state.isOverlayMode,
                enabled = true,
                modifier = Modifier.weight(1f),
                onClick = {
                    onKeyPressDown(FeedbackKey(KeyAction.SwapScreen, "换屏", FeedbackZone.TOOLBAR))
                    onAction(KeyAction.SwapScreen)
                }
            )
        }
        if (state.canSwitchIme) {
            DrawerActionTile(
                label = "切换输入法",
                selected = false,
                enabled = true,
                modifier = Modifier.weight(1f),
                onClick = {
                    onKeyPressDown(FeedbackKey(KeyAction.SwitchIme, "切换输入法", FeedbackZone.TOOLBAR))
                    onAction(KeyAction.SwitchIme)
                }
            )
        }
    }
}

@Composable
private fun SchemeSegmentedRow(
    state: DuoQuickDrawerState,
    colors: DuoColorTokens,
    onAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit,
    modifier: Modifier = Modifier
) {
    val dimensions = LocalDuoDimensions.current
    val corner = RoundedCornerShape(dimensions.keyCornerRadius)
    val enabled = state.canToggleLanguage
    val activeScheme = state.activeChineseScheme
    val isT9 = activeScheme == ChineseScheme.PINYIN_T9
    val target26 = if (activeScheme == ChineseScheme.XIAOHE_SHUANGPIN) {
        ChineseScheme.XIAOHE_SHUANGPIN
    } else {
        ChineseScheme.PINYIN_26
    }
    Row(
        modifier = modifier
            .fillMaxHeight()
            .clip(corner)
            .background(colors.barBackground)
            .border(width = 1.dp, color = colors.keyBorder, shape = corner)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        DrawerSegmentOption(
            label = "26键",
            selected = !isT9,
            enabled = enabled,
            modifier = Modifier.weight(1f),
            onClick = {
                val action = KeyAction.SelectChineseScheme(target26)
                onKeyPressDown(FeedbackKey(action, "26键", FeedbackZone.TOOLBAR))
                onAction(action)
            }
        )
        DrawerSegmentOption(
            label = "九宫格",
            selected = isT9,
            enabled = enabled,
            modifier = Modifier.weight(1f),
            onClick = {
                val action = KeyAction.SelectChineseScheme(ChineseScheme.PINYIN_T9)
                onKeyPressDown(FeedbackKey(action, "九宫格", FeedbackZone.TOOLBAR))
                onAction(action)
            }
        )
    }
}

@Composable
private fun DrawerSegmentOption(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val colors = LocalDuoColors.current
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val bg = if (selected && enabled) colors.chipSelectedBackground else colors.chipBackground
    val fg = when {
        !enabled -> colors.keySecondaryText
        selected -> colors.chipSelectedText
        else -> colors.chipText
    }
    Box(
        modifier = modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(6.dp))
            .background(bg)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                enabled = enabled,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = label,
            maxLines = 1,
            style = TextStyle(
                color = fg,
                fontSize = LocalDuoDimensions.current.barButtonFontSp.sp,
                fontWeight = if (selected && enabled) FontWeight.SemiBold else FontWeight.Medium
            )
        )
    }
}

@Composable
private fun DrawerActionTile(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val colors = LocalDuoColors.current
    val dimensions = LocalDuoDimensions.current
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val corner = RoundedCornerShape(dimensions.keyCornerRadius)
    val bg = if (selected && enabled) colors.chipSelectedBackground else colors.keyBackground
    val fg = when {
        !enabled -> colors.keySecondaryText
        selected -> colors.chipSelectedText
        else -> colors.keyText
    }
    Box(
        modifier = modifier
            .fillMaxHeight()
            .clip(corner)
            .background(bg)
            .border(width = 1.dp, color = colors.keyBorder, shape = corner)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                enabled = enabled,
                onClick = onClick
            )
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = label,
            maxLines = 1,
            style = TextStyle(
                color = fg,
                fontSize = dimensions.barButtonFontSp.sp,
                fontWeight = if (selected && enabled) FontWeight.SemiBold else FontWeight.Medium
            )
        )
    }
}
