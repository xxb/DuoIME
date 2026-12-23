// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.EditorSurroundingText
import dev.duoime.core.engine.InputEngine
import dev.duoime.core.engine.InputSink
import dev.duoime.core.engine.TrailingDeleteResult
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.DerivedKeyboardState
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.InputConstraints
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardNavReducer
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.core.model.SessionState
import dev.duoime.core.model.WindowCandidateItem
import dev.duoime.core.protocol.ExtensionActionType
import dev.duoime.core.protocol.ExtensionToolbarButton
import java.util.Locale
import kotlinx.coroutines.delay

@Suppress("LongParameterList")
internal fun createActorPredictionBridge(
    candidateWindow: CandidateWindowTracker,
    currentPrefs: () -> KeyboardPrefs,
    updatePrefs: (KeyboardPrefs) -> Unit,
    sessionProvider: () -> SessionState,
    updateSession: (SessionState) -> Unit,
    effectiveConstraints: () -> InputConstraints,
    currentDerived: () -> DerivedKeyboardState,
    currentEditorContext: () -> EditorContext,
    isChordActive: () -> Boolean,
    isHandwritingShowing: (DerivedKeyboardState) -> Boolean,
    sinkSupportsComposing: () -> Boolean = { false },
    withSink: suspend ((InputSink) -> Unit) -> Unit,
    collapseExpanded: () -> Unit,
    syncSchemaWithComposingCleanup: suspend (InputEngine, DerivedKeyboardState, DerivedKeyboardState) -> Unit,
    publishState: (InputEngine) -> Unit,
    currentEditorSessionEpoch: () -> Long = { 0L },
    expressiveHooks: ExpressiveRecentsHooks = ExpressiveRecentsHooks()
): ActorPredictionBridge = ActorPredictionBridge(
    candidateWindow = candidateWindow,
    currentPrefs = currentPrefs,
    updatePrefs = updatePrefs,
    sessionProvider = sessionProvider,
    updateSession = updateSession,
    effectiveConstraints = effectiveConstraints,
    currentDerived = currentDerived,
    currentEditorContext = currentEditorContext,
    isChordActive = isChordActive,
    isHandwritingShowing = isHandwritingShowing,
    sinkSupportsComposing = sinkSupportsComposing,
    withSink = withSink,
    collapseExpanded = collapseExpanded,
    syncSchemaWithComposingCleanup = syncSchemaWithComposingCleanup,
    publishState = publishState,
    currentEditorSessionEpoch = currentEditorSessionEpoch,
    expressiveHooks = expressiveHooks
)

/**
 * Actor-thread bridge coordinating [PassiveEnglishPredictor], [T9EnglishOverlay], and
 * one-shot temporary English return-to-T9 lifecycle without bloating [KeyboardControllerActor].
 */
