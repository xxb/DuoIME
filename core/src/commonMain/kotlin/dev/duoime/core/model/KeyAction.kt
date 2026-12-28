// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.model

import dev.duoime.core.sketch.SketchExportTarget
import dev.duoime.core.sketch.SketchMode

/**
 * Semantic actions emitted by keyboard views and toolbars to the input controller.
 */
public sealed interface KeyAction {
    public data class Text(val text: String) : KeyAction

    public data class Code(val keyCode: Int, val metaState: Int = 0) : KeyAction

    public data class Engine(val keysym: Int, val mask: Int = 0) : KeyAction

    public data class Custom(val id: String) : KeyAction

    public data object Backspace : KeyAction

    public data object Enter : KeyAction

    public data object Newline : KeyAction

    public data object Space : KeyAction

    /** Retained for binary compatibility; built-in layouts use horizontal spacebar cursor scrubbing. */
    public data object ToggleCursorPad : KeyAction

    public data object Shift : KeyAction

    public data class SwitchMode(val targetMode: InputMode) : KeyAction

    public data object ToggleLanguage : KeyAction

    /** Enters temporary one-shot English 26-key input from Chinese T9, auto-returning on word boundary. */
    public data object EnterOneShotEnglish : KeyAction

    public data class SelectChineseScheme(val scheme: ChineseScheme) : KeyAction

    public data class OpenPanel(val panel: KeyboardPanel, val tab: SymbolTabId? = null) : KeyAction

    public data object ClosePanel : KeyAction

    public data object TogglePanelLock : KeyAction

    public data object ClearPreedit : KeyAction

    public data object ToggleCandidateExpand : KeyAction

    public data object CollapseCandidates : KeyAction

    public data class SelectSyllable(val index: Int) : KeyAction

    public data class UnlockSyllablesFrom(val fromIndex: Int) : KeyAction

    public data object ToggleDrawer : KeyAction

    public data object ToggleIncognito : KeyAction

    public data object ToggleNumberRow : KeyAction

    public data object ToggleReverseFlick : KeyAction

    public data object ToggleHostAccessoryBar : KeyAction

    public data object ToggleHaptic : KeyAction

    public data object ToggleSound : KeyAction

    public data class SelectSymbolTab(val tab: SymbolTabId) : KeyAction

    public data class CommitPanelSymbol(val text: String, val keepOpen: Boolean = false) : KeyAction

    public data class CommitClipboardEntry(val id: String, val text: String, val keepOpen: Boolean = false) : KeyAction

    public data object PasteLatestClipboard : KeyAction

    public data class ToggleClipboardPin(val id: String) : KeyAction

    public data class DeleteClipboardEntry(val id: String) : KeyAction

    public data class ClearClipboard(val includePinned: Boolean = false) : KeyAction

    public data object SwitchVariant : KeyAction

    public data object SwapScreen : KeyAction

    public data object CycleHeight : KeyAction

    public data class SetHeightFraction(val fraction: Float, val persist: Boolean = true) : KeyAction

    public data object ToggleToolbar : KeyAction

    public data object SwitchIme : KeyAction

    public data object Dismiss : KeyAction

    public data class SetSketchMode(val mode: SketchMode) : KeyAction

    public data class ToggleSketchExpand(val expanded: Boolean? = null) : KeyAction

    public data class RequestSketchExport(val target: SketchExportTarget) : KeyAction

    public data object PasteSketchBackground : KeyAction

    public data object PickSketchBackground : KeyAction
}
