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
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.duoime.core.handwriting.HandwritingStatus
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.KeyAction
import dev.duoime.core.sketch.SketchColorId
import dev.duoime.core.sketch.SketchExportTarget
import dev.duoime.core.sketch.SketchMode
import dev.duoime.core.sketch.SketchShapeKind
import dev.duoime.core.sketch.SketchStatusCode
import dev.duoime.core.sketch.SketchTool
import dev.duoime.ui.i18n.DuoStringKey
import dev.duoime.ui.i18n.duoString
import dev.duoime.ui.theme.DuoColorTokens
import dev.duoime.ui.theme.DuoThemePreset
import dev.duoime.ui.theme.LocalDuoColors
import dev.duoime.ui.theme.LocalDuoDimensions
import dev.duoime.ui.theme.LocalDuoThemePreset
import dev.duoime.ui.theme.disabledTextColor
import dev.duoime.ui.theme.surfaceBackground
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val STATUS_AUTO_HIDE_MS = 2200L
private const val COMPACT_PANEL_THRESHOLD_DP = 210f
private const val MAX_CHROME_HEIGHT_RATIO = 0.65f
private const val MAX_STRIP_CHROME_HEIGHT_RATIO = 0.45f

/**
 * Chrome density / host layout preset for [DuoSketchPanel].
 */
public enum class SketchChrome {
    /** Embedded inside the keyboard body: mode switch + expand header, tools, canvas, bottom bar. */
    KEYBOARD,

    /**
     * Compact auxiliary strip (~64–100dp total height): single scrollable top strip (tools +
     * host/export actions) with no mode-switch header or bottom bar so the canvas keeps `>= 55%`
     * of the strip height.
     */
    STRIP,

    /**
     * Standalone fullscreen sketch/whiteboard surface: hides keyboard mode-switch/expand header
     * and Back key, keeping tool strip, full-bleed canvas, and optional bottom action bar.
     */
    FULLSCREEN
}

/**
 * Host-supplied action button rendered inside [DuoSketchPanel] chrome (bottom bar in
 * [SketchChrome.KEYBOARD] / [SketchChrome.FULLSCREEN], or compact action strip in
 * [SketchChrome.STRIP]).
 */
@Immutable
public data class SketchHostAction(
    public val id: String,
    public val label: String,
    public val enabled: Boolean = true,
    public val highlighted: Boolean = false,
    public val contentDescription: String? = null,
    public val onClick: () -> Unit
)

/**
 * Pure-JVM adaptive vertical chrome metrics for [DuoSketchPanel], guaranteeing strictly positive
 * drawable canvas height (`>= 35%` in [SketchChrome.KEYBOARD] / [SketchChrome.FULLSCREEN],
 * `>= 55%` in [SketchChrome.STRIP]) even inside compact auxiliary strips.
 */
@Immutable
internal data class SketchPanelLayoutMetrics(
    val headerRowHeightDp: Float,
    val toolRowHeightDp: Float,
    val bottomBarHeightDp: Float,
    val rowSpacingDp: Float,
    val verticalPaddingDp: Float
) {
    fun totalChromeHeightDp(isWhiteboard: Boolean, chrome: SketchChrome = SketchChrome.KEYBOARD): Float =
        when (chrome) {
            SketchChrome.STRIP -> verticalPaddingDp * 2f + toolRowHeightDp + rowSpacingDp
            SketchChrome.FULLSCREEN -> {
                val rows = (if (isWhiteboard && toolRowHeightDp > 0f) 1 else 0) +
                    (if (bottomBarHeightDp > 0f) 1 else 0)
                verticalPaddingDp * 2f +
                    (if (isWhiteboard) toolRowHeightDp else 0f) +
                    bottomBarHeightDp +
                    rowSpacingDp * rows
            }
            SketchChrome.KEYBOARD ->
                verticalPaddingDp * 2f +
                    headerRowHeightDp +
                    (if (isWhiteboard) rowSpacingDp + toolRowHeightDp else 0f) +
                    rowSpacingDp * 2f +
                    bottomBarHeightDp
        }
}

internal fun resolveSketchPanelLayoutMetrics(
    availableHeightDp: Float,
    isWhiteboard: Boolean,
    defaultVerticalPaddingDp: Float = 6f,
    chrome: SketchChrome = SketchChrome.KEYBOARD,
    hasBottomBar: Boolean = true
): SketchPanelLayoutMetrics = when (chrome) {
    SketchChrome.STRIP -> resolveStripLayoutMetrics(availableHeightDp)
    SketchChrome.FULLSCREEN -> resolveFullscreenLayoutMetrics(
        availableHeightDp = availableHeightDp,
        isWhiteboard = isWhiteboard,
        defaultVerticalPaddingDp = defaultVerticalPaddingDp,
        hasBottomBar = hasBottomBar
    )
    SketchChrome.KEYBOARD -> resolveKeyboardLayoutMetrics(
        availableHeightDp = availableHeightDp,
        isWhiteboard = isWhiteboard,
        defaultVerticalPaddingDp = defaultVerticalPaddingDp
    )
}

private fun resolveStripLayoutMetrics(availableHeightDp: Float): SketchPanelLayoutMetrics {
    val baseTool = when {
        !availableHeightDp.isFinite() || availableHeightDp <= 0f || availableHeightDp >= 96f -> 26f
        availableHeightDp >= 76f -> 24f
        else -> 22f
    }
    val base = SketchPanelLayoutMetrics(
        headerRowHeightDp = 0f,
        toolRowHeightDp = baseTool,
        bottomBarHeightDp = 0f,
        rowSpacingDp = 2f,
        verticalPaddingDp = 2f
    )
    if (!availableHeightDp.isFinite() || availableHeightDp <= 0f) return base
    return scaleMetricsToMaxChrome(
        metrics = base,
        availableHeightDp = availableHeightDp,
        maxRatio = MAX_STRIP_CHROME_HEIGHT_RATIO,
        isWhiteboard = true,
        chrome = SketchChrome.STRIP
    )
}

