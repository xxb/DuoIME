// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import android.content.Context
import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.unit.Constraints
import dev.duoime.core.layout.KeySpec
import dev.duoime.core.layout.LayoutSpec
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.EnterBehavior
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.FeedbackKeyBounds
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.ui.R
import dev.duoime.ui.i18n.KeyGridLabels
import kotlin.math.roundToInt

private const val TOKEN_1: String = "\u0001"
private const val TOKEN_2: String = "\u0002"

internal fun resolveKeyGridAccessibilityActive(
    isAccessibilityEnabled: Boolean,
    isTouchExplorationEnabled: Boolean,
    override: Boolean? = null
): Boolean = override ?: (isAccessibilityEnabled || isTouchExplorationEnabled)

@Composable
internal fun rememberKeyGridAccessibilityEnabled(override: Boolean? = null): Boolean {
    if (override != null) return override
    val context = LocalContext.current
    val accessibilityManager = remember(context) {
        context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
    }
    var active by remember(accessibilityManager) {
        mutableStateOf(
            resolveKeyGridAccessibilityActive(
                isAccessibilityEnabled = accessibilityManager?.isEnabled == true,
                isTouchExplorationEnabled = accessibilityManager?.isTouchExplorationEnabled == true
            )
        )
    }
    DisposableEffect(accessibilityManager) {
        if (accessibilityManager == null) {
            onDispose {}
        } else {
            val refresh = {
                active = resolveKeyGridAccessibilityActive(
                    isAccessibilityEnabled = accessibilityManager.isEnabled,
                    isTouchExplorationEnabled = accessibilityManager.isTouchExplorationEnabled
                )
            }
            val stateListener = AccessibilityManager.AccessibilityStateChangeListener { refresh() }
            val touchListener = AccessibilityManager.TouchExplorationStateChangeListener { refresh() }
            accessibilityManager.addAccessibilityStateChangeListener(stateListener)
            accessibilityManager.addTouchExplorationStateChangeListener(touchListener)
            refresh()
            onDispose {
                accessibilityManager.removeAccessibilityStateChangeListener(stateListener)
                accessibilityManager.removeTouchExplorationStateChangeListener(touchListener)
            }
        }
    }
    return active
}

internal fun extractAccessibleKeys(layout: LayoutSpec): List<KeySpec> =
    layout.rows.flatMap { it.keys }.filterNot { it.isSlot }

internal fun computeAccessibleKeySlotKeys(keys: List<KeySpec>): List<String> {
    val seen = HashMap<String, Int>(keys.size)
    return keys.map { key ->
        val count = seen[key.id] ?: 0
        seen[key.id] = count + 1
        if (count == 0) key.id else "${key.id}#$count"
    }
}

@Immutable
internal data class AccessibleKeyRect(
    val leftPx: Int,
    val topPx: Int,
    val widthPx: Int,
    val heightPx: Int
)

private fun Float.safeRoundToInt(minVal: Int, maxVal: Int): Int {
    val finite = if (isFinite()) this else minVal.toFloat()
    return finite.roundToInt().coerceIn(minVal, maxVal)
}

internal fun computeAccessibleKeyRects(
    hitMap: KeyGridHitMap,
    containerWidthPx: Int,
    containerHeightPx: Int
): List<AccessibleKeyRect> {
    if (hitMap.size == 0 || containerWidthPx <= 0 || containerHeightPx <= 0) {
        return emptyList()
    }
    return List(hitMap.size) { index ->
        val left = hitMap.left(index).safeRoundToInt(0, containerWidthPx)
        val top = hitMap.top(index).safeRoundToInt(0, containerHeightPx)
        val right = hitMap.right(index).safeRoundToInt(left, containerWidthPx)
        val bottom = hitMap.bottom(index).safeRoundToInt(top, containerHeightPx)
        AccessibleKeyRect(
            leftPx = left,
            topPx = top,
            widthPx = (right - left).coerceAtLeast(0),
            heightPx = (bottom - top).coerceAtLeast(0)
        )
    }
}

