// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.bar

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.ui.i18n.DuoStringKey
import dev.duoime.ui.i18n.duoString
import dev.duoime.ui.icon.ClipboardIcon
import dev.duoime.ui.theme.DuoColorTokens
import dev.duoime.ui.theme.DuoThemePreset
import dev.duoime.ui.theme.LocalDuoThemePreset
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal const val CLIPBOARD_FLICK_THRESHOLD_DP: Float = 18f
internal const val CLIPBOARD_HOLD_DELAY_MS: Long = 380L

/**
 * Resolved gesture outcome on [ClipboardToolbarChip].
 */
internal enum class ClipboardChipGesture {
    TAP_PASTE_OR_CLOSE,
    OPEN_OR_CLOSE_HISTORY
}

internal fun isInsideClipboardChip(position: Offset, widthPx: Float, heightPx: Float): Boolean =
    position.x in 0f..widthPx && position.y in 0f..heightPx

internal data class ClipboardChipMetrics(
    val widthPx: Float,
    val heightPx: Float,
    val flickThresholdPx: Float,
    val touchSlopPx: Float
)

internal class ClipboardGestureDispatch(
    val stateRef: State<DuoToolbarState>,
    val labelRef: State<String>,
    val onActionState: State<(KeyAction) -> Unit>,
    val onKeyPressDownState: State<(FeedbackKey) -> Unit>
)

/**
 * Pure-JVM pointer & long-press state machine for [ClipboardToolbarChip]:
 * - Tap inside chip bounds: emits [KeyAction.ClosePanel] when `activePanel == CLIPBOARD`,
 *   otherwise [KeyAction.PasteLatestClipboard].
 * - Long-press (`380ms` without moving past touchSlop) OR origin-locked vertical flick
 *   (`abs(dy) >= 18.dp && abs(dy) > abs(dx)`, both up and down): emits
 *   [KeyAction.OpenPanel] (`CLIPBOARD`) or [KeyAction.ClosePanel] if already open, with a
 *   `fired` guard suppressing any duplicate trigger on pointer release.
 * - Vertical flicks are NEVER aborted by exiting top/bottom `[0..heightPx]` bounds (since a
 *   `36–40dp` chip is shorter than `2 * 18.dp`); Y bounds are checked ONLY on tap release.
 * - Horizontal-dominant drags cancel cleanly without consuming so parent `LazyRow` scrolls.
 */