private fun resolveFullscreenLayoutMetrics(
    availableHeightDp: Float,
    isWhiteboard: Boolean,
    defaultVerticalPaddingDp: Float,
    hasBottomBar: Boolean
): SketchPanelLayoutMetrics {
    val isNormal = !availableHeightDp.isFinite() || availableHeightDp <= 0f || availableHeightDp >= COMPACT_PANEL_THRESHOLD_DP
    val base = if (isNormal) {
        SketchPanelLayoutMetrics(
            headerRowHeightDp = 0f,
            toolRowHeightDp = if (isWhiteboard) 34f else 0f,
            bottomBarHeightDp = if (hasBottomBar) 44f else 0f,
            rowSpacingDp = 4f,
            verticalPaddingDp = defaultVerticalPaddingDp
        )
    } else {
        SketchPanelLayoutMetrics(
            headerRowHeightDp = 0f,
            toolRowHeightDp = if (isWhiteboard) 26f else 0f,
            bottomBarHeightDp = if (hasBottomBar) 30f else 0f,
            rowSpacingDp = 2f,
            verticalPaddingDp = 2f
        )
    }
    if (isNormal) return base
    return scaleMetricsToMaxChrome(
        metrics = base,
        availableHeightDp = availableHeightDp,
        maxRatio = MAX_CHROME_HEIGHT_RATIO,
        isWhiteboard = isWhiteboard,
        chrome = SketchChrome.FULLSCREEN
    )
}

private fun resolveKeyboardLayoutMetrics(
    availableHeightDp: Float,
    isWhiteboard: Boolean,
    defaultVerticalPaddingDp: Float
): SketchPanelLayoutMetrics {
    if (!availableHeightDp.isFinite() || availableHeightDp <= 0f || availableHeightDp >= COMPACT_PANEL_THRESHOLD_DP) {
        return SketchPanelLayoutMetrics(
            headerRowHeightDp = 34f,
            toolRowHeightDp = 34f,
            bottomBarHeightDp = 44f,
            rowSpacingDp = 4f,
            verticalPaddingDp = defaultVerticalPaddingDp
        )
    }
    val compact = SketchPanelLayoutMetrics(
        headerRowHeightDp = 26f,
        toolRowHeightDp = 26f,
        bottomBarHeightDp = 30f,
        rowSpacingDp = 2f,
        verticalPaddingDp = 2f
    )
    return scaleMetricsToMaxChrome(
        metrics = compact,
        availableHeightDp = availableHeightDp,
        maxRatio = MAX_CHROME_HEIGHT_RATIO,
        isWhiteboard = isWhiteboard,
        chrome = SketchChrome.KEYBOARD
    )
}

private fun scaleMetricsToMaxChrome(
    metrics: SketchPanelLayoutMetrics,
    availableHeightDp: Float,
    maxRatio: Float,
    isWhiteboard: Boolean,
    chrome: SketchChrome
): SketchPanelLayoutMetrics {
    val maxChromeDp = availableHeightDp * maxRatio
    val currentChromeDp = metrics.totalChromeHeightDp(isWhiteboard, chrome)
    if (currentChromeDp <= maxChromeDp || currentChromeDp <= 0f) {
        return metrics
    }
    val scale = (maxChromeDp / currentChromeDp).coerceIn(0.1f, 1f)
    return SketchPanelLayoutMetrics(
        headerRowHeightDp = metrics.headerRowHeightDp * scale,
        toolRowHeightDp = metrics.toolRowHeightDp * scale,
        bottomBarHeightDp = metrics.bottomBarHeightDp * scale,
        rowSpacingDp = metrics.rowSpacingDp * scale,
        verticalPaddingDp = metrics.verticalPaddingDp * scale
    )
}

/**
 * Immutable render state for [DuoSketchPanel].
 */
@Immutable
public data class DuoSketchPanelState(
    public val mode: SketchMode = SketchMode.HANDWRITING,
    public val expanded: Boolean = false,
    public val handwritingStatus: HandwritingStatus = HandwritingStatus.READY
)

/**
 * Capability-gated sketch callbacks (host settings CTA, whiteboard import/export hooks,
 * host-supplied action buttons, geometric snap feedback, and in-process PNG byte-array export).
 */
@Immutable
public data class DuoSketchCallbacks(
    public val onRequestExport: ((SketchExportTarget) -> Unit)? = null,
    public val onPasteBackground: (() -> Unit)? = null,
    public val onPickBackground: (() -> Unit)? = null,
    public val canCommitImage: Boolean = false,
    public val allowSendFallback: Boolean = false,
    public val onOpenHandwritingSettings: (() -> Unit)? = null,
    public val hostActions: List<SketchHostAction> = emptyList(),
    public val onShapeSnapped: ((SketchShapeKind) -> Unit)? = null,
    public val onExportPngBytes: ((ByteArray) -> Unit)? = null
) {
    public val canExportPngBytes: Boolean get() = onExportPngBytes != null && isPlatformWhiteboardPngExportSupported
    public val canExport: Boolean get() = onRequestExport != null || canExportPngBytes
    public val canPasteBackground: Boolean get() = onPasteBackground != null
    public val canPickBackground: Boolean get() = onPickBackground != null

    public companion object {
        public val NONE: DuoSketchCallbacks = DuoSketchCallbacks()
    }
}

/**
 * Pure-JVM action metadata for [DuoSketchPanel] verified by zero-duplication invariant tests.
 */
internal object DuoSketchPanelMeta {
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
                if (callbacks.onRequestExport != null) {
                    if (callbacks.canCommitImage || callbacks.allowSendFallback) {
                        add(KeyAction.RequestSketchExport(SketchExportTarget.COMMIT_CONTENT))
                    }
                    add(KeyAction.RequestSketchExport(SketchExportTarget.CLIPBOARD_PNG))
                    add(KeyAction.RequestSketchExport(SketchExportTarget.SAVE_GALLERY))
                } else if (callbacks.canExportPngBytes) {
                    add(KeyAction.RequestSketchExport(SketchExportTarget.PNG_BYTES))
                }
            }
        }
}

/**
 * Pure Compose Foundation (zero Material 3, zero `Dialog`) unified Handwriting & Geometry
 * Whiteboard panel suitable for keyboard embedding ([SketchChrome.KEYBOARD]), compact auxiliary
 * strips ([SketchChrome.STRIP]), and standalone fullscreen editors ([SketchChrome.FULLSCREEN]).
 */
