// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.dualscreen

import dev.duoime.core.policy.DisplayPlacementPolicy
import dev.duoime.ui.theme.DuoThemePreset
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Edge-to-edge overlay window metrics computed for a target display.
 *
 * - [windowHeightPx] covers the keyboard content plus [bottomInsetPx] so the keyboard background
 *   draws seamlessly under gesture/3-button navigation bars without ever intruding into [topInsetPx].
 * - [contentHeightPx] is the usable keyboard area padded above [bottomInsetPx].
 */
data class OverlayLayoutMetrics(
    val windowHeightPx: Int,
    val contentHeightPx: Int,
    val bottomInsetPx: Int
)

object OverlayLayoutCalculator {
    /**
     * Resolves display-frame `(topInsetPx, bottomInsetPx)` by honoring only *currently visible*
     * system bars (so hidden/immersive navigation bars reserve zero dead padding) alongside
     * physical display cutouts regardless of transient bar visibility.
     *
     * Callers MUST supply display-frame insets (e.g. from `WindowManager.currentWindowMetrics`),
     * never view-frame-relative insets from `View.onApplyWindowInsets` or `View.rootWindowInsets`.
     */
    fun resolveEffectiveVerticalInsets(
        visibleSystemBarTopPx: Int,
        visibleSystemBarBottomPx: Int,
        cutoutTopPx: Int,
        cutoutBottomPx: Int
    ): Pair<Int, Int> {
        val top = maxOf(visibleSystemBarTopPx.coerceAtLeast(0), cutoutTopPx.coerceAtLeast(0))
        val bottom = maxOf(visibleSystemBarBottomPx.coerceAtLeast(0), cutoutBottomPx.coerceAtLeast(0))
        return top to bottom
    }

    /**
     * Computes overlay window height from target display metrics:
     * `windowHeightPx = (clampHeightFraction(heightFraction) * (displayHeightPx - topInsetPx)) + bottomInsetPx`,
     * capped at `displayHeightPx - topInsetPx` so 100% height fills the entire usable opposite
     * screen without colliding with status bars or display cutouts even when a tall 3-button
     * navigation bar is active.
     *
     * Expects display-frame [topInsetPx] and [bottomInsetPx] (invariant to the overlay window's
     * own height) so repeated metric sync passes converge in one step without oscillating.
     */
    fun computeOverlayLayoutMetrics(
        displayHeightPx: Int,
        topInsetPx: Int,
        bottomInsetPx: Int,
        heightFraction: Float
    ): OverlayLayoutMetrics {
        val safeDisplayHeight = displayHeightPx.coerceAtLeast(1)
        val safeTop = topInsetPx.coerceIn(0, (safeDisplayHeight - 1).coerceAtLeast(0))
        val safeBottom = bottomInsetPx.coerceIn(0, (safeDisplayHeight - safeTop - 1).coerceAtLeast(0))
        val maxWindowHeight = (safeDisplayHeight - safeTop).coerceAtLeast(1)
        val clampedFraction = DisplayPlacementPolicy.clampHeightFraction(heightFraction)

        val rawWindowHeight = (clampedFraction * maxWindowHeight).roundToInt() + safeBottom
        val windowHeight = rawWindowHeight.coerceIn(safeBottom + 1, maxWindowHeight)
        val contentHeight = (windowHeight - safeBottom).coerceAtLeast(1)
        return OverlayLayoutMetrics(
            windowHeightPx = windowHeight,
            contentHeightPx = contentHeight,
            bottomInsetPx = safeBottom
        )
    }
}

/**
 * Pure-JVM debouncer for detecting when the system or host app silently hides the overlay window
 * (`setHideOverlayWindows` / `FLAG_SECURE` banking apps) while the IME session is active.
 *
 * Debounces `!VISIBLE` signals by [debounceMs] (~150 ms) so transient show/hide transitions never
 * trigger a false inline fallback.
 */
