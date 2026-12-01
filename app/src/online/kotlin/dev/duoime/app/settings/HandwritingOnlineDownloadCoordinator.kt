// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.settings

import android.content.Context
import androidx.compose.runtime.Immutable
import dev.duoime.app.DuoImeAppRuntime
import dev.duoime.core.model.catalog.ModelCatalog
import dev.duoime.engine.handwriting.HandwritingEngineMetadata
import dev.duoime.engine.handwriting.HandwritingImportFailureReason
import dev.duoime.engine.handwriting.HandwritingImportResult
import dev.duoime.engine.handwriting.HandwritingWorkspaceInstaller
import dev.duoime.model.download.ModelDownloadFailureReason
import dev.duoime.model.download.ModelDownloadResult
import dev.duoime.model.download.ResumableModelDownloader
import dev.duoime.runtime.download.ModelDownloadFailureKind
import dev.duoime.runtime.download.ModelDownloadFeedback
import dev.duoime.runtime.download.ModelDownloadPhase
import dev.duoime.runtime.download.ModelDownloadUiState
import dev.duoime.runtime.handwriting.HandwritingVersionMetadata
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

internal enum class HandwritingDownloadPhase {
    IDLE,
    DOWNLOADING,
    INSTALLING
}

@Immutable
internal sealed interface HandwritingDownloadUiFeedback {
    data class Installed(val displayName: String) : HandwritingDownloadUiFeedback

    data object Cancelled : HandwritingDownloadUiFeedback

    data class DownloadFailed(val reason: ModelDownloadFailureReason) : HandwritingDownloadUiFeedback

    data class InstallFailed(val reason: HandwritingImportFailureReason) : HandwritingDownloadUiFeedback
}

@Immutable
internal data class HandwritingDownloadUiState(
    val phase: HandwritingDownloadPhase = HandwritingDownloadPhase.IDLE,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = 0L,
    val fraction: Float = 0f,
    val feedback: HandwritingDownloadUiFeedback? = null
) {
    val isBusy: Boolean
        get() = phase != HandwritingDownloadPhase.IDLE
}

/**
 * Coordinates resumable HTTPS downloads for the zero-weights `online` flavor handwriting model
 * (`ModelCatalog.PPOCRV5_HANDWRITING`), verifying pinned SHA-256 digests before ORT validation and
 * atomic versioned installation.
 */
internal object HandwritingOnlineDownloadCoordinator {
    private const val CACHE_DIR_NAME: String = ".hw_dl_ppocrv5"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _uiState = MutableStateFlow(HandwritingDownloadUiState())
    val uiState: StateFlow<HandwritingDownloadUiState> = _uiState.asStateFlow()
    private val _runtimeUiState = MutableStateFlow(ModelDownloadUiState())
    val runtimeUiState: StateFlow<ModelDownloadUiState> = _runtimeUiState.asStateFlow()

    private val lock = Any()
    private var activeJob: Job? = null

    fun startDownload(context: Context) {
        val appContext = context.applicationContext
        val entry = ModelCatalog.PPOCRV5_HANDWRITING
        val runtime = DuoImeAppRuntime.get(appContext)
        synchronized(lock) {
            if (activeJob?.isActive == true || runtime.handwritingWorkspace.uiState.value.isBusy) return
            val retiringJob = activeJob
            setUiStateLocked(
                HandwritingDownloadUiState(
                    phase = HandwritingDownloadPhase.DOWNLOADING,
                    bytesDownloaded = 0L,
                    totalBytes = entry.sizeBytes,
                    fraction = 0f,
                    feedback = null
                )
            )
            activeJob = scope.launch {
                val myJob = currentCoroutineContext().job
                runDownloadAndInstall(appContext, myJob, retiringJob)
            }
        }
    }

