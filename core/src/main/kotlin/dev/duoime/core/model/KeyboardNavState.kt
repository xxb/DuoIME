// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.model

import dev.duoime.core.engine.EngineSchemas
import dev.duoime.core.sketch.SketchMode

/**
 * Logical input language orthogonal to [ChineseScheme] and [KeyboardPanel].
 */
public enum class Language {
    CHINESE,
    ENGLISH
}

/**
 * Chinese input scheme orthogonal to [Language] (`T9 -> EN -> CN` preserves `PINYIN_T9`).
 */
public enum class ChineseScheme {
    PINYIN_26,
    PINYIN_T9,
    XIAOHE_SHUANGPIN
}

/**
 * Active keyboard surface panel orthogonal to [Language] and [ChineseScheme].
 */
public enum class KeyboardPanel {
    PRIMARY,
    NUMBER,
    SYMBOL,
    CLIPBOARD,
    SKETCH
}

/**
 * Semantic editor field classification derived from `EditorInfo.inputType` and sandboxed
 * host [dev.duoime.core.protocol.ExtensionConfig].
 */
public enum class FieldKind {
    TEXT,
    NUMBER,
    DECIMAL,
    SIGNED_NUMBER,
    PHONE,
    DATETIME,
    PASSWORD,
    URI,
    EMAIL,
    TERMINAL
}

/**
 * Symbol panel category tabs.
 */
public enum class SymbolTabId {
    COMMON,
    CHINESE,
    CLI,
    ENGLISH,
    PAIR,
    MATH_UNIT,
    SUPERSCRIPT_SUBSCRIPT,
    SEQUENCE,
    ARROW_SPECIAL,
    GREEK_PHONETIC,
    EMOJI,
    KAOMOJI
}

/**
 * Candidate bar browsing style preference/override.
 */
public enum class CandidatePaging {
    SCROLL,
    PAGED
}

/**
 * Placement preference/override for the language toggle key.
 */
public enum class LangKeyPlacement {
    GRID,
    HOST,
    TOOLBAR
}

/**
 * Top bar display mode.
 */
public enum class ToolbarMode {
    FULL,
    CANDIDATE_ONLY,
    NONE
}

/**
 * Resolves the effective [LangKeyPlacement] given the active [ToolbarMode].
 * When [LangKeyPlacement.TOOLBAR] is requested while [toolbarMode] is not [ToolbarMode.FULL],
 * falls back safely to [LangKeyPlacement.GRID] so the language toggle remains reachable.
 */
public fun resolveEffectiveLangKeyPlacement(requested: LangKeyPlacement, toolbarMode: ToolbarMode): LangKeyPlacement =
    if (requested == LangKeyPlacement.TOOLBAR && toolbarMode != ToolbarMode.FULL) {
        LangKeyPlacement.GRID
    } else {
        requested
    }

/**
 * Quick-pin actions configurable in the toolbar/drawer.
 */
public enum class QuickPin {
    SKETCH,
    VOICE,
    SCHEME_SWITCH,
    CLIPBOARD,
    SWAP_SCREEN,
    VARIANT,
    NUMBER_ROW,
    HEIGHT,
    SWITCH_IME
}

/**
 * Shift modifier state for alphabetic layouts.
 */
public enum class ShiftState {
    OFF,
    ONCE,
    LOCKED
}

/**
 * Layer 1 (Persisted User Preferences): orthogonal user preferences never silently clobbered
 * by temporary panels, password editors, or constrained fields.
 */
public data class KeyboardPrefs(
    val language: Language = Language.CHINESE,
    val chineseScheme: ChineseScheme = ChineseScheme.PINYIN_26,
    val variant: ChineseVariant = ChineseVariant.SIMPLIFIED,
    val includeNumberRow: Boolean = false,
    val incognito: Boolean = false,
    val reverseFlickDirection: Boolean = false,
    val preferredSketchMode: SketchMode = SketchMode.HANDWRITING,
    val chineseSwipeDownLowercaseAscii: Boolean = false,
    val einkKeycapStampMs: Long = DEFAULT_EINK_KEYCAP_STAMP_MS,
    val showHostAccessoryBar: Boolean = true
) {
    public companion object {
        public const val DEFAULT_EINK_KEYCAP_STAMP_MS: Long = 260L
        public const val MAX_EINK_KEYCAP_STAMP_MS: Long = 1000L

        public fun clampEinkKeycapStampMs(durationMs: Long): Long = durationMs.coerceIn(0L, MAX_EINK_KEYCAP_STAMP_MS)
    }
}

