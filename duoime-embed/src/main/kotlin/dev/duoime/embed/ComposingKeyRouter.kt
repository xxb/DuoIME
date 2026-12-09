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

@Suppress("LongParameterList")
internal class ComposingRouterHooks(
    val sinkCoroutineDispatcher: CoroutineDispatcher,
    val currentConstraints: () -> InputConstraints,
    val currentEditorContext: () -> EditorContext,
    val withSink: suspend ((InputSink) -> Unit) -> Unit,
    val publishState: (InputEngine) -> Unit,
    val onChordModifierEngaged: (suspend (InputEngine) -> Boolean)? = null,
    val onChordShortcutFired: (suspend (InputEngine) -> Boolean)? = null,
    val onPostModifiedKeyAction: (KeyAction) -> Boolean = { false }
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
        onSendText: suspend (String) -> Boolean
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
            dispatchCodeActionWithCleanup(engine, action, modifiers)
            return true
        }
        if (modifiers.anyActive && candidateNav.dispatchHostModifiedKeyIfActive(engine, action, modifiers)) {
            finalizeHostModifiedAction(engine, action, modifiers)
            return true
        }
        return false
    }

    private suspend fun dispatchCodeActionWithCleanup(
        engine: InputEngine,
        action: KeyAction.Code,
        modifiers: HostModifiers
    ) {
        val isChord = modifiers.hasChordModifier || (action.metaState and CHORD_META_MASK) != 0
        dispatchCodeKey(engine, action.keyCode, action.metaState, modifiers)
        val oneShotsCleared = if (modifiers.anyActive) extensionModifierTracker.clearOneShots() else false
        val prefixCleared = extensionModifierTracker.clearPrefixEnglish()
        val postChanged = if (modifiers.anyActive || isChord) hooks.onPostModifiedKeyAction(action) else false
        if (oneShotsCleared || prefixCleared || postChanged) hooks.publishState(engine)
    }

    private suspend fun finalizeHostModifiedAction(engine: InputEngine, action: KeyAction, modifiers: HostModifiers) {
        val chordChanged = if (modifiers.hasChordModifier) fireChordShortcut(engine) else false
        val postChanged = hooks.onPostModifiedKeyAction(action)
        val oneShotsCleared = extensionModifierTracker.clearOneShots()
        val prefixCleared = extensionModifierTracker.clearPrefixEnglish()
        if (chordChanged || postChanged || oneShotsCleared || prefixCleared) {
            hooks.publishState(engine)
        }
    }

    private suspend fun engageChordModifier(engine: InputEngine): Boolean =
        hooks.onChordModifierEngaged?.invoke(engine) ?: discardChordFallback(engine)

    private suspend fun fireChordShortcut(engine: InputEngine): Boolean =
        hooks.onChordShortcutFired?.invoke(engine) ?: discardChordFallback(engine)

    private suspend fun discardChordFallback(engine: InputEngine): Boolean {
        val discarded = candidateNav.discardComposingAndHandwritingWithoutPublish(engine)
        val latchCleared = asciiLatch.clear()
        return discarded || latchCleared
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
        if (isStandaloneModifierKeyCode(keyCode)) {
            withContext(hooks.sinkCoroutineDispatcher) { onPassThrough() }
            return
        }
        val extModifiers = extensionModifierTracker.state.toHostModifiers()
        val effectiveModifiers = hostModifiers.merge(extModifiers)
        val applyExtensionModifiers = extModifiers.anyActive
        routeKeyWithPolicy(
            engine = engine,
            keyCode = keyCode,
            metaState = metaState,
            effectiveModifiers = effectiveModifiers
        ) { combinedMeta ->
            if (applyExtensionModifiers) {
                hooks.withSink { it.sendKey(keyCode, combinedMeta) }
            } else {
                withContext(hooks.sinkCoroutineDispatcher) { onPassThrough() }
            }
        }
        val oneShotsCleared = applyExtensionModifiers && extensionModifierTracker.clearOneShots()
        val prefixCleared = extensionModifierTracker.clearPrefixEnglish()
        if (oneShotsCleared || prefixCleared) {
            hooks.publishState(engine)
        }
    }

    suspend fun dispatchExtensionButton(
        engine: InputEngine,
        button: ExtensionToolbarButton,
        longPress: Boolean,
        hostModifiers: HostModifiers,
        onSendText: suspend (String) -> Boolean
    ) {
        if (button.actionType == ExtensionActionType.MODIFIER) {
            val updated = extensionModifierTracker.onButton(button.value, longPress)
            if (isChordModifierName(button.value) && updated.latchOf(button.value).isActive) {
                extensionModifierTracker.clearPrefixEnglish()
                engageChordModifier(engine)
            }
            hooks.publishState(engine)
            return
        }
        val effective = mergeEffectiveModifiers(hostModifiers, extensionModifierTracker.state)
        val outcome = if (longPress) {
            dispatchExtensionLongPress(engine, button, effective, onSendText)
        } else {
            dispatchExtensionAction(engine, button.id, button.actionType, button.value, effective, onSendText)
        }
        val prefixChanged = if (outcome.engagedPrefixEnglish) {
            val engaged = extensionModifierTracker.engagePrefixEnglish()
            val surfaceChanged = engageChordModifier(engine)
            engaged || surfaceChanged
        } else {
            extensionModifierTracker.clearPrefixEnglish()
        }
        val oneShotsCleared = outcome.consumedOneShots && extensionModifierTracker.clearOneShots()
        if (prefixChanged || oneShotsCleared) {
            hooks.publishState(engine)
        }
    }

    private suspend fun dispatchExtensionLongPress(
        engine: InputEngine,
        button: ExtensionToolbarButton,
        effective: HostModifiers,
        onSendText: suspend (String) -> Boolean
    ): ExtensionDispatchOutcome {
        val longAction = button.longPressActionType
        if (longAction != null) {
            return dispatchExtensionAction(engine, button.id, longAction, button.longPressValue, effective, onSendText)
        }
        if (button.actionType == ExtensionActionType.SEND_TEXT && button.longPressSubmit) {
            val committed = dispatchExtensionSendText(engine, button.value, effective, onSendText)
            if (committed) {
                dispatchCodeKey(engine, KeyCodes.KEYCODE_ENTER, metaState = 0, effectiveModifiers = HostModifiers.NONE)
            }
            return ExtensionDispatchOutcome(consumedOneShots = committed)
        }
        return ExtensionDispatchOutcome(consumedOneShots = false)
    }

    @Suppress("LongParameterList")
    private suspend fun dispatchExtensionAction(
        engine: InputEngine,
        buttonId: String,
        actionType: ExtensionActionType,
        value: String,
        effective: HostModifiers,
        onSendText: suspend (String) -> Boolean
    ): ExtensionDispatchOutcome = when (actionType) {
        ExtensionActionType.SEND_TEXT -> ExtensionDispatchOutcome(
            consumedOneShots = dispatchExtensionSendText(engine, value, effective, onSendText)
        )
        ExtensionActionType.SEND_KEY -> {
            val (code, keyMeta) = parseExtensionSendKeySpec(value)
                ?: return ExtensionDispatchOutcome(consumedOneShots = false)
            val combinedMeta = keyMeta or effective.toAndroidMetaState()
            dispatchCodeKey(engine, code, metaState = keyMeta, effectiveModifiers = effective)
            ExtensionDispatchOutcome(
                consumedOneShots = true,
                engagedPrefixEnglish = isPrefixEnglishChordKey(code, combinedMeta)
            )
        }
        ExtensionActionType.HOST_COMMAND -> ExtensionDispatchOutcome(
            consumedOneShots = dispatchExtensionHostCommand(engine, buttonId, value, effective)
        )
        ExtensionActionType.MODIFIER -> ExtensionDispatchOutcome(consumedOneShots = false)
    }

    private suspend fun dispatchExtensionHostCommand(
        engine: InputEngine,
        buttonId: String,
        value: String,
        effective: HostModifiers
    ): Boolean {
        val chordChanged = if (effective.hasChordModifier) {
            fireChordShortcut(engine)
        } else {
            candidateNav.flushCompositionIfActive(engine)
            false
        }
        if (chordChanged) hooks.publishState(engine)
        hooks.withSink { it.sendHostCommand(buttonId, value) }
        return false
    }

    private suspend fun dispatchExtensionSendText(
        engine: InputEngine,
        text: String,
        effective: HostModifiers,
        onSendText: suspend (String) -> Boolean
    ): Boolean {
        val modifiedKey = if (effective.hasChordModifier && text.length == 1) {
            resolveHostModifiedKeyEvent(KeyAction.Text(text), effective)
        } else {
            null
        }
        return if (modifiedKey != null) {
            if (fireChordShortcut(engine)) hooks.publishState(engine)
            hooks.withSink { it.sendKey(modifiedKey.first, modifiedKey.second) }
            true
        } else {
            onSendText(text)
        }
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
            if (fireChordShortcut(engine)) hooks.publishState(engine)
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
    asciiLatch: AsciiLatchTracker = AsciiLatchTracker(),
    onChordModifierEngaged: (suspend (InputEngine) -> Boolean)? = null,
    onChordShortcutFired: (suspend (InputEngine) -> Boolean)? = null,
    onPostModifiedKeyAction: (KeyAction) -> Boolean = { false }
): ComposingKeyRouter = ComposingKeyRouter(
    candidateNav = candidateNav,
    sinkDispatcher = sinkDispatcher,
    extensionModifierTracker = extensionModifierTracker,
    hooks = ComposingRouterHooks(
        sinkCoroutineDispatcher = sinkCoroutineDispatcher,
        currentConstraints = currentConstraints,
        currentEditorContext = currentEditorContext,
        withSink = withSink,
        publishState = publishState,
        onChordModifierEngaged = onChordModifierEngaged,
        onChordShortcutFired = onChordShortcutFired,
        onPostModifiedKeyAction = onPostModifiedKeyAction
    ),
    asciiLatch = asciiLatch
)

