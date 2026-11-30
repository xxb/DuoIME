// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.EngineOptions
import dev.duoime.core.engine.InputEngine
import dev.duoime.core.engine.InputSink
import dev.duoime.core.engine.TrailingDeleteResult
import dev.duoime.core.handwriting.HandwritingResult
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.ClipboardEntry
import dev.duoime.core.model.DerivedKeyboardState
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.EngineSnapshot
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
    val sketchBoardState: SketchBoardState
) {
    private val sinkDispatcher = EngineSinkDispatcher { block -> withSink(block) }
    private val guardedBridge = GuardedActionBridge(
        sinkProvider = activeSinkRef::get,
        coroutineDispatcher = config.sinkDispatcher,
        commitDirectText = ::handleDirectText,
        dispatchFallbackAction = ::handleKeyAction,
        publishState = ::publishState
    )

    private var activeSchemaIds: Map<InputMode, String> = config.modeSchemaIds
    private var activeChineseSchemeSchemaIds: Map<ChineseScheme, String> = config.chineseSchemeSchemaIds
    private var currentFallbackEngineFactory: (suspend () -> InputEngine)? = fallbackEngineFactory
    private var engineIssue: EngineIssue? = null
    private var isUsingFallbackEngine: Boolean = false
    private var prefs: KeyboardPrefs = config.initialPrefs
    private var session: SessionState = SessionState()
    private var constraints: InputConstraints = InputConstraints()
    private var hostLangKeyPlacement: LangKeyPlacement = LangKeyPlacement.TOOLBAR
    private var hostInitialSymbolTab: SymbolTabId = SymbolTabId.COMMON
    private var hostToolbarMode: ToolbarMode = ToolbarMode.FULL
    private var languageMemoryKey: String? = config.languageMemoryKey
    private val languageMemory = LanguageMemoryStore()
    private val candidateWindow = CandidateWindowTracker()
    private var lastSelectedSchemaId: String? = null
    private var heightFraction: Float = DisplayPlacementPolicy.clampHeightFraction(config.initialHeightFraction)
    private var isOverlayMode: Boolean = config.initialOverlayMode
    private var editorContext: EditorContext = EditorContext()
    private var clipboardEntries: List<ClipboardEntry> = emptyList()
    private var clipboardRecordingEnabled: Boolean = true

    private val handwriting = HandwritingSessionCoordinator(
        scope = scope,
        recognitionDispatcher = config.engineDispatcher,
        sinkDispatcher = config.sinkDispatcher,
        recognizerFactory = config.handwritingRecognizerFactory,
        s2tTransform = config.handwritingS2tTransform,
        debounceMs = config.handwritingDebounceMs
    )

    private val _uiState = MutableStateFlow(buildUiState(isEngineReady = false, snapshot = EngineSnapshot.EMPTY))
    val uiState: StateFlow<KeyboardUiState> = _uiState.asStateFlow()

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
            var activeEngine = applyInitialBootSafely(boot)
            currentEngine = activeEngine
            for (event in eventChannel) {
                activeEngine = when (event) {
                    is ControllerEvent.ReloadEngine -> handleReloadEngine(activeEngine, event)
                    is ControllerEvent.RunWithEngine -> handleRunWithEngine(activeEngine, event)
                    else -> activeEngine.also { processEventSafely(it, event) }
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

    @Suppress("TooGenericExceptionCaught")
    private suspend fun applyInitialBootSafely(boot: EngineBootstrapResult): InputEngine = try {
        applyBootstrappedEngine(boot)
    } catch (cancelled: CancellationException) {
        withContext(NonCancellable) { closeEngineSafely(boot.engine) }
        throw cancelled
    } catch (error: Throwable) {
        withContext(NonCancellable) { closeEngineSafely(boot.engine) }
        applyBootstrappedEngine(passThroughFallbackResult(activeSchemaIds, activeChineseSchemeSchemaIds, error))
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
            boot.chineseSchemeSchemaIds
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

    @Suppress("TooGenericExceptionCaught")
    private suspend fun handleReloadEngine(prev: InputEngine, event: ControllerEvent.ReloadEngine): InputEngine {
        resetEngineSafely(prev)
        clearSinkComposingSafely(sinkDispatcher)
        candidateWindow.reset()
        val boot = bootstrapControllerEngine(
            event.modeSchemaIds,
            event.chineseSchemeSchemaIds,
            event.engineFactory,
            event.fallbackEngineFactory
        )
        return try {
            val next = applyBootstrappedEngine(boot)
            currentFallbackEngineFactory = event.fallbackEngineFactory
            withContext(NonCancellable) { closeEngineIfDistinct(prev, next) }
            next
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { closeEngineIfDistinct(boot.engine, prev) }
            throw cancelled
        } catch (error: Throwable) {
            withContext(NonCancellable) { closeEngineIfDistinct(boot.engine, prev) }
            engineIssue = EngineIssue(EngineIssueKind.PERSISTENT, "Reload: ${errorClassTag(error)}")
            resetEngineSafely(prev)
            publishState(prev)
            prev
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun processEventSafely(engine: InputEngine, event: ControllerEvent) {
        try {
            processEvent(engine, event)
            if (engineIssue?.kind == EngineIssueKind.TRANSIENT && isEngineInputEvent(event)) {
                engineIssue = null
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
        publishState(engine)
    }

    private suspend fun processEvent(engine: InputEngine, event: ControllerEvent) {
        when (event) {
            is ControllerEvent.Action -> dispatchActorActionEvent(
                EngineActionContext(engine, sinkDispatcher, constraints, editorContext),
                event,
                guardedBridge
            )
            is ControllerEvent.Nav -> handleNavCommand(engine, event.command)
            is ControllerEvent.SelectCandidate -> handleSelectCandidate(engine, event.indexOnPage)
            is ControllerEvent.SelectWindowCandidate -> handleSelectWindowCandidate(engine, event.globalIndex)
            is ControllerEvent.LoadMoreCandidates -> {
                val prevHasMore = candidateWindow.hasMore
                if (candidateWindow.loadMore(engine) || candidateWindow.hasMore != prevHasMore) {
                    publishState(engine)
                }
            }
            is ControllerEvent.SelectSyllable -> handleSyllableMutation(engine) { engine.selectSyllable(event.index) }
            is ControllerEvent.UnlockSyllablesFrom ->
                handleSyllableMutation(engine) { engine.unlockSyllablesFrom(event.fromIndex) }
            is ControllerEvent.Page -> if (engine.page(event.forward)) publishState(engine)
            is ControllerEvent.ExtensionButton -> dispatchExtensionButtonAction(
                button = event.button,
                onSendText = { text -> handleDirectText(engine, text) },
                withSink = { block -> withSink(block) }
            )
            else -> processLifecycleEvent(engine, event)
        }
    }

    private suspend fun processLifecycleEvent(engine: InputEngine, event: ControllerEvent) {
        when (event) {
            is ControllerEvent.EditorChanged -> {
                editorContext = event.context
                applyConstraintsTransition(engine, event.context.toInputConstraints(), event.restarting)
            }
            is ControllerEvent.ConstraintsChanged ->
                applyConstraintsTransition(engine, event.constraints, event.restarting)
            is ControllerEvent.PrefsChanged -> handlePrefsChanged(engine, event.prefs)
            is ControllerEvent.HostStateChanged -> handleHostStateChanged(engine, event)
            is ControllerEvent.HostPolicyChanged -> handleHostPolicyChanged(engine, event)
            is ControllerEvent.DismissEngineError -> {
                engineIssue = null
                publishState(engine)
            }
            is ControllerEvent.Reset -> handleReset(engine)
            is ControllerEvent.UpdateSchemaMappings -> handleUpdateSchemaMappings(engine, event)
            is ControllerEvent.ClipboardStateChanged -> {
                clipboardEntries = event.entries
                clipboardRecordingEnabled = event.recordingEnabled
                publishState(engine)
            }
            is ControllerEvent.HandwritingStrokeStarted,
            is ControllerEvent.HandwritingStrokesChanged,
            is ControllerEvent.HandwritingRecognized,
            is ControllerEvent.ReloadHandwritingModel -> handleHandwritingEvent(engine, event)
            else -> handleVoiceControllerEvent(
                EngineActionContext(engine, sinkDispatcher, constraints, editorContext),
                event,
                guardedBridge
            )
        }
    }

    private suspend fun handleReset(engine: InputEngine) {
        engine.reset()
        sinkDispatcher.syncComposingOnly(engine.state.value)
        handwriting.clearCandidates(bumpRevision = true)
        collapseExpanded()
        withContext(config.sinkDispatcher) { sketchBoardState.clearHandwritingStrokesSilent() }
        publishState(engine)
    }

    private suspend fun handleHandwritingEvent(engine: InputEngine, event: ControllerEvent) {
        val changed = handwriting.handleEvent(
            event = event,
            engine = engine,
            engineSinkDispatcher = sinkDispatcher,
            derived = currentDerived(),
            variant = prefs.variant,
            onResult = ::onHandwritingResult,
            collapseExpanded = ::collapseExpanded
        )
        if (changed) publishState(engine)
    }

    private suspend fun handleSyllableMutation(engine: InputEngine, mutate: () -> Boolean) {
        if (mutate()) {
            sinkDispatcher.syncComposingOnly(engine.state.value)
            publishState(engine)
        }
    }

    private fun handleHostStateChanged(engine: InputEngine, event: ControllerEvent.HostStateChanged) {
        event.isOverlay?.let { isOverlayMode = it }
        if (event.memoryKeyUpdate) languageMemoryKey = event.languageMemoryKey
        event.heightFraction?.let { resolveHeightFractionUpdate(heightFraction, it)?.let { h -> heightFraction = h } }
        publishState(engine)
    }

    private fun handleHostPolicyChanged(engine: InputEngine, event: ControllerEvent.HostPolicyChanged) {
        val prevTab = hostInitialSymbolTab
        hostLangKeyPlacement = event.langKeyPlacement
        hostInitialSymbolTab = event.initialSymbolTab
        hostToolbarMode = event.toolbarMode
        session = resolveHostPolicyUpdatedSession(session, prevTab, editorContext, effectiveConstraints())
        publishState(engine)
    }

    private suspend fun applyConstraintsTransition(
        engine: InputEngine,
        newConstraints: InputConstraints,
        restarting: Boolean
    ) {
        val before = currentDerived()
        constraints = newConstraints
        val effective = effectiveConstraints(newConstraints)
        val remembered = resolveRememberedLanguage(
            restarting,
            prefs,
            effective,
            editorContext,
            languageMemory,
            resolveMemoryKey(editorContext)
        )
        val updated = KeyboardNavReducer.enterEditor(prefs, session, effective, remembered, restarting)
        prefs = updated.prefs
        session = updated.session
        val after = currentDerived()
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
            ::syncEngineSchemaIfChanged,
            ::syncSchemaWithComposingCleanup
        )
        syncSketchBoardTransition(sketchBoardState, before, after, config.sinkDispatcher, freshEditor = !restarting)
        syncHandwritingTransition(engine, before, after)
        publishState(engine)
    }

    private suspend fun handlePrefsChanged(engine: InputEngine, updatedPrefs: KeyboardPrefs) {
        val before = currentDerived()
        val previousVariant = prefs.variant
        val previousIncognito = prefs.incognito
        val prevSnap = engine.state.value
        prefs = updatedPrefs
        val after = currentDerived()
        if (updatedPrefs.variant != previousVariant || engine.state.value.variant != updatedPrefs.variant) {
            engine.setOption(EngineOptions.TRADITIONALIZATION, prefs.variant == ChineseVariant.TRADITIONAL)
        }
        val privacyChanged = (
            updatedPrefs.incognito != previousIncognito || after.effectiveIncognito != before.effectiveIncognito
            ) && run {
            applyEnginePrivacyOptions(engine, prefs, effectiveConstraints(), editorContext)
            composingChangedAfterPrivacy(prevSnap, engine.state.value)
        }
        syncSchemaWithComposingCleanup(engine, before, after)
        syncSketchBoardTransition(sketchBoardState, before, after, config.sinkDispatcher)
        syncHandwritingTransition(engine, before, after)
        if (updatedPrefs.variant != previousVariant) retriggerHandwritingForVariant(after)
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
                applyInitialBootSafely(
                    bootstrapClosedEngineFallback(
                        activeSchemaIds,
                        activeChineseSchemeSchemaIds,
                        currentFallbackEngineFactory
                    )
                )
            },
            onActivePublished = { schemaId ->
                lastSelectedSchemaId = schemaId
                publishState(engine)
            }
        )

    private suspend fun handleNavCommand(engine: InputEngine, command: NavCommand) {
        val previousPrefs = prefs
        when (command) {
            is NavCommand.SetVariant -> {
                prefs = prefs.copy(variant = command.variant)
                engine.setOption(EngineOptions.TRADITIONALIZATION, command.variant == ChineseVariant.TRADITIONAL)
                retriggerHandwritingForVariant(currentDerived())
            }
            is NavCommand.SetNumberRow -> prefs = prefs.copy(includeNumberRow = command.enabled)
            is NavCommand.SetReverseFlick -> prefs = prefs.copy(reverseFlickDirection = command.enabled)
            is NavCommand.SetIncognito -> applyIncognitoUpdate(
                engine,
                KeyboardNavReducer.setIncognito(prefs, session, effectiveConstraints(), command.enabled)
            )
            is NavCommand.ToggleIncognito -> applyIncognitoUpdate(
                engine,
                KeyboardNavReducer.toggleIncognito(prefs, session, effectiveConstraints())
            )
            else -> applyReducedNavCommand(engine, command)
        }
        publishState(engine)
        notifyPrefsChangedIfMutated(previousPrefs)
    }

    private suspend fun applyReducedNavCommand(engine: InputEngine, command: NavCommand) {
        val before = currentDerived()
        val effective = effectiveConstraints()
        val outcome = reduceNavTransitionCommand(command, prefs, session, effective) ?: return
        prefs = outcome.update.prefs
        session = outcome.update.session
        val after = currentDerived()
        syncSchemaWithComposingCleanup(engine, before, after)
        syncSketchBoardTransition(sketchBoardState, before, after, config.sinkDispatcher)
        syncHandwritingTransition(engine, before, after)
        if (outcome.recordMemory && !prefs.incognito && LanguageMemoryStore.isEligibleForMemory(effective, editorContext)) {
            languageMemory.put(resolveMemoryKey(editorContext), after.effectiveLanguage)
        }
    }

    private suspend fun applyIncognitoUpdate(engine: InputEngine, update: KeyboardNavUpdate) {
        val previousPrefs = prefs
        val prevSnap = engine.state.value
        prefs = update.prefs
        session = update.session
        if (prefs != previousPrefs) {
            applyEnginePrivacyOptions(engine, prefs, effectiveConstraints(), editorContext)
            if (composingChangedAfterPrivacy(prevSnap, engine.state.value)) {
                sinkDispatcher.syncComposingOnly(engine.state.value)
            }
        }
    }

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
        mapKeyActionToNavCommand(action, prefs)?.let { navCommand ->
            handleNavCommand(engine, navCommand)
            return
        }
        resolveDirectTextAction(action)?.let { (text, keepPanelOpen) ->
            handleDirectText(engine, text, DirectTextOptions(keepPanelOpen = keepPanelOpen))
            return
        }
        val hwOutcome = handwriting.handleKeyAction(
            action,
            currentDerived(),
            sketchBoardState,
            { block -> withSink(block) },
            ::collapseExpanded
        )
        if (hwOutcome == HandwritingKeyOutcome.HANDLED_PUBLISH) return publishState(engine)
        if (hwOutcome == HandwritingKeyOutcome.HANDLED_NO_PUBLISH) return
        val handledByEngine = dispatchEngineKeyAction(
            ctx = EngineActionContext(engine, sinkDispatcher, constraints, editorContext),
            action = action,
            withSink = { block -> withSink(block) },
            publishState = { publishState(engine) }
        )
        if (handledByEngine) return
        when (action) {
            is KeyAction.SelectSyllable -> handleSyllableMutation(engine) { engine.selectSyllable(action.index) }
            is KeyAction.UnlockSyllablesFrom ->
                handleSyllableMutation(engine) { engine.unlockSyllablesFrom(action.fromIndex) }
            is KeyAction.PasteLatestClipboard -> handlePasteLatestClipboard(engine)
            is KeyAction.SetHeightFraction -> setHeightFraction(engine, action.fraction, action.persist)
            is KeyAction.CycleHeight -> cycleHeightPreset(engine)
            else -> dispatchHostCallbackAction(action, hostCallbacks, config.sinkDispatcher)
        }
    }

    private suspend fun handlePasteLatestClipboard(engine: InputEngine) {
        val direct = resolveDirectPasteCandidate(hostCallbacks, clipboardEntries, config.sinkDispatcher)
        if (direct != null) {
            handleDirectText(
                engine,
                direct
            )
        } else {
            handleNavCommand(engine, NavCommand.OpenPanel(KeyboardPanel.CLIPBOARD, null))
        }
    }

    private suspend fun setHeightFraction(engine: InputEngine, fraction: Float, persist: Boolean) {
        resolveHeightFractionUpdate(heightFraction, fraction)?.let { updated ->
            heightFraction = updated
            publishState(engine)
        }
        if (persist) {
            val persisted = heightFraction
            withContext(config.sinkDispatcher) { hostCallbacks.onHeightFractionChanged(persisted) }
        }
    }

    private suspend fun handleDirectText(
        engine: InputEngine,
        text: String,
        options: DirectTextOptions = DirectTextOptions()
    ): Boolean {
        val beforeDerived = currentDerived()
        val wasInHandwriting = handwriting.isActiveInHandwriting(beforeDerived)
        val committed = commitDirectTextGuarded(
            engine,
            sinkDispatcher,
            config.sinkDispatcher,
            activeSinkRef::get,
            text,
            options
        )
        if (!committed) return false
        if (wasInHandwriting || handwriting.hasCandidates) {
            handwriting.clearCandidates(bumpRevision = true)
            collapseExpanded()
        }
        session = resolvePostDirectTextSession(beforeDerived, prefs, session, effectiveConstraints(), options.keepPanelOpen)
        val afterDerived = currentDerived()
        if (wasInHandwriting) withContext(config.sinkDispatcher) { sketchBoardState.clearHandwritingStrokesSilent() }
        syncSketchBoardTransition(sketchBoardState, beforeDerived, afterDerived, config.sinkDispatcher)
        publishState(engine)
        return true
    }

    private suspend fun handleSelectCandidate(engine: InputEngine, indexOnPage: Int) {
        if (handwriting.isShowingCandidates(currentDerived())) {
            if (handwriting.commitCandidate(indexOnPage, sketchBoardState, { withSink(it) }, ::collapseExpanded)) {
                publishState(engine)
            }
            return
        }
        val result = engine.selectCandidate(indexOnPage)
        val snap = engine.state.value
        candidateWindow.syncWithSnapshot(snap, forceReset = true)
        applyCandidateResultAndPublish(engine, result, snap)
    }

    private suspend fun handleSelectWindowCandidate(engine: InputEngine, globalIndex: Int) {
        if (handwriting.isShowingCandidates(currentDerived())) return handleSelectCandidate(engine, globalIndex)
        applyCandidateResultAndPublish(
            engine,
            candidateWindow.selectWindowCandidate(engine, globalIndex),
            engine.state.value
        )
    }

    private suspend fun applyCandidateResultAndPublish(
        engine: InputEngine,
        result: KeyProcessResult,
        snap: EngineSnapshot
    ) {
        if (result !is KeyProcessResult.PassThrough) sinkDispatcher.applyEngineResult(result, snap)
        publishState(engine)
    }

    private suspend fun cycleHeightPreset(engine: InputEngine) {
        heightFraction = nextHeightPresetFraction(heightFraction, KeyboardController.HEIGHT_PRESETS)
        publishState(engine)
        withContext(config.sinkDispatcher) { hostCallbacks.onHeightFractionChanged(heightFraction) }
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

    private fun resolveMemoryKey(context: EditorContext): String? =
        LanguageMemoryStore.normalizeKey(languageMemoryKey ?: context.packageName)

    private fun effectiveConstraints(base: InputConstraints = constraints): InputConstraints =
        applyHostPolicyDefaults(base, editorContext, hostLangKeyPlacement, hostInitialSymbolTab, hostToolbarMode)

    private fun currentDerived(): DerivedKeyboardState =
        deriveKeyboardState(prefs, session, effectiveConstraints(), activeSchemaIds, activeChineseSchemeSchemaIds)

    private fun collapseExpanded() {
        session = session.copy(candidatesExpanded = false)
    }

    private fun onHandwritingResult(revision: Long, result: HandwritingResult) {
        eventChannel.trySend(ControllerEvent.HandwritingRecognized(revision, result))
    }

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
        val derived = currentDerived()
        val effectiveSnap = handwriting.effectiveSnapshot(engine.state.value, derived, prefs)
        if (!effectiveSnap.isComposing && effectiveSnap.candidates.isEmpty() && session.candidatesExpanded) {
            collapseExpanded()
        }
        val latest = if (handwriting.isShowingCandidates(derived)) {
            effectiveSnap
        } else {
            syncCandidateWindowForPublish(candidateWindow, engine, currentDerived().candidatesExpanded)
        }
        _uiState.value = buildUiState(isEngineReady = true, snapshot = latest)
    }

    private fun buildUiState(isEngineReady: Boolean, snapshot: EngineSnapshot): KeyboardUiState {
        val effective = effectiveConstraints()
        val derived = deriveKeyboardState(prefs, session, effective, activeSchemaIds, activeChineseSchemeSchemaIds)
        val (windowItems, hasMoreWindow) = handwriting.effectiveWindowCandidates(
            candidateWindow.items,
            candidateWindow.hasMore,
            derived
        )
        return buildControllerUiState(
            isEngineReady, engineIssue, isUsingFallbackEngine, snapshot, heightFraction, isOverlayMode,
            editorContext, prefs, session, effective, derived, windowItems, hasMoreWindow,
            clipboardEntries, clipboardRecordingEnabled, handwriting.status
        )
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

private class GuardedActionBridge(
    val sinkProvider: () -> InputSink?,
    val coroutineDispatcher: CoroutineDispatcher,
    val commitDirectText: suspend (InputEngine, String, DirectTextOptions) -> Boolean,
    val dispatchFallbackAction: suspend (InputEngine, KeyAction) -> Unit,
    val publishState: (InputEngine) -> Unit
)

private suspend fun dispatchActorActionEvent(
    ctx: EngineActionContext,
    event: ControllerEvent.Action,
    bridge: GuardedActionBridge
) {
    if (event.canExecute == null) {
        bridge.dispatchFallbackAction(ctx.engine, event.action)
    } else {
        performGuardedKeyAction(ctx, event.action, event.canExecute, bridge)
    }
}

private suspend fun handleVoiceControllerEvent(
    ctx: EngineActionContext,
    event: ControllerEvent,
    bridge: GuardedActionBridge
) {
    when (event) {
        is ControllerEvent.CommitVoiceText -> performGuardedCommitVoiceText(ctx, event, bridge)
        is ControllerEvent.UndoVoiceText -> if (event.expectedText.isNotEmpty() &&
            performGuardedVoiceUndo(
                ctx.engine,
                ctx.sinkDispatcher,
                bridge.coroutineDispatcher,
                bridge.sinkProvider,
                event
            )
        ) {
            bridge.publishState(ctx.engine)
        }
        else -> Unit
    }
}

private suspend fun performGuardedKeyAction(
    ctx: EngineActionContext,
    action: KeyAction,
    canExecute: () -> Boolean,
    bridge: GuardedActionBridge
): Boolean {
    if (!withContext(bridge.coroutineDispatcher) { canExecute() }) return false
    return when (action) {
        is KeyAction.Enter -> {
            ctx.sinkDispatcher.dispatchEnter(ctx.engine, ctx.constraints, ctx.editorContext, canExecute)
            bridge.publishState(ctx.engine)
            true
        }
        is KeyAction.Newline -> bridge.commitDirectText(
            ctx.engine,
            "\n",
            DirectTextOptions(keepPanelOpen = true, canExecute = canExecute, requireSink = true)
        )
        else -> {
            bridge.dispatchFallbackAction(ctx.engine, action)
            true
        }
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
    val postAction = event.postCommitAction
    if (committed && postAction != null) {
        performGuardedKeyAction(ctx, postAction, event.canExecute, bridge)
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
