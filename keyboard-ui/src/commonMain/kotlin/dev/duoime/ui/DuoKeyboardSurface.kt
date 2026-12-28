// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import dev.duoime.core.handwriting.HandwritingStatus
import dev.duoime.core.layout.BuiltInLayouts
import dev.duoime.core.layout.LayoutSpec
import dev.duoime.core.layout.resolveT9DynamicRailSymbols
import dev.duoime.core.model.CandidatePaging
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.ClipboardState
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.EnterBehavior
import dev.duoime.core.model.ExtensionModifierState
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.FeedbackKeyBounds
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.core.model.LangKeyPlacement
import dev.duoime.core.model.Language
import dev.duoime.core.model.QuickPin
import dev.duoime.core.model.SymbolTabId
import dev.duoime.core.model.ToolbarMode
import dev.duoime.core.model.WindowCandidateItem
import dev.duoime.core.protocol.ExtensionToolbarButton
import dev.duoime.core.sketch.SketchMode
import dev.duoime.core.voice.VoicePanelState
import dev.duoime.core.voice.VoicePhase
import dev.duoime.core.voice.VoiceUiAction
import dev.duoime.ui.bar.CandidateBar
import dev.duoime.ui.bar.CandidateBarCallbacks
import dev.duoime.ui.bar.CandidateBarState
import dev.duoime.ui.bar.DEFAULT_TOOLBAR_PINS
import dev.duoime.ui.bar.DuoHostAccessoryBar
import dev.duoime.ui.bar.DuoHostAccessoryBarCallbacks
import dev.duoime.ui.bar.DuoHostAccessoryBarState
import dev.duoime.ui.bar.DuoToolbar
import dev.duoime.ui.bar.DuoToolbarState
import dev.duoime.ui.bar.SplitCandidateToolbarRow
import dev.duoime.ui.bar.hasSplitCandidateControls
import dev.duoime.ui.bar.planSplitCandidateTrailingToolbar
import dev.duoime.ui.bar.resolveFittedToolbarPins
import dev.duoime.ui.grid.KeyGrid
import dev.duoime.ui.grid.KeyGridGeometry
import dev.duoime.ui.grid.OrderedKeyDispatcher
import dev.duoime.ui.grid.T9LeftRail
import dev.duoime.ui.grid.T9LeftRailState
import dev.duoime.ui.panel.DuoCandidatePanel
import dev.duoime.ui.panel.DuoCandidatePanelCallbacks
import dev.duoime.ui.panel.DuoCandidatePanelState
import dev.duoime.ui.panel.DuoClipboardPanel
import dev.duoime.ui.panel.DuoClipboardPanelState
import dev.duoime.ui.panel.DuoQuickDrawer
import dev.duoime.ui.panel.DuoQuickDrawerState
import dev.duoime.ui.panel.DuoSymbolPanel
import dev.duoime.ui.panel.DuoSymbolPanelState
import dev.duoime.ui.sketch.DuoSketchCallbacks
import dev.duoime.ui.sketch.DuoSketchPanel
import dev.duoime.ui.sketch.DuoSketchPanelState
import dev.duoime.ui.sketch.SketchBoardState
import dev.duoime.ui.theme.DuoDefaultDimensions
import dev.duoime.ui.theme.DuoDimensionTokens
import dev.duoime.ui.theme.DuoThemePreset
import dev.duoime.ui.theme.LocalDuoColors
import dev.duoime.ui.theme.LocalDuoDimensions
import dev.duoime.ui.theme.LocalDuoThemePreset
import dev.duoime.ui.theme.resolveAdaptiveDimensions
import dev.duoime.ui.theme.surfaceBackground
import dev.duoime.ui.voice.DuoInlineVoiceStrip
import kotlin.math.roundToInt

/**
 * Immutable render state passed into [DuoKeyboardSurface].
 */
@Immutable
public data class DuoKeyboardSurfaceState(
    public val snapshot: EngineSnapshot,
    public val layout: LayoutSpec,
    public val isReady: Boolean,
    public val heightFraction: Float,
    public val isOverlayMode: Boolean,
    public val extensionButtons: List<ExtensionToolbarButton> = emptyList(),
    public val engineIssueTag: String? = null,
    public val canToggleLanguage: Boolean = true,
    public val activeChineseScheme: ChineseScheme = ChineseScheme.PINYIN_26,
    public val effectiveLanguage: Language = Language.CHINESE,
    public val activePanel: KeyboardPanel = layout.panel,
    public val panelLocked: Boolean = false,
    public val symbolTab: SymbolTabId = SymbolTabId.COMMON,
    public val fieldKind: FieldKind = FieldKind.TEXT,
    public val drawerOpen: Boolean = false,
    public val candidatesExpanded: Boolean = false,
    public val includeNumberRow: Boolean = false,
    public val reverseFlickDirection: Boolean = false,
    public val canSwapScreen: Boolean = true,
    public val canSwitchIme: Boolean = true,
    public val showDismiss: Boolean = true,
    public val candidatePaging: CandidatePaging = CandidatePaging.SCROLL,
    public val windowCandidates: List<WindowCandidateItem> = emptyList(),
    public val hasMoreWindowCandidates: Boolean = false,
    public val toolbarPins: List<QuickPin> = DEFAULT_SURFACE_TOOLBAR_PINS,
    public val toolbarMode: ToolbarMode = ToolbarMode.FULL,
    public val langKeyPlacement: LangKeyPlacement = LangKeyPlacement.TOOLBAR,
    public val isIncognito: Boolean = false,
    public val canToggleIncognito: Boolean = true,
    public val clipboardState: ClipboardState = ClipboardState(),
    public val canUseClipboard: Boolean = false,
    public val sketchMode: SketchMode = SketchMode.HANDWRITING,
    public val sketchExpanded: Boolean = false,
    public val handwritingStatus: HandwritingStatus = HandwritingStatus.READY,
    public val canUseVoice: Boolean = false,
    public val voiceState: VoicePanelState = VoicePanelState.UNAVAILABLE,
    public val canInsertNewline: Boolean = true,
    public val enterBehavior: EnterBehavior = EnterBehavior.Newline,
    public val hostOwnsHeight: Boolean = false,
    public val sketchInputEnabled: Boolean = true,
    public val accessoryButtons: List<ExtensionToolbarButton> = emptyList(),
    public val showHostAccessoryBar: Boolean = true,
    public val extensionModifiers: ExtensionModifierState = ExtensionModifierState.NONE,
    public val brakedHoldToken: Long? = null,
    public val einkKeycapStampMs: Long = KeyboardPrefs.DEFAULT_EINK_KEYCAP_STAMP_MS,
    public val asciiLatchActive: Boolean = false,
    public val symbolUsageCounts: Map<String, Int> = emptyMap(),
    public val chordModifierActive: Boolean = false,
    public val hapticEnabled: Boolean = true,
    public val canToggleHaptic: Boolean = false,
    public val soundEnabled: Boolean = false,
    public val canToggleSound: Boolean = false,
    public val compactHardwareStrip: Boolean = false,
    public val recentEmojis: List<String> = emptyList(),
    public val recentKaomoji: List<String> = emptyList()
) {
    public companion object {
        public val DEFAULT_SURFACE_TOOLBAR_PINS: List<QuickPin> = DEFAULT_TOOLBAR_PINS
    }
}

