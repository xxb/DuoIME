// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.bar

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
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
import dev.duoime.core.model.FeedbackKeyBounds
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.KeyAction
import dev.duoime.core.protocol.ExtensionActionType
import dev.duoime.core.protocol.ExtensionToolbarButton
import dev.duoime.ui.FeedbackBoundsHolder
import dev.duoime.ui.R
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

internal val HOST_ACCESSORY_BAR_HEIGHT = 34.dp
internal const val HOST_ACCESSORY_BAR_TOTAL_HEIGHT_DP = 35f

private const val REPEAT_INITIAL_DELAY_MS = 350L
private const val REPEAT_INTERVAL_MS = 55L
private const val ACCESSORY_COLLAPSE_FEEDBACK_ID = "accessory_collapse"

/**
 * Immutable render state for [DuoHostAccessoryBar].
 */
@Immutable
internal data class DuoHostAccessoryBarState(
    val buttons: List<ExtensionToolbarButton>,
    val modifierState: ExtensionModifierState = ExtensionModifierState.NONE,
    val canCollapse: Boolean = true
)

/**
 * Immutable callback bundle for [DuoHostAccessoryBar].
 */
@Immutable
internal data class DuoHostAccessoryBarCallbacks(
    val onButtonClick: (ExtensionToolbarButton) -> Unit,
    val onButtonLongPress: (ExtensionToolbarButton) -> Unit = {},
    val onCollapse: () -> Unit = {},
    val onKeyPressDown: (FeedbackKey) -> Unit = {},
    val onKeyRepeat: (FeedbackKey) -> Unit = {}
)

/**
 * Dedicated collapsible host-declared shortcut strip rendered above [DuoToolbar] / [CandidateBar]
 * whenever an active editor supplies `accessoryButtons` in `dev.duoime.ext.v1`.
 */