private fun isStandaloneModifierKeyCode(keyCode: Int): Boolean = keyCode in STANDALONE_MODIFIER_KEY_CODES

private const val KEYCODE_ALT_LEFT: Int = 57
private const val KEYCODE_ALT_RIGHT: Int = 58
private const val KEYCODE_SHIFT_LEFT: Int = 59
private const val KEYCODE_SHIFT_RIGHT: Int = 60
private const val KEYCODE_SYM: Int = 63
private const val KEYCODE_CTRL_LEFT: Int = 113
private const val KEYCODE_CTRL_RIGHT: Int = 114
private const val KEYCODE_CAPS_LOCK: Int = 115
private const val KEYCODE_SCROLL_LOCK: Int = 116
private const val KEYCODE_META_LEFT: Int = 117
private const val KEYCODE_META_RIGHT: Int = 118
private const val KEYCODE_FUNCTION: Int = 119
private const val KEYCODE_NUM_LOCK: Int = 143

private val STANDALONE_MODIFIER_KEY_CODES: Set<Int> = setOf(
    KEYCODE_ALT_LEFT,
    KEYCODE_ALT_RIGHT,
    KEYCODE_SHIFT_LEFT,
    KEYCODE_SHIFT_RIGHT,
    KEYCODE_SYM,
    KEYCODE_CTRL_LEFT,
    KEYCODE_CTRL_RIGHT,
    KEYCODE_CAPS_LOCK,
    KEYCODE_SCROLL_LOCK,
    KEYCODE_META_LEFT,
    KEYCODE_META_RIGHT,
    KEYCODE_FUNCTION,
    KEYCODE_NUM_LOCK
)