/**
 * Lightweight mutable holder updated inside `onGloballyPositioned` without triggering Compose
 * recomposition so non-grid buttons can attach exact window bounds to [FeedbackKey] callbacks.
 */
internal class FeedbackBoundsHolder {
    var bounds: FeedbackKeyBounds? = null
}

internal fun LayoutCoordinates.toFeedbackKeyBounds(): FeedbackKeyBounds? {
    if (!isAttached) return null
    val rect = boundsInWindow()
    if (!rect.left.isFinite() || !rect.top.isFinite() || rect.width <= 0f || rect.height <= 0f) {
        return null
    }
    return FeedbackKeyBounds(
        leftPx = rect.left,
        topPx = rect.top,
        rightPx = rect.right,
        bottomPx = rect.bottom
    )
}

/**
 * Pure-JVM locked reference row count for adaptive header sizing so `toolbarHeight`,
 * `candidateBarHeight`, and the header divider never jump when switching across 5-row QWERTY,
 * 4-row T9, 5×4 Numpad, Symbol Panel, or Quick Drawer under equal [includeNumberRow].
 */
internal fun resolveHeaderReferenceRowCount(includeNumberRow: Boolean): Int = if (includeNumberRow) 5 else 4

/**
 * Pure-JVM adaptive dimension resolution shared by [DuoKeyboardSurface] and unit tests.
 * Uses [resolveHeaderReferenceRowCount] so `toolbarHeight` and `candidateBarHeight` stay
 * locked across 5-row QWERTY, 4-row T9, 5×4 Numpad, Symbol Panel, and Quick Drawer.
 */
internal fun DuoKeyboardSurfaceState.resolveSurfaceDimensions(
    availableHeightDp: Float,
    base: DuoDimensionTokens = DuoDefaultDimensions,
    hasAccessoryBar: Boolean = false
): DuoDimensionTokens = resolveAdaptiveDimensions(
    availableHeightDp = availableHeightDp.coerceAtLeast(1f),
    keyRowCount = resolveHeaderReferenceRowCount(includeNumberRow),
    hasSyllableRail = false,
    base = base,
    hasHeader = resolveHeaderSlotMode() != HeaderSlotMode.NONE,
    hasAccessoryBar = hasAccessoryBar
)

/**
 * Pure-JVM resolved header slot visibility for [DuoKeyboardSurface].
 */
internal enum class HeaderSlotMode {
    NONE,
    TOOLBAR,
    CANDIDATES,
    SPLIT_CANDIDATES,
    VOICE
}

private fun DuoKeyboardSurfaceState.hasHeaderCandidates(): Boolean {
    if (activePanel == KeyboardPanel.SKETCH && sketchMode == SketchMode.WHITEBOARD) return false
    return snapshot.isComposing || snapshot.candidates.isNotEmpty() || asciiLatchActive
}

internal fun DuoKeyboardSurfaceState.isEnglishOrAsciiHeaderCandidates(): Boolean =
    activePanel == KeyboardPanel.PRIMARY &&
        !snapshot.isComposing &&
        !showsExpandedCandidates() &&
        (snapshot.mode == InputMode.ENGLISH || effectiveLanguage == Language.ENGLISH || asciiLatchActive)

internal fun DuoKeyboardSurfaceState.resolveHeaderSlotMode(): HeaderSlotMode {
    val hasCandidates = hasHeaderCandidates()
    return when (toolbarMode) {
        ToolbarMode.NONE -> HeaderSlotMode.NONE
        ToolbarMode.CANDIDATE_ONLY -> if (hasCandidates) HeaderSlotMode.CANDIDATES else HeaderSlotMode.NONE
        ToolbarMode.FULL -> when {
            !drawerOpen && canUseVoice && voiceState.showsInlineStrip -> HeaderSlotMode.VOICE
            !drawerOpen && hasCandidates -> if (
                isEnglishOrAsciiHeaderCandidates() && toToolbarState().hasSplitCandidateControls()
            ) {
                HeaderSlotMode.SPLIT_CANDIDATES
            } else {
                HeaderSlotMode.CANDIDATES
            }
            else -> HeaderSlotMode.TOOLBAR
        }
    }
}

