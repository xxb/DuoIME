// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.layout

import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.LangKeyPlacement
import dev.duoime.core.model.Language

/**
 * Immutable descriptor for a single key (or embedded widget slot when [isSlot] is `true`) in a
 * keyboard row.
 */
public data class KeySpec(
    val id: String,
    val label: String,
    val secondaryLabel: String? = null,
    val action: KeyAction,
    val secondaryAction: KeyAction? = null,
    val tertiaryLabel: String? = null,
    val tertiaryAction: KeyAction? = null,
    val weight: Float = 1f,
    val zone: FeedbackZone = FeedbackZone.LETTER,
    val repeatable: Boolean = false,
    val rowSpan: Int = 1,
    val isSlot: Boolean = false,
    val enabled: Boolean = true,
    val highlighted: Boolean = false,
    val allowLongPress: Boolean = true
) {
    /**
     * Resolves the action triggered by a long-press or upward flick on this key, or `null` if
     * disabled ([enabled] == `false`), long-press/secondary is disabled
     * ([allowLongPress] == `false`), or no secondary symbol/action is configured.
     */
    public fun resolveSecondaryAction(): KeyAction? {
        if (!enabled || !allowLongPress) return null
        return secondaryAction ?: secondaryLabel?.let { KeyAction.Text(it) }
    }

    /**
     * Resolves the action triggered by a downward (or reversed upward) flick on this key, or
     * `null` if disabled ([enabled] == `false`) or no tertiary symbol/action is configured.
     */
    public fun resolveTertiaryAction(): KeyAction? {
        if (!enabled) return null
        return tertiaryAction ?: tertiaryLabel?.let { KeyAction.Text(it) }
    }
}

/**
 * Immutable horizontal row of keys sized proportionally by [KeySpec.weight].
 */
public data class KeyRowSpec(val keys: List<KeySpec>) {
    val totalWeight: Float
        get() = keys.fold(0f) { acc, key -> acc + key.weight }
}

/**
 * Immutable complete keyboard layout specification.
 *
 * When [columnWeights] is `null`, each row lays out independently by key weight (e.g. QWERTY).
 * When [columnWeights] is non-null (e.g. 5×4 T9 and Numpad), keys align onto shared column tracks
 * supporting multi-row spans ([KeySpec.rowSpan]) and embedded widget slots ([KeySpec.isSlot]).
 */
public data class LayoutSpec(
    val id: String,
    val mode: InputMode,
    val rows: List<KeyRowSpec>,
    val panel: KeyboardPanel = KeyboardPanel.PRIMARY,
    val columnWeights: List<Float>? = null
)

/**
 * Built-in zero-duplication keyboard layout definitions (26-key QWERTY with left `中/EN`,
 * 5×4 T9 with Col-0 vertical rail slot, shared 5×4 field-aware Numpad, and Symbols fallback).
 */
public object BuiltInLayouts {
    public const val T9_LEFT_SLOT_ID: String = "t9_left_slot"

    /** Retained for binary compatibility; built-in layouts use horizontal spacebar cursor scrubbing. */
    public const val CURSOR_PAD_KEY_ID: String = "cursor_pad"

    private val fiveColumnTracks = listOf(1f, 1f, 1f, 1f, 1f)
    private val digitsRow = listOf('1', '2', '3', '4', '5', '6', '7', '8', '9', '0')
    private val numberRowShiftedSymbols = listOf("!", "@", "#", "$", "%", "^", "&", "*", "(", ")")
    private val qwertyRow1 = listOf('q', 'w', 'e', 'r', 't', 'y', 'u', 'i', 'o', 'p')
    private val qwertyRow2 = listOf('a', 's', 'd', 'f', 'g', 'h', 'j', 'k', 'l')
    private val qwertyRow2Hints = listOf("@", "#", "$", "%", "&", "-", "+", "(", ")")
    private val qwertyRow3 = listOf('z', 'x', 'c', 'v', 'b', 'n', 'm')
    private val qwertyRow3Hints = listOf("*", "\"", "'", ":", ";", "!", "?")
    private val numberModeRow1Hints = listOf("`", "~", "[", "]", "{", "}", "<", ">", "\\", "|")
    private val numberModeRow2Hints = listOf("-", "_", "=", "+", "/", ":", ";", "'", "\"")
    private val numberModeRow3CnHints = listOf("、", "《", "》", "—", "…", "？", "?")
    private val numberModeRow3EnHints = listOf("°", "±", "×", "÷", "—", "…", "?")
    private val symbolsRow2 = listOf("@", "#", "$", "%", "&", "-", "+", "(", ")", "/")
    private val symbolsRow3 = listOf("*", "\"", "'", ":", ";", "!", "?", "~", "_")

