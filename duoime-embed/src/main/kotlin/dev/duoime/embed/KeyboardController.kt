// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import androidx.compose.runtime.Stable
import dev.duoime.core.engine.InputEngine
import dev.duoime.core.engine.InputSink
import dev.duoime.core.model.CandidateNavAction
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.ClipboardEntry
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.GamepadKeymap
import dev.duoime.core.model.HostModifiers
import dev.duoime.core.model.InputConstraints
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.core.model.LangKeyPlacement
import dev.duoime.core.model.Language
import dev.duoime.core.model.SymbolTabId
import dev.duoime.core.model.ToolbarMode
import dev.duoime.core.protocol.ExtensionToolbarButton
import dev.duoime.core.sketch.SketchMode
import dev.duoime.engine.lite.LiteInputEngine
import dev.duoime.ui.sketch.SketchBoardState
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Editor submission actions supported by actor-fenced voice commits and guarded dispatch APIs.
 */
public enum class GuardedEditorAction {
    ENTER,
    NEWLINE
}

/**
 * Hoisted, single-actor keyboard controller shared by `:app` (`InputMethodService`) and external
 * Compose embedders.
 *
 * Manages DuoIME's 3-layer orthogonal state (`KeyboardPrefs`, `SessionState`, `InputConstraints`)
 * derived cleanly via `deriveKeyboardState`, serializes every input event through a single FIFO
 * actor channel, recovers safely from per-event engine failures, and enforces strict sink ordering
 * (`commitText` before `setComposing`).
 */
