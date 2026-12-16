// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.ime

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InlineSuggestionsRequest
import android.view.inputmethod.InlineSuggestionsResponse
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
import dev.duoime.app.DuoImeAppRuntime
import dev.duoime.app.MainActivity
import dev.duoime.app.R
import dev.duoime.app.clipboard.ClipCandidate
import dev.duoime.app.clipboard.ClipboardHistoryStore
import dev.duoime.app.clipboard.ClipboardRecordingPolicy
import dev.duoime.app.clipboard.SystemClipboardMonitor
import dev.duoime.app.dualscreen.AuxiliaryDisplaySwapTracker
import dev.duoime.app.dualscreen.DisplayClassifier
import dev.duoime.app.dualscreen.DualScreenSessionController
import dev.duoime.app.dualscreen.OverlayHost
import dev.duoime.app.dualscreen.OverlaySurface
import dev.duoime.app.dualscreen.PhysicalDisplayMetrics
import dev.duoime.app.dualscreen.PlacementEvaluationSnapshot
import dev.duoime.app.dualscreen.SystemImePinDetector
import dev.duoime.app.settings.AppLanguage
import dev.duoime.app.settings.DuoImePreferences
import dev.duoime.app.settings.DuoImeSettings
import dev.duoime.app.settings.LiveSettingsPlacementAction
import dev.duoime.app.settings.ProvideLocalizedContext
import dev.duoime.app.settings.resolveLiveSettingsAction
import dev.duoime.core.engine.InputSink
import dev.duoime.core.model.ClipboardEntry
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.core.policy.DisplayPlacementInput
import dev.duoime.core.policy.DisplayPlacementPolicy
import dev.duoime.core.policy.PlacementDecision
import dev.duoime.core.policy.PlacementReason
import dev.duoime.core.protocol.ExtensionConfig
import dev.duoime.core.sketch.SketchMimeMatcher
import dev.duoime.core.sketch.SketchMode
import dev.duoime.core.voice.VoicePanelState
import dev.duoime.core.voice.VoiceUiAction
import dev.duoime.embed.ChromePolicy
import dev.duoime.embed.DuoImeKeyboard
import dev.duoime.embed.GamepadKeyDownDecision
import dev.duoime.embed.GamepadKeySessionTracker
import dev.duoime.embed.GamepadRoutingState
import dev.duoime.embed.HostChrome
import dev.duoime.embed.KeyboardController
import dev.duoime.embed.KeyboardHostCallbacks
import dev.duoime.embed.KeyboardUiState
import dev.duoime.embed.isJoystickMotionSource
import dev.duoime.runtime.DuoImePostureKeys
import dev.duoime.runtime.DuoImeRuntime
import dev.duoime.runtime.KeyboardSessionConfig
import dev.duoime.runtime.PostureSchemeCoordinator
import dev.duoime.runtime.input.HardwareKeyboardSessionTracker
import dev.duoime.runtime.settings.DuoThemePolicyResolver
import dev.duoime.runtime.voice.VoiceImeSessionHelper
import dev.duoime.runtime.voice.VoiceSessionCallbacks
import dev.duoime.ui.feedback.KeyFeedbackController
import dev.duoime.ui.feedback.KeyFeedbackOptions
import dev.duoime.ui.theme.DuoDynamicColorResolver
import dev.duoime.ui.theme.DuoResolvedTheme
import dev.duoime.ui.theme.DuoThemeCatalog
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
import kotlinx.coroutines.flow.StateFlow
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
    private val gamepadKeyTracker = GamepadKeySessionTracker()
    private val hardwareKeyTracker = HardwareKeyboardSessionTracker()
    private val auxiliarySwapTracker = AuxiliaryDisplaySwapTracker()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val engineExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "duoime-engine-actor").apply { isDaemon = true }
    }
    private val engineDispatcher = engineExecutor.asCoroutineDispatcher()
    private val composeOwner = ImeComposeOwner()
    private val settingsFlow = MutableStateFlow(DuoImeSettings())
    private val resolvedThemeFlow = MutableStateFlow(DuoThemeCatalog.resolveSkin(DuoThemeCatalog.SKIN_MIDNIGHT))
    private val decisionFlow = MutableStateFlow<PlacementDecision>(
        PlacementDecision.Inline(reason = PlacementReason.NO_ELIGIBLE_OPPOSITE_DISPLAY)
    )
    private val hasEligiblePeerDisplayFlow = MutableStateFlow(false)
    private val canCommitSketchImageFlow = MutableStateFlow(false)
    private val compactHardwareModeFlow = MutableStateFlow(false)

    private lateinit var runtime: DuoImeRuntime
    private lateinit var engineSessionFactory: DuoImeEngineSessionFactory
    private lateinit var controller: KeyboardController
    private lateinit var postureCoordinator: PostureSchemeCoordinator
    private lateinit var sessionController: DualScreenSessionController
    private lateinit var feedbackController: KeyFeedbackController
    private lateinit var clipboardStore: ClipboardHistoryStore
    private lateinit var clipboardMonitor: SystemClipboardMonitor
    private lateinit var sketchHelper: SketchImeSessionHelper
    private lateinit var voiceHelper: VoiceImeSessionHelper

    private var displayManager: DisplayManager? = null
    private var pinObserverHandle: AutoCloseable? = null
    private var prefsObserverHandle: AutoCloseable? = null
    private var hardKeyboardObserverHandle: AutoCloseable? = null
    private var overlayHost: OverlayHost? = null
    private var inlineAutofillCoordinator: InlineAutofillCoordinator? = null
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
    private var pendingOverlayInsetsRefresh: Boolean = false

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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            inlineAutofillCoordinator = InlineAutofillCoordinator()
        }
        runtime = DuoImeAppRuntime.get(applicationContext)
        val initialSettings = runtime.settingsStore.load()
        settingsFlow.value = initialSettings
        syncResolvedTheme(settings = initialSettings, configuration = resources.configuration)
        cachedFeedbackOptions = initialSettings.toFeedbackOptions()
        feedbackController = KeyFeedbackController(this)
        clipboardStore = runtime.clipboardStore
        clipboardMonitor = runtime.createClipboardMonitor { currentClipboardPolicy() }
        engineSessionFactory = runtime.engineSessionFactory
        val initialPostureKey = resolveCurrentStandalonePostureKey(isOverlay = false)
        controller = runtime.createKeyboardController(
            scope = serviceScope,
            sessionConfig = KeyboardSessionConfig(
                initialSettings = initialSettings,
                engineDispatcher = engineDispatcher,
                hostCallbacks = createHostCallbacks(),
                initialPostureKey = initialPostureKey
            )
        )
        postureCoordinator = runtime.createPostureCoordinator(
            controller = controller,
            initialPostureKey = initialPostureKey
        )
        sketchHelper = SketchImeSessionHelper(
            applicationContext, serviceScope, controller, { inputSink }, { resolvedThemeFlow.value.preset },
            { currentEditorContext }, { (lastEditorInfo ?: currentInputEditorInfo)?.packageName },
            ::currentEditorSessionToken, { isClipboardViewActive }
        ).also { it.start() }
        voiceHelper = runtime.createVoiceSessionHelper(
            scope = serviceScope,
            controller = controller,
            callbacks = VoiceSessionCallbacks(
                settingsProvider = { settingsFlow.value.copy(themePreset = resolvedThemeFlow.value.preset) },
                editorContextProvider = { currentEditorContext },
                currentEditorSessionProvider = ::currentEditorSessionToken,
                isInputViewActiveProvider = { isClipboardViewActive },
                s2tTransform = runtime.s2tTransform
            )
        ).also { it.start() }
        startStateCollectors()
        initDisplayAndPlacement(initialSettings)
        pinObserverHandle = SystemImePinDetector.observe(contentResolver, mainHandler) {
            sessionController.onRelevantEnvironmentChanged()
        }
        prefsObserverHandle = runtime.settingsStore.observe {
            mainHandler.post { applyLiveSettings(runtime.settingsStore.load()) }
        }
        refreshCompactHardwareMode()
        hardKeyboardObserverHandle = observeShowImeWithHardKeyboard(contentResolver, mainHandler) {
            refreshCompactHardwareMode()
            updateInputViewShown()
        }
    }

    private fun createHostCallbacks(): KeyboardHostCallbacks = createDuoImeHostCallbacks(
        feedbackController = feedbackController,
        feedbackOptionsProvider = ::effectiveFeedbackOptions,
        onSwapScreenRequested = ::handleSwapScreenRequested,
        onDismissRequested = ::handleDismissRequested,
        onSwitchImeRequested = ::showImePicker,
        onPrefsChanged = ::syncLocalSettingsFlowPrefs,
        shouldStartAsciiLatch = { committed -> shouldStartStandaloneAsciiLatch(committed, currentInputConnection) }
    )

    private fun initDisplayAndPlacement(initialSettings: DuoImeSettings) {
        displayManager = (getSystemService(DISPLAY_SERVICE) as? DisplayManager)?.also { dm ->
            dm.registerDisplayListener(displayListener, mainHandler)
        }
        val initialPeerEligible = refreshEligiblePeerDisplay()
        val overlaySurface = createDuoImeOverlaySurface(
            this, serviceScope, controller, overlaySinkProxy, buildHostChrome(initialPeerEligible),
            initialSettings.appLanguage, { overlayHost = it }, { id -> displayManager?.getDisplay(id) },
            { sessionController.onOverlayHiddenByHost() }
        )
        sessionController = createDuoImeSessionController(
            overlaySurface, ::buildPlacementEvaluationSnapshot, { overlayHost?.activeView },
            { inlineInputView }, feedbackController, controller, inlineSinkProxy, decisionFlow,
            ::syncStandalonePosture, ::requestInsetsRefresh
        )
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onEvaluateInputViewShown(): Boolean {
        if (super.onEvaluateInputViewShown()) return true
        val info = currentInputEditorInfo ?: lastEditorInfo
        return isPhysicalQwertyKeyboardActive(resources.configuration) &&
            isServiceEditableHardwareTarget(currentInputConnection != null, info, lastEditorInfo, currentEditorContext)
    }

    override fun onShowInputRequested(flags: Int, configChange: Boolean): Boolean {
        if (super.onShowInputRequested(flags, configChange)) return true
        return onEvaluateInputViewShown()
    }

    override fun onCreateInputView(): View {
        attachComposeOwnerToDecor()
        return createInlineComposeInputView(
            this, composeOwner, settingsFlow, resolvedThemeFlow, decisionFlow, controller,
            hasEligiblePeerDisplayFlow, canCommitSketchImageFlow, compactHardwareModeFlow,
            voiceHelper.state, inlineAutofillCoordinator, { window }, inlineSinkProxy,
            ::buildHostChrome, ::openSettingsActivity
        ).also { view ->
            inlineInputView = view
            feedbackController.attachFallbackView(view)
        }
    }

    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        val overlayActive = decisionFlow.value is PlacementDecision.Overlay && isOverlayCurrentlyShowing()
        if (overlayActive) {
            pendingOverlayInsetsRefresh = applyOverlayHiddenInsets(
                outInsets,
                window?.window?.decorView,
                pendingOverlayInsetsRefresh,
                ::requestInsetsRefresh
            )
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val deviceId = event?.deviceId ?: 0
        val repeatCount = event?.repeatCount ?: 0
        val uiState = controller.uiState.value
        val backHandled = handleDuoImeBackKeyDown(
            keyCode, deviceId, repeatCount, uiState, gamepadKeyTracker,
            if (::voiceHelper.isInitialized) voiceHelper else null,
            controller, isOverlayCurrentlyShowing(), ::handleDismissRequested
        )
        if (backHandled) {
            hardwareKeyTracker.cancelPendingShift()
            return true
        }
        val editable = isServiceEditableHardwareTarget(
            currentInputConnection != null,
            currentInputEditorInfo ?: lastEditorInfo,
            lastEditorInfo,
            currentEditorContext
        )
        if (event != null &&
            dispatchHardwareKeyDown(
                hardwareKeyTracker, controller, keyCode, event, uiState, editable,
                ::ensureInlineSinkAttachedIfNeeded, ::ensureHardwareInputViewShown
            )
        ) {
            return true
        }
        return dispatchDuoImeGamepadKeyDown(deviceId, keyCode, repeatCount, uiState, controller, gamepadKeyTracker) ||
            super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        val deviceId = event?.deviceId ?: 0
        val derived = controller.uiState.value.derived
        val hwHandled = event != null && dispatchHardwareKeyUp(
            hardwareKeyTracker, controller, keyCode, event, derived.canToggleLanguage, derived.effectiveLanguage,
            ::ensureInlineSinkAttachedIfNeeded, ::ensureHardwareInputViewShown
        )
        return hwHandled || gamepadKeyTracker.onKeyUp(deviceId, keyCode) || super.onKeyUp(keyCode, event)
    }

    override fun onGenericMotionEvent(event: MotionEvent?): Boolean {
        if (event != null && isJoystickMotionSource(event.source)) return false
        return super.onGenericMotionEvent(event)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    override fun onCreateInlineSuggestionsRequest(uiExtras: Bundle): InlineSuggestionsRequest? =
        inlineAutofillCoordinator?.createRequest(this, resolvedThemeFlow.value.preset)

    @RequiresApi(Build.VERSION_CODES.R)
    override fun onInlineSuggestionsResponse(response: InlineSuggestionsResponse): Boolean =
        inlineAutofillCoordinator?.onResponse(this, response) ?: false

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        val oldIc = activeEditorConnection
        val prevInfo = lastEditorInfo
        if (oldIc != null && oldIc !== currentInputConnection) {
            flushComposingOn(oldIc)
        }
        super.onStartInput(attribute, restarting)
        if (shouldAdvanceEditorSession(restarting, oldIc, currentInputConnection, prevInfo, attribute)) {
            editorSessionToken++
            gamepadKeyTracker.clear()
            hardwareKeyTracker.clear()
            if (::voiceHelper.isInitialized) voiceHelper.abortActiveSession(clearUndo = true)
            clearInlineAutofill()
        }
        activeEditorConnection = currentInputConnection
        lastEditorInfo = attribute
        refreshCompactHardwareMode()
        ensureInlineSinkAttachedIfNeeded()
        inputSink.onStartInput(
            initialSelStart = attribute?.initialSelStart ?: SelectionState.NO_COMPOSING,
            initialSelEnd = attribute?.initialSelEnd ?: SelectionState.NO_COMPOSING
        )
        applyEditorInfo(attribute, restarting = restarting)
        sessionController.onStartInput()
        if (isPhysicalQwertyKeyboardActive(resources.configuration)) {
            updateInputViewShown()
        }
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        pendingOverlayInsetsRefresh = false
        attachComposeOwnerToDecor()
        refreshSettings()
        refreshEligiblePeerDisplay()
        lastEditorInfo = info
        applyEditorInfo(info, restarting = restarting)
        recordRecentHostAppIfEligible(runtime, packageName, info, currentEditorContext, settingsFlow.value)
        isClipboardViewActive = true
        val clipboardPolicy = currentClipboardPolicy()
        if (clipboardPolicy != null) {
            clipboardMonitor.start()
            clipboardMonitor.syncCurrentPrimaryClip(clipboardPolicy)
        } else {
            clipboardMonitor.stop()
        }
        composeOwner.onResume()
        runtime.onInputSessionActive()
        sessionController.onStartInputView()
        sketchHelper.onInputViewActive()
        voiceHelper.onInputViewActive()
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
        val uiState = controller.uiState.value
        val outcome = inputSink.evaluateSelectionUpdate(
            isComposing = uiState.snapshot.isComposing,
            newSelStart = newSelStart,
            newSelEnd = newSelEnd,
            candidatesStart = candidatesStart,
            candidatesEnd = candidatesEnd
        )
        applyServiceSelectionOutcome(outcome, inputSink, controller)
        if (outcome.isExternalSelectionChange || outcome.shouldResetComposing) {
            hardwareKeyTracker.cancelPendingShift()
        }
        if (outcome.isExternalSelectionChange && ::voiceHelper.isInitialized) {
            voiceHelper.onSelectionExternallyChanged()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshCompactHardwareMode(newConfig)
        syncResolvedTheme(configuration = newConfig)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            overlayHost?.recomputeMetricsForConfigChange()
        }
        syncStandalonePosture(
            isOverlay = decisionFlow.value is PlacementDecision.Overlay,
            configuration = newConfig
        )
        sessionController.onRelevantEnvironmentChanged()
        updateInputViewShown()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        teardownVisibleInputView(sessionController::onFinishInputView)
        super.onFinishInputView(finishingInput)
    }

    override fun onWindowHidden() {
        teardownVisibleInputView(sessionController::onWindowHidden)
        super.onWindowHidden()
    }

    private fun teardownVisibleInputView(onSessionTeardown: () -> Unit) {
        gamepadKeyTracker.clear()
        hardwareKeyTracker.clear()
        if (::voiceHelper.isInitialized) voiceHelper.abortActiveSession(clearUndo = true)
        clearInlineAutofill()
        stopClipboardMonitoring()
        onSessionTeardown()
        feedbackController.onInputHidden()
        flushComposingOn()
        controller.reset()
        composeOwner.onPauseToCreated()
        runtime.onInputSessionIdle()
    }

    override fun onFinishInput() {
        editorSessionToken++
        gamepadKeyTracker.clear()
        hardwareKeyTracker.clear()
        if (::voiceHelper.isInitialized) voiceHelper.abortActiveSession(clearUndo = true)
        clearInlineAutofill()
        stopClipboardMonitoring()
        sessionController.onFinishInput()
        flushComposingOn()
        activeEditorConnection = null
        lastEditorInfo = null
        controller.reset()
        super.onFinishInput()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::voiceHelper.isInitialized) voiceHelper.onTrimMemory(level)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        if (::voiceHelper.isInitialized) voiceHelper.onLowMemory()
    }

    override fun onDestroy() {
        isServiceDestroyed = true
        clearInlineAutofill()
        inlineAutofillCoordinator = null
        stopClipboardMonitoring()
        inlineInputView = null
        teardownDuoImeService(
            sessionController, feedbackController, displayManager, displayListener,
            pinObserverHandle, prefsObserverHandle, runtime, controller,
            if (::sketchHelper.isInitialized) sketchHelper else null,
            if (::voiceHelper.isInitialized) voiceHelper else null,
            serviceScope, engineExecutor, composeOwner
        )
        pinObserverHandle = null
        prefsObserverHandle = null
        runCatching { hardKeyboardObserverHandle?.close() }
        hardKeyboardObserverHandle = null
        super.onDestroy()
    }

    private fun flushComposingOn(connection: InputConnection? = activeEditorConnection ?: currentInputConnection) {
        inputSink.finishComposingOnEditorSwitch(
            connection?.let { AndroidInputConnectionBridge(it, lastEditorInfo) }
        )
    }

    private var quickSoundPreviewStep: Int = 0
    private fun handleSwapScreenRequested() = handleDuoImeSwapScreenRequested(
        displayManager,
        settingsFlow.value.pairedPeerDisplayId,
        resolveSourceDisplayId(),
        auxiliarySwapTracker,
        sessionController,
        runtime.settingsStore::toggleSwapToSameScreen
    )
    private fun handleToggleHapticRequested() = toggleServiceHaptic(runtime, feedbackController, ::applyLiveSettings)
    private fun handleToggleSoundRequested() = toggleServiceSound(
        runtime,
        feedbackController,
        quickSoundPreviewStep++,
        ::voiceHelper.isInitialized && voiceHelper.isRecording,
        ::applyLiveSettings
    )

    private fun syncLocalSettingsFlowPrefs(updatedPrefs: KeyboardPrefs) {
        val current = settingsFlow.value
        if (current.toKeyboardPrefs() != updatedPrefs) {
            settingsFlow.value = current.withKeyboardPrefs(updatedPrefs)
        }
    }

    private fun resolveCurrentStandalonePostureKey(
        isOverlay: Boolean,
        configuration: Configuration = resources.configuration
    ): String {
        val dm = resources.displayMetrics
        return resolveStandalonePostureKey(
            isOverlay = isOverlay,
            orientation = configuration.orientation,
            widthPx = dm.widthPixels,
            heightPx = dm.heightPixels,
            isHardwareKeyboard = isPhysicalQwertyKeyboardActive(configuration)
        )
    }

    private fun refreshCompactHardwareMode(configuration: Configuration = resources.configuration) {
        compactHardwareModeFlow.value =
            isPhysicalQwertyKeyboardActive(configuration) && !readShowImeWithHardKeyboard(contentResolver)
    }

    private fun ensureInlineSinkAttachedIfNeeded() {
        if (!isOverlayCurrentlyShowing()) controller.attachSink(inlineSinkProxy)
    }

    private fun ensureHardwareInputViewShown() = requestHardwareInputViewShown()

    private fun syncStandalonePosture(isOverlay: Boolean, configuration: Configuration = resources.configuration) {
        if (!::postureCoordinator.isInitialized) return
        val postureKey = resolveCurrentStandalonePostureKey(isOverlay = isOverlay, configuration = configuration)
        postureCoordinator.onPostureChanged(postureKey)
    }

    private fun handleDismissRequested() {
        hideOverlayWindow()
        requestHideSelf(0)
    }

    private fun effectiveFeedbackOptions(): KeyFeedbackOptions =
        if (::voiceHelper.isInitialized && voiceHelper.isRecording) {
            cachedFeedbackOptions.copy(soundEnabled = false)
        } else {
            cachedFeedbackOptions
        }

    private fun buildHostChrome(
        hasEligiblePeerDisplay: Boolean,
        canCommitSketchImage: Boolean = canCommitSketchImageFlow.value,
        voiceState: VoicePanelState = voiceHelper.state.value,
        settings: DuoImeSettings = settingsFlow.value
    ): HostChrome = buildDuoImeHostChrome(
        hasEligiblePeerDisplay, canCommitSketchImage, ::handleSwapScreenRequested, ::showImePicker,
        ::handleDismissRequested, ::openSettingsActivity, sketchHelper, voiceState, voiceHelper::onUiAction,
        settings.hapticEnabled, ::handleToggleHapticRequested, settings.soundEnabled, ::handleToggleSoundRequested
    )

    private fun currentEditorSessionToken(): Long =
        if (currentInputConnection == null || editorSessionToken <= NO_EDITOR_SESSION) NO_EDITOR_SESSION else editorSessionToken

    private fun stopClipboardMonitoring() {
        isClipboardViewActive = false
        currentEditorContext = null
        clipboardMonitor.stop()
    }

    private fun currentClipboardPolicy(): ClipboardRecordingPolicy? =
        resolveClipboardRecordingPolicy(isClipboardViewActive, settingsFlow.value, currentEditorContext)

    private fun startStateCollectors() = launchDuoImeStateCollectors(
        serviceScope,
        controller,
        engineSessionFactory,
        clipboardStore,
        settingsFlow,
        voiceHelper.state,
        {
            overlayHost
        },
        { voiceState -> buildHostChrome(hasEligiblePeerDisplayFlow.value, canCommitSketchImageFlow.value, voiceState) }
    )

    private fun refreshEligiblePeerDisplay(): Boolean = refreshDuoImeEligiblePeerDisplay(
        displayManager,
        settingsFlow.value.pairedPeerDisplayId,
        resolveSourceDisplayId(),
        auxiliarySwapTracker,
        hasEligiblePeerDisplayFlow,
        ::updateOverlayChrome
    )

    private fun handleDisplayAddedOrRemoved(displayId: Int, removed: Boolean) {
        if (removed) auxiliarySwapTracker.clear()
        refreshEligiblePeerDisplay()
        if (removed) sessionController.onDisplayRemoved(displayId) else sessionController.onRelevantEnvironmentChanged()
    }

    private fun handleDisplayChanged(changedDisplayId: Int) {
        refreshEligiblePeerDisplay()
        if (!sessionController.isInputViewActive) return
        if (shouldReevaluateDuoImeDisplayChange(
                changedDisplayId,
                displayManager,
                lastDisplayActiveStates,
                lastSourceDisplayId,
                overlayHost,
                settingsFlow.value.pairedPeerDisplayId
            )
        ) {
            sessionController.onRelevantEnvironmentChanged()
        }
    }

    private fun buildPlacementEvaluationSnapshot(): PlacementEvaluationSnapshot {
        val settings = settingsFlow.value
        val rawDisplays = displayManager?.displays?.map(DisplayClassifier::fromAndroidDisplay).orEmpty()
        lastDisplayActiveStates = rawDisplays.associate { it.displayId to DisplayClassifier.isDisplayActive(it.state) }
        val candidates = DisplayClassifier.classifyDisplays(rawDisplays, settings.pairedPeerDisplayId)
        auxiliarySwapTracker.syncConnectedDisplays(candidates)
        val sourceDisplayId = resolveSourceDisplayId().also { lastSourceDisplayId = it }
        val eligiblePeer = DisplayClassifier.hasEligiblePeerDisplay(candidates, sourceDisplayId)
        hasEligiblePeerDisplayFlow.value = eligiblePeer
        updateOverlayChrome(eligiblePeer)
        return buildDuoImePlacementSnapshot(
            this, settings, resolvedThemeFlow.value.preset, candidates, sourceDisplayId, lastEditorInfo,
            sessionController.overlayHiddenByHost, controller.uiState.value.derived.sketchExpanded,
            auxiliarySwapTracker.isSwapped(sourceDisplayId)
        )
    }

    private fun updateOverlayChrome(
        hasEligiblePeerDisplay: Boolean,
        canCommitSketchImage: Boolean = canCommitSketchImageFlow.value
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            overlayHost?.updateHostChrome(buildHostChrome(hasEligiblePeerDisplay, canCommitSketchImage))
        }
    }

    private fun resolveSourceDisplayId(): Int = window?.window?.decorView?.display?.displayId ?: Display.DEFAULT_DISPLAY

    private fun requestInsetsRefresh() {
        window?.window?.decorView?.requestLayout()
    }

    private fun isOverlayCurrentlyShowing(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && overlayHost?.isShowing == true

    private fun hideOverlayWindow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) overlayHost?.hide()
    }

    private fun clearInlineAutofill() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) inlineAutofillCoordinator?.clear()
    }

    private fun attachComposeOwnerToDecor() {
        window?.window?.decorView?.let(composeOwner::attachToView)
    }

    private fun refreshSettings() = syncSettingsIntoRuntime(settingsFlow.value, runtime.settingsStore.load())

    private fun applyLiveSettings(updated: DuoImeSettings) {
        if (isServiceDestroyed) return
        val previous = settingsFlow.value
        if (updated == previous) return
        syncSettingsIntoRuntime(previous, updated)
        if (!sessionController.isInputViewActive) return
        when (resolveLiveSettingsAction(previous, updated)) {
            LiveSettingsPlacementAction.SWAP_TOGGLED -> sessionController.onSwapScreenToggled(updated.swapToSameScreen)
            LiveSettingsPlacementAction.RELEVANT_ENVIRONMENT_CHANGED -> sessionController.onRelevantEnvironmentChanged()
            LiveSettingsPlacementAction.NONE -> Unit
        }
    }

    private fun syncSettingsIntoRuntime(previous: DuoImeSettings, updated: DuoImeSettings) {
        settingsFlow.value = updated
        syncResolvedTheme(settings = updated)
        cachedFeedbackOptions = updated.toFeedbackOptions()
        applySettingsToDuoImeRuntime(
            previous = previous,
            updated = updated,
            controller = controller,
            overlayHost = overlayHost,
            onReloadEngine = ::reloadEngineBackend,
            onVoiceSettingsUpdated = { if (::voiceHelper.isInitialized) voiceHelper.onSettingsUpdated() }
        )
    }

    private fun syncResolvedTheme(
        settings: DuoImeSettings = settingsFlow.value,
        configuration: Configuration = resources.configuration
    ) {
        val pkg = (lastEditorInfo ?: currentInputEditorInfo)?.packageName
        val resolved = resolveServiceEffectiveTheme(this, settings, configuration, pkg, currentEditorContext)
        resolvedThemeFlow.value = resolved
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) overlayHost?.updateResolvedTheme(resolved)
    }

    private fun reloadEngineBackend(settings: DuoImeSettings) = runtime.reloadEngine(controller, settings)

    private fun applyEditorInfo(info: EditorInfo?, restarting: Boolean = false) {
        val capabilities = EditorInfoMapper.resolveSinkCapabilities(info)
        inputSink.updateCapabilities(capabilities)
        val context = EditorInfoMapper.fromEditorInfo(info, userIncognito = false)
        currentEditorContext = if (info == null) null else context
        syncResolvedTheme()
        val canCommitImage = SketchMimeMatcher.acceptsImageMime(capabilities.imageMimeTypes) ||
            SketchMimeMatcher.acceptsImageMime(context.extension?.acceptImageMimes.orEmpty())
        canCommitSketchImageFlow.value = canCommitImage
        updateOverlayChrome(hasEligiblePeerDisplayFlow.value, canCommitImage)
        controller.updateEditorContext(context, restarting = restarting)
        acknowledgeHostAccessoryBar(currentInputConnection, context.extension)
        if (::voiceHelper.isInitialized) voiceHelper.onEditorContextUpdated()
    }

    private fun showImePicker() {
        (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)?.showInputMethodPicker()
    }

    private fun openSettingsActivity() {
        runCatching { startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }
}

