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
    publishState: (InputEngine) -> Unit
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
    publishState = publishState
)

/**
 * Actor-thread bridge coordinating [PassiveEnglishPredictor], [T9EnglishOverlay], and
 * one-shot temporary English return-to-T9 lifecycle without bloating [KeyboardControllerActor].
 */
@Suppress("LongParameterList")
internal class ActorPredictionBridge(
    private val passiveEnglish: PassiveEnglishPredictor = PassiveEnglishPredictor(),
    private val t9Overlay: T9EnglishOverlay = T9EnglishOverlay(),
    private val reconversion: ChineseReconversionOverlay = ChineseReconversionOverlay(),
    private val mathScript: MathScriptOverlay = MathScriptOverlay(),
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
    private val publishState: (InputEngine) -> Unit
) {
    private var lastEnglishSuppressed: Boolean? = null

    fun clearPassiveOnly(): Boolean {
        val hadPassive = passiveEnglish.trackedPrefix.isNotEmpty()
        val hadReconv = reconversion.clear()
        val hadMath = mathScript.clear()
        passiveEnglish.clear()
        return hadPassive || hadReconv || hadMath
    }

    fun clearOverlays(): Boolean {
        val hadPassive = clearPassiveOnly()
        t9Overlay.clearDigits()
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
        if (engineIsComposing) {
            t9Overlay.suppressForCurrentComposition()
        } else {
            t9Overlay.clearDigits()
        }
    }

    fun onNavTransitionComplete(command: NavCommand, engineIsComposing: Boolean) {
        passiveEnglish.clear()
        reconversion.clear()
        val isCandidatePanelToggle =
            command is NavCommand.ToggleCandidateExpand || command is NavCommand.CollapseCandidates
        if (!isCandidatePanelToggle) {
            mathScript.clear()
            if (engineIsComposing) {
                t9Overlay.suppressForCurrentComposition()
            } else {
                t9Overlay.clearDigits()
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
                passiveEnglish.clear()
                val derived = currentDerived()
                val mathEligible = mathScript.isEligible(buildMathScriptContext(derived, hwShowing = false))
                mathScript.onEngineKey(action.keysym, action.mask, derived, mathEligible)
                if (derived.activeMode == InputMode.PINYIN_T9) {
                    t9Overlay.onT9EngineKey(action.keysym, suppressed = isEnglishSuppressed(derived))
                }
            }
            is KeyAction.Space, is KeyAction.Enter, is KeyAction.Newline -> {
                passiveEnglish.clear()
                mathScript.clear()
            }
            is KeyAction.ClearPreedit -> clearOverlays()
            else -> Unit
        }
    }

    fun onSpaceWithLocalHighlight() {
        t9Overlay.suppressForCurrentComposition()
        reconversion.clear()
        mathScript.clear()
    }

    fun onComposingBackspace() {
        mathScript.onComposingBackspace()
        if (currentDerived().activeMode == InputMode.PINYIN_T9) {
            t9Overlay.onT9Backspace()
        }
    }

    fun onNonComposingBackspace() {
        passiveEnglish.onBackspace()
        mathScript.onNonComposingBackspace()
        reconversion.clear()
    }

    suspend fun onExternalSelectionChanged(engine: InputEngine, onSettled: (() -> Unit)? = null) {
        try {
            val hadPassive = passiveEnglish.trackedPrefix.isNotEmpty()
            val hadMath = mathScript.clear()
            passiveEnglish.clear()
            val derived = currentDerived()
            val ctx = buildReconversionContext(derived, isHandwritingShowing(derived))
            if (engine.state.value.isComposing || !reconversion.isEligible(ctx)) {
                if (hadPassive || hadMath || reconversion.clear()) publishState(engine)
                return
            }
            var surrounding: EditorSurroundingText? = null
            withSink { sink -> surrounding = sink.readSurroundingText() }
            val reconvChanged = reconversion.updateFromSurrounding(surrounding, ctx)
            if (hadPassive || hadMath || reconvChanged) {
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
        val mathEligible = mathScript.isEligible(buildMathScriptContext(derived, hwShowing = false))
        mathScript.onCommittedText(effectiveText, mathEligible)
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
        val mathCtx = buildMathScriptContext(derived, hwShowing)
        if (mathScript.hasActivePassiveCandidates(engineSnap, mathCtx)) {
            commitMathScriptPassiveSelection(engine, event, mathCtx)
            return null
        }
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
        if (!hwShowing && derived.activeMode == InputMode.PINYIN_26 && engineSnap.isComposing && mathScript.isActive) {
            return routeMathScriptComposingSelection(engine, event, engineSnap, mathCtx)
        }
        if (hwShowing || derived.activeMode != InputMode.PINYIN_T9 || !engineSnap.isComposing) {
            return event
        }
        return routeT9OverlaySelection(engine, event, engineSnap, derived)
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
        mathScript.syncWithEngineSnapshot(rawEngineSnap)
        if (!sessionProvider().oneShotEnglishFromT9) t9Overlay.resetOneShotBurst()
        val suppressed = isEnglishSuppressed(derived)
        val t9Snap = if (hwShowing) baseSnapshot else t9Overlay.augmentSnapshot(baseSnapshot, derived, suppressed)
        val mathCtx = buildMathScriptContext(derived, hwShowing)
        val scriptBaseSnap = if (hwShowing) t9Snap else mathScript.augmentComposingSnapshot(t9Snap, mathCtx)
        if (mathScript.hasActivePassiveCandidates(scriptBaseSnap, mathCtx)) {
            return mathScript.effectivePassiveSnapshot(scriptBaseSnap, mathCtx)
        }
        val passiveSnap = passiveEnglish.effectiveSnapshot(scriptBaseSnap, buildContext(derived, hwShowing))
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
        val t9Items = if (hwShowing) {
            baseWindowItems
        } else {
            t9Overlay.augmentWindowCandidates(baseWindowItems, rawEngineSnap, derived, suppressed)
        }
        val mathCtx = buildMathScriptContext(derived, hwShowing)
        val scriptItems = if (hwShowing) {
            t9Items
        } else {
            mathScript.augmentComposingWindowCandidates(t9Items, rawEngineSnap, mathCtx)
        }
        if (mathScript.hasActivePassiveCandidates(rawEngineSnap, mathCtx)) {
            return mathScript.effectivePassiveWindowCandidates(scriptItems, baseHasMore, rawEngineSnap, mathCtx)
        }
        val (passiveItems, passiveHasMore) = passiveEnglish.effectiveWindowCandidates(
            scriptItems,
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

    private fun buildMathScriptContext(derived: DerivedKeyboardState, hwShowing: Boolean): MathScriptContext =
        MathScriptContext(
            derived = derived,
            editorContext = currentEditorContext(),
            chordActive = isChordActive(),
            handwritingShowing = hwShowing
        )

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

    private suspend fun commitMathScriptPassiveSelection(
        engine: InputEngine,
        event: ControllerEvent,
        ctx: MathScriptContext
    ) {
        val tappedIndex = resolveTappedCandidateIndex(event) ?: return
        val commit = mathScript.consumePassiveSelection(tappedIndex, ctx)
        if (commit != null) {
            passiveEnglish.clear()
            reconversion.clear()
            var committedText = ""
            withSink { sink ->
                committedText = applyMathScriptTrailingReplacement(sink, commit.expectedPrefix, commit.replacement)
            }
            if (committedText.isNotEmpty() && sessionProvider().oneShotEnglishFromT9) {
                t9Overlay.recordOneShotCommittedText(committedText)
            }
        }
        publishState(engine)
    }

    private suspend fun routeMathScriptComposingSelection(
        engine: InputEngine,
        event: ControllerEvent,
        engineSnap: EngineSnapshot,
        ctx: MathScriptContext
    ): ControllerEvent? {
        val selection = when (event) {
            is ControllerEvent.SelectCandidate ->
                mathScript.resolveComposingPageSelection(event.indexOnPage, engineSnap, ctx)
            is ControllerEvent.SelectWindowCandidate ->
                mathScript.resolveComposingWindowSelection(event.globalIndex, candidateWindow.items, engineSnap, ctx)
            else -> return event
        }
        return when (selection) {
            is MathScriptComposingSelection.CommitConverted -> {
                engine.reset()
                candidateWindow.reset()
                mathScript.clear()
                passiveEnglish.clear()
                reconversion.clear()
                collapseExpanded()
                withSink { sink ->
                    if (sink.capabilities.composing) sink.setComposing(null)
                    applyMathScriptTrailingReplacement(sink, selection.triggerText, selection.replacement)
                }
                publishState(engine)
                null
            }
            is MathScriptComposingSelection.ForwardToEngine -> {
                mathScript.clear()
                remapCandidateSelectionEvent(event, selection.engineIndex)
            }
        }
    }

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
        if (commit != null) {
            var committedText = ""
            withSink { sink ->
                committedText = applyPassiveEnglishCommit(sink, commit)
            }
            if (committedText.isNotEmpty() && sessionProvider().oneShotEnglishFromT9) {
                t9Overlay.recordOneShotCommittedText(committedText)
            }
        }
        publishState(engine)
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

private fun applyPassiveEnglishCommit(sink: InputSink, commit: PassiveEnglishCommit): String = when (commit) {
    is PassiveEnglishCommit.AppendSuffix -> {
        sink.commitText(commit.suffix)
        commit.suffix
    }
    is PassiveEnglishCommit.ReplacePrefix -> applyPassivePrefixReplacement(sink, commit)
}

private fun applyPassivePrefixReplacement(sink: InputSink, commit: PassiveEnglishCommit.ReplacePrefix): String {
    if (!sink.capabilities.composing) {
        val deleteCount = commit.expectedPrefix.codePointCount(0, commit.expectedPrefix.length)
        return if (sink.replaceBackwardAndCommit(deleteCount, commit.replacement)) {
            commit.replacement
        } else {
            ""
        }
    }
    return when (sink.deleteTrailingText(commit.expectedPrefix)) {
        TrailingDeleteResult.DELETED -> {
            sink.commitText(commit.replacement)
            commit.replacement
        }
        TrailingDeleteResult.ABORTED -> ""
        TrailingDeleteResult.UNSUPPORTED -> {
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