    @Suppress("LongParameterList")
    public fun qwerty(
        includeNumberRow: Boolean = false,
        shifted: Boolean = false,
        englishMode: Boolean = false,
        variant: ChineseVariant = ChineseVariant.SIMPLIFIED,
        fieldKind: FieldKind = FieldKind.TEXT,
        canToggleLanguage: Boolean = true,
        langKeyPlacement: LangKeyPlacement = LangKeyPlacement.GRID,
        allowNewline: Boolean = true,
        shiftLocked: Boolean = false,
        chineseSwipeDownLowercaseAscii: Boolean = false
    ): LayoutSpec {
        val mode = if (englishMode) InputMode.ENGLISH else InputMode.PINYIN_26
        val effectiveShifted = shifted || shiftLocked
        val rows = ArrayList<KeyRowSpec>()
        if (includeNumberRow) {
            rows.add(
                KeyRowSpec(digitsRow.mapIndexed { idx, digit -> numberRowKey(digit, numberRowShiftedSymbols[idx]) })
            )
        }
        val row1Hints = if (includeNumberRow) numberModeRow1Hints else null
        val row2Hints = if (includeNumberRow) numberModeRow2Hints else qwertyRow2Hints
        val row3Hints = when {
            includeNumberRow && englishMode -> numberModeRow3EnHints
            includeNumberRow -> numberModeRow3CnHints
            else -> qwertyRow3Hints
        }
        rows.add(
            KeyRowSpec(
                qwertyRow1.mapIndexed { idx, ch ->
                    val hint = row1Hints?.get(idx) ?: digitsRow[idx].toString()
                    letterKey(
                        ch,
                        effectiveShifted,
                        englishMode,
                        secondaryLabel = hint,
                        chineseSwipeDownLowercaseAscii = chineseSwipeDownLowercaseAscii
                    )
                }
            )
        )
        rows.add(
            KeyRowSpec(
                qwertyRow2.mapIndexed { idx, ch ->
                    letterKey(
                        ch,
                        effectiveShifted,
                        englishMode,
                        secondaryLabel = row2Hints[idx],
                        chineseSwipeDownLowercaseAscii = chineseSwipeDownLowercaseAscii
                    )
                }
            )
        )
        rows.add(
            KeyRowSpec(
                buildList {
                    add(qwertyShiftKey(effectiveShifted, shiftLocked))
                    qwertyRow3.forEachIndexed { idx, ch ->
                        add(
                            letterKey(
                                ch,
                                effectiveShifted,
                                englishMode,
                                secondaryLabel = row3Hints[idx],
                                chineseSwipeDownLowercaseAscii = chineseSwipeDownLowercaseAscii
                            )
                        )
                    }
                    add(backspaceKey(weight = 1.5f))
                }
            )
        )
        rows.add(
            qwertyBottomRow(
                englishMode = englishMode,
                variant = variant,
                fieldKind = fieldKind,
                canToggleLanguage = canToggleLanguage,
                langKeyPlacement = langKeyPlacement,
                allowNewline = allowNewline
            )
        )

        val idSuffix = buildQwertyIdSuffix(
            englishMode = englishMode,
            includeNumberRow = includeNumberRow,
            chineseSwipeDownLowercaseAscii = chineseSwipeDownLowercaseAscii,
            shifted = effectiveShifted,
            shiftLocked = shiftLocked,
            variant = variant,
            canToggleLanguage = canToggleLanguage,
            langKeyPlacement = langKeyPlacement,
            allowNewline = allowNewline,
            fieldKind = fieldKind
        )
        return LayoutSpec(id = "qwerty_$idSuffix", mode = mode, rows = rows, panel = KeyboardPanel.PRIMARY)
    }