@Immutable
internal data class KeyGridAccessibilityStrings(
    val shift: String = "Shift",
    val shiftOn: String = "Uppercase",
    val shiftOff: String = "Lowercase",
    val capitalLetterTemplate: String = "Capital $TOKEN_1",
    val backspace: String = "Backspace",
    val space: String = "Space",
    val spaceWithModeTemplate: String = "Space, $TOKEN_1",
    val symbols: String = "Symbols",
    val numbers: String = "Numbers",
    val t9DigitLettersTemplate: String = "$TOKEN_1, $TOKEN_2",
    val toggleLanguage: String = "Switch language",
    val langChinese: String = "Chinese",
    val langChineseTraditional: String = "Chinese, Traditional",
    val langEnglish: String = "English",
    val cursorPad: String = "Cursor pad (slide to move, hold for arrow keys)",
    val cursorPadExpanded: String = "Arrow keys open",
    val cursorPadOpen: String = "Open arrow keys",
    val cursorPadClose: String = "Close arrow keys",
    val inputSecondaryTemplate: String = "Input $TOKEN_1",
    val drawer: String = "Quick settings",
    val swapScreen: String = "Swap keyboard screen",
    val dismiss: String = "Hide keyboard",
    val actionSend: String = "Send",
    val actionSearch: String = "Search",
    val actionGo: String = "Go",
    val actionDone: String = "Done",
    val actionNext: String = "Next",
    val actionPrevious: String = "Previous",
    val actionConfirm: String = "Confirm",
    val actionEnter: String = "Enter"
) {
    fun formatCapitalLetter(letter: String): String = capitalLetterTemplate.replace(TOKEN_1, letter)

    fun formatSpaceWithMode(modeLabel: String): String = spaceWithModeTemplate.replace(TOKEN_1, modeLabel)

    fun formatT9DigitLetters(digit: String, spacedLetters: String): String =
        t9DigitLettersTemplate.replace(TOKEN_1, digit).replace(TOKEN_2, spacedLetters)

    fun formatInputSecondary(symbol: String): String = inputSecondaryTemplate.replace(TOKEN_1, symbol)

    fun enterLabelFor(enterBehavior: EnterBehavior): String = when (enterBehavior) {
        EnterBehavior.Newline -> actionEnter
        is EnterBehavior.EditorAction -> when (enterBehavior.actionId) {
            EditorContext.IME_ACTION_SEND -> actionSend
            EditorContext.IME_ACTION_SEARCH -> actionSearch
            EditorContext.IME_ACTION_GO -> actionGo
            EditorContext.IME_ACTION_DONE -> actionDone
            EditorContext.IME_ACTION_NEXT -> actionNext
            EditorContext.IME_ACTION_PREVIOUS -> actionPrevious
            else -> actionConfirm
        }
    }

    companion object {
        val DEFAULT: KeyGridAccessibilityStrings = KeyGridAccessibilityStrings()
    }
}

