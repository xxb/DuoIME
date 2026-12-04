// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import dev.duoime.core.layout.BuiltInLayouts
import dev.duoime.core.layout.KeyRowSpec
import dev.duoime.core.layout.KeySpec
import dev.duoime.core.layout.LayoutSpec
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.EnterBehavior
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.FeedbackKeyBounds
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.LangKeyPlacement
import dev.duoime.core.model.Language
import dev.duoime.ui.i18n.KeyGridLabels
import dev.duoime.ui.panel.RepeatableButtonDispatch
import dev.duoime.ui.panel.applyRepeatablePanelActionSemantics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyGridAccessibilityTest {

    private val enLabels = KeyGridLabels(
        sym = "Sym",
        langToggle = "CN/EN",
        variantTradBadge = "Trad",
        pinyinSpace = "Pinyin",
        englishSpace = "English",
        t9Space = "Space",
        newline = "Newline",
        t9Split = "Split",
        t9Clear = "Clear",
        back = "Back",
        swap = "Swap",
        dismiss = "Hide"
    )
    private val strings = KeyGridAccessibilityStrings.DEFAULT

    @Test
    fun accessibilityGateActivatesOnlyWhenServiceOrOverrideIsEnabled() {
        assertFalse(
            resolveKeyGridAccessibilityActive(isAccessibilityEnabled = false, isTouchExplorationEnabled = false)
        )
        assertTrue(resolveKeyGridAccessibilityActive(isAccessibilityEnabled = true, isTouchExplorationEnabled = false))
        assertTrue(resolveKeyGridAccessibilityActive(isAccessibilityEnabled = false, isTouchExplorationEnabled = true))
        assertTrue(resolveKeyGridAccessibilityActive(isAccessibilityEnabled = true, isTouchExplorationEnabled = true))
        assertTrue(
            resolveKeyGridAccessibilityActive(
                isAccessibilityEnabled = false,
                isTouchExplorationEnabled = false,
                override = true
            )
        )
        assertFalse(
            resolveKeyGridAccessibilityActive(
                isAccessibilityEnabled = true,
                isTouchExplorationEnabled = true,
                override = false
            )
        )
    }

    @Test
    fun qwertySpecsSpeakLettersShiftStatesLangStatesEnterBehaviorsAndSecondaryActions() {
        val cnUnshifted = BuiltInLayouts.qwerty(
            includeNumberRow = false,
            shifted = false,
            englishMode = false,
            variant = ChineseVariant.TRADITIONAL,
            langKeyPlacement = LangKeyPlacement.GRID,
            allowNewline = true
        )
        val cnKeys = extractAccessibleKeys(cnUnshifted).associateBy { it.id }

        val qSpec = resolveKeyAccessibilitySpec(cnKeys.getValue("key_q"), enLabels, strings)
        assertEquals("q", qSpec.contentDescription)
        assertNull(qSpec.stateDescription)
        assertEquals("Input 1", qSpec.secondaryActionLabel)

        val aSpec = resolveKeyAccessibilitySpec(cnKeys.getValue("key_a"), enLabels, strings)
        assertEquals("a", aSpec.contentDescription)
        assertEquals("Input @", aSpec.secondaryActionLabel)

        val shiftUnshifted = resolveKeyAccessibilitySpec(cnKeys.getValue("shift"), enLabels, strings)
        assertEquals("Shift", shiftUnshifted.contentDescription)
        assertEquals("Lowercase", shiftUnshifted.stateDescription)
        assertNull(shiftUnshifted.secondaryActionLabel)

        val symSpec = resolveKeyAccessibilitySpec(cnKeys.getValue("mode_sym"), enLabels, strings)
        assertEquals("Symbols", symSpec.contentDescription)
        assertEquals("Numbers", symSpec.secondaryActionLabel)

        val langCnTrad = resolveKeyAccessibilitySpec(cnKeys.getValue("mode_lang"), enLabels, strings)
        assertEquals("Switch language", langCnTrad.contentDescription)
        assertEquals("Chinese, Traditional", langCnTrad.stateDescription)

        val spacePinyin = resolveKeyAccessibilitySpec(cnKeys.getValue("space"), enLabels, strings)
        assertEquals("Space, Pinyin", spacePinyin.contentDescription)

        val cursorCollapsed = resolveKeyAccessibilitySpec(
            cnKeys.getValue(BuiltInLayouts.CURSOR_PAD_KEY_ID),
            enLabels,
            strings,
            cursorPadExpanded = false
        )
        assertEquals(strings.cursorPad, cursorCollapsed.contentDescription)
        assertNull(cursorCollapsed.stateDescription)
        assertEquals("Open arrow keys", cursorCollapsed.primaryActionLabel)

        val cursorExpanded = resolveKeyAccessibilitySpec(
            cnKeys.getValue(BuiltInLayouts.CURSOR_PAD_KEY_ID),
            enLabels,
            strings,
            cursorPadExpanded = true
        )
        assertEquals("Arrow keys open", cursorExpanded.stateDescription)
        assertEquals("Close arrow keys", cursorExpanded.primaryActionLabel)

        assertEquals(
            "Backspace",
            resolveKeyAccessibilitySpec(cnKeys.getValue("backspace"), enLabels, strings).contentDescription
        )
        assertEquals(
            "Newline",
            resolveKeyAccessibilitySpec(cnKeys.getValue("newline"), enLabels, strings).contentDescription
        )

        // Shifted English with number row + Simplified/English lang toggle + no newline + all EnterBehaviors
        val enShifted = BuiltInLayouts.qwerty(
            includeNumberRow = true,
            shifted = true,
            englishMode = true,
            variant = ChineseVariant.SIMPLIFIED,
            langKeyPlacement = LangKeyPlacement.GRID,
            allowNewline = false
        )
        val enKeys = extractAccessibleKeys(enShifted).associateBy { it.id }

        val capitalQ = resolveKeyAccessibilitySpec(enKeys.getValue("key_q"), enLabels, strings)
        assertEquals("Capital Q", capitalQ.contentDescription)
        assertEquals("Input `", capitalQ.secondaryActionLabel)

        val shiftShifted = resolveKeyAccessibilitySpec(enKeys.getValue("shift"), enLabels, strings)
        assertEquals("Uppercase", shiftShifted.stateDescription)

        val langEn = resolveKeyAccessibilitySpec(enKeys.getValue("mode_lang"), enLabels, strings)
        assertEquals("English", langEn.stateDescription)

        val spaceEn = resolveKeyAccessibilitySpec(enKeys.getValue("space"), enLabels, strings)
        assertEquals("Space, English", spaceEn.contentDescription)
        assertFalse(enKeys.getValue("newline").enabled)

        // TOOLBAR placement omits GRID mode_lang cleanly
        val toolbarQwerty = BuiltInLayouts.qwerty(langKeyPlacement = LangKeyPlacement.TOOLBAR)
        assertTrue(extractAccessibleKeys(toolbarQwerty).none { it.id == "mode_lang" })

        // EnterBehavior variants
        val enterKey = cnKeys.getValue("enter")
        val enterBehaviors = listOf(
            EnterBehavior.Newline to "Enter",
            EnterBehavior.EditorAction(EditorContext.IME_ACTION_SEND) to "Send",
            EnterBehavior.EditorAction(EditorContext.IME_ACTION_SEARCH) to "Search",
            EnterBehavior.EditorAction(EditorContext.IME_ACTION_GO) to "Go",
            EnterBehavior.EditorAction(EditorContext.IME_ACTION_DONE) to "Done",
            EnterBehavior.EditorAction(EditorContext.IME_ACTION_NEXT) to "Next",
            EnterBehavior.EditorAction(EditorContext.IME_ACTION_PREVIOUS) to "Previous",
            EnterBehavior.EditorAction(0x7f) to "Confirm"
        )
        for ((behavior, expected) in enterBehaviors) {
            assertEquals(
                expected,
                resolveKeyAccessibilitySpec(enterKey, enLabels, strings, enterBehavior = behavior).contentDescription
            )
        }
    }

    @Test
    fun t9NumpadAndSymbolsSpecsExcludeSlotsAndFormatEveryKeyCleanly() {
        val t9Idle = BuiltInLayouts.t9(isComposing = false, langKeyPlacement = LangKeyPlacement.GRID)
        val t9IdleKeys = extractAccessibleKeys(t9Idle)
        assertTrue(t9IdleKeys.none { it.isSlot || it.id == BuiltInLayouts.T9_LEFT_SLOT_ID })
        val t9IdleMap = t9IdleKeys.associateBy { it.id }

        val t9Key2 = resolveKeyAccessibilitySpec(t9IdleMap.getValue("t9_2"), enLabels, strings)
        assertEquals("2, A B C", t9Key2.contentDescription)
        assertEquals("Input 2", t9Key2.secondaryActionLabel)

        val t9Key9 = resolveKeyAccessibilitySpec(t9IdleMap.getValue("t9_9"), enLabels, strings)
        assertEquals("9, W X Y Z", t9Key9.contentDescription)
        assertEquals("Input 9", t9Key9.secondaryActionLabel)

        val t9Key1Idle = resolveKeyAccessibilitySpec(t9IdleMap.getValue("t9_1"), enLabels, strings)
        assertEquals("、", t9Key1Idle.contentDescription)
        assertEquals("Input 1", t9Key1Idle.secondaryActionLabel)

        val t9SpaceIdle = resolveKeyAccessibilitySpec(t9IdleMap.getValue("t9_space"), enLabels, strings)
        assertEquals("Space", t9SpaceIdle.contentDescription)
        assertEquals("Input 0", t9SpaceIdle.secondaryActionLabel)

        assertEquals(
            "Numbers",
            resolveKeyAccessibilitySpec(t9IdleMap.getValue("t9_num"), enLabels, strings).contentDescription
        )
        assertEquals(
            "Symbols",
            resolveKeyAccessibilitySpec(t9IdleMap.getValue("t9_sym"), enLabels, strings).contentDescription
        )

        val t9Comp = BuiltInLayouts.t9(isComposing = true, language = Language.CHINESE)
        val t9CompMap = extractAccessibleKeys(t9Comp).associateBy { it.id }
        val t9Key2Comp = resolveKeyAccessibilitySpec(t9CompMap.getValue("t9_2"), enLabels, strings)
        assertEquals("2, A B C", t9Key2Comp.contentDescription)
        assertNull(t9Key2Comp.secondaryActionLabel)

        val t9Key1Comp = resolveKeyAccessibilitySpec(t9CompMap.getValue("t9_1"), enLabels, strings)
        assertEquals("Split", t9Key1Comp.contentDescription)
        assertNull(t9Key1Comp.secondaryActionLabel)

        assertEquals(
            "Clear",
            resolveKeyAccessibilitySpec(t9CompMap.getValue("t9_clear"), enLabels, strings).contentDescription
        )
        assertNull(resolveKeyAccessibilitySpec(t9CompMap.getValue("t9_space"), enLabels, strings).secondaryActionLabel)

        // Numpad: num_space speaks "Space" (never "␣"); num_back disabled in forced NUMBER field
        val numText = extractAccessibleKeys(BuiltInLayouts.numberPad(FieldKind.TEXT)).associateBy { it.id }
        assertEquals(
            "Space",
            resolveKeyAccessibilitySpec(numText.getValue("num_space"), enLabels, strings).contentDescription
        )
        assertTrue(numText.getValue("num_back").enabled)

        val numForced = extractAccessibleKeys(BuiltInLayouts.numberPad(FieldKind.NUMBER)).associateBy { it.id }
        assertFalse(numForced.getValue("num_back").enabled)

        // Symbols layout: every key has non-blank description and action keys resolve cleanly
        val symKeys = extractAccessibleKeys(BuiltInLayouts.symbolsV0())
        for (key in symKeys) {
            val desc = resolveKeyAccessibilitySpec(key, enLabels, strings).contentDescription
            assertTrue("Expected non-blank description for ${key.id}", desc.isNotBlank())
        }
        val symMap = symKeys.associateBy { it.id }
        assertEquals(
            "Space",
            resolveKeyAccessibilitySpec(symMap.getValue("sym_space"), enLabels, strings).contentDescription
        )
        assertEquals(
            "Back",
            resolveKeyAccessibilitySpec(symMap.getValue("sym_back"), enLabels, strings).contentDescription
        )
        assertEquals(
            "Backspace",
            resolveKeyAccessibilitySpec(symMap.getValue("backspace"), enLabels, strings).contentDescription
        )
        assertEquals(
            "Enter",
            resolveKeyAccessibilitySpec(symMap.getValue("enter"), enLabels, strings).contentDescription
        )
    }

    @Test
    fun accessibleRectsAndSlotKeysAlignWithoutOverlapAndDisambiguateDuplicates() {
        val layouts = listOf(
            BuiltInLayouts.qwerty(includeNumberRow = false),
            BuiltInLayouts.qwerty(includeNumberRow = true),
            BuiltInLayouts.t9(),
            BuiltInLayouts.numberPad(),
            BuiltInLayouts.symbolsV0()
        )
        for (layout in layouts) {
            val keys = extractAccessibleKeys(layout)
            val hitMap = KeyGridGeometry.computeHitMap(layout, 1000f, 400f, 8f, 8f)
            assertEquals(hitMap.size, keys.size)
            assertEquals(keys.map { it.id }, computeAccessibleKeySlotKeys(keys))

            val rects = computeAccessibleKeyRects(hitMap, 1000, 400)
            assertEquals(hitMap.size, rects.size)
            for (i in rects.indices) {
                val r = rects[i]
                assertTrue("Width > 0 for ${layout.id} key $i", r.widthPx > 0)
                assertTrue("Height > 0 for ${layout.id} key $i", r.heightPx > 0)
                assertTrue(r.leftPx >= 0 && r.leftPx + r.widthPx <= 1000)
                assertTrue(r.topPx >= 0 && r.topPx + r.heightPx <= 400)
                for (j in i + 1 until rects.size) {
                    val o = rects[j]
                    val overlapX = r.leftPx < o.leftPx + o.widthPx && r.leftPx + r.widthPx > o.leftPx
                    val overlapY = r.topPx < o.topPx + o.heightPx && r.topPx + r.heightPx > o.topPx
                    assertFalse("Overlap between $i and $j in ${layout.id}", overlapX && overlapY)
                }
            }
        }

        assertTrue(computeAccessibleKeyRects(KeyGridHitMap.EMPTY, 1000, 400).isEmpty())
        assertTrue(
            computeAccessibleKeyRects(
                KeyGridGeometry.computeHitMap(BuiltInLayouts.qwerty(), 1000f, 400f),
                0,
                400
            ).isEmpty()
        )

        val duplicateLayout = LayoutSpec(
            id = "dup",
            mode = InputMode.ENGLISH,
            rows = listOf(
                KeyRowSpec(
                    listOf(
                        KeySpec(id = "dup_key", label = "a", action = KeyAction.Text("a")),
                        KeySpec(id = "dup_key", label = "b", action = KeyAction.Text("b")),
                        KeySpec(id = "other", label = "c", action = KeyAction.Text("c"))
                    )
                )
            )
        )
        assertEquals(
            listOf("dup_key", "dup_key#1", "other"),
            computeAccessibleKeySlotKeys(extractAccessibleKeys(duplicateLayout))
        )
    }

    @Test
    fun semanticsPropertiesAndLiveDispatchHandleClicksLongPressCursorPadAndDisabledGuards() {
        val qwerty = BuiltInLayouts.qwerty(langKeyPlacement = LangKeyPlacement.GRID, allowNewline = false)
        val hitMap = KeyGridGeometry.computeHitMap(qwerty, 1000f, 400f, 6f, 6f)
        val qIdx = hitMap.keys.indexOfFirst { it.id == "key_q" }
        val qKey = hitMap.keys[qIdx]
        val symIdx = hitMap.keys.indexOfFirst { it.id == "mode_sym" }
        val symKey = hitMap.keys[symIdx]
        val cursorIdx = hitMap.keys.indexOfFirst { it.id == BuiltInLayouts.CURSOR_PAD_KEY_ID }
        val cursorKey = hitMap.keys[cursorIdx]
        val newlineIdx = hitMap.keys.indexOfFirst { it.id == "newline" }
        val newlineKey = hitMap.keys[newlineIdx]

        val actions = mutableListOf<KeyAction>()
        val feedback = mutableListOf<FeedbackKey>()
        val gridEnabled = mutableStateOf(true)
        val cursorExpanded = mutableStateOf(false)
        var expandCount = 0
        var dismissCount = 0
        val currentHitMap = mutableStateOf(hitMap)

        val liveDispatch = KeyGridAccessibilityLiveDispatch(
            resolveContext = {
                KeyAccessibilityDispatchContext(
                    gridEnabled = gridEnabled.value,
                    cursorCallbacks = KeyGridCursorCallbacks(
                        expanded = false,
                        onExpandPad = { expandCount++ },
                        onDismissPad = { dismissCount++ }
                    ),
                    cursorPadDesc = strings.cursorPad,
                    labels = enLabels,
                    onKeyPressDown = { feedback += it },
                    onKeyAction = { actions += it }
                )
            },
            resolveHitMap = { currentHitMap.value },
            resolveKeyBounds = { idx ->
                computeFeedbackKeyBounds(currentHitMap.value, idx, androidx.compose.ui.unit.IntSize(1000, 400))
            }
        )

        // Primary + secondary actions on key_q
        val qConfig = SemanticsConfiguration()
        val qSpec = resolveKeyAccessibilitySpec(qKey, enLabels, strings)
        qConfig.applyKeyGridKeySemantics(
            spec = qSpec,
            slotKey = qKey.id,
            traversalOrder = qIdx,
            enabled = true,
            onPrimaryClick = { liveDispatch.invoke(qIdx, qKey, secondary = false) },
            onSecondaryLongClick = { liveDispatch.invoke(qIdx, qKey, secondary = true) }
        )
        assertEquals(Role.Button, qConfig[SemanticsProperties.Role])
        assertEquals(listOf("q"), qConfig[SemanticsProperties.ContentDescription])
        assertEquals(qIdx.toFloat(), qConfig[SemanticsProperties.TraversalIndex], 0.001f)
        assertEquals("duo_key_key_q", qConfig[SemanticsProperties.TestTag])
        assertFalse(SemanticsProperties.Disabled in qConfig)

        assertTrue(qConfig[SemanticsActions.OnClick].action?.invoke() == true)
        assertEquals(listOf(qKey.action), actions)
        assertEquals(1, feedback.size)
        assertEquals("q", feedback.single().label)
        assertNotNull(feedback.single().bounds)

        actions.clear()
        feedback.clear()
        val longClick = qConfig[SemanticsActions.OnLongClick]
        assertEquals("Input 1", longClick.label)
        assertTrue(longClick.action?.invoke() == true)
        assertEquals(listOf<KeyAction>(KeyAction.Text("1")), actions)
        assertEquals("1", feedback.single().label)

        // Secondary panel switch on mode_sym
        actions.clear()
        feedback.clear()
        val symConfig = SemanticsConfiguration()
        symConfig.applyKeyGridKeySemantics(
            spec = resolveKeyAccessibilitySpec(symKey, enLabels, strings),
            slotKey = symKey.id,
            traversalOrder = symIdx,
            enabled = true,
            onPrimaryClick = { liveDispatch.invoke(symIdx, symKey, secondary = false) },
            onSecondaryLongClick = { liveDispatch.invoke(symIdx, symKey, secondary = true) }
        )
        assertEquals("Numbers", symConfig[SemanticsActions.OnLongClick].label)
        assertTrue(symConfig[SemanticsActions.OnLongClick].action?.invoke() == true)
        assertEquals(listOf<KeyAction>(KeyAction.OpenPanel(KeyboardPanel.NUMBER)), actions)

        // Backspace omits OnLongClick
        val bsIdx = hitMap.keys.indexOfFirst { it.id == "backspace" }
        val bsConfig = SemanticsConfiguration()
        bsConfig.applyKeyGridKeySemantics(
            spec = resolveKeyAccessibilitySpec(hitMap.keys[bsIdx], enLabels, strings),
            slotKey = "backspace",
            traversalOrder = bsIdx,
            enabled = true,
            onPrimaryClick = { true },
            onSecondaryLongClick = null
        )
        assertFalse(SemanticsActions.OnLongClick in bsConfig)

        // Cursor pad expand / dismiss + normal key dismissing expanded cursor pad
        actions.clear()
        feedback.clear()
        val cursorDispatch = KeyGridAccessibilityLiveDispatch(
            resolveContext = {
                KeyAccessibilityDispatchContext(
                    gridEnabled = gridEnabled.value,
                    cursorCallbacks = KeyGridCursorCallbacks(
                        expanded = cursorExpanded.value,
                        onExpandPad = {
                            cursorExpanded.value = true
                            expandCount++
                        },
                        onDismissPad = {
                            cursorExpanded.value = false
                            dismissCount++
                        }
                    ),
                    cursorPadDesc = strings.cursorPad,
                    labels = enLabels,
                    onKeyPressDown = { feedback += it },
                    onKeyAction = { actions += it }
                )
            },
            resolveHitMap = { currentHitMap.value },
            resolveKeyBounds = { idx ->
                FeedbackKeyBounds(idx.toFloat(), 0f, idx + 10f, 10f)
            }
        )
        assertTrue(cursorDispatch.invoke(cursorIdx, cursorKey, secondary = false))
        assertEquals(1, expandCount)
        assertEquals(0, dismissCount)
        assertTrue(actions.isEmpty())
        assertEquals(KeyAction.ToggleCursorPad, feedback.single().action)

        // Now expanded: pressing cursor_pad dismisses; pressing a normal key also dismisses
        val expandedDispatch = KeyGridAccessibilityLiveDispatch(
            resolveContext = {
                KeyAccessibilityDispatchContext(
                    gridEnabled = gridEnabled.value,
                    cursorCallbacks = KeyGridCursorCallbacks(
                        expanded = true,
                        onExpandPad = { expandCount++ },
                        onDismissPad = { dismissCount++ }
                    ),
                    cursorPadDesc = strings.cursorPad,
                    labels = enLabels,
                    onKeyPressDown = { feedback += it },
                    onKeyAction = { actions += it }
                )
            },
            resolveHitMap = { currentHitMap.value },
            resolveKeyBounds = { null }
        )
        assertTrue(expandedDispatch.invoke(cursorIdx, cursorKey, secondary = false))
        assertEquals(1, dismissCount)
        assertTrue(actions.isEmpty())

        assertTrue(expandedDispatch.invoke(qIdx, qKey, secondary = false))
        assertEquals(2, dismissCount)
        assertEquals(listOf(qKey.action), actions)

        // Disabled key & disabled grid guards
        val disabledKeyConfig = SemanticsConfiguration()
        disabledKeyConfig.applyKeyGridKeySemantics(
            spec = resolveKeyAccessibilitySpec(newlineKey, enLabels, strings),
            slotKey = newlineKey.id,
            traversalOrder = newlineIdx,
            enabled = false,
            onPrimaryClick = { liveDispatch.invoke(newlineIdx, newlineKey, secondary = false) }
        )
        assertTrue(SemanticsProperties.Disabled in disabledKeyConfig)
        assertFalse(SemanticsActions.OnClick in disabledKeyConfig)
        assertFalse(SemanticsActions.OnLongClick in disabledKeyConfig)

        actions.clear()
        feedback.clear()
        assertFalse(liveDispatch.invoke(newlineIdx, newlineKey, secondary = false))
        gridEnabled.value = false
        assertFalse(qConfig[SemanticsActions.OnClick].action?.invoke() == true)
        assertTrue(actions.isEmpty())
        assertTrue(feedback.isEmpty())

        // Stale key after layout swap or empty geometry returns false and emits nothing
        gridEnabled.value = true
        currentHitMap.value = KeyGridGeometry.computeHitMap(BuiltInLayouts.numberPad(), 1000f, 400f)
        assertNull(resolveLiveAccessibleKey(currentHitMap.value, qIdx, qKey.id))
        assertFalse(qConfig[SemanticsActions.OnClick].action?.invoke() == true)
        assertTrue(actions.isEmpty())
        assertTrue(feedback.isEmpty())

        currentHitMap.value = KeyGridHitMap.EMPTY
        assertNull(resolveLiveAccessibleKey(currentHitMap.value, qIdx, qKey.id))
        assertFalse(liveDispatch.invoke(qIdx, qKey, secondary = false))
        assertTrue(actions.isEmpty())
        assertTrue(feedback.isEmpty())

        // Deduplicated slotKey propagates to testTag
        val dupConfig = SemanticsConfiguration()
        dupConfig.applyKeyGridKeySemantics(
            spec = qSpec,
            slotKey = "dup_key#1",
            traversalOrder = 1,
            enabled = true,
            onPrimaryClick = { true }
        )
        assertEquals("duo_key_dup_key#1", dupConfig[SemanticsProperties.TestTag])
    }

    @Test
    fun explicitChineseVariantAndT9SyllableChipSemanticsSpeakExpectedStates() {
        val langKeyWithHint = KeySpec(
            id = "mode_lang",
            label = "中/英",
            secondaryLabel = "hint",
            action = KeyAction.ToggleLanguage,
            zone = FeedbackZone.ACTION,
            highlighted = true
        )
        assertEquals(
            "Chinese",
            resolveKeyAccessibilitySpec(
                langKeyWithHint,
                enLabels,
                strings,
                chineseVariant = ChineseVariant.SIMPLIFIED
            ).stateDescription
        )
        val langKeyNoSecondary = langKeyWithHint.copy(secondaryLabel = null)
        assertEquals(
            "Chinese, Traditional",
            resolveKeyAccessibilitySpec(
                langKeyNoSecondary,
                enLabels,
                strings,
                chineseVariant = ChineseVariant.TRADITIONAL
            ).stateDescription
        )
        assertEquals(
            "Chinese",
            resolveKeyAccessibilitySpec(
                langKeyWithHint,
                enLabels,
                strings,
                chineseVariant = null
            ).stateDescription
        )
        assertEquals(
            "Chinese, Traditional",
            resolveKeyAccessibilitySpec(
                langKeyWithHint.copy(secondaryLabel = "繁"),
                enLabels,
                strings,
                chineseVariant = null
            ).stateDescription
        )

        val selectedChip = SemanticsConfiguration()
        selectedChip.applyT9SyllableChipSemantics(syllable = "ma", selected = true)
        assertEquals(listOf("ma"), selectedChip[SemanticsProperties.ContentDescription])
        assertTrue(selectedChip[SemanticsProperties.Selected])

        val unselectedChip = SemanticsConfiguration()
        unselectedChip.applyT9SyllableChipSemantics(syllable = "na", selected = false)
        assertEquals(listOf("na"), unselectedChip[SemanticsProperties.ContentDescription])
        assertFalse(unselectedChip[SemanticsProperties.Selected])
    }

    @Test
    fun repeatablePanelActionSemanticsExposeRoleClickAndDisabledGuard() {
        val actions = mutableListOf<KeyAction>()
        val feedback = mutableListOf<FeedbackKey>()
        val keySpecState = mutableStateOf(
            KeySpec(
                id = "sym_backspace",
                label = "⌫",
                action = KeyAction.Backspace,
                repeatable = true,
                zone = FeedbackZone.BACKSPACE,
                allowLongPress = false
            )
        )
        val dispatch = RepeatableButtonDispatch(
            onActionState = mutableStateOf<(KeyAction) -> Unit>({ actions += it }),
            onKeyPressDownState = mutableStateOf<(FeedbackKey) -> Unit>({ feedback += it })
        )

        val config = SemanticsConfiguration()
        config.applyRepeatablePanelActionSemantics(
            contentDesc = "Backspace",
            keySpecState = keySpecState,
            dispatch = dispatch
        )
        assertEquals(Role.Button, config[SemanticsProperties.Role])
        assertEquals(listOf("Backspace"), config[SemanticsProperties.ContentDescription])
        assertFalse(SemanticsProperties.Disabled in config)
        val onClick = config[SemanticsActions.OnClick]
        assertEquals("Backspace", onClick.label)
        assertTrue(onClick.action?.invoke() == true)
        assertEquals(listOf<KeyAction>(KeyAction.Backspace), actions)
        assertEquals(
            listOf(FeedbackKey(KeyAction.Backspace, "⌫", FeedbackZone.BACKSPACE)),
            feedback
        )

        actions.clear()
        feedback.clear()
        keySpecState.value = keySpecState.value.copy(enabled = false)
        assertFalse(onClick.action?.invoke() == true)
        assertTrue(actions.isEmpty())
        assertTrue(feedback.isEmpty())

        val disabledConfig = SemanticsConfiguration()
        disabledConfig.applyRepeatablePanelActionSemantics(
            contentDesc = "Backspace",
            keySpecState = keySpecState,
            dispatch = dispatch
        )
        assertTrue(SemanticsProperties.Disabled in disabledConfig)
        assertFalse(SemanticsActions.OnClick in disabledConfig)
    }
}
