// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.dualscreen

import dev.duoime.app.settings.SystemPinCardState
import dev.duoime.app.settings.resolveSystemPinCardState
import dev.duoime.core.policy.DisplayCandidate
import dev.duoime.core.policy.DisplayKind
import dev.duoime.core.policy.DisplayPlacementInput
import dev.duoime.core.policy.DisplayPlacementPolicy
import dev.duoime.core.policy.PlacementDecision
import dev.duoime.core.policy.PlacementReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemImePinDetectorTest {

    @Test
    fun parsesPinValuesAndAppliesManualOverrideCleanly() {
        assertEquals(true, SystemImePinDetector.parsePinValue(1))
        assertEquals(false, SystemImePinDetector.parsePinValue(0))
        assertNull(SystemImePinDetector.parsePinValue(null))
        assertNull(SystemImePinDetector.parsePinValue(2))

        // Authoritative OS detection always overrides manual fallback
        assertEquals(false, SystemImePinDetector.resolveEffectivePin(detectedPin = false, manualOverride = true))
        assertEquals(true, SystemImePinDetector.resolveEffectivePin(detectedPin = true, manualOverride = false))
        assertEquals(true, SystemImePinDetector.resolveEffectivePin(detectedPin = null, manualOverride = true))
        assertNull(SystemImePinDetector.resolveEffectivePin(detectedPin = null, manualOverride = false))
        assertEquals(false, SystemImePinDetector.resolveEffectivePin(detectedPin = false, manualOverride = false))
    }

    @Test
    fun normalAndUnknownStatesDoNotReportPinOrResidualHazard() {
        val cleanOff = SystemImePinDetector.parseStatus(imeFixedRaw = 0, imeShowOnSecondRaw = 0)
        assertEquals(false, cleanOff.imeFixed)
        assertEquals(false, cleanOff.imeShowOnSecond)
        assertEquals(false, cleanOff.systemImePin)
        assertFalse(cleanOff.hasResidualShowOnSecondHazard)
        assertEquals(SystemPinCardState.OFF, resolveSystemPinCardState(cleanOff))

        val primaryOffOnly = SystemImePinDetector.parseStatus(imeFixedRaw = 0, imeShowOnSecondRaw = null)
        assertEquals(false, primaryOffOnly.systemImePin)
        assertFalse(primaryOffOnly.hasResidualShowOnSecondHazard)
        assertEquals(SystemPinCardState.OFF, resolveSystemPinCardState(primaryOffOnly))

        val secondaryOffFallback = SystemImePinDetector.parseStatus(imeFixedRaw = null, imeShowOnSecondRaw = 0)
        assertEquals(false, secondaryOffFallback.systemImePin)
        assertFalse(secondaryOffFallback.hasResidualShowOnSecondHazard)
        assertEquals(SystemPinCardState.OFF, resolveSystemPinCardState(secondaryOffFallback))

        val invalidSecondary = SystemImePinDetector.parseStatus(imeFixedRaw = 0, imeShowOnSecondRaw = 2)
        assertEquals(false, invalidSecondary.systemImePin)
        assertNull(invalidSecondary.imeShowOnSecond)
        assertFalse(invalidSecondary.hasResidualShowOnSecondHazard)
        assertEquals(SystemPinCardState.OFF, resolveSystemPinCardState(invalidSecondary))

        val unknown = SystemImePinDetector.parseStatus(imeFixedRaw = null, imeShowOnSecondRaw = null)
        assertNull(unknown.imeFixed)
        assertNull(unknown.imeShowOnSecond)
        assertNull(unknown.systemImePin)
        assertFalse(unknown.hasResidualShowOnSecondHazard)
        assertEquals(SystemPinCardState.UNKNOWN, resolveSystemPinCardState(unknown))
    }

    @Test
    fun pinnedStatesSetSystemImePinWithoutResidualHazard() {
        val pinnedPrimaryTarget = SystemImePinDetector.parseStatus(imeFixedRaw = 1, imeShowOnSecondRaw = 0)
        assertEquals(true, pinnedPrimaryTarget.imeFixed)
        assertEquals(false, pinnedPrimaryTarget.imeShowOnSecond)
        assertEquals(true, pinnedPrimaryTarget.systemImePin)
        assertFalse(pinnedPrimaryTarget.hasResidualShowOnSecondHazard)
        assertEquals(SystemPinCardState.ACTIVE, resolveSystemPinCardState(pinnedPrimaryTarget))

        val pinnedSecondTarget = SystemImePinDetector.parseStatus(imeFixedRaw = 1, imeShowOnSecondRaw = 1)
        assertEquals(true, pinnedSecondTarget.imeFixed)
        assertEquals(true, pinnedSecondTarget.imeShowOnSecond)
        assertEquals(true, pinnedSecondTarget.systemImePin)
        assertFalse(pinnedSecondTarget.hasResidualShowOnSecondHazard)
        assertEquals(SystemPinCardState.ACTIVE, resolveSystemPinCardState(pinnedSecondTarget))

        val pinnedPrimaryOnly = SystemImePinDetector.parseStatus(imeFixedRaw = 1, imeShowOnSecondRaw = null)
        assertEquals(true, pinnedPrimaryOnly.systemImePin)
        assertFalse(pinnedPrimaryOnly.hasResidualShowOnSecondHazard)
        assertEquals(SystemPinCardState.ACTIVE, resolveSystemPinCardState(pinnedPrimaryOnly))

        val fallbackSecondaryPin = SystemImePinDetector.parseStatus(imeFixedRaw = null, imeShowOnSecondRaw = 1)
        assertNull(fallbackSecondaryPin.imeFixed)
        assertEquals(true, fallbackSecondaryPin.imeShowOnSecond)
        assertEquals(true, fallbackSecondaryPin.systemImePin)
        assertFalse(fallbackSecondaryPin.hasResidualShowOnSecondHazard)
        assertEquals(SystemPinCardState.ACTIVE, resolveSystemPinCardState(fallbackSecondaryPin))

        val invalidPrimaryFallsBackToSecondaryPin = SystemImePinDetector.parseStatus(
            imeFixedRaw = -1,
            imeShowOnSecondRaw = 1
        )
        assertNull(invalidPrimaryFallsBackToSecondaryPin.imeFixed)
        assertEquals(true, invalidPrimaryFallsBackToSecondaryPin.systemImePin)
        assertFalse(invalidPrimaryFallsBackToSecondaryPin.hasResidualShowOnSecondHazard)
        assertEquals(SystemPinCardState.ACTIVE, resolveSystemPinCardState(invalidPrimaryFallsBackToSecondaryPin))
    }

    @Test
    fun residualShowOnSecondHazardIsDetectedWithoutSettingSystemImePinTrue() {
        val hazard = SystemImePinDetector.parseStatus(imeFixedRaw = 0, imeShowOnSecondRaw = 1)
        assertEquals(false, hazard.imeFixed)
        assertEquals(true, hazard.imeShowOnSecond)
        assertEquals(false, hazard.systemImePin)
        assertTrue(hazard.hasResidualShowOnSecondHazard)
        assertEquals(SystemPinCardState.RESIDUAL_SHOW_ON_SECOND_HAZARD, resolveSystemPinCardState(hazard))

        val effectiveWithoutManual = SystemImePinDetector.resolveEffectivePin(
            detectedPin = hazard.systemImePin,
            manualOverride = false
        )
        val effectiveWithManual = SystemImePinDetector.resolveEffectivePin(
            detectedPin = hazard.systemImePin,
            manualOverride = true
        )
        assertEquals(false, effectiveWithoutManual)
        assertEquals(false, effectiveWithManual)

        // Opposite-screen overlay must remain enabled for normal apps in the residual hazard state
        val decision = DisplayPlacementPolicy.resolve(
            DisplayPlacementInput(
                displays = listOf(
                    DisplayCandidate(displayId = 0, kind = DisplayKind.BUILT_IN, isOn = true),
                    DisplayCandidate(displayId = 2, kind = DisplayKind.BUILT_IN, isOn = true)
                ),
                sourceDisplayId = 0,
                hasOverlayPermission = true,
                systemImePin = effectiveWithoutManual,
                apiLevel = 35
            )
        )
        assertTrue(decision is PlacementDecision.Overlay)
        assertEquals(PlacementReason.OPPOSITE_DISPLAY, decision.reason)
        assertFalse(decision.warnSystemImePin)
    }

    @Test
    fun readerReadsExpectedKeysSafelyAndExposesExactAdbResetCommand() {
        val queriedKeys = mutableListOf<String>()
        val status = SystemImePinDetector.readSystemImePinStatus { key ->
            queriedKeys += key
            when (key) {
                SystemImePinDetector.KEY_IME_FIXED -> 0
                SystemImePinDetector.KEY_IME_SHOW_ON_SECOND -> 1
                else -> null
            }
        }
        assertEquals(
            listOf(SystemImePinDetector.KEY_IME_FIXED, SystemImePinDetector.KEY_IME_SHOW_ON_SECOND),
            queriedKeys
        )
        assertEquals(false, status.systemImePin)
        assertTrue(status.hasResidualShowOnSecondHazard)

        val partialFailure = SystemImePinDetector.readSystemImePinStatus { key ->
            if (key == SystemImePinDetector.KEY_IME_FIXED) {
                throw SecurityException("restricted")
            }
            1
        }
        assertNull(partialFailure.imeFixed)
        assertEquals(true, partialFailure.imeShowOnSecond)
        assertEquals(true, partialFailure.systemImePin)
        assertFalse(partialFailure.hasResidualShowOnSecondHazard)

        assertEquals(
            "adb shell settings put system ime_show_on_second 0",
            SystemImePinDetector.ADB_CLEAR_SHOW_ON_SECOND_COMMAND
        )
    }
}
