// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.ime

import android.content.ContentResolver
import android.content.res.Configuration
import android.database.ContentObserver
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.provider.Settings
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.Language
import dev.duoime.embed.KeyboardController
import dev.duoime.embed.KeyboardUiState
import dev.duoime.runtime.input.HardwareKeyDownDecision
import dev.duoime.runtime.input.HardwareKeyDownInput
import dev.duoime.runtime.input.HardwareKeyboardContext
import dev.duoime.runtime.input.HardwareKeyboardSessionTracker
import dev.duoime.runtime.input.isEditableEditorTarget

private const val SETTING_SHOW_IME_WITH_HARD_KEYBOARD: String = "show_ime_with_hard_keyboard"

internal fun isPhysicalQwertyKeyboardActive(config: Configuration): Boolean =
    config.keyboard == Configuration.KEYBOARD_QWERTY &&
        config.hardKeyboardHidden != Configuration.HARDKEYBOARDHIDDEN_YES

internal fun readShowImeWithHardKeyboard(contentResolver: ContentResolver): Boolean = runCatching {
    Settings.Secure.getInt(contentResolver, SETTING_SHOW_IME_WITH_HARD_KEYBOARD, 0) == 1
}.getOrDefault(false)

internal fun InputMethodService.requestHardwareInputViewShown() {
    if (!isInputViewShown && onEvaluateInputViewShown()) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            requestShowSelf(0)
        } else {
            showWindow(true)
        }
    }
}

internal fun observeShowImeWithHardKeyboard(
    contentResolver: ContentResolver,
    handler: Handler,
    onChanged: () -> Unit
): AutoCloseable {
    val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            onChanged()
        }
    }
    val uri = Settings.Secure.getUriFor(SETTING_SHOW_IME_WITH_HARD_KEYBOARD)
    runCatching { contentResolver.registerContentObserver(uri, false, observer) }
    return AutoCloseable { runCatching { contentResolver.unregisterContentObserver(observer) } }
}

internal fun isAlphabeticHardwareKeyEvent(event: KeyEvent): Boolean {
    if ((event.flags and KeyEvent.FLAG_SOFT_KEYBOARD) != 0) return false
    if (event.deviceId < 0) return false
    if ((event.source and InputDevice.SOURCE_KEYBOARD) != InputDevice.SOURCE_KEYBOARD) return false
    val deviceType = event.device?.keyboardType
    if (deviceType != null) {
        return deviceType == InputDevice.KEYBOARD_TYPE_ALPHABETIC
    }
    return event.keyCharacterMap.keyboardType == KeyCharacterMap.FULL
}

internal fun isServiceEditableHardwareTarget(
    hasInputConnection: Boolean,
    info: EditorInfo?,
    lastInfo: EditorInfo?,
    context: EditorContext?
): Boolean {
    if (info == null) return false
    val hasExtension = if (info === lastInfo && context != null) {
        context.extension != null
    } else {
        EditorInfoMapper.fromEditorInfo(info, userIncognito = false).extension != null
    }
    return isEditableEditorTarget(
        hasInputConnection = hasInputConnection,
        inputType = info.inputType,
        imeOptions = info.imeOptions,
        hasExtension = hasExtension
    )
}

internal fun shouldExpandCompactHardwareBody(state: KeyboardUiState): Boolean {
    val derived = state.derived
    if (derived.drawerOpen) return true
    if (derived.panel == KeyboardPanel.SYMBOL ||
        derived.panel == KeyboardPanel.CLIPBOARD ||
        derived.panel == KeyboardPanel.SKETCH
    ) {
        return true
    }
    val isPassive = !state.snapshot.isComposing && state.snapshot.highlightedIndex < 0
    return derived.panel == KeyboardPanel.PRIMARY &&
        derived.candidatesExpanded &&
        !isPassive &&
        (state.snapshot.isComposing || state.snapshot.candidates.isNotEmpty())
}

private fun hardwareBackspaceHoldToken(deviceId: Int): Long =
    (deviceId.toLong() shl 32) or KeyEvent.KEYCODE_DEL.toLong()