@Suppress("LongParameterList")
private fun handleDuoImeSwapScreenRequested(
    displayManager: DisplayManager?,
    pairedPeerDisplayId: Int?,
    sourceDisplayId: Int,
    auxiliarySwapTracker: AuxiliaryDisplaySwapTracker,
    sessionController: DualScreenSessionController,
    toggleBuiltInSwap: () -> Unit
) {
    val rawDisplays = displayManager?.displays?.map(DisplayClassifier::fromAndroidDisplay).orEmpty()
    val candidates = DisplayClassifier.classifyDisplays(rawDisplays, pairedPeerDisplayId)
    if (DisplayPlacementPolicy.isBuiltInDualTopology(candidates, sourceDisplayId)) {
        toggleBuiltInSwap()
    } else {
        auxiliarySwapTracker.toggle(sourceDisplayId)
        if (sessionController.isInputViewActive) {
            sessionController.onAuxiliarySwapToggled()
        }
    }
}

@Suppress("LongParameterList")
private fun refreshDuoImeEligiblePeerDisplay(
    displayManager: DisplayManager?,
    pairedPeerDisplayId: Int?,
    sourceDisplayId: Int,
    auxiliarySwapTracker: AuxiliaryDisplaySwapTracker,
    hasEligiblePeerDisplayFlow: MutableStateFlow<Boolean>,
    updateOverlayChrome: (Boolean) -> Unit
): Boolean {
    val rawDisplays = displayManager?.displays?.map(DisplayClassifier::fromAndroidDisplay).orEmpty()
    val candidates = DisplayClassifier.classifyDisplays(rawDisplays, pairedPeerDisplayId)
    auxiliarySwapTracker.syncConnectedDisplays(candidates)
    val eligible = DisplayClassifier.hasEligiblePeerDisplay(
        candidates = candidates,
        sourceDisplayId = sourceDisplayId
    )
    hasEligiblePeerDisplayFlow.value = eligible
    updateOverlayChrome(eligible)
    return eligible
}

