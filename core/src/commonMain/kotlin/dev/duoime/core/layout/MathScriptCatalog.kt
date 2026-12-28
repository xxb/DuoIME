// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.layout

/**
 * Pure-JVM Unicode superscript and subscript lookup catalog shared across the symbol panel,
 * text-mode number pad flicks, and main-keyboard `^` / `_` quick conversion overlays.
 */
public object MathScriptCatalog {
    /** High-frequency superscript quick presets shown right after typing `^`. */
    public val QUICK_SUPERSCRIPTS: List<String> = listOf("²", "³", "ⁿ", "⁻¹", "¹", "⁰", "ⁱ", "ˣ")

    /** High-frequency subscript quick presets shown right after typing `_`. */
    public val QUICK_SUBSCRIPTS: List<String> = listOf("₁", "₂", "₃", "ₙ", "₀", "ᵢ", "ⱼ", "ₖ")

    private val SUPERSCRIPT_MAP: Map<Char, Char> = mapOf(
        '0' to '\u2070',
        '1' to '\u00B9',
        '2' to '\u00B2',
        '3' to '\u00B3',
        '4' to '\u2074',
        '5' to '\u2075',
        '6' to '\u2076',
        '7' to '\u2077',
        '8' to '\u2078',
        '9' to '\u2079',
        '+' to '\u207A',
        '-' to '\u207B',
        '=' to '\u207C',
        '(' to '\u207D',
        ')' to '\u207E',
        'a' to '\u1D43',
        'b' to '\u1D47',
        'c' to '\u1D9C',
        'd' to '\u1D48',
        'e' to '\u1D49',
        'f' to '\u1DA0',
        'g' to '\u1D4D',
        'h' to '\u02B0',
        'i' to '\u2071',
        'j' to '\u02B2',
        'k' to '\u1D4F',
        'l' to '\u02E1',
        'm' to '\u1D50',
        'n' to '\u207F',
        'o' to '\u1D52',
        'p' to '\u1D56',
        'r' to '\u02B3',
        's' to '\u02E2',
        't' to '\u1D57',
        'u' to '\u1D58',
        'v' to '\u1D5B',
        'w' to '\u02B7',
        'x' to '\u02E3',
        'y' to '\u02B8',
        'z' to '\u1DBB',
        'A' to '\u1D2C',
        'B' to '\u1D2E',
        'D' to '\u1D30',
        'E' to '\u1D31',
        'G' to '\u1D33',
        'H' to '\u1D34',
        'I' to '\u1D35',
        'J' to '\u1D36',
        'K' to '\u1D37',
        'L' to '\u1D38',
        'M' to '\u1D39',
        'N' to '\u1D3A',
        'O' to '\u1D3C',
        'P' to '\u1D3E',
        'R' to '\u1D3F',
        'T' to '\u1D40',
        'U' to '\u1D41',
        'V' to '\u2C7D',
        'W' to '\u1D42'
    )

    private val SUBSCRIPT_MAP: Map<Char, Char> = mapOf(
        '0' to '\u2080',
        '1' to '\u2081',
        '2' to '\u2082',
        '3' to '\u2083',
        '4' to '\u2084',
        '5' to '\u2085',
        '6' to '\u2086',
        '7' to '\u2087',
        '8' to '\u2088',
        '9' to '\u2089',
        '+' to '\u208A',
        '-' to '\u208B',
        '=' to '\u208C',
        '(' to '\u208D',
        ')' to '\u208E',
        'a' to '\u2090',
        'e' to '\u2091',
        'h' to '\u2095',
        'i' to '\u1D62',
        'j' to '\u2C7C',
        'k' to '\u2096',
        'l' to '\u2097',
        'm' to '\u2098',
        'n' to '\u2099',
        'o' to '\u2092',
        'p' to '\u209A',
        'r' to '\u1D63',
        's' to '\u209B',
        't' to '\u209C',
        'u' to '\u1D64',
        'v' to '\u1D65',
        'x' to '\u2093'
    )

    /** Returns the Unicode superscript equivalent for [ch], or `null` when unavailable. */
    public fun superscriptCharOf(ch: Char): Char? = SUPERSCRIPT_MAP[ch]

    /** Returns the Unicode subscript equivalent for [ch], or `null` when unavailable. */
    public fun subscriptCharOf(ch: Char): Char? = SUBSCRIPT_MAP[ch]

    /** Converts [text] character-by-character to superscript, or returns `null` if empty or partially unmapped. */
    public fun toSuperscript(text: String): String? = convert(text, SUPERSCRIPT_MAP)

    /** Converts [text] character-by-character to subscript, or returns `null` if empty or partially unmapped. */
    public fun toSubscript(text: String): String? = convert(text, SUBSCRIPT_MAP)

    private fun convert(text: String, table: Map<Char, Char>): String? {
        if (text.isEmpty()) return null
        val out = StringBuilder(text.length)
        for (ch in text) {
            val mapped = table[ch] ?: return null
            out.append(mapped)
        }
        return out.toString()
    }
}