/**
 * Pure-JVM predicate controlling the floating top-edge voice overlay used in `CANDIDATE_ONLY` and
 * `NONE` toolbar modes so `KeyGrid` never resizes mid-touch during spacebar push-to-talk.
 */
internal fun DuoKeyboardSurfaceState.showsFloatingVoiceOverlay(): Boolean =
    toolbarMode != ToolbarMode.FULL && !drawerOpen && canUseVoice && voiceState.showsInlineStrip

internal fun DuoKeyboardSurfaceState.isSpacebarVoiceEligible(): Boolean = canUseVoice &&
    !voiceState.isLockedOut &&
    !voiceState.isBusy &&
    !snapshot.isComposing &&
    !effectiveChordModifierActive() &&
    activePanel == KeyboardPanel.PRIMARY &&
    !drawerOpen

internal fun DuoKeyboardSurfaceState.showsSpacebarVoiceHint(): Boolean =
    canUseVoice && !voiceState.isLockedOut && activePanel == KeyboardPanel.PRIMARY

/**
 * Pure-JVM mapping from [DuoKeyboardSurfaceState] to [DuoToolbarState], shared by
 * [DuoKeyboardSurface] and invariant tests to prevent drift between UI and test state wiring.
 */
internal fun resolveEffectiveToolbarExtensionButtons(
    extensionButtons: List<ExtensionToolbarButton>,
    accessoryButtons: List<ExtensionToolbarButton>
): List<ExtensionToolbarButton> {
    if (accessoryButtons.isEmpty() || extensionButtons.isEmpty()) return extensionButtons
    val accessoryIds = accessoryButtons.mapTo(HashSet(accessoryButtons.size)) { it.id }
    return extensionButtons.filterNot { it.id in accessoryIds }
}

internal fun DuoKeyboardSurfaceState.toToolbarState(): DuoToolbarState = DuoToolbarState(
    activeChineseScheme = activeChineseScheme,
    effectiveLanguage = effectiveLanguage,
    variant = snapshot.variant,
    heightFraction = heightFraction,
    isOverlayMode = isOverlayMode,
    drawerOpen = drawerOpen,
    canToggleLanguage = canToggleLanguage,
    canSwapScreen = canSwapScreen,
    canSwitchIme = canSwitchIme,
    showDismiss = showDismiss,
    includeNumberRow = includeNumberRow,
    pins = toolbarPins,
    extensionButtons = resolveEffectiveToolbarExtensionButtons(extensionButtons, accessoryButtons),
    engineIssueTag = engineIssueTag,
    langKeyPlacement = langKeyPlacement,
    canUseClipboard = canUseClipboard,
    canUseVoice = canUseVoice,
    isVoiceLockedOut = voiceState.isLockedOut,
    isVoiceRecording = voiceState.phase == VoicePhase.RECORDING,
    canOpenVoiceSettings = voiceState.canOpenSettings,
    activePanel = activePanel,
    hostOwnsHeight = hostOwnsHeight,
    extensionModifiers = extensionModifiers
)

internal fun DuoKeyboardSurfaceState.showsExpandedCandidates(): Boolean = !drawerOpen &&
    (
        activePanel == KeyboardPanel.PRIMARY ||
            (activePanel == KeyboardPanel.SKETCH && sketchMode == SketchMode.HANDWRITING)
        ) &&
    candidatesExpanded &&
    !(activePanel == KeyboardPanel.PRIMARY && !snapshot.isComposing && snapshot.highlightedIndex < 0) &&
    (snapshot.isComposing || snapshot.candidates.isNotEmpty())

internal fun DuoKeyboardSurfaceState.showsSurfaceBody(): Boolean = !compactHardwareStrip ||
    drawerOpen ||
    showsExpandedCandidates() ||
    activePanel == KeyboardPanel.SYMBOL ||
    activePanel == KeyboardPanel.CLIPBOARD ||
    activePanel == KeyboardPanel.SKETCH

private fun DuoKeyboardSurfaceState.hasBoundedSurfaceHeight(constraints: Constraints): Boolean =
    showsSurfaceBody() && constraints.hasBoundedHeight

/**
 * Pure-JVM mapping from [DuoKeyboardSurfaceState] to [CandidateBarState], shared by
 * [DuoKeyboardSurface] and invariant tests to prevent drift between UI and test state wiring.
 */
internal fun DuoKeyboardSurfaceState.toCandidateBarState(): CandidateBarState = CandidateBarState(
    snapshot = snapshot,
    windowCandidates = windowCandidates,
    hasMoreWindowCandidates = hasMoreWindowCandidates,
    pagingMode = candidatePaging,
    candidatesExpanded = showsExpandedCandidates(),
    asciiLatchActive = asciiLatchActive,
    showIndexLabels = compactHardwareStrip
)

/**
 * Pure-JVM mapping from [DuoKeyboardSurfaceState] to [DuoQuickDrawerState], shared by
 * [DuoKeyboardSurface] and invariant tests to prevent drift between UI and test state wiring.
 */
internal fun DuoKeyboardSurfaceState.toQuickDrawerState(
    visibleToolbarPins: List<QuickPin> = toolbarPins
): DuoQuickDrawerState = DuoQuickDrawerState(
    activeChineseScheme = activeChineseScheme,
    variant = snapshot.variant,
    includeNumberRow = includeNumberRow,
    heightFraction = heightFraction,
    isOverlayMode = isOverlayMode,
    canToggleLanguage = canToggleLanguage,
    canSwapScreen = canSwapScreen,
    canSwitchIme = canSwitchIme,
    effectiveLanguage = effectiveLanguage,
    langKeyPlacement = langKeyPlacement,
    toolbarPins = visibleToolbarPins,
    toolbarMode = toolbarMode,
    reverseFlickDirection = reverseFlickDirection,
    canUseVoice = canUseVoice,
    hostOwnsHeight = hostOwnsHeight,
    hasHostAccessoryButtons = accessoryButtons.isNotEmpty(),
    showHostAccessoryBar = showHostAccessoryBar,
    hapticEnabled = hapticEnabled,
    canToggleHaptic = canToggleHaptic,
    soundEnabled = soundEnabled,
    canToggleSound = canToggleSound
)