internal fun isChordModifierName(modifier: String): Boolean = when (modifier.trim().lowercase()) {
    "ctrl", "alt", "meta" -> true
    else -> false
}

internal fun isPrefixEnglishChordKey(keyCode: Int, combinedMeta: Int): Boolean =
    keyCode == KeyCodes.KEYCODE_B && combinedMeta == KeyCodes.META_CTRL_ON

private data class ExtensionDispatchOutcome(
    val consumedOneShots: Boolean,
    val engagedPrefixEnglish: Boolean = false
)

/**
 * Parses an `ExtensionActionType.SEND_KEY` value into `(keyCode, metaState)`.
 *
 * Accepts plain Android integer keycodes (e.g., `"111"`) or `+`-separated chord specs such as
 * `"ctrl+b"`, `"alt+b"`, `"alt+1"`, `"shift+tab"`, `"ctrl+shift+c"`, `"ctrl+["`, `"ctrl++"`, or
 * raw chord keycodes (`"ctrl+111"`).
 */
internal fun parseExtensionSendKeySpec(raw: String): Pair<Int, Int>? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    if ('+' !in trimmed) {
        return trimmed.toIntOrNull()?.takeIf { it > 0 }?.let { it to 0 }
    }
    val (prefix, keyToken) = if (trimmed.endsWith("++")) {
        trimmed.dropLast(2) to "+"
    } else {
        val splitIdx = trimmed.lastIndexOf('+')
        trimmed.substring(0, splitIdx) to trimmed.substring(splitIdx + 1)
    }
    if (prefix.isBlank() || keyToken.isBlank()) return null
    val modMask = parseModifierPrefixMask(prefix) ?: return null
    val (keyCode, charMeta) = resolveChordKeyToken(keyToken.trim()) ?: return null
    return keyCode to (charMeta or modMask)
}

