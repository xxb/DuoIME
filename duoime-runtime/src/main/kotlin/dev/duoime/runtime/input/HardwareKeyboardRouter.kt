// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.input

import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.CandidateNavAction
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.Language

/**
 * Pure-JVM classifier determining whether an editor session accepts physical keyboard IME routing.
 *
 * Excludes non-editable `TYPE_NULL` windows without `imeOptions` or a DuoIME extension payload
 * (such as launchers, games, and media players), while allowing standard text/numeric fields,
 * DuoIME-extension terminals, and `TYPE_NULL` terminal emulators that declare non-zero `imeOptions`.
 */
public fun isEditableEditorTarget(
    hasInputConnection: Boolean,
    inputType: Int,
    imeOptions: Int,
    hasExtension: Boolean
): Boolean {
    if (!hasInputConnection) return false
    if ((inputType and TYPE_MASK_CLASS) != 0) return true
    return hasExtension || (inputType == TYPE_NULL && imeOptions != 0)
}

/**
 * Immutable IME & editor snapshot evaluated synchronously by [HardwareKeyboardSessionTracker].
 */
public data class HardwareKeyboardContext(
    public val isEditableTarget: Boolean,
    public val isAlphabeticKeyboard: Boolean,
    public val isSoftKeyboardEvent: Boolean = false,
    public val effectiveLanguage: Language = Language.CHINESE,
    public val canToggleLanguage: Boolean = true,
    public val isComposing: Boolean = false,
    public val isSelectionActive: Boolean = false,
    public val candidateCountOnPage: Int = 0,
    public val asciiLatchActive: Boolean = false,
    public val prefixEnglishActive: Boolean = false,
    public val hasActiveExtensionModifiers: Boolean = false
)

/**
 * Immutable key-down event fields extracted from Android `KeyEvent` for pure-JVM routing.
 */
public data class HardwareKeyDownInput(
    public val deviceId: Int,
    public val keyCode: Int,
    public val metaState: Int = 0,
    public val repeatCount: Int = 0,
    public val unicodeChar: Int = 0,
    public val downTimeMs: Long = 0L,
    public val eventTimeMs: Long = 0L
)

/**
 * Synchronous decision returned by [HardwareKeyboardSessionTracker.onKeyDown].
 */
public sealed interface HardwareKeyDownDecision {
    public data object PassThrough : HardwareKeyDownDecision

    public data object ConsumedNoOp : HardwareKeyDownDecision

    public data object ToggleLanguage : HardwareKeyDownDecision

    public data class DispatchAction(public val action: KeyAction) : HardwareKeyDownDecision

    public data class DispatchNav(public val action: CandidateNavAction) : HardwareKeyDownDecision

    public data class SelectCandidate(public val indexOnPage: Int) : HardwareKeyDownDecision
}

/**
 * Synchronous decision returned by [HardwareKeyboardSessionTracker.onKeyUp].
 */
public data class HardwareKeyUpDecision(
    public val consumed: Boolean,
    public val toggleLanguage: Boolean = false
)

private data class PendingShiftTap(
    val deviceId: Int,
    val keyCode: Int,
    val downTimeMs: Long
)

private enum class ConsumedKeyKind {
    STANDARD,
    EDITOR_NAV_CODE
}

/**
 * Pure-JVM stateful physical QWERTY keyboard router enforcing symmetrical `onKeyDown` / `onKeyUp`
 * consumption per `(deviceId, keyCode)`, bare-`Shift` tap and `Ctrl+Space` Chinese/English
 * toggling, composing-only candidate navigation/selection, preedit Backspace hold braking, and
 * Chinese punctuation routing.
 */
public class HardwareKeyboardSessionTracker {
    private val consumedKeys = HashMap<Long, ConsumedKeyKind>()
    private var pendingShift: PendingShiftTap? = null
    private var pendingComposingChars: Int = 0
    private var pendingLanguageFlipFrom: Language? = null

