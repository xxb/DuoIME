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
import dev.duoime.engine.lite.LiteInputEngine
import dev.duoime.ui.sketch.SketchBoardState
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
enum class GuardedEditorAction {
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
class KeyboardController(
    scope: CoroutineScope,
    private val config: KeyboardControllerConfig = KeyboardControllerConfig(),
    engineFactory: suspend () -> InputEngine = DEFAULT_ENGINE_FACTORY,
    private val hostCallbacks: KeyboardHostCallbacks = KeyboardHostCallbacks(),
    private val fallbackEngineFactory: (suspend () -> InputEngine)? = DEFAULT_ENGINE_FACTORY
) {
    private val activeSinkRef = AtomicReference<InputSink?>(null)
    private val gamepadKeymapRef = AtomicReference(config.gamepadKeymap)
    private val eventChannel = Channel<ControllerEvent>(Channel.UNLIMITED)

    val sketchBoardState: SketchBoardState = SketchBoardState().apply { mode = config.initialPrefs.preferredSketchMode }

    private val actor = KeyboardControllerActor(
        scope = scope,
        config = config,
        engineFactory = engineFactory,
        hostCallbacks = hostCallbacks,
        fallbackEngineFactory = fallbackEngineFactory,
        activeSinkRef = activeSinkRef,
        eventChannel = eventChannel,
        sketchBoardState = sketchBoardState
    )

    private val actorJob: Job = scope.launch(config.engineDispatcher) {
        actor.runEventLoop()
    }

    val uiState: StateFlow<KeyboardUiState>
        get() = actor.uiState

    /**
     * Reactive candidate-selection active state (`true` while composing or showing candidates on a
     * candidate-capable panel, `false` when idle or on a suppressed panel/drawer).
     */
    val isSelectionActive: StateFlow<Boolean>
        get() = actor.isSelectionActive

    /** Currently configured composing-only [GamepadKeymap] for hardware/gamepad navigation. */
    val gamepadKeymap: GamepadKeymap
        get() = gamepadKeymapRef.get()

    fun attachSink(sink: InputSink) = activeSinkRef.set(sink)

    fun detachSink(sink: InputSink) {
        activeSinkRef.compareAndSet(sink, null)
    }

    fun onKeyPressDown(feedbackKey: FeedbackKey) = hostCallbacks.onFeedbackKey(feedbackKey)

    fun onKeyRepeat(feedbackKey: FeedbackKey) = hostCallbacks.onRepeatFeedbackKey(feedbackKey)

    fun dispatchKeyAction(action: KeyAction) = sendEvent(ControllerEvent.Action(action))

    /**
     * Dispatches a semantic [CandidateNavAction] through the single FIFO actor queue.
     *
     * Active candidate selection is evaluated atomically on the actor thread: when active, the
     * action mutates highlight/paging/expansion/commit/cancel state; when idle (or after the
     * controller is closed), [onPassThrough] is invoked without mutating keyboard state.
     */
    fun dispatchNav(action: CandidateNavAction, onPassThrough: () -> Unit = {}) {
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
    fun dispatchGamepadKey(keyCode: Int, keymap: GamepadKeymap? = null, onPassThrough: () -> Unit = {}) {
        if (eventChannel.trySend(ControllerEvent.GamepadKey(keyCode, keymap, onPassThrough)).isFailure) {
            onPassThrough()
        }
    }

    /** Updates the active composing-only [GamepadKeymap] (pass [GamepadKeymap.NONE] to disable). */
    fun setGamepadKeymap(keymap: GamepadKeymap) {
        gamepadKeymapRef.set(keymap)
        sendEvent(ControllerEvent.SetGamepadKeymap(keymap))
    }

    /**
     * Updates held/locked host modifier state. While any modifier is active, mapped key presses
     * bypass IME composition and emit `InputSink.sendKey(keyCode, metaState)` directly.
     */
    fun setHostModifiers(ctrl: Boolean = false, alt: Boolean = false, shift: Boolean = false, meta: Boolean = false) =
        setHostModifiers(HostModifiers(ctrl = ctrl, alt = alt, shift = shift, meta = meta))

    /** Updates held/locked host modifier state from a [HostModifiers] value. */
    fun setHostModifiers(modifiers: HostModifiers) = sendEvent(ControllerEvent.SetHostModifiers(modifiers))

    /**
     * Dispatches a fenced [action] (`ENTER` or `NEWLINE`) through the single FIFO actor only while
     * [canExecute] evaluates to `true` on `sinkDispatcher` right before engine mutation and sink writes.
     */
    fun dispatchGuardedEditorAction(action: GuardedEditorAction, canExecute: () -> Boolean) =
        sendEvent(ControllerEvent.GuardedAction(action, canExecute))

    fun toggleLanguage() = sendNav(NavCommand.ToggleLanguage)

    fun setLanguage(language: Language) = sendNav(NavCommand.SetLanguage(language))

    fun setChineseScheme(scheme: ChineseScheme) = sendNav(NavCommand.SelectChineseScheme(scheme))

    fun cycleChineseScheme() = sendNav(NavCommand.CycleChineseScheme)

    fun setVariant(variant: ChineseVariant) = sendNav(NavCommand.SetVariant(variant))

    fun openPanel(panel: KeyboardPanel, tab: SymbolTabId? = null) = sendNav(NavCommand.OpenPanel(panel, tab))

    fun closePanel() = sendNav(NavCommand.ClosePanel)

    fun togglePanelLock() = sendNav(NavCommand.TogglePanelLock)

    fun toggleDrawer() = sendNav(NavCommand.ToggleDrawer)

    fun toggleCandidateExpand() = sendNav(NavCommand.ToggleCandidateExpand)

    fun collapseCandidates() = sendNav(NavCommand.CollapseCandidates)

    fun updateConstraints(constraints: InputConstraints, restarting: Boolean = false) =
        sendEvent(ControllerEvent.ConstraintsChanged(constraints, restarting))

    fun updatePrefs(prefs: KeyboardPrefs) = sendEvent(ControllerEvent.PrefsChanged(prefs))

    fun setLanguageMemoryKey(key: String?) =
        sendEvent(ControllerEvent.HostStateChanged(memoryKeyUpdate = true, languageMemoryKey = key))

    fun selectCandidate(indexOnPage: Int) = sendEvent(ControllerEvent.SelectCandidate(indexOnPage))

    fun selectWindowCandidate(globalIndex: Int) = sendEvent(ControllerEvent.SelectWindowCandidate(globalIndex))

    fun loadMoreCandidates() = sendEvent(ControllerEvent.LoadMoreCandidates)

    fun selectSyllable(index: Int) = sendEvent(ControllerEvent.SelectSyllable(index))

    fun unlockSyllablesFrom(fromIndex: Int) = sendEvent(ControllerEvent.UnlockSyllablesFrom(fromIndex))

    fun pageCandidates(forward: Boolean) = sendEvent(ControllerEvent.Page(forward))

    fun dispatchExtensionButton(button: ExtensionToolbarButton) = sendEvent(ControllerEvent.ExtensionButton(button))

    fun updateEditorContext(context: EditorContext, restarting: Boolean = false) =
        sendEvent(ControllerEvent.EditorChanged(context, restarting))

    fun updateOverlayMode(isOverlay: Boolean) = sendEvent(ControllerEvent.HostStateChanged(isOverlay = isOverlay))

    fun updateHeightFraction(fraction: Float) = sendEvent(ControllerEvent.HostStateChanged(heightFraction = fraction))

    fun updateClipboardState(entries: List<ClipboardEntry>, recordingEnabled: Boolean) =
        sendEvent(ControllerEvent.ClipboardStateChanged(entries, recordingEnabled))

    fun updateHostPolicy(
        langKeyPlacement: LangKeyPlacement = LangKeyPlacement.TOOLBAR,
        initialSymbolTab: SymbolTabId = SymbolTabId.COMMON,
        toolbarMode: ToolbarMode = ToolbarMode.FULL,
        hostOwnsHeight: Boolean = false
    ) = sendEvent(ControllerEvent.HostPolicyChanged(langKeyPlacement, initialSymbolTab, toolbarMode, hostOwnsHeight))

    fun setIncludeNumberRow(enabled: Boolean) = sendNav(NavCommand.SetNumberRow(enabled))

    fun setReverseFlickDirection(enabled: Boolean) = sendNav(NavCommand.SetReverseFlick(enabled))

    fun setIncognito(enabled: Boolean) = sendNav(NavCommand.SetIncognito(enabled))

    fun toggleIncognito() = sendNav(NavCommand.ToggleIncognito)

    fun updateSchemaMappings(
        modeSchemaIds: Map<InputMode, String>,
        chineseSchemeSchemaIds: Map<ChineseScheme, String>? = null
    ) = sendEvent(ControllerEvent.UpdateSchemaMappings(modeSchemaIds, chineseSchemeSchemaIds))

    /**
     * Runs [action] exclusively on the controller's single engine actor thread with the currently
     * active [InputEngine], then resets candidate pagination, syncs composing state, updates
     * tracked schema state, and republishes [uiState].
     *
     * Never invoke [withActiveEngine] or [reloadEngine] synchronously from inside [action].
     */
    @Suppress("UNCHECKED_CAST")
    suspend fun <T> withActiveEngine(action: (InputEngine) -> T): T {
        val result = CompletableDeferred<Any?>()
        if (eventChannel.trySend(ControllerEvent.RunWithEngine(action, result)).isFailure) {
            val err = CancellationException("KeyboardController is closed")
            result.cancel(err)
            throw err
        }
        return result.await() as T
    }

    fun dismissEngineError() = sendEvent(ControllerEvent.DismissEngineError)

    fun reloadHandwritingModel() = sendEvent(ControllerEvent.ReloadHandwritingModel)

    /**
     * Commits finalized voice transcript [text] through the single FIFO actor, flushing any
     * active inline composition first, and optionally runs [postCommitAction] synchronously inside
     * the same actor turn when the text commit succeeds. [canExecute] is evaluated on
     * `sinkDispatcher` right before every [InputSink] write, and [onResult] reports on
     * `sinkDispatcher` whether the voice transcript commit succeeded.
     */
    fun commitVoiceText(
        text: String,
        keepPanelOpen: Boolean = true,
        canExecute: () -> Boolean = { true },
        onResult: (Boolean) -> Unit = {},
        postCommitAction: GuardedEditorAction? = null
    ) = sendEvent(ControllerEvent.CommitVoiceText(text, keepPanelOpen, canExecute, onResult, postCommitAction))

    /**
     * Undoes a recent auto-inserted voice utterance on the single FIFO actor by flushing active
     * composing text and deleting [expectedText] atomically via [InputSink.deleteTrailingText]
     * (falling back to grapheme-cluster [InputSink.deleteBackward] only when unsupported).
     */
    fun undoVoiceText(expectedText: String, canExecute: () -> Boolean = { true }) =
        sendEvent(ControllerEvent.UndoVoiceText(expectedText, canExecute))

    fun reset() = sendEvent(ControllerEvent.Reset)

    fun reloadEngine(
        engineFactory: suspend () -> InputEngine,
        fallbackEngineFactory: (suspend () -> InputEngine)? = this.fallbackEngineFactory,
        modeSchemaIds: Map<InputMode, String> = config.modeSchemaIds,
        chineseSchemeSchemaIds: Map<ChineseScheme, String> = config.chineseSchemeSchemaIds
    ) = sendEvent(
        ControllerEvent.ReloadEngine(engineFactory, fallbackEngineFactory, modeSchemaIds, chineseSchemeSchemaIds)
    )

    fun close() {
        eventChannel.close()
        actorJob.cancel()
    }

    private fun sendEvent(event: ControllerEvent) {
        eventChannel.trySend(event)
    }

    private fun sendNav(command: NavCommand) = sendEvent(ControllerEvent.Nav(command))

    companion object {
        val HEIGHT_PRESETS: List<Float> = listOf(0.50f, 0.75f, 0.90f)
        val DEFAULT_ENGINE_FACTORY: suspend () -> InputEngine = { LiteInputEngine.createDefault() }
    }
}
