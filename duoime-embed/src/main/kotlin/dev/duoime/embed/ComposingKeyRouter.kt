// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.InputEngine
import dev.duoime.core.engine.InputSink
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.CandidateNavAction
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.HostModifiers
import dev.duoime.core.model.InputConstraints
import dev.duoime.core.model.KeyAction
import dev.duoime.core.protocol.ExtensionActionType
import dev.duoime.core.protocol.ExtensionToolbarButton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

internal class ComposingRouterHooks(
    val sinkCoroutineDispatcher: CoroutineDispatcher,
    val currentConstraints: () -> InputConstraints,
    val currentEditorContext: () -> EditorContext,
    val withSink: suspend ((InputSink) -> Unit) -> Unit,
    val publishState: (InputEngine) -> Unit
)

/**
 * Single source of truth for hardware, cursor-pad, extension-bar, and guarded host key routing
 * while IME composition (or handwriting candidate selection) is active.
 */
internal class ComposingKeyRouter(
    private val candidateNav: CandidateNavCoordinator,
    private val sinkDispatcher: EngineSinkDispatcher,
    private val extensionModifierTracker: ExtensionModifierTracker,
    private val hooks: ComposingRouterHooks,
    private val asciiLatch: AsciiLatchTracker = AsciiLatchTracker()
) {
    suspend fun handleControllerEvent(
        engine: InputEngine,
        event: ControllerEvent,
        hostModifiers: HostModifiers,
        onSendText: suspend (String) -> Unit
    ): Boolean = when (event) {
        is ControllerEvent.ExtensionButton -> {
            dispatchExtensionButton(engine, event.button, event.longPress, hostModifiers, onSendText)
            true
        }
        is ControllerEvent.GuardedKey -> {
            dispatchGuardedKey(engine, event.keyCode, event.metaState, hostModifiers, event.onPassThrough)
            true
        }
        else -> false
    }

    suspend fun dispatchModifiedOrCodeAction(
        engine: InputEngine,
        action: KeyAction,
        modifiers: HostModifiers
    ): Boolean {
        if (action is KeyAction.Code) {
            dispatchCodeKey(engine, action.keyCode, action.metaState, modifiers)
            if (modifiers.anyActive && extensionModifierTracker.clearOneShots()) hooks.publishState(engine)
            return true
        }
        if (modifiers.anyActive && candidateNav.dispatchHostModifiedKeyIfActive(engine, action, modifiers)) {
            val latchCleared = if (modifiers.hasChordModifier) asciiLatch.clear() else false
            if (extensionModifierTracker.clearOneShots() || latchCleared) hooks.publishState(engine)
            return true
        }
        return false
    }

    suspend fun dispatchCodeKey(engine: InputEngine, keyCode: Int, metaState: Int, effectiveModifiers: HostModifiers) {
        routeKeyWithPolicy(
            engine = engine,
            keyCode = keyCode,
            metaState = metaState,
            effectiveModifiers = effectiveModifiers
        ) { combinedMeta ->
            hooks.withSink { it.sendKey(keyCode, combinedMeta) }
        }
    }

    suspend fun dispatchGuardedKey(
        engine: InputEngine,
        keyCode: Int,
        metaState: Int,
        hostModifiers: HostModifiers,
        onPassThrough: () -> Unit
    ) {
        routeKeyWithPolicy(
            engine = engine,
            keyCode = keyCode,
            metaState = metaState,
            effectiveModifiers = hostModifiers
        ) {
            withContext(hooks.sinkCoroutineDispatcher) { onPassThrough() }
        }
    }

    suspend fun dispatchExtensionButton(
        engine: InputEngine,
        button: ExtensionToolbarButton,
        longPress: Boolean,
        hostModifiers: HostModifiers,
        onSendText: suspend (String) -> Unit
    ) {
        if (button.actionType == ExtensionActionType.MODIFIER) {
            extensionModifierTracker.onButton(button.value, longPress)
            hooks.publishState(engine)
            return
        }
        val effective = hostModifiers.merge(extensionModifierTracker.state.toHostModifiers())
        val consumedOneShots = when (button.actionType) {
            ExtensionActionType.SEND_TEXT -> dispatchExtensionSendText(engine, button.value, effective, onSendText)
            ExtensionActionType.SEND_KEY -> {
                val code = button.value.toIntOrNull() ?: return
                dispatchCodeKey(engine, code, metaState = 0, effectiveModifiers = effective)
                true
            }
            ExtensionActionType.HOST_COMMAND -> {
                val latchCleared = if (effective.hasChordModifier) {
                    candidateNav.discardCompositionIfActive(engine)
                    asciiLatch.clear()
                } else {
                    candidateNav.flushCompositionIfActive(engine)
                    false
                }
                hooks.withSink { it.sendHostCommand(button.id, button.value) }
                if (latchCleared) hooks.publishState(engine)
                false
            }
            ExtensionActionType.MODIFIER -> false
        }
        if (consumedOneShots && extensionModifierTracker.clearOneShots()) {
            hooks.publishState(engine)
        }
    }

    private suspend fun dispatchExtensionSendText(
        engine: InputEngine,
        text: String,
        effective: HostModifiers,
        onSendText: suspend (String) -> Unit
    ): Boolean {
        val modifiedKey = if (effective.hasChordModifier && text.length == 1) {
            resolveHostModifiedKeyEvent(KeyAction.Text(text), effective)
        } else {
            null
        }
        if (modifiedKey != null) {
            candidateNav.discardCompositionIfActive(engine)
            val latchCleared = asciiLatch.clear()
            hooks.withSink { it.sendKey(modifiedKey.first, modifiedKey.second) }
            if (latchCleared) hooks.publishState(engine)
        } else {
            onSendText(text)
        }
        return true
    }

    private suspend fun routeKeyWithPolicy(
        engine: InputEngine,
        keyCode: Int,
        metaState: Int,
        effectiveModifiers: HostModifiers,
        forwardUnconsumed: suspend (combinedMeta: Int) -> Unit
    ) {
        val combinedMeta = metaState or effectiveModifiers.toAndroidMetaState()
        val hasChord = effectiveModifiers.hasChordModifier || (metaState and CHORD_META_MASK) != 0
        if (hasChord) {
            candidateNav.cancelCompositionOrHandwriting(engine, includeHandwriting = true)
            if (asciiLatch.clear()) hooks.publishState(engine)
            forwardUnconsumed(combinedMeta)
            return
        }
        if (combinedMeta != 0) {
            candidateNav.flushCompositionIfActive(engine)
            if (asciiLatch.onKeyCode(keyCode, hasChord = false)) hooks.publishState(engine)
            forwardUnconsumed(combinedMeta)
            return
        }
        if (handleUnmodifiedComposingKey(engine, keyCode)) {
            if (keyCode == KeyCodes.KEYCODE_ESCAPE && asciiLatch.clear()) hooks.publishState(engine)
            return
        }
        candidateNav.flushCompositionIfActive(engine)
        if (asciiLatch.onKeyCode(keyCode, hasChord = false)) hooks.publishState(engine)
        forwardUnconsumed(0)
    }

    private suspend fun handleUnmodifiedComposingKey(engine: InputEngine, keyCode: Int): Boolean {
        if (keyCode == KeyCodes.KEYCODE_ESCAPE) {
            return candidateNav.cancelCompositionOrHandwriting(engine, includeHandwriting = true)
        }
        composingNavActionForKeyCode(keyCode)?.let { navAction ->
            val hwNavActive = isDpadNavKeyCode(keyCode) && candidateNav.isHandwritingShowingCandidates()
            if (!engine.state.value.isComposing && !hwNavActive) return false
            candidateNav.executeEngineComposingNav(engine, navAction)
            return true
        }
        return when (keyCode) {
            KeyCodes.KEYCODE_ENTER, KeyCodes.KEYCODE_NUMPAD_ENTER -> handleUnmodifiedEnter(engine)
            KeyCodes.KEYCODE_DEL -> {
                if (!engine.state.value.isComposing) return false
                sinkDispatcher.dispatchBackspace(engine)
                hooks.publishState(engine)
                true
            }
            else -> false
        }
    }

    private suspend fun handleUnmodifiedEnter(engine: InputEngine): Boolean {
        if (engine.state.value.isComposing) {
            sinkDispatcher.dispatchEnter(engine, hooks.currentConstraints(), hooks.currentEditorContext())
            hooks.publishState(engine)
            return true
        }
        return candidateNav.commitHandwritingIfActive(engine)
    }

    private companion object {
        private const val CHORD_META_MASK: Int =
            KeyCodes.META_CTRL_ON or KeyCodes.META_ALT_ON or KeyCodes.META_META_ON
    }
}