    public fun onKeyDown(input: HardwareKeyDownInput, context: HardwareKeyboardContext): HardwareKeyDownDecision {
        val effectiveContext = resolveEffectiveContext(context)
        val packed = packKey(input.deviceId, input.keyCode)
        if (effectiveContext.isSoftKeyboardEvent ||
            !effectiveContext.isAlphabeticKeyboard ||
            !effectiveContext.isEditableTarget
        ) {
            pendingShift = null
            return if (input.repeatCount > 0 && consumedKeys.containsKey(packed)) {
                HardwareKeyDownDecision.ConsumedNoOp
            } else {
                HardwareKeyDownDecision.PassThrough
            }
        }
        if (input.repeatCount > 0) {
            return handleRepeatKeyDown(packed, input, effectiveContext)
        }
        consumedKeys.remove(packed)
        if (isShiftKeyCode(input.keyCode)) {
            handleShiftKeyDown(input)
            return HardwareKeyDownDecision.PassThrough
        }
        pendingShift = null
        val decision = routeFreshKeyDown(packed, input, effectiveContext)
        updatePendingOptimisticState(decision, effectiveContext, input.unicodeChar)
        return decision
    }

    public fun onKeyUp(
        deviceId: Int,
        keyCode: Int,
        eventTimeMs: Long,
        canToggleLanguage: Boolean,
        currentLanguage: Language? = null
    ): HardwareKeyUpDecision {
        val consumed = consumedKeys.remove(packKey(deviceId, keyCode)) != null
        val shift = pendingShift
        if (shift != null && shift.deviceId == deviceId && shift.keyCode == keyCode) {
            pendingShift = null
            val elapsed = eventTimeMs - shift.downTimeMs
            val shouldToggle = canToggleLanguage && elapsed in 0L..BARE_SHIFT_MAX_HOLD_MS
            if (shouldToggle) {
                pendingComposingChars = 0
                if (currentLanguage != null) {
                    val effectiveLang = resolveOptimisticLanguage(currentLanguage)
                    pendingLanguageFlipFrom = effectiveLang
                }
            }
            return HardwareKeyUpDecision(consumed = false, toggleLanguage = shouldToggle)
        }
        return HardwareKeyUpDecision(consumed = consumed, toggleLanguage = false)
    }

    public fun cancelPendingShift() {
        pendingShift = null
    }

    public fun clear() {
        consumedKeys.clear()
        pendingShift = null
        pendingComposingChars = 0
        pendingLanguageFlipFrom = null
    }

    private fun resolveEffectiveContext(context: HardwareKeyboardContext): HardwareKeyboardContext {
        if (context.isComposing || context.asciiLatchActive || context.prefixEnglishActive) {
            pendingComposingChars = 0
        }
        val effectiveLang = resolveOptimisticLanguage(context.effectiveLanguage)
        val optimisticComposing = !context.isComposing && pendingComposingChars > 0 && effectiveLang == Language.CHINESE
        val effectiveComposing = context.isComposing || optimisticComposing
        return if (effectiveLang == context.effectiveLanguage && effectiveComposing == context.isComposing) {
            context
        } else {
            context.copy(
                effectiveLanguage = effectiveLang,
                isComposing = effectiveComposing,
                isSelectionActive = context.isSelectionActive || effectiveComposing,
                candidateCountOnPage = if (optimisticComposing) {
                    maxOf(context.candidateCountOnPage, MAX_PAGE_DIGIT_CANDIDATES)
                } else {
                    context.candidateCountOnPage
                }
            )
        }
    }

    private fun resolveOptimisticLanguage(snapshotLanguage: Language): Language {
        val flipFrom = pendingLanguageFlipFrom ?: return snapshotLanguage
        if (snapshotLanguage != flipFrom) {
            pendingLanguageFlipFrom = null
            return snapshotLanguage
        }
        return if (snapshotLanguage == Language.CHINESE) Language.ENGLISH else Language.CHINESE
    }