/**
 * Layer 2 (Transient Editor Session State): ephemeral panel, lock, tab, shift, drawer, and
 * per-editor language override state.
 */
public data class SessionState(
    val panel: KeyboardPanel = KeyboardPanel.PRIMARY,
    val panelLocked: Boolean = false,
    val symbolTab: SymbolTabId = SymbolTabId.COMMON,
    val shiftState: ShiftState = ShiftState.OFF,
    val languageOverride: Language? = null,
    val drawerOpen: Boolean = false,
    val candidatesExpanded: Boolean = false,
    val sketchMode: SketchMode? = null,
    val sketchExpanded: Boolean = false,
    val shiftHeld: Boolean = false,
    val oneShotEnglishFromT9: Boolean = false
)

/**
 * Layer 3 (Editor/Host Constraints): immutable constraints derived from the active editor and
 * host extension config; clamps derived state without mutating [KeyboardPrefs].
 */
public data class InputConstraints(
    val kind: FieldKind = FieldKind.TEXT,
    val allowChinese: Boolean = true,
    val forcedPanel: KeyboardPanel? = null,
    val forceNumberRow: Boolean = false,
    val noLearning: Boolean = false,
    val initialLanguage: Language? = null,
    val defaultSymbolTab: SymbolTabId = SymbolTabId.COMMON,
    val langKeyPlacementOverride: LangKeyPlacement? = null,
    val candidatePagingOverride: CandidatePaging? = null
)

/**
 * Single source of truth derived purely from [KeyboardPrefs], [SessionState], and
 * [InputConstraints].
 */
public data class DerivedKeyboardState(
    val effectiveLanguage: Language,
    val effectiveChineseScheme: ChineseScheme,
    val activeMode: InputMode,
    val activeSchemaId: String,
    val panel: KeyboardPanel,
    val panelLocked: Boolean,
    val symbolTab: SymbolTabId,
    val includeNumberRow: Boolean,
    val shiftState: ShiftState,
    val shifted: Boolean,
    val drawerOpen: Boolean,
    val canToggleLanguage: Boolean,
    val langKeyPlacement: LangKeyPlacement?,
    val candidatePaging: CandidatePaging?,
    val fieldKind: FieldKind,
    val effectiveIncognito: Boolean = false,
    val userIncognito: Boolean = false,
    val canToggleIncognito: Boolean = true,
    val reverseFlickDirection: Boolean = false,
    val candidatesExpanded: Boolean = false,
    val sketchMode: SketchMode = SketchMode.HANDWRITING,
    val sketchExpanded: Boolean = false,
    val chineseSwipeDownLowercaseAscii: Boolean = false,
    val einkKeycapStampMs: Long = KeyboardPrefs.DEFAULT_EINK_KEYCAP_STAMP_MS,
    val showHostAccessoryBar: Boolean = true,
    val oneShotEnglishFromT9: Boolean = false
)

/**
 * Pure transition result produced by [KeyboardNavReducer].
 */
public data class KeyboardNavUpdate(
    val prefs: KeyboardPrefs,
    val session: SessionState
)

/**
 * Pure derivation function computing [DerivedKeyboardState] from the 3 orthogonal state layers.
 */
