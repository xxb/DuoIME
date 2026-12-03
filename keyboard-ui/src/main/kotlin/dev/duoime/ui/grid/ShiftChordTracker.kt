// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.layout.KeySpec
import dev.duoime.core.model.KeyAction

/**
 * Grid-side tracker coordinating hold-to-shift chording while Shift is pressed:
 * - Tracks an active Shift touch (`pointerId`) until lift, cancel, or grid reset.
 * - Marks `chordUsed = true` as soon as any other key touches down while Shift is held.
 * - Upgrades lowercase letter [KeySpec] captures at touch-down when Shift was pressed so fast
 *   chords commit uppercase even before the shifted layout recomposes, without affecting flick/long
 *   press semantics.
 */
internal class ShiftChordTracker {
    var activeShiftPointerId: Long? = null
        private set

    var chordUsed: Boolean = false
        private set

    val isShiftHeldOnGrid: Boolean
        get() = activeShiftPointerId != null

    fun onShiftPointerDown(pointerId: Long) {
        activeShiftPointerId = pointerId
        chordUsed = false
    }

    fun onOtherKeyPointerDown() {
        if (activeShiftPointerId != null) {
            chordUsed = true
        }
    }

    /**
     * Releases [pointerId] if it is the active Shift touch and returns whether any other key was
     * touched during the hold (`chordUsed`), or `null` if [pointerId] is not Shift.
     */
    fun onShiftPointerUp(pointerId: Long): Boolean? {
        if (activeShiftPointerId != pointerId) return null
        val used = chordUsed
        activeShiftPointerId = null
        chordUsed = false
        return used
    }

    fun onShiftPointerCancel(pointerId: Long): Boolean {
        if (activeShiftPointerId != pointerId) return false
        activeShiftPointerId = null
        chordUsed = false
        return true
    }

    fun cancelAll(): Boolean {
        if (activeShiftPointerId == null) return false
        activeShiftPointerId = null
        chordUsed = false
        return true
    }

    fun resolveKeyForTouchDown(key: KeySpec): KeySpec {
        if (!isShiftHeldOnGrid) return key
        if (!key.id.startsWith(LETTER_KEY_ID_PREFIX) || key.id.length != LETTER_KEY_ID_LENGTH) return key
        val baseChar = key.id[LETTER_KEY_CHAR_INDEX]
        if (baseChar !in 'a'..'z' || key.label != baseChar.toString()) return key
        val upper = baseChar.uppercaseChar().toString()
        val lower = baseChar.toString()
        val flippedTertiaryAction = if (key.action is KeyAction.Text || key.tertiaryAction is KeyAction.Text) {
            KeyAction.Text(lower)
        } else {
            KeyAction.Engine(keysym = KeyCodes.keysymForChar(baseChar))
        }
        return key.copy(
            label = upper,
            action = KeyAction.Text(upper),
            tertiaryLabel = lower,
            tertiaryAction = flippedTertiaryAction
        )
    }

    private companion object {
        private const val LETTER_KEY_ID_PREFIX = "key_"
        private const val LETTER_KEY_ID_LENGTH = 5
        private const val LETTER_KEY_CHAR_INDEX = 4
    }
}