    private fun updatePendingOptimisticState(
        decision: HardwareKeyDownDecision,
        effectiveContext: HardwareKeyboardContext,
        unicodeChar: Int
    ) {
        when (decision) {
            HardwareKeyDownDecision.ToggleLanguage -> {
                pendingLanguageFlipFrom = effectiveContext.effectiveLanguage
                pendingComposingChars = 0
            }
            is HardwareKeyDownDecision.DispatchAction -> updatePendingForAction(
                action = decision.action,
                context = effectiveContext,
                unicodeChar = unicodeChar
            )
            is HardwareKeyDownDecision.DispatchNav -> {
                if (decision.action == CandidateNavAction.Cancel ||
                    decision.action == CandidateNavAction.CommitHighlighted
                ) {
                    pendingComposingChars = 0
                }
            }
            is HardwareKeyDownDecision.SelectCandidate -> pendingComposingChars = 0
            else -> Unit
        }
    }

    private fun updatePendingForAction(action: KeyAction, context: HardwareKeyboardContext, unicodeChar: Int) {
        when (action) {
            is KeyAction.Engine -> updatePendingForEngineChar(context, unicodeChar)
            is KeyAction.Backspace -> {
                if (!context.asciiLatchActive && pendingComposingChars > 0) {
                    pendingComposingChars--
                }
            }
            is KeyAction.Space,
            is KeyAction.Enter,
            is KeyAction.ClearPreedit,
            is KeyAction.Code -> pendingComposingChars = 0
            else -> Unit
        }
    }

    private fun updatePendingForEngineChar(context: HardwareKeyboardContext, unicodeChar: Int) {
        if (context.asciiLatchActive || context.prefixEnglishActive || context.effectiveLanguage != Language.CHINESE) {
            return
        }
        val ch = printableAsciiOrNull(unicodeChar)
        if (ch != null && (ch in 'a'..'z' || (ch == '\'' && pendingComposingChars > 0))) {
            pendingComposingChars++
        } else {
            pendingComposingChars = 0
        }
    }

    private fun handleShiftKeyDown(input: HardwareKeyDownInput) {
        val hasChord = (input.metaState and CHORD_META_MASK) != 0
        val alreadyArmed = pendingShift != null
        pendingShift = if (!hasChord && !alreadyArmed) {
            val downTime = if (input.downTimeMs > 0L) input.downTimeMs else input.eventTimeMs
            PendingShiftTap(input.deviceId, input.keyCode, downTime)
        } else {
            null
        }
    }

    private fun handleRepeatKeyDown(
        packed: Long,
        input: HardwareKeyDownInput,
        context: HardwareKeyboardContext
    ): HardwareKeyDownDecision {
        val shift = pendingShift
        if (shift != null && shift.deviceId == input.deviceId && shift.keyCode == input.keyCode) {
            if (input.eventTimeMs - shift.downTimeMs > BARE_SHIFT_MAX_HOLD_MS) {
                pendingShift = null
            }
        }
        val consumedKind = consumedKeys[packed] ?: return HardwareKeyDownDecision.PassThrough
        val decision = resolveRepeatableAction(input, context, consumedKind)
            ?: return HardwareKeyDownDecision.ConsumedNoOp
        updatePendingOptimisticState(decision, context, input.unicodeChar)
        return decision
    }

    private fun resolveRepeatableAction(
        input: HardwareKeyDownInput,
        context: HardwareKeyboardContext,
        consumedKind: ConsumedKeyKind
    ): HardwareKeyDownDecision? {
        if (consumedKind == ConsumedKeyKind.EDITOR_NAV_CODE) {
            return HardwareKeyDownDecision.DispatchAction(KeyAction.Code(input.keyCode, input.metaState))
        }
        if (input.keyCode == KeyCodes.KEYCODE_DEL) {
            return if (context.isComposing || context.asciiLatchActive) {
                HardwareKeyDownDecision.DispatchAction(KeyAction.Backspace)
            } else {
                null
            }
        }
        val hasChord = (input.metaState and CHORD_META_MASK) != 0
        if (!hasChord && (context.isComposing || context.isSelectionActive)) {
            resolveComposingNav(input.keyCode, input.metaState, input.unicodeChar)?.let { nav ->
                return HardwareKeyDownDecision.DispatchNav(nav)
            }
        }
        val ch = printableAsciiOrNull(input.unicodeChar)
        return if (isRepeatableChineseEngineChar(ch, hasChord, context)) {
            HardwareKeyDownDecision.DispatchAction(KeyAction.Engine(KeyCodes.keysymForChar(checkNotNull(ch))))
        } else {
            null
        }
    }