@Suppress("LongParameterList")
public fun deriveKeyboardState(
    prefs: KeyboardPrefs,
    session: SessionState,
    constraints: InputConstraints = InputConstraints(),
    modeSchemaIds: Map<InputMode, String> = EngineSchemas.DEFAULT_MODE_MAP,
    chineseSchemeSchemaIds: Map<ChineseScheme, String> = DEFAULT_CHINESE_SCHEME_SCHEMA_IDS,
    postureSchemeOverride: ChineseScheme? = null
): DerivedKeyboardState {
    val effectiveLanguage = resolveDerivedEffectiveLanguage(prefs, session, constraints)
    val panel = resolveDerivedPanel(session.panel, constraints.forcedPanel)
    val effectiveChineseScheme = postureSchemeOverride ?: prefs.chineseScheme
    val sketchMode = session.sketchMode ?: prefs.preferredSketchMode
    val canExpandCandidates = allowsCandidateExpansion(panel, sketchMode)
    return DerivedKeyboardState(
        effectiveLanguage = effectiveLanguage,
        effectiveChineseScheme = effectiveChineseScheme,
        activeMode = resolveActiveInputMode(effectiveLanguage, effectiveChineseScheme),
        activeSchemaId = resolveActiveSchemaId(
            effectiveLanguage = effectiveLanguage,
            chineseScheme = effectiveChineseScheme,
            modeSchemaIds = modeSchemaIds,
            chineseSchemeSchemaIds = chineseSchemeSchemaIds
        ),
        panel = panel,
        panelLocked = if (panel == KeyboardPanel.PRIMARY) false else session.panelLocked,
        symbolTab = session.symbolTab,
        includeNumberRow = prefs.includeNumberRow || constraints.forceNumberRow,
        shiftState = session.shiftState,
        shifted = session.shiftState != ShiftState.OFF || session.shiftHeld,
        drawerOpen = session.drawerOpen,
        canToggleLanguage = constraints.allowChinese,
        langKeyPlacement = constraints.langKeyPlacementOverride,
        candidatePaging = constraints.candidatePagingOverride,
        fieldKind = constraints.kind,
        effectiveIncognito = prefs.incognito || constraints.noLearning,
        userIncognito = prefs.incognito,
        canToggleIncognito = !constraints.noLearning,
        reverseFlickDirection = prefs.reverseFlickDirection,
        candidatesExpanded = session.candidatesExpanded && canExpandCandidates && !session.drawerOpen,
        sketchMode = sketchMode,
        sketchExpanded = session.sketchExpanded && panel == KeyboardPanel.SKETCH && !session.drawerOpen,
        chineseSwipeDownLowercaseAscii = prefs.chineseSwipeDownLowercaseAscii,
        einkKeycapStampMs = KeyboardPrefs.clampEinkKeycapStampMs(prefs.einkKeycapStampMs),
        showHostAccessoryBar = prefs.showHostAccessoryBar,
        oneShotEnglishFromT9 = constraints.allowChinese && session.oneShotEnglishFromT9
    )
}

private fun resolveDerivedEffectiveLanguage(
    prefs: KeyboardPrefs,
    session: SessionState,
    constraints: InputConstraints
): Language = if (!constraints.allowChinese || session.oneShotEnglishFromT9) {
    Language.ENGLISH
} else {
    session.languageOverride ?: constraints.initialLanguage ?: prefs.language
}

private val DEFAULT_CHINESE_SCHEME_SCHEMA_IDS: Map<ChineseScheme, String> = mapOf(
    ChineseScheme.XIAOHE_SHUANGPIN to EngineSchemas.DOUBLE_PINYIN_FLYPY
)

private fun resolveActiveInputMode(effectiveLanguage: Language, chineseScheme: ChineseScheme): InputMode =
    when (effectiveLanguage) {
        Language.ENGLISH -> InputMode.ENGLISH
        Language.CHINESE -> when (chineseScheme) {
            ChineseScheme.PINYIN_T9 -> InputMode.PINYIN_T9
            ChineseScheme.PINYIN_26, ChineseScheme.XIAOHE_SHUANGPIN -> InputMode.PINYIN_26
        }
    }

private fun allowsCandidateExpansion(panel: KeyboardPanel, sketchMode: SketchMode): Boolean =
    panel == KeyboardPanel.PRIMARY || (panel == KeyboardPanel.SKETCH && sketchMode == SketchMode.HANDWRITING)

private fun resolveDerivedPanel(sessionPanel: KeyboardPanel, forcedPanel: KeyboardPanel?): KeyboardPanel = when {
    forcedPanel == null -> sessionPanel
    sessionPanel == KeyboardPanel.SYMBOL ||
        sessionPanel == KeyboardPanel.CLIPBOARD ||
        sessionPanel == KeyboardPanel.SKETCH -> sessionPanel
    else -> forcedPanel
}

private fun resolveActiveSchemaId(
    effectiveLanguage: Language,
    chineseScheme: ChineseScheme,
    modeSchemaIds: Map<InputMode, String>,
    chineseSchemeSchemaIds: Map<ChineseScheme, String>
): String = when (effectiveLanguage) {
    Language.ENGLISH -> modeSchemaIds[InputMode.ENGLISH] ?: EngineSchemas.ENGLISH
    Language.CHINESE -> when (chineseScheme) {
        ChineseScheme.PINYIN_T9 -> modeSchemaIds[InputMode.PINYIN_T9] ?: EngineSchemas.T9_PINYIN
        ChineseScheme.PINYIN_26 -> modeSchemaIds[InputMode.PINYIN_26] ?: EngineSchemas.PINYIN_26
        ChineseScheme.XIAOHE_SHUANGPIN ->
            chineseSchemeSchemaIds[ChineseScheme.XIAOHE_SHUANGPIN]
                ?: modeSchemaIds[InputMode.PINYIN_26]
                ?: EngineSchemas.PINYIN_26
    }
}

