// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.InputEngine
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.DerivedKeyboardState
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.Language
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * Transient actor-owned ASCII latch for QWERTY Chinese mode (never T9), keeping keycaps and
 * logical language unchanged while routing keystrokes and Chinese punctuation to ASCII until a
 * delimiter, navigation/chord reset, or Backspace-to-start clears the latch.
 */
internal class AsciiLatchTracker {
    var active: Boolean = false
        private set

    var depth: Int? = null
        private set

    fun isEligible(derived: DerivedKeyboardState): Boolean = derived.panel == KeyboardPanel.PRIMARY &&
        derived.effectiveLanguage == Language.CHINESE &&
        derived.activeMode == InputMode.PINYIN_26

    fun transformDirectText(rawText: String): String {
        if (!active || rawText.isEmpty()) return rawText
        SINGLE_CHAR_PUNCT_MAP[rawText]?.let { return it }
        var changed = false
        val out = StringBuilder(rawText.length)
        for (ch in rawText) {
            val mapped = CHAR_PUNCT_MAP[ch]
            if (mapped != null) {
                out.append(mapped)
                changed = true
            } else {
                out.append(ch)
            }
        }
        return if (changed) out.toString() else rawText
    }

    fun start(initialDepth: Int) {
        active = true
        depth = initialDepth.coerceAtLeast(1)
    }

    fun onNonWhitespaceCommitted(text: String) {
        if (!active || text.isEmpty()) return
        depth = depth?.let { it + text.codePointCount(0, text.length) }
    }

    fun onBackspace(): Boolean {
        if (!active) return false
        val current = depth ?: return false
        if (current <= 1) {
            clear()
            return true
        }
        depth = current - 1
        return false
    }

    fun markUnknownDepth(): Boolean {
        if (!active || depth == null) return false
        depth = null
        return false
    }

    fun clear(): Boolean {
        val wasActive = active
        active = false
        depth = null
        return wasActive
    }

    fun onKeyCode(keyCode: Int, hasChord: Boolean): Boolean {
        if (!active) return false
        if (hasChord) return clear()
        return when (keyCode) {
            KeyCodes.KEYCODE_TAB,
            KeyCodes.KEYCODE_DPAD_LEFT,
            KeyCodes.KEYCODE_DPAD_RIGHT -> {
                markUnknownDepth()
                false
            }
            KeyCodes.KEYCODE_DEL -> onBackspace()
            KeyCodes.KEYCODE_SPACE,
            KeyCodes.KEYCODE_ENTER,
            KeyCodes.KEYCODE_NUMPAD_ENTER,
            KeyCodes.KEYCODE_ESCAPE,
            KeyCodes.KEYCODE_DPAD_UP,
            KeyCodes.KEYCODE_DPAD_DOWN,
            KeyCodes.KEYCODE_MOVE_HOME,
            KeyCodes.KEYCODE_MOVE_END,
            KeyCodes.KEYCODE_PAGE_UP,
            KeyCodes.KEYCODE_PAGE_DOWN -> clear()
            else -> false
        }
    }

    fun onStateTransition(before: DerivedKeyboardState, after: DerivedKeyboardState): Boolean {
        if (!active) return false
        if (!isEligible(after) ||
            before.effectiveLanguage != after.effectiveLanguage ||
            before.effectiveChineseScheme != after.effectiveChineseScheme ||
            before.panel != after.panel
        ) {
            return clear()
        }
        return false
    }

    private companion object {
        private val CHAR_PUNCT_MAP: Map<Char, Char> = mapOf(
            '。' to '.',
            '，' to ',',
            '？' to '?',
            '！' to '!',
            '：' to ':',
            '；' to ';',
            '（' to '(',
            '）' to ')'
        )

        private val SINGLE_CHAR_PUNCT_MAP: Map<String, String> = mapOf(
            "。" to ".",
            "，" to ",",
            "？" to "?",
            "！" to "!",
            "：" to ":",
            "；" to ";",
            "（" to "(",
            "）" to ")"
        )
    }
}

internal fun resolveDirectOrLatchedText(
    action: KeyAction,
    derived: DerivedKeyboardState,
    asciiLatch: AsciiLatchTracker,
    prefixEnglishActive: Boolean = false
): Pair<String, Boolean>? {
    resolveDirectOrChineseUppercaseText(action, derived)?.let { return it }
    val transientAscii = prefixEnglishActive || (asciiLatch.active && asciiLatch.isEligible(derived))
    if (!transientAscii) return null
    if (action !is KeyAction.Engine || action.mask != 0) return null
    val code = action.keysym
    return if (code in PRINTABLE_NON_SPACE_ASCII_MIN..PRINTABLE_NON_SPACE_ASCII_MAX) {
        code.toChar().toString() to false
    } else {
        null
    }
}

internal suspend fun updateAsciiLatchAfterDirectText(
    asciiLatch: AsciiLatchTracker,
    committedText: String,
    afterDerived: DerivedKeyboardState,
    sinkDispatcher: CoroutineDispatcher,
    shouldStartAsciiLatch: (String) -> Boolean
) {
    if (!asciiLatch.isEligible(afterDerived)) {
        asciiLatch.clear()
        return
    }
    if (asciiLatch.active) {
        if (committedText.any { it.isWhitespace() }) {
            asciiLatch.clear()
        } else {
            asciiLatch.onNonWhitespaceCommitted(committedText)
        }
        return
    }
    if (committedText == "/" || committedText == "@") {
        val start = withContext(sinkDispatcher) { shouldStartAsciiLatch(committedText) }
        if (start) {
            asciiLatch.start(committedText.codePointCount(0, committedText.length))
        }
    }
}

internal fun shouldClearAsciiLatchOnEngineAction(action: KeyAction): Boolean = when (action) {
    is KeyAction.Space,
    is KeyAction.Enter,
    is KeyAction.ClearPreedit -> true
    is KeyAction.Engine -> action.keysym == KeyCodes.KEYSYM_SPACE || (action.mask and CHORD_ENGINE_MASK) != 0
    else -> false
}

@Suppress("LongParameterList")
internal suspend fun dispatchActorBackspaceWithLatch(
    engine: InputEngine,
    sinkDispatcher: EngineSinkDispatcher,
    brakeTracker: BackspaceHoldBrakeTracker,
    asciiLatch: AsciiLatchTracker,
    isPrimaryPanel: Boolean,
    publishState: () -> Unit
) {
    val brakedBefore = brakeTracker.brakedHoldToken
    dispatchActorBackspaceWithBrake(engine, sinkDispatcher, brakeTracker, isPrimaryPanel, publishState)
    if (brakeTracker.brakedHoldToken == null && brakedBefore == null && asciiLatch.onBackspace()) {
        publishState()
    }
}

private const val PRINTABLE_NON_SPACE_ASCII_MIN: Int = 0x21
private const val PRINTABLE_NON_SPACE_ASCII_MAX: Int = 0x7E
private const val CHORD_ENGINE_MASK: Int = KeyCodes.MASK_CONTROL or KeyCodes.MASK_ALT or KeyCodes.MASK_SUPER