    private fun routeFreshKeyDown(
        packed: Long,
        input: HardwareKeyDownInput,
        context: HardwareKeyboardContext
    ): HardwareKeyDownDecision {
        if (isCtrlSpaceToggle(input.keyCode, input.metaState)) {
            return if (context.canToggleLanguage) {
                consume(packed, HardwareKeyDownDecision.ToggleLanguage)
            } else {
                HardwareKeyDownDecision.PassThrough
            }
        }
        if (input.keyCode in STANDALONE_MODIFIER_KEY_CODES) {
            return HardwareKeyDownDecision.PassThrough
        }
        val hasChord = (input.metaState and CHORD_META_MASK) != 0
        if (hasChord) {
            val needsActorCleanup = context.isComposing ||
                context.hasActiveExtensionModifiers ||
                context.asciiLatchActive ||
                context.prefixEnglishActive
            return if (needsActorCleanup) {
                consume(packed, HardwareKeyDownDecision.DispatchAction(KeyAction.Code(input.keyCode, input.metaState)))
            } else {
                HardwareKeyDownDecision.PassThrough
            }
        }
        if (context.hasActiveExtensionModifiers) {
            return consume(
                packed,
                HardwareKeyDownDecision.DispatchAction(KeyAction.Code(input.keyCode, input.metaState))
            )
        }
        if (context.effectiveLanguage == Language.ENGLISH || !context.canToggleLanguage) {
            return routeEnglishModeKey(packed, input, context)
        }
        return if (context.isComposing || context.isSelectionActive) {
            routeChineseComposingKey(packed, input, context)
        } else {
            routeChineseIdleKey(packed, input, context)
        }
    }

    private fun routeEnglishModeKey(
        packed: Long,
        input: HardwareKeyDownInput,
        context: HardwareKeyboardContext
    ): HardwareKeyDownDecision {
        if (!context.isSelectionActive) return HardwareKeyDownDecision.PassThrough
        val decision = resolveSelectionOnlyKey(input, context.candidateCountOnPage)
            ?: return HardwareKeyDownDecision.PassThrough
        return consume(packed, decision)
    }

    private fun routeChineseComposingKey(
        packed: Long,
        input: HardwareKeyDownInput,
        context: HardwareKeyboardContext
    ): HardwareKeyDownDecision {
        resolveComposingControlDecision(input, context.candidateCountOnPage)?.let {
            return consume(packed, it)
        }
        val ch = printableAsciiOrNull(input.unicodeChar) ?: return HardwareKeyDownDecision.PassThrough
        return consume(packed, HardwareKeyDownDecision.DispatchAction(KeyAction.Engine(KeyCodes.keysymForChar(ch))))
    }

    private fun routeChineseIdleKey(
        packed: Long,
        input: HardwareKeyDownInput,
        context: HardwareKeyboardContext
    ): HardwareKeyDownDecision {
        if (context.asciiLatchActive || context.prefixEnglishActive) {
            val latched = resolveAsciiLatchKey(input) ?: return HardwareKeyDownDecision.PassThrough
            return consume(packed, latched)
        }
        val ch = printableAsciiOrNull(input.unicodeChar) ?: return HardwareKeyDownDecision.PassThrough
        return when {
            ch in 'a'..'z' ->
                consume(packed, HardwareKeyDownDecision.DispatchAction(KeyAction.Engine(KeyCodes.keysymForChar(ch))))
            ch == '/' || ch == '@' ->
                consume(packed, HardwareKeyDownDecision.DispatchAction(KeyAction.Text(ch.toString())))
            ch in CHINESE_PUNCTUATION_CHARS ->
                consume(packed, HardwareKeyDownDecision.DispatchAction(KeyAction.Engine(KeyCodes.keysymForChar(ch))))
            else -> HardwareKeyDownDecision.PassThrough
        }
    }

    private fun consume(packed: Long, decision: HardwareKeyDownDecision): HardwareKeyDownDecision {
        val kind = if (
            decision is HardwareKeyDownDecision.DispatchAction &&
            decision.action is KeyAction.Code &&
            decision.action.keyCode in ASCII_LATCH_NAV_KEY_CODES
        ) {
            ConsumedKeyKind.EDITOR_NAV_CODE
        } else {
            ConsumedKeyKind.STANDARD
        }
        consumedKeys[packed] = kind
        return decision
    }

