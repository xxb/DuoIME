// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.EngineKeyEvent
import dev.duoime.core.engine.EngineSchemas
import dev.duoime.core.engine.InputEngine
import dev.duoime.core.engine.InputSink
import dev.duoime.core.engine.PassThroughEngine
import dev.duoime.core.handwriting.HandwritingResult
import dev.duoime.core.layout.BuiltInLayouts
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.layout.LayoutSpec
import dev.duoime.core.model.CandidateNavAction
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.ClipboardEntry
import dev.duoime.core.model.ClipboardPauseReason
import dev.duoime.core.model.ClipboardState
import dev.duoime.core.model.DerivedKeyboardState
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.EnterBehavior
import dev.duoime.core.model.ExtensionModifierState
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.GamepadKeymap
import dev.duoime.core.model.HostModifiers
import dev.duoime.core.model.InputConstraints
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyProcessResult
import dev.duoime.core.model.KeyboardNavReducer
import dev.duoime.core.model.KeyboardNavUpdate
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.core.model.LangKeyPlacement
import dev.duoime.core.model.Language
import dev.duoime.core.model.SessionState
import dev.duoime.core.model.ShiftState
import dev.duoime.core.model.SymbolTabId
import dev.duoime.core.model.ToolbarMode
import dev.duoime.core.model.allowsNewline
import dev.duoime.core.model.resolveEffectiveLangKeyPlacement
import dev.duoime.core.policy.DisplayPlacementPolicy
import dev.duoime.core.protocol.ExtensionToolbarButton
import dev.duoime.core.sketch.SketchMode
import dev.duoime.core.sketch.SketchStroke
import dev.duoime.ui.sketch.SketchBoardState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext

internal sealed interface NavCommand {
    data object ToggleLanguage : NavCommand

    data object EnterOneShotEnglish : NavCommand

    data class SetLanguage(val language: Language) : NavCommand

    data class SelectChineseScheme(val scheme: ChineseScheme) : NavCommand

    data object CycleChineseScheme : NavCommand

    data class SetVariant(val variant: ChineseVariant) : NavCommand

    data class OpenPanel(val panel: KeyboardPanel, val tab: SymbolTabId?) : NavCommand

    data object ClosePanel : NavCommand

    data object TogglePanelLock : NavCommand

    data object ToggleDrawer : NavCommand

    data object ToggleCandidateExpand : NavCommand

    data object CollapseCandidates : NavCommand

    data class SelectSymbolTab(val tab: SymbolTabId) : NavCommand

    data object ToggleShift : NavCommand

    data class SetNumberRow(val enabled: Boolean) : NavCommand

    data class SetReverseFlick(val enabled: Boolean) : NavCommand

    data class SetShowHostAccessoryBar(val enabled: Boolean) : NavCommand

    data class SetChineseSwipeDownLowercaseAscii(val enabled: Boolean) : NavCommand

    data class SetEinkKeycapStampMs(val durationMs: Long) : NavCommand

    data class SetIncognito(val enabled: Boolean) : NavCommand

    data object ToggleIncognito : NavCommand

    data class SetSketchMode(val mode: SketchMode) : NavCommand

    data class ToggleSketchExpand(val expanded: Boolean? = null) : NavCommand
}

internal sealed interface ControllerEvent {
    data class Action(val action: KeyAction) : ControllerEvent

    data class BeginKeyHold(val holdToken: Long) : ControllerEvent

    data class EndKeyHold(val holdToken: Long) : ControllerEvent

    data object ShiftHoldBegin : ControllerEvent

    data class ShiftHoldEnd(val chordUsed: Boolean, val cancelled: Boolean) : ControllerEvent

    data class GuardedAction(val action: GuardedEditorAction, val canExecute: () -> Boolean) : ControllerEvent

    data class GuardedKey(
        val keyCode: Int,
        val metaState: Int,
        val onPassThrough: () -> Unit
    ) : ControllerEvent

    data class Nav(val command: NavCommand) : ControllerEvent

    data class SelectCandidate(val indexOnPage: Int) : ControllerEvent

    data class SelectWindowCandidate(val globalIndex: Int) : ControllerEvent

    data object LoadMoreCandidates : ControllerEvent

    data class SelectSyllable(val index: Int) : ControllerEvent

    data class UnlockSyllablesFrom(val fromIndex: Int) : ControllerEvent

    data class Page(val forward: Boolean) : ControllerEvent

    data class ExtensionButton(val button: ExtensionToolbarButton, val longPress: Boolean = false) : ControllerEvent

    data class EditorChanged(val context: EditorContext, val restarting: Boolean) : ControllerEvent

    data class ConstraintsChanged(val constraints: InputConstraints, val restarting: Boolean) : ControllerEvent

    data class PrefsChanged(val prefs: KeyboardPrefs) : ControllerEvent

    data class HostStateChanged(
        val isOverlay: Boolean? = null,
        val memoryKeyUpdate: Boolean = false,
        val languageMemoryKey: String? = null,
        val heightFraction: Float? = null
    ) : ControllerEvent

    data class HostPolicyChanged(
        val langKeyPlacement: LangKeyPlacement,
        val initialSymbolTab: SymbolTabId,
        val toolbarMode: ToolbarMode = ToolbarMode.FULL,
        val hostOwnsHeight: Boolean = false
    ) : ControllerEvent

    data class PostureChanged(val postureKey: String?, val rememberedScheme: ChineseScheme?) : ControllerEvent

    data object DismissEngineError : ControllerEvent

    data object Reset : ControllerEvent

    data class ExternalSelectionChanged(val onSettled: (() -> Unit)? = null) : ControllerEvent

    data class ReloadEngine(
        val engineFactory: suspend () -> InputEngine,
        val fallbackEngineFactory: (suspend () -> InputEngine)?,
        val modeSchemaIds: Map<InputMode, String>,
        val chineseSchemeSchemaIds: Map<ChineseScheme, String>
    ) : ControllerEvent

    data class UpdateSchemaMappings(
        val modeSchemaIds: Map<InputMode, String>,
        val chineseSchemeSchemaIds: Map<ChineseScheme, String>?
    ) : ControllerEvent

    data class RunWithEngine(
        val action: (InputEngine) -> Any?,
        val result: CompletableDeferred<Any?>
    ) : ControllerEvent

    data class ClipboardStateChanged(
        val entries: List<ClipboardEntry>,
        val recordingEnabled: Boolean
    ) : ControllerEvent

    data class HandwritingStrokeStarted(val revision: Long) : ControllerEvent

    data class HandwritingStrokesChanged(
        val revision: Long,
        val strokes: List<SketchStroke>,
        val aspectRatio: Float
    ) : ControllerEvent

    data class HandwritingRecognized(
        val revision: Long,
        val result: HandwritingResult
    ) : ControllerEvent

    data object ReloadHandwritingModel : ControllerEvent

