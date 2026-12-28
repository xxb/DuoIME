// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.bar

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.duoime.core.model.ExtensionModifierLatch
import dev.duoime.core.model.ExtensionModifierState
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.KeyAction
import dev.duoime.core.protocol.ExtensionActionType
import dev.duoime.core.protocol.ExtensionToolbarButton
import dev.duoime.ui.FeedbackBoundsHolder
import dev.duoime.ui.theme.DuoColorTokens
import dev.duoime.ui.theme.DuoThemePreset
import dev.duoime.ui.theme.LocalDuoColors
import dev.duoime.ui.theme.LocalDuoDimensions
import dev.duoime.ui.theme.LocalDuoThemePreset
import dev.duoime.ui.theme.surfaceBackground
import dev.duoime.ui.toFeedbackKeyBounds
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private const val REPEAT_INITIAL_DELAY_MS = 350L
private const val REPEAT_INTERVAL_MS = 55L
private val LEADING_MODIFIER_BADGES = setOf("⇧", "^", "⌥", "↑")

internal enum class AccessoryBadgePlacement {
    LEADING,
    TRAILING
}

internal fun resolveAccessoryBadgePlacement(badge: String, button: ExtensionToolbarButton): AccessoryBadgePlacement {
    val isModifierBadge = badge in LEADING_MODIFIER_BADGES ||
        (
            button.longPressActionType == ExtensionActionType.SEND_KEY &&
                (
                    button.longPressValue.startsWith("shift+", ignoreCase = true) ||
                        button.longPressValue.startsWith("ctrl+", ignoreCase = true) ||
                        button.longPressValue.startsWith("alt+", ignoreCase = true)
                    )
            )
    return if (isModifierBadge) AccessoryBadgePlacement.LEADING else AccessoryBadgePlacement.TRAILING
}

/**
 * Immutable render state for [DuoHostAccessoryBar].
 */
@Immutable
internal data class DuoHostAccessoryBarState(
    val buttons: List<ExtensionToolbarButton>,
    val modifierState: ExtensionModifierState = ExtensionModifierState.NONE
)

/**
 * Immutable callback bundle for [DuoHostAccessoryBar].
 */
@Immutable
internal data class DuoHostAccessoryBarCallbacks(
    val onButtonClick: (ExtensionToolbarButton) -> Unit,
    val onButtonLongPress: (ExtensionToolbarButton) -> Unit = {},
    val onKeyPressDown: (FeedbackKey) -> Unit = {},
    val onKeyRepeat: (FeedbackKey) -> Unit = {}
)

/**
 * Dedicated host-declared shortcut strip rendered above [DuoToolbar] / [CandidateBar]
 * whenever an active editor supplies `accessoryButtons` in `dev.duoime.ext.v1`.
 * Scales dynamically to [dev.duoime.ui.theme.DuoDimensionTokens.accessoryBarHeight] so its
 * height matches the toolbar and main keyboard keycap rows.
 */
@Composable
internal fun DuoHostAccessoryBar(
    state: DuoHostAccessoryBarState,
    callbacks: DuoHostAccessoryBarCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalDuoColors.current
    val dimensions = LocalDuoDimensions.current
    val isEink = LocalDuoThemePreset.current == DuoThemePreset.EINK
    val listState = rememberLazyListState()
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(dimensions.accessoryBarHeight)
            .surfaceBackground(colors.barBackground)
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
        ) {
            LazyRow(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                items(
                    items = state.buttons,
                    key = { button -> "acc:${button.id}" }
                ) { button ->
                    AccessoryButtonChip(
                        button = button,
                        modifierLatch = if (button.actionType == ExtensionActionType.MODIFIER) {
                            state.modifierState.latchOf(button.value)
                        } else {
                            ExtensionModifierLatch.OFF
                        },
                        colors = colors,
                        callbacks = callbacks
                    )
                }
            }
            if (!isEink && colors.barBackground.alpha > 0f && listState.canScrollForward) {
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .width(20.dp)
                        .fillMaxHeight()
                        .background(
                            Brush.horizontalGradient(
                                colors = listOf(Color.Transparent, colors.barBackground)
                            )
                        )
                )
            }
        }
    }
}