@Composable
internal fun rememberKeyGridAccessibilityStrings(): KeyGridAccessibilityStrings {
    val shift = stringResource(R.string.duo_key_a11y_shift)
    val shiftOn = stringResource(R.string.duo_key_a11y_shift_on)
    val shiftOff = stringResource(R.string.duo_key_a11y_shift_off)
    val capitalLetterTemplate = stringResource(R.string.duo_key_a11y_capital_letter, TOKEN_1)
    val backspace = stringResource(R.string.duo_candidate_backspace)
    val space = stringResource(R.string.duo_key_space)
    val spaceWithModeTemplate = stringResource(R.string.duo_key_a11y_space_with_mode, TOKEN_1)
    val symbols = stringResource(R.string.duo_key_a11y_symbols)
    val numbers = stringResource(R.string.duo_key_a11y_numbers)
    val t9DigitLettersTemplate = stringResource(R.string.duo_key_a11y_t9_digit_letters, TOKEN_1, TOKEN_2)
    val toggleLanguage = stringResource(R.string.duo_lang_chip_action_toggle_language)
    val langChinese = stringResource(R.string.duo_lang_chip_lang_zh)
    val langChineseTraditional = stringResource(R.string.duo_key_a11y_lang_chinese_traditional)
    val langEnglish = stringResource(R.string.duo_lang_chip_lang_en)
    val cursorPad = stringResource(R.string.duo_cursor_pad)
    val cursorPadExpanded = stringResource(R.string.duo_key_a11y_cursor_pad_expanded)
    val cursorPadOpen = stringResource(R.string.duo_key_a11y_cursor_pad_open)
    val cursorPadClose = stringResource(R.string.duo_cursor_close)
    val inputSecondaryTemplate = stringResource(R.string.duo_key_a11y_input_secondary, TOKEN_1)
    val drawer = stringResource(R.string.duo_toolbar_drawer)
    val swapScreen = stringResource(R.string.duo_toolbar_swap_screen)
    val dismiss = stringResource(R.string.duo_toolbar_dismiss)
    val actionSend = stringResource(R.string.duo_voice_action_send)
    val actionSearch = stringResource(R.string.duo_voice_action_search)
    val actionGo = stringResource(R.string.duo_voice_action_go)
    val actionDone = stringResource(R.string.duo_voice_action_done)
    val actionNext = stringResource(R.string.duo_voice_action_next)
    val actionPrevious = stringResource(R.string.duo_key_a11y_action_previous)
    val actionConfirm = stringResource(R.string.duo_voice_action_confirm)
    val actionEnter = stringResource(R.string.duo_voice_action_enter)

    return remember(
        shift,
        shiftOn,
        shiftOff,
        capitalLetterTemplate,
        backspace,
        space,
        spaceWithModeTemplate,
        symbols,
        numbers,
        t9DigitLettersTemplate,
        toggleLanguage,
        langChinese,
        langChineseTraditional,
        langEnglish,
        cursorPad,
        cursorPadExpanded,
        cursorPadOpen,
        cursorPadClose,
        inputSecondaryTemplate,
        drawer,
        swapScreen,
        dismiss,
        actionSend,
        actionSearch,
        actionGo,
        actionDone,
        actionNext,
        actionPrevious,
        actionConfirm,
        actionEnter
    ) {
        KeyGridAccessibilityStrings(
            shift = shift,
            shiftOn = shiftOn,
            shiftOff = shiftOff,
            capitalLetterTemplate = capitalLetterTemplate,
            backspace = backspace,
            space = space,
            spaceWithModeTemplate = spaceWithModeTemplate,
            symbols = symbols,
            numbers = numbers,
            t9DigitLettersTemplate = t9DigitLettersTemplate,
            toggleLanguage = toggleLanguage,
            langChinese = langChinese,
            langChineseTraditional = langChineseTraditional,
            langEnglish = langEnglish,
            cursorPad = cursorPad,
            cursorPadExpanded = cursorPadExpanded,
            cursorPadOpen = cursorPadOpen,
            cursorPadClose = cursorPadClose,
            inputSecondaryTemplate = inputSecondaryTemplate,
            drawer = drawer,
            swapScreen = swapScreen,
            dismiss = dismiss,
            actionSend = actionSend,
            actionSearch = actionSearch,
            actionGo = actionGo,
            actionDone = actionDone,
            actionNext = actionNext,
            actionPrevious = actionPrevious,
            actionConfirm = actionConfirm,
            actionEnter = actionEnter
        )
    }
}

@Immutable
internal data class KeyAccessibilitySpec(
    val contentDescription: String,
    val stateDescription: String? = null,
    val primaryActionLabel: String? = null,
    val secondaryActionLabel: String? = null
)

@Suppress("LongParameterList")
internal fun resolveKeyAccessibilitySpec(
    key: KeySpec,
    labels: KeyGridLabels,
    strings: KeyGridAccessibilityStrings,
    enterBehavior: EnterBehavior = EnterBehavior.Newline,
    cursorPadExpanded: Boolean = false,
    chineseVariant: ChineseVariant? = null
): KeyAccessibilitySpec = KeyAccessibilitySpec(
    contentDescription = resolveKeyContentDescription(key, labels, strings, enterBehavior),
    stateDescription = resolveKeyStateDescription(key, strings, cursorPadExpanded, chineseVariant),
    primaryActionLabel = resolveKeyPrimaryActionLabel(key, strings, cursorPadExpanded),
    secondaryActionLabel = resolveKeySecondaryActionLabel(key, labels, strings)
)