@Suppress("LongParameterList")
internal class ActorPredictionBridge(
    private val passiveEnglish: PassiveEnglishPredictor = PassiveEnglishPredictor(),
    private val t9Overlay: T9EnglishOverlay = T9EnglishOverlay(),
    private val expressiveOverlay: ExpressiveCandidateOverlay = ExpressiveCandidateOverlay(),
    private val reconversion: ChineseReconversionOverlay = ChineseReconversionOverlay(),
    private val candidateWindow: CandidateWindowTracker,
    private val currentPrefs: () -> KeyboardPrefs,
    private val updatePrefs: (KeyboardPrefs) -> Unit,
    private val sessionProvider: () -> SessionState,
    private val updateSession: (SessionState) -> Unit,
    private val effectiveConstraints: () -> InputConstraints,
    private val currentDerived: () -> DerivedKeyboardState,
    private val currentEditorContext: () -> EditorContext,
    private val isChordActive: () -> Boolean,
    private val isHandwritingShowing: (DerivedKeyboardState) -> Boolean,
    private val sinkSupportsComposing: () -> Boolean = { false },
    private val withSink: suspend ((InputSink) -> Unit) -> Unit,
    private val collapseExpanded: () -> Unit,
    private val syncSchemaWithComposingCleanup: suspend (
        InputEngine,
        DerivedKeyboardState,
        DerivedKeyboardState
    ) -> Unit,
    private val publishState: (InputEngine) -> Unit,
    private val currentEditorSessionEpoch: () -> Long = { 0L },
    private val expressiveHooks: ExpressiveRecentsHooks = ExpressiveRecentsHooks()
) {
    private var lastEnglishSuppressed: Boolean? = null
    private val overlayNav = createOverlayNavController(
        candidateWindow = candidateWindow,
        t9Overlay = t9Overlay,
        expressiveOverlay = expressiveOverlay,
        expressiveHooks = expressiveHooks,
        currentDerived = currentDerived,
        currentEditorContext = currentEditorContext,
        isEnglishSuppressed = ::isEnglishSuppressed,
        commitDisplayedIndex = { engine, idx ->
            tryHandleCandidateSelection(engine, ControllerEvent.SelectWindowCandidate(idx)) == null
        }
    )

    val overlayNavDelegate: OverlayCandidateNavDelegate
        get() = overlayNav

    val hasOverlayHighlight: Boolean
        get() = overlayNav.hasOverlayHighlight

    suspend fun commitHighlightedIfOverlay(engine: InputEngine): Boolean = overlayNav.commitHighlightedIfOverlay(engine)

    fun clearPassiveOnly(): Boolean {
        val hadPassive = passiveEnglish.trackedPrefix.isNotEmpty()
        val hadReconv = reconversion.clear()
        passiveEnglish.clear()
        return hadPassive || hadReconv
    }

    fun clearOverlays(): Boolean {
        val hadPassive = clearPassiveOnly()
        t9Overlay.clearDigits()
        expressiveOverlay.clearSuppression()
        overlayNav.clearOverlayHighlight()
        return hadPassive
    }

    fun clearAllAndResetOneShot() {
        clearOverlays()
        t9Overlay.resetOneShotBurst()
    }

    fun onIncognitoUpdated(engineIsComposing: Boolean = false) {
        val nowSuppressed = isEnglishSuppressed()
        val suppressionChanged = syncEnglishSuppressionState(nowSuppressed)
        if (nowSuppressed || suppressionChanged) {
            clearOverlaysPreservingCompositionSuppression(engineIsComposing)
        }
    }

    fun onConstraintsTransition(
        before: DerivedKeyboardState,
        after: DerivedKeyboardState,
        restarting: Boolean,
        engineIsComposing: Boolean = false
    ) {
        val nowSuppressed = isEnglishSuppressed(after)
        val suppressionChanged = syncEnglishSuppressionState(nowSuppressed)
        if (!restarting) {
            clearAllAndResetOneShot()
        } else if (
            before.activeMode != after.activeMode ||
            before.panel != after.panel ||
            before.fieldKind != after.fieldKind ||
            before.effectiveIncognito != after.effectiveIncognito ||
            nowSuppressed ||
            suppressionChanged
        ) {
            clearOverlaysPreservingCompositionSuppression(engineIsComposing)
            if (after.fieldKind == FieldKind.PASSWORD || currentEditorContext().isPassword) {
                t9Overlay.resetOneShotBurst()
            }
        } else {
            reconversion.clear()
        }
    }

    fun onPrefsChanged(
        before: DerivedKeyboardState,
        after: DerivedKeyboardState,
        incognitoChanged: Boolean,
        engineIsComposing: Boolean = false
    ) {
        val nowSuppressed = isEnglishSuppressed(after)
        val suppressionChanged = syncEnglishSuppressionState(nowSuppressed)
        if (before.activeMode != after.activeMode ||
            before.panel != after.panel ||
            incognitoChanged ||
            suppressionChanged
        ) {
            clearOverlaysPreservingCompositionSuppression(engineIsComposing)
        } else {
            reconversion.clear()
        }
    }

    private fun syncEnglishSuppressionState(nowSuppressed: Boolean): Boolean {
        val changed = lastEnglishSuppressed != null && lastEnglishSuppressed != nowSuppressed
        lastEnglishSuppressed = nowSuppressed
        if (changed) {
            candidateWindow.reset()
        }
        return changed
    }

    private fun clearOverlaysPreservingCompositionSuppression(engineIsComposing: Boolean) {
        clearPassiveOnly()
        overlayNav.clearOverlayHighlight()
        if (engineIsComposing) {
            t9Overlay.suppressForCurrentComposition()
            expressiveOverlay.suppressForCurrentComposition()
        } else {
            t9Overlay.clearDigits()
            expressiveOverlay.clearSuppression()
        }
    }

    fun onNavTransitionComplete(command: NavCommand, engineIsComposing: Boolean) {
        passiveEnglish.clear()
        reconversion.clear()
        val isCandidatePanelToggle =
            command is NavCommand.ToggleCandidateExpand || command is NavCommand.CollapseCandidates
        if (!isCandidatePanelToggle) {
            overlayNav.clearOverlayHighlight()
            if (engineIsComposing) {
                t9Overlay.suppressForCurrentComposition()
                expressiveOverlay.suppressForCurrentComposition()
            } else {
                t9Overlay.clearDigits()
                expressiveOverlay.clearSuppression()
            }
        }
        if (!sessionProvider().oneShotEnglishFromT9) t9Overlay.resetOneShotBurst()
    }

    fun shouldClearPassiveOnEvent(event: ControllerEvent): Boolean = when (event) {
        is ControllerEvent.GuardedKey,
        is ControllerEvent.GuardedAction,
        is ControllerEvent.ExtensionButton,
        is ControllerEvent.CommitVoiceText,
        is ControllerEvent.UndoVoiceText -> true
        else -> false
    }

    fun prepareForKeyAction(action: KeyAction) {
        reconversion.clear()
        when (action) {
            is KeyAction.Engine -> {
                candidateWindow.clearLocalHighlight()
                overlayNav.clearOverlayHighlight()
                passiveEnglish.clear()
                val derived = currentDerived()
                if (derived.activeMode == InputMode.PINYIN_T9) {
                    t9Overlay.onT9EngineKey(action.keysym, suppressed = isEnglishSuppressed(derived))
                }
            }
            is KeyAction.Space, is KeyAction.Enter, is KeyAction.Newline -> {
                if (action !is KeyAction.Space) overlayNav.clearOverlayHighlight()
                passiveEnglish.clear()
            }
            is KeyAction.ClearPreedit -> clearOverlays()
            else -> Unit
        }
    }

    fun onSpaceWithLocalHighlight() {
        t9Overlay.suppressForCurrentComposition()
        expressiveOverlay.suppressForCurrentComposition()
        overlayNav.clearOverlayHighlight()
        reconversion.clear()
    }

    fun onComposingBackspace() {
        overlayNav.clearOverlayHighlight()
        if (currentDerived().activeMode == InputMode.PINYIN_T9) {
            t9Overlay.onT9Backspace()
        }
    }

    fun onNonComposingBackspace() {
        overlayNav.clearOverlayHighlight()
        passiveEnglish.onBackspace()
        reconversion.clear()
    }

    suspend fun onExternalSelectionChanged(engine: InputEngine, onSettled: (() -> Unit)? = null) {
        try {
            val hadPassive = passiveEnglish.trackedPrefix.isNotEmpty()
            passiveEnglish.clear()
            val derived = currentDerived()
            val ctx = buildReconversionContext(derived, isHandwritingShowing(derived))
            if (engine.state.value.isComposing || !reconversion.isEligible(ctx)) {
                if (hadPassive || reconversion.clear()) publishState(engine)
                return
            }
            var surrounding: EditorSurroundingText? = null
            withSink { sink -> surrounding = sink.readSurroundingText() }
            val reconvChanged = reconversion.updateFromSurrounding(surrounding, ctx)
            if (hadPassive || reconvChanged) {
                publishState(engine)
            }
        } finally {
            onSettled?.invoke()
        }
    }

    suspend fun onPostModifiedOrCodeAction(engine: InputEngine, action: KeyAction) {
        val hadPrefix = clearPassiveOnly()
        if (action is KeyAction.Code &&
            sessionProvider().oneShotEnglishFromT9 &&
            isOneShotExitKeyCode(action.keyCode)
        ) {
            exitOneShotEnglishIfActive(engine)
        } else if (hadPrefix) {
            publishState(engine)
        }
    }

    fun onDirectTextCommitted(effectiveText: String) {
        reconversion.clear()
        val derived = currentDerived()
        val eligible = passiveEnglish.isEligible(buildContext(derived, hwShowing = false))
        passiveEnglish.onCommittedText(effectiveText, eligible)
        if (sessionProvider().oneShotEnglishFromT9) {
            t9Overlay.recordOneShotCommittedText(effectiveText)
        }
    }

    suspend fun maybeExitOneShotAfterEngineAction(engine: InputEngine, action: KeyAction) {
        if (!sessionProvider().oneShotEnglishFromT9) return
        val shouldExit = when (action) {
            is KeyAction.Space -> t9Overlay.oneShotHasTypedText
            is KeyAction.Enter, is KeyAction.Newline -> true
            else -> false
        }
        if (shouldExit) exitOneShotEnglishIfActive(engine)
    }

    suspend fun maybeExitOneShotAfterDirectText(engine: InputEngine, text: String) {
        if (!sessionProvider().oneShotEnglishFromT9) return
        val shouldExit = when (text) {
            " " -> t9Overlay.oneShotHasTypedText
            "\n", "\r" -> true
            else -> false
        }
        if (shouldExit) exitOneShotEnglishIfActive(engine)
    }

    suspend fun maybeExitOneShotAfterEvent(engine: InputEngine, event: ControllerEvent) {
        if (!sessionProvider().oneShotEnglishFromT9) return
        val shouldExit = when (event) {
            is ControllerEvent.GuardedKey -> isOneShotExitKeyCode(event.keyCode)
            is ControllerEvent.ExtensionButton -> isExtensionOneShotExitButton(event.button, event.longPress)
            else -> false
        }
        if (shouldExit) exitOneShotEnglishIfActive(engine)
    }

    private fun isOneShotExitKeyCode(keyCode: Int): Boolean = when (keyCode) {
        KeyCodes.KEYCODE_ESCAPE,
        KeyCodes.KEYCODE_ENTER,
        KeyCodes.KEYCODE_NUMPAD_ENTER -> true
        KeyCodes.KEYCODE_SPACE -> t9Overlay.oneShotHasTypedText
        else -> false
    }

    private fun isExtensionOneShotExitButton(button: ExtensionToolbarButton, longPress: Boolean): Boolean {
        if (longPress &&
            button.longPressActionType == null &&
            button.actionType == ExtensionActionType.SEND_TEXT &&
            button.longPressSubmit
        ) {
            return true
        }
        val useLong = longPress && button.longPressActionType != null
        val actionType = if (useLong) button.longPressActionType else button.actionType
        if (actionType != ExtensionActionType.SEND_KEY) return false
        val value = if (useLong) button.longPressValue else button.value
        val keyCode = parseExtensionSendKeySpec(value)?.first ?: return false
        return isOneShotExitKeyCode(keyCode)
    }

    suspend fun tryHandleCandidateSelection(engine: InputEngine, event: ControllerEvent): ControllerEvent? {
        if (event !is ControllerEvent.SelectCandidate && event !is ControllerEvent.SelectWindowCandidate) {
            return event
        }
        val derived = currentDerived()
        val engineSnap = engine.state.value
        val hwShowing = isHandwritingShowing(derived)
        val ctx = buildContext(derived, hwShowing)
        if (passiveEnglish.hasActiveSuggestions(engineSnap, ctx)) {
            commitPassiveEnglishSelection(engine, event, ctx)
            return null
        }
        val reconvCtx = buildReconversionContext(derived, hwShowing)
        if (reconversion.hasActiveCandidates(engineSnap, reconvCtx)) {
            commitReconversionSelection(engine, event, reconvCtx)
            return null
        }
        if (hwShowing || !engineSnap.isComposing) {
            overlayNav.clearOverlayHighlight()
            return event
        }
        overlayNav.clearOverlayHighlight()
        val routedAfterExpressive = routeExpressiveOverlaySelection(engine, event, engineSnap, derived) ?: return null
        if (derived.activeMode != InputMode.PINYIN_T9) {
            return routedAfterExpressive
        }
        return routeT9OverlaySelection(engine, routedAfterExpressive, engineSnap, derived)
    }

    fun resolvePublishedSnapshot(
        engine: InputEngine,
        handwriting: HandwritingSessionCoordinator,
        candidatesExpanded: Boolean,
        currentCandidatesExpanded: () -> Boolean
    ): EngineSnapshot {
        val derived = currentDerived()
        syncEnglishSuppressionState(isEnglishSuppressed(derived))
        val rawEngineSnap = engine.state.value
        val hwShowing = handwriting.isShowingCandidates(derived)
        val effectiveSnap = handwriting.effectiveSnapshot(rawEngineSnap, derived, currentPrefs())
        if (!effectiveSnap.isComposing && effectiveSnap.candidates.isEmpty() && candidatesExpanded) {
            collapseExpanded()
        }
        val baseSnapshot = if (hwShowing) {
            effectiveSnap
        } else {
            syncCandidateWindowForPublish(candidateWindow, engine, currentCandidatesExpanded())
        }
        return syncAndProjectSnapshot(baseSnapshot, rawEngineSnap, derived, hwShowing)
    }

    fun resolvePublishedWindowCandidates(
        handwriting: HandwritingSessionCoordinator,
        rawEngineSnap: EngineSnapshot,
        derived: DerivedKeyboardState
    ): Pair<List<WindowCandidateItem>, Boolean> {
        val hwShowing = handwriting.isShowingCandidates(derived)
        val (baseWindowItems, baseHasMore) =
            handwriting.effectiveWindowCandidates(candidateWindow.items, candidateWindow.hasMore, derived)
        return projectWindowCandidates(baseWindowItems, baseHasMore, rawEngineSnap, derived, hwShowing)
    }

    fun syncAndProjectSnapshot(
        baseSnapshot: EngineSnapshot,
        rawEngineSnap: EngineSnapshot,
        derived: DerivedKeyboardState,
        hwShowing: Boolean
    ): EngineSnapshot {
        t9Overlay.syncWithEngineSnapshot(rawEngineSnap, derived)
        expressiveOverlay.syncWithEngineSnapshot(rawEngineSnap, derived)
        if (!sessionProvider().oneShotEnglishFromT9) t9Overlay.resetOneShotBurst()
        val suppressed = isEnglishSuppressed(derived)
        val t9Snap = if (hwShowing) baseSnapshot else t9Overlay.augmentSnapshot(baseSnapshot, derived, suppressed)
        val expressiveSnap = if (hwShowing) {
            overlayNav.clearOverlayHighlight()
            t9Snap
        } else {
            expressiveOverlay.augmentSnapshot(
                baseSnap = t9Snap,
                rawEngineSnap = rawEngineSnap,
                derived = derived,
                editorContext = currentEditorContext(),
                recentEmojis = expressiveHooks.recentEmojis(),
                recentKaomoji = expressiveHooks.recentKaomoji()
            ).also { snap ->
                if (!rawEngineSnap.isComposing) {
                    overlayNav.clearOverlayHighlight()
                } else if (snap.pageIndex == 0) {
                    overlayNav.syncHighlightBounds(rawEngineSnap, snap.candidates.size)
                }
            }
        }
        val highlightedSnap = if (hwShowing) expressiveSnap else overlayNav.projectSnapshotHighlight(expressiveSnap)
        val passiveSnap = passiveEnglish.effectiveSnapshot(highlightedSnap, buildContext(derived, hwShowing))
        return reconversion.effectiveSnapshot(passiveSnap, buildReconversionContext(derived, hwShowing))
    }

    fun projectWindowCandidates(
        baseWindowItems: List<WindowCandidateItem>,
        baseHasMore: Boolean,
        rawEngineSnap: EngineSnapshot,
        derived: DerivedKeyboardState,
        hwShowing: Boolean
    ): Pair<List<WindowCandidateItem>, Boolean> {
        val suppressed = isEnglishSuppressed(derived)
        val page0Triggers = cachedPage0TriggerTexts(baseWindowItems)
        val t9Items = if (hwShowing) {
            baseWindowItems
        } else {
            t9Overlay.augmentWindowCandidates(baseWindowItems, rawEngineSnap, derived, suppressed)
        }
        val expressiveItems = if (hwShowing) {
            t9Items
        } else {
            expressiveOverlay.augmentWindowCandidates(
                baseWindowItems = t9Items,
                rawEngineSnap = rawEngineSnap,
                derived = derived,
                editorContext = currentEditorContext(),
                recentEmojis = expressiveHooks.recentEmojis(),
                recentKaomoji = expressiveHooks.recentKaomoji(),
                page0TriggerTexts = page0Triggers
            )
        }
        val highlightedItems = if (hwShowing) expressiveItems else overlayNav.projectWindowHighlight(expressiveItems)
        val (passiveItems, passiveHasMore) = passiveEnglish.effectiveWindowCandidates(
            highlightedItems,
            baseHasMore,
            rawEngineSnap,
            buildContext(derived, hwShowing)
        )
        return reconversion.effectiveWindowCandidates(
            passiveItems,
            passiveHasMore,
            rawEngineSnap,
            buildReconversionContext(derived, hwShowing)
        )
    }

    private fun isEnglishSuppressed(derived: DerivedKeyboardState = currentDerived()): Boolean =
        isEnglishSuggestionSuppressed(derived, currentPrefs(), currentEditorContext())

    private fun buildContext(derived: DerivedKeyboardState, hwShowing: Boolean): PassiveEnglishContext =
        PassiveEnglishContext(
            derived = derived,
            prefs = currentPrefs(),
            editorContext = currentEditorContext(),
            chordActive = isChordActive(),
            handwritingShowing = hwShowing
        )

    private fun buildReconversionContext(derived: DerivedKeyboardState, hwShowing: Boolean): ReconversionContext =
        ReconversionContext(
            derived = derived,
            prefs = currentPrefs(),
            editorContext = currentEditorContext(),
            chordActive = isChordActive(),
            handwritingShowing = hwShowing,
            sinkSupportsComposing = sinkSupportsComposing()
        )

    private suspend fun commitReconversionSelection(
        engine: InputEngine,
        event: ControllerEvent,
        ctx: ReconversionContext
    ) {
        val tappedIndex = resolveTappedCandidateIndex(event) ?: return
        val commit = reconversion.consumeSelection(tappedIndex, ctx)
        if (commit != null) {
            withSink { sink -> applyReconversionCommit(sink, commit) }
        }
        publishState(engine)
    }

    private suspend fun exitOneShotEnglishIfActive(engine: InputEngine) {
        val currentSession = sessionProvider()
        if (!currentSession.oneShotEnglishFromT9) return
        val before = currentDerived()
        val updated = KeyboardNavReducer.exitOneShotEnglish(currentPrefs(), currentSession, effectiveConstraints())
        updatePrefs(updated.prefs)
        updateSession(updated.session)
        val after = currentDerived()
        clearAllAndResetOneShot()
        syncSchemaWithComposingCleanup(engine, before, after)
        publishState(engine)
    }

    private suspend fun commitPassiveEnglishSelection(
        engine: InputEngine,
        event: ControllerEvent,
        ctx: PassiveEnglishContext
    ) {
        val tappedIndex = resolveTappedCandidateIndex(event) ?: return
        val commit = passiveEnglish.consumeSuggestion(tappedIndex, ctx)
        publishState(engine)
        if (commit != null) {
            val committedText = applyPassiveEnglishCommit(withSink, currentEditorSessionEpoch, commit)
            if (committedText.isNotEmpty() && sessionProvider().oneShotEnglishFromT9) {
                t9Overlay.recordOneShotCommittedText(committedText)
            }
        }
    }

    private suspend fun routeExpressiveOverlaySelection(
        engine: InputEngine,
        event: ControllerEvent,
        engineSnap: EngineSnapshot,
        derived: DerivedKeyboardState
    ): ControllerEvent? {
        val suppressed = isEnglishSuppressed(derived)
        val selection = when (event) {
            is ControllerEvent.SelectCandidate -> {
                val baseSnapBeforeExpressive = t9Overlay.augmentSnapshot(engineSnap, derived, suppressed)
                expressiveOverlay.resolvePageSelection(
                    indexOnPage = event.indexOnPage,
                    baseSnapBeforeExpressive = baseSnapBeforeExpressive,
                    rawEngineSnap = engineSnap,
                    derived = derived,
                    editorContext = currentEditorContext(),
                    recentEmojis = expressiveHooks.recentEmojis(),
                    recentKaomoji = expressiveHooks.recentKaomoji()
                )
            }
            is ControllerEvent.SelectWindowCandidate -> {
                val page0Triggers = cachedPage0TriggerTexts(candidateWindow.items)
                val baseWindowBeforeExpressive =
                    t9Overlay.augmentWindowCandidates(candidateWindow.items, engineSnap, derived, suppressed)
                expressiveOverlay.resolveWindowSelection(
                    globalIndex = event.globalIndex,
                    baseWindowItemsBeforeExpressive = baseWindowBeforeExpressive,
                    rawEngineSnap = engineSnap,
                    derived = derived,
                    editorContext = currentEditorContext(),
                    recentEmojis = expressiveHooks.recentEmojis(),
                    recentKaomoji = expressiveHooks.recentKaomoji(),
                    page0TriggerTexts = page0Triggers
                )
            }
            else -> return event
        }
        return when (selection) {
            is ExpressiveOverlaySelection.CommitInjectedExpressive -> {
                engine.reset()
                candidateWindow.reset()
                t9Overlay.clearDigits()
                expressiveOverlay.clearSuppression()
                collapseExpanded()
                withSink { sink ->
                    sink.commitText(selection.text)
                    if (sink.capabilities.composing) sink.setComposing(null)
                }
                expressiveHooks.onCommitted(selection.text, derived.effectiveIncognito)
                publishState(engine)
                null
            }
            is ExpressiveOverlaySelection.ForwardToPrevious -> {
                expressiveOverlay.suppressForCurrentComposition()
                remapCandidateSelectionEvent(event, selection.index)
            }
        }
    }

    private suspend fun routeT9OverlaySelection(
        engine: InputEngine,
        event: ControllerEvent,
        engineSnap: EngineSnapshot,
        derived: DerivedKeyboardState
    ): ControllerEvent? {
        val suppressed = isEnglishSuppressed(derived)
        val selection = when (event) {
            is ControllerEvent.SelectCandidate ->
                t9Overlay.resolvePageSelection(event.indexOnPage, engineSnap, derived, suppressed)
            is ControllerEvent.SelectWindowCandidate ->
                t9Overlay.resolveWindowSelection(
                    event.globalIndex,
                    candidateWindow.items,
                    engineSnap,
                    derived,
                    suppressed
                )
            else -> return event
        }
        return when (selection) {
            is T9OverlaySelection.CommitInjectedWord -> {
                engine.reset()
                candidateWindow.reset()
                t9Overlay.clearDigits()
                collapseExpanded()
                withSink { sink ->
                    sink.commitText(selection.word)
                    if (sink.capabilities.composing) sink.setComposing(null)
                }
                publishState(engine)
                null
            }
            is T9OverlaySelection.ForwardToEngine -> {
                t9Overlay.suppressForCurrentComposition()
                remapCandidateSelectionEvent(event, selection.engineIndex)
            }
        }
    }
}