private fun resolveChipBorderModifier(
    inToolbar: Boolean,
    isEink: Boolean,
    colors: DuoColorTokens,
    shape: RoundedCornerShape,
    locked: Boolean = false
): Modifier = when {
    locked -> Modifier.border(width = 1.5.dp, color = colors.accentKeyBackground, shape = shape)
    isEink -> Modifier.border(width = 1.dp, color = colors.keyBorder, shape = shape)
    inToolbar -> Modifier
    else -> Modifier.border(
        width = 0.5.dp,
        color = colors.keyBorder.copy(alpha = colors.keyBorder.alpha * 0.35f),
        shape = shape
    )
}

@Suppress("LongParameterList")
@Composable
internal fun AccessoryButtonChip(
    button: ExtensionToolbarButton,
    modifierLatch: ExtensionModifierLatch,
    colors: DuoColorTokens,
    callbacks: DuoHostAccessoryBarCallbacks,
    modifier: Modifier = Modifier,
    constrainLabelToBounds: Boolean = false,
    inToolbar: Boolean = false
) {
    when {
        button.actionType == ExtensionActionType.MODIFIER -> ModifierAccessoryChip(
            button = button,
            latch = modifierLatch,
            colors = colors,
            callbacks = callbacks,
            modifier = modifier,
            inToolbar = inToolbar
        )
        button.repeatable -> RepeatableAccessoryChip(
            button = button,
            colors = colors,
            callbacks = callbacks,
            modifier = modifier,
            inToolbar = inToolbar
        )
        else -> StandardAccessoryChip(
            button = button,
            colors = colors,
            callbacks = callbacks,
            modifier = modifier,
            constrainLabelToBounds = constrainLabelToBounds,
            inToolbar = inToolbar
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Suppress("LongParameterList")
@Composable
private fun ModifierAccessoryChip(
    button: ExtensionToolbarButton,
    latch: ExtensionModifierLatch,
    colors: DuoColorTokens,
    callbacks: DuoHostAccessoryBarCallbacks,
    modifier: Modifier = Modifier,
    inToolbar: Boolean = false
) {
    val dimensions = LocalDuoDimensions.current
    val isEink = LocalDuoThemePreset.current == DuoThemePreset.EINK
    val active = latch != ExtensionModifierLatch.OFF
    val locked = latch == ExtensionModifierLatch.LOCKED
    val bg = if (active) colors.chipSelectedBackground else colors.chipBackground
    val fg = if (active) colors.chipSelectedText else colors.chipText
    val cornerRadius = if (inToolbar) 8.dp else (dimensions.keyCornerRadius - 2.dp).coerceAtLeast(4.dp)
    val shape = RoundedCornerShape(cornerRadius)
    val borderModifier = resolveChipBorderModifier(inToolbar, isEink, colors, shape, locked = locked)
    val indication = if (isEink) null else LocalIndication.current
    val boundsHolder = remember { FeedbackBoundsHolder() }
    val fontSizeSp = if (inToolbar) dimensions.toolbarFontSp else dimensions.accessoryFontSp

    Row(
        modifier = modifier
            .defaultMinSize(minWidth = 36.dp)
            .fillMaxHeight()
            .onGloballyPositioned { coords -> boundsHolder.bounds = coords.toFeedbackKeyBounds() }
            .clip(shape)
            .background(bg)
            .then(borderModifier)
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                onClick = {
                    callbacks.onKeyPressDown(
                        FeedbackKey(
                            KeyAction.Custom(button.id),
                            button.label,
                            FeedbackZone.TOOLBAR,
                            boundsHolder.bounds
                        )
                    )
                    callbacks.onButtonClick(button)
                },
                onLongClick = {
                    callbacks.onKeyPressDown(
                        FeedbackKey(
                            KeyAction.Custom(button.id),
                            button.label,
                            FeedbackZone.TOOLBAR,
                            boundsHolder.bounds
                        )
                    )
                    callbacks.onButtonLongPress(button)
                }
            )
            .padding(horizontal = if (inToolbar) 8.dp else 10.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        BasicText(
            text = button.label,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                color = fg,
                fontSize = fontSizeSp.sp,
                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium
            )
        )
        if (locked) {
            Box(
                modifier = Modifier
                    .size(4.dp)
                    .clip(CircleShape)
                    .background(fg)
            )
        }
    }
}

private data class RepeatableChipMetrics(
    val shape: RoundedCornerShape,
    val borderModifier: Modifier,
    val fontSizeSp: Float,
    val minWidthDp: androidx.compose.ui.unit.Dp,
    val hPaddingDp: androidx.compose.ui.unit.Dp
)

private fun resolveRepeatableChipMetrics(
    button: ExtensionToolbarButton,
    colors: DuoColorTokens,
    dimensions: dev.duoime.ui.theme.DuoDimensionTokens,
    isEink: Boolean,
    inToolbar: Boolean
): RepeatableChipMetrics {
    val cornerRadius = if (inToolbar) 8.dp else (dimensions.keyCornerRadius - 2.dp).coerceAtLeast(4.dp)
    val shape = RoundedCornerShape(cornerRadius)
    val isSingleGlyph = dev.duoime.ui.util.countUnicodeCodePoints(button.label) == 1
    val fontSizeSp = when {
        inToolbar && isSingleGlyph -> dimensions.toolbarFontSp + 2f
        inToolbar -> dimensions.toolbarFontSp
        else -> dimensions.accessoryFontSp
    }
    return RepeatableChipMetrics(
        shape = shape,
        borderModifier = resolveChipBorderModifier(inToolbar, isEink, colors, shape),
        fontSizeSp = fontSizeSp,
        minWidthDp = if (inToolbar && resolveDirectionalKeyDirection(button) != null) {
            DIRECTIONAL_ARROW_WIDTH_DP.dp
        } else {
            36.dp
        },
        hPaddingDp = if (inToolbar) 8.dp else 10.dp
    )
}

@Composable
private fun RepeatableAccessoryChip(
    button: ExtensionToolbarButton,
    colors: DuoColorTokens,
    callbacks: DuoHostAccessoryBarCallbacks,
    modifier: Modifier = Modifier,
    inToolbar: Boolean = false
) {
    val dimensions = LocalDuoDimensions.current
    val isEink = LocalDuoThemePreset.current == DuoThemePreset.EINK
    val metrics = resolveRepeatableChipMetrics(button, colors, dimensions, isEink, inToolbar)
    val boundsHolder = remember { FeedbackBoundsHolder() }
    val scope = rememberCoroutineScope()
    val currentButton by rememberUpdatedState(button)
    val currentCallbacks by rememberUpdatedState(callbacks)

    Box(
        modifier = modifier
            .defaultMinSize(minWidth = metrics.minWidthDp)
            .fillMaxHeight()
            .onGloballyPositioned { coords -> boundsHolder.bounds = coords.toFeedbackKeyBounds() }
            .clip(metrics.shape)
            .background(colors.chipBackground)
            .then(metrics.borderModifier)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = button.label
                onClick(label = button.label) {
                    val btn = currentButton
                    val key = FeedbackKey(
                        KeyAction.Custom(btn.id),
                        btn.label,
                        FeedbackZone.TOOLBAR,
                        boundsHolder.bounds
                    )
                    currentCallbacks.onKeyPressDown(key)
                    currentCallbacks.onButtonClick(btn)
                    true
                }
            }
            .pointerInput(button.id) {
                val touchSlop = viewConfiguration.touchSlop
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    var repeatTriggered = false
                    val repeatJob = scope.launch {
                        delay(REPEAT_INITIAL_DELAY_MS)
                        repeatTriggered = true
                        while (isActive) {
                            val btn = currentButton
                            val key = FeedbackKey(
                                KeyAction.Custom(btn.id),
                                btn.label,
                                FeedbackZone.TOOLBAR,
                                boundsHolder.bounds
                            )
                            currentCallbacks.onKeyRepeat(key)
                            currentCallbacks.onButtonClick(btn)
                            delay(REPEAT_INTERVAL_MS)
                        }
                    }
                    var completedCleanly = false
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                completedCleanly = !change.isConsumed
                                break
                            }
                            val movedFar = (change.position - down.position).getDistance() > touchSlop
                            if (change.isConsumed || movedFar) {
                                break
                            }
                        }
                    } finally {
                        repeatJob.cancel()
                        if (completedCleanly && !repeatTriggered) {
                            val btn = currentButton
                            val key = FeedbackKey(
                                KeyAction.Custom(btn.id),
                                btn.label,
                                FeedbackZone.TOOLBAR,
                                boundsHolder.bounds
                            )
                            currentCallbacks.onKeyPressDown(key)
                            currentCallbacks.onButtonClick(btn)
                        }
                    }
                }
            }
            .padding(horizontal = metrics.hPaddingDp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = button.label,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                color = colors.chipText,
                fontSize = metrics.fontSizeSp.sp,
                fontWeight = FontWeight.Medium
            )
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Suppress("LongParameterList")
@Composable
private fun StandardAccessoryChip(
    button: ExtensionToolbarButton,
    colors: DuoColorTokens,
    callbacks: DuoHostAccessoryBarCallbacks,
    modifier: Modifier = Modifier,
    constrainLabelToBounds: Boolean = false,
    inToolbar: Boolean = false
) {
    val dimensions = LocalDuoDimensions.current
    val isEink = LocalDuoThemePreset.current == DuoThemePreset.EINK
    val cornerRadius = if (inToolbar) 8.dp else (dimensions.keyCornerRadius - 2.dp).coerceAtLeast(4.dp)
    val shape = RoundedCornerShape(cornerRadius)
    val borderModifier = resolveChipBorderModifier(inToolbar, isEink, colors, shape)
    val indication = if (isEink) null else LocalIndication.current
    val boundsHolder = remember { FeedbackBoundsHolder() }
    val fontSizeSp = if (inToolbar) dimensions.toolbarFontSp else dimensions.accessoryFontSp
    val longPressBadge = button.resolveLongPressBadge()
    val hasLongPress = longPressBadge != null
    val badgePlacement = longPressBadge?.let { resolveAccessoryBadgePlacement(it, button) }

    Row(
        modifier = modifier
            .defaultMinSize(minWidth = 36.dp)
            .fillMaxHeight()
            .onGloballyPositioned { coords -> boundsHolder.bounds = coords.toFeedbackKeyBounds() }
            .clip(shape)
            .background(colors.chipBackground)
            .then(borderModifier)
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                onClick = {
                    callbacks.onKeyPressDown(
                        FeedbackKey(
                            KeyAction.Custom(button.id),
                            button.label,
                            FeedbackZone.TOOLBAR,
                            boundsHolder.bounds
                        )
                    )
                    callbacks.onButtonClick(button)
                },
                onLongClick = if (hasLongPress) {
                    {
                        callbacks.onKeyPressDown(
                            FeedbackKey(
                                KeyAction.Custom(button.id),
                                button.label,
                                FeedbackZone.TOOLBAR,
                                boundsHolder.bounds
                            )
                        )
                        callbacks.onButtonLongPress(button)
                    }
                } else {
                    null
                }
            )
            .padding(horizontal = if (inToolbar) 8.dp else 10.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (longPressBadge != null && badgePlacement == AccessoryBadgePlacement.LEADING) {
            AccessoryBadgeText(badge = longPressBadge, colors = colors, isEink = isEink)
        }
        BasicText(
            text = button.label,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = if (constrainLabelToBounds) Modifier.weight(1f, fill = false) else Modifier,
            style = TextStyle(
                color = colors.chipText,
                fontSize = fontSizeSp.sp,
                fontWeight = FontWeight.Medium
            )
        )
        if (longPressBadge != null && badgePlacement == AccessoryBadgePlacement.TRAILING) {
            AccessoryBadgeText(badge = longPressBadge, colors = colors, isEink = isEink)
        }
    }
}

@Composable
private fun AccessoryBadgeText(badge: String, colors: DuoColorTokens, isEink: Boolean) {
    BasicText(
        text = badge,
        maxLines = 1,
        style = TextStyle(
            color = if (isEink) colors.keyText else colors.keySecondaryText.copy(alpha = 0.78f),
            fontSize = 10.sp,
            fontWeight = if (isEink) FontWeight.Bold else FontWeight.Medium
        )
    )
}