@Composable
internal fun DuoHostAccessoryBar(
    state: DuoHostAccessoryBarState,
    callbacks: DuoHostAccessoryBarCallbacks,
    modifier: Modifier = Modifier
) {
    val colors = LocalDuoColors.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(HOST_ACCESSORY_BAR_HEIGHT)
            .surfaceBackground(colors.barBackground)
            .padding(horizontal = 6.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        LazyRow(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
            contentPadding = PaddingValues(horizontal = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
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
        if (state.canCollapse) {
            CollapseAccessoryChip(
                colors = colors,
                onClick = { bounds ->
                    callbacks.onKeyPressDown(
                        FeedbackKey(
                            action = KeyAction.Custom(ACCESSORY_COLLAPSE_FEEDBACK_ID),
                            label = "▾",
                            zone = FeedbackZone.TOOLBAR,
                            bounds = bounds
                        )
                    )
                    callbacks.onCollapse()
                }
            )
        }
    }
}

@Composable
private fun AccessoryButtonChip(
    button: ExtensionToolbarButton,
    modifierLatch: ExtensionModifierLatch,
    colors: DuoColorTokens,
    callbacks: DuoHostAccessoryBarCallbacks
) {
    val clickAction = { bounds: FeedbackKeyBounds? ->
        callbacks.onKeyPressDown(FeedbackKey(KeyAction.Custom(button.id), button.label, FeedbackZone.TOOLBAR, bounds))
        callbacks.onButtonClick(button)
    }
    when {
        button.actionType == ExtensionActionType.MODIFIER -> ModifierAccessoryChip(
            label = button.label,
            latch = modifierLatch,
            colors = colors,
            onClick = { bounds -> clickAction(bounds) },
            onLongPress = { bounds ->
                callbacks.onKeyPressDown(
                    FeedbackKey(KeyAction.Custom(button.id), button.label, FeedbackZone.TOOLBAR, bounds)
                )
                callbacks.onButtonLongPress(button)
            }
        )
        button.repeatable -> RepeatableAccessoryChip(
            button = button,
            colors = colors,
            callbacks = callbacks
        )
        else -> StandardAccessoryChip(
            label = button.label,
            colors = colors,
            onClick = { bounds -> clickAction(bounds) }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ModifierAccessoryChip(
    label: String,
    latch: ExtensionModifierLatch,
    colors: DuoColorTokens,
    onClick: (FeedbackKeyBounds?) -> Unit,
    onLongPress: (FeedbackKeyBounds?) -> Unit
) {
    val active = latch != ExtensionModifierLatch.OFF
    val locked = latch == ExtensionModifierLatch.LOCKED
    val bg = if (active) colors.chipSelectedBackground else colors.chipBackground
    val fg = if (active) colors.chipSelectedText else colors.chipText
    val borderColor = if (locked) colors.accentKeyBackground else colors.keyBorder
    val borderWidth = if (locked) 1.5.dp else 1.dp
    val shape = RoundedCornerShape(6.dp)
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val boundsHolder = remember { FeedbackBoundsHolder() }
    val fontSizeSp = (LocalDuoDimensions.current.toolbarFontSp - 1f).coerceAtLeast(11f)

    Row(
        modifier = Modifier
            .defaultMinSize(minWidth = 34.dp)
            .fillMaxHeight()
            .onGloballyPositioned { coords -> boundsHolder.bounds = coords.toFeedbackKeyBounds() }
            .clip(shape)
            .background(bg)
            .border(width = borderWidth, color = borderColor, shape = shape)
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                onClick = { onClick(boundsHolder.bounds) },
                onLongClick = { onLongPress(boundsHolder.bounds) }
            )
            .padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        BasicText(
            text = label,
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

@Composable
private fun RepeatableAccessoryChip(
    button: ExtensionToolbarButton,
    colors: DuoColorTokens,
    callbacks: DuoHostAccessoryBarCallbacks
) {
    val shape = RoundedCornerShape(6.dp)
    val boundsHolder = remember { FeedbackBoundsHolder() }
    val scope = rememberCoroutineScope()
    val currentButton by rememberUpdatedState(button)
    val currentCallbacks by rememberUpdatedState(callbacks)
    val fontSizeSp = (LocalDuoDimensions.current.toolbarFontSp - 1f).coerceAtLeast(11f)

    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = 30.dp)
            .fillMaxHeight()
            .onGloballyPositioned { coords -> boundsHolder.bounds = coords.toFeedbackKeyBounds() }
            .clip(shape)
            .background(colors.chipBackground)
            .border(width = 1.dp, color = colors.keyBorder, shape = shape)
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
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = button.label,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                color = colors.chipText,
                fontSize = fontSizeSp.sp,
                fontWeight = FontWeight.Medium
            )
        )
    }
}

@Composable
private fun StandardAccessoryChip(label: String, colors: DuoColorTokens, onClick: (FeedbackKeyBounds?) -> Unit) {
    val shape = RoundedCornerShape(6.dp)
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val boundsHolder = remember { FeedbackBoundsHolder() }
    val fontSizeSp = (LocalDuoDimensions.current.toolbarFontSp - 1f).coerceAtLeast(11f)

    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = 30.dp)
            .fillMaxHeight()
            .onGloballyPositioned { coords -> boundsHolder.bounds = coords.toFeedbackKeyBounds() }
            .clip(shape)
            .background(colors.chipBackground)
            .border(width = 1.dp, color = colors.keyBorder, shape = shape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                onClick = { onClick(boundsHolder.bounds) }
            )
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = label,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                color = colors.chipText,
                fontSize = fontSizeSp.sp,
                fontWeight = FontWeight.Medium
            )
        )
    }
}

@Composable
private fun CollapseAccessoryChip(colors: DuoColorTokens, onClick: (FeedbackKeyBounds?) -> Unit) {
    val collapseDesc = stringResource(R.string.duo_accessory_collapse)
    val shape = RoundedCornerShape(6.dp)
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val boundsHolder = remember { FeedbackBoundsHolder() }
    val fontSizeSp = (LocalDuoDimensions.current.toolbarFontSp - 1f).coerceAtLeast(11f)

    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = 28.dp)
            .fillMaxHeight()
            .onGloballyPositioned { coords -> boundsHolder.bounds = coords.toFeedbackKeyBounds() }
            .clip(shape)
            .background(colors.chipBackground)
            .border(width = 1.dp, color = colors.keyBorder, shape = shape)
            .semantics {
                role = Role.Button
                contentDescription = collapseDesc
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                onClick = { onClick(boundsHolder.bounds) }
            )
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = "▾",
            maxLines = 1,
            style = TextStyle(
                color = colors.chipText,
                fontSize = fontSizeSp.sp,
                fontWeight = FontWeight.Medium
            )
        )
    }
}
