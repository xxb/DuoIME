// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.settings

import android.content.Context
import android.net.Uri
import dev.duoime.core.handwriting.HandwritingRecognizer
import dev.duoime.embed.KeyboardController
import dev.duoime.engine.handwriting.HandwritingEngineMetadata
import dev.duoime.engine.handwriting.HandwritingImportEntry
import dev.duoime.engine.handwriting.HandwritingImportFailureReason
import dev.duoime.engine.handwriting.HandwritingImportResult
import dev.duoime.engine.handwriting.HandwritingModelInfo
import dev.duoime.engine.handwriting.HandwritingModelSource
import dev.duoime.engine.handwriting.HandwritingStagingResult
import dev.duoime.engine.handwriting.HandwritingWorkspaceInstaller
import dev.duoime.engine.handwriting.HandwritingWorkspaceManager
import dev.duoime.engine.handwriting.OnnxHandwritingRecognizer
import dev.duoime.engine.lite.ChineseConverter
import dev.duoime.engine.lite.LiteBundledResources
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Lazy runtime factories bridging `:engine-handwriting` and `:engine-lite` OpenCC `s2t.tsv` into
 * `DuoImeService` with zero cold-boot cost.
 */
internal object HandwritingRuntimeBridge {
    private val s2tConverter: ChineseConverter by lazy {
        LiteBundledResources.openResource(LiteBundledResources.S2T_RESOURCE).use { stream ->
            ChineseConverter.fromStream(stream)
        }
    }

    val s2tTransform: (String) -> String = { text ->
        s2tConverter.toTraditional(text)
    }

    fun createRecognizer(appContext: Context): HandwritingRecognizer = OnnxHandwritingRecognizer(
        context = appContext.applicationContext,
        s2tTransform = s2tTransform
    )
}

internal enum class HandwritingBusyOp {
    IMPORTING,
    RESETTING
}

internal sealed interface HandwritingWorkspaceFeedback {
    data class Imported(val modelSizeBytes: Long, val dictLineCount: Int) : HandwritingWorkspaceFeedback

    data object ResetComplete : HandwritingWorkspaceFeedback

    data class Failed(
        val reason: HandwritingImportFailureReason,
        val detail: String,
        val rolledBack: Boolean
    ) : HandwritingWorkspaceFeedback
}

internal data class HandwritingWorkspaceUiState(
    val modelSource: HandwritingModelSource = HandwritingModelSource.NONE,
    val modelSizeBytes: Long = 0L,
    val dictLineCount: Int = 0,
    val hasBundledModel: Boolean = false,
    val loaded: Boolean = false,
    val busyOp: HandwritingBusyOp? = null,
    val feedback: HandwritingWorkspaceFeedback? = null
) {
    val isBusy: Boolean
        get() = busyOp != null

    val hasCustomModel: Boolean
        get() = modelSource == HandwritingModelSource.USER_IMPORTED
}

internal interface HandwritingWorkspaceHost {
    fun userModelDir(): File

    fun resolveActiveModel(): HandwritingModelInfo

    fun ensureFallbackDictionaryFile(): File?

    fun validateModel(modelFile: File, dictFile: File): String?

    fun notifyLiveRecognizerReload()
}

internal data class HandwritingVersionMetadata(
    val modelId: String,
    val version: String,
    val displayName: String,
    val licenseId: String
)

