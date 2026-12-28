// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import androidx.compose.runtime.Composable

/**
 * Platform locale override type (`java.util.Locale` on Android via `actual typealias` for 100%
 * binary compatibility; BCP-47 tag wrapper on Apple/iOS).
 */
public expect class PlatformLocale

/**
 * Creates a [PlatformLocale] from a BCP-47 language tag (e.g. `"zh-CN"`, `"zh-TW"`, `"en-US"`)
 * uniformly across Android and Apple/iOS.
 */
public expect fun platformLocaleForTag(languageTag: String): PlatformLocale

internal expect fun PlatformLocale.toBcp47Tag(): String

@Composable
internal expect fun ProvidePlatformLocale(locale: PlatformLocale?, content: @Composable () -> Unit)