    private fun qwertyShiftKey(effectiveShifted: Boolean, shiftLocked: Boolean): KeySpec = KeySpec(
        id = "shift",
        label = when {
            shiftLocked -> "CAPS"
            effectiveShifted -> "SHIFT"
            else -> "Shift"
        },
        action = KeyAction.Shift,
        weight = 1.5f,
        zone = FeedbackZone.ACTION,
        highlighted = effectiveShifted,
        allowLongPress = false
    )

    @Suppress("LongParameterList")
    private fun buildQwertyIdSuffix(
        englishMode: Boolean,
        includeNumberRow: Boolean,
        chineseSwipeDownLowercaseAscii: Boolean,
        shifted: Boolean,
        shiftLocked: Boolean,
        variant: ChineseVariant,
        canToggleLanguage: Boolean,
        langKeyPlacement: LangKeyPlacement,
        allowNewline: Boolean,
        fieldKind: FieldKind
    ): String = buildString {
        append(if (englishMode) "en" else "pinyin")
        if (includeNumberRow) append("_num")
        if (!englishMode && chineseSwipeDownLowercaseAscii) append("_ascii_down")
        if (shifted) append("_shift")
        if (shiftLocked) append("_caps")
        if (variant == ChineseVariant.TRADITIONAL) append("_trad")
        if (!canToggleLanguage) append("_nolang")
        append(langPlacementIdSuffix(langKeyPlacement))
        if (!allowNewline) append("_nonewline")
        if (fieldKind == FieldKind.URI || fieldKind == FieldKind.EMAIL) {
            append('_').append(fieldKind.name.lowercase())
        }
    }

