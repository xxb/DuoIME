// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.rime

import android.content.Context
import android.net.Uri
import dev.duoime.engine.rime.RimeInstallationConfig
import dev.duoime.engine.rime.RimeUserDictSyncFailureReason
import dev.duoime.engine.rime.RimeUserDictSyncResult
import dev.duoime.runtime.engine.DuoImeEngineSessionFactory
import dev.duoime.runtime.settings.DuoImeSettings
import dev.duoime.runtime.settings.DuoImeSettingsStore
import dev.duoime.runtime.settings.EngineBackend
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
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
 * Outcome feedback reported to Settings UI after a Rime sync folder selection or synchronization.
 */
public sealed interface RimeSyncFeedback {
    public data class Synced(
        public val exportedDictCount: Int,
        public val peerCount: Int,
        public val timestampEpochMs: Long
    ) : RimeSyncFeedback

    public data class FolderSelected(
        public val folderLabel: String
    ) : RimeSyncFeedback

    public data object PermissionExpired : RimeSyncFeedback

    public data object NotRimeBackend : RimeSyncFeedback

    public data class Failed(
        public val detail: String
    ) : RimeSyncFeedback
}

/**
 * Observable UI state for the standard Rime Sync Folder settings card.
 */
public data class RimeSyncUiState(
    public val treeUri: String? = null,
    public val folderLabel: String? = null,
    public val installationId: String? = null,
    public val autoSyncEnabled: Boolean = true,
    public val lastSyncEpochMs: Long = 0L,
    public val isBusy: Boolean = false,
    public val feedback: RimeSyncFeedback? = null
) {
    public val isConfigured: Boolean
        get() = !treeUri.isNullOrBlank()
}

/**
 * Pure-JVM engine coordinating standard Rime Sync Folder mirroring (`<sync_dir>/<id>/<dict>.userdb.txt`)
 * with `librime`'s native `sync_user_data()`, smart idle auto-sync gating, and cooldowns.
 */