private fun resolveKeyContentDescription(
    key: KeySpec,
    labels: KeyGridLabels,
    strings: KeyGridAccessibilityStrings,
    enterBehavior: EnterBehavior
): String = when (val action = key.action) {
    KeyAction.Shift -> strings.shift
    KeyAction.Backspace -> strings.backspace
    KeyAction.Enter -> strings.enterLabelFor(enterBehavior)
    KeyAction.Space -> resolveSpaceContentDescription(key, labels, strings)
    KeyAction.ToggleCursorPad -> strings.cursorPad
    KeyAction.ToggleLanguage -> strings.toggleLanguage
    is KeyAction.OpenPanel -> resolvePanelContentDescription(action.panel, key, labels, strings)
    KeyAction.Newline, KeyAction.ClosePanel, KeyAction.ClearPreedit -> labels.resolvePrimary(key)
    KeyAction.ToggleDrawer, KeyAction.SwapScreen, KeyAction.Dismiss ->
        resolveToolbarKeyContentDescription(action, key, labels, strings)
    else -> resolveKeyFallbackContentDescription(key, labels, strings)
}

private fun resolveSpaceContentDescription(
    key: KeySpec,
    labels: KeyGridLabels,
    strings: KeyGridAccessibilityStrings
): String = if (key.id == "space") {
    strings.formatSpaceWithMode(labels.resolvePrimary(key))
} else {
    strings.space
}

private fun resolvePanelContentDescription(
    panel: KeyboardPanel,
    key: KeySpec,
    labels: KeyGridLabels,
    strings: KeyGridAccessibilityStrings
): String = when (panel) {
    KeyboardPanel.SYMBOL -> strings.symbols
    KeyboardPanel.NUMBER -> strings.numbers
    else -> labels.resolvePrimary(key)
}

private fun resolveToolbarKeyContentDescription(
    action: KeyAction,
    key: KeySpec,
    labels: KeyGridLabels,
    strings: KeyGridAccessibilityStrings
): String = when (action) {
    KeyAction.ToggleDrawer -> strings.drawer
    KeyAction.SwapScreen -> strings.swapScreen
    KeyAction.Dismiss -> strings.dismiss
    else -> labels.resolvePrimary(key)
}

private fun resolveKeyFallbackContentDescription(
    key: KeySpec,
    labels: KeyGridLabels,
    strings: KeyGridAccessibilityStrings
): String {
    val t9Digit = key.secondaryLabel
    if (key.id.startsWith("t9_") && key.zone == FeedbackZone.DIGIT && !t9Digit.isNullOrBlank()) {
        val spacedLetters = key.label.asIterable().joinToString(" ")
        return strings.formatT9DigitLetters(t9Digit, spacedLetters)
    }
    if (key.zone == FeedbackZone.LETTER && key.label.length == 1 && key.label[0] in 'A'..'Z') {
        return strings.formatCapitalLetter(key.label)
    }
    return labels.resolvePrimary(key).ifBlank { key.label.ifBlank { key.id } }
}

private fun resolveKeyStateDescription(
    key: KeySpec,
    strings: KeyGridAccessibilityStrings,
    cursorPadExpanded: Boolean,
    chineseVariant: ChineseVariant?
): String? = when (key.action) {
    KeyAction.Shift -> if (key.highlighted) strings.shiftOn else strings.shiftOff
    KeyAction.ToggleCursorPad -> if (cursorPadExpanded) strings.cursorPadExpanded else null
    KeyAction.ToggleLanguage -> if (key.highlighted) {
        val isTraditional = when (chineseVariant) {
            ChineseVariant.TRADITIONAL -> true
            ChineseVariant.SIMPLIFIED -> false
            null -> key.secondaryLabel == "繁"
        }
        if (isTraditional) strings.langChineseTraditional else strings.langChinese
    } else {
        strings.langEnglish
    }
    else -> null
}

private fun resolveKeyPrimaryActionLabel(
    key: KeySpec,
    strings: KeyGridAccessibilityStrings,
    cursorPadExpanded: Boolean
): String? = if (key.action == KeyAction.ToggleCursorPad) {
    if (cursorPadExpanded) strings.cursorPadClose else strings.cursorPadOpen
} else {
    null
}

