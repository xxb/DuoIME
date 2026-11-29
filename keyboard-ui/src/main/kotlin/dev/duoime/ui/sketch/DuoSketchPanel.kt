// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.sketch

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.KeyAction
import dev.duoime.core.sketch.SketchColorId
import dev.duoime.core.sketch.SketchExportTarget
import dev.duoime.core.sketch.SketchMode
import dev.duoime.core.sketch.SketchStatusCode
import dev.duoime.core.sketch.SketchTool
import dev.duoime.ui.R
import dev.duoime.ui.theme.DuoColorTokens
import dev.duoime.ui.theme.DuoThemePreset
import dev.duoime.ui.theme.LocalDuoColors
import dev.duoime.ui.theme.LocalDuoDimensions
import dev.duoime.ui.theme.LocalDuoThemePreset
import dev.duoime.ui.theme.disabledTextColor
import kotlinx.coroutines.delay

private const val STATUS_AUTO_HIDE_MS = 2200L

/**
 * Immutable render state for [DuoSketchPanel].
 */
@Immutable
data class DuoSketchPanelState(
    val mode: SketchMode = SketchMode.HANDWRITING,
    val expanded: Boolean = false
)

/**
 * Capability-gated whiteboard import/export callbacks (all `null` in M3-1 so zero dead or
 * no-op buttons appear before M3-3 lands).
 */
@Immutable
data class DuoSketchCallbacks(
    val onRequestExport: ((SketchExportTarget) -> Unit)? = null,
    val onPasteBackground: (() -> Unit)? = null,
    val onPickBackground: (() -> Unit)? = null,
    val canCommitImage: Boolean = false
) {
    val canExport: Boolean get() = onRequestExport != null
    val canPasteBackground: Boolean get() = onPasteBackground != null
    val canPickBackground: Boolean get() = onPickBackground != null

    companion object {
        val NONE: DuoSketchCallbacks = DuoSketchCallbacks()
    }
}

/**
 * Pure-JVM action metadata for [DuoSketchPanel] verified by zero-duplication invariant tests.
 */
object DuoSketchPanelMeta {
    fun visibleActions(mode: SketchMode, callbacks: DuoSketchCallbacks = DuoSketchCallbacks.NONE): List<KeyAction> =
        buildList {
            add(KeyAction.SetSketchMode(SketchMode.HANDWRITING))
            add(KeyAction.SetSketchMode(SketchMode.WHITEBOARD))
            add(KeyAction.ToggleSketchExpand())
            add(KeyAction.ClosePanel)
            if (mode == SketchMode.HANDWRITING) {
                add(KeyAction.Backspace)
                add(KeyAction.Space)
                add(KeyAction.Enter)
            } else {
                if (callbacks.canPasteBackground) add(KeyAction.PasteSketchBackground)
                if (callbacks.canPickBackground) add(KeyAction.PickSketchBackground)
                if (callbacks.canExport) {
                    if (callbacks.canCommitImage) {
                        add(KeyAction.RequestSketchExport(SketchExportTarget.COMMIT_CONTENT))
                    }
                    add(KeyAction.RequestSketchExport(SketchExportTarget.CLIPBOARD_PNG))
                    add(KeyAction.RequestSketchExport(SketchExportTarget.SAVE_GALLERY))
                }
            }
        }
}

/**
 * Pure Compose Foundation (zero Material 3, zero `Dialog`) unified Handwriting & Geometry
 * Whiteboard panel rendered inside `DuoKeyboardSurface`.
 */
