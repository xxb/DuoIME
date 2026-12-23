// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.EngineOptions
import dev.duoime.core.engine.InputEngine
import dev.duoime.core.engine.InputSink
import dev.duoime.core.engine.TrailingDeleteResult
import dev.duoime.core.handwriting.HandwritingResult
import dev.duoime.core.layout.ExpressiveCatalog
import dev.duoime.core.layout.isTrackableSymbol
import dev.duoime.core.layout.recordSymbolUsageInMap
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.ClipboardEntry
import dev.duoime.core.model.DerivedKeyboardState
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.GamepadKeymap
import dev.duoime.core.model.HostModifiers
import dev.duoime.core.model.InputConstraints
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.KeyAction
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
import dev.duoime.core.model.deriveKeyboardState
import dev.duoime.core.model.toInputConstraints
import dev.duoime.core.policy.DisplayPlacementPolicy
import dev.duoime.ui.sketch.SketchBoardState
import java.text.BreakIterator
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * Single-actor runtime state machine backing [KeyboardController].
 *
 * Serializes every engine, navigation, sketch, and handwriting event through [eventChannel] on
 * `config.engineDispatcher` while keeping [KeyboardController] as a thin `@Stable` public facade.
 *
 * Transient state cleanup contract:
 * - `EditorChanged(restarting = false)`: clears `backspaceHoldBrake`, `shiftHoldTracker`,
 *   `extensionModifierTracker`, `asciiLatch`, and resets engine composing.
 * - `Reset` (including selection/cursor updates): clears `backspaceHoldBrake`, `shiftHoldTracker`,
 *   `asciiLatch`, `session.shiftHeld`, and engine/handwriting composing; intentionally preserves
 *   `extensionModifierTracker` so cursor taps do not unlock a latched/locked Ctrl/Alt/Meta.
 * - `ReloadEngine`: clears `backspaceHoldBrake`, `asciiLatch`, candidate window, and engine state.
 * - `ChordModifierEngaged` (extension Ctrl/Alt/Meta latch or host modifier rising edge): discards
 *   composing/handwriting, clears `asciiLatch`, and closes non-grid panels (Sketch/Clipboard/Voice)
 *   to `PRIMARY` without mutating logical language or engine schema; `resolveKeyboardLayout`
 *   temporarily projects US-QWERTY while the chord modifier stays active.
 * - `ChordShortcutFired` (direct `SEND_KEY`/`SEND_TEXT`/`HOST_COMMAND` or guarded hardware chord):
 *   discards composing/handwriting and clears `asciiLatch` without changing language, schema, or panel.
 */
