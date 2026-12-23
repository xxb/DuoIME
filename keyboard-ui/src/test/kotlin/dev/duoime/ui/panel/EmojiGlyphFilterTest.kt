// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.panel

import dev.duoime.core.layout.SymbolSection
import dev.duoime.core.layout.SymbolSectionKind
import dev.duoime.core.layout.SymbolTilePlacement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EmojiGlyphFilterTest {

    @Test
    fun filterSymbolSectionsRemovesUnsupportedItemsAndDropsEmptySections() {
        val sections = listOf(
            SymbolSection(SymbolSectionKind.RECENT, SymbolTilePlacement.CENTER, listOf("😂", "🥹")),
            SymbolSection(SymbolSectionKind.EMOJI_SMILEYS, SymbolTilePlacement.CENTER, listOf("🥹", "🫠")),
            SymbolSection(SymbolSectionKind.EMOJI_GESTURES, SymbolTilePlacement.CENTER, listOf("👍", "👌"))
        )

        val filtered = EmojiGlyphFilter.filterSymbolSections(sections) { emoji ->
            emoji != "🥹" && emoji != "🫠"
        }

        assertEquals(2, filtered.size)
        assertEquals(SymbolSectionKind.RECENT, filtered[0].kind)
        assertEquals(listOf("😂"), filtered[0].symbols)
        assertEquals(SymbolSectionKind.EMOJI_GESTURES, filtered[1].kind)
        assertEquals(listOf("👍", "👌"), filtered[1].symbols)
    }

    @Test
    fun filterSymbolSectionsReturnsEmptyWhenAllUnsupportedAndRuntimeFailsOpenOnJvm() {
        val sections = listOf(
            SymbolSection(SymbolSectionKind.EMOJI_SMILEYS, SymbolTilePlacement.CENTER, listOf("🥹"))
        )
        assertTrue(EmojiGlyphFilter.filterSymbolSections(sections) { false }.isEmpty())
        assertTrue(EmojiGlyphFilter.isSupported("😀"))
    }
}