class OverlayVisibilityDebouncer(
    private val scope: CoroutineScope,
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    private val onHiddenConfirmed: () -> Unit
) {
    private var pendingHideJob: Job? = null
    private var confirmedHidden: Boolean = false

    val hasPendingHide: Boolean
        get() = pendingHideJob?.isActive == true

    fun onVisibilityChanged(isVisible: Boolean, isSessionActive: Boolean) {
        if (!isSessionActive || isVisible) {
            pendingHideJob?.cancel()
            pendingHideJob = null
            return
        }
        if (confirmedHidden || pendingHideJob != null) return
        pendingHideJob = scope.launch {
            delay(debounceMs)
            pendingHideJob = null
            confirmedHidden = true
            onHiddenConfirmed()
        }
    }

    fun reset() {
        pendingHideJob?.cancel()
        pendingHideJob = null
        confirmedHidden = false
    }

    companion object {
        const val DEFAULT_DEBOUNCE_MS: Long = 150L
    }
}

/**
 * Pure-JVM state tracker for opposite-screen overlay presentation, re-show invalidation, and
 * debounced host-hide probing (`setHideOverlayWindows` / `FLAG_SECURE`).
 *
 * Combines two complementary host-hide signals into a single deduplicated [onHiddenConfirmed]
 * callback per show/reset cycle:
 * 1. `View.onWindowVisibilityChanged(!VISIBLE)` debounced by [debounceMs] (~150 ms).
 * 2. On Android 15+ (API 35+), `WindowManager.registerTrustedPresentationListener` confirmation
 *    armed via [armPresentationProbe]: live verification on Android 16 dual-screen hardware
 *    confirmed that `Window.setHideOverlayWindows(true)` hides cross-UID opposite-display overlays
 *    purely via server-side `mForceHideNonSystemOverlayWindow=true` while `mViewVisibility` stays
 *    `VISIBLE`. Waiting for trusted presentation after [onFirstFrameCommitted] catches this gap
 *    deterministically without false-triggering during cold Compose inflation.
 */