@Suppress("LongParameterList")
@Composable
public fun DuoSketchPanel(
    state: DuoSketchPanelState,
    boardState: SketchBoardState,
    onAction: (KeyAction) -> Unit = {},
    modifier: Modifier = Modifier,
    callbacks: DuoSketchCallbacks = DuoSketchCallbacks.NONE,
    onKeyPressDown: (FeedbackKey) -> Unit = {},
    chrome: SketchChrome = SketchChrome.KEYBOARD,
    inputEnabled: Boolean = true
) {
    val colors = LocalDuoColors.current
    val dimensions = LocalDuoDimensions.current
    val palette = LocalDuoSketchPalette.current
    val effectiveMode = boardState.pinnedMode ?: state.mode
    val effectiveState = if (effectiveMode == state.mode) state else state.copy(mode = effectiveMode)
    val exportScope = rememberCoroutineScope()
    val currentCallbacks by rememberUpdatedState(callbacks)
    val currentPalette by rememberUpdatedState(palette)
    var exportInFlight by remember { mutableStateOf(false) }

    val triggerInProcessPngExport: () -> Unit = {
        val onBytes = currentCallbacks.takeIf { it.canExportPngBytes }?.onExportPngBytes
        if (onBytes != null && !exportInFlight) {
            val snapshot = boardState.exportSnapshot()
            if (snapshot.isEmpty) {
                boardState.showStatus(SketchStatusCode.EXPORT_EMPTY, isError = true)
            } else {
                exportInFlight = true
                exportScope.launch {
                    try {
                        val bytes = withContext(Dispatchers.Default) {
                            renderPlatformWhiteboardPngBytes(snapshot, currentPalette)
                        }
                        if (bytes != null) {
                            boardState.showStatus(SketchStatusCode.EXPORT_SENT)
                            currentCallbacks.onExportPngBytes?.invoke(bytes)
                        } else {
                            boardState.showStatus(SketchStatusCode.EXPORT_FAILED, isError = true)
                        }
                    } finally {
                        exportInFlight = false
                    }
                }
            }
        }
    }

    LaunchedEffect(boardState.statusCode, boardState.statusArg, boardState.statusNonce) {
        if (boardState.statusCode != null) {
            delay(STATUS_AUTO_HIDE_MS)
            boardState.clearStatus()
        }
    }

    val hasFullscreenBottomBar = effectiveMode == SketchMode.HANDWRITING ||
        callbacks.canPasteBackground ||
        callbacks.canPickBackground ||
        callbacks.canExport ||
        callbacks.hostActions.isNotEmpty()

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .surfaceBackground(colors.keyboardBackground)
    ) {
        val availableHeightDp = if (constraints.hasBoundedHeight) maxHeight.value else COMPACT_PANEL_THRESHOLD_DP
        val metrics = resolveSketchPanelLayoutMetrics(
            availableHeightDp = availableHeightDp,
            isWhiteboard = effectiveMode == SketchMode.WHITEBOARD,
            defaultVerticalPaddingDp = dimensions.gridVerticalPadding.value,
            chrome = chrome,
            hasBottomBar = chrome == SketchChrome.KEYBOARD || hasFullscreenBottomBar
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    horizontal = dimensions.gridHorizontalPadding,
                    vertical = metrics.verticalPaddingDp.dp
                ),
            verticalArrangement = Arrangement.spacedBy(metrics.rowSpacingDp.dp)
        ) {
            SketchTopChrome(
                chrome = chrome,
                state = effectiveState,
                boardState = boardState,
                palette = palette,
                colors = colors,
                metrics = metrics,
                callbacks = callbacks,
                inputEnabled = inputEnabled,
                onAction = onAction,
                onKeyPressDown = onKeyPressDown,
                onExportPngBytesClick = triggerInProcessPngExport
            )

            SketchCanvasFrame(
                chrome = chrome,
                state = effectiveState,
                boardState = boardState,
                callbacks = callbacks,
                colors = colors,
                inputEnabled = inputEnabled,
                onAction = onAction,
                onKeyPressDown = onKeyPressDown,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            )

            SketchBottomChrome(
                chrome = chrome,
                mode = effectiveMode,
                boardState = boardState,
                callbacks = callbacks,
                colors = colors,
                metrics = metrics,
                inputEnabled = inputEnabled,
                onAction = onAction,
                onKeyPressDown = onKeyPressDown,
                onExportPngBytesClick = triggerInProcessPngExport
            )
        }
    }
}

@Suppress("LongParameterList")
@Composable
private fun SketchTopChrome(
    chrome: SketchChrome,
    state: DuoSketchPanelState,
    boardState: SketchBoardState,
    palette: DuoSketchPalette,
    colors: DuoColorTokens,
    metrics: SketchPanelLayoutMetrics,
    callbacks: DuoSketchCallbacks,
    inputEnabled: Boolean,
    onAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit,
    onExportPngBytesClick: () -> Unit
) {
    when (chrome) {
        SketchChrome.KEYBOARD -> SketchHeaderBar(
            state = state,
            boardState = boardState,
            palette = palette,
            colors = colors,
            metrics = metrics,
            inputEnabled = inputEnabled,
            onAction = onAction,
            onKeyPressDown = onKeyPressDown
        )
        SketchChrome.STRIP -> SketchCompactStripBar(
            mode = state.mode,
            boardState = boardState,
            palette = palette,
            colors = colors,
            metrics = metrics,
            callbacks = callbacks,
            inputEnabled = inputEnabled,
            onAction = onAction,
            onKeyPressDown = onKeyPressDown,
            onExportPngBytesClick = onExportPngBytesClick
        )
        SketchChrome.FULLSCREEN -> if (state.mode == SketchMode.WHITEBOARD) {
            WhiteboardToolStrip(
                boardState = boardState,
                palette = palette,
                colors = colors,
                metrics = metrics,
                inputEnabled = inputEnabled,
                onKeyPressDown = onKeyPressDown
            )
        }
    }
}