@Suppress("LongParameterList")
private fun createOverlayNavController(
    candidateWindow: CandidateWindowTracker,
    t9Overlay: T9EnglishOverlay,
    expressiveOverlay: ExpressiveCandidateOverlay,
    expressiveHooks: ExpressiveRecentsHooks,
    currentDerived: () -> DerivedKeyboardState,
    currentEditorContext: () -> EditorContext,
    isEnglishSuppressed: (DerivedKeyboardState) -> Boolean,
    commitDisplayedIndex: suspend (InputEngine, Int) -> Boolean
): OverlayCandidateNavController = OverlayCandidateNavController(
    OverlayCandidateNavHooks(
        candidateWindow = candidateWindow,
        currentDerived = currentDerived,
        buildDisplayedWindow = { rawSnap, derived ->
            val page0Triggers = cachedPage0TriggerTexts(candidateWindow.items)
            val t9Items = t9Overlay.augmentWindowCandidates(
                candidateWindow.items,
                rawSnap,
                derived,
                isEnglishSuppressed(derived)
            )
            expressiveOverlay.augmentWindowCandidates(
                baseWindowItems = t9Items,
                rawEngineSnap = rawSnap,
                derived = derived,
                editorContext = currentEditorContext(),
                recentEmojis = expressiveHooks.recentEmojis(),
                recentKaomoji = expressiveHooks.recentKaomoji(),
                page0TriggerTexts = page0Triggers
            )
        },
        resolveDisplayedItemTarget = { targetIdx, rawSnap, derived ->
            resolveOverlayTargetEngineIndex(
                displayedIndex = targetIdx,
                baseWindowItems = candidateWindow.items,
                rawSnap = rawSnap,
                derived = derived,
                t9Overlay = t9Overlay,
                expressiveOverlay = expressiveOverlay,
                editorContext = currentEditorContext(),
                recentEmojis = expressiveHooks.recentEmojis(),
                recentKaomoji = expressiveHooks.recentKaomoji(),
                englishSuppressed = isEnglishSuppressed(derived)
            )
        },
        commitDisplayedIndex = commitDisplayedIndex
    )
)

