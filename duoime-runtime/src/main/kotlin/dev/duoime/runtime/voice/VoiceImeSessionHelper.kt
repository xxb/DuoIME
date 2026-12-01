// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.voice

import android.Manifest
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.content.ContextCompat
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.voice.VoiceEngineKind
import dev.duoime.core.voice.VoiceErrorCode
import dev.duoime.core.voice.VoiceLanguageHint
import dev.duoime.core.voice.VoiceLockoutReason
import dev.duoime.core.voice.VoicePanelState
import dev.duoime.core.voice.VoicePhase
import dev.duoime.core.voice.VoicePolishPreset
import dev.duoime.core.voice.VoiceRecognizer
import dev.duoime.core.voice.VoiceRecognizerStatus
import dev.duoime.core.voice.VoiceTextPolisher
import dev.duoime.core.voice.VoiceTranscriptPostProcessor
import dev.duoime.core.voice.VoiceUiAction
import dev.duoime.embed.GuardedEditorAction
import dev.duoime.embed.KeyboardController
import dev.duoime.embed.KeyboardUiState
import dev.duoime.engine.voice.offline.OnnxVoiceRecognizer
import dev.duoime.engine.voice.offline.VoiceModelInstaller
import dev.duoime.runtime.host.DuoImeHostBridges
import dev.duoime.runtime.settings.DuoImeSettings
import dev.duoime.runtime.settings.DuoImeSettingsStore
import java.util.concurrent.atomic.AtomicBoolean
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

public const val NO_EDITOR_SESSION: Long = 0L

/**
 * Pure-JVM testable platform boundary for [VoiceImeSessionHelper].
 *
 * Resource ownership contract:
 * - [offlineRecognizer] returns a platform-owned singleton whose native session is unloaded via
 *   [unloadOfflineSessionIfLoaded] on memory pressure and released in [closeResources].
 * - [onlineRecognizer] and [textPolisher] are owned by the injected [DuoImeOnlineVoiceCapability];
 *   callers must NOT close them per utterance.
 */
public interface VoiceSessionPlatform {
    public val isOnlineFlavor: Boolean
    public val canOpenSettings: Boolean

    public fun hasRecordAudioPermission(): Boolean

    public fun launchPermissionRequest(hadPriorPrompt: Boolean = false)

    public fun openAppPermissionSettings()

    public fun openVoiceSettings()

    public fun resolveEffectiveEngine(requested: VoiceEngineKind): VoiceEngineKind

    public fun resolveEffectivePolishPreset(requested: VoicePolishPreset): VoicePolishPreset

    public fun persistQuickSelection(
        engineKind: VoiceEngineKind? = null,
        languageHint: VoiceLanguageHint? = null,
        polishPreset: VoicePolishPreset? = null
    )

    public fun offlineRecognizer(): VoiceRecognizer

    public fun onlineRecognizer(settings: DuoImeSettings): VoiceRecognizer?

    public fun textPolisher(settings: DuoImeSettings): VoiceTextPolisher?

    public fun isOfflineModelMutationInProgress(): Boolean = false

    public fun unloadOfflineSessionIfLoaded()

    public fun cancelOfflineWarmUpIfLoaded(): Unit = Unit

    public fun awaitOfflineSessionUnload(timeoutMs: Long = OnnxVoiceRecognizer.DEFAULT_UNLOAD_AWAIT_MS): Boolean {
        unloadOfflineSessionIfLoaded()
        return true
    }

    public fun reloadOfflineModel(): VoiceRecognizerStatus = VoiceRecognizerStatus.READY

    public fun closeResources()
}

public data class VoiceSessionCallbacks(
    public val settingsProvider: () -> DuoImeSettings,
    public val editorContextProvider: () -> EditorContext?,
    public val currentEditorSessionProvider: () -> Long,
    public val isInputViewActiveProvider: () -> Boolean,
    public val s2tTransform: (String) -> String,
    public val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    public val monotonicClockMs: () -> Long = { System.nanoTime() / NANOS_PER_MS },
    public val permissionChannel: VoicePermissionChannel = VoicePermissionChannel()
) {
    private companion object {
        const val NANOS_PER_MS: Long = 1_000_000L
    }
}

/**
 * Production Android implementation of [VoiceSessionPlatform] delegating microphone permission
 * prompts & settings navigation to [DuoImeHostBridges] and offline/online voice engines to
 * [DuoImeVoiceCapabilities] with zero manifest Activities or network dependencies.
 */
