// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.handwriting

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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Lazy read-only OpenCC Simplified-to-Traditional converter backed by `:engine-lite`'s bundled
 * `s2t.tsv` resource with zero cold-boot cost.
 */
public object HandwritingS2tConverter {
    private val converter: ChineseConverter by lazy {
        LiteBundledResources.openResource(LiteBundledResources.S2T_RESOURCE).use { stream ->
            ChineseConverter.fromStream(stream)
        }
    }

    public val transform: (String) -> String = { text ->
        converter.toTraditional(text)
    }

    public fun toTraditional(text: String): String = converter.toTraditional(text)
}

public enum class HandwritingBusyOp {
    IMPORTING,
    RESETTING
}

public sealed interface HandwritingWorkspaceFeedback {
    public data class Imported(public val modelSizeBytes: Long, public val dictLineCount: Int) :
        HandwritingWorkspaceFeedback

    public data object ResetComplete : HandwritingWorkspaceFeedback

    public data class Failed(
        public val reason: HandwritingImportFailureReason,
        public val detail: String,
        public val rolledBack: Boolean
    ) : HandwritingWorkspaceFeedback
}

public data class HandwritingWorkspaceUiState(
    public val modelSource: HandwritingModelSource = HandwritingModelSource.NONE,
    public val modelSizeBytes: Long = 0L,
    public val dictLineCount: Int = 0,
    public val hasBundledModel: Boolean = false,
    public val loaded: Boolean = false,
    public val busyOp: HandwritingBusyOp? = null,
    public val feedback: HandwritingWorkspaceFeedback? = null
) {
    public val isBusy: Boolean
        get() = busyOp != null

    public val hasCustomModel: Boolean
        get() = modelSource == HandwritingModelSource.USER_IMPORTED
}

/**
 * Pure-JVM testable backend seam for [HandwritingWorkspaceCoordinatorEngine].
 */
public interface HandwritingWorkspaceHost {
    public fun userModelDir(): File

    public fun resolveActiveModel(): HandwritingModelInfo

    public fun ensureFallbackDictionaryFile(): File?

    public fun validateModel(modelFile: File, dictFile: File): String?

    public fun notifyLiveRecognizerReload()
}

public data class HandwritingVersionMetadata(
    public val modelId: String,
    public val version: String,
    public val displayName: String,
    public val licenseId: String
)

/**
 * Stateful, mutex-serialized handwriting model workspace engine coordinating model inspection,
 * staging, ORT validation, atomic commit/versioned commit, rollback, and reset.
 */
public class HandwritingWorkspaceCoordinatorEngine(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    private val operationMutex = Mutex()
    private val _uiState = MutableStateFlow(HandwritingWorkspaceUiState())
    public val uiState: StateFlow<HandwritingWorkspaceUiState> = _uiState.asStateFlow()

    @Suppress("TooGenericExceptionCaught")
    public suspend fun refreshStatus(host: HandwritingWorkspaceHost): Unit = operationMutex.withLock {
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

    public suspend fun <T> withWorkspaceReadLock(block: suspend () -> T): T = operationMutex.withLock {
        block()
    }

    @Suppress("TooGenericExceptionCaught")
    public suspend fun importStaged(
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
    public suspend fun resetToBundled(host: HandwritingWorkspaceHost): Boolean = operationMutex.withLock {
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

internal data class HandwritingWorkspaceCoordinatorConfig(
    val appContext: Context?,
    val coordinatorScope: CoroutineScope,
    val ownsScope: Boolean,
    val customHost: HandwritingWorkspaceHost? = null,
    val recognizerFactory: (() -> HandwritingRecognizer)? = null
)

/**
 * Host-owned, lifecycle-scoped coordinator managing offline PP-OCRv5 handwriting model inspection,
 * SAF/local/downloaded installation, reset, and live [KeyboardController] recognizer reloads.
 */
public class HandwritingWorkspaceCoordinator internal constructor(
    private val config: HandwritingWorkspaceCoordinatorConfig
) : AutoCloseable {

    public constructor(context: Context) : this(
        HandwritingWorkspaceCoordinatorConfig(
            appContext = context.applicationContext ?: context,
            coordinatorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            ownsScope = true
        )
    )

    public constructor(context: Context, scope: CoroutineScope) : this(
        HandwritingWorkspaceCoordinatorConfig(
            appContext = context.applicationContext ?: context,
            coordinatorScope = scope,
            ownsScope = false
        )
    )

    private val activeControllerRef = AtomicReference<KeyboardController?>(null)
    private val engine = HandwritingWorkspaceCoordinatorEngine()

    public val uiState: StateFlow<HandwritingWorkspaceUiState> = engine.uiState

    public val s2tTransform: (String) -> String
        get() = HandwritingS2tConverter.transform

    internal val attachedController: KeyboardController?
        get() = activeControllerRef.get()

    public fun createRecognizer(): HandwritingRecognizer {
        config.recognizerFactory?.let { return it() }
        return OnnxHandwritingRecognizer(
            context = requireAppContext(),
            s2tTransform = s2tTransform
        )
    }

    public fun attachController(controller: KeyboardController) {
        activeControllerRef.set(controller)
    }

    public fun detachController(controller: KeyboardController) {
        activeControllerRef.compareAndSet(controller, null)
    }

    public fun refreshStatus() {
        val host = resolveHost()
        config.coordinatorScope.launch {
            engine.refreshStatus(host)
        }
    }

    public fun importDocuments(uris: List<Uri>) {
        val appContext = requireAppContext()
        val host = resolveHost()
        config.coordinatorScope.launch {
            engine.importStaged(host) { stageDir, fallbackDict ->
                HandwritingSafImporter.stageDocumentUris(appContext, uris, stageDir, fallbackDict)
            }
        }
    }

    public fun importDocument(uri: Uri) {
        importDocuments(listOf(uri))
    }

    public suspend fun installDownloadedFiles(
        modelFile: File,
        dictFile: File,
        metadata: HandwritingVersionMetadata
    ): HandwritingImportResult = engine.importStaged(
        host = resolveHost(),
        versionMetadata = metadata
    ) { stageDir, _ ->
        HandwritingWorkspaceManager.stageLocalModelFiles(modelFile, dictFile, stageDir)
    }

    public fun resetToBundled() {
        val host = resolveHost()
        config.coordinatorScope.launch {
            engine.resetToBundled(host)
        }
    }

    public suspend fun installLocalFiles(modelFile: File, dictFile: File?): HandwritingImportResult =
        engine.importStaged(resolveHost()) { stageDir, fallbackDict ->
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

    public suspend fun <T> withWorkspaceReadLock(block: suspend () -> T): T = engine.withWorkspaceReadLock(block)

    public override fun close() {
        activeControllerRef.set(null)
        if (config.ownsScope) {
            config.coordinatorScope.cancel()
        }
    }

    private fun resolveHost(): HandwritingWorkspaceHost =
        config.customHost ?: AndroidHandwritingWorkspaceHost(requireAppContext())

    private fun requireAppContext(): Context =
        requireNotNull(config.appContext) { "Android Context is required for handwriting workspace operations" }

    private inner class AndroidHandwritingWorkspaceHost(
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