@Suppress("LongParameterList")
public class RimeSyncCoordinatorEngine(
    private val settingsStore: DuoImeSettingsStore,
    private val safMirror: RimeSyncSafMirror,
    private val workspaceRoot: File,
    private val runNativeSync: suspend (installationId: String, stagingSyncDir: File) -> RimeUserDictSyncResult,
    private val packageName: String? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val randomHex8Generator: () -> String = DEFAULT_HEX8_GENERATOR,
    private val localDirtyCooldownMs: Long = DEFAULT_LOCAL_DIRTY_COOLDOWN_MS,
    private val peerUpdateCooldownMs: Long = DEFAULT_PEER_UPDATE_COOLDOWN_MS,
    private val failureBackoffMs: Long = DEFAULT_FAILURE_BACKOFF_MS,
    private val runGuardedNativeSync: (
        suspend (
            installationId: String,
            stagingSyncDir: File,
            shouldProceed: () -> Boolean,
            onSyncedLocked: () -> Unit
        ) -> RimeUserDictSyncResult
    )? = null
) {
    private val syncMutex = Mutex()
    private val inputSessionActive = AtomicBoolean(false)
    private val idleGeneration = AtomicLong(0L)

    @Volatile
    private var lastAutoFailureEpochMs: Long = 0L

    private val _uiState = MutableStateFlow(buildUiState(settingsStore.load(), isBusy = false, feedback = null))
    public val uiState: StateFlow<RimeSyncUiState> = _uiState.asStateFlow()

    public fun markInputSessionActive() {
        inputSessionActive.set(true)
        idleGeneration.incrementAndGet()
    }

    public fun markInputSessionIdle(): Long {
        inputSessionActive.set(false)
        return idleGeneration.incrementAndGet()
    }

    private fun isStillIdle(expectedIdleGeneration: Long?): Boolean {
        if (inputSessionActive.get()) return false
        return expectedIdleGeneration == null || idleGeneration.get() == expectedIdleGeneration
    }

    public fun refreshState() {
        val current = _uiState.value
        _uiState.value = buildUiState(settingsStore.load(), isBusy = current.isBusy, feedback = current.feedback)
    }

    public suspend fun selectSyncFolder(treeUriString: String, runInitialSync: Boolean = true): Boolean =
        syncMutex.withLock {
            val cleanUri = treeUriString.trim()
            if (cleanUri.isEmpty()) return@withLock false
            val previousUri = settingsStore.load().rimeSyncTreeUri
            val granted = withContext(ioDispatcher) { safMirror.takePersistablePermission(cleanUri) }
            if (!granted) {
                _uiState.value = buildUiState(
                    settings = settingsStore.load(),
                    isBusy = false,
                    feedback = RimeSyncFeedback.PermissionExpired
                )
                return@withLock false
            }
            val label = withContext(ioDispatcher) { safMirror.resolveDisplayName(cleanUri) }
            val installId = ensureInstallationId(settingsStore.load())
            val updated = settingsStore.updateRimeSyncConfig(
                treeUri = cleanUri,
                folderLabel = label,
                installationId = installId
            )
            if (previousUri != null && previousUri != cleanUri) {
                withContext(ioDispatcher) {
                    safMirror.releasePersistablePermission(previousUri)
                    deleteStagingDirectory()
                }
                settingsStore.recordRimeSyncTimestamp(0L)
            }
            lastAutoFailureEpochMs = 0L
            _uiState.value = buildUiState(
                settings = settingsStore.load(),
                isBusy = false,
                feedback = RimeSyncFeedback.FolderSelected(label)
            )
            if (runInitialSync && updated.engineBackend == EngineBackend.RIME) {
                executeSyncLocked(treeUri = cleanUri, installationId = installId, isAutoSync = false)
            } else {
                true
            }
        }

    public suspend fun clearSyncFolder() {
        syncMutex.withLock {
            val previousUri = settingsStore.load().rimeSyncTreeUri
            withContext(ioDispatcher) {
                if (previousUri != null) {
                    safMirror.releasePersistablePermission(previousUri)
                }
                deleteStagingDirectory()
            }
            settingsStore.updateRimeSyncConfig(
                treeUri = null,
                folderLabel = null,
                installationId = settingsStore.load().rimeSyncInstallationId
            )
            settingsStore.recordRimeSyncTimestamp(0L)
            lastAutoFailureEpochMs = 0L
            _uiState.value = buildUiState(settingsStore.load(), isBusy = false, feedback = null)
        }
    }

    public fun setAutoSyncEnabled(enabled: Boolean) {
        val updated = settingsStore.updateRimeSyncAutoEnabled(enabled)
        _uiState.value = _uiState.value.copy(autoSyncEnabled = updated.rimeSyncAutoEnabled)
    }

    public suspend fun syncNow(): Boolean = syncMutex.withLock {
        val settings = settingsStore.load()
        if (settings.engineBackend != EngineBackend.RIME) {
            _uiState.value = buildUiState(settings, isBusy = false, feedback = RimeSyncFeedback.NotRimeBackend)
            return@withLock false
        }
        val treeUri = settings.rimeSyncTreeUri ?: return@withLock false
        val installId = ensureInstallationId(settings)
        executeSyncLocked(treeUri = treeUri, installationId = installId, isAutoSync = false)
    }

    public suspend fun maybeAutoSyncIfIdle(expectedIdleGeneration: Long? = null): Boolean {
        if (!isStillIdle(expectedIdleGeneration)) return false
        val settings = settingsStore.load()
        val treeUri = settings.rimeSyncTreeUri
        if (settings.engineBackend != EngineBackend.RIME || !settings.rimeSyncAutoEnabled || treeUri.isNullOrBlank()) {
            return false
        }
        if (!syncMutex.tryLock()) return false
        return try {
            maybeAutoSyncLocked(expectedIdleGeneration)
        } finally {
            syncMutex.unlock()
        }
    }

    private suspend fun maybeAutoSyncLocked(expectedIdleGeneration: Long?): Boolean {
        if (!isStillIdle(expectedIdleGeneration)) return false
        val settings = settingsStore.load()
        val treeUri = settings.rimeSyncTreeUri
        if (settings.engineBackend != EngineBackend.RIME || !settings.rimeSyncAutoEnabled || treeUri.isNullOrBlank()) {
            return false
        }
        val now = clockMs()
        if (lastAutoFailureEpochMs > 0L && now - lastAutoFailureEpochMs < failureBackoffMs) {
            return false
        }
        val hasPerm = withContext(ioDispatcher) { safMirror.hasValidPermission(treeUri) }
        if (!hasPerm) {
            lastAutoFailureEpochMs = now
            _uiState.value = buildUiState(settings, isBusy = false, feedback = RimeSyncFeedback.PermissionExpired)
            return false
        }
        val installId = ensureInstallationId(settings)
        val lastSyncMs = settings.rimeLastSyncEpochMs
        val elapsed = (now - lastSyncMs).coerceAtLeast(0L)
        val shouldSync = shouldRunAutoSync(
            treeUri = treeUri,
            installId = installId,
            lastSyncMs = lastSyncMs,
            elapsedSinceSyncMs = elapsed
        )
        if (!shouldSync || !isStillIdle(expectedIdleGeneration)) return false
        return executeSyncLocked(
            treeUri = treeUri,
            installationId = installId,
            isAutoSync = true,
            expectedIdleGeneration = expectedIdleGeneration
        )
    }

    private suspend fun shouldRunAutoSync(
        treeUri: String,
        installId: String,
        lastSyncMs: Long,
        elapsedSinceSyncMs: Long
    ): Boolean {
        val checkPeer = lastSyncMs <= 0L || elapsedSinceSyncMs >= peerUpdateCooldownMs
        if (checkPeer && withContext(ioDispatcher) { safMirror.hasNewerPeerSnapshot(treeUri, installId, lastSyncMs) }) {
            return true
        }
        val checkLocal = lastSyncMs <= 0L || elapsedSinceSyncMs >= localDirtyCooldownMs
        if (!checkLocal) return false
        val userDir = File(workspaceRoot, USER_DIR_NAME)
        val maxLocalModMs = withContext(ioDispatcher) { scanMaxUserDbLastModifiedMs(userDir) }
        return maxLocalModMs > lastSyncMs
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun executeSyncLocked(
        treeUri: String,
        installationId: String,
        isAutoSync: Boolean,
        expectedIdleGeneration: Long? = null
    ): Boolean {
        val previousFeedback = _uiState.value.feedback
        val shouldProceed: () -> Boolean = { !isAutoSync || isStillIdle(expectedIdleGeneration) }
        if (!shouldProceed()) return false
        _uiState.value = buildUiState(settingsStore.load(), isBusy = true, feedback = null)
        return try {
            val hasPerm = withContext(ioDispatcher) { safMirror.hasValidPermission(treeUri) }
            if (!hasPerm) {
                return failSyncLocked(isAutoSync, RimeSyncFeedback.PermissionExpired)
            }
            val stagingDir = File(workspaceRoot, SYNC_STAGING_DIR_NAME)
            val pullSummary = withContext(ioDispatcher) {
                safMirror.pullPeerSnapshots(treeUri, installationId, stagingDir)
            }
            if (!shouldProceed()) {
                _uiState.value = buildUiState(settingsStore.load(), isBusy = false, feedback = previousFeedback)
                return false
            }
            var capturedWatermarkMs = 0L
            val nativeResult = invokeNativeSync(
                installationId = installationId,
                stagingDir = stagingDir,
                shouldProceed = shouldProceed,
                onSyncedLocked = { capturedWatermarkMs = captureLocalWatermarkEpochMs() }
            )
            handleNativeSyncOutcome(
                nativeResult = nativeResult,
                treeUri = treeUri,
                installationId = installationId,
                stagingDir = stagingDir,
                pullSummary = pullSummary,
                capturedWatermarkMs = capturedWatermarkMs,
                isAutoSync = isAutoSync,
                previousFeedback = previousFeedback
            )
        } catch (cancelled: CancellationException) {
            _uiState.value = buildUiState(settingsStore.load(), isBusy = false, feedback = null)
            throw cancelled
        } catch (err: Throwable) {
            failSyncLocked(isAutoSync, RimeSyncFeedback.Failed(err.message ?: err::class.simpleName.orEmpty()))
        }
    }

    private suspend fun invokeNativeSync(
        installationId: String,
        stagingDir: File,
        shouldProceed: () -> Boolean,
        onSyncedLocked: () -> Unit
    ): RimeUserDictSyncResult {
        val guarded = runGuardedNativeSync
        if (guarded != null) {
            return guarded(installationId, stagingDir, shouldProceed, onSyncedLocked)
        }
        if (!shouldProceed()) {
            return RimeUserDictSyncResult.Failure(
                RimeUserDictSyncFailureReason.WORKSPACE_BUSY,
                DuoImeEngineSessionFactory.SYNC_DEFERRED_ACTIVE_SESSION
            )
        }
        val res = runNativeSync(installationId, stagingDir)
        if (res is RimeUserDictSyncResult.Success) {
            onSyncedLocked()
        }
        return res
    }

    @Suppress("LongParameterList")
    private suspend fun handleNativeSyncOutcome(
        nativeResult: RimeUserDictSyncResult,
        treeUri: String,
        installationId: String,
        stagingDir: File,
        pullSummary: RimeSyncPullSummary,
        capturedWatermarkMs: Long,
        isAutoSync: Boolean,
        previousFeedback: RimeSyncFeedback?
    ): Boolean = when (nativeResult) {
        is RimeUserDictSyncResult.Success -> {
            val pushSummary = withContext(ioDispatcher) {
                safMirror.pushSelfSnapshots(treeUri, installationId, stagingDir)
            }
            val completedAt = if (capturedWatermarkMs > 0L) capturedWatermarkMs else captureLocalWatermarkEpochMs()
            settingsStore.recordRimeSyncTimestamp(completedAt)
            lastAutoFailureEpochMs = 0L
            _uiState.value = buildUiState(
                settings = settingsStore.load(),
                isBusy = false,
                feedback = RimeSyncFeedback.Synced(
                    exportedDictCount = pushSummary.pushedCount,
                    peerCount = pullSummary.peerCount,
                    timestampEpochMs = completedAt
                )
            )
            true
        }
        is RimeUserDictSyncResult.Failure -> {
            if (isAutoSync && nativeResult.detail == DuoImeEngineSessionFactory.SYNC_DEFERRED_ACTIVE_SESSION) {
                _uiState.value = buildUiState(settingsStore.load(), isBusy = false, feedback = previousFeedback)
                false
            } else {
                failSyncLocked(isAutoSync, RimeSyncFeedback.Failed(nativeResult.detail))
            }
        }
    }

    private fun failSyncLocked(isAutoSync: Boolean, feedback: RimeSyncFeedback): Boolean {
        if (isAutoSync) lastAutoFailureEpochMs = clockMs()
        _uiState.value = buildUiState(settingsStore.load(), isBusy = false, feedback = feedback)
        return false
    }

    private fun deleteStagingDirectory() {
        val staging = File(workspaceRoot, SYNC_STAGING_DIR_NAME)
        if (staging.exists()) {
            staging.deleteRecursively()
        }
    }

    private fun captureLocalWatermarkEpochMs(): Long {
        val now = clockMs()
        val maxLocal = scanMaxUserDbLastModifiedMs(File(workspaceRoot, USER_DIR_NAME))
        return maxOf(now, maxLocal)
    }

    private fun ensureInstallationId(settings: DuoImeSettings): String {
        val existing = settings.rimeSyncInstallationId
        if (!existing.isNullOrBlank() && RimeInstallationConfig.validateInstallationId(existing) == null) {
            return existing
        }
        val generated = RimeInstallationConfig.generateInstallationId(packageName, randomHex8Generator())
        settingsStore.updateRimeSyncConfig(
            treeUri = settings.rimeSyncTreeUri,
            folderLabel = settings.rimeSyncFolderLabel,
            installationId = generated
        )
        return generated
    }

    private fun buildUiState(settings: DuoImeSettings, isBusy: Boolean, feedback: RimeSyncFeedback?): RimeSyncUiState =
        RimeSyncUiState(
            treeUri = settings.rimeSyncTreeUri,
            folderLabel = settings.rimeSyncFolderLabel,
            installationId = settings.rimeSyncInstallationId,
            autoSyncEnabled = settings.rimeSyncAutoEnabled,
            lastSyncEpochMs = settings.rimeLastSyncEpochMs,
            isBusy = isBusy,
            feedback = feedback
        )

    public companion object {
        public const val SYNC_STAGING_DIR_NAME: String = "sync_staging"
        public const val DEFAULT_LOCAL_DIRTY_COOLDOWN_MS: Long = 5L * 60L * 1000L
        public const val DEFAULT_PEER_UPDATE_COOLDOWN_MS: Long = 15L * 1000L
        public const val DEFAULT_FAILURE_BACKOFF_MS: Long = 60L * 1000L

        private const val USER_DIR_NAME: String = "user"
        private val IGNORED_USERDB_FILES: Set<String> = setOf("LOCK", "LOG", "LOG.old")

        internal val DEFAULT_HEX8_GENERATOR: () -> String = {
            val bytes = ByteArray(4)
            SecureRandom().nextBytes(bytes)
            bytes.joinToString(separator = "") { b -> "%02x".format(b.toInt() and 0xFF) }
        }

        /**
         * Returns the latest `lastModified` epoch timestamp of actual LevelDB/userdb data files
         * inside `<userDir>/<dict>.userdb/`, skipping transient `LOCK`/`LOG` files touched on session
         * open/close without user edits.
         */
        public fun scanMaxUserDbLastModifiedMs(userDir: File): Long {
            if (!userDir.isDirectory) return 0L
            val entries = userDir.listFiles() ?: return 0L
            var maxMod = 0L
            for (entry in entries) {
                val lower = entry.name.lowercase()
                val entryMod = when {
                    entry.isDirectory && lower.endsWith(".userdb") -> maxUserDbDirModifiedMs(entry)
                    entry.isFile && (lower.endsWith(".userdb.kct") || lower.endsWith(".userdb.txt")) ->
                        entry.lastModified()
                    else -> 0L
                }
                if (entryMod > maxMod) maxMod = entryMod
            }
            return maxMod
        }

        private fun maxUserDbDirModifiedMs(dir: File): Long {
            val children = dir.listFiles() ?: return 0L
            var maxMod = 0L
            for (child in children) {
                if (child.isFile && child.name !in IGNORED_USERDB_FILES) {
                    maxMod = maxOf(maxMod, child.lastModified())
                }
            }
            return maxMod
        }
    }
}

internal object NoOpRimeSyncSafMirror : RimeSyncSafMirror {
    override fun takePersistablePermission(treeUriString: String): Boolean = false

    override fun hasValidPermission(treeUriString: String): Boolean = false

    override fun releasePersistablePermission(treeUriString: String) = Unit

    override fun resolveDisplayName(treeUriString: String): String = RimeSyncSafRules.fallbackFolderLabel(treeUriString)

    override fun hasNewerPeerSnapshot(treeUriString: String, selfInstallationId: String, sinceEpochMs: Long): Boolean =
        false

    override fun pullPeerSnapshots(
        treeUriString: String,
        selfInstallationId: String,
        stagingSyncDir: File
    ): RimeSyncPullSummary = RimeSyncPullSummary(peerCount = 0, fileCount = 0)

    override fun pushSelfSnapshots(
        treeUriString: String,
        selfInstallationId: String,
        stagingSyncDir: File
    ): RimeSyncPushSummary = RimeSyncPushSummary(pushedCount = 0)
}

internal data class RimeSyncCoordinatorConfig(
    val settingsStore: DuoImeSettingsStore,
    val safMirror: RimeSyncSafMirror,
    val workspaceRoot: File,
    val rimeWorkspace: RimeWorkspaceCoordinator,
    val packageName: String?,
    val coordinatorScope: CoroutineScope,
    val ownsScope: Boolean
)

/**
 * Host-owned, lifecycle-scoped coordinator managing the standard Rime Sync Folder workflow across
 * standalone DuoIME and embedded hosts via Android SAF + `librime` `sync_user_data()`.
 */
public class RimeSyncCoordinator internal constructor(
    private val config: RimeSyncCoordinatorConfig
) : AutoCloseable {

    public constructor(
        context: Context,
        settingsStore: DuoImeSettingsStore,
        rimeWorkspace: RimeWorkspaceCoordinator,
        scope: CoroutineScope? = null
    ) : this(
        RimeSyncCoordinatorConfig(
            settingsStore = settingsStore,
            safMirror = AndroidRimeSyncSafMirror(context.applicationContext ?: context),
            workspaceRoot = rimeWorkspace.workspaceRoot,
            rimeWorkspace = rimeWorkspace,
            packageName = (context.applicationContext ?: context).packageName,
            coordinatorScope = scope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default),
            ownsScope = scope == null
        )
    )

    private val engine = RimeSyncCoordinatorEngine(
        settingsStore = config.settingsStore,
        safMirror = config.safMirror,
        workspaceRoot = config.workspaceRoot,
        runNativeSync = { installationId, stagingDir ->
            config.rimeWorkspace.syncUserData(installationId = installationId, syncDir = stagingDir)
        },
        packageName = config.packageName,
        runGuardedNativeSync = { installationId, stagingDir, shouldProceed, onSyncedLocked ->
            config.rimeWorkspace.syncUserDataGuarded(
                installationId = installationId,
                syncDir = stagingDir,
                shouldProceed = shouldProceed,
                onSyncedLocked = onSyncedLocked
            )
        }
    )

    public val uiState: StateFlow<RimeSyncUiState> = engine.uiState

    public fun refreshState() {
        engine.refreshState()
    }

    public fun selectSyncFolder(treeUri: Uri, runInitialSync: Boolean = true) {
        config.coordinatorScope.launch {
            engine.selectSyncFolder(treeUri.toString(), runInitialSync = runInitialSync)
        }
    }

    public fun clearSyncFolder() {
        config.coordinatorScope.launch {
            engine.clearSyncFolder()
        }
    }

    public fun setAutoSyncEnabled(enabled: Boolean) {
        engine.setAutoSyncEnabled(enabled)
    }

    public fun syncNow() {
        config.coordinatorScope.launch {
            engine.syncNow()
        }
    }

    public fun onInputSessionActive() {
        engine.markInputSessionActive()
    }

    public fun onInputSessionIdle() {
        val generation = engine.markInputSessionIdle()
        config.coordinatorScope.launch {
            engine.maybeAutoSyncIfIdle(expectedIdleGeneration = generation)
        }
    }

    public fun maybeAutoSyncIfIdle() {
        config.coordinatorScope.launch {
            engine.maybeAutoSyncIfIdle()
        }
    }

    public override fun close() {
        if (config.ownsScope) {
            config.coordinatorScope.cancel()
        }
    }
}