internal class HandwritingWorkspaceCoordinatorEngine(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    private val operationMutex = Mutex()
    private val _uiState = MutableStateFlow(HandwritingWorkspaceUiState())
    val uiState: StateFlow<HandwritingWorkspaceUiState> = _uiState.asStateFlow()

    @Suppress("TooGenericExceptionCaught")
    suspend fun refreshStatus(host: HandwritingWorkspaceHost) = operationMutex.withLock {
        try {
            val info = withContext(ioDispatcher) { host.resolveActiveModel() }
            _uiState.value = _uiState.value.copy(
                modelSource = info.source,
                modelSizeBytes = info.modelSizeBytes,
                dictLineCount = info.dictLineCount,
                hasBundledModel = info.hasBundledFallback,
                loaded = true
            )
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
        host: HandwritingWorkspaceHost,
        versionMetadata: HandwritingVersionMetadata? = null,
        stageToDir: suspend (stageDir: File, fallbackDict: File?) -> HandwritingStagingResult
    ): HandwritingImportResult = operationMutex.withLock {
        _uiState.value = _uiState.value.copy(busyOp = HandwritingBusyOp.IMPORTING, feedback = null)
        var stageDir: File? = null
        try {
            val userDir = withContext(ioDispatcher) { host.userModelDir() }
            val parent = userDir.parentFile
                ?: return@withLock finishFailure(
                    HandwritingImportFailureReason.IO_ERROR,
                    "Invalid handwriting workspace directory",
                    rolledBack = false
                )
            parent.mkdirs()
            val createdStage = File(parent, ".hw_stage_${System.nanoTime()}")
            stageDir = createdStage

            val fallbackDict = withContext(ioDispatcher) { host.ensureFallbackDictionaryFile() }
            val staged = withContext(ioDispatcher) { stageToDir(createdStage, fallbackDict) }
            if (staged is HandwritingStagingResult.Failure) {
                return@withLock finishFailure(staged.reason, staged.detail, rolledBack = false)
            }

            val commitResult = withContext(ioDispatcher) {
                if (versionMetadata != null) {
                    HandwritingWorkspaceManager.commitVersionedModel(
                        workspaceRoot = parent,
                        staged = staged as HandwritingStagingResult.Success,
                        modelId = versionMetadata.modelId,
                        version = versionMetadata.version,
                        displayName = versionMetadata.displayName,
                        licenseId = versionMetadata.licenseId,
                        validator = host::validateModel
                    )
                } else {
                    HandwritingWorkspaceManager.commitStagedModel(
                        userModelDir = userDir,
                        staged = staged as HandwritingStagingResult.Success,
                        validator = host::validateModel
                    )
                }
            }
            val latestInfo = withContext(ioDispatcher) { host.resolveActiveModel() }
            when (commitResult) {
                is HandwritingImportResult.Success -> {
                    host.notifyLiveRecognizerReload()
                    _uiState.value = HandwritingWorkspaceUiState(
                        modelSource = latestInfo.source,
                        modelSizeBytes = latestInfo.modelSizeBytes,
                        dictLineCount = latestInfo.dictLineCount,
                        hasBundledModel = latestInfo.hasBundledFallback,
                        loaded = true,
                        busyOp = null,
                        feedback = HandwritingWorkspaceFeedback.Imported(
                            modelSizeBytes = commitResult.modelSizeBytes,
                            dictLineCount = commitResult.dictLineCount
                        )
                    )
                }
                is HandwritingImportResult.Failure -> {
                    _uiState.value = HandwritingWorkspaceUiState(
                        modelSource = latestInfo.source,
                        modelSizeBytes = latestInfo.modelSizeBytes,
                        dictLineCount = latestInfo.dictLineCount,
                        hasBundledModel = latestInfo.hasBundledFallback,
                        loaded = true,
                        busyOp = null,
                        feedback = HandwritingWorkspaceFeedback.Failed(
                            reason = commitResult.reason,
                            detail = commitResult.detail,
                            rolledBack = commitResult.rolledBack
                        )
                    )
                }
            }
            commitResult
        } catch (cancelled: CancellationException) {
            _uiState.value = _uiState.value.copy(busyOp = null)
            throw cancelled
        } catch (err: Throwable) {
            finishFailure(
                reason = HandwritingImportFailureReason.IO_ERROR,
                detail = err.message ?: err::class.simpleName.orEmpty(),
                rolledBack = false
            )
        } finally {
            stageDir?.let { dir ->
                withContext(ioDispatcher) {
                    if (dir.exists()) dir.deleteRecursively()
                }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    suspend fun resetToBundled(host: HandwritingWorkspaceHost): Boolean = operationMutex.withLock {
        _uiState.value = _uiState.value.copy(busyOp = HandwritingBusyOp.RESETTING, feedback = null)
        try {
            val resetOk = withContext(ioDispatcher) {
                HandwritingWorkspaceManager.resetUserModel(host.userModelDir())
            }
            val latestInfo = withContext(ioDispatcher) { host.resolveActiveModel() }
            if (resetOk) {
                host.notifyLiveRecognizerReload()
                _uiState.value = HandwritingWorkspaceUiState(
                    modelSource = latestInfo.source,
                    modelSizeBytes = latestInfo.modelSizeBytes,
                    dictLineCount = latestInfo.dictLineCount,
                    hasBundledModel = latestInfo.hasBundledFallback,
                    loaded = true,
                    busyOp = null,
                    feedback = HandwritingWorkspaceFeedback.ResetComplete
                )
                true
            } else {
                _uiState.value = _uiState.value.copy(
                    modelSource = latestInfo.source,
                    modelSizeBytes = latestInfo.modelSizeBytes,
                    dictLineCount = latestInfo.dictLineCount,
                    hasBundledModel = latestInfo.hasBundledFallback,
                    loaded = true,
                    busyOp = null,
                    feedback = HandwritingWorkspaceFeedback.Failed(
                        reason = HandwritingImportFailureReason.IO_ERROR,
                        detail = "Unable to remove custom handwriting model",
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
                reason = HandwritingImportFailureReason.IO_ERROR,
                detail = err.message ?: err::class.simpleName.orEmpty(),
                rolledBack = false
            )
            false
        }
    }

    private fun finishFailure(
        reason: HandwritingImportFailureReason,
        detail: String,
        rolledBack: Boolean
    ): HandwritingImportResult.Failure {
        _uiState.value = _uiState.value.copy(
            busyOp = null,
            feedback = HandwritingWorkspaceFeedback.Failed(reason, detail, rolledBack)
        )
        return HandwritingImportResult.Failure(reason, detail, rolledBack)
    }
}

/**
 * Process-wide coordinator linking Settings offline handwriting model management with the live
 * [dev.duoime.app.ime.DuoImeService] [KeyboardController].
 */
internal object HandwritingWorkspaceCoordinator {
    private val activeControllerRef = AtomicReference<KeyboardController?>(null)
    private val coordinatorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val engine = HandwritingWorkspaceCoordinatorEngine()

    val uiState: StateFlow<HandwritingWorkspaceUiState> = engine.uiState

    fun attachController(controller: KeyboardController) {
        activeControllerRef.set(controller)
    }

    fun detachController(controller: KeyboardController) {
        activeControllerRef.compareAndSet(controller, null)
    }

    fun refreshStatus(context: Context) {
        val appContext = context.applicationContext
        coordinatorScope.launch {
            engine.refreshStatus(AndroidHandwritingWorkspaceHost(appContext))
        }
    }

    fun importDocuments(context: Context, uris: List<Uri>) {
        val appContext = context.applicationContext
        coordinatorScope.launch {
            engine.importStaged(AndroidHandwritingWorkspaceHost(appContext)) { stageDir, fallbackDict ->
                HandwritingSafImporter.stageDocumentUris(appContext, uris, stageDir, fallbackDict)
            }
        }
    }

    fun importDocument(context: Context, uri: Uri) {
        importDocuments(context, listOf(uri))
    }

    @Suppress("LongParameterList")
    suspend fun installDownloadedFiles(
        context: Context,
        modelFile: File,
        dictFile: File,
        modelId: String,
        version: String,
        displayName: String,
        licenseId: String
    ): HandwritingImportResult {
        val appContext = context.applicationContext
        return engine.importStaged(
            host = AndroidHandwritingWorkspaceHost(appContext),
            versionMetadata = HandwritingVersionMetadata(
                modelId = modelId,
                version = version,
                displayName = displayName,
                licenseId = licenseId
            )
        ) { stageDir, _ ->
            HandwritingWorkspaceManager.stageLocalModelFiles(modelFile, dictFile, stageDir)
        }
    }

    fun resetToBundled(context: Context) {
        val appContext = context.applicationContext
        coordinatorScope.launch {
            engine.resetToBundled(AndroidHandwritingWorkspaceHost(appContext))
        }
    }

    suspend fun installLocalFiles(context: Context, modelFile: File, dictFile: File?): HandwritingImportResult {
        val appContext = context.applicationContext
        return engine.importStaged(AndroidHandwritingWorkspaceHost(appContext)) { stageDir, fallbackDict ->
            val entries = sequence {
                yield(
                    HandwritingImportEntry(
                        relativePath = HandwritingEngineMetadata.MODEL_FILE_NAME,
                        sizeBytes = modelFile.length(),
                        openStream = modelFile::inputStream
                    )
                )
                if (dictFile != null && dictFile.isFile) {
                    yield(
                        HandwritingImportEntry(
                            relativePath = HandwritingEngineMetadata.DICT_FILE_NAME,
                            sizeBytes = dictFile.length(),
                            openStream = dictFile::inputStream
                        )
                    )
                }
            }
            HandwritingWorkspaceManager.stageArchiveEntries(
                entries = entries,
                stageDir = stageDir,
                fallbackDictFile = fallbackDict
            )
        }
    }

    suspend fun <T> withWorkspaceReadLock(block: suspend () -> T): T = engine.withWorkspaceReadLock(block)

    private class AndroidHandwritingWorkspaceHost(
        private val appContext: Context
    ) : HandwritingWorkspaceHost {
        override fun userModelDir(): File = HandwritingWorkspaceInstaller.userModelDir(appContext)

        override fun resolveActiveModel(): HandwritingModelInfo =
            HandwritingWorkspaceInstaller.inspectModelStatus(appContext)

        override fun ensureFallbackDictionaryFile(): File? =
            HandwritingWorkspaceInstaller.ensureBundledDictionaryFile(appContext)
                ?: HandwritingWorkspaceInstaller.resolveActiveModel(appContext).dictFile?.takeIf { it.isFile }
                ?: File(userModelDir(), HandwritingEngineMetadata.DICT_FILE_NAME).takeIf { it.isFile }

        override fun validateModel(modelFile: File, dictFile: File): String? =
            OnnxHandwritingRecognizer.validateModelFiles(modelFile, dictFile)

        override fun notifyLiveRecognizerReload() {
            activeControllerRef.get()?.reloadHandwritingModel()
        }
    }
}
