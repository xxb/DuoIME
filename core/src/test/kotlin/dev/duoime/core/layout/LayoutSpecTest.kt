// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.layout

import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.LangKeyPlacement
import dev.duoime.core.model.Language
import dev.duoime.core.model.SymbolTabId
import dev.duoime.core.model.ToolbarMode
import dev.duoime.core.model.allowsNewline
import dev.duoime.core.model.resolveEffectiveLangKeyPlacement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LayoutSpecTest {
    @Test
    fun qwertySupportsNumberRowShiftLeftLangKeyHostOmissionAndFieldPunctuation() {
        val base = BuiltInLayouts.qwerty()
        assertEquals(InputMode.PINYIN_26, base.mode)
        assertEquals(4, base.rows.size)
        assertEquals(10, base.rows[0].keys.size)
        assertEquals("q", base.rows[0].keys[0].label)
        assertEquals(KeyAction.Engine(KeyCodes.keysymForChar('q')), base.rows[0].keys[0].action)

        // Bottom row: 7 keys with LEFT 中/英, no cursor_pad, universal !?# & ↵ labels, row sum 10.0f
        val bottom = base.rows.last().keys
        assertEquals(7, bottom.size)
        assertEquals(10.0f, base.rows.last().totalWeight, 0.001f)
        assertTrue(bottom.none { it.id == BuiltInLayouts.CURSOR_PAD_KEY_ID || it.action == KeyAction.ToggleCursorPad })
        assertEquals("!?#", bottom[0].label)
        assertEquals("123", bottom[0].secondaryLabel)
        assertEquals(KeyAction.OpenPanel(KeyboardPanel.SYMBOL), bottom[0].action)
        assertEquals(KeyAction.OpenPanel(KeyboardPanel.NUMBER), bottom[0].resolveSecondaryAction())
        assertEquals("中/EN", bottom[1].label)
        assertEquals(KeyAction.ToggleLanguage, bottom[1].action)
        assertTrue(bottom[1].highlighted)
        assertNull(bottom[1].resolveSecondaryAction())
        assertEquals("，", bottom[2].label)
        assertEquals(",", bottom[2].secondaryLabel)
        assertEquals(KeyAction.Text(","), bottom[2].resolveSecondaryAction())
        assertEquals(",", bottom[2].tertiaryLabel)
        assertEquals(KeyAction.Text(","), bottom[2].resolveTertiaryAction())
        assertEquals("拼音", bottom[3].label)
        assertEquals(3.55f, bottom[3].weight, 0.001f)
        assertEquals("。", bottom[4].label)
        assertEquals(".", bottom[4].secondaryLabel)
        assertEquals(KeyAction.Text("."), bottom[4].resolveSecondaryAction())
        assertEquals(".", bottom[4].tertiaryLabel)
        assertEquals(KeyAction.Text("."), bottom[4].resolveTertiaryAction())
        assertEquals("↵", bottom[5].label)
        assertEquals(KeyAction.Newline, bottom[5].action)
        assertEquals(1.00f, bottom[5].weight, 0.001f)
        assertTrue(bottom[5].enabled)
        assertEquals(KeyAction.Enter, bottom[6].action)
        assertEquals(1.5f, bottom[6].weight, 0.001f)

        // HOST and TOOLBAR placements both omit 中/英, keep 6 keys summing to 10.0f, widen Space to 4.20f
        for (placement in listOf(LangKeyPlacement.HOST, LangKeyPlacement.TOOLBAR)) {
            val wideRow = BuiltInLayouts.qwerty(langKeyPlacement = placement).rows.last()
            val wideBottom = wideRow.keys
            assertEquals(6, wideBottom.size)
            assertEquals(10.0f, wideRow.totalWeight, 0.001f)
            assertTrue(wideBottom.none { it.action == KeyAction.ToggleLanguage })
            assertTrue(wideBottom.none { it.action == KeyAction.ToggleCursorPad })
            assertEquals(4.20f, wideBottom.first { it.action == KeyAction.Space }.weight, 0.001f)
            assertEquals(KeyAction.Newline, wideBottom[4].action)
            assertEquals(1.00f, wideBottom[4].weight, 0.001f)
            assertEquals(KeyAction.Enter, wideBottom[5].action)
        }

        // allowNewline = false disables newline key and encodes _nonewline
        val noNewlineQwerty = BuiltInLayouts.qwerty(allowNewline = false)
        assertTrue(noNewlineQwerty.id.endsWith("_nonewline"))
        assertFalse(noNewlineQwerty.rows.last().keys.first { it.action == KeyAction.Newline }.enabled)
        assertFalse(FieldKind.PASSWORD.allowsNewline())
        assertFalse(FieldKind.URI.allowsNewline())
        assertFalse(FieldKind.EMAIL.allowsNewline())
        assertTrue(FieldKind.TEXT.allowsNewline())
        assertTrue(FieldKind.TERMINAL.allowsNewline())

        // URI & EMAIL left punctuation + Traditional badge + password disabled lang key
        val uriBottom = BuiltInLayouts.qwerty(
            englishMode = true,
            fieldKind = FieldKind.URI
        ).rows.last().keys
        assertEquals("/", uriBottom[2].label)
        assertEquals(".", uriBottom[4].label)

        val emailBottom = BuiltInLayouts.qwerty(
            englishMode = true,
            fieldKind = FieldKind.EMAIL,
            variant = ChineseVariant.TRADITIONAL,
            canToggleLanguage = false
        ).rows.last().keys
        assertEquals("@", emailBottom[2].label)
        assertEquals("繁", emailBottom[1].secondaryLabel)
        assertFalse(emailBottom[1].enabled)
        assertNull(emailBottom[1].resolveSecondaryAction())

        val withNumbersShiftedEn = BuiltInLayouts.qwerty(
            includeNumberRow = true,
            shifted = true,
            englishMode = true
        )
        assertEquals(InputMode.ENGLISH, withNumbersShiftedEn.mode)
        assertEquals(5, withNumbersShiftedEn.rows.size)
        val expectedNumSymbols = listOf("!", "@", "#", "$", "%", "^", "&", "*", "(", ")")
        withNumbersShiftedEn.rows[0].keys.forEachIndexed { idx, numKey ->
            val sym = expectedNumSymbols[idx]
            assertEquals(sym, numKey.secondaryLabel)
            assertEquals(KeyAction.Text(sym), numKey.resolveSecondaryAction())
            assertTrue(numKey.allowLongPress)
        }
        assertEquals("1", withNumbersShiftedEn.rows[0].keys[0].label)
        assertEquals("Q", withNumbersShiftedEn.rows[1].keys[0].label)
        assertEquals(KeyAction.Text("Q"), withNumbersShiftedEn.rows[1].keys[0].action)
        assertEquals("`", withNumbersShiftedEn.rows[1].keys[0].secondaryLabel)
        assertEquals(KeyAction.Text("`"), withNumbersShiftedEn.rows[1].keys[0].resolveSecondaryAction())
        assertEquals("q", withNumbersShiftedEn.rows[1].keys[0].tertiaryLabel)
        assertEquals(KeyAction.Text("q"), withNumbersShiftedEn.rows[1].keys[0].resolveTertiaryAction())

        // Chinese QWERTY comma/period expose ASCII ',' and '.' on both secondary & tertiary; English/URI/EMAIL keep null
        assertEquals(",", bottom[2].secondaryLabel)
        assertEquals(KeyAction.Text(","), bottom[2].resolveSecondaryAction())
        assertEquals(",", bottom[2].tertiaryLabel)
        assertEquals(KeyAction.Text(","), bottom[2].resolveTertiaryAction())
        assertEquals(".", bottom[4].secondaryLabel)
        assertEquals(KeyAction.Text("."), bottom[4].resolveSecondaryAction())
        assertEquals(".", bottom[4].tertiaryLabel)
        assertEquals(KeyAction.Text("."), bottom[4].resolveTertiaryAction())
        assertNull(uriBottom[2].resolveSecondaryAction())
        assertNull(uriBottom[2].resolveTertiaryAction())
        assertNull(uriBottom[4].resolveSecondaryAction())
        assertNull(uriBottom[4].resolveTertiaryAction())
        assertNull(emailBottom[2].resolveSecondaryAction())
        assertNull(emailBottom[2].resolveTertiaryAction())
        val enComma = BuiltInLayouts.qwerty(englishMode = true).rows.last().keys.first { it.id == "comma" }
        assertNull(enComma.resolveSecondaryAction())
        assertNull(enComma.resolveTertiaryAction())

        // Chinese 26-key flick ASCII dynamically follows Shift state (Shift off -> lowercase, Shift on -> uppercase)
        val asciiDownCn = BuiltInLayouts.qwerty(chineseSwipeDownLowercaseAscii = true)
        assertTrue(asciiDownCn.id.contains("_ascii_down"))
        val asciiDownCnQ = asciiDownCn.rows[0].keys[0]
        assertEquals("q", asciiDownCnQ.tertiaryLabel)
        assertEquals(KeyAction.Text("q"), asciiDownCnQ.resolveTertiaryAction())
        val shiftedAsciiDownCnQ = BuiltInLayouts.qwerty(
            shifted = true,
            englishMode = false,
            chineseSwipeDownLowercaseAscii = true
        ).rows[0].keys[0]
        assertEquals("Q", shiftedAsciiDownCnQ.tertiaryLabel)
        assertEquals(KeyAction.Text("Q"), shiftedAsciiDownCnQ.resolveTertiaryAction())
        val asciiDownEn = BuiltInLayouts.qwerty(englishMode = true, chineseSwipeDownLowercaseAscii = true)
        assertFalse(asciiDownEn.id.contains("_ascii_down"))
        assertEquals(KeyAction.Text("Q"), asciiDownEn.rows[0].keys[0].resolveTertiaryAction())

        // Unshifted Chinese letter keys flick to direct lowercase ASCII; shifted flick to direct uppercase ASCII
        val unshiftedQ = base.rows[0].keys[0]
        assertEquals("1", unshiftedQ.secondaryLabel)
        assertEquals("q", unshiftedQ.tertiaryLabel)
        assertEquals(KeyAction.Text("q"), unshiftedQ.resolveTertiaryAction())
        val shiftedCnQ = BuiltInLayouts.qwerty(shifted = true, englishMode = false).rows[0].keys[0]
        assertEquals("Q", shiftedCnQ.label)
        assertEquals(KeyAction.Text("Q"), shiftedCnQ.action)
        assertEquals("Q", shiftedCnQ.tertiaryLabel)
        assertEquals(KeyAction.Text("Q"), shiftedCnQ.resolveTertiaryAction())
        val lockedCnLayout = BuiltInLayouts.qwerty(shifted = true, englishMode = false, shiftLocked = true)
        assertTrue(lockedCnLayout.id.endsWith("_caps"))
        assertEquals("CAPS", lockedCnLayout.rows[2].keys.first { it.id == "shift" }.label)
        assertEquals(
            listOf(
                dev.duoime.core.model.ShiftState.OFF,
                dev.duoime.core.model.ShiftState.ONCE,
                dev.duoime.core.model.ShiftState.LOCKED
            ),
            dev.duoime.core.model.ShiftState.entries
        )
        // English unshifted letter keys route tertiary uppercase through KeyAction.Text
        val unshiftedEnQ = BuiltInLayouts.qwerty(shifted = false, englishMode = true).rows[0].keys[0]
        assertEquals(KeyAction.Text("Q"), unshiftedEnQ.resolveTertiaryAction())
        val disabledQ = unshiftedQ.copy(enabled = false)
        assertNull(disabledQ.resolveSecondaryAction())
        assertNull(disabledQ.resolveTertiaryAction())
    }

    @Test
    fun t9FiveByFourLayoutSwitchesCleanlyBetweenIdleAndComposingStates() {
        val idle = BuiltInLayouts.t9(isComposing = false)
        assertEquals(InputMode.PINYIN_T9, idle.mode)
        assertEquals(listOf(1f, 1f, 1f, 1f, 1f), idle.columnWeights)
        assertEquals(4, idle.rows.size)

        // Row 0 Col 0 is t9_left_slot (rowSpan=3, isSlot=true)
        val slot = idle.rows[0].keys[0]
        assertEquals(BuiltInLayouts.T9_LEFT_SLOT_ID, slot.id)
        assertTrue(slot.isSlot)
        assertEquals(3, slot.rowSpan)

        // Idle key 1 = "、" with long-press "1"; digits 2..9 allow long-press; row 1 right = "！"
        val idleKey1 = idle.rows[0].keys[1]
        assertEquals("、", idleKey1.label)
        assertEquals(KeyAction.Text("、"), idleKey1.action)
        assertEquals(KeyAction.Text("1"), idleKey1.resolveSecondaryAction())
        assertEquals(KeyAction.Text("2"), idle.rows[0].keys[2].resolveSecondaryAction())
        assertEquals("！", idle.rows[1].keys.last().label)
        // Row 2 Col 4 is dedicated Newline (rowSpan = 1) directly above Row 3 Col 4 Enter (rowSpan = 1)
        val row2Right = idle.rows[2].keys.last()
        assertEquals("↵", row2Right.label)
        assertEquals(KeyAction.Newline, row2Right.action)
        assertEquals(1, row2Right.rowSpan)
        assertTrue(row2Right.enabled)

        val t9NoNewline = BuiltInLayouts.t9(allowNewline = false)
        assertTrue(t9NoNewline.id.endsWith("_nonewline"))
        assertFalse(t9NoNewline.rows[2].keys.last().enabled)

        // Row 3 GRID: [!?# 1.0, 123 0.75, 中/英 0.75, 空格 1.50 (secondary "0"), ⏎ 1.0] (total 5.0f, no cursor_pad)
        val row3Grid = idle.rows[3].keys
        assertEquals(5, row3Grid.size)
        assertEquals(5.0f, idle.rows[3].totalWeight, 0.001f)
        assertTrue(
            row3Grid.none { it.id == BuiltInLayouts.CURSOR_PAD_KEY_ID || it.action == KeyAction.ToggleCursorPad }
        )
        assertEquals("!?#", row3Grid[0].label)
        assertEquals(KeyAction.OpenPanel(KeyboardPanel.SYMBOL), row3Grid[0].action)
        assertEquals(KeyAction.OpenPanel(KeyboardPanel.NUMBER), row3Grid[1].action)
        assertEquals("En", row3Grid[1].secondaryLabel)
        assertEquals(KeyAction.EnterOneShotEnglish, row3Grid[1].resolveSecondaryAction())
        assertTrue(row3Grid[1].allowLongPress)
        assertEquals(0.75f, row3Grid[1].weight, 0.001f)
        val t9NoLang = BuiltInLayouts.t9(canToggleLanguage = false)
        val noLangNumKey = t9NoLang.rows[3].keys[1]
        assertNull(noLangNumKey.secondaryLabel)
        assertNull(noLangNumKey.resolveSecondaryAction())
        assertFalse(noLangNumKey.allowLongPress)
        assertEquals(KeyAction.ToggleLanguage, row3Grid[2].action)
        assertEquals(0.75f, row3Grid[2].weight, 0.001f)
        assertEquals(1.50f, row3Grid[3].weight, 0.001f)
        assertEquals(KeyAction.Text("0"), row3Grid[3].resolveSecondaryAction())
        assertEquals(KeyAction.Enter, row3Grid[4].action)
        assertEquals(1, row3Grid[4].rowSpan)

        // Composing state: key 1 = "分词" (apostrophe, no long-press); row 1 right = "重输" (ClearPreedit);
        // digits 2..9 and space disable long-press; no cursor_pad present
        val comp = BuiltInLayouts.t9(isComposing = true)
        val compKey1 = comp.rows[0].keys[1]
        assertEquals("分词", compKey1.label)
        assertEquals(KeyAction.Engine(KeyCodes.KEYSYM_APOSTROPHE), compKey1.action)
        assertNull(compKey1.resolveSecondaryAction())
        assertNull(comp.rows[0].keys[2].resolveSecondaryAction())
        assertEquals(KeyAction.ClearPreedit, comp.rows[1].keys.last().action)
        assertNull(comp.rows[3].keys.first { it.action == KeyAction.Space }.resolveSecondaryAction())
        assertTrue(comp.rows[3].keys.none { it.action == KeyAction.ToggleCursorPad })

        // HOST and TOOLBAR placements both omit 中/英 -> [!?# 1.0, 123 1.0, 空格 2.0, ⏎ 1.0] (total 5.0f)
        for (placement in listOf(LangKeyPlacement.HOST, LangKeyPlacement.TOOLBAR)) {
            val wideRow3Spec = BuiltInLayouts.t9(langKeyPlacement = placement).rows[3]
            val wideRow3 = wideRow3Spec.keys
            assertEquals(4, wideRow3.size)
            assertEquals(5.0f, wideRow3Spec.totalWeight, 0.001f)
            assertTrue(wideRow3.none { it.action == KeyAction.ToggleLanguage })
            assertTrue(wideRow3.none { it.action == KeyAction.ToggleCursorPad })
            assertEquals(1.0f, wideRow3[1].weight, 0.001f)
            assertEquals(2.0f, wideRow3[2].weight, 0.001f)
            assertEquals(KeyAction.Enter, wideRow3[3].action)
        }
    }

    @Test
    fun resolveEffectiveLangKeyPlacementFallsBackToGridWhenToolbarHidden() {
        assertEquals(
            LangKeyPlacement.TOOLBAR,
            resolveEffectiveLangKeyPlacement(LangKeyPlacement.TOOLBAR, ToolbarMode.FULL)
        )
        assertEquals(
            LangKeyPlacement.GRID,
            resolveEffectiveLangKeyPlacement(LangKeyPlacement.TOOLBAR, ToolbarMode.CANDIDATE_ONLY)
        )
        assertEquals(
            LangKeyPlacement.GRID,
            resolveEffectiveLangKeyPlacement(LangKeyPlacement.TOOLBAR, ToolbarMode.NONE)
        )
        for (mode in ToolbarMode.entries) {
            assertEquals(LangKeyPlacement.GRID, resolveEffectiveLangKeyPlacement(LangKeyPlacement.GRID, mode))
            assertEquals(LangKeyPlacement.HOST, resolveEffectiveLangKeyPlacement(LangKeyPlacement.HOST, mode))
        }
    }

    @Test
    fun numberPadAdaptsOperatorsToFieldKindAndDisablesBackOnForcedNumericFields() {
        val textPad = BuiltInLayouts.numberPad(FieldKind.TEXT)
        assertEquals(KeyboardPanel.NUMBER, textPad.panel)
        assertEquals(listOf(1f, 1f, 1f, 1f, 1f), textPad.columnWeights)
        assertEquals(listOf("+", "-", "*"), listOf(0, 1, 2).map { textPad.rows[it].keys[0].label })
        assertEquals("/", textPad.rows[2].keys[4].label)
        assertEquals("!?#", textPad.rows[3].keys[0].label)
        assertTrue(textPad.rows[3].keys[1].enabled)

        val phonePad = BuiltInLayouts.numberPad(FieldKind.PHONE)
        assertEquals(listOf("+", "*", "#"), listOf(0, 1, 2).map { phonePad.rows[it].keys[0].label })
        assertEquals("(", phonePad.rows[2].keys[4].label)
        assertFalse(phonePad.rows[3].keys[1].enabled)

        val datePad = BuiltInLayouts.numberPad(FieldKind.DATETIME)
        assertEquals(listOf(":", "-", "/"), listOf(0, 1, 2).map { datePad.rows[it].keys[0].label })
        assertEquals(".", datePad.rows[2].keys[4].label)
        assertFalse(datePad.rows[3].keys[1].enabled)

        val ids = textPad.rows.flatMap { it.keys }.map { it.id }
        assertEquals(ids.size, ids.toSet().size)

        // TEXT and TERMINAL number pads expose Unicode superscript (up/long-press) and subscript (down) flicks on digits and +/-
        for (padKind in listOf(FieldKind.TEXT, FieldKind.TERMINAL)) {
            val pad = BuiltInLayouts.numberPad(padKind)
            val padDigits = pad.rows.flatMap { it.keys }.filter { it.id.startsWith("digit_") }
            assertEquals("Expected 10 digits on $padKind numpad", 10, padDigits.size)
            padDigits.forEach { digitKey ->
                val digitChar = digitKey.label.single()
                assertEquals(MathScriptCatalog.superscriptCharOf(digitChar)?.toString(), digitKey.secondaryLabel)
                assertEquals(MathScriptCatalog.subscriptCharOf(digitChar)?.toString(), digitKey.tertiaryLabel)
                assertEquals(KeyAction.Text(digitKey.secondaryLabel!!), digitKey.resolveSecondaryAction())
                assertEquals(KeyAction.Text(digitKey.tertiaryLabel!!), digitKey.resolveTertiaryAction())
                assertTrue(digitKey.allowLongPress)
            }
            val padPlus = pad.rows[0].keys[0]
            val padMinus = pad.rows[1].keys[0]
            assertEquals("⁺", padPlus.secondaryLabel)
            assertEquals("₊", padPlus.tertiaryLabel)
            assertEquals("⁻", padMinus.secondaryLabel)
            assertEquals("₋", padMinus.tertiaryLabel)
        }

        // Number-row shifted symbols and script flicks stay isolated from numeric/phone/date/password/URI/email & Symbols digits
        val isolatedPads = listOf(
            phonePad,
            datePad,
            BuiltInLayouts.numberPad(FieldKind.NUMBER),
            BuiltInLayouts.numberPad(FieldKind.DECIMAL),
            BuiltInLayouts.numberPad(FieldKind.SIGNED_NUMBER),
            BuiltInLayouts.numberPad(FieldKind.PASSWORD),
            BuiltInLayouts.numberPad(FieldKind.URI),
            BuiltInLayouts.numberPad(FieldKind.EMAIL),
            BuiltInLayouts.symbolsV0()
        )
        for (pad in isolatedPads) {
            val padDigits = pad.rows.flatMap { it.keys }.filter { it.id.startsWith("digit_") }
            assertTrue(padDigits.isNotEmpty())
            padDigits.forEach { digitKey ->
                assertNull(digitKey.secondaryLabel)
                assertNull(digitKey.tertiaryLabel)
                assertNull(digitKey.resolveSecondaryAction())
                assertFalse(digitKey.allowLongPress)
            }
        }
    }

    @Test
    fun symbolCatalogOrdersContextAwareTabsAndSymbolsCleanly() {
        val termTabs = SymbolCatalog.orderedTabsFor(FieldKind.TERMINAL, Language.ENGLISH)
        assertEquals(SymbolTabId.CLI, termTabs.first().id)
        assertEquals("|", SymbolCatalog.symbolsFor(SymbolTabId.COMMON, FieldKind.TERMINAL, Language.ENGLISH).first())
        assertEquals(
            termTabs.indexOfFirst { it.id == SymbolTabId.MATH_UNIT } + 1,
            termTabs.indexOfFirst { it.id == SymbolTabId.SUPERSCRIPT_SUBSCRIPT }
        )

        val cnTabs = SymbolCatalog.orderedTabsFor(FieldKind.TEXT, Language.CHINESE)
        assertEquals(SymbolTabId.COMMON, cnTabs[0].id)
        assertEquals(SymbolTabId.CHINESE, cnTabs[1].id)
        assertEquals("，", SymbolCatalog.symbolsFor(SymbolTabId.COMMON, FieldKind.TEXT, Language.CHINESE).first())
        assertEquals(
            cnTabs.indexOfFirst { it.id == SymbolTabId.MATH_UNIT } + 1,
            cnTabs.indexOfFirst { it.id == SymbolTabId.SUPERSCRIPT_SUBSCRIPT }
        )

        val enTabs = SymbolCatalog.orderedTabsFor(FieldKind.TEXT, Language.ENGLISH)
        assertEquals(SymbolTabId.COMMON, enTabs[0].id)
        assertEquals(SymbolTabId.ENGLISH, enTabs[1].id)
        assertEquals(",", SymbolCatalog.symbolsFor(SymbolTabId.COMMON, FieldKind.TEXT, Language.ENGLISH).first())
        assertEquals(
            enTabs.indexOfFirst { it.id == SymbolTabId.MATH_UNIT } + 1,
            enTabs.indexOfFirst { it.id == SymbolTabId.SUPERSCRIPT_SUBSCRIPT }
        )

        val mathSymbols = SymbolCatalog.symbolsFor(SymbolTabId.MATH_UNIT, FieldKind.TEXT, Language.CHINESE)
        assertEquals(36, mathSymbols.size)
        assertEquals(36, mathSymbols.toSet().size)
        assertTrue(mathSymbols.containsAll(listOf("ⁿ", "₁", "₂", "ₙ")))
        assertTrue(SymbolCatalog.sectionsFor(SymbolTabId.COMMON, FieldKind.TEXT, Language.CHINESE).isEmpty())
        assertTrue(SymbolCatalog.sectionsFor(SymbolTabId.MATH_UNIT, FieldKind.TEXT, Language.CHINESE).isEmpty())

        val supSubSections = SymbolCatalog.sectionsFor(
            SymbolTabId.SUPERSCRIPT_SUBSCRIPT,
            FieldKind.TEXT,
            Language.CHINESE
        )
        assertEquals(3, supSubSections.size)
        assertEquals(SymbolSectionKind.SUPERSCRIPT, supSubSections[0].kind)
        assertEquals(SymbolTilePlacement.TOP_END, supSubSections[0].placement)
        assertEquals(24, supSubSections[0].symbols.size)
        assertEquals(SymbolSectionKind.SUBSCRIPT, supSubSections[1].kind)
        assertEquals(SymbolTilePlacement.BOTTOM_END, supSubSections[1].placement)
        assertEquals(24, supSubSections[1].symbols.size)
        assertEquals(SymbolSectionKind.VARIABLES, supSubSections[2].kind)
        assertEquals(SymbolTilePlacement.CENTER, supSubSections[2].placement)
        assertEquals(12, supSubSections[2].symbols.size)

        val supSubSymbols = SymbolCatalog.symbolsFor(
            SymbolTabId.SUPERSCRIPT_SUBSCRIPT,
            FieldKind.TEXT,
            Language.CHINESE
        )
        assertEquals(supSubSections.flatMap { it.symbols }, supSubSymbols)
        assertEquals(60, supSubSymbols.size)
        assertEquals(60, supSubSymbols.toSet().size)

        // EMOJI & KAOMOJI tab ordering across Chinese, English, and Terminal
        assertEquals(SymbolTabId.EMOJI, cnTabs[2].id)
        assertEquals(SymbolTabId.KAOMOJI, cnTabs[3].id)
        assertEquals(SymbolTabId.EMOJI, enTabs[2].id)
        assertEquals(SymbolTabId.KAOMOJI, enTabs[3].id)
        assertEquals(SymbolTabId.EMOJI, termTabs[termTabs.size - 2].id)
        assertEquals(SymbolTabId.KAOMOJI, termTabs.last().id)

        // sectionsFor overload prepends RECENT section only when sanitized recents are present
        val emojiNoRecents = SymbolCatalog.sectionsFor(
            SymbolTabId.EMOJI,
            FieldKind.TEXT,
            Language.CHINESE,
            recentEmojis = emptyList(),
            recentKaomoji = emptyList()
        )
        assertEquals(7, emojiNoRecents.size)
        assertTrue(emojiNoRecents.none { it.kind == SymbolSectionKind.RECENT })

        val emojiWithRecents = SymbolCatalog.sectionsFor(
            SymbolTabId.EMOJI,
            FieldKind.TEXT,
            Language.CHINESE,
            recentEmojis = listOf("😂", "bogus"),
            recentKaomoji = emptyList()
        )
        assertEquals(8, emojiWithRecents.size)
        assertEquals(SymbolSectionKind.RECENT, emojiWithRecents.first().kind)
        assertEquals(listOf("😂"), emojiWithRecents.first().symbols)

        val kaomojiWithRecents = SymbolCatalog.sectionsFor(
            SymbolTabId.KAOMOJI,
            FieldKind.TEXT,
            Language.CHINESE,
            recentEmojis = emptyList(),
            recentKaomoji = listOf("QAQ", "invalid")
        )
        assertEquals(7, kaomojiWithRecents.size)
        assertEquals(SymbolSectionKind.RECENT, kaomojiWithRecents.first().kind)
        assertEquals(listOf("QAQ"), kaomojiWithRecents.first().symbols)
    }

    @Test
    fun keysymConversionsRoundTripAsciiAndUnicode() {
        assertEquals(0x61, KeyCodes.keysymForChar('a'))
        assertEquals('a', KeyCodes.charForKeysym(0x61))
        assertEquals(KeyCodes.KEYSYM_APOSTROPHE, KeyCodes.keysymForChar('\''))
        assertEquals(KeyCodes.KEYSYM_RETURN, KeyCodes.keysymForChar('\n'))
        assertEquals(KeyCodes.KEYSYM_BACKSPACE, KeyCodes.keysymForChar('\b'))
        assertNull(KeyCodes.charForKeysym(KeyCodes.KEYSYM_RETURN))

        val cjkKeysym = KeyCodes.keysymForChar('中')
        assertEquals('中', KeyCodes.charForKeysym(cjkKeysym))
        assertEquals(0x00e9, KeyCodes.keysymForChar('é'))
        assertEquals('é', KeyCodes.charForKeysym(0x00e9))
        assertEquals(KeyCodes.KEYSYM_NO_SYMBOL, KeyCodes.keysymForChar('\u0000'))
        assertNull(KeyCodes.charForKeysym(KeyCodes.KEYSYM_NO_SYMBOL))
        assertNull(KeyCodes.charForKeysym(0x0100_0000))
    }

    @Test
    fun numberRowQwertyRedistributesQThroughMSecondarySymbolsWithZeroDuplication() {
        val allAsciiPunctuation = ("!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~").map { it.toString() }.toSet()
        for (englishMode in listOf(false, true)) {
            for (fieldKind in listOf(FieldKind.TEXT, FieldKind.TERMINAL)) {
                val layout = BuiltInLayouts.qwerty(
                    includeNumberRow = true,
                    englishMode = englishMode,
                    fieldKind = fieldKind
                )
                assertEquals(5, layout.rows.size)
                val upperSecondaryKeys = layout.rows[0].keys +
                    layout.rows[1].keys +
                    layout.rows[2].keys +
                    layout.rows[3].keys.filter { it.id.startsWith("key_") }
                assertEquals(36, upperSecondaryKeys.size)
                val secondaryLabels = upperSecondaryKeys.map { key ->
                    val label = key.secondaryLabel
                    assertFalse("Missing secondary label on ${key.id}", label.isNullOrEmpty())
                    assertEquals(KeyAction.Text(label!!), key.resolveSecondaryAction())
                    label
                }
                val bottomPunctSymbols = layout.rows[4].keys
                    .filter { it.id == "comma" || it.id == "period" }
                    .flatMap { key ->
                        setOfNotNull(
                            (key.action as? KeyAction.Text)?.text,
                            (key.resolveSecondaryAction() as? KeyAction.Text)?.text,
                            (key.resolveTertiaryAction() as? KeyAction.Text)?.text
                        )
                    }
                val combinedPrimaryScreenSymbols = secondaryLabels + bottomPunctSymbols
                assertEquals(combinedPrimaryScreenSymbols.size, combinedPrimaryScreenSymbols.toSet().size)
                assertTrue(combinedPrimaryScreenSymbols.toSet().containsAll(allAsciiPunctuation))
            }
        }
    }
}