@Suppress("LongParameterList")
private fun createDuoImeSessionController(
    overlaySurface: OverlaySurface?,
    evaluatePlacementInput: () -> PlacementEvaluationSnapshot,
    overlayActiveViewProvider: () -> View?,
    inlineViewProvider: () -> View?,
    feedbackController: KeyFeedbackController,
    controller: KeyboardController,
    inlineSinkProxy: InputSink,
    decisionFlow: MutableStateFlow<PlacementDecision>,
    syncPosture: (Boolean) -> Unit,
    requestInsetsRefresh: () -> Unit
): DualScreenSessionController = DualScreenSessionController(
    overlaySurface = overlaySurface,
    evaluatePlacementInput = evaluatePlacementInput,
    onOverlayApplied = { decision ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            feedbackController.attachFallbackView(overlayActiveViewProvider())
        }
        decisionFlow.value = decision
        controller.updateOverlayMode(true)
        syncPosture(true)
        requestInsetsRefresh()
    },
    onInlineApplied = { inlineDecision ->
        feedbackController.attachFallbackView(inlineViewProvider())
        controller.attachSink(inlineSinkProxy)
        decisionFlow.value = inlineDecision
        controller.updateOverlayMode(false)
        syncPosture(false)
        requestInsetsRefresh()
    }
)

