// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.InputSink

internal actual fun InputSink.asSelectionSyncableOrNull(): SelectionSyncableSink? {
    val sink = this as? EmbedInputConnectionSink ?: return null
    return object : SelectionSyncableSink {
        override val hasActiveComposing: Boolean
            get() = sink.hasActiveComposing

        override fun syncExternalSelection(isComposing: Boolean): Boolean = sink.syncExternalSelection(isComposing)

        override fun finishComposingOnDisconnect() {
            sink.finishComposingOnDisconnect()
        }
    }
}
