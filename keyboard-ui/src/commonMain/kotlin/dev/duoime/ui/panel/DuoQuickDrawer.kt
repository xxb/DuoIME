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
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.FeedbackKeyBounds
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.LangKeyPlacement
import dev.duoime.core.model.Language
import dev.duoime.core.model.QuickPin
import dev.duoime.core.model.ToolbarMode
import dev.duoime.core.policy.DisplayPlacementPolicy
import dev.duoime.core.voice.VoiceUiAction
import dev.duoime.ui.FeedbackBoundsHolder
import dev.duoime.ui.bar.DEFAULT_TOOLBAR_PINS
import dev.duoime.ui.bar.VOICE_ENTRY_META_ACTION
import dev.duoime.ui.i18n.DuoStringKey
import dev.duoime.ui.i18n.duoString
import dev.duoime.ui.theme.DuoColorTokens
import dev.duoime.ui.theme.DuoThemePreset
import dev.duoime.ui.theme.LocalDuoColors
import dev.duoime.ui.theme.LocalDuoDimensions
import dev.duoime.ui.theme.LocalDuoThemePreset
import dev.duoime.ui.theme.disabledTextColor
import dev.duoime.ui.theme.surfaceBackground
import dev.duoime.ui.toFeedbackKeyBounds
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
internal data class DuoQuickDrawerState(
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
    val toolbarMode: ToolbarMode = ToolbarMode.FULL,
    val reverseFlickDirection: Boolean = false,
    val canUseVoice: Boolean = false,
    val hostOwnsHeight: Boolean = false,
    val hasHostAccessoryButtons: Boolean = false,
    val showHostAccessoryBar: Boolean = true,
    val hapticEnabled: Boolean = true,
    val canToggleHaptic: Boolean = false,
    val soundEnabled: Boolean = false,
    val canToggleSound: Boolean = false
)

internal fun <T> chunkDrawerUtilityTiles(tiles: List<T>): List<List<T>> {
    if (tiles.isEmpty()) return emptyList()
    if (tiles.size <= 3) return listOf(tiles)
    val firstRowCount = (tiles.size + 1) / 2
    return listOf(tiles.subList(0, firstRowCount), tiles.subList(firstRowCount, tiles.size))
}

internal fun DuoQuickDrawerState.showsLanguageControls(): Boolean = langKeyPlacement != LangKeyPlacement.TOOLBAR

internal fun DuoQuickDrawerState.showsToolbarVariantTile(): Boolean =
    langKeyPlacement == LangKeyPlacement.TOOLBAR && canToggleLanguage

internal fun DuoQuickDrawerState.showsSwapScreenTile(): Boolean =
    canSwapScreen && !(toolbarMode == ToolbarMode.FULL && QuickPin.SWAP_SCREEN in toolbarPins)

internal fun DuoQuickDrawerState.showsSketchTile(): Boolean =
    !(toolbarMode == ToolbarMode.FULL && QuickPin.SKETCH in toolbarPins)

internal fun DuoQuickDrawerState.showsVoiceTile(): Boolean =
    canUseVoice && !(toolbarMode == ToolbarMode.FULL && QuickPin.VOICE in toolbarPins)

internal fun DuoQuickDrawerState.showsHostAccessoryToggle(): Boolean = hasHostAccessoryButtons

/**
 * Pure-JVM action metadata for [DuoQuickDrawer] verified by zero-duplication invariant tests.
 */
