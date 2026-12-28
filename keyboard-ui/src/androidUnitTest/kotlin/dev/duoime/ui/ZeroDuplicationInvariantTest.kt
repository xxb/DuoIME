// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui

import dev.duoime.core.layout.BuiltInLayouts
import dev.duoime.core.layout.LayoutSpec
import dev.duoime.core.model.CandidateItem
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.DerivedKeyboardState
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.core.model.LangKeyPlacement
import dev.duoime.core.model.Language
import dev.duoime.core.model.QuickPin
import dev.duoime.core.model.SessionState
import dev.duoime.core.model.ToolbarMode
import dev.duoime.core.model.allowsNewline
import dev.duoime.core.model.deriveKeyboardState
import dev.duoime.core.model.resolveEffectiveLangKeyPlacement
import dev.duoime.core.model.toInputConstraints
import dev.duoime.core.protocol.ExtensionActionType
import dev.duoime.core.protocol.ExtensionToolbarButton
import dev.duoime.core.sketch.SketchMode
import dev.duoime.ui.bar.CandidateBarMeta
import dev.duoime.ui.bar.DEFAULT_TOOLBAR_PINS
import dev.duoime.ui.bar.DuoToolbarMeta
import dev.duoime.ui.bar.SplitCandidateHeaderMeta
import dev.duoime.ui.bar.VOICE_ENTRY_META_ACTION
import dev.duoime.ui.panel.DuoCandidatePanelMeta
import dev.duoime.ui.panel.DuoClipboardPanelMeta
import dev.duoime.ui.panel.DuoQuickDrawerMeta
import dev.duoime.ui.panel.DuoSymbolPanelMeta
import dev.duoime.ui.sketch.DuoSketchCallbacks
import dev.duoime.ui.sketch.DuoSketchPanelMeta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exhaustive pure-JVM verification of DuoIME's Zero-Duplication Invariant across all
 * `(Language × ChineseScheme × KeyboardPanel × FieldKind × LangKeyPlacement × isComposing ×
 * drawerOpen × toolbarPins × capability flags)` combinations using the shared
 * [DuoKeyboardSurfaceState.toToolbarState] and [DuoKeyboardSurfaceState.toQuickDrawerState]
 * production mappings.
 */
class ZeroDuplicationInvariantTest {

    private enum class NavBucket {
        TOGGLE_LANGUAGE,
        OPEN_SYMBOL,
        OPEN_NUMBER,
        OPEN_CLIPBOARD,
        OPEN_SKETCH,
        OPEN_VOICE,
        PASTE_LATEST_CLIPBOARD,
        SWITCH_VARIANT,
        SCHEME_SWITCH,
        TOGGLE_DRAWER,
        ADJUST_HEIGHT,
        TOGGLE_NUMBER_ROW,
        TOGGLE_REVERSE_FLICK,
        TOGGLE_HOST_ACCESSORY_BAR,
        TOGGLE_HAPTIC,
        TOGGLE_SOUND,
        TOGGLE_INCOGNITO,
        SWAP_SCREEN,
        SWITCH_IME,
        DISMISS
    }

    private data class HostCapabilities(
        val canSwapScreen: Boolean,
        val canSwitchIme: Boolean,
        val showDismiss: Boolean,
        val canUseClipboard: Boolean,
        val canUseVoice: Boolean
    )

