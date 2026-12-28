// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.panel

/**
 * Platform-neutral contract checking whether a font glyph (such as a newer Unicode emoji) can be
 * rendered cleanly without falling back to a tofu/missing-glyph box.
 */
public fun interface GlyphSupportChecker {
    public fun isSupported(glyph: String): Boolean
}

/**
 * Pure-Kotlin fail-open [GlyphSupportChecker] that treats all glyphs as supported.
 */
public object AllowAllGlyphSupportChecker : GlyphSupportChecker {
    override fun isSupported(glyph: String): Boolean = true
}

/**
 * Shared entrypoint exposing the active platform [GlyphSupportChecker] across `:keyboard-ui`
 * and `:duoime-embed`.
 */
public object DuoGlyphSupport {
    public val default: GlyphSupportChecker = defaultPlatformGlyphSupportChecker()
}

internal expect fun defaultPlatformGlyphSupportChecker(): GlyphSupportChecker
