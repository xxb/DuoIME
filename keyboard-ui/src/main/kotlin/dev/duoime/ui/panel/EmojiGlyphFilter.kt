// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.panel

import dev.duoime.core.layout.SymbolSection

/**
 * Runtime emoji glyph filter delegating to [DuoGlyphSupport.default] so shared Compose panels
 * stay free of `android.graphics.Paint` and `java.util.concurrent` imports.
 */
internal object EmojiGlyphFilter {
    fun isSupported(emoji: String): Boolean = DuoGlyphSupport.default.isSupported(emoji)

    fun filterSymbolSections(sections: List<SymbolSection>, isSupported: (String) -> Boolean): List<SymbolSection> =
        sections.mapNotNull { section ->
            val supported = section.symbols.filter(isSupported)
            if (supported.isEmpty()) {
                null
            } else {
                section.copy(symbols = supported)
            }
        }
}
