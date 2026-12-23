// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import dev.duoime.core.engine.InputSink
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.resolveEffectiveLangKeyPlacement
import dev.duoime.core.policy.DisplayPlacementPolicy
import dev.duoime.core.sketch.SketchMode
import dev.duoime.core.voice.VoiceUiAction
import dev.duoime.engine.lite.LiteEngineMetadata
import dev.duoime.ui.DuoKeyboardCallbacks
import dev.duoime.ui.DuoKeyboardPlaceholder
import dev.duoime.ui.DuoKeyboardSurface
import dev.duoime.ui.DuoKeyboardSurfaceState
import dev.duoime.ui.i18n.ProvideDuoLocale
import dev.duoime.ui.sketch.DuoSketchCallbacks
import dev.duoime.ui.theme.DuoTheme
import dev.duoime.ui.theme.DuoThemePreset

/**
 * Public embed metadata for `:duoime-embed`.
 */
public object DuoImeEmbed {
    public val defaultEngineId: String = LiteEngineMetadata.ENGINE_ID
}

/**
 * Capability-driven Jetpack Compose embed entry point shared by `:app` (system IME) and
 * third-party Compose apps. Renders pure Compose Foundation + [DuoTheme] (zero Material 3).
 */
@Suppress("LongParameterList")
@Composable
public fun DuoImeKeyboard(
    controller: KeyboardController,
    sink: InputSink,
    modifier: Modifier = Modifier,
    chromePolicy: ChromePolicy = ChromePolicy.EMBED_DEFAULT,
    hostChrome: HostChrome = HostChrome.NONE,
    hostAccessorySlot: (@Composable () -> Unit)? = null
) {
    DisposableEffect(controller, sink) {
        controller.attachSink(sink)
        onDispose {
            (sink as? EmbedInputConnectionSink)?.finishComposingOnDisconnect()
            controller.detachSink(sink)
        }
    }
    DuoImeKeyboardContent(
        controller = controller,
        chromePolicy = chromePolicy,
        hostChrome = hostChrome,
        modifier = modifier,
        hostAccessorySlot = hostAccessorySlot
    )
}

/**
 * Capability-driven Jetpack Compose embed entry point backed by [DuoImeState] (pairs seamlessly
 * with [DuoImeTextInputHost] when [sink] is omitted, or accepts an explicit custom [sink]).
 */
@Suppress("LongParameterList")
@Composable
public fun DuoImeKeyboard(
    state: DuoImeState,
    modifier: Modifier = Modifier,
    sink: InputSink? = null,
    chromePolicy: ChromePolicy = ChromePolicy.EMBED_DEFAULT,
    hostChrome: HostChrome = HostChrome.NONE,
    hostAccessorySlot: (@Composable () -> Unit)? = null
) {
    if (sink != null) {
        DisposableEffect(state.controller, sink) {
            state.controller.attachSink(sink)
            onDispose {
                (sink as? EmbedInputConnectionSink)?.finishComposingOnDisconnect()
                state.controller.detachSink(sink)
            }
        }
    }
    val preDispatch = remember(state) {
        SessionPreDispatch(
            syncIfComposing = state::syncSessionSelectionIfComposing,
            onNewInputAction = state::clearExternalResetPending
        )
    }
    DuoImeKeyboardContent(
        controller = state.controller,
        chromePolicy = chromePolicy,
        hostChrome = hostChrome,
        modifier = modifier,
        preDispatch = preDispatch,
        hostAccessorySlot = hostAccessorySlot
    )
}

/**
 * Source-compatible Jetpack Compose embed entry point preserving the legacy boolean capability
 * flags and `darkTheme` parameter.
 */