    @Suppress("LongParameterList")
    public fun t9(
        isComposing: Boolean = false,
        variant: ChineseVariant = ChineseVariant.SIMPLIFIED,
        canToggleLanguage: Boolean = true,
        langKeyPlacement: LangKeyPlacement = LangKeyPlacement.GRID,
        language: Language = Language.CHINESE,
        allowNewline: Boolean = true
    ): LayoutSpec {
        val leftSlot = KeySpec(
            id = T9_LEFT_SLOT_ID,
            label = "",
            action = KeyAction.ToggleToolbar,
            weight = 1f,
            zone = FeedbackZone.ACTION,
            rowSpan = 3,
            isSlot = true,
            enabled = false,
            allowLongPress = false
        )
        val key1 = if (isComposing) {
            KeySpec(
                id = "t9_1",
                label = "分词",
                secondaryLabel = "'",
                action = KeyAction.Engine(keysym = KeyCodes.KEYSYM_APOSTROPHE),
                weight = 1f,
                zone = FeedbackZone.ACTION,
                allowLongPress = false
            )
        } else {
            KeySpec(
                id = "t9_1",
                label = "、",
                secondaryLabel = "1",
                action = KeyAction.Text("、"),
                secondaryAction = KeyAction.Text("1"),
                weight = 1f,
                zone = FeedbackZone.SYMBOL,
                allowLongPress = true
            )
        }
        val row1RightKey = if (isComposing) {
            KeySpec(
                id = "t9_clear",
                label = "重输",
                action = KeyAction.ClearPreedit,
                weight = 1f,
                zone = FeedbackZone.ACTION,
                allowLongPress = false
            )
        } else {
            symbolKey(id = "t9_bang", label = "！", weight = 1f)
        }

        val row3Keys = buildT9BottomRow(
            isComposing = isComposing,
            variant = variant,
            canToggleLanguage = canToggleLanguage,
            langKeyPlacement = langKeyPlacement,
            language = language
        )

        val idSuffix = buildString {
            append(if (isComposing) "comp" else "idle")
            if (variant == ChineseVariant.TRADITIONAL) append("_trad")
            if (!canToggleLanguage) append("_nolang")
            append(langPlacementIdSuffix(langKeyPlacement))
            if (language == Language.ENGLISH) append("_en")
            if (!allowNewline) append("_nonewline")
        }
        return LayoutSpec(
            id = "t9_$idSuffix",
            mode = InputMode.PINYIN_T9,
            panel = KeyboardPanel.PRIMARY,
            columnWeights = fiveColumnTracks,
            rows = listOf(
                KeyRowSpec(
                    listOf(
                        leftSlot,
                        key1,
                        t9DigitKey(digit = '2', letters = "ABC", isComposing = isComposing),
                        t9DigitKey(digit = '3', letters = "DEF", isComposing = isComposing),
                        backspaceKey(weight = 1f)
                    )
                ),
                KeyRowSpec(
                    listOf(
                        t9DigitKey(digit = '4', letters = "GHI", isComposing = isComposing),
                        t9DigitKey(digit = '5', letters = "JKL", isComposing = isComposing),
                        t9DigitKey(digit = '6', letters = "MNO", isComposing = isComposing),
                        row1RightKey
                    )
                ),
                KeyRowSpec(
                    listOf(
                        t9DigitKey(digit = '7', letters = "PQRS", isComposing = isComposing),
                        t9DigitKey(digit = '8', letters = "TUV", isComposing = isComposing),
                        t9DigitKey(digit = '9', letters = "WXYZ", isComposing = isComposing),
                        newlineKey(weight = 1f, enabled = allowNewline)
                    )
                ),
                KeyRowSpec(row3Keys)
            )
        )
    }

    private fun buildT9BottomRow(
        isComposing: Boolean,
        variant: ChineseVariant,
        canToggleLanguage: Boolean,
        langKeyPlacement: LangKeyPlacement,
        language: Language
    ): List<KeySpec> = buildList {
        add(
            KeySpec(
                id = "t9_sym",
                label = UNIVERSAL_SYMBOL_KEY_LABEL,
                action = KeyAction.OpenPanel(KeyboardPanel.SYMBOL),
                weight = 1f,
                zone = FeedbackZone.ACTION,
                allowLongPress = false
            )
        )
        if (langKeyPlacement == LangKeyPlacement.GRID) {
            add(
                KeySpec(
                    id = "t9_num",
                    label = "123",
                    secondaryLabel = if (canToggleLanguage) "En" else null,
                    action = KeyAction.OpenPanel(KeyboardPanel.NUMBER),
                    secondaryAction = if (canToggleLanguage) KeyAction.EnterOneShotEnglish else null,
                    weight = 0.75f,
                    zone = FeedbackZone.ACTION,
                    allowLongPress = canToggleLanguage
                )
            )
            add(
                langToggleKey(
                    id = "t9_lang",
                    weight = 0.75f,
                    language = language,
                    variant = variant,
                    canToggleLanguage = canToggleLanguage
                )
            )
            add(t9SpaceKey(weight = 1.50f, isComposing = isComposing))
        } else {
            add(
                KeySpec(
                    id = "t9_num",
                    label = "123",
                    secondaryLabel = if (canToggleLanguage) "En" else null,
                    action = KeyAction.OpenPanel(KeyboardPanel.NUMBER),
                    secondaryAction = if (canToggleLanguage) KeyAction.EnterOneShotEnglish else null,
                    weight = 1f,
                    zone = FeedbackZone.ACTION,
                    allowLongPress = canToggleLanguage
                )
            )
            add(t9SpaceKey(weight = 2f, isComposing = isComposing))
        }
        add(enterKey(weight = 1f, rowSpan = 1))
    }

