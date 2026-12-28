// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.util

import androidx.compose.ui.text.PlatformTextStyle

internal actual fun noFontPaddingPlatformTextStyle(): PlatformTextStyle? = PlatformTextStyle(includeFontPadding = false)
