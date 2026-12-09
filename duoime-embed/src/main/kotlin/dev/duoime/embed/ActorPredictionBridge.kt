// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.EditorSurroundingText
import dev.duoime.core.engine.EngineKeyEvent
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
import dev.duoime.core.model.KeyProcessResult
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
    private val pinyinUndo: PostCommitPinyinUndoTracker = PostCommitPinyinUndoTracker(),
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
    private val publishState: (InputEngine) -> Unit
) {
    fun clearPassiveOnly(): Boolean {
        val hadPassive = passiveEnglish.trackedPrefix.isNotEmpty()
        val hadReconv = reconversion.clear()
        passiveEnglish.clear()
        pinyinUndo.clearPendingUndo()
        return hadPassive || hadReconv
    }

    fun clearOverlays(): Boolean {
        val hadPassive = clearPassiveOnly()
        t9Overlay.clearDigits()
        pinyinUndo.clearAll()
        return hadPassive
    }

    fun clearAllAndResetOneShot() {
        clearOverlays()
        t9Overlay.resetOneShotBurst()
    }

    fun onIncognitoEnabled() {
        passiveEnglish.clear()
        reconversion.clear()
        pinyinUndo.clearPendingUndo()
    }

    fun onConstraintsTransition(before: DerivedKeyboardState, after: DerivedKeyboardState, restarting: Boolean) {
        if (!restarting) {
            clearAllAndResetOneShot()
        } else if (before.activeMode != after.activeMode || before.panel != after.panel) {
            clearOverlays()
        } else {
            reconversion.clear()
            pinyinUndo.clearPendingUndo()
        }
    }

    fun onPrefsChanged(before: DerivedKeyboardState, after: DerivedKeyboardState, incognitoChanged: Boolean) {
        if (before.activeMode != after.activeMode || before.panel != after.panel || incognitoChanged) {
            clearOverlays()
        } else {
            reconversion.clear()
            pinyinUndo.clearPendingUndo()
        }
    }

    fun onNavTransitionComplete(command: NavCommand, engineIsComposing: Boolean) {
        passiveEnglish.clear()
        reconversion.clear()
        pinyinUndo.clearPendingUndo()
        val isCandidatePanelToggle =
            command is NavCommand.ToggleCandidateExpand || command is NavCommand.CollapseCandidates
        if (!isCandidatePanelToggle) {
            if (engineIsComposing) {
                t9Overlay.suppressForCurrentComposition()
            } else {
                t9Overlay.clearDigits()
                pinyinUndo.clearActiveKeys()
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

    fun prepareForKeyAction(action: KeyAction, engineWasComposing: Boolean = false) {
        reconversion.clear()
        when (action) {
            is KeyAction.Engine -> {
                candidateWindow.clearLocalHighlight()
                passiveEnglish.clear()
                val mode = currentDerived().activeMode
                pinyinUndo.onChineseEngineKey(action.keysym, mode, engineWasComposing)
                if (mode == InputMode.PINYIN_T9) {
                    t9Overlay.onT9EngineKey(action.keysym)
                }
            }
            is KeyAction.Space, is KeyAction.Enter, is KeyAction.Newline -> {
                passiveEnglish.clear()
                if (!engineWasComposing) pinyinUndo.clearPendingUndo()
            }
            is KeyAction.ClearPreedit -> clearOverlays()
            is KeyAction.Backspace -> Unit
            else -> pinyinUndo.clearPendingUndo()
        }
    }

    fun onSpaceWithLocalHighlight() {
        t9Overlay.suppressForCurrentComposition()
        reconversion.clear()
    }

    fun onComposingBackspace() {
        if (currentDerived().activeMode == InputMode.PINYIN_T9) {
            t9Overlay.onT9Backspace()
        }
        pinyinUndo.onComposingBackspace()
    }

    fun onNonComposingBackspace() {
        passiveEnglish.onBackspace()
        reconversion.clear()
        pinyinUndo.clearPendingUndo()
    }

    fun onEngineCommitResult(result: KeyProcessResult.CommitText, snapshot: EngineSnapshot) {
        reconversion.clear()
        pinyinUndo.onEngineCommitResult(
            committedText = result.text,
            engineStillComposing = snapshot.isComposing,
            activeMode = currentDerived().activeMode,
            schemaId = snapshot.schemaId
        )
    }

    suspend fun tryUndoLastChineseCommit(engine: InputEngine, sinkDispatcher: EngineSinkDispatcher): Boolean {
        val derived = currentDerived()
        val snap = engine.state.value
        val undo = pinyinUndo.consumeUndoIfEligible(
            activeMode = derived.activeMode,
            schemaId = snap.schemaId,
            panel = derived.panel,
            chordActive = isChordActive(),
            isComposing = snap.isComposing
        ) ?: return false
        if (!replayUndonePinyinKeys(engine, undo, derived.activeMode)) {
            return false
        }
        var deleted = false
        withSink { sink ->
            deleted = deleteCommittedForUndo(sink, undo.committedText)
        }
        if (!deleted) {
            engine.reset()
            candidateWindow.reset()
            t9Overlay.clearDigits()
            pinyinUndo.clearAll()
            return false
        }
        sinkDispatcher.syncComposingOnly(engine.state.value)
        publishState(engine)
        return true
    }

    suspend fun onExternalSelectionChanged(engine: InputEngine, onSettled: (() -> Unit)? = null) {
        try {
            val hadPassive = passiveEnglish.trackedPrefix.isNotEmpty()
            passiveEnglish.clear()
            pinyinUndo.clearPendingUndo()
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
        pinyinUndo.clearPendingUndo()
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
        if (event is ControllerEvent.SelectSyllable || event is ControllerEvent.UnlockSyllablesFrom) {
            pinyinUndo.invalidateActiveComposition()
            return event
        }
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
        if (!sessionProvider().oneShotEnglishFromT9) t9Overlay.resetOneShotBurst()
        val t9Snap = if (hwShowing) baseSnapshot else t9Overlay.augmentSnapshot(baseSnapshot, derived)
        val passiveSnap = passiveEnglish.effectiveSnapshot(t9Snap, buildContext(derived, hwShowing))
        return reconversion.effectiveSnapshot(passiveSnap, buildReconversionContext(derived, hwShowing))
    }

    fun projectWindowCandidates(
        baseWindowItems: List<WindowCandidateItem>,
        baseHasMore: Boolean,
        rawEngineSnap: EngineSnapshot,
        derived: DerivedKeyboardState,
        hwShowing: Boolean
    ): Pair<List<WindowCandidateItem>, Boolean> {
        val t9Items = if (hwShowing) {
            baseWindowItems
        } else {
            t9Overlay.augmentWindowCandidates(baseWindowItems, rawEngineSnap, derived)
        }
        val (passiveItems, passiveHasMore) = passiveEnglish.effectiveWindowCandidates(
            t9Items,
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

    private fun buildContext(derived: DerivedKeyboardState, hwShowing: Boolean): PassiveEnglishContext =
        PassiveEnglishContext(
            derived = derived,
            prefs = currentPrefs(),
            editorContext = currentEditorContext(),
            chordActive = isChordActive(),
            handwritingShowing = hwShowing,
            allowPrefixReplacement = sinkSupportsComposing() && derived.fieldKind != FieldKind.TERMINAL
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
        val tappedIndex = when (event) {
            is ControllerEvent.SelectCandidate -> event.indexOnPage
            is ControllerEvent.SelectWindowCandidate -> event.globalIndex
            else -> return
        }
        val commit = reconversion.consumeSelection(tappedIndex, ctx)
        if (commit != null) {
            withSink { sink -> applyReconversionCommit(sink, commit) }
        }
        publishState(engine)
    }

    private fun applyReconversionCommit(sink: InputSink, commit: ReconversionCommit) {
        if (commit.isSelection) {
            sink.replaceSelectedText(commit.targetText, commit.replacement)
        } else if (sink.deleteTrailingText(commit.targetText) == TrailingDeleteResult.DELETED) {
            sink.commitText(commit.replacement)
        }
    }

    private fun deleteCommittedForUndo(sink: InputSink, committedText: String): Boolean {
        if (!sink.capabilities.composing) {
            sink.deleteBackward(committedText.codePointCount(0, committedText.length))
            return true
        }
        return when (sink.deleteTrailingText(committedText)) {
            TrailingDeleteResult.DELETED -> true
            TrailingDeleteResult.ABORTED -> false
            TrailingDeleteResult.UNSUPPORTED -> {
                sink.deleteBackward(committedText.codePointCount(0, committedText.length))
                true
            }
        }
    }

    private fun replayUndonePinyinKeys(engine: InputEngine, undo: PendingPinyinUndo, activeMode: InputMode): Boolean {
        engine.reset()
        candidateWindow.reset()
        t9Overlay.clearDigits()
        var abortedReplay = false
        for (ks in undo.rawKeysyms) {
            val res = engine.onKey(EngineKeyEvent(ks))
            if (res is KeyProcessResult.CommitText) {
                abortedReplay = true
                break
            }
            if (activeMode == InputMode.PINYIN_T9) t9Overlay.onT9EngineKey(ks)
        }
        if (abortedReplay || !engine.state.value.isComposing) {
            engine.reset()
            candidateWindow.reset()
            t9Overlay.clearDigits()
            pinyinUndo.clearAll()
            return false
        }
        pinyinUndo.restoreRawKeysAfterUndo(undo.rawKeysyms)
        return true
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
        val tappedIndex = when (event) {
            is ControllerEvent.SelectCandidate -> event.indexOnPage
            is ControllerEvent.SelectWindowCandidate -> event.globalIndex
            else -> return
        }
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

    private fun applyPassiveEnglishCommit(sink: InputSink, commit: PassiveEnglishCommit): String = when (commit) {
        is PassiveEnglishCommit.AppendSuffix -> {
            sink.commitText(commit.suffix)
            commit.suffix
        }
        is PassiveEnglishCommit.ReplacePrefix -> applyPassivePrefixReplacement(sink, commit)
    }

    private fun applyPassivePrefixReplacement(sink: InputSink, commit: PassiveEnglishCommit.ReplacePrefix): String =
        when (sink.deleteTrailingText(commit.expectedPrefix)) {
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

    private fun resolveUnsupportedReplaceFallbackSuffix(commit: PassiveEnglishCommit.ReplacePrefix): String {
        if (commit.replacement.length <= commit.expectedPrefix.length) return ""
        return if (commit.replacement.startsWith(commit.expectedPrefix)) {
            commit.replacement.substring(commit.expectedPrefix.length)
        } else {
            commit.replacement.lowercase(Locale.ROOT).substring(commit.expectedPrefix.length)
        }
    }

    private suspend fun routeT9OverlaySelection(
        engine: InputEngine,
        event: ControllerEvent,
        engineSnap: EngineSnapshot,
        derived: DerivedKeyboardState
    ): ControllerEvent? {
        val selection = when (event) {
            is ControllerEvent.SelectCandidate ->
                t9Overlay.resolvePageSelection(event.indexOnPage, engineSnap, derived)
            is ControllerEvent.SelectWindowCandidate ->
                t9Overlay.resolveWindowSelection(event.globalIndex, candidateWindow.items, engineSnap, derived)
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
                when (event) {
                    is ControllerEvent.SelectCandidate -> ControllerEvent.SelectCandidate(selection.engineIndex)
                    is ControllerEvent.SelectWindowCandidate ->
                        ControllerEvent.SelectWindowCandidate(selection.engineIndex)
                    else -> event
                }
            }
        }
    }
}