private fun cachedPage0TriggerTexts(baseWindowItems: List<WindowCandidateItem>): List<String> =
    baseWindowItems.asSequence().filter { it.pageIndex == 0 }.take(2).map { it.text }.toList()

private fun resolveTappedCandidateIndex(event: ControllerEvent): Int? = when (event) {
    is ControllerEvent.SelectCandidate -> event.indexOnPage
    is ControllerEvent.SelectWindowCandidate -> event.globalIndex
    else -> null
}

private fun remapCandidateSelectionEvent(event: ControllerEvent, engineIndex: Int): ControllerEvent = when (event) {
    is ControllerEvent.SelectCandidate -> ControllerEvent.SelectCandidate(engineIndex)
    is ControllerEvent.SelectWindowCandidate -> ControllerEvent.SelectWindowCandidate(engineIndex)
    else -> event
}

private fun applyReconversionCommit(sink: InputSink, commit: ReconversionCommit) {
    if (commit.isSelection) {
        sink.replaceSelectedText(commit.targetText, commit.replacement)
    } else if (sink.deleteTrailingText(commit.targetText) == TrailingDeleteResult.DELETED) {
        sink.commitText(commit.replacement)
    }
}

internal const val TERMINAL_NON_ASCII_BASE_DELAY_MS: Long = 50L
private const val TERMINAL_NON_ASCII_PER_EXTRA_DELETE_MS: Long = 10L
private const val TERMINAL_NON_ASCII_MAX_DELAY_MS: Long = 100L

