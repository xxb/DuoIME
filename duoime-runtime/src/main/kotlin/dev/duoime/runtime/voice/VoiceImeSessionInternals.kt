// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.voice

import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.KeyAction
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
import dev.duoime.core.voice.VoiceTextPolisher
import dev.duoime.core.voice.VoiceTranscriptPostProcessor
import dev.duoime.core.voice.resolveVoiceLockoutReason
import dev.duoime.embed.GuardedEditorAction
import dev.duoime.embed.KeyboardController
import dev.duoime.embed.KeyboardUiState
import dev.duoime.runtime.settings.DuoImeSettings
import dev.duoime.ui.theme.DuoThemePreset
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val OFFLINE_MUTATION_BUSY_DETAIL: String = "Offline model update in progress"

internal class VoiceTypingKeyQueue(private val maxSize: Int) {
    private val items = ArrayDeque<KeyAction>(maxSize)

    fun enqueue(action: KeyAction) {
        if (items.size < maxSize) {
            items.addLast(action)
        }
    }

    fun drain(): List<KeyAction> {
        if (items.isEmpty()) return emptyList()
        val drained = items.toList()
        items.clear()
        return drained
    }

    fun clear() {
        items.clear()
    }
}

internal class VoiceBannerTimer(
    private val scope: CoroutineScope,
    private val mainDispatcher: CoroutineDispatcher
) {
    private var job: Job? = null

    fun cancel() {
        job?.cancel()
        job = null
    }

    fun schedule(delayMs: Long, onTimeout: () -> Unit) {
        cancel()
        job = scope.launch(mainDispatcher) {
            delay(delayMs)
            onTimeout()
        }
    }
}

internal class VoiceNavigationObserver(initial: KeyboardUiState) {
    private var lastDrawerOpen: Boolean = initial.derived.drawerOpen
    private var lastPanel: KeyboardPanel = initial.derived.panel
    private var lastOverlayMode: Boolean = initial.isOverlayMode
    private var lastEngineReady: Boolean = initial.isEngineReady

    fun shouldAbortRecordingOn(uiState: KeyboardUiState): Boolean {
        val drawerOpened = !lastDrawerOpen && uiState.derived.drawerOpen
        val leftPrimaryPanel = uiState.derived.panel != lastPanel && uiState.derived.panel != KeyboardPanel.PRIMARY
        val overlaySwapped = uiState.isOverlayMode != lastOverlayMode
        val engineReloading = lastEngineReady && !uiState.isEngineReady

        lastDrawerOpen = uiState.derived.drawerOpen
        lastPanel = uiState.derived.panel
        lastOverlayMode = uiState.isOverlayMode
        lastEngineReady = uiState.isEngineReady

        return drawerOpened || leftPrimaryPanel || overlaySwapped || engineReloading
    }
}

internal data class VoiceTurnSpec(
    val turnId: Long,
    val startSession: Long,
    val engineKind: VoiceEngineKind,
    val languageHint: VoiceLanguageHint,
    val polishPreset: VoicePolishPreset
)

/**
 * Single-slot pending-action coordinator that coalesces Enter/Newline requests made during capture,
 * recognition, or polishing (giving [GuardedEditorAction.ENTER] precedence and deduplicating
 * repeated Enter taps until the turn finishes or aborts).
 */