@Suppress("LongParameterList")
private fun createInlineComposeInputView(
    context: Context,
    composeOwner: ImeComposeOwner,
    settingsFlow: StateFlow<DuoImeSettings>,
    resolvedThemeFlow: StateFlow<DuoResolvedTheme>,
    decisionFlow: StateFlow<PlacementDecision>,
    controller: KeyboardController,
    hasEligiblePeerDisplayFlow: StateFlow<Boolean>,
    canCommitSketchImageFlow: StateFlow<Boolean>,
    compactHardwareModeFlow: StateFlow<Boolean>,
    voiceStateFlow: StateFlow<VoicePanelState>,
    inlineAutofillCoordinator: InlineAutofillCoordinator?,
    dialogProvider: () -> Dialog?,
    sink: InputSink,
    hostChromeProvider: (Boolean, Boolean, VoicePanelState, DuoImeSettings) -> HostChrome,
    onOpenSettings: () -> Unit
): View = ComposeView(context).apply {
    setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool)
    composeOwner.attachToView(this)
    setContent {
        RenderInlineImeContainer(
            settingsFlow = settingsFlow,
            resolvedThemeFlow = resolvedThemeFlow,
            decisionFlow = decisionFlow,
            controller = controller,
            hasEligiblePeerDisplayFlow = hasEligiblePeerDisplayFlow,
            canCommitSketchImageFlow = canCommitSketchImageFlow,
            compactHardwareModeFlow = compactHardwareModeFlow,
            voiceStateFlow = voiceStateFlow,
            inlineAutofillCoordinator = inlineAutofillCoordinator,
            dialogProvider = dialogProvider,
            sink = sink,
            hostChromeProvider = hostChromeProvider,
            onOpenSettings = onOpenSettings
        )
    }
}

