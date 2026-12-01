// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.settings

import android.content.Context
import android.net.Uri
import dev.duoime.app.voice.VoiceImeSessionHelper
import dev.duoime.engine.voice.offline.OnnxVoiceRecognizer
import dev.duoime.engine.voice.offline.VoiceInstalledModelInfo
import dev.duoime.engine.voice.offline.VoiceModelArchitecture
import dev.duoime.engine.voice.offline.VoiceModelImportFailureReason
import dev.duoime.engine.voice.offline.VoiceModelImportResult
import dev.duoime.engine.voice.offline.VoiceModelInstaller
import dev.duoime.engine.voice.offline.VoiceModelLicenseId
import dev.duoime.engine.voice.offline.VoiceModelStagingResult
import dev.duoime.engine.voice.offline.VoiceModelValidationResult
import dev.duoime.engine.voice.offline.VoiceModelWorkspaceManager
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class VoiceWorkspaceBusyOp {
    IMPORTING,
    REMOVING
}

internal sealed interface VoiceWorkspaceFeedback {
    data class Imported(
        val displayName: String,
        val modelSizeBytes: Long,
        val vocabSize: Int,
        val licenseId: VoiceModelLicenseId
    ) : VoiceWorkspaceFeedback

    data object Removed : VoiceWorkspaceFeedback

    data class Failed(
        val reason: VoiceModelImportFailureReason,
        val detail: String,
        val rolledBack: Boolean
    ) : VoiceWorkspaceFeedback
}

internal data class VoiceWorkspaceUiState(
    val isInstalled: Boolean = false,
    val displayName: String? = null,
    val architecture: VoiceModelArchitecture? = null,
    val modelSizeBytes: Long = 0L,
    val vocabSize: Int = 0,
    val licenseId: VoiceModelLicenseId = VoiceModelLicenseId.UNKNOWN,
    val loaded: Boolean = false,
    val busyOp: VoiceWorkspaceBusyOp? = null,
    val feedback: VoiceWorkspaceFeedback? = null
) {
    val isBusy: Boolean
        get() = busyOp != null
}

internal interface VoiceWorkspaceHost {
    fun userModelDir(): File

    fun inspectInstalledModel(): VoiceInstalledModelInfo

    fun validateModel(modelFile: File, tokensFile: File): VoiceModelValidationResult

    suspend fun beginModelMutation(): Boolean

    fun endModelMutation()

    fun notifyLiveOfflineModelChanged()
}