@Suppress("LongParameterList")
internal class KeyboardControllerActor(
    scope: CoroutineScope,
    private val config: KeyboardControllerConfig,
    private val engineFactory: suspend () -> InputEngine,
    private val hostCallbacks: KeyboardHostCallbacks,
    private val fallbackEngineFactory: (suspend () -> InputEngine)?,
    private val activeSinkRef: AtomicReference<InputSink?>,
    private val eventChannel: Channel<ControllerEvent>,
    val sketchBoardState: SketchBoardState,
    private val currentEditorSessionEpoch: () -> Long = { 0L }
) {
    private val sinkDispatcher = EngineSinkDispatcher(
        onComposingBackspace = { predictionBridge.onComposingBackspace() }
    ) { withSink(it) }
    private val guardedBridge = GuardedActionBridge(
        sinkProvider = activeSinkRef::get,
        coroutineDispatcher = config.sinkDispatcher,
        commitDirectText = ::handleDirectText,
        dispatchKeyAction = ::handleKeyAction,
        publishState = ::publishState,
        clearAsciiLatch = { asciiLatch.clear() }
    )

    private var activeSchemaIds: Map<InputMode, String> = config.modeSchemaIds
    private var activeChineseSchemeSchemaIds: Map<ChineseScheme, String> = config.chineseSchemeSchemaIds
    private var currentFallbackEngineFactory: (suspend () -> InputEngine)? = fallbackEngineFactory
    private var engineIssue: EngineIssue? = null
    private var isUsingFallbackEngine: Boolean = false
    private var prefs: KeyboardPrefs = config.initialPrefs
    private var session: SessionState = SessionState()
    private var constraints: InputConstraints = InputConstraints()
    private val hostState = ActorHostPresentationState(
        initialHeightFraction = config.initialHeightFraction,
        initialOverlayMode = config.initialOverlayMode,
        initialLanguageMemoryKey = config.languageMemoryKey
    )
    private val languageMemory = LanguageMemoryStore()
    private val candidateWindow = CandidateWindowTracker()
    private var lastSelectedSchemaId: String? = null
    private var editorContext: EditorContext = EditorContext()
    private var activeGamepadKeymap: GamepadKeymap = config.gamepadKeymap
    private var hostModifiers: HostModifiers = HostModifiers.NONE
    private val extensionModifierTracker = ExtensionModifierTracker()
    private val backspaceHoldBrake = BackspaceHoldBrakeTracker()
    private val shiftHoldTracker = ShiftHoldTracker()
    private val asciiLatch = AsciiLatchTracker()
    private var symbolUsageCounts: Map<String, Int> = config.initialSymbolUsageCounts
    private val expressiveRecents = createExpressiveRecentsTracker(config, hostCallbacks)
    private val postureTracker = PostureSchemeTracker(config.initialPostureKey, config.initialPostureScheme)
    private val postureBridge = ActorPostureBridge(
        postureTracker,
        asciiLatch,
        { prefs.chineseScheme },
        ::currentDerived,
        ::syncEngineSchemaIfChanged,
        ::publishState
    )

    private val handwriting = createActorHandwriting(scope, config)
    private val candidateNav = createActorCandidateNavCoordinator(
        candidateWindow, handwriting, sinkDispatcher, sketchBoardState, config.sinkDispatcher,
        ::currentDerived, { prefs }, ::withSink,
        { session = KeyboardNavReducer.toggleCandidateExpand(prefs, session, effectiveConstraints()).session },
        ::collapseExpanded, ::publishState, { predictionBridge.overlayNavDelegate }
    )
    private val predictionBridge = createActorPredictionBridge(
        candidateWindow, { prefs }, { prefs = it }, { session }, { session = it }, { effectiveConstraints() },
        ::currentDerived, { editorContext }, { extensionModifierTracker.hasTransientEnglish(hostModifiers) },
        handwriting::isShowingCandidates, { activeSinkRef.get()?.capabilities?.composing == true }, { withSink(it) },
        ::collapseExpanded, ::syncSchemaWithComposingCleanup, ::publishState, currentEditorSessionEpoch,
        expressiveRecents.toHooks()
    )
    private val chordBridge = createActorChordBridge(
        { prefs }, ::currentDerived, { effectiveConstraints() }, candidateNav, handwriting, sketchBoardState,
        config.sinkDispatcher, asciiLatch, shiftHoldTracker, { session }, { session = it },
        ::syncHandwritingTransition, predictionBridge::clearOverlays
    )
    private val directActionBridge = createActorDirectActionBridge(
        sinkDispatcher, config.sinkDispatcher, activeSinkRef::get, handwriting, sketchBoardState,
        asciiLatch, hostCallbacks, hostState, candidateNav, shiftHoldTracker, { prefs }, ::currentDerived,
        { effectiveConstraints() }, { session }, { session = it }, ::collapseExpanded, ::publishState,
        predictionBridge::onDirectTextCommitted,
        extensionModifierTracker::clearPrefixEnglish
    ) { engine -> handleNavCommand(engine, NavCommand.OpenPanel(KeyboardPanel.CLIPBOARD, null)) }
    private val composingKeyRouter = createActorComposingKeyRouter(
        candidateNav, sinkDispatcher, extensionModifierTracker, config.sinkDispatcher,
        { constraints }, { editorContext }, ::withSink, ::publishState, asciiLatch,
        onChordModifierEngaged = chordBridge::onChordModifierEngaged,
        onChordShortcutFired = chordBridge::onChordShortcutFired,
        onPostModifiedKeyAction = chordBridge::applyPostModifiedKeyAction
    )

    private val _uiState = MutableStateFlow(buildUiState(isEngineReady = false, snapshot = EngineSnapshot.EMPTY))
    val uiState: StateFlow<KeyboardUiState> = _uiState.asStateFlow()

    private val _isSelectionActive = MutableStateFlow(false)
    val isSelectionActive: StateFlow<Boolean> = _isSelectionActive.asStateFlow()

    private val _prefixEnglishActive = MutableStateFlow(false)
    val prefixEnglishActive: StateFlow<Boolean> = _prefixEnglishActive.asStateFlow()

    init {
        handwriting.attachBoardListener(sketchBoardState) { eventChannel.trySend(it) }
    }

    suspend fun runEventLoop() {
        var currentEngine: InputEngine? = null
        try {
            val boot = bootstrapControllerEngine(
                activeSchemaIds,
                activeChineseSchemeSchemaIds,
                engineFactory,
                fallbackEngineFactory
            )
            var activeEngine = applyActorInitialBootSafely(
                boot = boot,
                activeSchemaIds = activeSchemaIds,
                activeChineseSchemeSchemaIds = activeChineseSchemeSchemaIds,
                applyBoot = ::applyBootstrappedEngine
            )
            currentEngine = activeEngine
            for (event in eventChannel) {
                when (event) {
                    is ControllerEvent.ReloadEngine -> activeEngine = handleReloadEngine(activeEngine, event)
                    is ControllerEvent.RunWithEngine -> {
                        activeEngine = handleRunWithEngine(activeEngine, event)
                        postureBridge.reconcilePostEvent(activeEngine)
                    }
                    else -> processEventSafely(activeEngine, event)
                }
                currentEngine = activeEngine
            }
        } finally {
            withContext(NonCancellable) {
                cancelQueuedEngineRequests(eventChannel)
                handwriting.close()
                closeEngineSafely(currentEngine)
            }
        }
    }

    private fun applyBootstrappedEngine(boot: EngineBootstrapResult): InputEngine {
        val nextPrefs = if (boot.forcedPlainEnglish) prefs.copy(language = Language.ENGLISH) else prefs
        val nextSession = if (boot.forcedPlainEnglish) session.copy(languageOverride = Language.ENGLISH) else session
        val effective = effectiveConstraints()
        val initialDerived = deriveKeyboardState(
            nextPrefs,
            nextSession,
            effective,
            boot.schemaIds,
            boot.chineseSchemeSchemaIds,
            postureSchemeOverride = postureTracker.activeOverride
        )
        configureBootstrappedEngine(boot, initialDerived, nextPrefs, effective, editorContext)
        activeSchemaIds = boot.schemaIds
        activeChineseSchemeSchemaIds = boot.chineseSchemeSchemaIds
        engineIssue = boot.issue
        isUsingFallbackEngine = boot.usedFallback
        prefs = nextPrefs
        session = nextSession
        lastSelectedSchemaId = initialDerived.activeSchemaId
        candidateWindow.reset()
        publishState(boot.engine)
        return boot.engine
    }

    private suspend fun handleReloadEngine(prev: InputEngine, event: ControllerEvent.ReloadEngine): InputEngine {
        backspaceHoldBrake.clear()
        asciiLatch.clear()
        predictionBridge.clearAllAndResetOneShot()
        postureTracker.applyPendingIfIdle(isComposing = false)
        return executeActorReloadEngine(
            prev,
            event,
            sinkDispatcher,
            candidateWindow::reset,
            onApplyBoot = { boot ->
                applyBootstrappedEngine(boot).also { currentFallbackEngineFactory = event.fallbackEngineFactory }
            },
            onReloadFailure = { error ->
                engineIssue = EngineIssue(EngineIssueKind.PERSISTENT, "Reload: ${errorClassTag(error)}")
                resetEngineSafely(prev)
                publishState(prev)
            }
        )
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun processEventSafely(engine: InputEngine, event: ControllerEvent) {
        try {
            processEvent(engine, event)
            val recoveredTransient = engineIssue?.kind == EngineIssueKind.TRANSIENT && isEngineInputEvent(event)
            if (recoveredTransient) {
                engineIssue = null
            }
            val reconciled = postureBridge.reconcilePostEvent(engine)
            if (recoveredTransient && !reconciled) {
                publishState(engine)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            recoverFromEventFailure(engine, error)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun recoverFromEventFailure(engine: InputEngine, error: Throwable) {
        if (engineIssue?.kind != EngineIssueKind.PERSISTENT) {
            engineIssue = EngineIssue(EngineIssueKind.TRANSIENT, "Recovered: ${errorClassTag(error)}")
        }
        resetEngineSafely(engine)
        clearSinkComposingSafely(sinkDispatcher)
        if (postureTracker.applyPendingIfIdle(isComposing = false)) {
            syncEngineSchemaIfChanged(engine, currentDerived())
        }
        publishState(engine)
    }

    private suspend fun processEvent(engine: InputEngine, event: ControllerEvent) {
        when (event) {
            is ControllerEvent.Action -> handleKeyAction(engine, event.action)
            is ControllerEvent.Nav -> handleNavCommand(engine, event.command)
            is ControllerEvent.SetGamepadKeymap -> activeGamepadKeymap = event.keymap
            is ControllerEvent.SetHostModifiers -> {
                val wasChordActive = hostModifiers.hasChordModifier
                hostModifiers = event.modifiers
                if (!wasChordActive && event.modifiers.hasChordModifier) {
                    extensionModifierTracker.clearPrefixEnglish()
                    chordBridge.onChordModifierEngaged(engine)
                }
                publishState(engine)
            }
            else -> {
                val routedEvent = predictionBridge.tryHandleCandidateSelection(engine, event) ?: return
                val clearedForGuardedOrExt =
                    predictionBridge.shouldClearPassiveOnEvent(routedEvent) && predictionBridge.clearPassiveOnly()
                val handled = handleActorHoldOrShiftEvent(
                    routedEvent, backspaceHoldBrake, shiftHoldTracker, engine,
                    currentDerived().panel == KeyboardPanel.PRIMARY, session,
                    { session = it }, { publishState(engine) }
                ) || composingKeyRouter.handleControllerEvent(
                    engine, routedEvent, hostModifiers
                ) { handleDirectText(engine, it) } || candidateNav.processCandidateEvent(
                    engine, routedEvent, activeGamepadKeymap, editorContext.extension?.gamepadPassthrough == true
                )
                if (!handled) {
                    processLifecycleEvent(engine, routedEvent)
                } else {
                    predictionBridge.maybeExitOneShotAfterEvent(engine, routedEvent)
                    if (clearedForGuardedOrExt) publishState(engine)
                }
            }
        }
    }

    private suspend fun processLifecycleEvent(engine: InputEngine, event: ControllerEvent) {
        when (event) {
            is ControllerEvent.EditorChanged -> {
                if (!event.restarting) {
                    backspaceHoldBrake.clear()
                    shiftHoldTracker.reset()
                    extensionModifierTracker.reset()
                }
                editorContext = event.context
                applyConstraintsTransition(engine, event.context.toInputConstraints(), event.restarting)
            }
            is ControllerEvent.ConstraintsChanged ->
                applyConstraintsTransition(engine, event.constraints, event.restarting)
            is ControllerEvent.PrefsChanged -> handlePrefsChanged(engine, event.prefs)
            is ControllerEvent.HostStateChanged -> {
                hostState.applyHostStateChanged(event)
                publishState(engine)
            }
            is ControllerEvent.HostPolicyChanged -> {
                session = hostState.applyHostPolicyChanged(event, session, editorContext) { effectiveConstraints() }
                publishState(engine)
            }
            is ControllerEvent.PostureChanged -> postureBridge.handlePostureChanged(
                engine,
                event.postureKey,
                event.rememberedScheme
            )
            else -> processRuntimeLifecycleEvent(engine, event)
        }
    }

    private suspend fun processRuntimeLifecycleEvent(engine: InputEngine, event: ControllerEvent) {
        when (event) {
            is ControllerEvent.DismissEngineError -> {
                engineIssue = null
                publishState(engine)
            }
            is ControllerEvent.Reset -> {
                backspaceHoldBrake.clear()
                shiftHoldTracker.reset()
                extensionModifierTracker.clearPrefixEnglish()
                asciiLatch.clear()
                predictionBridge.clearOverlays()
                session = session.copy(shiftHeld = false)
                candidateNav.handleReset(engine)
            }
            is ControllerEvent.ExternalSelectionChanged ->
                predictionBridge.onExternalSelectionChanged(engine, event.onSettled)
            is ControllerEvent.UpdateSchemaMappings -> handleUpdateSchemaMappings(engine, event)
            is ControllerEvent.ClipboardStateChanged -> {
                hostState.applyClipboardStateChanged(event)
                publishState(engine)
            }
            is ControllerEvent.HandwritingStrokeStarted,
            is ControllerEvent.HandwritingStrokesChanged,
            is ControllerEvent.HandwritingRecognized,
            is ControllerEvent.ReloadHandwritingModel -> if (
                handwriting.handleEvent(
                    event,
                    engine,
                    sinkDispatcher,
                    currentDerived(),
                    prefs.variant,
                    ::onHandwritingResult,
                    ::collapseExpanded
                )
            ) {
                publishState(engine)
            }
            else -> handleVoiceControllerEvent(
                EngineActionContext(engine, sinkDispatcher, constraints, editorContext),
                event,
                guardedBridge
            )
        }
    }

    private suspend fun applyConstraintsTransition(
        engine: InputEngine,
        newConstraints: InputConstraints,
        restarting: Boolean
    ) {
        val before = currentDerived()
        if (!restarting) postureTracker.applyPendingIfIdle(isComposing = false)
        constraints = newConstraints
        val effective = effectiveConstraints(newConstraints)
        val updated = enterEditorForConstraintsTransition(
            restarting,
            prefs,
            session,
            effective,
            editorContext,
            languageMemory,
            hostState.resolveMemoryKey(editorContext)
        )
        prefs = updated.prefs
        session = updated.session
        val after = currentDerived()
        syncTransientTrackersForConstraintsTransition(restarting, before, after, asciiLatch, extensionModifierTracker)
        predictionBridge.onConstraintsTransition(before, after, restarting, engine.state.value.isComposing)
        syncActorPostConstraintsTransition(
            engine, sinkDispatcher, prefs, effective, editorContext, before, after, restarting,
            sketchBoardState, config.sinkDispatcher, ::syncEngineSchemaIfChanged,
            ::syncSchemaWithComposingCleanup, ::syncHandwritingTransition
        )
        publishState(engine)
    }

    private suspend fun handlePrefsChanged(engine: InputEngine, updatedPrefs: KeyboardPrefs) {
        val before = currentDerived()
        val previousPrefs = prefs
        val prevSnap = engine.state.value
        prefs = updatedPrefs
        val after = currentDerived()
        val privacyChanged = applyActorPrefsEngineSync(
            engine,
            prefs,
            previousPrefs,
            before.effectiveIncognito,
            after.effectiveIncognito,
            prevSnap,
            effectiveConstraints(),
            editorContext
        )
        syncSchemaWithComposingCleanup(engine, before, after)
        syncSketchBoardTransition(sketchBoardState, before, after, config.sinkDispatcher)
        syncHandwritingTransition(engine, before, after)
        asciiLatch.onStateTransition(before, after)
        extensionModifierTracker.onStateTransition(before, after)
        val incognitoChanged = prefs.incognito != previousPrefs.incognito
        predictionBridge.onPrefsChanged(before, after, incognitoChanged, engine.state.value.isComposing)
        if (updatedPrefs.variant != previousPrefs.variant) retriggerHandwritingForVariant(after)
        if (privacyChanged) sinkDispatcher.syncComposingOnly(engine.state.value)
        publishState(engine)
    }

    private suspend fun handleUpdateSchemaMappings(engine: InputEngine, event: ControllerEvent.UpdateSchemaMappings) {
        val before = currentDerived()
        activeSchemaIds = event.modeSchemaIds
        event.chineseSchemeSchemaIds?.let { activeChineseSchemeSchemaIds = it }
        val after = currentDerived()
        syncSchemaWithComposingCleanup(engine, before, after)
        publishState(engine)
    }

    private suspend fun handleRunWithEngine(engine: InputEngine, event: ControllerEvent.RunWithEngine): InputEngine =
        executeActorRunWithEngine(
            engine = engine,
            event = event,
            sinkDispatcher = sinkDispatcher,
            onResetCandidates = { candidateWindow.reset() },
            onClosedFallback = {
                applyActorInitialBootSafely(
                    bootstrapClosedEngineFallback(
                        activeSchemaIds,
                        activeChineseSchemeSchemaIds,
                        currentFallbackEngineFactory
                    ),
                    activeSchemaIds,
                    activeChineseSchemeSchemaIds,
                    ::applyBootstrappedEngine
                )
            },
            onActivePublished = { schemaId ->
                lastSelectedSchemaId = schemaId
                publishState(engine)
            }
        )

    private suspend fun handleNavCommand(engine: InputEngine, command: NavCommand) {
        val previousPrefs = prefs
        applySimplePrefNavCommand(prefs, command)?.let { updated ->
            prefs = updated
            publishState(engine)
            notifyPrefsChangedIfMutated(previousPrefs)
            return
        }
        var postureSchemeChange: Pair<String, ChineseScheme>? = null
        when (command) {
            is NavCommand.SetVariant -> {
                prefs = prefs.copy(variant = command.variant)
                engine.setOption(EngineOptions.TRADITIONALIZATION, command.variant == ChineseVariant.TRADITIONAL)
                predictionBridge.clearPassiveOnly()
                retriggerHandwritingForVariant(currentDerived())
            }
            is NavCommand.SetIncognito -> applyIncognitoUpdate(
                engine,
                KeyboardNavReducer.setIncognito(prefs, session, effectiveConstraints(), command.enabled)
            )
            is NavCommand.ToggleIncognito -> applyIncognitoUpdate(
                engine,
                KeyboardNavReducer.toggleIncognito(prefs, session, effectiveConstraints())
            )
            is NavCommand.ToggleShift -> session = shiftHoldTracker.onDirectShiftTap(session)
            else -> postureSchemeChange = applyReducedNavCommand(engine, command)
        }
        publishState(engine)
        notifyPrefsChangedIfMutated(previousPrefs)
        postureSchemeChange?.let { (postureKey, scheme) ->
            withContext(config.sinkDispatcher) { hostCallbacks.onPostureSchemeChanged(postureKey, scheme) }
        }
    }

    private suspend fun applyReducedNavCommand(engine: InputEngine, command: NavCommand): Pair<String, ChineseScheme>? {
        val before = currentDerived()
        val effective = effectiveConstraints()
        val reduced = reducePostureAwareNavTransition(
            command, KeyboardNavUpdate(prefs, session), effective, before.effectiveChineseScheme, postureTracker
        ) ?: return null
        prefs = reduced.outcome.update.prefs
        session = reduced.outcome.update.session
        val after = currentDerived()
        syncSchemaWithComposingCleanup(engine, before, after)
        syncSketchBoardTransition(sketchBoardState, before, after, config.sinkDispatcher)
        syncHandwritingTransition(engine, before, after)
        asciiLatch.onStateTransition(before, after)
        extensionModifierTracker.onStateTransition(before, after, includePanels = true)
        predictionBridge.onNavTransitionComplete(command, engine.state.value.isComposing)
        if (reduced.outcome.recordMemory && !prefs.incognito && LanguageMemoryStore.isEligibleForMemory(effective, editorContext)) {
            languageMemory.put(hostState.resolveMemoryKey(editorContext), after.effectiveLanguage)
        }
        return reduced.postureSchemeChange
    }

    private suspend fun applyIncognitoUpdate(engine: InputEngine, update: KeyboardNavUpdate) =
        applyActorIncognitoUpdate(
            engine, update, sinkDispatcher, predictionBridge, effectiveConstraints(), editorContext,
            { prefs }, { prefs = it }, { session = it }
        )

    private suspend fun syncSchemaWithComposingCleanup(
        engine: InputEngine,
        before: DerivedKeyboardState,
        after: DerivedKeyboardState
    ) {
        cleanComposingForSchemaTransition(engine, sinkDispatcher, before, after, lastSelectedSchemaId)
        syncEngineSchemaIfChanged(engine, after)
    }

    private suspend fun notifyPrefsChangedIfMutated(previousPrefs: KeyboardPrefs) {
        if (prefs != previousPrefs) {
            val updated = prefs
            withContext(config.sinkDispatcher) { hostCallbacks.onPrefsChanged(updated) }
        }
    }

    private suspend fun handleKeyAction(engine: InputEngine, action: KeyAction) {
        mapKeyActionToNavCommand(action, prefs)?.let { return handleNavCommand(engine, it) }
        val modifiers = mergeEffectiveModifiers(hostModifiers, extensionModifierTracker.state)
        if (composingKeyRouter.dispatchModifiedOrCodeAction(engine, action, modifiers)) {
            predictionBridge.onPostModifiedOrCodeAction(engine, action)
            return
        }
        resolveDirectOrLatchedText(
            action,
            currentDerived(),
            asciiLatch,
            extensionModifierTracker.prefixEnglishActive
        )?.let { (text, keepPanelOpen) ->
            return commitActorDirectTextAndTrackSymbol(
                engine, action, text, keepPanelOpen, currentDerived().effectiveIncognito,
                ::handleDirectText, { symbolUsageCounts }, { symbolUsageCounts = it },
                ::publishState, config.sinkDispatcher, hostCallbacks.onSymbolUsed,
                onExpressiveCommitted = expressiveRecents::recordIfAllowed
            )
        }
        val hwOutcome = handwriting.handleKeyAction(
            action,
            currentDerived(),
            sketchBoardState,
            { block -> withSink(block) },
            ::collapseExpanded
        )
        if (hwOutcome != HandwritingKeyOutcome.NOT_HANDLED) {
            if (hwOutcome == HandwritingKeyOutcome.HANDLED_PUBLISH) publishState(engine)
            return
        }
        val ctx = EngineActionContext(engine, sinkDispatcher, constraints, editorContext)
        dispatchActorPrimaryEngineKeyAction(
            engine, action, ctx, candidateWindow, candidateNav, predictionBridge,
            backspaceHoldBrake, asciiLatch, extensionModifierTracker, currentDerived().panel == KeyboardPanel.PRIMARY,
            { block -> withSink(block) }, { publishState(engine) }, { handleSecondaryKeyAction(engine, action) }
        )
    }

    private suspend fun handleSecondaryKeyAction(engine: InputEngine, action: KeyAction) =
        directActionBridge.dispatchSecondaryAction(engine, action)

    private suspend fun handleDirectText(
        engine: InputEngine,
        text: String,
        options: DirectTextOptions = DirectTextOptions()
    ): Boolean {
        val committed = directActionBridge.commitDirectText(engine, text, options)
        if (committed) predictionBridge.maybeExitOneShotAfterDirectText(engine, text)
        return committed
    }

    private fun syncEngineSchemaIfChanged(engine: InputEngine, derived: DerivedKeyboardState) {
        if (derived.activeSchemaId == lastSelectedSchemaId) return
        selectEngineSchemaWithFallback(engine, derived, activeSchemaIds)
        lastSelectedSchemaId = derived.activeSchemaId
    }

    private suspend inline fun withSink(crossinline block: (InputSink) -> Unit) {
        val sink = activeSinkRef.get() ?: return
        withContext(config.sinkDispatcher) { block(sink) }
    }

    private fun effectiveConstraints(base: InputConstraints = constraints): InputConstraints =
        resolveActorConstraints(base, editorContext, hostState)

    private fun currentDerived(effective: InputConstraints = effectiveConstraints()): DerivedKeyboardState =
        deriveKeyboardState(
            prefs,
            session,
            effective,
            activeSchemaIds,
            activeChineseSchemeSchemaIds,
            postureSchemeOverride = postureTracker.activeOverride
        )

    private fun collapseExpanded(): Unit = run { session = session.copy(candidatesExpanded = false) }
    private fun onHandwritingResult(revision: Long, result: HandwritingResult) =
        eventChannel.trySend(ControllerEvent.HandwritingRecognized(revision, result))
    private suspend fun syncHandwritingTransition(
        engine: InputEngine,
        before: DerivedKeyboardState,
        after: DerivedKeyboardState
    ) = handwriting.syncPanelTransition(
        engine,
        sinkDispatcher,
        before,
        after,
        sketchBoardState,
        prefs.variant,
        ::onHandwritingResult
    )
    private fun retriggerHandwritingForVariant(derived: DerivedKeyboardState) =
        handwriting.retriggerOnVariantChange(derived, prefs.variant, ::onHandwritingResult)

    private fun publishState(engine: InputEngine) {
        val rawEngineSnap = engine.state.value
        val finalSnapshot = predictionBridge.resolvePublishedSnapshot(
            engine,
            handwriting,
            session.candidatesExpanded
        ) { currentDerived().candidatesExpanded }
        val nextState = buildUiState(isEngineReady = true, snapshot = finalSnapshot, rawEngineSnap = rawEngineSnap)
        _uiState.value = nextState
        _isSelectionActive.value = nextState.isSelectionActive
        _prefixEnglishActive.value = extensionModifierTracker.prefixEnglishActive
    }

    private fun buildUiState(
        isEngineReady: Boolean,
        snapshot: EngineSnapshot,
        rawEngineSnap: EngineSnapshot = snapshot
    ): KeyboardUiState {
        val effective = effectiveConstraints()
        val derived = currentDerived(effective)
        val (windowItems, hasMoreWindow) =
            predictionBridge.resolvePublishedWindowCandidates(handwriting, rawEngineSnap, derived)
        return buildControllerUiState(
            isEngineReady, engineIssue, isUsingFallbackEngine, snapshot, hostState.heightFraction,
            hostState.isOverlayMode, editorContext, prefs, session, effective, derived, windowItems,
            hasMoreWindow, hostState.clipboardEntries, hostState.clipboardRecordingEnabled,
            handwriting.status, hostState.ownsHeight, hostModifiers, extensionModifierTracker.state,
            backspaceHoldBrake.brakedHoldToken, asciiLatch.active, postureTracker.activePostureKey,
            symbolUsageCounts, extensionModifierTracker.prefixEnglishActive,
            expressiveRecents.recentEmojis, expressiveRecents.recentKaomoji
        )
    }
}

@Suppress("LongParameterList")
private suspend fun applyActorIncognitoUpdate(
    engine: InputEngine,
    update: KeyboardNavUpdate,
    sinkDispatcher: EngineSinkDispatcher,
    predictionBridge: ActorPredictionBridge,
    effectiveConstraints: InputConstraints,
    editorContext: EditorContext,
    currentPrefs: () -> KeyboardPrefs,
    updatePrefs: (KeyboardPrefs) -> Unit,
    updateSession: (SessionState) -> Unit
) {
    val previousPrefs = currentPrefs()
    val prevSnap = engine.state.value
    updatePrefs(update.prefs)
    updateSession(update.session)
    if (update.prefs != previousPrefs) predictionBridge.onIncognitoUpdated(prevSnap.isComposing)
    applyActorIncognitoPrivacy(
        engine,
        sinkDispatcher,
        previousPrefs,
        prevSnap,
        update.prefs,
        effectiveConstraints,
        editorContext
    )
}

@Suppress("LongParameterList")
private suspend fun commitActorDirectTextAndTrackSymbol(
    engine: InputEngine,
    action: KeyAction,
    text: String,
    keepPanelOpen: Boolean,
    effectiveIncognito: Boolean,
    handleDirectText: suspend (InputEngine, String, DirectTextOptions) -> Boolean,
    symbolUsageCounts: () -> Map<String, Int>,
    updateSymbolUsageCounts: (Map<String, Int>) -> Unit,
    publishState: (InputEngine) -> Unit,
    sinkDispatcher: CoroutineDispatcher,
    onSymbolUsed: (String) -> Unit,
    onExpressiveCommitted: suspend (text: String, effectiveIncognito: Boolean) -> Unit = { _, _ -> }
) {
    val committed = handleDirectText(engine, text, DirectTextOptions(keepPanelOpen = keepPanelOpen))
    if (!committed) return
    val isExpressive = action is KeyAction.CommitPanelSymbol &&
        (ExpressiveCatalog.isKnownEmoji(text) || ExpressiveCatalog.isKnownKaomoji(text))
    if (isExpressive) {
        if (!effectiveIncognito) {
            onExpressiveCommitted(text, false)
            publishState(engine)
        }
    } else if (shouldTrackSymbolUsage(action, text, effectiveIncognito)) {
        updateSymbolUsageCounts(recordSymbolUsageInMap(symbolUsageCounts(), text))
        publishState(engine)
        withContext(sinkDispatcher) { onSymbolUsed(text) }
    }
}

private fun syncTransientTrackersForConstraintsTransition(
    restarting: Boolean,
    before: DerivedKeyboardState,
    after: DerivedKeyboardState,
    asciiLatch: AsciiLatchTracker,
    extensionModifierTracker: ExtensionModifierTracker
) {
    if (!restarting) {
        asciiLatch.clear()
        extensionModifierTracker.clearPrefixEnglish()
    } else {
        asciiLatch.onStateTransition(before, after)
        extensionModifierTracker.onStateTransition(before, after)
    }
}

@Suppress("LongParameterList")
private suspend fun dispatchActorPrimaryEngineKeyAction(
    engine: InputEngine,
    action: KeyAction,
    ctx: EngineActionContext,
    candidateWindow: CandidateWindowTracker,
    candidateNav: CandidateNavCoordinator,
    predictionBridge: ActorPredictionBridge,
    backspaceHoldBrake: BackspaceHoldBrakeTracker,
    asciiLatch: AsciiLatchTracker,
    extensionModifierTracker: ExtensionModifierTracker,
    isPrimaryPanel: Boolean,
    withSink: suspend ((InputSink) -> Unit) -> Unit,
    publishState: () -> Unit,
    handleSecondary: suspend () -> Unit
) {
    val prefixCleared = shouldClearPrefixEnglishOnPrimaryAction(action) && extensionModifierTracker.clearPrefixEnglish()
    if (shouldClearAsciiLatchOnEngineAction(action)) asciiLatch.clear()
    if (action is KeyAction.Space && (candidateWindow.hasLocalHighlight || predictionBridge.hasOverlayHighlight)) {
        if (predictionBridge.commitHighlightedIfOverlay(engine)) return
        predictionBridge.onSpaceWithLocalHighlight()
        return candidateNav.commitHighlightedAndPublish(engine)
    }
    val wasComposingBefore = engine.state.value.isComposing
    predictionBridge.prepareForKeyAction(action)
    if (action is KeyAction.Backspace) {
        return dispatchActorBackspaceWithLatch(
            engine,
            ctx.sinkDispatcher,
            backspaceHoldBrake,
            asciiLatch,
            isPrimaryPanel
        ) {
            if (!wasComposingBefore) predictionBridge.onNonComposingBackspace()
            publishState()
        }
    }
    val handledByEngine = dispatchEngineKeyAction(ctx, action, withSink, publishState)
    if (handledByEngine) {
        predictionBridge.maybeExitOneShotAfterEngineAction(engine, action)
        if (prefixCleared) publishState()
    } else {
        handleSecondary()
        if (prefixCleared) publishState()
    }
}

private class ActorHostPresentationState(
    initialHeightFraction: Float,
    initialOverlayMode: Boolean,
    initialLanguageMemoryKey: String?
) {
    var langKeyPlacement: LangKeyPlacement = LangKeyPlacement.TOOLBAR
    var initialSymbolTab: SymbolTabId = SymbolTabId.COMMON
    var toolbarMode: ToolbarMode = ToolbarMode.FULL
    var ownsHeight: Boolean = false
    var languageMemoryKey: String? = initialLanguageMemoryKey
    var heightFraction: Float = DisplayPlacementPolicy.clampHeightFraction(initialHeightFraction)
    var isOverlayMode: Boolean = initialOverlayMode
    var clipboardEntries: List<ClipboardEntry> = emptyList()
    var clipboardRecordingEnabled: Boolean = true

    fun applyHostStateChanged(event: ControllerEvent.HostStateChanged) {
        event.isOverlay?.let { isOverlayMode = it }
        if (event.memoryKeyUpdate) languageMemoryKey = event.languageMemoryKey
        if (!ownsHeight) {
            event.heightFraction?.let {
                resolveHeightFractionUpdate(heightFraction, it)?.let { h -> heightFraction = h }
            }
        }
    }

    fun applyHostPolicyChanged(
        event: ControllerEvent.HostPolicyChanged,
        session: SessionState,
        editorContext: EditorContext,
        effectiveConstraints: () -> InputConstraints
    ): SessionState {
        val prevTab = initialSymbolTab
        langKeyPlacement = event.langKeyPlacement
        initialSymbolTab = event.initialSymbolTab
        toolbarMode = event.toolbarMode
        ownsHeight = event.hostOwnsHeight
        return resolveHostPolicyUpdatedSession(session, prevTab, editorContext, effectiveConstraints())
    }

    fun applyClipboardStateChanged(event: ControllerEvent.ClipboardStateChanged) {
        clipboardEntries = event.entries
        clipboardRecordingEnabled = event.recordingEnabled
    }

    fun resolveMemoryKey(context: EditorContext): String? =
        LanguageMemoryStore.normalizeKey(languageMemoryKey ?: context.packageName)
}

private suspend fun finalizeDirectTextSession(
    wasInHandwriting: Boolean,
    handwriting: HandwritingSessionCoordinator,
    sketchBoardState: SketchBoardState,
    sinkDispatcher: CoroutineDispatcher,
    collapseExpanded: () -> Unit
) {
    if (wasInHandwriting || handwriting.hasCandidates) {
        handwriting.clearCandidates(bumpRevision = true)
        collapseExpanded()
    }
    if (wasInHandwriting) {
        withContext(sinkDispatcher) { sketchBoardState.clearHandwritingStrokesSilent() }
    }
}

private data class DirectTextOptions(
    val keepPanelOpen: Boolean = false,
    val canExecute: () -> Boolean = { true },
    val requireSink: Boolean = false
)

@Suppress("LongParameterList", "TooGenericExceptionCaught")
private suspend fun commitDirectTextGuarded(
    engine: InputEngine,
    sinkDispatcher: EngineSinkDispatcher,
    coroutineDispatcher: CoroutineDispatcher,
    sinkProvider: () -> InputSink?,
    text: String,
    options: DirectTextOptions
): Boolean {
    val allowedBefore = withContext(coroutineDispatcher) {
        options.canExecute() && (!options.requireSink || sinkProvider() != null)
    }
    if (!allowedBefore) return false
    if (!sinkDispatcher.flushComposition(engine, options.canExecute)) {
        return false
    }
    var committed = false
    withContext(coroutineDispatcher) {
        val sink = sinkProvider()
        if (options.canExecute()) {
            committed = when {
                sink != null -> try {
                    sink.commitTextConfirmed(text)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    false
                }
                !options.requireSink -> true
                else -> false
            }
        }
    }
    return committed
}

private fun shouldClearPrefixEnglishOnPrimaryAction(action: KeyAction): Boolean = when (action) {
    is KeyAction.Space,
    is KeyAction.Enter,
    is KeyAction.Backspace,
    is KeyAction.ClearPreedit,
    is KeyAction.Engine -> true
    else -> false
}

@Suppress("LongParameterList")
private fun createActorDirectActionBridge(
    sinkDispatcher: EngineSinkDispatcher,
    sinkCoroutineDispatcher: CoroutineDispatcher,
    activeSinkProvider: () -> InputSink?,
    handwriting: HandwritingSessionCoordinator,
    sketchBoardState: SketchBoardState,
    asciiLatch: AsciiLatchTracker,
    hostCallbacks: KeyboardHostCallbacks,
    hostState: ActorHostPresentationState,
    candidateNav: CandidateNavCoordinator,
    shiftHoldTracker: ShiftHoldTracker,
    currentPrefs: () -> KeyboardPrefs,
    currentDerived: () -> DerivedKeyboardState,
    effectiveConstraints: () -> InputConstraints,
    sessionProvider: () -> SessionState,
    updateSession: (SessionState) -> Unit,
    collapseExpanded: () -> Unit,
    publishState: (InputEngine) -> Unit,
    onDirectTextCommitted: (String) -> Unit,
    consumePrefixEnglish: () -> Boolean,
    openClipboardPanel: suspend (InputEngine) -> Unit
): ActorDirectActionBridge = ActorDirectActionBridge(
    sinkDispatcher, sinkCoroutineDispatcher, activeSinkProvider, handwriting, sketchBoardState, asciiLatch,
    hostCallbacks, hostState, candidateNav, shiftHoldTracker, currentPrefs, currentDerived, effectiveConstraints,
    sessionProvider, updateSession, collapseExpanded, publishState, onDirectTextCommitted, consumePrefixEnglish,
    openClipboardPanel
)

@Suppress("LongParameterList")
private class ActorDirectActionBridge(
    private val sinkDispatcher: EngineSinkDispatcher,
    private val sinkCoroutineDispatcher: CoroutineDispatcher,
    private val activeSinkProvider: () -> InputSink?,
    private val handwriting: HandwritingSessionCoordinator,
    private val sketchBoardState: SketchBoardState,
    private val asciiLatch: AsciiLatchTracker,
    private val hostCallbacks: KeyboardHostCallbacks,
    private val hostState: ActorHostPresentationState,
    private val candidateNav: CandidateNavCoordinator,
    private val shiftHoldTracker: ShiftHoldTracker,
    private val currentPrefs: () -> KeyboardPrefs,
    private val currentDerived: () -> DerivedKeyboardState,
    private val effectiveConstraints: () -> InputConstraints,
    private val sessionProvider: () -> SessionState,
    private val updateSession: (SessionState) -> Unit,
    private val collapseExpanded: () -> Unit,
    private val publishState: (InputEngine) -> Unit,
    private val onDirectTextCommitted: (String) -> Unit,
    private val consumePrefixEnglish: () -> Boolean,
    private val openClipboardPanel: suspend (InputEngine) -> Unit
) {
    suspend fun dispatchSecondaryAction(engine: InputEngine, action: KeyAction) {
        when (action) {
            is KeyAction.SelectSyllable -> candidateNav.handleSyllableMutation(engine) {
                engine.selectSyllable(action.index)
            }
            is KeyAction.UnlockSyllablesFrom -> candidateNav.handleSyllableMutation(engine) {
                engine.unlockSyllablesFrom(action.fromIndex)
            }
            is KeyAction.PasteLatestClipboard -> {
                val direct = resolveDirectPasteCandidate(
                    hostCallbacks,
                    hostState.clipboardEntries,
                    sinkCoroutineDispatcher
                )
                if (direct != null) commitDirectText(engine, direct) else openClipboardPanel(engine)
            }
            is KeyAction.SetHeightFraction -> applyHeightChangeIfAllowed(engine, action.fraction, action.persist)
            is KeyAction.CycleHeight -> applyHeightChangeIfAllowed(
                engine,
                nextHeightPresetFraction(hostState.heightFraction, KeyboardController.HEIGHT_PRESETS),
                true
            )
            else -> dispatchHostCallbackAction(action, hostCallbacks, sinkCoroutineDispatcher)
        }
    }

    private suspend fun applyHeightChangeIfAllowed(engine: InputEngine, fraction: Float, persist: Boolean) {
        if (hostState.ownsHeight) return
        applyActorHeightUpdate(
            hostState.heightFraction,
            fraction,
            persist,
            hostCallbacks,
            sinkCoroutineDispatcher
        )?.let { updated ->
            hostState.heightFraction = updated
            publishState(engine)
        }
    }

    suspend fun commitDirectText(
        engine: InputEngine,
        text: String,
        options: DirectTextOptions = DirectTextOptions()
    ): Boolean {
        val beforeDerived = currentDerived()
        val effectiveText = asciiLatch.transformDirectText(text)
        val wasInHandwriting = handwriting.isActiveInHandwriting(beforeDerived)
        val committed = commitDirectTextGuarded(
            engine,
            sinkDispatcher,
            sinkCoroutineDispatcher,
            activeSinkProvider,
            effectiveText,
            options
        )
        if (!committed) return false
        finalizeDirectTextSession(
            wasInHandwriting,
            handwriting,
            sketchBoardState,
            sinkCoroutineDispatcher,
            collapseExpanded
        )
        val prevSession = sessionProvider()
        val nextSession = resolvePostDirectTextSession(
            beforeDerived,
            currentPrefs(),
            prevSession,
            effectiveConstraints(),
            options.keepPanelOpen
        )
        updateSession(nextSession)
        if (prevSession.shiftState == ShiftState.ONCE && nextSession.shiftState == ShiftState.OFF) {
            shiftHoldTracker.reset()
        }
        val afterDerived = currentDerived()
        val consumedPrefixEnglish = consumePrefixEnglish()
        if (!consumedPrefixEnglish) {
            updateAsciiLatchAfterDirectText(
                asciiLatch,
                effectiveText,
                afterDerived,
                sinkCoroutineDispatcher,
                hostCallbacks.shouldStartAsciiLatch
            )
        }
        syncSketchBoardTransition(sketchBoardState, beforeDerived, afterDerived, sinkCoroutineDispatcher)
        onDirectTextCommitted(effectiveText)
        publishState(engine)
        return true
    }
}

private class GuardedActionBridge(
    val sinkProvider: () -> InputSink?,
    val coroutineDispatcher: CoroutineDispatcher,
    val commitDirectText: suspend (InputEngine, String, DirectTextOptions) -> Boolean,
    val dispatchKeyAction: suspend (InputEngine, KeyAction) -> Unit,
    val publishState: (InputEngine) -> Unit,
    val clearAsciiLatch: () -> Unit
)

private suspend fun handleVoiceControllerEvent(
    ctx: EngineActionContext,
    event: ControllerEvent,
    bridge: GuardedActionBridge
) {
    when (event) {
        is ControllerEvent.GuardedAction ->
            performGuardedEditorAction(ctx, event.action, event.canExecute, bridge)
        is ControllerEvent.GuardedKeyAction -> {
            if (withContext(bridge.coroutineDispatcher) { event.canExecute() }) {
                bridge.dispatchKeyAction(ctx.engine, event.action)
            }
        }
        is ControllerEvent.CommitVoiceText -> performGuardedCommitVoiceText(ctx, event, bridge)
        is ControllerEvent.UndoVoiceText -> {
            if (event.expectedText.isNotEmpty() &&
                performGuardedVoiceUndo(
                    ctx.engine,
                    ctx.sinkDispatcher,
                    bridge.coroutineDispatcher,
                    bridge.sinkProvider,
                    event
                )
            ) {
                bridge.clearAsciiLatch()
                bridge.publishState(ctx.engine)
            }
        }
        else -> Unit
    }
}

private suspend fun performGuardedEditorAction(
    ctx: EngineActionContext,
    action: GuardedEditorAction,
    canExecute: () -> Boolean,
    bridge: GuardedActionBridge
): Boolean {
    if (!withContext(bridge.coroutineDispatcher) { canExecute() }) return false
    return when (action) {
        GuardedEditorAction.ENTER -> {
            ctx.sinkDispatcher.dispatchEnter(ctx.engine, ctx.constraints, ctx.editorContext, canExecute)
            bridge.clearAsciiLatch()
            bridge.publishState(ctx.engine)
            true
        }
        GuardedEditorAction.NEWLINE -> bridge.commitDirectText(
            ctx.engine,
            "\n",
            DirectTextOptions(keepPanelOpen = true, canExecute = canExecute, requireSink = true)
        )
    }
}

private suspend fun performGuardedCommitVoiceText(
    ctx: EngineActionContext,
    event: ControllerEvent.CommitVoiceText,
    bridge: GuardedActionBridge
) {
    if (event.text.isEmpty()) {
        withContext(bridge.coroutineDispatcher) { event.onResult(false) }
        return
    }
    val committed = bridge.commitDirectText(
        ctx.engine,
        event.text,
        DirectTextOptions(
            keepPanelOpen = event.keepPanelOpen,
            canExecute = event.canExecute,
            requireSink = true
        )
    )
    if (committed) {
        for (bufferedKey in event.postCommitKeys) {
            if (!withContext(bridge.coroutineDispatcher) { event.canExecute() }) break
            bridge.dispatchKeyAction(ctx.engine, bufferedKey)
        }
        event.postCommitAction?.let { postAction ->
            performGuardedEditorAction(ctx, postAction, event.canExecute, bridge)
        }
    }
    withContext(bridge.coroutineDispatcher) { event.onResult(committed) }
}

private suspend fun performGuardedVoiceUndo(
    engine: InputEngine,
    sinkDispatcher: EngineSinkDispatcher,
    coroutineDispatcher: CoroutineDispatcher,
    sinkProvider: () -> InputSink?,
    event: ControllerEvent.UndoVoiceText
): Boolean {
    if (!withContext(coroutineDispatcher) { event.canExecute() && sinkProvider() != null }) return false
    if (!sinkDispatcher.flushComposition(engine, event.canExecute)) return false
    val graphemeCount = countGraphemeClusters(event.expectedText)
    var undone = false
    withContext(coroutineDispatcher) {
        val sink = sinkProvider()
        if (sink != null && event.canExecute()) {
            when (sink.deleteTrailingText(event.expectedText)) {
                TrailingDeleteResult.DELETED -> undone = true
                TrailingDeleteResult.ABORTED -> undone = false
                TrailingDeleteResult.UNSUPPORTED -> if (graphemeCount > 0) {
                    sink.deleteBackward(graphemeCount)
                    undone = true
                }
            }
        }
    }
    return undone
}

internal fun countGraphemeClusters(text: String): Int {
    if (text.isEmpty()) return 0
    val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
    iterator.setText(text)
    var count = 0
    var boundary = iterator.first()
    while (boundary != BreakIterator.DONE) {
        val next = iterator.next()
        if (next != BreakIterator.DONE) count++
        boundary = next
    }
    return count
}

@Suppress("LongParameterList")
private suspend fun executeActorRunWithEngine(
    engine: InputEngine,
    event: ControllerEvent.RunWithEngine,
    sinkDispatcher: EngineSinkDispatcher,
    onResetCandidates: () -> Unit,
    onClosedFallback: suspend () -> InputEngine,
    onActivePublished: (String?) -> Unit
): InputEngine {
    var active = engine
    try {
        val outcome = runEngineActionSafely(engine, event) ?: return active
        onResetCandidates()
        if (engine.isClosed) {
            clearSinkComposingSafely(sinkDispatcher)
            active = onClosedFallback()
        } else {
            val afterSnap = engine.state.value
            syncSinkComposingSafely(sinkDispatcher, afterSnap)
            onActivePublished(afterSnap.schemaId.ifEmpty { null })
        }
        completeRunWithEngine(event, outcome)
        return active
    } finally {
        if (!event.result.isCompleted) {
            event.result.cancel(CancellationException("KeyboardController closed during engine action"))
        }
    }
}

@Suppress("LongParameterList", "TooGenericExceptionCaught")
private suspend fun executeActorReloadEngine(
    prev: InputEngine,
    event: ControllerEvent.ReloadEngine,
    sinkDispatcher: EngineSinkDispatcher,
    onResetCandidates: () -> Unit,
    onApplyBoot: suspend (EngineBootstrapResult) -> InputEngine,
    onReloadFailure: (Throwable) -> Unit
): InputEngine {
    resetEngineSafely(prev)
    clearSinkComposingSafely(sinkDispatcher)
    onResetCandidates()
    val boot = bootstrapControllerEngine(
        event.modeSchemaIds,
        event.chineseSchemeSchemaIds,
        event.engineFactory,
        event.fallbackEngineFactory
    )
    return try {
        val next = onApplyBoot(boot)
        withContext(NonCancellable) { closeEngineIfDistinct(prev, next) }
        next
    } catch (cancelled: CancellationException) {
        withContext(NonCancellable) { closeEngineIfDistinct(boot.engine, prev) }
        throw cancelled
    } catch (error: Throwable) {
        withContext(NonCancellable) { closeEngineIfDistinct(boot.engine, prev) }
        onReloadFailure(error)
        prev
    }
}

@Suppress("LongParameterList")
private suspend fun applyActorIncognitoPrivacy(
    engine: InputEngine,
    sinkDispatcher: EngineSinkDispatcher,
    previousPrefs: KeyboardPrefs,
    prevSnap: EngineSnapshot,
    prefs: KeyboardPrefs,
    effectiveConstraints: InputConstraints,
    editorContext: EditorContext
) {
    if (prefs == previousPrefs) return
    applyEnginePrivacyOptions(engine, prefs, effectiveConstraints, editorContext)
    if (composingChangedAfterPrivacy(prevSnap, engine.state.value)) {
        sinkDispatcher.syncComposingOnly(engine.state.value)
    }
}

private suspend fun applyActorHeightUpdate(
    currentFraction: Float,
    requestedFraction: Float,
    persist: Boolean,
    hostCallbacks: KeyboardHostCallbacks,
    sinkDispatcher: CoroutineDispatcher
): Float? {
    val updated = resolveHeightFractionUpdate(currentFraction, requestedFraction)
    val effective = updated ?: currentFraction
    if (persist) {
        withContext(sinkDispatcher) { hostCallbacks.onHeightFractionChanged(effective) }
    }
    return updated
}

@Suppress("TooGenericExceptionCaught")
private suspend fun applyActorInitialBootSafely(
    boot: EngineBootstrapResult,
    activeSchemaIds: Map<InputMode, String>,
    activeChineseSchemeSchemaIds: Map<ChineseScheme, String>,
    applyBoot: (EngineBootstrapResult) -> InputEngine
): InputEngine = try {
    applyBoot(boot)
} catch (cancelled: CancellationException) {
    withContext(NonCancellable) { closeEngineSafely(boot.engine) }
    throw cancelled
} catch (error: Throwable) {
    withContext(NonCancellable) { closeEngineSafely(boot.engine) }
    applyBoot(passThroughFallbackResult(activeSchemaIds, activeChineseSchemeSchemaIds, error))
}

@Suppress("LongParameterList")
private fun applyActorPrefsEngineSync(
    engine: InputEngine,
    prefs: KeyboardPrefs,
    previousPrefs: KeyboardPrefs,
    beforeEffectiveIncognito: Boolean,
    afterEffectiveIncognito: Boolean,
    prevSnap: EngineSnapshot,
    effectiveConstraints: InputConstraints,
    editorContext: EditorContext
): Boolean {
    if (prefs.variant != previousPrefs.variant || engine.state.value.variant != prefs.variant) {
        engine.setOption(EngineOptions.TRADITIONALIZATION, prefs.variant == ChineseVariant.TRADITIONAL)
    }
    val incognitoChanged = prefs.incognito != previousPrefs.incognito ||
        afterEffectiveIncognito != beforeEffectiveIncognito
    if (!incognitoChanged) return false
    applyEnginePrivacyOptions(engine, prefs, effectiveConstraints, editorContext)
    return composingChangedAfterPrivacy(prevSnap, engine.state.value)
}

@Suppress("LongParameterList")
private fun enterEditorForConstraintsTransition(
    restarting: Boolean,
    prefs: KeyboardPrefs,
    session: SessionState,
    effective: InputConstraints,
    editorContext: EditorContext,
    languageMemory: LanguageMemoryStore,
    memoryKey: String?
): KeyboardNavUpdate {
    val remembered = resolveRememberedLanguage(
        restarting,
        prefs,
        effective,
        editorContext,
        languageMemory,
        memoryKey
    )
    return KeyboardNavReducer.enterEditor(prefs, session, effective, remembered, restarting)
}

@Suppress("LongParameterList")
private suspend fun syncActorPostConstraintsTransition(
    engine: InputEngine,
    sinkDispatcher: EngineSinkDispatcher,
    prefs: KeyboardPrefs,
    effective: InputConstraints,
    editorContext: EditorContext,
    before: DerivedKeyboardState,
    after: DerivedKeyboardState,
    restarting: Boolean,
    sketchBoardState: SketchBoardState,
    coroutineDispatcher: CoroutineDispatcher,
    syncEngineSchemaIfChanged: (InputEngine, DerivedKeyboardState) -> Unit,
    syncSchemaWithComposingCleanup: suspend (InputEngine, DerivedKeyboardState, DerivedKeyboardState) -> Unit,
    syncHandwritingTransition: suspend (InputEngine, DerivedKeyboardState, DerivedKeyboardState) -> Unit
) {
    val prevSnap = engine.state.value
    applyEnginePrivacyOptions(engine, prefs, effective, editorContext)
    val privacyChanged = composingChangedAfterPrivacy(prevSnap, engine.state.value)
    syncEngineForConstraintsTransition(
        engine,
        sinkDispatcher,
        before,
        after,
        restarting,
        privacyChanged,
        syncEngineSchemaIfChanged,
        syncSchemaWithComposingCleanup
    )
    syncSketchBoardTransition(sketchBoardState, before, after, coroutineDispatcher, freshEditor = !restarting)
    syncHandwritingTransition(engine, before, after)
}

@Suppress("LongParameterList")
private fun createActorCandidateNavCoordinator(
    candidateWindow: CandidateWindowTracker,
    handwriting: HandwritingSessionCoordinator,
    sinkDispatcher: EngineSinkDispatcher,
    sketchBoardState: SketchBoardState,
    coroutineDispatcher: CoroutineDispatcher,
    currentDerived: () -> DerivedKeyboardState,
    currentPrefs: () -> KeyboardPrefs,
    withSink: suspend ((InputSink) -> Unit) -> Unit,
    toggleExpanded: () -> Unit,
    collapseExpanded: () -> Unit,
    publishState: (InputEngine) -> Unit,
    overlayNav: () -> OverlayCandidateNavDelegate = { NoOpOverlayCandidateNavDelegate }
): CandidateNavCoordinator = createActorCandidateNav(
    candidateWindow,
    handwriting,
    sinkDispatcher,
    sketchBoardState,
    coroutineDispatcher,
    CandidateNavHooks(
        currentDerived = currentDerived,
        currentPrefs = currentPrefs,
        withSink = withSink,
        toggleExpanded = toggleExpanded,
        collapseExpanded = collapseExpanded,
        publishState = publishState,
        overlayNav = overlayNav
    )
)

private fun createActorHandwriting(
    scope: CoroutineScope,
    config: KeyboardControllerConfig
): HandwritingSessionCoordinator = HandwritingSessionCoordinator(
    scope = scope,
    recognitionDispatcher = config.engineDispatcher,
    sinkDispatcher = config.sinkDispatcher,
    recognizerFactory = config.handwritingRecognizerFactory,
    s2tTransform = config.handwritingS2tTransform,
    debounceMs = config.handwritingDebounceMs
)

private data class PostureNavTransitionResult(
    val outcome: NavTransitionOutcome,
    val postureSchemeChange: Pair<String, ChineseScheme>?
)

private fun reducePostureAwareNavTransition(
    command: NavCommand,
    navState: KeyboardNavUpdate,
    effective: InputConstraints,
    currentEffectiveScheme: ChineseScheme,
    postureSchemeTracker: PostureSchemeTracker
): PostureNavTransitionResult? {
    val explicitScheme = resolveExplicitChineseSchemeCommand(command, currentEffectiveScheme)
    if (explicitScheme == null) {
        val outcome = reduceNavTransitionCommand(command, navState.prefs, navState.session, effective) ?: return null
        return PostureNavTransitionResult(outcome, null)
    }
    val priorGlobalScheme = navState.prefs.chineseScheme
    val reduced = reduceNavTransitionCommand(
        NavCommand.SelectChineseScheme(explicitScheme),
        navState.prefs,
        navState.session,
        effective
    ) ?: return null
    val activeKey = postureSchemeTracker.onExplicitUserSchemeSelected(explicitScheme) ?: return PostureNavTransitionResult(
        reduced,
        null
    )
    return PostureNavTransitionResult(
        outcome = reduced.copy(
            update = reduced.update.copy(
                prefs = reduced.update.prefs.copy(chineseScheme = priorGlobalScheme)
            )
        ),
        postureSchemeChange = activeKey to explicitScheme
    )
}

private fun resolveActorConstraints(
    base: InputConstraints,
    editorContext: EditorContext,
    hostState: ActorHostPresentationState
): InputConstraints = applyHostPolicyDefaults(
    base,
    editorContext,
    hostState.langKeyPlacement,
    hostState.initialSymbolTab,
    hostState.toolbarMode
)

private fun shouldTrackSymbolUsage(action: KeyAction, text: String, effectiveIncognito: Boolean): Boolean =
    !effectiveIncognito &&
        (action is KeyAction.Text || action is KeyAction.CommitPanelSymbol) &&
        !ExpressiveCatalog.isKnownEmoji(text) &&
        !ExpressiveCatalog.isKnownKaomoji(text) &&
        isTrackableSymbol(text)

@Suppress("LongParameterList")
private class ActorPostureBridge(
    private val tracker: PostureSchemeTracker,
    private val asciiLatch: AsciiLatchTracker,
    private val currentGlobalScheme: () -> ChineseScheme,
    private val currentDerived: () -> DerivedKeyboardState,
    private val syncSchema: (InputEngine, DerivedKeyboardState) -> Unit,
    private val publishState: (InputEngine) -> Unit
) {
    fun handlePostureChanged(engine: InputEngine, rawKey: String?, rememberedScheme: ChineseScheme?) {
        val before = currentDerived()
        val isComposing = engine.state.value.isComposing
        if (!tracker.onPostureChanged(rawKey, rememberedScheme, currentGlobalScheme(), isComposing)) {
            return
        }
        val after = currentDerived()
        if (!isComposing) {
            syncSchema(engine, after)
            asciiLatch.onStateTransition(before, after)
        }
        publishState(engine)
    }

    fun reconcilePostEvent(engine: InputEngine): Boolean {
        if (engine.state.value.isComposing) return false
        val before = currentDerived()
        if (!tracker.applyPendingIfIdle(isComposing = false)) return false
        val after = currentDerived()
        syncSchema(engine, after)
        asciiLatch.onStateTransition(before, after)
        publishState(engine)
        return true
    }
}

@Suppress("LongParameterList")
private fun createActorChordBridge(
    currentPrefs: () -> KeyboardPrefs,
    currentDerived: (InputConstraints) -> DerivedKeyboardState,
    effectiveConstraints: () -> InputConstraints,
    candidateNav: CandidateNavCoordinator,
    handwriting: HandwritingSessionCoordinator,
    sketchBoardState: SketchBoardState,
    sinkDispatcher: CoroutineDispatcher,
    asciiLatch: AsciiLatchTracker,
    shiftHoldTracker: ShiftHoldTracker,
    sessionProvider: () -> SessionState,
    updateSession: (SessionState) -> Unit,
    syncHandwritingTransition: suspend (InputEngine, DerivedKeyboardState, DerivedKeyboardState) -> Unit,
    clearPredictionOverlays: () -> Boolean
): ActorChordBridge = ActorChordBridge(
    currentPrefs, currentDerived, effectiveConstraints, candidateNav, handwriting, sketchBoardState, sinkDispatcher,
    asciiLatch, shiftHoldTracker, sessionProvider, updateSession, syncHandwritingTransition, clearPredictionOverlays
)

@Suppress("LongParameterList")
private class ActorChordBridge(
    private val currentPrefs: () -> KeyboardPrefs,
    private val currentDerived: (InputConstraints) -> DerivedKeyboardState,
    private val effectiveConstraints: () -> InputConstraints,
    private val candidateNav: CandidateNavCoordinator,
    private val handwriting: HandwritingSessionCoordinator,
    private val sketchBoardState: SketchBoardState,
    private val sinkDispatcher: CoroutineDispatcher,
    private val asciiLatch: AsciiLatchTracker,
    private val shiftHoldTracker: ShiftHoldTracker,
    private val sessionProvider: () -> SessionState,
    private val updateSession: (SessionState) -> Unit,
    private val syncHandwritingTransition: suspend (InputEngine, DerivedKeyboardState, DerivedKeyboardState) -> Unit,
    private val clearPredictionOverlays: () -> Boolean
) {
    suspend fun onChordModifierEngaged(engine: InputEngine): Boolean {
        val effective = effectiveConstraints()
        val before = currentDerived(effective)
        val cleared = discardTransientComposing(engine, before)
        val prevSession = sessionProvider()
        val nextSession = buildChordSurfaceSession(prevSession, before.panel, effective, shiftHoldTracker)
        val sessionChanged = nextSession != prevSession
        if (sessionChanged) updateSession(nextSession)
        val after = currentDerived(effective)
        syncSketchBoardTransition(sketchBoardState, before, after, sinkDispatcher)
        syncHandwritingTransition(engine, before, after)
        return cleared || sessionChanged
    }

    suspend fun onChordShortcutFired(engine: InputEngine): Boolean {
        val before = currentDerived(effectiveConstraints())
        return discardTransientComposing(engine, before)
    }

    private suspend fun discardTransientComposing(engine: InputEngine, before: DerivedKeyboardState): Boolean {
        val discarded = candidateNav.discardComposingAndHandwritingWithoutPublish(engine)
        if (handwriting.isActiveInHandwriting(before)) {
            handwriting.clearCandidates(bumpRevision = true)
            withContext(sinkDispatcher) { sketchBoardState.clearHandwritingStrokesSilent() }
        }
        val latchCleared = asciiLatch.clear()
        val predictionCleared = clearPredictionOverlays()
        return discarded || latchCleared || predictionCleared
    }

    fun applyPostModifiedKeyAction(action: KeyAction): Boolean {
        val effective = effectiveConstraints()
        val prevSession = sessionProvider()
        val next = resolvePostModifiedKeySession(
            action,
            currentDerived(effective),
            currentPrefs(),
            prevSession,
            effective
        ) ?: return false
        if (prevSession.shiftState == ShiftState.ONCE && next.shiftState == ShiftState.OFF) {
            shiftHoldTracker.reset()
        }
        updateSession(next)
        return true
    }
}

private fun buildChordSurfaceSession(
    session: SessionState,
    currentPanel: KeyboardPanel,
    effectiveConstraints: InputConstraints,
    shiftHoldTracker: ShiftHoldTracker
): SessionState {
    val keepSubPanel = currentPanel == KeyboardPanel.SYMBOL || currentPanel == KeyboardPanel.NUMBER
    val targetPanel = if (keepSubPanel) currentPanel else (effectiveConstraints.forcedPanel ?: KeyboardPanel.PRIMARY)
    val keepShift = targetPanel == KeyboardPanel.PRIMARY
    if (!keepShift && (session.shiftState != ShiftState.OFF || session.shiftHeld)) {
        shiftHoldTracker.reset()
    }
    return session.copy(
        panel = targetPanel,
        panelLocked = if (targetPanel == KeyboardPanel.PRIMARY) false else session.panelLocked,
        drawerOpen = false,
        candidatesExpanded = false,
        sketchExpanded = false,
        shiftState = if (keepShift) session.shiftState else ShiftState.OFF,
        shiftHeld = if (keepShift) session.shiftHeld else false
    )
}

private fun resolvePostModifiedKeySession(
    action: KeyAction,
    before: DerivedKeyboardState,
    prefs: KeyboardPrefs,
    session: SessionState,
    effectiveConstraints: InputConstraints
): SessionState? {
    var next = if (session.shiftState == ShiftState.ONCE) {
        session.copy(shiftState = ShiftState.OFF)
    } else {
        session
    }
    if (action is KeyAction.CommitPanelSymbol &&
        !action.keepOpen &&
        before.panel == KeyboardPanel.SYMBOL &&
        !before.panelLocked
    ) {
        next = KeyboardNavReducer.closePanel(prefs, next, effectiveConstraints).session
    }
    return next.takeIf { it != session }
}