private fun resolveKeySecondaryActionLabel(
    key: KeySpec,
    labels: KeyGridLabels,
    strings: KeyGridAccessibilityStrings
): String? {
    val secondaryAction = key.resolveSecondaryAction() ?: return null
    return when (secondaryAction) {
        is KeyAction.OpenPanel -> when (secondaryAction.panel) {
            KeyboardPanel.NUMBER -> strings.numbers
            KeyboardPanel.SYMBOL -> strings.symbols
            else -> labels.resolveSecondary(key)
        }
        is KeyAction.Text -> strings.formatInputSecondary(labels.resolveSecondary(key) ?: secondaryAction.text)
        else -> labels.resolveSecondary(key)
    }
}

@Suppress("LongParameterList")
internal fun SemanticsPropertyReceiver.applyKeyGridKeySemantics(
    spec: KeyAccessibilitySpec,
    slotKey: String,
    traversalOrder: Int,
    enabled: Boolean,
    onPrimaryClick: () -> Boolean,
    onSecondaryLongClick: (() -> Boolean)? = null
) {
    role = Role.Button
    contentDescription = spec.contentDescription
    spec.stateDescription?.let { stateDescription = it }
    traversalIndex = traversalOrder.toFloat()
    testTag = "duo_key_$slotKey"
    if (enabled) {
        onClick(label = spec.primaryActionLabel, action = onPrimaryClick)
        if (onSecondaryLongClick != null) {
            onLongClick(label = spec.secondaryActionLabel, action = onSecondaryLongClick)
        }
    } else {
        disabled()
    }
}

internal data class KeyAccessibilityDispatchContext(
    val gridEnabled: Boolean,
    val cursorCallbacks: KeyGridCursorCallbacks,
    val cursorPadDesc: String,
    val labels: KeyGridLabels,
    val onKeyPressDown: (FeedbackKey) -> Unit,
    val onKeyAction: (KeyAction) -> Unit
)

internal fun resolveLiveAccessibleKey(hitMap: KeyGridHitMap, expectedIndex: Int, expectedKeyId: String): KeySpec? {
    if (hitMap.size == 0) return null
    val atExpected = hitMap.keys.getOrNull(expectedIndex)
    if (atExpected != null && atExpected.id == expectedKeyId) {
        return atExpected
    }
    return hitMap.keys.firstOrNull { it.id == expectedKeyId }
}

internal fun dispatchKeyGridAccessibilityAction(
    key: KeySpec?,
    secondary: Boolean,
    keyBounds: FeedbackKeyBounds?,
    ctx: KeyAccessibilityDispatchContext
): Boolean {
    if (key == null || !ctx.gridEnabled || !key.enabled) return false
    if (secondary) {
        val secondaryAction = key.resolveSecondaryAction() ?: return false
        if (ctx.cursorCallbacks.expanded) {
            ctx.cursorCallbacks.onDismissPad()
        }
        val feedbackLabel = ctx.labels.resolveSecondary(key) ?: key.label
        ctx.onKeyPressDown(FeedbackKey(secondaryAction, feedbackLabel, key.zone, keyBounds))
        ctx.onKeyAction(secondaryAction)
        return true
    }
    if (key.action == KeyAction.ToggleCursorPad) {
        ctx.onKeyPressDown(FeedbackKey(key.action, ctx.cursorPadDesc, key.zone, keyBounds))
        if (ctx.cursorCallbacks.expanded) {
            ctx.cursorCallbacks.onDismissPad()
        } else {
            ctx.cursorCallbacks.onExpandPad()
        }
        return true
    }
    if (ctx.cursorCallbacks.expanded) {
        ctx.cursorCallbacks.onDismissPad()
    }
    val feedbackLabel = ctx.labels.resolvePrimary(key)
    ctx.onKeyPressDown(FeedbackKey(key.action, feedbackLabel, key.zone, keyBounds))
    ctx.onKeyAction(key.action)
    return true
}

