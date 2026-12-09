// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.dualscreen

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.window.TrustedPresentationThresholds
import androidx.annotation.RequiresApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.Density
import dev.duoime.app.ime.ImeComposeOwner
import dev.duoime.app.settings.AppLanguage
import dev.duoime.app.settings.ProvideLocalizedContext
import dev.duoime.core.engine.InputSink
import dev.duoime.core.policy.DisplayPlacementPolicy
import dev.duoime.embed.ChromePolicy
import dev.duoime.embed.DuoImeKeyboard
import dev.duoime.embed.HostChrome
import dev.duoime.embed.KeyboardController
import dev.duoime.ui.theme.DuoResolvedTheme
import dev.duoime.ui.theme.DuoThemeCatalog
import dev.duoime.ui.theme.DuoThemePreset
import java.util.concurrent.Executor
import java.util.function.Consumer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow

private data class OverlayRenderConfig(
    val themePreset: DuoThemePreset = DuoThemePreset.DARK,
    val resolvedTheme: DuoResolvedTheme = DuoThemeCatalog.resolveSkin(DuoThemeCatalog.SKIN_MIDNIGHT),
    val appLanguage: AppLanguage = AppLanguage.SYSTEM,
    val hostChrome: HostChrome = HostChrome.NONE,
    val bottomInsetPx: Int = 0,
    val physicalDensity: Float = 2.0f
)

@SuppressLint("ViewConstructor")
private class OverlayRootView(
    context: Context,
    private val onWindowVisibilitySignal: (Boolean) -> Unit,
    private val onAttachedToWindowSignal: () -> Unit
) : FrameLayout(context) {
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        requestApplyInsets()
        onAttachedToWindowSignal()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        onWindowVisibilitySignal(visibility == View.VISIBLE)
    }
}

@RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
private object TrustedPresentationBridge {
    @Suppress("LongParameterList")
    fun register(
        wm: WindowManager,
        windowToken: IBinder,
        minAlpha: Float,
        minFractionRendered: Float,
        stabilityRequirementMillis: Int,
        executor: Executor,
        listener: Consumer<Boolean>
    ): Boolean = runCatching {
        val thresholds = TrustedPresentationThresholds(
            minAlpha,
            minFractionRendered,
            stabilityRequirementMillis
        )
        wm.registerTrustedPresentationListener(windowToken, thresholds, executor, listener)
        true
    }.getOrDefault(false)

    fun unregister(wm: WindowManager, listener: Consumer<Boolean>) {
        runCatching { wm.unregisterTrustedPresentationListener(listener) }
    }
}

/**
 * Manages a non-focusable `TYPE_APPLICATION_OVERLAY` Compose window on an opposite built-in
 * display (API 30+).
 *
 * - Keeps the overlay attached across show/hide cycles (toggling visibility + `FLAG_NOT_TOUCHABLE`)
 *   to eliminate cold relayout jank; detaches and destroys its dedicated [ImeComposeOwner] on
 *   display changes, swap-detach, or service destroy (zero `WindowLeaked`).
 * - Bleeds keyboard background edge-to-edge (`setFitInsetsTypes(0)`) while padding Compose content
 *   above target-display `navigationBars | displayCutout` insets.
 * - Detects silent overlay hiding via both `onWindowVisibilityChanged(!VISIBLE)` (debounced by
 *   150 ms) and API 35+ `WindowManager.registerTrustedPresentationListener` confirmation (needed
 *   on Android 15/16 where `Window.setHideOverlayWindows(true)` hides overlays server-side via
 *   `mForceHideNonSystemOverlayWindow=true` while `View.windowVisibility` stays `VISIBLE`),
 *   reporting back via [onOverlayHiddenByHost] so the service degrades to Inline in the same session.
 */