internal fun resolveTerminalNonAsciiCommitDelayMs(deleteCount: Int): Long =
    (TERMINAL_NON_ASCII_BASE_DELAY_MS + (deleteCount - 1).coerceAtLeast(0) * TERMINAL_NON_ASCII_PER_EXTRA_DELETE_MS)
        .coerceAtMost(TERMINAL_NON_ASCII_MAX_DELAY_MS)

private fun isPrintableAscii(text: String): Boolean = text.all { it in ' '..'~' }

private fun needsDeferredTerminalNonAsciiCommit(deleteCount: Int, replacement: String): Boolean =
    deleteCount > 0 && replacement.isNotEmpty() && !isPrintableAscii(replacement)

private suspend fun applyPassiveEnglishCommit(
    withSink: suspend ((InputSink) -> Unit) -> Unit,
    currentEditorSessionEpoch: () -> Long,
    commit: PassiveEnglishCommit
): String = when (commit) {
    is PassiveEnglishCommit.AppendSuffix -> {
        var committed = ""
        withSink { sink ->
            sink.commitText(commit.suffix)
            committed = commit.suffix
        }
        committed
    }
    is PassiveEnglishCommit.ReplacePrefix ->
        applyPassivePrefixReplacement(withSink, currentEditorSessionEpoch, commit)
}

