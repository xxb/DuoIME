// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.panel

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.duoime.core.model.ClipboardEntry
import dev.duoime.core.model.ClipboardPauseReason
import dev.duoime.core.model.ClipboardState
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.KeyAction
import dev.duoime.ui.R
import dev.duoime.ui.theme.DuoColorTokens
import dev.duoime.ui.theme.DuoThemePreset
import dev.duoime.ui.theme.LocalDuoColors
import dev.duoime.ui.theme.LocalDuoDimensions
import dev.duoime.ui.theme.LocalDuoThemePreset
import dev.duoime.ui.theme.disabledTextColor

/**
 * Immutable render state for [DuoClipboardPanel].
 */
@Immutable
internal data class DuoClipboardPanelState(
    val clipboard: ClipboardState,
    val panelLocked: Boolean
)

/**
 * Pure-JVM action metadata & preview helpers for [DuoClipboardPanel] verified by
 * zero-duplication invariant and unit tests.
 */
internal object DuoClipboardPanelMeta {
    fun bottomBarActions(): List<KeyAction> = listOf(
        KeyAction.ClosePanel,
        KeyAction.TogglePanelLock,
        KeyAction.ClearClipboard(includePinned = false)
    )

    fun clearActionFor(clipboard: ClipboardState): KeyAction.ClearClipboard =
        KeyAction.ClearClipboard(includePinned = clipboard.unpinnedCount == 0 && clipboard.pinnedCount > 0)

    fun formatPreview(rawText: String): String = rawText.replace('\r', ' ').replace('\n', ' ').trim()
}

/**
 * Pure Compose Foundation (zero Material 3) in-place Clipboard panel mounted inside the keypad
 * area without shifting keyboard height:
 * - Concise pause banner when recording is disabled, in a password field, or in incognito mode.
 * - Scrollable list of compact 2-line preview cards (tap commits and closes unless locked;
 *   long-press commits and keeps open; inline Pin `📌` and Delete `✕` buttons; zero E-Ink ripple).
 * - Fixed `46.dp` bottom bar: `[返回]` `[🔒]` `[清空记录/清空全部]`.
 */
@Composable
internal fun DuoClipboardPanel(
    state: DuoClipboardPanelState,
    onAction: (KeyAction) -> Unit,
    modifier: Modifier = Modifier,
    onKeyPressDown: (FeedbackKey) -> Unit = {}
) {
    val colors = LocalDuoColors.current
    val dimensions = LocalDuoDimensions.current
    val clipboard = state.clipboard
    val pinDesc = stringResource(R.string.duo_clipboard_pin)
    val unpinDesc = stringResource(R.string.duo_clipboard_unpin)
    val deleteDesc = stringResource(R.string.duo_clipboard_delete)

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.keyboardBackground)
            .padding(
                horizontal = dimensions.gridHorizontalPadding,
                vertical = dimensions.gridVerticalPadding
            ),
        verticalArrangement = Arrangement.spacedBy(dimensions.keyVerticalGap)
    ) {
        if (clipboard.isPaused) {
            ClipboardPauseBanner(
                reason = clipboard.pauseReason,
                colors = colors
            )
        }

        if (clipboard.entries.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                BasicText(
                    text = stringResource(R.string.duo_clipboard_empty),
                    maxLines = 2,
                    style = TextStyle(
                        color = colors.keySecondaryText,
                        fontSize = dimensions.barButtonFontSp.sp,
                        fontWeight = FontWeight.Medium
                    )
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(vertical = 2.dp),
                verticalArrangement = Arrangement.spacedBy(dimensions.keyVerticalGap)
            ) {
                items(
                    items = clipboard.entries,
                    key = { it.id }
                ) { entry ->
                    ClipboardEntryCard(
                        entry = entry,
                        pinDescription = if (entry.pinned) unpinDesc else pinDesc,
                        deleteDescription = deleteDesc,
                        colors = colors,
                        onAction = onAction,
                        onKeyPressDown = onKeyPressDown
                    )
                }
            }
        }

        ClipboardBottomActionBar(
            clipboard = clipboard,
            panelLocked = state.panelLocked,
            onAction = onAction,
            onKeyPressDown = onKeyPressDown
        )
    }
}

@Composable
private fun ClipboardPauseBanner(reason: ClipboardPauseReason, colors: DuoColorTokens) {
    val message = when (reason) {
        ClipboardPauseReason.DISABLED -> stringResource(R.string.duo_clipboard_paused_disabled)
        ClipboardPauseReason.PASSWORD_FIELD -> stringResource(R.string.duo_clipboard_paused_password)
        ClipboardPauseReason.INCOGNITO -> stringResource(R.string.duo_clipboard_paused_incognito)
        ClipboardPauseReason.NONE -> return
    }
    val shape = RoundedCornerShape(6.dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.warningBackground)
            .border(width = 1.dp, color = colors.keyBorder, shape = shape)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        BasicText(
            text = message,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                color = colors.warningText,
                fontSize = (LocalDuoDimensions.current.toolbarFontSp - 1f).coerceAtLeast(12f).sp,
                fontWeight = FontWeight.Medium
            )
        )
    }
}