/**
 * Pure reducer enforcing DuoIME's orthogonal navigation invariants across [KeyboardPrefs],
 * [SessionState], and [InputConstraints].
 */
public object KeyboardNavReducer {
    public fun toggleLanguage(
        prefs: KeyboardPrefs,
        session: SessionState,
        constraints: InputConstraints
    ): KeyboardNavUpdate {
        if (!constraints.allowChinese) {
            return KeyboardNavUpdate(prefs, session)
        }
        val currentLanguage = deriveKeyboardState(prefs, session, constraints).effectiveLanguage
        val targetLanguage = if (currentLanguage == Language.CHINESE) Language.ENGLISH else Language.CHINESE
        return setLanguage(prefs, session, constraints, targetLanguage)
    }

    public fun setLanguage(
        prefs: KeyboardPrefs,
        session: SessionState,
        constraints: InputConstraints,
        language: Language
    ): KeyboardNavUpdate {
        if (!constraints.allowChinese && language == Language.CHINESE) {
            return KeyboardNavUpdate(prefs, session)
        }
        val nextPrefs = if (isUnconstrainedTextField(constraints)) {
            prefs.copy(language = language)
        } else {
            prefs
        }
        val basePanel = constraints.forcedPanel ?: KeyboardPanel.PRIMARY
        val nextSession = session.copy(
            panel = basePanel,
            panelLocked = false,
            drawerOpen = false,
            shiftState = ShiftState.OFF,
            shiftHeld = false,
            languageOverride = language,
            oneShotEnglishFromT9 = false,
            candidatesExpanded = false,
            sketchExpanded = false
        )
        return KeyboardNavUpdate(nextPrefs, nextSession)
    }

    public fun enterOneShotEnglish(
        prefs: KeyboardPrefs,
        session: SessionState,
        constraints: InputConstraints
    ): KeyboardNavUpdate {
        if (!constraints.allowChinese) {
            return KeyboardNavUpdate(prefs, session)
        }
        val basePanel = constraints.forcedPanel ?: KeyboardPanel.PRIMARY
        val nextSession = session.copy(
            panel = basePanel,
            panelLocked = false,
            drawerOpen = false,
            shiftState = ShiftState.OFF,
            shiftHeld = false,
            languageOverride = Language.ENGLISH,
            oneShotEnglishFromT9 = true,
            candidatesExpanded = false,
            sketchExpanded = false
        )
        return KeyboardNavUpdate(prefs, nextSession)
    }

    public fun exitOneShotEnglish(
        prefs: KeyboardPrefs,
        session: SessionState,
        constraints: InputConstraints
    ): KeyboardNavUpdate {
        if (!session.oneShotEnglishFromT9) {
            return KeyboardNavUpdate(prefs, session)
        }
        val nextLanguage = if (constraints.allowChinese) Language.CHINESE else Language.ENGLISH
        val nextSession = session.copy(
            shiftState = ShiftState.OFF,
            shiftHeld = false,
            languageOverride = nextLanguage,
            oneShotEnglishFromT9 = false,
            candidatesExpanded = false
        )
        return KeyboardNavUpdate(prefs, nextSession)
    }

    public fun selectChineseScheme(
        prefs: KeyboardPrefs,
        session: SessionState,
        constraints: InputConstraints,
        scheme: ChineseScheme
    ): KeyboardNavUpdate {
        val nextPrefs = if (constraints.allowChinese && isUnconstrainedTextField(constraints)) {
            prefs.copy(chineseScheme = scheme, language = Language.CHINESE)
        } else {
            prefs.copy(chineseScheme = scheme)
        }
        val basePanel = constraints.forcedPanel ?: KeyboardPanel.PRIMARY
        val nextSession = if (constraints.allowChinese) {
            session.copy(
                panel = basePanel,
                panelLocked = false,
                drawerOpen = false,
                shiftState = ShiftState.OFF,
                shiftHeld = false,
                languageOverride = Language.CHINESE,
                oneShotEnglishFromT9 = false,
                candidatesExpanded = false,
                sketchExpanded = false
            )
        } else {
            session.copy(drawerOpen = false, candidatesExpanded = false)
        }
        return KeyboardNavUpdate(nextPrefs, nextSession)
    }

