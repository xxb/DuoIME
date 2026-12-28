// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.i18n

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import dev.duoime.core.layout.KeySpec
import dev.duoime.core.layout.SymbolSectionKind
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.SymbolTabId

/**
 * Pure-Kotlin localized string resolver contract for `:keyboard-ui` composables.
 *
 * On Android, the default implementation resolves via `R.string.*` under the active
 * `LocalContext` / `LocalConfiguration` so all 5 locale qualifiers and live [ProvideDuoLocale]
 * overrides work identically. Non-Android Compose Multiplatform hosts can provide custom
 * localizations via [LocalDuoKeyboardStrings].
 */
@Stable
public interface DuoKeyboardStrings {
    @Composable
    public fun get(key: DuoStringKey): String

    @Composable
    public fun format(key: DuoStringKey, vararg args: Any): String
}

/**
 * CompositionLocal supplying the active [DuoKeyboardStrings] resolver to `:keyboard-ui` composables.
 */
public val LocalDuoKeyboardStrings: ProvidableCompositionLocal<DuoKeyboardStrings> =
    staticCompositionLocalOf { defaultPlatformDuoKeyboardStrings() }

internal expect fun defaultPlatformDuoKeyboardStrings(): DuoKeyboardStrings

@Composable
internal fun duoString(key: DuoStringKey): String = LocalDuoKeyboardStrings.current.get(key)

@Composable
internal fun duoString(key: DuoStringKey, vararg args: Any): String = LocalDuoKeyboardStrings.current.format(key, *args)

/**
 * Immutable bundle of localized key labels for [dev.duoime.ui.grid.KeyGrid], keeping `:core`
 * 100% pure Kotlin while letting live locale changes invalidate `TextMeasurer` caches via [cacheKey].
 */
@Immutable
internal data class KeyGridLabels(
    val sym: String = "符号",
    val langToggle: String = "中/EN",
    val variantTradBadge: String = "繁",
    val pinyinSpace: String = "拼音",
    val englishSpace: String = "English",
    val t9Space: String = "空格",
    val newline: String = "换行",
    val t9Split: String = "分词",
    val t9Clear: String = "重输",
    val back: String = "返回",
    val swap: String = "换屏",
    val dismiss: String = "收起"
) {
    val cacheKey: String = listOf(
        sym,
        langToggle,
        variantTradBadge,
        pinyinSpace,
        englishSpace,
        t9Space,
        newline,
        t9Split,
        t9Clear,
        back,
        swap,
        dismiss
    ).joinToString(CACHE_KEY_SEPARATOR)

    fun resolvePrimary(key: KeySpec): String = when (key.id) {
        "mode_sym", "t9_sym", "num_sym" -> sym
        "mode_lang", "t9_lang" -> langToggle
        "space" -> if (key.label == "English") englishSpace else pinyinSpace
        "t9_space", "sym_space" -> t9Space
        "newline" -> newline
        "t9_1" -> if (key.action is KeyAction.Engine) t9Split else key.label
        "t9_clear" -> t9Clear
        "num_back", "sym_back" -> back
        "tb_swap" -> swap
        "tb_dismiss" -> dismiss
        else -> key.label
    }

    /**
     * Resolves the visual text rendered directly on [dev.duoime.ui.grid.KeyGrid] keycaps:
     * keeps symbol-panel triggers (`!?#`) and newline (`↵`, vector-drawn) language-neutral across
     * English/Chinese input modes and host locales while [resolvePrimary] preserves localized
     * semantic labels for accessibility and feedback.
     */
    fun resolveKeycapPrimary(key: KeySpec): String = when (key.id) {
        "mode_sym", "t9_sym", "num_sym", "newline" -> key.label
        else -> resolvePrimary(key)
    }

    fun resolveSecondary(key: KeySpec): String? {
        val raw = key.secondaryLabel ?: return null
        return when {
            (key.id == "mode_lang" || key.id == "t9_lang") && raw == "繁" -> variantTradBadge
            else -> raw
        }
    }

    companion object {
        private const val CACHE_KEY_SEPARATOR = "\u001f"
        val DEFAULT: KeyGridLabels = KeyGridLabels()
    }
}

@Composable
internal fun rememberKeyGridLabels(): KeyGridLabels {
    val sym = duoString(DuoStringKey.DUO_KEY_SYM)
    val langToggle = duoString(DuoStringKey.DUO_KEY_LANG_TOGGLE)
    val variantTradBadge = duoString(DuoStringKey.DUO_LANG_CHIP_SHORT_TRAD)
    val pinyinSpace = duoString(DuoStringKey.DUO_KEY_SPACE_PINYIN)
    val englishSpace = duoString(DuoStringKey.DUO_KEY_SPACE_ENGLISH)
    val t9Space = duoString(DuoStringKey.DUO_KEY_SPACE)
    val newline = duoString(DuoStringKey.DUO_KEY_NEWLINE)
    val t9Split = duoString(DuoStringKey.DUO_KEY_T9_SPLIT)
    val t9Clear = duoString(DuoStringKey.DUO_KEY_T9_CLEAR)
    val back = duoString(DuoStringKey.DUO_KEY_BACK)
    val swap = duoString(DuoStringKey.DUO_KEY_SWAP)
    val dismiss = duoString(DuoStringKey.DUO_KEY_DISMISS)
    return remember(
        sym,
        langToggle,
        variantTradBadge,
        pinyinSpace,
        englishSpace,
        t9Space,
        newline,
        t9Split,
        t9Clear,
        back,
        swap,
        dismiss
    ) {
        KeyGridLabels(
            sym = sym,
            langToggle = langToggle,
            variantTradBadge = variantTradBadge,
            pinyinSpace = pinyinSpace,
            englishSpace = englishSpace,
            t9Space = t9Space,
            newline = newline,
            t9Split = t9Split,
            t9Clear = t9Clear,
            back = back,
            swap = swap,
            dismiss = dismiss
        )
    }
}