internal class ClipboardChipGestureController(
    private val scope: CoroutineScope,
    private val dispatch: ClipboardGestureDispatch,
    val pressedState: MutableState<Boolean>,
    private val holdDelayMs: Long = CLIPBOARD_HOLD_DELAY_MS
) {
    var activePointerId: Long? = null
        private set

    var verticalLocked: Boolean = false
        private set

    private var downPosition: Offset = Offset.Zero
    private var fired: Boolean = false
    private var holdJob: Job? = null

    fun processPointerChange(change: PointerInputChange, metrics: ClipboardChipMetrics) {
        if (!dispatch.stateRef.value.canUseClipboard) {
            cancel()
            return
        }
        val pid = change.id.value
        if (change.isConsumed) {
            if (activePointerId == pid) cancel()
            return
        }
        if (change.pressed && !change.previousPressed) {
            handleDown(change, pid, metrics)
            return
        }
        if (activePointerId != pid) return
        if (!change.pressed) {
            handleUp(change, metrics)
            return
        }
        handleMove(change, metrics)
    }

    fun cancel() {
        holdJob?.cancel()
        holdJob = null
        activePointerId = null
        verticalLocked = false
        fired = false
        pressedState.value = false
    }

    private fun handleDown(change: PointerInputChange, pid: Long, metrics: ClipboardChipMetrics) {
        if (activePointerId != null || !isInsideClipboardChip(change.position, metrics.widthPx, metrics.heightPx)) {
            return
        }
        activePointerId = pid
        downPosition = change.position
        verticalLocked = false
        fired = false
        pressedState.value = true
        holdJob?.cancel()
        holdJob = scope.launch {
            delay(holdDelayMs)
            if (isActive &&
                activePointerId == pid &&
                !fired &&
                !verticalLocked &&
                dispatch.stateRef.value.canUseClipboard
            ) {
                fired = true
                emitGesture(ClipboardChipGesture.OPEN_OR_CLOSE_HISTORY)
            }
        }
    }

    private fun handleMove(change: PointerInputChange, metrics: ClipboardChipMetrics) {
        if (fired) {
            change.consume()
            return
        }
        val absDx = abs(change.position.x - downPosition.x)
        val absDy = abs(change.position.y - downPosition.y)
        if (verticalLocked) {
            handleLockedVerticalMove(change, absDx, absDy, metrics)
            return
        }
        val exitedHorizontally = change.position.x !in 0f..metrics.widthPx
        if (absDx >= metrics.touchSlopPx || absDy >= metrics.touchSlopPx || exitedHorizontally) {
            cancelHoldJob()
        }
        if (absDy >= metrics.touchSlopPx && absDy > absDx) {
            verticalLocked = true
            handleLockedVerticalMove(change, absDx, absDy, metrics)
            return
        }
        if (exitedHorizontally || (absDx >= metrics.touchSlopPx && absDx >= absDy)) {
            // Do not consume: hand horizontal drag cleanly to parent LazyRow.
            cancel()
        }
    }

    private fun handleLockedVerticalMove(
        change: PointerInputChange,
        absDx: Float,
        absDy: Float,
        metrics: ClipboardChipMetrics
    ) {
        change.consume()
        if (absDy >= metrics.flickThresholdPx && absDy > absDx) {
            fired = true
            cancelHoldJob()
            emitGesture(ClipboardChipGesture.OPEN_OR_CLOSE_HISTORY)
        }
    }

    private fun handleUp(change: PointerInputChange, metrics: ClipboardChipMetrics) {
        val wasFired = fired
        val wasVerticalLocked = verticalLocked
        val start = downPosition
        cancel()
        if (wasFired) {
            change.consume()
            return
        }
        val dx = change.position.x - start.x
        val dy = change.position.y - start.y
        val absDx = abs(dx)
        val absDy = abs(dy)
        if (absDy >= metrics.flickThresholdPx && absDy > absDx) {
            change.consume()
            emitGesture(ClipboardChipGesture.OPEN_OR_CLOSE_HISTORY)
            return
        }
        if (wasVerticalLocked) {
            change.consume()
            return
        }
        if (isInsideClipboardChip(change.position, metrics.widthPx, metrics.heightPx)) {
            change.consume()
            emitGesture(ClipboardChipGesture.TAP_PASTE_OR_CLOSE)
        }
    }

    private fun cancelHoldJob() {
        holdJob?.cancel()
        holdJob = null
    }

    internal fun emitGesture(gesture: ClipboardChipGesture) {
        val state = dispatch.stateRef.value
        if (!state.canUseClipboard) return
        val isClipboardOpen = state.activePanel == KeyboardPanel.CLIPBOARD
        val action = when (gesture) {
            ClipboardChipGesture.TAP_PASTE_OR_CLOSE ->
                if (isClipboardOpen) KeyAction.ClosePanel else KeyAction.PasteLatestClipboard
            ClipboardChipGesture.OPEN_OR_CLOSE_HISTORY ->
                if (isClipboardOpen) KeyAction.ClosePanel else KeyAction.OpenPanel(KeyboardPanel.CLIPBOARD)
        }
        dispatch.onKeyPressDownState.value(FeedbackKey(action, dispatch.labelRef.value, FeedbackZone.TOOLBAR))
        dispatch.onActionState.value(action)
    }
}

@Immutable
internal data class ClipboardChipAccessibilitySpec(
    val contentDescription: String,
    val primaryActionLabel: String,
    val historyActionLabel: String
)

internal fun SemanticsPropertyReceiver.applyClipboardChipSemantics(
    spec: ClipboardChipAccessibilitySpec,
    onGesture: (ClipboardChipGesture) -> Unit
) {
    role = Role.Button
    contentDescription = spec.contentDescription
    onClick(label = spec.primaryActionLabel) {
        onGesture(ClipboardChipGesture.TAP_PASTE_OR_CLOSE)
        true
    }
    customActions = listOf(
        CustomAccessibilityAction(label = spec.historyActionLabel) {
            onGesture(ClipboardChipGesture.OPEN_OR_CLOSE_HISTORY)
            true
        }
    )
}