/**
 * For any non-composing sink (`!capabilities.composing`), non-ASCII replacements split
 * `deleteBackward` and `commitTextConfirmed` across a bounded delay to mitigate the `ViewRootImpl`
 * `KEYCODE_DEL` vs Binder `commitText` queue race (note: a severely congested UI thread could still
 * outlive the delay). The commit is intentionally aborted if the sink detaches, switches to
 * composing, or the editor-session epoch advances during the delay.
 */
private suspend fun applyPassivePrefixReplacement(
    withSink: suspend ((InputSink) -> Unit) -> Unit,
    currentEditorSessionEpoch: () -> Long,
    commit: PassiveEnglishCommit.ReplacePrefix
): String {
    var immediateResult = ""
    var deferredSink: InputSink? = null
    var deferredEpoch = 0L
    var deferredDeleteCount = 0
    withSink { sink ->
        if (!sink.capabilities.composing) {
            val deleteCount = commit.expectedPrefix.codePointCount(0, commit.expectedPrefix.length)
            if (needsDeferredTerminalNonAsciiCommit(deleteCount, commit.replacement)) {
                deferredEpoch = currentEditorSessionEpoch()
                deferredSink = sink
                deferredDeleteCount = deleteCount
                sink.deleteBackward(deleteCount)
            } else if (sink.replaceBackwardAndCommit(deleteCount, commit.replacement)) {
                immediateResult = commit.replacement
            }
        } else {
            immediateResult = applyComposingPrefixReplacement(sink, commit)
        }
    }
    val initialSink = deferredSink ?: return immediateResult
    delay(resolveTerminalNonAsciiCommitDelayMs(deferredDeleteCount))
    var committed = ""
    withSink { sink ->
        if (sink === initialSink &&
            currentEditorSessionEpoch() == deferredEpoch &&
            !sink.capabilities.composing &&
            sink.commitTextConfirmed(commit.replacement)
        ) {
            committed = commit.replacement
        }
    }
    return committed
}

