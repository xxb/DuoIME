// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.layout

import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.KeyAction

public const val MAX_TRACKED_SYMBOLS: Int = 48
public const val MAX_SYMBOL_SCORE: Int = 200
public const val T9_DYNAMIC_RAIL_LIMIT: Int = 24
public const val T9_ANCHOR_BASELINE_SCORE: Int = 3

private val T9_DEFAULT_SEED_SYMBOLS: List<String> = listOf(
    "，", "。", "？", "：", "；", "“", "”", "（",
    "）", "…", "—", "《", "》", "·", "【", "】",
    "/", "-", "_", ".", "~", "@", "\"", "'",
    "?", ",", "(", ")", ":", ";", "!", "*"
)

private val T9_TERMINAL_SEED_SYMBOLS: List<String> = listOf(
    "/", "-", "_", ".", "~", "|", ":", "=",
    "@", "\"", "'", "?", ",", ";", "\\", "*",
    "#", "$", "&", "(", ")", "[", "]", "{",
    "}", "<", ">", "`", "+", "%", "^", "!",
    "，", "。", "？"
)

/**
 * Returns `true` when [text] is a compact punctuation/symbol token (never an ASCII letter/digit,
 * whitespace, control character, or CJK ideograph) suitable for frequency ranking.
 */
public fun isTrackableSymbol(text: String): Boolean {
    if (text.isEmpty() || text.length > 2) return false
    for (i in 0 until text.length) {
        val ch = text[i]
        val isAsciiAlphaNum = ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9'
        val isCjkIdeograph = ch in '\u4E00'..'\u9FFF' || ch in '\u3400'..'\u4DBF' || ch in '\uF900'..'\uFAFF'
        if (ch.isWhitespace() || ch.isISOControl() || isAsciiAlphaNum || isCjkIdeograph) {
            return false
        }
    }
    return true
}

/**
 * Records one commit of [symbol] into a bounded frequency map, halving all scores when any entry
 * reaches [maxScore] so recent habits stay adaptable over time, and evicting the lowest-count
 * (oldest on tie) entry above [maxEntries].
 */
public fun recordSymbolUsageInMap(
    existing: Map<String, Int>,
    symbol: String,
    maxEntries: Int = MAX_TRACKED_SYMBOLS,
    maxScore: Int = MAX_SYMBOL_SCORE
): Map<String, Int> {
    if (!isTrackableSymbol(symbol)) return existing
    val safeMaxEntries = maxEntries.coerceAtLeast(1)
    val safeMaxScore = maxScore.coerceAtLeast(2)

    val counts = LinkedHashMap<String, Int>(existing.size + 2)
    for ((k, v) in existing) {
        if (v > 0 && isTrackableSymbol(k)) {
            counts[k] = v
        }
    }
    val updatedCount = (counts[symbol] ?: 0) + 1
    counts[symbol] = updatedCount

    if (updatedCount >= safeMaxScore) {
        val decayed = LinkedHashMap<String, Int>(counts.size)
        for ((k, v) in counts) {
            val half = v / 2
            if (half > 0) {
                decayed[k] = half
            }
        }
        counts.clear()
        counts.putAll(decayed)
    }

    while (counts.size > safeMaxEntries) {
        val evictKey = counts.entries.minByOrNull { it.value }?.key ?: break
        counts.remove(evictKey)
    }
    return counts
}

/**
 * Collects every non-empty [KeyAction.Text] payload directly reachable via tap, primary secondary,
 * or tertiary action across enabled, non-slot keys inside [layout].
 */
public fun collectDirectlyReachableSymbols(layout: LayoutSpec): Set<String> = buildSet {
    for (row in layout.rows) {
        for (key in row.keys) {
            if (key.isSlot || !key.enabled) continue
            (key.action as? KeyAction.Text)?.text?.takeIf { it.isNotEmpty() }?.let { add(it) }
            (key.resolveSecondaryAction() as? KeyAction.Text)?.text?.takeIf { it.isNotEmpty() }?.let { add(it) }
            (key.resolveTertiaryAction() as? KeyAction.Text)?.text?.takeIf { it.isNotEmpty() }?.let { add(it) }
        }
    }
}

/**
 * Resolves the vertically scrollable T9 left rail symbol list:
 * - Excludes symbols already directly reachable on [layout] (zero same-screen duplication,
 *   ignoring any host accessory bar buttons outside [layout]).
 * - Applies a gentle +[T9_ANCHOR_BASELINE_SCORE] stability boost to the top 2 non-excluded seed
 *   anchors while letting frequently used symbols promote naturally by [usageCounts].
 */
public fun resolveT9DynamicRailSymbols(
    layout: LayoutSpec,
    fieldKind: FieldKind,
    usageCounts: Map<String, Int>,
    limit: Int = T9_DYNAMIC_RAIL_LIMIT
): List<String> {
    val safeLimit = limit.coerceAtLeast(0)
    if (safeLimit == 0) return emptyList()
    val excluded = collectDirectlyReachableSymbols(layout)
    val seeds = if (fieldKind == FieldKind.TERMINAL) T9_TERMINAL_SEED_SYMBOLS else T9_DEFAULT_SEED_SYMBOLS
    val filteredSeeds = seeds.filter { isTrackableSymbol(it) && it !in excluded }
    val anchors = filteredSeeds.take(2).toSet()

    val candidates = ArrayList<String>(filteredSeeds.size + usageCounts.size)
    val seen = HashSet<String>(filteredSeeds.size + usageCounts.size)
    for (sym in filteredSeeds) {
        if (seen.add(sym)) candidates.add(sym)
    }
    for (sym in usageCounts.keys) {
        if (isTrackableSymbol(sym) && sym !in excluded && seen.add(sym)) {
            candidates.add(sym)
        }
    }

    return candidates
        .sortedByDescending { sym ->
            val raw = usageCounts[sym]?.coerceAtLeast(0) ?: 0
            val anchorBoost = if (sym in anchors) T9_ANCHOR_BASELINE_SCORE else 0
            raw + anchorBoost
        }
        .take(safeLimit)
}