private fun parseModifierPrefixMask(prefix: String): Int? {
    var mask = 0
    for (part in prefix.split('+')) {
        val bit = when (part.trim().lowercase()) {
            "ctrl", "control" -> KeyCodes.META_CTRL_ON
            "alt" -> KeyCodes.META_ALT_ON
            "shift" -> KeyCodes.META_SHIFT_ON
            "meta", "super" -> KeyCodes.META_META_ON
            else -> return null
        }
        mask = mask or bit
    }
    return mask.takeIf { it != 0 }
}

private fun resolveChordKeyToken(token: String): Pair<Int, Int>? {
    NAMED_CHORD_KEY_CODES[token.lowercase()]?.let { return it to 0 }
    if (token.length == 1) {
        val ch = token[0]
        val normalized = if (ch in 'A'..'Z') ch.lowercaseChar() else ch
        return KeyCodes.androidKeyCodeForChar(normalized)
    }
    return token.toIntOrNull()?.takeIf { it > 0 }?.let { it to 0 }
}

private val NAMED_CHORD_KEY_CODES: Map<String, Int> = mapOf(
    "esc" to KeyCodes.KEYCODE_ESCAPE,
    "escape" to KeyCodes.KEYCODE_ESCAPE,
    "tab" to KeyCodes.KEYCODE_TAB,
    "enter" to KeyCodes.KEYCODE_ENTER,
    "return" to KeyCodes.KEYCODE_ENTER,
    "space" to KeyCodes.KEYCODE_SPACE,
    "backspace" to KeyCodes.KEYCODE_DEL,
    "del" to KeyCodes.KEYCODE_DEL,
    "up" to KeyCodes.KEYCODE_DPAD_UP,
    "down" to KeyCodes.KEYCODE_DPAD_DOWN,
    "left" to KeyCodes.KEYCODE_DPAD_LEFT,
    "right" to KeyCodes.KEYCODE_DPAD_RIGHT,
    "home" to KeyCodes.KEYCODE_MOVE_HOME,
    "end" to KeyCodes.KEYCODE_MOVE_END,
    "pgup" to KeyCodes.KEYCODE_PAGE_UP,
    "page_up" to KeyCodes.KEYCODE_PAGE_UP,
    "pgdn" to KeyCodes.KEYCODE_PAGE_DOWN,
    "page_down" to KeyCodes.KEYCODE_PAGE_DOWN
)