@Stable
public class KeyboardController(
    scope: CoroutineScope,
    private val config: KeyboardControllerConfig = KeyboardControllerConfig(),
    engineFactory: suspend () -> InputEngine = DEFAULT_ENGINE_FACTORY,
    private val hostCallbacks: KeyboardHostCallbacks = KeyboardHostCallbacks(),
    private val fallbackEngineFactory: (suspend () -> InputEngine)? = DEFAULT_ENGINE_FACTORY
) {
    private val activeSinkRef = AtomicReference<InputSink?>(null)
    private val editorSessionEpoch = AtomicLong(0L)
    private val gamepadKeymapRef = AtomicReference(config.gamepadKeymap)
    private val eventChannel = Channel<ControllerEvent>(Channel.UNLIMITED)

    /**
     * Controller-owned handwriting scratchpad board. When [KeyboardControllerConfig.externalWhiteboardBoard]
     * is provided, this board is pinned to [SketchMode.HANDWRITING] so recognition listeners and
     * session/editor resets (`clearAllSilent`, `clearHandwritingStrokesSilent`) remain strictly
     * isolated from [whiteboardBoardState].
     */
    public val handwritingBoardState: SketchBoardState = if (config.externalWhiteboardBoard != null) {
        SketchBoardState(pinnedMode = SketchMode.HANDWRITING)
    } else {
        SketchBoardState().apply { mode = config.initialPrefs.preferredSketchMode }
    }

    /**
     * Active whiteboard [SketchBoardState]: either the host-owned
     * [KeyboardControllerConfig.externalWhiteboardBoard] or the shared [handwritingBoardState]
     * when running in unified dual-mode (default).
     */
    public val whiteboardBoardState: SketchBoardState = config.externalWhiteboardBoard ?: handwritingBoardState

    /**
     * Alias for the controller-owned [handwritingBoardState] retained for backwards compatibility
     * with unified dual-mode callers.
     */
    public val sketchBoardState: SketchBoardState = handwritingBoardState

    /**
     * Resolves the active [SketchBoardState] for [mode], returning [whiteboardBoardState] in
     * [SketchMode.WHITEBOARD] and [handwritingBoardState] in [SketchMode.HANDWRITING].
     */
    public fun activeSketchBoardState(mode: SketchMode = uiState.value.derived.sketchMode): SketchBoardState =
        if (mode == SketchMode.WHITEBOARD) whiteboardBoardState else handwritingBoardState

    private val actor = KeyboardControllerActor(
        scope = scope,
        config = config,
        engineFactory = engineFactory,
        hostCallbacks = hostCallbacks,
        fallbackEngineFactory = fallbackEngineFactory,
        activeSinkRef = activeSinkRef,
        eventChannel = eventChannel,
        sketchBoardState = handwritingBoardState,
        currentEditorSessionEpoch = editorSessionEpoch::get
    )

    private val actorJob: Job = scope.launch(config.engineDispatcher) {
        actor.runEventLoop()
    }

    public val uiState: StateFlow<KeyboardUiState>
        get() = actor.uiState

    /**
     * Reactive candidate-selection active state (`true` while composing or showing candidates on a
     * candidate-capable panel, `false` when idle or on a suppressed panel/drawer).
     */
    public val isSelectionActive: StateFlow<Boolean>
        get() = actor.isSelectionActive

    internal val prefixEnglishActive: StateFlow<Boolean>
        get() = actor.prefixEnglishActive

    /** Currently configured composing-only [GamepadKeymap] for hardware/gamepad navigation. */
    public val gamepadKeymap: GamepadKeymap
        get() = gamepadKeymapRef.get()

    public fun attachSink(sink: InputSink) {
        if (activeSinkRef.getAndSet(sink) !== sink) {
            editorSessionEpoch.incrementAndGet()
        }
    }

    public fun detachSink(sink: InputSink) {
        if (activeSinkRef.compareAndSet(sink, null)) {
            editorSessionEpoch.incrementAndGet()
        }
    }

    public fun onKeyPressDown(feedbackKey: FeedbackKey) {
        hostCallbacks.onFeedbackKey(feedbackKey)
    }

    public fun onKeyRepeat(feedbackKey: FeedbackKey) {
        hostCallbacks.onRepeatFeedbackKey(feedbackKey)
    }

    public fun onFlickArmed(feedbackKey: FeedbackKey) {
        hostCallbacks.onFlickArmed(feedbackKey)
    }

    public fun dispatchKeyAction(action: KeyAction) {
        sendEvent(ControllerEvent.Action(action))
    }

    /**
     * Records the start of an active Backspace hold ([holdToken]) on the single FIFO actor queue
     * so pre-edit auto-braking observes the exact composing state after any queued keystrokes.
     */
    public fun beginKeyHold(holdToken: Long) {
        sendEvent(ControllerEvent.BeginKeyHold(holdToken))
    }

    /**
     * Records the end or cancellation of an active Backspace hold ([holdToken]) on the FIFO
     * actor queue. Must be dispatched before a short-tap `KeyAction.Backspace` so taps never brake.
     */
    public fun endKeyHold(holdToken: Long) {
        sendEvent(ControllerEvent.EndKeyHold(holdToken))
    }

    /** Notifies the actor that Shift key hold has started on the grid (`shiftHeld = true` when `OFF`). */
    public fun beginShiftHold() {
        sendEvent(ControllerEvent.ShiftHoldBegin)
    }

    /**
     * Completes an active Shift hold on the grid: returns to `OFF` if [chordUsed], clears only
     * `shiftHeld` if [cancelled], or executes tap/double-tap Caps Lock state progression.
     */
    public fun endShiftHold(chordUsed: Boolean = false, cancelled: Boolean = false) {
        sendEvent(ControllerEvent.ShiftHoldEnd(chordUsed = chordUsed, cancelled = cancelled))
    }

    /**
     * Dispatches a semantic [CandidateNavAction] through the single FIFO actor queue.
     *
     * Active candidate selection is evaluated atomically on the actor thread: when active, the
     * action mutates highlight/paging/expansion/commit/cancel state; when idle (or after the
     * controller is closed), [onPassThrough] is invoked without mutating keyboard state.
     */
    public fun dispatchNav(action: CandidateNavAction, onPassThrough: () -> Unit = {}) {
        if (eventChannel.trySend(ControllerEvent.CandidateNav(action, onPassThrough)).isFailure) {
            onPassThrough()
        }
    }

    /**
     * Dispatches a hardware/gamepad Android [keyCode] through the single FIFO actor using
     * [keymap] (or the controller's active [gamepadKeymap] when `null`).
     *
     * Honors `EditorContext.extension.gamepadPassthrough == true` and [GamepadKeymap.NONE],
     * invoking [onPassThrough] whenever the key is unmapped, passthrough is active, or candidate
     * selection is idle.
     */
    public fun dispatchGamepadKey(keyCode: Int, keymap: GamepadKeymap? = null, onPassThrough: () -> Unit = {}) {
        if (eventChannel.trySend(ControllerEvent.GamepadKey(keyCode, keymap, onPassThrough)).isFailure) {
            onPassThrough()
        }
    }

    /** Updates the active composing-only [GamepadKeymap] (pass [GamepadKeymap.NONE] to disable). */
    public fun setGamepadKeymap(keymap: GamepadKeymap) {
        gamepadKeymapRef.set(keymap)
        sendEvent(ControllerEvent.SetGamepadKeymap(keymap))
    }

    /**
     * Updates held/locked host modifier state. While any modifier is active, mapped key presses
     * bypass IME composition and emit `InputSink.sendKey(keyCode, metaState)` directly; active
     * chord modifiers (`Ctrl`/`Alt`/`Meta`) temporarily project an ASCII QWERTY layout on
     * [KeyboardPanel.PRIMARY] without changing logical language or engine schema.
     */
    public fun setHostModifiers(
        ctrl: Boolean = false,
        alt: Boolean = false,
        shift: Boolean = false,
        meta: Boolean = false
    ) {
        setHostModifiers(HostModifiers(ctrl = ctrl, alt = alt, shift = shift, meta = meta))
    }

    /** Updates held/locked host modifier state from a [HostModifiers] value. */
    public fun setHostModifiers(modifiers: HostModifiers) {
        sendEvent(ControllerEvent.SetHostModifiers(modifiers))
    }

    /**
     * Dispatches a fenced [action] (`ENTER` or `NEWLINE`) through the single FIFO actor only while
     * [canExecute] evaluates to `true` on `sinkDispatcher` right before engine mutation and sink writes.
     */
    public fun dispatchGuardedEditorAction(action: GuardedEditorAction, canExecute: () -> Boolean) {
        sendEvent(ControllerEvent.GuardedAction(action, canExecute))
    }

    /**
     * Routes an unmodified or chord-modified Android hardware/host [keyCode] and [metaState]
     * through the single FIFO actor queue under the unified composing policy:
     * - Standalone physical modifier keys pass straight through without consuming latched
     *   on-screen extension modifiers.
     * - When on-screen extension modifiers are active, merges them into [metaState], applies the
     *   same composing policy (chord discards composing; non-chord flushes composing), dispatches
     *   via `InputSink.sendKey(keyCode, combinedMeta)`, and clears one-shot extension modifiers.
     * - Otherwise, while composing (or showing handwriting candidates), consumes composing
     *   navigation (`DPAD_*`, `PAGE_UP`/`PAGE_DOWN`), cancellation (`KEYCODE_ESCAPE`), `ENTER`,
     *   and `DEL` without invoking [onPassThrough]; other unmodified keys flush composition before
     *   invoking [onPassThrough], and chord-modified keys (`Ctrl`/`Alt`/`Meta`) discard active
     *   composition without altering logical language or panels before invoking [onPassThrough].
     * - When idle (or after the controller is closed), invokes [onPassThrough] directly.
     */
    public fun dispatchGuardedKey(keyCode: Int, metaState: Int = 0, onPassThrough: () -> Unit = {}) {
        if (eventChannel.trySend(ControllerEvent.GuardedKey(keyCode, metaState, onPassThrough)).isFailure) {
            onPassThrough()
        }
    }

    public fun toggleLanguage() {
        sendNav(NavCommand.ToggleLanguage)
    }

    public fun setLanguage(language: Language) {
        sendNav(NavCommand.SetLanguage(language))
    }

    public fun setChineseScheme(scheme: ChineseScheme) {
        sendNav(NavCommand.SelectChineseScheme(scheme))
    }

    public fun cycleChineseScheme() {
        sendNav(NavCommand.CycleChineseScheme)
    }

    public fun setVariant(variant: ChineseVariant) {
        sendNav(NavCommand.SetVariant(variant))
    }

    public fun openPanel(panel: KeyboardPanel, tab: SymbolTabId? = null) {
        sendNav(NavCommand.OpenPanel(panel, tab))
    }

    public fun closePanel() {
        sendNav(NavCommand.ClosePanel)
    }

    public fun togglePanelLock() {
        sendNav(NavCommand.TogglePanelLock)
    }

    public fun toggleDrawer() {
        sendNav(NavCommand.ToggleDrawer)
    }

    public fun toggleCandidateExpand() {
        sendNav(NavCommand.ToggleCandidateExpand)
    }

    public fun collapseCandidates() {
        sendNav(NavCommand.CollapseCandidates)
    }

    public fun updateConstraints(constraints: InputConstraints, restarting: Boolean = false) {
        editorSessionEpoch.incrementAndGet()
        sendEvent(ControllerEvent.ConstraintsChanged(constraints, restarting))
    }

    public fun updatePrefs(prefs: KeyboardPrefs) {
        sendEvent(ControllerEvent.PrefsChanged(prefs))
    }

    public fun setLanguageMemoryKey(key: String?) {
        sendEvent(ControllerEvent.HostStateChanged(memoryKeyUpdate = true, languageMemoryKey = key))
    }

    public fun updatePosture(postureKey: String?, rememberedScheme: ChineseScheme? = null) {
        sendEvent(ControllerEvent.PostureChanged(postureKey, rememberedScheme))
    }

    public fun selectCandidate(indexOnPage: Int) {
        sendEvent(ControllerEvent.SelectCandidate(indexOnPage))
    }

    public fun selectWindowCandidate(globalIndex: Int) {
        sendEvent(ControllerEvent.SelectWindowCandidate(globalIndex))
    }

    public fun loadMoreCandidates() {
        sendEvent(ControllerEvent.LoadMoreCandidates)
    }

    public fun selectSyllable(index: Int) {
        sendEvent(ControllerEvent.SelectSyllable(index))
    }

    public fun unlockSyllablesFrom(fromIndex: Int) {
        sendEvent(ControllerEvent.UnlockSyllablesFrom(fromIndex))
    }

    public fun pageCandidates(forward: Boolean) {
        sendEvent(ControllerEvent.Page(forward))
    }

    public fun dispatchExtensionButton(button: ExtensionToolbarButton) {
        dispatchExtensionButton(button, longPress = false)
    }

    public fun dispatchExtensionButton(button: ExtensionToolbarButton, longPress: Boolean) {
        sendEvent(ControllerEvent.ExtensionButton(button, longPress = longPress))
    }

    /**
     * Updates the active [EditorContext] and derived [InputConstraints].
     *
     * Hosts entering a transient incognito/password prompt in a terminal or command field should
     * dismiss any active pre-edit first (e.g. `dispatchGuardedKey(KeyCodes.KEYCODE_ESCAPE)` or
     * `reset()`) and call `setLanguage(Language.ENGLISH)` prior to `updateEditorContext(EditorContext(
     * fieldKind = FieldKind.TERMINAL, incognito = true), restarting = true)` so Rime skips a
     * redundant Chinese `*_incognito` schema reload without committing stale pinyin into the
     * password field, while applying `EngineOptions.INCOGNITO`, pausing clipboard history, keeping
     * persistent prefs unchanged, and preserving offline voice availability.
     */
    public fun updateEditorContext(context: EditorContext, restarting: Boolean = false) {
        editorSessionEpoch.incrementAndGet()
        sendEvent(ControllerEvent.EditorChanged(context, restarting))
    }

    public fun updateOverlayMode(isOverlay: Boolean) {
        sendEvent(ControllerEvent.HostStateChanged(isOverlay = isOverlay))
    }

    public fun updateHeightFraction(fraction: Float) {
        sendEvent(ControllerEvent.HostStateChanged(heightFraction = fraction))
    }

    public fun updateClipboardState(entries: List<ClipboardEntry>, recordingEnabled: Boolean) {
        sendEvent(ControllerEvent.ClipboardStateChanged(entries, recordingEnabled))
    }

    public fun updateHostPolicy(
        langKeyPlacement: LangKeyPlacement = LangKeyPlacement.TOOLBAR,
        initialSymbolTab: SymbolTabId = SymbolTabId.COMMON,
        toolbarMode: ToolbarMode = ToolbarMode.FULL,
        hostOwnsHeight: Boolean = false
    ) {
        sendEvent(ControllerEvent.HostPolicyChanged(langKeyPlacement, initialSymbolTab, toolbarMode, hostOwnsHeight))
    }

    public fun setIncludeNumberRow(enabled: Boolean) {
        sendNav(NavCommand.SetNumberRow(enabled))
    }

    public fun setReverseFlickDirection(enabled: Boolean) {
        sendNav(NavCommand.SetReverseFlick(enabled))
    }

    public fun setChineseSwipeDownLowercaseAscii(enabled: Boolean) {
        sendNav(NavCommand.SetChineseSwipeDownLowercaseAscii(enabled))
    }

    public fun setEinkKeycapStampMs(durationMs: Long) {
        sendNav(NavCommand.SetEinkKeycapStampMs(KeyboardPrefs.clampEinkKeycapStampMs(durationMs)))
    }

    public fun setIncognito(enabled: Boolean) {
        sendNav(NavCommand.SetIncognito(enabled))
    }

    public fun toggleIncognito() {
        sendNav(NavCommand.ToggleIncognito)
    }

    public fun updateSchemaMappings(
        modeSchemaIds: Map<InputMode, String>,
        chineseSchemeSchemaIds: Map<ChineseScheme, String>? = null
    ) {
        sendEvent(ControllerEvent.UpdateSchemaMappings(modeSchemaIds, chineseSchemeSchemaIds))
    }

    /**
     * Runs [action] exclusively on the controller's single engine actor thread with the currently
     * active [InputEngine], then resets candidate pagination, syncs composing state, updates
     * tracked schema state, and republishes [uiState].
     *
     * Never invoke [withActiveEngine] or [reloadEngine] synchronously from inside [action].
     */
    @Suppress("UNCHECKED_CAST")
    public suspend fun <T> withActiveEngine(action: (InputEngine) -> T): T {
        val result = CompletableDeferred<Any?>()
        if (eventChannel.trySend(ControllerEvent.RunWithEngine(action, result)).isFailure) {
            val err = CancellationException("KeyboardController is closed")
            result.cancel(err)
            throw err
        }
        return result.await() as T
    }

    public fun dismissEngineError() {
        sendEvent(ControllerEvent.DismissEngineError)
    }

    public fun reloadHandwritingModel() {
        sendEvent(ControllerEvent.ReloadHandwritingModel)
    }

    /**
     * Commits finalized voice transcript [text] through the single FIFO actor, flushing any
     * active inline composition first, and optionally runs [postCommitAction] synchronously inside
     * the same actor turn when the text commit succeeds. [canExecute] is evaluated on
     * `sinkDispatcher` right before every [InputSink] write, and [onResult] reports on
     * `sinkDispatcher` whether the voice transcript commit succeeded.
     */
    @Suppress("LongParameterList")
    public fun commitVoiceText(
        text: String,
        keepPanelOpen: Boolean = true,
        canExecute: () -> Boolean = { true },
        onResult: (Boolean) -> Unit = {},
        postCommitAction: GuardedEditorAction? = null,
        postCommitKeys: List<KeyAction> = emptyList()
    ) {
        sendEvent(
            ControllerEvent.CommitVoiceText(text, keepPanelOpen, canExecute, onResult, postCommitAction, postCommitKeys)
        )
    }

    /**
     * Dispatches [action] on the single FIFO actor only if [canExecute] evaluates to `true` on
     * `sinkDispatcher` at execution time (fencing buffered keystrokes against editor switches).
     */
    public fun dispatchGuardedKeyAction(action: KeyAction, canExecute: () -> Boolean = { true }) {
        sendEvent(ControllerEvent.GuardedKeyAction(action, canExecute))
    }

    /**
     * Undoes a recent auto-inserted voice utterance on the single FIFO actor by flushing active
     * composing text and deleting [expectedText] atomically via [InputSink.deleteTrailingText]
     * (falling back to grapheme-cluster [InputSink.deleteBackward] only when unsupported).
     */
    public fun undoVoiceText(expectedText: String, canExecute: () -> Boolean = { true }) {
        sendEvent(ControllerEvent.UndoVoiceText(expectedText, canExecute))
    }

    public fun reset() {
        editorSessionEpoch.incrementAndGet()
        sendEvent(ControllerEvent.Reset)
    }

    /**
     * Notifies the actor of an external editor cursor/selection change while not resetting active
     * composition: clears transient passive English/undo state and refreshes post-commit Chinese
     * reconversion candidates in standard composing editors.
     */
    public fun onExternalSelectionChanged() {
        editorSessionEpoch.incrementAndGet()
        sendEvent(ControllerEvent.ExternalSelectionChanged())
    }

    internal fun onExternalSelectionChanged(onSettled: (() -> Unit)?) {
        editorSessionEpoch.incrementAndGet()
        sendEvent(ControllerEvent.ExternalSelectionChanged(onSettled))
    }

    public fun reloadEngine(
        engineFactory: suspend () -> InputEngine,
        fallbackEngineFactory: (suspend () -> InputEngine)? = this.fallbackEngineFactory,
        modeSchemaIds: Map<InputMode, String> = config.modeSchemaIds,
        chineseSchemeSchemaIds: Map<ChineseScheme, String> = config.chineseSchemeSchemaIds
    ) {
        sendEvent(
            ControllerEvent.ReloadEngine(engineFactory, fallbackEngineFactory, modeSchemaIds, chineseSchemeSchemaIds)
        )
    }

    public fun close() {
        editorSessionEpoch.incrementAndGet()
        eventChannel.close()
        actorJob.cancel()
    }

    private fun sendEvent(event: ControllerEvent) {
        eventChannel.trySend(event)
    }

    private fun sendNav(command: NavCommand) = sendEvent(ControllerEvent.Nav(command))

    public companion object {
        public val HEIGHT_PRESETS: List<Float> = listOf(0.50f, 0.75f, 0.90f, 1.00f)
        public val DEFAULT_ENGINE_FACTORY: suspend () -> InputEngine = { LiteInputEngine.createDefault() }
    }
}