@Suppress("LongParameterList")
@Composable
public fun DuoImeKeyboard(
    controller: KeyboardController,
    sink: InputSink,
    darkTheme: Boolean,
    modifier: Modifier = Modifier,
    canSwapScreen: Boolean = true,
    canSwitchIme: Boolean = true,
    showDismiss: Boolean = true
) {
    val preset = if (darkTheme) DuoThemePreset.DARK else DuoThemePreset.LIGHT
    val chromePolicy = remember(preset) {
        ChromePolicy.APP_DEFAULT.copy(themePreset = preset)
    }
    val hostChrome = remember(controller, canSwapScreen, canSwitchIme, showDismiss) {
        HostChrome(
            onSwapScreen = if (canSwapScreen) {
                { controller.dispatchKeyAction(KeyAction.SwapScreen) }
            } else {
                null
            },
            onSwitchIme = if (canSwitchIme) {
                { controller.dispatchKeyAction(KeyAction.SwitchIme) }
            } else {
                null
            },
            onDismiss = if (showDismiss) {
                { controller.dispatchKeyAction(KeyAction.Dismiss) }
            } else {
                null
            }
        )
    }
    DuoImeKeyboard(
        controller = controller,
        sink = sink,
        modifier = modifier,
        chromePolicy = chromePolicy,
        hostChrome = hostChrome
    )
}

@Immutable
internal data class SessionPreDispatch(
    val syncIfComposing: () -> Boolean = { false },
    val onNewInputAction: () -> Unit = {}
) {
    companion object {
        val NONE: SessionPreDispatch = SessionPreDispatch()
    }
}

@Suppress("LongParameterList")
@Composable
private fun DuoImeKeyboardContent(
    controller: KeyboardController,
    chromePolicy: ChromePolicy,
    hostChrome: HostChrome,
    modifier: Modifier = Modifier,
    preDispatch: SessionPreDispatch = SessionPreDispatch.NONE,
    hostAccessorySlot: (@Composable () -> Unit)? = null
) {
    val effectiveHostLangPlacement = resolveEffectiveLangKeyPlacement(
        requested = chromePolicy.langKeyPlacement,
        toolbarMode = chromePolicy.toolbarMode
    )
    LaunchedEffect(
        controller,
        effectiveHostLangPlacement,
        chromePolicy.initialSymbolTab,
        chromePolicy.toolbarMode,
        chromePolicy.hostOwnsHeight
    ) {
        controller.updateHostPolicy(
            langKeyPlacement = effectiveHostLangPlacement,
            initialSymbolTab = chromePolicy.initialSymbolTab,
            toolbarMode = chromePolicy.toolbarMode,
            hostOwnsHeight = chromePolicy.hostOwnsHeight
        )
    }

    val state by controller.uiState.collectAsState()
    val prefixEnglishActive by controller.prefixEnglishActive.collectAsState()
    val currentHostChrome = rememberUpdatedState(hostChrome)
    val currentPreDispatch = rememberUpdatedState(preDispatch)
    val callbacks = remember(controller) {
        buildKeyboardCallbacks(
            controller = controller,
            hostChromeState = currentHostChrome,
            preDispatchState = currentPreDispatch
        )
    }

    val hasOpenSettings = hostChrome.onOpenSettings != null
    val hasRequestExport = hostChrome.onRequestSketchExport != null
    val hasPasteBg = hostChrome.onPasteSketchBackground != null
    val hasPickBg = hostChrome.onPickSketchBackground != null
    val hasShapeSnapped = hostChrome.onSketchShapeSnapped != null
    val hasExportBytes = hostChrome.onExportSketchPngBytes != null
    val sketchCallbacks = remember(
        hasOpenSettings,
        hasRequestExport,
        hasPasteBg,
        hasPickBg,
        hasShapeSnapped,
        hasExportBytes,
        hostChrome.canCommitSketchImage,
        hostChrome.allowSketchSendFallback,
        hostChrome.sketchHostActions
    ) {
        DuoSketchCallbacks(
            onRequestExport = if (hasRequestExport) {
                { target -> currentHostChrome.value.onRequestSketchExport?.invoke(target) }
            } else {
                null
            },
            onPasteBackground = if (hasPasteBg) {
                { currentHostChrome.value.onPasteSketchBackground?.invoke() }
            } else {
                null
            },
            onPickBackground = if (hasPickBg) {
                { currentHostChrome.value.onPickSketchBackground?.invoke() }
            } else {
                null
            },
            canCommitImage = hostChrome.canCommitSketchImage,
            allowSendFallback = hostChrome.allowSketchSendFallback,
            onOpenHandwritingSettings = if (hasOpenSettings) {
                { currentHostChrome.value.onOpenSettings?.invoke() }
            } else {
                null
            },
            hostActions = hostChrome.sketchHostActions,
            onShapeSnapped = if (hasShapeSnapped) {
                { kind -> currentHostChrome.value.onSketchShapeSnapped?.invoke(kind) }
            } else {
                null
            },
            onExportPngBytes = if (hasExportBytes) {
                { bytes -> currentHostChrome.value.onExportSketchPngBytes?.invoke(bytes) }
            } else {
                null
            }
        )
    }

    val surfaceState = buildSurfaceState(
        state = state,
        chromePolicy = chromePolicy,
        hostChrome = hostChrome,
        effectiveHostLangPlacement = effectiveHostLangPlacement,
        prefixEnglishActive = prefixEnglishActive
    )

    ProvideDuoLocale(locale = chromePolicy.uiLocale) {
        DuoTheme(
            preset = chromePolicy.themePreset,
            colors = chromePolicy.resolvedColors(),
            dimensions = chromePolicy.resolvedDimensions(),
            sketchPalette = chromePolicy.resolvedSketchPalette()
        ) {
            DuoKeyboardSurface(
                state = surfaceState,
                callbacks = callbacks,
                sketchBoardState = controller.activeSketchBoardState(state.derived.sketchMode),
                sketchCallbacks = sketchCallbacks,
                modifier = modifier,
                hostAccessorySlot = hostAccessorySlot
            )
        }
    }
}

