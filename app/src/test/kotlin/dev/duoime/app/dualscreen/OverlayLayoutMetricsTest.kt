// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.dualscreen

import dev.duoime.core.policy.DisplayCandidate
import dev.duoime.core.policy.DisplayKind
import dev.duoime.core.policy.DisplayPlacementInput
import dev.duoime.core.policy.DisplayPlacementPolicy
import dev.duoime.core.policy.PlacementDecision
import dev.duoime.core.policy.PlacementReason
import dev.duoime.ui.theme.DuoThemePreset
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OverlayLayoutMetricsTest {

    @Test
    fun overlayLayoutMetricsFollowFormulaAndNeverIntrudeIntoTopInset() {
        // 1280x960 secondary display (gesture bar bottom=48, top=0) at 60%, 75%, 90%
        val m60 = OverlayLayoutCalculator.computeOverlayLayoutMetrics(
            displayHeightPx = 960,
            topInsetPx = 0,
            bottomInsetPx = 48,
            heightFraction = 0.60f
        )
        assertEquals(624, m60.windowHeightPx) // 0.60 * 960 + 48
        assertEquals(576, m60.contentHeightPx)
        assertEquals(48, m60.bottomInsetPx)

        val m75 = OverlayLayoutCalculator.computeOverlayLayoutMetrics(
            displayHeightPx = 960,
            topInsetPx = 48,
            bottomInsetPx = 96,
            heightFraction = 0.75f
        )
        assertEquals(780, m75.windowHeightPx) // 0.75 * (960 - 48) + 96 = 684 + 96
        assertEquals(684, m75.contentHeightPx)
        assertTrue(m75.windowHeightPx <= 960 - 48)

        // 100% with tall 3-button nav + cutout MUST cap at (displayHeight - topInset) so status bar is untouched
        val m100TallNav = OverlayLayoutCalculator.computeOverlayLayoutMetrics(
            displayHeightPx = 960,
            topInsetPx = 64,
            bottomInsetPx = 128,
            heightFraction = 1.00f
        )
        assertEquals(960 - 64, m100TallNav.windowHeightPx)
        assertEquals(960 - 64 - 128, m100TallNav.contentHeightPx)

        // 100% on an immersive full-screen opposite display (topInset=0, bottomInset=0) fills 100% edge-to-edge
        val m100Fullscreen = OverlayLayoutCalculator.computeOverlayLayoutMetrics(
            displayHeightPx = 960,
            topInsetPx = 0,
            bottomInsetPx = 0,
            heightFraction = 1.00f
        )
        assertEquals(960, m100Fullscreen.windowHeightPx)
        assertEquals(960, m100Fullscreen.contentHeightPx)
        assertEquals(0, m100Fullscreen.bottomInsetPx)

        // 40% compact floor produces readable non-zero content above bottom inset
        val m40 = OverlayLayoutCalculator.computeOverlayLayoutMetrics(
            displayHeightPx = 960,
            topInsetPx = 0,
            bottomInsetPx = 48,
            heightFraction = 0.40f
        )
        assertEquals(432, m40.windowHeightPx) // 0.40 * 960 + 48
        assertEquals(384, m40.contentHeightPx)
        assertTrue(m40.windowHeightPx < m60.windowHeightPx)
    }

    @Test
    fun effectiveVerticalInsetsIgnoreHiddenNavBarsWhileHonoringVisibleBarsAndCutouts() {
        // Hidden nav bar -> 0 bottom inset
        assertEquals(
            0 to 0,
            OverlayLayoutCalculator.resolveEffectiveVerticalInsets(
                visibleSystemBarTopPx = 0,
                visibleSystemBarBottomPx = 0,
                cutoutTopPx = 0,
                cutoutBottomPx = 0
            )
        )
        // Visible 3-button / gesture nav bar -> reserves exact bottom padding
        assertEquals(
            0 to 128,
            OverlayLayoutCalculator.resolveEffectiveVerticalInsets(
                visibleSystemBarTopPx = 0,
                visibleSystemBarBottomPx = 128,
                cutoutTopPx = 0,
                cutoutBottomPx = 0
            )
        )
        // Physical display cutout always reserves cutout height even when status bar is hidden
        assertEquals(
            44 to 0,
            OverlayLayoutCalculator.resolveEffectiveVerticalInsets(
                visibleSystemBarTopPx = 0,
                visibleSystemBarBottomPx = 0,
                cutoutTopPx = 44,
                cutoutBottomPx = 0
            )
        )
    }

    @Test
    fun displayFrameTopInsetsConvergeWithoutOscillationOnStatusBarDisplay() {
        val landscapeHeight = 1080
        val portraitHeight = 1920
        val statusBarPx = 42
        val navBarPx = 56

        // Display-frame insets converge identically across repeated sync passes in landscape
        val landscapeExpected = listOf(
            0.80f to 886,
            0.92f to 1011,
            0.95f to 1038,
            1.00f to 1038
        )
        landscapeExpected.forEach { (fraction, expectedHeight) ->
            repeat(5) {
                val (top, bottom) = OverlayLayoutCalculator.resolveEffectiveVerticalInsets(
                    visibleSystemBarTopPx = statusBarPx,
                    visibleSystemBarBottomPx = navBarPx,
                    cutoutTopPx = 0,
                    cutoutBottomPx = 0
                )
                val metrics = OverlayLayoutCalculator.computeOverlayLayoutMetrics(
                    displayHeightPx = landscapeHeight,
                    topInsetPx = top,
                    bottomInsetPx = bottom,
                    heightFraction = fraction
                )
                assertEquals("fraction=$fraction height must stay fixed", expectedHeight, metrics.windowHeightPx)
                assertTrue(
                    "fraction=$fraction must never intrude into top status bar",
                    landscapeHeight - metrics.windowHeightPx >= statusBarPx
                )
            }
        }

        // Portrait orientation converges identically across repeated sync passes
        listOf(0.80f to 1558, 1.00f to 1878).forEach { (fraction, expectedHeight) ->
            repeat(5) {
                val (top, bottom) = OverlayLayoutCalculator.resolveEffectiveVerticalInsets(
                    visibleSystemBarTopPx = statusBarPx,
                    visibleSystemBarBottomPx = navBarPx,
                    cutoutTopPx = 0,
                    cutoutBottomPx = 0
                )
                val metrics = OverlayLayoutCalculator.computeOverlayLayoutMetrics(
                    displayHeightPx = portraitHeight,
                    topInsetPx = top,
                    bottomInsetPx = bottom,
                    heightFraction = fraction
                )
                assertEquals(
                    "portrait fraction=$fraction height must stay fixed",
                    expectedHeight,
                    metrics.windowHeightPx
                )
                assertTrue(
                    "portrait fraction=$fraction must never intrude into top status bar",
                    portraitHeight - metrics.windowHeightPx >= statusBarPx
                )
            }
        }

        // Transitioning to immersive mode expands cleanly to 100% and restores in a single pass
        val immersive = OverlayLayoutCalculator.computeOverlayLayoutMetrics(
            displayHeightPx = landscapeHeight,
            topInsetPx = 0,
            bottomInsetPx = 0,
            heightFraction = 1.00f
        )
        assertEquals(landscapeHeight, immersive.windowHeightPx)
        assertEquals(0, immersive.bottomInsetPx)

        val restored = OverlayLayoutCalculator.computeOverlayLayoutMetrics(
            displayHeightPx = landscapeHeight,
            topInsetPx = statusBarPx,
            bottomInsetPx = navBarPx,
            heightFraction = 1.00f
        )
        assertEquals(1038, restored.windowHeightPx)
        assertEquals(navBarPx, restored.bottomInsetPx)

        // Regression guard: frame-relative top insets oscillate without converging at 1.00f
        var frameRelativeHeight = 1038
        val observedHeights = mutableListOf<Int>()
        repeat(6) {
            val frameTop = landscapeHeight - frameRelativeHeight
            val viewRelativeTop = (statusBarPx - frameTop).coerceAtLeast(0)
            frameRelativeHeight = OverlayLayoutCalculator.computeOverlayLayoutMetrics(
                displayHeightPx = landscapeHeight,
                topInsetPx = viewRelativeTop,
                bottomInsetPx = navBarPx,
                heightFraction = 1.00f
            ).windowHeightPx
            observedHeights += frameRelativeHeight
        }
        assertEquals(listOf(1080, 1038, 1080, 1038, 1080, 1038), observedHeights)

        // And starting from a mid-overlap height (1051, frameTop = 29, overlap = 13) reproduces 1051 <-> 1067
        var overlapHeight = 1051
        val overlapObserved = mutableListOf<Int>()
        repeat(4) {
            val frameTop = landscapeHeight - overlapHeight
            val viewRelativeTop = (statusBarPx - frameTop).coerceAtLeast(0)
            overlapHeight = OverlayLayoutCalculator.computeOverlayLayoutMetrics(
                displayHeightPx = landscapeHeight,
                topInsetPx = viewRelativeTop,
                bottomInsetPx = navBarPx,
                heightFraction = 1.00f
            ).windowHeightPx
            overlapObserved += overlapHeight
        }
        assertEquals(listOf(1067, 1051, 1067, 1051), overlapObserved)
    }

    @Test
    fun visibilityDebouncerIgnoresTransientFlapsAndInactiveSessionsButCatchesSustainedHostHide() = runTest {
        var hiddenCallbacks = 0
        val debouncer = OverlayVisibilityDebouncer(
            scope = this,
            debounceMs = 150L,
            onHiddenConfirmed = { hiddenCallbacks++ }
        )

        // Inactive session (!VISIBLE during normal hide) -> never triggers fallback
        debouncer.onVisibilityChanged(isVisible = false, isSessionActive = false)
        advanceTimeBy(300L)
        runCurrent()
        assertEquals(0, hiddenCallbacks)

        // Transient !VISIBLE -> VISIBLE within < 150ms -> cancelled cleanly (no flap)
        debouncer.onVisibilityChanged(isVisible = false, isSessionActive = true)
        advanceTimeBy(100L)
        debouncer.onVisibilityChanged(isVisible = true, isSessionActive = true)
        advanceTimeBy(200L)
        runCurrent()
        assertEquals(0, hiddenCallbacks)

        // Sustained !VISIBLE while active (>= 150ms, e.g. setHideOverlayWindows) -> triggers once
        debouncer.onVisibilityChanged(isVisible = false, isSessionActive = true)
        advanceTimeBy(160L)
        runCurrent()
        assertEquals(1, hiddenCallbacks)

        // Duplicate !VISIBLE does not fire again until reset()
        debouncer.onVisibilityChanged(isVisible = false, isSessionActive = true)
        advanceTimeBy(300L)
        runCurrent()
        assertEquals(1, hiddenCallbacks)

        // After reset() for a new input-view session, requires a fresh full 150 ms !VISIBLE window
        debouncer.reset()
        debouncer.onVisibilityChanged(isVisible = false, isSessionActive = true)
        advanceTimeBy(100L)
        runCurrent()
        assertEquals("Session 2 must not confirm before full 150ms debounce", 1, hiddenCallbacks)
        advanceTimeBy(60L)
        runCurrent()
        assertEquals(2, hiddenCallbacks)
    }

    @Test
    fun showTrackerAndSuppressionReprobeHostHiddenOverlayAcrossSessionBoundaryAndRecover() =
        runTest(StandardTestDispatcher()) {
            val displays = listOf(
                DisplayCandidate(displayId = 0, kind = DisplayKind.BUILT_IN, isOn = true),
                DisplayCandidate(displayId = 2, kind = DisplayKind.BUILT_IN, isOn = true)
            )
            var fallbackCalls = 0
            lateinit var tracker: OverlayShowTracker
            val suppression = OverlaySessionSuppression(
                onResetHostTracking = { tracker.resetVisibilityTracking() },
                onFallback = { fallbackCalls++ }
            )
            tracker = OverlayShowTracker(
                scope = this,
                debounceMs = OverlayVisibilityDebouncer.DEFAULT_DEBOUNCE_MS,
                onHiddenConfirmed = { suppression.onOverlayHiddenConfirmed() }
            )

            // (a) Active overlay -> !VISIBLE for 80 ms -> session boundary reset forces re-show + fresh 150 ms probe
            tracker.beginShow(displayId = 2, heightFraction = 0.75f, themePreset = DuoThemePreset.DARK)
            tracker.onWindowVisibilityChanged(isVisible = false)
            advanceTimeBy(80L)
            runCurrent()
            assertFalse(suppression.overlayHiddenByHost)

            suppression.resetForSessionBoundary()
            assertTrue(tracker.forceReshow)
            assertFalse(tracker.shouldSkipShow(2, 0.75f, themePreset = DuoThemePreset.DARK, isWindowVisible = false))
            assertFalse(tracker.shouldSkipShow(2, 0.75f, themePreset = DuoThemePreset.DARK, isWindowVisible = true))

            // Re-show runs because shouldSkipShow returned false; probing already-hidden window arms fresh 150 ms timer
            tracker.beginShow(displayId = 2, heightFraction = 0.75f, themePreset = DuoThemePreset.DARK)
            tracker.probeWindowVisibility(isWindowVisible = false)
            advanceTimeBy(149L)
            runCurrent()
            assertFalse("Must not confirm before full 150 ms probe window", suppression.overlayHiddenByHost)
            assertEquals(0, fallbackCalls)

            advanceTimeBy(1L)
            runCurrent()
            assertTrue(suppression.overlayHiddenByHost)
            assertEquals(1, fallbackCalls)

            val hiddenDecision = DisplayPlacementPolicy.resolve(
                DisplayPlacementInput(
                    displays = displays,
                    sourceDisplayId = 0,
                    hasOverlayPermission = true,
                    systemImePin = false,
                    overlayHiddenByHost = suppression.overlayHiddenByHost,
                    apiLevel = 34
                )
            )
            assertEquals(
                PlacementDecision.Inline(reason = PlacementReason.OVERLAY_HIDDEN_BY_HOST),
                hiddenDecision
            )

            // (c) Post-confirmation reset clears suppression so policy resolves Overlay again
            suppression.resetForSessionBoundary()
            assertFalse(suppression.overlayHiddenByHost)
            val restoredDecision = DisplayPlacementPolicy.resolve(
                DisplayPlacementInput(
                    displays = displays,
                    sourceDisplayId = 0,
                    hasOverlayPermission = true,
                    systemImePin = false,
                    overlayHiddenByHost = suppression.overlayHiddenByHost,
                    apiLevel = 34
                )
            )
            assertTrue(restoredDecision is PlacementDecision.Overlay)
            assertEquals(2, (restoredDecision as PlacementDecision.Overlay).targetDisplayId)

            // (b) Recovery when VISIBLE arrives within 150 ms cancels probe and re-enables shouldSkipShow
            tracker.beginShow(displayId = 2, heightFraction = 0.75f, themePreset = DuoThemePreset.DARK)
            tracker.probeWindowVisibility(isWindowVisible = false)
            advanceTimeBy(100L)
            runCurrent()
            tracker.onWindowVisibilityChanged(isVisible = true)
            advanceTimeBy(200L)
            runCurrent()
            assertFalse(suppression.overlayHiddenByHost)
            assertEquals(1, fallbackCalls)
            assertTrue(tracker.shouldSkipShow(2, 0.75f, themePreset = DuoThemePreset.DARK, isWindowVisible = true))
            assertFalse(tracker.shouldSkipShow(2, 0.75f, themePreset = DuoThemePreset.EINK, isWindowVisible = true))

            // In-place live height drag updates showTracker so subsequent Settings persist echo skips re-show
            tracker.updatePresentation(heightFraction = 0.52f, themePreset = DuoThemePreset.DARK)
            assertTrue(tracker.shouldSkipShow(2, 0.52f, themePreset = DuoThemePreset.DARK, isWindowVisible = true))
        }

    @Test
    fun trustedPresentationProbeCatchesSilentSetHideOverlayWindowsWhenWindowVisibilityStaysVisible() =
        runTest(StandardTestDispatcher()) {
            var hiddenCallbacks = 0
            val tracker = OverlayShowTracker(
                scope = this,
                debounceMs = 150L,
                presentationTimeoutMs = 650L,
                frameCommitGraceMs = 1200L,
                onHiddenConfirmed = { hiddenCallbacks++ }
            )

            // Android 16 setHideOverlayWindows(true): mViewVisibility stays VISIBLE, FrameCommit fires,
            // but TrustedPresentationListener never reports presented=true.
            tracker.beginShow(displayId = 2, heightFraction = 0.75f, themePreset = DuoThemePreset.DARK)
            tracker.probeWindowVisibility(isWindowVisible = true)
            tracker.armPresentationProbe()
            assertTrue(tracker.hasPendingPresentationProbe)
            assertFalse(tracker.isPresentationConfirmed)
            assertTrue(tracker.shouldSkipShow(2, 0.75f, DuoThemePreset.DARK, isWindowVisible = true))

            advanceTimeBy(100L)
            runCurrent()
            tracker.onFirstFrameCommitted()

            // Must not trigger before full 650 ms post-frame-commit confirmation window
            advanceTimeBy(649L)
            runCurrent()
            assertEquals(0, hiddenCallbacks)

            // At 650 ms post-frame-commit: confirms host-hidden once
            advanceTimeBy(1L)
            runCurrent()
            assertEquals(1, hiddenCallbacks)
            assertFalse(tracker.hasPendingPresentationProbe)
            assertFalse(tracker.shouldSkipShow(2, 0.75f, DuoThemePreset.DARK, isWindowVisible = true))

            // Subsequent visibility flap does not double-fire onHiddenConfirmed in the same show cycle
            tracker.onWindowVisibilityChanged(isVisible = false)
            advanceTimeBy(300L)
            runCurrent()
            assertEquals(1, hiddenCallbacks)
        }

    @Test
    fun trustedPresentationProbeHandlesSlowColdComposeInflationAndMidSessionLossCleanly() =
        runTest(StandardTestDispatcher()) {
            var hiddenCallbacks = 0
            val tracker = OverlayShowTracker(
                scope = this,
                debounceMs = 150L,
                presentationTimeoutMs = 650L,
                frameCommitGraceMs = 1200L,
                onHiddenConfirmed = { hiddenCallbacks++ }
            )

            // Slow cold Compose inflation (900 ms before first frame commits) must NOT false-trigger!
            tracker.beginShow(displayId = 2, heightFraction = 0.75f, themePreset = DuoThemePreset.DARK)
            tracker.armPresentationProbe()
            advanceTimeBy(900L)
            runCurrent()
            assertEquals(0, hiddenCallbacks)

            tracker.onFirstFrameCommitted()
            advanceTimeBy(200L)
            runCurrent()
            tracker.onTrustedPresentationChanged(isPresented = true)
            assertTrue(tracker.isPresentationConfirmed)
            assertFalse(tracker.hasPendingPresentationProbe)

            // Remains healthy indefinitely once confirmed
            advanceTimeBy(2000L)
            runCurrent()
            assertEquals(0, hiddenCallbacks)
            assertTrue(tracker.shouldSkipShow(2, 0.75f, DuoThemePreset.DARK, isWindowVisible = true))

            // Transient mid-session false -> true (< 150 ms) recovers cleanly without fallback
            tracker.onTrustedPresentationChanged(isPresented = false)
            assertTrue(tracker.hasPendingPresentationProbe)
            advanceTimeBy(100L)
            runCurrent()
            tracker.onTrustedPresentationChanged(isPresented = true)
            advanceTimeBy(300L)
            runCurrent()
            assertEquals(0, hiddenCallbacks)
            assertTrue(tracker.isPresentationConfirmed)

            // Sustained mid-session false (>= 150 ms) confirms hidden once
            tracker.onTrustedPresentationChanged(isPresented = false)
            advanceTimeBy(149L)
            runCurrent()
            assertEquals(0, hiddenCallbacks)
            advanceTimeBy(1L)
            runCurrent()
            assertEquals(1, hiddenCallbacks)
        }

    @Test
    fun trustedPresentationProbeFallsBackAtFrameCommitGraceCapAndDeduplicatesWithVisibilityHide() =
        runTest(StandardTestDispatcher()) {
            var hiddenCallbacks = 0
            val tracker = OverlayShowTracker(
                scope = this,
                debounceMs = 150L,
                presentationTimeoutMs = 650L,
                frameCommitGraceMs = 1200L,
                onHiddenConfirmed = { hiddenCallbacks++ }
            )

            // Safety net: if FrameCommit never arrives, falls back at frameCommitGraceMs (1200 ms)
            tracker.beginShow(displayId = 2, heightFraction = 0.75f, themePreset = DuoThemePreset.DARK)
            tracker.armPresentationProbe()
            advanceTimeBy(1199L)
            runCurrent()
            assertEquals(0, hiddenCallbacks)
            advanceTimeBy(1L)
            runCurrent()
            assertEquals(1, hiddenCallbacks)

            // Deduplication: if onWindowVisibilityChanged(!VISIBLE) fires at 150 ms before presentation
            // probe expires at 1200 ms, onHiddenConfirmed still fires strictly once
            tracker.beginShow(displayId = 2, heightFraction = 0.75f, themePreset = DuoThemePreset.DARK)
            tracker.armPresentationProbe()
            tracker.onWindowVisibilityChanged(isVisible = false)
            advanceTimeBy(150L)
            runCurrent()
            assertEquals(2, hiddenCallbacks)
            advanceTimeBy(2000L)
            runCurrent()
            assertEquals(2, hiddenCallbacks)

            // Hiding cleanly cancels an armed presentation probe
            tracker.beginShow(displayId = 2, heightFraction = 0.75f, themePreset = DuoThemePreset.DARK)
            tracker.armPresentationProbe()
            advanceTimeBy(400L)
            runCurrent()
            tracker.markHidden()
            advanceTimeBy(2000L)
            runCurrent()
            assertEquals(2, hiddenCallbacks)
        }
}