@Suppress("LongParameterList")
@Composable
private fun SketchCanvasFrame(
    chrome: SketchChrome,
    state: DuoSketchPanelState,
    boardState: SketchBoardState,
    callbacks: DuoSketchCallbacks,
    colors: DuoColorTokens,
    inputEnabled: Boolean,
    onAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit,
    modifier: Modifier = Modifier
) {
    val dimensions = LocalDuoDimensions.current
    val canvasCorner = RoundedCornerShape(dimensions.keyCornerRadius)
    Box(
        modifier = modifier
            .clip(canvasCorner)
            .border(width = 1.dp, color = colors.keyBorder, shape = canvasCorner)
    ) {
        SketchCanvas(
            boardState = boardState,
            onKeyPressDown = onKeyPressDown,
            onShapeSnapped = callbacks.onShapeSnapped,
            inputEnabled = inputEnabled,
            modifier = Modifier.fillMaxSize()
        )

        if (state.mode == SketchMode.HANDWRITING) {
            HandwritingCanvasOverlay(
                handwritingStatus = state.handwritingStatus,
                hasContent = boardState.hasContent,
                showWhiteboardShortcut = chrome == SketchChrome.KEYBOARD || boardState.pinnedMode == null,
                callbacks = callbacks,
                colors = colors,
                onAction = onAction,
                onKeyPressDown = onKeyPressDown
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
}

@Suppress("LongParameterList")
@Composable
private fun SketchBottomChrome(
    chrome: SketchChrome,
    mode: SketchMode,
    boardState: SketchBoardState,
    callbacks: DuoSketchCallbacks,
    colors: DuoColorTokens,
    metrics: SketchPanelLayoutMetrics,
    inputEnabled: Boolean,
    onAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit,
    onExportPngBytesClick: () -> Unit
) {
    if (chrome == SketchChrome.STRIP || metrics.bottomBarHeightDp <= 0f) return
    val showBackButton = chrome == SketchChrome.KEYBOARD
    if (mode == SketchMode.HANDWRITING) {
        HandwritingBottomBar(
            boardState = boardState,
            callbacks = callbacks,
            colors = colors,
            metrics = metrics,
            showBackButton = showBackButton,
            inputEnabled = inputEnabled,
            onAction = onAction,
            onKeyPressDown = onKeyPressDown
        )
    } else {
        WhiteboardBottomBar(
            callbacks = callbacks,
            colors = colors,
            metrics = metrics,
            showBackButton = showBackButton,
            onAction = onAction,
            onKeyPressDown = onKeyPressDown,
            onExportPngBytesClick = onExportPngBytesClick
        )
    }
}

@Suppress("LongParameterList")
@Composable
private fun SketchHeaderBar(
    state: DuoSketchPanelState,
    boardState: SketchBoardState,
    palette: DuoSketchPalette,
    colors: DuoColorTokens,
    metrics: SketchPanelLayoutMetrics,
    inputEnabled: Boolean,
    onAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit
) {
    val hwLabel = duoString(DuoStringKey.DUO_SKETCH_MODE_HANDWRITING)
    val wbLabel = duoString(DuoStringKey.DUO_SKETCH_MODE_WHITEBOARD)
    val expandDesc = duoString(
        if (state.expanded) DuoStringKey.DUO_SKETCH_COLLAPSE_HEIGHT else DuoStringKey.DUO_SKETCH_EXPAND_HEIGHT
    )
    val headerFontSp = minOf(LocalDuoDimensions.current.toolbarFontSp, metrics.headerRowHeightDp * 0.48f)
        .coerceAtLeast(9f)

    Column(verticalArrangement = Arrangement.spacedBy(metrics.rowSpacingDp.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(metrics.headerRowHeightDp.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SketchModeSegment(
                hwLabel = hwLabel,
                wbLabel = wbLabel,
                activeMode = state.mode,
                colors = colors,
                fontSizeSp = headerFontSp,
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
                fontSizeSp = headerFontSp,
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
                metrics = metrics,
                inputEnabled = inputEnabled,
                onKeyPressDown = onKeyPressDown
            )
        }
    }
}

@Suppress("LongParameterList")
@Composable
private fun SketchCompactStripBar(
    mode: SketchMode,
    boardState: SketchBoardState,
    palette: DuoSketchPalette,
    colors: DuoColorTokens,
    metrics: SketchPanelLayoutMetrics,
    callbacks: DuoSketchCallbacks,
    inputEnabled: Boolean,
    onAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit,
    onExportPngBytesClick: () -> Unit
) {
    val toolFontSp = minOf(LocalDuoDimensions.current.toolbarFontSp, metrics.toolRowHeightDp * 0.52f)
        .coerceAtLeast(8f)
    val sendLabel = duoString(DuoStringKey.DUO_SKETCH_EXPORT_SEND)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(metrics.toolRowHeightDp.dp)
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (mode == SketchMode.WHITEBOARD) {
            WhiteboardToolStripItems(
                boardState = boardState,
                palette = palette,
                colors = colors,
                toolRowHeightDp = metrics.toolRowHeightDp,
                toolFontSp = toolFontSp,
                inputEnabled = inputEnabled,
                onKeyPressDown = onKeyPressDown
            )
        } else {
            HandwritingStripItems(
                boardState = boardState,
                colors = colors,
                toolFontSp = toolFontSp,
                inputEnabled = inputEnabled,
                onAction = onAction,
                onKeyPressDown = onKeyPressDown
            )
        }
        for (hostAction in callbacks.hostActions) {
            SketchChipButton(
                label = hostAction.label,
                selected = hostAction.highlighted,
                enabled = hostAction.enabled,
                colors = colors,
                fontSizeSp = toolFontSp,
                contentDesc = hostAction.contentDescription,
                onClick = {
                    onKeyPressDown(FeedbackKey(KeyAction.Custom(hostAction.id), hostAction.label, FeedbackZone.ACTION))
                    hostAction.onClick()
                }
            )
        }
        if (mode == SketchMode.WHITEBOARD && callbacks.canExport) {
            SketchChipButton(
                label = sendLabel,
                selected = true,
                enabled = true,
                colors = colors,
                fontSizeSp = toolFontSp,
                onClick = {
                    val target = if (callbacks.onRequestExport != null) {
                        if (callbacks.canCommitImage || callbacks.allowSendFallback) {
                            SketchExportTarget.COMMIT_CONTENT
                        } else {
                            SketchExportTarget.CLIPBOARD_PNG
                        }
                    } else {
                        SketchExportTarget.PNG_BYTES
                    }
                    onKeyPressDown(FeedbackKey(KeyAction.RequestSketchExport(target), sendLabel, FeedbackZone.ENTER))
                    callbacks.onRequestExport?.invoke(target) ?: onExportPngBytesClick()
                }
            )
        }
    }
}

@Suppress("LongParameterList")
@Composable
private fun HandwritingStripItems(
    boardState: SketchBoardState,
    colors: DuoColorTokens,
    toolFontSp: Float,
    inputEnabled: Boolean,
    onAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit
) {
    val undoDesc = duoString(DuoStringKey.DUO_SKETCH_UNDO)
    val clearDesc = duoString(DuoStringKey.DUO_SKETCH_CLEAR)
    val backspaceDesc = duoString(DuoStringKey.DUO_CANDIDATE_BACKSPACE)
    val spaceLabel = duoString(DuoStringKey.DUO_SYMBOL_SPACE)
    val enterLabel = duoString(DuoStringKey.DUO_KEY_NEWLINE)

    SketchChipButton(
        label = "↺",
        selected = false,
        enabled = inputEnabled && boardState.hasHandwritingStrokes,
        colors = colors,
        fontSizeSp = toolFontSp,
        contentDesc = undoDesc,
        onClick = {
            onKeyPressDown(FeedbackKey(KeyAction.Custom("sketch_undo"), undoDesc, FeedbackZone.ACTION))
            boardState.undoLastHandwritingStroke()
        }
    )
    SketchChipButton(
        label = "🗑",
        selected = false,
        enabled = inputEnabled && (boardState.hasHandwritingStrokes || boardState.activeStroke != null),
        colors = colors,
        fontSizeSp = toolFontSp,
        contentDesc = clearDesc,
        onClick = {
            onKeyPressDown(FeedbackKey(KeyAction.Custom("sketch_clear"), clearDesc, FeedbackZone.ACTION))
            boardState.clearHandwritingStrokesInteractive()
        }
    )
    SketchChipButton(
        label = "⌫",
        selected = false,
        enabled = true,
        colors = colors,
        fontSizeSp = toolFontSp,
        contentDesc = backspaceDesc,
        onClick = {
            onKeyPressDown(FeedbackKey(KeyAction.Backspace, "⌫", FeedbackZone.BACKSPACE))
            onAction(KeyAction.Backspace)
        }
    )
    SketchChipButton(
        label = spaceLabel,
        selected = false,
        enabled = true,
        colors = colors,
        fontSizeSp = toolFontSp,
        onClick = {
            onKeyPressDown(FeedbackKey(KeyAction.Space, spaceLabel, FeedbackZone.SPACE))
            onAction(KeyAction.Space)
        }
    )
    SketchChipButton(
        label = "⏎",
        selected = true,
        enabled = true,
        colors = colors,
        fontSizeSp = toolFontSp,
        contentDesc = enterLabel,
        onClick = {
            onKeyPressDown(FeedbackKey(KeyAction.Enter, "⏎", FeedbackZone.ENTER))
            onAction(KeyAction.Enter)
        }
    )
}

@Suppress("LongParameterList")
@Composable
private fun SketchModeSegment(
    hwLabel: String,
    wbLabel: String,
    activeMode: SketchMode,
    colors: DuoColorTokens,
    fontSizeSp: Float,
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
            fontSizeSp = fontSizeSp,
            onClick = { onSelect(SketchMode.HANDWRITING) },
            modifier = Modifier.weight(1f)
        )
        SketchSegmentHalf(
            label = wbLabel,
            selected = activeMode == SketchMode.WHITEBOARD,
            colors = colors,
            fontSizeSp = fontSizeSp,
            onClick = { onSelect(SketchMode.WHITEBOARD) },
            modifier = Modifier.weight(1f)
        )
    }
}

@Suppress("LongParameterList")
@Composable
private fun SketchSegmentHalf(
    label: String,
    selected: Boolean,
    colors: DuoColorTokens,
    fontSizeSp: Float,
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
                fontSize = fontSizeSp.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
            )
        )
    }
}

