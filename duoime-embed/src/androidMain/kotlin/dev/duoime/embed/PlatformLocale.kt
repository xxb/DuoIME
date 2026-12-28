// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import androidx.compose.runtime.Composable
import dev.duoime.ui.i18n.ProvideDuoLocale

public actual typealias PlatformLocale = java.util.Locale

internal actual fun PlatformLocale.toBcp47Tag(): String = toLanguageTag()

@Composable
internal actual fun ProvidePlatformLocale(locale: PlatformLocale?, content: @Composable () -> Unit) {
    ProvideDuoLocale(locale = locale, content = content)
}