    data class CommitVoiceText(
        val text: String,
        val keepPanelOpen: Boolean = true,
        val canExecute: () -> Boolean = { true },
        val onResult: (Boolean) -> Unit = {},
        val postCommitAction: GuardedEditorAction? = null,
        val postCommitKeys: List<KeyAction> = emptyList()
    ) : ControllerEvent

    data class GuardedKeyAction(
        val action: KeyAction,
        val canExecute: () -> Boolean = { true }
    ) : ControllerEvent

    data class UndoVoiceText(
        val expectedText: String,
        val canExecute: () -> Boolean = { true }
    ) : ControllerEvent

    data class CandidateNav(
        val action: CandidateNavAction,
        val onPassThrough: () -> Unit = {}
    ) : ControllerEvent

    data class GamepadKey(
        val keyCode: Int,
        val keymapOverride: GamepadKeymap? = null,
        val onPassThrough: () -> Unit = {}
    ) : ControllerEvent

    data class SetGamepadKeymap(val keymap: GamepadKeymap) : ControllerEvent

    data class SetHostModifiers(val modifiers: HostModifiers) : ControllerEvent
}

internal data class EngineBootstrapResult(
    val engine: InputEngine,
    val schemaIds: Map<InputMode, String>,
    val chineseSchemeSchemaIds: Map<ChineseScheme, String>,
    val issue: EngineIssue?,
    val forcedPlainEnglish: Boolean,
    val usedFallback: Boolean
)