public class RuntimeVoiceSessionPlatform(
    context: Context,
    private val settingsStore: DuoImeSettingsStore,
    private val capabilities: DuoImeVoiceCapabilities = DuoImeVoiceCapabilities(),
    private val hostBridges: DuoImeHostBridges = DuoImeHostBridges(),
    private val isOfflineMutationBusy: () -> Boolean = { false }
) : VoiceSessionPlatform {
    private val appContext: Context = context.applicationContext ?: context
    private val offlineRecognizerLazy: Lazy<VoiceRecognizer> = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        val cap = capabilities.offlineCapability ?: DefaultOfflineVoiceCapability(appContext)
        cap.createRecognizer()
    }

    public override val isOnlineFlavor: Boolean
        get() = capabilities.isOnlineSupported

    public override val canOpenSettings: Boolean
        get() = hostBridges.openSettings != null

    public override fun hasRecordAudioPermission(): Boolean = ContextCompat.checkSelfPermission(
        appContext,
        Manifest.permission.RECORD_AUDIO
    ) == PackageManager.PERMISSION_GRANTED

    public override fun launchPermissionRequest(hadPriorPrompt: Boolean) {
        hostBridges.voicePermissionHost?.requestRecordAudioPermission(hadPriorPrompt)
    }

    public override fun openAppPermissionSettings() {
        if (hostBridges.voicePermissionHost?.openAppPermissionSettings() == true) return
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", appContext.packageName, null)
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { appContext.startActivity(intent) }
    }

    public override fun openVoiceSettings() {
        hostBridges.openSettings?.invoke()
    }

    public override fun resolveEffectiveEngine(requested: VoiceEngineKind): VoiceEngineKind =
        capabilities.resolveEffectiveEngine(requested)

    public override fun resolveEffectivePolishPreset(requested: VoicePolishPreset): VoicePolishPreset =
        capabilities.resolveEffectivePolishPreset(requested)

    public override fun persistQuickSelection(
        engineKind: VoiceEngineKind?,
        languageHint: VoiceLanguageHint?,
        polishPreset: VoicePolishPreset?
    ) {
        settingsStore.updateVoiceQuickSelection(engineKind, languageHint, polishPreset)
    }

    public override fun offlineRecognizer(): VoiceRecognizer = offlineRecognizerLazy.value

    public override fun onlineRecognizer(settings: DuoImeSettings): VoiceRecognizer? =
        capabilities.onlineCapability?.createRecognizer(settings)

    public override fun textPolisher(settings: DuoImeSettings): VoiceTextPolisher? =
        capabilities.onlineCapability?.createTextPolisher(settings)

    public override fun isOfflineModelMutationInProgress(): Boolean = isOfflineMutationBusy()

    public override fun unloadOfflineSessionIfLoaded() {
        if (offlineRecognizerLazy.isInitialized()) {
            runCatching { offlineRecognizerLazy.value.unloadSession() }
        }
    }

    public override fun cancelOfflineWarmUpIfLoaded() {
        if (offlineRecognizerLazy.isInitialized()) {
            runCatching { offlineRecognizerLazy.value.cancelWarmUp() }
        }
    }

    public override fun awaitOfflineSessionUnload(timeoutMs: Long): Boolean {
        if (!offlineRecognizerLazy.isInitialized()) return true
        val recognizer = offlineRecognizerLazy.value
        return if (recognizer is OnnxVoiceRecognizer) {
            runCatching { recognizer.awaitSessionUnload(timeoutMs) }.getOrDefault(false)
        } else {
            runCatching { recognizer.unloadSession() }.isSuccess
        }
    }

    public override fun reloadOfflineModel(): VoiceRecognizerStatus = if (offlineRecognizerLazy.isInitialized()) {
        runCatching { offlineRecognizerLazy.value.reloadModel() }
            .getOrDefault(VoiceRecognizerStatus.ERROR)
    } else if (VoiceModelInstaller.inspectInstalledModel(appContext).isInstalled) {
        VoiceRecognizerStatus.READY
    } else {
        VoiceRecognizerStatus.MODEL_NOT_INSTALLED
    }

    public override fun closeResources() {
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
public class VoiceImeSessionHelper(
    private val scope: CoroutineScope,
    private val controller: KeyboardController,
    private val audioCapture: VoiceAudioCapture,
    private val platform: VoiceSessionPlatform,
    private val callbacks: VoiceSessionCallbacks,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate
) : AutoCloseable {
    private val permissionChannel: VoicePermissionChannel = callbacks.permissionChannel
    private val _state = MutableStateFlow(
        buildInitialVoicePanelState(callbacks.settingsProvider(), platform, currentLockoutReason())
    )
    public val state: StateFlow<VoicePanelState> = _state.asStateFlow()

    public val isRecording: Boolean
        get() = _state.value.phase == VoicePhase.RECORDING

    private val pushToTalkFlag = AtomicBoolean(false)
    private val mutationGate = VoiceOfflineMutationGate(platform, mainDispatcher)
    private val previewCache = VoicePreviewCache()
    private val permissionCoordinator = createVoicePermissionCoordinator(
        scope = scope,
        mainDispatcher = mainDispatcher,
        platform = platform,
        permissionChannel = permissionChannel,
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

    public fun start() {
        if (collectorJob != null) return
        collectorJob = scope.launch(mainDispatcher) {
            controller.uiState.collect(::handleControllerUiState)
        }
        permissionJob = scope.launch(mainDispatcher) {
            permissionChannel.signals.collect {
                if (isSessionActive()) permissionCoordinator.scheduleConsume()
            }
        }
    }

    public fun onInputViewActive() {
        syncSettingsIntoState()
        if (platform.hasRecordAudioPermission()) {
            permissionCoordinator.onGranted()
            _state.value = _state.value.clearStalePermissionError()
        }
        if (permissionChannel.hasPending() && isSessionActive()) {
            permissionCoordinator.scheduleConsume()
        }
    }

    public fun onEditorContextUpdated() {
        val lockout = currentLockoutReason()
        if (lockout != VoiceLockoutReason.NONE) {
            abortActiveSession(clearUndo = true, lockoutOverride = lockout)
        }
    }

    public fun onSettingsUpdated() {
        syncSettingsIntoState()
        onEditorContextUpdated()
    }

    public fun onSelectionExternallyChanged() {
        clearUndoBannerAndMetrics()
    }

    public fun onUiAction(action: VoiceUiAction) {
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

    public fun abortActiveSession(clearUndo: Boolean, lockoutOverride: VoiceLockoutReason? = null) {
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
    public fun onTrimMemory(level: Int) {
        val shouldTrim = level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        if (shouldTrim) {
            unloadIdleRecognizerSession()
        }
    }

    public fun onLowMemory() {
        unloadIdleRecognizerSession()
    }

    public fun isOfflineModelMutationInProgress(): Boolean = mutationGate.isInProgress()

    public suspend fun beginOfflineModelMutation(
        timeoutMs: Long = OnnxVoiceRecognizer.DEFAULT_UNLOAD_AWAIT_MS
    ): Boolean = mutationGate.begin(timeoutMs) {
        val cur = _state.value
        if (cur.isActiveOfflineTurn()) {
            abortActiveSession(clearUndo = false)
        }
    }

    public fun endOfflineModelMutation(): Unit = mutationGate.end()

    public fun onOfflineModelChanged() {
        val status = runCatching { platform.reloadOfflineModel() }.getOrDefault(VoiceRecognizerStatus.ERROR)
        if (status == VoiceRecognizerStatus.READY) {
            scope.launch(mainDispatcher) { _state.value = _state.value.clearStaleNoModelError() }
        }
    }

    public fun onDestroy() {
        abortActiveSession(clearUndo = true)
        collectorJob?.cancel()
        collectorJob = null
        permissionJob?.cancel()
        permissionJob = null
        permissionCoordinator.clear()
        permissionChannel.clear()
        platform.closeResources()
    }

    public override fun close() {
        onDestroy()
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

    private fun handleControllerUiState(uiState: KeyboardUiState) {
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

    private fun currentLockoutReason(uiState: KeyboardUiState = controller.uiState.value): VoiceLockoutReason =
        resolveVoiceLockoutAcrossContexts(uiState, callbacks.editorContextProvider())

    private fun canOperateOnSession(capturedSessionToken: Long): Boolean {
        if (!callbacks.isInputViewActiveProvider()) return false
        val liveSession = callbacks.currentEditorSessionProvider()
        if (capturedSessionToken <= NO_EDITOR_SESSION || liveSession != capturedSessionToken) return false
        return currentLockoutReason() == VoiceLockoutReason.NONE
    }

    public companion object {
        private const val MAX_WAVEFORM_BARS: Int = 24
        public const val MIN_UTTERANCE_MS: Long = 200L
    }
}