    public companion object {
        public const val BARE_SHIFT_MAX_HOLD_MS: Long = 350L
    }
}

private fun resolveSelectionOnlyKey(input: HardwareKeyDownInput, candidateCountOnPage: Int): HardwareKeyDownDecision? =
    when (input.keyCode) {
        KeyCodes.KEYCODE_ESCAPE -> HardwareKeyDownDecision.DispatchNav(CandidateNavAction.Cancel)
        KeyCodes.KEYCODE_ENTER, KeyCodes.KEYCODE_NUMPAD_ENTER ->
            HardwareKeyDownDecision.DispatchNav(CandidateNavAction.CommitHighlighted)
        else -> resolveComposingNav(input.keyCode, input.metaState, input.unicodeChar)
            ?.let(HardwareKeyDownDecision::DispatchNav)
            ?: resolveCandidateDigitSelection(input.metaState, input.unicodeChar, candidateCountOnPage)
    }

private fun resolveComposingControlDecision(
    input: HardwareKeyDownInput,
    candidateCountOnPage: Int
): HardwareKeyDownDecision? = when (input.keyCode) {
    KeyCodes.KEYCODE_ESCAPE -> HardwareKeyDownDecision.DispatchNav(CandidateNavAction.Cancel)
    KeyCodes.KEYCODE_DEL -> HardwareKeyDownDecision.DispatchAction(KeyAction.Backspace)
    KeyCodes.KEYCODE_SPACE -> HardwareKeyDownDecision.DispatchAction(KeyAction.Space)
    KeyCodes.KEYCODE_ENTER, KeyCodes.KEYCODE_NUMPAD_ENTER -> HardwareKeyDownDecision.DispatchAction(KeyAction.Enter)
    else -> resolveComposingNav(input.keyCode, input.metaState, input.unicodeChar)
        ?.let(HardwareKeyDownDecision::DispatchNav)
        ?: resolveCandidateDigitSelection(input.metaState, input.unicodeChar, candidateCountOnPage)
}

private val COMPOSING_NAV_KEY_MAP: Map<Int, CandidateNavAction> = mapOf(
    KeyCodes.KEYCODE_DPAD_LEFT to CandidateNavAction.MoveLeft,
    KeyCodes.KEYCODE_DPAD_RIGHT to CandidateNavAction.MoveRight,
    KeyCodes.KEYCODE_DPAD_UP to CandidateNavAction.MoveUp,
    KeyCodes.KEYCODE_DPAD_DOWN to CandidateNavAction.MoveDown,
    KeyCodes.KEYCODE_PAGE_UP to CandidateNavAction.PagePrev,
    KeyCodes.KEYCODE_PAGE_DOWN to CandidateNavAction.PageNext
)

private fun resolveComposingNav(keyCode: Int, metaState: Int, unicodeChar: Int): CandidateNavAction? {
    COMPOSING_NAV_KEY_MAP[keyCode]?.let { return it }
    val isShifted = (metaState and KeyCodes.META_SHIFT_ON) != 0
    return when {
        keyCode == KeyCodes.KEYCODE_TAB -> if (isShifted) CandidateNavAction.MoveLeft else CandidateNavAction.MoveRight
        keyCode == KeyCodes.KEYCODE_MINUS && !isShifted && unicodeChar == '-'.code -> CandidateNavAction.PagePrev
        keyCode == KeyCodes.KEYCODE_EQUALS && !isShifted && unicodeChar == '='.code -> CandidateNavAction.PageNext
        else -> null
    }
}

private fun resolveCandidateDigitSelection(
    metaState: Int,
    unicodeChar: Int,
    candidateCountOnPage: Int
): HardwareKeyDownDecision? {
    if ((metaState and KeyCodes.META_SHIFT_ON) != 0) return null
    val ch = printableAsciiOrNull(unicodeChar) ?: return null
    return when (ch) {
        in '1'..'9' -> {
            val index = ch - '1'
            if (index < candidateCountOnPage) {
                HardwareKeyDownDecision.SelectCandidate(index)
            } else {
                HardwareKeyDownDecision.ConsumedNoOp
            }
        }
        '0' -> HardwareKeyDownDecision.ConsumedNoOp
        else -> null
    }
}

