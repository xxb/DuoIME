// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.settings

import dev.duoime.core.layout.ExpressiveCatalog
import java.util.Base64

/**
 * Delimiter-safe UTF-8 Base64 line codec for bounded MRU recent Emoji and Kaomoji lists stored
 * in `SharedPreferences`.
 */
internal object ExpressiveRecentsCodec {
    fun encode(items: List<String>, maxEntries: Int, isAllowed: (String) -> Boolean): String? {
        val clean = ExpressiveCatalog.sanitizeRecentExpressive(items, maxEntries, isAllowed)
        if (clean.isEmpty()) return null
        val encoder = Base64.getEncoder()
        return clean.joinToString(separator = "\n") { item ->
            encoder.encodeToString(item.toByteArray(Charsets.UTF_8))
        }
    }

    fun decode(raw: String?, maxEntries: Int, isAllowed: (String) -> Boolean): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        val decoder = Base64.getDecoder()
        val parsed = ArrayList<String>(maxEntries)
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val decoded = runCatching {
                String(decoder.decode(trimmed), Charsets.UTF_8)
            }.getOrNull() ?: continue
            parsed.add(decoded)
        }
        return ExpressiveCatalog.sanitizeRecentExpressive(parsed, maxEntries, isAllowed)
    }
}
