// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.model

import dev.duoime.core.engine.EngineSchemas
import dev.duoime.core.protocol.ExtensionConfig
import dev.duoime.core.sketch.SketchMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardNavStateTest {

    @Test
    fun legacyInputModeMigrationHandlesSymbolsT9EnglishAndUnknownCleanly() {
        assertEquals(Language.CHINESE to ChineseScheme.PINYIN_T9, migrateLegacyInputMode("PINYIN_T9"))
        assertEquals(Language.CHINESE to ChineseScheme.PINYIN_T9, migrateLegacyInputMode(" pinyin_t9 "))
        assertEquals(Language.ENGLISH to ChineseScheme.PINYIN_26, migrateLegacyInputMode("ENGLISH"))
        assertEquals(Language.CHINESE to ChineseScheme.PINYIN_26, migrateLegacyInputMode("SYMBOLS"))
        assertEquals(Language.CHINESE to ChineseScheme.PINYIN_26, migrateLegacyInputMode("PINYIN_26"))
        assertEquals(Language.CHINESE to ChineseScheme.PINYIN_26, migrateLegacyInputMode(null))
        assertEquals(Language.CHINESE to ChineseScheme.PINYIN_26, migrateLegacyInputMode("UNKNOWN_V0"))
    }

    @Test
    fun t9ToEnglishToChineseRoundTripPreservesChineseSchemeAndVariant() {
        val startPrefs = KeyboardPrefs(
            language = Language.CHINESE,
            chineseScheme = ChineseScheme.PINYIN_T9,
            variant = ChineseVariant.TRADITIONAL
        )
        val textConstraints = InputConstraints(kind = FieldKind.TEXT)

        val toEn = KeyboardNavReducer.toggleLanguage(startPrefs, SessionState(drawerOpen = true), textConstraints)
        assertEquals(Language.ENGLISH, toEn.prefs.language)
        assertEquals(ChineseScheme.PINYIN_T9, toEn.prefs.chineseScheme)
        assertEquals(ChineseVariant.TRADITIONAL, toEn.prefs.variant)
        assertFalse(toEn.session.drawerOpen)
        assertEquals(KeyboardPanel.PRIMARY, toEn.session.panel)
        val derivedEn = deriveKeyboardState(toEn.prefs, toEn.session, textConstraints)
        assertEquals(Language.ENGLISH, derivedEn.effectiveLanguage)
        assertEquals(InputMode.ENGLISH, derivedEn.activeMode)
        assertEquals(ChineseScheme.PINYIN_T9, derivedEn.effectiveChineseScheme)

        val backToCn = KeyboardNavReducer.toggleLanguage(toEn.prefs, toEn.session, textConstraints)
        assertEquals(Language.CHINESE, backToCn.prefs.language)
        assertEquals(ChineseScheme.PINYIN_T9, backToCn.prefs.chineseScheme)
        assertEquals(ChineseVariant.TRADITIONAL, backToCn.prefs.variant)
        val derivedCn = deriveKeyboardState(backToCn.prefs, backToCn.session, textConstraints)
        assertEquals(Language.CHINESE, derivedCn.effectiveLanguage)
        assertEquals(InputMode.PINYIN_T9, derivedCn.activeMode)
        assertEquals(EngineSchemas.T9_PINYIN, derivedCn.activeSchemaId)
    }

    @Test
    fun xiaoheShuangpinMapsToFlypySchemaAndFallsBackToPinyin26WhenAbsent() {
        val prefs = KeyboardPrefs(language = Language.CHINESE, chineseScheme = ChineseScheme.XIAOHE_SHUANGPIN)
        val defaultDerived = deriveKeyboardState(prefs, SessionState())
        assertEquals(InputMode.PINYIN_26, defaultDerived.activeMode)
        assertEquals(EngineSchemas.DOUBLE_PINYIN_FLYPY, defaultDerived.activeSchemaId)

        val fallbackDerived = deriveKeyboardState(
            prefs = prefs,
            session = SessionState(),
            modeSchemaIds = mapOf(InputMode.PINYIN_26 to "custom_pinyin_26"),
            chineseSchemeSchemaIds = emptyMap()
        )
        assertEquals("custom_pinyin_26", fallbackDerived.activeSchemaId)
    }

    @Test
    fun doubleTapReturnAndClosePanelRespectForcedPanelInvariants() {
        val prefs = KeyboardPrefs()
        val text = InputConstraints(kind = FieldKind.TEXT, defaultSymbolTab = SymbolTabId.CLI)

        // Open SYMBOL -> unlocked, selects defaultSymbolTab
        val openSym = KeyboardNavReducer.openPanel(prefs, SessionState(), text, KeyboardPanel.SYMBOL)
        assertEquals(KeyboardPanel.SYMBOL, openSym.session.panel)
        assertFalse(openSym.session.panelLocked)
        assertEquals(SymbolTabId.CLI, openSym.session.symbolTab)

        // Double-tap SYMBOL -> returns to PRIMARY
        val closeSym = KeyboardNavReducer.openPanel(prefs, openSym.session, text, KeyboardPanel.SYMBOL)
        assertEquals(KeyboardPanel.PRIMARY, closeSym.session.panel)
        assertFalse(closeSym.session.panelLocked)

        // Open NUMBER -> locked by default; double-tap NUMBER -> returns to PRIMARY unlocked
        val openNum = KeyboardNavReducer.openPanel(prefs, SessionState(), text, KeyboardPanel.NUMBER)
        assertEquals(KeyboardPanel.NUMBER, openNum.session.panel)
        assertTrue(openNum.session.panelLocked)
        val closeNum = KeyboardNavReducer.openPanel(prefs, openNum.session, text, KeyboardPanel.NUMBER)
        assertEquals(KeyboardPanel.PRIMARY, closeNum.session.panel)
        assertFalse(closeNum.session.panelLocked)

        // Forced NUMBER field: Open SYMBOL switches to SYMBOL; double-tap or ClosePanel returns to NUMBER
        val numConstraints = InputConstraints(
            kind = FieldKind.NUMBER,
            allowChinese = false,
            forcedPanel = KeyboardPanel.NUMBER
        )
        val numToSym = KeyboardNavReducer.openPanel(prefs, SessionState(), numConstraints, KeyboardPanel.SYMBOL)
        assertEquals(KeyboardPanel.SYMBOL, deriveKeyboardState(prefs, numToSym.session, numConstraints).panel)
        val symBack = KeyboardNavReducer.openPanel(prefs, numToSym.session, numConstraints, KeyboardPanel.SYMBOL)
        assertEquals(KeyboardPanel.NUMBER, deriveKeyboardState(prefs, symBack.session, numConstraints).panel)
        val forcedClose = KeyboardNavReducer.closePanel(prefs, numToSym.session, numConstraints)
        assertEquals(KeyboardPanel.NUMBER, deriveKeyboardState(prefs, forcedClose.session, numConstraints).panel)
        assertFalse(forcedClose.session.panelLocked)
    }

    @Test
    fun allFieldKindsConvertToExpectedConstraintsAndEnforceSecurityFailClosed() {
        val pwd = EditorContext(isPassword = true, fieldKind = FieldKind.PASSWORD).toInputConstraints()
        assertEquals(FieldKind.PASSWORD, pwd.kind)
        assertTrue("PASSWORD must keep manual language toggle enabled", pwd.allowChinese)
        assertTrue(pwd.forceNumberRow)
        assertTrue(pwd.noLearning)
        assertEquals(Language.ENGLISH, pwd.initialLanguage)
        assertNull(pwd.forcedPanel)

        // Extension CANNOT weaken PASSWORD into TEXT/TERMINAL or disable noLearning
        val weakenedPwd = EditorContext(
            isPassword = true,
            fieldKind = FieldKind.PASSWORD,
            extension = ExtensionConfig(
                fieldKind = FieldKind.TERMINAL,
                initialLanguage = Language.CHINESE,
                noLearning = false
            )
        ).toInputConstraints()
        assertEquals(FieldKind.PASSWORD, weakenedPwd.kind)
        assertTrue(weakenedPwd.allowChinese)
        assertTrue(weakenedPwd.forceNumberRow)
        assertTrue(weakenedPwd.noLearning)
        assertEquals(Language.ENGLISH, weakenedPwd.initialLanguage)

        // Numeric field kinds force NUMBER panel and disable Chinese
        val numericKinds = listOf(
            FieldKind.NUMBER,
            FieldKind.DECIMAL,
            FieldKind.SIGNED_NUMBER,
            FieldKind.PHONE,
            FieldKind.DATETIME
        )
        numericKinds.forEach { kind ->
            val c = EditorContext(fieldKind = kind).toInputConstraints()
            assertEquals(kind, c.kind)
            assertFalse("$kind must disable Chinese", c.allowChinese)
            assertEquals(KeyboardPanel.NUMBER, c.forcedPanel)
        }

        // URI & EMAIL default to ENGLISH while still allowing Chinese toggle
        listOf(FieldKind.URI, FieldKind.EMAIL).forEach { kind ->
            val c = EditorContext(fieldKind = kind).toInputConstraints()
            assertTrue("$kind must allow Chinese toggle", c.allowChinese)
            assertEquals(Language.ENGLISH, c.initialLanguage)
            assertNull(c.forcedPanel)
        }

        // TERMINAL sets ENGLISH + CLI symbol tab + allowChinese while allowing learning unless incognito/noLearning
        val termRelaxed = EditorContext(
            fieldKind = FieldKind.TERMINAL,
            extension = ExtensionConfig(noLearning = false)
        ).toInputConstraints()
        assertEquals(FieldKind.TERMINAL, termRelaxed.kind)
        assertTrue(termRelaxed.allowChinese)
        assertFalse("Default TERMINAL allows dictionary learning", termRelaxed.noLearning)
        assertEquals(Language.ENGLISH, termRelaxed.initialLanguage)
        assertEquals(SymbolTabId.CLI, termRelaxed.defaultSymbolTab)

        val termIncognito = EditorContext(
            fieldKind = FieldKind.TERMINAL,
            incognito = true
        ).toInputConstraints()
        assertTrue(termIncognito.noLearning)

        val termExtNoLearning = EditorContext(
            fieldKind = FieldKind.TERMINAL,
            extension = ExtensionConfig(noLearning = true)
        ).toInputConstraints()
        assertTrue(termExtNoLearning.noLearning)

        // Incognito cannot be weakened by extension noLearning = false, while extension noLearning = true tightens TEXT
        val incog = EditorContext(
            incognito = true,
            extension = ExtensionConfig(noLearning = false)
        ).toInputConstraints()
        assertTrue(incog.noLearning)

        val tightened = EditorContext(
            incognito = false,
            extension = ExtensionConfig(
                noLearning = true,
                langKeyPlacement = LangKeyPlacement.HOST,
                candidatePaging = CandidatePaging.PAGED
            )
        ).toInputConstraints()
        assertTrue(tightened.noLearning)
        assertEquals(LangKeyPlacement.HOST, tightened.langKeyPlacementOverride)
        assertEquals(CandidatePaging.PAGED, tightened.candidatePagingOverride)

        // IME_FLAG_FORCE_ASCII defaults to ENGLISH on TEXT while allowing manual Chinese toggle
        val forceAscii = EditorContext(
            fieldKind = FieldKind.TEXT,
            imeOptions = EditorContext.IME_FLAG_FORCE_ASCII,
            extension = ExtensionConfig(initialLanguage = Language.CHINESE)
        ).toInputConstraints()
        assertTrue(forceAscii.allowChinese)
        assertEquals(Language.ENGLISH, forceAscii.initialLanguage)
    }

    @Test
    fun enterEditorRestartingPreservesSessionClampedWhileFreshEnterResetsSession() {
        val prefs = KeyboardPrefs(language = Language.CHINESE, chineseScheme = ChineseScheme.PINYIN_T9)
        val activeSession = SessionState(
            panel = KeyboardPanel.SYMBOL,
            panelLocked = true,
            symbolTab = SymbolTabId.MATH_UNIT,
            shiftState = ShiftState.ONCE,
            languageOverride = Language.CHINESE,
            drawerOpen = true
        )
        val numConstraints = EditorContext(fieldKind = FieldKind.NUMBER).toInputConstraints()
        val restartedNum = KeyboardNavReducer.enterEditor(
            prefs = prefs,
            session = activeSession,
            constraints = numConstraints,
            rememberedLanguage = null,
            restarting = true
        )
        assertEquals(KeyboardPanel.SYMBOL, restartedNum.session.panel)
        assertTrue(restartedNum.session.panelLocked)
        assertEquals(SymbolTabId.MATH_UNIT, restartedNum.session.symbolTab)
        assertEquals(Language.ENGLISH, restartedNum.session.languageOverride)

        val pwdConstraints = EditorContext(isPassword = true).toInputConstraints()
        val restartedPwd = KeyboardNavReducer.enterEditor(
            prefs = prefs,
            session = activeSession,
            constraints = pwdConstraints,
            rememberedLanguage = null,
            restarting = true
        )
        assertEquals(Language.CHINESE, restartedPwd.session.languageOverride)

        val freshPwd = KeyboardNavReducer.enterEditor(
            prefs = prefs,
            session = activeSession,
            constraints = pwdConstraints,
            rememberedLanguage = Language.CHINESE,
            restarting = false
        )
        assertEquals(Language.ENGLISH, freshPwd.session.languageOverride)

        val fresh = KeyboardNavReducer.enterEditor(
            prefs = prefs,
            session = activeSession,
            constraints = InputConstraints(kind = FieldKind.TEXT, defaultSymbolTab = SymbolTabId.COMMON),
            rememberedLanguage = Language.ENGLISH,
            restarting = false
        )
        assertEquals(KeyboardPanel.PRIMARY, fresh.session.panel)
        assertFalse(fresh.session.panelLocked)
        assertFalse(fresh.session.drawerOpen)
        assertEquals(ShiftState.OFF, fresh.session.shiftState)
        assertEquals(SymbolTabId.COMMON, fresh.session.symbolTab)
        assertEquals(Language.ENGLISH, fresh.session.languageOverride)
    }

    @Test
    fun monotonicFieldKindMergePreventsRelaxingAuthoritativePlatformConstraints() {
        val textHint = ExtensionConfig(fieldKind = FieldKind.TEXT)

        // Numeric / phone / datetime fields cannot be relaxed to TEXT
        val numericKinds = listOf(
            FieldKind.NUMBER,
            FieldKind.DECIMAL,
            FieldKind.SIGNED_NUMBER,
            FieldKind.PHONE,
            FieldKind.DATETIME
        )
        numericKinds.forEach { kind ->
            assertEquals(kind, mergeFieldKindConstraint(kind, FieldKind.TEXT))
            val c = EditorContext(fieldKind = kind, extension = textHint).toInputConstraints()
            assertEquals(kind, c.kind)
            assertFalse("$kind must keep allowChinese=false", c.allowChinese)
            assertEquals(KeyboardPanel.NUMBER, c.forcedPanel)
        }

        // TERMINAL cannot be relaxed to TEXT, CHINESE initialLanguage, or COMMON defaultSymbolTab
        assertEquals(FieldKind.TERMINAL, mergeFieldKindConstraint(FieldKind.TERMINAL, FieldKind.TEXT))
        val termRelaxHint = ExtensionConfig(
            fieldKind = FieldKind.TEXT,
            initialLanguage = Language.CHINESE,
            defaultSymbolTab = SymbolTabId.COMMON
        )
        val termConstraints = EditorContext(
            fieldKind = FieldKind.TERMINAL,
            extension = termRelaxHint
        ).toInputConstraints()
        assertEquals(FieldKind.TERMINAL, termConstraints.kind)
        assertFalse(termConstraints.noLearning)
        assertEquals(SymbolTabId.CLI, termConstraints.defaultSymbolTab)
        assertEquals(Language.ENGLISH, termConstraints.initialLanguage)

        // URI & EMAIL cannot relax to TEXT or CHINESE initialLanguage, but may tighten to TERMINAL / numeric / PASSWORD
        listOf(FieldKind.URI, FieldKind.EMAIL).forEach { kind ->
            assertEquals(kind, mergeFieldKindConstraint(kind, FieldKind.TEXT))
            val c = EditorContext(fieldKind = kind, extension = termRelaxHint).toInputConstraints()
            assertEquals(kind, c.kind)
            assertEquals(Language.ENGLISH, c.initialLanguage)
            assertTrue(c.allowChinese)
            assertEquals(FieldKind.TERMINAL, mergeFieldKindConstraint(kind, FieldKind.TERMINAL))
            assertEquals(FieldKind.NUMBER, mergeFieldKindConstraint(kind, FieldKind.NUMBER))
            assertEquals(FieldKind.PASSWORD, mergeFieldKindConstraint(kind, FieldKind.PASSWORD))
        }

        // Platform TEXT may specialize to any kind; any kind may tighten to PASSWORD
        assertEquals(FieldKind.TERMINAL, mergeFieldKindConstraint(FieldKind.TEXT, FieldKind.TERMINAL))
        assertEquals(FieldKind.NUMBER, mergeFieldKindConstraint(FieldKind.TEXT, FieldKind.NUMBER))
        assertEquals(FieldKind.PASSWORD, mergeFieldKindConstraint(FieldKind.NUMBER, FieldKind.PASSWORD))
        assertEquals(
            FieldKind.PASSWORD,
            mergeFieldKindConstraint(FieldKind.TEXT, FieldKind.TEXT, platformIsPassword = true)
        )
    }

    @Test
    fun orthogonalIncognitoDerivesEffectiveStateGuardsNoLearningAndPreservesDrawerOpen() {
        val textConstraints = InputConstraints(kind = FieldKind.TEXT, noLearning = false)
        val openDrawerSession = SessionState(drawerOpen = true)

        val initialDerived = deriveKeyboardState(KeyboardPrefs(), openDrawerSession, textConstraints)
        assertFalse(initialDerived.effectiveIncognito)
        assertFalse(initialDerived.userIncognito)
        assertTrue(initialDerived.canToggleIncognito)

        val enabled = KeyboardNavReducer.toggleIncognito(KeyboardPrefs(), openDrawerSession, textConstraints)
        assertTrue(enabled.prefs.incognito)
        assertTrue("ToggleIncognito must preserve drawerOpen", enabled.session.drawerOpen)
        val enabledDerived = deriveKeyboardState(enabled.prefs, enabled.session, textConstraints)
        assertTrue(enabledDerived.effectiveIncognito)
        assertTrue(enabledDerived.userIncognito)
        assertTrue(enabledDerived.canToggleIncognito)

        val disabled = KeyboardNavReducer.setIncognito(enabled.prefs, enabled.session, textConstraints, enabled = false)
        assertFalse(disabled.prefs.incognito)
        assertTrue(disabled.session.drawerOpen)

        // Editor-forced noLearning locks background noLearning ON while keeping userIncognito independent
        val passwordConstraints = EditorContext(isPassword = true).toInputConstraints()
        val lockedDerived =
            deriveKeyboardState(KeyboardPrefs(incognito = false), openDrawerSession, passwordConstraints)
        assertTrue(lockedDerived.effectiveIncognito)
        assertFalse(lockedDerived.userIncognito)
        assertFalse(lockedDerived.canToggleIncognito)

        val guardedToggle = KeyboardNavReducer.toggleIncognito(
            KeyboardPrefs(incognito = false),
            openDrawerSession,
            passwordConstraints
        )
        assertFalse("Guarded toggle must not mutate prefs.incognito", guardedToggle.prefs.incognito)
        assertTrue(guardedToggle.session.drawerOpen)

        val guardedSetOff = KeyboardNavReducer.setIncognito(
            KeyboardPrefs(incognito = true),
            openDrawerSession,
            passwordConstraints,
            enabled = false
        )
        assertTrue("Guarded setIncognito(false) must not weaken editor noLearning", guardedSetOff.prefs.incognito)
    }

    @Test
    fun clipboardPanelOpensTogglesStaysAllowedOverForcedNumberAndResetsOnFreshEnter() {
        val prefs = KeyboardPrefs()
        val text = InputConstraints(kind = FieldKind.TEXT)

        // Open CLIPBOARD -> unlocked, closes drawer; second tap toggles back to PRIMARY
        val opened = KeyboardNavReducer.openPanel(prefs, SessionState(drawerOpen = true), text, KeyboardPanel.CLIPBOARD)
        assertEquals(KeyboardPanel.CLIPBOARD, opened.session.panel)
        assertFalse(opened.session.panelLocked)
        assertFalse(opened.session.drawerOpen)
        val toggledBack = KeyboardNavReducer.openPanel(prefs, opened.session, text, KeyboardPanel.CLIPBOARD)
        assertEquals(KeyboardPanel.PRIMARY, toggledBack.session.panel)
        assertFalse(toggledBack.session.panelLocked)

        // Allowed over forced NUMBER panel in deriveKeyboardState and restarting enterEditor
        val numConstraints = InputConstraints(
            kind = FieldKind.NUMBER,
            allowChinese = false,
            forcedPanel = KeyboardPanel.NUMBER
        )
        val openOverNum = KeyboardNavReducer.openPanel(prefs, SessionState(), numConstraints, KeyboardPanel.CLIPBOARD)
        assertEquals(KeyboardPanel.CLIPBOARD, deriveKeyboardState(prefs, openOverNum.session, numConstraints).panel)

        val lockedSession = KeyboardNavReducer.togglePanelLock(prefs, openOverNum.session, numConstraints).session
        assertTrue(lockedSession.panelLocked)

        val restarted = KeyboardNavReducer.enterEditor(
            prefs = prefs,
            session = lockedSession,
            constraints = numConstraints,
            rememberedLanguage = null,
            restarting = true
        )
        assertEquals(KeyboardPanel.CLIPBOARD, restarted.session.panel)
        assertTrue(restarted.session.panelLocked)

        // Fresh enter resets CLIPBOARD back to forcedPanel (NUMBER) or PRIMARY (TEXT)
        val freshNum = KeyboardNavReducer.enterEditor(
            prefs = prefs,
            session = lockedSession,
            constraints = numConstraints,
            rememberedLanguage = null,
            restarting = false
        )
        assertEquals(KeyboardPanel.PRIMARY, freshNum.session.panel)
        assertEquals(KeyboardPanel.NUMBER, deriveKeyboardState(prefs, freshNum.session, numConstraints).panel)
        assertFalse(freshNum.session.panelLocked)

        val freshText = KeyboardNavReducer.enterEditor(
            prefs = prefs,
            session = lockedSession,
            constraints = text,
            rememberedLanguage = null,
            restarting = false
        )
        assertEquals(KeyboardPanel.PRIMARY, freshText.session.panel)
        assertFalse(freshText.session.panelLocked)

        // Closing CLIPBOARD on forced NUMBER returns to NUMBER
        val closed = KeyboardNavReducer.closePanel(prefs, openOverNum.session, numConstraints)
        assertEquals(KeyboardPanel.NUMBER, deriveKeyboardState(prefs, closed.session, numConstraints).panel)

        // ClipboardState derived helpers
        val state = ClipboardState(
            entries = listOf(
                ClipboardEntry(id = "p1", text = "pinned", pinned = true),
                ClipboardEntry(id = "u1", text = "recent-1", pinned = false),
                ClipboardEntry(id = "u2", text = "recent-2", pinned = false)
            ),
            recordingEnabled = false,
            pauseReason = ClipboardPauseReason.DISABLED
        )
        assertTrue(state.isPaused)
        assertEquals(1, state.pinnedCount)
        assertEquals(2, state.unpinnedCount)
        assertFalse(ClipboardState().isPaused)
    }

    @Test
    fun candidateExpandTogglesInPrimaryOnlyAndResetsAcrossNavigationAndFreshEditor() {
        val prefs = KeyboardPrefs(language = Language.CHINESE, chineseScheme = ChineseScheme.PINYIN_T9)
        val text = InputConstraints(kind = FieldKind.TEXT)

        val expanded = KeyboardNavReducer.toggleCandidateExpand(prefs, SessionState(), text)
        assertTrue(expanded.session.candidatesExpanded)
        assertTrue(deriveKeyboardState(expanded.prefs, expanded.session, text).candidatesExpanded)

        val collapsedViaToggle = KeyboardNavReducer.toggleCandidateExpand(expanded.prefs, expanded.session, text)
        assertFalse(collapsedViaToggle.session.candidatesExpanded)

        // Collapse is idempotent
        val collapsed = KeyboardNavReducer.collapseCandidates(expanded.prefs, expanded.session)
        assertFalse(collapsed.session.candidatesExpanded)
        assertEquals(
            collapsed.session,
            KeyboardNavReducer.collapseCandidates(collapsed.prefs, collapsed.session).session
        )

        // Guarded off when non-PRIMARY panel or drawer is open
        val symExpand = KeyboardNavReducer.toggleCandidateExpand(
            prefs,
            SessionState(panel = KeyboardPanel.SYMBOL),
            text
        )
        assertFalse(symExpand.session.candidatesExpanded)
        val drawerExpand = KeyboardNavReducer.toggleCandidateExpand(
            prefs,
            SessionState(drawerOpen = true),
            text
        )
        assertFalse(drawerExpand.session.candidatesExpanded)
        assertFalse(
            deriveKeyboardState(
                prefs,
                SessionState(candidatesExpanded = true, drawerOpen = true),
                text
            ).candidatesExpanded
        )
        assertFalse(
            deriveKeyboardState(
                prefs,
                SessionState(candidatesExpanded = true, panel = KeyboardPanel.SYMBOL),
                text
            ).candidatesExpanded
        )

        // Navigation transitions reset candidatesExpanded cleanly
        assertFalse(
            KeyboardNavReducer.setLanguage(prefs, expanded.session, text, Language.ENGLISH).session.candidatesExpanded
        )
        assertFalse(
            KeyboardNavReducer.selectChineseScheme(prefs, expanded.session, text, ChineseScheme.PINYIN_26)
                .session.candidatesExpanded
        )
        val noCn = InputConstraints(kind = FieldKind.PASSWORD, allowChinese = false)
        assertFalse(
            KeyboardNavReducer.selectChineseScheme(prefs, expanded.session, noCn, ChineseScheme.PINYIN_26)
                .session.candidatesExpanded
        )
        assertFalse(
            KeyboardNavReducer.openPanel(prefs, expanded.session, text, KeyboardPanel.SYMBOL).session.candidatesExpanded
        )
        assertFalse(
            KeyboardNavReducer.openPanel(
                prefs,
                expanded.session,
                text,
                KeyboardPanel.PRIMARY
            ).session.candidatesExpanded
        )
        assertFalse(KeyboardNavReducer.closePanel(prefs, expanded.session, text).session.candidatesExpanded)
        assertFalse(KeyboardNavReducer.toggleDrawer(prefs, expanded.session).session.candidatesExpanded)

        // Fresh enterEditor clears candidatesExpanded; restarting preserves on PRIMARY & clamps on forced NUMBER
        assertFalse(
            KeyboardNavReducer.enterEditor(prefs, expanded.session, text, null, restarting = false)
                .session.candidatesExpanded
        )
        assertTrue(
            KeyboardNavReducer.enterEditor(prefs, expanded.session, text, null, restarting = true)
                .session.candidatesExpanded
        )
        val forcedNum =
            InputConstraints(kind = FieldKind.NUMBER, allowChinese = false, forcedPanel = KeyboardPanel.NUMBER)
        assertFalse(
            KeyboardNavReducer.enterEditor(prefs, expanded.session, forcedNum, null, restarting = true)
                .session.candidatesExpanded
        )
    }

    @Test
    fun sketchPanelDefaultsToHandwritingRemembersLastModeManagesTemporaryExpandAndForcedPanel() {
        val text = InputConstraints(kind = FieldKind.TEXT)
        val initialPrefs = KeyboardPrefs()
        assertEquals(SketchMode.HANDWRITING, initialPrefs.preferredSketchMode)

        // Opening SKETCH defaults to HANDWRITING and allows candidate expand
        val opened = KeyboardNavReducer.openPanel(
            initialPrefs,
            SessionState(drawerOpen = true),
            text,
            KeyboardPanel.SKETCH
        )
        assertEquals(KeyboardPanel.SKETCH, opened.session.panel)
        assertFalse(opened.session.drawerOpen)
        assertFalse(opened.session.sketchExpanded)
        val openDerived = deriveKeyboardState(opened.prefs, opened.session, text)
        assertEquals(SketchMode.HANDWRITING, openDerived.sketchMode)
        assertFalse(openDerived.sketchExpanded)

        val candExpanded = KeyboardNavReducer.toggleCandidateExpand(opened.prefs, opened.session, text)
        assertTrue(candExpanded.session.candidatesExpanded)
        assertTrue(deriveKeyboardState(candExpanded.prefs, candExpanded.session, text).candidatesExpanded)

        // Switching to WHITEBOARD persists preferredSketchMode and collapses candidatesExpanded
        val toWhiteboard = KeyboardNavReducer.setSketchMode(
            candExpanded.prefs,
            candExpanded.session,
            SketchMode.WHITEBOARD
        )
        assertEquals(SketchMode.WHITEBOARD, toWhiteboard.prefs.preferredSketchMode)
        assertEquals(SketchMode.WHITEBOARD, toWhiteboard.session.sketchMode)
        assertFalse(toWhiteboard.session.candidatesExpanded)
        assertFalse(
            KeyboardNavReducer.toggleCandidateExpand(toWhiteboard.prefs, toWhiteboard.session, text)
                .session.candidatesExpanded
        )

        // Temporary expand toggles only while SKETCH is open and resets on close, drawer open, or fresh enter
        val expanded = KeyboardNavReducer.toggleSketchExpand(toWhiteboard.prefs, toWhiteboard.session, text)
        assertTrue(expanded.session.sketchExpanded)
        assertTrue(deriveKeyboardState(expanded.prefs, expanded.session, text).sketchExpanded)

        assertFalse(
            KeyboardNavReducer.toggleDrawer(expanded.prefs, expanded.session).session.sketchExpanded
        )
        val closed = KeyboardNavReducer.closePanel(expanded.prefs, expanded.session, text)
        assertEquals(KeyboardPanel.PRIMARY, closed.session.panel)
        assertFalse(closed.session.sketchExpanded)
        assertEquals(SketchMode.WHITEBOARD, closed.prefs.preferredSketchMode)

        // Fresh editor resets transient session, next SKETCH open remembers WHITEBOARD from prefs
        val fresh = KeyboardNavReducer.enterEditor(expanded.prefs, expanded.session, text, null, restarting = false)
        assertEquals(KeyboardPanel.PRIMARY, fresh.session.panel)
        assertFalse(fresh.session.sketchExpanded)
        assertNull(fresh.session.sketchMode)
        val reopened = KeyboardNavReducer.openPanel(fresh.prefs, fresh.session, text, KeyboardPanel.SKETCH)
        assertEquals(SketchMode.WHITEBOARD, deriveKeyboardState(reopened.prefs, reopened.session, text).sketchMode)

        // Allowed over forced NUMBER panel; toggling SKETCH off or closing returns to NUMBER
        val forcedNum =
            InputConstraints(kind = FieldKind.NUMBER, allowChinese = false, forcedPanel = KeyboardPanel.NUMBER)
        val overNum = KeyboardNavReducer.openPanel(fresh.prefs, SessionState(), forcedNum, KeyboardPanel.SKETCH)
        assertEquals(KeyboardPanel.SKETCH, deriveKeyboardState(overNum.prefs, overNum.session, forcedNum).panel)
        val expandedOverNum = KeyboardNavReducer.toggleSketchExpand(overNum.prefs, overNum.session, forcedNum)
        val restarted = KeyboardNavReducer.enterEditor(
            expandedOverNum.prefs,
            expandedOverNum.session,
            forcedNum,
            null,
            restarting = true
        )
        assertEquals(KeyboardPanel.SKETCH, restarted.session.panel)
        assertTrue(restarted.session.sketchExpanded)

        val toggledOff = KeyboardNavReducer.openPanel(
            restarted.prefs,
            restarted.session,
            forcedNum,
            KeyboardPanel.SKETCH
        )
        assertEquals(KeyboardPanel.NUMBER, deriveKeyboardState(toggledOff.prefs, toggledOff.session, forcedNum).panel)
        assertFalse(toggledOff.session.sketchExpanded)

        // toggleSketchExpand is guarded off outside SKETCH
        assertFalse(
            KeyboardNavReducer.toggleSketchExpand(fresh.prefs, SessionState(), text, expanded = true)
                .session.sketchExpanded
        )
    }

    @Test
    fun t9SymbolRailPageTogglesResetsAndPostureOverrideDerivesWithoutMutatingPrefs() {
        val prefs = KeyboardPrefs(language = Language.CHINESE, chineseScheme = ChineseScheme.PINYIN_26)
        val constraints = InputConstraints(kind = FieldKind.TEXT)

        val pageOne = KeyboardNavReducer.toggleT9SymbolRailPage(prefs, SessionState())
        assertEquals(1, pageOne.session.t9SymbolRailPage)
        assertEquals(1, deriveKeyboardState(prefs, pageOne.session, constraints).t9SymbolRailPage)

        val pageZero = KeyboardNavReducer.toggleT9SymbolRailPage(prefs, pageOne.session)
        assertEquals(0, pageZero.session.t9SymbolRailPage)

        val reset = KeyboardNavReducer.resetT9SymbolRailPage(prefs, pageOne.session)
        assertEquals(0, reset.session.t9SymbolRailPage)

        val restarted = KeyboardNavReducer.enterEditor(prefs, pageOne.session, constraints, null, restarting = true)
        assertEquals(1, restarted.session.t9SymbolRailPage)
        val freshEnter = KeyboardNavReducer.enterEditor(prefs, pageOne.session, constraints, null, restarting = false)
        assertEquals(0, freshEnter.session.t9SymbolRailPage)

        val overridden = deriveKeyboardState(
            prefs = prefs,
            session = SessionState(),
            constraints = constraints,
            postureSchemeOverride = ChineseScheme.PINYIN_T9
        )
        assertEquals(ChineseScheme.PINYIN_T9, overridden.effectiveChineseScheme)
        assertEquals(InputMode.PINYIN_T9, overridden.activeMode)
        assertEquals(EngineSchemas.T9_PINYIN, overridden.activeSchemaId)
        assertEquals(ChineseScheme.PINYIN_26, prefs.chineseScheme)

        val cycled = KeyboardNavReducer.cycleChineseScheme(
            prefs = prefs,
            session = pageOne.session,
            constraints = constraints,
            currentScheme = ChineseScheme.PINYIN_T9
        )
        assertEquals(ChineseScheme.XIAOHE_SHUANGPIN, cycled.prefs.chineseScheme)
        assertEquals(0, cycled.session.t9SymbolRailPage)
    }
}
