// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import androidx.compose.runtime.Immutable
import dev.duoime.core.model.CandidatePaging
import dev.duoime.core.model.LangKeyPlacement
import dev.duoime.core.model.QuickPin
import dev.duoime.core.model.SymbolTabId
import dev.duoime.core.model.ToolbarMode
import dev.duoime.core.protocol.ExtensionToolbarButton
import dev.duoime.core.sketch.SketchExportTarget
import dev.duoime.core.voice.VoicePanelState
import dev.duoime.core.voice.VoiceUiAction
import dev.duoime.ui.sketch.DuoSketchPalette
import dev.duoime.ui.sketch.toSketchPalette
import dev.duoime.ui.theme.DuoColorTokens
import dev.duoime.ui.theme.DuoDefaultDimensions
import dev.duoime.ui.theme.DuoDimensionTokens
import dev.duoime.ui.theme.DuoThemePreset

/**
 * Declarative behavioral, visual, and chrome policy supplied by an IME or embedded Compose host.
 *
 * [themePreset] controls behavioral defaults (such as E-Ink animation-off and paged candidates) as
 * well as fallback visual tokens when [colors], [dimensions], or [sketchPalette] are `null`.
 * Setting [hostOwnsHeight] to `true` delegates container sizing strictly to the host layout, hiding
 * [QuickPin.HEIGHT] / height controls and ignoring controller `heightFraction` changes.
 */
@Immutable
data class ChromePolicy(
    val toolbarMode: ToolbarMode = ToolbarMode.FULL,
    val pins: List<QuickPin> = EMBED_DEFAULT_PINS,
    val langKeyPlacement: LangKeyPlacement = LangKeyPlacement.TOOLBAR,
    val candidatePaging: CandidatePaging? = null,
    val themePreset: DuoThemePreset = DuoThemePreset.DARK,
    val initialSymbolTab: SymbolTabId = SymbolTabId.COMMON,
    val colors: DuoColorTokens? = null,
    val dimensions: DuoDimensionTokens? = null,
    val sketchPalette: DuoSketchPalette? = null,
    val hostOwnsHeight: Boolean = false
) {
    /**
     * Resolves effective candidate browsing style:
     * explicit [candidatePaging] > editor [derivedOverride] > `PAGED` on [DuoThemePreset.EINK]
     * else `SCROLL`.
     */
    fun resolvedCandidatePaging(derivedOverride: CandidatePaging?): CandidatePaging = candidatePaging
        ?: derivedOverride
        ?: if (themePreset.defaultPagedCandidates) CandidatePaging.PAGED else CandidatePaging.SCROLL

    fun resolvedColors(): DuoColorTokens = colors ?: themePreset.toColorTokens()

    fun resolvedDimensions(): DuoDimensionTokens = dimensions ?: DuoDefaultDimensions

    fun resolvedSketchPalette(): DuoSketchPalette = sketchPalette ?: themePreset.toSketchPalette()

    fun resolvedPins(): List<QuickPin> = if (hostOwnsHeight) {
        pins.filterNot { it == QuickPin.HEIGHT }
    } else {
        pins
    }

    companion object {
        val EMBED_DEFAULT_PINS: List<QuickPin> = listOf(QuickPin.SCHEME_SWITCH)
        val APP_DEFAULT_PINS: List<QuickPin> = listOf(
            QuickPin.SKETCH,
            QuickPin.VOICE,
            QuickPin.SCHEME_SWITCH,
            QuickPin.CLIPBOARD,
            QuickPin.SWAP_SCREEN
        )

        val EMBED_DEFAULT: ChromePolicy = ChromePolicy(pins = EMBED_DEFAULT_PINS)
        val APP_DEFAULT: ChromePolicy = ChromePolicy(pins = APP_DEFAULT_PINS)
    }
}

/**
 * Capability-driven host action callbacks wired into `DuoToolbar` and `DuoQuickDrawer`.
 *
 * A `null` callback strictly hides the corresponding button in BOTH `DuoToolbar` and
 * `DuoQuickDrawer` so embedded apps never display dead system-IME controls.
 */
@Immutable
data class HostChrome(
    val onSwapScreen: (() -> Unit)? = null,
    val onSwitchIme: (() -> Unit)? = null,
    val onDismiss: (() -> Unit)? = null,
    val onExtensionButton: ((ExtensionToolbarButton) -> Unit)? = null,
    val canUseClipboard: Boolean = false,
    val onOpenSettings: (() -> Unit)? = null,
    val onRequestSketchExport: ((SketchExportTarget) -> Unit)? = null,
    val onPasteSketchBackground: (() -> Unit)? = null,
    val onPickSketchBackground: (() -> Unit)? = null,
    val canCommitSketchImage: Boolean = false,
    val allowSketchSendFallback: Boolean = false,
    val voiceState: VoicePanelState = VoicePanelState.UNAVAILABLE,
    val onVoiceEvent: ((VoiceUiAction) -> Unit)? = null
) {
    val canSwapScreen: Boolean get() = onSwapScreen != null
    val canSwitchIme: Boolean get() = onSwitchIme != null
    val showDismiss: Boolean get() = onDismiss != null
    val canUseVoice: Boolean get() = onVoiceEvent != null && voiceState.available

    companion object {
        val NONE: HostChrome = HostChrome()
    }
}