    @Test
    fun noNavigationActionIsDuplicatedAcrossAllOrthogonalStatePinAndCapabilityCombinations() {
        val pinConfigs: List<List<QuickPin>> = buildList {
            add(emptyList())
            add(DEFAULT_TOOLBAR_PINS)
            add(QuickPin.entries)
            for (pin in QuickPin.entries) {
                add(listOf(pin))
            }
        }
        val capabilityCombos: List<HostCapabilities> = buildList {
            for (canSwap in listOf(false, true)) {
                for (canSwitchIme in listOf(false, true)) {
                    for (showDismiss in listOf(false, true)) {
                        for (canUseClipboard in listOf(false, true)) {
                            for (canUseVoice in listOf(false, true)) {
                                add(
                                    HostCapabilities(
                                        canSwap,
                                        canSwitchIme,
                                        showDismiss,
                                        canUseClipboard,
                                        canUseVoice
                                    )
                                )
                            }
                        }
                    }
                }
            }
        }

        var combinationsChecked = 0
        for (language in Language.entries) {
            for (scheme in ChineseScheme.entries) {
                for (panel in KeyboardPanel.entries) {
                    val sketchModes = if (panel == KeyboardPanel.SKETCH) {
                        SketchMode.entries
                    } else {
                        listOf(SketchMode.HANDWRITING)
                    }
                    for (sketchMode in sketchModes) {
                        for (fieldKind in FieldKind.entries) {
                            for (placement in LangKeyPlacement.entries) {
                                for (isComposing in listOf(false, true)) {
                                    combinationsChecked += verifyBaseStateAcrossSurfaceConfigs(
                                        language = language,
                                        scheme = scheme,
                                        panel = panel,
                                        sketchMode = sketchMode,
                                        fieldKind = fieldKind,
                                        placement = placement,
                                        isComposing = isComposing,
                                        pinConfigs = pinConfigs,
                                        capabilityCombos = capabilityCombos
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        val panelModeCount = (KeyboardPanel.entries.size - 1) + SketchMode.entries.size
        val expected = Language.entries.size *
            ChineseScheme.entries.size *
            panelModeCount *
            FieldKind.entries.size *
            LangKeyPlacement.entries.size *
            2 * // isComposing
            2 * // drawerOpen
            2 * // candidatesExpanded
            ToolbarMode.entries.size *
            pinConfigs.size *
            capabilityCombos.size
        assertEquals(expected, combinationsChecked)
    }

    @Test
    fun hostOwnsHeightHidesHeightControlsAcrossToolbarAndQuickDrawer() {
        val surface = DuoKeyboardSurfaceState(
            snapshot = EngineSnapshot.EMPTY,
            layout = BuiltInLayouts.qwerty(),
            isReady = true,
            heightFraction = 0.75f,
            isOverlayMode = false,
            toolbarPins = QuickPin.entries,
            toolbarMode = ToolbarMode.FULL,
            hostOwnsHeight = true
        )
        val toolbarActions = DuoToolbarMeta.visibleActions(surface.toToolbarState())
        assertFalse(
            "hostOwnsHeight=true must hide QuickPin.HEIGHT / CycleHeight from DuoToolbar",
            KeyAction.CycleHeight in toolbarActions
        )
        val drawerActions = DuoQuickDrawerMeta.visibleActions(surface.toQuickDrawerState())
        assertTrue(
            "hostOwnsHeight=true must hide SetHeightFraction from DuoQuickDrawer",
            drawerActions.none { it is KeyAction.SetHeightFraction }
        )

        val selfOwned = surface.copy(hostOwnsHeight = false)
        assertTrue(KeyAction.CycleHeight in DuoToolbarMeta.visibleActions(selfOwned.toToolbarState()))
        assertTrue(
            DuoQuickDrawerMeta.visibleActions(selfOwned.toQuickDrawerState()).any { it is KeyAction.SetHeightFraction }
        )
    }

    @Test
    fun feedbackTogglesAppearOnlyInQuickDrawerWhenHostCapable() {
        val base = DuoKeyboardSurfaceState(
            snapshot = EngineSnapshot.EMPTY,
            layout = BuiltInLayouts.qwerty(),
            isReady = true,
            heightFraction = 0.75f,
            isOverlayMode = false,
            drawerOpen = true
        )
        val hiddenActions = DuoQuickDrawerMeta.visibleActions(base.toQuickDrawerState())
        assertFalse(KeyAction.ToggleHaptic in hiddenActions)
        assertFalse(KeyAction.ToggleSound in hiddenActions)

        val capable = base.copy(canToggleHaptic = true, canToggleSound = true)
        val capableActions = DuoQuickDrawerMeta.visibleActions(capable.toQuickDrawerState())
        assertEquals(1, capableActions.count { it == KeyAction.ToggleHaptic })
        assertEquals(1, capableActions.count { it == KeyAction.ToggleSound })
        assertFalse(KeyAction.ToggleHaptic in DuoToolbarMeta.visibleActions(capable.toToolbarState()))
        assertFalse(KeyAction.ToggleSound in DuoToolbarMeta.visibleActions(capable.toToolbarState()))
    }

    @Test
    fun splitCandidatesPreservesDirectionalToolbarWithoutDuplicatingActions() {
        val arrows = listOf(
            ExtensionToolbarButton("left", "←", ExtensionActionType.SEND_KEY, "21", repeatable = true),
            ExtensionToolbarButton("up", "↑", ExtensionActionType.SEND_KEY, "19", repeatable = true),
            ExtensionToolbarButton("down", "↓", ExtensionActionType.SEND_KEY, "20", repeatable = true),
            ExtensionToolbarButton("right", "→", ExtensionActionType.SEND_KEY, "22", repeatable = true)
        )
        val englishSuggestions = EngineSnapshot(
            mode = InputMode.ENGLISH,
            isComposing = false,
            candidates = listOf(CandidateItem("git", indexOnPage = 0), CandidateItem("give", indexOnPage = 1)),
            highlightedIndex = -1
        )
        val englishSplit = DuoKeyboardSurfaceState(
            snapshot = englishSuggestions,
            layout = BuiltInLayouts.qwerty(englishMode = true, langKeyPlacement = LangKeyPlacement.TOOLBAR),
            isReady = true,
            heightFraction = 0.75f,
            isOverlayMode = false,
            extensionButtons = arrows,
            effectiveLanguage = Language.ENGLISH,
            showDismiss = true,
            toolbarMode = ToolbarMode.FULL,
            langKeyPlacement = LangKeyPlacement.TOOLBAR
        )
        assertEquals(HeaderSlotMode.SPLIT_CANDIDATES, englishSplit.resolveHeaderSlotMode())
        assertEquals(
            listOf(
                KeyAction.ToggleLanguage,
                KeyAction.SelectChineseScheme(ChineseScheme.PINYIN_T9),
                KeyAction.SwitchVariant,
                KeyAction.Dismiss
            ),
            SplitCandidateHeaderMeta.visibleActions(englishSplit.toToolbarState())
        )
        assertEquals(
            listOf(
                KeyAction.ToggleLanguage,
                KeyAction.SelectChineseScheme(ChineseScheme.PINYIN_T9),
                KeyAction.SwitchVariant
            ),
            SplitCandidateHeaderMeta.visibleActions(englishSplit.copy(showDismiss = false).toToolbarState())
        )

        // Normal host without directional arrows still splits to keep leading 中/EN reachable (without Dismiss)
        val noArrowToolbar = englishSplit.copy(extensionButtons = emptyList())
        assertEquals(HeaderSlotMode.SPLIT_CANDIDATES, noArrowToolbar.resolveHeaderSlotMode())
        assertEquals(
            listOf(
                KeyAction.ToggleLanguage,
                KeyAction.SelectChineseScheme(ChineseScheme.PINYIN_T9),
                KeyAction.SwitchVariant
            ),
            SplitCandidateHeaderMeta.visibleActions(noArrowToolbar.toToolbarState())
        )

        // GRID placement without directional arrows stays full-width CANDIDATES (中/EN is already on the grid)
        val gridNoArrows = englishSplit.copy(
            extensionButtons = emptyList(),
            langKeyPlacement = LangKeyPlacement.GRID,
            layout = BuiltInLayouts.qwerty(englishMode = true, langKeyPlacement = LangKeyPlacement.GRID)
        )
        assertEquals(HeaderSlotMode.CANDIDATES, gridNoArrows.resolveHeaderSlotMode())
        assertTrue(SplitCandidateHeaderMeta.visibleActions(gridNoArrows.toToolbarState()).isEmpty())

        // Disabled language toggle without arrows also stays full-width CANDIDATES
        assertEquals(
            HeaderSlotMode.CANDIDATES,
            noArrowToolbar.copy(canToggleLanguage = false).resolveHeaderSlotMode()
        )

        // GRID placement with directional arrows splits trailing arrows only (no duplicate ToggleLanguage)
        val gridWithArrows = gridNoArrows.copy(extensionButtons = arrows)
        assertEquals(HeaderSlotMode.SPLIT_CANDIDATES, gridWithArrows.resolveHeaderSlotMode())
        assertEquals(
            listOf(KeyAction.Dismiss),
            SplitCandidateHeaderMeta.visibleActions(gridWithArrows.toToolbarState())
        )

        // ASCII latch in Chinese mode also splits so 中/EN and terminal arrows stay reachable
        val asciiLatchSplit = englishSplit.copy(
            snapshot = EngineSnapshot.EMPTY,
            effectiveLanguage = Language.CHINESE,
            asciiLatchActive = true
        )
        assertEquals(HeaderSlotMode.SPLIT_CANDIDATES, asciiLatchSplit.resolveHeaderSlotMode())

        // Active Pinyin composition remains full-width CANDIDATES
        val pinyinComposing = englishSplit.copy(
            snapshot = EngineSnapshot(
                mode = InputMode.PINYIN_26,
                isComposing = true,
                preedit = "ni",
                candidates = listOf(CandidateItem("你", indexOnPage = 0))
            ),
            effectiveLanguage = Language.CHINESE
        )
        assertEquals(HeaderSlotMode.CANDIDATES, pinyinComposing.resolveHeaderSlotMode())

        // Handwriting candidates remain full-width CANDIDATES
        val handwriting = englishSplit.copy(
            activePanel = KeyboardPanel.SKETCH,
            sketchMode = SketchMode.HANDWRITING,
            snapshot = EngineSnapshot(
                mode = InputMode.PINYIN_26,
                isComposing = false,
                candidates = listOf(CandidateItem("中", indexOnPage = 0)),
                highlightedIndex = 0
            )
        )
        assertEquals(HeaderSlotMode.CANDIDATES, handwriting.resolveHeaderSlotMode())
    }

    @Suppress("LongParameterList")
    private fun verifyBaseStateAcrossSurfaceConfigs(
        language: Language,
        scheme: ChineseScheme,
        panel: KeyboardPanel,
        sketchMode: SketchMode,
        fieldKind: FieldKind,
        placement: LangKeyPlacement,
        isComposing: Boolean,
        pinConfigs: List<List<QuickPin>>,
        capabilityCombos: List<HostCapabilities>
    ): Int {
        val prefs = KeyboardPrefs(
            language = language,
            chineseScheme = scheme,
            variant = ChineseVariant.SIMPLIFIED,
            preferredSketchMode = sketchMode
        )
        val baseSession = SessionState(
            panel = panel,
            languageOverride = language,
            drawerOpen = false,
            sketchMode = sketchMode
        )
        val constraints = EditorContext(
            isPassword = fieldKind == FieldKind.PASSWORD,
            fieldKind = fieldKind
        ).toInputConstraints().copy(langKeyPlacementOverride = placement)
        val closedDerived = deriveKeyboardState(prefs, baseSession, constraints)
        val snapshot = EngineSnapshot(
            mode = closedDerived.activeMode,
            variant = prefs.variant,
            isComposing = isComposing
        )

        var checked = 0
        for (toolbarMode in ToolbarMode.entries) {
            val effectivePlacement = resolveEffectiveLangKeyPlacement(placement, toolbarMode)
            if (placement == LangKeyPlacement.TOOLBAR) {
                val expectedPlacement = if (toolbarMode == ToolbarMode.FULL) {
                    LangKeyPlacement.TOOLBAR
                } else {
                    LangKeyPlacement.GRID
                }
                assertEquals(
                    "TOOLBAR placement fallback mismatch for toolbarMode=$toolbarMode",
                    expectedPlacement,
                    effectivePlacement
                )
            }
            val activeLayout = buildLayoutFor(closedDerived, prefs, effectivePlacement, isComposing)
            val bodyGridActions = collectBodyActions(
                derived = closedDerived,
                layout = activeLayout,
                placement = effectivePlacement,
                label = "$language/$scheme/$panel/$fieldKind/$placement/$toolbarMode"
            )
            for (drawerOpen in listOf(false, true)) {
                for (candidatesExpanded in listOf(false, true)) {
                    val derived = deriveKeyboardState(
                        prefs,
                        baseSession.copy(drawerOpen = drawerOpen, candidatesExpanded = candidatesExpanded),
                        constraints
                    )
                    for (pins in pinConfigs) {
                        for (caps in capabilityCombos) {
                            val surfaceState = DuoKeyboardSurfaceState(
                                snapshot = snapshot,
                                layout = activeLayout,
                                isReady = true,
                                heightFraction = 0.75f,
                                isOverlayMode = false,
                                canToggleLanguage = derived.canToggleLanguage,
                                activeChineseScheme = derived.effectiveChineseScheme,
                                effectiveLanguage = derived.effectiveLanguage,
                                activePanel = derived.panel,
                                panelLocked = derived.panelLocked,
                                symbolTab = derived.symbolTab,
                                fieldKind = derived.fieldKind,
                                drawerOpen = derived.drawerOpen,
                                candidatesExpanded = derived.candidatesExpanded,
                                includeNumberRow = derived.includeNumberRow,
                                canSwapScreen = caps.canSwapScreen,
                                canSwitchIme = caps.canSwitchIme,
                                showDismiss = caps.showDismiss,
                                toolbarPins = pins,
                                toolbarMode = toolbarMode,
                                langKeyPlacement = effectivePlacement,
                                isIncognito = derived.effectiveIncognito,
                                canToggleIncognito = derived.canToggleIncognito,
                                canUseClipboard = caps.canUseClipboard,
                                canUseVoice = caps.canUseVoice,
                                sketchMode = derived.sketchMode,
                                sketchExpanded = derived.sketchExpanded
                            )
                            verifySingleSurfaceState(
                                surfaceState = surfaceState,
                                bodyGridActions = bodyGridActions,
                                label = "$language/$scheme/$panel/$sketchMode/$fieldKind/$placement/eff=$effectivePlacement/" +
                                    "comp=$isComposing/drawer=$drawerOpen/exp=$candidatesExpanded/" +
                                    "tb=$toolbarMode/pins=$pins/$caps"
                            )
                            checked++
                        }
                    }
                }
            }
        }
        return checked
    }

    private fun verifySingleSurfaceState(
        surfaceState: DuoKeyboardSurfaceState,
        bodyGridActions: List<KeyAction>,
        label: String
    ) {
        val counts = IntArray(NavBucket.entries.size)
        fun record(bucket: NavBucket) {
            counts[bucket.ordinal]++
        }

        // Top bar mirrors DuoKeyboardSurface.resolveHeaderSlotMode()
        val headerMode = surfaceState.resolveHeaderSlotMode()
        if (surfaceState.toolbarMode != ToolbarMode.FULL) {
            assertFalse(
                "Non-FULL ToolbarMode must never render DuoToolbar in $label",
                headerMode == HeaderSlotMode.TOOLBAR
            )
        }
        when (headerMode) {
            HeaderSlotMode.TOOLBAR ->
                recordActionsList(DuoToolbarMeta.visibleActions(surfaceState.toToolbarState()), ::record)
            HeaderSlotMode.CANDIDATES ->
                recordActionsList(CandidateBarMeta.visibleActions(surfaceState.toCandidateBarState()), ::record)
            HeaderSlotMode.SPLIT_CANDIDATES -> {
                recordActionsList(CandidateBarMeta.visibleActions(surfaceState.toCandidateBarState()), ::record)
                recordActionsList(SplitCandidateHeaderMeta.visibleActions(surfaceState.toToolbarState()), ::record)
            }
            HeaderSlotMode.VOICE, HeaderSlotMode.NONE -> Unit
        }

        // Body mirrors SurfaceBody: DuoQuickDrawer vs DuoCandidatePanel vs DuoSymbolPanel / KeyGrid
        val showingExpanded = surfaceState.showsExpandedCandidates()
        when {
            surfaceState.drawerOpen ->
                recordActionsList(DuoQuickDrawerMeta.visibleActions(surfaceState.toQuickDrawerState()), ::record)
            showingExpanded ->
                recordActionsList(DuoCandidatePanelMeta.bottomBarActions(), ::record)
            else -> recordActionsList(bodyGridActions, ::record)
        }

        for (bucket in NavBucket.entries) {
            val count = counts[bucket.ordinal]
            assertTrue("Duplicate $bucket ($count occurrences) in $label", count <= 1)
        }
        if (headerMode == HeaderSlotMode.CANDIDATES &&
            surfaceState.langKeyPlacement == LangKeyPlacement.TOOLBAR
        ) {
            assertEquals(
                "Distraction-free CandidateBar must omit ToggleLanguage under TOOLBAR placement in $label",
                0,
                counts[NavBucket.TOGGLE_LANGUAGE.ordinal]
            )
        }
        if ((headerMode == HeaderSlotMode.CANDIDATES || headerMode == HeaderSlotMode.SPLIT_CANDIDATES) &&
            !surfaceState.drawerOpen
        ) {
            assertEquals(
                "Distraction-free CandidateBar must omit SwapScreen during composition in $label",
                0,
                counts[NavBucket.SWAP_SCREEN.ordinal]
            )
        }
        val toggleExpected = surfaceState.canToggleLanguage &&
            surfaceState.langKeyPlacement != LangKeyPlacement.HOST &&
            !showingExpanded &&
            (
                (surfaceState.drawerOpen && surfaceState.langKeyPlacement == LangKeyPlacement.GRID) ||
                    (
                        !surfaceState.drawerOpen &&
                            surfaceState.activePanel == KeyboardPanel.PRIMARY &&
                            surfaceState.langKeyPlacement == LangKeyPlacement.GRID
                        ) ||
                    (
                        !surfaceState.drawerOpen &&
                            (headerMode == HeaderSlotMode.TOOLBAR || headerMode == HeaderSlotMode.SPLIT_CANDIDATES) &&
                            surfaceState.langKeyPlacement == LangKeyPlacement.TOOLBAR
                        )
                )
        if (toggleExpected) {
            assertEquals(
                "ToggleLanguage must stay reachable (count == 1) in $label",
                1,
                counts[NavBucket.TOGGLE_LANGUAGE.ordinal]
            )
        }
        if (surfaceState.drawerOpen && surfaceState.langKeyPlacement == LangKeyPlacement.TOOLBAR) {
            assertEquals(
                "Drawer must omit redundant ToggleLanguage when langKeyPlacement == TOOLBAR in $label",
                0,
                counts[NavBucket.TOGGLE_LANGUAGE.ordinal]
            )
            assertEquals(
                "Drawer must omit redundant Scheme switch when langKeyPlacement == TOOLBAR in $label",
                0,
                counts[NavBucket.SCHEME_SWITCH.ordinal]
            )
            assertEquals(
                "Drawer must expose SwitchVariant once when drawerOpen && canToggleLanguage in $label",
                if (surfaceState.canToggleLanguage) 1 else 0,
                counts[NavBucket.SWITCH_VARIANT.ordinal]
            )
        }
        if (surfaceState.drawerOpen &&
            surfaceState.toolbarMode == ToolbarMode.FULL &&
            QuickPin.SWAP_SCREEN in surfaceState.toolbarPins
        ) {
            assertEquals(
                "Drawer must omit redundant SwapScreen when pinned in FULL toolbar in $label",
                0,
                counts[NavBucket.SWAP_SCREEN.ordinal]
            )
        }
        if (surfaceState.drawerOpen &&
            surfaceState.toolbarMode == ToolbarMode.FULL &&
            QuickPin.SKETCH in surfaceState.toolbarPins
        ) {
            assertEquals(
                "Drawer must omit redundant Sketch tile when pinned in FULL toolbar in $label",
                0,
                counts[NavBucket.OPEN_SKETCH.ordinal]
            )
        }
        if (surfaceState.drawerOpen &&
            surfaceState.toolbarMode == ToolbarMode.FULL &&
            QuickPin.VOICE in surfaceState.toolbarPins
        ) {
            assertEquals(
                "Drawer must omit redundant Voice tile when pinned in FULL toolbar in $label",
                0,
                counts[NavBucket.OPEN_VOICE.ordinal]
            )
        }
        if (!surfaceState.canToggleLanguage) {
            assertEquals(
                "Scheme switch must be gated off when !canToggleLanguage in $label",
                0,
                counts[NavBucket.SCHEME_SWITCH.ordinal]
            )
            assertEquals(
                "Variant switch must be gated off when !canToggleLanguage in $label",
                0,
                counts[NavBucket.SWITCH_VARIANT.ordinal]
            )
        }
        if (!surfaceState.canSwapScreen) {
            assertEquals(
                "SwapScreen must be hidden when !canSwapScreen in $label",
                0,
                counts[NavBucket.SWAP_SCREEN.ordinal]
            )
        }
        if (!surfaceState.canSwitchIme) {
            assertEquals(
                "SwitchIme must be hidden when !canSwitchIme in $label",
                0,
                counts[NavBucket.SWITCH_IME.ordinal]
            )
        }
        if (!surfaceState.showDismiss) {
            assertEquals("Dismiss must be hidden when !showDismiss in $label", 0, counts[NavBucket.DISMISS.ordinal])
        }
        if (!surfaceState.canUseClipboard) {
            assertEquals(
                "Clipboard must be hidden when !canUseClipboard in $label",
                0,
                counts[NavBucket.OPEN_CLIPBOARD.ordinal]
            )
            assertEquals(
                "PasteLatestClipboard must be hidden when !canUseClipboard in $label",
                0,
                counts[NavBucket.PASTE_LATEST_CLIPBOARD.ordinal]
            )
        }
        if (!surfaceState.canUseVoice) {
            assertEquals(
                "Voice must be hidden when !canUseVoice in $label",
                0,
                counts[NavBucket.OPEN_VOICE.ordinal]
            )
        }
        assertEquals(
            "ToggleReverseFlick must appear once in quick drawer and never outside it in $label",
            if (surfaceState.drawerOpen) 1 else 0,
            counts[NavBucket.TOGGLE_REVERSE_FLICK.ordinal]
        )
        assertEquals(
            "Incognito tile must not appear in slim quick drawer in $label",
            0,
            counts[NavBucket.TOGGLE_INCOGNITO.ordinal]
        )
    }

    private fun buildLayoutFor(
        derived: DerivedKeyboardState,
        prefs: KeyboardPrefs,
        placement: LangKeyPlacement,
        isComposing: Boolean
    ): LayoutSpec = when (derived.panel) {
        KeyboardPanel.NUMBER -> BuiltInLayouts.numberPad(
            fieldKind = derived.fieldKind,
            mode = derived.activeMode
        )
        KeyboardPanel.SYMBOL, KeyboardPanel.CLIPBOARD, KeyboardPanel.SKETCH ->
            BuiltInLayouts.symbolsV0(derived.activeMode)
        KeyboardPanel.PRIMARY -> when (derived.activeMode) {
            InputMode.PINYIN_T9 -> BuiltInLayouts.t9(
                isComposing = isComposing,
                variant = prefs.variant,
                canToggleLanguage = derived.canToggleLanguage,
                langKeyPlacement = placement,
                language = derived.effectiveLanguage,
                allowNewline = derived.fieldKind.allowsNewline()
            )
            InputMode.PINYIN_26, InputMode.ENGLISH -> BuiltInLayouts.qwerty(
                includeNumberRow = derived.includeNumberRow,
                shifted = derived.shifted,
                englishMode = derived.activeMode == InputMode.ENGLISH,
                variant = prefs.variant,
                fieldKind = derived.fieldKind,
                canToggleLanguage = derived.canToggleLanguage,
                langKeyPlacement = placement,
                allowNewline = derived.fieldKind.allowsNewline()
            )
        }
    }

    private fun collectBodyActions(
        derived: DerivedKeyboardState,
        layout: LayoutSpec,
        placement: LangKeyPlacement,
        label: String
    ): List<KeyAction> {
        if (derived.panel == KeyboardPanel.SYMBOL) {
            return DuoSymbolPanelMeta.bottomBarActions()
        }
        if (derived.panel == KeyboardPanel.CLIPBOARD) {
            return DuoClipboardPanelMeta.bottomBarActions()
        }
        if (derived.panel == KeyboardPanel.SKETCH) {
            return DuoSketchPanelMeta.visibleActions(
                mode = derived.sketchMode,
                callbacks = DuoSketchCallbacks(
                    onRequestExport = {},
                    onPasteBackground = {},
                    onPickBackground = {},
                    canCommitImage = true,
                    allowSendFallback = true
                )
            )
        }
        val primaryActions = layout.rows.flatMap { it.keys }.filter { !it.isSlot }.map { it.action }
        val secondaryActions = layout.rows.flatMap { it.keys }
            .filter { !it.isSlot }
            .mapNotNull { it.resolveSecondaryAction() }
        if (derived.panel == KeyboardPanel.PRIMARY) {
            val hasToggleLang = primaryActions.any { it == KeyAction.ToggleLanguage }
            if (placement == LangKeyPlacement.GRID) {
                assertTrue("GRID placement must include ToggleLanguage in $label", hasToggleLang)
            } else {
                assertFalse("$placement placement must omit ToggleLanguage in $label", hasToggleLang)
            }
        }
        return primaryActions + secondaryActions
    }

    private fun recordActionsList(actions: List<KeyAction>, record: (NavBucket) -> Unit) {
        var sawSchemeSwitchInThisComponent = false
        for (action in actions) {
            when (action) {
                KeyAction.ToggleLanguage -> record(NavBucket.TOGGLE_LANGUAGE)
                is KeyAction.OpenPanel -> when (action.panel) {
                    KeyboardPanel.SYMBOL -> record(NavBucket.OPEN_SYMBOL)
                    KeyboardPanel.NUMBER -> record(NavBucket.OPEN_NUMBER)
                    KeyboardPanel.CLIPBOARD -> record(NavBucket.OPEN_CLIPBOARD)
                    KeyboardPanel.SKETCH -> record(NavBucket.OPEN_SKETCH)
                    KeyboardPanel.PRIMARY -> Unit
                }
                // Toolbar/drawer voice entry button; spacebar long-press is a gesture and does not duplicate a button.
                VOICE_ENTRY_META_ACTION -> record(NavBucket.OPEN_VOICE)
                KeyAction.PasteLatestClipboard -> record(NavBucket.PASTE_LATEST_CLIPBOARD)
                KeyAction.SwitchVariant -> record(NavBucket.SWITCH_VARIANT)
                is KeyAction.SelectChineseScheme -> {
                    // A segmented [26|9] toggle counts as ONE scheme-switch control per component;
                    // if TWO separate components both expose SelectChineseScheme, count reaches 2 and fails!
                    if (!sawSchemeSwitchInThisComponent) {
                        sawSchemeSwitchInThisComponent = true
                        record(NavBucket.SCHEME_SWITCH)
                    }
                }
                KeyAction.ToggleDrawer -> record(NavBucket.TOGGLE_DRAWER)
                KeyAction.CycleHeight, is KeyAction.SetHeightFraction -> record(NavBucket.ADJUST_HEIGHT)
                KeyAction.ToggleNumberRow -> record(NavBucket.TOGGLE_NUMBER_ROW)
                KeyAction.ToggleReverseFlick -> record(NavBucket.TOGGLE_REVERSE_FLICK)
                KeyAction.ToggleHostAccessoryBar -> record(NavBucket.TOGGLE_HOST_ACCESSORY_BAR)
                KeyAction.ToggleHaptic -> record(NavBucket.TOGGLE_HAPTIC)
                KeyAction.ToggleSound -> record(NavBucket.TOGGLE_SOUND)
                KeyAction.ToggleIncognito -> record(NavBucket.TOGGLE_INCOGNITO)
                KeyAction.SwapScreen -> record(NavBucket.SWAP_SCREEN)
                KeyAction.SwitchIme -> record(NavBucket.SWITCH_IME)
                KeyAction.Dismiss -> record(NavBucket.DISMISS)
                else -> Unit
            }
        }
    }
}
