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
import dev.duoime.core.model.KeyAction
import dev.duoime.core.voice.VoiceEngineKind
import dev.duoime.core.voice.VoiceErrorCode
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
    @Suppress("UnusedPrivateProperty")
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
 * Encapsulates inline voice audio capture, 3-point lockout enforcement, `editorSessionToken`
 * fencing, runtime `RECORD_AUDIO` permission delivery, strict single-pass S2T post-processing,
 * direct auto-insert (with Stage-2 LLM polish + inline `[Use raw]` escape + `[Undo]`), ordered
 * busy-state typing key buffering, and IME lifecycle / `onTrimMemory` cleanup.
 */
@Suppress("TooManyFunctions")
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
    private val permissionCoordinator = createVoicePermissionCoordinator(
        scope = scope,
        mainDispatcher = mainDispatcher,
        platform = platform,
        permissionChannel = permissionChannel,
        controller = controller,
        callbacks = callbacks,
        currentLockoutReason = ::currentLockoutReason,
        abortForLockout = { abortActiveSession(clearUndo = true, lockoutOverride = it) },
        onPermissionGrantedNotice = ::handlePermissionGrantedNotice,
        showPermissionError = { code -> setVoiceErrorState(code) }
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
    private var activePolishingCanonicalRaw: String = ""
    private var activePolishingSessionToken: Long = NO_EDITOR_SESSION
    private var lastAutoInsertSessionToken: Long = NO_EDITOR_SESSION
    private var autoPromptedPermissionThisSession: Boolean = false
    private var lastObservedVariant: ChineseVariant = controller.uiState.value.prefs.variant
    private val navObserver = VoiceNavigationObserver(controller.uiState.value)
    private val bannerTimer = VoiceBannerTimer(scope, mainDispatcher)
    private val submitCoordinator = VoicePostCommitCoordinator()
    private val queuedTypingKeys = VoiceTypingKeyQueue(MAX_QUEUED_TYPING_KEYS)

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
        autoPromptedPermissionThisSession = false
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
            VoiceUiAction.StartRecording -> startRecordingIfAllowed(pushToTalk = false)
            VoiceUiAction.StartPushToTalk -> startRecordingIfAllowed(pushToTalk = true)
            VoiceUiAction.StopRecording -> stopRecordingIfActive()
            VoiceUiAction.Cancel -> abortActiveSession(clearUndo = false)
            VoiceUiAction.InsertRaw -> insertRawDuringPolishing()
            VoiceUiAction.SubmitEnter -> handlePostCommitSubmit(GuardedEditorAction.ENTER)
            VoiceUiAction.SubmitNewline -> handlePostCommitSubmit(GuardedEditorAction.NEWLINE)
            VoiceUiAction.UndoLastInsert -> performUndoLastInsert()
            VoiceUiAction.ClearUndoBanner -> clearInlineNoticeAndError()
            is VoiceUiAction.BufferKeyWhileBusy -> handleBufferedTypingKey(action.action)
            VoiceUiAction.RequestPermission -> permissionCoordinator.launchIfUnlocked()
            VoiceUiAction.OpenAppSettings -> platform.openAppPermissionSettings()
            VoiceUiAction.OpenVoiceSettings -> platform.openVoiceSettings()
        }
    }

    public fun abortActiveSession(clearUndo: Boolean, lockoutOverride: VoiceLockoutReason? = null) {
        activeTurnId++
        submitCoordinator.clear()
        queuedTypingKeys.clear()
        bannerTimer.cancel()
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
        clearPolishingCache()
        if (clearUndo) {
            lastAutoInsertSessionToken = NO_EDITOR_SESSION
            autoPromptedPermissionThisSession = false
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

    private fun clearPolishingCache() {
        activePolishingCanonicalRaw = ""
        activePolishingSessionToken = NO_EDITOR_SESSION
    }

    private fun scheduleBannerDismiss(delayMs: Long) {
        bannerTimer.schedule(delayMs) {
            if (!_state.value.isBusy) {
                clearInlineNoticeAndError()
            }
        }
    }

    private fun clearUndoBannerAndMetrics() {
        bannerTimer.cancel()
        val cur = _state.value
        if (cur.lastAutoInsertedText != null ||
            lastAutoInsertSessionToken != NO_EDITOR_SESSION ||
            cur.recognitionLatencyMs != null ||
            cur.polishLatencyMs != null ||
            cur.permissionGrantedNotice
        ) {
            lastAutoInsertSessionToken = NO_EDITOR_SESSION
            _state.value = cur.copy(
                lastAutoInsertedText = null,
                recognitionLatencyMs = null,
                polishLatencyMs = null,
                permissionGrantedNotice = false
            )
        }
    }

    private fun clearInlineNoticeAndError() {
        bannerTimer.cancel()
        val cur = _state.value
        if (cur.isBusy) return
        lastAutoInsertSessionToken = NO_EDITOR_SESSION
        if (cur.phase == VoicePhase.ERROR ||
            cur.lastAutoInsertedText != null ||
            cur.recognitionLatencyMs != null ||
            cur.polishLatencyMs != null ||
            cur.permissionGrantedNotice
        ) {
            _state.value = cur.copy(
                phase = VoicePhase.IDLE,
                errorCode = null,
                errorDetail = null,
                lastAutoInsertedText = null,
                recognitionLatencyMs = null,
                polishLatencyMs = null,
                permissionGrantedNotice = false
            )
        }
    }

    private fun handlePermissionGrantedNotice(showReadyHint: Boolean) {
        val cleared = _state.value.clearStalePermissionError()
        if (showReadyHint && !cleared.isBusy) {
            _state.value = cleared.copy(permissionGrantedNotice = true)
            scheduleBannerDismiss(TRANSIENT_NOTICE_TIMEOUT_MS)
        } else {
            _state.value = cleared.copy(permissionGrantedNotice = false)
        }
    }

    private fun handleControllerUiState(uiState: KeyboardUiState) {
        val lockout = currentLockoutReason(uiState)
        if (lockout != VoiceLockoutReason.NONE) {
            if (_state.value.needsLockoutAbort(lockout)) {
                abortActiveSession(clearUndo = true, lockoutOverride = lockout)
            }
        } else if (_state.value.lockoutReason != VoiceLockoutReason.NONE) {
            _state.value = _state.value.copy(lockoutReason = VoiceLockoutReason.NONE)
        }

        if (navObserver.shouldAbortRecordingOn(uiState)) {
            abortRecordingIfActiveForNavigation()
        }

        val currentVariant = uiState.prefs.variant
        if (currentVariant != lastObservedVariant) {
            lastObservedVariant = currentVariant
            recomputePolishingRawForVariant(currentVariant)
        }
    }

    private fun abortRecordingIfActiveForNavigation() {
        if (_state.value.phase == VoicePhase.RECORDING) {
            abortActiveSession(clearUndo = false)
        } else if (!_state.value.isBusy) {
            clearInlineNoticeAndError()
        }
    }

    private fun startRecordingIfAllowed(pushToTalk: Boolean) {
        syncSettingsIntoState()
        val lockout = currentLockoutReason()
        if (lockout != VoiceLockoutReason.NONE) {
            abortActiveSession(clearUndo = true, lockoutOverride = lockout)
            setVoiceErrorState(VoiceErrorCode.LOCKED_OUT)
            return
        }
        val startSession = callbacks.currentEditorSessionProvider()
        if (!callbacks.isInputViewActiveProvider() || startSession <= NO_EDITOR_SESSION) return
        if (!platform.hasRecordAudioPermission()) {
            handleMissingPermissionOnStart(pushToTalk = pushToTalk)
            return
        }
        if (_state.value.isBusy) return
        if (!pushToTalk && controller.uiState.value.derived.drawerOpen) {
            controller.toggleDrawer()
        }

        val settings = callbacks.settingsProvider()
        val effectiveEngine = platform.resolveEffectiveEngine(settings.voiceEngineKind)
        val effectivePolish = platform.resolveEffectivePolishPreset(settings.voicePolishPreset)
        val langHint = settings.voiceLanguageHint
        if (effectiveEngine == VoiceEngineKind.OFFLINE && isOfflineModelMutationInProgress()) {
            setVoiceErrorState(VoiceErrorCode.RECOGNITION_FAILED, OFFLINE_MUTATION_BUSY_DETAIL)
            return
        }

        launchCaptureTurn(
            startSession = startSession,
            effectiveEngine = effectiveEngine,
            langHint = langHint,
            effectivePolish = effectivePolish,
            pushToTalk = pushToTalk
        )
    }

    private fun handleMissingPermissionOnStart(pushToTalk: Boolean) {
        val code = permissionCoordinator.currentErrorCode()
        setVoiceErrorState(code)
        if (!pushToTalk && !permissionCoordinator.permanentlyDenied && !autoPromptedPermissionThisSession) {
            autoPromptedPermissionThisSession = true
            permissionCoordinator.launchPrompt()
        }
    }

    private fun launchCaptureTurn(
        startSession: Long,
        effectiveEngine: VoiceEngineKind,
        langHint: dev.duoime.core.voice.VoiceLanguageHint,
        effectivePolish: VoicePolishPreset,
        pushToTalk: Boolean
    ) {
        val turnId = ++activeTurnId
        submitCoordinator.clear()
        queuedTypingKeys.clear()
        bannerTimer.cancel()
        pushToTalkFlag.set(pushToTalk)
        livePreview.reset()
        clearPolishingCache()

        activeCaptureHandle?.requestCancel()
        val captureHandle = VoiceCaptureHandle().also { activeCaptureHandle = it }
        val prevJob = (activeJob ?: retiringJob)?.also { it.cancel() }
        retiringJob = null

        val turn = VoiceTurnSpec(turnId, startSession, effectiveEngine, langHint, effectivePolish)
        livePreview.warmUpIfEnabled(turn)
        _state.value = _state.value.resetForRecording(effectiveEngine, langHint, effectivePolish, pushToTalk)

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
                setVoiceErrorState(VoiceErrorCode.AUDIO_UNAVAILABLE)
                flushQueuedTypingKeysIfSessionValid(turn.startSession)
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

    private suspend fun processCompletedAudio(turn: VoiceTurnSpec, capture: VoiceCaptureResult.Completed) {
        processCompletedVoiceAudio(
            turn = turn,
            capture = capture,
            platform = platform,
            controller = controller,
            callbacks = callbacks,
            stateFlow = _state,
            submitCoordinator = submitCoordinator,
            isOfflineMutationBusy = ::isOfflineModelMutationInProgress,
            canOperateOnSession = ::canOperateOnSession,
            isTurnActive = { turn.turnId == activeTurnId },
            onAbortInvalidSession = { abortActiveSession(clearUndo = true) },
            onEmptyCapture = { code, elapsed -> handleEmptyCaptureOrTranscript(turn, code, elapsed) },
            onRecognitionError = { code, detail ->
                submitCoordinator.clear()
                setVoiceErrorState(code, detail)
                flushQueuedTypingKeysIfSessionValid(turn.startSession)
            },
            onBeginPolishing = { canonical, session ->
                activePolishingCanonicalRaw = canonical
                activePolishingSessionToken = session
            },
            onCommitResolved = { text, session, postAction ->
                commitTranscriptFenced(
                    text = text,
                    capturedSession = session,
                    recordForUndo = postAction == null,
                    postCommitAction = postAction
                )
            }
        )
    }

    private fun handleEmptyCaptureOrTranscript(
        turn: VoiceTurnSpec,
        fallbackError: VoiceErrorCode,
        elapsedMs: Long? = null
    ) {
        val next = submitCoordinator.resolveEmptyCaptureState(
            currentState = _state.value,
            fallbackError = fallbackError,
            elapsedMs = elapsedMs,
            canDispatch = canOperateOnSession(turn.startSession),
            dispatch = { action ->
                controller.dispatchGuardedEditorAction(
                    action
                ) { canOperateOnSession(turn.startSession) }
            }
        )
        _state.value = next
        if (next.phase == VoicePhase.ERROR && next.errorCode?.isTransientNotice() == true) {
            scheduleBannerDismiss(TRANSIENT_NOTICE_TIMEOUT_MS)
        }
        flushQueuedTypingKeysIfSessionValid(turn.startSession)
    }

    private fun handlePostCommitSubmit(action: GuardedEditorAction) {
        if (currentLockoutReason() != VoiceLockoutReason.NONE) return
        val liveSession = callbacks.currentEditorSessionProvider()
        submitCoordinator.submit(
            action = action,
            cur = _state.value,
            liveSession = liveSession,
            onStopRecording = ::stopRecordingIfActive,
            onResetIdle = { _state.value = _state.value.resetAfterCommit(lastAutoInsertedText = null) },
            onClearUndoBanner = ::clearInlineNoticeAndError,
            canDispatchForSession = ::canOperateOnSession,
            onDispatchGuarded = { act, sess ->
                controller.dispatchGuardedEditorAction(act) { canOperateOnSession(sess) }
            }
        )
    }

    private fun handleBufferedTypingKey(action: KeyAction) {
        when (_state.value.phase) {
            VoicePhase.RECORDING -> {
                stopRecordingIfActive()
                queuedTypingKeys.enqueue(action)
            }
            VoicePhase.TRANSCRIBING, VoicePhase.POLISHING -> queuedTypingKeys.enqueue(action)
            VoicePhase.IDLE, VoicePhase.ERROR -> {
                clearInlineNoticeAndError()
                controller.dispatchKeyAction(action)
            }
        }
    }

    private fun flushQueuedTypingKeysIfSessionValid(capturedSession: Long) {
        val buffered = queuedTypingKeys.drain()
        if (buffered.isEmpty() || !canOperateOnSession(capturedSession)) return
        for (action in buffered) {
            controller.dispatchKeyAction(action)
        }
    }

    private fun insertRawDuringPolishing() {
        val cur = _state.value
        if (cur.phase != VoicePhase.POLISHING) return
        val text = cur.rawText
        val session = activePolishingSessionToken
        val postAction = submitCoordinator.consume()
        activeTurnId++
        activeJob?.cancel()
        activeJob = null
        clearPolishingCache()
        commitTranscriptFenced(
            text = text,
            capturedSession = session,
            recordForUndo = postAction == null,
            postCommitAction = postAction
        )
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
        clearPolishingCache()
        val bufferedKeys = queuedTypingKeys.drain()
        val shouldRecordUndo = recordForUndo && postCommitAction == null && bufferedKeys.isEmpty()
        lastAutoInsertSessionToken = NO_EDITOR_SESSION
        bannerTimer.cancel()
        _state.value = _state.value.resetAfterCommit(lastAutoInsertedText = null)
        controller.commitVoiceText(
            text = text,
            keepPanelOpen = false,
            canExecute = { canOperateOnSession(capturedSession) },
            onResult = { committed ->
                if (commitTurnId != activeTurnId) return@commitVoiceText
                if (committed && canOperateOnSession(capturedSession)) {
                    if (shouldRecordUndo) {
                        lastAutoInsertSessionToken = capturedSession
                        _state.value = _state.value.copy(lastAutoInsertedText = text)
                        scheduleBannerDismiss(UNDO_BANNER_TIMEOUT_MS)
                    }
                } else if (!committed) {
                    lastAutoInsertSessionToken = NO_EDITOR_SESSION
                    _state.value = _state.value.copy(lastAutoInsertedText = null)
                }
            },
            postCommitAction = postCommitAction
        )
        if (postCommitAction == null && bufferedKeys.isNotEmpty() && canOperateOnSession(capturedSession)) {
            for (action in bufferedKeys) {
                controller.dispatchKeyAction(action)
            }
        }
    }

    private fun performUndoLastInsert() {
        bannerTimer.cancel()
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

    private fun setVoiceErrorState(code: VoiceErrorCode, detail: String? = null) {
        bannerTimer.cancel()
        _state.value = _state.value.withVoiceError(code, detail)
        if (code.isTransientNotice()) {
            scheduleBannerDismiss(TRANSIENT_NOTICE_TIMEOUT_MS)
        }
    }

    private fun stopRecordingIfActive() {
        if (_state.value.phase != VoicePhase.RECORDING) return
        pushToTalkFlag.set(false)
        livePreview.cancel()
        activeCaptureHandle?.requestStop()
    }

    private fun recomputePolishingRawForVariant(variant: ChineseVariant) {
        val cur = _state.value
        if (cur.phase != VoicePhase.POLISHING || activePolishingCanonicalRaw.isEmpty()) return
        val updatedRaw = VoiceTranscriptPostProcessor.applySinglePassVariant(
            cleanedText = activePolishingCanonicalRaw,
            targetVariant = variant,
            alreadyInTargetVariant = false,
            s2tTransform = callbacks.s2tTransform
        )
        _state.value = cur.copy(rawText = updatedRaw)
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
        public const val MAX_QUEUED_TYPING_KEYS: Int = 32
        public const val MIN_UTTERANCE_MS: Long = 200L
        public const val UNDO_BANNER_TIMEOUT_MS: Long = 5_000L
        public const val TRANSIENT_NOTICE_TIMEOUT_MS: Long = 2_000L
    }
}
