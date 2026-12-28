// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.sketch

/**
 * Pure-JVM MIME capability matcher for whiteboard image export (`commitContent` and
 * `dev.duoime.ext.v1` `acceptImageMimes`).
 */
public object SketchMimeMatcher {

    /**
     * Returns `true` when [declaredMimes] accepts [targetMime] via exact match, type wildcard
     * (e.g. image wildcard subtype), or full wildcard (case-insensitive, stripping `;parameter`
     * suffixes and ignoring empty/blank items).
     */
    public fun acceptsImageMime(declaredMimes: List<String>, targetMime: String = "image/png"): Boolean {
        val target = normalizeMime(targetMime) ?: return false
        val targetType = target.substringBefore('/')
        val typeWildcard = "$targetType/*"
        for (raw in declaredMimes) {
            val candidate = normalizeMime(raw) ?: continue
            if (candidate == target || candidate == typeWildcard || candidate == "*/*") {
                return true
            }
        }
        return false
    }

    private fun normalizeMime(raw: String): String? {
        val base = raw.substringBefore(';').trim().lowercase()
        val slash = base.indexOf('/')
        if (slash <= 0 || slash == base.lastIndex || base.indexOf('/', slash + 1) >= 0) {
            return null
        }
        val type = base.substring(0, slash).trim()
        val subtype = base.substring(slash + 1).trim()
        if (type.isEmpty() || subtype.isEmpty()) return null
        return "$type/$subtype"
    }
}