private fun applyComposingPrefixReplacement(sink: InputSink, commit: PassiveEnglishCommit.ReplacePrefix): String =
    when (sink.deleteTrailingText(commit.expectedPrefix)) {
        TrailingDeleteResult.DELETED -> {
            sink.commitText(commit.replacement)
            commit.replacement
        }
        TrailingDeleteResult.ABORTED -> ""
        TrailingDeleteResult.UNSUPPORTED -> {
            if (commit.requireReplacement) {
                val deleteCount = commit.expectedPrefix.codePointCount(0, commit.expectedPrefix.length)
                if (sink.replaceBackwardAndCommit(deleteCount, commit.replacement)) commit.replacement else ""
            } else {
                val suffix = resolveUnsupportedReplaceFallbackSuffix(commit)
                if (suffix.isNotEmpty()) sink.commitText(suffix)
                suffix
            }
        }
    }

private fun resolveUnsupportedReplaceFallbackSuffix(commit: PassiveEnglishCommit.ReplacePrefix): String {
    if (commit.replacement.length <= commit.expectedPrefix.length) return ""
    return if (commit.replacement.startsWith(commit.expectedPrefix)) {
        commit.replacement.substring(commit.expectedPrefix.length)
    } else {
        commit.replacement.lowercase(Locale.ROOT).substring(commit.expectedPrefix.length)
    }
}