    public fun numberPad(fieldKind: FieldKind = FieldKind.TEXT, mode: InputMode = InputMode.ENGLISH): LayoutSpec {
        val (op0, op1, op2, col4Punct) = when (fieldKind) {
            FieldKind.PHONE -> NumberPadOperators("+", "*", "#", "(")
            FieldKind.DATETIME -> NumberPadOperators(":", "-", "/", ".")
            else -> NumberPadOperators("+", "-", "*", "/")
        }
        val isForcedNumeric = fieldKind in FORCED_NUMERIC_FIELDS
        val enableScriptFlicks = fieldKind == FieldKind.TEXT || fieldKind == FieldKind.TERMINAL
        val idSuffix = buildString {
            append(fieldKind.name.lowercase())
            append('_').append(mode.name.lowercase())
        }
        return LayoutSpec(
            id = "numpad_$idSuffix",
            mode = mode,
            panel = KeyboardPanel.NUMBER,
            columnWeights = fiveColumnTracks,
            rows = listOf(
                KeyRowSpec(
                    listOf(
                        numpadOperatorKey(id = "num_op0", label = op0, enableScriptFlicks = enableScriptFlicks),
                        numpadDigitKey('1', enableScriptFlicks = enableScriptFlicks),
                        numpadDigitKey('2', enableScriptFlicks = enableScriptFlicks),
                        numpadDigitKey('3', enableScriptFlicks = enableScriptFlicks),
                        backspaceKey(weight = 1f)
                    )
                ),
                KeyRowSpec(
                    listOf(
                        numpadOperatorKey(id = "num_op1", label = op1, enableScriptFlicks = enableScriptFlicks),
                        numpadDigitKey('4', enableScriptFlicks = enableScriptFlicks),
                        numpadDigitKey('5', enableScriptFlicks = enableScriptFlicks),
                        numpadDigitKey('6', enableScriptFlicks = enableScriptFlicks),
                        KeySpec(
                            id = "num_space",
                            label = "␣",
                            action = KeyAction.Space,
                            weight = 1f,
                            zone = FeedbackZone.SPACE,
                            allowLongPress = false
                        )
                    )
                ),
                KeyRowSpec(
                    listOf(
                        symbolKey(id = "num_op2", label = op2, weight = 1f),
                        numpadDigitKey('7', enableScriptFlicks = enableScriptFlicks),
                        numpadDigitKey('8', enableScriptFlicks = enableScriptFlicks),
                        numpadDigitKey('9', enableScriptFlicks = enableScriptFlicks),
                        symbolKey(id = "num_col4_punct", label = col4Punct, weight = 1f)
                    )
                ),
                KeyRowSpec(
                    listOf(
                        KeySpec(
                            id = "num_sym",
                            label = UNIVERSAL_SYMBOL_KEY_LABEL,
                            action = KeyAction.OpenPanel(KeyboardPanel.SYMBOL),
                            weight = 1f,
                            zone = FeedbackZone.ACTION,
                            allowLongPress = false
                        ),
                        KeySpec(
                            id = "num_back",
                            label = "返回",
                            action = KeyAction.ClosePanel,
                            weight = 1f,
                            zone = FeedbackZone.ACTION,
                            enabled = !isForcedNumeric,
                            allowLongPress = false
                        ),
                        numpadDigitKey('0', enableScriptFlicks = enableScriptFlicks),
                        symbolKey(id = "num_dot", label = ".", weight = 1f),
                        enterKey(weight = 1f)
                    )
                )
            )
        )
    }

    public fun numberPadV0(mode: InputMode = InputMode.ENGLISH): LayoutSpec = numberPad(FieldKind.TEXT, mode)

