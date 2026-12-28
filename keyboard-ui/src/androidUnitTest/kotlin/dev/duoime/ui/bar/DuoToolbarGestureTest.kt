// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.bar

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.Language
import dev.duoime.core.model.QuickPin
import dev.duoime.core.protocol.ExtensionActionType
import dev.duoime.core.protocol.ExtensionToolbarButton
import dev.duoime.ui.DuoKeyboardSurfaceState
import dev.duoime.ui.grid.CursorDirection
import dev.duoime.ui.panel.DuoQuickDrawerMeta
import dev.duoime.ui.theme.DuoCharcoalColors
import dev.duoime.ui.theme.DuoDarkColors
import dev.duoime.ui.theme.DuoEinkColors
import dev.duoime.ui.theme.DuoEinkKaleidoColors
import dev.duoime.ui.theme.DuoLightColors
import dev.duoime.ui.theme.DuoNeonGlassColors
import dev.duoime.ui.theme.DuoParchmentColors
import dev.duoime.ui.theme.disabledTextColor
import dev.duoime.ui.toQuickDrawerState
import dev.duoime.ui.toToolbarState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DuoToolbarGestureTest {

    private fun pointerChange(
        id: Long,
        position: Offset,
        pressed: Boolean,
        previousPressed: Boolean,
        uptimeMillis: Long = 100L,
        previousUptimeMillis: Long = 90L,
        previousPosition: Offset = position,
        initiallyConsumed: Boolean = false
    ): PointerInputChange = PointerInputChange(
        id = PointerId(id),
        uptimeMillis = uptimeMillis,
        position = position,
        pressed = pressed,
        pressure = if (pressed) 1f else 0f,
        previousUptimeMillis = previousUptimeMillis,
        previousPosition = previousPosition,
        previousPressed = previousPressed,
        isInitiallyConsumed = initiallyConsumed
    )

    @Test
    fun unifiedLangLabelsHintsQuickSchemeAndClassifierCoverAllStates() {
        assertEquals("中", formatUnifiedLangLabel(Language.CHINESE, ChineseScheme.PINYIN_26))
        assertEquals("中", formatUnifiedLangLabel(Language.CHINESE, ChineseScheme.PINYIN_T9))
        assertEquals("中·双", formatUnifiedLangLabel(Language.CHINESE, ChineseScheme.XIAOHE_SHUANGPIN))
        assertEquals("EN", formatUnifiedLangLabel(Language.ENGLISH, ChineseScheme.PINYIN_26))
        assertEquals("EN", formatUnifiedLangLabel(Language.ENGLISH, ChineseScheme.PINYIN_T9))
        assertEquals("EN", formatUnifiedLangLabel(Language.ENGLISH, ChineseScheme.XIAOHE_SHUANGPIN))

        assertEquals("↑9", formatUnifiedLangCornerHint(ChineseScheme.PINYIN_26))
        assertEquals("↑26", formatUnifiedLangCornerHint(ChineseScheme.PINYIN_T9))
        assertEquals("↑9", formatUnifiedLangCornerHint(ChineseScheme.XIAOHE_SHUANGPIN))

        assertEquals(ChineseScheme.PINYIN_T9, nextQuickChineseScheme(ChineseScheme.PINYIN_26))
        assertEquals(ChineseScheme.PINYIN_26, nextQuickChineseScheme(ChineseScheme.PINYIN_T9))
        assertEquals(ChineseScheme.PINYIN_T9, nextQuickChineseScheme(ChineseScheme.XIAOHE_SHUANGPIN))

        // Classifier checks
        assertEquals(
            UnifiedLangGesture.TAP_TOGGLE_LANG,
            resolveUnifiedLangGesture(dxPx = 4f, dyPx = -6f, flickThresholdPx = 40f, insideBounds = true)
        )
        assertNull(resolveUnifiedLangGesture(dxPx = 4f, dyPx = -6f, flickThresholdPx = 40f, insideBounds = false))
        assertEquals(
            UnifiedLangGesture.FLICK_UP_OR_HOLD_SCHEME,
            resolveUnifiedLangGesture(dxPx = 5f, dyPx = -40f, flickThresholdPx = 40f, insideBounds = false)
        )
        assertEquals(
            UnifiedLangGesture.FLICK_DOWN_VARIANT,
            resolveUnifiedLangGesture(dxPx = -10f, dyPx = 45f, flickThresholdPx = 40f, insideBounds = false)
        )
        // Horizontal-dominant drag outside bounds cancels cleanly
        assertNull(resolveUnifiedLangGesture(dxPx = 60f, dyPx = -45f, flickThresholdPx = 40f, insideBounds = false))
        assertNull(resolveUnifiedLangGesture(dxPx = Float.NaN, dyPx = 0f, flickThresholdPx = 40f, insideBounds = true))
        assertNull(resolveUnifiedLangGesture(dxPx = 0f, dyPx = 0f, flickThresholdPx = 0f, insideBounds = true))
    }

    @Test
    fun tapEmitsToggleLanguageAndFeedback() = runTest(StandardTestDispatcher()) {
        val actions = mutableListOf<KeyAction>()
        val feedback = mutableListOf<FeedbackKey>()
        val toolbarState = mutableStateOf(DuoToolbarState(activeChineseScheme = ChineseScheme.PINYIN_26))
        val controller = UnifiedLangGestureController(
            scope = this,
            stateRef = toolbarState,
            onActionState = mutableStateOf<(KeyAction) -> Unit>({ actions += it }),
            onKeyPressDownState = mutableStateOf<(FeedbackKey) -> Unit>({ feedback += it }),
            pressedState = mutableStateOf(false)
        )

        val down = pointerChange(1L, Offset(88f, 44f), pressed = true, previousPressed = false)
        controller.processPointerChange(down, widthPx = 176f, heightPx = 88f, flickThresholdPx = 40f)
        assertTrue(controller.pressedState.value)
        assertTrue(down.isConsumed)
        assertTrue("Feedback must wait until gesture resolves", feedback.isEmpty())

        advanceTimeBy(150L)
        runCurrent()
        assertTrue(actions.isEmpty())
        assertTrue(feedback.isEmpty())

        val up = pointerChange(1L, Offset(90f, 42f), pressed = false, previousPressed = true)
        controller.processPointerChange(up, widthPx = 176f, heightPx = 88f, flickThresholdPx = 40f)
        assertFalse(controller.pressedState.value)
        assertNull(controller.activePointerId)
        assertTrue(up.isConsumed)
        assertEquals(listOf<KeyAction>(KeyAction.ToggleLanguage), actions)
        assertEquals(listOf(FeedbackKey(KeyAction.ToggleLanguage, "中", FeedbackZone.TOOLBAR)), feedback)
    }

    @Test
    fun flickUpSwitchesScheme26And9AndFlickDownSwitchesVariant() = runTest(StandardTestDispatcher()) {
        val actions = mutableListOf<KeyAction>()
        val feedback = mutableListOf<FeedbackKey>()
        val toolbarState = mutableStateOf(DuoToolbarState(activeChineseScheme = ChineseScheme.PINYIN_26))
        val controller = UnifiedLangGestureController(
            scope = this,
            stateRef = toolbarState,
            onActionState = mutableStateOf<(KeyAction) -> Unit>({ actions += it }),
            onKeyPressDownState = mutableStateOf<(FeedbackKey) -> Unit>({ feedback += it }),
            pressedState = mutableStateOf(false)
        )

        // Flick up from 26 -> switches to PINYIN_T9 even when thumb exits top edge
        controller.processPointerChange(
            pointerChange(1L, Offset(88f, 20f), pressed = true, previousPressed = false),
            widthPx = 176f,
            heightPx = 88f,
            flickThresholdPx = 40f
        )
        assertTrue(feedback.isEmpty())
        controller.processPointerChange(
            pointerChange(1L, Offset(90f, -25f), pressed = false, previousPressed = true),
            widthPx = 176f,
            heightPx = 88f,
            flickThresholdPx = 40f
        )
        val toT9 = KeyAction.SelectChineseScheme(ChineseScheme.PINYIN_T9)
        assertEquals(listOf<KeyAction>(toT9), actions)
        assertEquals(1, feedback.size)
        assertEquals(toT9, feedback.single().action)

        // Flick up from T9 -> switches back to PINYIN_26
        actions.clear()
        feedback.clear()
        toolbarState.value = toolbarState.value.copy(activeChineseScheme = ChineseScheme.PINYIN_T9)
        controller.processPointerChange(
            pointerChange(2L, Offset(88f, 50f), pressed = true, previousPressed = false),
            widthPx = 176f,
            heightPx = 88f,
            flickThresholdPx = 40f
        )
        controller.processPointerChange(
            pointerChange(2L, Offset(88f, 5f), pressed = false, previousPressed = true),
            widthPx = 176f,
            heightPx = 88f,
            flickThresholdPx = 40f
        )
        val to26 = KeyAction.SelectChineseScheme(ChineseScheme.PINYIN_26)
        assertEquals(listOf<KeyAction>(to26), actions)
        assertEquals(1, feedback.size)
        assertEquals(to26, feedback.single().action)

        // Flick down -> KeyAction.SwitchVariant (简 <-> 繁)
        actions.clear()
        feedback.clear()
        controller.processPointerChange(
            pointerChange(3L, Offset(88f, 44f), pressed = true, previousPressed = false),
            widthPx = 176f,
            heightPx = 88f,
            flickThresholdPx = 40f
        )
        controller.processPointerChange(
            pointerChange(3L, Offset(92f, 96f), pressed = false, previousPressed = true),
            widthPx = 176f,
            heightPx = 88f,
            flickThresholdPx = 40f
        )
        assertEquals(listOf<KeyAction>(KeyAction.SwitchVariant), actions)
        assertEquals(1, feedback.size)
        assertEquals(KeyAction.SwitchVariant, feedback.single().action)
    }

    @Test
    fun sustained400msHoldSwitchesSchemeAndSuppressesTrailingReleaseTap() = runTest(StandardTestDispatcher()) {
        val actions = mutableListOf<KeyAction>()
        val feedback = mutableListOf<FeedbackKey>()
        val toolbarState = mutableStateOf(DuoToolbarState(activeChineseScheme = ChineseScheme.PINYIN_26))
        val controller = UnifiedLangGestureController(
            scope = this,
            stateRef = toolbarState,
            onActionState = mutableStateOf<(KeyAction) -> Unit>({ actions += it }),
            onKeyPressDownState = mutableStateOf<(FeedbackKey) -> Unit>({ feedback += it }),
            pressedState = mutableStateOf(false)
        )

        controller.processPointerChange(
            pointerChange(1L, Offset(88f, 44f), pressed = true, previousPressed = false),
            widthPx = 176f,
            heightPx = 88f,
            flickThresholdPx = 40f
        )
        advanceTimeBy(399L)
        runCurrent()
        assertTrue("Hold must not fire before 400ms", actions.isEmpty())
        assertTrue("Feedback must not fire before hold triggers", feedback.isEmpty())

        advanceTimeBy(1L)
        runCurrent()
        val toT9 = KeyAction.SelectChineseScheme(ChineseScheme.PINYIN_T9)
        assertEquals(listOf<KeyAction>(toT9), actions)
        assertEquals(1, feedback.size)
        assertEquals(toT9, feedback.single().action)

        // Release inside chip after hold -> suppressed (no trailing ToggleLanguage or extra feedback!)
        controller.processPointerChange(
            pointerChange(1L, Offset(88f, 44f), pressed = false, previousPressed = true),
            widthPx = 176f,
            heightPx = 88f,
            flickThresholdPx = 40f
        )
        assertFalse(controller.pressedState.value)
        assertEquals(1, actions.size)
        assertEquals(1, feedback.size)
    }

    @Test
    fun slideOffPreConsumedCancelAndDisabledGuardSuppressActionsAndResetPressedState() =
        runTest(StandardTestDispatcher()) {
            val actions = mutableListOf<KeyAction>()
            val feedback = mutableListOf<FeedbackKey>()
            val toolbarState = mutableStateOf(DuoToolbarState(activeChineseScheme = ChineseScheme.PINYIN_26))
            val controller = UnifiedLangGestureController(
                scope = this,
                stateRef = toolbarState,
                onActionState = mutableStateOf<(KeyAction) -> Unit>({ actions += it }),
                onKeyPressDownState = mutableStateOf<(FeedbackKey) -> Unit>({ feedback += it }),
                pressedState = mutableStateOf(false)
            )

            // 1) Horizontal slide-off cancels hold & resets pressed visual with ZERO feedback
            controller.processPointerChange(
                pointerChange(1L, Offset(88f, 44f), pressed = true, previousPressed = false),
                widthPx = 176f,
                heightPx = 88f,
                flickThresholdPx = 40f
            )
            advanceTimeBy(200L)
            runCurrent()
            controller.processPointerChange(
                pointerChange(1L, Offset(200f, 44f), pressed = true, previousPressed = true),
                widthPx = 176f,
                heightPx = 88f,
                flickThresholdPx = 40f
            )
            assertFalse(controller.pressedState.value)
            assertNull(controller.activePointerId)
            advanceTimeBy(500L)
            runCurrent()
            assertTrue("Slide-off must cancel hold", actions.isEmpty())
            assertTrue("Slide-off must emit zero feedback", feedback.isEmpty())

            // 2) Pre-consumed event cancels active hold immediately with ZERO feedback
            controller.processPointerChange(
                pointerChange(2L, Offset(88f, 44f), pressed = true, previousPressed = false),
                widthPx = 176f,
                heightPx = 88f,
                flickThresholdPx = 40f
            )
            advanceTimeBy(200L)
            runCurrent()
            val consumedMove = pointerChange(2L, Offset(89f, 44f), pressed = true, previousPressed = true)
                .also { it.consume() }
            controller.processPointerChange(consumedMove, widthPx = 176f, heightPx = 88f, flickThresholdPx = 40f)
            assertFalse(controller.pressedState.value)
            advanceTimeBy(500L)
            runCurrent()
            assertTrue("Pre-consumed event must cancel hold", actions.isEmpty())
            assertTrue("Pre-consumed cancel must emit zero feedback", feedback.isEmpty())

            // 3) Dispose/cancel clears active hold and pressed state with ZERO feedback
            controller.processPointerChange(
                pointerChange(3L, Offset(88f, 44f), pressed = true, previousPressed = false),
                widthPx = 176f,
                heightPx = 88f,
                flickThresholdPx = 40f
            )
            assertTrue(controller.pressedState.value)
            controller.cancel()
            assertFalse(controller.pressedState.value)
            advanceTimeBy(500L)
            runCurrent()
            assertTrue("Cancel on dispose must stop pending hold", actions.isEmpty())
            assertTrue("Dispose cancel must emit zero feedback", feedback.isEmpty())

            // 4) Disabled (!canToggleLanguage) ignores all pointer events cleanly
            feedback.clear()
            toolbarState.value = toolbarState.value.copy(canToggleLanguage = false)
            val disabledDown = pointerChange(4L, Offset(88f, 44f), pressed = true, previousPressed = false)
            controller.processPointerChange(disabledDown, widthPx = 176f, heightPx = 88f, flickThresholdPx = 40f)
            assertFalse(disabledDown.isConsumed)
            assertFalse(controller.pressedState.value)
            assertTrue(feedback.isEmpty())
            advanceTimeBy(500L)
            runCurrent()
            assertTrue(actions.isEmpty())
        }

    @Test
    fun accessibilitySemanticsExposeButtonRoleClickCustomActionsAndDisabledState() = runTest(StandardTestDispatcher()) {
        val actions = mutableListOf<KeyAction>()
        val feedback = mutableListOf<FeedbackKey>()
        val toolbarState = mutableStateOf(
            DuoToolbarState(
                activeChineseScheme = ChineseScheme.PINYIN_26,
                effectiveLanguage = Language.CHINESE,
                variant = ChineseVariant.TRADITIONAL,
                canToggleLanguage = true
            )
        )
        val gestureController = UnifiedLangGestureController(
            scope = this,
            stateRef = toolbarState,
            onActionState = mutableStateOf<(KeyAction) -> Unit>({ actions += it }),
            onKeyPressDownState = mutableStateOf<(FeedbackKey) -> Unit>({ feedback += it }),
            pressedState = mutableStateOf(false)
        )
        val spec = UnifiedLangAccessibilitySpec(
            contentDescription = "Chinese, 26-key, Traditional",
            stateDescription = "Chinese, 26-key, Traditional",
            toggleLanguageLabel = "Switch language",
            switchSchemeLabel = "Switch to T9 keypad",
            switchVariantLabel = "Toggle Simplified or Traditional Chinese"
        )
        val enabledConfig = SemanticsConfiguration()
        enabledConfig.applyUnifiedLangSemantics(
            state = toolbarState.value,
            spec = spec,
            onGesture = gestureController::emitGesture
        )

        assertEquals(Role.Button, enabledConfig[SemanticsProperties.Role])
        assertEquals(listOf(spec.contentDescription), enabledConfig[SemanticsProperties.ContentDescription])
        assertEquals(spec.stateDescription, enabledConfig[SemanticsProperties.StateDescription])
        assertFalse(SemanticsProperties.Disabled in enabledConfig)

        val onClick = enabledConfig[SemanticsActions.OnClick]
        assertEquals(spec.toggleLanguageLabel, onClick.label)
        assertTrue(onClick.action?.invoke() == true)
        assertEquals(listOf<KeyAction>(KeyAction.ToggleLanguage), actions)
        assertEquals(
            listOf(FeedbackKey(KeyAction.ToggleLanguage, "中", FeedbackZone.TOOLBAR)),
            feedback
        )

        val customActions = enabledConfig[SemanticsActions.CustomActions]
        assertEquals(2, customActions.size)
        assertEquals(spec.switchSchemeLabel, customActions[0].label)
        assertEquals(spec.switchVariantLabel, customActions[1].label)
        actions.clear()
        feedback.clear()
        assertTrue(customActions[0].action())
        assertTrue(customActions[1].action())
        val toT9 = KeyAction.SelectChineseScheme(ChineseScheme.PINYIN_T9)
        assertEquals(listOf<KeyAction>(toT9, KeyAction.SwitchVariant), actions)
        assertEquals(
            listOf(
                FeedbackKey(toT9, "中", FeedbackZone.TOOLBAR),
                FeedbackKey(KeyAction.SwitchVariant, "中", FeedbackZone.TOOLBAR)
            ),
            feedback
        )

        // Live-state resolution: invoking the existing enabledConfig without rebuilding resolves against
        // the latest activeChineseScheme rather than stale semantics-creation state
        actions.clear()
        feedback.clear()
        toolbarState.value = toolbarState.value.copy(activeChineseScheme = ChineseScheme.PINYIN_T9)
        assertTrue(customActions[0].action())
        val to26 = KeyAction.SelectChineseScheme(ChineseScheme.PINYIN_26)
        assertEquals(listOf<KeyAction>(to26), actions)
        assertEquals(
            listOf(FeedbackKey(to26, "中", FeedbackZone.TOOLBAR)),
            feedback
        )

        // Mutating canToggleLanguage=false suppresses stale enabledConfig callbacks cleanly
        actions.clear()
        feedback.clear()
        toolbarState.value = toolbarState.value.copy(canToggleLanguage = false)
        assertTrue(onClick.action?.invoke() == true)
        assertTrue(customActions[0].action())
        assertTrue(customActions[1].action())
        assertTrue("Stale semantics callbacks while disabled must suppress actions", actions.isEmpty())
        assertTrue("Stale semantics callbacks while disabled must suppress feedback", feedback.isEmpty())

        // Rebuilt disabled semantics exposes SemanticsProperties.Disabled and omits clickable actions
        val disabledConfig = SemanticsConfiguration()
        disabledConfig.applyUnifiedLangSemantics(
            state = toolbarState.value,
            spec = spec,
            onGesture = gestureController::emitGesture
        )
        assertEquals(Role.Button, disabledConfig[SemanticsProperties.Role])
        assertTrue(SemanticsProperties.Disabled in disabledConfig)
        assertFalse(SemanticsActions.OnClick in disabledConfig)
        assertFalse(SemanticsActions.CustomActions in disabledConfig)
    }

    @Test
    fun clipboardChipTapHoldVerticalFlicksLazyRowYieldAndSemanticsBehaveCleanly() = runTest(StandardTestDispatcher()) {
        val actions = mutableListOf<KeyAction>()
        val feedback = mutableListOf<FeedbackKey>()
        val toolbarState = mutableStateOf(
            DuoToolbarState(canUseClipboard = true, activePanel = KeyboardPanel.PRIMARY)
        )
        val controller = ClipboardChipGestureController(
            scope = this,
            dispatch = ClipboardGestureDispatch(
                stateRef = toolbarState,
                labelRef = mutableStateOf("Clipboard"),
                onActionState = mutableStateOf<(KeyAction) -> Unit>({ actions += it }),
                onKeyPressDownState = mutableStateOf<(FeedbackKey) -> Unit>({ feedback += it })
            ),
            pressedState = mutableStateOf(false)
        )
        // Compact 42x36dp chip at density=2 -> 84x72px; flickThreshold=36px (18dp), touchSlop=16px
        val metrics = ClipboardChipMetrics(widthPx = 84f, heightPx = 72f, flickThresholdPx = 36f, touchSlopPx = 16f)

        // 1) Tap inside bounds when panel closed -> PasteLatestClipboard
        controller.processPointerChange(
            pointerChange(1L, Offset(42f, 36f), pressed = true, previousPressed = false),
            metrics
        )
        assertTrue(controller.pressedState.value)
        val tapUp = pointerChange(1L, Offset(44f, 38f), pressed = false, previousPressed = true)
        controller.processPointerChange(tapUp, metrics)
        assertTrue(tapUp.isConsumed)
        assertEquals(listOf<KeyAction>(KeyAction.PasteLatestClipboard), actions)
        assertFalse(controller.pressedState.value)

        // 2) Tap when CLIPBOARD panel open -> ClosePanel
        actions.clear()
        toolbarState.value = toolbarState.value.copy(activePanel = KeyboardPanel.CLIPBOARD)
        controller.processPointerChange(
            pointerChange(2L, Offset(42f, 36f), pressed = true, previousPressed = false),
            metrics
        )
        controller.processPointerChange(
            pointerChange(2L, Offset(42f, 36f), pressed = false, previousPressed = true),
            metrics
        )
        assertEquals(listOf<KeyAction>(KeyAction.ClosePanel), actions)

        // 3) 380ms hold -> OpenPanel(CLIPBOARD), trailing release suppressed by fired guard
        actions.clear()
        toolbarState.value = toolbarState.value.copy(activePanel = KeyboardPanel.PRIMARY)
        controller.processPointerChange(
            pointerChange(3L, Offset(42f, 36f), pressed = true, previousPressed = false),
            metrics
        )
        advanceTimeBy(379L)
        runCurrent()
        assertTrue(actions.isEmpty())
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(listOf<KeyAction>(KeyAction.OpenPanel(KeyboardPanel.CLIPBOARD)), actions)
        val afterHoldUp = pointerChange(3L, Offset(42f, 36f), pressed = false, previousPressed = true)
        controller.processPointerChange(afterHoldUp, metrics)
        assertTrue(afterHoldUp.isConsumed)
        assertEquals("Release after hold must not duplicate trigger", 1, actions.size)

        // 4) Vertical flick DOWN exiting chip bottom Y bounds (y = 85 > 72) -> locks vertical, consumes,
        // fires OpenPanel(CLIPBOARD) immediately, no duplicate on release!
        actions.clear()
        controller.processPointerChange(
            pointerChange(4L, Offset(42f, 40f), pressed = true, previousPressed = false),
            metrics
        )
        val downMove1 = pointerChange(4L, Offset(44f, 60f), pressed = true, previousPressed = true)
        controller.processPointerChange(downMove1, metrics)
        assertTrue("Vertical lock must consume move past touchSlop", downMove1.isConsumed)
        assertTrue(controller.verticalLocked)
        assertTrue(actions.isEmpty())
        val downMove2 = pointerChange(4L, Offset(45f, 85f), pressed = true, previousPressed = true)
        controller.processPointerChange(downMove2, metrics)
        assertTrue("Flick crossing 18dp outside bottom Y bounds must consume", downMove2.isConsumed)
        assertEquals(listOf<KeyAction>(KeyAction.OpenPanel(KeyboardPanel.CLIPBOARD)), actions)
        controller.processPointerChange(
            pointerChange(4L, Offset(45f, 95f), pressed = false, previousPressed = true),
            metrics
        )
        assertEquals("Release after vertical flick must not fire again", 1, actions.size)

        // 5) Vertical flick UP exiting top Y bounds (y = -15 < 0) -> OpenPanel(CLIPBOARD)
        actions.clear()
        controller.processPointerChange(
            pointerChange(5L, Offset(42f, 25f), pressed = true, previousPressed = false),
            metrics
        )
        val upMove = pointerChange(5L, Offset(40f, -15f), pressed = true, previousPressed = true)
        controller.processPointerChange(upMove, metrics)
        assertTrue(upMove.isConsumed)
        assertEquals(listOf<KeyAction>(KeyAction.OpenPanel(KeyboardPanel.CLIPBOARD)), actions)
        controller.processPointerChange(
            pointerChange(5L, Offset(40f, -20f), pressed = false, previousPressed = true),
            metrics
        )
        assertEquals(1, actions.size)

        // 6) Horizontal-dominant drag yields cleanly to parent LazyRow WITHOUT consuming move
        actions.clear()
        controller.processPointerChange(
            pointerChange(6L, Offset(42f, 36f), pressed = true, previousPressed = false),
            metrics
        )
        val horizMove = pointerChange(6L, Offset(64f, 38f), pressed = true, previousPressed = true)
        controller.processPointerChange(horizMove, metrics)
        assertFalse("Horizontal drag must NOT be consumed so LazyRow scrolls", horizMove.isConsumed)
        assertNull(controller.activePointerId)
        assertFalse(controller.pressedState.value)
        advanceTimeBy(500L)
        runCurrent()
        assertTrue(actions.isEmpty())

        // 7) Semantics expose Role.Button, onClick (paste), and custom action (history)
        actions.clear()
        val spec = ClipboardChipAccessibilitySpec(
            contentDescription = "Clipboard",
            primaryActionLabel = "Paste latest clip",
            historyActionLabel = "Open clipboard history"
        )
        val semanticsConfig = SemanticsConfiguration()
        semanticsConfig.applyClipboardChipSemantics(spec, controller::emitGesture)
        assertEquals(Role.Button, semanticsConfig[SemanticsProperties.Role])
        assertEquals(listOf("Clipboard"), semanticsConfig[SemanticsProperties.ContentDescription])
        assertEquals("Paste latest clip", semanticsConfig[SemanticsActions.OnClick].label)
        assertTrue(semanticsConfig[SemanticsActions.OnClick].action?.invoke() == true)
        assertEquals(1, semanticsConfig[SemanticsActions.CustomActions].size)
        assertEquals("Open clipboard history", semanticsConfig[SemanticsActions.CustomActions][0].label)
        assertTrue(semanticsConfig[SemanticsActions.CustomActions][0].action())
        assertEquals(
            listOf<KeyAction>(KeyAction.PasteLatestClipboard, KeyAction.OpenPanel(KeyboardPanel.CLIPBOARD)),
            actions
        )
    }

    @Test
    fun unifiedLangChipUsesCalmSurfaceFillWithSubtleInkContrastAcrossDarkLightAndEink() {
        val themes = listOf(
            DuoDarkColors to false,
            DuoLightColors to false,
            DuoEinkColors to true
        )
        for ((colors, isEink) in themes) {
            val cnState = DuoToolbarState(effectiveLanguage = Language.CHINESE, canToggleLanguage = true)
            val enState = DuoToolbarState(effectiveLanguage = Language.ENGLISH, canToggleLanguage = true)
            val disabledState = DuoToolbarState(effectiveLanguage = Language.CHINESE, canToggleLanguage = false)

            val cnRest = resolveUnifiedChipPalette(cnState, pressed = false, isEink = isEink, colors = colors)
            val enRest = resolveUnifiedChipPalette(enState, pressed = false, isEink = isEink, colors = colors)
            val cnPressed = resolveUnifiedChipPalette(cnState, pressed = true, isEink = isEink, colors = colors)
            val disabled = resolveUnifiedChipPalette(disabledState, pressed = false, isEink = isEink, colors = colors)

            // Neither Chinese nor English ever uses heavy chipSelectedBackground plate fill
            assertEquals(colors.chipBackground, cnRest.background)
            assertEquals(colors.chipBackground, enRest.background)
            assertTrue(cnRest.background != colors.chipSelectedBackground)
            assertEquals(colors.actionKeyPressedBackground, cnPressed.background)
            assertEquals(colors.chipBackground, disabled.background)
            assertEquals(colors.disabledTextColor(), disabled.foreground)

            // Chinese & English remain distinguishable via calm ink/typography contrast,
            // while both corner hints (↑9/↑26 and 简/繁) stay quiet and unhighlighted
            val expectedCnFg = if (isEink) colors.keyText else colors.preeditText
            assertEquals(expectedCnFg, cnRest.foreground)
            assertEquals(colors.keyText, enRest.foreground)
            assertEquals(colors.keySecondaryText, cnRest.hint)
            assertEquals(colors.keySecondaryText, enRest.hint)
            assertEquals(colors.disabledTextColor(), disabled.hint)
            assertTrue(cnRest.hint != cnRest.foreground || isEink)

            val tokens = UnifiedLangShortTokens()
            assertEquals("简", tokens.simp)
            assertEquals("繁", tokens.trad)
            val cnStyled = buildUnifiedLangStyledLabel(
                state = cnState,
                tokens = tokens,
                palette = cnRest,
                isEink = isEink
            )
            val enStyled = buildUnifiedLangStyledLabel(
                state = enState,
                tokens = tokens,
                palette = enRest,
                isEink = isEink
            )
            assertEquals("中", cnStyled.text)
            assertEquals("EN", enStyled.text)
            assertTrue(cnStyled.spanStyles[0].item.fontWeight != enStyled.spanStyles[0].item.fontWeight)
            val xiaoheStyled = buildUnifiedLangStyledLabel(
                state = cnState.copy(activeChineseScheme = ChineseScheme.XIAOHE_SHUANGPIN),
                tokens = tokens,
                palette = cnRest,
                isEink = isEink
            )
            assertEquals("中·双", xiaoheStyled.text)
        }
    }

    @Test
    fun nonScrollingToolbarPlannerExpandsArrowsWhenWideAndFoldsToJoystickWhenNarrow() {
        val left =
            ExtensionToolbarButton(
                "left",
                "←",
                ExtensionActionType.SEND_KEY,
                "${KeyCodes.KEYCODE_DPAD_LEFT}",
                repeatable = true
            )
        val up =
            ExtensionToolbarButton(
                "up",
                "↑",
                ExtensionActionType.SEND_KEY,
                "${KeyCodes.KEYCODE_DPAD_UP}",
                repeatable = true
            )
        val down =
            ExtensionToolbarButton(
                "down",
                "↓",
                ExtensionActionType.SEND_KEY,
                "${KeyCodes.KEYCODE_DPAD_DOWN}",
                repeatable = true
            )
        val right =
            ExtensionToolbarButton(
                "right",
                "→",
                ExtensionActionType.SEND_KEY,
                "${KeyCodes.KEYCODE_DPAD_RIGHT}",
                repeatable = true
            )
        val esc = ExtensionToolbarButton("esc", "ESC", ExtensionActionType.SEND_KEY, "${KeyCodes.KEYCODE_ESCAPE}")

        val state = DuoToolbarState(
            extensionButtons = listOf(esc, left, up, down, right),
            pins = listOf(QuickPin.SKETCH, QuickPin.CLIPBOARD, QuickPin.SWAP_SCREEN),
            canUseClipboard = true,
            canSwapScreen = true
        )

        // Wide toolbar fits all 4 expanded arrows + ESC + pins; arrows are widened to 44dp and split to right side
        val widePlan = planNonScrollingToolbarItems(availableWidthDp = 420f, state = state)
        assertEquals(5, widePlan.filterIsInstance<ToolbarMiddleItem.Extension>().size)
        assertTrue(widePlan.none { it is ToolbarMiddleItem.DirectionalJoystick })
        assertEquals(3, widePlan.filterIsInstance<ToolbarMiddleItem.Pin>().size)
        assertEquals(DIRECTIONAL_ARROW_WIDTH_DP, estimateExtensionButtonWidthDp(left), 0.01f)
        assertEquals(DIRECTIONAL_ARROW_WIDTH_DP, estimateExtensionButtonWidthDp(right), 0.01f)
        val wideSplit = splitToolbarMiddleSides(widePlan)
        assertEquals(3, wideSplit.leftItems.size)
        assertTrue(wideSplit.leftItems.all { it is ToolbarMiddleItem.Pin })
        assertEquals(5, wideSplit.rightItems.size)
        assertTrue(wideSplit.rightItems.all { it is ToolbarMiddleItem.Extension })

        // Narrow toolbar folds 4 arrows into 1 stationary joystick on the right side while keeping pins on left
        val narrowPlan = planNonScrollingToolbarItems(availableWidthDp = 240f, state = state)
        val joysticks = narrowPlan.filterIsInstance<ToolbarMiddleItem.DirectionalJoystick>()
        assertEquals(1, joysticks.size)
        assertEquals(left, joysticks.single().cluster.left)
        assertEquals(up, joysticks.single().cluster.up)
        assertEquals(down, joysticks.single().cluster.down)
        assertEquals(right, joysticks.single().cluster.right)
        assertEquals(listOf(esc), narrowPlan.filterIsInstance<ToolbarMiddleItem.Extension>().map { it.button })
        assertTrue(narrowPlan.filterIsInstance<ToolbarMiddleItem.Pin>().size >= 2)
        val narrowSplit = splitToolbarMiddleSides(narrowPlan)
        assertTrue(narrowSplit.leftItems.all { it is ToolbarMiddleItem.Pin })
        assertTrue(narrowSplit.rightItems.any { it is ToolbarMiddleItem.DirectionalJoystick })

        // Very tight width strictly obeys budget without overflow (engineIssue > ext > pins)
        val tightState = state.copy(engineIssueTag = "Lite")
        val tightPlan = planNonScrollingToolbarItems(availableWidthDp = 180f, state = tightState)
        assertTrue(tightPlan.first() is ToolbarMiddleItem.EngineIssue)
        val usedWidth = tightPlan.sumOf { it.estimatedWidthDp.toDouble() } +
            (tightPlan.size - 1).coerceAtLeast(0) * TOOLBAR_ITEM_SPACING_DP
        assertTrue("Non-scrolling plan must stay within 180dp budget, got $usedWidth", usedWidth <= 180.0)

        // Compound DPAD buttons with long-press actions must NOT be folded into the joystick
        val compoundLeft = left.copy(
            repeatable = false,
            longPressActionType = ExtensionActionType.SEND_KEY,
            longPressValue = "shift+21"
        )
        val compoundState = state.copy(extensionButtons = listOf(compoundLeft, up, down, right))
        val compoundPlan = planNonScrollingToolbarItems(availableWidthDp = 240f, state = compoundState)
        assertTrue(compoundPlan.none { it is ToolbarMiddleItem.DirectionalJoystick })

        // Narrow surface that drops SwapScreen from toolbar automatically restores it in Quick Drawer
        val narrowSurface = DuoKeyboardSurfaceState(
            snapshot = dev.duoime.core.model.EngineSnapshot.EMPTY,
            layout = dev.duoime.core.layout.BuiltInLayouts.qwerty(),
            isReady = true,
            heightFraction = 0.75f,
            isOverlayMode = false,
            engineIssueTag = "Lite",
            toolbarPins = listOf(QuickPin.SKETCH, QuickPin.SWAP_SCREEN),
            canSwapScreen = true,
            showDismiss = true,
            drawerOpen = true
        )
        // 296dp surface -> middle width = 124dp -> fits EngineIssue (96dp), drops SKETCH & SWAP_SCREEN
        val fittedPins = resolveFittedToolbarPins(surfaceWidthDp = 296f, state = narrowSurface.toToolbarState())
        assertTrue(QuickPin.SWAP_SCREEN !in fittedPins)
        val drawerActions = DuoQuickDrawerMeta.visibleActions(
            narrowSurface.toQuickDrawerState(visibleToolbarPins = fittedPins)
        )
        assertEquals(KeyAction.SwitchVariant, drawerActions.first())
        assertTrue(
            "Dropped toolbar SwapScreen pin must become accessible in Quick Drawer",
            KeyAction.SwapScreen in drawerActions
        )
        assertTrue(
            "Dropped toolbar Sketch pin must become accessible in Quick Drawer",
            KeyAction.OpenPanel(KeyboardPanel.SKETCH) in drawerActions
        )
    }

    @Test
    fun directionalJoystickEmitsStepsRepeatsSteersAndPausesAtCenter() = runTest(StandardTestDispatcher()) {
        val left =
            ExtensionToolbarButton(
                "left",
                "←",
                ExtensionActionType.SEND_KEY,
                "${KeyCodes.KEYCODE_DPAD_LEFT}",
                repeatable = true
            )
        val up =
            ExtensionToolbarButton(
                "up",
                "↑",
                ExtensionActionType.SEND_KEY,
                "${KeyCodes.KEYCODE_DPAD_UP}",
                repeatable = true
            )
        val down =
            ExtensionToolbarButton(
                "down",
                "↓",
                ExtensionActionType.SEND_KEY,
                "${KeyCodes.KEYCODE_DPAD_DOWN}",
                repeatable = true
            )
        val right =
            ExtensionToolbarButton(
                "right",
                "→",
                ExtensionActionType.SEND_KEY,
                "${KeyCodes.KEYCODE_DPAD_RIGHT}",
                repeatable = true
            )
        val cluster = ToolbarDirectionalCluster(left = left, up = up, down = down, right = right)

        val dispatched = mutableListOf<String>()
        val pressFeedback = mutableListOf<String>()
        val repeatFeedback = mutableListOf<String>()
        val pressedState = mutableStateOf(false)
        val activeDir = mutableStateOf(CursorDirection.NONE)
        val callbacks = DuoHostAccessoryBarCallbacks(
            onButtonClick = { dispatched += it.id },
            onKeyPressDown = { pressFeedback += it.label },
            onKeyRepeat = { repeatFeedback += it.label }
        )
        val controller = DirectionalJoystickController(
            scope = this,
            dispatch = DirectionalJoystickDispatch(
                clusterRef = mutableStateOf(cluster),
                callbacksRef = mutableStateOf(callbacks),
                boundsProvider = { null }
            ),
            pressedState = pressedState,
            activeDirectionState = activeDir
        )

        // Down inside center: pressed but no step until pushed past threshold
        controller.processPointerChange(
            pointerChange(1L, Offset(40f, 40f), pressed = true, previousPressed = false),
            thresholdPx = 28f
        )
        assertTrue(pressedState.value)
        assertEquals(CursorDirection.NONE, activeDir.value)
        assertTrue(dispatched.isEmpty())

        // Push left past threshold -> immediate 1 step + repeat after 350ms
        controller.processPointerChange(
            pointerChange(1L, Offset(6f, 42f), pressed = true, previousPressed = true),
            thresholdPx = 28f
        )
        assertEquals(CursorDirection.LEFT, activeDir.value)
        assertEquals(listOf("left"), dispatched)
        assertEquals(listOf("←"), pressFeedback)

        advanceTimeBy(JOYSTICK_REPEAT_INITIAL_DELAY_MS + JOYSTICK_REPEAT_INTERVAL_MS * 2)
        runCurrent()
        assertTrue("Expected at least 3 left steps with repeat, got $dispatched", dispatched.size >= 3)
        assertTrue(dispatched.all { it == "left" })
        assertTrue(repeatFeedback.isNotEmpty())

        // Steer to UP without lifting -> immediate UP step
        val beforeSteer = dispatched.size
        controller.processPointerChange(
            pointerChange(1L, Offset(42f, 4f), pressed = true, previousPressed = true),
            thresholdPx = 28f
        )
        assertEquals(CursorDirection.UP, activeDir.value)
        assertEquals("up", dispatched[beforeSteer])

        // Return to neutral center -> pauses repeating
        val beforeCenter = dispatched.size
        controller.processPointerChange(
            pointerChange(1L, Offset(41f, 41f), pressed = true, previousPressed = true),
            thresholdPx = 28f
        )
        assertEquals(CursorDirection.NONE, activeDir.value)
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(beforeCenter, dispatched.size)

        // Release cleans up cleanly
        controller.processPointerChange(
            pointerChange(1L, Offset(41f, 41f), pressed = false, previousPressed = true),
            thresholdPx = 28f
        )
        assertFalse(pressedState.value)
        assertNull(controller.activePointerId)

        // Accessibility custom actions trigger all 4 directions
        dispatched.clear()
        val a11y = SemanticsConfiguration()
        a11y.applyDirectionalJoystickSemantics(
            DirectionalJoystickAccessibilitySpec("Pad", "Left", "Up", "Down", "Right"),
            controller::emitSingleStep
        )
        assertEquals(4, a11y[SemanticsActions.CustomActions].size)
        a11y[SemanticsActions.CustomActions].forEach { assertTrue(it.action()) }
        assertEquals(listOf("left", "up", "down", "right"), dispatched)
    }

    @Test
    fun toolbarLayoutExpandsChipsTowardSquareWithSlimmerDismissAndStableDrawerWidth() {
        val arrows = listOf(
            ExtensionToolbarButton("left", "←", ExtensionActionType.SEND_KEY, "${KeyCodes.KEYCODE_DPAD_LEFT}", true),
            ExtensionToolbarButton("up", "↑", ExtensionActionType.SEND_KEY, "${KeyCodes.KEYCODE_DPAD_UP}", true),
            ExtensionToolbarButton("down", "↓", ExtensionActionType.SEND_KEY, "${KeyCodes.KEYCODE_DPAD_DOWN}", true),
            ExtensionToolbarButton("right", "→", ExtensionActionType.SEND_KEY, "${KeyCodes.KEYCODE_DPAD_RIGHT}", true)
        )
        val state = DuoToolbarState(
            extensionButtons = arrows,
            pins = listOf(QuickPin.SKETCH, QuickPin.CLIPBOARD, QuickPin.SWAP_SCREEN),
            canUseClipboard = true,
            canSwapScreen = true,
            showDismiss = true
        )

        fun totalRowWidth(plan: DuoToolbarLayoutPlan, toolbarState: DuoToolbarState): Float {
            val showLang = !toolbarState.drawerOpen &&
                toolbarState.langKeyPlacement == dev.duoime.core.model.LangKeyPlacement.TOOLBAR
            val middleSum = plan.middleItems.sumOf { it.estimatedWidthDp.toDouble() }.toFloat() +
                (plan.middleItems.size - 1).coerceAtLeast(0) * TOOLBAR_ITEM_SPACING_DP
            var total = TOOLBAR_HORIZONTAL_PADDING_DP * 2f + plan.drawerWidthDp + TOOLBAR_ITEM_SPACING_DP + middleSum
            if (showLang) total += UNIFIED_LANG_CHIP_WIDTH_DP + TOOLBAR_ITEM_SPACING_DP
            if (toolbarState.showDismiss) total += plan.dismissWidthDp + TOOLBAR_ITEM_SPACING_DP
            return total
        }

        // 1) Wide toolbar (720dp, height 64dp -> target square = 60dp): all flexible buttons reach exact 60dp square,
        // while dismiss stays slimmer at 36dp
        val widePlan = planDuoToolbarLayout(surfaceWidthDp = 720f, toolbarHeightDp = 64f, state = state)
        assertEquals(60f, widePlan.targetSquareWidthDp, 0.01f)
        assertEquals(60f, widePlan.drawerWidthDp, 0.01f)
        assertEquals(DISMISS_CHIP_WIDTH_DP, widePlan.dismissWidthDp, 0.01f)
        assertTrue(widePlan.dismissWidthDp < widePlan.drawerWidthDp)
        assertEquals(7, widePlan.middleItems.size)
        assertTrue(widePlan.middleItems.all { kotlin.math.abs(it.estimatedWidthDp - 60f) < 0.01f })
        assertTrue(totalRowWidth(widePlan, state) <= 720.01f)

        // 2) Medium toolbar (600dp, height 64dp -> target square 60dp): 8 flexible buttons cannot all reach 60dp
        // (would need 646dp), so water-filling widens all 8 uniformly to 54.25dp WITHOUT dropping pins or folding arrows!
        val mediumPlan = planDuoToolbarLayout(surfaceWidthDp = 600f, toolbarHeightDp = 64f, state = state)
        assertEquals(3, mediumPlan.middleItems.filterIsInstance<ToolbarMiddleItem.Pin>().size)
        assertEquals(4, mediumPlan.middleItems.filterIsInstance<ToolbarMiddleItem.Extension>().size)
        assertTrue(mediumPlan.middleItems.none { it is ToolbarMiddleItem.DirectionalJoystick })
        assertEquals(54.25f, mediumPlan.drawerWidthDp, 0.05f)
        assertTrue(mediumPlan.middleItems.all { kotlin.math.abs(it.estimatedWidthDp - 54.25f) < 0.05f })
        assertEquals(DISMISS_CHIP_WIDTH_DP, mediumPlan.dismissWidthDp, 0.01f)
        assertEquals(600f, totalRowWidth(mediumPlan, state), 0.05f)

        // 3) Opening quick drawer locks Drawer button width to closed plan (0px thumb shift)
        val openMediumPlan = planDuoToolbarLayout(
            surfaceWidthDp = 600f,
            toolbarHeightDp = 64f,
            state = state.copy(drawerOpen = true)
        )
        assertEquals(mediumPlan.drawerWidthDp, openMediumPlan.drawerWidthDp, 0.01f)
        assertTrue(totalRowWidth(openMediumPlan, state.copy(drawerOpen = true)) <= 600.01f)

        // 4) Standard portrait phone without arrows (390dp, height 54dp -> target square 50dp):
        // Drawer + 3 icon pins all become 50x50 squares while dismiss remains 36dp
        val noArrowState = state.copy(extensionButtons = emptyList())
        val phonePlan = planDuoToolbarLayout(surfaceWidthDp = 390f, toolbarHeightDp = 54f, state = noArrowState)
        assertEquals(50f, phonePlan.drawerWidthDp, 0.01f)
        assertEquals(3, phonePlan.middleItems.size)
        assertTrue(phonePlan.middleItems.all { kotlin.math.abs(it.estimatedWidthDp - 50f) < 0.01f })
        assertEquals(DISMISS_CHIP_WIDTH_DP, phonePlan.dismissWidthDp, 0.01f)
        assertTrue(totalRowWidth(phonePlan, noArrowState) <= 390.01f)

        // 5) Compact height (40dp -> inner 36dp): never shrinks icon pins below 42dp or arrows below 44dp
        val compactPlan = planDuoToolbarLayout(surfaceWidthDp = 600f, toolbarHeightDp = 40f, state = state)
        assertEquals(ICON_PIN_WIDTH_DP, compactPlan.drawerWidthDp, 0.01f)
        assertEquals(DISMISS_CHIP_WIDTH_DP, compactPlan.dismissWidthDp, 0.01f)
        assertTrue(
            compactPlan.middleItems.filterIsInstance<ToolbarMiddleItem.Pin>()
                .all { it.estimatedWidthDp == ICON_PIN_WIDTH_DP }
        )
        assertTrue(
            compactPlan.middleItems.filterIsInstance<ToolbarMiddleItem.Extension>()
                .all { it.estimatedWidthDp == DIRECTIONAL_ARROW_WIDTH_DP }
        )

        // 6) Narrow surface (340dp) collapses arrows to joystick and expands remaining chips within budget
        val narrowPlan = planDuoToolbarLayout(surfaceWidthDp = 340f, toolbarHeightDp = 60f, state = state)
        assertEquals(1, narrowPlan.middleItems.filterIsInstance<ToolbarMiddleItem.DirectionalJoystick>().size)
        assertTrue(totalRowWidth(narrowPlan, state) <= 340.01f)
        assertTrue(narrowPlan.drawerWidthDp >= ICON_PIN_WIDTH_DP)

        // 7) Water-filling unit checks: step-wise catch-up, empty, zero, and infinite extra
        assertTrue(distributeSquareWidths(emptyList(), emptyList(), 100f).isEmpty())
        assertEquals(listOf(42f, 44f), distributeSquareWidths(listOf(42f, 44f), listOf(60f, 60f), 0f))
        assertEquals(listOf(43f, 44f), distributeSquareWidths(listOf(42f, 44f), listOf(60f, 60f), 1f))
        val level = distributeSquareWidths(listOf(42f, 42f, 44f, 44f), listOf(60f, 60f, 60f, 60f), 20f)
        assertTrue(level.all { kotlin.math.abs(it - 48f) < 0.01f })
        assertEquals(
            listOf(60f, 60f),
            distributeSquareWidths(listOf(42f, 44f), listOf(60f, 60f), Float.POSITIVE_INFINITY)
        )
    }

    @Test
    fun splitCandidateTrailingPlannerLocksArrowWidthsFoldsWhenNarrowAndChunksDrawerRows() {
        val left = ExtensionToolbarButton(
            "left",
            "←",
            ExtensionActionType.SEND_KEY,
            "${KeyCodes.KEYCODE_DPAD_LEFT}",
            repeatable = true
        )
        val up = ExtensionToolbarButton(
            "up",
            "↑",
            ExtensionActionType.SEND_KEY,
            "${KeyCodes.KEYCODE_DPAD_UP}",
            repeatable = true
        )
        val down = ExtensionToolbarButton(
            "down",
            "↓",
            ExtensionActionType.SEND_KEY,
            "${KeyCodes.KEYCODE_DPAD_DOWN}",
            repeatable = true
        )
        val right = ExtensionToolbarButton(
            "right",
            "→",
            ExtensionActionType.SEND_KEY,
            "${KeyCodes.KEYCODE_DPAD_RIGHT}",
            repeatable = true
        )
        val state = DuoToolbarState(
            extensionButtons = listOf(left, up, down, right),
            pins = listOf(QuickPin.SKETCH, QuickPin.VOICE, QuickPin.CLIPBOARD),
            canUseVoice = true,
            canUseClipboard = true,
            showDismiss = true
        )

        // Wide surface (600dp, height 64dp): exact same 4 arrow widths as idle DuoToolbar (0px shift)
        // plus leading 中/EN chip under TOOLBAR placement
        val idleWide = planDuoToolbarLayout(surfaceWidthDp = 600f, toolbarHeightDp = 64f, state = state)
        val splitWide = planSplitCandidateTrailingToolbar(surfaceWidthDp = 600f, toolbarHeightDp = 64f, state = state)!!
        assertTrue(splitWide.showLeadingLangChip)
        val idleArrows = idleWide.middleItems.filterIsInstance<ToolbarMiddleItem.Extension>()
        val splitArrows = splitWide.directionalItems.filterIsInstance<ToolbarMiddleItem.Extension>()
        assertEquals(4, splitArrows.size)
        for (i in idleArrows.indices) {
            assertEquals(idleArrows[i].estimatedWidthDp, splitArrows[i].estimatedWidthDp, 0.01f)
        }
        assertTrue(splitWide.showDismiss)
        assertEquals(idleWide.dismissWidthDp, splitWide.dismissWidthDp, 0.01f)

        // Narrow surface (360dp, no pins, GRID): folds expanded arrows into joystick without leading 中/EN
        val narrowNoPinState = state.copy(
            pins = emptyList(),
            langKeyPlacement = dev.duoime.core.model.LangKeyPlacement.GRID
        )
        val splitNarrow = planSplitCandidateTrailingToolbar(
            surfaceWidthDp = 360f,
            toolbarHeightDp = 50f,
            state = narrowNoPinState
        )!!
        assertFalse(splitNarrow.showLeadingLangChip)
        assertEquals(1, splitNarrow.directionalItems.filterIsInstance<ToolbarMiddleItem.DirectionalJoystick>().size)

        // Phone surface (360dp, TOOLBAR) with arrows keeps BOTH leading 中/EN and trailing joystick
        val splitPhoneWithArrows = planSplitCandidateTrailingToolbar(
            surfaceWidthDp = 360f,
            toolbarHeightDp = 50f,
            state = state
        )!!
        assertTrue(splitPhoneWithArrows.showLeadingLangChip)
        assertEquals(
            1,
            splitPhoneWithArrows.directionalItems.filterIsInstance<ToolbarMiddleItem.DirectionalJoystick>().size
        )
        assertTrue(splitPhoneWithArrows.showDismiss)

        // Normal host without directional arrows (TOOLBAR placement): keeps leading 中/EN only (no trailing Dismiss)
        val noArrowToolbarPlan = planSplitCandidateTrailingToolbar(
            surfaceWidthDp = 360f,
            toolbarHeightDp = 50f,
            state = state.copy(extensionButtons = emptyList())
        )!!
        assertTrue(noArrowToolbarPlan.showLeadingLangChip)
        assertTrue(noArrowToolbarPlan.directionalItems.isEmpty())
        assertFalse(noArrowToolbarPlan.showDismiss)

        // Ultra-narrow surface (200dp) with both 中/EN and arrows drops trailing arrows first to keep 中/EN reachable
        val ultraNarrowPlan = planSplitCandidateTrailingToolbar(
            surfaceWidthDp = 200f,
            toolbarHeightDp = 48f,
            state = state
        )!!
        assertTrue(ultraNarrowPlan.showLeadingLangChip)
        assertTrue(ultraNarrowPlan.directionalItems.isEmpty())
        assertFalse(ultraNarrowPlan.showDismiss)

        // No-arrow host under GRID placement or disabled language toggle returns null -> full-width CandidateBar
        assertNull(
            planSplitCandidateTrailingToolbar(
                surfaceWidthDp = 600f,
                toolbarHeightDp = 60f,
                state = narrowNoPinState.copy(extensionButtons = emptyList())
            )
        )
        assertNull(
            planSplitCandidateTrailingToolbar(
                surfaceWidthDp = 600f,
                toolbarHeightDp = 60f,
                state = state.copy(extensionButtons = emptyList(), canToggleLanguage = false)
            )
        )
        // Pathological tiny surface returns null -> safe fallback to full-width CandidateBar
        assertNull(planSplitCandidateTrailingToolbar(surfaceWidthDp = 80f, toolbarHeightDp = 48f, state = state))

        // Quick Drawer balanced 1-or-2-row utility grid chunking
        assertEquals(listOf(listOf(1, 2, 3)), dev.duoime.ui.panel.chunkDrawerUtilityTiles(listOf(1, 2, 3)))
        assertEquals(
            listOf(listOf(1, 2), listOf(3, 4)),
            dev.duoime.ui.panel.chunkDrawerUtilityTiles(listOf(1, 2, 3, 4))
        )
        assertEquals(
            listOf(listOf(1, 2, 3), listOf(4, 5, 6)),
            dev.duoime.ui.panel.chunkDrawerUtilityTiles(listOf(1, 2, 3, 4, 5, 6))
        )
        assertEquals(
            listOf(listOf(1, 2, 3, 4), listOf(5, 6, 7)),
            dev.duoime.ui.panel.chunkDrawerUtilityTiles(listOf(1, 2, 3, 4, 5, 6, 7))
        )
    }

    @Test
    fun candidateChipStyleUsesLightweightBorderlessThreeTierHierarchy() {
        val themes = listOf(
            DuoDarkColors to false,
            DuoCharcoalColors to false,
            DuoNeonGlassColors to false,
            DuoLightColors to false,
            DuoParchmentColors to false,
            DuoEinkColors to true,
            DuoEinkKaleidoColors to true
        )
        for ((colors, isEink) in themes) {
            val highlighted = resolveCandidateChipStyle(
                colors = colors,
                highlighted = true,
                isPassiveLead = false,
                isEink = isEink
            )
            val passiveLead = resolveCandidateChipStyle(
                colors = colors,
                highlighted = false,
                isPassiveLead = true,
                isEink = isEink
            )
            val regular = resolveCandidateChipStyle(
                colors = colors,
                highlighted = false,
                isPassiveLead = false,
                isEink = isEink
            )

            // Tier 3 (regular) floats cleanly on barBackground with transparent surface and calmer ink
            assertEquals(Color.Transparent, regular.background)
            assertTrue(regular.textColor != colors.keyText)

            // Tier 1 (highlighted) uses a soft translucent accent wash instead of an opaque solid block
            assertTrue(highlighted.background != colors.chipSelectedBackground)
            assertTrue(highlighted.background.alpha in 0.10f..0.25f)
            assertEquals(colors.keyText, highlighted.textColor)

            // Tier 2 (passive English lead) uses a lighter neutral mist pill than Tier 1
            assertTrue(passiveLead.background.alpha > 0f)
            assertTrue(passiveLead.background.alpha < highlighted.background.alpha)
            assertEquals(colors.keyText, passiveLead.textColor)

            // Typography weight steps clearly from lead/highlighted down to regular words
            assertTrue(highlighted.fontWeight > regular.fontWeight)
            assertTrue(passiveLead.fontWeight > regular.fontWeight)
        }
    }
}
