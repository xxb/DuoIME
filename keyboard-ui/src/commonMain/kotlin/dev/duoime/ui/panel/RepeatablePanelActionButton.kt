// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.panel

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.duoime.core.layout.KeySpec
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.KeyAction
import dev.duoime.ui.grid.KeyHoldController
import dev.duoime.ui.theme.LocalDuoColors
import dev.duoime.ui.theme.LocalDuoDimensions

internal class RepeatableButtonDispatch(
    val onActionState: State<(KeyAction) -> Unit>,
    val onKeyPressDownState: State<(FeedbackKey) -> Unit>
)

/**
 * Shared press-and-hold auto-repeating panel action button (e.g. Backspace in [DuoSymbolPanel] and
 * [DuoCandidatePanel]), preserving `DisposableEffect` + `finally { cancelPointer }` cleanup so
 * auto-collapse or panel dismissal halts repeating immediately.
 */
@Suppress("LongParameterList")
@Composable
internal fun RepeatablePanelActionButton(
    keySpec: KeySpec,
    onAction: (KeyAction) -> Unit,
    onKeyPressDown: (FeedbackKey) -> Unit,
    onKeyRepeat: (FeedbackKey) -> Unit,
    modifier: Modifier = Modifier,
    contentDesc: String? = null
) {
    val colors = LocalDuoColors.current
    val dimensions = LocalDuoDimensions.current
    val corner = RoundedCornerShape(dimensions.keyCornerRadius)
    val coroutineScope = rememberCoroutineScope()
    val currentKeySpec = rememberUpdatedState(keySpec)
    val currentOnAction = rememberUpdatedState(onAction)
    val currentOnKeyPressDown = rememberUpdatedState(onKeyPressDown)
    val currentOnKeyRepeat = rememberUpdatedState(onKeyRepeat)
    val pressedState = remember { mutableStateOf(false) }
    val dispatch = remember {
        RepeatableButtonDispatch(
            onActionState = currentOnAction,
            onKeyPressDownState = currentOnKeyPressDown
        )
    }
    val holdController = remember(coroutineScope) {
        KeyHoldController(
            scope = coroutineScope,
            onRepeatAction = { action -> currentOnAction.value(action) },
            onVisualChanged = {},
            onRepeatFeedback = { key -> currentOnKeyRepeat.value(key) }
        )
    }

    DisposableEffect(holdController) {
        onDispose { holdController.cancelAll() }
    }

    val bg = if (pressedState.value) colors.actionKeyPressedBackground else colors.actionKeyBackground
    val resolvedDesc = contentDesc ?: keySpec.label
    val semanticsModifier = modifier
        .fillMaxHeight()
        .clip(corner)
        .background(bg)
        .border(width = 1.dp, color = colors.keyBorder, shape = corner)
        .semantics(mergeDescendants = true) {
            applyRepeatablePanelActionSemantics(
                contentDesc = resolvedDesc,
                keySpecState = currentKeySpec,
                dispatch = dispatch
            )
        }
    Box(
        modifier = semanticsModifier.pointerInput(holdController, keySpec) {
            handleRepeatableButtonPointers(
                keySpec = keySpec,
                holdController = holdController,
                pressedState = pressedState,
                dispatch = dispatch
            )
        },
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = keySpec.label,
            maxLines = 1,
            style = TextStyle(
                color = colors.keyText,
                fontSize = dimensions.barButtonFontSp.sp,
                fontWeight = FontWeight.Medium
            )
        )
    }
}

private suspend fun PointerInputScope.handleRepeatableButtonPointers(
    keySpec: KeySpec,
    holdController: KeyHoldController,
    pressedState: MutableState<Boolean>,
    dispatch: RepeatableButtonDispatch
) {
    var activePointerId: Long? = null
    try {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent()
                for (change in event.changes) {
                    activePointerId = processRepeatablePointerChange(
                        change = change,
                        activePointerId = activePointerId,
                        inside = isInsideBounds(change, size.width.toFloat(), size.height.toFloat()),
                        keySpec = keySpec,
                        holdController = holdController,
                        pressedState = pressedState,
                        dispatch = dispatch
                    )
                }
            }
        }
    } finally {
        activePointerId?.let { holdController.cancelPointer(it) }
        pressedState.value = false
    }
}

internal fun isInsideBounds(change: PointerInputChange, width: Float, height: Float): Boolean =
    change.position.x in 0f..width && change.position.y in 0f..height

@Suppress("LongParameterList")
internal fun processRepeatablePointerChange(
    change: PointerInputChange,
    activePointerId: Long?,
    inside: Boolean,
    keySpec: KeySpec,
    holdController: KeyHoldController,
    pressedState: MutableState<Boolean>,
    dispatch: RepeatableButtonDispatch
): Long? {
    val pid = change.id.value
    if (change.isConsumed) {
        return cancelIfActive(pid, activePointerId, holdController, pressedState)
    }
    if (change.pressed && !change.previousPressed) {
        if (activePointerId != null || !inside) return activePointerId
        pressedState.value = true
        change.consume()
        dispatch.onKeyPressDownState.value(FeedbackKey(keySpec.action, keySpec.label, keySpec.zone))
        holdController.onKeyDown(pid, PANEL_REPEATABLE_KEY_INDEX, keySpec)
        return pid
    }
    if (activePointerId != pid) return activePointerId
    change.consume()
    if (!change.pressed) {
        pressedState.value = false
        val releaseAction = if (inside) holdController.onKeyUp(pid, keySpec) else null
        if (!inside) holdController.cancelPointer(pid)
        if (releaseAction != null) dispatch.onActionState.value(releaseAction)
        return null
    }
    return if (inside) activePointerId else cancelIfActive(pid, activePointerId, holdController, pressedState)
}

private fun cancelIfActive(
    pid: Long,
    activePointerId: Long?,
    holdController: KeyHoldController,
    pressedState: MutableState<Boolean>
): Long? {
    if (activePointerId != pid) return activePointerId
    holdController.cancelPointer(pid)
    pressedState.value = false
    return null
}

private const val PANEL_REPEATABLE_KEY_INDEX: Int = 0

internal fun SemanticsPropertyReceiver.applyRepeatablePanelActionSemantics(
    contentDesc: String,
    keySpecState: State<KeySpec>,
    dispatch: RepeatableButtonDispatch
) {
    role = Role.Button
    contentDescription = contentDesc
    if (keySpecState.value.enabled) {
        onClick(label = contentDesc) {
            val spec = keySpecState.value
            if (!spec.enabled) return@onClick false
            dispatch.onKeyPressDownState.value(FeedbackKey(spec.action, spec.label, spec.zone))
            dispatch.onActionState.value(spec.action)
            true
        }
    } else {
        disabled()
    }
}
