// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import dev.duoime.core.engine.InputSink
import dev.duoime.core.model.CandidateNavAction
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.GamepadKeymap
import dev.duoime.core.model.HostModifiers
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Hoisted, Compose-friendly state holder pairing a [KeyboardController] with active embedded
 * text-input session tracking (`isInputSessionActive`) for [DuoImeTextInputHost] and
 * [DuoImeKeyboard].
 */
@Stable
public class DuoImeState(public val controller: KeyboardController) {
    private val _isInputSessionActive = MutableStateFlow(false)
    private val activeSinkRef = AtomicReference<InputSink?>(null)

    @Volatile
    private var externalResetPending: Boolean = false

    public val uiState: StateFlow<KeyboardUiState>
        get() = controller.uiState

    public val isSelectionActive: StateFlow<Boolean>
        get() = controller.isSelectionActive

    public val isInputSessionActive: StateFlow<Boolean> = _isInputSessionActive.asStateFlow()

    public fun dispatchNav(action: CandidateNavAction, onPassThrough: () -> Unit = {}) {
        controller.dispatchNav(action, onPassThrough)
    }

    public fun dispatchGamepadKey(keyCode: Int, keymap: GamepadKeymap? = null, onPassThrough: () -> Unit = {}) {
        controller.dispatchGamepadKey(keyCode, keymap, onPassThrough)
    }

    public fun setGamepadKeymap(keymap: GamepadKeymap) {
        controller.setGamepadKeymap(keymap)
    }

    public fun setHostModifiers(
        ctrl: Boolean = false,
        alt: Boolean = false,
        shift: Boolean = false,
        meta: Boolean = false
    ) {
        controller.setHostModifiers(ctrl = ctrl, alt = alt, shift = shift, meta = meta)
    }

    public fun setHostModifiers(modifiers: HostModifiers) {
        controller.setHostModifiers(modifiers)
    }

    public fun updatePosture(postureKey: String?, rememberedScheme: ChineseScheme? = null) {
        controller.updatePosture(postureKey, rememberedScheme)
    }

    internal val activeSink: InputSink?
        get() = activeSinkRef.get()

    internal fun attachSessionSink(sink: InputSink, context: EditorContext, restarting: Boolean = false) {
        externalResetPending = false
        activeSinkRef.set(sink)
        controller.attachSink(sink)
        controller.updateEditorContext(context, restarting = restarting)
        _isInputSessionActive.value = true
    }

    internal fun detachSessionSink(sink: InputSink) {
        if (activeSinkRef.compareAndSet(sink, null)) {
            externalResetPending = false
            controller.detachSink(sink)
            controller.reset()
            _isInputSessionActive.value = false
        }
    }

    internal fun clearExternalResetPending() {
        externalResetPending = false
    }

    /**
     * Checks the bound [EmbedInputConnectionSink] for external cursor/selection changes while
     * composing and resets [controller] immediately on divergence.
     *
     * Gated on `sink.hasActiveComposing` so the transient window right after `commitText` /
     * `setComposing(null)` (before `_uiState` publishes `isComposing = false`) never false-resets,
     * while [externalResetPending] keeps paired click callbacks (e.g. `onKeyPressDown` +
     * `onSelectSyllable`) consistently suppressed until the queued `controller.reset()` settles or
     * a fresh non-syllable key starts new input.
     */
    internal fun syncSessionSelectionIfComposing(): Boolean {
        val sink = activeSinkRef.get() as? EmbedInputConnectionSink ?: return false
        val uiState = controller.uiState.value
        val uiComposing = uiState.snapshot.isComposing
        val sinkComposing = sink.hasActiveComposing
        if (!uiComposing && !sinkComposing) {
            return syncIdleSelection(sink, uiState)
        }
        if (sinkComposing) {
            externalResetPending = false
        } else if (externalResetPending) {
            return true
        } else {
            sink.syncExternalSelection(isComposing = false)
            return false
        }
        if (sink.syncExternalSelection(isComposing = true)) {
            externalResetPending = true
            controller.reset()
            return true
        }
        return false
    }