internal fun buildSurfaceState(
    state: KeyboardUiState,
    chromePolicy: ChromePolicy,
    hostChrome: HostChrome,
    effectiveHostLangPlacement: dev.duoime.core.model.LangKeyPlacement,
    prefixEnglishActive: Boolean = false
): DuoKeyboardSurfaceState {
    val derived = state.derived
    val surfaceLangPlacement = resolveEffectiveLangKeyPlacement(
        requested = derived.langKeyPlacement ?: effectiveHostLangPlacement,
        toolbarMode = chromePolicy.toolbarMode
    )
    return DuoKeyboardSurfaceState(
        snapshot = state.snapshot,
        layout = state.activeLayout,
        isReady = state.isEngineReady,
        heightFraction = if (chromePolicy.hostOwnsHeight) {
            DisplayPlacementPolicy.DEFAULT_HEIGHT_FRACTION
        } else {
            state.heightFraction
        },
        isOverlayMode = state.isOverlayMode,
        extensionButtons = state.editorContext.extension?.toolbarButtons.orEmpty(),
        engineIssueTag = state.engineIssue?.tag,
        canToggleLanguage = derived.canToggleLanguage,
        activeChineseScheme = derived.effectiveChineseScheme,
        effectiveLanguage = derived.effectiveLanguage,
        activePanel = derived.panel,
        panelLocked = derived.panelLocked,
        symbolTab = derived.symbolTab,
        fieldKind = derived.fieldKind,
        drawerOpen = derived.drawerOpen,
        candidatesExpanded = derived.candidatesExpanded,
        includeNumberRow = derived.includeNumberRow,
        reverseFlickDirection = derived.reverseFlickDirection,
        canSwapScreen = hostChrome.canSwapScreen,
        canSwitchIme = hostChrome.canSwitchIme,
        showDismiss = hostChrome.showDismiss,
        candidatePaging = chromePolicy.resolvedCandidatePaging(derived.candidatePaging),
        windowCandidates = state.windowCandidates,
        hasMoreWindowCandidates = state.hasMoreWindowCandidates,
        toolbarPins = chromePolicy.resolvedPins(),
        toolbarMode = chromePolicy.toolbarMode,
        langKeyPlacement = surfaceLangPlacement,
        isIncognito = derived.effectiveIncognito,
        canToggleIncognito = derived.canToggleIncognito,
        clipboardState = state.clipboardState,
        canUseClipboard = hostChrome.canUseClipboard,
        sketchMode = derived.sketchMode,
        sketchExpanded = derived.sketchExpanded,
        handwritingStatus = state.handwritingStatus,
        canUseVoice = hostChrome.canUseVoice,
        voiceState = hostChrome.voiceState,
        canInsertNewline = state.editorContext.supportsNewline(derived.fieldKind),
        enterBehavior = state.editorContext.resolveEnterBehavior(),
        hostOwnsHeight = chromePolicy.hostOwnsHeight,
        sketchInputEnabled = if (derived.sketchMode == SketchMode.WHITEBOARD) hostChrome.sketchInputEnabled else true,
        accessoryButtons = state.editorContext.extension?.accessoryButtons.orEmpty(),
        showHostAccessoryBar = derived.showHostAccessoryBar,
        extensionModifiers = state.extensionModifiers,
        brakedHoldToken = state.brakedHoldToken,
        einkKeycapStampMs = chromePolicy.resolvedEinkKeycapStampMs(derived.einkKeycapStampMs),
        asciiLatchActive = state.asciiLatchActive,
        symbolUsageCounts = state.symbolUsageCounts,
        chordModifierActive = mergeEffectiveModifiers(state.hostModifiers, state.extensionModifiers).hasChordModifier ||
            prefixEnglishActive,
        hapticEnabled = hostChrome.hapticEnabled,
        canToggleHaptic = hostChrome.canToggleHaptic,
        soundEnabled = hostChrome.soundEnabled,
        canToggleSound = hostChrome.canToggleSound,
        compactHardwareStrip = chromePolicy.compactHardwareStrip,
        recentEmojis = state.recentEmojis,
        recentKaomoji = state.recentKaomoji
    )
}

