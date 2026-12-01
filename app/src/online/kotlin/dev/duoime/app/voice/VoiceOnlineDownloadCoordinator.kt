// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.voice

import android.content.Context
import androidx.compose.runtime.Immutable
import dev.duoime.app.DuoImeAppRuntime
import dev.duoime.engine.voice.offline.VoiceModelImportFailureReason
import dev.duoime.engine.voice.offline.VoiceModelImportResult
import dev.duoime.engine.voice.offline.VoiceModelInstaller
import dev.duoime.engine.voice.online.VoiceDownloadFailureReason
import dev.duoime.engine.voice.online.VoiceDownloadResult
import dev.duoime.engine.voice.online.VoiceDownloadableModelId
import dev.duoime.engine.voice.online.VoiceModelHttpsDownloader
import dev.duoime.runtime.download.ModelDownloadFailureKind
import dev.duoime.runtime.download.ModelDownloadFeedback
import dev.duoime.runtime.download.ModelDownloadPhase
import dev.duoime.runtime.download.ModelDownloadUiState
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class VoiceDownloadPhase {
    IDLE,
    DOWNLOADING,
    INSTALLING
}

@Immutable
internal sealed interface VoiceDownloadUiFeedback {
    data class Installed(val displayName: String) : VoiceDownloadUiFeedback

    data object Cancelled : VoiceDownloadUiFeedback

    data class DownloadFailed(val reason: VoiceDownloadFailureReason) : VoiceDownloadUiFeedback

    data class InstallFailed(val reason: VoiceModelImportFailureReason) : VoiceDownloadUiFeedback
}

@Immutable
internal data class VoiceDownloadUiState(
    val activeModelId: VoiceDownloadableModelId? = null,
    val phase: VoiceDownloadPhase = VoiceDownloadPhase.IDLE,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = 0L,
    val fraction: Float = 0f,
    val feedback: VoiceDownloadUiFeedback? = null
) {
    val isBusy: Boolean
        get() = phase != VoiceDownloadPhase.IDLE
}

/**
 * Coordinates one-tap HTTPS offline ASR model downloads (`online` flavor only), verifying pinned
 * SHA-256 checksums before handing files to [VoiceWorkspaceCoordinator.installDownloadedFiles] for
 * ORT smoke-probe validation and atomic swap.
 */
internal object VoiceOnlineDownloadCoordinator {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _uiState = MutableStateFlow(VoiceDownloadUiState())
    val uiState: StateFlow<VoiceDownloadUiState> = _uiState.asStateFlow()
    private val _runtimeUiState = MutableStateFlow(ModelDownloadUiState())
    val runtimeUiState: StateFlow<ModelDownloadUiState> = _runtimeUiState.asStateFlow()

    private val lock = Any()
    private var activeJob: Job? = null

    fun startDownload(context: Context, modelId: VoiceDownloadableModelId, licenseConsentAccepted: Boolean = false) {
        val appContext = context.applicationContext
        val entry = VoiceModelHttpsDownloader.catalogEntry(modelId)
        val runtime = DuoImeAppRuntime.get(appContext)
        synchronized(lock) {
            if (activeJob?.isActive == true || runtime.voiceWorkspace.uiState.value.isBusy) return
            if (entry.requiresFunAsrLicenseConsent && !licenseConsentAccepted) {
                setUiStateLocked(
                    VoiceDownloadUiState(
                        activeModelId = null,
                        phase = VoiceDownloadPhase.IDLE,
                        feedback = VoiceDownloadUiFeedback.DownloadFailed(VoiceDownloadFailureReason.CONSENT_REQUIRED)
                    )
                )
                return
            }
            val retiringJob = activeJob
            setUiStateLocked(
                VoiceDownloadUiState(
                    activeModelId = modelId,
                    phase = VoiceDownloadPhase.DOWNLOADING,
                    bytesDownloaded = 0L,
                    totalBytes = entry.totalExpectedBytes,
                    fraction = 0f,
                    feedback = null
                )
            )
            activeJob = scope.launch {
                val myJob = currentCoroutineContext().job
                runDownloadAndInstall(appContext, modelId, licenseConsentAccepted, myJob, retiringJob)
            }
        }
    }

