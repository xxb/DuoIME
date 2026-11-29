// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.ime

import android.app.Dialog
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import androidx.annotation.RequiresApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.duoime.app.BuildConfig
import dev.duoime.app.MainActivity
import dev.duoime.app.R
import dev.duoime.app.clipboard.ClipCandidate
import dev.duoime.app.clipboard.ClipboardHistoryStore
import dev.duoime.app.clipboard.ClipboardRecordingPolicy
import dev.duoime.app.clipboard.DuoImeClipboardRegistry
import dev.duoime.app.clipboard.SystemClipboardMonitor
import dev.duoime.app.clipboard.readPrimaryClipCandidate
import dev.duoime.app.dualscreen.DisplayClassifier
import dev.duoime.app.dualscreen.DualScreenSessionController
import dev.duoime.app.dualscreen.OverlayHost
import dev.duoime.app.dualscreen.OverlaySurface
import dev.duoime.app.dualscreen.PhysicalDisplayMetrics
import dev.duoime.app.dualscreen.PlacementEvaluationSnapshot
import dev.duoime.app.dualscreen.SystemImePinDetector
import dev.duoime.app.settings.DuoImePreferences
import dev.duoime.app.settings.DuoImeSettings
import dev.duoime.app.settings.HandwritingRuntimeBridge
import dev.duoime.app.settings.HandwritingWorkspaceCoordinator
import dev.duoime.app.settings.LiveSettingsPlacementAction
import dev.duoime.app.settings.ProvideLocalizedContext
import dev.duoime.app.settings.RimeWorkspaceCoordinator
import dev.duoime.app.settings.resolveLiveSettingsAction
import dev.duoime.core.engine.InputSink
import dev.duoime.core.model.ClipboardEntry
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.core.model.toInputConstraints
import dev.duoime.core.policy.DisplayPlacementInput
import dev.duoime.core.policy.DisplayPlacementPolicy
import dev.duoime.core.policy.PlacementDecision
import dev.duoime.core.policy.PlacementReason
import dev.duoime.core.sketch.SketchMimeMatcher
import dev.duoime.core.sketch.SketchMode
import dev.duoime.embed.ChromePolicy
import dev.duoime.embed.DuoImeKeyboard
import dev.duoime.embed.HostChrome
import dev.duoime.embed.KeyboardController
import dev.duoime.embed.KeyboardControllerConfig
import dev.duoime.embed.KeyboardHostCallbacks
import dev.duoime.ui.feedback.KeyFeedbackController
import dev.duoime.ui.feedback.KeyFeedbackOptions
import dev.duoime.ui.theme.DuoThemePreset
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Distinct identity wrapper so inline and overlay [DuoImeKeyboard] hosts never clobber each
 * other's `attachSink` / `detachSink` reference during swap transitions.
 */
private class SinkIdentityProxy(private val delegate: InputSink) : InputSink by delegate

/**
 * Standalone Android [InputMethodService] for DuoIME supporting adaptive opposite-screen
 * [OverlayHost] placement (API 30+) and full graceful Inline fallbacks.
 */