@Suppress("LongParameterList")
@RequiresApi(Build.VERSION_CODES.R)
class OverlayHost(
    private val serviceContext: Context,
    private val scope: CoroutineScope,
    private val controller: KeyboardController,
    private val inputSink: InputSink,
    initialHostChrome: HostChrome = HostChrome.NONE,
    initialAppLanguage: AppLanguage = AppLanguage.SYSTEM,
    private val onOverlayHiddenByHost: () -> Unit
) {
    private val renderConfigFlow = MutableStateFlow(
        OverlayRenderConfig(hostChrome = initialHostChrome, appLanguage = initialAppLanguage)
    )
    private val showTracker = OverlayShowTracker(
        scope = scope,
        onHiddenConfirmed = onOverlayHiddenByHost
    )

    private var windowManager: WindowManager? = null
    private var rootView: OverlayRootView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var composeOwner: ImeComposeOwner? = null
    private var trustedPresentationListener: Consumer<Boolean>? = null
    private var pendingPresentationRegistration: Boolean = false
    private var presentationProbeGeneration: Long = 0L

    val attachedDisplayId: Int
        get() = showTracker.attachedDisplayId

    val isShowing: Boolean
        get() = showTracker.isShowing

    val activeView: View?
        get() = rootView

    fun updateHostChrome(hostChrome: HostChrome) {
        renderConfigFlow.value = renderConfigFlow.value.copy(hostChrome = hostChrome)
    }

    fun updateAppLanguage(appLanguage: AppLanguage) {
        if (renderConfigFlow.value.appLanguage != appLanguage) {
            renderConfigFlow.value = renderConfigFlow.value.copy(appLanguage = appLanguage)
        }
    }

    fun updateResolvedTheme(resolvedTheme: DuoResolvedTheme) {
        val current = renderConfigFlow.value
        if (current.resolvedTheme != resolvedTheme || current.themePreset != resolvedTheme.preset) {
            renderConfigFlow.value = current.copy(
                themePreset = resolvedTheme.preset,
                resolvedTheme = resolvedTheme
            )
        }
    }

    fun isShowingOn(displayId: Int, heightFraction: Float, themePreset: DuoThemePreset): Boolean {
        val root = rootView ?: return false
        return showTracker.shouldSkipShow(
            displayId = displayId,
            heightFraction = heightFraction,
            themePreset = themePreset,
            isWindowVisible = root.windowVisibility == View.VISIBLE
        )
    }

    fun show(targetDisplay: Display, heightFraction: Float, themePreset: DuoThemePreset): Boolean {
        if (isShowingOn(targetDisplay.displayId, heightFraction, themePreset)) {
            syncLiveMetrics()
            rootView?.requestApplyInsets()
            return true
        }
        if (attachedDisplayId != targetDisplay.displayId || rootView == null) {
            detach()
            if (!attachToDisplay(targetDisplay, heightFraction, themePreset)) {
                return false
            }
        } else {
            updatePresentation(heightFraction, themePreset)
        }

        val root = rootView ?: return false
        val wm = windowManager ?: return false
        val lp = layoutParams ?: return false

        showTracker.beginShow(targetDisplay.displayId, heightFraction, themePreset)
        controller.attachSink(inputSink)
        lp.flags = ACTIVE_FLAGS
        root.visibility = View.VISIBLE
        composeOwner?.onResume()
        val updated = runCatching {
            wm.updateViewLayout(root, lp)
            true
        }.getOrElse {
            detach()
            false
        }
        if (updated) {
            showTracker.probeWindowVisibility(isWindowVisible = root.windowVisibility == View.VISIBLE)
            startTrustedPresentationProbe(wm, root)
            root.requestApplyInsets()
            root.post {
                if (showTracker.isShowing && rootView === root) {
                    syncLiveMetrics()
                }
            }
        }
        return updated
    }

    fun resetVisibilityTracking() {
        clearTrustedPresentationProbe(windowManager)
        showTracker.resetVisibilityTracking()
    }

    fun hide() {
        clearTrustedPresentationProbe(windowManager)
        showTracker.markHidden()
        composeOwner?.onPauseToCreated()
        val root = rootView ?: return
        val wm = windowManager ?: return
        val lp = layoutParams ?: return
        lp.flags = HIDDEN_FLAGS
        root.visibility = View.GONE
        runCatching { wm.updateViewLayout(root, lp) }
    }

    fun updateHeightFraction(heightFraction: Float) {
        val clamped = DisplayPlacementPolicy.clampHeightFraction(heightFraction)
        showTracker.updatePresentation(clamped, renderConfigFlow.value.themePreset)
        val wm = windowManager ?: return
        val root = rootView ?: return
        val lp = layoutParams ?: return
        applyComputedMetrics(wm = wm, root = root, lp = lp, heightFraction = clamped)
    }

    fun updatePresentation(heightFraction: Float, themePreset: DuoThemePreset) {
        showTracker.updatePresentation(heightFraction, themePreset)
        val wm = windowManager ?: return
        val root = rootView ?: return
        val lp = layoutParams ?: return
        applyComputedMetrics(
            wm = wm,
            root = root,
            lp = lp,
            heightFraction = heightFraction,
            themePresetOverride = themePreset
        )
    }

    fun recomputeMetricsForConfigChange() {
        syncLiveMetrics()
    }

    private fun syncLiveMetrics() {
        val wm = windowManager ?: return
        val root = rootView ?: return
        val lp = layoutParams ?: return
        applyComputedMetrics(
            wm = wm,
            root = root,
            lp = lp,
            heightFraction = showTracker.lastHeightFraction
        )
    }

    private fun applyComputedMetrics(
        wm: WindowManager,
        root: OverlayRootView,
        lp: WindowManager.LayoutParams,
        heightFraction: Float,
        themePresetOverride: DuoThemePreset? = null
    ) {
        val metrics = computeMetricsForWindowManager(wm, heightFraction)
        val physicalDensity = computePhysicalDensityForOverlay(
            display = root.display ?: runCatching { root.context.display }.getOrNull(),
            context = root.context,
            wm = wm
        )
        val currentCfg = renderConfigFlow.value
        val nextTheme = themePresetOverride ?: currentCfg.themePreset
        if (currentCfg.themePreset != nextTheme ||
            currentCfg.bottomInsetPx != metrics.bottomInsetPx ||
            currentCfg.physicalDensity != physicalDensity
        ) {
            renderConfigFlow.value = currentCfg.copy(
                themePreset = nextTheme,
                bottomInsetPx = metrics.bottomInsetPx,
                physicalDensity = physicalDensity
            )
        }
        if (lp.height != metrics.windowHeightPx) {
            lp.height = metrics.windowHeightPx
            runCatching { wm.updateViewLayout(root, lp) }
        }
    }

    fun detach() {
        val root = rootView
        val wm = windowManager
        val owner = composeOwner

        clearTrustedPresentationProbe(wm)
        showTracker.markDetached()

        rootView = null
        windowManager = null
        layoutParams = null
        composeOwner = null

        if (root != null && wm != null) {
            runCatching { wm.removeViewImmediate(root) }
        }
        owner?.onDestroy()
    }

    private fun attachToDisplay(targetDisplay: Display, heightFraction: Float, themePreset: DuoThemePreset): Boolean {
        val windowContext = runCatching {
            serviceContext
                .createDisplayContext(targetDisplay)
                .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        }.getOrNull() ?: return false

        val wm = windowContext.getSystemService(WindowManager::class.java) ?: return false
        val metrics = computeMetricsForWindowManager(wm, heightFraction)
        val physicalDensity = computePhysicalDensityForOverlay(
            display = runCatching { windowContext.display }.getOrNull() ?: targetDisplay,
            context = windowContext,
            wm = wm
        )
        renderConfigFlow.value = renderConfigFlow.value.copy(
            themePreset = themePreset,
            bottomInsetPx = metrics.bottomInsetPx,
            physicalDensity = physicalDensity
        )

        val owner = ImeComposeOwner().apply { onCreate() }
        lateinit var root: OverlayRootView
        root = OverlayRootView(
            context = windowContext,
            onWindowVisibilitySignal = { visible ->
                showTracker.onWindowVisibilityChanged(isVisible = visible)
            },
            onAttachedToWindowSignal = { handleRootAttachedToWindow(root) }
        )
        root.setOnApplyWindowInsetsListener { _, insets ->
            if (showTracker.isShowing) {
                syncLiveMetrics()
            }
            insets
        }
        owner.attachToView(root)

        val composeView = ComposeView(windowContext).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool)
            owner.attachToView(this)
            setContent {
                val cfg by renderConfigFlow.collectAsState()
                ProvideLocalizedContext(cfg.appLanguage) {
                    CompositionLocalProvider(
                        LocalDensity provides Density(density = cfg.physicalDensity, fontScale = 1f)
                    ) {
                        val bottomPadDp = with(LocalDensity.current) { cfg.bottomInsetPx.toDp() }
                        val bgColor = cfg.resolvedTheme.colors.keyboardBackground
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(bgColor)
                                .padding(bottom = bottomPadDp)
                        ) {
                            DuoImeKeyboard(
                                controller = controller,
                                sink = inputSink,
                                chromePolicy = ChromePolicy.APP_DEFAULT.copy(
                                    themePreset = cfg.resolvedTheme.preset,
                                    colors = cfg.resolvedTheme.colors,
                                    sketchPalette = cfg.resolvedTheme.sketchPalette,
                                    uiLocale = cfg.appLanguage.toLocale()
                                ),
                                hostChrome = cfg.hostChrome,
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    }
                }
            }
        }
        root.addView(
            composeView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            metrics.windowHeightPx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            ACTIVE_FLAGS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.FILL_HORIZONTAL
            setFitInsetsTypes(0)
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

        val added = runCatching {
            wm.addView(root, lp)
            true
        }.getOrDefault(false)

        if (!added) {
            owner.onDestroy()
            return false
        }

        windowManager = wm
        rootView = root
        layoutParams = lp
        composeOwner = owner
        return true
    }

    private fun computePhysicalDensityForOverlay(display: Display?, context: Context, wm: WindowManager): Float {
        val bounds = wm.currentWindowMetrics.bounds
        return PhysicalDisplayMetrics.resolvePhysicalDensity(
            display = display,
            displayMetrics = context.resources.displayMetrics,
            currentWidthPx = bounds.width(),
            currentHeightPx = bounds.height()
        )
    }

    private fun computeMetricsForWindowManager(wm: WindowManager, heightFraction: Float): OverlayLayoutMetrics {
        val windowMetrics = wm.currentWindowMetrics
        val displayHeight = windowMetrics.bounds.height()
        // Always read display-frame insets from currentWindowMetrics rather than the overlay
        // root view's frame-relative WindowInsets (onApplyWindowInsets / rootWindowInsets).
        // A bottom-anchored overlay's view-relative top inset shrinks as its top edge moves below
        // the status bar or cutout, creating a layout oscillation loop on displays with a top bar.
        val displayInsets = windowMetrics.windowInsets
        val visibleBars = displayInsets.getInsets(WindowInsets.Type.systemBars())
        val cutout = displayInsets.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout())
        val (topInsetPx, bottomInsetPx) = OverlayLayoutCalculator.resolveEffectiveVerticalInsets(
            visibleSystemBarTopPx = visibleBars.top,
            visibleSystemBarBottomPx = visibleBars.bottom,
            cutoutTopPx = cutout.top,
            cutoutBottomPx = cutout.bottom
        )
        return OverlayLayoutCalculator.computeOverlayLayoutMetrics(
            displayHeightPx = displayHeight,
            topInsetPx = topInsetPx,
            bottomInsetPx = bottomInsetPx,
            heightFraction = heightFraction
        )
    }

    private fun handleRootAttachedToWindow(root: OverlayRootView) {
        if (!pendingPresentationRegistration || !showTracker.isShowing || rootView !== root) return
        val activeWm = windowManager ?: return
        val token = root.windowToken ?: return
        pendingPresentationRegistration = false
        registerTrustedPresentationProbe(activeWm, root, token, presentationProbeGeneration)
    }

    private fun startTrustedPresentationProbe(wm: WindowManager, root: OverlayRootView) {
        clearTrustedPresentationProbe(wm)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return
        val generation = presentationProbeGeneration
        val token = root.windowToken
        if (token == null) {
            pendingPresentationRegistration = true
            return
        }
        registerTrustedPresentationProbe(wm, root, token, generation)
    }

    private fun registerTrustedPresentationProbe(
        wm: WindowManager,
        root: OverlayRootView,
        token: IBinder,
        generation: Long
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return
        val listener = Consumer<Boolean> { isPresented ->
            if (generation == presentationProbeGeneration && showTracker.isShowing && rootView === root) {
                showTracker.onTrustedPresentationChanged(isPresented)
            }
        }
        val registered = TrustedPresentationBridge.register(
            wm = wm,
            windowToken = token,
            minAlpha = TRUSTED_PRESENTATION_MIN_ALPHA,
            minFractionRendered = TRUSTED_PRESENTATION_MIN_FRACTION_RENDERED,
            stabilityRequirementMillis = TRUSTED_PRESENTATION_STABILITY_MS,
            executor = serviceContext.mainExecutor,
            listener = listener
        )
        if (!registered) return
        trustedPresentationListener = listener
        showTracker.armPresentationProbe()
        val vto = root.viewTreeObserver
        if (vto.isAlive) {
            runCatching {
                vto.registerFrameCommitCallback {
                    if (generation == presentationProbeGeneration && showTracker.isShowing && rootView === root) {
                        showTracker.onFirstFrameCommitted()
                    }
                }
            }
        }
        root.invalidate()
    }

    private fun clearTrustedPresentationProbe(wm: WindowManager?) {
        presentationProbeGeneration++
        pendingPresentationRegistration = false
        val activeListener = trustedPresentationListener
        trustedPresentationListener = null
        if (activeListener != null && wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            TrustedPresentationBridge.unregister(wm, activeListener)
        }
    }

    companion object {
        private const val ACTIVE_FLAGS: Int =
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED

        private const val HIDDEN_FLAGS: Int =
            ACTIVE_FLAGS or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE

        private const val TRUSTED_PRESENTATION_MIN_ALPHA: Float = 0.05f
        private const val TRUSTED_PRESENTATION_MIN_FRACTION_RENDERED: Float = 0.05f
        private const val TRUSTED_PRESENTATION_STABILITY_MS: Int = 50
    }
}
