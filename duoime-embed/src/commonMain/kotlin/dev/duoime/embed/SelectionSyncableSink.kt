// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.InputSink

internal interface SelectionSyncableSink {
    val hasActiveComposing: Boolean
    fun syncExternalSelection(isComposing: Boolean): Boolean
    fun finishComposingOnDisconnect()
}

internal expect fun InputSink.asSelectionSyncableOrNull(): SelectionSyncableSink?