/**
 * Immutable callbacks bundle passed into [DuoKeyboardSurface].
 */
@Immutable
public data class DuoKeyboardCallbacks(
    public val onKeyAction: (KeyAction) -> Unit,
    public val onSelectCandidate: (Int) -> Unit,
    public val onSelectSyllable: (Int) -> Unit,
    public val onPage: (Boolean) -> Unit,
    public val onExtensionButton: (ExtensionToolbarButton) -> Unit = {},
    public val onKeyPressDown: (FeedbackKey) -> Unit = {},
    public val onKeyRepeat: (FeedbackKey) -> Unit = {},
    public val onDismissEngineError: () -> Unit = {},
    public val onSelectWindowCandidate: (Int) -> Unit = onSelectCandidate,
    public val onLoadMoreCandidates: () -> Unit = {},
    public val onUnlockSyllablesFrom: (Int) -> Unit = { onSelectSyllable(-1) },
    public val onVoiceAction: (VoiceUiAction) -> Unit = {},
    public val onExtensionButtonLongPress: (ExtensionToolbarButton) -> Unit = {},
    public val onBeginKeyHold: (Long) -> Unit = {},
    public val onEndKeyHold: (Long) -> Unit = {},
    public val onBeginShiftHold: () -> Unit = {},
    public val onEndShiftHold: (chordUsed: Boolean, cancelled: Boolean) -> Unit = { chordUsed, cancelled ->
        if (!chordUsed && !cancelled) onKeyAction(KeyAction.Shift)
    },
    public val onFlickArmed: (FeedbackKey) -> Unit = {}
)

@Composable
private fun rememberBarrierCallbacks(
    callbacks: DuoKeyboardCallbacks,
    orderedDispatcher: OrderedKeyDispatcher
): DuoKeyboardCallbacks = remember(callbacks, orderedDispatcher) {
    DuoKeyboardCallbacks(
        onKeyAction = { action ->
            orderedDispatcher.flushBuffered()
            callbacks.onKeyAction(action)
        },
        onSelectCandidate = { index ->
            orderedDispatcher.flushBuffered()
            callbacks.onSelectCandidate(index)
        },
        onSelectSyllable = { index ->
            orderedDispatcher.flushBuffered()
            callbacks.onSelectSyllable(index)
        },
        onPage = { forward ->
            orderedDispatcher.flushBuffered()
            callbacks.onPage(forward)
        },
        onExtensionButton = { button ->
            orderedDispatcher.flushBuffered()
            callbacks.onExtensionButton(button)
        },
        onKeyPressDown = callbacks.onKeyPressDown,
        onKeyRepeat = callbacks.onKeyRepeat,
        onDismissEngineError = {
            orderedDispatcher.flushBuffered()
            callbacks.onDismissEngineError()
        },
        onSelectWindowCandidate = { index ->
            orderedDispatcher.flushBuffered()
            callbacks.onSelectWindowCandidate(index)
        },
        onLoadMoreCandidates = {
            orderedDispatcher.flushBuffered()
            callbacks.onLoadMoreCandidates()
        },
        onUnlockSyllablesFrom = { index ->
            orderedDispatcher.flushBuffered()
            callbacks.onUnlockSyllablesFrom(index)
        },
        onVoiceAction = { action ->
            orderedDispatcher.flushBuffered()
            callbacks.onVoiceAction(action)
        },
        onExtensionButtonLongPress = { button ->
            orderedDispatcher.flushBuffered()
            callbacks.onExtensionButtonLongPress(button)
        },
        onBeginKeyHold = callbacks.onBeginKeyHold,
        onEndKeyHold = callbacks.onEndKeyHold,
        onBeginShiftHold = callbacks.onBeginShiftHold,
        onEndShiftHold = callbacks.onEndShiftHold,
        onFlickArmed = callbacks.onFlickArmed
    )
}

/**
 * Pure Compose keyboard root rendering:
 * - A fixed-height header slot swapping slim [DuoToolbar] and streamlined [CandidateBar] in place
 *   (zero vertical shift of the keypad area; zero horizontal syllable rail above the grid).
 * - A single keypad body mounting [DuoQuickDrawer], [DuoSymbolPanel], T9 `KeyGrid` + Col-0
 *   [T9LeftRail] via plain Compose [Layout], or standard [KeyGrid].
 *
 * Depends solely on `:core` models and pure Compose Foundation (zero Material 3).
 */
@Composable
private fun rememberSurfaceOrderedDispatcher(
    state: DuoKeyboardSurfaceState,
    onKeyAction: (KeyAction) -> Unit
): OrderedKeyDispatcher {
    val surfaceScope = rememberCoroutineScope()
    val currentOnKeyAction = rememberUpdatedState(onKeyAction)
    val orderedDispatcher = remember(surfaceScope) {
        OrderedKeyDispatcher(
            scope = surfaceScope,
            onDispatch = { action -> currentOnKeyAction.value(action) }
        )
    }
    DisposableEffect(orderedDispatcher) {
        onDispose { orderedDispatcher.flushBuffered() }
    }
    LaunchedEffect(state.activePanel, state.drawerOpen, state.candidatesExpanded, state.isReady) {
        if (!state.isReady ||
            state.activePanel != KeyboardPanel.PRIMARY ||
            state.drawerOpen ||
            state.candidatesExpanded
        ) {
            orderedDispatcher.flushBuffered()
        }
    }
    return orderedDispatcher
}