    fun cancelDownload() {
        synchronized(lock) {
            activeJob?.cancel()
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun runDownloadAndInstall(appContext: Context, myJob: Job, retiringJob: Job?) {
        val entry = ModelCatalog.PPOCRV5_HANDWRITING
        val workspaceRoot = HandwritingWorkspaceInstaller.workspaceRootDir(appContext)
        val cacheDir = File(workspaceRoot, CACHE_DIR_NAME)
        var keepPartialCache = false
        try {
            retiringJob?.cancelAndJoin()
            workspaceRoot.mkdirs()
            val result = ResumableModelDownloader.downloadCatalogEntry(
                entry = entry,
                destDir = cacheDir,
                licenseConsentAccepted = true,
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
            handleOutcome(appContext, cacheDir, result, myJob)
        } catch (_: CancellationException) {
            keepPartialCache = true
            finishStateIfCurrent(myJob, HandwritingDownloadUiFeedback.Cancelled)
        } catch (_: Exception) {
            keepPartialCache = true
            finishStateIfCurrent(
                myJob,
                HandwritingDownloadUiFeedback.DownloadFailed(ModelDownloadFailureReason.IO_ERROR)
            )
        } finally {
            if (!keepPartialCache) {
                withContext(NonCancellable + Dispatchers.IO) {
                    if (cacheDir.exists()) runCatching { cacheDir.deleteRecursively() }
                }
            }
            synchronized(lock) {
                if (activeJob === myJob) {
                    activeJob = null
                }
            }
        }
    }

    private suspend fun handleOutcome(appContext: Context, cacheDir: File, result: ModelDownloadResult, myJob: Job) {
        val entry = ModelCatalog.PPOCRV5_HANDWRITING
        when (result) {
            ModelDownloadResult.Cancelled -> finishStateIfCurrent(myJob, HandwritingDownloadUiFeedback.Cancelled)
            is ModelDownloadResult.Failure -> finishStateIfCurrent(
                myJob,
                HandwritingDownloadUiFeedback.DownloadFailed(result.reason)
            )
            is ModelDownloadResult.Success -> {
                updateStateIfCurrent(myJob) { cur ->
                    cur.copy(phase = HandwritingDownloadPhase.INSTALLING, fraction = 1f)
                }
                val modelFile = result.files[HandwritingEngineMetadata.MODEL_FILE_NAME]
                    ?: File(cacheDir, HandwritingEngineMetadata.MODEL_FILE_NAME)
                val dictFile = result.files[HandwritingEngineMetadata.DICT_FILE_NAME]
                    ?: File(cacheDir, HandwritingEngineMetadata.DICT_FILE_NAME)
                val installed = DuoImeAppRuntime.get(appContext).handwritingWorkspace.installDownloadedFiles(
                    modelFile = modelFile,
                    dictFile = dictFile,
                    metadata = HandwritingVersionMetadata(
                        modelId = entry.modelId,
                        version = entry.version,
                        displayName = entry.displayName,
                        licenseId = entry.licenseId
                    )
                )
                val feedback = when (installed) {
                    is HandwritingImportResult.Success -> HandwritingDownloadUiFeedback.Installed(entry.displayName)
                    is HandwritingImportResult.Failure -> HandwritingDownloadUiFeedback.InstallFailed(installed.reason)
                }
                finishStateIfCurrent(myJob, feedback)
            }
        }
    }

    private fun shouldPreservePartialCache(result: ModelDownloadResult): Boolean = when (result) {
        ModelDownloadResult.Cancelled -> true
        is ModelDownloadResult.Success -> false
        is ModelDownloadResult.Failure -> when (result.reason) {
            ModelDownloadFailureReason.NETWORK_ERROR,
            ModelDownloadFailureReason.HTTP_ERROR,
            ModelDownloadFailureReason.TIMEOUT,
            ModelDownloadFailureReason.IO_ERROR -> true
            ModelDownloadFailureReason.CONSENT_REQUIRED,
            ModelDownloadFailureReason.UNSAFE_URL,
            ModelDownloadFailureReason.SIZE_LIMIT_EXCEEDED,
            ModelDownloadFailureReason.SHA256_MISMATCH -> false
        }
    }

    private fun updateStateIfCurrent(
        myJob: Job,
        transform: (HandwritingDownloadUiState) -> HandwritingDownloadUiState
    ) {
        synchronized(lock) {
            if (activeJob === myJob) {
                setUiStateLocked(transform(_uiState.value))
            }
        }
    }

    private fun finishStateIfCurrent(myJob: Job, feedback: HandwritingDownloadUiFeedback) {
        synchronized(lock) {
            if (activeJob === myJob) {
                setUiStateLocked(
                    HandwritingDownloadUiState(
                        phase = HandwritingDownloadPhase.IDLE,
                        feedback = feedback
                    )
                )
            }
        }
    }

    private fun setUiStateLocked(next: HandwritingDownloadUiState) {
        _uiState.value = next
        _runtimeUiState.value = next.toRuntimeUiState()
    }

    private fun HandwritingDownloadUiState.toRuntimeUiState(): ModelDownloadUiState = ModelDownloadUiState(
        activeModelId = if (phase != HandwritingDownloadPhase.IDLE) ModelCatalog.PPOCRV5_HANDWRITING.modelId else null,
        phase = when (phase) {
            HandwritingDownloadPhase.IDLE -> ModelDownloadPhase.IDLE
            HandwritingDownloadPhase.DOWNLOADING -> ModelDownloadPhase.DOWNLOADING
            HandwritingDownloadPhase.INSTALLING -> ModelDownloadPhase.INSTALLING
        },
        bytesDownloaded = bytesDownloaded,
        totalBytes = totalBytes,
        fraction = fraction,
        feedback = when (val fb = feedback) {
            null -> null
            is HandwritingDownloadUiFeedback.Installed -> ModelDownloadFeedback.Installed(fb.displayName)
            HandwritingDownloadUiFeedback.Cancelled -> ModelDownloadFeedback.Cancelled
            is HandwritingDownloadUiFeedback.DownloadFailed -> ModelDownloadFeedback.Failed(
                kind = fb.reason.toRuntimeFailureKind(),
                detail = fb.reason.name
            )
            is HandwritingDownloadUiFeedback.InstallFailed -> ModelDownloadFeedback.Failed(
                kind = ModelDownloadFailureKind.INSTALL_FAILED,
                detail = fb.reason.name
            )
        }
    )

    private fun ModelDownloadFailureReason.toRuntimeFailureKind(): ModelDownloadFailureKind = when (this) {
        ModelDownloadFailureReason.CONSENT_REQUIRED -> ModelDownloadFailureKind.CONSENT_REQUIRED
        ModelDownloadFailureReason.UNSAFE_URL -> ModelDownloadFailureKind.UNSAFE_URL
        ModelDownloadFailureReason.HTTP_ERROR -> ModelDownloadFailureKind.HTTP_ERROR
        ModelDownloadFailureReason.NETWORK_ERROR -> ModelDownloadFailureKind.NETWORK_ERROR
        ModelDownloadFailureReason.TIMEOUT -> ModelDownloadFailureKind.TIMEOUT
        ModelDownloadFailureReason.SHA256_MISMATCH -> ModelDownloadFailureKind.SHA256_MISMATCH
        ModelDownloadFailureReason.SIZE_LIMIT_EXCEEDED -> ModelDownloadFailureKind.SIZE_LIMIT_EXCEEDED
        ModelDownloadFailureReason.IO_ERROR -> ModelDownloadFailureKind.IO_ERROR
    }
}