internal class VoiceWorkspaceCoordinatorEngine(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    private val operationMutex = Mutex()
    private val _uiState = MutableStateFlow(VoiceWorkspaceUiState())
    val uiState: StateFlow<VoiceWorkspaceUiState> = _uiState.asStateFlow()

    @Suppress("TooGenericExceptionCaught")
    suspend fun refreshStatus(host: VoiceWorkspaceHost) = operationMutex.withLock {
        try {
            val info = withContext(ioDispatcher) { host.inspectInstalledModel() }
            _uiState.value = _uiState.value.withModelInfo(info)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // Preserve prior state on transient inspection error.
        }
    }

    suspend fun <T> withWorkspaceReadLock(block: suspend () -> T): T = operationMutex.withLock {
        block()
    }

    @Suppress("TooGenericExceptionCaught")
    suspend fun importStaged(
        host: VoiceWorkspaceHost,
        stageToDir: suspend (stageDir: File) -> VoiceModelStagingResult
    ): VoiceModelImportResult = operationMutex.withLock {
        _uiState.value = _uiState.value.copy(busyOp = VoiceWorkspaceBusyOp.IMPORTING, feedback = null)
        var stageDir: File? = null
        try {
            val userDir = withContext(ioDispatcher) { host.userModelDir() }
            val parent = userDir.parentFile
                ?: return@withLock finishFailure(
                    VoiceModelImportFailureReason.IO_ERROR,
                    "Invalid voice workspace directory",
                    rolledBack = false
                )
            val createdStage = withContext(ioDispatcher) {
                parent.mkdirs()
                pruneStaleWorkspaceTempDirs(parent)
                File(parent, ".voice_stage_${System.nanoTime()}")
            }
            stageDir = createdStage

            val staged = withContext(ioDispatcher) { stageToDir(createdStage) }
            if (staged is VoiceModelStagingResult.Failure) {
                return@withLock finishFailure(staged.reason, staged.detail, rolledBack = false)
            }

            // Hold offline mutation guard across unload -> validation smoke probe -> atomic swap
            // so concurrent IME turns cannot open a second ~550 MiB ORT session mid-validation.
            val acquired = withContext(ioDispatcher) { host.beginModelMutation() }
            if (!acquired) {
                return@withLock finishFailure(
                    VoiceModelImportFailureReason.IO_ERROR,
                    "Offline voice engine is busy; try again once recognition finishes",
                    rolledBack = false
                )
            }
            val commitResult = try {
                withContext(ioDispatcher) {
                    VoiceModelWorkspaceManager.commitStagedModel(
                        userModelDir = userDir,
                        staged = staged as VoiceModelStagingResult.Success,
                        validator = host::validateModel
                    )
                }
            } finally {
                withContext(NonCancellable + ioDispatcher) { host.endModelMutation() }
            }
            val latestInfo = withContext(ioDispatcher) { host.inspectInstalledModel() }
            withContext(ioDispatcher) { host.notifyLiveOfflineModelChanged() }
            applyCommitResult(latestInfo, commitResult)
            commitResult
        } catch (cancelled: CancellationException) {
            _uiState.value = _uiState.value.copy(busyOp = null)
            throw cancelled
        } catch (err: Throwable) {
            finishFailure(
                reason = VoiceModelImportFailureReason.IO_ERROR,
                detail = err.message ?: err::class.simpleName.orEmpty(),
                rolledBack = false
            )
        } finally {
            stageDir?.let { dir ->
                withContext(NonCancellable + ioDispatcher) {
                    if (dir.exists()) dir.deleteRecursively()
                }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    suspend fun removeModel(host: VoiceWorkspaceHost): Boolean = operationMutex.withLock {
        _uiState.value = _uiState.value.copy(busyOp = VoiceWorkspaceBusyOp.REMOVING, feedback = null)
        try {
            val acquired = withContext(ioDispatcher) { host.beginModelMutation() }
            if (!acquired) {
                finishFailure(
                    reason = VoiceModelImportFailureReason.IO_ERROR,
                    detail = "Offline voice engine is busy; try again once recognition finishes",
                    rolledBack = false
                )
                return@withLock false
            }
            val removed = try {
                withContext(ioDispatcher) {
                    VoiceModelWorkspaceManager.removeUserModel(host.userModelDir())
                }
            } finally {
                withContext(NonCancellable + ioDispatcher) { host.endModelMutation() }
            }
            val latestInfo = withContext(ioDispatcher) { host.inspectInstalledModel() }
            withContext(ioDispatcher) { host.notifyLiveOfflineModelChanged() }
            if (removed) {
                _uiState.value = VoiceWorkspaceUiState(feedback = VoiceWorkspaceFeedback.Removed)
                    .withModelInfo(latestInfo)
                true
            } else {
                _uiState.value = _uiState.value.withModelInfo(latestInfo).copy(
                    busyOp = null,
                    feedback = VoiceWorkspaceFeedback.Failed(
                        reason = VoiceModelImportFailureReason.IO_ERROR,
                        detail = "Unable to remove offline voice model",
                        rolledBack = false
                    )
                )
                false
            }
        } catch (cancelled: CancellationException) {
            _uiState.value = _uiState.value.copy(busyOp = null)
            throw cancelled
        } catch (err: Throwable) {
            finishFailure(
                reason = VoiceModelImportFailureReason.IO_ERROR,
                detail = err.message ?: err::class.simpleName.orEmpty(),
                rolledBack = false
            )
            false
        }
    }

    private fun applyCommitResult(info: VoiceInstalledModelInfo, result: VoiceModelImportResult) {
        val feedback = when (result) {
            is VoiceModelImportResult.Success -> VoiceWorkspaceFeedback.Imported(
                displayName = result.manifest.displayName,
                modelSizeBytes = result.manifest.modelSizeBytes,
                vocabSize = result.manifest.vocabSize,
                licenseId = result.manifest.licenseId
            )
            is VoiceModelImportResult.Failure -> VoiceWorkspaceFeedback.Failed(
                reason = result.reason,
                detail = result.detail,
                rolledBack = result.rolledBack
            )
        }
        _uiState.value = VoiceWorkspaceUiState(feedback = feedback).withModelInfo(info)
    }

    private fun finishFailure(
        reason: VoiceModelImportFailureReason,
        detail: String,
        rolledBack: Boolean
    ): VoiceModelImportResult.Failure {
        _uiState.value = _uiState.value.copy(
            busyOp = null,
            feedback = VoiceWorkspaceFeedback.Failed(reason, detail, rolledBack)
        )
        return VoiceModelImportResult.Failure(reason, detail, rolledBack)
    }

    private fun VoiceWorkspaceUiState.withModelInfo(info: VoiceInstalledModelInfo): VoiceWorkspaceUiState = copy(
        isInstalled = info.isInstalled,
        displayName = info.displayName,
        architecture = info.architecture,
        modelSizeBytes = info.modelSizeBytes,
        vocabSize = info.vocabSize,
        licenseId = info.licenseId,
        loaded = true,
        busyOp = null
    )
}

/**
 * Process-wide coordinator linking Settings offline voice ASR model management with the live
 * [dev.duoime.app.ime.DuoImeService] [VoiceImeSessionHelper].
 */
internal object VoiceWorkspaceCoordinator {
    private val activeHelperRef = AtomicReference<VoiceImeSessionHelper?>(null)
    private val mutationDepth = AtomicInteger(0)
    private val coordinatorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val engine = VoiceWorkspaceCoordinatorEngine()

    val uiState: StateFlow<VoiceWorkspaceUiState> = engine.uiState

    fun isMutationInProgress(): Boolean = mutationDepth.get() > 0

    fun attachVoiceHelper(helper: VoiceImeSessionHelper) {
        activeHelperRef.set(helper)
    }

    fun detachVoiceHelper(helper: VoiceImeSessionHelper) {
        activeHelperRef.compareAndSet(helper, null)
    }

    fun refreshStatus(context: Context) {
        val appContext = context.applicationContext
        coordinatorScope.launch {
            engine.refreshStatus(AndroidVoiceWorkspaceHost(appContext))
        }
    }

    fun importDocuments(context: Context, uris: List<Uri>) {
        if (uris.isEmpty()) return
        val appContext = context.applicationContext
        coordinatorScope.launch {
            engine.importStaged(AndroidVoiceWorkspaceHost(appContext)) { stageDir ->
                VoiceModelSafImporter.stageDocumentUris(appContext, uris, stageDir)
            }
        }
    }

    fun importFolder(context: Context, treeUri: Uri) {
        val appContext = context.applicationContext
        coordinatorScope.launch {
            engine.importStaged(AndroidVoiceWorkspaceHost(appContext)) { stageDir ->
                VoiceModelSafImporter.stageTreeUri(appContext, treeUri, stageDir)
            }
        }
    }

    fun removeModel(context: Context) {
        val appContext = context.applicationContext
        coordinatorScope.launch {
            engine.removeModel(AndroidVoiceWorkspaceHost(appContext))
        }
    }

    suspend fun installDownloadedFiles(context: Context, modelFile: File, tokensFile: File): VoiceModelImportResult {
        val appContext = context.applicationContext
        return engine.importStaged(AndroidVoiceWorkspaceHost(appContext)) { stageDir ->
            VoiceModelWorkspaceManager.stageLocalModelFiles(modelFile, tokensFile, stageDir)
        }
    }

    suspend fun <T> withWorkspaceReadLock(block: suspend () -> T): T = engine.withWorkspaceReadLock(block)

    private class AndroidVoiceWorkspaceHost(
        private val appContext: Context
    ) : VoiceWorkspaceHost {
        override fun userModelDir(): File = VoiceModelInstaller.userModelDir(appContext)

        override fun inspectInstalledModel(): VoiceInstalledModelInfo =
            VoiceModelInstaller.inspectInstalledModel(appContext)

        override fun validateModel(modelFile: File, tokensFile: File): VoiceModelValidationResult =
            OnnxVoiceRecognizer.validateModelFiles(modelFile, tokensFile)

        private var acquiredHelper: VoiceImeSessionHelper? = null

        override suspend fun beginModelMutation(): Boolean {
            mutationDepth.incrementAndGet()
            val helper = activeHelperRef.get() ?: return true
            val ok = try {
                helper.beginOfflineModelMutation()
            } catch (cancelled: CancellationException) {
                mutationDepth.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
                throw cancelled
            }
            if (ok) {
                acquiredHelper = helper
            } else {
                mutationDepth.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
            }
            return ok
        }

        override fun endModelMutation() {
            acquiredHelper?.endOfflineModelMutation()
            acquiredHelper = null
            mutationDepth.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
        }

        override fun notifyLiveOfflineModelChanged() {
            activeHelperRef.get()?.onOfflineModelChanged()
        }
    }
}

private fun pruneStaleWorkspaceTempDirs(parent: File) {
    val children = parent.listFiles() ?: return
    for (child in children) {
        val name = child.name
        if (child.isDirectory && (name.startsWith(".voice_stage_") || name.startsWith(".voice_backup_"))) {
            runCatching { child.deleteRecursively() }
        }
    }
}