private val SYMBOL_TAB_LABEL_KEYS: Map<SymbolTabId, DuoStringKey> = mapOf(
    SymbolTabId.COMMON to DuoStringKey.DUO_SYMBOL_TAB_COMMON,
    SymbolTabId.CHINESE to DuoStringKey.DUO_SYMBOL_TAB_CHINESE,
    SymbolTabId.CLI to DuoStringKey.DUO_SYMBOL_TAB_CLI,
    SymbolTabId.ENGLISH to DuoStringKey.DUO_SYMBOL_TAB_ENGLISH,
    SymbolTabId.PAIR to DuoStringKey.DUO_SYMBOL_TAB_PAIR,
    SymbolTabId.MATH_UNIT to DuoStringKey.DUO_SYMBOL_TAB_MATH_UNIT,
    SymbolTabId.SUPERSCRIPT_SUBSCRIPT to DuoStringKey.DUO_SYMBOL_TAB_SUPERSCRIPT_SUBSCRIPT,
    SymbolTabId.SEQUENCE to DuoStringKey.DUO_SYMBOL_TAB_SEQUENCE,
    SymbolTabId.ARROW_SPECIAL to DuoStringKey.DUO_SYMBOL_TAB_ARROW_SPECIAL,
    SymbolTabId.GREEK_PHONETIC to DuoStringKey.DUO_SYMBOL_TAB_GREEK_PHONETIC,
    SymbolTabId.EMOJI to DuoStringKey.DUO_SYMBOL_TAB_EMOJI,
    SymbolTabId.KAOMOJI to DuoStringKey.DUO_SYMBOL_TAB_KAOMOJI
)

private val SYMBOL_SECTION_LABEL_KEYS: Map<SymbolSectionKind, DuoStringKey> = mapOf(
    SymbolSectionKind.SUPERSCRIPT to DuoStringKey.DUO_SYMBOL_SECTION_SUPERSCRIPT,
    SymbolSectionKind.SUBSCRIPT to DuoStringKey.DUO_SYMBOL_SECTION_SUBSCRIPT,
    SymbolSectionKind.VARIABLES to DuoStringKey.DUO_SYMBOL_SECTION_VARIABLES,
    SymbolSectionKind.RECENT to DuoStringKey.DUO_SYMBOL_SECTION_RECENT,
    SymbolSectionKind.EMOJI_SMILEYS to DuoStringKey.DUO_SYMBOL_SECTION_EMOJI_SMILEYS,
    SymbolSectionKind.EMOJI_GESTURES to DuoStringKey.DUO_SYMBOL_SECTION_EMOJI_GESTURES,
    SymbolSectionKind.EMOJI_HEARTS to DuoStringKey.DUO_SYMBOL_SECTION_EMOJI_HEARTS,
    SymbolSectionKind.EMOJI_NATURE to DuoStringKey.DUO_SYMBOL_SECTION_EMOJI_NATURE,
    SymbolSectionKind.EMOJI_FOOD to DuoStringKey.DUO_SYMBOL_SECTION_EMOJI_FOOD,
    SymbolSectionKind.EMOJI_ACTIVITIES to DuoStringKey.DUO_SYMBOL_SECTION_EMOJI_ACTIVITIES,
    SymbolSectionKind.EMOJI_SYMBOLS to DuoStringKey.DUO_SYMBOL_SECTION_EMOJI_SYMBOLS,
    SymbolSectionKind.KAOMOJI_HAPPY to DuoStringKey.DUO_SYMBOL_SECTION_KAOMOJI_HAPPY,
    SymbolSectionKind.KAOMOJI_CUTE to DuoStringKey.DUO_SYMBOL_SECTION_KAOMOJI_CUTE,
    SymbolSectionKind.KAOMOJI_SAD to DuoStringKey.DUO_SYMBOL_SECTION_KAOMOJI_SAD,
    SymbolSectionKind.KAOMOJI_SPEECHLESS to DuoStringKey.DUO_SYMBOL_SECTION_KAOMOJI_SPEECHLESS,
    SymbolSectionKind.KAOMOJI_ANGRY to DuoStringKey.DUO_SYMBOL_SECTION_KAOMOJI_ANGRY,
    SymbolSectionKind.KAOMOJI_ACTION to DuoStringKey.DUO_SYMBOL_SECTION_KAOMOJI_ACTION
)

internal fun symbolTabLabelKey(tab: SymbolTabId): DuoStringKey = SYMBOL_TAB_LABEL_KEYS.getValue(tab)

internal fun symbolSectionLabelKey(kind: SymbolSectionKind): DuoStringKey = SYMBOL_SECTION_LABEL_KEYS.getValue(kind)
