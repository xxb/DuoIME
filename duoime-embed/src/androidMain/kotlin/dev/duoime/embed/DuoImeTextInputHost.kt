// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import android.view.inputmethod.EditorInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.KeyboardPanel
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal const val DEFAULT_SELECTION_POLL_INTERVAL_MS: Long = 50L
internal const val IDLE_SELECTION_POLL_INTERVAL_MS: Long = 200L

internal data class TextInputSessionBinding(
    val editorContext: EditorContext,
    val sink: EmbedInputConnectionSink
)

/**
 * Pure-JVM testable session driver for [DuoImeTextInputHost]:
 * - When [enabled] is `false`, delegates cleanly to [delegateToNext] (platform IME).
 * - When [enabled] is `true`, binds the intercepted [EmbedInputConnectionSink] and [EditorContext]
 *   onto [state], sets `isInputSessionActive = true`, runs a dormant-while-idle selection monitor
 *   while composing, suspends until cancelled, and always cancels the monitor before flushing
 *   composing text + detaching the sink in `finally`.
 */
@Suppress("LongParameterList")
internal suspend fun interceptDuoTextInputSession(
    enabled: Boolean,
    state: DuoImeState,
    createBinding: () -> TextInputSessionBinding,
    delegateToNext: suspend () -> Nothing,
    selectionPollIntervalMs: Long = DEFAULT_SELECTION_POLL_INTERVAL_MS,
    observeIdleSelection: Boolean = false
): Nothing {
    if (!enabled) {
        delegateToNext()
    }
    val binding = createBinding()
    state.attachSessionSink(sink = binding.sink, context = binding.editorContext)
    try {
        coroutineScope {
            val monitorJob = launch {
                monitorSessionSelectionWhileComposing(
                    state = state,
                    sink = binding.sink,
                    pollIntervalMs = selectionPollIntervalMs,
                    observeIdleSelection = observeIdleSelection
                )
            }
            try {
                awaitCancellation()
            } finally {
                monitorJob.cancel()
            }
        }
    } finally {
        binding.sink.finishComposingOnDisconnect()
        state.detachSessionSink(binding.sink)
    }
}

private fun shouldObserveSessionSelection(
    uiState: KeyboardUiState,
    sink: EmbedInputConnectionSink,
    observeIdleSelection: Boolean
): Boolean {
    if (uiState.snapshot.isComposing || sink.hasActiveComposing) return true
    if (!observeIdleSelection || !sink.capabilities.composing) return false
    val derived = uiState.derived
    if (uiState.snapshot.candidates.isNotEmpty() && uiState.snapshot.highlightedIndex < 0) return true
    return derived.activeMode != InputMode.ENGLISH &&
        derived.panel == KeyboardPanel.PRIMARY &&
        !derived.drawerOpen &&
        !uiState.prefs.incognito &&
        !uiState.editorContext.incognito &&
        !uiState.editorContext.isPassword &&
        derived.fieldKind != FieldKind.PASSWORD &&
        derived.fieldKind != FieldKind.TERMINAL
}

private suspend fun monitorSessionSelectionWhileComposing(
    state: DuoImeState,
    sink: EmbedInputConnectionSink,
    pollIntervalMs: Long,
    observeIdleSelection: Boolean
) {
    val activeIntervalMs = pollIntervalMs.coerceAtLeast(1L)
    val idleIntervalMs = maxOf(activeIntervalMs, IDLE_SELECTION_POLL_INTERVAL_MS)
    while (currentCoroutineContext().isActive) {
        state.uiState.first { shouldObserveSessionSelection(it, sink, observeIdleSelection) }
        while (currentCoroutineContext().isActive &&
            shouldObserveSessionSelection(state.uiState.value, sink, observeIdleSelection)
        ) {
            val isComposing = state.uiState.value.snapshot.isComposing || sink.hasActiveComposing
            delay(if (isComposing) activeIntervalMs else idleIntervalMs)
            state.syncSessionSelectionIfComposing()
        }
    }
}

/**
 * Intercepts Compose text-field input sessions within [content] and routes them directly into
 * [state]'s embedded [KeyboardController] without invoking the Android system IME.
 *
 * Because this composable delegates directly to [InterceptPlatformTextInput], it is a non-layout
 * wrapper and intentionally has no `modifier` parameter; apply layout modifiers (such as
 * `Modifier.weight(1f)`) on a surrounding container like `Box` or on the inner text field.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
public fun DuoImeTextInputHost(state: DuoImeState, enabled: Boolean = true, content: @Composable () -> Unit) {
    val interceptor = remember(state, enabled) {
        PlatformTextInputInterceptor { request, nextHandler ->
            interceptDuoTextInputSession(
                enabled = enabled,
                state = state,
                createBinding = {
                    val editorInfo = EditorInfo()
                    val inputConnection = request.createInputConnection(editorInfo)
                    val capabilities = EmbedEditorInfoMapper.resolveSinkCapabilities(editorInfo)
                    val context = EmbedEditorInfoMapper.fromEditorInfo(editorInfo, userIncognito = false)
                    val sink = EmbedInputConnectionSink(inputConnection, capabilities, editorInfo).apply {
                        seedInitialSelection(
                            initialSelStart = editorInfo.initialSelStart,
                            initialSelEnd = editorInfo.initialSelEnd
                        )
                    }
                    TextInputSessionBinding(
                        editorContext = context,
                        sink = sink
                    )
                },
                delegateToNext = { nextHandler.startInputMethod(request) },
                observeIdleSelection = true
            )
        }
    }
    InterceptPlatformTextInput(
        interceptor = interceptor,
        content = content
    )
}
