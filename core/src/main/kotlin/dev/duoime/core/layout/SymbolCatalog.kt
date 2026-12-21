// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.layout

import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.Language
import dev.duoime.core.model.SymbolTabId

/**
 * Visual alignment of a symbol glyph inside a `DuoSymbolPanel` tile.
 */
public enum class SymbolTilePlacement {
    CENTER,
    TOP_END,
    BOTTOM_END
}

/**
 * Section category rendered inside a structured symbol panel tab.
 */
public enum class SymbolSectionKind {
    SUPERSCRIPT,
    SUBSCRIPT,
    VARIABLES
}

/**
 * Labeled group of symbol tiles sharing a common keycap glyph [placement].
 */
public data class SymbolSection(
    val kind: SymbolSectionKind,
    val placement: SymbolTilePlacement,
    val symbols: List<String>
)

/**
 * Metadata for a symbol category tab inside `DuoSymbolPanel`.
 */
public data class SymbolTabDescriptor(
    val id: SymbolTabId,
    val label: String
)

/**
 * Pure-JVM symbol catalog providing context-aware tab ordering and curated symbol tiles for
 * Chinese, English, and terminal/CLI contexts.
 */
public object SymbolCatalog {
    private val tabLabels: Map<SymbolTabId, String> = mapOf(
        SymbolTabId.COMMON to "常用",
        SymbolTabId.CHINESE to "中文",
        SymbolTabId.CLI to "终端",
        SymbolTabId.ENGLISH to "英文",
        SymbolTabId.PAIR to "成对",
        SymbolTabId.MATH_UNIT to "数理",
        SymbolTabId.SUPERSCRIPT_SUBSCRIPT to "上下标",
        SymbolTabId.SEQUENCE to "序号",
        SymbolTabId.ARROW_SPECIAL to "箭头",
        SymbolTabId.GREEK_PHONETIC to "希腊"
    )

    private val commonChinese = listOf(
        "，", "。", "？", "！", "、", "：", "；", "“", "”", "（", "）", "《",
        "》", "—", "…", "·", "【", "】", "‘", "’", "@", "#", "￥", "%",
        "&", "*", "-", "+", "=", "/", "~", "_"
    )

    private val commonEnglish = listOf(
        ",", ".", "?", "!", ":", ";", "'", "\"", "(", ")", "-", "_",
        "/", "@", "#", "$", "%", "&", "*", "+", "=", "[", "]", "{",
        "}", "<", ">", "\\", "|", "~", "`", "^"
    )

    private val cliSymbols = listOf(
        "|", "-", "_", "/", "~", "$", "&", ">", "<", ";", ":", "=",
        "\"", "'", "`", "\\", "*", "?", ".", ",", "(", ")", "[", "]",
        "{", "}", "#", "@", "!", "%", "^", "+"
    )

    private val chinesePunctuation = listOf(
        "，", "。", "、", "；", "：", "？", "！", "…", "—", "～", "·", "￥",
        "“", "”", "‘", "’", "（", "）", "【", "】", "《", "》", "「", "」",
        "『", "』", "〈", "〉", "〔", "〕", "｜", "‖"
    )

    private val englishPunctuation = listOf(
        ".", ",", "!", "?", ";", ":", "'", "\"", "-", "_", "/", "\\",
        "|", "@", "#", "$", "%", "^", "&", "*", "(", ")", "[", "]",
        "{", "}", "<", ">", "+", "=", "~", "`"
    )

    private val pairSymbols = listOf(
        "()", "[]", "{}", "<>", "\"\"", "''", "``", "（）",
        "【】", "《》", "“”", "‘’", "「」", "『』", "〔〕", "〈〉"
    )

    private val mathUnitSymbols = listOf(
        "+", "-", "×", "÷", "=", "≠", "≈", "≤", "≥", "±", "∞", "√",
        "%", "‰", "°", "℃", "℉", "π", "∑", "∏", "∫", "∂", "∆", "∈",
        "∉", "⊂", "∪", "∩", "∀", "∃", "²", "³", "ⁿ", "₁", "₂", "ₙ"
    )

    private val superscriptSubscriptSections: List<SymbolSection> = listOf(
        SymbolSection(
            kind = SymbolSectionKind.SUPERSCRIPT,
            placement = SymbolTilePlacement.TOP_END,
            symbols = listOf(
                "⁰", "¹", "²", "³", "⁴", "⁵",
                "⁶", "⁷", "⁸", "⁹", "⁺", "⁻",
                "ⁿ", "ⁱ", "ˣ", "ʸ", "⁽", "⁾",
                "ᵃ", "ᵇ", "ᵏ", "ᵐ", "ᵗ", "⁼"
            )
        ),
        SymbolSection(
            kind = SymbolSectionKind.SUBSCRIPT,
            placement = SymbolTilePlacement.BOTTOM_END,
            symbols = listOf(
                "₀", "₁", "₂", "₃", "₄", "₅",
                "₆", "₇", "₈", "₉", "₊", "₋",
                "ₙ", "ᵢ", "ⱼ", "ₖ", "₍", "₎",
                "ₘ", "ₓ", "ₐ", "ₑ", "ₜ", "₌"
            )
        ),
        SymbolSection(
            kind = SymbolSectionKind.VARIABLES,
            placement = SymbolTilePlacement.CENTER,
            symbols = listOf(
                "a", "b", "c", "x", "y", "z",
                "n", "i", "k", ",", "=", "…"
            )
        )
    )