private fun applyOverlayHiddenInsets(
    outInsets: InputMethodService.Insets,
    decorView: View?,
    pendingRefresh: Boolean,
    requestRefresh: () -> Unit
): Boolean {
    val decorHeight = decorView?.height ?: 0
    outInsets.contentTopInsets = decorHeight
    outInsets.visibleTopInsets = decorHeight
    outInsets.touchableInsets = InputMethodService.Insets.TOUCHABLE_INSETS_REGION
    outInsets.touchableRegion.setEmpty()
    if (decorHeight > 0) return false
    if (!pendingRefresh) {
        decorView?.post { requestRefresh() }
        return true
    }
    return true
}

@Suppress("LongParameterList")
private fun handleDuoImeBackKeyDown(
    keyCode: Int,
    deviceId: Int,
    repeatCount: Int,
    uiState: KeyboardUiState,
    gamepadKeyTracker: GamepadKeySessionTracker,
    voiceHelper: VoiceImeSessionHelper?,
    controller: KeyboardController,
    overlayShowing: Boolean,
    onDismissOverlay: () -> Unit
): Boolean {
    if (repeatCount > 0) {
        return keyCode == KeyEvent.KEYCODE_BACK && gamepadKeyTracker.isConsumed(deviceId, keyCode)
    }
    if (keyCode == KeyEvent.KEYCODE_BACK && voiceHelper != null && voiceHelper.state.value.isBusy) {
        voiceHelper.abortActiveSession(clearUndo = false)
        gamepadKeyTracker.recordExternalConsumed(deviceId, keyCode)
        return true
    }
    val backAction = resolveBackKeyAction(
        keyCode = keyCode,
        candidatesExpanded = uiState.derived.candidatesExpanded,
        overlayShowing = overlayShowing,
        drawerOpen = uiState.derived.drawerOpen,
        activePanel = uiState.derived.panel,
        forcedPanel = uiState.constraints.forcedPanel
    )
    when (backAction) {
        BackKeyAction.COLLAPSE_CANDIDATES -> controller.collapseCandidates()
        BackKeyAction.CLOSE_DRAWER -> controller.toggleDrawer()
        BackKeyAction.CLOSE_PANEL -> controller.closePanel()
        BackKeyAction.DISMISS_OVERLAY -> onDismissOverlay()
        BackKeyAction.PASS_THROUGH -> return false
    }
    gamepadKeyTracker.recordExternalConsumed(deviceId, keyCode)
    return true
}