class DuoImeService : InputMethodService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val engineExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "duoime-engine-actor").apply { isDaemon = true }
    }
    private val engineDispatcher = engineExecutor.asCoroutineDispatcher()
    private val composeOwner = ImeComposeOwner()
    private val settingsFlow = MutableStateFlow(DuoImeSettings())
    private val decisionFlow = MutableStateFlow<PlacementDecision>(
        PlacementDecision.Inline(reason = PlacementReason.NO_ELIGIBLE_OPPOSITE_DISPLAY)
    )
    private val hasEligiblePeerDisplayFlow = MutableStateFlow(false)
    private val canCommitSketchImageFlow = MutableStateFlow(false)

    private lateinit var preferences: DuoImePreferences
    private lateinit var engineSessionFactory: DuoImeEngineSessionFactory
    private lateinit var controller: KeyboardController
    private lateinit var sessionController: DualScreenSessionController
    private lateinit var feedbackController: KeyFeedbackController
    private lateinit var clipboardStore: ClipboardHistoryStore
    private lateinit var clipboardMonitor: SystemClipboardMonitor
    private lateinit var sketchHelper: SketchImeSessionHelper

    private var displayManager: DisplayManager? = null
    private var pinObserverHandle: AutoCloseable? = null
    private var prefsObserverHandle: AutoCloseable? = null
    private var overlayHost: OverlayHost? = null
    private var inlineInputView: View? = null
    private var cachedFeedbackOptions: KeyFeedbackOptions = KeyFeedbackOptions()
    private var isServiceDestroyed: Boolean = false

    private var activeEditorConnection: InputConnection? = null
    private var lastEditorInfo: EditorInfo? = null
    private var currentEditorContext: EditorContext? = null
    private var editorSessionToken: Long = NO_EDITOR_SESSION
    private var isClipboardViewActive: Boolean = false
    private var lastSourceDisplayId: Int = Display.INVALID_DISPLAY
    private var lastDisplayActiveStates: Map<Int, Boolean> = emptyMap()

    private val inputSink = InputConnectionSink(
        connectionProvider = {
            currentInputConnection?.let { ic ->
                AndroidInputConnectionBridge(ic, lastEditorInfo ?: currentInputEditorInfo)
            }
        }
    )
    private val inlineSinkProxy: InputSink = SinkIdentityProxy(inputSink)
    private val overlaySinkProxy: InputSink = SinkIdentityProxy(inputSink)

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = handleDisplayAddedOrRemoved(displayId, removed = false)

        override fun onDisplayRemoved(displayId: Int) = handleDisplayAddedOrRemoved(displayId, removed = true)

        override fun onDisplayChanged(displayId: Int) = handleDisplayChanged(displayId)
    }

    override fun onCreate() {
        super.onCreate()
        composeOwner.onCreate()
        preferences = DuoImePreferences(this)
        val initialSettings = preferences.load()
        settingsFlow.value = initialSettings
        cachedFeedbackOptions = initialSettings.toFeedbackOptions()
        feedbackController = KeyFeedbackController(this)
        clipboardStore = DuoImeClipboardRegistry.getStore(applicationContext)
        clipboardMonitor = SystemClipboardMonitor(
            context = this,
            store = clipboardStore,
            signatureStore = DuoImeClipboardRegistry.getSignatureStore(applicationContext)
        ) { currentClipboardPolicy() }
        engineSessionFactory = DuoImeEngineSessionFactory(
            appContext = applicationContext,
            distributionVersion = BuildConfig.VERSION_NAME
        )
        val initialEnginePlan = engineSessionFactory.prepare(initialSettings)

        controller = KeyboardController(
            scope = serviceScope,
            config = KeyboardControllerConfig(
                engineDispatcher = engineDispatcher,
                sinkDispatcher = Dispatchers.Main.immediate,
                initialHeightFraction = initialSettings.heightFraction,
                initialOverlayMode = false,
                modeSchemaIds = resolveModeSchemaIds(initialSettings),
                initialPrefs = initialSettings.toKeyboardPrefs(),
                handwritingRecognizerFactory = { HandwritingRuntimeBridge.createRecognizer(applicationContext) }
            ),
            engineFactory = initialEnginePlan.primaryFactory,
            hostCallbacks = KeyboardHostCallbacks(
                onSwapScreenRequested = { handleSwapScreenRequested() },
                onDismissRequested = { handleDismissRequested() },
                onSwitchImeRequested = { showImePicker() },
                onHeightFractionChanged = { fraction -> handleHeightChanged(fraction) },
                onPrefsChanged = { updatedPrefs -> handleKeyboardPrefsChanged(updatedPrefs) },
                onFeedbackKey = { key -> feedbackController.onKeyPress(key, cachedFeedbackOptions) },
                onRepeatFeedbackKey = { key -> feedbackController.onKeyRepeat(key, cachedFeedbackOptions) },
                onToggleClipboardPin = { id -> clipboardStore.togglePin(id) },
                onDeleteClipboardEntry = { id ->
                    clipboardMonitor.markCurrentClipSeen()
                    clipboardStore.delete(id)
                },
                onClearClipboard = { includePinned ->
                    clipboardMonitor.markCurrentClipSeen()
                    clipboardStore.clear(includePinned)
                },
                readDirectPasteText = { readDirectPasteFromSystemOrStore(applicationContext, clipboardStore) }
            ),
            fallbackEngineFactory = initialEnginePlan.fallbackFactory
        )
        RimeWorkspaceCoordinator.attachController(controller)
        HandwritingWorkspaceCoordinator.attachController(controller)
        sketchHelper = SketchImeSessionHelper(
            context = applicationContext,
            scope = serviceScope,
            controller = controller,
            sinkProvider = { inputSink },
            themePresetProvider = { settingsFlow.value.themePreset },
            editorContextProvider = { currentEditorContext },
            currentEditorPackageProvider = { (lastEditorInfo ?: currentInputEditorInfo)?.packageName },
            currentEditorSessionProvider = ::currentEditorSessionToken,
            isInputViewActiveProvider = { isClipboardViewActive }
        ).also { it.start() }
        startStateCollectors()

        displayManager = (getSystemService(DISPLAY_SERVICE) as? DisplayManager)?.also { dm ->
            dm.registerDisplayListener(displayListener, mainHandler)
        }
        val initialPeerEligible = refreshEligiblePeerDisplay()

        val overlaySurface = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            OverlayHost(
                serviceContext = this,
                scope = serviceScope,
                controller = controller,
                inputSink = overlaySinkProxy,
                initialHostChrome = buildHostChrome(initialPeerEligible),
                initialAppLanguage = initialSettings.appLanguage,
                onOverlayHiddenByHost = { sessionController.onOverlayHiddenByHost() }
            ).also { overlayHost = it }.let { host ->
                createOverlaySurfaceAdapter(host) { id -> displayManager?.getDisplay(id) }
            }
        } else {
            null
        }
        sessionController = DualScreenSessionController(
            overlaySurface = overlaySurface,
            evaluatePlacementInput = { buildPlacementEvaluationSnapshot() },
            onOverlayApplied = { decision ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    feedbackController.attachFallbackView(overlayHost?.activeView)
                }
                decisionFlow.value = decision
                controller.updateOverlayMode(true)
                requestInsetsRefresh()
            },
            onInlineApplied = { inlineDecision ->
                feedbackController.attachFallbackView(inlineInputView)
                controller.attachSink(inlineSinkProxy)
                decisionFlow.value = inlineDecision
                controller.updateOverlayMode(false)
                requestInsetsRefresh()
            }
        )

        pinObserverHandle = SystemImePinDetector.observe(contentResolver, mainHandler) {
            sessionController.onRelevantEnvironmentChanged()
        }
        prefsObserverHandle = preferences.observe {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                applyLiveSettings(preferences.load())
            } else {
                mainHandler.post { applyLiveSettings(preferences.load()) }
            }
        }
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onCreateInputView(): View {
        attachComposeOwnerToDecor()
        return ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool)
            composeOwner.attachToView(this)
            setContent {
                InlineImeContainer()
            }
        }.also { view ->
            inlineInputView = view
            feedbackController.attachFallbackView(view)
        }
    }

    @Composable
    private fun InlineImeContainer() {
        val settings by settingsFlow.collectAsState()
        val decision by decisionFlow.collectAsState()
        val keyboardState by controller.uiState.collectAsState()
        val hasEligiblePeerDisplay by hasEligiblePeerDisplayFlow.collectAsState()
        val canCommitSketchImage by canCommitSketchImageFlow.collectAsState()

        if (decision is PlacementDecision.Overlay) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(0.dp)
            )
            return
        }

        val displayMetrics = LocalContext.current.resources.displayMetrics
        val (heightDp, physicalDensity) = resolveInlineHeightAndDensity(
            dialog = window,
            configuration = LocalConfiguration.current,
            systemDensity = LocalDensity.current,
            displayMetrics = displayMetrics,
            heightFraction = keyboardState.heightFraction,
            sketchExpanded = keyboardState.derived.sketchExpanded,
            sketchActive = keyboardState.derived.panel == KeyboardPanel.SKETCH
        )
        InlineImeSurfaceBody(
            settings = settings,
            warnSystemImePin = decision.warnSystemImePin,
            heightDp = heightDp,
            physicalDensity = physicalDensity,
            controller = controller,
            sink = inlineSinkProxy,
            hostChrome = buildHostChrome(hasEligiblePeerDisplay, canCommitSketchImage),
            onOpenSettings = ::openSettingsActivity
        )
    }

    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        val overlayActive = decisionFlow.value is PlacementDecision.Overlay && isOverlayCurrentlyShowing()
        if (overlayActive) {
            val decorHeight = window?.window?.decorView?.height ?: 0
            outInsets.contentTopInsets = decorHeight
            outInsets.visibleTopInsets = decorHeight
            outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION
            outInsets.touchableRegion.setEmpty()
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val uiState = controller.uiState.value
        val backAction = resolveBackKeyAction(
            keyCode = keyCode,
            candidatesExpanded = uiState.derived.candidatesExpanded,
            overlayShowing = isOverlayCurrentlyShowing(),
            drawerOpen = uiState.derived.drawerOpen,
            activePanel = uiState.derived.panel,
            forcedPanel = uiState.constraints.forcedPanel
        )
        when (backAction) {
            BackKeyAction.COLLAPSE_CANDIDATES -> return true.also { controller.collapseCandidates() }
            BackKeyAction.CLOSE_DRAWER -> return true.also { controller.toggleDrawer() }
            BackKeyAction.CLOSE_PANEL -> return true.also { controller.closePanel() }
            BackKeyAction.DISMISS_OVERLAY -> return true.also { handleDismissRequested() }
            BackKeyAction.PASS_THROUGH -> Unit
        }
        val pageForward = resolveHardwareCandidatePageDirection(
            keyCode = keyCode,
            isComposing = uiState.snapshot.isComposing,
            activePanel = uiState.derived.panel,
            hasPrevPage = uiState.snapshot.hasPrevPage,
            hasNextPage = uiState.snapshot.hasNextPage,
            sketchMode = uiState.derived.sketchMode
        )
        if (pageForward != null) {
            controller.pageCandidates(pageForward)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        val oldIc = activeEditorConnection
        val prevInfo = lastEditorInfo
        if (oldIc != null && oldIc !== currentInputConnection) {
            flushComposingOn(oldIc)
        }
        super.onStartInput(attribute, restarting)
        if (shouldAdvanceEditorSession(restarting, oldIc, currentInputConnection, prevInfo, attribute)) {
            editorSessionToken++
        }
        activeEditorConnection = currentInputConnection
        lastEditorInfo = attribute
        inputSink.onStartInput(
            initialSelStart = attribute?.initialSelStart ?: SelectionState.NO_COMPOSING,
            initialSelEnd = attribute?.initialSelEnd ?: SelectionState.NO_COMPOSING
        )
        applyEditorInfo(attribute, restarting = restarting)
        sessionController.onStartInput()
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        attachComposeOwnerToDecor()
        refreshSettings()
        refreshEligiblePeerDisplay()
        lastEditorInfo = info
        applyEditorInfo(info, restarting = restarting)
        isClipboardViewActive = true
        val clipboardPolicy = currentClipboardPolicy()
        if (clipboardPolicy != null) {
            clipboardMonitor.start()
            clipboardMonitor.syncCurrentPrimaryClip(clipboardPolicy)
        } else {
            clipboardMonitor.stop()
        }
        composeOwner.onResume()
        sessionController.onStartInputView()
        sketchHelper.onInputViewActive()
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        val shouldReset = inputSink.shouldResetOnSelectionUpdate(
            isComposing = controller.uiState.value.snapshot.isComposing,
            newSelStart = newSelStart,
            newSelEnd = newSelEnd,
            candidatesStart = candidatesStart,
            candidatesEnd = candidatesEnd
        )
        if (shouldReset) {
            inputSink.markComposingExternallyCleared()
            controller.reset()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            overlayHost?.recomputeMetricsForConfigChange()
        }
        sessionController.onRelevantEnvironmentChanged()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        stopClipboardMonitoring()
        sessionController.onFinishInputView()
        feedbackController.onInputHidden()
        flushComposingOn()
        controller.reset()
        composeOwner.onPauseToCreated()
        super.onFinishInputView(finishingInput)
    }

    override fun onWindowHidden() {
        stopClipboardMonitoring()
        sessionController.onWindowHidden()
        feedbackController.onInputHidden()
        flushComposingOn()
        controller.reset()
        composeOwner.onPauseToCreated()
        super.onWindowHidden()
    }

    override fun onFinishInput() {
        editorSessionToken++
        stopClipboardMonitoring()
        sessionController.onFinishInput()
        flushComposingOn()
        activeEditorConnection = null
        lastEditorInfo = null
        controller.reset()
        super.onFinishInput()
    }

    override fun onDestroy() {
        isServiceDestroyed = true
        stopClipboardMonitoring()
        sessionController.onDestroy()
        inlineInputView = null
        feedbackController.release()
        displayManager?.unregisterDisplayListener(displayListener)
        runCatching { pinObserverHandle?.close() }
        pinObserverHandle = null
        runCatching { prefsObserverHandle?.close() }
        prefsObserverHandle = null
        RimeWorkspaceCoordinator.detachController(controller)
        HandwritingWorkspaceCoordinator.detachController(controller)
        if (::sketchHelper.isInitialized) sketchHelper.onDestroy()
        controller.close()
        serviceScope.coroutineContext[Job]?.invokeOnCompletion {
            engineExecutor.shutdown()
        }
        serviceScope.cancel()
        DuoImeEngineStatusRegistry.reset()
        composeOwner.onDestroy()
        super.onDestroy()
    }

    private fun flushComposingOn(connection: InputConnection? = activeEditorConnection ?: currentInputConnection) {
        inputSink.finishComposingOnEditorSwitch(
            connection?.let { AndroidInputConnectionBridge(it, lastEditorInfo) }
        )
    }

    private fun handleSwapScreenRequested() {
        preferences.toggleSwapToSameScreen()
    }

    private fun handleHeightChanged(fraction: Float) {
        preferences.updateHeightFraction(fraction)
    }

    private fun handleKeyboardPrefsChanged(updatedPrefs: KeyboardPrefs) {
        val current = settingsFlow.value
        if (current.toKeyboardPrefs() != updatedPrefs) {
            settingsFlow.value = current.withKeyboardPrefs(updatedPrefs)
        }
        preferences.updateKeyboardPrefs(updatedPrefs)
    }

    private fun handleDismissRequested() {
        hideOverlayWindow()
        requestHideSelf(0)
    }

    private fun buildHostChrome(
        hasEligiblePeerDisplay: Boolean,
        canCommitSketchImage: Boolean = canCommitSketchImageFlow.value
    ): HostChrome = buildDuoImeHostChrome(
        hasEligiblePeerDisplay = hasEligiblePeerDisplay,
        canCommitSketchImage = canCommitSketchImage,
        onSwapScreen = ::handleSwapScreenRequested,
        onSwitchIme = ::showImePicker,
        onDismiss = ::handleDismissRequested,
        onOpenSettings = ::openSettingsActivity,
        sketchHelper = sketchHelper
    )

    private fun currentEditorSessionToken(): Long =
        if (currentInputConnection == null || editorSessionToken <= NO_EDITOR_SESSION) {
            NO_EDITOR_SESSION
        } else {
            editorSessionToken
        }

    private fun stopClipboardMonitoring() {
        isClipboardViewActive = false
        currentEditorContext = null
        clipboardMonitor.stop()
    }

    private fun currentClipboardPolicy(): ClipboardRecordingPolicy? = resolveClipboardRecordingPolicy(
        isInputViewActive = isClipboardViewActive,
        settings = settingsFlow.value,
        editorContext = currentEditorContext
    )

    private fun startStateCollectors() = launchDuoImeStateCollectors(
        scope = serviceScope,
        controller = controller,
        engineSessionFactory = engineSessionFactory,
        clipboardStore = clipboardStore,
        settingsFlow = settingsFlow,
        overlayHostProvider = { overlayHost }
    )

    private fun refreshEligiblePeerDisplay(): Boolean {
        val rawDisplays = displayManager?.displays?.map(DisplayClassifier::fromAndroidDisplay).orEmpty()
        val sourceDisplayId = resolveSourceDisplayId()
        val eligible = DisplayClassifier.hasEligiblePeerDisplay(
            displays = rawDisplays,
            pairedPeerDisplayId = settingsFlow.value.pairedPeerDisplayId,
            sourceDisplayId = sourceDisplayId
        )
        hasEligiblePeerDisplayFlow.value = eligible
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            overlayHost?.updateHostChrome(buildHostChrome(eligible))
        }
        return eligible
    }

    private fun handleDisplayAddedOrRemoved(displayId: Int, removed: Boolean) {
        refreshEligiblePeerDisplay()
        if (removed) {
            sessionController.onDisplayRemoved(displayId)
        } else {
            sessionController.onRelevantEnvironmentChanged()
        }
    }

    private fun handleDisplayChanged(changedDisplayId: Int) {
        refreshEligiblePeerDisplay()
        if (!sessionController.isInputViewActive) return
        val currentActiveStates = snapshotDisplayActiveStates()
        val activeStateChanged = currentActiveStates != lastDisplayActiveStates
        val attachedId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            overlayHost?.attachedDisplayId ?: Display.INVALID_DISPLAY
        } else {
            Display.INVALID_DISPLAY
        }
        val shouldReevaluate = DisplayClassifier.shouldReevaluateOnDisplayChange(
            changedDisplayId = changedDisplayId,
            sourceDisplayId = lastSourceDisplayId,
            attachedOverlayDisplayId = attachedId,
            pairedPeerDisplayId = settingsFlow.value.pairedPeerDisplayId,
            activeStateChanged = activeStateChanged
        )
        if (!shouldReevaluate) return
        sessionController.onRelevantEnvironmentChanged()
    }

    private fun snapshotDisplayActiveStates(): Map<Int, Boolean> = displayManager?.displays
        ?.associate { it.displayId to DisplayClassifier.isDisplayActive(it.state) }
        .orEmpty()

    private fun buildPlacementEvaluationSnapshot(): PlacementEvaluationSnapshot {
        val settings = settingsFlow.value
        val rawDisplays = displayManager?.displays?.map(DisplayClassifier::fromAndroidDisplay).orEmpty()
        lastDisplayActiveStates = rawDisplays.associate {
            it.displayId to DisplayClassifier.isDisplayActive(it.state)
        }
        val candidates = DisplayClassifier.classifyDisplays(rawDisplays, settings.pairedPeerDisplayId)
        val sourceDisplayId = resolveSourceDisplayId()
        lastSourceDisplayId = sourceDisplayId
        val eligiblePeer = DisplayClassifier.hasEligiblePeerDisplay(
            candidates = candidates,
            sourceDisplayId = sourceDisplayId
        )
        hasEligiblePeerDisplayFlow.value = eligiblePeer
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            overlayHost?.updateHostChrome(buildHostChrome(eligiblePeer))
        }
        return buildDuoImePlacementSnapshot(
            context = this,
            settings = settings,
            candidates = candidates,
            sourceDisplayId = sourceDisplayId,
            lastEditorInfo = lastEditorInfo,
            overlayHiddenByHost = sessionController.overlayHiddenByHost,
            sketchExpanded = controller.uiState.value.derived.sketchExpanded
        )
    }

    private fun resolveSourceDisplayId(): Int = window?.window?.decorView?.display?.displayId ?: Display.DEFAULT_DISPLAY

    private fun requestInsetsRefresh() {
        window?.window?.decorView?.requestLayout()
    }

    private fun isOverlayCurrentlyShowing(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && overlayHost?.isShowing == true

    private fun hideOverlayWindow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            overlayHost?.hide()
        }
    }

    private fun attachComposeOwnerToDecor() {
        window?.window?.decorView?.let { decor ->
            composeOwner.attachToView(decor)
        }
    }

    private fun refreshSettings() {
        val previous = settingsFlow.value
        val latest = preferences.load()
        syncSettingsIntoRuntime(previous, latest)
    }

    private fun applyLiveSettings(updated: DuoImeSettings) {
        if (isServiceDestroyed) return
        val previous = settingsFlow.value
        if (updated == previous) return
        syncSettingsIntoRuntime(previous, updated)
        if (!sessionController.isInputViewActive) return

        when (resolveLiveSettingsAction(previous, updated)) {
            LiveSettingsPlacementAction.SWAP_TOGGLED ->
                sessionController.onSwapScreenToggled(updated.swapToSameScreen)
            LiveSettingsPlacementAction.RELEVANT_ENVIRONMENT_CHANGED ->
                sessionController.onRelevantEnvironmentChanged()
            LiveSettingsPlacementAction.NONE -> Unit
        }
    }

    private fun syncSettingsIntoRuntime(previous: DuoImeSettings, updated: DuoImeSettings) {
        settingsFlow.value = updated
        cachedFeedbackOptions = updated.toFeedbackOptions()
        val updatedPrefs = updated.toKeyboardPrefs()
        if (updatedPrefs != previous.toKeyboardPrefs()) {
            controller.updatePrefs(updatedPrefs)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && updated.appLanguage != previous.appLanguage) {
            overlayHost?.updateAppLanguage(updated.appLanguage)
        }
        if (kotlin.math.abs(updated.heightFraction - previous.heightFraction) >= 0.0001f) {
            controller.updateHeightFraction(updated.heightFraction)
        }
        if (updated.engineBackend != previous.engineBackend) {
            reloadEngineBackend(updated)
        } else if (updated.customRimeSchemaId != previous.customRimeSchemaId) {
            controller.updateSchemaMappings(resolveModeSchemaIds(updated))
        }
    }

    private fun reloadEngineBackend(settings: DuoImeSettings) {
        val plan = engineSessionFactory.prepare(settings)
        controller.reloadEngine(
            engineFactory = plan.primaryFactory,
            fallbackEngineFactory = plan.fallbackFactory,
            modeSchemaIds = resolveModeSchemaIds(settings)
        )
    }

    private fun applyEditorInfo(info: EditorInfo?, restarting: Boolean = false) {
        val capabilities = EditorInfoMapper.resolveSinkCapabilities(info)
        inputSink.updateCapabilities(capabilities)
        val context = EditorInfoMapper.fromEditorInfo(info, userIncognito = false)
        currentEditorContext = if (info == null) null else context
        val canCommitImage = SketchMimeMatcher.acceptsImageMime(capabilities.imageMimeTypes) ||
            SketchMimeMatcher.acceptsImageMime(context.extension?.acceptImageMimes.orEmpty())
        canCommitSketchImageFlow.value = canCommitImage
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            overlayHost?.updateHostChrome(buildHostChrome(hasEligiblePeerDisplayFlow.value, canCommitImage))
        }
        controller.updateEditorContext(context, restarting = restarting)
    }

    private fun showImePicker() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        imm.showInputMethodPicker()
    }

    private fun openSettingsActivity() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { startActivity(intent) }
    }
}

