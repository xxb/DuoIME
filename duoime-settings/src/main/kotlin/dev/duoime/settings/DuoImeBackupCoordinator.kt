// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.settings

import android.content.Context
import android.net.Uri
import dev.duoime.engine.handwriting.HandwritingEngineMetadata
import dev.duoime.engine.handwriting.HandwritingImportResult
import dev.duoime.engine.handwriting.HandwritingModelSource
import dev.duoime.engine.handwriting.HandwritingWorkspaceInstaller
import dev.duoime.engine.voice.offline.VoiceModelImportResult
import dev.duoime.engine.voice.offline.VoiceModelInstaller
import dev.duoime.engine.voice.offline.VoiceOfflineEngineMetadata
import dev.duoime.runtime.DuoImeRuntime
import dev.duoime.runtime.backup.BackupArchiveCodec
import dev.duoime.runtime.backup.BackupExportSummary
import dev.duoime.runtime.backup.BackupExtractResult
import dev.duoime.runtime.backup.BackupWorkspaceDirs
import dev.duoime.runtime.backup.ExtractedBackup
import dev.duoime.runtime.backup.sanitizeRestoredVoiceEndpoints
import dev.duoime.runtime.settings.DuoImeSettings
import java.io.File
import kotlinx.coroutines.CancellationException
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

public enum class DuoImeBackupBusyOp {
    EXPORTING,
    IMPORTING
}

public sealed interface DuoImeBackupFeedback {
    public data class Exported(public val summary: BackupExportSummary) : DuoImeBackupFeedback

    public data class Imported(
        public val rimeRestored: Boolean,
        public val voiceRestored: Boolean,
        public val handwritingRestored: Boolean,
        public val warningDetail: String? = null
    ) : DuoImeBackupFeedback

    public data class Failed(public val detail: String) : DuoImeBackupFeedback
}

public data class DuoImeBackupUiState(
    public val busyOp: DuoImeBackupBusyOp? = null,
    public val feedback: DuoImeBackupFeedback? = null
) {
    public val isBusy: Boolean
        get() = busyOp != null
}

/**
 * Lifecycle-scoped coordinator managing SAF local backup export & restore across a host-owned
 * [DuoImeRuntime]'s settings store, Rime workspace, offline voice workspace, and handwriting
 * workspace. Zero hidden global singletons; call [close] when the owning scope ends.
 */
