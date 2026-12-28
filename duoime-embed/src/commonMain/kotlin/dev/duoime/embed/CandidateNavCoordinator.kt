// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import androidx.compose.runtime.Immutable
import dev.duoime.core.engine.InputEngine
import dev.duoime.core.engine.InputSink
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.CandidateGridGeometry
import dev.duoime.core.model.CandidateNavAction
import dev.duoime.core.model.DerivedKeyboardState
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.GamepadKeymap
import dev.duoime.core.model.HostModifiers
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyProcessResult
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.core.model.WindowCandidateItem
import dev.duoime.core.sketch.SketchMode
import dev.duoime.ui.sketch.SketchBoardState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/** Mirrored Android `InputDevice.SOURCE_CLASS_JOYSTICK` bit (`0x10`) for pure-JVM testing. */
public const val INPUT_SOURCE_CLASS_JOYSTICK: Int = 0x00000010

/**
 * Returns `true` when [source] originates from an analog joystick / trigger class device
 * (`InputDevice.SOURCE_CLASS_JOYSTICK`) whose `MotionEvent`s should pass straight through to the
 * host app without IME consumption.
 */
public fun isJoystickMotionSource(source: Int): Boolean = (source and INPUT_SOURCE_CLASS_JOYSTICK) != 0

/**
 * Immutable routing inputs evaluated by [GamepadKeySessionTracker.onKeyDown].
 */
@Immutable
public data class GamepadRoutingState(
    public val isSelectionActive: Boolean,
    public val keymap: GamepadKeymap = GamepadKeymap.DEFAULT,
    public val passthrough: Boolean = false
)

/**
 * Decision produced by [GamepadKeySessionTracker.onKeyDown] for a hardware/gamepad key-down event.
 */
public sealed interface GamepadKeyDownDecision {
    /** Key was not handled by DuoIME; let the host/system handle both down and matching up. */
    public data object PassThrough : GamepadKeyDownDecision

    /** Key was consumed as a repeat of a non-repeatable/already-settled key without re-dispatching. */
    public data object ConsumedNoOp : GamepadKeyDownDecision

    /** Key was consumed and mapped to [action] for dispatch to [KeyboardController.dispatchNav]. */
    public data class DispatchNav(public val action: CandidateNavAction) : GamepadKeyDownDecision
}

/**
 * Pure-JVM stateful tracker enforcing symmetrical `onKeyDown` / `onKeyUp` consumption per
 * `(deviceId, keyCode)` pair for composing-only gamepad candidate navigation and Back handling.
 *
 * Guarantees:
 * - An `onKeyUp` is consumed if and only if its matching `onKeyDown` was consumed (preventing
 *   orphan key-up leaks after committing/cancelling composition on key-down, and preventing
 *   swallowing key-ups whose initial down passed through while idle).
 * - Held key repeats (`repeatCount > 0`) never hijack a button whose initial press passed through,
 *   and non-repeatable actions (`CommitHighlighted`, `Cancel`, `ToggleExpand`, etc.) stay consumed
 *   as [GamepadKeyDownDecision.ConsumedNoOp] while held instead of firing repeatedly.
 */
public class GamepadKeySessionTracker {
    private val consumedKeys = HashSet<Long>()

    public fun onKeyDown(
        deviceId: Int,
        keyCode: Int,
        repeatCount: Int,
        state: GamepadRoutingState
    ): GamepadKeyDownDecision {
        val packed = packKey(deviceId, keyCode)
        if (repeatCount > 0) {
            if (packed !in consumedKeys) return GamepadKeyDownDecision.PassThrough
            val action = if (state.isSelectionActive && !state.passthrough) state.keymap.resolve(keyCode) else null
            return if (action != null && action.isRepeatable) {
                GamepadKeyDownDecision.DispatchNav(action)
            } else {
                GamepadKeyDownDecision.ConsumedNoOp
            }
        }
        consumedKeys.remove(packed)
        if (state.passthrough || !state.isSelectionActive || state.keymap.isEmpty) {
            return GamepadKeyDownDecision.PassThrough
        }
        val action = state.keymap.resolve(keyCode) ?: return GamepadKeyDownDecision.PassThrough
        consumedKeys.add(packed)
        return GamepadKeyDownDecision.DispatchNav(action)
    }