private fun isDpadNavKeyCode(keyCode: Int): Boolean = keyCode in KeyCodes.KEYCODE_DPAD_UP..KeyCodes.KEYCODE_DPAD_RIGHT

private fun composingNavActionForKeyCode(keyCode: Int): CandidateNavAction? = when (keyCode) {
    KeyCodes.KEYCODE_DPAD_LEFT -> CandidateNavAction.MoveLeft
    KeyCodes.KEYCODE_DPAD_RIGHT -> CandidateNavAction.MoveRight
    KeyCodes.KEYCODE_DPAD_UP -> CandidateNavAction.MoveUp
    KeyCodes.KEYCODE_DPAD_DOWN -> CandidateNavAction.MoveDown
    KeyCodes.KEYCODE_PAGE_UP -> CandidateNavAction.PagePrev
    KeyCodes.KEYCODE_PAGE_DOWN -> CandidateNavAction.PageNext
    else -> null
}

@Suppress("LongParameterList")
internal fun createActorComposingKeyRouter(
    candidateNav: CandidateNavCoordinator,
    sinkDispatcher: EngineSinkDispatcher,
    extensionModifierTracker: ExtensionModifierTracker,
    sinkCoroutineDispatcher: CoroutineDispatcher,
    currentConstraints: () -> InputConstraints,
    currentEditorContext: () -> EditorContext,
    withSink: suspend ((InputSink) -> Unit) -> Unit,
    publishState: (InputEngine) -> Unit,
    asciiLatch: AsciiLatchTracker = AsciiLatchTracker()
): ComposingKeyRouter = ComposingKeyRouter(
    candidateNav = candidateNav,
    sinkDispatcher = sinkDispatcher,
    extensionModifierTracker = extensionModifierTracker,
    hooks = ComposingRouterHooks(
        sinkCoroutineDispatcher = sinkCoroutineDispatcher,
        currentConstraints = currentConstraints,
        currentEditorContext = currentEditorContext,
        withSink = withSink,
        publishState = publishState
    ),
    asciiLatch = asciiLatch
)