    public fun cycleChineseScheme(
        prefs: KeyboardPrefs,
        session: SessionState,
        constraints: InputConstraints,
        currentScheme: ChineseScheme = prefs.chineseScheme
    ): KeyboardNavUpdate {
        val entries = ChineseScheme.entries
        val nextScheme = entries[(currentScheme.ordinal + 1) % entries.size]
        return selectChineseScheme(prefs, session, constraints, nextScheme)
    }

    public fun openPanel(
        prefs: KeyboardPrefs,
        session: SessionState,
        constraints: InputConstraints,
        targetPanel: KeyboardPanel,
        tab: SymbolTabId? = null
    ): KeyboardNavUpdate {
        val basePanel = constraints.forcedPanel ?: KeyboardPanel.PRIMARY
        val currentPanel = deriveKeyboardState(prefs, session, constraints).panel
        if (targetPanel == KeyboardPanel.PRIMARY || currentPanel == targetPanel) {
            return KeyboardNavUpdate(
                prefs = prefs,
                session = session.copy(
                    panel = basePanel,
                    panelLocked = false,
                    drawerOpen = false,
                    candidatesExpanded = false,
                    sketchExpanded = false
                )
            )
        }
        val nextTab = when {
            tab != null -> tab
            targetPanel == KeyboardPanel.SYMBOL -> constraints.defaultSymbolTab
            else -> session.symbolTab
        }
        return KeyboardNavUpdate(
            prefs = prefs,
            session = session.copy(
                panel = targetPanel,
                panelLocked = targetPanel == KeyboardPanel.NUMBER,
                symbolTab = nextTab,
                drawerOpen = false,
                candidatesExpanded = false,
                sketchExpanded = false
            )
        )
    }

    public fun closePanel(
        prefs: KeyboardPrefs,
        session: SessionState,
        constraints: InputConstraints
    ): KeyboardNavUpdate {
        val basePanel = constraints.forcedPanel ?: KeyboardPanel.PRIMARY
        return KeyboardNavUpdate(
            prefs = prefs,
            session = session.copy(
                panel = basePanel,
                panelLocked = false,
                drawerOpen = false,
                candidatesExpanded = false,
                sketchExpanded = false
            )
        )
    }

    public fun setSketchMode(prefs: KeyboardPrefs, session: SessionState, mode: SketchMode): KeyboardNavUpdate =
        KeyboardNavUpdate(
            prefs = prefs.copy(preferredSketchMode = mode),
            session = session.copy(
                sketchMode = mode,
                candidatesExpanded = if (mode == SketchMode.WHITEBOARD) false else session.candidatesExpanded
            )
        )

    public fun toggleSketchExpand(
        prefs: KeyboardPrefs,
        session: SessionState,
        constraints: InputConstraints,
        expanded: Boolean? = null
    ): KeyboardNavUpdate {
        val derived = deriveKeyboardState(prefs, session, constraints)
        if (derived.panel != KeyboardPanel.SKETCH || session.drawerOpen) {
            return KeyboardNavUpdate(prefs, session.copy(sketchExpanded = false))
        }
        val nextExpanded = expanded ?: !session.sketchExpanded
        return KeyboardNavUpdate(prefs, session.copy(sketchExpanded = nextExpanded))
    }

    public fun togglePanelLock(
        prefs: KeyboardPrefs,
        session: SessionState,
        constraints: InputConstraints
    ): KeyboardNavUpdate {
        val currentPanel = deriveKeyboardState(prefs, session, constraints).panel
        if (currentPanel == KeyboardPanel.PRIMARY) {
            return KeyboardNavUpdate(prefs, session.copy(panelLocked = false))
        }
        return KeyboardNavUpdate(prefs, session.copy(panelLocked = !session.panelLocked))
    }

    public fun selectSymbolTab(prefs: KeyboardPrefs, session: SessionState, tab: SymbolTabId): KeyboardNavUpdate =
        KeyboardNavUpdate(prefs, session.copy(symbolTab = tab))

    public fun toggleDrawer(prefs: KeyboardPrefs, session: SessionState): KeyboardNavUpdate {
        val nextDrawerOpen = !session.drawerOpen
        return KeyboardNavUpdate(
            prefs,
            session.copy(
                drawerOpen = nextDrawerOpen,
                candidatesExpanded = if (nextDrawerOpen) false else session.candidatesExpanded,
                sketchExpanded = if (nextDrawerOpen) false else session.sketchExpanded
            )
        )
    }