@Suppress("LongParameterList")
@Composable
private fun SurfaceHeaderSlot(
    state: DuoKeyboardSurfaceState,
    headerMode: HeaderSlotMode,
    surfaceWidthDp: Float,
    toolbarState: DuoToolbarState,
    spacebarVoiceCancelling: Boolean,
    candidateCallbacks: CandidateBarCallbacks,
    barrierCallbacks: DuoKeyboardCallbacks
) {
    if (headerMode == HeaderSlotMode.NONE) return
    val colors = LocalDuoColors.current
    val dimensions = LocalDuoDimensions.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(dimensions.toolbarHeight)
    ) {
        when (headerMode) {
            HeaderSlotMode.VOICE -> DuoInlineVoiceStrip(
                state = state.voiceState,
                isPushToTalkCancelling = spacebarVoiceCancelling,
                onVoiceAction = barrierCallbacks.onVoiceAction,
                onKeyPressDown = barrierCallbacks.onKeyPressDown
            )
            HeaderSlotMode.CANDIDATES -> CandidateBar(
                state = state.toCandidateBarState(),
                callbacks = candidateCallbacks
            )
            HeaderSlotMode.SPLIT_CANDIDATES -> {
                val splitPlan = planSplitCandidateTrailingToolbar(
                    surfaceWidthDp = surfaceWidthDp,
                    toolbarHeightDp = dimensions.toolbarHeight.value,
                    state = toolbarState
                )
                if (splitPlan != null) {
                    SplitCandidateToolbarRow(
                        candidateState = state.toCandidateBarState(),
                        candidateCallbacks = candidateCallbacks,
                        toolbarState = toolbarState,
                        splitPlan = splitPlan,
                        onAction = barrierCallbacks.onKeyAction,
                        onExtensionButton = barrierCallbacks.onExtensionButton,
                        onExtensionButtonLongPress = barrierCallbacks.onExtensionButtonLongPress,
                        onKeyPressDown = barrierCallbacks.onKeyPressDown,
                        onKeyRepeat = barrierCallbacks.onKeyRepeat
                    )
                } else {
                    CandidateBar(
                        state = state.toCandidateBarState(),
                        callbacks = candidateCallbacks
                    )
                }
            }
            HeaderSlotMode.TOOLBAR -> DuoToolbar(
                state = toolbarState,
                onAction = barrierCallbacks.onKeyAction,
                onExtensionButton = barrierCallbacks.onExtensionButton,
                onExtensionButtonLongPress = barrierCallbacks.onExtensionButtonLongPress,
                onDismissEngineError = barrierCallbacks.onDismissEngineError,
                onKeyPressDown = barrierCallbacks.onKeyPressDown,
                onKeyRepeat = barrierCallbacks.onKeyRepeat,
                onVoiceAction = barrierCallbacks.onVoiceAction
            )
            HeaderSlotMode.NONE -> Unit
        }
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(colors.divider)
    )
}

@Suppress("LongParameterList")
@Composable
public fun DuoKeyboardSurface(
    state: DuoKeyboardSurfaceState,
    callbacks: DuoKeyboardCallbacks,
    modifier: Modifier = Modifier,
    sketchBoardState: SketchBoardState? = null,
    sketchCallbacks: DuoSketchCallbacks = DuoSketchCallbacks.NONE,
    hostAccessorySlot: (@Composable () -> Unit)? = null
) {
    val colors = LocalDuoColors.current
    val baseDimensions = LocalDuoDimensions.current
    val orderedDispatcher = rememberSurfaceOrderedDispatcher(state, callbacks.onKeyAction)
    val barrierCallbacks = rememberBarrierCallbacks(callbacks, orderedDispatcher)
    val toolbarState = state.toToolbarState()
    val hasCustomAccessorySlot = hostAccessorySlot != null
    val showBuiltInAccessoryBar = !hasCustomAccessorySlot && state.accessoryButtons.isNotEmpty() && state.showHostAccessoryBar
    val showAccessoryRow = hasCustomAccessorySlot || showBuiltInAccessoryBar

    val accessoryCallbacks = remember(barrierCallbacks) {
        DuoHostAccessoryBarCallbacks(
            onButtonClick = barrierCallbacks.onExtensionButton,
            onButtonLongPress = barrierCallbacks.onExtensionButtonLongPress,
            onKeyPressDown = barrierCallbacks.onKeyPressDown,
            onKeyRepeat = barrierCallbacks.onKeyRepeat
        )
    }
    val candidateCallbacks = remember(barrierCallbacks) {
        CandidateBarCallbacks(
            onSelectCandidate = barrierCallbacks.onSelectCandidate,
            onSelectWindowCandidate = barrierCallbacks.onSelectWindowCandidate,
            onLoadMoreCandidates = barrierCallbacks.onLoadMoreCandidates,
            onPage = barrierCallbacks.onPage,
            onAction = barrierCallbacks.onKeyAction,
            onKeyPressDown = barrierCallbacks.onKeyPressDown
        )
    }

    val headerMode = state.resolveHeaderSlotMode()
    var spacebarVoiceCancelling by remember { mutableStateOf(false) }
    var wasPttRecording by remember { mutableStateOf(false) }
    val currentOnFlickArmed = rememberUpdatedState(callbacks.onFlickArmed)

    LaunchedEffect(state.voiceState.phase, state.voiceState.isPushToTalkActive) {
        val isPttRecording = state.voiceState.phase == VoicePhase.RECORDING && state.voiceState.isPushToTalkActive
        if (isPttRecording && !wasPttRecording) {
            currentOnFlickArmed.value(
                FeedbackKey(KeyAction.Custom("voice_ptt_ready"), "", FeedbackZone.SPACE)
            )
        }
        wasPttRecording = isPttRecording
        if (state.voiceState.phase != VoicePhase.RECORDING) {
            spacebarVoiceCancelling = false
        }
    }

    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val hasBoundedHeight = state.hasBoundedSurfaceHeight(constraints)
        val surfaceWidthDp = if (constraints.hasBoundedWidth) maxWidth.value else Float.POSITIVE_INFINITY
        val fittedToolbarPins = if (constraints.hasBoundedWidth) {
            resolveFittedToolbarPins(maxWidth.value, toolbarState)
        } else {
            state.toolbarPins
        }
        val resolvedDimensions = if (hasBoundedHeight) {
            state.resolveSurfaceDimensions(
                availableHeightDp = maxHeight.value,
                base = baseDimensions,
                hasAccessoryBar = showAccessoryRow
            )
        } else {
            baseDimensions
        }
        val columnModifier = if (hasBoundedHeight) Modifier.fillMaxSize() else Modifier.fillMaxWidth()

        CompositionLocalProvider(LocalDuoDimensions provides resolvedDimensions) {
            Column(modifier = columnModifier.surfaceBackground(colors.keyboardBackground)) {
                AccessoryBarSlotRow(
                    state = state,
                    callbacks = accessoryCallbacks,
                    hostAccessorySlot = hostAccessorySlot,
                    showBuiltInAccessoryBar = showBuiltInAccessoryBar,
                    dividerColor = colors.divider
                )
                Box(
                    modifier = if (hasBoundedHeight) {
                        Modifier
                            .fillMaxWidth()
                            .weight(1f)
                    } else {
                        Modifier.fillMaxWidth()
                    }
                ) {
                    SurfaceMainColumn(
                        state = state,
                        headerMode = headerMode,
                        surfaceWidthDp = surfaceWidthDp,
                        toolbarState = toolbarState,
                        fittedToolbarPins = fittedToolbarPins,
                        spacebarVoiceCancelling = spacebarVoiceCancelling,
                        candidateCallbacks = candidateCallbacks,
                        barrierCallbacks = barrierCallbacks,
                        onGridKeyAction = callbacks.onKeyAction,
                        orderedDispatcher = orderedDispatcher,
                        sketchBoardState = sketchBoardState,
                        sketchCallbacks = sketchCallbacks,
                        onSpacebarVoiceCancelZoneChanged = { spacebarVoiceCancelling = it },
                        modifier = columnModifier
                    )
                    if (state.showsFloatingVoiceOverlay()) {
                        DuoInlineVoiceStrip(
                            state = state.voiceState,
                            isPushToTalkCancelling = spacebarVoiceCancelling,
                            onVoiceAction = barrierCallbacks.onVoiceAction,
                            onKeyPressDown = barrierCallbacks.onKeyPressDown,
                            isFloatingOverlay = true,
                            modifier = Modifier.align(Alignment.TopCenter)
                        )
                    }
                }
            }
        }
    }
}

