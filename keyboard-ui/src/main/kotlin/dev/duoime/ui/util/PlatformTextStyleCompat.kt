// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.util

import androidx.compose.ui.text.PlatformTextStyle

/**
 * Platform seam for disabling Android font padding (`includeFontPadding = false`) without
 * leaking Android-only `PlatformTextStyle` constructor parameters into shared composables.
 */
internal fun noFontPaddingPlatformTextStyle(): PlatformTextStyle? = PlatformTextStyle(includeFontPadding = false)
