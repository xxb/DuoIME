// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.panel

import android.graphics.Paint
import dev.duoime.core.layout.SymbolSection
import java.util.concurrent.ConcurrentHashMap

/**
 * Runtime emoji glyph filter backed by `Paint.hasGlyph(String)` with a process-wide cache and
 * fail-open baseline check so older Android builds avoid tofu boxes without bundling font assets,
 * while pure-JVM unit tests gracefully keep all curated emojis visible.
 */
internal object EmojiGlyphFilter {
    private const val BASELINE_EMOJI: String = "\uD83D\uDE00"
    private val paint = ThreadLocal.withInitial { Paint() }
    private val cache = ConcurrentHashMap<String, Boolean>()

    @Volatile
    private var baselineChecked: Boolean = false

    @Volatile
    private var glyphCheckOperational: Boolean = false

    fun isSupported(emoji: String): Boolean {
        if (!isOperational()) return true
        return cache.computeIfAbsent(emoji, ::queryHasGlyph)
    }

    fun filterSymbolSections(sections: List<SymbolSection>, isSupported: (String) -> Boolean): List<SymbolSection> =
        sections.mapNotNull { section ->
            val supported = section.symbols.filter(isSupported)
            if (supported.isEmpty()) {
                null
            } else {
                section.copy(symbols = supported)
            }
        }

    private fun isOperational(): Boolean {
        if (baselineChecked) return glyphCheckOperational
        synchronized(this) {
            if (!baselineChecked) {
                glyphCheckOperational = queryHasGlyph(BASELINE_EMOJI)
                baselineChecked = true
            }
        }
        return glyphCheckOperational
    }

    private fun queryHasGlyph(text: String): Boolean = runCatching {
        paint.get()?.hasGlyph(text) ?: false
    }.getOrDefault(false)
}
