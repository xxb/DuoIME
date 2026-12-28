// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import androidx.compose.runtime.Composable
import dev.duoime.ui.i18n.ProvideDuoLocaleTag

public actual class PlatformLocale internal constructor(
    internal val languageTag: String
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is PlatformLocale && languageTag == other.languageTag)

    override fun hashCode(): Int = languageTag.hashCode()

    override fun toString(): String = "PlatformLocale($languageTag)"
}

public actual fun platformLocaleForTag(languageTag: String): PlatformLocale = PlatformLocale(languageTag.trim())

internal actual fun PlatformLocale.toBcp47Tag(): String = languageTag

@Composable
internal actual fun ProvidePlatformLocale(locale: PlatformLocale?, content: @Composable () -> Unit) {
    ProvideDuoLocaleTag(localeTag = locale?.toBcp47Tag(), content = content)
}
