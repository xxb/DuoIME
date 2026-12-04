// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.bar

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.Language
import dev.duoime.ui.theme.DuoDarkColors
import dev.duoime.ui.theme.DuoEinkColors
import dev.duoime.ui.theme.DuoLightColors
import dev.duoime.ui.theme.disabledTextColor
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
        assertEquals("中·26", formatUnifiedLangLabel(Language.CHINESE, ChineseScheme.PINYIN_26))
        assertEquals("中·9", formatUnifiedLangLabel(Language.CHINESE, ChineseScheme.PINYIN_T9))
        assertEquals("中·双", formatUnifiedLangLabel(Language.CHINESE, ChineseScheme.XIAOHE_SHUANGPIN))
        assertEquals("英·26", formatUnifiedLangLabel(Language.ENGLISH, ChineseScheme.PINYIN_26))
        assertEquals("英·9", formatUnifiedLangLabel(Language.ENGLISH, ChineseScheme.PINYIN_T9))
        assertEquals("英·双", formatUnifiedLangLabel(Language.ENGLISH, ChineseScheme.XIAOHE_SHUANGPIN))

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
        assertEquals(listOf(FeedbackKey(KeyAction.ToggleLanguage, "中·26", FeedbackZone.TOOLBAR)), feedback)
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
            listOf(FeedbackKey(KeyAction.ToggleLanguage, "中·26", FeedbackZone.TOOLBAR)),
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
                FeedbackKey(toT9, "中·26", FeedbackZone.TOOLBAR),
                FeedbackKey(KeyAction.SwitchVariant, "中·26", FeedbackZone.TOOLBAR)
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
            listOf(FeedbackKey(to26, "中·9", FeedbackZone.TOOLBAR)),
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

            // Chinese & English remain distinguishable via calm ink/typography contrast
            val expectedCnFg = if (isEink) colors.keyText else colors.preeditText
            assertEquals(expectedCnFg, cnRest.foreground)
            assertEquals(colors.keyText, enRest.foreground)
            assertEquals(colors.keySecondaryText, cnRest.hint)

            val tokens = UnifiedLangShortTokens()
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
            assertEquals("中·26", cnStyled.text)
            assertEquals("英·26", enStyled.text)
            assertTrue(cnStyled.spanStyles[0].item.fontWeight != enStyled.spanStyles[0].item.fontWeight)
        }
    }
}
