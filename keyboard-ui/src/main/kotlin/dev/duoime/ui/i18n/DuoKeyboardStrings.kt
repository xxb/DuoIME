// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.i18n

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import dev.duoime.core.layout.KeySpec
import dev.duoime.core.layout.SymbolSectionKind
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.SymbolTabId
import dev.duoime.ui.R

/**
 * Immutable bundle of localized key labels for [dev.duoime.ui.grid.KeyGrid], keeping `:core`
 * 100% pure JVM while letting live locale changes invalidate `TextMeasurer` caches via [cacheKey].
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
    val sym = stringResource(R.string.duo_key_sym)
    val langToggle = stringResource(R.string.duo_key_lang_toggle)
    val variantTradBadge = stringResource(R.string.duo_lang_chip_short_trad)
    val pinyinSpace = stringResource(R.string.duo_key_space_pinyin)
    val englishSpace = stringResource(R.string.duo_key_space_english)
    val t9Space = stringResource(R.string.duo_key_space)
    val newline = stringResource(R.string.duo_key_newline)
    val t9Split = stringResource(R.string.duo_key_t9_split)
    val t9Clear = stringResource(R.string.duo_key_t9_clear)
    val back = stringResource(R.string.duo_key_back)
    val swap = stringResource(R.string.duo_key_swap)
    val dismiss = stringResource(R.string.duo_key_dismiss)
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

@StringRes
internal fun symbolTabLabelRes(tab: SymbolTabId): Int = when (tab) {
    SymbolTabId.COMMON -> R.string.duo_symbol_tab_common
    SymbolTabId.CHINESE -> R.string.duo_symbol_tab_chinese
    SymbolTabId.CLI -> R.string.duo_symbol_tab_cli
    SymbolTabId.ENGLISH -> R.string.duo_symbol_tab_english
    SymbolTabId.PAIR -> R.string.duo_symbol_tab_pair
    SymbolTabId.MATH_UNIT -> R.string.duo_symbol_tab_math_unit
    SymbolTabId.SUPERSCRIPT_SUBSCRIPT -> R.string.duo_symbol_tab_superscript_subscript
    SymbolTabId.SEQUENCE -> R.string.duo_symbol_tab_sequence
    SymbolTabId.ARROW_SPECIAL -> R.string.duo_symbol_tab_arrow_special
    SymbolTabId.GREEK_PHONETIC -> R.string.duo_symbol_tab_greek_phonetic
}

internal fun symbolSectionLabelRes(kind: SymbolSectionKind): Int = when (kind) {
    SymbolSectionKind.SUPERSCRIPT -> R.string.duo_symbol_section_superscript
    SymbolSectionKind.SUBSCRIPT -> R.string.duo_symbol_section_subscript
    SymbolSectionKind.VARIABLES -> R.string.duo_symbol_section_variables
}
