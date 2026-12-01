// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.settings

import androidx.compose.runtime.Composable

/**
 * `offline` flavor bridge for handwriting settings: strictly zero network download UI or
 * dependencies.
 */
internal object HandwritingFlavorBridge {
    @Composable
    fun OnlineHandwritingDownloadSection(isWorkspaceBusy: Boolean) = Unit
}