@Suppress("LongParameterList")
@Composable
private fun WhiteboardToolStrip(
    boardState: SketchBoardState,
    palette: DuoSketchPalette,
    colors: DuoColorTokens,
    metrics: SketchPanelLayoutMetrics,
    inputEnabled: Boolean,
    onKeyPressDown: (FeedbackKey) -> Unit
) {
    val toolFontSp = minOf(LocalDuoDimensions.current.toolbarFontSp, metrics.toolRowHeightDp * 0.48f)
        .coerceAtLeast(9f)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(metrics.toolRowHeightDp.dp)
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        WhiteboardToolStripItems(
            boardState = boardState,
            palette = palette,
            colors = colors,
            toolRowHeightDp = metrics.toolRowHeightDp,
            toolFontSp = toolFontSp,
            inputEnabled = inputEnabled,
            onKeyPressDown = onKeyPressDown
        )
    }
}

@Suppress("LongParameterList")
@Composable
private fun WhiteboardToolStripItems(
    boardState: SketchBoardState,
    palette: DuoSketchPalette,
    colors: DuoColorTokens,
    toolRowHeightDp: Float,
    toolFontSp: Float,
    inputEnabled: Boolean,
    onKeyPressDown: (FeedbackKey) -> Unit
) {
    val penLabel = duoString(DuoStringKey.DUO_SKETCH_TOOL_PEN)
    val arrowLabel = duoString(DuoStringKey.DUO_SKETCH_TOOL_ARROW)
    val eraserLabel = duoString(DuoStringKey.DUO_SKETCH_TOOL_ERASER)
    val lassoLabel = duoString(DuoStringKey.DUO_SKETCH_TOOL_LASSO)
    val undoDesc = duoString(DuoStringKey.DUO_SKETCH_UNDO)
    val clearDesc = duoString(DuoStringKey.DUO_SKETCH_CLEAR)
    val dotSizeDp = (toolRowHeightDp - 2f).coerceIn(14f, 28f)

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
            enabled = inputEnabled,
            colors = colors,
            fontSizeSp = toolFontSp,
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
            enabled = inputEnabled,
            palette = palette,
            colors = colors,
            dotSizeDp = dotSizeDp,
            onClick = {
                onKeyPressDown(FeedbackKey(KeyAction.Custom("sketch_color"), colorId.name, FeedbackZone.TOOLBAR))
                boardState.activeColor = colorId
            }
        )
    }

    val canUndo = inputEnabled && (boardState.canUndo || boardState.strokes.isNotEmpty())
    SketchChipButton(
        label = "↺",
        selected = false,
        enabled = canUndo,
        colors = colors,
        fontSizeSp = toolFontSp,
        contentDesc = undoDesc,
        onClick = {
            onKeyPressDown(FeedbackKey(KeyAction.Custom("sketch_undo"), undoDesc, FeedbackZone.ACTION))
            boardState.undo()
        }
    )
    SketchChipButton(
        label = "🗑",
        selected = false,
        enabled = inputEnabled && boardState.hasContent,
        colors = colors,
        fontSizeSp = toolFontSp,
        contentDesc = clearDesc,
        onClick = {
            onKeyPressDown(FeedbackKey(KeyAction.Custom("sketch_clear"), clearDesc, FeedbackZone.ACTION))
            boardState.clearBoard()
        }
    )
}