@Suppress("LongParameterList")
private fun dispatchDuoImeGamepadKeyDown(
    deviceId: Int,
    keyCode: Int,
    repeatCount: Int,
    uiState: KeyboardUiState,
    controller: KeyboardController,
    gamepadKeyTracker: GamepadKeySessionTracker
): Boolean {
    val routing = GamepadRoutingState(
        isSelectionActive = uiState.isSelectionActive,
        keymap = controller.gamepadKeymap,
        passthrough = uiState.editorContext.extension?.gamepadPassthrough == true
    )
    return when (val decision = gamepadKeyTracker.onKeyDown(deviceId, keyCode, repeatCount, routing)) {
        is GamepadKeyDownDecision.DispatchNav -> true.also { controller.dispatchNav(decision.action) }
        GamepadKeyDownDecision.ConsumedNoOp -> true
        GamepadKeyDownDecision.PassThrough -> false
    }
}

private fun acknowledgeHostAccessoryBar(ic: InputConnection?, extension: ExtensionConfig?) {
    if (extension?.accessoryButtons?.isNotEmpty() != true) return
    ic?.performPrivateCommand(
        "dev.duoime.ext.v1.ack",
        Bundle().apply {
            putInt("version", ExtensionConfig.SUPPORTED_SCHEMA_VERSION)
            putBoolean("accessoryBarActive", true)
        }
    )
}

private fun resolveServiceEffectiveTheme(
    context: Context,
    settings: DuoImeSettings,
    configuration: Configuration,
    hostPackageName: String?,
    editorContext: EditorContext?
): DuoResolvedTheme {
    val systemIsDark = (configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
        Configuration.UI_MODE_NIGHT_YES
    return DuoThemePolicyResolver.resolveEffectiveTheme(
        settings = settings,
        systemIsDark = systemIsDark,
        hostPackageName = hostPackageName,
        hostThemeHint = editorContext?.extension?.theme,
        dynamicColorsProvider = { isDark -> DuoDynamicColorResolver.resolveColors(context, isDark) }
    )
}

private fun recordRecentHostAppIfEligible(
    runtime: DuoImeRuntime,
    selfPackageName: String,
    info: EditorInfo?,
    editorContext: EditorContext?,
    settings: DuoImeSettings
) {
    val hostPkg = info?.packageName?.trim().orEmpty()
    val isIncognito = editorContext?.incognito == true || settings.alwaysIncognito
    if (hostPkg.isNotEmpty() && hostPkg != selfPackageName && !isIncognito) {
        runtime.settingsStore.recordRecentHostPackage(hostPkg)
    }
}

@Suppress("LongParameterList")
private fun createDuoImeHostCallbacks(
    feedbackController: KeyFeedbackController,
    feedbackOptionsProvider: () -> KeyFeedbackOptions,
    onSwapScreenRequested: () -> Unit,
    onDismissRequested: () -> Unit,
    onSwitchImeRequested: () -> Unit,
    onPrefsChanged: (KeyboardPrefs) -> Unit,
    shouldStartAsciiLatch: (String) -> Boolean
): KeyboardHostCallbacks = KeyboardHostCallbacks(
    onSwapScreenRequested = onSwapScreenRequested,
    onDismissRequested = onDismissRequested,
    onSwitchImeRequested = onSwitchImeRequested,
    onPrefsChanged = onPrefsChanged,
    shouldStartAsciiLatch = shouldStartAsciiLatch,
    onFeedbackKey = { key -> feedbackController.onKeyPress(key, feedbackOptionsProvider()) },
    onRepeatFeedbackKey = { key -> feedbackController.onKeyRepeat(key, feedbackOptionsProvider()) },
    onFlickArmed = { key -> feedbackController.onFlickArmed(key, feedbackOptionsProvider()) }
)

internal fun resolveStandalonePostureKey(
    isOverlay: Boolean,
    orientation: Int,
    widthPx: Int = 0,
    heightPx: Int = 0,
    isHardwareKeyboard: Boolean = false
): String = DuoImePostureKeys.resolve(
    isOverlay = isOverlay,
    isPortrait = when (orientation) {
        Configuration.ORIENTATION_PORTRAIT -> true
        Configuration.ORIENTATION_LANDSCAPE -> false
        else -> heightPx <= 0 || widthPx <= 0 || heightPx >= widthPx
    },
    isHardwareKeyboard = isHardwareKeyboard
)

@Suppress("LongParameterList")
private fun shouldReevaluateDuoImeDisplayChange(
    changedDisplayId: Int,
    displayManager: DisplayManager?,
    lastActiveStates: Map<Int, Boolean>,
    lastSourceDisplayId: Int,
    overlayHost: OverlayHost?,
    pairedPeerDisplayId: Int?
): Boolean {
    val currentActiveStates = displayManager?.displays
        ?.associate { it.displayId to DisplayClassifier.isDisplayActive(it.state) }
        .orEmpty()
    val attachedId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        overlayHost?.attachedDisplayId ?: Display.INVALID_DISPLAY
    } else {
        Display.INVALID_DISPLAY
    }
    return DisplayClassifier.shouldReevaluateOnDisplayChange(
        changedDisplayId = changedDisplayId,
        sourceDisplayId = lastSourceDisplayId,
        attachedOverlayDisplayId = attachedId,
        pairedPeerDisplayId = pairedPeerDisplayId,
        activeStateChanged = currentActiveStates != lastActiveStates
    )
}

@Suppress("LongParameterList")
private fun applySettingsToDuoImeRuntime(
    previous: DuoImeSettings,
    updated: DuoImeSettings,
    controller: KeyboardController,
    overlayHost: OverlayHost?,
    onReloadEngine: (DuoImeSettings) -> Unit,
    onVoiceSettingsUpdated: () -> Unit
) {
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
        onReloadEngine(updated)
    } else if (updated.customRimeSchemaId != previous.customRimeSchemaId) {
        controller.updateSchemaMappings(resolveModeSchemaIds(updated))
    }
    onVoiceSettingsUpdated()
}

