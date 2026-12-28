// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.i18n

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.compositionLocalOf

/**
 * Platform-neutral BCP-47 locale tag override (e.g. `"zh-CN"`, `"zh-TW"`, `"en-US"`) active in
 * the current Compose subtree, or `null` when inheriting the host/system locale.
 */
public val LocalDuoLocaleTag: ProvidableCompositionLocal<String?> = compositionLocalOf { null }

/**
 * Provides a platform-neutral BCP-47 [localeTag] to descendants via [LocalDuoLocaleTag].
 * Blank or `"und"` tags inherit ambient localization unchanged.
 */
@Composable
public fun ProvideDuoLocaleTag(localeTag: String?, content: @Composable () -> Unit) {
    val normalized = normalizeLocaleTag(localeTag)
    if (normalized == null) {
        content()
        return
    }
    CompositionLocalProvider(
        LocalDuoLocaleTag provides normalized,
        content = content
    )
}

internal fun normalizeLocaleTag(localeTag: String?): String? {
    val trimmed = localeTag?.trim() ?: return null
    if (trimmed.isEmpty() || trimmed.equals("und", ignoreCase = true)) return null
    return trimmed
}