@Suppress("LongParameterList")
private fun launchDuoImeStateCollectors(
    scope: CoroutineScope,
    controller: KeyboardController,
    engineSessionFactory: DuoImeEngineSessionFactory,
    clipboardStore: ClipboardHistoryStore,
    settingsFlow: MutableStateFlow<DuoImeSettings>,
    overlayHostProvider: () -> OverlayHost?
) {
    scope.launch {
        controller.uiState.collect { uiState ->
            engineSessionFactory.syncUiState(uiState)
        }
    }
    scope.launch {
        combine(
            clipboardStore.entries,
            settingsFlow.map { it.clipboardEnabled }.distinctUntilChanged()
        ) { entries, enabled -> entries to enabled }.collect { (entries, enabled) ->
            controller.updateClipboardState(entries, enabled)
        }
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        scope.launch {
            controller.uiState
                .map { it.heightFraction }
                .distinctUntilChanged()
                .collect { fraction ->
                    val host = overlayHostProvider()
                    if (host != null && host.isShowing) {
                        host.updateHeightFraction(fraction)
                    }
                }
        }
    }
}

@Suppress("LongParameterList")
private fun shouldAdvanceEditorSession(
    restarting: Boolean,
    oldIc: InputConnection?,
    newIc: InputConnection?,
    prevInfo: EditorInfo?,
    nextInfo: EditorInfo?
): Boolean = shouldAdvanceEditorSession(
    restarting = restarting,
    sameConnection = oldIc === newIc,
    prevFieldId = prevInfo?.fieldId,
    nextFieldId = nextInfo?.fieldId,
    prevPackageName = prevInfo?.packageName,
    nextPackageName = nextInfo?.packageName
)