@Suppress("LongParameterList")
@Composable
fun DuoSketchPanel(
    state: DuoSketchPanelState,
    boardState: SketchBoardState,
    onAction: (KeyAction) -> Unit,
    modifier: Modifier = Modifier,
    callbacks: DuoSketchCallbacks = DuoSketchCallbacks.NONE,
    onKeyPressDown: (FeedbackKey) -> Unit = {}
) {
    val colors = LocalDuoColors.current
    val dimensions = LocalDuoDimensions.current
    val themePreset = LocalDuoThemePreset.current
    val palette = themePreset.toSketchPalette()

    LaunchedEffect(boardState.statusCode, boardState.statusArg, boardState.statusNonce) {
        if (boardState.statusCode != null) {
            delay(STATUS_AUTO_HIDE_MS)
            boardState.clearStatus()
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.keyboardBackground)
            .padding(
                horizontal = dimensions.gridHorizontalPadding,
                vertical = dimensions.gridVerticalPadding
            ),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        SketchHeaderBar(
            state = state,
            boardState = boardState,
            palette = palette,
            colors = colors,
            onAction = onAction,
            onKeyPressDown = onKeyPressDown
        )

        val canvasCorner = RoundedCornerShape(dimensions.keyCornerRadius)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(canvasCorner)
                .border(width = 1.dp, color = colors.keyBorder, shape = canvasCorner)
        ) {
            SketchCanvas(
                boardState = boardState,
                onKeyPressDown = onKeyPressDown,
                modifier = Modifier.fillMaxSize()
            )

            if (state.mode == SketchMode.HANDWRITING && !boardState.hasContent) {
                SketchSubtleHint(
                    text = stringResource(R.string.duo_sketch_handwriting_hint),
                    colors = colors,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                )
            }

            val statusCode = boardState.statusCode
            if (statusCode != null) {
                SketchStatusBanner(
                    text = resolveSketchStatusText(statusCode, boardState.statusArg),
                    isError = boardState.statusIsError,
                    colors = colors,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 6.dp, start = 10.dp, end = 10.dp)
                )
            }
        }

        if (state.mode == SketchMode.HANDWRITING) {
            HandwritingBottomBar(
                boardState = boardState,
                colors = colors,
                onAction = onAction,
                onKeyPressDown = onKeyPressDown
            )
        } else {
            WhiteboardBottomBar(
                callbacks = callbacks,
                colors = colors,
                onAction = onAction,
                onKeyPressDown = onKeyPressDown
            )
        }
    }
}

@Suppress("LongParameterList")
@Composable
private fun SketchHeaderBar(
    state: DuoSketchPanelState,
    boardState: SketchBoardState,
    palette: DuoSketchPalette,
    colors: DuoColorTokens,
    onAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit
) {
    val hwLabel = stringResource(R.string.duo_sketch_mode_handwriting)
    val wbLabel = stringResource(R.string.duo_sketch_mode_whiteboard)
    val expandDesc = stringResource(
        if (state.expanded) R.string.duo_sketch_collapse_height else R.string.duo_sketch_expand_height
    )

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(34.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SketchModeSegment(
                hwLabel = hwLabel,
                wbLabel = wbLabel,
                activeMode = state.mode,
                colors = colors,
                onSelect = { target ->
                    val action = KeyAction.SetSketchMode(target)
                    val label = if (target == SketchMode.HANDWRITING) hwLabel else wbLabel
                    onKeyPressDown(FeedbackKey(action, label, FeedbackZone.TOOLBAR))
                    onAction(action)
                },
                modifier = Modifier.weight(1f)
            )
            SketchChipButton(
                label = if (state.expanded) "⤡" else "⛶",
                selected = state.expanded,
                enabled = true,
                colors = colors,
                contentDesc = expandDesc,
                onClick = {
                    val action = KeyAction.ToggleSketchExpand()
                    onKeyPressDown(FeedbackKey(action, expandDesc, FeedbackZone.TOOLBAR))
                    onAction(action)
                }
            )
        }

        if (state.mode == SketchMode.WHITEBOARD) {
            WhiteboardToolStrip(
                boardState = boardState,
                palette = palette,
                colors = colors,
                onKeyPressDown = onKeyPressDown
            )
        }
    }
}