/**
 * Pure Compose Foundation language-neutral Clipboard toolbar button supporting:
 * - Tap: directly pastes the latest clipboard text (or closes the Clipboard panel if open).
 * - Long-press (`380ms`) or vertical flick (up or down, `>= 18.dp`): opens/closes Clipboard history.
 */
@Composable
internal fun ClipboardToolbarChip(
    state: DuoToolbarState,
    colors: DuoColorTokens,
    onAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit,
    widthDp: Dp = ICON_PIN_WIDTH_DP.dp
) {
    val density = LocalDensity.current
    val touchSlopPx = LocalViewConfiguration.current.touchSlop
    val flickThresholdPx = with(density) { CLIPBOARD_FLICK_THRESHOLD_DP.dp.toPx() }
    val coroutineScope = rememberCoroutineScope()

    val clipDesc = duoString(DuoStringKey.DUO_TOOLBAR_CLIPBOARD)
    val pasteLabel = duoString(DuoStringKey.DUO_TOOLBAR_CLIPBOARD_PASTE)
    val historyLabel = duoString(DuoStringKey.DUO_TOOLBAR_CLIPBOARD_HISTORY)
    val closeLabel = duoString(DuoStringKey.DUO_TOOLBAR_CLIPBOARD_CLOSE)
    val isPanelOpen = state.activePanel == KeyboardPanel.CLIPBOARD

    val currentState = rememberUpdatedState(state)
    val currentLabel = rememberUpdatedState(clipDesc)
    val currentOnAction = rememberUpdatedState(onAction)
    val currentOnKeyPressDown = rememberUpdatedState(onKeyPressDown)
    val pressedState = remember { mutableStateOf(false) }

    val gestureController = remember(coroutineScope) {
        ClipboardChipGestureController(
            scope = coroutineScope,
            dispatch = ClipboardGestureDispatch(
                stateRef = currentState,
                labelRef = currentLabel,
                onActionState = currentOnAction,
                onKeyPressDownState = currentOnKeyPressDown
            ),
            pressedState = pressedState
        )
    }

    LaunchedEffect(state.canUseClipboard) {
        if (!state.canUseClipboard) {
            gestureController.cancel()
        }
    }
    DisposableEffect(gestureController) {
        onDispose { gestureController.cancel() }
    }

    val accessibilitySpec = remember(clipDesc, pasteLabel, historyLabel, closeLabel, isPanelOpen) {
        ClipboardChipAccessibilitySpec(
            contentDescription = clipDesc,
            primaryActionLabel = if (isPanelOpen) closeLabel else pasteLabel,
            historyActionLabel = if (isPanelOpen) closeLabel else historyLabel
        )
    }
    val isEink = LocalDuoThemePreset.current == DuoThemePreset.EINK
    val shape = RoundedCornerShape(8.dp)
    val bg = when {
        pressedState.value ->
            if (isPanelOpen) colors.accentKeyPressedBackground else colors.actionKeyPressedBackground
        isPanelOpen -> colors.chipSelectedBackground
        else -> colors.chipBackground
    }
    val fg = if (isPanelOpen) colors.chipSelectedText else colors.chipText
    Box(
        modifier = Modifier
            .width(widthDp)
            .fillMaxHeight()
            .clip(shape)
            .background(bg)
            .einkBorder(isEink, colors.keyBorder, shape)
            .focusable()
            .semantics(mergeDescendants = true) {
                applyClipboardChipSemantics(
                    spec = accessibilitySpec,
                    onGesture = gestureController::emitGesture
                )
            }
            .pointerInput(gestureController, flickThresholdPx, touchSlopPx) {
                try {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            val metrics = ClipboardChipMetrics(
                                widthPx = size.width.toFloat(),
                                heightPx = size.height.toFloat(),
                                flickThresholdPx = flickThresholdPx,
                                touchSlopPx = touchSlopPx
                            )
                            for (change in event.changes) {
                                gestureController.processPointerChange(change, metrics)
                            }
                        }
                    }
                } finally {
                    gestureController.cancel()
                }
            }
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        ClipboardIcon(tint = fg)
    }
}