@Suppress("LongParameterList")
internal fun shouldAdvanceEditorSession(
    restarting: Boolean,
    sameConnection: Boolean,
    prevFieldId: Int?,
    nextFieldId: Int?,
    prevPackageName: String?,
    nextPackageName: String?
): Boolean = !restarting || !sameConnection || prevFieldId != nextFieldId || prevPackageName != nextPackageName

@Suppress("LongParameterList")
private fun resolveInlineHeightAndDensity(
    dialog: Dialog?,
    configuration: Configuration,
    systemDensity: Density,
    displayMetrics: DisplayMetrics,
    heightFraction: Float,
    sketchExpanded: Boolean,
    sketchActive: Boolean
): Pair<androidx.compose.ui.unit.Dp, Float> {
    val (displayWidthPx, displayHeightPx) = resolveInlineDisplayBoundsPx(
        dialog = dialog,
        configuration = configuration,
        systemDensity = systemDensity.density,
        displayMetrics = displayMetrics
    )
    val physicalDensity = PhysicalDisplayMetrics.resolvePhysicalDensity(
        display = dialog?.window?.decorView?.display,
        displayMetrics = displayMetrics,
        currentWidthPx = displayWidthPx,
        currentHeightPx = displayHeightPx
    )
    val heightPx = DuoImePreferences.computeInlineKeyboardHeightPx(
        windowHeightPx = displayHeightPx,
        heightFraction = heightFraction,
        density = physicalDensity,
        expanded = sketchExpanded,
        sketchActive = sketchActive
    )
    return with(systemDensity) { heightPx.toDp() } to physicalDensity
}