@Suppress("LongParameterList")
private fun createDuoImeOverlaySurface(
    serviceContext: Context,
    scope: CoroutineScope,
    controller: KeyboardController,
    inputSink: InputSink,
    initialHostChrome: HostChrome,
    initialAppLanguage: AppLanguage,
    onHostCreated: (OverlayHost) -> Unit,
    displayProvider: (Int) -> Display?,
    onOverlayHiddenByHost: () -> Unit
): OverlaySurface? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
    OverlayHost(
        serviceContext = serviceContext,
        scope = scope,
        controller = controller,
        inputSink = inputSink,
        initialHostChrome = initialHostChrome,
        initialAppLanguage = initialAppLanguage,
        onOverlayHiddenByHost = onOverlayHiddenByHost
    ).also(onHostCreated).let { host ->
        createOverlaySurfaceAdapter(host, displayProvider)
    }
} else {
    null
}

@Suppress("LongParameterList")
private fun launchDuoImeStateCollectors(
    scope: CoroutineScope,
    controller: KeyboardController,
    engineSessionFactory: DuoImeEngineSessionFactory,
    clipboardStore: ClipboardHistoryStore,
    settingsFlow: MutableStateFlow<DuoImeSettings>,
    voiceStateFlow: StateFlow<VoicePanelState>,
    overlayHostProvider: () -> OverlayHost?,
    overlayHostChromeProvider: (VoicePanelState) -> HostChrome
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
        scope.launch {
            combine(
                voiceStateFlow,
                settingsFlow.map { it.hapticEnabled to it.soundEnabled }.distinctUntilChanged()
            ) { voiceState, _ -> voiceState }.collect { voiceState ->
                overlayHostProvider()?.updateHostChrome(overlayHostChromeProvider(voiceState))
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
private fun teardownDuoImeService(
    sessionController: DualScreenSessionController,
    feedbackController: KeyFeedbackController,
    displayManager: DisplayManager?,
    displayListener: DisplayManager.DisplayListener,
    pinObserverHandle: AutoCloseable?,
    prefsObserverHandle: AutoCloseable?,
    runtime: DuoImeRuntime,
    controller: KeyboardController,
    sketchHelper: SketchImeSessionHelper?,
    voiceHelper: VoiceImeSessionHelper?,
    serviceScope: CoroutineScope,
    engineExecutor: ExecutorService,
    composeOwner: ImeComposeOwner
) {
    sessionController.onDestroy()
    feedbackController.release()
    displayManager?.unregisterDisplayListener(displayListener)
    runCatching { pinObserverHandle?.close() }
    runCatching { prefsObserverHandle?.close() }
    runtime.detachController(controller, resetEngineStatus = true)
    sketchHelper?.onDestroy()
    if (voiceHelper != null) {
        runtime.detachVoiceHelper(voiceHelper)
        voiceHelper.onDestroy()
    }
    controller.close()
    serviceScope.coroutineContext[Job]?.invokeOnCompletion { engineExecutor.shutdown() }
    serviceScope.cancel()
    composeOwner.onDestroy()
}

private fun toggleServiceHaptic(
    runtime: DuoImeRuntime,
    feedbackController: KeyFeedbackController,
    onApplied: (DuoImeSettings) -> Unit
) {
    val updated = runtime.settingsStore.toggleHapticEnabled()
    onApplied(updated)
    if (updated.hapticEnabled) {
        feedbackController.previewHapticStrength(updated.hapticStrength)
    }
}

private fun toggleServiceSound(
    runtime: DuoImeRuntime,
    feedbackController: KeyFeedbackController,
    previewStep: Int,
    suppressSoundPreview: Boolean,
    onApplied: (DuoImeSettings) -> Unit
) {
    val updated = runtime.settingsStore.toggleSoundEnabled()
    onApplied(updated)
    if (updated.soundEnabled && !suppressSoundPreview) {
        feedbackController.playPreview(
            style = updated.soundStyle,
            volume = updated.soundVolume,
            previewStep = previewStep,
            followSystemRingerMode = updated.followSystemRingerMode
        )
    }
}

@Suppress("LongParameterList")
private fun buildDuoImeHostChrome(
    hasEligiblePeerDisplay: Boolean,
    canCommitSketchImage: Boolean,
    onSwapScreen: () -> Unit,
    onSwitchIme: () -> Unit,
    onDismiss: () -> Unit,
    onOpenSettings: () -> Unit,
    sketchHelper: SketchImeSessionHelper,
    voiceState: VoicePanelState,
    onVoiceEvent: (VoiceUiAction) -> Unit,
    hapticEnabled: Boolean,
    onToggleHaptic: () -> Unit,
    soundEnabled: Boolean,
    onToggleSound: () -> Unit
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
    allowSketchSendFallback = true,
    voiceState = voiceState,
    onVoiceEvent = onVoiceEvent,
    hapticEnabled = hapticEnabled,
    onToggleHaptic = onToggleHaptic,
    soundEnabled = soundEnabled,
    onToggleSound = onToggleSound
)

@Suppress("LongParameterList")
private fun buildDuoImePlacementSnapshot(
    context: Context,
    settings: DuoImeSettings,
    themePreset: DuoThemePreset,
    candidates: List<dev.duoime.core.policy.DisplayCandidate>,
    sourceDisplayId: Int,
    lastEditorInfo: EditorInfo?,
    overlayHiddenByHost: Boolean,
    sketchExpanded: Boolean,
    auxiliarySessionSwapped: Boolean
): PlacementEvaluationSnapshot {
    val hasOverlayPerm = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Settings.canDrawOverlays(context)
    val detectedPin = SystemImePinDetector.readSystemImePin(context.contentResolver)
    val effectivePin = SystemImePinDetector.resolveEffectivePin(detectedPin, settings.manualSystemImePin)
    val pkgName = lastEditorInfo?.packageName
    return PlacementEvaluationSnapshot(
        input = DisplayPlacementInput(
            displays = candidates,
            sourceDisplayId = sourceDisplayId,
            hasOverlayPermission = hasOverlayPerm,
            systemImePin = effectivePin,
            perAppInlineOverride = pkgName != null && pkgName in settings.perAppInlinePackages,
            swapToSameScreen = settings.swapToSameScreen,
            overlayHiddenByHost = overlayHiddenByHost,
            apiLevel = Build.VERSION.SDK_INT,
            heightFraction = if (sketchExpanded) {
                DisplayPlacementPolicy.MAX_HEIGHT_FRACTION
            } else {
                settings.heightFraction
            },
            auxiliarySessionSwapped = auxiliarySessionSwapped
        ),
        themePreset = themePreset
    )
}

internal fun resolveDirectPasteText(liveCandidate: ClipCandidate?, historyEntries: List<ClipboardEntry>): String? =
    ClipboardHistoryStore.resolveDirectPasteText(liveCandidate, historyEntries)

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

internal fun resolveClipboardRecordingPolicy(
    isInputViewActive: Boolean,
    settings: DuoImeSettings,
    editorContext: EditorContext?
): ClipboardRecordingPolicy? = dev.duoime.runtime.clipboard.resolveClipboardRecordingPolicy(
    isInputViewActive = isInputViewActive,
    settings = settings,
    editorContext = editorContext
)

internal typealias BackKeyAction = dev.duoime.runtime.input.BackKeyAction

@Suppress("LongParameterList")
internal fun resolveBackKeyAction(
    keyCode: Int,
    candidatesExpanded: Boolean,
    overlayShowing: Boolean,
    drawerOpen: Boolean = false,
    activePanel: KeyboardPanel = KeyboardPanel.PRIMARY,
    forcedPanel: KeyboardPanel? = null
): BackKeyAction = dev.duoime.runtime.input.HardwareKeyResolver.resolveBackKeyAction(
    keyCode = keyCode,
    state = dev.duoime.runtime.input.HardwareBackKeyState(
        candidatesExpanded = candidatesExpanded,
        overlayShowing = overlayShowing,
        drawerOpen = drawerOpen,
        activePanel = activePanel,
        forcedPanel = forcedPanel
    )
)

@Suppress("LongParameterList")
internal fun resolveHardwareCandidatePageDirection(
    keyCode: Int,
    isComposing: Boolean,
    activePanel: KeyboardPanel,
    hasPrevPage: Boolean = true,
    hasNextPage: Boolean = true,
    sketchMode: SketchMode = SketchMode.HANDWRITING
): Boolean? = dev.duoime.runtime.input.HardwareKeyResolver.resolveCandidatePageDirection(
    keyCode = keyCode,
    state = dev.duoime.runtime.input.HardwareCandidatePagingState(
        isComposing = isComposing,
        activePanel = activePanel,
        hasPrevPage = hasPrevPage,
        hasNextPage = hasNextPage,
        sketchMode = sketchMode
    )
)

@Suppress("LongParameterList")
@Composable
private fun RenderInlineImeContainer(
    settingsFlow: StateFlow<DuoImeSettings>,
    resolvedThemeFlow: StateFlow<DuoResolvedTheme>,
    decisionFlow: StateFlow<PlacementDecision>,
    controller: KeyboardController,
    hasEligiblePeerDisplayFlow: StateFlow<Boolean>,
    canCommitSketchImageFlow: StateFlow<Boolean>,
    compactHardwareModeFlow: StateFlow<Boolean>,
    voiceStateFlow: StateFlow<VoicePanelState>,
    inlineAutofillCoordinator: InlineAutofillCoordinator?,
    dialogProvider: () -> Dialog?,
    sink: InputSink,
    hostChromeProvider: (Boolean, Boolean, VoicePanelState, DuoImeSettings) -> HostChrome,
    onOpenSettings: () -> Unit
) {
    val settings by settingsFlow.collectAsState()
    val resolvedTheme by resolvedThemeFlow.collectAsState()
    val decision by decisionFlow.collectAsState()
    val keyboardState by controller.uiState.collectAsState()
    val hasEligiblePeerDisplay by hasEligiblePeerDisplayFlow.collectAsState()
    val canCommitSketchImage by canCommitSketchImageFlow.collectAsState()
    val compactHardwareMode by compactHardwareModeFlow.collectAsState()
    val voiceState by voiceStateFlow.collectAsState()
    val inlineAutofillSlot = rememberInlineAutofillSlot(
        coordinator = inlineAutofillCoordinator,
        themePreset = resolvedTheme.preset,
        isComposing = keyboardState.snapshot.isComposing,
        drawerOpen = keyboardState.derived.drawerOpen,
        activePanel = keyboardState.derived.panel
    )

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
        dialog = dialogProvider(),
        configuration = LocalConfiguration.current,
        systemDensity = LocalDensity.current,
        displayMetrics = displayMetrics,
        heightFraction = keyboardState.heightFraction,
        sketchExpanded = keyboardState.derived.sketchExpanded,
        sketchActive = keyboardState.derived.panel == KeyboardPanel.SKETCH
    )
    val compactCollapsed = compactHardwareMode && !shouldExpandCompactHardwareBody(keyboardState)
    InlineImeSurfaceBody(
        settings = settings,
        resolvedTheme = resolvedTheme,
        warnSystemImePin = decision.warnSystemImePin,
        inlineAutofillSlot = inlineAutofillSlot,
        heightDp = heightDp,
        physicalDensity = physicalDensity,
        compactHardwareStrip = compactHardwareMode,
        compactCollapsed = compactCollapsed,
        controller = controller,
        sink = sink,
        hostChrome = hostChromeProvider(hasEligiblePeerDisplay, canCommitSketchImage, voiceState, settings),
        onOpenSettings = onOpenSettings
    )
}

@Composable
private fun rememberInlineAutofillSlot(
    coordinator: InlineAutofillCoordinator?,
    themePreset: DuoThemePreset,
    isComposing: Boolean,
    drawerOpen: Boolean,
    activePanel: KeyboardPanel
): (@Composable () -> Unit)? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || coordinator == null) return null
    val autofillViews by coordinator.suggestionsFlow.collectAsState()
    if (!InlineAutofillPolicy.shouldShowStrip(
            hasItems = autofillViews.isNotEmpty(),
            isOverlayMode = false,
            isComposing = isComposing,
            drawerOpen = drawerOpen,
            activePanel = activePanel
        )
    ) {
        return null
    }
    return {
        InlineAutofillStrip(
            views = autofillViews,
            themePreset = themePreset
        )
    }
}