    private val superscriptSubscriptSymbols: List<String> = superscriptSubscriptSections.flatMap { it.symbols }

    private val sequenceSymbols = listOf(
        "①", "②", "③", "④", "⑤", "⑥", "⑦", "⑧", "⑨", "⑩", "Ⅰ", "Ⅱ",
        "Ⅲ", "Ⅳ", "Ⅴ", "Ⅵ", "Ⅶ", "Ⅷ", "Ⅸ", "Ⅹ", "⒈", "⒉", "⒊", "⒋"
    )

    private val arrowSpecialSymbols = listOf(
        "←", "→", "↑", "↓", "↔", "↕", "↖", "↗", "↘", "↙", "⇒", "⇐",
        "⇔", "✓", "✗", "★", "☆", "●", "○", "■", "□", "▲", "△", "※"
    )

    private val greekPhoneticSymbols = listOf(
        "α", "β", "γ", "δ", "ε", "ζ", "η", "θ", "λ", "μ", "ν", "ξ",
        "π", "ρ", "σ", "τ", "φ", "χ", "ψ", "ω", "Δ", "Θ", "Λ", "Ω"
    )

    public fun orderedTabsFor(fieldKind: FieldKind, language: Language): List<SymbolTabDescriptor> {
        val ids = when {
            fieldKind == FieldKind.TERMINAL -> listOf(
                SymbolTabId.CLI,
                SymbolTabId.COMMON,
                SymbolTabId.ENGLISH,
                SymbolTabId.PAIR,
                SymbolTabId.CHINESE,
                SymbolTabId.MATH_UNIT,
                SymbolTabId.SUPERSCRIPT_SUBSCRIPT,
                SymbolTabId.ARROW_SPECIAL,
                SymbolTabId.SEQUENCE,
                SymbolTabId.GREEK_PHONETIC
            )
            language == Language.CHINESE -> listOf(
                SymbolTabId.COMMON,
                SymbolTabId.CHINESE,
                SymbolTabId.ENGLISH,
                SymbolTabId.PAIR,
                SymbolTabId.CLI,
                SymbolTabId.MATH_UNIT,
                SymbolTabId.SUPERSCRIPT_SUBSCRIPT,
                SymbolTabId.SEQUENCE,
                SymbolTabId.ARROW_SPECIAL,
                SymbolTabId.GREEK_PHONETIC
            )
            else -> listOf(
                SymbolTabId.COMMON,
                SymbolTabId.ENGLISH,
                SymbolTabId.PAIR,
                SymbolTabId.CLI,
                SymbolTabId.CHINESE,
                SymbolTabId.MATH_UNIT,
                SymbolTabId.SUPERSCRIPT_SUBSCRIPT,
                SymbolTabId.SEQUENCE,
                SymbolTabId.ARROW_SPECIAL,
                SymbolTabId.GREEK_PHONETIC
            )
        }
        return ids.map { id -> SymbolTabDescriptor(id = id, label = tabLabels[id] ?: id.name) }
    }

    /**
     * Returns structured labeled sections for tabs that group tiles visually (such as
     * [SymbolTabId.SUPERSCRIPT_SUBSCRIPT]), or an empty list for flat unsectioned tabs.
     */
    @Suppress("UNUSED_PARAMETER")
    public fun sectionsFor(tab: SymbolTabId, fieldKind: FieldKind, language: Language): List<SymbolSection> =
        when (tab) {
            SymbolTabId.SUPERSCRIPT_SUBSCRIPT -> superscriptSubscriptSections
            else -> emptyList()
        }

    public fun symbolsFor(tab: SymbolTabId, fieldKind: FieldKind, language: Language): List<String> = when (tab) {
        SymbolTabId.COMMON -> when {
            fieldKind == FieldKind.TERMINAL -> cliSymbols
            language == Language.CHINESE -> commonChinese
            else -> commonEnglish
        }
        SymbolTabId.CLI -> cliSymbols
        SymbolTabId.CHINESE -> chinesePunctuation
        SymbolTabId.ENGLISH -> englishPunctuation
        SymbolTabId.PAIR -> pairSymbols
        SymbolTabId.MATH_UNIT -> mathUnitSymbols
        SymbolTabId.SUPERSCRIPT_SUBSCRIPT -> superscriptSubscriptSymbols
        SymbolTabId.SEQUENCE -> sequenceSymbols
        SymbolTabId.ARROW_SPECIAL -> arrowSpecialSymbols
        SymbolTabId.GREEK_PHONETIC -> greekPhoneticSymbols
    }
}