@Suppress("LongParameterList")
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ClipboardEntryCard(
    entry: ClipboardEntry,
    pinDescription: String,
    deleteDescription: String,
    colors: DuoColorTokens,
    onAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit
) {
    val dimensions = LocalDuoDimensions.current
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val corner = RoundedCornerShape(dimensions.keyCornerRadius)
    val borderColor = if (entry.pinned) colors.chipSelectedBackground else colors.keyBorder
    val preview = DuoClipboardPanelMeta.formatPreview(entry.text)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 46.dp)
            .clip(corner)
            .background(colors.keyBackground)
            .border(width = 1.dp, color = borderColor, shape = corner)
            .padding(start = 10.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .defaultMinSize(minHeight = 38.dp)
                .combinedClickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = indication,
                    onClick = {
                        val action = KeyAction.CommitClipboardEntry(entry.id, entry.text, keepOpen = false)
                        onKeyPressDown(FeedbackKey(action, preview.take(8), FeedbackZone.CANDIDATE))
                        onAction(action)
                    },
                    onLongClick = {
                        val action = KeyAction.CommitClipboardEntry(entry.id, entry.text, keepOpen = true)
                        onKeyPressDown(FeedbackKey(action, preview.take(8), FeedbackZone.CANDIDATE))
                        onAction(action)
                    }
                ),
            contentAlignment = Alignment.CenterStart
        ) {
            BasicText(
                text = preview,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(
                    color = colors.keyText,
                    fontSize = dimensions.barButtonFontSp.sp,
                    fontWeight = FontWeight.Normal
                )
            )
        }

        ClipboardRowIconButton(
            label = "📌",
            description = pinDescription,
            selected = entry.pinned,
            colors = colors,
            onClick = {
                val action = KeyAction.ToggleClipboardPin(entry.id)
                onKeyPressDown(FeedbackKey(action, "📌", FeedbackZone.ACTION))
                onAction(action)
            }
        )

        ClipboardRowIconButton(
            label = "✕",
            description = deleteDescription,
            selected = false,
            colors = colors,
            onClick = {
                val action = KeyAction.DeleteClipboardEntry(entry.id)
                onKeyPressDown(FeedbackKey(action, "✕", FeedbackZone.ACTION))
                onAction(action)
            }
        )
    }
}

@Composable
private fun ClipboardRowIconButton(
    label: String,
    description: String,
    selected: Boolean,
    colors: DuoColorTokens,
    onClick: () -> Unit
) {
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val shape = RoundedCornerShape(6.dp)
    val bg = if (selected) colors.chipSelectedBackground else colors.chipBackground
    val fg = if (selected) colors.chipSelectedText else colors.chipText
    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = 36.dp, minHeight = 36.dp)
            .clip(shape)
            .background(bg)
            .border(width = 1.dp, color = colors.keyBorder, shape = shape)
            .semantics { contentDescription = description }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                onClick = onClick
            )
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = label,
            maxLines = 1,
            style = TextStyle(
                color = fg,
                fontSize = LocalDuoDimensions.current.toolbarFontSp.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
            )
        )
    }
}

@Composable
private fun ClipboardBottomActionBar(
    clipboard: ClipboardState,
    panelLocked: Boolean,
    onAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit
) {
    val colors = LocalDuoColors.current
    val dimensions = LocalDuoDimensions.current
    val backLabel = stringResource(R.string.duo_clipboard_back)
    val lockDesc = stringResource(R.string.duo_clipboard_lock)
    val clearAction = DuoClipboardPanelMeta.clearActionFor(clipboard)
    val clearLabel = if (clearAction.includePinned) {
        stringResource(R.string.duo_clipboard_clear_all)
    } else {
        stringResource(R.string.duo_clipboard_clear_recent)
    }
    val hasEntries = clipboard.entries.isNotEmpty()

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(46.dp),
        horizontalArrangement = Arrangement.spacedBy(dimensions.keyHorizontalGap),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ClipboardBarButton(
            label = backLabel,
            highlighted = false,
            enabled = true,
            colors = colors,
            modifier = Modifier.weight(1.2f),
            onClick = {
                onKeyPressDown(FeedbackKey(KeyAction.ClosePanel, backLabel, FeedbackZone.ACTION))
                onAction(KeyAction.ClosePanel)
            }
        )
        ClipboardBarButton(
            label = "🔒",
            highlighted = panelLocked,
            enabled = true,
            colors = colors,
            contentDesc = lockDesc,
            modifier = Modifier.weight(0.9f),
            onClick = {
                onKeyPressDown(FeedbackKey(KeyAction.TogglePanelLock, "🔒", FeedbackZone.ACTION))
                onAction(KeyAction.TogglePanelLock)
            }
        )
        ClipboardBarButton(
            label = clearLabel,
            highlighted = false,
            enabled = hasEntries,
            colors = colors,
            modifier = Modifier.weight(1.6f),
            onClick = {
                onKeyPressDown(FeedbackKey(clearAction, clearLabel, FeedbackZone.ACTION))
                onAction(clearAction)
            }
        )
    }
}

@Suppress("LongParameterList")
@Composable
private fun ClipboardBarButton(
    label: String,
    highlighted: Boolean,
    enabled: Boolean,
    colors: DuoColorTokens,
    modifier: Modifier = Modifier,
    contentDesc: String? = null,
    onClick: () -> Unit
) {
    val dimensions = LocalDuoDimensions.current
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val corner = RoundedCornerShape(dimensions.keyCornerRadius)
    val bg = if (highlighted && enabled) colors.chipSelectedBackground else colors.actionKeyBackground
    val fg = when {
        !enabled -> colors.disabledTextColor()
        highlighted -> colors.chipSelectedText
        else -> colors.keyText
    }
    val baseModifier = modifier
        .fillMaxHeight()
        .clip(corner)
        .background(bg)
        .border(width = 1.dp, color = colors.keyBorder, shape = corner)
    val finalModifier = if (contentDesc != null) {
        baseModifier.semantics { contentDescription = contentDesc }
    } else {
        baseModifier
    }
    Box(
        modifier = finalModifier.clickable(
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
                fontSize = dimensions.barButtonFontSp.sp,
                fontWeight = if (highlighted && enabled) FontWeight.SemiBold else FontWeight.Medium
            )
        )
    }
}