@Suppress("LongParameterList")
@Composable
private fun InlineImeSurfaceBody(
    settings: DuoImeSettings,
    resolvedTheme: DuoResolvedTheme,
    warnSystemImePin: Boolean,
    inlineAutofillSlot: (@Composable () -> Unit)?,
    heightDp: androidx.compose.ui.unit.Dp,
    physicalDensity: Float,
    compactHardwareStrip: Boolean,
    compactCollapsed: Boolean,
    controller: KeyboardController,
    sink: InputSink,
    hostChrome: HostChrome,
    onOpenSettings: () -> Unit
) {
    val bgColor = resolvedTheme.colors.keyboardBackground
    ProvideLocalizedContext(settings.appLanguage) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(bgColor)
                .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.displayCutout))
        ) {
            if (warnSystemImePin) {
                SystemImePinBanner(
                    themePreset = resolvedTheme.preset,
                    onClick = onOpenSettings
                )
            }
            inlineAutofillSlot?.invoke()
            Box(
                modifier = if (compactCollapsed) {
                    Modifier.fillMaxWidth()
                } else {
                    Modifier
                        .fillMaxWidth()
                        .height(heightDp)
                }
            ) {
                CompositionLocalProvider(
                    LocalDensity provides Density(density = physicalDensity, fontScale = 1f)
                ) {
                    DuoImeKeyboard(
                        controller = controller,
                        sink = sink,
                        chromePolicy = ChromePolicy.APP_DEFAULT.copy(
                            themePreset = resolvedTheme.preset,
                            colors = resolvedTheme.colors,
                            sketchPalette = resolvedTheme.sketchPalette,
                            uiLocale = settings.appLanguage.toLocale(),
                            compactHardwareStrip = compactHardwareStrip
                        ),
                        hostChrome = hostChrome,
                        modifier = if (compactCollapsed) Modifier.fillMaxWidth() else Modifier.fillMaxSize()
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

private fun applyServiceSelectionOutcome(
    outcome: dev.duoime.embed.SelectionUpdateOutcome,
    inputSink: InputConnectionSink,
    controller: KeyboardController
) {
    if (outcome.shouldResetComposing) {
        inputSink.markComposingExternallyCleared()
        controller.reset()
    } else if (outcome.isExternalSelectionChange) {
        controller.onExternalSelectionChanged()
    }
}