@Suppress("LongParameterList")
private fun buildDuoImeHostChrome(
    hasEligiblePeerDisplay: Boolean,
    canCommitSketchImage: Boolean,
    onSwapScreen: () -> Unit,
    onSwitchIme: () -> Unit,
    onDismiss: () -> Unit,
    onOpenSettings: () -> Unit,
    sketchHelper: SketchImeSessionHelper
): HostChrome = HostChrome(
    onSwapScreen = if (hasEligiblePeerDisplay) onSwapScreen else null,
    onSwitchIme = onSwitchIme,
    onDismiss = onDismiss,
    canUseClipboard = true,
    onOpenSettings = onOpenSettings,
    onRequestSketchExport = sketchHelper::onRequestExport,
    onPasteSketchBackground = sketchHelper::onPasteBackground,
    onPickSketchBackground = sketchHelper::onPickBackground,
    canCommitSketchImage = canCommitSketchImage,
    allowSketchSendFallback = true
)

@Suppress("LongParameterList")
private fun buildDuoImePlacementSnapshot(
    context: Context,
    settings: DuoImeSettings,
    candidates: List<dev.duoime.core.policy.DisplayCandidate>,
    sourceDisplayId: Int,
    lastEditorInfo: EditorInfo?,
    overlayHiddenByHost: Boolean,
    sketchExpanded: Boolean
): PlacementEvaluationSnapshot {
    val hasOverlayPerm = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Settings.canDrawOverlays(context)
    val detectedPin = SystemImePinDetector.readSystemImePin(context.contentResolver)
    val effectivePin = SystemImePinDetector.resolveEffectivePin(detectedPin, settings.manualSystemImePin)
    val pkgName = lastEditorInfo?.packageName
    val isPassword = lastEditorInfo?.let {
        EditorInfoMapper.fromEditorInfo(it, userIncognito = false).isPassword
    } ?: false
    return PlacementEvaluationSnapshot(
        input = DisplayPlacementInput(
            displays = candidates,
            sourceDisplayId = sourceDisplayId,
            hasOverlayPermission = hasOverlayPerm,
            systemImePin = effectivePin,
            isPasswordField = isPassword,
            perAppInlineOverride = pkgName != null && pkgName in settings.perAppInlinePackages,
            swapToSameScreen = settings.swapToSameScreen,
            overlayHiddenByHost = overlayHiddenByHost,
            apiLevel = Build.VERSION.SDK_INT,
            heightFraction = if (sketchExpanded) {
                DisplayPlacementPolicy.MAX_HEIGHT_FRACTION
            } else {
                settings.heightFraction
            }
        ),
        themePreset = settings.themePreset
    )
}