    public fun symbolsV0(mode: InputMode = InputMode.PINYIN_26): LayoutSpec = LayoutSpec(
        id = "symbols_v0_${mode.name.lowercase()}",
        mode = mode,
        panel = KeyboardPanel.SYMBOL,
        rows = listOf(
            KeyRowSpec(digitsRow.map { digitTextKey(it) }),
            KeyRowSpec(symbolsRow2.mapIndexed { idx, sym -> symbolKey(id = "sym_r2_$idx", label = sym) }),
            KeyRowSpec(
                buildList {
                    symbolsRow3.forEachIndexed { idx, sym -> add(symbolKey(id = "sym_r3_$idx", label = sym)) }
                    add(backspaceKey(weight = 1.5f))
                }
            ),
            KeyRowSpec(
                listOf(
                    KeySpec(
                        id = "sym_back",
                        label = "返回",
                        action = KeyAction.ClosePanel,
                        weight = 1.5f,
                        zone = FeedbackZone.ACTION
                    ),
                    symbolKey(id = "sym_comma", label = ",", weight = 1f),
                    KeySpec(
                        id = "sym_space",
                        label = "Space",
                        action = KeyAction.Space,
                        weight = 4f,
                        zone = FeedbackZone.SPACE
                    ),
                    symbolKey(id = "sym_dot", label = ".", weight = 1f),
                    enterKey(weight = 1.5f)
                )
            )
        )
    )

    public fun defaultToolbarKeys(): List<KeySpec> = listOf(
        KeySpec(id = "tb_drawer", label = "☰", action = KeyAction.ToggleDrawer, zone = FeedbackZone.TOOLBAR),
        KeySpec(id = "tb_swap", label = "换屏", action = KeyAction.SwapScreen, zone = FeedbackZone.TOOLBAR),
        KeySpec(id = "tb_dismiss", label = "收起", action = KeyAction.Dismiss, zone = FeedbackZone.TOOLBAR)
    )

    private data class NumberPadOperators(
        val op0: String,
        val op1: String,
        val op2: String,
        val col4Punct: String
    )

    private val FORCED_NUMERIC_FIELDS: Set<FieldKind> = setOf(
        FieldKind.NUMBER,
        FieldKind.DECIMAL,
        FieldKind.SIGNED_NUMBER,
        FieldKind.PHONE,
        FieldKind.DATETIME
    )

    @Suppress("LongParameterList")
    private fun qwertyBottomRow(
        englishMode: Boolean,
        variant: ChineseVariant,
        fieldKind: FieldKind,
        canToggleLanguage: Boolean,
        langKeyPlacement: LangKeyPlacement,
        allowNewline: Boolean
    ): KeyRowSpec {
        val leftPunct = when {
            fieldKind == FieldKind.URI -> "/"
            fieldKind == FieldKind.EMAIL -> "@"
            englishMode -> ","
            else -> "，"
        }
        val rightPunct = if (!englishMode && fieldKind != FieldKind.URI && fieldKind != FieldKind.EMAIL) "。" else "."
        val isGridLang = langKeyPlacement == LangKeyPlacement.GRID
        val symWeight = if (isGridLang) 1.25f else 1.40f
        val punctWeight = if (isGridLang) 0.85f else 0.95f
        val spaceWeight = if (isGridLang) 3.55f else 4.20f
        val language = if (englishMode) Language.ENGLISH else Language.CHINESE

        return KeyRowSpec(
            buildList {
                add(
                    KeySpec(
                        id = "mode_sym",
                        label = UNIVERSAL_SYMBOL_KEY_LABEL,
                        secondaryLabel = "123",
                        action = KeyAction.OpenPanel(KeyboardPanel.SYMBOL),
                        secondaryAction = KeyAction.OpenPanel(KeyboardPanel.NUMBER),
                        weight = symWeight,
                        zone = FeedbackZone.ACTION,
                        allowLongPress = true
                    )
                )
                if (isGridLang) {
                    add(
                        langToggleKey(
                            id = "mode_lang",
                            weight = 1.00f,
                            language = language,
                            variant = variant,
                            canToggleLanguage = canToggleLanguage
                        )
                    )
                }
                add(
                    punctuationSymbolKey(
                        id = "comma",
                        label = leftPunct,
                        chineseLabel = "，",
                        asciiAlternate = ",",
                        weight = punctWeight
                    )
                )
                add(
                    KeySpec(
                        id = "space",
                        label = if (englishMode) "English" else "拼音",
                        action = KeyAction.Space,
                        weight = spaceWeight,
                        zone = FeedbackZone.SPACE,
                        allowLongPress = false
                    )
                )
                add(
                    punctuationSymbolKey(
                        id = "period",
                        label = rightPunct,
                        chineseLabel = "。",
                        asciiAlternate = ".",
                        weight = punctWeight
                    )
                )
                add(newlineKey(weight = 1.00f, enabled = allowNewline))
                add(enterKey(weight = 1.50f))
            }
        )
    }
}

