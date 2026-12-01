// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.voice

import android.Manifest
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.content.ContextCompat
import dev.duoime.app.ime.NO_EDITOR_SESSION
import dev.duoime.app.settings.DuoImePreferences
import dev.duoime.app.settings.DuoImeSettings
import dev.duoime.app.settings.VoiceWorkspaceCoordinator
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.voice.VoiceEngineKind
import dev.duoime.core.voice.VoiceErrorCode
import dev.duoime.core.voice.VoiceLanguageHint
import dev.duoime.core.voice.VoiceLockoutReason
import dev.duoime.core.voice.VoicePanelState
import dev.duoime.core.voice.VoicePhase
import dev.duoime.core.voice.VoicePolishPreset
import dev.duoime.core.voice.VoicePolishRequest
import dev.duoime.core.voice.VoicePolishResult
import dev.duoime.core.voice.VoiceRecognitionRequest
import dev.duoime.core.voice.VoiceRecognitionResult
import dev.duoime.core.voice.VoiceRecognizer
import dev.duoime.core.voice.VoiceRecognizerStatus
import dev.duoime.core.voice.VoiceTextPolisher
import dev.duoime.core.voice.VoiceTranscriptPostProcessor
import dev.duoime.core.voice.VoiceUiAction
import dev.duoime.core.voice.resolveVoiceLockoutReason
import dev.duoime.embed.GuardedEditorAction
import dev.duoime.embed.KeyboardController
import dev.duoime.engine.voice.offline.OnnxVoiceRecognizer
import dev.duoime.engine.voice.offline.VoiceModelInstaller
import dev.duoime.runtime.voice.VoiceCaptureResult
import dev.duoime.ui.theme.DuoThemePreset
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Pure-JVM testable platform boundary for [VoiceImeSessionHelper].
 *
 * Resource ownership contract:
 * - [offlineRecognizer] returns a platform-owned singleton whose native session is unloaded via
 *   [unloadOfflineSessionIfLoaded] on memory pressure and released in [closeResources].
 * - [onlineRecognizer] and [textPolisher] (M4-3 `online` flavor) are owned by the platform
 *   implementation (stateless HTTP adapters backed by a shared platform-owned client pool); callers
 *   must NOT close them per utterance, and the platform releases any shared resources in
 *   [closeResources].
 */
internal interface VoiceSessionPlatform {
    val isOnlineFlavor: Boolean
    val canOpenSettings: Boolean

    fun hasRecordAudioPermission(): Boolean

    fun launchPermissionRequest(hadPriorPrompt: Boolean = false)

    fun openAppPermissionSettings()

    fun openVoiceSettings()

    fun resolveEffectiveEngine(requested: VoiceEngineKind): VoiceEngineKind

    fun resolveEffectivePolishPreset(requested: VoicePolishPreset): VoicePolishPreset

    fun persistQuickSelection(
        engineKind: VoiceEngineKind? = null,
        languageHint: VoiceLanguageHint? = null,
        polishPreset: VoicePolishPreset? = null
    )

    fun offlineRecognizer(): VoiceRecognizer

    fun onlineRecognizer(settings: DuoImeSettings): VoiceRecognizer?

    fun textPolisher(settings: DuoImeSettings): VoiceTextPolisher?

    fun isOfflineModelMutationInProgress(): Boolean = false

    fun unloadOfflineSessionIfLoaded()

    fun cancelOfflineWarmUpIfLoaded() = Unit

    fun awaitOfflineSessionUnload(timeoutMs: Long = OnnxVoiceRecognizer.DEFAULT_UNLOAD_AWAIT_MS): Boolean {
        unloadOfflineSessionIfLoaded()
        return true
    }

    fun reloadOfflineModel(): VoiceRecognizerStatus = VoiceRecognizerStatus.READY

    fun closeResources()
}

internal data class VoiceSessionCallbacks(
    val settingsProvider: () -> DuoImeSettings,
    val editorContextProvider: () -> EditorContext?,
    val currentEditorSessionProvider: () -> Long,
    val isInputViewActiveProvider: () -> Boolean,
    val s2tTransform: (String) -> String,
    val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    val monotonicClockMs: () -> Long = { System.nanoTime() / NANOS_PER_MS }
) {
    private companion object {
        const val NANOS_PER_MS: Long = 1_000_000L
    }
}

internal class AndroidVoiceSessionPlatform(
    context: Context,
    private val preferences: DuoImePreferences,
    private val onOpenSettings: () -> Unit
) : VoiceSessionPlatform {
    private val appContext: Context = context.applicationContext
    private val offlineRecognizerLazy: Lazy<VoiceRecognizer> = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        VoiceFlavorBridge.createOfflineRecognizer(appContext)
    }

    override val isOnlineFlavor: Boolean
        get() = VoiceFlavorBridge.isOnlineFlavor

    override val canOpenSettings: Boolean = true

    override fun hasRecordAudioPermission(): Boolean = ContextCompat.checkSelfPermission(
        appContext,
        Manifest.permission.RECORD_AUDIO
    ) == PackageManager.PERMISSION_GRANTED

    override fun launchPermissionRequest(hadPriorPrompt: Boolean) {
        val intent = Intent(appContext, VoicePermissionActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            putExtra(VoicePermissionActivity.EXTRA_HAD_PRIOR_PROMPT, hadPriorPrompt)
        }
        runCatching { appContext.startActivity(intent) }
    }

    override fun openAppPermissionSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", appContext.packageName, null)
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { appContext.startActivity(intent) }
    }

    override fun openVoiceSettings() = onOpenSettings()

    override fun resolveEffectiveEngine(requested: VoiceEngineKind): VoiceEngineKind =
        VoiceFlavorBridge.resolveEffectiveEngine(requested)

    override fun resolveEffectivePolishPreset(requested: VoicePolishPreset): VoicePolishPreset =
        VoiceFlavorBridge.resolveEffectivePolishPreset(requested)

    override fun persistQuickSelection(
        engineKind: VoiceEngineKind?,
        languageHint: VoiceLanguageHint?,
        polishPreset: VoicePolishPreset?
    ) {
        preferences.updateVoiceQuickSelection(engineKind, languageHint, polishPreset)
    }

    override fun offlineRecognizer(): VoiceRecognizer = offlineRecognizerLazy.value

    override fun onlineRecognizer(settings: DuoImeSettings): VoiceRecognizer? =
        VoiceFlavorBridge.createOnlineRecognizer(appContext, settings)

    override fun textPolisher(settings: DuoImeSettings): VoiceTextPolisher? =
        VoiceFlavorBridge.createTextPolisher(appContext, settings)

    override fun isOfflineModelMutationInProgress(): Boolean = VoiceWorkspaceCoordinator.isMutationInProgress()

    override fun unloadOfflineSessionIfLoaded() {
        if (offlineRecognizerLazy.isInitialized()) {
            runCatching { offlineRecognizerLazy.value.unloadSession() }
        }
    }

    override fun cancelOfflineWarmUpIfLoaded() {
        if (offlineRecognizerLazy.isInitialized()) {
            runCatching { offlineRecognizerLazy.value.cancelWarmUp() }
        }
    }

    override fun awaitOfflineSessionUnload(timeoutMs: Long): Boolean {
        if (!offlineRecognizerLazy.isInitialized()) return true
        val recognizer = offlineRecognizerLazy.value
        return if (recognizer is OnnxVoiceRecognizer) {
            runCatching { recognizer.awaitSessionUnload(timeoutMs) }.getOrDefault(false)
        } else {
            runCatching { recognizer.unloadSession() }.isSuccess
        }
    }

    override fun reloadOfflineModel(): VoiceRecognizerStatus = if (offlineRecognizerLazy.isInitialized()) {
        runCatching { offlineRecognizerLazy.value.reloadModel() }
            .getOrDefault(VoiceRecognizerStatus.ERROR)
    } else if (VoiceModelInstaller.inspectInstalledModel(appContext).isInstalled) {
        VoiceRecognizerStatus.READY
    } else {
        VoiceRecognizerStatus.MODEL_NOT_INSTALLED
    }

    override fun closeResources() {
        if (offlineRecognizerLazy.isInitialized()) {
            runCatching { offlineRecognizerLazy.value.close() }
        }
    }
}