/**
 * Resolves text for direct clipboard paste without modifying [ClipboardHistoryStore] or
 * `lastSeenClipSignature`: prefers the full non-empty live system clip (untruncated, since it is
 * not persisted to history) and falls back to the newest non-empty history entry by
 * [ClipboardEntry.updatedAtMillis] (rather than list head, where older pinned items appear first).
 */
internal fun resolveDirectPasteText(liveCandidate: ClipCandidate?, historyEntries: List<ClipboardEntry>): String? {
    val live = liveCandidate?.text?.takeIf { it.isNotEmpty() }
    if (live != null) return live
    return historyEntries
        .asSequence()
        .filter { it.text.isNotEmpty() }
        .maxByOrNull { it.updatedAtMillis }
        ?.text
}

private fun readDirectPasteFromSystemOrStore(context: Context, store: ClipboardHistoryStore): String? {
    val cm = runCatching {
        context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    }.getOrNull()
    return resolveDirectPasteText(readPrimaryClipCandidate(cm), store.entries.value)
}

private fun resolveInlineDisplayBoundsPx(
    dialog: Dialog?,
    configuration: Configuration,
    systemDensity: Float,
    displayMetrics: DisplayMetrics
): Pair<Int, Int> {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val bounds = runCatching { dialog?.window?.windowManager?.maximumWindowMetrics?.bounds }.getOrNull()
        if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
            return bounds.width() to bounds.height()
        }
    }
    val widthPx = displayMetrics.widthPixels.takeIf { it > 0 }
        ?: (configuration.screenWidthDp.toFloat() * systemDensity).toInt()
    val heightPx = displayMetrics.heightPixels.takeIf { it > 0 }
        ?: (configuration.screenHeightDp.toFloat() * systemDensity).toInt()
    return widthPx to heightPx
}