@Suppress("LongParameterList")
@Composable
private fun SketchModeSegment(
    hwLabel: String,
    wbLabel: String,
    activeMode: SketchMode,
    colors: DuoColorTokens,
    onSelect: (SketchMode) -> Unit,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(8.dp)
    Row(
        modifier = modifier
            .fillMaxHeight()
            .clip(shape)
            .background(colors.barBackground)
            .border(width = 1.dp, color = colors.keyBorder, shape = shape)
            .padding(2.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        SketchSegmentHalf(
            label = hwLabel,
            selected = activeMode == SketchMode.HANDWRITING,
            colors = colors,
            onClick = { onSelect(SketchMode.HANDWRITING) },
            modifier = Modifier.weight(1f)
        )
        SketchSegmentHalf(
            label = wbLabel,
            selected = activeMode == SketchMode.WHITEBOARD,
            colors = colors,
            onClick = { onSelect(SketchMode.WHITEBOARD) },
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun SketchSegmentHalf(
    label: String,
    selected: Boolean,
    colors: DuoColorTokens,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val bg = if (selected) colors.chipSelectedBackground else colors.chipBackground
    val fg = if (selected) colors.chipSelectedText else colors.chipText
    Box(
        modifier = modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(6.dp))
            .background(bg)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                onClick = onClick
            )
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = label,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                color = fg,
                fontSize = LocalDuoDimensions.current.toolbarFontSp.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
            )
        )
    }
}

@Composable
private fun WhiteboardToolStrip(
    boardState: SketchBoardState,
    palette: DuoSketchPalette,
    colors: DuoColorTokens,
    onKeyPressDown: (FeedbackKey) -> Unit
) {
    val penLabel = stringResource(R.string.duo_sketch_tool_pen)
    val arrowLabel = stringResource(R.string.duo_sketch_tool_arrow)
    val eraserLabel = stringResource(R.string.duo_sketch_tool_eraser)
    val lassoLabel = stringResource(R.string.duo_sketch_tool_lasso)
    val undoDesc = stringResource(R.string.duo_sketch_undo)
    val clearDesc = stringResource(R.string.duo_sketch_clear)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(34.dp)
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val toolItems = listOf(
            SketchTool.PEN to "✎ $penLabel",
            SketchTool.ARROW to "↗ $arrowLabel",
            SketchTool.ERASER to eraserLabel,
            SketchTool.LASSO to lassoLabel
        )
        for ((tool, label) in toolItems) {
            SketchChipButton(
                label = label,
                selected = boardState.activeTool == tool,
                enabled = true,
                colors = colors,
                onClick = {
                    onKeyPressDown(FeedbackKey(KeyAction.Custom("sketch_tool"), label, FeedbackZone.TOOLBAR))
                    boardState.activeTool = tool
                }
            )
        }

        for (colorId in SketchColorId.entries) {
            SketchColorDot(
                colorId = colorId,
                selected = boardState.activeColor == colorId,
                palette = palette,
                colors = colors,
                onClick = {
                    onKeyPressDown(FeedbackKey(KeyAction.Custom("sketch_color"), colorId.name, FeedbackZone.TOOLBAR))
                    boardState.activeColor = colorId
                }
            )
        }

        val canUndo = boardState.canUndo || boardState.strokes.isNotEmpty()
        SketchChipButton(
            label = "↺",
            selected = false,
            enabled = canUndo,
            colors = colors,
            contentDesc = undoDesc,
            onClick = {
                onKeyPressDown(FeedbackKey(KeyAction.Custom("sketch_undo"), undoDesc, FeedbackZone.ACTION))
                boardState.undo()
            }
        )
        SketchChipButton(
            label = "🗑",
            selected = false,
            enabled = boardState.hasContent,
            colors = colors,
            contentDesc = clearDesc,
            onClick = {
                onKeyPressDown(FeedbackKey(KeyAction.Custom("sketch_clear"), clearDesc, FeedbackZone.ACTION))
                boardState.clearBoard()
            }
        )
    }
}