@Suppress("LongParameterList")
@Composable
private fun SketchColorDot(
    colorId: SketchColorId,
    selected: Boolean,
    enabled: Boolean,
    palette: DuoSketchPalette,
    colors: DuoColorTokens,
    dotSizeDp: Float,
    onClick: () -> Unit
) {
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val colorDesc = duoString(
        when (colorId) {
            SketchColorId.INK_PRIMARY -> DuoStringKey.DUO_SKETCH_COLOR_PRIMARY
            SketchColorId.ACCENT_CYAN -> DuoStringKey.DUO_SKETCH_COLOR_CYAN
            SketchColorId.ACCENT_RED -> DuoStringKey.DUO_SKETCH_COLOR_RED
            SketchColorId.ACCENT_AMBER -> DuoStringKey.DUO_SKETCH_COLOR_AMBER
        }
    )
    val ringColor = if (selected && enabled) colors.chipSelectedBackground else colors.keyBorder
    val borderWidth = if (selected && enabled) 2.dp else 1.dp
    val innerPad = if (dotSizeDp < 22f) 2.dp else 4.dp

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(dotSizeDp.dp)
            .clip(CircleShape)
            .border(width = borderWidth, color = ringColor, shape = CircleShape)
            .semantics {
                role = Role.Button
                contentDescription = colorDesc
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                enabled = enabled,
                onClick = onClick
            )
            .padding(innerPad)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(CircleShape)
                .background(palette.colorFor(colorId))
        )
    }
}

@Suppress("LongParameterList")
@Composable
private fun HandwritingBottomBar(
    boardState: SketchBoardState,
    callbacks: DuoSketchCallbacks,
    colors: DuoColorTokens,
    metrics: SketchPanelLayoutMetrics,
    showBackButton: Boolean,
    inputEnabled: Boolean,
    onAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit
) {
    val dimensions = LocalDuoDimensions.current
    val backLabel = duoString(DuoStringKey.DUO_SKETCH_BACK)
    val undoDesc = duoString(DuoStringKey.DUO_SKETCH_UNDO)
    val clearDesc = duoString(DuoStringKey.DUO_SKETCH_CLEAR)
    val backspaceDesc = duoString(DuoStringKey.DUO_CANDIDATE_BACKSPACE)
    val spaceLabel = duoString(DuoStringKey.DUO_SYMBOL_SPACE)
    val enterLabel = duoString(DuoStringKey.DUO_KEY_NEWLINE)
    val canUndo = inputEnabled && boardState.hasHandwritingStrokes
    val canClear = inputEnabled && (boardState.hasHandwritingStrokes || boardState.activeStroke != null)
    val bottomFontSp = minOf(dimensions.barButtonFontSp, metrics.bottomBarHeightDp * 0.45f).coerceAtLeast(9f)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(metrics.bottomBarHeightDp.dp),
        horizontalArrangement = Arrangement.spacedBy(dimensions.keyHorizontalGap),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (showBackButton) {
            SketchBottomActionKey(
                label = backLabel,
                enabled = true,
                highlighted = false,
                colors = colors,
                fontSizeSp = bottomFontSp,
                modifier = Modifier.weight(1.1f),
                onClick = {
                    onKeyPressDown(FeedbackKey(KeyAction.ClosePanel, backLabel, FeedbackZone.ACTION))
                    onAction(KeyAction.ClosePanel)
                }
            )
        }
        SketchBottomActionKey(
            label = "↺",
            enabled = canUndo,
            highlighted = false,
            colors = colors,
            fontSizeSp = bottomFontSp,
            contentDesc = undoDesc,
            modifier = Modifier.weight(0.85f),
            onClick = {
                onKeyPressDown(FeedbackKey(KeyAction.Custom("sketch_undo"), undoDesc, FeedbackZone.ACTION))
                boardState.undoLastHandwritingStroke()
            }
        )
        SketchBottomActionKey(
            label = "🗑",
            enabled = canClear,
            highlighted = false,
            colors = colors,
            fontSizeSp = bottomFontSp,
            contentDesc = clearDesc,
            modifier = Modifier.weight(0.85f),
            onClick = {
                onKeyPressDown(FeedbackKey(KeyAction.Custom("sketch_clear"), clearDesc, FeedbackZone.ACTION))
                boardState.clearHandwritingStrokesInteractive()
            }
        )
        SketchBottomActionKey(
            label = "⌫",
            enabled = true,
            highlighted = false,
            colors = colors,
            fontSizeSp = bottomFontSp,
            contentDesc = backspaceDesc,
            modifier = Modifier.weight(0.95f),
            onClick = {
                onKeyPressDown(FeedbackKey(KeyAction.Backspace, "⌫", FeedbackZone.BACKSPACE))
                onAction(KeyAction.Backspace)
            }
        )
        SketchBottomActionKey(
            label = spaceLabel,
            enabled = true,
            highlighted = false,
            colors = colors,
            fontSizeSp = bottomFontSp,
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
            fontSizeSp = bottomFontSp,
            contentDesc = enterLabel,
            modifier = Modifier.weight(1.0f),
            onClick = {
                onKeyPressDown(FeedbackKey(KeyAction.Enter, "⏎", FeedbackZone.ENTER))
                onAction(KeyAction.Enter)
            }
        )
        for (hostAction in callbacks.hostActions) {
            SketchBottomActionKey(
                label = hostAction.label,
                enabled = hostAction.enabled,
                highlighted = hostAction.highlighted,
                colors = colors,
                fontSizeSp = bottomFontSp,
                contentDesc = hostAction.contentDescription,
                modifier = Modifier.weight(1f),
                onClick = {
                    onKeyPressDown(FeedbackKey(KeyAction.Custom(hostAction.id), hostAction.label, FeedbackZone.ACTION))
                    hostAction.onClick()
                }
            )
        }
    }
}

