// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.InputConstraints
import dev.duoime.core.model.Language

/**
 * Bounded in-memory LRU cache remembering the last [Language] chosen per unconstrained text host
 * (`languageMemoryKey ?: editorContext.packageName`).
 *
 * Privacy & constraint hygiene:
 * - Never persisted to disk.
 * - Never read or written for incognito, password, `noLearning`, or non-text/constrained fields
 *   (`NUMBER`, `DECIMAL`, `SIGNED_NUMBER`, `PHONE`, `DATETIME`, `URI`, `EMAIL`, `PASSWORD`,
 *   `TERMINAL`).
 * - Ignores null or blank keys.
 */
internal class LanguageMemoryStore(
    private val maxEntries: Int = MAX_ENTRIES
) {
    private val lru = LinkedHashMap<String, Language>()

    val size: Int
        get() = lru.size

    fun get(rawKey: String?): Language? {
        val key = normalizeKey(rawKey) ?: return null
        val value = lru.remove(key) ?: return null
        lru[key] = value
        return value
    }

    fun put(rawKey: String?, language: Language) {
        val key = normalizeKey(rawKey) ?: return
        lru.remove(key)
        lru[key] = language
        while (lru.size > maxEntries) {
            val eldest = lru.keys.firstOrNull() ?: break
            lru.remove(eldest)
        }
    }

    fun clear() {
        lru.clear()
    }

    companion object {
        const val MAX_ENTRIES: Int = 32

        fun normalizeKey(rawKey: String?): String? = rawKey?.trim()?.takeIf { it.isNotEmpty() }

        fun isEligibleForMemory(constraints: InputConstraints, context: EditorContext): Boolean = !context.incognito &&
            !context.isPassword &&
            !constraints.noLearning &&
            constraints.kind == FieldKind.TEXT &&
            constraints.allowChinese &&
            constraints.forcedPanel == null &&
            constraints.initialLanguage == null
    }
}
