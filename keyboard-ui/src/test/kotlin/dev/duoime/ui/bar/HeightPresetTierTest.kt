// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.bar

import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.LangKeyPlacement
import dev.duoime.core.model.QuickPin
import dev.duoime.core.model.ToolbarMode
import dev.duoime.ui.panel.DuoQuickDrawerMeta
import dev.duoime.ui.panel.DuoQuickDrawerState
import dev.duoime.ui.panel.HEIGHT_RESIZE_STEP
import dev.duoime.ui.panel.heightFractionFromTrackX
import dev.duoime.ui.panel.heightTrackRatio
import dev.duoime.ui.panel.quantizeHeightFraction
import dev.duoime.ui.panel.stepHeightFraction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeightPresetTierTest {

    @Test
    fun resolvesSemanticHeightTiersAcrossBroadenedFractions() {
        assertEquals(HeightPresetTier.COMPACT, resolveHeightPresetTier(0.40f))
        assertEquals(HeightPresetTier.COMPACT, resolveHeightPresetTier(0.50f))
        assertEquals(HeightPresetTier.COMPACT, resolveHeightPresetTier(0.60f))
        assertEquals(HeightPresetTier.STANDARD, resolveHeightPresetTier(0.75f))
        assertEquals(HeightPresetTier.TALL, resolveHeightPresetTier(0.90f))
        assertEquals(HeightPresetTier.TALL, resolveHeightPresetTier(1.00f))
    }

    @Test
    fun heightResizeHelpersQuantizeStepAndMapTrackCleanlyAcross40To100Percent() {
        assertEquals(0.40f, quantizeHeightFraction(0.10f), 0.0001f)
        assertEquals(1.00f, quantizeHeightFraction(1.20f), 0.0001f)
        assertEquals(0.75f, quantizeHeightFraction(Float.NaN), 0.0001f)
        assertEquals(0.73f, stepHeightFraction(0.75f, -HEIGHT_RESIZE_STEP), 0.0001f)
        assertEquals(0.77f, stepHeightFraction(0.75f, HEIGHT_RESIZE_STEP), 0.0001f)
        assertEquals(0.40f, stepHeightFraction(0.41f, -HEIGHT_RESIZE_STEP), 0.0001f)
        assertEquals(1.00f, stepHeightFraction(0.99f, HEIGHT_RESIZE_STEP), 0.0001f)

        assertEquals(0.40f, heightFractionFromTrackX(0f, 200f), 0.0001f)
        assertEquals(1.00f, heightFractionFromTrackX(200f, 200f), 0.0001f)
        assertEquals(0.70f, heightFractionFromTrackX(100f, 200f), 0.01f)
        assertEquals(0.0f, heightTrackRatio(0.40f), 0.0001f)
        assertEquals(1.0f, heightTrackRatio(1.00f), 0.0001f)

        // Padded slider track (padX = thumbRadius = 16px on 232px canvas -> trackWidth = 200px) maps 1:1 with drawn thumb
        val padX = 16f
        val canvasWidth = 232f
        val trackWidth = canvasWidth - padX * 2f
        assertEquals(0.40f, heightFractionFromTrackX(padX, canvasWidth, padX), 0.0001f)
        assertEquals(0.40f, heightFractionFromTrackX(0f, canvasWidth, padX), 0.0001f)
        val thumb75X = padX + trackWidth * heightTrackRatio(0.75f)
        assertEquals(0.75f, heightFractionFromTrackX(thumb75X, canvasWidth, padX), 0.0001f)
        assertEquals(1.00f, heightFractionFromTrackX(canvasWidth - padX, canvasWidth, padX), 0.0001f)
        assertEquals(1.00f, heightFractionFromTrackX(canvasWidth, canvasWidth, padX), 0.0001f)
    }

    @Test
    fun slimQuickDrawerOmitsIncognitoToolbarDuplicatedLangControlsAndPinnedSwapScreen() {
        val toolbarDrawer = DuoQuickDrawerState(
            activeChineseScheme = ChineseScheme.PINYIN_26,
            variant = ChineseVariant.SIMPLIFIED,
            includeNumberRow = false,
            heightFraction = 0.75f,
            isOverlayMode = false,
            canToggleLanguage = true,
            canSwapScreen = true,
            canSwitchIme = true,
            langKeyPlacement = LangKeyPlacement.TOOLBAR,
            toolbarPins = listOf(QuickPin.SCHEME_SWITCH, QuickPin.CLIPBOARD, QuickPin.SWAP_SCREEN),
            toolbarMode = ToolbarMode.FULL
        )
        val toolbarActions = DuoQuickDrawerMeta.visibleActions(toolbarDrawer)
        assertFalse(KeyAction.ToggleIncognito in toolbarActions)
        assertFalse(KeyAction.ToggleLanguage in toolbarActions)
        assertFalse(KeyAction.SwitchVariant in toolbarActions)
        assertFalse(KeyAction.SwapScreen in toolbarActions)
        assertTrue(toolbarActions.any { it is KeyAction.SetHeightFraction })
        assertTrue(KeyAction.ToggleNumberRow in toolbarActions)
        assertTrue(KeyAction.OpenPanel(KeyboardPanel.SKETCH) in toolbarActions)
        assertTrue(KeyAction.SwitchIme in toolbarActions)

        // When SKETCH is pinned on FULL toolbar, drawer omits redundant Sketch tile
        val pinnedSketchActions = DuoQuickDrawerMeta.visibleActions(
            toolbarDrawer.copy(toolbarPins = listOf(QuickPin.SKETCH, QuickPin.SWAP_SCREEN))
        )
        assertFalse(KeyAction.OpenPanel(KeyboardPanel.SKETCH) in pinnedSketchActions)

        // When SWAP_SCREEN is NOT pinned (or toolbarMode != FULL), drawer surfaces SwapScreen
        val unpinnedSwapActions = DuoQuickDrawerMeta.visibleActions(
            toolbarDrawer.copy(toolbarPins = listOf(QuickPin.CLIPBOARD))
        )
        assertTrue(KeyAction.SwapScreen in unpinnedSwapActions)

        // GRID placement restores ToggleLanguage + Scheme + Variant; HOST restores Scheme + Variant only
        val gridActions = DuoQuickDrawerMeta.visibleActions(
            toolbarDrawer.copy(langKeyPlacement = LangKeyPlacement.GRID)
        )
        assertTrue(KeyAction.ToggleLanguage in gridActions)
        assertTrue(KeyAction.SwitchVariant in gridActions)
        assertTrue(gridActions.any { it is KeyAction.SelectChineseScheme })

        val hostActions = DuoQuickDrawerMeta.visibleActions(
            toolbarDrawer.copy(langKeyPlacement = LangKeyPlacement.HOST)
        )
        assertFalse(KeyAction.ToggleLanguage in hostActions)
        assertTrue(KeyAction.SwitchVariant in hostActions)
        assertTrue(hostActions.any { it is KeyAction.SelectChineseScheme })
    }
}