@Suppress("LongParameterList")
@Composable
private fun WhiteboardBottomBar(
    callbacks: DuoSketchCallbacks,
    colors: DuoColorTokens,
    metrics: SketchPanelLayoutMetrics,
    showBackButton: Boolean,
    onAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit,
    onExportPngBytesClick: () -> Unit
) {
    val dimensions = LocalDuoDimensions.current
    val backLabel = duoString(DuoStringKey.DUO_SKETCH_BACK)
    val pasteLabel = duoString(DuoStringKey.DUO_SKETCH_PASTE_BG)
    val pickLabel = duoString(DuoStringKey.DUO_SKETCH_PICK_BG)
    val bottomFontSp = minOf(dimensions.barButtonFontSp, metrics.bottomBarHeightDp * 0.45f).coerceAtLeast(9f)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(metrics.bottomBarHeightDp.dp),
        horizontalArrangement = Arrangement.spacedBy(dimensions.keyHorizontalGap),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (showBackButton) {
            SketchBottomActionKey(
                label = backLabel,
                enabled = true,
                highlighted = false,
                colors = colors,
                fontSizeSp = bottomFontSp,
                modifier = Modifier.weight(1f),
                onClick = {
                    onKeyPressDown(FeedbackKey(KeyAction.ClosePanel, backLabel, FeedbackZone.ACTION))
                    onAction(KeyAction.ClosePanel)
                }
            )
        }
        callbacks.onPasteBackground?.let { onPaste ->
            SketchBottomActionKey(
                label = pasteLabel,
                enabled = true,
                highlighted = false,
                colors = colors,
                fontSizeSp = bottomFontSp,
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
                fontSizeSp = bottomFontSp,
                modifier = Modifier.weight(1f),
                onClick = {
                    onKeyPressDown(FeedbackKey(KeyAction.PickSketchBackground, pickLabel, FeedbackZone.ACTION))
                    onPick()
                }
            )
        }
        for (hostAction in callbacks.hostActions) {
            SketchBottomActionKey(
                label = hostAction.label,
                enabled = hostAction.enabled,
                highlighted = hostAction.highlighted,
                colors = colors,
                fontSizeSp = bottomFontSp,
                contentDesc = hostAction.contentDescription,
                modifier = Modifier.weight(1f),
                onClick = {
                    onKeyPressDown(FeedbackKey(KeyAction.Custom(hostAction.id), hostAction.label, FeedbackZone.ACTION))
                    hostAction.onClick()
                }
            )
        }
        WhiteboardExportBottomKeys(
            callbacks = callbacks,
            colors = colors,
            bottomFontSp = bottomFontSp,
            onKeyPressDown = onKeyPressDown,
            onExportPngBytesClick = onExportPngBytesClick
        )
    }
}

@Composable
private fun RowScope.WhiteboardExportBottomKeys(
    callbacks: DuoSketchCallbacks,
    colors: DuoColorTokens,
    bottomFontSp: Float,
    onKeyPressDown: (FeedbackKey) -> Unit,
    onExportPngBytesClick: () -> Unit
) {
    val copyLabel = duoString(DuoStringKey.DUO_SKETCH_EXPORT_COPY)
    val saveLabel = duoString(DuoStringKey.DUO_SKETCH_EXPORT_SAVE)
    val sendLabel = duoString(DuoStringKey.DUO_SKETCH_EXPORT_SEND)
    val onExport = callbacks.onRequestExport
    if (onExport != null) {
        SketchBottomActionKey(
            label = copyLabel,
            enabled = true,
            highlighted = false,
            colors = colors,
            fontSizeSp = bottomFontSp,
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
            fontSizeSp = bottomFontSp,
            modifier = Modifier.weight(1f),
            onClick = {
                val action = KeyAction.RequestSketchExport(SketchExportTarget.SAVE_GALLERY)
                onKeyPressDown(FeedbackKey(action, saveLabel, FeedbackZone.ACTION))
                onExport(SketchExportTarget.SAVE_GALLERY)
            }
        )
        if (callbacks.canCommitImage || callbacks.allowSendFallback) {
            SketchBottomActionKey(
                label = sendLabel,
                enabled = true,
                highlighted = true,
                colors = colors,
                fontSizeSp = bottomFontSp,
                modifier = Modifier.weight(1.1f),
                onClick = {
                    val action = KeyAction.RequestSketchExport(SketchExportTarget.COMMIT_CONTENT)
                    onKeyPressDown(FeedbackKey(action, sendLabel, FeedbackZone.ENTER))
                    onExport(SketchExportTarget.COMMIT_CONTENT)
                }
            )
        }
    } else if (callbacks.canExportPngBytes) {
        SketchBottomActionKey(
            label = sendLabel,
            enabled = true,
            highlighted = true,
            colors = colors,
            fontSizeSp = bottomFontSp,
            modifier = Modifier.weight(1.1f),
            onClick = {
                val action = KeyAction.RequestSketchExport(SketchExportTarget.PNG_BYTES)
                onKeyPressDown(FeedbackKey(action, sendLabel, FeedbackZone.ENTER))
                onExportPngBytesClick()
            }
        )
    }
}

@Suppress("LongParameterList")
@Composable
private fun SketchChipButton(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    colors: DuoColorTokens,
    fontSizeSp: Float,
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
                fontSize = fontSizeSp.sp,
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
    fontSizeSp: Float,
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
                fontSize = fontSizeSp.sp,
                fontWeight = if (highlighted && enabled) FontWeight.SemiBold else FontWeight.Medium
            )
        )
    }
}

@Suppress("LongParameterList")
@Composable
private fun BoxScope.HandwritingCanvasOverlay(
    handwritingStatus: HandwritingStatus,
    hasContent: Boolean,
    showWhiteboardShortcut: Boolean,
    callbacks: DuoSketchCallbacks,
    colors: DuoColorTokens,
    onAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit
) {
    when (handwritingStatus) {
        HandwritingStatus.MODEL_NOT_INSTALLED -> HandwritingModelStatusBanner(
            message = duoString(DuoStringKey.DUO_SKETCH_HW_MODEL_MISSING),
            isError = false,
            showWhiteboardShortcut = showWhiteboardShortcut,
            callbacks = callbacks,
            colors = colors,
            onAction = onAction,
            onKeyPressDown = onKeyPressDown,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 6.dp, start = 10.dp, end = 10.dp)
        )
        HandwritingStatus.ERROR -> HandwritingModelStatusBanner(
            message = duoString(DuoStringKey.DUO_SKETCH_HW_ERROR),
            isError = true,
            showWhiteboardShortcut = showWhiteboardShortcut,
            callbacks = callbacks,
            colors = colors,
            onAction = onAction,
            onKeyPressDown = onKeyPressDown,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 6.dp, start = 10.dp, end = 10.dp)
        )
        HandwritingStatus.INITIALIZING -> if (!hasContent) {
            SketchSubtleHint(
                text = duoString(DuoStringKey.DUO_SKETCH_HW_INITIALIZING),
                colors = colors,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            )
        }
        HandwritingStatus.READY -> if (!hasContent) {
            SketchSubtleHint(
                text = duoString(DuoStringKey.DUO_SKETCH_HANDWRITING_HINT),
                colors = colors,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            )
        }
    }
}

