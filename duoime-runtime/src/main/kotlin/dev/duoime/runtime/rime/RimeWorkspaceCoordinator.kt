// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.rime

import android.content.Context
import android.net.Uri
import dev.duoime.embed.KeyboardController
import dev.duoime.engine.rime.RimeEngineMetadata
import dev.duoime.engine.rime.RimeImportFailureReason
import dev.duoime.engine.rime.RimeImportResult
import dev.duoime.engine.rime.RimeInputEngine
import dev.duoime.engine.rime.RimeNativeExecutor
import dev.duoime.engine.rime.RimeSchemaInfo
import dev.duoime.engine.rime.RimeStagingResult
import dev.duoime.engine.rime.RimeUserDictEntry
import dev.duoime.engine.rime.RimeUserDictImportFailureReason
import dev.duoime.engine.rime.RimeUserDictImportResult
import dev.duoime.engine.rime.RimeUserDictSyncFailureReason
import dev.duoime.engine.rime.RimeUserDictSyncResult
import dev.duoime.engine.rime.RimeWorkspaceBusyException
import dev.duoime.engine.rime.RimeWorkspaceDeployer
import dev.duoime.engine.rime.RimeWorkspaceInstaller
import dev.duoime.engine.rime.RimeWorkspaceManager
import dev.duoime.engine.rime.RimeWorkspacePaths
import dev.duoime.runtime.engine.DuoImeEngineSessionFactory
import dev.duoime.runtime.settings.DuoImeSettingsStore
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

public enum class RimeWorkspaceBusyOp {
    IMPORTING,
    DEPLOYING,
    RESETTING
}

public sealed interface RimeWorkspaceFeedback {
    public data class Imported(public val customSchemaCount: Int, public val fileCount: Int) : RimeWorkspaceFeedback

    public data object Deployed : RimeWorkspaceFeedback

    public data object ResetComplete : RimeWorkspaceFeedback

    public data class Failed(
        public val reason: RimeImportFailureReason,
        public val detail: String,
        public val rolledBack: Boolean
    ) : RimeWorkspaceFeedback
}

public data class RimeWorkspaceUiState(
    public val schemas: List<RimeSchemaInfo> = emptyList(),
    public val hasCustomFiles: Boolean = false,
    public val busyOp: RimeWorkspaceBusyOp? = null,
    public val feedback: RimeWorkspaceFeedback? = null
) {
    public val isBusy: Boolean
        get() = busyOp != null
}

/**
 * Abstracted backend seam so [RimeWorkspaceCoordinatorEngine] can be thoroughly unit-tested on
 * pure JVM without Android `Context` or native `.so` loading.
 */
public interface RimeWorkspaceHost {
    public suspend fun ensureWorkspacePaths(): RimeWorkspacePaths

    public suspend fun listLiveSchemas(): List<RimeSchemaInfo>?

    public suspend fun <T> runTransaction(block: (RimeWorkspacePaths, RimeWorkspaceDeployer) -> T): T

    public suspend fun <T> runQuiesced(block: (File) -> T): T = block(ensureWorkspacePaths().userDir)

    public fun selectSchemaPreference(schemaId: String?)
}

/**
 * Stateful, mutex-serialized Rime workspace engine coordinating schema inspection, Phase 1/Phase 2
 * SAF staging and atomic commit, redeployment, quiesced backup snapshot/restore, and reset.
 */