@Suppress("LongParameterList")
@Composable
private fun SurfaceMainColumn(
    state: DuoKeyboardSurfaceState,
    headerMode: HeaderSlotMode,
    surfaceWidthDp: Float,
    toolbarState: DuoToolbarState,
    fittedToolbarPins: List<QuickPin>,
    spacebarVoiceCancelling: Boolean,
    candidateCallbacks: CandidateBarCallbacks,
    barrierCallbacks: DuoKeyboardCallbacks,
    onGridKeyAction: (KeyAction) -> Unit,
    orderedDispatcher: OrderedKeyDispatcher,
    sketchBoardState: SketchBoardState?,
    sketchCallbacks: DuoSketchCallbacks,
    onSpacebarVoiceCancelZoneChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        SurfaceHeaderSlot(
            state = state,
            headerMode = headerMode,
            surfaceWidthDp = surfaceWidthDp,
            toolbarState = toolbarState,
            spacebarVoiceCancelling = spacebarVoiceCancelling,
            candidateCallbacks = candidateCallbacks,
            barrierCallbacks = barrierCallbacks
        )
        if (state.showsSurfaceBody()) {
            SurfaceBody(
                state = state,
                visibleToolbarPins = fittedToolbarPins,
                callbacks = barrierCallbacks,
                onGridKeyAction = onGridKeyAction,
                orderedDispatcher = orderedDispatcher,
                sketchBoardState = sketchBoardState,
                sketchCallbacks = sketchCallbacks,
                onSpacebarVoiceCancelZoneChanged = onSpacebarVoiceCancelZoneChanged,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            )
        }
    }
}

@Suppress("LongParameterList")
@Composable
private fun AccessoryBarSlotRow(
    state: DuoKeyboardSurfaceState,
    callbacks: DuoHostAccessoryBarCallbacks,
    hostAccessorySlot: (@Composable () -> Unit)?,
    showBuiltInAccessoryBar: Boolean,
    dividerColor: androidx.compose.ui.graphics.Color
) {
    if (hostAccessorySlot == null && !showBuiltInAccessoryBar) return
    if (hostAccessorySlot != null) {
        hostAccessorySlot()
    } else {
        DuoHostAccessoryBar(
            state = DuoHostAccessoryBarState(
                buttons = state.accessoryButtons,
                modifierState = state.extensionModifiers
            ),
            callbacks = callbacks
        )
    }
    val isEink = LocalDuoThemePreset.current == DuoThemePreset.EINK
    val effectiveDivider = if (isEink) dividerColor else dividerColor.copy(alpha = dividerColor.alpha * 0.55f)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(effectiveDivider)
    )
}

