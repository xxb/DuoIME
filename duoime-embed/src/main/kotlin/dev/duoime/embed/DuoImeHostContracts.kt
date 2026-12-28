// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import androidx.compose.runtime.Immutable
import dev.duoime.core.model.CandidatePaging
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.core.model.LangKeyPlacement
import dev.duoime.core.model.QuickPin
import dev.duoime.core.model.SymbolTabId
import dev.duoime.core.model.ToolbarMode
import dev.duoime.core.protocol.ExtensionToolbarButton
import dev.duoime.core.sketch.SketchExportTarget
import dev.duoime.core.sketch.SketchShapeKind
import dev.duoime.core.voice.VoicePanelState
import dev.duoime.core.voice.VoiceUiAction
import dev.duoime.ui.sketch.DuoSketchPalette
import dev.duoime.ui.sketch.SketchHostAction
import dev.duoime.ui.sketch.toSketchPalette
import dev.duoime.ui.theme.DuoColorTokens
import dev.duoime.ui.theme.DuoDefaultDimensions
import dev.duoime.ui.theme.DuoDimensionTokens
import dev.duoime.ui.theme.DuoThemePreset
import java.util.Locale

/**
 * Declarative behavioral, visual, and chrome policy supplied by an IME or embedded Compose host.
 *
 * [themePreset] controls behavioral defaults (such as E-Ink animation-off and paged candidates) as
 * well as fallback visual tokens when [colors], [dimensions], or [sketchPalette] are `null`.
 * Setting [hostOwnsHeight] to `true` delegates container sizing strictly to the host layout, hiding
 * [QuickPin.HEIGHT] / height controls and ignoring controller `heightFraction` changes.
 * Supplying a non-null [uiLocale] wraps `DuoImeKeyboard` via `ProvideDuoLocale` so embedded hosts
 * with in-app language selectors stay 100% locale-consistent regardless of Android system locale;
 * `null` inherits the ambient host/OS configuration.
 */
@Immutable
public data class ChromePolicy(
    public val toolbarMode: ToolbarMode = ToolbarMode.FULL,
    public val pins: List<QuickPin> = EMBED_DEFAULT_PINS,
    public val langKeyPlacement: LangKeyPlacement = LangKeyPlacement.TOOLBAR,
    public val candidatePaging: CandidatePaging? = null,
    public val themePreset: DuoThemePreset = DuoThemePreset.DARK,
    public val initialSymbolTab: SymbolTabId = SymbolTabId.COMMON,
    public val colors: DuoColorTokens? = null,
    public val dimensions: DuoDimensionTokens? = null,
    public val sketchPalette: DuoSketchPalette? = null,
    public val hostOwnsHeight: Boolean = false,
    public val einkKeycapStampMs: Long? = null,
    public val uiLocale: Locale? = null,
    public val compactHardwareStrip: Boolean = false
) {
    /**
     * Resolves effective candidate browsing style:
     * explicit [candidatePaging] > editor [derivedOverride] > `PAGED` on [DuoThemePreset.EINK]
     * else `SCROLL`.
     */
    public fun resolvedCandidatePaging(derivedOverride: CandidatePaging?): CandidatePaging = candidatePaging
        ?: derivedOverride
        ?: if (compactHardwareStrip || themePreset.defaultPagedCandidates) {
            CandidatePaging.PAGED
        } else {
            CandidatePaging.SCROLL
        }

    /**
     * Resolves effective E-Ink minimum-visible keycap stamp duration in milliseconds: enabled
     * (`einkKeycapStampMs` override > [prefMs], default `260 ms`) strictly when [themePreset] is
     * [DuoThemePreset.EINK], and `0L` under `DARK`/`LIGHT`.
     */
    public fun resolvedEinkKeycapStampMs(prefMs: Long = KeyboardPrefs.DEFAULT_EINK_KEYCAP_STAMP_MS): Long =
        if (themePreset == DuoThemePreset.EINK) {
            KeyboardPrefs.clampEinkKeycapStampMs(einkKeycapStampMs ?: prefMs)
        } else {
            0L
        }

    public fun resolvedColors(): DuoColorTokens = colors ?: themePreset.toColorTokens()

    public fun resolvedDimensions(): DuoDimensionTokens = dimensions ?: DuoDefaultDimensions

    public fun resolvedSketchPalette(): DuoSketchPalette = sketchPalette ?: themePreset.toSketchPalette()

    public fun resolvedPins(): List<QuickPin> = if (hostOwnsHeight || compactHardwareStrip) {
        pins.filterNot { it == QuickPin.HEIGHT }
    } else {
        pins
    }

    /**
     * Returns the normalized BCP-47 language tag for [uiLocale], or `null` when unset or
     * undetermined (`"und"`), so shared cross-platform code can inspect locale intent without
     * coupling directly to `java.util.Locale`.
     */
    public fun effectiveLocaleTag(): String? =
        uiLocale?.toLanguageTag()?.trim()?.takeIf { it.isNotEmpty() && !it.equals("und", ignoreCase = true) }

    public companion object {
        public val EMBED_DEFAULT_PINS: List<QuickPin> = listOf(QuickPin.SCHEME_SWITCH)
        public val APP_DEFAULT_PINS: List<QuickPin> = listOf(
            QuickPin.SKETCH,
            QuickPin.VOICE,
            QuickPin.SCHEME_SWITCH,
            QuickPin.CLIPBOARD,
            QuickPin.SWAP_SCREEN
        )

        public val EMBED_DEFAULT: ChromePolicy = ChromePolicy(pins = EMBED_DEFAULT_PINS)
        public val APP_DEFAULT: ChromePolicy = ChromePolicy(pins = APP_DEFAULT_PINS)
    }
}