public class RimeWorkspaceCoordinatorEngine(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    private val operationMutex = Mutex()
    private val _uiState = MutableStateFlow(RimeWorkspaceUiState())
    public val uiState: StateFlow<RimeWorkspaceUiState> = _uiState.asStateFlow()

    public suspend fun <T> withOperationLock(block: suspend () -> T): T = operationMutex.withLock {
        block()
    }

    @Suppress("TooGenericExceptionCaught")
    public suspend fun refreshSchemas(host: RimeWorkspaceHost): Unit = operationMutex.withLock {
        try {
            val paths = withContext(ioDispatcher) { host.ensureWorkspacePaths() }
            val liveSchemas = runCatching { host.listLiveSchemas() }.getOrNull()
            val schemas = if (!liveSchemas.isNullOrEmpty()) {
                liveSchemas
            } else {
                withContext(ioDispatcher) { RimeWorkspaceManager.discoverInstalledSchemasFromDisk(paths) }
            }
            val hasCustom = withContext(ioDispatcher) { RimeWorkspaceManager.hasCustomUserFiles(paths) }
            _uiState.value = _uiState.value.copy(
                schemas = schemas,
                hasCustomFiles = hasCustom
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // Keep prior schema state on transient refresh error.
        }
    }

    @Suppress("TooGenericExceptionCaught")
    public suspend fun importStaged(
        host: RimeWorkspaceHost,
        stageToDir: suspend (File) -> RimeStagingResult
    ): RimeImportResult = operationMutex.withLock {
        _uiState.value = _uiState.value.copy(busyOp = RimeWorkspaceBusyOp.IMPORTING, feedback = null)
        var stageDir: File? = null
        try {
            val paths = withContext(ioDispatcher) { host.ensureWorkspacePaths() }
            val workspaceRoot = paths.userDir.parentFile
                ?: return@withLock finishFailure(
                    RimeImportFailureReason.IO_ERROR,
                    "Invalid Rime workspace directory",
                    rolledBack = false
                )
            val createdStage = File(workspaceRoot, ".saf_stage_${System.nanoTime()}")
            stageDir = createdStage

            // Phase 1: stream SAF I/O strictly on ioDispatcher without touching live IME session
            val staged = withContext(ioDispatcher) { stageToDir(createdStage) }
            if (staged is RimeStagingResult.Failure) {
                return@withLock finishFailure(staged.reason, staged.detail, rolledBack = false)
            }

            // Phase 2: brief exclusive native swap + deploy transaction
            val result = host.runTransaction { txPaths, deployer ->
                RimeWorkspaceManager.commitStagedWorkspace(txPaths, staged as RimeStagingResult.Success, deployer)
            }
            val hasCustom = withContext(ioDispatcher) { RimeWorkspaceManager.hasCustomUserFiles(paths) }
            when (result) {
                is RimeImportResult.Success -> {
                    val autoSelect = result.importedCustomSchemaIds.firstOrNull()
                    if (autoSelect != null) {
                        host.selectSchemaPreference(autoSelect)
                    }
                    _uiState.value = RimeWorkspaceUiState(
                        schemas = result.schemas,
                        hasCustomFiles = hasCustom,
                        busyOp = null,
                        feedback = RimeWorkspaceFeedback.Imported(
                            customSchemaCount = result.importedCustomSchemaIds.size,
                            fileCount = result.fileCount
                        )
                    )
                }
                is RimeImportResult.Failure -> {
                    val refreshed = withContext(ioDispatcher) {
                        RimeWorkspaceManager.discoverInstalledSchemasFromDisk(paths)
                    }
                    _uiState.value = RimeWorkspaceUiState(
                        schemas = refreshed,
                        hasCustomFiles = hasCustom,
                        busyOp = null,
                        feedback = RimeWorkspaceFeedback.Failed(result.reason, result.detail, result.rolledBack)
                    )
                }
            }
            result
        } catch (cancelled: CancellationException) {
            _uiState.value = _uiState.value.copy(busyOp = null)
            throw cancelled
        } catch (err: Throwable) {
            finishFailure(
                reason = RimeImportFailureReason.DEPLOY_FAILED,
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
    public suspend fun redeployWorkspace(host: RimeWorkspaceHost): Boolean = operationMutex.withLock {
        _uiState.value = _uiState.value.copy(busyOp = RimeWorkspaceBusyOp.DEPLOYING, feedback = null)
        try {
            val paths = withContext(ioDispatcher) { host.ensureWorkspacePaths() }
            val deployed = host.runTransaction { txPaths, deployer ->
                RimeWorkspaceManager.redeployWorkspace(txPaths, deployer)
            }
            val hasCustom = withContext(ioDispatcher) { RimeWorkspaceManager.hasCustomUserFiles(paths) }
            if (!deployed.isNullOrEmpty()) {
                _uiState.value = RimeWorkspaceUiState(
                    schemas = deployed,
                    hasCustomFiles = hasCustom,
                    busyOp = null,
                    feedback = RimeWorkspaceFeedback.Deployed
                )
                true
            } else {
                _uiState.value = _uiState.value.copy(
                    hasCustomFiles = hasCustom,
                    busyOp = null,
                    feedback = RimeWorkspaceFeedback.Failed(
                        reason = RimeImportFailureReason.DEPLOY_FAILED,
                        detail = "Rime workspace deploy returned no schemas",
                        rolledBack = false
                    )
                )
                false
            }
        } catch (cancelled: CancellationException) {
            _uiState.value = _uiState.value.copy(busyOp = null)
            throw cancelled
        } catch (err: Throwable) {
            _uiState.value = _uiState.value.copy(
                busyOp = null,
                feedback = RimeWorkspaceFeedback.Failed(
                    reason = RimeImportFailureReason.DEPLOY_FAILED,
                    detail = err.message ?: err::class.simpleName.orEmpty(),
                    rolledBack = false
                )
            )
            false
        }
    }

    @Suppress("TooGenericExceptionCaught")
    public suspend fun restoreUserDirectory(host: RimeWorkspaceHost, stagedUserDir: File): Boolean =
        operationMutex.withLock {
            _uiState.value = _uiState.value.copy(busyOp = RimeWorkspaceBusyOp.DEPLOYING, feedback = null)
            try {
                val paths = withContext(ioDispatcher) { host.ensureWorkspacePaths() }
                val ok = host.runTransaction { txPaths, deployer ->
                    RimeWorkspaceManager.restoreUserDirectory(txPaths, stagedUserDir, deployer)
                }
                val schemas = runCatching { host.listLiveSchemas() }.getOrNull()
                    ?.takeIf { it.isNotEmpty() }
                    ?: withContext(ioDispatcher) { RimeWorkspaceManager.discoverInstalledSchemasFromDisk(paths) }
                val hasCustom = withContext(ioDispatcher) { RimeWorkspaceManager.hasCustomUserFiles(paths) }
                _uiState.value = RimeWorkspaceUiState(
                    schemas = schemas,
                    hasCustomFiles = hasCustom,
                    busyOp = null,
                    feedback = if (ok) {
                        RimeWorkspaceFeedback.Deployed
                    } else {
                        RimeWorkspaceFeedback.Failed(
                            reason = RimeImportFailureReason.DEPLOY_FAILED,
                            detail = "Rime user workspace restore failed",
                            rolledBack = true
                        )
                    }
                )
                ok
            } catch (cancelled: CancellationException) {
                _uiState.value = _uiState.value.copy(busyOp = null)
                throw cancelled
            } catch (err: Throwable) {
                finishFailure(
                    reason = RimeImportFailureReason.DEPLOY_FAILED,
                    detail = err.message ?: err::class.simpleName.orEmpty(),
                    rolledBack = false
                )
                false
            }
        }

    public suspend fun snapshotUserDirectory(host: RimeWorkspaceHost, targetDir: File): Boolean =
        operationMutex.withLock {
            host.runQuiesced { userDir ->
                RimeWorkspaceManager.snapshotUserDirectory(userDir, targetDir)
            }
        }

    @Suppress("TooGenericExceptionCaught")
    public suspend fun resetWorkspace(host: RimeWorkspaceHost): RimeImportResult = operationMutex.withLock {
        _uiState.value = _uiState.value.copy(busyOp = RimeWorkspaceBusyOp.RESETTING, feedback = null)
        try {
            val paths = withContext(ioDispatcher) { host.ensureWorkspacePaths() }
            val result = host.runTransaction { txPaths, deployer ->
                RimeWorkspaceManager.resetToStarterWorkspace(txPaths, deployer)
            }
            val hasCustom = withContext(ioDispatcher) { RimeWorkspaceManager.hasCustomUserFiles(paths) }
            when (result) {
                is RimeImportResult.Success -> {
                    host.selectSchemaPreference(null)
                    _uiState.value = RimeWorkspaceUiState(
                        schemas = result.schemas,
                        hasCustomFiles = hasCustom,
                        busyOp = null,
                        feedback = RimeWorkspaceFeedback.ResetComplete
                    )
                }
                is RimeImportResult.Failure -> {
                    _uiState.value = _uiState.value.copy(
                        hasCustomFiles = hasCustom,
                        busyOp = null,
                        feedback = RimeWorkspaceFeedback.Failed(result.reason, result.detail, result.rolledBack)
                    )
                }
            }
            result
        } catch (cancelled: CancellationException) {
            _uiState.value = _uiState.value.copy(busyOp = null)
            throw cancelled
        } catch (err: Throwable) {
            finishFailure(
                reason = RimeImportFailureReason.DEPLOY_FAILED,
                detail = err.message ?: err::class.simpleName.orEmpty(),
                rolledBack = false
            )
        }
    }

    private fun finishFailure(
        reason: RimeImportFailureReason,
        detail: String,
        rolledBack: Boolean
    ): RimeImportResult.Failure {
        _uiState.value = _uiState.value.copy(
            busyOp = null,
            feedback = RimeWorkspaceFeedback.Failed(reason, detail, rolledBack)
        )
        return RimeImportResult.Failure(reason, detail, rolledBack)
    }
}

internal data class RimeWorkspaceCoordinatorConfig(
    val appContext: Context?,
    val settingsStore: DuoImeSettingsStore,
    val distributionVersion: String,
    val workspaceRoot: File,
    val coordinatorScope: CoroutineScope,
    val ownsScope: Boolean,
    val engineSessionFactory: DuoImeEngineSessionFactory? = null,
    val customHost: RimeWorkspaceHost? = null
)

/**
 * Host-owned, lifecycle-scoped coordinator bridging Rime workspace actions (schema listing, SAF
 * ZIP/folder import, deploy, backup snapshot/restore, reset, and user-dictionary text import) with
 * an attached live [KeyboardController], falling back cleanly to [RimeNativeExecutor] offline
 * transactions whenever no live Rime session is active.
 *
 * Lock safety: `operationMutex` is never acquired during engine bootstrap or `reloadEngine`,
 * preventing AB-BA deadlocks with [KeyboardController]'s actor.
 */
public class RimeWorkspaceCoordinator internal constructor(
    private val config: RimeWorkspaceCoordinatorConfig
) : AutoCloseable {

    public constructor(
        context: Context,
        settingsStore: DuoImeSettingsStore,
        distributionVersion: String = DuoImeEngineSessionFactory.DEFAULT_DISTRIBUTION_VERSION,
        workspaceRoot: File = RimeWorkspaceInstaller.defaultWorkspaceRoot(context.applicationContext ?: context)
    ) : this(
        RimeWorkspaceCoordinatorConfig(
            appContext = context.applicationContext ?: context,
            settingsStore = settingsStore,
            distributionVersion = distributionVersion,
            workspaceRoot = workspaceRoot,
            coordinatorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            ownsScope = true
        )
    )

    public constructor(
        context: Context,
        settingsStore: DuoImeSettingsStore,
        scope: CoroutineScope,
        distributionVersion: String = DuoImeEngineSessionFactory.DEFAULT_DISTRIBUTION_VERSION,
        workspaceRoot: File = RimeWorkspaceInstaller.defaultWorkspaceRoot(context.applicationContext ?: context)
    ) : this(
        RimeWorkspaceCoordinatorConfig(
            appContext = context.applicationContext ?: context,
            settingsStore = settingsStore,
            distributionVersion = distributionVersion,
            workspaceRoot = workspaceRoot,
            coordinatorScope = scope,
            ownsScope = false
        )
    )

    private val activeControllerRef = AtomicReference<KeyboardController?>(null)
    private val engine = RimeWorkspaceCoordinatorEngine()
    private val fallbackSessionFactory: DuoImeEngineSessionFactory? by lazy {
        config.appContext?.let { ctx ->
            DuoImeEngineSessionFactory(
                context = ctx,
                distributionVersion = config.distributionVersion,
                workspaceRoot = config.workspaceRoot
            )
        }
    }

    public val uiState: StateFlow<RimeWorkspaceUiState> = engine.uiState

    public val workspaceRoot: File
        get() = config.workspaceRoot

    internal val attachedController: KeyboardController?
        get() = activeControllerRef.get()

    public fun attachController(controller: KeyboardController) {
        activeControllerRef.set(controller)
    }

    public fun detachController(controller: KeyboardController) {
        activeControllerRef.compareAndSet(controller, null)
    }

    public fun refreshSchemas() {
        val host = resolveHost()
        config.coordinatorScope.launch {
            engine.refreshSchemas(host)
        }
    }

    public fun importZip(uri: Uri) {
        val appContext = requireAppContext()
        val host = resolveHost()
        config.coordinatorScope.launch {
            engine.importStaged(host) { stageDir ->
                RimeSafImporter.stageZipUri(appContext, uri, stageDir)
            }
        }
    }

    public fun importTree(treeUri: Uri) {
        val appContext = requireAppContext()
        val host = resolveHost()
        config.coordinatorScope.launch {
            engine.importStaged(host) { stageDir ->
                RimeSafImporter.stageTreeUri(appContext, treeUri, stageDir)
            }
        }
    }

    public fun redeployWorkspace() {
        val host = resolveHost()
        config.coordinatorScope.launch {
            engine.redeployWorkspace(host)
        }
    }

    public fun resetWorkspace() {
        val host = resolveHost()
        config.coordinatorScope.launch {
            engine.resetWorkspace(host)
        }
    }

    public suspend fun restoreUserDirectory(stagedUserDir: File): Boolean =
        engine.restoreUserDirectory(resolveHost(), stagedUserDir)

    public suspend fun snapshotUserDirectory(targetDir: File): Boolean =
        engine.snapshotUserDirectory(resolveHost(), targetDir)

    public fun selectSchema(schemaId: String?) {
        config.settingsStore.updateRimeSchemaSelection(schemaId)
    }

    /**
     * Imports a standard Rime user-dictionary text file (`text\tcode[\tweight]`) serialized under
     * this coordinator's workspace lock, delegating to the live [RimeInputEngine] if attached or
     * offline [RimeNativeExecutor] otherwise.
     */
    public suspend fun importUserDictFile(
        textFile: File,
        dictName: String = RimeEngineMetadata.DEFAULT_USER_DICT_NAME
    ): RimeUserDictImportResult = engine.withOperationLock {
        val factory = resolveSessionFactory() ?: return@withOperationLock RimeUserDictImportResult.Failure(
            RimeUserDictImportFailureReason.NOT_INITIALIZED,
            "Rime engine session factory is not configured"
        )
        factory.importUserDictFile(
            textFile = textFile,
            dictName = dictName,
            controller = activeControllerRef.get()
        )
    }

    /**
     * Normalizes raw standard Rime user-dictionary text (`text\tcode[\tweight]`) and imports it
     * serialized under this coordinator's workspace lock.
     */
    public suspend fun importUserDictText(
        text: String,
        dictName: String = RimeEngineMetadata.DEFAULT_USER_DICT_NAME
    ): RimeUserDictImportResult = engine.withOperationLock {
        val factory = resolveSessionFactory() ?: return@withOperationLock RimeUserDictImportResult.Failure(
            RimeUserDictImportFailureReason.NOT_INITIALIZED,
            "Rime engine session factory is not configured"
        )
        factory.importUserDictText(
            text = text,
            dictName = dictName,
            controller = activeControllerRef.get()
        )
    }

    /**
     * Formats [entries] into standard Rime user-dictionary TSV text and imports them serialized
     * under this coordinator's workspace lock.
     */
    public suspend fun importUserDictEntries(
        entries: Iterable<RimeUserDictEntry>,
        dictName: String = RimeEngineMetadata.DEFAULT_USER_DICT_NAME
    ): RimeUserDictImportResult = engine.withOperationLock {
        val factory = resolveSessionFactory() ?: return@withOperationLock RimeUserDictImportResult.Failure(
            RimeUserDictImportFailureReason.NOT_INITIALIZED,
            "Rime engine session factory is not configured"
        )
        factory.importUserDictEntries(
            entries = entries,
            dictName = dictName,
            controller = activeControllerRef.get()
        )
    }

    /**
     * Runs `librime`'s standard `sync_user_data()` against [syncDir] serialized under this
     * coordinator's workspace lock so sync never races with schema import, deploy, backup, or
     * reset operations.
     */
    public suspend fun syncUserData(installationId: String, syncDir: File): RimeUserDictSyncResult =
        syncUserDataGuarded(
            installationId = installationId,
            syncDir = syncDir,
            shouldProceed = { true },
            onSyncedLocked = {}
        )

    internal suspend fun syncUserDataGuarded(
        installationId: String,
        syncDir: File,
        shouldProceed: () -> Boolean,
        onSyncedLocked: () -> Unit
    ): RimeUserDictSyncResult = engine.withOperationLock {
        val factory = resolveSessionFactory() ?: return@withOperationLock RimeUserDictSyncResult.Failure(
            RimeUserDictSyncFailureReason.NOT_INITIALIZED,
            "Rime engine session factory is not configured"
        )
        factory.syncUserDataGuarded(
            installationId = installationId,
            syncDir = syncDir,
            controller = activeControllerRef.get(),
            shouldProceed = shouldProceed,
            onSyncedLocked = onSyncedLocked
        )
    }

    public override fun close() {
        activeControllerRef.set(null)
        if (config.ownsScope) {
            config.coordinatorScope.cancel()
        }
    }

    private fun resolveSessionFactory(): DuoImeEngineSessionFactory? =
        config.engineSessionFactory ?: fallbackSessionFactory

    private fun resolveHost(): RimeWorkspaceHost = config.customHost ?: AndroidRimeWorkspaceHost(requireAppContext())

    private fun requireAppContext(): Context =
        requireNotNull(config.appContext) { "Android Context is required for Rime workspace operations" }

    private inner class AndroidRimeWorkspaceHost(
        private val appContext: Context
    ) : RimeWorkspaceHost {
        override suspend fun ensureWorkspacePaths(): RimeWorkspacePaths =
            RimeWorkspaceInstaller.installStarterAssets(appContext, config.workspaceRoot)

        override suspend fun listLiveSchemas(): List<RimeSchemaInfo>? {
            val controller = activeControllerRef.get() ?: return null
            return try {
                controller.withActiveEngine { activeEngine ->
                    (activeEngine as? RimeInputEngine)?.listSchemas(includeIncognito = false)
                }
            } catch (cancelled: CancellationException) {
                if (!currentCoroutineContext().isActive) throw cancelled
                null
            }
        }

        override suspend fun <T> runTransaction(block: (RimeWorkspacePaths, RimeWorkspaceDeployer) -> T): T {
            val liveFirst = tryRunOnLiveController(block)
            if (liveFirst is LiveAttempt.Ran) {
                @Suppress("UNCHECKED_CAST")
                return liveFirst.value as T
            }
            return try {
                withContext(Dispatchers.IO) {
                    RimeNativeExecutor.runOfflineTransaction(
                        context = appContext,
                        distributionVersion = config.distributionVersion,
                        workspaceRoot = config.workspaceRoot,
                        block = block
                    )
                }
            } catch (busy: RimeWorkspaceBusyException) {
                val liveRetry = tryRunOnLiveController(block)
                if (liveRetry is LiveAttempt.Ran) {
                    @Suppress("UNCHECKED_CAST")
                    liveRetry.value as T
                } else {
                    throw busy
                }
            }
        }

        override suspend fun <T> runQuiesced(block: (File) -> T): T {
            val liveFirst = tryRunQuiescedOnLiveController(block)
            if (liveFirst is LiveAttempt.Ran) {
                @Suppress("UNCHECKED_CAST")
                return liveFirst.value as T
            }
            val userDir = File(config.workspaceRoot, "user")
            return try {
                withContext(Dispatchers.IO) {
                    RimeNativeExecutor.runWhileOfflineQuiesced { block(userDir) }
                }
            } catch (busy: RimeWorkspaceBusyException) {
                val liveRetry = tryRunQuiescedOnLiveController(block)
                if (liveRetry is LiveAttempt.Ran) {
                    @Suppress("UNCHECKED_CAST")
                    liveRetry.value as T
                } else {
                    throw busy
                }
            }
        }

        private suspend fun <T> tryRunOnLiveController(
            block: (RimeWorkspacePaths, RimeWorkspaceDeployer) -> T
        ): LiveAttempt {
            val controller = activeControllerRef.get() ?: return LiveAttempt.NotRime
            return try {
                controller.withActiveEngine { activeEngine ->
                    if (activeEngine is RimeInputEngine) {
                        LiveAttempt.Ran(activeEngine.runWorkspaceTransaction(block))
                    } else {
                        LiveAttempt.NotRime
                    }
                }
            } catch (cancelled: CancellationException) {
                if (!currentCoroutineContext().isActive) throw cancelled
                LiveAttempt.NotRime
            }
        }

        private suspend fun <T> tryRunQuiescedOnLiveController(block: (File) -> T): LiveAttempt {
            val controller = activeControllerRef.get() ?: return LiveAttempt.NotRime
            return try {
                controller.withActiveEngine { activeEngine ->
                    if (activeEngine is RimeInputEngine) {
                        LiveAttempt.Ran(activeEngine.runQuiescedWorkspaceAction { txPaths -> block(txPaths.userDir) })
                    } else {
                        LiveAttempt.NotRime
                    }
                }
            } catch (cancelled: CancellationException) {
                if (!currentCoroutineContext().isActive) throw cancelled
                LiveAttempt.NotRime
            }
        }

        override fun selectSchemaPreference(schemaId: String?) {
            config.settingsStore.updateRimeSchemaSelection(schemaId)
        }
    }

    private sealed interface LiveAttempt {
        data class Ran(val value: Any?) : LiveAttempt

        data object NotRime : LiveAttempt
    }
}