/**
 * Encapsulates voice audio capture, 3-point lockout enforcement, `editorSessionToken` fencing,
 * runtime `RECORD_AUDIO` permission delivery, strict single-pass S2T post-processing, two-phase
 * LLM polish preview vs auto-insert+Undo, and IME lifecycle / `onTrimMemory` cleanup.
 */
@Suppress("LongParameterList")
internal class VoiceImeSessionHelper(
    private val scope: CoroutineScope,
    private val controller: KeyboardController,
    private val audioCapture: VoiceAudioCapture,
    private val platform: VoiceSessionPlatform,
    private val callbacks: VoiceSessionCallbacks,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate
) {
    private val _state = MutableStateFlow(
        buildInitialVoicePanelState(callbacks.settingsProvider(), platform, currentLockoutReason())
    )
    val state: StateFlow<VoicePanelState> = _state.asStateFlow()

    val isRecording: Boolean
        get() = _state.value.phase == VoicePhase.RECORDING

    private val pushToTalkFlag = AtomicBoolean(false)
    private val mutationGate = VoiceOfflineMutationGate(platform, mainDispatcher)
    private val previewCache = VoicePreviewCache()
    private val permissionCoordinator = createVoicePermissionCoordinator(
        scope = scope,
        mainDispatcher = mainDispatcher,
        platform = platform,
        controller = controller,
        callbacks = callbacks,
        currentLockoutReason = ::currentLockoutReason,
        startRecordingIfAllowed = ::startRecordingIfAllowed,
        abortForLockout = { abortActiveSession(clearUndo = true, lockoutOverride = it) },
        updateState = { transform -> _state.value = transform(_state.value) }
    )
    private val livePreview: VoiceLivePreviewCoordinator = createVoiceLivePreviewCoordinator(
        helperScope = scope,
        helperMainDispatcher = mainDispatcher,
        platform = platform,
        controller = controller,
        callbacks = callbacks,
        currentLockoutReason = { currentLockoutReason() },
        isOfflineMutationBusy = ::isOfflineModelMutationInProgress,
        canOperateOnSession = ::canOperateOnSession,
        activeTurnIdProvider = { activeTurnId },
        stateFlow = _state
    )
    private var collectorJob: Job? = null
    private var permissionJob: Job? = null
    private var activeJob: Job? = null
    private var retiringJob: Job? = null
    private var activeCaptureHandle: VoiceCaptureHandle? = null
    private var activeTurnId: Long = 0L
    private var wasInVoicePanel: Boolean = false
    private var lastObservedVariant: ChineseVariant = controller.uiState.value.prefs.variant
    private var autoPromptedPermissionThisVisit: Boolean = false
    private var lastAutoInsertSessionToken: Long = NO_EDITOR_SESSION
    private val submitCoordinator = VoicePostCommitCoordinator()

    fun start() {
        if (collectorJob != null) return
        collectorJob = scope.launch(mainDispatcher) {
            controller.uiState.collect(::handleControllerUiState)
        }
        permissionJob = scope.launch(mainDispatcher) {
            VoicePermissionBridge.signals.collect {
                if (isSessionActive()) permissionCoordinator.scheduleConsume()
            }
        }
    }

    fun onInputViewActive() {
        syncSettingsIntoState()
        if (platform.hasRecordAudioPermission()) {
            permissionCoordinator.onGranted()
            _state.value = _state.value.clearStalePermissionError()
        }
        if (VoicePermissionBridge.hasPending() && isSessionActive()) {
            permissionCoordinator.scheduleConsume()
        }
    }

    fun onEditorContextUpdated() {
        val lockout = currentLockoutReason()
        if (lockout != VoiceLockoutReason.NONE) {
            abortActiveSession(clearUndo = true, lockoutOverride = lockout)
        }
    }

    fun onSettingsUpdated() {
        syncSettingsIntoState()
        onEditorContextUpdated()
    }

    fun onSelectionExternallyChanged() {
        clearUndoBannerAndMetrics()
    }

    fun onUiAction(action: VoiceUiAction) {
        when (action) {
            VoiceUiAction.StartRecording -> startRecordingIfAllowed()
            VoiceUiAction.PromoteToPushToTalk -> promoteToPushToTalk()
            VoiceUiAction.StopRecording -> stopRecordingIfActive()
            VoiceUiAction.Cancel -> abortActiveSession(clearUndo = false)
            VoiceUiAction.InsertActive -> insertPreviewText(useRaw = false)
            VoiceUiAction.InsertRaw -> insertPreviewText(useRaw = true)
            VoiceUiAction.SubmitEnter -> handlePostCommitSubmit(GuardedEditorAction.ENTER)
            VoiceUiAction.SubmitNewline -> handlePostCommitSubmit(GuardedEditorAction.NEWLINE)
            VoiceUiAction.Redo -> {
                abortActiveSession(clearUndo = false)
                startRecordingIfAllowed()
            }
            VoiceUiAction.UndoLastInsert -> performUndoLastInsert()
            VoiceUiAction.ClearUndoBanner -> clearUndoBannerAndMetrics()
            else -> handleConfigOrNavAction(action)
        }
    }

    private fun clearUndoBannerAndMetrics() {
        val cur = _state.value
        if (cur.lastAutoInsertedText != null ||
            lastAutoInsertSessionToken != NO_EDITOR_SESSION ||
            cur.recognitionLatencyMs != null ||
            cur.polishLatencyMs != null
        ) {
            lastAutoInsertSessionToken = NO_EDITOR_SESSION
            _state.value = cur.copy(
                lastAutoInsertedText = null,
                recognitionLatencyMs = null,
                polishLatencyMs = null
            )
        }
    }

    private fun handleConfigOrNavAction(action: VoiceUiAction) {
        when (action) {
            is VoiceUiAction.SelectEngine -> selectEngine(action.kind)
            is VoiceUiAction.SelectLanguageHint -> selectLanguageHint(action.hint)
            is VoiceUiAction.SelectPolishPreset -> selectPolishPreset(action.preset)
            is VoiceUiAction.SetShowingRaw -> setShowingRaw(action.showRaw)
            VoiceUiAction.RequestPermission -> permissionCoordinator.launchIfUnlocked()
            VoiceUiAction.OpenAppSettings -> platform.openAppPermissionSettings()
            VoiceUiAction.OpenVoiceSettings -> platform.openVoiceSettings()
            VoiceUiAction.ClosePanel -> {
                abortActiveSession(clearUndo = true)
                controller.closePanel()
            }
            else -> Unit
        }
    }

    fun abortActiveSession(clearUndo: Boolean, lockoutOverride: VoiceLockoutReason? = null) {
        activeTurnId++
        submitCoordinator.clear()
        pushToTalkFlag.set(false)
        livePreview.reset()
        platform.cancelOfflineWarmUpIfLoaded()
        activeCaptureHandle?.requestCancel()
        activeCaptureHandle = null
        activeJob?.let { job ->
            job.cancel()
            retiringJob = job
        }
        activeJob = null
        previewCache.clear()
        if (clearUndo) {
            lastAutoInsertSessionToken = NO_EDITOR_SESSION
        }
        val lockout = lockoutOverride ?: currentLockoutReason()
        _state.value = _state.value.resetForAbort(clearUndo = clearUndo, lockout = lockout)
    }

    @Suppress("DEPRECATION")
    fun onTrimMemory(level: Int) {
        val shouldTrim = level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        if (shouldTrim) {
            unloadIdleRecognizerSession()
        }
    }

    fun onLowMemory() {
        unloadIdleRecognizerSession()
    }

    fun isOfflineModelMutationInProgress(): Boolean = mutationGate.isInProgress()

    suspend fun beginOfflineModelMutation(timeoutMs: Long = OnnxVoiceRecognizer.DEFAULT_UNLOAD_AWAIT_MS): Boolean =
        mutationGate.begin(timeoutMs) {
            val cur = _state.value
            if (cur.isActiveOfflineTurn()) {
                abortActiveSession(clearUndo = false)
            }
        }

    fun endOfflineModelMutation() = mutationGate.end()

    fun onOfflineModelChanged() {
        val status = runCatching { platform.reloadOfflineModel() }.getOrDefault(VoiceRecognizerStatus.ERROR)
        if (status == VoiceRecognizerStatus.READY) {
            scope.launch(mainDispatcher) { _state.value = _state.value.clearStaleNoModelError() }
        }
    }

    fun onDestroy() {
        abortActiveSession(clearUndo = true)
        collectorJob?.cancel()
        collectorJob = null
        permissionJob?.cancel()
        permissionJob = null
        permissionCoordinator.clear()
        VoicePermissionBridge.clear()
        platform.closeResources()
    }

    private fun handleControllerUiState(uiState: dev.duoime.embed.KeyboardUiState) {
        val lockout = currentLockoutReason(uiState)
        val nowInVoicePanel = uiState.derived.panel == KeyboardPanel.VOICE && !uiState.derived.drawerOpen

        if (lockout != VoiceLockoutReason.NONE) {
            if (_state.value.needsLockoutAbort(lockout)) {
                abortActiveSession(clearUndo = true, lockoutOverride = lockout)
            }
        } else if (_state.value.lockoutReason != VoiceLockoutReason.NONE) {
            _state.value = _state.value.copy(lockoutReason = VoiceLockoutReason.NONE)
        }

        if (!wasInVoicePanel && nowInVoicePanel) {
            wasInVoicePanel = true
            autoPromptedPermissionThisVisit = false
            onVoicePanelEntered(lockout)
        } else if (wasInVoicePanel && !nowInVoicePanel) {
            wasInVoicePanel = false
            autoPromptedPermissionThisVisit = false
            abortActiveSession(clearUndo = true, lockoutOverride = lockout)
        }

        val currentVariant = uiState.prefs.variant
        if (currentVariant != lastObservedVariant) {
            lastObservedVariant = currentVariant
            recomputePreviewForVariant(currentVariant)
        }
    }

    private fun onVoicePanelEntered(lockout: VoiceLockoutReason) {
        syncSettingsIntoState()
        if (lockout != VoiceLockoutReason.NONE) {
            _state.value = _state.value.copy(lockoutReason = lockout, phase = VoicePhase.IDLE)
            return
        }
        if (platform.hasRecordAudioPermission()) {
            permissionCoordinator.onGranted()
            startRecordingIfAllowed()
            return
        }
        if (permissionCoordinator.permanentlyDenied) {
            _state.value = _state.value.withVoiceError(VoiceErrorCode.PERMISSION_PERMANENTLY_DENIED)
        } else if (!autoPromptedPermissionThisVisit) {
            autoPromptedPermissionThisVisit = true
            _state.value = _state.value.withVoiceError(VoiceErrorCode.NO_PERMISSION)
            permissionCoordinator.launchPrompt()
        }
    }

    private fun startRecordingIfAllowed() {
        val lockout = currentLockoutReason()
        if (lockout != VoiceLockoutReason.NONE) {
            abortActiveSession(clearUndo = true, lockoutOverride = lockout)
            return
        }
        val startSession = callbacks.currentEditorSessionProvider()
        if (!callbacks.isInputViewActiveProvider() || startSession <= NO_EDITOR_SESSION) return
        if (!platform.hasRecordAudioPermission()) {
            _state.value = _state.value.withVoiceError(permissionCoordinator.currentErrorCode())
            return
        }
        if (_state.value.phase == VoicePhase.RECORDING || _state.value.phase == VoicePhase.TRANSCRIBING) return

        val settings = callbacks.settingsProvider()
        val effectiveEngine = platform.resolveEffectiveEngine(settings.voiceEngineKind)
        val effectivePolish = platform.resolveEffectivePolishPreset(settings.voicePolishPreset)
        val langHint = settings.voiceLanguageHint
        if (effectiveEngine == VoiceEngineKind.OFFLINE && isOfflineModelMutationInProgress()) {
            _state.value = _state.value.withVoiceError(
                VoiceErrorCode.RECOGNITION_FAILED,
                OFFLINE_MUTATION_BUSY_DETAIL
            )
            return
        }

        val turnId = ++activeTurnId
        submitCoordinator.clear()
        pushToTalkFlag.set(false)
        livePreview.reset()
        previewCache.clear()
        previewCache.previewSessionToken = startSession

        activeCaptureHandle?.requestCancel()
        val captureHandle = VoiceCaptureHandle().also { activeCaptureHandle = it }
        val prevJob = (activeJob ?: retiringJob)?.also { it.cancel() }
        retiringJob = null

        val turn = VoiceTurnSpec(turnId, startSession, effectiveEngine, langHint, effectivePolish)
        livePreview.warmUpIfEnabled(turn)
        _state.value = _state.value.resetForRecording(effectiveEngine, langHint, effectivePolish)

        activeJob = scope.launch(mainDispatcher) {
            prevJob?.cancelAndJoin()
            if (turn.turnId != activeTurnId || captureHandle.isCancelRequested) return@launch
            runCaptureAndRecognizeTurn(turn, captureHandle)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun runCaptureAndRecognizeTurn(turn: VoiceTurnSpec, captureHandle: VoiceCaptureHandle) {
        val captureResult = try {
            audioCapture.record(
                handle = captureHandle,
                autoStopOnSilence = { callbacks.settingsProvider().voiceSilenceAutoStop },
                isPushToTalk = { pushToTalkFlag.get() },
                onProgress = { progress ->
                    scope.launch(mainDispatcher) { applyRecordingProgress(turn, captureHandle, progress) }
                }
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            VoiceCaptureResult.Unavailable
        } finally {
            livePreview.cancel()
            if (activeCaptureHandle === captureHandle) activeCaptureHandle = null
        }

        if (turn.turnId != activeTurnId) {
            if (captureResult is VoiceCaptureResult.Completed) captureResult.pcm16.fill(0)
            return
        }

        when (captureResult) {
            VoiceCaptureResult.Cancelled -> return
            VoiceCaptureResult.Unavailable -> {
                submitCoordinator.clear()
                _state.value = _state.value.withVoiceError(VoiceErrorCode.AUDIO_UNAVAILABLE)
            }
            is VoiceCaptureResult.Completed -> try {
                processCompletedAudio(turn, captureResult)
            } finally {
                captureResult.pcm16.fill(0)
            }
        }
    }

    private fun applyRecordingProgress(
        turn: VoiceTurnSpec,
        captureHandle: VoiceCaptureHandle,
        progress: VoiceCaptureProgress
    ) {
        if (turn.turnId != activeTurnId || _state.value.phase != VoicePhase.RECORDING) return
        val updatedBars = (_state.value.waveformLevels + progress.normalizedLevel).takeLast(MAX_WAVEFORM_BARS)
        _state.value = _state.value.copy(elapsedMs = progress.elapsedMs, waveformLevels = updatedBars)
        livePreview.onRecordingProgress(turn, captureHandle, progress)
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun processCompletedAudio(turn: VoiceTurnSpec, capture: VoiceCaptureResult.Completed) {
        if (!canOperateOnSession(turn.startSession)) {
            abortActiveSession(clearUndo = true)
            return
        }
        if (capture.durationMs < MIN_UTTERANCE_MS || capture.pcm16.isEmpty()) {
            handleEmptyCaptureOrTranscript(turn, VoiceErrorCode.TOO_SHORT, capture.durationMs)
            return
        }

        _state.value = _state.value.copy(
            phase = VoicePhase.TRANSCRIBING,
            elapsedMs = capture.durationMs,
            isPushToTalkActive = false
        )

        val settings = callbacks.settingsProvider()
        val recognizer = resolveVoiceRecognizerOrError(
            turn = turn,
            settings = settings,
            platform = platform,
            isOfflineMutationBusy = ::isOfflineModelMutationInProgress,
            computeDispatcher = callbacks.computeDispatcher,
            isStillValid = { turn.turnId == activeTurnId && canOperateOnSession(turn.startSession) },
            resolveRecognizer = ::resolveRecognizer,
            onError = { code, detail ->
                submitCoordinator.clear()
                _state.value = _state.value.withVoiceError(code, detail)
            }
        ) ?: return

        val recognizeStartMs = callbacks.monotonicClockMs()
        val recognition = executeVoiceRecognition(
            recognizer,
            capture.pcm16,
            turn.languageHint,
            controller.uiState.value.prefs.variant,
            callbacks.computeDispatcher
        )
        val recognitionLatencyMs = (callbacks.monotonicClockMs() - recognizeStartMs).coerceAtLeast(0L)

        if (turn.turnId != activeTurnId || !canOperateOnSession(turn.startSession)) return
        if (!recognition.isSuccess) {
            submitCoordinator.clear()
            _state.value = _state.value.withVoiceError(
                recognition.errorCode ?: VoiceErrorCode.RECOGNITION_FAILED,
                recognition.errorDetail
            )
            return
        }

        val (canonical, displayRaw) = VoiceTranscriptPostProcessor.processRawTranscript(
            recognition.rawText,
            controller.uiState.value.prefs.variant,
            callbacks.s2tTransform
        )
        if (canonical.isEmpty()) {
            handleEmptyCaptureOrTranscript(turn, VoiceErrorCode.EMPTY_SPEECH)
            return
        }

        deliverRecognizedTranscript(turn, canonical, displayRaw, settings, recognitionLatencyMs)
    }

    private suspend fun deliverRecognizedTranscript(
        turn: VoiceTurnSpec,
        canonical: String,
        displayRaw: String,
        settings: DuoImeSettings,
        recognitionLatencyMs: Long
    ) {
        previewCache.canonicalRawText = canonical
        previewCache.previewSessionToken = turn.startSession

        val polisher = if (platform.isOnlineFlavor && turn.polishPreset != VoicePolishPreset.OFF) {
            withContext(callbacks.computeDispatcher) { platform.textPolisher(settings) }
        } else {
            null
        }
        if (turn.turnId != activeTurnId || !canOperateOnSession(turn.startSession)) return
        _state.value = _state.value.copy(recognitionLatencyMs = recognitionLatencyMs, polishLatencyMs = null)
        when {
            polisher != null -> runVoicePolishStage(
                turn = turn,
                canonical = canonical,
                displayRaw = displayRaw,
                settings = settings,
                polisher = polisher,
                stateFlow = _state,
                previewCache = previewCache,
                submitCoordinator = submitCoordinator,
                controller = controller,
                callbacks = callbacks,
                isTurnActive = { turn.turnId == activeTurnId && canOperateOnSession(turn.startSession) },
                canOperateOnSession = ::canOperateOnSession,
                onCommitAndSend = { text, session, action ->
                    commitTranscriptFenced(text, session, recordForUndo = false, postCommitAction = action)
                }
            )
            submitCoordinator.hasPending() -> commitTranscriptFenced(
                text = displayRaw,
                capturedSession = turn.startSession,
                recordForUndo = false,
                postCommitAction = submitCoordinator.consume()
            )
            settings.voiceAlwaysPreview -> _state.value = _state.value.enteringRawPreview(displayRaw)
            else -> commitTranscriptFenced(text = displayRaw, capturedSession = turn.startSession, recordForUndo = true)
        }
    }

    private fun handleEmptyCaptureOrTranscript(
        turn: VoiceTurnSpec,
        fallbackError: VoiceErrorCode,
        elapsedMs: Long? = null
    ) {
        _state.value = submitCoordinator.resolveEmptyCaptureState(
            currentState = _state.value,
            fallbackError = fallbackError,
            elapsedMs = elapsedMs,
            canDispatch = canOperateOnSession(turn.startSession),
            dispatch = { action -> controller.dispatchGuardedEditorAction(action) { canOperateOnSession(turn.startSession) } }
        )
    }

    private fun handlePostCommitSubmit(action: GuardedEditorAction) {
        if (currentLockoutReason() != VoiceLockoutReason.NONE) return
        val liveSession = callbacks.currentEditorSessionProvider()
        submitCoordinator.submit(
            action = action,
            cur = _state.value,
            liveSession = liveSession,
            onStopRecording = ::stopRecordingIfActive,
            onPreparePreviewCommit = {
                activeTurnId++
                activeJob?.cancel()
                activeJob = null
                previewCache.previewSessionToken
            },
            onCommitPreview = { text, session, postAction ->
                commitTranscriptFenced(text, session, recordForUndo = false, postCommitAction = postAction)
            },
            onResetIdle = { _state.value = _state.value.resetAfterCommit(lastAutoInsertedText = null) },
            onClearUndoBanner = ::clearUndoBannerAndMetrics,
            canDispatchForSession = ::canOperateOnSession,
            onDispatchGuarded = { act, sess ->
                controller.dispatchGuardedEditorAction(act) { canOperateOnSession(sess) }
            }
        )
    }

    private fun insertPreviewText(useRaw: Boolean) {
        val cur = _state.value
        if (cur.phase != VoicePhase.PREVIEW && cur.phase != VoicePhase.POLISHING) return
        val text = if (useRaw) cur.rawText else cur.activePreviewText
        val session = previewCache.previewSessionToken
        submitCoordinator.clear()
        activeTurnId++
        activeJob?.cancel()
        activeJob = null
        commitTranscriptFenced(text = text, capturedSession = session, recordForUndo = false)
    }

    private fun commitTranscriptFenced(
        text: String,
        capturedSession: Long,
        recordForUndo: Boolean,
        postCommitAction: GuardedEditorAction? = null
    ) {
        if (text.isBlank() || !canOperateOnSession(capturedSession)) {
            abortActiveSession(clearUndo = true)
            return
        }
        val commitTurnId = ++activeTurnId
        previewCache.clear()
        lastAutoInsertSessionToken = NO_EDITOR_SESSION
        _state.value = _state.value.resetAfterCommit(lastAutoInsertedText = null)
        controller.commitVoiceText(
            text = text,
            keepPanelOpen = true,
            canExecute = { canOperateOnSession(capturedSession) },
            onResult = { committed ->
                if (commitTurnId != activeTurnId) return@commitVoiceText
                if (committed && canOperateOnSession(capturedSession)) {
                    if (postCommitAction == null && recordForUndo) {
                        lastAutoInsertSessionToken = capturedSession
                        _state.value = _state.value.copy(lastAutoInsertedText = text)
                    }
                } else if (!committed) {
                    lastAutoInsertSessionToken = NO_EDITOR_SESSION
                    _state.value = _state.value.copy(lastAutoInsertedText = null)
                }
            },
            postCommitAction = postCommitAction
        )
    }

    private fun performUndoLastInsert() {
        val lastText = _state.value.lastAutoInsertedText ?: return
        val session = lastAutoInsertSessionToken
        lastAutoInsertSessionToken = NO_EDITOR_SESSION
        _state.value = _state.value.copy(
            lastAutoInsertedText = null,
            recognitionLatencyMs = null,
            polishLatencyMs = null
        )
        if (!canOperateOnSession(session) || lastText.isEmpty()) return
        controller.undoVoiceText(
            expectedText = lastText,
            canExecute = { canOperateOnSession(session) }
        )
    }

    private fun promoteToPushToTalk() {
        if (_state.value.phase != VoicePhase.RECORDING) return
        pushToTalkFlag.set(true)
        _state.value = _state.value.copy(isPushToTalkActive = true)
    }

    private fun stopRecordingIfActive() {
        if (_state.value.phase != VoicePhase.RECORDING) return
        pushToTalkFlag.set(false)
        livePreview.cancel()
        activeCaptureHandle?.requestStop()
    }

    private fun selectEngine(kind: VoiceEngineKind) {
        val effective = platform.resolveEffectiveEngine(kind)
        platform.persistQuickSelection(engineKind = effective)
        _state.value = _state.value.copy(engineKind = effective)
    }

    private fun selectLanguageHint(hint: VoiceLanguageHint) {
        platform.persistQuickSelection(languageHint = hint)
        _state.value = _state.value.copy(languageHint = hint)
    }

    private fun selectPolishPreset(preset: VoicePolishPreset) {
        val effective = platform.resolveEffectivePolishPreset(preset)
        platform.persistQuickSelection(polishPreset = effective)
        _state.value = _state.value.copy(polishPreset = effective)
    }

    private fun setShowingRaw(showRaw: Boolean) {
        if (_state.value.phase != VoicePhase.PREVIEW) return
        _state.value = _state.value.copy(showingRaw = showRaw)
    }

    private fun recomputePreviewForVariant(variant: ChineseVariant) {
        val cur = _state.value
        if (cur.phase != VoicePhase.PREVIEW && cur.phase != VoicePhase.POLISHING) return
        val (updatedRaw, updatedPolished) = previewCache.recomputeDisplayTexts(variant, callbacks.s2tTransform) ?: return
        _state.value = cur.copy(rawText = updatedRaw, polishedText = updatedPolished)
    }

    private fun syncSettingsIntoState() {
        val settings = callbacks.settingsProvider()
        val effectiveEngine = platform.resolveEffectiveEngine(settings.voiceEngineKind)
        val effectivePolish = platform.resolveEffectivePolishPreset(settings.voicePolishPreset)
        _state.value = _state.value.copy(
            engineKind = effectiveEngine,
            onlineSupported = platform.isOnlineFlavor,
            languageHint = settings.voiceLanguageHint,
            polishPreset = effectivePolish,
            canOpenSettings = platform.canOpenSettings
        )
    }

    private fun resolveRecognizer(engineKind: VoiceEngineKind, settings: DuoImeSettings): VoiceRecognizer? =
        when (platform.resolveEffectiveEngine(engineKind)) {
            VoiceEngineKind.OFFLINE -> platform.offlineRecognizer()
            VoiceEngineKind.ONLINE -> platform.onlineRecognizer(settings)
        }

    private fun unloadIdleRecognizerSession() {
        val phase = _state.value.phase
        if (phase != VoicePhase.RECORDING && phase != VoicePhase.TRANSCRIBING) {
            runCatching { platform.unloadOfflineSessionIfLoaded() }
        }
    }

    private fun isSessionActive(): Boolean = callbacks.isInputViewActiveProvider() &&
        callbacks.currentEditorSessionProvider() > NO_EDITOR_SESSION

    private fun currentLockoutReason(
        uiState: dev.duoime.embed.KeyboardUiState = controller.uiState.value
    ): VoiceLockoutReason = resolveVoiceLockoutAcrossContexts(uiState, callbacks.editorContextProvider())

    private fun canOperateOnSession(capturedSessionToken: Long): Boolean {
        if (!callbacks.isInputViewActiveProvider()) return false
        val liveSession = callbacks.currentEditorSessionProvider()
        if (capturedSessionToken <= NO_EDITOR_SESSION || liveSession != capturedSessionToken) return false
        return currentLockoutReason() == VoiceLockoutReason.NONE
    }

    companion object {
        private const val MAX_WAVEFORM_BARS: Int = 24
        internal const val MIN_UTTERANCE_MS: Long = 200L
    }
}

private const val OFFLINE_MUTATION_BUSY_DETAIL: String = "Offline model update in progress"

/**
 * Single-slot pending-action coordinator that coalesces Send/Newline requests made during capture,
 * recognition, or polishing (giving [GuardedEditorAction.ENTER] precedence and deduplicating
 * repeated Send taps until the turn finishes or aborts).
 */
private class VoicePostCommitCoordinator {
    private var pendingAction: GuardedEditorAction? = null

    fun hasPending(): Boolean = pendingAction != null

    fun clear() {
        pendingAction = null
    }

    fun consume(): GuardedEditorAction? {
        val action = pendingAction
        pendingAction = null
        return action
    }

    fun resolveEmptyCaptureState(
        currentState: VoicePanelState,
        fallbackError: VoiceErrorCode,
        elapsedMs: Long?,
        canDispatch: Boolean,
        dispatch: (GuardedEditorAction) -> Unit
    ): VoicePanelState {
        val queued = consume()
        if (queued != null) {
            if (canDispatch) dispatch(queued)
            return currentState.resetAfterCommit(lastAutoInsertedText = null)
        }
        val errored = currentState.withVoiceError(fallbackError)
        return if (elapsedMs != null) errored.copy(elapsedMs = elapsedMs) else errored
    }

    @Suppress("LongParameterList")
    fun submit(
        action: GuardedEditorAction,
        cur: VoicePanelState,
        liveSession: Long,
        onStopRecording: () -> Unit,
        onPreparePreviewCommit: () -> Long,
        onCommitPreview: (String, Long, GuardedEditorAction) -> Unit,
        onResetIdle: () -> Unit,
        onClearUndoBanner: () -> Unit,
        canDispatchForSession: (Long) -> Boolean,
        onDispatchGuarded: (GuardedEditorAction, Long) -> Unit
    ) {
        when (cur.phase) {
            VoicePhase.RECORDING, VoicePhase.TRANSCRIBING, VoicePhase.POLISHING -> {
                if (pendingAction == null || action == GuardedEditorAction.ENTER) pendingAction = action
                if (cur.phase == VoicePhase.RECORDING) onStopRecording()
            }
            VoicePhase.PREVIEW -> {
                clear()
                val text = cur.activePreviewText
                val session = onPreparePreviewCommit()
                if (text.isNotBlank()) {
                    onCommitPreview(text, session, action)
                } else {
                    onResetIdle()
                    if (canDispatchForSession(session)) onDispatchGuarded(action, session)
                }
            }
            VoicePhase.IDLE, VoicePhase.ERROR -> {
                clear()
                onClearUndoBanner()
                if (cur.phase == VoicePhase.ERROR && !cur.isLockedOut) {
                    onResetIdle()
                }
                if (canDispatchForSession(liveSession)) onDispatchGuarded(action, liveSession)
            }
        }
    }
}

@Suppress("LongParameterList")
private suspend fun resolveVoiceRecognizerOrError(
    turn: VoiceTurnSpec,
    settings: DuoImeSettings,
    platform: VoiceSessionPlatform,
    isOfflineMutationBusy: () -> Boolean,
    computeDispatcher: CoroutineDispatcher,
    isStillValid: () -> Boolean,
    resolveRecognizer: (VoiceEngineKind, DuoImeSettings) -> VoiceRecognizer?,
    onError: (VoiceErrorCode, String?) -> Unit
): VoiceRecognizer? {
    val effectiveEngine = platform.resolveEffectiveEngine(turn.engineKind)
    if (effectiveEngine == VoiceEngineKind.OFFLINE && isOfflineMutationBusy()) {
        onError(VoiceErrorCode.RECOGNITION_FAILED, OFFLINE_MUTATION_BUSY_DETAIL)
        return null
    }
    val recognizer = withContext(computeDispatcher) { resolveRecognizer(effectiveEngine, settings) }
    if (!isStillValid()) return null
    if (recognizer == null) {
        val missing = if (turn.engineKind == VoiceEngineKind.ONLINE) {
            VoiceErrorCode.NOT_CONFIGURED
        } else {
            VoiceErrorCode.NO_MODEL
        }
        onError(missing, null)
    }
    return recognizer
}

@Suppress("LongParameterList")
private suspend fun runVoicePolishStage(
    turn: VoiceTurnSpec,
    canonical: String,
    displayRaw: String,
    settings: DuoImeSettings,
    polisher: VoiceTextPolisher,
    stateFlow: MutableStateFlow<VoicePanelState>,
    previewCache: VoicePreviewCache,
    submitCoordinator: VoicePostCommitCoordinator,
    controller: KeyboardController,
    callbacks: VoiceSessionCallbacks,
    isTurnActive: () -> Boolean,
    canOperateOnSession: (Long) -> Boolean,
    onCommitAndSend: (String, Long, GuardedEditorAction) -> Unit
) {
    val targetVariant = controller.uiState.value.prefs.variant
    stateFlow.value = stateFlow.value.enteringPolishing(displayRaw)
    val polishStartMs = callbacks.monotonicClockMs()
    val polishResult = executeVoicePolish(
        polisher = polisher,
        canonical = canonical,
        preset = turn.polishPreset,
        targetVariant = targetVariant,
        languageHint = turn.languageHint,
        customPrompt = settings.voicePolishCustomPrompt.trim().takeIf { it.isNotEmpty() },
        computeDispatcher = callbacks.computeDispatcher
    )
    val polishLatencyMs = (callbacks.monotonicClockMs() - polishStartMs).coerceAtLeast(0L)
    if (!isTurnActive()) return
    val outcome = stateFlow.value.applyPolishOutcome(
        polishResult,
        targetVariant,
        controller.uiState.value.prefs.variant,
        previewCache,
        callbacks.s2tTransform
    )
    val updatedState = outcome.copy(polishLatencyMs = if (outcome.polishFellBackNotice) null else polishLatencyMs)
    stateFlow.value = updatedState
    submitCoordinator.consume()?.let { queued ->
        val textToCommit = updatedState.activePreviewText
        if (textToCommit.isNotBlank()) {
            onCommitAndSend(textToCommit, turn.startSession, queued)
        } else {
            stateFlow.value = stateFlow.value.resetAfterCommit(lastAutoInsertedText = null)
            controller.dispatchGuardedEditorAction(queued) { canOperateOnSession(turn.startSession) }
        }
    }
}

internal data class VoiceTurnSpec(
    val turnId: Long,
    val startSession: Long,
    val engineKind: VoiceEngineKind,
    val languageHint: VoiceLanguageHint,
    val polishPreset: VoicePolishPreset
)

private interface VoicePermissionHostOps {
    fun isInputViewActive(): Boolean
    fun currentSession(): Long
    fun currentUiState(): dev.duoime.embed.KeyboardUiState
    fun liveEditorContext(): EditorContext?
    fun currentLockout(uiState: dev.duoime.embed.KeyboardUiState): VoiceLockoutReason
    suspend fun awaitActiveEngineReady()
    fun openVoicePanel()
    fun startRecording()
    fun abortForLockout(lockout: VoiceLockoutReason)
    fun clearStalePermissionError()
    fun showPermissionError(code: VoiceErrorCode)
}

@Suppress("LongParameterList")
private fun createVoicePermissionCoordinator(
    scope: CoroutineScope,
    mainDispatcher: CoroutineDispatcher,
    platform: VoiceSessionPlatform,
    controller: KeyboardController,
    callbacks: VoiceSessionCallbacks,
    currentLockoutReason: (dev.duoime.embed.KeyboardUiState) -> VoiceLockoutReason,
    startRecordingIfAllowed: () -> Unit,
    abortForLockout: (VoiceLockoutReason) -> Unit,
    updateState: ((VoicePanelState) -> VoicePanelState) -> Unit
): VoicePermissionCoordinator = VoicePermissionCoordinator(
    scope = scope,
    mainDispatcher = mainDispatcher,
    platform = platform,
    host = object : VoicePermissionHostOps {
        override fun isInputViewActive(): Boolean = callbacks.isInputViewActiveProvider()
        override fun currentSession(): Long = callbacks.currentEditorSessionProvider()
        override fun currentUiState(): dev.duoime.embed.KeyboardUiState = controller.uiState.value
        override fun liveEditorContext(): EditorContext? = callbacks.editorContextProvider()
        override fun currentLockout(uiState: dev.duoime.embed.KeyboardUiState): VoiceLockoutReason =
            currentLockoutReason(uiState)
        override suspend fun awaitActiveEngineReady() {
            controller.withActiveEngine { Unit }
        }
        override fun openVoicePanel() {
            controller.openPanel(KeyboardPanel.VOICE)
        }
        override fun startRecording() = startRecordingIfAllowed()
        override fun abortForLockout(lockout: VoiceLockoutReason) = abortForLockout(lockout)
        override fun clearStalePermissionError() = updateState { it.clearStalePermissionError() }
        override fun showPermissionError(code: VoiceErrorCode) = updateState { it.withVoiceError(code) }
    }
)

@Suppress("LongParameterList")
private fun createVoiceLivePreviewCoordinator(
    helperScope: CoroutineScope,
    helperMainDispatcher: CoroutineDispatcher,
    platform: VoiceSessionPlatform,
    controller: KeyboardController,
    callbacks: VoiceSessionCallbacks,
    currentLockoutReason: () -> VoiceLockoutReason,
    isOfflineMutationBusy: () -> Boolean,
    canOperateOnSession: (Long) -> Boolean,
    activeTurnIdProvider: () -> Long,
    stateFlow: MutableStateFlow<VoicePanelState>
): VoiceLivePreviewCoordinator = VoiceLivePreviewCoordinator(
    object : VoiceLivePreviewEnv {
        override val scope: CoroutineScope get() = helperScope
        override val mainDispatcher: CoroutineDispatcher get() = helperMainDispatcher
        override val computeDispatcher: CoroutineDispatcher get() = callbacks.computeDispatcher
        override fun monotonicClockMs(): Long = callbacks.monotonicClockMs()
        override fun s2tTransform(text: String): String = callbacks.s2tTransform(text)
        override fun isLivePreviewAllowed(turn: VoiceTurnSpec): Boolean {
            return turn.engineKind == VoiceEngineKind.OFFLINE &&
                callbacks.settingsProvider().voiceLivePreview &&
                currentLockoutReason() == VoiceLockoutReason.NONE &&
                !isOfflineMutationBusy() &&
                canOperateOnSession(turn.startSession)
        }
        override fun isSessionStillRecording(turnId: Long, startSession: Long): Boolean {
            return turnId == activeTurnIdProvider() &&
                stateFlow.value.phase == VoicePhase.RECORDING &&
                canOperateOnSession(startSession)
        }
        override fun isEinkTheme(): Boolean = callbacks.settingsProvider().themePreset == DuoThemePreset.EINK
        override fun currentVariant(): ChineseVariant = controller.uiState.value.prefs.variant
        override fun offlineRecognizer(): VoiceRecognizer = platform.offlineRecognizer()
        override fun onInterimText(turnId: Long, formattedText: String) {
            if (turnId == activeTurnIdProvider() &&
                stateFlow.value.phase == VoicePhase.RECORDING &&
                stateFlow.value.interimText != formattedText
            ) {
                stateFlow.value = stateFlow.value.copy(interimText = formattedText)
            }
        }
    }
)

private class VoicePermissionCoordinator(
    private val scope: CoroutineScope,
    private val mainDispatcher: CoroutineDispatcher,
    private val platform: VoiceSessionPlatform,
    private val host: VoicePermissionHostOps
) {
    private val tracker = VoicePermissionTracker()
    private var consumeJob: Job? = null

    val permanentlyDenied: Boolean
        get() = tracker.permanentlyDenied

    fun onGranted() = tracker.onGranted()

    fun currentErrorCode(): VoiceErrorCode = tracker.currentErrorCode()

    fun launchPrompt() {
        val ctx = host.liveEditorContext() ?: host.currentUiState().editorContext
        tracker.launchPrompt(ctx, platform)
    }

    fun launchIfUnlocked() {
        val lockout = host.currentLockout(host.currentUiState())
        if (lockout != VoiceLockoutReason.NONE) {
            host.abortForLockout(lockout)
            return
        }
        if (platform.hasRecordAudioPermission()) {
            tracker.onGranted()
            host.startRecording()
        } else {
            launchPrompt()
        }
    }

    fun scheduleConsume() {
        val startSession = host.currentSession()
        if (!host.isInputViewActive() || startSession <= NO_EDITOR_SESSION) return
        consumeJob?.cancel()
        consumeJob = scope.launch(mainDispatcher) {
            runCatching { host.awaitActiveEngineReady() }
            if (host.isInputViewActive() && host.currentSession() == startSession) {
                consumePendingOutcome()
            }
        }
    }

    fun clear() {
        consumeJob?.cancel()
        consumeJob = null
        tracker.clearPendingTarget()
    }

    private fun consumePendingOutcome() {
        val outcome = VoicePermissionBridge.consumePending() ?: return
        val uiState = host.currentUiState()
        val lockout = host.currentLockout(uiState)
        val inVoicePanel = uiState.derived.panel == KeyboardPanel.VOICE && !uiState.derived.drawerOpen
        val sameEditor = tracker.consumeTargetMatches(host.liveEditorContext() ?: uiState.editorContext)
        when (outcome) {
            VoicePermissionOutcome.Granted -> {
                tracker.onGranted()
                when {
                    lockout == VoiceLockoutReason.NONE && inVoicePanel -> host.startRecording()
                    lockout == VoiceLockoutReason.NONE && sameEditor -> {
                        host.clearStalePermissionError()
                        host.openVoicePanel()
                    }
                    else -> host.clearStalePermissionError()
                }
            }
            VoicePermissionOutcome.Denied -> applyDenied(false, inVoicePanel, lockout)
            VoicePermissionOutcome.PermanentlyDenied -> applyDenied(true, inVoicePanel, lockout)
        }
    }

    private fun applyDenied(permanent: Boolean, inVoicePanel: Boolean, lockout: VoiceLockoutReason) {
        tracker.onDenied(permanent)
        if (inVoicePanel && lockout == VoiceLockoutReason.NONE) {
            host.showPermissionError(tracker.currentErrorCode())
        }
    }
}

private class VoiceOfflineMutationGate(
    private val platform: VoiceSessionPlatform,
    private val mainDispatcher: CoroutineDispatcher
) {
    private val depth = AtomicInteger(0)

    fun isInProgress(): Boolean = depth.get() > 0 || platform.isOfflineModelMutationInProgress()

    suspend fun begin(timeoutMs: Long, abortActiveOfflineTurn: () -> Unit): Boolean {
        depth.incrementAndGet()
        val unloaded = try {
            withContext(mainDispatcher) { abortActiveOfflineTurn() }
            runCatching { platform.awaitOfflineSessionUnload(timeoutMs) }.getOrDefault(false)
        } catch (cancelled: CancellationException) {
            end()
            throw cancelled
        }
        if (!unloaded) end()
        return unloaded
    }

    fun end() {
        depth.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
    }
}

private fun VoicePanelState.isActiveOfflineTurn(): Boolean =
    engineKind == VoiceEngineKind.OFFLINE && (phase == VoicePhase.RECORDING || phase == VoicePhase.TRANSCRIBING)

private fun VoicePanelState.clearStaleNoModelError(): VoicePanelState =
    if (phase == VoicePhase.ERROR && errorCode == VoiceErrorCode.NO_MODEL && engineKind == VoiceEngineKind.OFFLINE) {
        copy(phase = VoicePhase.IDLE, errorCode = null, errorDetail = null)
    } else {
        this
    }

private data class PermissionReturnTarget(
    val packageName: String?,
    val fieldKind: FieldKind
)

private class VoicePermissionTracker {
    var permanentlyDenied: Boolean = false
        private set
    private var hasPromptedBefore: Boolean = false
    private var pendingTarget: PermissionReturnTarget? = null

    fun onGranted() {
        permanentlyDenied = false
        hasPromptedBefore = false
    }

    fun onDenied(isPermanent: Boolean) {
        permanentlyDenied = isPermanent
    }

    fun currentErrorCode(): VoiceErrorCode = if (permanentlyDenied) {
        VoiceErrorCode.PERMISSION_PERMANENTLY_DENIED
    } else {
        VoiceErrorCode.NO_PERMISSION
    }

    fun launchPrompt(editorContext: EditorContext?, platform: VoiceSessionPlatform) {
        pendingTarget = PermissionReturnTarget(
            packageName = editorContext?.packageName,
            fieldKind = editorContext?.fieldKind ?: FieldKind.TEXT
        )
        val prior = hasPromptedBefore
        hasPromptedBefore = true
        platform.launchPermissionRequest(hadPriorPrompt = prior)
    }

    fun consumeTargetMatches(liveContext: EditorContext?): Boolean {
        val target = pendingTarget ?: return false
        pendingTarget = null
        return liveContext?.packageName == target.packageName &&
            (liveContext?.fieldKind ?: FieldKind.TEXT) == target.fieldKind
    }

    fun clearPendingTarget() {
        pendingTarget = null
    }
}

private fun resolveVoiceLockoutAcrossContexts(
    uiState: dev.duoime.embed.KeyboardUiState,
    liveContext: EditorContext?
): VoiceLockoutReason {
    val liveLockout = resolveVoiceLockoutReason(uiState.derived, liveContext)
    return if (liveLockout != VoiceLockoutReason.NONE) {
        liveLockout
    } else {
        resolveVoiceLockoutReason(uiState.derived, uiState.editorContext)
    }
}

private fun VoicePanelState.needsLockoutAbort(lockout: VoiceLockoutReason): Boolean =
    lockoutReason != lockout || phase != VoicePhase.IDLE || lastAutoInsertedText != null

private fun VoicePanelState.clearStalePermissionError(): VoicePanelState =
    if (errorCode == VoiceErrorCode.NO_PERMISSION || errorCode == VoiceErrorCode.PERMISSION_PERMANENTLY_DENIED) {
        copy(phase = VoicePhase.IDLE, errorCode = null, errorDetail = null)
    } else {
        this
    }

private fun VoicePanelState.enteringRawPreview(displayRaw: String): VoicePanelState = copy(
    phase = VoicePhase.PREVIEW,
    interimText = "",
    rawText = displayRaw,
    polishedText = null,
    showingRaw = true,
    polishFellBackNotice = false
)

private fun VoicePanelState.enteringPolishing(displayRaw: String): VoicePanelState = copy(
    phase = VoicePhase.POLISHING,
    interimText = "",
    rawText = displayRaw,
    polishedText = null,
    showingRaw = false,
    polishFellBackNotice = false
)

private fun VoicePanelState.applyPolishOutcome(
    polishResult: VoicePolishResult?,
    targetVariant: ChineseVariant,
    liveVariant: ChineseVariant,
    previewCache: VoicePreviewCache,
    s2tTransform: (String) -> String
): VoicePanelState {
    val cleanedPolished = polishResult?.polishedText
        ?.let(VoiceTranscriptPostProcessor::cleanRawTranscript)
        ?.takeIf { it.isNotEmpty() }
    return if (polishResult != null && !polishResult.fellBackToRaw && cleanedPolished != null) {
        val displayPolished = previewCache.recordPolished(
            cleanedPolished = cleanedPolished,
            targetVariant = targetVariant,
            appliedTargetVariant = polishResult.targetVariantApplied,
            liveVariant = liveVariant,
            s2tTransform = s2tTransform
        )
        copy(
            phase = VoicePhase.PREVIEW,
            polishedText = displayPolished,
            showingRaw = false,
            polishFellBackNotice = false
        )
    } else {
        copy(
            phase = VoicePhase.PREVIEW,
            polishedText = null,
            showingRaw = true,
            polishFellBackNotice = true
        )
    }
}

private class VoicePreviewCache {
    var canonicalRawText: String = ""
    var canonicalPolishedText: String? = null
    var polishedTargetVariant: ChineseVariant? = null
    var polishedAppliedTargetVariant: Boolean = false
    var previewSessionToken: Long = NO_EDITOR_SESSION

    fun clear() {
        canonicalRawText = ""
        canonicalPolishedText = null
        polishedTargetVariant = null
        polishedAppliedTargetVariant = false
        previewSessionToken = NO_EDITOR_SESSION
    }

    fun recordPolished(
        cleanedPolished: String,
        targetVariant: ChineseVariant,
        appliedTargetVariant: Boolean,
        liveVariant: ChineseVariant,
        s2tTransform: (String) -> String
    ): String {
        canonicalPolishedText = cleanedPolished
        polishedTargetVariant = targetVariant
        polishedAppliedTargetVariant = appliedTargetVariant
        val skipS2t = appliedTargetVariant && liveVariant == targetVariant
        return VoiceTranscriptPostProcessor.applySinglePassVariant(
            cleanedText = cleanedPolished,
            targetVariant = liveVariant,
            alreadyInTargetVariant = skipS2t,
            s2tTransform = s2tTransform
        )
    }

    fun recomputeDisplayTexts(variant: ChineseVariant, s2tTransform: (String) -> String): Pair<String, String?>? {
        if (canonicalRawText.isEmpty()) return null
        val updatedRaw = VoiceTranscriptPostProcessor.applySinglePassVariant(
            cleanedText = canonicalRawText,
            targetVariant = variant,
            alreadyInTargetVariant = false,
            s2tTransform = s2tTransform
        )
        val updatedPolished = canonicalPolishedText?.let { polished ->
            val skipS2t = polishedAppliedTargetVariant && variant == polishedTargetVariant
            VoiceTranscriptPostProcessor.applySinglePassVariant(
                cleanedText = polished,
                targetVariant = variant,
                alreadyInTargetVariant = skipS2t,
                s2tTransform = s2tTransform
            )
        }
        return updatedRaw to updatedPolished
    }
}

@Suppress("TooGenericExceptionCaught")
internal suspend fun executeVoiceRecognition(
    recognizer: VoiceRecognizer,
    pcm16: ShortArray,
    languageHint: VoiceLanguageHint,
    variant: ChineseVariant,
    computeDispatcher: CoroutineDispatcher
): VoiceRecognitionResult = try {
    withContext(computeDispatcher) {
        recognizer.recognize(
            VoiceRecognitionRequest(
                pcm16Samples = pcm16,
                sampleRateHz = VoiceAudioMetrics.SAMPLE_RATE_HZ,
                languageHint = languageHint,
                variant = variant
            )
        )
    }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (err: Throwable) {
    VoiceRecognitionResult(
        rawText = "",
        errorCode = VoiceErrorCode.RECOGNITION_FAILED,
        errorDetail = err::class.simpleName
    )
}

@Suppress("TooGenericExceptionCaught", "LongParameterList")
private suspend fun executeVoicePolish(
    polisher: VoiceTextPolisher,
    canonical: String,
    preset: VoicePolishPreset,
    targetVariant: ChineseVariant,
    languageHint: VoiceLanguageHint,
    customPrompt: String?,
    computeDispatcher: CoroutineDispatcher
): VoicePolishResult? = try {
    withContext(computeDispatcher) {
        polisher.polish(
            VoicePolishRequest(
                rawText = canonical,
                preset = preset,
                targetVariant = targetVariant,
                languageHint = languageHint,
                customPrompt = customPrompt
            )
        )
    }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Throwable) {
    null
}

private fun buildInitialVoicePanelState(
    settings: DuoImeSettings,
    platform: VoiceSessionPlatform,
    lockout: VoiceLockoutReason
): VoicePanelState = VoicePanelState(
    available = true,
    phase = VoicePhase.IDLE,
    engineKind = platform.resolveEffectiveEngine(settings.voiceEngineKind),
    onlineSupported = platform.isOnlineFlavor,
    languageHint = settings.voiceLanguageHint,
    polishPreset = platform.resolveEffectivePolishPreset(settings.voicePolishPreset),
    lockoutReason = lockout,
    canOpenSettings = platform.canOpenSettings
)

private fun VoicePanelState.withVoiceError(code: VoiceErrorCode, detail: String? = null): VoicePanelState = copy(
    phase = VoicePhase.ERROR,
    interimText = "",
    errorCode = code,
    errorDetail = detail,
    recognitionLatencyMs = null,
    polishLatencyMs = null,
    isPushToTalkActive = false
)

private fun VoicePanelState.resetForAbort(clearUndo: Boolean, lockout: VoiceLockoutReason): VoicePanelState {
    val keepUndoAndMetrics = !clearUndo && lastAutoInsertedText != null
    return copy(
        phase = VoicePhase.IDLE,
        lockoutReason = lockout,
        errorCode = null,
        errorDetail = null,
        elapsedMs = 0L,
        waveformLevels = emptyList(),
        interimText = "",
        rawText = "",
        polishedText = null,
        showingRaw = false,
        polishFellBackNotice = false,
        lastAutoInsertedText = if (keepUndoAndMetrics) lastAutoInsertedText else null,
        recognitionLatencyMs = if (keepUndoAndMetrics) recognitionLatencyMs else null,
        polishLatencyMs = if (keepUndoAndMetrics) polishLatencyMs else null,
        isPushToTalkActive = false
    )
}

private fun VoicePanelState.resetForRecording(
    engineKind: VoiceEngineKind,
    languageHint: VoiceLanguageHint,
    polishPreset: VoicePolishPreset
): VoicePanelState = copy(
    phase = VoicePhase.RECORDING,
    engineKind = engineKind,
    languageHint = languageHint,
    polishPreset = polishPreset,
    lockoutReason = VoiceLockoutReason.NONE,
    errorCode = null,
    errorDetail = null,
    elapsedMs = 0L,
    waveformLevels = emptyList(),
    interimText = "",
    rawText = "",
    polishedText = null,
    showingRaw = false,
    polishFellBackNotice = false,
    lastAutoInsertedText = null,
    recognitionLatencyMs = null,
    polishLatencyMs = null,
    isPushToTalkActive = false
)

private fun VoicePanelState.resetAfterCommit(lastAutoInsertedText: String?): VoicePanelState = copy(
    phase = VoicePhase.IDLE,
    errorCode = null,
    errorDetail = null,
    elapsedMs = 0L,
    waveformLevels = emptyList(),
    interimText = "",
    rawText = "",
    polishedText = null,
    showingRaw = false,
    polishFellBackNotice = false,
    lastAutoInsertedText = lastAutoInsertedText,
    isPushToTalkActive = false
)