    private fun syncIdleSelection(sink: EmbedInputConnectionSink, uiState: KeyboardUiState): Boolean {
        val hasPassiveSuggestions = !uiState.snapshot.isComposing &&
            uiState.snapshot.highlightedIndex < 0 &&
            uiState.snapshot.candidates.isNotEmpty()
        if (hasPassiveSuggestions) {
            if (externalResetPending) return true
            if (sink.syncExternalSelection(isComposing = true)) {
                externalResetPending = true
                controller.onExternalSelectionChanged { externalResetPending = false }
                return true
            }
            return false
        }
        externalResetPending = false
        if (sink.syncExternalSelection(isComposing = true)) {
            controller.onExternalSelectionChanged(onSettled = null)
        }
        return false
    }

    public fun close() {
        externalResetPending = false
        val sink = activeSinkRef.getAndSet(null)
        (sink as? EmbedInputConnectionSink)?.finishComposingOnDisconnect()
        if (sink != null) {
            controller.detachSink(sink)
        }
        _isInputSessionActive.value = false
        controller.close()
    }
}

/**
 * Builds a forwarding [KeyboardHostCallbacks] delegate reading live lambdas from [provider],
 * ensuring every callback (including clipboard pin/delete/clear and direct-paste hooks) tracks
 * recomposed host lambdas without recreating [KeyboardController].
 */
internal fun createForwardingHostCallbacks(provider: () -> KeyboardHostCallbacks): KeyboardHostCallbacks =
    KeyboardHostCallbacks(
        onSwapScreenRequested = { provider().onSwapScreenRequested() },
        onSwitchImeRequested = { provider().onSwitchImeRequested() },
        onDismissRequested = { provider().onDismissRequested() },
        onHeightFractionChanged = { fraction -> provider().onHeightFractionChanged(fraction) },
        onPrefsChanged = { prefs -> provider().onPrefsChanged(prefs) },
        onFeedbackKey = { key -> provider().onFeedbackKey(key) },
        onRepeatFeedbackKey = { key -> provider().onRepeatFeedbackKey(key) },
        onFlickArmed = { key -> provider().onFlickArmed(key) },
        shouldStartAsciiLatch = { text -> provider().shouldStartAsciiLatch(text) },
        onPostureSchemeChanged = { postureKey, scheme ->
            provider().onPostureSchemeChanged(postureKey, scheme)
        },
        onSymbolUsed = { symbol -> provider().onSymbolUsed(symbol) },
        onToggleClipboardPin = { id -> provider().onToggleClipboardPin(id) },
        onDeleteClipboardEntry = { id -> provider().onDeleteClipboardEntry(id) },
        onClearClipboard = { includePinned -> provider().onClearClipboard(includePinned) },
        readDirectPasteText = { provider().readDirectPasteText() }
    )

/**
 * Remembers and manages the lifecycle of a [DuoImeState] backed by [KeyboardController], tearing
 * down the actor cleanly when leaving composition.
 *
 * [config] sets the initial actor configuration at first composition, while [hostCallbacks] is
 * forwarded live via [rememberUpdatedState] so recomposing with updated lambdas takes effect
 * immediately without recreating the controller.
 */
@Composable
public fun rememberDuoImeState(
    config: KeyboardControllerConfig = KeyboardControllerConfig(),
    hostCallbacks: KeyboardHostCallbacks = KeyboardHostCallbacks()
): DuoImeState {
    val scope = rememberCoroutineScope()
    val currentHostCallbacks = rememberUpdatedState(hostCallbacks)
    val state = remember(scope) {
        DuoImeState(
            controller = KeyboardController(
                scope = scope,
                config = config,
                hostCallbacks = createForwardingHostCallbacks { currentHostCallbacks.value }
            )
        )
    }
    DisposableEffect(state) {
        onDispose { state.close() }
    }
    return state
}
