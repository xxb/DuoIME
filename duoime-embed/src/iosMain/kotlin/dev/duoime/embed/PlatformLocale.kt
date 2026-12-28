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

public actual fun platformLocaleForTag(languageTag: String): PlatformLocale =
    PlatformLocale(canonicalizeBcp47Tag(languageTag))

internal actual fun PlatformLocale.toBcp47Tag(): String = languageTag

@Composable
internal actual fun ProvidePlatformLocale(locale: PlatformLocale?, content: @Composable () -> Unit) {
    ProvideDuoLocaleTag(localeTag = locale?.toBcp47Tag(), content = content)
}

/**
 * Canonicalizes BCP-47 subtag casing (`language` lowercase, 4-letter `Script` Titlecase,
 * 2-letter `REGION` uppercase) so inputs like `"ZH-cn"` or `"zh_hant_tw"` match Android
 * `Locale.forLanguageTag(...).toLanguageTag()` (`"zh-CN"`, `"zh-Hant-TW"`).
 */
private fun canonicalizeBcp47Tag(raw: String): String {
    val cleaned = raw.trim().replace('_', '-')
    if (cleaned.isEmpty()) return "und"
    val parts = cleaned.split('-').filter { it.isNotEmpty() }
    if (parts.isEmpty()) return "und"
    return parts.mapIndexed { idx, part ->
        when {
            idx == 0 -> asciiLowercase(part)
            part.length == 4 && part.all { it in 'A'..'Z' || it in 'a'..'z' } ->
                asciiUppercase(part.substring(0, 1)) + asciiLowercase(part.substring(1))
            part.length == 2 && part.all { it in 'A'..'Z' || it in 'a'..'z' } ->
                asciiUppercase(part)
            else -> asciiLowercase(part)
        }
    }.joinToString("-")
}
