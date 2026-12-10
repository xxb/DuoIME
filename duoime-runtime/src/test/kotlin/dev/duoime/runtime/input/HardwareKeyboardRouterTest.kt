// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.input

import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.CandidateNavAction
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.Language
import dev.duoime.runtime.DuoImePostureKeys
import dev.duoime.runtime.PostureSchemeCoordinator
import dev.duoime.runtime.settings.DuoImeSettings
import dev.duoime.runtime.settings.DuoImeSettingsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HardwareKeyboardRouterTest {

    private class InMemorySettingsStore(private var state: DuoImeSettings) : DuoImeSettingsStore {
        override fun load(): DuoImeSettings = state

        override fun save(settings: DuoImeSettings) {
            state = settings
        }

        override fun observe(onChanged: (DuoImeSettings) -> Unit): AutoCloseable = AutoCloseable {}
    }

    private fun chineseIdleContext(): HardwareKeyboardContext = HardwareKeyboardContext(
        isEditableTarget = true,
        isAlphabeticKeyboard = true,
        effectiveLanguage = Language.CHINESE
    )

    private fun chineseComposingContext(candidateCount: Int = 5): HardwareKeyboardContext = HardwareKeyboardContext(
        isEditableTarget = true,
        isAlphabeticKeyboard = true,
        effectiveLanguage = Language.CHINESE,
        isComposing = true,
        isSelectionActive = true,
        candidateCountOnPage = candidateCount
    )

    @Test
    fun editableTargetClassifierAllowsTextAndTerminalsWhileExcludingLauncherAndGames() {
        assertFalse(
            isEditableEditorTarget(hasInputConnection = false, inputType = 1, imeOptions = 0, hasExtension = true)
        )
        assertFalse(
            isEditableEditorTarget(hasInputConnection = true, inputType = 0, imeOptions = 0, hasExtension = false)
        )
        assertTrue(
            isEditableEditorTarget(hasInputConnection = true, inputType = 1, imeOptions = 0, hasExtension = false)
        )
        assertTrue(
            isEditableEditorTarget(hasInputConnection = true, inputType = 2, imeOptions = 0, hasExtension = false)
        )
        assertTrue(
            isEditableEditorTarget(hasInputConnection = true, inputType = 0, imeOptions = 0, hasExtension = true)
        )
        assertTrue(
            isEditableEditorTarget(
                hasInputConnection = true,
                inputType = 0,
                imeOptions = 0x02000000,
                hasExtension = false
            )
        )
    }

    @Test
    fun chineseCompositionHandlesLettersSelectionPagingNavigationAndBackspaceHoldBraking() {
        val tracker = HardwareKeyboardSessionTracker()
        val idle = chineseIdleContext()

        assertEquals(
            HardwareKeyDownDecision.DispatchAction(KeyAction.Engine(KeyCodes.keysymForChar('n'))),
            tracker.onKeyDown(
                HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_N, unicodeChar = 'n'.code),
                idle
            )
        )
        assertTrue(
            tracker.onKeyUp(
                deviceId = 7,
                keyCode = KeyCodes.KEYCODE_N,
                eventTimeMs = 20L,
                canToggleLanguage = true
            ).consumed
        )

        val composing = chineseComposingContext(candidateCount = 5)
        assertEquals(
            HardwareKeyDownDecision.SelectCandidate(2),
            tracker.onKeyDown(
                HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_3, unicodeChar = '3'.code),
                composing
            )
        )
        assertEquals(
            HardwareKeyDownDecision.ConsumedNoOp,
            tracker.onKeyDown(
                HardwareKeyDownInput(
                    deviceId = 7,
                    keyCode = KeyCodes.KEYCODE_3,
                    repeatCount = 1,
                    unicodeChar = '3'.code
                ),
                composing
            )
        )
        assertTrue(
            tracker.onKeyUp(
                deviceId = 7,
                keyCode = KeyCodes.KEYCODE_3,
                eventTimeMs = 50L,
                canToggleLanguage = true
            ).consumed
        )

        assertEquals(
            HardwareKeyDownDecision.ConsumedNoOp,
            tracker.onKeyDown(
                HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_8, unicodeChar = '8'.code),
                composing
            )
        )
        assertTrue(
            tracker.onKeyUp(
                deviceId = 7,
                keyCode = KeyCodes.KEYCODE_8,
                eventTimeMs = 60L,
                canToggleLanguage = true
            ).consumed
        )

        assertEquals(
            HardwareKeyDownDecision.DispatchNav(CandidateNavAction.PagePrev),
            tracker.onKeyDown(
                HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_MINUS, unicodeChar = '-'.code),
                composing
            )
        )
        assertEquals(
            HardwareKeyDownDecision.DispatchNav(CandidateNavAction.PageNext),
            tracker.onKeyDown(
                HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_EQUALS, unicodeChar = '='.code),
                composing
            )
        )
        assertEquals(
            HardwareKeyDownDecision.DispatchNav(CandidateNavAction.MoveRight),
            tracker.onKeyDown(HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_TAB), composing)
        )
        assertEquals(
            HardwareKeyDownDecision.DispatchNav(CandidateNavAction.MoveLeft),
            tracker.onKeyDown(
                HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_TAB, metaState = KeyCodes.META_SHIFT_ON),
                composing
            )
        )
        assertEquals(
            HardwareKeyDownDecision.DispatchAction(KeyAction.Space),
            tracker.onKeyDown(HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_SPACE), composing)
        )
        assertEquals(
            HardwareKeyDownDecision.DispatchAction(KeyAction.Enter),
            tracker.onKeyDown(HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_ENTER), composing)
        )
        assertEquals(
            HardwareKeyDownDecision.DispatchNav(CandidateNavAction.Cancel),
            tracker.onKeyDown(HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_ESCAPE), composing)
        )

        // Held Backspace repeats while composing, then brakes cleanly once composition empties
        assertEquals(
            HardwareKeyDownDecision.DispatchAction(KeyAction.Backspace),
            tracker.onKeyDown(HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_DEL), composing)
        )
        assertEquals(
            HardwareKeyDownDecision.DispatchAction(KeyAction.Backspace),
            tracker.onKeyDown(
                HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_DEL, repeatCount = 1),
                composing
            )
        )
        assertEquals(
            HardwareKeyDownDecision.ConsumedNoOp,
            tracker.onKeyDown(
                HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_DEL, repeatCount = 2),
                idle
            )
        )
        assertTrue(
            tracker.onKeyUp(
                deviceId = 7,
                keyCode = KeyCodes.KEYCODE_DEL,
                eventTimeMs = 120L,
                canToggleLanguage = true
            ).consumed
        )
    }

    @Test
    fun bareShiftTapAndCtrlSpaceToggleLanguageWithoutBreakingShiftChordsOrExternalSelection() {
        val tracker = HardwareKeyboardSessionTracker()
        val idle = chineseIdleContext()

        // Quick bare Shift tap (< 350ms) toggles on keyUp while passing Shift down/up through
        assertEquals(
            HardwareKeyDownDecision.PassThrough,
            tracker.onKeyDown(
                HardwareKeyDownInput(deviceId = 7, keyCode = 59, downTimeMs = 100L, eventTimeMs = 100L),
                idle
            )
        )
        assertEquals(
            HardwareKeyUpDecision(consumed = false, toggleLanguage = true),
            tracker.onKeyUp(deviceId = 7, keyCode = 59, eventTimeMs = 240L, canToggleLanguage = true)
        )

        // Shift + A disarms bare Shift and passes uppercase A through
        tracker.onKeyDown(HardwareKeyDownInput(deviceId = 7, keyCode = 59, downTimeMs = 300L, eventTimeMs = 300L), idle)
        assertEquals(
            HardwareKeyDownDecision.PassThrough,
            tracker.onKeyDown(
                HardwareKeyDownInput(
                    deviceId = 7,
                    keyCode = KeyCodes.KEYCODE_A,
                    metaState = KeyCodes.META_SHIFT_ON,
                    unicodeChar = 'A'.code,
                    downTimeMs = 320L,
                    eventTimeMs = 320L
                ),
                idle
            )
        )
        assertEquals(
            HardwareKeyUpDecision(consumed = false, toggleLanguage = false),
            tracker.onKeyUp(deviceId = 7, keyCode = 59, eventTimeMs = 360L, canToggleLanguage = true)
        )

        // Holding Shift longer than 350ms does not toggle
        tracker.onKeyDown(HardwareKeyDownInput(deviceId = 7, keyCode = 59, downTimeMs = 400L, eventTimeMs = 400L), idle)
        assertEquals(
            HardwareKeyUpDecision(consumed = false, toggleLanguage = false),
            tracker.onKeyUp(deviceId = 7, keyCode = 59, eventTimeMs = 800L, canToggleLanguage = true)
        )

        // External selection change (e.g. Shift+Click) disarms pending Shift
        tracker.onKeyDown(HardwareKeyDownInput(deviceId = 7, keyCode = 59, downTimeMs = 900L, eventTimeMs = 900L), idle)
        tracker.cancelPendingShift()
        assertEquals(
            HardwareKeyUpDecision(consumed = false, toggleLanguage = false),
            tracker.onKeyUp(deviceId = 7, keyCode = 59, eventTimeMs = 950L, canToggleLanguage = true)
        )

        // Ctrl+Space toggles once on down and ignores repeats
        assertEquals(
            HardwareKeyDownDecision.ToggleLanguage,
            tracker.onKeyDown(
                HardwareKeyDownInput(
                    deviceId = 7,
                    keyCode = KeyCodes.KEYCODE_SPACE,
                    metaState = KeyCodes.META_CTRL_ON
                ),
                idle
            )
        )
        assertEquals(
            HardwareKeyDownDecision.ConsumedNoOp,
            tracker.onKeyDown(
                HardwareKeyDownInput(
                    deviceId = 7,
                    keyCode = KeyCodes.KEYCODE_SPACE,
                    metaState = KeyCodes.META_CTRL_ON,
                    repeatCount = 1
                ),
                idle
            )
        )
        assertTrue(
            tracker.onKeyUp(
                deviceId = 7,
                keyCode = KeyCodes.KEYCODE_SPACE,
                eventTimeMs = 990L,
                canToggleLanguage = true
            ).consumed
        )
    }

    @Test
    fun chordsPassThroughWhenIdleAndCleanUpWhenComposingAndIdlePunctuationAndAsciiLatchRouteCleanly() {
        val tracker = HardwareKeyboardSessionTracker()
        val idle = chineseIdleContext()
        val composing = chineseComposingContext()

        // Ctrl+C passes through when idle, dispatches KeyAction.Code when composing
        assertEquals(
            HardwareKeyDownDecision.PassThrough,
            tracker.onKeyDown(
                HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_C, metaState = KeyCodes.META_CTRL_ON),
                idle
            )
        )
        assertFalse(
            tracker.onKeyUp(
                deviceId = 7,
                keyCode = KeyCodes.KEYCODE_C,
                eventTimeMs = 10L,
                canToggleLanguage = true
            ).consumed
        )

        assertEquals(
            HardwareKeyDownDecision.DispatchAction(KeyAction.Code(KeyCodes.KEYCODE_C, KeyCodes.META_CTRL_ON)),
            tracker.onKeyDown(
                HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_C, metaState = KeyCodes.META_CTRL_ON),
                composing
            )
        )
        assertTrue(
            tracker.onKeyUp(
                deviceId = 7,
                keyCode = KeyCodes.KEYCODE_C,
                eventTimeMs = 20L,
                canToggleLanguage = true
            ).consumed
        )

        // Idle Chinese punctuation goes to engine; '/' triggers Text for ASCII latch; digits pass through
        assertEquals(
            HardwareKeyDownDecision.DispatchAction(KeyAction.Engine(KeyCodes.keysymForChar(','))),
            tracker.onKeyDown(
                HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_COMMA, unicodeChar = ','.code),
                idle
            )
        )
        assertEquals(
            HardwareKeyDownDecision.DispatchAction(KeyAction.Text("/")),
            tracker.onKeyDown(
                HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_SLASH, unicodeChar = '/'.code),
                idle
            )
        )
        assertEquals(
            HardwareKeyDownDecision.PassThrough,
            tracker.onKeyDown(
                HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_5, unicodeChar = '5'.code),
                idle
            )
        )

        // While ASCII latch is active, Space/Backspace/Escape/letters route through controller
        val latched = idle.copy(asciiLatchActive = true)
        assertEquals(
            HardwareKeyDownDecision.DispatchAction(KeyAction.Engine(KeyCodes.keysymForChar('h'))),
            tracker.onKeyDown(
                HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_H, unicodeChar = 'h'.code),
                latched
            )
        )
        assertEquals(
            HardwareKeyDownDecision.DispatchAction(KeyAction.ClearPreedit),
            tracker.onKeyDown(HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_ESCAPE), latched)
        )
        // Navigation keys while ASCII latch is active route through KeyAction.Code so actor updates/clears the latch,
        // and preserve auto-repeat until keyUp even after vertical navigation clears the latch.
        assertEquals(
            HardwareKeyDownDecision.DispatchAction(KeyAction.Code(KeyCodes.KEYCODE_DPAD_LEFT, 0)),
            tracker.onKeyDown(HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_DPAD_LEFT), latched)
        )
        assertEquals(
            HardwareKeyDownDecision.DispatchAction(KeyAction.Code(KeyCodes.KEYCODE_DPAD_LEFT, 0)),
            tracker.onKeyDown(
                HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_DPAD_LEFT, repeatCount = 1),
                latched
            )
        )
        assertTrue(
            tracker.onKeyUp(
                deviceId = 7,
                keyCode = KeyCodes.KEYCODE_DPAD_LEFT,
                eventTimeMs = 22L,
                canToggleLanguage = true
            ).consumed
        )
        assertEquals(
            HardwareKeyDownDecision.DispatchAction(
                KeyAction.Code(KeyCodes.KEYCODE_DPAD_RIGHT, KeyCodes.META_SHIFT_ON)
            ),
            tracker.onKeyDown(
                HardwareKeyDownInput(
                    deviceId = 7,
                    keyCode = KeyCodes.KEYCODE_DPAD_RIGHT,
                    metaState = KeyCodes.META_SHIFT_ON
                ),
                latched
            )
        )
        assertEquals(
            HardwareKeyDownDecision.DispatchAction(
                KeyAction.Code(KeyCodes.KEYCODE_DPAD_RIGHT, KeyCodes.META_SHIFT_ON)
            ),
            tracker.onKeyDown(
                HardwareKeyDownInput(
                    deviceId = 7,
                    keyCode = KeyCodes.KEYCODE_DPAD_RIGHT,
                    metaState = KeyCodes.META_SHIFT_ON,
                    repeatCount = 1
                ),
                latched
            )
        )
        assertTrue(
            tracker.onKeyUp(
                deviceId = 7,
                keyCode = KeyCodes.KEYCODE_DPAD_RIGHT,
                eventTimeMs = 24L,
                canToggleLanguage = true
            ).consumed
        )
        assertEquals(
            HardwareKeyDownDecision.DispatchAction(KeyAction.Code(KeyCodes.KEYCODE_DPAD_DOWN, 0)),
            tracker.onKeyDown(HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_DPAD_DOWN), latched)
        )
        assertEquals(
            HardwareKeyDownDecision.DispatchAction(KeyAction.Code(KeyCodes.KEYCODE_DPAD_DOWN, 0)),
            tracker.onKeyDown(
                HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_DPAD_DOWN, repeatCount = 1),
                idle
            )
        )
        assertTrue(
            tracker.onKeyUp(
                deviceId = 7,
                keyCode = KeyCodes.KEYCODE_DPAD_DOWN,
                eventTimeMs = 26L,
                canToggleLanguage = true
            ).consumed
        )
        assertEquals(
            HardwareKeyDownDecision.DispatchAction(KeyAction.Code(KeyCodes.KEYCODE_TAB, 0)),
            tracker.onKeyDown(HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_TAB), latched)
        )
        // Non-letter ASCII repeats while latched, while idle Chinese punctuation does not auto-repeat
        assertEquals(
            HardwareKeyDownDecision.DispatchAction(KeyAction.Engine(KeyCodes.keysymForChar('-'))),
            tracker.onKeyDown(
                HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_MINUS, unicodeChar = '-'.code),
                latched
            )
        )
        assertEquals(
            HardwareKeyDownDecision.DispatchAction(KeyAction.Engine(KeyCodes.keysymForChar('-'))),
            tracker.onKeyDown(
                HardwareKeyDownInput(
                    deviceId = 7,
                    keyCode = KeyCodes.KEYCODE_MINUS,
                    repeatCount = 1,
                    unicodeChar = '-'.code
                ),
                latched
            )
        )
        assertTrue(
            tracker.onKeyUp(
                deviceId = 7,
                keyCode = KeyCodes.KEYCODE_MINUS,
                eventTimeMs = 28L,
                canToggleLanguage = true
            ).consumed
        )
        assertEquals(
            HardwareKeyDownDecision.ConsumedNoOp,
            tracker.onKeyDown(
                HardwareKeyDownInput(
                    deviceId = 7,
                    keyCode = KeyCodes.KEYCODE_COMMA,
                    repeatCount = 1,
                    unicodeChar = ','.code
                ),
                idle
            )
        )
        // Chord shortcuts while ASCII latch is active route through KeyAction.Code so the actor clears the latch
        assertEquals(
            HardwareKeyDownDecision.DispatchAction(KeyAction.Code(KeyCodes.KEYCODE_A, KeyCodes.META_CTRL_ON)),
            tracker.onKeyDown(
                HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_A, metaState = KeyCodes.META_CTRL_ON),
                latched
            )
        )
        assertTrue(
            tracker.onKeyUp(
                deviceId = 7,
                keyCode = KeyCodes.KEYCODE_A,
                eventTimeMs = 30L,
                canToggleLanguage = true
            ).consumed
        )

        // Ctrl+Shift+Space passes through instead of toggling language
        assertEquals(
            HardwareKeyDownDecision.PassThrough,
            tracker.onKeyDown(
                HardwareKeyDownInput(
                    deviceId = 7,
                    keyCode = KeyCodes.KEYCODE_SPACE,
                    metaState = KeyCodes.META_CTRL_ON or KeyCodes.META_SHIFT_ON
                ),
                idle
            )
        )

        // Held key stops dispatching if target turns non-editable mid-hold
        assertEquals(
            HardwareKeyDownDecision.DispatchAction(KeyAction.Engine(KeyCodes.keysymForChar('h'))),
            tracker.onKeyDown(
                HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_H, unicodeChar = 'h'.code),
                idle
            )
        )
        assertEquals(
            HardwareKeyDownDecision.ConsumedNoOp,
            tracker.onKeyDown(
                HardwareKeyDownInput(
                    deviceId = 7,
                    keyCode = KeyCodes.KEYCODE_H,
                    repeatCount = 1,
                    unicodeChar = 'h'.code
                ),
                idle.copy(isEditableTarget = false)
            )
        )
        assertTrue(
            tracker.onKeyUp(
                deviceId = 7,
                keyCode = KeyCodes.KEYCODE_H,
                eventTimeMs = 40L,
                canToggleLanguage = true
            ).consumed
        )
    }

    @Test
    fun hardwareKeyboardPostureDefaultsGlobalT9ToPinyin26WhilePreservingXiaoheShuangpin() {
        assertEquals(
            DuoImePostureKeys.HARDWARE_KEYBOARD,
            DuoImePostureKeys.resolve(isOverlay = false, isPortrait = false, isHardwareKeyboard = true)
        )
        assertEquals(
            DuoImePostureKeys.OVERLAY,
            DuoImePostureKeys.resolve(isOverlay = true, isPortrait = false, isHardwareKeyboard = true)
        )

        var appliedKey: String? = null
        var appliedScheme: ChineseScheme? = null
        val t9Store = InMemorySettingsStore(DuoImeSettings(chineseScheme = ChineseScheme.PINYIN_T9))
        val t9Coordinator = PostureSchemeCoordinator(
            settingsStore = t9Store,
            onApplyPosture = { key, scheme ->
                appliedKey = key
                appliedScheme = scheme
            },
            initialPostureKey = DuoImePostureKeys.PORTRAIT
        )
        assertTrue(t9Coordinator.onPostureChanged(DuoImePostureKeys.HARDWARE_KEYBOARD))
        assertEquals(DuoImePostureKeys.HARDWARE_KEYBOARD, appliedKey)
        assertEquals(ChineseScheme.PINYIN_26, appliedScheme)
        assertTrue(t9Store.load().postureSchemes.isEmpty())

        val xiaoheStore = InMemorySettingsStore(DuoImeSettings(chineseScheme = ChineseScheme.XIAOHE_SHUANGPIN))
        val xiaoheCoordinator = PostureSchemeCoordinator(
            settingsStore = xiaoheStore,
            onApplyPosture = { key, scheme ->
                appliedKey = key
                appliedScheme = scheme
            },
            initialPostureKey = DuoImePostureKeys.PORTRAIT
        )
        assertTrue(xiaoheCoordinator.onPostureChanged(DuoImePostureKeys.HARDWARE_KEYBOARD))
        assertEquals(DuoImePostureKeys.HARDWARE_KEYBOARD, appliedKey)
        assertNull(appliedScheme)
    }

    @Test
    fun rapidBackToBackKeysPreserveFifoOrderingBeforeActorSnapshotCatchesUp() {
        val tracker = HardwareKeyboardSessionTracker()
        val staleIdle = chineseIdleContext()

        // Press 'n' then Space immediately before uiState.isComposing flips to true
        assertEquals(
            HardwareKeyDownDecision.DispatchAction(KeyAction.Engine(KeyCodes.keysymForChar('n'))),
            tracker.onKeyDown(
                HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_N, unicodeChar = 'n'.code),
                staleIdle
            )
        )
        assertEquals(
            HardwareKeyDownDecision.DispatchAction(KeyAction.Space),
            tracker.onKeyDown(HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_SPACE), staleIdle)
        )
        assertTrue(
            tracker.onKeyUp(
                deviceId = 7,
                keyCode = KeyCodes.KEYCODE_SPACE,
                eventTimeMs = 10L,
                canToggleLanguage = true
            ).consumed
        )

        // Press 'n' then '1' immediately -> SelectCandidate(0), clearing optimistic composing so Space passes through
        assertEquals(
            HardwareKeyDownDecision.DispatchAction(KeyAction.Engine(KeyCodes.keysymForChar('n'))),
            tracker.onKeyDown(
                HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_N, unicodeChar = 'n'.code),
                staleIdle
            )
        )
        assertEquals(
            HardwareKeyDownDecision.SelectCandidate(0),
            tracker.onKeyDown(
                HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_1, unicodeChar = '1'.code),
                staleIdle
            )
        )
        assertEquals(
            HardwareKeyDownDecision.PassThrough,
            tracker.onKeyDown(HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_SPACE), staleIdle)
        )

        // Press 'n' then Backspace immediately -> decrements pending count back to 0 so subsequent Space passes through
        assertEquals(
            HardwareKeyDownDecision.DispatchAction(KeyAction.Engine(KeyCodes.keysymForChar('n'))),
            tracker.onKeyDown(
                HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_N, unicodeChar = 'n'.code),
                staleIdle
            )
        )
        assertEquals(
            HardwareKeyDownDecision.DispatchAction(KeyAction.Backspace),
            tracker.onKeyDown(HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_DEL), staleIdle)
        )
        assertEquals(
            HardwareKeyDownDecision.PassThrough,
            tracker.onKeyDown(HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_SPACE), staleIdle)
        )

        // Tap bare Shift to switch EN -> ZH, then immediately press 'n' before uiState flips to CHINESE
        val staleEnglish = staleIdle.copy(effectiveLanguage = Language.ENGLISH)
        tracker.onKeyDown(
            HardwareKeyDownInput(deviceId = 7, keyCode = 59, downTimeMs = 100L, eventTimeMs = 100L),
            staleEnglish
        )
        assertEquals(
            HardwareKeyUpDecision(consumed = false, toggleLanguage = true),
            tracker.onKeyUp(
                deviceId = 7,
                keyCode = 59,
                eventTimeMs = 180L,
                canToggleLanguage = true,
                currentLanguage = Language.ENGLISH
            )
        )
        assertEquals(
            HardwareKeyDownDecision.DispatchAction(KeyAction.Engine(KeyCodes.keysymForChar('n'))),
            tracker.onKeyDown(
                HardwareKeyDownInput(deviceId = 7, keyCode = KeyCodes.KEYCODE_N, unicodeChar = 'n'.code),
                staleEnglish
            )
        )
    }
}