private fun resolveAsciiLatchKey(input: HardwareKeyDownInput): HardwareKeyDownDecision? = when (input.keyCode) {
    KeyCodes.KEYCODE_ESCAPE -> HardwareKeyDownDecision.DispatchAction(KeyAction.ClearPreedit)
    KeyCodes.KEYCODE_DEL -> HardwareKeyDownDecision.DispatchAction(KeyAction.Backspace)
    KeyCodes.KEYCODE_SPACE -> HardwareKeyDownDecision.DispatchAction(KeyAction.Space)
    KeyCodes.KEYCODE_ENTER, KeyCodes.KEYCODE_NUMPAD_ENTER -> HardwareKeyDownDecision.DispatchAction(KeyAction.Enter)
    in ASCII_LATCH_NAV_KEY_CODES ->
        HardwareKeyDownDecision.DispatchAction(KeyAction.Code(input.keyCode, input.metaState))
    else -> printableAsciiOrNull(input.unicodeChar)?.let { ch ->
        HardwareKeyDownDecision.DispatchAction(KeyAction.Engine(KeyCodes.keysymForChar(ch)))
    }
}

private fun isRepeatableChineseEngineChar(ch: Char?, hasChord: Boolean, context: HardwareKeyboardContext): Boolean {
    if (hasChord || ch == null || context.effectiveLanguage != Language.CHINESE) return false
    val transientAscii = !context.isComposing && (context.asciiLatchActive || context.prefixEnglishActive)
    return ch in 'a'..'z' || transientAscii
}

private fun isCtrlSpaceToggle(keyCode: Int, metaState: Int): Boolean = keyCode == KeyCodes.KEYCODE_SPACE &&
    (metaState and KeyCodes.META_CTRL_ON) != 0 &&
    (metaState and (KeyCodes.META_SHIFT_ON or KeyCodes.META_ALT_ON or KeyCodes.META_META_ON)) == 0

private fun isShiftKeyCode(keyCode: Int): Boolean = keyCode == KEYCODE_SHIFT_LEFT || keyCode == KEYCODE_SHIFT_RIGHT

private fun printableAsciiOrNull(unicodeChar: Int): Char? =
    if (unicodeChar in PRINTABLE_ASCII_MIN..PRINTABLE_ASCII_MAX) unicodeChar.toChar() else null

private fun packKey(deviceId: Int, keyCode: Int): Long =
    (deviceId.toLong() shl 32) or (keyCode.toLong() and 0xffffffffL)

private const val TYPE_NULL: Int = 0x00000000
private const val TYPE_MASK_CLASS: Int = 0x0000000f
private const val MAX_PAGE_DIGIT_CANDIDATES: Int = 9
private const val PRINTABLE_ASCII_MIN: Int = 0x21
private const val PRINTABLE_ASCII_MAX: Int = 0x7E
private const val CHORD_META_MASK: Int =
    KeyCodes.META_CTRL_ON or KeyCodes.META_ALT_ON or KeyCodes.META_META_ON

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

private val ASCII_LATCH_NAV_KEY_CODES: Set<Int> = setOf(
    KeyCodes.KEYCODE_TAB,
    KeyCodes.KEYCODE_DPAD_UP,
    KeyCodes.KEYCODE_DPAD_DOWN,
    KeyCodes.KEYCODE_DPAD_LEFT,
    KeyCodes.KEYCODE_DPAD_RIGHT,
    KeyCodes.KEYCODE_MOVE_HOME,
    KeyCodes.KEYCODE_MOVE_END,
    KeyCodes.KEYCODE_PAGE_UP,
    KeyCodes.KEYCODE_PAGE_DOWN
)

private val CHINESE_PUNCTUATION_CHARS: Set<Char> = setOf(
    ',', '.', '?', '!', ';', ':', '(', ')', '[', ']', '<', '>', '\\', '"', '\'', '^', '_', '~'
)
