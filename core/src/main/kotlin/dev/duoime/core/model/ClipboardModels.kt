// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.model

/**
 * Single offline clipboard history entry stored locally on-device.
 */
public data class ClipboardEntry(
    val id: String,
    val text: String,
    val pinned: Boolean = false,
    val createdAtMillis: Long = 0L,
    val updatedAtMillis: Long = createdAtMillis
)

/**
 * Active reason why automatic clipboard recording is paused (highest precedence first:
 * [DISABLED] > [PASSWORD_FIELD] > [INCOGNITO] > [NONE]).
 */
public enum class ClipboardPauseReason {
    NONE,
    DISABLED,
    INCOGNITO,
    PASSWORD_FIELD
}

/**
 * Immutable clipboard UI snapshot surfaced to `:keyboard-ui`.
 */
public data class ClipboardState(
    val entries: List<ClipboardEntry> = emptyList(),
    val recordingEnabled: Boolean = true,
    val pauseReason: ClipboardPauseReason = ClipboardPauseReason.NONE
) {
    val isPaused: Boolean
        get() = pauseReason != ClipboardPauseReason.NONE

    val pinnedCount: Int
        get() = entries.count { it.pinned }

    val unpinnedCount: Int
        get() = entries.count { !it.pinned }
}
