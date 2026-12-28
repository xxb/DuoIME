// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.panel

import android.graphics.Paint
import java.util.concurrent.ConcurrentHashMap

/**
 * Android [GlyphSupportChecker] backed by `Paint.hasGlyph(String)` with a bounded thread-safe
 * cache and a fail-open baseline check so pure-JVM unit tests (where Android stubs return `false`)
 * gracefully keep all curated emojis visible, while transient exceptions do not permanently latch
 * filtering off.
 */
internal class AndroidPaintGlyphSupportChecker(
    private val maxCacheEntries: Int = DEFAULT_MAX_CACHE_ENTRIES,
    private val hasGlyphQuery: (String) -> Boolean = ::queryAndroidPaintHasGlyph
) : GlyphSupportChecker {
    private val cache = ConcurrentHashMap<String, Boolean>()

    @Volatile
    private var baselineChecked: Boolean = false

    @Volatile
    private var glyphCheckOperational: Boolean = false

    override fun isSupported(glyph: String): Boolean {
        if (!isOperational()) return true
        cache[glyph]?.let { return it }
        val result = runCatching { hasGlyphQuery(glyph) }
        if (result.isFailure) return true
        val supported = result.getOrDefault(false)
        if (cache.size >= maxCacheEntries) {
            cache.clear()
        }
        cache[glyph] = supported
        return supported
    }

    private fun isOperational(): Boolean {
        if (baselineChecked) return glyphCheckOperational
        synchronized(this) {
            if (!baselineChecked) {
                val probe = runCatching { hasGlyphQuery(BASELINE_EMOJI) }
                if (probe.isFailure) return false
                glyphCheckOperational = probe.getOrDefault(false)
                baselineChecked = true
            }
        }
        return glyphCheckOperational
    }

    companion object {
        private const val BASELINE_EMOJI: String = "\uD83D\uDE00"
        private const val DEFAULT_MAX_CACHE_ENTRIES: Int = 2_048
        private val paint = ThreadLocal.withInitial { Paint() }

        private fun queryAndroidPaintHasGlyph(text: String): Boolean = paint.get()?.hasGlyph(text) ?: false
    }
}

internal actual fun defaultPlatformGlyphSupportChecker(): GlyphSupportChecker = AndroidPaintGlyphSupportChecker()