@Suppress("LongParameterList")
@Composable
private fun HandwritingModelStatusBanner(
    message: String,
    isError: Boolean,
    showWhiteboardShortcut: Boolean,
    callbacks: DuoSketchCallbacks,
    colors: DuoColorTokens,
    onAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(8.dp)
    val bg = if (isError) colors.warningBackground else colors.barBackground
    val fg = if (isError) colors.warningText else colors.chipText
    val fontSp = (LocalDuoDimensions.current.toolbarFontSp - 1f).coerceAtLeast(10f)
    val settingsLabel = duoString(DuoStringKey.DUO_SKETCH_HW_OPEN_SETTINGS)
    val whiteboardLabel = duoString(DuoStringKey.DUO_SKETCH_MODE_WHITEBOARD)

    Column(
        modifier = modifier
            .clip(shape)
            .background(bg)
            .border(width = 1.dp, color = colors.keyBorder, shape = shape)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        BasicText(
            text = message,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                color = fg,
                fontSize = fontSp.sp,
                fontWeight = FontWeight.Medium
            )
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            callbacks.onOpenHandwritingSettings?.let { onOpenSettings ->
                BannerActionChip(
                    label = settingsLabel,
                    highlighted = true,
                    colors = colors,
                    fontSizeSp = fontSp,
                    onClick = {
                        onKeyPressDown(
                            FeedbackKey(KeyAction.Custom("sketch_hw_settings"), settingsLabel, FeedbackZone.ACTION)
                        )
                        onOpenSettings()
                    }
                )
            }
            if (showWhiteboardShortcut) {
                BannerActionChip(
                    label = whiteboardLabel,
                    highlighted = false,
                    colors = colors,
                    fontSizeSp = fontSp,
                    onClick = {
                        val action = KeyAction.SetSketchMode(SketchMode.WHITEBOARD)
                        onKeyPressDown(FeedbackKey(action, whiteboardLabel, FeedbackZone.TOOLBAR))
                        onAction(action)
                    }
                )
            }
        }
    }
}

@Composable
private fun BannerActionChip(
    label: String,
    highlighted: Boolean,
    colors: DuoColorTokens,
    fontSizeSp: Float,
    onClick: () -> Unit
) {
    val indication = if (LocalDuoThemePreset.current == DuoThemePreset.EINK) null else LocalIndication.current
    val shape = RoundedCornerShape(6.dp)
    val bg = if (highlighted) colors.chipSelectedBackground else colors.chipBackground
    val fg = if (highlighted) colors.chipSelectedText else colors.chipText
    Box(
        modifier = Modifier
            .clip(shape)
            .background(bg)
            .border(width = 1.dp, color = colors.keyBorder, shape = shape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                onClick = onClick
            )
            .padding(horizontal = 8.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = label,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                color = fg,
                fontSize = fontSizeSp.sp,
                fontWeight = if (highlighted) FontWeight.SemiBold else FontWeight.Medium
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
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(
                color = fg,
                fontSize = (LocalDuoDimensions.current.toolbarFontSp - 1f).coerceAtLeast(11f).sp,
                fontWeight = FontWeight.Medium
            )
        )
    }
}

private val SKETCH_STATUS_STRING_KEYS: Map<SketchStatusCode, DuoStringKey> = mapOf(
    SketchStatusCode.SNAPPED_LINE to DuoStringKey.DUO_SKETCH_STATUS_SNAPPED_LINE,
    SketchStatusCode.SNAPPED_CIRCLE to DuoStringKey.DUO_SKETCH_STATUS_SNAPPED_CIRCLE,
    SketchStatusCode.SNAPPED_RECTANGLE to DuoStringKey.DUO_SKETCH_STATUS_SNAPPED_RECT,
    SketchStatusCode.SNAPPED_TRIANGLE to DuoStringKey.DUO_SKETCH_STATUS_SNAPPED_TRIANGLE,
    SketchStatusCode.SNAPPED_TRAPEZOID to DuoStringKey.DUO_SKETCH_STATUS_SNAPPED_TRAPEZOID,
    SketchStatusCode.BOARD_CLEARED to DuoStringKey.DUO_SKETCH_STATUS_BOARD_CLEARED,
    SketchStatusCode.EXPORT_EMPTY to DuoStringKey.DUO_SKETCH_STATUS_EXPORT_EMPTY,
    SketchStatusCode.EXPORT_SENT to DuoStringKey.DUO_SKETCH_STATUS_EXPORT_SENT,
    SketchStatusCode.EXPORT_COPIED to DuoStringKey.DUO_SKETCH_STATUS_EXPORT_COPIED,
    SketchStatusCode.EXPORT_COPIED_FALLBACK to DuoStringKey.DUO_SKETCH_STATUS_EXPORT_COPIED_FALLBACK,
    SketchStatusCode.EXPORT_SAVED_GALLERY to DuoStringKey.DUO_SKETCH_STATUS_EXPORT_SAVED_GALLERY,
    SketchStatusCode.EXPORT_SHARED to DuoStringKey.DUO_SKETCH_STATUS_EXPORT_SHARED,
    SketchStatusCode.EXPORT_FAILED to DuoStringKey.DUO_SKETCH_STATUS_EXPORT_FAILED,
    SketchStatusCode.BG_PASTED to DuoStringKey.DUO_SKETCH_STATUS_BG_PASTED,
    SketchStatusCode.BG_IMPORTED to DuoStringKey.DUO_SKETCH_STATUS_BG_IMPORTED,
    SketchStatusCode.BG_NO_CLIPBOARD_IMAGE to DuoStringKey.DUO_SKETCH_STATUS_BG_NO_CLIPBOARD_IMAGE,
    SketchStatusCode.BG_LOAD_FAILED to DuoStringKey.DUO_SKETCH_STATUS_BG_LOAD_FAILED
)

@Composable
private fun resolveSketchStatusText(code: SketchStatusCode, arg: Int): String =
    if (code == SketchStatusCode.ERASED_STROKES) {
        duoString(DuoStringKey.DUO_SKETCH_STATUS_ERASED_STROKES, arg)
    } else {
        duoString(SKETCH_STATUS_STRING_KEYS.getValue(code))
    }
