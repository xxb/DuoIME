// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import androidx.compose.runtime.Composable

@Composable
internal actual fun rememberKeyGridAccessibilityEnabled(override: Boolean?): Boolean = override ?: false