@Suppress("TooGenericExceptionCaught")
internal suspend fun bootstrapControllerEngine(
    configuredSchemas: Map<InputMode, String>,
    configuredChineseSchemeSchemas: Map<ChineseScheme, String> =
        KeyboardControllerConfig.DEFAULT_CHINESE_SCHEME_SCHEMA_IDS,
    engineFactory: suspend () -> InputEngine,
    fallbackEngineFactory: (suspend () -> InputEngine)?
): EngineBootstrapResult {
    val primaryError = try {
        return EngineBootstrapResult(
            engine = engineFactory(),
            schemaIds = configuredSchemas,
            chineseSchemeSchemaIds = configuredChineseSchemeSchemas,
            issue = null,
            forcedPlainEnglish = false,
            usedFallback = false
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        error
    }

    val primaryTag = errorClassTag(primaryError)
    if (fallbackEngineFactory != null && fallbackEngineFactory !== engineFactory) {
        try {
            val fallbackEngine = fallbackEngineFactory()
            return EngineBootstrapResult(
                engine = fallbackEngine,
                schemaIds = EngineSchemas.DEFAULT_MODE_MAP,
                chineseSchemeSchemaIds = KeyboardControllerConfig.DEFAULT_CHINESE_SCHEME_SCHEMA_IDS,
                issue = EngineIssue(EngineIssueKind.PERSISTENT, "Fallback: $primaryTag"),
                forcedPlainEnglish = false,
                usedFallback = true
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (fallbackError: Throwable) {
            return EngineBootstrapResult(
                engine = PassThroughEngine(),
                schemaIds = configuredSchemas,
                chineseSchemeSchemaIds = configuredChineseSchemeSchemas,
                issue = EngineIssue(
                    EngineIssueKind.PERSISTENT,
                    "Plain: $primaryTag/${errorClassTag(fallbackError)}"
                ),
                forcedPlainEnglish = true,
                usedFallback = true
            )
        }
    }

    return EngineBootstrapResult(
        engine = PassThroughEngine(),
        schemaIds = configuredSchemas,
        chineseSchemeSchemaIds = configuredChineseSchemeSchemas,
        issue = EngineIssue(EngineIssueKind.PERSISTENT, "Plain: $primaryTag"),
        forcedPlainEnglish = true,
        usedFallback = true
    )
}

internal fun errorClassTag(error: Throwable): String = error::class.simpleName ?: "Throwable"

@Suppress("TooGenericExceptionCaught")
internal fun resetEngineSafely(engine: InputEngine?) {
    if (engine == null) return
    try {
        engine.reset()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        // Best-effort reset before swapping engines.
    }
}

@Suppress("TooGenericExceptionCaught")
internal fun closeEngineSafely(engine: InputEngine?) {
    if (engine == null) return
    try {
        engine.close()
    } catch (_: Throwable) {
        // Never let teardown exceptions crash the IME service.
    }
}

internal fun closeEngineIfDistinct(candidate: InputEngine, previous: InputEngine) {
    if (candidate !== previous) {
        closeEngineSafely(candidate)
    }
}

internal fun syncCandidateWindowForPublish(
    candidateWindow: CandidateWindowTracker,
    engine: InputEngine,
    candidatesExpanded: Boolean,
    minPrefetchItems: Int = 32
): EngineSnapshot {
    val snap = engine.state.value
    candidateWindow.syncWithSnapshot(snap)
    if (candidatesExpanded && (snap.isComposing || snap.candidates.isNotEmpty())) {
        candidateWindow.prefetchAtLeast(engine, minItems = minPrefetchItems)
    }
    return candidateWindow.effectiveSnapshot(engine.state.value)
}

@Suppress("TooGenericExceptionCaught")
internal suspend fun clearSinkComposingSafely(sinkDispatcher: EngineSinkDispatcher) {
    syncSinkComposingSafely(sinkDispatcher, EngineSnapshot.EMPTY)
}

@Suppress("TooGenericExceptionCaught")
internal suspend fun syncSinkComposingSafely(sinkDispatcher: EngineSinkDispatcher, snapshot: EngineSnapshot) {
    try {
        sinkDispatcher.syncComposingOnly(snapshot)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        // Best-effort composing cleanup during reload, workspace transaction, or error recovery.
    }
}

internal fun cancelQueuedEngineRequests(channel: Channel<ControllerEvent>) {
    channel.close()
    while (true) {
        val queued = channel.tryReceive().getOrNull() ?: break
        if (queued is ControllerEvent.RunWithEngine) {
            queued.result.cancel(CancellationException("KeyboardController closed before executing engine action"))
        }
    }
}

internal fun composingChangedAfterPrivacy(before: EngineSnapshot, after: EngineSnapshot): Boolean =
    before.isComposing && (!after.isComposing || after.composingText != before.composingText)

internal fun configureBootstrappedEngine(
    boot: EngineBootstrapResult,
    derived: DerivedKeyboardState,
    prefs: KeyboardPrefs,
    effectiveConstraints: InputConstraints,
    editorContext: EditorContext
) {
    val engine = boot.engine
    if (derived.activeSchemaId != engine.state.value.schemaId) {
        selectEngineSchemaWithFallback(engine, derived, boot.schemaIds)
    }
    engine.setOption(
        dev.duoime.core.engine.EngineOptions.TRADITIONALIZATION,
        prefs.variant == ChineseVariant.TRADITIONAL
    )
    applyEnginePrivacyOptions(engine, prefs, effectiveConstraints, editorContext)
}

internal fun passThroughFallbackResult(
    schemaIds: Map<InputMode, String>,
    chineseSchemeSchemaIds: Map<ChineseScheme, String>,
    error: Throwable
): EngineBootstrapResult = EngineBootstrapResult(
    engine = PassThroughEngine(),
    schemaIds = schemaIds,
    chineseSchemeSchemaIds = chineseSchemeSchemaIds,
    issue = EngineIssue(EngineIssueKind.PERSISTENT, "Plain: ${errorClassTag(error)}"),
    forcedPlainEnglish = true,
    usedFallback = true
)

@Suppress("TooGenericExceptionCaught")
internal suspend fun bootstrapClosedEngineFallback(
    schemaIds: Map<InputMode, String>,
    chineseSchemeSchemaIds: Map<ChineseScheme, String>,
    fallbackEngineFactory: (suspend () -> InputEngine)?
): EngineBootstrapResult {
    if (fallbackEngineFactory != null) {
        try {
            return EngineBootstrapResult(
                engine = fallbackEngineFactory(),
                schemaIds = EngineSchemas.DEFAULT_MODE_MAP,
                chineseSchemeSchemaIds = KeyboardControllerConfig.DEFAULT_CHINESE_SCHEME_SCHEMA_IDS,
                issue = EngineIssue(EngineIssueKind.PERSISTENT, "Fallback: EngineClosed"),
                forcedPlainEnglish = false,
                usedFallback = true
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (fallbackError: Throwable) {
            return EngineBootstrapResult(
                engine = PassThroughEngine(),
                schemaIds = schemaIds,
                chineseSchemeSchemaIds = chineseSchemeSchemaIds,
                issue = EngineIssue(EngineIssueKind.PERSISTENT, "Plain: EngineClosed/${errorClassTag(fallbackError)}"),
                forcedPlainEnglish = true,
                usedFallback = true
            )
        }
    }
    return EngineBootstrapResult(
        engine = PassThroughEngine(),
        schemaIds = schemaIds,
        chineseSchemeSchemaIds = chineseSchemeSchemaIds,
        issue = EngineIssue(EngineIssueKind.PERSISTENT, "Plain: EngineClosed"),
        forcedPlainEnglish = true,
        usedFallback = true
    )
}

internal fun applyEnginePrivacyOptions(
    engine: InputEngine,
    prefs: KeyboardPrefs,
    activeConstraints: InputConstraints,
    context: EditorContext
) {
    val noLearning = prefs.incognito || activeConstraints.noLearning || context.incognito || context.isPassword
    engine.setOption(dev.duoime.core.engine.EngineOptions.INCOGNITO, noLearning)
    val suppressEnglish = noLearning ||
        activeConstraints.kind == FieldKind.PASSWORD ||
        context.suppressesEnglishSuggestions()
    (engine as? dev.duoime.engine.lite.LiteInputEngine)?.setEnglishSuggestionsEnabled(!suppressEnglish)
}

internal fun legacySwitchModeToNavCommand(targetMode: InputMode): NavCommand = when (targetMode) {
    InputMode.ENGLISH -> NavCommand.SetLanguage(Language.ENGLISH)
    InputMode.PINYIN_26 -> NavCommand.SelectChineseScheme(ChineseScheme.PINYIN_26)
    InputMode.PINYIN_T9 -> NavCommand.SelectChineseScheme(ChineseScheme.PINYIN_T9)
}

internal fun mapKeyActionToNavCommand(action: KeyAction, prefs: KeyboardPrefs): NavCommand? = when (action) {
    is KeyAction.Shift -> NavCommand.ToggleShift
    is KeyAction.SwitchMode -> legacySwitchModeToNavCommand(action.targetMode)
    is KeyAction.ToggleLanguage -> NavCommand.ToggleLanguage
    is KeyAction.EnterOneShotEnglish -> NavCommand.EnterOneShotEnglish
    is KeyAction.SelectChineseScheme -> NavCommand.SelectChineseScheme(action.scheme)
    is KeyAction.OpenPanel -> NavCommand.OpenPanel(action.panel, action.tab)
    is KeyAction.ClosePanel -> NavCommand.ClosePanel
    is KeyAction.TogglePanelLock -> NavCommand.TogglePanelLock
    is KeyAction.ToggleDrawer -> NavCommand.ToggleDrawer
    else -> mapSecondaryNavKeyAction(action, prefs)
}

private fun mapSecondaryNavKeyAction(action: KeyAction, prefs: KeyboardPrefs): NavCommand? = when (action) {
    is KeyAction.ToggleCandidateExpand -> NavCommand.ToggleCandidateExpand
    is KeyAction.CollapseCandidates -> NavCommand.CollapseCandidates
    is KeyAction.SelectSymbolTab -> NavCommand.SelectSymbolTab(action.tab)
    is KeyAction.SetSketchMode -> NavCommand.SetSketchMode(action.mode)
    is KeyAction.ToggleSketchExpand -> NavCommand.ToggleSketchExpand(action.expanded)
    else -> mapPrefKeyActionToNavCommand(action, prefs)
}

private fun mapPrefKeyActionToNavCommand(action: KeyAction, prefs: KeyboardPrefs): NavCommand? = when (action) {
    is KeyAction.ToggleIncognito -> NavCommand.ToggleIncognito
    is KeyAction.ToggleNumberRow -> NavCommand.SetNumberRow(!prefs.includeNumberRow)
    is KeyAction.ToggleReverseFlick -> NavCommand.SetReverseFlick(!prefs.reverseFlickDirection)
    is KeyAction.ToggleHostAccessoryBar -> NavCommand.SetShowHostAccessoryBar(!prefs.showHostAccessoryBar)
    is KeyAction.SwitchVariant -> NavCommand.SetVariant(
        if (prefs.variant == ChineseVariant.TRADITIONAL) ChineseVariant.SIMPLIFIED else ChineseVariant.TRADITIONAL
    )
    else -> null
}

/**
 * Updates transient [SessionState] after direct text commits: auto-closes unlocked sub-panels
 * (unless [keepPanelOpen] is set) and consumes one-shot `ShiftState.ONCE` on
 * [KeyboardPanel.PRIMARY] in both English and Chinese modes.
 */
internal fun resolvePostDirectTextSession(
    beforeDerived: DerivedKeyboardState,
    prefs: KeyboardPrefs,
    session: SessionState,
    effectiveConstraints: InputConstraints,
    keepPanelOpen: Boolean
): SessionState = when {
    beforeDerived.panel != KeyboardPanel.PRIMARY -> {
        if (!keepPanelOpen && !beforeDerived.panelLocked) {
            KeyboardNavReducer.closePanel(prefs, session, effectiveConstraints).session
        } else {
            session
        }
    }
    else -> KeyboardNavReducer.consumeOneShotShift(prefs, session).session
}

@Suppress("TooGenericExceptionCaught")
internal fun runEngineActionSafely(engine: InputEngine, event: ControllerEvent.RunWithEngine): Result<Any?>? {
    if (event.result.isCancelled) return null
    return try {
        Result.success(event.action(engine))
    } catch (cancelled: CancellationException) {
        event.result.cancel(cancelled)
        throw cancelled
    } catch (error: Throwable) {
        Result.failure(error)
    }
}

internal fun completeRunWithEngine(event: ControllerEvent.RunWithEngine, outcome: Result<Any?>) {
    if (outcome.isSuccess) {
        event.result.complete(outcome.getOrNull())
    } else {
        event.result.completeExceptionally(outcome.exceptionOrNull()!!)
    }
}

internal fun nextHeightPresetFraction(current: Float, presets: List<Float>): Float {
    val currentIdx = presets.indexOfFirst { kotlin.math.abs(it - current) < 0.02f }
    return presets[(currentIdx + 1) % presets.size]
}

internal fun isEngineInputEvent(event: ControllerEvent): Boolean = when (event) {
    is ControllerEvent.Action,
    is ControllerEvent.ShiftHoldBegin,
    is ControllerEvent.ShiftHoldEnd,
    is ControllerEvent.GuardedAction,
    is ControllerEvent.GuardedKey,
    is ControllerEvent.SelectCandidate,
    is ControllerEvent.SelectWindowCandidate,
    is ControllerEvent.LoadMoreCandidates,
    is ControllerEvent.SelectSyllable,
    is ControllerEvent.UnlockSyllablesFrom,
    is ControllerEvent.Page,
    is ControllerEvent.ExtensionButton,
    is ControllerEvent.CommitVoiceText,
    is ControllerEvent.UndoVoiceText,
    is ControllerEvent.CandidateNav,
    is ControllerEvent.GamepadKey -> true
    else -> false
}

internal data class NavTransitionOutcome(
    val update: KeyboardNavUpdate,
    val recordMemory: Boolean
)

internal fun reduceNavTransitionCommand(
    command: NavCommand,
    prefs: KeyboardPrefs,
    session: SessionState,
    constraints: InputConstraints
): NavTransitionOutcome? = when (command) {
    is NavCommand.ToggleLanguage ->
        NavTransitionOutcome(KeyboardNavReducer.toggleLanguage(prefs, session, constraints), recordMemory = true)
    is NavCommand.EnterOneShotEnglish ->
        NavTransitionOutcome(KeyboardNavReducer.enterOneShotEnglish(prefs, session, constraints), recordMemory = false)
    is NavCommand.SetLanguage ->
        NavTransitionOutcome(
            KeyboardNavReducer.setLanguage(prefs, session, constraints, command.language),
            recordMemory = true
        )
    is NavCommand.SelectChineseScheme ->
        NavTransitionOutcome(
            KeyboardNavReducer.selectChineseScheme(prefs, session, constraints, command.scheme),
            recordMemory = true
        )
    is NavCommand.CycleChineseScheme ->
        NavTransitionOutcome(KeyboardNavReducer.cycleChineseScheme(prefs, session, constraints), recordMemory = true)
    is NavCommand.OpenPanel ->
        NavTransitionOutcome(
            KeyboardNavReducer.openPanel(prefs, session, constraints, command.panel, command.tab),
            recordMemory = false
        )
    is NavCommand.ClosePanel ->
        NavTransitionOutcome(KeyboardNavReducer.closePanel(prefs, session, constraints), recordMemory = false)
    else -> reduceSessionNavCommand(command, prefs, session, constraints)
}

private fun reduceSessionNavCommand(
    command: NavCommand,
    prefs: KeyboardPrefs,
    session: SessionState,
    constraints: InputConstraints
): NavTransitionOutcome? = when (command) {
    is NavCommand.TogglePanelLock ->
        NavTransitionOutcome(KeyboardNavReducer.togglePanelLock(prefs, session, constraints), recordMemory = false)
    is NavCommand.ToggleDrawer ->
        NavTransitionOutcome(KeyboardNavReducer.toggleDrawer(prefs, session), recordMemory = false)
    is NavCommand.ToggleCandidateExpand ->
        NavTransitionOutcome(
            KeyboardNavReducer.toggleCandidateExpand(prefs, session, constraints),
            recordMemory = false
        )
    is NavCommand.CollapseCandidates ->
        NavTransitionOutcome(KeyboardNavReducer.collapseCandidates(prefs, session), recordMemory = false)
    is NavCommand.SelectSymbolTab ->
        NavTransitionOutcome(KeyboardNavReducer.selectSymbolTab(prefs, session, command.tab), recordMemory = false)
    is NavCommand.ToggleShift ->
        NavTransitionOutcome(KeyboardNavReducer.toggleShift(prefs, session), recordMemory = false)
    is NavCommand.SetSketchMode ->
        NavTransitionOutcome(KeyboardNavReducer.setSketchMode(prefs, session, command.mode), recordMemory = false)
    is NavCommand.ToggleSketchExpand ->
        NavTransitionOutcome(
            KeyboardNavReducer.toggleSketchExpand(prefs, session, constraints, command.expanded),
            recordMemory = false
        )
    else -> null
}

internal fun resolveHostPolicyUpdatedSession(
    session: SessionState,
    prevTab: SymbolTabId,
    editorContext: EditorContext,
    effectiveConstraints: InputConstraints
): SessionState = if (
    session.panel != KeyboardPanel.SYMBOL &&
    session.symbolTab == prevTab &&
    editorContext.extension?.defaultSymbolTab == null
) {
    session.copy(symbolTab = effectiveConstraints.defaultSymbolTab)
} else {
    session
}

internal fun resolveEffectiveHeightFraction(
    persistedFraction: Float,
    derived: DerivedKeyboardState,
    hostOwnsHeight: Boolean = false
): Float = when {
    hostOwnsHeight -> persistedFraction
    derived.sketchExpanded -> DisplayPlacementPolicy.MAX_HEIGHT_FRACTION
    else -> persistedFraction
}

internal suspend fun syncSketchBoardTransition(
    sketchBoardState: SketchBoardState,
    before: DerivedKeyboardState,
    after: DerivedKeyboardState,
    sinkDispatcher: CoroutineDispatcher,
    freshEditor: Boolean = false
) {
    val shouldClearAll = freshEditor
    val shouldClearHandwriting = !freshEditor &&
        before.panel == KeyboardPanel.SKETCH &&
        after.panel != KeyboardPanel.SKETCH
    val modeChanged = sketchBoardState.pinnedMode == null && sketchBoardState.mode != after.sketchMode
    if (!shouldClearAll && !shouldClearHandwriting && !modeChanged) return
    withContext(sinkDispatcher) {
        if (shouldClearAll) {
            sketchBoardState.clearAllSilent()
        } else if (shouldClearHandwriting) {
            sketchBoardState.clearHandwritingStrokesSilent()
        }
        if (sketchBoardState.pinnedMode == null && sketchBoardState.mode != after.sketchMode) {
            sketchBoardState.mode = after.sketchMode
        }
    }
}

internal fun selectEngineSchemaWithFallback(
    engine: InputEngine,
    derived: DerivedKeyboardState,
    activeSchemaIds: Map<InputMode, String>
) {
    if (engine.selectSchema(derived.activeSchemaId) || derived.effectiveLanguage != Language.CHINESE) {
        return
    }
    val fallbackCandidates = buildList {
        if (derived.effectiveChineseScheme == ChineseScheme.XIAOHE_SHUANGPIN) {
            add(activeSchemaIds[InputMode.PINYIN_26])
        }
        add(EngineSchemas.PINYIN_26)
    }
    for (candidate in fallbackCandidates) {
        if (candidate != null && candidate != derived.activeSchemaId && engine.selectSchema(candidate)) {
            return
        }
    }
}

internal fun applyHostPolicyDefaults(
    base: InputConstraints,
    editorContext: EditorContext,
    hostLangKeyPlacement: LangKeyPlacement,
    hostInitialSymbolTab: SymbolTabId,
    hostToolbarMode: ToolbarMode = ToolbarMode.FULL
): InputConstraints {
    val requestedPlacement = base.langKeyPlacementOverride ?: hostLangKeyPlacement
    val resolvedPlacement = resolveEffectiveLangKeyPlacement(requestedPlacement, hostToolbarMode)
    val hasExplicitEditorTab = base.kind == FieldKind.TERMINAL ||
        base.defaultSymbolTab != SymbolTabId.COMMON ||
        editorContext.extension?.defaultSymbolTab != null
    val resolvedTab = if (hasExplicitEditorTab) base.defaultSymbolTab else hostInitialSymbolTab
    return base.copy(
        langKeyPlacementOverride = resolvedPlacement,
        defaultSymbolTab = resolvedTab
    )
}

internal fun resolveClipboardPauseReason(
    recordingEnabled: Boolean,
    derived: DerivedKeyboardState,
    editorContext: EditorContext
): ClipboardPauseReason = when {
    !recordingEnabled -> ClipboardPauseReason.DISABLED
    editorContext.isPassword || derived.fieldKind == FieldKind.PASSWORD -> ClipboardPauseReason.PASSWORD_FIELD
    derived.effectiveIncognito || editorContext.incognito -> ClipboardPauseReason.INCOGNITO
    else -> ClipboardPauseReason.NONE
}

internal fun buildClipboardState(
    entries: List<ClipboardEntry>,
    recordingEnabled: Boolean,
    derived: DerivedKeyboardState,
    editorContext: EditorContext
): ClipboardState = ClipboardState(
    entries = entries,
    recordingEnabled = recordingEnabled,
    pauseReason = resolveClipboardPauseReason(recordingEnabled, derived, editorContext)
)

internal fun resolveDirectTextAction(action: KeyAction): Pair<String, Boolean>? = when (action) {
    is KeyAction.Text -> action.text to false
    is KeyAction.Newline -> "\n" to true
    is KeyAction.CommitPanelSymbol -> action.text to action.keepOpen
    is KeyAction.CommitClipboardEntry -> action.text to action.keepOpen
    else -> null
}

internal fun resolveHeightFractionUpdate(current: Float, requested: Float): Float? {
    val clamped = DisplayPlacementPolicy.clampHeightFraction(requested)
    return if (kotlin.math.abs(clamped - current) >= HEIGHT_FRACTION_EPSILON) clamped else null
}

private const val HEIGHT_FRACTION_EPSILON: Float = 0.0001f

internal data class EngineActionContext(
    val engine: InputEngine,
    val sinkDispatcher: EngineSinkDispatcher,
    val constraints: InputConstraints,
    val editorContext: EditorContext
)

internal suspend fun dispatchEngineKeyAction(
    ctx: EngineActionContext,
    action: KeyAction,
    withSink: suspend ((InputSink) -> Unit) -> Unit,
    publishState: () -> Unit
): Boolean = when (action) {
    is KeyAction.Engine -> {
        ctx.sinkDispatcher.dispatchEngineKey(ctx.engine, EngineKeyEvent(action.keysym, action.mask))
        publishState()
        true
    }
    is KeyAction.Custom -> {
        withSink { it.sendHostCommand(action.id, "") }
        true
    }
    is KeyAction.Backspace -> {
        ctx.sinkDispatcher.dispatchBackspace(ctx.engine)
        publishState()
        true
    }
    is KeyAction.Enter -> {
        ctx.sinkDispatcher.dispatchEnter(ctx.engine, ctx.constraints, ctx.editorContext)
        publishState()
        true
    }
    is KeyAction.Space -> {
        ctx.sinkDispatcher.dispatchSpace(ctx.engine)
        publishState()
        true
    }
    is KeyAction.ClearPreedit -> {
        ctx.engine.reset()
        ctx.sinkDispatcher.syncComposingOnly(ctx.engine.state.value)
        publishState()
        true
    }
    else -> false
}

@Suppress("LongParameterList")
internal fun createActorCandidateNav(
    candidateWindow: CandidateWindowTracker,
    handwriting: HandwritingSessionCoordinator,
    sinkDispatcher: EngineSinkDispatcher,
    sketchBoardState: SketchBoardState,
    sinkCoroutineDispatcher: CoroutineDispatcher,
    hooks: CandidateNavHooks
): CandidateNavCoordinator = CandidateNavCoordinator(
    res = CandidateNavResources(
        candidateWindow,
        handwriting,
        sinkDispatcher,
        sketchBoardState,
        sinkCoroutineDispatcher
    ),
    hooks = hooks
)

internal class ExtensionModifierTracker(
    private val clockMs: () -> Long = { System.nanoTime() / NANOS_PER_MS }
) {
    var state: ExtensionModifierState = ExtensionModifierState.NONE
        private set
    var prefixEnglishActive: Boolean = false
        private set
    private var lastTapKey: String? = null
    private var lastTapMs: Long = 0L

    fun onButton(modifierKey: String, longPress: Boolean): ExtensionModifierState {
        state = if (longPress) {
            lastTapKey = null
            state.longPress(modifierKey)
        } else {
            val nowMs = clockMs()
            val withinWindow = lastTapKey == modifierKey && (nowMs - lastTapMs) <= DOUBLE_TAP_WINDOW_MS
            val next = state.tap(modifierKey, withinWindow)
            if (next.latchOf(modifierKey) == dev.duoime.core.model.ExtensionModifierLatch.ONE_SHOT) {
                lastTapKey = modifierKey
                lastTapMs = nowMs
            } else {
                lastTapKey = null
            }
            next
        }
        return state
    }

    fun engagePrefixEnglish(): Boolean {
        if (prefixEnglishActive) return false
        prefixEnglishActive = true
        return true
    }

    fun clearPrefixEnglish(): Boolean {
        if (!prefixEnglishActive) return false
        prefixEnglishActive = false
        return true
    }

    fun onStateTransition(
        before: DerivedKeyboardState,
        after: DerivedKeyboardState,
        includePanels: Boolean = false
    ): Boolean {
        if (!prefixEnglishActive) return false
        val langOrSchemeChanged = before.effectiveLanguage != after.effectiveLanguage ||
            before.effectiveChineseScheme != after.effectiveChineseScheme
        val panelOrDrawerBlocked = includePanels && (
            after.panel == KeyboardPanel.SKETCH ||
                after.panel == KeyboardPanel.CLIPBOARD ||
                after.drawerOpen
            )
        return if (langOrSchemeChanged || panelOrDrawerBlocked) clearPrefixEnglish() else false
    }

    fun hasTransientEnglish(hostModifiers: HostModifiers): Boolean =
        mergeEffectiveModifiers(hostModifiers, state).hasChordModifier || prefixEnglishActive

    fun clearOneShots(): Boolean {
        val cleared = state.clearOneShots()
        if (cleared == state) return false
        state = cleared
        lastTapKey = null
        return true
    }

    fun reset() {
        state = ExtensionModifierState.NONE
        prefixEnglishActive = false
        lastTapKey = null
    }

    private companion object {
        private const val DOUBLE_TAP_WINDOW_MS: Long = 380L
        private const val NANOS_PER_MS: Long = 1_000_000L
    }
}

internal suspend fun resolveDirectPasteCandidate(
    hostCallbacks: KeyboardHostCallbacks,
    clipboardEntries: List<ClipboardEntry>,
    sinkDispatcher: CoroutineDispatcher
): String? = withContext(sinkDispatcher) { hostCallbacks.readDirectPasteText() }
    ?.takeIf { it.isNotEmpty() }
    ?: clipboardEntries
        .asSequence()
        .filter { it.text.isNotEmpty() }
        .maxByOrNull { it.updatedAtMillis }
        ?.text

internal suspend fun cleanComposingForSchemaTransition(
    engine: InputEngine,
    sinkDispatcher: EngineSinkDispatcher,
    before: DerivedKeyboardState,
    after: DerivedKeyboardState,
    lastSelectedSchemaId: String?
) {
    if (before.effectiveLanguage == Language.CHINESE && after.effectiveLanguage == Language.ENGLISH) {
        sinkDispatcher.commitRawComposingLatin(engine)
    } else if ((before.activeSchemaId != after.activeSchemaId || after.activeSchemaId != lastSelectedSchemaId) &&
        engine.state.value.isComposing
    ) {
        engine.reset()
        sinkDispatcher.syncComposingOnly(engine.state.value)
    }
}

internal suspend fun dispatchHostCallbackAction(
    action: KeyAction,
    hostCallbacks: KeyboardHostCallbacks,
    sinkDispatcher: CoroutineDispatcher
) {
    when (action) {
        is KeyAction.SwapScreen -> withContext(sinkDispatcher) { hostCallbacks.onSwapScreenRequested() }
        is KeyAction.SwitchIme -> withContext(sinkDispatcher) { hostCallbacks.onSwitchImeRequested() }
        is KeyAction.Dismiss -> withContext(sinkDispatcher) { hostCallbacks.onDismissRequested() }
        is KeyAction.ToggleClipboardPin -> withContext(sinkDispatcher) { hostCallbacks.onToggleClipboardPin(action.id) }
        is KeyAction.DeleteClipboardEntry ->
            withContext(sinkDispatcher) { hostCallbacks.onDeleteClipboardEntry(action.id) }
        is KeyAction.ClearClipboard -> withContext(
            sinkDispatcher
        ) { hostCallbacks.onClearClipboard(action.includePinned) }
        else -> Unit
    }
}

internal fun applySimplePrefNavCommand(prefs: KeyboardPrefs, command: NavCommand): KeyboardPrefs? = when (command) {
    is NavCommand.SetNumberRow -> prefs.copy(includeNumberRow = command.enabled)
    is NavCommand.SetReverseFlick -> prefs.copy(reverseFlickDirection = command.enabled)
    is NavCommand.SetShowHostAccessoryBar -> prefs.copy(showHostAccessoryBar = command.enabled)
    is NavCommand.SetChineseSwipeDownLowercaseAscii ->
        prefs.copy(chineseSwipeDownLowercaseAscii = command.enabled)
    is NavCommand.SetEinkKeycapStampMs ->
        prefs.copy(einkKeycapStampMs = KeyboardPrefs.clampEinkKeycapStampMs(command.durationMs))
    else -> null
}

internal fun mergeEffectiveModifiers(
    hostModifiers: HostModifiers,
    extensionModifiers: ExtensionModifierState
): HostModifiers = hostModifiers.merge(extensionModifiers.toHostModifiers())

internal fun resolveKeyboardLayout(
    derived: DerivedKeyboardState,
    prefs: KeyboardPrefs,
    isComposing: Boolean = false,
    chordActive: Boolean = false
): LayoutSpec = when (derived.panel) {
    KeyboardPanel.SYMBOL, KeyboardPanel.CLIPBOARD, KeyboardPanel.SKETCH ->
        BuiltInLayouts.symbolsV0(mode = derived.activeMode)
    KeyboardPanel.NUMBER -> BuiltInLayouts.numberPad(fieldKind = derived.fieldKind, mode = derived.activeMode)
    KeyboardPanel.PRIMARY -> when {
        chordActive || derived.activeMode == InputMode.ENGLISH -> BuiltInLayouts.qwerty(
            includeNumberRow = derived.includeNumberRow,
            shifted = derived.shifted,
            englishMode = true,
            variant = prefs.variant,
            fieldKind = derived.fieldKind,
            canToggleLanguage = derived.canToggleLanguage,
            langKeyPlacement = derived.langKeyPlacement ?: LangKeyPlacement.GRID,
            allowNewline = derived.fieldKind.allowsNewline(),
            shiftLocked = derived.shiftState == ShiftState.LOCKED,
            chineseSwipeDownLowercaseAscii = derived.chineseSwipeDownLowercaseAscii
        )
        derived.activeMode == InputMode.PINYIN_26 -> BuiltInLayouts.qwerty(
            includeNumberRow = derived.includeNumberRow,
            shifted = derived.shifted,
            englishMode = false,
            variant = prefs.variant,
            fieldKind = derived.fieldKind,
            canToggleLanguage = derived.canToggleLanguage,
            langKeyPlacement = derived.langKeyPlacement ?: LangKeyPlacement.GRID,
            allowNewline = derived.fieldKind.allowsNewline(),
            shiftLocked = derived.shiftState == ShiftState.LOCKED,
            chineseSwipeDownLowercaseAscii = derived.chineseSwipeDownLowercaseAscii
        )
        else -> BuiltInLayouts.t9(
            isComposing = isComposing,
            variant = prefs.variant,
            canToggleLanguage = derived.canToggleLanguage,
            langKeyPlacement = derived.langKeyPlacement ?: LangKeyPlacement.GRID,
            language = derived.effectiveLanguage,
            allowNewline = derived.fieldKind.allowsNewline()
        )
    }
}

/**
 * Encapsulates engine-to-sink text/composing dispatch ordering (`commitText` strictly before
 * `setComposing`), pass-through handling, raw-Latin commits, and terminal Enter safety.
 */
internal class EngineSinkDispatcher(
    private val onComposingBackspace: () -> Unit = {},
    private val withSink: suspend ((InputSink) -> Unit) -> Unit
) {
    suspend fun syncComposingOnly(snapshot: EngineSnapshot) {
        withSink { sink ->
            if (sink.capabilities.composing) {
                sink.setComposing(snapshot.composingText.takeIf { snapshot.isComposing })
            }
        }
    }

    private suspend fun checkSinkCanExecute(canExecute: () -> Boolean): Boolean {
        var allowed = false
        withSink { if (canExecute()) allowed = true }
        return allowed
    }

    suspend fun applyEngineResult(
        result: KeyProcessResult,
        snapshot: EngineSnapshot,
        canExecute: (() -> Boolean)? = null
    ): Boolean {
        var executed = false
        withSink { sink ->
            if (canExecute != null && !canExecute()) return@withSink
            executed = true
            if (result is KeyProcessResult.CommitText) {
                sink.commitText(result.text)
            }
            if (sink.capabilities.composing) {
                sink.setComposing(snapshot.composingText.takeIf { snapshot.isComposing })
            }
        }
        return executed
    }

    suspend fun flushComposition(engine: InputEngine, canExecute: () -> Boolean = { true }): Boolean {
        if (!engine.state.value.isComposing) return true
        val spaceResult = engine.onKey(EngineKeyEvent(KeyCodes.KEYSYM_SPACE))
        if (spaceResult is KeyProcessResult.CommitText) {
            if (!applyGuardedEngineResult(spaceResult, engine.state.value, canExecute)) {
                if (engine.state.value.isComposing) engine.reset()
                return false
            }
        }
        val after = engine.state.value
        return when {
            after.isComposing -> flushRemainingRawComposing(engine, after.composingText, canExecute)
            spaceResult !is KeyProcessResult.CommitText -> syncGuardedComposingOnly(after, canExecute)
            else -> true
        }
    }

    private suspend fun applyGuardedEngineResult(
        result: KeyProcessResult.CommitText,
        snapshot: EngineSnapshot,
        canExecute: () -> Boolean
    ): Boolean {
        var allowed = true
        withSink { sink ->
            if (!canExecute()) {
                allowed = false
                return@withSink
            }
            sink.commitText(result.text)
            if (sink.capabilities.composing) {
                sink.setComposing(snapshot.composingText.takeIf { snapshot.isComposing })
            }
        }
        return allowed
    }

    private suspend fun flushRemainingRawComposing(
        engine: InputEngine,
        rawComposing: String,
        canExecute: () -> Boolean
    ): Boolean {
        engine.reset()
        var allowed = true
        withSink { sink ->
            if (!canExecute()) {
                allowed = false
                return@withSink
            }
            if (rawComposing.isNotEmpty()) sink.commitText(rawComposing)
            if (sink.capabilities.composing) sink.setComposing(null)
        }
        return allowed
    }

    private suspend fun syncGuardedComposingOnly(snapshot: EngineSnapshot, canExecute: () -> Boolean): Boolean {
        var allowed = true
        withSink { sink ->
            if (!canExecute()) {
                allowed = false
                return@withSink
            }
            if (sink.capabilities.composing) {
                sink.setComposing(snapshot.composingText.takeIf { snapshot.isComposing })
            }
        }
        return allowed
    }

    suspend fun commitRawComposingLatin(engine: InputEngine, canExecute: (() -> Boolean)? = null): Boolean {
        val snap = engine.state.value
        if (!snap.isComposing) return true
        if (canExecute != null && !checkSinkCanExecute(canExecute)) return false
        val mutatedEngine = snap.mode != InputMode.PINYIN_T9
        val rawLatin = if (mutatedEngine) {
            val enterResult = engine.onKey(EngineKeyEvent(KeyCodes.KEYSYM_RETURN))
            if (enterResult is KeyProcessResult.CommitText) {
                enterResult.text
            } else {
                snap.composingText.ifEmpty { snap.preedit }.replace("'", "")
            }
        } else {
            snap.composingText.ifEmpty { snap.preedit }.replace("'", "")
        }
        var allowed = false
        withSink { sink ->
            if (canExecute != null && !canExecute()) return@withSink
            allowed = true
            if (rawLatin.isNotEmpty()) {
                sink.commitText(rawLatin)
            }
            if (sink.capabilities.composing) {
                sink.setComposing(null)
            }
        }
        if ((allowed || canExecute == null || mutatedEngine) && engine.state.value.isComposing) {
            engine.reset()
        }
        return allowed
    }

    suspend fun dispatchEngineKey(engine: InputEngine, event: EngineKeyEvent) {
        val wasComposing = engine.state.value.isComposing
        val isChord = (event.mask and CHORD_MODIFIER_MASK) != 0
        val result = engine.onKey(event)
        when (result) {
            is KeyProcessResult.PassThrough -> applyPassThrough(engine, wasComposing, isChord) { sink ->
                if (!isChord) {
                    KeyCodes.charForKeysym(event.keysym)?.let { ch ->
                        if (!Character.isISOControl(ch)) {
                            sink.commitText(ch.toString())
                        }
                    }
                }
            }
            else -> applyEngineResult(result, engine.state.value)
        }
    }

    suspend fun dispatchBackspace(engine: InputEngine) {
        val wasComposing = engine.state.value.isComposing
        val result = engine.onKey(EngineKeyEvent(KeyCodes.KEYSYM_BACKSPACE))
        if (wasComposing) onComposingBackspace()
        when (result) {
            is KeyProcessResult.PassThrough -> applyPassThrough(engine, wasComposing) { sink ->
                sink.deleteBackward(1)
            }
            else -> applyEngineResult(result, engine.state.value)
        }
    }

    suspend fun dispatchSpace(engine: InputEngine) {
        val wasComposing = engine.state.value.isComposing
        val result = engine.onKey(EngineKeyEvent(KeyCodes.KEYSYM_SPACE))
        when (result) {
            is KeyProcessResult.PassThrough -> applyPassThrough(engine, wasComposing) { sink ->
                sink.commitText(" ")
            }
            else -> applyEngineResult(result, engine.state.value)
        }
    }

    suspend fun dispatchEnter(
        engine: InputEngine,
        constraints: InputConstraints,
        editorContext: EditorContext,
        canExecute: (() -> Boolean)? = null
    ) {
        val snapBefore = engine.state.value
        val wasComposing = snapBefore.isComposing
        if (!wasComposing) {
            withSink { sink ->
                if (canExecute != null && !canExecute()) return@withSink
                dispatchEnterToSink(sink, constraints, editorContext)
            }
            return
        }
        if (canExecute != null && !checkSinkCanExecute(canExecute)) return
        if (constraints.kind == FieldKind.TERMINAL) {
            dispatchTerminalComposingEnter(engine, snapBefore.mode, canExecute)
            return
        }

        val result = engine.onKey(EngineKeyEvent(KeyCodes.KEYSYM_RETURN))
        when (result) {
            is KeyProcessResult.PassThrough -> applyPassThrough(engine, wasComposing, canExecute = canExecute) { sink ->
                dispatchEnterToSink(sink, constraints, editorContext)
            }
            else -> if (!applyEngineResult(result, engine.state.value, canExecute) &&
                canExecute != null &&
                engine.state.value.isComposing
            ) {
                engine.reset()
            }
        }
    }

    private suspend fun dispatchTerminalComposingEnter(
        engine: InputEngine,
        mode: InputMode,
        canExecute: (() -> Boolean)?
    ) {
        if (mode == InputMode.PINYIN_T9) {
            commitRawComposingLatin(engine, canExecute)
            return
        }
        val result = engine.onKey(EngineKeyEvent(KeyCodes.KEYSYM_RETURN))
        val applied = if (result is KeyProcessResult.PassThrough) {
            commitRawComposingLatin(engine, canExecute)
        } else {
            applyEngineResult(result, engine.state.value, canExecute)
        }
        if (!applied && canExecute != null && engine.state.value.isComposing) {
            engine.reset()
        }
    }

    private fun dispatchEnterToSink(sink: InputSink, constraints: InputConstraints, editorContext: EditorContext) {
        if (sink.capabilities.rawKeys || constraints.kind == FieldKind.TERMINAL) {
            sink.sendKey(KeyCodes.KEYCODE_ENTER)
        } else {
            when (val behavior = editorContext.resolveEnterBehavior()) {
                EnterBehavior.Newline -> sink.sendKey(KeyCodes.KEYCODE_ENTER)
                is EnterBehavior.EditorAction -> sink.performEditorAction(behavior.actionId)
            }
        }
    }

    private suspend fun applyPassThrough(
        engine: InputEngine,
        wasComposing: Boolean,
        isChord: Boolean = false,
        canExecute: (() -> Boolean)? = null,
        defaultAction: (InputSink) -> Unit
    ) {
        val snap = engine.state.value
        if (snap.isComposing) {
            val rawComposing = snap.composingText
            withSink { sink ->
                if (canExecute != null && !canExecute()) return@withSink
                if (!isChord && rawComposing.isNotEmpty()) {
                    sink.commitText(rawComposing)
                }
                if (sink.capabilities.composing) {
                    sink.setComposing(null)
                }
                defaultAction(sink)
            }
            if (engine.state.value.isComposing) engine.reset()
        } else {
            withSink { sink ->
                if (canExecute != null && !canExecute()) return@withSink
                if (wasComposing && sink.capabilities.composing) {
                    sink.setComposing(null)
                }
                defaultAction(sink)
            }
        }
    }

    companion object {
        private const val CHORD_MODIFIER_MASK: Int =
            KeyCodes.MASK_CONTROL or KeyCodes.MASK_ALT or KeyCodes.MASK_SUPER
    }
}

@Suppress("LongParameterList")
internal suspend fun syncEngineForConstraintsTransition(
    engine: InputEngine,
    sinkDispatcher: EngineSinkDispatcher,
    before: DerivedKeyboardState,
    after: DerivedKeyboardState,
    restarting: Boolean,
    privacyChangedComposing: Boolean,
    syncSchemaIfChanged: (InputEngine, DerivedKeyboardState) -> Unit,
    syncSchemaWithCleanup: suspend (InputEngine, DerivedKeyboardState, DerivedKeyboardState) -> Unit
) {
    if (!restarting) {
        engine.reset()
        syncSchemaIfChanged(engine, after)
        sinkDispatcher.syncComposingOnly(engine.state.value)
    } else {
        syncSchemaWithCleanup(engine, before, after)
        if (privacyChangedComposing) {
            sinkDispatcher.syncComposingOnly(engine.state.value)
        }
    }
}

@Suppress("LongParameterList")
internal fun resolveRememberedLanguage(
    restarting: Boolean,
    prefs: KeyboardPrefs,
    effective: InputConstraints,
    editorContext: EditorContext,
    languageMemory: LanguageMemoryStore,
    memoryKey: String?
): Language? =
    if (!restarting && !prefs.incognito && LanguageMemoryStore.isEligibleForMemory(effective, editorContext)) {
        languageMemory.get(memoryKey)
    } else {
        null
    }

@Suppress("LongParameterList")
internal fun buildControllerUiState(
    isEngineReady: Boolean,
    engineIssue: EngineIssue?,
    isUsingFallbackEngine: Boolean,
    snapshot: EngineSnapshot,
    heightFraction: Float,
    isOverlayMode: Boolean,
    editorContext: EditorContext,
    prefs: KeyboardPrefs,
    session: SessionState,
    effectiveConstraints: InputConstraints,
    derived: DerivedKeyboardState,
    windowItems: List<dev.duoime.core.model.WindowCandidateItem>,
    hasMoreWindow: Boolean,
    clipboardEntries: List<ClipboardEntry>,
    clipboardRecordingEnabled: Boolean,
    handwritingStatus: dev.duoime.core.handwriting.HandwritingStatus,
    hostOwnsHeight: Boolean = false,
    hostModifiers: HostModifiers = HostModifiers.NONE,
    extensionModifiers: ExtensionModifierState = ExtensionModifierState.NONE,
    brakedHoldToken: Long? = null,
    asciiLatchActive: Boolean = false,
    activePostureKey: String? = null,
    symbolUsageCounts: Map<String, Int> = emptyMap(),
    prefixEnglishActive: Boolean = false,
    recentEmojis: List<String> = emptyList(),
    recentKaomoji: List<String> = emptyList()
): KeyboardUiState = KeyboardUiState(
    isEngineReady = isEngineReady,
    engineIssue = engineIssue,
    isUsingFallbackEngine = isUsingFallbackEngine,
    snapshot = snapshot,
    activeLayout = resolveKeyboardLayout(
        derived = derived,
        prefs = prefs,
        isComposing = snapshot.isComposing,
        chordActive = mergeEffectiveModifiers(hostModifiers, extensionModifiers).hasChordModifier || prefixEnglishActive
    ),
    shifted = derived.shifted,
    includeNumberRow = derived.includeNumberRow,
    heightFraction = resolveEffectiveHeightFraction(heightFraction, derived, hostOwnsHeight),
    isOverlayMode = isOverlayMode,
    editorContext = editorContext,
    prefs = prefs,
    session = session,
    constraints = effectiveConstraints,
    derived = derived,
    windowCandidates = windowItems,
    hasMoreWindowCandidates = hasMoreWindow,
    clipboardState = buildClipboardState(clipboardEntries, clipboardRecordingEnabled, derived, editorContext),
    handwritingStatus = handwritingStatus,
    isSelectionActive = isCandidateSelectionActive(snapshot, windowItems, derived),
    hostModifiers = hostModifiers,
    extensionModifiers = extensionModifiers,
    brakedHoldToken = brakedHoldToken,
    asciiLatchActive = asciiLatchActive,
    activePostureKey = activePostureKey,
    symbolUsageCounts = symbolUsageCounts,
    recentEmojis = recentEmojis,
    recentKaomoji = recentKaomoji
)