@Composable
private fun SketchColorDot(
    colorId: SketchColorId,
    selected: Boolean,
    palette: DuoSketchPalette,
    colors: DuoColorTokens,
    onClick: () -> Unit
) {
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val colorDesc = stringResource(
        when (colorId) {
            SketchColorId.INK_PRIMARY -> R.string.duo_sketch_color_primary
            SketchColorId.ACCENT_CYAN -> R.string.duo_sketch_color_cyan
            SketchColorId.ACCENT_RED -> R.string.duo_sketch_color_red
            SketchColorId.ACCENT_AMBER -> R.string.duo_sketch_color_amber
        }
    )
    val ringColor = if (selected) colors.chipSelectedBackground else colors.keyBorder
    val borderWidth = if (selected) 2.dp else 1.dp

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(28.dp)
            .clip(CircleShape)
            .border(width = borderWidth, color = ringColor, shape = CircleShape)
            .semantics {
                role = Role.Button
                contentDescription = colorDesc
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                onClick = onClick
            )
            .padding(4.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(CircleShape)
                .background(palette.colorFor(colorId))
        )
    }
}

@Composable
private fun HandwritingBottomBar(
    boardState: SketchBoardState,
    colors: DuoColorTokens,
    onAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit
) {
    val dimensions = LocalDuoDimensions.current
    val backLabel = stringResource(R.string.duo_sketch_back)
    val undoDesc = stringResource(R.string.duo_sketch_undo)
    val clearDesc = stringResource(R.string.duo_sketch_clear)
    val backspaceDesc = stringResource(R.string.duo_candidate_backspace)
    val spaceLabel = stringResource(R.string.duo_symbol_space)
    val enterLabel = stringResource(R.string.duo_key_newline)
    val canUndo = boardState.canUndo || boardState.strokes.isNotEmpty()

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp),
        horizontalArrangement = Arrangement.spacedBy(dimensions.keyHorizontalGap),
        verticalAlignment = Alignment.CenterVertically
    ) {
        SketchBottomActionKey(
            label = backLabel,
            enabled = true,
            highlighted = false,
            colors = colors,
            modifier = Modifier.weight(1.1f),
            onClick = {
                onKeyPressDown(FeedbackKey(KeyAction.ClosePanel, backLabel, FeedbackZone.ACTION))
                onAction(KeyAction.ClosePanel)
            }
        )
        SketchBottomActionKey(
            label = "↺",
            enabled = canUndo,
            highlighted = false,
            colors = colors,
            contentDesc = undoDesc,
            modifier = Modifier.weight(0.85f),
            onClick = {
                onKeyPressDown(FeedbackKey(KeyAction.Custom("sketch_undo"), undoDesc, FeedbackZone.ACTION))
                boardState.undo()
            }
        )
        SketchBottomActionKey(
            label = "🗑",
            enabled = boardState.hasContent,
            highlighted = false,
            colors = colors,
            contentDesc = clearDesc,
            modifier = Modifier.weight(0.85f),
            onClick = {
                onKeyPressDown(FeedbackKey(KeyAction.Custom("sketch_clear"), clearDesc, FeedbackZone.ACTION))
                boardState.clearBoard()
            }
        )
        SketchBottomActionKey(
            label = "⌫",
            enabled = true,
            highlighted = false,
            colors = colors,
            contentDesc = backspaceDesc,
            modifier = Modifier.weight(0.95f),
            onClick = {
                onKeyPressDown(FeedbackKey(KeyAction.Backspace, "⌫", FeedbackZone.BACKSPACE))
                if (boardState.strokes.isNotEmpty()) {
                    boardState.undo()
                } else {
                    onAction(KeyAction.Backspace)
                }
            }
        )
        SketchBottomActionKey(
            label = spaceLabel,
            enabled = true,
            highlighted = false,
            colors = colors,
            modifier = Modifier.weight(1.3f),
            onClick = {
                onKeyPressDown(FeedbackKey(KeyAction.Space, spaceLabel, FeedbackZone.SPACE))
                onAction(KeyAction.Space)
            }
        )
        SketchBottomActionKey(
            label = "⏎",
            enabled = true,
            highlighted = true,
            colors = colors,
            contentDesc = enterLabel,
            modifier = Modifier.weight(1.0f),
            onClick = {
                onKeyPressDown(FeedbackKey(KeyAction.Enter, "⏎", FeedbackZone.ENTER))
                onAction(KeyAction.Enter)
            }
        )
    }
}