internal object DuoQuickDrawerMeta {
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
        } else if (state.showsToolbarVariantTile()) {
            add(KeyAction.SwitchVariant)
        }
        if (!state.hostOwnsHeight) {
            add(
                KeyAction.SetHeightFraction(
                    DisplayPlacementPolicy.clampHeightFraction(state.heightFraction),
                    persist = true
                )
            )
        }
        add(KeyAction.ToggleNumberRow)
        add(KeyAction.ToggleReverseFlick)
        if (state.canToggleHaptic) add(KeyAction.ToggleHaptic)
        if (state.canToggleSound) add(KeyAction.ToggleSound)
        if (state.showsHostAccessoryToggle()) add(KeyAction.ToggleHostAccessoryBar)
        if (state.showsSketchTile()) add(KeyAction.OpenPanel(KeyboardPanel.SKETCH))
        if (state.showsVoiceTile()) add(VOICE_ENTRY_META_ACTION)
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
internal fun DuoQuickDrawer(
    state: DuoQuickDrawerState,
    onAction: (KeyAction) -> Unit,
    modifier: Modifier = Modifier,
    onKeyPressDown: (FeedbackKey) -> Unit = {},
    onVoiceAction: (VoiceUiAction) -> Unit = {}
) {
    val colors = LocalDuoColors.current
    val dimensions = LocalDuoDimensions.current

    Column(
        modifier = modifier
            .fillMaxSize()
            .surfaceBackground(colors.keyboardBackground)
            .padding(
                horizontal = dimensions.gridHorizontalPadding,
                vertical = dimensions.gridVerticalPadding
            ),
        verticalArrangement = Arrangement.spacedBy(4.dp)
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

        if (!state.hostOwnsHeight) {
            DuoHeightResizeControl(
                heightFraction = state.heightFraction,
                onAction = onAction,
                onKeyPressDown = onKeyPressDown,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(38.dp)
            )
        }

        DrawerUtilityGrid(
            state = state,
            onAction = onAction,
            onKeyPressDown = onKeyPressDown,
            onVoiceAction = onVoiceAction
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
    val langLabel = duoString(
        if (state.effectiveLanguage == Language.CHINESE) {
            DuoStringKey.DUO_DRAWER_LANG_ZH
        } else {
            DuoStringKey.DUO_DRAWER_LANG_EN
        }
    )
    val variantLabel = duoString(
        if (state.variant == ChineseVariant.TRADITIONAL) {
            DuoStringKey.DUO_DRAWER_VARIANT_TRAD
        } else {
            DuoStringKey.DUO_DRAWER_VARIANT_SIMP
        }
    )
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (state.langKeyPlacement == LangKeyPlacement.GRID) {
            DrawerActionTile(
                label = langLabel,
                selected = state.effectiveLanguage == Language.CHINESE,
                enabled = state.canToggleLanguage,
                modifier = Modifier.weight(1f),
                onClick = { bounds ->
                    onKeyPressDown(FeedbackKey(KeyAction.ToggleLanguage, langLabel, FeedbackZone.TOOLBAR, bounds))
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
            label = variantLabel,
            selected = state.variant == ChineseVariant.TRADITIONAL,
            enabled = state.canToggleLanguage,
            modifier = Modifier.weight(1f),
            onClick = { bounds ->
                onKeyPressDown(FeedbackKey(KeyAction.SwitchVariant, variantLabel, FeedbackZone.TOOLBAR, bounds))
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
    val decDesc = duoString(DuoStringKey.DUO_DRAWER_HEIGHT_DECREASE)
    val incDesc = duoString(DuoStringKey.DUO_DRAWER_HEIGHT_INCREASE)
    val resetDesc = duoString(DuoStringKey.DUO_DRAWER_HEIGHT_RESET)
    val sliderDesc = duoString(DuoStringKey.DUO_DRAWER_HEIGHT_SLIDER)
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
            onClick = { bounds ->
                val next = stepHeightFraction(clamped, -HEIGHT_RESIZE_STEP)
                val action = KeyAction.SetHeightFraction(next, persist = true)
                onKeyPressDown(FeedbackKey(action, "−", FeedbackZone.TOOLBAR, bounds))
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
            onClick = { bounds ->
                val next = stepHeightFraction(clamped, HEIGHT_RESIZE_STEP)
                val action = KeyAction.SetHeightFraction(next, persist = true)
                onKeyPressDown(FeedbackKey(action, "+", FeedbackZone.TOOLBAR, bounds))
                onAction(action)
            }
        )

        HeightStepButton(
            label = "75%",
            description = resetDesc,
            enabled = !isDefault,
            selected = isDefault,
            colors = colors,
            onClick = { bounds ->
                val action = KeyAction.SetHeightFraction(
                    DisplayPlacementPolicy.DEFAULT_HEIGHT_FRACTION,
                    persist = true
                )
                onKeyPressDown(FeedbackKey(action, "75%", FeedbackZone.TOOLBAR, bounds))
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
    onClick: (FeedbackKeyBounds?) -> Unit
) {
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val boundsHolder = remember { FeedbackBoundsHolder() }
    val shape = RoundedCornerShape(6.dp)
    val bg = when {
        selected -> colors.chipSelectedBackground
        else -> colors.chipBackground
    }
    val fg = when {
        selected -> colors.chipSelectedText
        !enabled -> colors.disabledTextColor()
        else -> colors.chipText
    }
    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = 34.dp)
            .fillMaxHeight()
            .onGloballyPositioned { coords -> boundsHolder.bounds = coords.toFeedbackKeyBounds() }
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
                onClick = { onClick(boundsHolder.bounds) }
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

private data class DrawerUtilityTileSpec(
    val label: String,
    val selected: Boolean,
    val enabled: Boolean = true,
    val onClick: (FeedbackKeyBounds?) -> Unit
)

@Composable
private fun ColumnScope.DrawerUtilityGrid(
    state: DuoQuickDrawerState,
    onAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit,
    onVoiceAction: (VoiceUiAction) -> Unit
) {
    val tiles = buildDrawerUtilityTileSpecs(
        state = state,
        onAction = onAction,
        onKeyPressDown = onKeyPressDown,
        onVoiceAction = onVoiceAction
    )
    for (rowTiles in chunkDrawerUtilityTiles(tiles)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            for (tile in rowTiles) {
                DrawerActionTile(
                    label = tile.label,
                    selected = tile.selected,
                    enabled = tile.enabled,
                    modifier = Modifier.weight(1f),
                    onClick = tile.onClick
                )
            }
        }
    }
}

private data class DrawerUtilityLabels(
    val numRow: String,
    val revFlick: String,
    val haptic: String,
    val sound: String,
    val variant: String,
    val accessoryBar: String,
    val swap: String,
    val sketch: String,
    val voice: String,
    val switchIme: String
)

@Composable
private fun rememberDrawerUtilityLabels(state: DuoQuickDrawerState): DrawerUtilityLabels = DrawerUtilityLabels(
    numRow = duoString(
        if (state.includeNumberRow) DuoStringKey.DUO_DRAWER_NUMBER_ROW_ON else DuoStringKey.DUO_DRAWER_NUMBER_ROW_OFF
    ),
    revFlick = duoString(
        if (state.reverseFlickDirection) DuoStringKey.DUO_DRAWER_REVERSE_FLICK_ON else DuoStringKey.DUO_DRAWER_REVERSE_FLICK_OFF
    ),
    haptic = duoString(
        if (state.hapticEnabled) DuoStringKey.DUO_DRAWER_HAPTIC_ON else DuoStringKey.DUO_DRAWER_HAPTIC_OFF
    ),
    sound = duoString(
        if (state.soundEnabled) DuoStringKey.DUO_DRAWER_SOUND_ON else DuoStringKey.DUO_DRAWER_SOUND_OFF
    ),
    variant = duoString(
        if (state.variant == ChineseVariant.TRADITIONAL) DuoStringKey.DUO_DRAWER_VARIANT_TRAD else DuoStringKey.DUO_DRAWER_VARIANT_SIMP
    ),
    accessoryBar = duoString(
        if (state.showHostAccessoryBar) DuoStringKey.DUO_DRAWER_ACCESSORY_BAR_ON else DuoStringKey.DUO_DRAWER_ACCESSORY_BAR_OFF
    ),
    swap = duoString(
        if (state.isOverlayMode) DuoStringKey.DUO_DRAWER_SWAP_OVERLAY else DuoStringKey.DUO_DRAWER_SWAP_INLINE
    ),
    sketch = duoString(DuoStringKey.DUO_DRAWER_SKETCH),
    voice = duoString(DuoStringKey.DUO_DRAWER_VOICE),
    switchIme = duoString(DuoStringKey.DUO_DRAWER_SWITCH_IME)
)

@Composable
private fun buildDrawerUtilityTileSpecs(
    state: DuoQuickDrawerState,
    onAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit,
    onVoiceAction: (VoiceUiAction) -> Unit
): List<DrawerUtilityTileSpec> {
    val labels = rememberDrawerUtilityLabels(state)
    return buildList {
        appendCoreDrawerTiles(state, labels, onAction, onKeyPressDown)
        appendCapabilityDrawerTiles(state, labels, onAction, onKeyPressDown, onVoiceAction)
    }
}

private fun MutableList<DrawerUtilityTileSpec>.appendCoreDrawerTiles(
    state: DuoQuickDrawerState,
    labels: DrawerUtilityLabels,
    onAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit
) {
    if (state.showsToolbarVariantTile()) {
        add(
            DrawerUtilityTileSpec(
                label = labels.variant,
                selected = state.variant == ChineseVariant.TRADITIONAL,
                enabled = state.canToggleLanguage
            ) { bounds ->
                onKeyPressDown(FeedbackKey(KeyAction.SwitchVariant, labels.variant, FeedbackZone.TOOLBAR, bounds))
                onAction(KeyAction.SwitchVariant)
            }
        )
    }
    add(
        DrawerUtilityTileSpec(label = labels.numRow, selected = state.includeNumberRow) { bounds ->
            onKeyPressDown(FeedbackKey(KeyAction.ToggleNumberRow, labels.numRow, FeedbackZone.TOOLBAR, bounds))
            onAction(KeyAction.ToggleNumberRow)
        }
    )
    add(
        DrawerUtilityTileSpec(label = labels.revFlick, selected = state.reverseFlickDirection) { bounds ->
            onKeyPressDown(FeedbackKey(KeyAction.ToggleReverseFlick, labels.revFlick, FeedbackZone.TOOLBAR, bounds))
            onAction(KeyAction.ToggleReverseFlick)
        }
    )
    // Feedback toggles intentionally omit onKeyPressDown so host handlers play confirmation
    // preview only when enabling and stay silent/still when disabling.
    if (state.canToggleHaptic) {
        add(
            DrawerUtilityTileSpec(label = labels.haptic, selected = state.hapticEnabled) {
                onAction(KeyAction.ToggleHaptic)
            }
        )
    }
    if (state.canToggleSound) {
        add(
            DrawerUtilityTileSpec(label = labels.sound, selected = state.soundEnabled) {
                onAction(KeyAction.ToggleSound)
            }
        )
    }
    if (state.showsHostAccessoryToggle()) {
        add(
            DrawerUtilityTileSpec(label = labels.accessoryBar, selected = state.showHostAccessoryBar) { bounds ->
                onKeyPressDown(
                    FeedbackKey(KeyAction.ToggleHostAccessoryBar, labels.accessoryBar, FeedbackZone.TOOLBAR, bounds)
                )
                onAction(KeyAction.ToggleHostAccessoryBar)
            }
        )
    }
}

private fun MutableList<DrawerUtilityTileSpec>.appendCapabilityDrawerTiles(
    state: DuoQuickDrawerState,
    labels: DrawerUtilityLabels,
    onAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit,
    onVoiceAction: (VoiceUiAction) -> Unit
) {
    if (state.showsSketchTile()) {
        val sketchAction = KeyAction.OpenPanel(KeyboardPanel.SKETCH)
        add(
            DrawerUtilityTileSpec(label = labels.sketch, selected = false) { bounds ->
                onKeyPressDown(FeedbackKey(sketchAction, labels.sketch, FeedbackZone.TOOLBAR, bounds))
                onAction(sketchAction)
            }
        )
    }
    if (state.showsVoiceTile()) {
        add(
            DrawerUtilityTileSpec(label = labels.voice, selected = false) { bounds ->
                onKeyPressDown(FeedbackKey(VOICE_ENTRY_META_ACTION, labels.voice, FeedbackZone.TOOLBAR, bounds))
                onVoiceAction(VoiceUiAction.StartRecording)
            }
        )
    }
    if (state.showsSwapScreenTile()) {
        add(
            DrawerUtilityTileSpec(label = labels.swap, selected = state.isOverlayMode) { bounds ->
                onKeyPressDown(FeedbackKey(KeyAction.SwapScreen, labels.swap, FeedbackZone.TOOLBAR, bounds))
                onAction(KeyAction.SwapScreen)
            }
        )
    }
    if (state.canSwitchIme) {
        add(
            DrawerUtilityTileSpec(label = labels.switchIme, selected = false) { bounds ->
                onKeyPressDown(FeedbackKey(KeyAction.SwitchIme, labels.switchIme, FeedbackZone.TOOLBAR, bounds))
                onAction(KeyAction.SwitchIme)
            }
        )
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
    val label26 = duoString(DuoStringKey.DUO_DRAWER_SCHEME_26)
    val labelT9 = duoString(DuoStringKey.DUO_DRAWER_SCHEME_T9)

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
            label = label26,
            selected = !isT9,
            enabled = enabled,
            modifier = Modifier.weight(1f),
            onClick = { bounds ->
                val action = KeyAction.SelectChineseScheme(target26)
                onKeyPressDown(FeedbackKey(action, label26, FeedbackZone.TOOLBAR, bounds))
                onAction(action)
            }
        )
        DrawerSegmentOption(
            label = labelT9,
            selected = isT9,
            enabled = enabled,
            modifier = Modifier.weight(1f),
            onClick = { bounds ->
                val action = KeyAction.SelectChineseScheme(ChineseScheme.PINYIN_T9)
                onKeyPressDown(FeedbackKey(action, labelT9, FeedbackZone.TOOLBAR, bounds))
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
    onClick: (FeedbackKeyBounds?) -> Unit
) {
    val colors = LocalDuoColors.current
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val boundsHolder = remember { FeedbackBoundsHolder() }
    val bg = if (selected && enabled) colors.chipSelectedBackground else colors.chipBackground
    val fg = when {
        !enabled -> colors.disabledTextColor()
        selected -> colors.chipSelectedText
        else -> colors.chipText
    }
    Box(
        modifier = modifier
            .fillMaxHeight()
            .onGloballyPositioned { coords -> boundsHolder.bounds = coords.toFeedbackKeyBounds() }
            .clip(RoundedCornerShape(6.dp))
            .background(bg)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                enabled = enabled,
                onClick = { onClick(boundsHolder.bounds) }
            )
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = label,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                color = fg,
                fontSize = LocalDuoDimensions.current.barButtonFontSp.sp,
                fontWeight = if (selected && enabled) FontWeight.SemiBold else FontWeight.Medium,
                textAlign = TextAlign.Center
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
    onClick: (FeedbackKeyBounds?) -> Unit
) {
    val colors = LocalDuoColors.current
    val dimensions = LocalDuoDimensions.current
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val boundsHolder = remember { FeedbackBoundsHolder() }
    val corner = RoundedCornerShape(dimensions.keyCornerRadius)
    val bg = if (selected && enabled) colors.chipSelectedBackground else colors.keyBackground
    val fg = when {
        !enabled -> colors.disabledTextColor()
        selected -> colors.chipSelectedText
        else -> colors.keyText
    }
    Box(
        modifier = modifier
            .fillMaxHeight()
            .onGloballyPositioned { coords -> boundsHolder.bounds = coords.toFeedbackKeyBounds() }
            .clip(corner)
            .background(bg)
            .border(width = 1.dp, color = colors.keyBorder, shape = corner)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                enabled = enabled,
                onClick = { onClick(boundsHolder.bounds) }
            )
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = label,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                color = fg,
                fontSize = dimensions.barButtonFontSp.sp,
                fontWeight = if (selected && enabled) FontWeight.SemiBold else FontWeight.Medium,
                textAlign = TextAlign.Center
            )
        )
    }
}