@Suppress("LongParameterList")
@Composable
private fun SurfaceBody(
    state: DuoKeyboardSurfaceState,
    visibleToolbarPins: List<QuickPin>,
    callbacks: DuoKeyboardCallbacks,
    onGridKeyAction: (KeyAction) -> Unit,
    orderedDispatcher: OrderedKeyDispatcher,
    sketchBoardState: SketchBoardState?,
    sketchCallbacks: DuoSketchCallbacks,
    onSpacebarVoiceCancelZoneChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val dimensions = LocalDuoDimensions.current

    when {
        state.drawerOpen -> DuoQuickDrawer(
            state = state.toQuickDrawerState(visibleToolbarPins = visibleToolbarPins),
            onAction = callbacks.onKeyAction,
            onKeyPressDown = callbacks.onKeyPressDown,
            onVoiceAction = callbacks.onVoiceAction,
            modifier = modifier
        )
        state.activePanel == KeyboardPanel.SYMBOL -> DuoSymbolPanel(
            state = DuoSymbolPanelState(
                activeTab = state.symbolTab,
                fieldKind = state.fieldKind,
                language = state.effectiveLanguage,
                panelLocked = state.panelLocked,
                recentEmojis = state.recentEmojis,
                recentKaomoji = state.recentKaomoji
            ),
            onAction = callbacks.onKeyAction,
            onKeyPressDown = callbacks.onKeyPressDown,
            onKeyRepeat = callbacks.onKeyRepeat,
            modifier = modifier
        )
        state.activePanel == KeyboardPanel.CLIPBOARD -> DuoClipboardPanel(
            state = DuoClipboardPanelState(
                clipboard = state.clipboardState,
                panelLocked = state.panelLocked
            ),
            onAction = callbacks.onKeyAction,
            onKeyPressDown = callbacks.onKeyPressDown,
            modifier = modifier
        )
        state.showsExpandedCandidates() -> ExpandedCandidatePanelBody(
            state = state,
            callbacks = callbacks,
            modifier = modifier
        )
        state.activePanel == KeyboardPanel.SKETCH -> {
            val boardState = sketchBoardState ?: remember { SketchBoardState() }
            LaunchedEffect(boardState, state.sketchMode) {
                if (boardState.pinnedMode == null) {
                    boardState.mode = state.sketchMode
                }
            }
            DuoSketchPanel(
                state = DuoSketchPanelState(
                    mode = state.sketchMode,
                    expanded = state.sketchExpanded,
                    handwritingStatus = state.handwritingStatus
                ),
                boardState = boardState,
                onAction = callbacks.onKeyAction,
                callbacks = sketchCallbacks,
                onKeyPressDown = callbacks.onKeyPressDown,
                inputEnabled = state.sketchInputEnabled,
                modifier = modifier
            )
        }
        else -> PrimaryGridBody(
            state = state,
            callbacks = callbacks,
            onGridKeyAction = onGridKeyAction,
            orderedDispatcher = orderedDispatcher,
            onSpacebarVoiceCancelZoneChanged = onSpacebarVoiceCancelZoneChanged,
            modifier = modifier.padding(
                horizontal = dimensions.gridHorizontalPadding,
                vertical = dimensions.gridVerticalPadding
            )
        )
    }
}

@Suppress("LongParameterList")
@Composable
private fun PrimaryGridBody(
    state: DuoKeyboardSurfaceState,
    callbacks: DuoKeyboardCallbacks,
    onGridKeyAction: (KeyAction) -> Unit,
    orderedDispatcher: OrderedKeyDispatcher,
    onSpacebarVoiceCancelZoneChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    if (hasLeftSlot(state.layout)) {
        T9GridWithLeftRail(
            state = state,
            callbacks = callbacks,
            onGridKeyAction = onGridKeyAction,
            orderedDispatcher = orderedDispatcher,
            onSpacebarVoiceCancelZoneChanged = onSpacebarVoiceCancelZoneChanged,
            modifier = modifier
        )
    } else {
        KeyGrid(
            layout = state.layout,
            enabled = state.isReady,
            onKeyAction = onGridKeyAction,
            onKeyPressDown = callbacks.onKeyPressDown,
            onKeyRepeat = callbacks.onKeyRepeat,
            reverseFlickDirection = state.reverseFlickDirection,
            enterBehavior = state.enterBehavior,
            chineseVariant = state.snapshot.variant,
            onBeginKeyHold = callbacks.onBeginKeyHold,
            onEndKeyHold = callbacks.onEndKeyHold,
            brakedHoldToken = state.brakedHoldToken,
            orderedDispatcher = orderedDispatcher,
            onBeginShiftHold = callbacks.onBeginShiftHold,
            onEndShiftHold = callbacks.onEndShiftHold,
            onFlickArmed = callbacks.onFlickArmed,
            einkKeycapStampMs = state.einkKeycapStampMs,
            chordModifierActive = state.effectiveChordModifierActive(),
            spacebarVoiceEligible = state.isSpacebarVoiceEligible(),
            showSpacebarVoiceHint = state.showsSpacebarVoiceHint(),
            onVoiceAction = callbacks.onVoiceAction,
            onSpacebarVoiceCancelZoneChanged = onSpacebarVoiceCancelZoneChanged,
            modifier = modifier
        )
    }
}

internal fun DuoKeyboardSurfaceState.effectiveChordModifierActive(): Boolean =
    chordModifierActive || extensionModifiers.toHostModifiers().hasChordModifier