public class DuoImeBackupCoordinator private constructor(
    private val appContext: Context,
    private val runtime: DuoImeRuntime,
    private val coordinatorScope: CoroutineScope,
    private val ownsScope: Boolean
) : AutoCloseable {

    public constructor(
        context: Context,
        runtime: DuoImeRuntime
    ) : this(
        appContext = context.applicationContext ?: context,
        runtime = runtime,
        coordinatorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        ownsScope = true
    )

    public constructor(
        context: Context,
        runtime: DuoImeRuntime,
        scope: CoroutineScope
    ) : this(
        appContext = context.applicationContext ?: context,
        runtime = runtime,
        coordinatorScope = scope,
        ownsScope = false
    )

    private val operationMutex = Mutex()
    private val _uiState = MutableStateFlow(DuoImeBackupUiState())
    public val uiState: StateFlow<DuoImeBackupUiState> = _uiState.asStateFlow()

    public fun exportBackup(uri: Uri) {
        coordinatorScope.launch {
            runExport(uri)
        }
    }

    public fun importBackup(uri: Uri, onSettingsRestored: (DuoImeSettings) -> Unit) {
        coordinatorScope.launch {
            runImport(uri, onSettingsRestored)
        }
    }

    public override fun close() {
        if (ownsScope) {
            coordinatorScope.cancel()
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun runExport(uri: Uri) = operationMutex.withLock {
        _uiState.value = DuoImeBackupUiState(busyOp = DuoImeBackupBusyOp.EXPORTING, feedback = null)
        val rimeSnapshotDir = File(appContext.cacheDir, ".backup_export_rime_${System.nanoTime()}")
        try {
            val hasRimeSnapshot = runtime.rimeWorkspace.snapshotUserDirectory(rimeSnapshotDir)
            val summary = runtime.voiceWorkspace.withWorkspaceReadLock {
                runtime.handwritingWorkspace.withWorkspaceReadLock {
                    withContext(Dispatchers.IO) {
                        val settings = runtime.settingsStore.load()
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
            _uiState.value = DuoImeBackupUiState(busyOp = null, feedback = DuoImeBackupFeedback.Exported(summary))
        } catch (cancelled: CancellationException) {
            _uiState.value = _uiState.value.copy(busyOp = null)
            throw cancelled
        } catch (err: Throwable) {
            _uiState.value = DuoImeBackupUiState(
                busyOp = null,
                feedback = DuoImeBackupFeedback.Failed(err.message ?: err::class.simpleName.orEmpty())
            )
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                if (rimeSnapshotDir.exists()) rimeSnapshotDir.deleteRecursively()
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun runImport(uri: Uri, onSettingsRestored: (DuoImeSettings) -> Unit) = operationMutex.withLock {
        _uiState.value = DuoImeBackupUiState(busyOp = DuoImeBackupBusyOp.IMPORTING, feedback = null)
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
                _uiState.value = DuoImeBackupUiState(
                    busyOp = null,
                    feedback = DuoImeBackupFeedback.Failed(extractResult.detail)
                )
                return@withLock
            }
            val backup = (extractResult as BackupExtractResult.Success).backup
            val outcome = applyExtractedBackup(backup, onSettingsRestored)
            _uiState.value = DuoImeBackupUiState(busyOp = null, feedback = outcome)
        } catch (cancelled: CancellationException) {
            _uiState.value = _uiState.value.copy(busyOp = null)
            throw cancelled
        } catch (err: Throwable) {
            _uiState.value = DuoImeBackupUiState(
                busyOp = null,
                feedback = DuoImeBackupFeedback.Failed(err.message ?: err::class.simpleName.orEmpty())
            )
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                if (stageRoot.exists()) stageRoot.deleteRecursively()
            }
        }
    }

    private suspend fun applyExtractedBackup(
        backup: ExtractedBackup,
        onSettingsRestored: (DuoImeSettings) -> Unit
    ): DuoImeBackupFeedback.Imported {
        val warnings = mutableListOf<String>()
        val rimeRestored = restoreRimeIfPresent(backup.rimeUserDir, warnings)
        val voiceRestored = restoreVoiceIfPresent(backup.voiceUserDir, warnings)
        val hwRestored = restoreHandwritingIfPresent(backup.handwritingUserDir, warnings)

        val guardResult = withContext(Dispatchers.IO) {
            val previous = runtime.settingsStore.load()
            val guarded = sanitizeRestoredVoiceEndpoints(previous, backup.settings) { clearStt, clearPolish ->
                runtime.voiceCapabilities.onlineCapability?.clearApiKeysOnRestore(clearStt, clearPolish) ?: true
            }
            runtime.settingsStore.save(guarded.effectiveSettings)
            guarded
        }
        if (guardResult.credentialClearFailed) {
            warnings += "Online voice endpoints kept unchanged because saved API keys could not be cleared"
        }
        runtime.rimeWorkspace.refreshSchemas()
        runtime.voiceWorkspace.refreshStatus()
        runtime.handwritingWorkspace.refreshStatus()
        withContext(Dispatchers.Main) {
            onSettingsRestored(guardResult.effectiveSettings)
        }
        return DuoImeBackupFeedback.Imported(
            rimeRestored = rimeRestored,
            voiceRestored = voiceRestored,
            handwritingRestored = hwRestored,
            warningDetail = warnings.takeIf { it.isNotEmpty() }?.joinToString("; ")
        )
    }

    private suspend fun restoreRimeIfPresent(rimeUserDir: File?, warnings: MutableList<String>): Boolean {
        if (rimeUserDir == null) return false
        val ok = runtime.rimeWorkspace.restoreUserDirectory(rimeUserDir)
        if (!ok) {
            warnings += "Rime workspace restore failed (kept previous workspace)"
        }
        return ok
    }

    private suspend fun restoreVoiceIfPresent(voiceUserDir: File?, warnings: MutableList<String>): Boolean {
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
        return when (val result = runtime.voiceWorkspace.installDownloadedFiles(modelFile, tokensFile)) {
            is VoiceModelImportResult.Success -> true
            is VoiceModelImportResult.Failure -> {
                warnings += "Voice model: ${result.detail}"
                false
            }
        }
    }

    private suspend fun restoreHandwritingIfPresent(hwUserDir: File?, warnings: MutableList<String>): Boolean {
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
        return when (val result = runtime.handwritingWorkspace.installLocalFiles(modelFile, dictFile)) {
            is HandwritingImportResult.Success -> true
            is HandwritingImportResult.Failure -> {
                warnings += "Handwriting model: ${result.detail}"
                false
            }
        }
    }
}