internal class VoicePostCommitCoordinator {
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
internal suspend fun resolveVoiceRecognizerOrError(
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
internal suspend fun runVoicePolishStage(
    turn: VoiceTurnSpec,
    canonical: String,
    displayRaw: String,
    settings: DuoImeSettings,
    polisher: VoiceTextPolisher,
    stateFlow: MutableStateFlow<VoicePanelState>,
    submitCoordinator: VoicePostCommitCoordinator,
    controller: KeyboardController,
    callbacks: VoiceSessionCallbacks,
    isTurnActive: () -> Boolean,
    onCommitResolved: (text: String, session: Long, postCommitAction: GuardedEditorAction?) -> Unit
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

    val liveVariant = controller.uiState.value.prefs.variant
    val cleanedPolished = polishResult?.polishedText
        ?.let(VoiceTranscriptPostProcessor::cleanRawTranscript)
        ?.takeIf { it.isNotEmpty() }
    val resolvedText = if (polishResult != null && !polishResult.fellBackToRaw && cleanedPolished != null) {
        val skipS2t = polishResult.targetVariantApplied && liveVariant == targetVariant
        stateFlow.value = stateFlow.value.copy(polishLatencyMs = polishLatencyMs)
        VoiceTranscriptPostProcessor.applySinglePassVariant(
            cleanedText = cleanedPolished,
            targetVariant = liveVariant,
            alreadyInTargetVariant = skipS2t,
            s2tTransform = callbacks.s2tTransform
        )
    } else {
        stateFlow.value = stateFlow.value.copy(polishLatencyMs = null)
        VoiceTranscriptPostProcessor.applySinglePassVariant(
            cleanedText = canonical,
            targetVariant = liveVariant,
            alreadyInTargetVariant = false,
            s2tTransform = callbacks.s2tTransform
        )
    }

    val queued = submitCoordinator.consume()
    onCommitResolved(resolvedText, turn.startSession, queued)
}

internal interface VoicePermissionHostOps {
    fun isInputViewActive(): Boolean
    fun currentSession(): Long
    fun currentUiState(): KeyboardUiState
    fun liveEditorContext(): EditorContext?
    fun currentLockout(uiState: KeyboardUiState): VoiceLockoutReason
    suspend fun awaitActiveEngineReady()
    fun abortForLockout(lockout: VoiceLockoutReason)
    fun onPermissionGrantedNotice(showReadyHint: Boolean)
    fun showPermissionError(code: VoiceErrorCode)
}

@Suppress("LongParameterList")
internal fun createVoicePermissionCoordinator(
    scope: CoroutineScope,
    mainDispatcher: CoroutineDispatcher,
    platform: VoiceSessionPlatform,
    permissionChannel: VoicePermissionChannel,
    controller: KeyboardController,
    callbacks: VoiceSessionCallbacks,
    currentLockoutReason: (KeyboardUiState) -> VoiceLockoutReason,
    abortForLockout: (VoiceLockoutReason) -> Unit,
    onPermissionGrantedNotice: (Boolean) -> Unit,
    showPermissionError: (VoiceErrorCode) -> Unit
): VoicePermissionCoordinator = VoicePermissionCoordinator(
    scope = scope,
    mainDispatcher = mainDispatcher,
    platform = platform,
    permissionChannel = permissionChannel,
    host = object : VoicePermissionHostOps {
        override fun isInputViewActive(): Boolean = callbacks.isInputViewActiveProvider()
        override fun currentSession(): Long = callbacks.currentEditorSessionProvider()
        override fun currentUiState(): KeyboardUiState = controller.uiState.value
        override fun liveEditorContext(): EditorContext? = callbacks.editorContextProvider()
        override fun currentLockout(uiState: KeyboardUiState): VoiceLockoutReason = currentLockoutReason(uiState)
        override suspend fun awaitActiveEngineReady() {
            controller.withActiveEngine { Unit }
        }
        override fun abortForLockout(lockout: VoiceLockoutReason) = abortForLockout(lockout)
        override fun onPermissionGrantedNotice(showReadyHint: Boolean) = onPermissionGrantedNotice(showReadyHint)
        override fun showPermissionError(code: VoiceErrorCode) = showPermissionError(code)
    }
)

@Suppress("LongParameterList")
internal fun createVoiceLivePreviewCoordinator(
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
        override fun isLivePreviewAllowed(turn: VoiceTurnSpec): Boolean = turn.engineKind == VoiceEngineKind.OFFLINE &&
            callbacks.settingsProvider().voiceLivePreview &&
            currentLockoutReason() == VoiceLockoutReason.NONE &&
            !isOfflineMutationBusy() &&
            canOperateOnSession(turn.startSession)
        override fun isSessionStillRecording(turnId: Long, startSession: Long): Boolean =
            turnId == activeTurnIdProvider() &&
                stateFlow.value.phase == VoicePhase.RECORDING &&
                canOperateOnSession(startSession)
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

internal class VoicePermissionCoordinator(
    private val scope: CoroutineScope,
    private val mainDispatcher: CoroutineDispatcher,
    private val platform: VoiceSessionPlatform,
    private val permissionChannel: VoicePermissionChannel,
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
            host.onPermissionGrantedNotice(true)
        } else {
            launchPrompt()
        }
    }

    @Suppress("TooGenericExceptionCaught")
    fun scheduleConsume() {
        val startSession = host.currentSession()
        if (!host.isInputViewActive() || startSession <= NO_EDITOR_SESSION) return
        consumeJob?.cancel()
        consumeJob = scope.launch(mainDispatcher) {
            try {
                host.awaitActiveEngineReady()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // Best-effort engine readiness wait before consuming permission outcome.
            }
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
        val outcome = permissionChannel.consumePending() ?: return
        val uiState = host.currentUiState()
        val lockout = host.currentLockout(uiState)
        val sameEditor = tracker.consumeTargetMatches(host.liveEditorContext() ?: uiState.editorContext)
        when (outcome) {
            VoicePermissionOutcome.Granted -> {
                tracker.onGranted()
                host.onPermissionGrantedNotice(lockout == VoiceLockoutReason.NONE && sameEditor)
            }
            VoicePermissionOutcome.Denied -> applyDenied(false, sameEditor, lockout)
            VoicePermissionOutcome.PermanentlyDenied -> applyDenied(true, sameEditor, lockout)
        }
    }

    private fun applyDenied(permanent: Boolean, sameEditor: Boolean, lockout: VoiceLockoutReason) {
        tracker.onDenied(permanent)
        if (sameEditor && lockout == VoiceLockoutReason.NONE) {
            host.showPermissionError(tracker.currentErrorCode())
        }
    }
}

internal class VoiceOfflineMutationGate(
    private val platform: VoiceSessionPlatform,
    private val mainDispatcher: CoroutineDispatcher
) {
    private val depth = AtomicInteger(0)

    fun isInProgress(): Boolean = depth.get() > 0 || platform.isOfflineModelMutationInProgress()

    suspend fun begin(timeoutMs: Long, abortActiveOfflineTurn: () -> Unit): Boolean {
        depth.incrementAndGet()
        var unloaded = false
        try {
            withContext(mainDispatcher) { abortActiveOfflineTurn() }
            unloaded = runCatching { platform.awaitOfflineSessionUnload(timeoutMs) }.getOrDefault(false)
            return unloaded
        } finally {
            if (!unloaded) end()
        }
    }

    fun end() {
        depth.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
    }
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

internal fun VoicePanelState.isActiveOfflineTurn(): Boolean =
    engineKind == VoiceEngineKind.OFFLINE && (phase == VoicePhase.RECORDING || phase == VoicePhase.TRANSCRIBING)

internal fun VoicePanelState.clearStaleNoModelError(): VoicePanelState =
    if (phase == VoicePhase.ERROR && errorCode == VoiceErrorCode.NO_MODEL && engineKind == VoiceEngineKind.OFFLINE) {
        copy(phase = VoicePhase.IDLE, errorCode = null, errorDetail = null)
    } else {
        this
    }

internal fun resolveVoiceLockoutAcrossContexts(
    uiState: KeyboardUiState,
    liveContext: EditorContext?
): VoiceLockoutReason {
    val liveLockout = resolveVoiceLockoutReason(uiState.derived, liveContext)
    return if (liveLockout != VoiceLockoutReason.NONE) {
        liveLockout
    } else {
        resolveVoiceLockoutReason(uiState.derived, uiState.editorContext)
    }
}

internal fun VoicePanelState.needsLockoutAbort(lockout: VoiceLockoutReason): Boolean = lockoutReason != lockout ||
    phase != VoicePhase.IDLE ||
    lastAutoInsertedText != null ||
    permissionGrantedNotice

internal fun VoicePanelState.clearStalePermissionError(): VoicePanelState =
    if (errorCode == VoiceErrorCode.NO_PERMISSION || errorCode == VoiceErrorCode.PERMISSION_PERMANENTLY_DENIED) {
        copy(phase = VoicePhase.IDLE, errorCode = null, errorDetail = null)
    } else {
        this
    }

internal fun VoicePanelState.enteringPolishing(displayRaw: String): VoicePanelState = copy(
    phase = VoicePhase.POLISHING,
    interimText = "",
    rawText = displayRaw
)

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

internal fun buildInitialVoicePanelState(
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

internal fun VoicePanelState.withVoiceError(code: VoiceErrorCode, detail: String? = null): VoicePanelState = copy(
    phase = VoicePhase.ERROR,
    interimText = "",
    rawText = "",
    errorCode = code,
    errorDetail = detail,
    recognitionLatencyMs = null,
    polishLatencyMs = null,
    isPushToTalkActive = false,
    permissionGrantedNotice = false
)

internal fun VoicePanelState.resetForAbort(clearUndo: Boolean, lockout: VoiceLockoutReason): VoicePanelState {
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
        lastAutoInsertedText = if (keepUndoAndMetrics) lastAutoInsertedText else null,
        recognitionLatencyMs = if (keepUndoAndMetrics) recognitionLatencyMs else null,
        polishLatencyMs = if (keepUndoAndMetrics) polishLatencyMs else null,
        isPushToTalkActive = false,
        permissionGrantedNotice = false
    )
}

internal fun VoicePanelState.resetForRecording(
    engineKind: VoiceEngineKind,
    languageHint: VoiceLanguageHint,
    polishPreset: VoicePolishPreset,
    pushToTalk: Boolean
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
    lastAutoInsertedText = null,
    recognitionLatencyMs = null,
    polishLatencyMs = null,
    isPushToTalkActive = pushToTalk,
    permissionGrantedNotice = false
)

internal fun VoicePanelState.resetAfterCommit(lastAutoInsertedText: String?): VoicePanelState = copy(
    phase = VoicePhase.IDLE,
    errorCode = null,
    errorDetail = null,
    elapsedMs = 0L,
    waveformLevels = emptyList(),
    interimText = "",
    rawText = "",
    lastAutoInsertedText = lastAutoInsertedText,
    isPushToTalkActive = false,
    permissionGrantedNotice = false
)

internal fun VoiceErrorCode.isTransientNotice(): Boolean = this == VoiceErrorCode.TOO_SHORT ||
    this == VoiceErrorCode.EMPTY_SPEECH ||
    this == VoiceErrorCode.LOCKED_OUT

@Suppress("LongParameterList")
internal suspend fun processCompletedVoiceAudio(
    turn: VoiceTurnSpec,
    capture: VoiceCaptureResult.Completed,
    platform: VoiceSessionPlatform,
    controller: KeyboardController,
    callbacks: VoiceSessionCallbacks,
    stateFlow: MutableStateFlow<VoicePanelState>,
    submitCoordinator: VoicePostCommitCoordinator,
    isOfflineMutationBusy: () -> Boolean,
    canOperateOnSession: (Long) -> Boolean,
    isTurnActive: () -> Boolean,
    onAbortInvalidSession: () -> Unit,
    onEmptyCapture: (VoiceErrorCode, Long?) -> Unit,
    onRecognitionError: (VoiceErrorCode, String?) -> Unit,
    onBeginPolishing: (canonical: String, session: Long) -> Unit,
    onCommitResolved: (text: String, session: Long, postCommitAction: GuardedEditorAction?) -> Unit
) {
    if (!canOperateOnSession(turn.startSession)) {
        onAbortInvalidSession()
        return
    }
    if (capture.durationMs < VoiceImeSessionHelper.MIN_UTTERANCE_MS || capture.pcm16.isEmpty()) {
        onEmptyCapture(VoiceErrorCode.TOO_SHORT, capture.durationMs)
        return
    }

    stateFlow.value = stateFlow.value.copy(
        phase = VoicePhase.TRANSCRIBING,
        elapsedMs = capture.durationMs,
        isPushToTalkActive = false
    )

    val settings = callbacks.settingsProvider()
    val recognizer = resolveVoiceRecognizerOrError(
        turn = turn,
        settings = settings,
        platform = platform,
        isOfflineMutationBusy = isOfflineMutationBusy,
        computeDispatcher = callbacks.computeDispatcher,
        isStillValid = { isTurnActive() && canOperateOnSession(turn.startSession) },
        resolveRecognizer = { kind, cfg ->
            when (platform.resolveEffectiveEngine(kind)) {
                VoiceEngineKind.OFFLINE -> platform.offlineRecognizer()
                VoiceEngineKind.ONLINE -> platform.onlineRecognizer(cfg)
            }
        },
        onError = onRecognitionError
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

    if (!isTurnActive() || !canOperateOnSession(turn.startSession)) return
    if (!recognition.isSuccess) {
        onRecognitionError(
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
        onEmptyCapture(VoiceErrorCode.EMPTY_SPEECH, null)
        return
    }

    deliverRecognizedVoiceTranscript(
        turn = turn,
        canonical = canonical,
        displayRaw = displayRaw,
        settings = settings,
        recognitionLatencyMs = recognitionLatencyMs,
        platform = platform,
        controller = controller,
        callbacks = callbacks,
        stateFlow = stateFlow,
        submitCoordinator = submitCoordinator,
        isTurnActive = { isTurnActive() && canOperateOnSession(turn.startSession) },
        onBeginPolishing = onBeginPolishing,
        onCommitResolved = onCommitResolved
    )
}

@Suppress("LongParameterList")
private suspend fun deliverRecognizedVoiceTranscript(
    turn: VoiceTurnSpec,
    canonical: String,
    displayRaw: String,
    settings: DuoImeSettings,
    recognitionLatencyMs: Long,
    platform: VoiceSessionPlatform,
    controller: KeyboardController,
    callbacks: VoiceSessionCallbacks,
    stateFlow: MutableStateFlow<VoicePanelState>,
    submitCoordinator: VoicePostCommitCoordinator,
    isTurnActive: () -> Boolean,
    onBeginPolishing: (canonical: String, session: Long) -> Unit,
    onCommitResolved: (text: String, session: Long, postCommitAction: GuardedEditorAction?) -> Unit
) {
    val polisher = if (platform.isOnlineFlavor && turn.polishPreset != VoicePolishPreset.OFF) {
        withContext(callbacks.computeDispatcher) { platform.textPolisher(settings) }
    } else {
        null
    }
    if (!isTurnActive()) return
    stateFlow.value = stateFlow.value.copy(recognitionLatencyMs = recognitionLatencyMs, polishLatencyMs = null)
    if (polisher != null) {
        onBeginPolishing(canonical, turn.startSession)
        runVoicePolishStage(
            turn = turn,
            canonical = canonical,
            displayRaw = displayRaw,
            settings = settings,
            polisher = polisher,
            stateFlow = stateFlow,
            submitCoordinator = submitCoordinator,
            controller = controller,
            callbacks = callbacks,
            isTurnActive = isTurnActive,
            onCommitResolved = onCommitResolved
        )
    } else {
        onCommitResolved(displayRaw, turn.startSession, submitCoordinator.consume())
    }
}
