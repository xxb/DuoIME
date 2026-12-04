// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.layout

import dev.duoime.core.model.FieldKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class T9DynamicSymbolRailTest {

    @Test
    fun resolveDynamicRailDeduplicatesDirectlyReachableT9SymbolsWithoutExcludingAccessorySymbols() {
        val idleLayout = BuiltInLayouts.t9(isComposing = false)
        val reachable = collectDirectlyReachableSymbols(idleLayout)
        assertTrue(reachable.contains("、"))
        assertTrue(reachable.contains("！"))
        assertTrue(reachable.contains("1"))
        assertTrue(reachable.contains("0"))

        val defaultSymbols = resolveT9DynamicRailSymbols(idleLayout, FieldKind.TEXT, emptyMap())
        assertTrue(defaultSymbols.isNotEmpty())
        assertFalse(defaultSymbols.contains("、"))
        assertFalse(defaultSymbols.contains("！"))
        assertFalse(defaultSymbols.contains("1"))
        assertEquals(listOf("，", "。", "？"), defaultSymbols.take(3))

        // Terminal mode keeps '/', '-', '_', '|', '~', ':' even if a host renders an accessory bar
        val terminalSymbols = resolveT9DynamicRailSymbols(idleLayout, FieldKind.TERMINAL, emptyMap())
        assertFalse(terminalSymbols.contains("、"))
        assertFalse(terminalSymbols.contains("！"))
        assertEquals(listOf("/", "-", "_"), terminalSymbols.take(3))
        assertTrue(terminalSymbols.contains("|"))
        assertTrue(terminalSymbols.contains("~"))
        assertTrue(terminalSymbols.contains(":"))
    }

    @Test
    fun highFrequencyUsagePromotesAboveAnchorsAfterBaselineAndDecaysBoundedly() {
        val idleLayout = BuiltInLayouts.t9(isComposing = false)
        // Below anchor baseline (<= 3): top 2 seeds ("，" and "。") stay ahead of occasional symbol
        var counts = mapOf("：" to 2, ";" to 1)
        val casualOrder = resolveT9DynamicRailSymbols(idleLayout, FieldKind.TEXT, counts)
        assertEquals("，", casualOrder[0])
        assertEquals("。", casualOrder[1])
        assertEquals("：", casualOrder[2])

        // Exceeding anchor baseline (>= 4) promotes custom/frequent symbol to the very top
        counts = counts + ("|" to 5) + ("§" to 4)
        val promotedOrder = resolveT9DynamicRailSymbols(idleLayout, FieldKind.TEXT, counts)
        assertEquals("|", promotedOrder[0])
        assertEquals("§", promotedOrder[1])

        // Even high counts for a symbol already on the T9 keygrid ("！") remain excluded
        val suppressedOnGrid = resolveT9DynamicRailSymbols(
            idleLayout,
            FieldKind.TEXT,
            mapOf("！" to 50, "/" to 6)
        )
        assertFalse(suppressedOnGrid.contains("！"))
        assertEquals("/", suppressedOnGrid.first())
    }

    @Test
    fun recordSymbolUsageFiltersNonSymbolsHalvesAtMaxScoreAndCapsEntries() {
        var counts = emptyMap<String, Int>()
        assertFalse(isTrackableSymbol(""))
        assertFalse(isTrackableSymbol("a"))
        assertFalse(isTrackableSymbol("5"))
        assertFalse(isTrackableSymbol(" "))
        assertFalse(isTrackableSymbol("中"))
        assertFalse(isTrackableSymbol("abc"))
        assertTrue(isTrackableSymbol("—"))
        assertTrue(isTrackableSymbol("()"))

        counts = recordSymbolUsageInMap(counts, "a")
        counts = recordSymbolUsageInMap(counts, "字")
        assertTrue(counts.isEmpty())

        // Hitting maxScore halves all counts and drops zeroed entries
        counts = mapOf("/" to 199, "-" to 10, "_" to 1)
        val decayed = recordSymbolUsageInMap(counts, "/", maxScore = 200)
        assertEquals(100, decayed["/"])
        assertEquals(5, decayed["-"])
        assertFalse(decayed.containsKey("_"))

        // Capping evicts lowest-count oldest entry above maxEntries
        val capped = recordSymbolUsageInMap(
            existing = mapOf("a_skip" to 99, "/" to 2, "-" to 1, "_" to 1, "~" to 3),
            symbol = ":",
            maxEntries = 4
        )
        assertEquals(4, capped.size)
        assertFalse(capped.containsKey("-"))
        assertTrue(capped.containsKey("_"))
        assertTrue(capped.containsKey(":"))
    }
}
