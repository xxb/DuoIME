// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.voice

import dev.duoime.core.layout.BuiltInLayouts
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.ToolbarMode
import dev.duoime.core.voice.VoiceLockoutReason
import dev.duoime.core.voice.VoicePanelState
import dev.duoime.core.voice.VoicePhase
import dev.duoime.ui.DuoKeyboardSurfaceState
import dev.duoime.ui.HeaderSlotMode
import dev.duoime.ui.isSpacebarVoiceEligible
import dev.duoime.ui.resolveHeaderSlotMode
import dev.duoime.ui.showsFloatingVoiceOverlay
import dev.duoime.ui.showsSpacebarVoiceHint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DuoVoicePanelLogicTest {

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
    fun clockDurationFormattingHandlesBoundsCleanly() {
        assertEquals("00:00", formatClockMmSs(-500L))
        assertEquals("00:00", formatClockMmSs(0L))
        assertEquals("00:08", formatClockMmSs(8_400L))
        assertEquals("00:59", formatClockMmSs(59_999L))
        assertEquals("01:00", formatClockMmSs(60_000L))
    }

    @Test
    fun inlineVoiceStripPlacementPreservesZeroGeometryShiftAcrossToolbarModes() {
        val base = DuoKeyboardSurfaceState(
            snapshot = EngineSnapshot(),
            layout = BuiltInLayouts.qwerty(),
            isReady = true,
            heightFraction = 0.75f,
            isOverlayMode = false,
            canUseVoice = true,
            voiceState = VoicePanelState(phase = VoicePhase.RECORDING, isPushToTalkActive = true)
        )

        // FULL mode swaps into the existing header slot in-place (zero height shift, no floating overlay)
        assertEquals(HeaderSlotMode.VOICE, base.copy(toolbarMode = ToolbarMode.FULL).resolveHeaderSlotMode())
        assertFalse(base.copy(toolbarMode = ToolbarMode.FULL).showsFloatingVoiceOverlay())

        // CANDIDATE_ONLY and NONE keep header slot unchanged (NONE) and float the voice overlay so KeyGrid never resizes mid-PTT
        val candOnly = base.copy(toolbarMode = ToolbarMode.CANDIDATE_ONLY)
        assertEquals(HeaderSlotMode.NONE, candOnly.resolveHeaderSlotMode())
        assertTrue(candOnly.showsFloatingVoiceOverlay())

        val noToolbar = base.copy(toolbarMode = ToolbarMode.NONE)
        assertEquals(HeaderSlotMode.NONE, noToolbar.resolveHeaderSlotMode())
        assertTrue(noToolbar.showsFloatingVoiceOverlay())

        // Voice priority beats CANDIDATES in FULL mode while active
        val composingFull = base.copy(
            toolbarMode = ToolbarMode.FULL,
            snapshot = EngineSnapshot(isComposing = true, preedit = "ni")
        )
        assertEquals(HeaderSlotMode.VOICE, composingFull.resolveHeaderSlotMode())

        // Spacebar voice eligibility enforces all 6 guards
        val idle = base.copy(voiceState = VoicePanelState(phase = VoicePhase.IDLE))
        assertTrue(idle.isSpacebarVoiceEligible())
        assertTrue(idle.showsSpacebarVoiceHint())
        assertFalse(idle.copy(canUseVoice = false).isSpacebarVoiceEligible())
        assertFalse(
            idle.copy(
                voiceState = VoicePanelState(lockoutReason = VoiceLockoutReason.INCOGNITO)
            ).isSpacebarVoiceEligible()
        )
        assertFalse(idle.copy(snapshot = EngineSnapshot(isComposing = true, preedit = "ni")).isSpacebarVoiceEligible())
        assertFalse(idle.copy(chordModifierActive = true).isSpacebarVoiceEligible())
        assertFalse(idle.copy(activePanel = KeyboardPanel.SYMBOL).isSpacebarVoiceEligible())
        assertFalse(idle.copy(drawerOpen = true).isSpacebarVoiceEligible())
        assertFalse(idle.copy(voiceState = VoicePanelState(phase = VoicePhase.RECORDING)).isSpacebarVoiceEligible())
        assertFalse(idle.copy(voiceState = VoicePanelState(phase = VoicePhase.TRANSCRIBING)).isSpacebarVoiceEligible())
        assertFalse(idle.copy(voiceState = VoicePanelState(phase = VoicePhase.POLISHING)).isSpacebarVoiceEligible())
    }
}