    fun cancelDownload() {
        synchronized(lock) {
            activeJob?.cancel()
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun runDownloadAndInstall(
        appContext: Context,
        modelId: VoiceDownloadableModelId,
        licenseConsentAccepted: Boolean,
        myJob: Job,
        retiringJob: Job?
    ) {
        val entry = VoiceModelHttpsDownloader.catalogEntry(modelId)
        val workspaceParent = VoiceModelInstaller.userModelDir(appContext).parentFile
        var downloadDir: File? = null
        var keepPartialCache = false
        try {
            retiringJob?.cancelAndJoin()
            if (workspaceParent == null) {
                finishStateIfCurrent(myJob, VoiceDownloadUiFeedback.DownloadFailed(VoiceDownloadFailureReason.IO_ERROR))
                return
            }
            workspaceParent.mkdirs()
            val cacheDirName = ".voice_dl_${modelId.name.lowercase()}"
            val stagedDir = File(workspaceParent, cacheDirName).also { downloadDir = it }
            pruneStaleDownloadDirs(workspaceParent, excludeName = cacheDirName)
            val result = VoiceModelHttpsDownloader.downloadModelFiles(
                entry = entry,
                destDir = stagedDir,
                licenseConsentAccepted = licenseConsentAccepted,
                preservePartialOnInterrupt = true,
                onProgress = { progress ->
                    updateStateIfCurrent(myJob) { cur ->
                        cur.copy(
                            bytesDownloaded = progress.bytesDownloaded,
                            totalBytes = progress.totalBytes,
                            fraction = progress.fraction
                        )
                    }
                },
                ioDispatcher = Dispatchers.IO
            )
            keepPartialCache = shouldPreservePartialCache(result)
            handleDownloadOutcome(appContext, entry.displayName, result, myJob)
        } catch (_: CancellationException) {
            keepPartialCache = true
            finishStateIfCurrent(myJob, VoiceDownloadUiFeedback.Cancelled)
        } catch (_: Exception) {
            keepPartialCache = true
            finishStateIfCurrent(myJob, VoiceDownloadUiFeedback.DownloadFailed(VoiceDownloadFailureReason.IO_ERROR))
        } finally {
            if (!keepPartialCache) {
                downloadDir?.let { dir ->
                    withContext(NonCancellable + Dispatchers.IO) {
                        if (dir.exists()) {
                            runCatching { dir.deleteRecursively() }
                        }
                    }
                }
            }
            synchronized(lock) {
                if (activeJob === myJob) {
                    activeJob = null
                }
            }
        }
    }

    private fun shouldPreservePartialCache(result: VoiceDownloadResult): Boolean = when (result) {
        VoiceDownloadResult.Cancelled -> true
        is VoiceDownloadResult.Success -> false
        is VoiceDownloadResult.Failure -> when (result.reason) {
            VoiceDownloadFailureReason.NETWORK_ERROR,
            VoiceDownloadFailureReason.HTTP_ERROR,
            VoiceDownloadFailureReason.TIMEOUT,
            VoiceDownloadFailureReason.IO_ERROR -> true
            VoiceDownloadFailureReason.CONSENT_REQUIRED,
            VoiceDownloadFailureReason.UNSAFE_URL,
            VoiceDownloadFailureReason.SIZE_LIMIT_EXCEEDED,
            VoiceDownloadFailureReason.SHA256_MISMATCH -> false
        }
    }

    private suspend fun handleDownloadOutcome(
        appContext: Context,
        displayName: String,
        result: VoiceDownloadResult,
        myJob: Job
    ) {
        when (result) {
            VoiceDownloadResult.Cancelled -> finishStateIfCurrent(myJob, VoiceDownloadUiFeedback.Cancelled)
            is VoiceDownloadResult.Failure -> finishStateIfCurrent(
                myJob,
                VoiceDownloadUiFeedback.DownloadFailed(result.reason)
            )
            is VoiceDownloadResult.Success -> {
                updateStateIfCurrent(myJob) { cur ->
                    cur.copy(phase = VoiceDownloadPhase.INSTALLING, fraction = 1f)
                }
                val installed = DuoImeAppRuntime.get(appContext).voiceWorkspace.installDownloadedFiles(
                    modelFile = result.modelFile,
                    tokensFile = result.tokensFile
                )
                val feedback = when (installed) {
                    is VoiceModelImportResult.Success -> VoiceDownloadUiFeedback.Installed(displayName)
                    is VoiceModelImportResult.Failure -> VoiceDownloadUiFeedback.InstallFailed(installed.reason)
                }
                finishStateIfCurrent(myJob, feedback)
            }
        }
    }

    private fun updateStateIfCurrent(myJob: Job, transform: (VoiceDownloadUiState) -> VoiceDownloadUiState) {
        synchronized(lock) {
            if (activeJob === myJob) {
                setUiStateLocked(transform(_uiState.value))
            }
        }
    }

    private fun finishStateIfCurrent(myJob: Job, feedback: VoiceDownloadUiFeedback) {
        synchronized(lock) {
            if (activeJob === myJob) {
                setUiStateLocked(
                    VoiceDownloadUiState(
                        activeModelId = null,
                        phase = VoiceDownloadPhase.IDLE,
                        feedback = feedback
                    )
                )
            }
        }
    }

    private fun setUiStateLocked(next: VoiceDownloadUiState) {
        _uiState.value = next
        _runtimeUiState.value = next.toRuntimeUiState()
    }

    private fun VoiceDownloadUiState.toRuntimeUiState(): ModelDownloadUiState = ModelDownloadUiState(
        activeModelId = activeModelId?.name,
        phase = when (phase) {
            VoiceDownloadPhase.IDLE -> ModelDownloadPhase.IDLE
            VoiceDownloadPhase.DOWNLOADING -> ModelDownloadPhase.DOWNLOADING
            VoiceDownloadPhase.INSTALLING -> ModelDownloadPhase.INSTALLING
        },
        bytesDownloaded = bytesDownloaded,
        totalBytes = totalBytes,
        fraction = fraction,
        feedback = when (val fb = feedback) {
            null -> null
            is VoiceDownloadUiFeedback.Installed -> ModelDownloadFeedback.Installed(fb.displayName)
            VoiceDownloadUiFeedback.Cancelled -> ModelDownloadFeedback.Cancelled
            is VoiceDownloadUiFeedback.DownloadFailed -> ModelDownloadFeedback.Failed(
                kind = fb.reason.toRuntimeFailureKind(),
                detail = fb.reason.name
            )
            is VoiceDownloadUiFeedback.InstallFailed -> ModelDownloadFeedback.Failed(
                kind = ModelDownloadFailureKind.INSTALL_FAILED,
                detail = fb.reason.name
            )
        }
    )

    private fun VoiceDownloadFailureReason.toRuntimeFailureKind(): ModelDownloadFailureKind = when (this) {
        VoiceDownloadFailureReason.CONSENT_REQUIRED -> ModelDownloadFailureKind.CONSENT_REQUIRED
        VoiceDownloadFailureReason.UNSAFE_URL -> ModelDownloadFailureKind.UNSAFE_URL
        VoiceDownloadFailureReason.HTTP_ERROR -> ModelDownloadFailureKind.HTTP_ERROR
        VoiceDownloadFailureReason.NETWORK_ERROR -> ModelDownloadFailureKind.NETWORK_ERROR
        VoiceDownloadFailureReason.TIMEOUT -> ModelDownloadFailureKind.TIMEOUT
        VoiceDownloadFailureReason.SHA256_MISMATCH -> ModelDownloadFailureKind.SHA256_MISMATCH
        VoiceDownloadFailureReason.SIZE_LIMIT_EXCEEDED -> ModelDownloadFailureKind.SIZE_LIMIT_EXCEEDED
        VoiceDownloadFailureReason.IO_ERROR -> ModelDownloadFailureKind.IO_ERROR
    }

    private fun pruneStaleDownloadDirs(parent: File, excludeName: String) {
        val children = parent.listFiles() ?: return
        for (child in children) {
            if (child.isDirectory && child.name.startsWith(".voice_dl_") && child.name != excludeName) {
                runCatching { child.deleteRecursively() }
            }
        }
    }
}