internal fun buildKeyboardCallbacks(
    controller: KeyboardController,
    hostChromeState: State<HostChrome>,
    preDispatchState: State<SessionPreDispatch>
): DuoKeyboardCallbacks = DuoKeyboardCallbacks(
    onKeyAction = { action ->
        dispatchKeyActionWithSync(
            controller = controller,
            hostChrome = hostChromeState.value,
            preDispatch = preDispatchState.value,
            action = action
        )
    },
    onSelectCandidate = { index ->
        if (!preDispatchState.value.syncIfComposing()) {
            controller.selectCandidate(index)
        }
    },
    onSelectSyllable = { index ->
        if (!preDispatchState.value.syncIfComposing()) {
            controller.selectSyllable(index)
        }
    },
    onUnlockSyllablesFrom = { fromIndex ->
        if (!preDispatchState.value.syncIfComposing()) {
            controller.unlockSyllablesFrom(fromIndex)
        }
    },
    onPage = { forward ->
        if (!preDispatchState.value.syncIfComposing()) {
            controller.pageCandidates(forward)
        }
    },
    onExtensionButton = { button ->
        val handler = hostChromeState.value.onExtensionButton
        if (handler != null) {
            handler(button)
        } else {
            val preDispatch = preDispatchState.value
            preDispatch.syncIfComposing()
            preDispatch.onNewInputAction()
            controller.dispatchExtensionButton(button)
        }
    },
    onExtensionButtonLongPress = { button ->
        val handler = hostChromeState.value.onExtensionButtonLongPress
        if (handler != null) {
            handler(button)
        } else {
            val preDispatch = preDispatchState.value
            preDispatch.syncIfComposing()
            preDispatch.onNewInputAction()
            controller.dispatchExtensionButton(button, longPress = true)
        }
    },
    onKeyPressDown = { feedbackKey ->
        val suppressFeedback =
            isSyllableAction(feedbackKey.action) && preDispatchState.value.syncIfComposing()
        if (!suppressFeedback) {
            controller.onKeyPressDown(feedbackKey)
        }
    },
    onKeyRepeat = controller::onKeyRepeat,
    onFlickArmed = controller::onFlickArmed,
    onDismissEngineError = controller::dismissEngineError,
    onSelectWindowCandidate = { globalIndex ->
        if (!preDispatchState.value.syncIfComposing()) {
            controller.selectWindowCandidate(globalIndex)
        }
    },
    onLoadMoreCandidates = {
        if (!preDispatchState.value.syncIfComposing()) {
            controller.loadMoreCandidates()
        }
    },
    onVoiceAction = { voiceAction ->
        hostChromeState.value.onVoiceEvent?.invoke(voiceAction)
    },
    onBeginKeyHold = controller::beginKeyHold,
    onEndKeyHold = controller::endKeyHold,
    onBeginShiftHold = controller::beginShiftHold,
    onEndShiftHold = controller::endShiftHold
)