@Composable
private fun WhiteboardBottomBar(
    callbacks: DuoSketchCallbacks,
    colors: DuoColorTokens,
    onAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit
) {
    val dimensions = LocalDuoDimensions.current
    val backLabel = stringResource(R.string.duo_sketch_back)
    val pasteLabel = stringResource(R.string.duo_sketch_paste_bg)
    val pickLabel = stringResource(R.string.duo_sketch_pick_bg)
    val copyLabel = stringResource(R.string.duo_sketch_export_copy)
    val saveLabel = stringResource(R.string.duo_sketch_export_save)
    val sendLabel = stringResource(R.string.duo_sketch_export_send)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp),
        horizontalArrangement = Arrangement.spacedBy(dimensions.keyHorizontalGap),
        verticalAlignment = Alignment.CenterVertically
    ) {
        SketchBottomActionKey(
            label = backLabel,
            enabled = true,
            highlighted = false,
            colors = colors,
            modifier = Modifier.weight(1f),
            onClick = {
                onKeyPressDown(FeedbackKey(KeyAction.ClosePanel, backLabel, FeedbackZone.ACTION))
                onAction(KeyAction.ClosePanel)
            }
        )
        callbacks.onPasteBackground?.let { onPaste ->
            SketchBottomActionKey(
                label = pasteLabel,
                enabled = true,
                highlighted = false,
                colors = colors,
                modifier = Modifier.weight(1f),
                onClick = {
                    onKeyPressDown(FeedbackKey(KeyAction.PasteSketchBackground, pasteLabel, FeedbackZone.ACTION))
                    onPaste()
                }
            )
        }
        callbacks.onPickBackground?.let { onPick ->
            SketchBottomActionKey(
                label = pickLabel,
                enabled = true,
                highlighted = false,
                colors = colors,
                modifier = Modifier.weight(1f),
                onClick = {
                    onKeyPressDown(FeedbackKey(KeyAction.PickSketchBackground, pickLabel, FeedbackZone.ACTION))
                    onPick()
                }
            )
        }
        callbacks.onRequestExport?.let { onExport ->
            SketchBottomActionKey(
                label = copyLabel,
                enabled = true,
                highlighted = false,
                colors = colors,
                modifier = Modifier.weight(1f),
                onClick = {
                    val action = KeyAction.RequestSketchExport(SketchExportTarget.CLIPBOARD_PNG)
                    onKeyPressDown(FeedbackKey(action, copyLabel, FeedbackZone.ACTION))
                    onExport(SketchExportTarget.CLIPBOARD_PNG)
                }
            )
            SketchBottomActionKey(
                label = saveLabel,
                enabled = true,
                highlighted = false,
                colors = colors,
                modifier = Modifier.weight(1f),
                onClick = {
                    val action = KeyAction.RequestSketchExport(SketchExportTarget.SAVE_GALLERY)
                    onKeyPressDown(FeedbackKey(action, saveLabel, FeedbackZone.ACTION))
                    onExport(SketchExportTarget.SAVE_GALLERY)
                }
            )
            if (callbacks.canCommitImage) {
                SketchBottomActionKey(
                    label = sendLabel,
                    enabled = true,
                    highlighted = true,
                    colors = colors,
                    modifier = Modifier.weight(1.1f),
                    onClick = {
                        val action = KeyAction.RequestSketchExport(SketchExportTarget.COMMIT_CONTENT)
                        onKeyPressDown(FeedbackKey(action, sendLabel, FeedbackZone.ENTER))
                        onExport(SketchExportTarget.COMMIT_CONTENT)
                    }
                )
            }
        }
    }
}