/**
 * Capability-driven host action callbacks wired into `DuoToolbar`, `DuoQuickDrawer`, and
 * `DuoSketchPanel`.
 *
 * A `null` callback strictly hides the corresponding button in BOTH `DuoToolbar` and
 * `DuoQuickDrawer` so embedded apps never display dead system-IME controls. Setting
 * [sketchInputEnabled] to `false` gates whiteboard touch input inside `DuoImeKeyboard` for
 * single-active-editor isolation while keeping the internal handwriting scratchpad interactive.
 */
@Immutable
public data class HostChrome(
    public val onSwapScreen: (() -> Unit)? = null,
    public val onSwitchIme: (() -> Unit)? = null,
    public val onDismiss: (() -> Unit)? = null,
    public val onExtensionButton: ((ExtensionToolbarButton) -> Unit)? = null,
    public val onExtensionButtonLongPress: ((ExtensionToolbarButton) -> Unit)? = null,
    public val canUseClipboard: Boolean = false,
    public val onOpenSettings: (() -> Unit)? = null,
    public val onRequestSketchExport: ((SketchExportTarget) -> Unit)? = null,
    public val onPasteSketchBackground: (() -> Unit)? = null,
    public val onPickSketchBackground: (() -> Unit)? = null,
    public val canCommitSketchImage: Boolean = false,
    public val allowSketchSendFallback: Boolean = false,
    public val voiceState: VoicePanelState = VoicePanelState.UNAVAILABLE,
    public val onVoiceEvent: ((VoiceUiAction) -> Unit)? = null,
    public val sketchHostActions: List<SketchHostAction> = emptyList(),
    public val onSketchShapeSnapped: ((SketchShapeKind) -> Unit)? = null,
    public val onExportSketchPngBytes: ((ByteArray) -> Unit)? = null,
    public val sketchInputEnabled: Boolean = true,
    public val hapticEnabled: Boolean = true,
    public val onToggleHaptic: (() -> Unit)? = null,
    public val soundEnabled: Boolean = false,
    public val onToggleSound: (() -> Unit)? = null
) {
    public val canSwapScreen: Boolean get() = onSwapScreen != null
    public val canSwitchIme: Boolean get() = onSwitchIme != null
    public val showDismiss: Boolean get() = onDismiss != null
    public val canUseVoice: Boolean get() = onVoiceEvent != null && voiceState.available
    public val canToggleHaptic: Boolean get() = onToggleHaptic != null
    public val canToggleSound: Boolean get() = onToggleSound != null

    public companion object {
        public val NONE: HostChrome = HostChrome()
    }
}
