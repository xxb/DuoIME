// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.SessionState

internal sealed interface PendingPostureScheme {
    data object None : PendingPostureScheme

    data class Apply(val scheme: ChineseScheme?) : PendingPostureScheme
}

/**
 * Tracks the active host posture key and its effective [ChineseScheme] override strictly outside
 * [dev.duoime.core.model.KeyboardPrefs] so posture switches never leak into global preferences and
 * mid-word posture flips wait safely until composition finishes.
 */
internal class PostureSchemeTracker(
    initialPostureKey: String? = null,
    initialPostureScheme: ChineseScheme? = null
) {
    var activePostureKey: String? = normalizePostureKey(initialPostureKey)
        private set

    var activeOverride: ChineseScheme? = if (activePostureKey != null) initialPostureScheme else null
        private set

    var pending: PendingPostureScheme = PendingPostureScheme.None
        private set

    fun onPostureChanged(
        rawKey: String?,
        rememberedScheme: ChineseScheme?,
        globalScheme: ChineseScheme,
        isComposing: Boolean
    ): Boolean {
        val normalizedKey = normalizePostureKey(rawKey)
        val targetOverride = if (normalizedKey != null) rememberedScheme else null
        val currentEffective = activeOverride ?: globalScheme
        val targetEffective = targetOverride ?: globalScheme
        val keyChanged = activePostureKey != normalizedKey
        activePostureKey = normalizedKey
        if (isComposing && targetEffective != currentEffective) {
            pending = PendingPostureScheme.Apply(targetOverride)
            return keyChanged
        }
        val overrideChanged = activeOverride != targetOverride
        activeOverride = targetOverride
        pending = PendingPostureScheme.None
        return keyChanged || overrideChanged
    }

    fun applyPendingIfIdle(isComposing: Boolean): Boolean {
        if (isComposing) return false
        val applyPending = pending as? PendingPostureScheme.Apply ?: return false
        pending = PendingPostureScheme.None
        val changed = activeOverride != applyPending.scheme
        activeOverride = applyPending.scheme
        return changed
    }

    fun onExplicitUserSchemeSelected(scheme: ChineseScheme): String? {
        pending = PendingPostureScheme.None
        val key = activePostureKey
        if (key == null) {
            activeOverride = null
            return null
        }
        activeOverride = scheme
        return key
    }

    companion object {
        fun normalizePostureKey(rawKey: String?): String? = rawKey?.trim()?.takeIf { it.isNotEmpty() }
    }
}

internal fun resolveExplicitChineseSchemeCommand(
    command: NavCommand,
    currentEffectiveScheme: ChineseScheme
): ChineseScheme? = when (command) {
    is NavCommand.SelectChineseScheme -> command.scheme
    is NavCommand.CycleChineseScheme -> {
        val entries = ChineseScheme.entries
        entries[(currentEffectiveScheme.ordinal + 1) % entries.size]
    }
    else -> null
}

internal fun resetT9PageSessionAfterComposing(
    session: SessionState,
    wasComposing: Boolean,
    isComposingNow: Boolean
): SessionState? = if (wasComposing && !isComposingNow && session.t9SymbolRailPage != 0) {
    session.copy(t9SymbolRailPage = 0)
} else {
    null
}