    /** Records an externally consumed key-down (such as `KEYCODE_BACK`) for symmetrical key-up pairing. */
    public fun recordExternalConsumed(deviceId: Int, keyCode: Int) {
        consumedKeys.add(packKey(deviceId, keyCode))
    }

    /** Returns `true` if `(deviceId, keyCode)` is currently tracked as consumed. */
    public fun isConsumed(deviceId: Int, keyCode: Int): Boolean = packKey(deviceId, keyCode) in consumedKeys

    /** Consumes and clears the matching `(deviceId, keyCode)` down record, returning `true` iff consumed. */
    public fun onKeyUp(deviceId: Int, keyCode: Int): Boolean = consumedKeys.remove(packKey(deviceId, keyCode))

    /** Clears all tracked down keys (call on input session start/finish or window hide). */
    public fun clear() {
        consumedKeys.clear()
    }

    private fun packKey(deviceId: Int, keyCode: Int): Long =
        (deviceId.toLong() shl 32) or (keyCode.toLong() and 0xffffffffL)
}

/**
 * Pure-JVM predicate determining whether candidate selection navigation is currently active.
 *
 * Returns `false` when the quick drawer is open, when a non-candidate panel (`SYMBOL`, `CLIPBOARD`,
 * or `SKETCH`+`WHITEBOARD`) suppresses the candidate strip, or when neither composition
 * nor candidates are present.
 */
internal fun isCandidateSelectionActive(
    snapshot: EngineSnapshot,
    windowCandidates: List<WindowCandidateItem>,
    derived: DerivedKeyboardState
): Boolean {
    if (derived.drawerOpen) return false
    val suppressedPanel = derived.panel == KeyboardPanel.SYMBOL ||
        derived.panel == KeyboardPanel.CLIPBOARD ||
        (derived.panel == KeyboardPanel.SKETCH && derived.sketchMode == SketchMode.WHITEBOARD)
    if (suppressedPanel) return false
    if (derived.panel == KeyboardPanel.PRIMARY && !snapshot.isComposing && snapshot.highlightedIndex < 0) {
        return false
    }
    return snapshot.isComposing || snapshot.candidates.isNotEmpty() || windowCandidates.isNotEmpty()
}

/**
 * Maps [action] to a direct Android `(keyCode, metaState)` event when [hostModifiers] has any
 * modifier held or locked (`hostModifiers.anyActive == true`), bypassing IME composition.
 *
 * Returns `null` when no host modifier is active or when [action] is a UI/navigation/multi-char
 * action that should follow standard controller handling.
 */
internal fun resolveHostModifiedKeyEvent(action: KeyAction, hostModifiers: HostModifiers): Pair<Int, Int>? {
    if (!hostModifiers.anyActive) return null
    val hostMeta = hostModifiers.toAndroidMetaState()
    return when (action) {
        is KeyAction.Code -> action.keyCode to (action.metaState or hostMeta)
        is KeyAction.Engine -> KeyCodes.androidKeyCodeForKeysym(action.keysym)?.let { (code, charMeta) ->
            code to (charMeta or KeyCodes.x11MaskToAndroidMetaState(action.mask) or hostMeta)
        }
        is KeyAction.Backspace -> KeyCodes.KEYCODE_DEL to hostMeta
        is KeyAction.Enter, is KeyAction.Newline -> KeyCodes.KEYCODE_ENTER to hostMeta
        is KeyAction.Space -> KeyCodes.KEYCODE_SPACE to hostMeta
        is KeyAction.Text -> singleCharHostModifiedKey(action.text, hostMeta)
        is KeyAction.CommitPanelSymbol -> singleCharHostModifiedKey(action.text, hostMeta)
        else -> null
    }
}

private fun singleCharHostModifiedKey(text: String, hostMeta: Int): Pair<Int, Int>? {
    if (text.length != 1) return null
    val (code, charMeta) = KeyCodes.androidKeyCodeForChar(text[0]) ?: return null
    return code to (charMeta or hostMeta)
}

internal class CandidateNavResources(
    val candidateWindow: CandidateWindowTracker,
    val handwriting: HandwritingSessionCoordinator,
    val sinkDispatcher: EngineSinkDispatcher,
    val sketchBoardState: SketchBoardState,
    val sinkCoroutineDispatcher: CoroutineDispatcher
)