    public fun toggleCandidateExpand(
        prefs: KeyboardPrefs,
        session: SessionState,
        constraints: InputConstraints
    ): KeyboardNavUpdate {
        val derived = deriveKeyboardState(prefs, session, constraints)
        if (!allowsCandidateExpansion(derived.panel, derived.sketchMode) || session.drawerOpen) {
            return KeyboardNavUpdate(prefs, session.copy(candidatesExpanded = false))
        }
        return KeyboardNavUpdate(prefs, session.copy(candidatesExpanded = !session.candidatesExpanded))
    }

    public fun collapseCandidates(prefs: KeyboardPrefs, session: SessionState): KeyboardNavUpdate =
        if (session.candidatesExpanded) {
            KeyboardNavUpdate(prefs, session.copy(candidatesExpanded = false))
        } else {
            KeyboardNavUpdate(prefs, session)
        }

    public fun toggleIncognito(
        prefs: KeyboardPrefs,
        session: SessionState,
        constraints: InputConstraints
    ): KeyboardNavUpdate = setIncognito(prefs, session, constraints, enabled = !prefs.incognito)

    public fun setIncognito(
        prefs: KeyboardPrefs,
        session: SessionState,
        constraints: InputConstraints,
        enabled: Boolean
    ): KeyboardNavUpdate {
        if (constraints.noLearning) {
            return KeyboardNavUpdate(prefs, session)
        }
        return KeyboardNavUpdate(prefs.copy(incognito = enabled), session)
    }

    public fun toggleShift(prefs: KeyboardPrefs, session: SessionState): KeyboardNavUpdate {
        val nextShift = if (session.shiftState == ShiftState.OFF) ShiftState.ONCE else ShiftState.OFF
        return KeyboardNavUpdate(prefs, session.copy(shiftState = nextShift, shiftHeld = false))
    }

    public fun setShiftHeld(prefs: KeyboardPrefs, session: SessionState, held: Boolean): KeyboardNavUpdate =
        KeyboardNavUpdate(prefs, session.copy(shiftHeld = held))

    public fun consumeOneShotShift(prefs: KeyboardPrefs, session: SessionState): KeyboardNavUpdate =
        if (session.shiftState == ShiftState.ONCE) {
            KeyboardNavUpdate(prefs, session.copy(shiftState = ShiftState.OFF))
        } else {
            KeyboardNavUpdate(prefs, session)
        }

    public fun enterEditor(
        prefs: KeyboardPrefs,
        session: SessionState,
        constraints: InputConstraints,
        rememberedLanguage: Language?,
        restarting: Boolean
    ): KeyboardNavUpdate {
        if (restarting) {
            val clampedPanel = resolveDerivedPanel(session.panel, constraints.forcedPanel)
            val effectiveSketchMode = session.sketchMode ?: prefs.preferredSketchMode
            val clampedSession = session.copy(
                panel = clampedPanel,
                panelLocked = if (clampedPanel == KeyboardPanel.PRIMARY) false else session.panelLocked,
                languageOverride = if (!constraints.allowChinese) Language.ENGLISH else session.languageOverride,
                oneShotEnglishFromT9 = if (!constraints.allowChinese) false else session.oneShotEnglishFromT9,
                candidatesExpanded = session.candidatesExpanded &&
                    allowsCandidateExpansion(clampedPanel, effectiveSketchMode) &&
                    !session.drawerOpen,
                sketchExpanded = session.sketchExpanded && clampedPanel == KeyboardPanel.SKETCH && !session.drawerOpen
            )
            return KeyboardNavUpdate(prefs, clampedSession)
        }
        val languageOverride = if (!constraints.allowChinese) {
            Language.ENGLISH
        } else {
            constraints.initialLanguage ?: rememberedLanguage
        }
        return KeyboardNavUpdate(
            prefs = prefs,
            session = SessionState(
                panel = KeyboardPanel.PRIMARY,
                panelLocked = false,
                symbolTab = constraints.defaultSymbolTab,
                shiftState = ShiftState.OFF,
                shiftHeld = false,
                languageOverride = languageOverride,
                drawerOpen = false,
                candidatesExpanded = false,
                sketchMode = null,
                sketchExpanded = false
            )
        )
    }

    private fun isUnconstrainedTextField(constraints: InputConstraints): Boolean = constraints.kind == FieldKind.TEXT &&
        constraints.allowChinese &&
        constraints.initialLanguage == null &&
        constraints.forcedPanel == null &&
        !constraints.noLearning
}
