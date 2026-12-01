// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.settings

import android.content.Context
import android.net.Uri
import dev.duoime.app.DuoImeAppRuntime
import dev.duoime.app.voice.VoiceFlavorBridge
import dev.duoime.engine.handwriting.HandwritingEngineMetadata
import dev.duoime.engine.handwriting.HandwritingImportResult
import dev.duoime.engine.handwriting.HandwritingModelSource
import dev.duoime.engine.handwriting.HandwritingWorkspaceInstaller
import dev.duoime.engine.voice.offline.VoiceModelImportResult
import dev.duoime.engine.voice.offline.VoiceModelInstaller
import dev.duoime.engine.voice.offline.VoiceOfflineEngineMetadata
import dev.duoime.runtime.backup.BackupExtractResult
import java.io.File
import kotlinx.coroutines.CancellationException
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

internal enum class BackupBusyOp {
    EXPORTING,
    IMPORTING
}

internal sealed interface BackupFeedback {
    data class Exported(val summary: BackupExportSummary) : BackupFeedback

    data class Imported(
        val rimeRestored: Boolean,
        val voiceRestored: Boolean,
        val handwritingRestored: Boolean,
        val warningDetail: String? = null
    ) : BackupFeedback

    data class Failed(val detail: String) : BackupFeedback
}

internal data class BackupUiState(
    val busyOp: BackupBusyOp? = null,
    val feedback: BackupFeedback? = null
) {
    val isBusy: Boolean
        get() = busyOp != null
}

internal typealias RestoredEndpointGuardResult = dev.duoime.runtime.backup.RestoredEndpointGuardResult

internal fun sanitizeRestoredVoiceEndpoints(
    previous: DuoImeSettings,
    restored: DuoImeSettings,
    clearKeys: (clearStt: Boolean, clearPolish: Boolean) -> Boolean
): RestoredEndpointGuardResult = dev.duoime.runtime.backup.sanitizeRestoredVoiceEndpoints(
    previous = previous,
    restored = restored,
    clearKeys = clearKeys
)

/**
 * Coordinates SAF local backup export & restore across [DuoImePreferences],
 * [RimeWorkspaceCoordinator], [VoiceWorkspaceCoordinator], and [HandwritingWorkspaceCoordinator].
 */
internal object DuoImeBackupCoordinator {
    private val operationMutex = Mutex()
    private val coordinatorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _uiState = MutableStateFlow(BackupUiState())
    val uiState: StateFlow<BackupUiState> = _uiState.asStateFlow()

    fun exportBackup(context: Context, uri: Uri) {
        val appContext = context.applicationContext
        coordinatorScope.launch {
            runExport(appContext, uri)
        }
    }