private fun isSyllableAction(action: KeyAction): Boolean =
    action is KeyAction.SelectSyllable || action is KeyAction.UnlockSyllablesFrom

private fun isVoiceBufferedTypingAction(action: KeyAction): Boolean = when (action) {
    is KeyAction.Text,
    is KeyAction.Code,
    is KeyAction.Engine,
    KeyAction.Space,
    KeyAction.Shift,
    is KeyAction.CommitPanelSymbol,
    is KeyAction.CommitClipboardEntry,
    KeyAction.PasteLatestClipboard -> true
    else -> false
}

internal fun tryInterceptKeyDuringVoice(hostChrome: HostChrome, action: KeyAction): Boolean {
    val onVoiceEvent = hostChrome.onVoiceEvent ?: return false
    val voiceState = hostChrome.voiceState
    if (voiceState.isBusy) {
        return when {
            action == KeyAction.Enter -> {
                onVoiceEvent(VoiceUiAction.SubmitEnter)
                true
            }
            action == KeyAction.Newline -> {
                onVoiceEvent(VoiceUiAction.SubmitNewline)
                true
            }
            action == KeyAction.Backspace -> {
                onVoiceEvent(VoiceUiAction.Cancel)
                true
            }
            isVoiceBufferedTypingAction(action) -> {
                onVoiceEvent(VoiceUiAction.BufferKeyWhileBusy(action))
                true
            }
            else -> false
        }
    }
    if (voiceState.showsInlineStrip &&
        (isVoiceBufferedTypingAction(action) || action == KeyAction.Enter || action == KeyAction.Newline || action == KeyAction.Backspace)
    ) {
        onVoiceEvent(VoiceUiAction.ClearUndoBanner)
    }
    return false
}

private fun dispatchKeyActionWithSync(
    controller: KeyboardController,
    hostChrome: HostChrome,
    preDispatch: SessionPreDispatch,
    action: KeyAction
) {
    if (tryInterceptKeyDuringVoice(hostChrome, action)) {
        return
    }
    when (action) {
        KeyAction.SwapScreen -> hostChrome.onSwapScreen?.invoke()
        KeyAction.SwitchIme -> hostChrome.onSwitchIme?.invoke()
        KeyAction.Dismiss -> hostChrome.onDismiss?.invoke()
        KeyAction.ToggleHaptic -> hostChrome.onToggleHaptic?.invoke()
        KeyAction.ToggleSound -> hostChrome.onToggleSound?.invoke()
        else -> {
            val reset = preDispatch.syncIfComposing()
            if (!isSyllableAction(action)) {
                preDispatch.onNewInputAction()
                controller.dispatchKeyAction(action)
            } else if (!reset) {
                controller.dispatchKeyAction(action)
            }
        }
    }
}

/**
 * Lightweight status banner host kept for bootstrap launcher screens until M1-5 onboarding lands.
 */
@Composable
public fun DuoImeEmbedHost(modifier: Modifier = Modifier, darkTheme: Boolean = true) {
    DuoTheme(darkTheme = darkTheme) {
        DuoKeyboardPlaceholder(
            statusLabel = "DuoIME Embed Ready (${DuoImeEmbed.defaultEngineId})",
            modifier = modifier
        )
    }
}