@RequiresApi(Build.VERSION_CODES.R)
private fun createOverlaySurfaceAdapter(host: OverlayHost, displayProvider: (Int) -> Display?): OverlaySurface =
    object : OverlaySurface {
        override val isShowing: Boolean
            get() = host.isShowing

        override val attachedDisplayId: Int
            get() = host.attachedDisplayId

        override fun isShowingOn(displayId: Int, heightFraction: Float, themePreset: DuoThemePreset): Boolean =
            host.isShowingOn(displayId, heightFraction, themePreset)

        override fun show(targetDisplayId: Int, heightFraction: Float, themePreset: DuoThemePreset): Boolean {
            val targetDisplay = displayProvider(targetDisplayId) ?: return false
            return host.show(targetDisplay, heightFraction, themePreset)
        }

        override fun hide() = host.hide()

        override fun detach() = host.detach()

        override fun resetVisibilityTracking() = host.resetVisibilityTracking()
    }

/**
 * Pure-JVM clipboard recording policy resolver enforcing active-input-view and live-`EditorContext`
 * gating (returns `null` when no input view or live `EditorInfo` is active so background listener
 * callbacks fail closed without mutating `lastSeenClipSignature`).
 */
internal fun resolveClipboardRecordingPolicy(
    isInputViewActive: Boolean,
    settings: DuoImeSettings,
    editorContext: EditorContext?
): ClipboardRecordingPolicy? {
    if (!isInputViewActive || editorContext == null) return null
    val constraints = editorContext.toInputConstraints()
    return ClipboardRecordingPolicy(
        recordingEnabled = settings.clipboardEnabled,
        isIncognito = settings.alwaysIncognito || constraints.noLearning || editorContext.incognito,
        isPasswordField = editorContext.isPassword || constraints.kind == FieldKind.PASSWORD
    )
}