    fun importBackup(context: Context, uri: Uri, onSettingsRestored: (DuoImeSettings) -> Unit) {
        val appContext = context.applicationContext
        coordinatorScope.launch {
            runImport(appContext, uri, onSettingsRestored)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun runExport(appContext: Context, uri: Uri) = operationMutex.withLock {
        _uiState.value = BackupUiState(busyOp = BackupBusyOp.EXPORTING, feedback = null)
        val rimeSnapshotDir = File(appContext.cacheDir, ".backup_export_rime_${System.nanoTime()}")
        try {
            val runtime = DuoImeAppRuntime.get(appContext)
            val hasRimeSnapshot = runtime.rimeWorkspace.snapshotUserDirectory(rimeSnapshotDir)
            val summary = VoiceWorkspaceCoordinator.withWorkspaceReadLock {
                runtime.handwritingWorkspace.withWorkspaceReadLock {
                    withContext(Dispatchers.IO) {
                        val settings = DuoImePreferences(appContext).load()
                        val workspaces = BackupWorkspaceDirs(
                            rimeUserDir = rimeSnapshotDir.takeIf { hasRimeSnapshot && it.isDirectory },
                            voiceUserDir = VoiceModelInstaller.resolveActiveModelDir(appContext),
                            handwritingUserDir = HandwritingWorkspaceInstaller.resolveActiveModel(appContext)
                                .takeIf { it.source == HandwritingModelSource.USER_IMPORTED }
                                ?.modelFile
                                ?.parentFile
                                ?.takeIf { it.isDirectory }
                        )
                        val stream = appContext.contentResolver.openOutputStream(uri)
                            ?: throw IllegalStateException("Unable to open destination backup file")
                        stream.use { output ->
                            BackupArchiveCodec.exportBackup(
                                settings = settings,
                                workspaces = workspaces,
                                output = output
                            )
                        }
                    }
                }
            }
            _uiState.value = BackupUiState(busyOp = null, feedback = BackupFeedback.Exported(summary))
        } catch (cancelled: CancellationException) {
            _uiState.value = _uiState.value.copy(busyOp = null)
            throw cancelled
        } catch (err: Throwable) {
            _uiState.value = BackupUiState(
                busyOp = null,
                feedback = BackupFeedback.Failed(err.message ?: err::class.simpleName.orEmpty())
            )
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                if (rimeSnapshotDir.exists()) rimeSnapshotDir.deleteRecursively()
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun runImport(appContext: Context, uri: Uri, onSettingsRestored: (DuoImeSettings) -> Unit) =
        operationMutex.withLock {
            _uiState.value = BackupUiState(busyOp = BackupBusyOp.IMPORTING, feedback = null)
            val stageRoot = File(appContext.cacheDir, ".backup_restore_${System.nanoTime()}")
            try {
                val extractResult = withContext(Dispatchers.IO) {
                    val stream = appContext.contentResolver.openInputStream(uri)
                        ?: return@withContext BackupExtractResult.Failure("Unable to open selected backup archive")
                    stream.use { input ->
                        BackupArchiveCodec.extractBackup(input, stageRoot)
                    }
                }
                if (extractResult is BackupExtractResult.Failure) {
                    _uiState.value = BackupUiState(busyOp = null, feedback = BackupFeedback.Failed(extractResult.detail))
                    return@withLock
                }
                val backup = (extractResult as BackupExtractResult.Success).backup
                val outcome = applyExtractedBackup(appContext, backup, onSettingsRestored)
                _uiState.value = BackupUiState(busyOp = null, feedback = outcome)
            } catch (cancelled: CancellationException) {
                _uiState.value = _uiState.value.copy(busyOp = null)
                throw cancelled
            } catch (err: Throwable) {
                _uiState.value = BackupUiState(
                    busyOp = null,
                    feedback = BackupFeedback.Failed(err.message ?: err::class.simpleName.orEmpty())
                )
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    if (stageRoot.exists()) stageRoot.deleteRecursively()
                }
            }
        }

    private suspend fun applyExtractedBackup(
        appContext: Context,
        backup: ExtractedBackup,
        onSettingsRestored: (DuoImeSettings) -> Unit
    ): BackupFeedback.Imported {
        val warnings = mutableListOf<String>()
        val rimeRestored = restoreRimeIfPresent(appContext, backup.rimeUserDir, warnings)
        val voiceRestored = restoreVoiceIfPresent(appContext, backup.voiceUserDir, warnings)
        val hwRestored = restoreHandwritingIfPresent(appContext, backup.handwritingUserDir, warnings)

        val guardResult = withContext(Dispatchers.IO) {
            val prefs = DuoImePreferences(appContext)
            val previous = prefs.load()
            val guarded = sanitizeRestoredVoiceEndpoints(previous, backup.settings) { clearStt, clearPolish ->
                VoiceFlavorBridge.clearOnlineApiKeysOnRestore(appContext, clearStt, clearPolish)
            }
            prefs.save(guarded.effectiveSettings)
            guarded
        }
        if (guardResult.credentialClearFailed) {
            warnings += "Online voice endpoints kept unchanged because saved API keys could not be cleared"
        }
        val runtime = DuoImeAppRuntime.get(appContext)
        runtime.rimeWorkspace.refreshSchemas()
        VoiceWorkspaceCoordinator.refreshStatus(appContext)
        runtime.handwritingWorkspace.refreshStatus()
        withContext(Dispatchers.Main) {
            onSettingsRestored(guardResult.effectiveSettings)
        }
        return BackupFeedback.Imported(
            rimeRestored = rimeRestored,
            voiceRestored = voiceRestored,
            handwritingRestored = hwRestored,
            warningDetail = warnings.takeIf { it.isNotEmpty() }?.joinToString("; ")
        )
    }

    private suspend fun restoreRimeIfPresent(
        appContext: Context,
        rimeUserDir: File?,
        warnings: MutableList<String>
    ): Boolean {
        if (rimeUserDir == null) return false
        val ok = DuoImeAppRuntime.get(appContext).rimeWorkspace.restoreUserDirectory(rimeUserDir)
        if (!ok) {
            warnings += "Rime workspace restore failed (kept previous workspace)"
        }
        return ok
    }

    private suspend fun restoreVoiceIfPresent(
        appContext: Context,
        voiceUserDir: File?,
        warnings: MutableList<String>
    ): Boolean {
        if (voiceUserDir == null) return false
        val files = voiceUserDir.listFiles()?.filter { it.isFile }.orEmpty()
        val modelFile = File(voiceUserDir, VoiceOfflineEngineMetadata.MODEL_FILE_NAME).takeIf { it.isFile }
            ?: files.firstOrNull { it.extension.equals("onnx", ignoreCase = true) }
        val tokensFile = File(voiceUserDir, VoiceOfflineEngineMetadata.TOKENS_FILE_NAME).takeIf { it.isFile }
            ?: files.firstOrNull { it.extension.equals("txt", ignoreCase = true) }
        if (modelFile == null || tokensFile == null) {
            warnings += "Offline voice backup is missing model or tokens.txt"
            return false
        }
        return when (val result = VoiceWorkspaceCoordinator.installDownloadedFiles(appContext, modelFile, tokensFile)) {
            is VoiceModelImportResult.Success -> true
            is VoiceModelImportResult.Failure -> {
                warnings += "Voice model: ${result.detail}"
                false
            }
        }
    }

    private suspend fun restoreHandwritingIfPresent(
        appContext: Context,
        hwUserDir: File?,
        warnings: MutableList<String>
    ): Boolean {
        if (hwUserDir == null) return false
        val files = hwUserDir.listFiles()?.filter { it.isFile }.orEmpty()
        val modelFile = File(hwUserDir, HandwritingEngineMetadata.MODEL_FILE_NAME).takeIf { it.isFile }
            ?: files.firstOrNull { it.extension.equals("onnx", ignoreCase = true) }
        if (modelFile == null) {
            warnings += "Handwriting backup is missing .onnx model"
            return false
        }
        val dictFile = File(hwUserDir, HandwritingEngineMetadata.DICT_FILE_NAME).takeIf { it.isFile }
            ?: files.firstOrNull { it.extension.equals("txt", ignoreCase = true) }
        return when (
            val result = DuoImeAppRuntime.get(appContext).handwritingWorkspace.installLocalFiles(modelFile, dictFile)
        ) {
            is HandwritingImportResult.Success -> true
            is HandwritingImportResult.Failure -> {
                warnings += "Handwriting model: ${result.detail}"
                false
            }
        }
    }
}