internal class KeyGridAccessibilityLiveDispatch(
    private val resolveContext: () -> KeyAccessibilityDispatchContext,
    private val resolveHitMap: () -> KeyGridHitMap,
    private val resolveKeyBounds: (Int) -> FeedbackKeyBounds?
) {
    fun invoke(expectedIndex: Int, expectedKey: KeySpec, secondary: Boolean): Boolean {
        val hitMap = resolveHitMap()
        val liveKey = resolveLiveAccessibleKey(
            hitMap = hitMap,
            expectedIndex = expectedIndex,
            expectedKeyId = expectedKey.id
        )
        val liveIndex = resolveLiveKeyIndex(hitMap, expectedIndex, expectedKey.id, liveKey != null)
        return dispatchKeyGridAccessibilityAction(
            key = liveKey,
            secondary = secondary,
            keyBounds = resolveKeyBounds(liveIndex),
            ctx = resolveContext()
        )
    }
}

private fun resolveLiveKeyIndex(
    hitMap: KeyGridHitMap,
    expectedIndex: Int,
    expectedKeyId: String,
    hasLiveKey: Boolean
): Int {
    if (!hasLiveKey || hitMap.size == 0) return -1
    val atExpected = hitMap.keys.getOrNull(expectedIndex)
    if (atExpected != null && atExpected.id == expectedKeyId) return expectedIndex
    return hitMap.keys.indexOfFirst { it.id == expectedKeyId }
}

internal fun MeasureScope.measureAndPlaceAccessibleKeys(
    measurables: List<Measurable>,
    constraints: Constraints,
    resolveHitMap: (width: Int, height: Int, measurableCount: Int) -> KeyGridHitMap
): MeasureResult {
    val width = if (constraints.hasFixedWidth) constraints.maxWidth else constraints.minWidth
    val height = if (constraints.hasFixedHeight) constraints.maxHeight else constraints.minHeight
    if (measurables.isEmpty()) {
        return layout(width, height) {}
    }
    val activeHitMap = resolveHitMap(width, height, measurables.size)
    val rects = computeAccessibleKeyRects(activeHitMap, width, height)
    val count = minOf(measurables.size, rects.size)
    val placeables = ArrayList<Placeable>(count)
    for (i in 0 until count) {
        val rect = rects[i]
        placeables.add(measurables[i].measure(Constraints.fixed(rect.widthPx, rect.heightPx)))
    }
    return layout(width, height) {
        for (i in 0 until count) {
            val rect = rects[i]
            if (rect.widthPx > 0 && rect.heightPx > 0) {
                placeables[i].place(rect.leftPx, rect.topPx)
            }
        }
    }
}

@Suppress("LongParameterList")
@Composable
internal fun KeyGridSemanticsChildren(
    layout: LayoutSpec,
    enabled: Boolean,
    labels: KeyGridLabels,
    strings: KeyGridAccessibilityStrings,
    enterBehavior: EnterBehavior,
    cursorPadExpanded: Boolean,
    liveDispatch: KeyGridAccessibilityLiveDispatch,
    chineseVariant: ChineseVariant? = null
) {
    val activeKeys = remember(layout) { extractAccessibleKeys(layout) }
    val slotKeys = remember(activeKeys) { computeAccessibleKeySlotKeys(activeKeys) }
    activeKeys.forEachIndexed { index, keySpec ->
        val slotKey = slotKeys[index]
        key(slotKey) {
            val spec = remember(keySpec, labels, strings, enterBehavior, cursorPadExpanded, chineseVariant) {
                resolveKeyAccessibilitySpec(
                    key = keySpec,
                    labels = labels,
                    strings = strings,
                    enterBehavior = enterBehavior,
                    cursorPadExpanded = cursorPadExpanded,
                    chineseVariant = chineseVariant
                )
            }
            val keyEnabled = enabled && keySpec.enabled
            val hasSecondary = keySpec.resolveSecondaryAction() != null
            Spacer(
                modifier = Modifier.semantics {
                    applyKeyGridKeySemantics(
                        spec = spec,
                        slotKey = slotKey,
                        traversalOrder = index,
                        enabled = keyEnabled,
                        onPrimaryClick = { liveDispatch.invoke(index, keySpec, secondary = false) },
                        onSecondaryLongClick = if (hasSecondary) {
                            { liveDispatch.invoke(index, keySpec, secondary = true) }
                        } else {
                            null
                        }
                    )
                }
            )
        }
    }
}
