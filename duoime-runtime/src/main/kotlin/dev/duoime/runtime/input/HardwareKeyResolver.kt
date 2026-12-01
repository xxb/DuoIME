// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.input

import android.view.KeyEvent
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.sketch.SketchMode

/**
 * Priority-ordered action resolved for hardware `KEYCODE_BACK`: collapses expanded candidate grid,
 * closes quick drawer, closes secondary panels (such as `SKETCH`, `SYMBOL`, `CLIPBOARD`, `VOICE`),
 * and finally dismisses an active overlay before passing through to the host.
 */
public enum class BackKeyAction {
    COLLAPSE_CANDIDATES,
    CLOSE_DRAWER,
    CLOSE_PANEL,
    DISMISS_OVERLAY,
    PASS_THROUGH
}

/**
 * Snapshot of active keyboard chrome state evaluated by [HardwareKeyResolver.resolveBackKeyAction].
 */
public data class HardwareBackKeyState(
    public val candidatesExpanded: Boolean = false,
    public val overlayShowing: Boolean = false,
    public val drawerOpen: Boolean = false,
    public val activePanel: KeyboardPanel = KeyboardPanel.PRIMARY,
    public val forcedPanel: KeyboardPanel? = null
)

/**
 * Snapshot of composition and candidate paging state evaluated by
 * [HardwareKeyResolver.resolveCandidatePageDirection].
 */
public data class HardwareCandidatePagingState(
    public val isComposing: Boolean,
    public val activePanel: KeyboardPanel = KeyboardPanel.PRIMARY,
    public val hasPrevPage: Boolean = true,
    public val hasNextPage: Boolean = true,
    public val sketchMode: SketchMode = SketchMode.HANDWRITING
)

/**
 * Pure-JVM hardware key resolvers for `KEYCODE_BACK` dismissal priority and handheld shoulder
 * (`L1`/`R1`) / `PageUp`/`PageDown` candidate paging.
 */
public object HardwareKeyResolver {
    public fun resolveBackKeyAction(keyCode: Int, state: HardwareBackKeyState): BackKeyAction {
        if (keyCode != KeyEvent.KEYCODE_BACK) return BackKeyAction.PASS_THROUGH
        val basePanel = state.forcedPanel ?: KeyboardPanel.PRIMARY
        return when {
            state.candidatesExpanded -> BackKeyAction.COLLAPSE_CANDIDATES
            state.drawerOpen -> BackKeyAction.CLOSE_DRAWER
            state.activePanel != basePanel -> BackKeyAction.CLOSE_PANEL
            state.overlayShowing -> BackKeyAction.DISMISS_OVERLAY
            else -> BackKeyAction.PASS_THROUGH
        }
    }

    /**
     * Resolves hardware candidate paging direction (`true` = next page, `false` = previous page,
     * `null` = pass through) for `L1`/`R1` and `PageUp`/`PageDown`, active ONLY while composing
     * with a visible candidate bar and only when a page exists in the requested direction.
     */
    public fun resolveCandidatePageDirection(keyCode: Int, state: HardwareCandidatePagingState): Boolean? {
        val suppressedPanel = state.activePanel == KeyboardPanel.SYMBOL ||
            state.activePanel == KeyboardPanel.CLIPBOARD ||
            state.activePanel == KeyboardPanel.VOICE ||
            (state.activePanel == KeyboardPanel.SKETCH && state.sketchMode == SketchMode.WHITEBOARD)
        if (!state.isComposing || suppressedPanel) return null
        return when (keyCode) {
            KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_PAGE_UP -> if (state.hasPrevPage) false else null
            KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_PAGE_DOWN -> if (state.hasNextPage) true else null
            else -> null
        }
    }
}