class OverlayShowTracker(
    private val scope: CoroutineScope,
    private val debounceMs: Long = OverlayVisibilityDebouncer.DEFAULT_DEBOUNCE_MS,
    private val presentationTimeoutMs: Long = DEFAULT_PRESENTATION_TIMEOUT_MS,
    private val frameCommitGraceMs: Long = DEFAULT_FRAME_COMMIT_GRACE_MS,
    private val onHiddenConfirmed: () -> Unit
) {
    var isShowing: Boolean = false
        private set
    var attachedDisplayId: Int = INVALID_DISPLAY_ID
        private set
    internal var forceReshow: Boolean = false
        private set
    var lastHeightFraction: Float = DEFAULT_HEIGHT_FRACTION
        private set
    var lastThemePreset: DuoThemePreset = DuoThemePreset.DARK
        private set

    private var hiddenNotified: Boolean = false
    private var presentationProbeArmed: Boolean = false
    private var firstFrameCommitted: Boolean = false
    private var presentationConfirmed: Boolean = false
    private var presentationWatchdogJob: Job? = null

    val hasPendingPresentationProbe: Boolean
        get() = presentationWatchdogJob?.isActive == true

    val isPresentationConfirmed: Boolean
        get() = presentationConfirmed

    private val visibilityDebouncer = OverlayVisibilityDebouncer(
        scope = scope,
        debounceMs = debounceMs,
        onHiddenConfirmed = { notifyHiddenConfirmedOnce() }
    )

    fun shouldSkipShow(
        displayId: Int,
        heightFraction: Float,
        themePreset: DuoThemePreset,
        isWindowVisible: Boolean
    ): Boolean = isShowing &&
        !forceReshow &&
        (isWindowVisible || visibilityDebouncer.hasPendingHide) &&
        (!presentationProbeArmed || presentationConfirmed || hasPendingPresentationProbe) &&
        attachedDisplayId == displayId &&
        kotlin.math.abs(lastHeightFraction - heightFraction) < HEIGHT_EPSILON &&
        lastThemePreset == themePreset

    fun resetVisibilityTracking() {
        hiddenNotified = false
        visibilityDebouncer.reset()
        resetPresentationProbe()
        forceReshow = true
    }

    fun beginShow(displayId: Int, heightFraction: Float, themePreset: DuoThemePreset) {
        isShowing = true
        forceReshow = false
        hiddenNotified = false
        attachedDisplayId = displayId
        lastHeightFraction = heightFraction
        lastThemePreset = themePreset
        visibilityDebouncer.reset()
        resetPresentationProbe()
    }

    fun probeWindowVisibility(isWindowVisible: Boolean) {
        visibilityDebouncer.onVisibilityChanged(isVisible = isWindowVisible, isSessionActive = isShowing)
    }

    fun armPresentationProbe() {
        if (!isShowing || hiddenNotified) return
        presentationProbeArmed = true
        firstFrameCommitted = false
        presentationConfirmed = false
        schedulePresentationWatchdog(frameCommitGraceMs)
    }

    fun onFirstFrameCommitted() {
        if (!isShowing || !presentationProbeArmed || firstFrameCommitted || presentationConfirmed || hiddenNotified) {
            return
        }
        firstFrameCommitted = true
        schedulePresentationWatchdog(presentationTimeoutMs)
    }

    fun onTrustedPresentationChanged(isPresented: Boolean) {
        if (!isShowing || !presentationProbeArmed || hiddenNotified) return
        if (isPresented) {
            presentationConfirmed = true
            presentationWatchdogJob?.cancel()
            presentationWatchdogJob = null
            return
        }
        if (presentationConfirmed) {
            presentationConfirmed = false
            schedulePresentationWatchdog(debounceMs)
        }
    }

    fun updatePresentation(heightFraction: Float, themePreset: DuoThemePreset) {
        lastHeightFraction = heightFraction
        lastThemePreset = themePreset
    }

    fun markHidden() {
        isShowing = false
        forceReshow = false
        hiddenNotified = false
        visibilityDebouncer.reset()
        resetPresentationProbe()
    }

    fun markDetached() {
        markHidden()
        attachedDisplayId = INVALID_DISPLAY_ID
    }

    fun onWindowVisibilityChanged(isVisible: Boolean) {
        visibilityDebouncer.onVisibilityChanged(isVisible = isVisible, isSessionActive = isShowing)
    }

    private fun schedulePresentationWatchdog(delayMs: Long) {
        presentationWatchdogJob?.cancel()
        presentationWatchdogJob = scope.launch {
            delay(delayMs)
            presentationWatchdogJob = null
            notifyHiddenConfirmedOnce()
        }
    }

    private fun resetPresentationProbe() {
        presentationWatchdogJob?.cancel()
        presentationWatchdogJob = null
        presentationProbeArmed = false
        firstFrameCommitted = false
        presentationConfirmed = false
    }

    private fun notifyHiddenConfirmedOnce() {
        if (!isShowing || hiddenNotified) return
        hiddenNotified = true
        presentationWatchdogJob?.cancel()
        presentationWatchdogJob = null
        onHiddenConfirmed()
    }

    companion object {
        const val INVALID_DISPLAY_ID: Int = -1
        const val DEFAULT_PRESENTATION_TIMEOUT_MS: Long = 650L
        const val DEFAULT_FRAME_COMMIT_GRACE_MS: Long = 1200L
        private const val DEFAULT_HEIGHT_FRACTION: Float = 0.75f
        private const val HEIGHT_EPSILON: Float = 0.001f
    }
}

/**
 * Pure-JVM session-scoped host-hide suppression controller shared by `DuoImeService`.
 */
class OverlaySessionSuppression(
    private val onResetHostTracking: () -> Unit,
    private val onFallback: () -> Unit
) {
    var overlayHiddenByHost: Boolean = false
        private set

    fun resetForSessionBoundary() {
        overlayHiddenByHost = false
        onResetHostTracking()
    }

    fun onOverlayHiddenConfirmed() {
        overlayHiddenByHost = true
        onFallback()
    }
}