@Composable
private fun ExpandedCandidatePanelBody(
    state: DuoKeyboardSurfaceState,
    callbacks: DuoKeyboardCallbacks,
    modifier: Modifier = Modifier
) {
    val panelCallbacks = remember(callbacks) {
        DuoCandidatePanelCallbacks(
            onSelectCandidate = callbacks.onSelectCandidate,
            onSelectWindowCandidate = callbacks.onSelectWindowCandidate,
            onLoadMoreCandidates = callbacks.onLoadMoreCandidates,
            onAction = callbacks.onKeyAction,
            onSelectSyllable = callbacks.onSelectSyllable,
            onUnlockSyllablesFrom = callbacks.onUnlockSyllablesFrom,
            onKeyPressDown = callbacks.onKeyPressDown,
            onKeyRepeat = callbacks.onKeyRepeat
        )
    }
    val railState = if (hasLeftSlot(state.layout)) {
        val idleSymbols = remember(state.layout, state.fieldKind, state.symbolUsageCounts) {
            resolveT9DynamicRailSymbols(
                layout = state.layout,
                fieldKind = state.fieldKind,
                usageCounts = state.symbolUsageCounts
            )
        }
        T9LeftRailState(
            isComposing = state.snapshot.isComposing,
            syllables = state.snapshot.syllables,
            selectedSyllableIndex = state.snapshot.selectedSyllableIndex,
            lockedSyllables = state.snapshot.lockedSyllables,
            fieldKind = state.fieldKind,
            idleSymbols = idleSymbols,
            einkKeycapStampMs = state.einkKeycapStampMs
        )
    } else {
        null
    }
    DuoCandidatePanel(
        state = DuoCandidatePanelState(
            snapshot = state.snapshot,
            windowCandidates = state.windowCandidates,
            hasMoreWindowCandidates = state.hasMoreWindowCandidates,
            t9RailState = railState
        ),
        callbacks = panelCallbacks,
        modifier = modifier
    )
}

@Suppress("LongParameterList")
@Composable
private fun T9GridWithLeftRail(
    state: DuoKeyboardSurfaceState,
    callbacks: DuoKeyboardCallbacks,
    onGridKeyAction: (KeyAction) -> Unit,
    orderedDispatcher: OrderedKeyDispatcher,
    onSpacebarVoiceCancelZoneChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val dimensions = LocalDuoDimensions.current
    val hGapPx = with(density) { dimensions.keyHorizontalGap.toPx() }
    val vGapPx = with(density) { dimensions.keyVerticalGap.toPx() }
    val layout = state.layout
    val idleSymbols = remember(layout, state.fieldKind, state.symbolUsageCounts) {
        resolveT9DynamicRailSymbols(
            layout = layout,
            fieldKind = state.fieldKind,
            usageCounts = state.symbolUsageCounts
        )
    }
    val railState = T9LeftRailState(
        isComposing = state.snapshot.isComposing,
        syllables = state.snapshot.syllables,
        selectedSyllableIndex = state.snapshot.selectedSyllableIndex,
        lockedSyllables = state.snapshot.lockedSyllables,
        fieldKind = state.fieldKind,
        idleSymbols = idleSymbols,
        einkKeycapStampMs = state.einkKeycapStampMs
    )

    Layout(
        modifier = modifier,
        content = {
            KeyGrid(
                layout = layout,
                enabled = state.isReady,
                onKeyAction = onGridKeyAction,
                onKeyPressDown = callbacks.onKeyPressDown,
                onKeyRepeat = callbacks.onKeyRepeat,
                reverseFlickDirection = state.reverseFlickDirection,
                enterBehavior = state.enterBehavior,
                chineseVariant = state.snapshot.variant,
                onBeginKeyHold = callbacks.onBeginKeyHold,
                onEndKeyHold = callbacks.onEndKeyHold,
                brakedHoldToken = state.brakedHoldToken,
                orderedDispatcher = orderedDispatcher,
                onBeginShiftHold = callbacks.onBeginShiftHold,
                onEndShiftHold = callbacks.onEndShiftHold,
                onFlickArmed = callbacks.onFlickArmed,
                einkKeycapStampMs = state.einkKeycapStampMs,
                chordModifierActive = state.effectiveChordModifierActive(),
                spacebarVoiceEligible = state.isSpacebarVoiceEligible(),
                showSpacebarVoiceHint = state.showsSpacebarVoiceHint(),
                onVoiceAction = callbacks.onVoiceAction,
                onSpacebarVoiceCancelZoneChanged = onSpacebarVoiceCancelZoneChanged,
                modifier = Modifier.fillMaxSize()
            )
            T9LeftRail(
                state = railState,
                onKeyAction = callbacks.onKeyAction,
                onSelectSyllable = callbacks.onSelectSyllable,
                onKeyPressDown = callbacks.onKeyPressDown,
                onUnlockSyllablesFrom = callbacks.onUnlockSyllablesFrom,
                modifier = Modifier.fillMaxSize()
            )
        }
    ) { measurables, constraints ->
        val fallbackHeightPx = with(density) {
            (layout.rows.size.coerceAtLeast(1) * 56.dp.toPx()).roundToInt()
        }
        val width = (if (constraints.hasBoundedWidth) constraints.maxWidth else constraints.minWidth).coerceAtLeast(0)
        val height = (if (constraints.hasBoundedHeight) constraints.maxHeight else fallbackHeightPx).coerceAtLeast(0)
        val gridPlaceable = measurables[0].measure(Constraints.fixed(width, height))
        val hitMap = KeyGridGeometry.computeHitMap(
            layout = layout,
            widthPx = width.toFloat(),
            heightPx = height.toFloat(),
            horizontalGapPx = hGapPx,
            verticalGapPx = vGapPx
        )
        val slot = hitMap.slots[BuiltInLayouts.T9_LEFT_SLOT_ID]
        val railPlaceable = if (slot != null && slot.width >= 1f && slot.height >= 1f) {
            measurables[1].measure(
                Constraints.fixed(
                    width = slot.width.roundToInt().coerceAtLeast(1),
                    height = slot.height.roundToInt().coerceAtLeast(1)
                )
            )
        } else {
            null
        }
        layout(width, height) {
            gridPlaceable.placeRelative(0, 0)
            if (slot != null && railPlaceable != null) {
                railPlaceable.placeRelative(slot.left.roundToInt(), slot.top.roundToInt())
            }
        }
    }
}

private fun hasLeftSlot(layout: LayoutSpec): Boolean =
    layout.rows.any { row -> row.keys.any { it.isSlot && it.id == BuiltInLayouts.T9_LEFT_SLOT_ID } }