@Suppress("LongParameterList")
internal class CandidateNavHooks(
    val currentDerived: () -> DerivedKeyboardState,
    val currentPrefs: () -> KeyboardPrefs,
    val withSink: suspend ((InputSink) -> Unit) -> Unit,
    val toggleExpanded: () -> Unit,
    val collapseExpanded: () -> Unit,
    val publishState: (InputEngine) -> Unit,
    val overlayNav: () -> OverlayCandidateNavDelegate = { NoOpOverlayCandidateNavDelegate }
)

/**
 * Actor-thread helper coordinating semantic candidate navigation (`dispatchNav`), composing-only
 * `GamepadKeymap` dispatch, and host-modifier direct key bypass for [KeyboardControllerActor].
 */
internal class CandidateNavCoordinator(
    private val res: CandidateNavResources,
    private val hooks: CandidateNavHooks
) {
    suspend fun processCandidateEvent(
        engine: InputEngine,
        event: ControllerEvent,
        activeKeymap: GamepadKeymap,
        gamepadPassthrough: Boolean
    ): Boolean {
        when (event) {
            is ControllerEvent.SelectCandidate -> handleSelectCandidate(engine, event.indexOnPage)
            is ControllerEvent.SelectWindowCandidate -> handleSelectWindowCandidate(engine, event.globalIndex)
            is ControllerEvent.LoadMoreCandidates -> handleLoadMore(engine)
            is ControllerEvent.SelectSyllable -> handleSyllableMutation(engine) { engine.selectSyllable(event.index) }
            is ControllerEvent.UnlockSyllablesFrom ->
                handleSyllableMutation(engine) { engine.unlockSyllablesFrom(event.fromIndex) }
            else -> return processNavOrPageEvent(engine, event, activeKeymap, gamepadPassthrough)
        }
        return true
    }

    private suspend fun processNavOrPageEvent(
        engine: InputEngine,
        event: ControllerEvent,
        activeKeymap: GamepadKeymap,
        gamepadPassthrough: Boolean
    ): Boolean {
        when (event) {
            is ControllerEvent.Page -> {
                res.candidateWindow.clearLocalHighlight()
                hooks.overlayNav().clearOverlayHighlight()
                if (engine.page(event.forward)) hooks.publishState(engine)
            }
            is ControllerEvent.CandidateNav -> handleCandidateNav(engine, event.action, event.onPassThrough)
            is ControllerEvent.GamepadKey -> handleGamepadKey(engine, event, activeKeymap, gamepadPassthrough)
            else -> return false
        }
        return true
    }

    suspend fun handleReset(engine: InputEngine) {
        hooks.overlayNav().clearOverlayHighlight()
        engine.reset()
        res.sinkDispatcher.syncComposingOnly(engine.state.value)
        res.handwriting.clearCandidates(bumpRevision = true)
        hooks.collapseExpanded()
        withContext(res.sinkCoroutineDispatcher) { res.sketchBoardState.clearHandwritingStrokesSilent() }
        hooks.publishState(engine)
    }

    suspend fun commitHighlightedAndPublish(engine: InputEngine) {
        applyCandidateResultAndPublish(engine, res.candidateWindow.commitHighlighted(engine), engine.state.value)
    }

    suspend fun handleSyllableMutation(engine: InputEngine, mutate: () -> Boolean) {
        if (mutate()) {
            hooks.overlayNav().clearOverlayHighlight()
            res.sinkDispatcher.syncComposingOnly(engine.state.value)
            hooks.publishState(engine)
        }
    }

    private suspend fun handleLoadMore(engine: InputEngine) {
        val prevHasMore = res.candidateWindow.hasMore
        if (res.candidateWindow.loadMore(engine) || res.candidateWindow.hasMore != prevHasMore) {
            hooks.publishState(engine)
        }
    }

    private suspend fun handleSelectCandidate(engine: InputEngine, indexOnPage: Int) {
        hooks.overlayNav().clearOverlayHighlight()
        if (res.handwriting.isShowingCandidates(hooks.currentDerived())) {
            if (res.handwriting.commitCandidate(
                    indexOnPage,
                    res.sketchBoardState,
                    hooks.withSink,
                    hooks.collapseExpanded
                )
            ) {
                hooks.publishState(engine)
            }
            return
        }
        val result = engine.selectCandidate(indexOnPage)
        val snap = engine.state.value
        res.candidateWindow.syncWithSnapshot(snap, forceReset = true)
        applyCandidateResultAndPublish(engine, result, snap)
    }

    private suspend fun handleSelectWindowCandidate(engine: InputEngine, globalIndex: Int) {
        hooks.overlayNav().clearOverlayHighlight()
        if (res.handwriting.isShowingCandidates(hooks.currentDerived())) {
            handleSelectCandidate(engine, globalIndex)
            return
        }
        applyCandidateResultAndPublish(
            engine,
            res.candidateWindow.selectWindowCandidate(engine, globalIndex),
            engine.state.value
        )
    }

    private suspend fun applyCandidateResultAndPublish(
        engine: InputEngine,
        result: KeyProcessResult,
        snap: EngineSnapshot
    ) {
        if (result !is KeyProcessResult.PassThrough) res.sinkDispatcher.applyEngineResult(result, snap)
        hooks.publishState(engine)
    }

    suspend fun handleGamepadKey(
        engine: InputEngine,
        event: ControllerEvent.GamepadKey,
        activeKeymap: GamepadKeymap,
        gamepadPassthrough: Boolean
    ) {
        val keymap = event.keymapOverride ?: activeKeymap
        val action = if (gamepadPassthrough) null else keymap.resolve(event.keyCode)
        if (action == null) {
            withContext(res.sinkCoroutineDispatcher) { event.onPassThrough() }
            return
        }
        handleCandidateNav(engine, action, event.onPassThrough)
    }

    fun isHandwritingShowingCandidates(): Boolean = res.handwriting.isShowingCandidates(hooks.currentDerived())

    suspend fun executeEngineComposingNav(engine: InputEngine, action: CandidateNavAction) {
        val derived = hooks.currentDerived()
        syncCandidateWindowIfNeeded(engine, derived)
        executeAction(engine, derived, action)
        hooks.publishState(engine)
    }

    suspend fun cancelCompositionOrHandwriting(engine: InputEngine, includeHandwriting: Boolean): Boolean {
        if (engine.state.value.isComposing) {
            resetEngineComposition(engine)
            hooks.publishState(engine)
            return true
        }
        if (includeHandwriting && isHandwritingShowingCandidates()) {
            clearHandwritingCandidates()
            hooks.publishState(engine)
            return true
        }
        return false
    }

    suspend fun discardComposingAndHandwritingWithoutPublish(engine: InputEngine): Boolean {
        var changed = false
        if (engine.state.value.isComposing) {
            resetEngineComposition(engine)
            changed = true
        }
        if (isHandwritingShowingCandidates() || res.handwriting.hasCandidates) {
            clearHandwritingCandidates()
            changed = true
        }
        return changed
    }

    suspend fun discardCompositionIfActive(engine: InputEngine): Boolean =
        cancelCompositionOrHandwriting(engine, includeHandwriting = false)

    suspend fun flushCompositionIfActive(engine: InputEngine): Boolean {
        if (!engine.state.value.isComposing) return false
        res.sinkDispatcher.flushComposition(engine)
        res.candidateWindow.reset()
        hooks.collapseExpanded()
        hooks.publishState(engine)
        return true
    }

    suspend fun commitHandwritingIfActive(engine: InputEngine): Boolean {
        if (!isHandwritingShowingCandidates()) return false
        res.handwriting.commitHighlighted(res.sketchBoardState, hooks.withSink, hooks.collapseExpanded)
        hooks.publishState(engine)
        return true
    }

    suspend fun handleCandidateNav(engine: InputEngine, action: CandidateNavAction, onPassThrough: () -> Unit) {
        val derived = hooks.currentDerived()
        syncCandidateWindowIfNeeded(engine, derived)
        val snap = res.handwriting.effectiveSnapshot(engine.state.value, derived, hooks.currentPrefs())
        val (windowItems, _) = res.handwriting.effectiveWindowCandidates(
            res.candidateWindow.items,
            res.candidateWindow.hasMore,
            derived
        )
        if (!isCandidateSelectionActive(snap, windowItems, derived)) {
            withContext(res.sinkCoroutineDispatcher) { onPassThrough() }
            return
        }
        executeAction(engine, derived, action)
        hooks.publishState(engine)
    }

    private fun syncCandidateWindowIfNeeded(engine: InputEngine, derived: DerivedKeyboardState) {
        val hwShowing = res.handwriting.isShowingCandidates(derived)
        if (!hwShowing && res.candidateWindow.items.isEmpty() && engine.state.value.candidates.isNotEmpty()) {
            res.candidateWindow.syncWithSnapshot(engine.state.value)
        }
    }

    private suspend fun resetEngineComposition(engine: InputEngine) {
        hooks.overlayNav().clearOverlayHighlight()
        engine.reset()
        res.candidateWindow.reset()
        hooks.collapseExpanded()
        res.sinkDispatcher.syncComposingOnly(engine.state.value)
    }

    private suspend fun clearHandwritingCandidates() {
        res.handwriting.clearCandidates(bumpRevision = true)
        hooks.collapseExpanded()
        withContext(res.sinkCoroutineDispatcher) { res.sketchBoardState.clearHandwritingStrokesSilent() }
    }

    suspend fun dispatchHostModifiedKeyIfActive(
        engine: InputEngine,
        action: KeyAction,
        hostModifiers: HostModifiers
    ): Boolean {
        val (keyCode, metaState) = resolveHostModifiedKeyEvent(action, hostModifiers) ?: return false
        var stateChanged = false
        if (engine.state.value.isComposing) {
            engine.reset()
            res.candidateWindow.reset()
            res.sinkDispatcher.syncComposingOnly(engine.state.value)
            stateChanged = true
        }
        val derived = hooks.currentDerived()
        if (res.handwriting.hasCandidates || res.handwriting.isActiveInHandwriting(derived)) {
            val hadCandidates = res.handwriting.hasCandidates
            res.handwriting.clearCandidates(bumpRevision = true)
            if (hadCandidates) {
                hooks.collapseExpanded()
                stateChanged = true
            }
            withContext(res.sinkCoroutineDispatcher) { res.sketchBoardState.clearHandwritingStrokesSilent() }
        }
        hooks.withSink { it.sendKey(keyCode, metaState) }
        if (stateChanged) hooks.publishState(engine)
        return true
    }

    private suspend fun executeAction(engine: InputEngine, derived: DerivedKeyboardState, action: CandidateNavAction) {
        when (action) {
            CandidateNavAction.MoveLeft -> executeHorizontalMove(engine, derived, delta = -1)
            CandidateNavAction.MoveRight -> executeHorizontalMove(engine, derived, delta = 1)
            CandidateNavAction.MoveUp -> executeMoveUp(engine, derived)
            CandidateNavAction.MoveDown -> executeMoveDown(engine, derived)
            CandidateNavAction.PagePrev -> executePageStep(engine, derived, forward = false)
            CandidateNavAction.PageNext -> executePageStep(engine, derived, forward = true)
            is CandidateNavAction.SubPageStep -> executeSubPageStep(engine, derived, action.forward, action.step)
            else -> executeSessionNavAction(engine, derived, action)
        }
    }

    private suspend fun executeSessionNavAction(
        engine: InputEngine,
        derived: DerivedKeyboardState,
        action: CandidateNavAction
    ) {
        when (action) {
            CandidateNavAction.CommitHighlighted -> executeCommitHighlighted(engine, derived)
            CandidateNavAction.Cancel -> executeCancel(engine, derived)
            CandidateNavAction.Backspace -> executeBackspace(engine, derived)
            CandidateNavAction.Expand -> executeExpand(engine, derived)
            CandidateNavAction.Collapse -> hooks.collapseExpanded()
            CandidateNavAction.ToggleExpand -> executeToggleExpand(engine, derived)
            else -> Unit
        }
    }

    private fun executePageStep(engine: InputEngine, derived: DerivedKeyboardState, forward: Boolean) {
        if (!res.handwriting.isShowingCandidates(derived)) {
            hooks.overlayNav().clearOverlayHighlight()
            res.candidateWindow.stepPage(engine, forward)
        }
    }

    private fun executeExpand(engine: InputEngine, derived: DerivedKeyboardState) {
        if (!derived.candidatesExpanded && hasVisibleCandidates(engine, derived)) {
            hooks.toggleExpanded()
        }
    }

    private fun resolveColumns(derived: DerivedKeyboardState): Int {
        val hwShowing = res.handwriting.isShowingCandidates(derived)
        val hasT9Rail = !hwShowing &&
            derived.panel == KeyboardPanel.PRIMARY &&
            derived.activeMode == InputMode.PINYIN_T9
        return CandidateGridGeometry.resolveColumns(hasT9Rail)
    }

    private fun hasVisibleCandidates(engine: InputEngine, derived: DerivedKeyboardState): Boolean =
        if (res.handwriting.isShowingCandidates(derived)) {
            res.handwriting.hasCandidates
        } else {
            res.candidateWindow.items.isNotEmpty() || engine.state.value.candidates.isNotEmpty()
        }

    private fun executeHorizontalMove(engine: InputEngine, derived: DerivedKeyboardState, delta: Int) {
        if (res.handwriting.isShowingCandidates(derived)) {
            res.handwriting.moveHighlightHorizontal(delta)
        } else if (!hooks.overlayNav().moveHorizontal(engine, delta)) {
            res.candidateWindow.moveHighlightHorizontal(engine, delta)
        }
    }

    private fun executeMoveUp(engine: InputEngine, derived: DerivedKeyboardState) {
        if (!derived.candidatesExpanded) return
        val columns = resolveColumns(derived)
        val outcome = if (res.handwriting.isShowingCandidates(derived)) {
            res.handwriting.moveHighlightVertical(deltaRows = -1, columns = columns)
        } else {
            hooks.overlayNav().moveVertical(engine, deltaRows = -1, columns = columns)
                ?: res.candidateWindow.moveHighlightVertical(engine, deltaRows = -1, columns = columns)
        }
        if (outcome == VerticalNavResult.AT_TOP_BOUNDARY) hooks.collapseExpanded()
    }

    private fun executeMoveDown(engine: InputEngine, derived: DerivedKeyboardState) {
        if (!derived.candidatesExpanded) {
            if (hasVisibleCandidates(engine, derived)) hooks.toggleExpanded()
            return
        }
        val columns = resolveColumns(derived)
        if (res.handwriting.isShowingCandidates(derived)) {
            res.handwriting.moveHighlightVertical(deltaRows = 1, columns = columns)
        } else if (hooks.overlayNav().moveVertical(engine, deltaRows = 1, columns = columns) == null) {
            res.candidateWindow.moveHighlightVertical(engine, deltaRows = 1, columns = columns)
        }
    }

    private fun executeSubPageStep(engine: InputEngine, derived: DerivedKeyboardState, forward: Boolean, step: Int) {
        val delta = if (forward) step else -step
        if (res.handwriting.isShowingCandidates(derived)) {
            res.handwriting.moveHighlightHorizontal(delta)
        } else if (!hooks.overlayNav().moveHorizontal(engine, delta)) {
            res.candidateWindow.stepSubPage(engine, forward, step)
        }
    }

    private suspend fun executeCommitHighlighted(engine: InputEngine, derived: DerivedKeyboardState) {
        if (res.handwriting.isShowingCandidates(derived)) {
            res.handwriting.commitHighlighted(res.sketchBoardState, hooks.withSink, hooks.collapseExpanded)
            return
        }
        if (hooks.overlayNav().commitHighlightedIfOverlay(engine)) return
        if (res.candidateWindow.items.isNotEmpty()) {
            val result = res.candidateWindow.commitHighlighted(engine)
            if (result !is KeyProcessResult.PassThrough) {
                res.sinkDispatcher.applyEngineResult(result, engine.state.value)
            }
        } else if (engine.state.value.isComposing) {
            res.sinkDispatcher.flushComposition(engine)
        }
    }

    private suspend fun executeCancel(engine: InputEngine, derived: DerivedKeyboardState) {
        if (res.handwriting.isShowingCandidates(derived)) {
            clearHandwritingCandidates()
            return
        }
        resetEngineComposition(engine)
    }

    private suspend fun executeBackspace(engine: InputEngine, derived: DerivedKeyboardState) {
        if (res.handwriting.isShowingCandidates(derived)) {
            res.handwriting.handleKeyAction(
                action = KeyAction.Backspace,
                derived = derived,
                boardState = res.sketchBoardState,
                withSink = hooks.withSink,
                collapseExpanded = hooks.collapseExpanded
            )
            return
        }
        res.sinkDispatcher.dispatchBackspace(engine)
    }

    private fun executeToggleExpand(engine: InputEngine, derived: DerivedKeyboardState) {
        if (derived.candidatesExpanded) {
            hooks.collapseExpanded()
        } else if (hasVisibleCandidates(engine, derived)) {
            hooks.toggleExpanded()
        }
    }
}
