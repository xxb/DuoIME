// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.voice

import android.content.Context
import android.net.Uri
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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

public enum class VoiceWorkspaceBusyOp {
    IMPORTING,
    REMOVING
}

public sealed interface VoiceWorkspaceFeedback {
    public data class Imported(
        public val displayName: String,
        public val modelSizeBytes: Long,
        public val vocabSize: Int,
        public val licenseId: VoiceModelLicenseId
    ) : VoiceWorkspaceFeedback

    public data object Removed : VoiceWorkspaceFeedback

    public data class Failed(
        public val reason: VoiceModelImportFailureReason,
        public val detail: String,
        public val rolledBack: Boolean
    ) : VoiceWorkspaceFeedback
}

public data class VoiceWorkspaceUiState(
    public val isInstalled: Boolean = false,
    public val displayName: String? = null,
    public val architecture: VoiceModelArchitecture? = null,
    public val modelSizeBytes: Long = 0L,
    public val vocabSize: Int = 0,
    public val licenseId: VoiceModelLicenseId = VoiceModelLicenseId.UNKNOWN,
    public val loaded: Boolean = false,
    public val busyOp: VoiceWorkspaceBusyOp? = null,
    public val feedback: VoiceWorkspaceFeedback? = null
) {
    public val isBusy: Boolean
        get() = busyOp != null
}

/**
 * Pure-JVM testable backend seam for [VoiceWorkspaceCoordinatorEngine].
 */
public interface VoiceWorkspaceHost {
    public fun userModelDir(): File

    public fun inspectInstalledModel(): VoiceInstalledModelInfo

    public fun validateModel(modelFile: File, tokensFile: File): VoiceModelValidationResult

    public suspend fun beginModelMutation(): Boolean

    public fun endModelMutation()

    public fun notifyLiveOfflineModelChanged()
}

/**
 * Stateful, mutex-serialized offline voice ASR workspace engine coordinating model inspection,
 * staging, ORT validation, atomic swap/rollback, and removal.
 */
public class VoiceWorkspaceCoordinatorEngine(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    private val operationMutex = Mutex()
    private val _uiState = MutableStateFlow(VoiceWorkspaceUiState())
    public val uiState: StateFlow<VoiceWorkspaceUiState> = _uiState.asStateFlow()

    @Suppress("TooGenericExceptionCaught")
    public suspend fun refreshStatus(host: VoiceWorkspaceHost): Unit = operationMutex.withLock {
        try {
            val info = withContext(ioDispatcher) { host.inspectInstalledModel() }
            _uiState.value = _uiState.value.withModelInfo(info)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // Preserve prior state on transient inspection error.
        }
    }

    public suspend fun <T> withWorkspaceReadLock(block: suspend () -> T): T = operationMutex.withLock {
        block()
    }

    @Suppress("TooGenericExceptionCaught")
    public suspend fun importStaged(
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
    public suspend fun removeModel(host: VoiceWorkspaceHost): Boolean = operationMutex.withLock {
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

internal data class VoiceWorkspaceCoordinatorConfig(
    val appContext: Context?,
    val coordinatorScope: CoroutineScope,
    val ownsScope: Boolean,
    val customHost: VoiceWorkspaceHost? = null,
    val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
)

/**
 * Host-owned, lifecycle-scoped coordinator managing offline voice ASR model inspection,
 * SAF/local/downloaded installation, removal, and live [VoiceImeSessionHelper] quiescing/reloads.
 */
public class VoiceWorkspaceCoordinator internal constructor(
    private val config: VoiceWorkspaceCoordinatorConfig
) : AutoCloseable {

    public constructor(context: Context) : this(
        VoiceWorkspaceCoordinatorConfig(
            appContext = context.applicationContext ?: context,
            coordinatorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            ownsScope = true
        )
    )

    public constructor(context: Context, scope: CoroutineScope) : this(
        VoiceWorkspaceCoordinatorConfig(
            appContext = context.applicationContext ?: context,
            coordinatorScope = scope,
            ownsScope = false
        )
    )

    private val activeHelperRef = AtomicReference<VoiceImeSessionHelper?>(null)
    private val mutationDepth = AtomicInteger(0)
    private val engine = VoiceWorkspaceCoordinatorEngine(ioDispatcher = config.ioDispatcher)

    public val uiState: StateFlow<VoiceWorkspaceUiState> = engine.uiState

    internal val attachedHelper: VoiceImeSessionHelper?
        get() = activeHelperRef.get()

    public fun isMutationInProgress(): Boolean = mutationDepth.get() > 0

    public fun attachVoiceHelper(helper: VoiceImeSessionHelper) {
        activeHelperRef.set(helper)
    }

    public fun detachVoiceHelper(helper: VoiceImeSessionHelper) {
        activeHelperRef.compareAndSet(helper, null)
    }

    public fun refreshStatus() {
        val host = resolveHost()
        config.coordinatorScope.launch {
            engine.refreshStatus(host)
        }
    }

    public fun importDocuments(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val appContext = requireAppContext()
        val host = resolveHost()
        config.coordinatorScope.launch {
            engine.importStaged(host) { stageDir ->
                VoiceModelSafImporter.stageDocumentUris(appContext, uris, stageDir)
            }
        }
    }

    public fun importFolder(treeUri: Uri) {
        val appContext = requireAppContext()
        val host = resolveHost()
        config.coordinatorScope.launch {
            engine.importStaged(host) { stageDir ->
                VoiceModelSafImporter.stageTreeUri(appContext, treeUri, stageDir)
            }
        }
    }

    public fun removeModel() {
        val host = resolveHost()
        config.coordinatorScope.launch {
            engine.removeModel(host)
        }
    }

    public suspend fun installDownloadedFiles(modelFile: File, tokensFile: File): VoiceModelImportResult =
        engine.importStaged(resolveHost()) { stageDir ->
            VoiceModelWorkspaceManager.stageLocalModelFiles(modelFile, tokensFile, stageDir)
        }

    public suspend fun <T> withWorkspaceReadLock(block: suspend () -> T): T = engine.withWorkspaceReadLock(block)

    public override fun close() {
        activeHelperRef.set(null)
        if (config.ownsScope) {
            config.coordinatorScope.cancel()
        }
    }

    private fun resolveHost(): VoiceWorkspaceHost = config.customHost ?: AndroidVoiceWorkspaceHost(requireAppContext())

    private fun requireAppContext(): Context =
        requireNotNull(config.appContext) { "Android Context is required for voice workspace operations" }

    private inner class AndroidVoiceWorkspaceHost(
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