private const val UNIVERSAL_SYMBOL_KEY_LABEL: String = "!?#"

private fun punctuationSymbolKey(
    id: String,
    label: String,
    chineseLabel: String,
    asciiAlternate: String,
    weight: Float
): KeySpec {
    val alternate = asciiAlternate.takeIf { label == chineseLabel }
    val alternateAction = alternate?.let { KeyAction.Text(it) }
    return KeySpec(
        id = id,
        label = label,
        secondaryLabel = alternate,
        action = KeyAction.Text(label),
        secondaryAction = alternateAction,
        tertiaryLabel = alternate,
        tertiaryAction = alternateAction,
        weight = weight,
        zone = FeedbackZone.SYMBOL,
        allowLongPress = alternate != null
    )
}

private fun langToggleKey(
    id: String,
    weight: Float,
    language: Language,
    variant: ChineseVariant,
    canToggleLanguage: Boolean
): KeySpec = KeySpec(
    id = id,
    label = "中/EN",
    secondaryLabel = if (variant == ChineseVariant.TRADITIONAL) "繁" else null,
    action = KeyAction.ToggleLanguage,
    weight = weight,
    zone = FeedbackZone.ACTION,
    enabled = canToggleLanguage,
    highlighted = language == Language.CHINESE,
    allowLongPress = false
)

private fun t9SpaceKey(weight: Float, isComposing: Boolean): KeySpec = KeySpec(
    id = "t9_space",
    label = "空格",
    secondaryLabel = if (isComposing) null else "0",
    action = KeyAction.Space,
    secondaryAction = if (isComposing) null else KeyAction.Text("0"),
    weight = weight,
    zone = FeedbackZone.SPACE,
    allowLongPress = !isComposing
)

@Suppress("UNUSED_PARAMETER")
private fun letterKey(
    baseChar: Char,
    shifted: Boolean,
    englishMode: Boolean,
    secondaryLabel: String? = null,
    chineseSwipeDownLowercaseAscii: Boolean = false
): KeySpec {
    val displayChar = if (shifted) baseChar.uppercaseChar() else baseChar
    val altChar = if (englishMode) {
        if (shifted) baseChar.lowercaseChar() else baseChar.uppercaseChar()
    } else {
        // Chinese 26-key flick ASCII dynamically follows Shift / CapsLock state:
        // Shift off -> lowercase ASCII, Shift/Caps on -> uppercase ASCII.
        if (shifted) baseChar.uppercaseChar() else baseChar.lowercaseChar()
    }
    val action = if (englishMode || shifted) {
        KeyAction.Text(displayChar.toString())
    } else {
        KeyAction.Engine(keysym = KeyCodes.keysymForChar(displayChar))
    }
    val tertiaryAction = KeyAction.Text(altChar.toString())
    return KeySpec(
        id = "key_$baseChar",
        label = displayChar.toString(),
        secondaryLabel = secondaryLabel,
        action = action,
        tertiaryLabel = altChar.toString(),
        tertiaryAction = tertiaryAction,
        zone = FeedbackZone.LETTER
    )
}