/**
 * Pure-JVM hardware `KEYCODE_BACK` action priority: collapses expanded candidate grid, closes
 * quick drawer, closes secondary panels (such as `SKETCH`, `SYMBOL`, or `CLIPBOARD`), and finally
 * dismisses an active opposite-screen overlay.
 */
internal enum class BackKeyAction {
    COLLAPSE_CANDIDATES,
    CLOSE_DRAWER,
    CLOSE_PANEL,
    DISMISS_OVERLAY,
    PASS_THROUGH
}

@Suppress("LongParameterList")
internal fun resolveBackKeyAction(
    keyCode: Int,
    candidatesExpanded: Boolean,
    overlayShowing: Boolean,
    drawerOpen: Boolean = false,
    activePanel: KeyboardPanel = KeyboardPanel.PRIMARY,
    forcedPanel: KeyboardPanel? = null
): BackKeyAction {
    if (keyCode != KeyEvent.KEYCODE_BACK) return BackKeyAction.PASS_THROUGH
    val basePanel = forcedPanel ?: KeyboardPanel.PRIMARY
    return when {
        candidatesExpanded -> BackKeyAction.COLLAPSE_CANDIDATES
        drawerOpen -> BackKeyAction.CLOSE_DRAWER
        activePanel != basePanel -> BackKeyAction.CLOSE_PANEL
        overlayShowing -> BackKeyAction.DISMISS_OVERLAY
        else -> BackKeyAction.PASS_THROUGH
    }
}

/**
 * Pure-JVM hardware candidate paging resolver for handheld shoulder buttons (`L1`/`R1`) and
 * physical `PageUp`/`PageDown` keys: active ONLY while composing with a visible candidate bar
 * and only when a page exists in the requested direction (`hasPrevPage` / `hasNextPage`).
 */
@Suppress("LongParameterList")
internal fun resolveHardwareCandidatePageDirection(
    keyCode: Int,
    isComposing: Boolean,
    activePanel: KeyboardPanel,
    hasPrevPage: Boolean = true,
    hasNextPage: Boolean = true,
    sketchMode: SketchMode = SketchMode.HANDWRITING
): Boolean? {
    val suppressedPanel = activePanel == KeyboardPanel.SYMBOL ||
        activePanel == KeyboardPanel.CLIPBOARD ||
        (activePanel == KeyboardPanel.SKETCH && sketchMode == SketchMode.WHITEBOARD)
    if (!isComposing || suppressedPanel) return null
    return when (keyCode) {
        KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_PAGE_UP -> if (hasPrevPage) false else null
        KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_PAGE_DOWN -> if (hasNextPage) true else null
        else -> null
    }
}

@Suppress("LongParameterList")
@Composable
private fun InlineImeSurfaceBody(
    settings: DuoImeSettings,
    warnSystemImePin: Boolean,
    heightDp: androidx.compose.ui.unit.Dp,
    physicalDensity: Float,
    controller: KeyboardController,
    sink: InputSink,
    hostChrome: HostChrome,
    onOpenSettings: () -> Unit
) {
    val bgColor = settings.themePreset.toColorTokens().keyboardBackground
    ProvideLocalizedContext(settings.appLanguage) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(bgColor)
                .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.displayCutout))
        ) {
            if (warnSystemImePin) {
                SystemImePinBanner(
                    themePreset = settings.themePreset,
                    onClick = onOpenSettings
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(heightDp)
            ) {
                CompositionLocalProvider(
                    LocalDensity provides Density(density = physicalDensity, fontScale = 1f)
                ) {
                    DuoImeKeyboard(
                        controller = controller,
                        sink = sink,
                        chromePolicy = ChromePolicy.APP_DEFAULT.copy(themePreset = settings.themePreset),
                        hostChrome = hostChrome,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }
    }
}

@Composable
private fun SystemImePinBanner(themePreset: DuoThemePreset, onClick: () -> Unit) {
    val tokens = themePreset.toColorTokens()
    val indication = if (themePreset == DuoThemePreset.EINK) null else LocalIndication.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(tokens.warningBackground)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = indication,
                onClick = onClick
            )
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        BasicText(
            text = stringResource(R.string.pin_banner_text),
            maxLines = 2,
            style = TextStyle(
                color = tokens.warningText,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium
            )
        )
    }
}