@Suppress("LongParameterList")
internal fun dispatchHardwareKeyDown(
    tracker: HardwareKeyboardSessionTracker,
    controller: KeyboardController,
    keyCode: Int,
    event: KeyEvent,
    uiState: KeyboardUiState,
    isEditableTarget: Boolean,
    ensureSinkAttached: () -> Unit,
    ensureInputViewShown: () -> Unit
): Boolean {
    val isAlphabetic = isAlphabeticHardwareKeyEvent(event)
    val context = HardwareKeyboardContext(
        isEditableTarget = isEditableTarget,
        isAlphabeticKeyboard = isAlphabetic,
        isSoftKeyboardEvent = (event.flags and KeyEvent.FLAG_SOFT_KEYBOARD) != 0,
        effectiveLanguage = uiState.derived.effectiveLanguage,
        canToggleLanguage = uiState.derived.canToggleLanguage,
        isComposing = uiState.snapshot.isComposing,
        isSelectionActive = uiState.isSelectionActive,
        candidateCountOnPage = uiState.snapshot.candidates.size,
        asciiLatchActive = uiState.asciiLatchActive,
        hasActiveExtensionModifiers = uiState.extensionModifiers.toHostModifiers().anyActive
    )
    val input = HardwareKeyDownInput(
        deviceId = event.deviceId,
        keyCode = keyCode,
        metaState = event.metaState,
        repeatCount = event.repeatCount,
        unicodeChar = event.getUnicodeChar(event.metaState),
        downTimeMs = event.downTime,
        eventTimeMs = event.eventTime
    )
    return when (val decision = tracker.onKeyDown(input, context)) {
        HardwareKeyDownDecision.PassThrough -> false
        HardwareKeyDownDecision.ConsumedNoOp -> true
        HardwareKeyDownDecision.ToggleLanguage -> {
            ensureSinkAttached()
            controller.toggleLanguage()
            ensureInputViewShown()
            true
        }
        is HardwareKeyDownDecision.DispatchAction -> {
            ensureSinkAttached()
            if (decision.action == KeyAction.Backspace) {
                val holdToken = hardwareBackspaceHoldToken(event.deviceId)
                if (event.repeatCount == 0) {
                    controller.endKeyHold(holdToken)
                } else if (event.repeatCount == 1) {
                    controller.beginKeyHold(holdToken)
                }
            }
            controller.dispatchKeyAction(decision.action)
            ensureInputViewShown()
            true
        }
        is HardwareKeyDownDecision.DispatchNav -> {
            ensureSinkAttached()
            controller.dispatchNav(decision.action)
            ensureInputViewShown()
            true
        }
        is HardwareKeyDownDecision.SelectCandidate -> {
            ensureSinkAttached()
            controller.selectCandidate(decision.indexOnPage)
            ensureInputViewShown()
            true
        }
    }
}

internal fun shouldStartStandaloneAsciiLatch(committedText: String, ic: InputConnection?): Boolean {
    if (committedText != "/" && committedText != "@") return false
    val before = runCatching { ic?.getTextBeforeCursor(2, 0)?.toString() }.getOrNull() ?: return true
    if (before.isEmpty() || before == committedText) return true
    return before.length >= 2 && before.endsWith(committedText) && before[before.length - 2].isWhitespace()
}

@Suppress("LongParameterList")
internal fun dispatchHardwareKeyUp(
    tracker: HardwareKeyboardSessionTracker,
    controller: KeyboardController,
    keyCode: Int,
    event: KeyEvent,
    canToggleLanguage: Boolean,
    currentLanguage: Language,
    ensureSinkAttached: () -> Unit,
    ensureInputViewShown: () -> Unit
): Boolean {
    val decision = tracker.onKeyUp(
        deviceId = event.deviceId,
        keyCode = keyCode,
        eventTimeMs = event.eventTime,
        canToggleLanguage = canToggleLanguage,
        currentLanguage = currentLanguage
    )
    if (decision.consumed && keyCode == KeyEvent.KEYCODE_DEL) {
        controller.endKeyHold(hardwareBackspaceHoldToken(event.deviceId))
    }
    if (decision.toggleLanguage) {
        ensureSinkAttached()
        controller.toggleLanguage()
        ensureInputViewShown()
    }
    return decision.consumed
}