@Suppress("LongParameterList")
@Composable
private fun SketchChipButton(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    colors: DuoColorTokens,
    onClick: () -> Unit,
    contentDesc: String? = null
) {
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val shape = RoundedCornerShape(6.dp)
    val bg = if (selected && enabled) colors.chipSelectedBackground else colors.chipBackground
    val fg = when {
        !enabled -> colors.disabledTextColor()
        selected -> colors.chipSelectedText
        else -> colors.chipText
    }
    val base = Modifier
        .defaultMinSize(minWidth = 34.dp)
        .fillMaxHeight()
        .clip(shape)
        .background(bg)
        .border(width = 1.dp, color = colors.keyBorder, shape = shape)
    val semanticMod = if (contentDesc != null) {
        base.semantics {
            role = Role.Button
            contentDescription = contentDesc
        }
    } else {
        base
    }
    Box(
        modifier = semanticMod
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
                fontWeight = if (selected && enabled) FontWeight.SemiBold else FontWeight.Medium
            )
        )
    }
}

@Suppress("LongParameterList")
@Composable
private fun SketchBottomActionKey(
    label: String,
    enabled: Boolean,
    highlighted: Boolean,
    colors: DuoColorTokens,
    modifier: Modifier = Modifier,
    contentDesc: String? = null,
    onClick: () -> Unit
) {
    val dimensions = LocalDuoDimensions.current
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val corner = RoundedCornerShape(dimensions.keyCornerRadius)
    val bg = if (highlighted && enabled) colors.accentKeyBackground else colors.actionKeyBackground
    val fg = when {
        !enabled -> colors.disabledTextColor()
        highlighted -> colors.accentKeyText
        else -> colors.keyText
    }
    val base = modifier
        .fillMaxHeight()
        .clip(corner)
        .background(bg)
        .border(width = 1.dp, color = colors.keyBorder, shape = corner)
    val semanticMod = if (contentDesc != null) {
        base.semantics {
            role = Role.Button
            contentDescription = contentDesc
        }
    } else {
        base
    }
    Box(
        modifier = semanticMod.clickable(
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
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                color = fg,
                fontSize = dimensions.barButtonFontSp.sp,
                fontWeight = if (highlighted && enabled) FontWeight.SemiBold else FontWeight.Medium
            )
        )
    }
}

@Composable
private fun SketchSubtleHint(text: String, colors: DuoColorTokens, modifier: Modifier = Modifier) {
    BasicText(
        text = text,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        style = TextStyle(
            color = colors.disabledTextColor(),
            fontSize = (LocalDuoDimensions.current.toolbarFontSp - 1f).coerceAtLeast(11f).sp,
            fontWeight = FontWeight.Normal
        ),
        modifier = modifier
    )
}

@Composable
private fun SketchStatusBanner(text: String, isError: Boolean, colors: DuoColorTokens, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(6.dp)
    val bg = if (isError) colors.warningBackground else colors.barBackground
    val fg = if (isError) colors.warningText else colors.chipText
    Box(
        modifier = modifier
            .clip(shape)
            .background(bg)
            .border(width = 1.dp, color = colors.keyBorder, shape = shape)
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        BasicText(
            text = text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                color = fg,
                fontSize = (LocalDuoDimensions.current.toolbarFontSp - 1f).coerceAtLeast(11f).sp,
                fontWeight = FontWeight.Medium
            )
        )
    }
}

@Composable
private fun resolveSketchStatusText(code: SketchStatusCode, arg: Int): String = when (code) {
    SketchStatusCode.SNAPPED_LINE -> stringResource(R.string.duo_sketch_status_snapped_line)
    SketchStatusCode.SNAPPED_CIRCLE -> stringResource(R.string.duo_sketch_status_snapped_circle)
    SketchStatusCode.SNAPPED_RECTANGLE -> stringResource(R.string.duo_sketch_status_snapped_rect)
    SketchStatusCode.SNAPPED_TRIANGLE -> stringResource(R.string.duo_sketch_status_snapped_triangle)
    SketchStatusCode.SNAPPED_TRAPEZOID -> stringResource(R.string.duo_sketch_status_snapped_trapezoid)
    SketchStatusCode.ERASED_STROKES -> stringResource(R.string.duo_sketch_status_erased_strokes, arg)
    SketchStatusCode.BOARD_CLEARED -> stringResource(R.string.duo_sketch_status_board_cleared)
}
