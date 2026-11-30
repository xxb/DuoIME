// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.voice

import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.EnterBehavior
import dev.duoime.core.voice.VoiceLanguageHint
import dev.duoime.core.voice.VoiceLockoutReason
import dev.duoime.core.voice.VoicePanelState
import dev.duoime.core.voice.VoicePhase
import dev.duoime.core.voice.VoicePolishPreset
import dev.duoime.core.voice.VoiceUiAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DuoVoicePanelLogicTest {

    @Test
    fun adaptiveMetricsPreservePositiveCenterHeightAcrossCompactInlineAndDualScreenSizes() {
        val standard = resolveVoicePanelLayoutMetrics(availableHeightDp = 320f)
        assertEquals(34f, standard.topStripHeightDp, 0.01f)
        assertEquals(48f, standard.bottomBarHeightDp, 0.01f)

        val compact = resolveVoicePanelLayoutMetrics(availableHeightDp = 170f)
        assertEquals(26f, compact.topStripHeightDp, 0.01f)
        assertEquals(34f, compact.bottomBarHeightDp, 0.01f)
        assertTrue(compact.totalChromeHeightDp() < 170f * 0.65f)

        // Extremely tight inline surface scales chrome smoothly so center card still gets >= 38%
        val tight = resolveVoicePanelLayoutMetrics(availableHeightDp = 95f)
        assertTrue(tight.totalChromeHeightDp() <= 95f * 0.63f)
        assertTrue(tight.topStripHeightDp > 0f)
        assertTrue(tight.bottomBarHeightDp > 0f)
    }

    @Test
    fun einkWaveformQuantizationAnd200msThrottleAreDeterministic() {
        assertEquals(0.18f, quantizeEinkBarLevel(-0.5f), 0.001f)
        assertEquals(0.18f, quantizeEinkBarLevel(Float.NaN), 0.001f)
        assertEquals(0.18f, quantizeEinkBarLevel(0.15f), 0.001f)
        assertEquals(0.45f, quantizeEinkBarLevel(0.35f), 0.001f)
        assertEquals(0.72f, quantizeEinkBarLevel(0.60f), 0.001f)
        assertEquals(1.0f, quantizeEinkBarLevel(0.95f), 0.001f)

        assertTrue(shouldEmitEinkWaveformFrame(lastRenderMs = -1L, nowMs = 100L))
        assertFalse(shouldEmitEinkWaveformFrame(lastRenderMs = 100L, nowMs = 250L))
        assertTrue(shouldEmitEinkWaveformFrame(lastRenderMs = 100L, nowMs = 300L))
    }

    @Test
    fun micGestureMachineSupportsBothTapToToggleAndPressAndHoldPushToTalk() {
        val machine = VoiceMicGestureMachine(holdThresholdMs = 300L)

        // Case 1: Short tap from IDLE starts recording and keeps recording on release (< 300ms)
        assertEquals(VoiceUiAction.StartRecording, machine.onPressDown(VoicePhase.IDLE, nowMs = 1_000L))
        assertNull(machine.onHoldThresholdElapsed(VoicePhase.RECORDING, nowMs = 1_200L))
        assertNull(machine.onRelease(VoicePhase.RECORDING, nowMs = 1_150L))

        // Case 2: Second tap while RECORDING stops recording on release
        assertNull(machine.onPressDown(VoicePhase.RECORDING, nowMs = 2_000L))
        assertEquals(VoiceUiAction.StopRecording, machine.onRelease(VoicePhase.RECORDING, nowMs = 2_120L))

        // Case 3: Press-and-hold >= 300ms promotes to push-to-talk and stops on release
        assertEquals(VoiceUiAction.StartRecording, machine.onPressDown(VoicePhase.IDLE, nowMs = 3_000L))
        assertEquals(
            VoiceUiAction.PromoteToPushToTalk,
            machine.onHoldThresholdElapsed(VoicePhase.RECORDING, nowMs = 3_300L)
        )
        // Duplicate hold check is idempotent
        assertNull(machine.onHoldThresholdElapsed(VoicePhase.RECORDING, nowMs = 3_500L))
        assertEquals(VoiceUiAction.StopRecording, machine.onRelease(VoicePhase.RECORDING, nowMs = 4_200L))

        // Case 4: Press ignored during TRANSCRIBING / POLISHING / PREVIEW
        assertNull(machine.onPressDown(VoicePhase.TRANSCRIBING, nowMs = 5_000L))
        assertNull(machine.onPressDown(VoicePhase.POLISHING, nowMs = 5_100L))
        assertNull(machine.onPressDown(VoicePhase.PREVIEW, nowMs = 5_200L))

        // Case 5: Cancel during held PTT (e.g. display swap / dispose) stops recording once and is idempotent
        assertEquals(VoiceUiAction.StartRecording, machine.onPressDown(VoicePhase.IDLE, nowMs = 6_000L))
        assertEquals(
            VoiceUiAction.PromoteToPushToTalk,
            machine.onHoldThresholdElapsed(VoicePhase.RECORDING, nowMs = 6_350L)
        )
        assertEquals(
            VoiceUiAction.StopRecording,
            machine.onRelease(VoicePhase.RECORDING, nowMs = 6_500L, cancelled = true)
        )
        assertNull(machine.onRelease(VoicePhase.RECORDING, nowMs = 6_501L, cancelled = true))

        // Case 6: Cancel during short tap (< 300ms) does NOT spuriously stop tap-to-toggle recording
        assertEquals(VoiceUiAction.StartRecording, machine.onPressDown(VoicePhase.IDLE, nowMs = 7_000L))
        assertNull(machine.onRelease(VoicePhase.RECORDING, nowMs = 7_100L, cancelled = true))
    }

    @Test
    fun durationFormattingAndOptionCyclingAreAccurate() {
        assertEquals("00:00 / 01:00", formatVoiceDuration(0L, 60_000L))
        assertEquals("00:08 / 01:00", formatVoiceDuration(8_400L, 60_000L))
        assertEquals("00:59 / 01:00", formatVoiceDuration(59_999L, 60_000L))
        assertEquals("01:00 / 01:00", formatVoiceDuration(60_000L, 60_000L))

        assertEquals(VoiceLanguageHint.CHINESE, nextVoiceLanguageHint(VoiceLanguageHint.AUTO))
        assertEquals(VoiceLanguageHint.ENGLISH, nextVoiceLanguageHint(VoiceLanguageHint.CHINESE))
        assertEquals(VoiceLanguageHint.AUTO, nextVoiceLanguageHint(VoiceLanguageHint.ENGLISH))

        assertEquals(VoicePolishPreset.CLEAN, nextVoicePolishPreset(VoicePolishPreset.OFF))
        assertEquals(VoicePolishPreset.CONCISE, nextVoicePolishPreset(VoicePolishPreset.CLEAN))
        assertEquals(VoicePolishPreset.TRANSLATE_EN_ZH, nextVoicePolishPreset(VoicePolishPreset.CONCISE))
        assertEquals(VoicePolishPreset.CUSTOM, nextVoicePolishPreset(VoicePolishPreset.TRANSLATE_EN_ZH))
        assertEquals(VoicePolishPreset.OFF, nextVoicePolishPreset(VoicePolishPreset.CUSTOM))

        assertEquals("0ms", formatVoiceLatency(-10L))
        assertEquals("0ms", formatVoiceLatency(0L))
        assertEquals("385ms", formatVoiceLatency(385L))
        assertEquals("999ms", formatVoiceLatency(999L))
        assertEquals("1.00s", formatVoiceLatency(1_000L))
        assertEquals("1.23s", formatVoiceLatency(1_234L))
        assertEquals("1.24s", formatVoiceLatency(1_236L))
    }

    @Test
    fun micAccessibilityClickActionMapsEnabledPhasesCleanly() {
        assertEquals(VoiceUiAction.StartRecording, resolveVoiceMicAccessibilityAction(VoicePhase.IDLE, enabled = true))
        assertEquals(VoiceUiAction.StartRecording, resolveVoiceMicAccessibilityAction(VoicePhase.ERROR, enabled = true))
        assertEquals(
            VoiceUiAction.StopRecording,
            resolveVoiceMicAccessibilityAction(VoicePhase.RECORDING, enabled = true)
        )
        assertNull(resolveVoiceMicAccessibilityAction(VoicePhase.TRANSCRIBING, enabled = true))
        assertNull(resolveVoiceMicAccessibilityAction(VoicePhase.POLISHING, enabled = true))
        assertNull(resolveVoiceMicAccessibilityAction(VoicePhase.PREVIEW, enabled = true))
        assertNull(resolveVoiceMicAccessibilityAction(VoicePhase.IDLE, enabled = false))
        assertNull(resolveVoiceMicAccessibilityAction(VoicePhase.RECORDING, enabled = false))
    }

    @Test
    fun resolveVoiceEnterActionKindCoversAllEditorActionsAndHighlighting() {
        assertEquals(VoiceEnterActionKind.NEWLINE, resolveVoiceEnterActionKind(EnterBehavior.Newline))
        assertFalse(VoiceEnterActionKind.NEWLINE.isHighlightedAction)

        val expected = listOf(
            EditorContext.IME_ACTION_SEND to VoiceEnterActionKind.SEND,
            EditorContext.IME_ACTION_SEARCH to VoiceEnterActionKind.SEARCH,
            EditorContext.IME_ACTION_GO to VoiceEnterActionKind.GO,
            EditorContext.IME_ACTION_DONE to VoiceEnterActionKind.DONE,
            EditorContext.IME_ACTION_NEXT to VoiceEnterActionKind.NEXT,
            EditorContext.IME_ACTION_PREVIOUS to VoiceEnterActionKind.PREVIOUS
        )
        for ((actionId, kind) in expected) {
            assertEquals(kind, resolveVoiceEnterActionKind(EnterBehavior.EditorAction(actionId)))
            assertTrue(kind.isHighlightedAction)
        }

        // Unknown / custom action IDs map to highlighted CUSTOM_ACTION matching dispatchEnter's performEditorAction
        assertEquals(
            VoiceEnterActionKind.CUSTOM_ACTION,
            resolveVoiceEnterActionKind(EnterBehavior.EditorAction(0x7f))
        )
        assertTrue(VoiceEnterActionKind.CUSTOM_ACTION.isHighlightedAction)
    }

    @Test
    fun submitAndNewlineButtonsAreEnabledAcrossUnlockedPhasesAndDisabledWhenLockedOut() {
        for (phase in VoicePhase.entries) {
            val unlocked = VoicePanelState(phase = phase, lockoutReason = VoiceLockoutReason.NONE)
            assertTrue("Send/Enter should stay enabled in $phase", isVoiceSubmitActionEnabled(unlocked))
            assertTrue("Newline should stay enabled in $phase", isVoiceNewlineActionEnabled(unlocked, true))
            assertFalse("Newline must respect field support in $phase", isVoiceNewlineActionEnabled(unlocked, false))
        }

        val lockedReasons = listOf(
            VoiceLockoutReason.PASSWORD_FIELD,
            VoiceLockoutReason.INCOGNITO,
            VoiceLockoutReason.HOST_DISABLED
        )
        for (reason in lockedReasons) {
            for (phase in VoicePhase.entries) {
                val locked = VoicePanelState(phase = phase, lockoutReason = reason)
                assertFalse("Send/Enter must be disabled for $reason in $phase", isVoiceSubmitActionEnabled(locked))
                assertFalse("Newline must be disabled for $reason in $phase", isVoiceNewlineActionEnabled(locked, true))
            }
        }
    }
}