private fun numberRowKey(digit: Char, shiftedSymbol: String): KeySpec = KeySpec(
    id = "digit_$digit",
    label = digit.toString(),
    secondaryLabel = shiftedSymbol,
    action = KeyAction.Text(digit.toString()),
    secondaryAction = KeyAction.Text(shiftedSymbol),
    weight = 1f,
    zone = FeedbackZone.DIGIT,
    allowLongPress = true
)

private fun t9DigitKey(digit: Char, letters: String, isComposing: Boolean): KeySpec = KeySpec(
    id = "t9_$digit",
    label = letters,
    secondaryLabel = digit.toString(),
    action = KeyAction.Engine(keysym = KeyCodes.keysymForChar(digit)),
    secondaryAction = if (isComposing) null else KeyAction.Text(digit.toString()),
    weight = 1f,
    zone = FeedbackZone.DIGIT,
    allowLongPress = !isComposing
)

private fun digitTextKey(digit: Char, weight: Float = 1f): KeySpec = KeySpec(
    id = "digit_$digit",
    label = digit.toString(),
    action = KeyAction.Text(digit.toString()),
    weight = weight,
    zone = FeedbackZone.DIGIT,
    allowLongPress = false
)

private fun numpadDigitKey(digit: Char, enableScriptFlicks: Boolean, weight: Float = 1f): KeySpec {
    if (!enableScriptFlicks) return digitTextKey(digit, weight)
    return KeySpec(
        id = "digit_$digit",
        label = digit.toString(),
        secondaryLabel = MathScriptCatalog.superscriptCharOf(digit)?.toString(),
        action = KeyAction.Text(digit.toString()),
        tertiaryLabel = MathScriptCatalog.subscriptCharOf(digit)?.toString(),
        weight = weight,
        zone = FeedbackZone.DIGIT,
        allowLongPress = true
    )
}

private fun numpadOperatorKey(id: String, label: String, enableScriptFlicks: Boolean, weight: Float = 1f): KeySpec {
    if (!enableScriptFlicks || (label != "+" && label != "-")) {
        return symbolKey(id = id, label = label, weight = weight)
    }
    val ch = label[0]
    return KeySpec(
        id = id,
        label = label,
        secondaryLabel = MathScriptCatalog.superscriptCharOf(ch)?.toString(),
        action = KeyAction.Text(label),
        tertiaryLabel = MathScriptCatalog.subscriptCharOf(ch)?.toString(),
        weight = weight,
        zone = FeedbackZone.SYMBOL,
        allowLongPress = true
    )
}

private fun symbolKey(
    id: String,
    label: String,
    weight: Float = 1f,
    tertiaryLabel: String? = null,
    tertiaryAction: KeyAction? = null
): KeySpec = KeySpec(
    id = id,
    label = label,
    action = KeyAction.Text(label),
    tertiaryLabel = tertiaryLabel,
    tertiaryAction = tertiaryAction,
    weight = weight,
    zone = FeedbackZone.SYMBOL,
    allowLongPress = false
)

private fun backspaceKey(weight: Float): KeySpec = KeySpec(
    id = "backspace",
    label = "⌫",
    action = KeyAction.Backspace,
    weight = weight,
    zone = FeedbackZone.BACKSPACE,
    repeatable = true,
    allowLongPress = false
)

private fun langPlacementIdSuffix(placement: LangKeyPlacement): String = when (placement) {
    LangKeyPlacement.HOST -> "_host"
    LangKeyPlacement.TOOLBAR -> "_toolbar"
    LangKeyPlacement.GRID -> ""
}

private fun newlineKey(weight: Float, enabled: Boolean): KeySpec = KeySpec(
    id = "newline",
    label = "↵",
    action = KeyAction.Newline,
    weight = weight,
    zone = FeedbackZone.ACTION,
    enabled = enabled,
    allowLongPress = false
)

private fun enterKey(weight: Float, rowSpan: Int = 1): KeySpec = KeySpec(
    id = "enter",
    label = "⏎",
    action = KeyAction.Enter,
    weight = weight,
    zone = FeedbackZone.ENTER,
    rowSpan = rowSpan,
    allowLongPress = false
)
