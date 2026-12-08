// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.engine

import android.content.Context
import android.util.Log
import dev.duoime.core.engine.EngineSchemas
import dev.duoime.core.engine.InputEngine
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.Language
import dev.duoime.embed.KeyboardController
import dev.duoime.embed.KeyboardUiState
import dev.duoime.engine.lite.LiteInputEngine
import dev.duoime.engine.lite.UserLearningStore
import dev.duoime.engine.rime.RimeEngineMetadata
import dev.duoime.engine.rime.RimeInputEngine
import dev.duoime.engine.rime.RimeNativeExecutor
import dev.duoime.engine.rime.RimeUserDictEntry
import dev.duoime.engine.rime.RimeUserDictImportFailureReason
import dev.duoime.engine.rime.RimeUserDictImportResult
import dev.duoime.engine.rime.RimeUserDictSyncFailureReason
import dev.duoime.engine.rime.RimeUserDictSyncResult
import dev.duoime.engine.rime.RimeWorkspaceInstaller
import dev.duoime.runtime.settings.DuoImeSettings
import dev.duoime.runtime.settings.EngineBackend
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Live runtime status of the active input engine managed by [DuoImeEngineSessionFactory].
 */
public enum class ActiveEngineRuntime {
    NOT_RUNNING,
    STARTING,
    RIME,
    LITE,
    PASS_THROUGH
}

/**
 * Snapshot of the requested engine backend vs. the actual running engine so host UIs can display
 * live status and fallback state without IPC or extra permissions.
 */
public data class ActiveEngineStatus(
    public val requestedBackend: EngineBackend = EngineBackend.RIME,
    public val activeRuntime: ActiveEngineRuntime = ActiveEngineRuntime.NOT_RUNNING,
    public val fallbackTag: String? = null,
    public val rimeVersion: String? = null
) {
    public val isFallback: Boolean
        get() = fallbackTag != null ||
            (
                requestedBackend == EngineBackend.RIME &&
                    activeRuntime != ActiveEngineRuntime.RIME &&
                    activeRuntime != ActiveEngineRuntime.STARTING &&
                    activeRuntime != ActiveEngineRuntime.NOT_RUNNING
                )
}

/**
 * Primary and optional fallback engine factories produced by [DuoImeEngineSessionFactory.prepare].
 */
public data class EngineBootstrapPlan(
    public val primaryFactory: suspend () -> InputEngine,
    public val fallbackFactory: (suspend () -> InputEngine)?
)

/**
 * Abstraction for importing standard Rime user-dictionary text (`text\tcode[\tweight]`) so
 * [DuoImeEngineSessionFactory] can delegate cleanly to `:engine-rime` in production and be
 * pure-JVM unit-tested without native `.so` loading.
 */
public interface RimeUserDictImporter {
    public fun importFile(dictName: String, textFile: File): RimeUserDictImportResult

    public fun importText(dictName: String, text: String): RimeUserDictImportResult

    public fun importEntries(dictName: String, entries: Iterable<RimeUserDictEntry>): RimeUserDictImportResult
}

/**
 * Abstraction for running `librime`'s standard `sync_user_data` against a staged sync directory
 * so [DuoImeEngineSessionFactory] can delegate cleanly to `:engine-rime` in production and be
 * pure-JVM unit-tested without native `.so` loading.
 */
public interface RimeUserDictSyncer {
    public fun syncUserData(installationId: String, syncDir: File): RimeUserDictSyncResult
}

public const val TAG_FALLBACK_LITE: String = "Fallback: RimeUnavailable"
public const val TAG_FALLBACK_PASSTHROUGH_PREFIX: String = "Plain:"

public fun resolveModeSchemaIds(settings: DuoImeSettings): Map<InputMode, String> {
    val customId = settings.customRimeSchemaId?.trim()?.takeIf { it.isNotEmpty() }
    return if (settings.engineBackend == EngineBackend.RIME && customId != null) {
        EngineSchemas.DEFAULT_MODE_MAP + (InputMode.PINYIN_26 to customId)
    } else {
        EngineSchemas.DEFAULT_MODE_MAP
    }
}

public fun resolveSelectedRimeSchemaId(settings: DuoImeSettings): String {
    val customId = settings.customRimeSchemaId?.trim()?.takeIf { it.isNotEmpty() }
    if (customId != null && settings.chineseScheme == ChineseScheme.PINYIN_26) {
        return customId
    }
    return when (settings.chineseScheme) {
        ChineseScheme.PINYIN_26 -> RimeEngineMetadata.SCHEMA_PINYIN_26
        ChineseScheme.PINYIN_T9 -> RimeEngineMetadata.SCHEMA_T9_PINYIN
        ChineseScheme.XIAOHE_SHUANGPIN -> RimeEngineMetadata.SCHEMA_FLYPY
    }
}

public fun resolveInitialSchemaId(settings: DuoImeSettings): String {
    if (settings.preferredLanguage == Language.ENGLISH) {
        return EngineSchemas.ENGLISH
    }
    return when (settings.chineseScheme) {
        ChineseScheme.PINYIN_26 -> settings.customRimeSchemaId?.trim()?.takeIf { it.isNotEmpty() }
            ?: EngineSchemas.PINYIN_26
        ChineseScheme.PINYIN_T9 -> EngineSchemas.T9_PINYIN
        ChineseScheme.XIAOHE_SHUANGPIN -> EngineSchemas.DOUBLE_PINYIN_FLYPY
    }
}

public fun resolveStatusFromUiState(
    current: ActiveEngineStatus,
    requestedBackend: EngineBackend,
    isEngineReady: Boolean,
    isUsingFallback: Boolean,
    issueTag: String?
): ActiveEngineStatus {
    if (!isEngineReady) return current
    if (issueTag != null && issueTag.startsWith(TAG_FALLBACK_PASSTHROUGH_PREFIX)) {
        return ActiveEngineStatus(
            requestedBackend = requestedBackend,
            activeRuntime = ActiveEngineRuntime.PASS_THROUGH,
            fallbackTag = issueTag,
            rimeVersion = null
        )
    }
    if (isUsingFallback && requestedBackend == EngineBackend.RIME) {
        return ActiveEngineStatus(
            requestedBackend = requestedBackend,
            activeRuntime = ActiveEngineRuntime.LITE,
            fallbackTag = issueTag ?: TAG_FALLBACK_LITE,
            rimeVersion = null
        )
    }
    return current
}

/**
 * Lifecycle-scoped engine session factory building Rime primary + automatic Lite fallback
 * [EngineBootstrapPlan]s, publishing generation-ordered [status] updates, and coordinating
 * live-or-offline Rime user-dictionary text import via `:engine-rime`'s `import_user_dict` API.
 */
@Suppress("LongParameterList")
public class DuoImeEngineSessionFactory public constructor(
    private val rimeEngineCreator: (DuoImeSettings) -> InputEngine,
    private val liteEngineFactory: suspend () -> InputEngine = KeyboardController.DEFAULT_ENGINE_FACTORY,
    private val statusSink: ((ActiveEngineStatus) -> Unit)? = null,
    private val onRimeFailure: (Throwable) -> Unit = {},
    private val offlineUserDictImporter: RimeUserDictImporter? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val offlineUserDictSyncer: RimeUserDictSyncer? = null
) {
    /**
     * Android production constructor wiring [RimeInputEngine.create] (primary),
     * [KeyboardController.DEFAULT_ENGINE_FACTORY] (Lite fallback), and [RimeNativeExecutor]
     * offline user-dictionary import against [workspaceRoot].
     */
    public constructor(
        context: Context,
        distributionVersion: String = DEFAULT_DISTRIBUTION_VERSION,
        workspaceRoot: File = RimeWorkspaceInstaller.defaultWorkspaceRoot(context.applicationContext ?: context),
        statusSink: ((ActiveEngineStatus) -> Unit)? = null,
        onRimeFailure: (Throwable) -> Unit = DEFAULT_RIME_FAILURE_LOGGER
    ) : this(
        rimeEngineCreator = { settings ->
            val appContext = context.applicationContext ?: context
            RimeInputEngine.create(
                context = appContext,
                distributionVersion = distributionVersion,
                initialSchemaId = resolveInitialSchemaId(settings),
                initialVariant = settings.chineseVariant,
                initialIncognito = settings.alwaysIncognito,
                workspaceRoot = workspaceRoot
            )
        },
        liteEngineFactory = createPersistentLiteEngineFactory(workspaceRoot),
        statusSink = statusSink,
        onRimeFailure = onRimeFailure,
        offlineUserDictImporter = AndroidOfflineRimeUserDictImporter(
            appContext = context.applicationContext ?: context,
            distributionVersion = distributionVersion,
            workspaceRoot = workspaceRoot
        ),
        ioDispatcher = Dispatchers.IO,
        offlineUserDictSyncer = AndroidOfflineRimeUserDictSyncer(
            appContext = context.applicationContext ?: context,
            distributionVersion = distributionVersion,
            workspaceRoot = workspaceRoot
        )
    )

    private val generation = AtomicLong(0L)
    private val statusLock = Any()

    @Volatile
    private var requestedBackend: EngineBackend = EngineBackend.RIME

    @Volatile
    private var currentStatus: ActiveEngineStatus = ActiveEngineStatus()

    private val _status = MutableStateFlow(ActiveEngineStatus())
    public val status: StateFlow<ActiveEngineStatus> = _status.asStateFlow()

    public fun prepare(settings: DuoImeSettings): EngineBootstrapPlan {
        val gen = generation.incrementAndGet()
        val backend = settings.engineBackend
        requestedBackend = backend
        publishIfLatest(
            gen = gen,
            next = ActiveEngineStatus(
                requestedBackend = backend,
                activeRuntime = ActiveEngineRuntime.STARTING
            )
        )
        return when (backend) {
            EngineBackend.RIME -> EngineBootstrapPlan(
                primaryFactory = {
                    val engine = createRimeEngineLoggingFailures(settings)
                    publishIfLatest(
                        gen = gen,
                        next = ActiveEngineStatus(
                            requestedBackend = EngineBackend.RIME,
                            activeRuntime = ActiveEngineRuntime.RIME,
                            fallbackTag = null,
                            rimeVersion = (engine as? RimeInputEngine)?.rimeVersion
                        )
                    )
                    engine
                },
                fallbackFactory = {
                    val lite = liteEngineFactory()
                    publishIfLatest(
                        gen = gen,
                        next = ActiveEngineStatus(
                            requestedBackend = EngineBackend.RIME,
                            activeRuntime = ActiveEngineRuntime.LITE,
                            fallbackTag = TAG_FALLBACK_LITE,
                            rimeVersion = null
                        )
                    )
                    lite
                }
            )
            EngineBackend.LITE -> EngineBootstrapPlan(
                primaryFactory = {
                    val lite = liteEngineFactory()
                    publishIfLatest(
                        gen = gen,
                        next = ActiveEngineStatus(
                            requestedBackend = EngineBackend.LITE,
                            activeRuntime = ActiveEngineRuntime.LITE,
                            fallbackTag = null,
                            rimeVersion = null
                        )
                    )
                    lite
                },
                fallbackFactory = null
            )
        }
    }

    public fun syncUiState(uiState: KeyboardUiState) {
        val updated = synchronized(statusLock) {
            val current = currentStatus
            val resolved = resolveStatusFromUiState(
                current = current,
                requestedBackend = requestedBackend,
                isEngineReady = uiState.isEngineReady,
                isUsingFallback = uiState.isUsingFallbackEngine,
                issueTag = uiState.engineIssue?.tag
            )
            if (resolved != current) {
                currentStatus = resolved
                _status.value = resolved
                resolved
            } else {
                null
            }
        }
        if (updated != null) {
            statusSink?.invoke(updated)
        }
    }

    /**
     * Resets [status] back to [ActiveEngineRuntime.NOT_RUNNING] and advances the generation
     * counter so any in-flight bootstrap from a previous session cannot overwrite the reset state.
     */
    public fun resetStatus() {
        generation.incrementAndGet()
        val resetValue = ActiveEngineStatus()
        synchronized(statusLock) {
            currentStatus = resetValue
            _status.value = resetValue
        }
        statusSink?.invoke(resetValue)
    }

    /**
     * Imports a standard Rime user-dictionary text file (`text\tcode[\tweight]`) into [dictName]'s
     * `.userdb`. Routes through [controller]'s live [RimeInputEngine] when active so imported
     * entries become immediately searchable, and falls back to offline [RimeNativeExecutor] import
     * (retrying once through [controller] on [RimeUserDictImportFailureReason.WORKSPACE_BUSY]).
     */
    public suspend fun importUserDictFile(
        textFile: File,
        dictName: String = RimeEngineMetadata.DEFAULT_USER_DICT_NAME,
        controller: KeyboardController? = null
    ): RimeUserDictImportResult = runUserDictImport(
        controller = controller,
        liveEngineAction = { engine -> engine.importUserDictFile(dictName, textFile) },
        liveImporterAction = { importer -> importer.importFile(dictName, textFile) },
        offlineAction = { importer -> importer.importFile(dictName, textFile) }
    )

    /**
     * Normalizes raw Rime user-dictionary text (`text\tcode[\tweight]`) and imports it into
     * [dictName]'s `.userdb`, routing through [controller] when Rime is live or offline otherwise.
     */
    public suspend fun importUserDictText(
        text: String,
        dictName: String = RimeEngineMetadata.DEFAULT_USER_DICT_NAME,
        controller: KeyboardController? = null
    ): RimeUserDictImportResult = runUserDictImport(
        controller = controller,
        liveEngineAction = { engine -> engine.importUserDictText(dictName, text) },
        liveImporterAction = { importer -> importer.importText(dictName, text) },
        offlineAction = { importer -> importer.importText(dictName, text) }
    )

    /**
     * Formats [entries] into standard Rime user-dictionary text (`text\tcode\tweight`) and imports
     * them into [dictName]'s `.userdb`, routing through [controller] when Rime is live or offline
     * otherwise.
     */
    public suspend fun importUserDictEntries(
        entries: Iterable<RimeUserDictEntry>,
        dictName: String = RimeEngineMetadata.DEFAULT_USER_DICT_NAME,
        controller: KeyboardController? = null
    ): RimeUserDictImportResult = runUserDictImport(
        controller = controller,
        liveEngineAction = { engine -> engine.importUserDictEntries(dictName, entries) },
        liveImporterAction = { importer -> importer.importEntries(dictName, entries) },
        offlineAction = { importer -> importer.importEntries(dictName, entries) }
    )

    /**
     * Runs `librime`'s standard `sync_user_data()` against [syncDir] using [installationId].
     * Routes through [controller]'s live [RimeInputEngine] when active so merged user-dictionary
     * updates take effect immediately, falling back to offline [RimeNativeExecutor.syncUserData]
     * (retrying once on [RimeUserDictSyncFailureReason.WORKSPACE_BUSY]).
     */
    public suspend fun syncUserData(
        installationId: String,
        syncDir: File,
        controller: KeyboardController? = null
    ): RimeUserDictSyncResult = syncUserDataGuarded(
        installationId = installationId,
        syncDir = syncDir,
        controller = controller,
        shouldProceed = { true },
        onSyncedLocked = {}
    )

    internal suspend fun syncUserDataGuarded(
        installationId: String,
        syncDir: File,
        controller: KeyboardController?,
        shouldProceed: () -> Boolean,
        onSyncedLocked: () -> Unit
    ): RimeUserDictSyncResult {
        val liveFirst = tryRunUserDictSyncOnLiveController(
            controller = controller,
            installationId = installationId,
            syncDir = syncDir,
            shouldProceed = shouldProceed,
            onSyncedLocked = onSyncedLocked
        )
        if (liveFirst != null) return liveFirst

        if (!shouldProceed()) {
            return RimeUserDictSyncResult.Failure(
                RimeUserDictSyncFailureReason.WORKSPACE_BUSY,
                SYNC_DEFERRED_ACTIVE_SESSION
            )
        }
        val offline = offlineUserDictSyncer ?: return RimeUserDictSyncResult.Failure(
            RimeUserDictSyncFailureReason.NOT_INITIALIZED,
            "Offline Rime user dictionary syncer is not configured"
        )
        val offlineResult = withContext(ioDispatcher) {
            if (!shouldProceed()) {
                return@withContext RimeUserDictSyncResult.Failure(
                    RimeUserDictSyncFailureReason.WORKSPACE_BUSY,
                    SYNC_DEFERRED_ACTIVE_SESSION
                )
            }
            val res = offline.syncUserData(installationId, syncDir)
            if (res is RimeUserDictSyncResult.Success) {
                onSyncedLocked()
            }
            res
        }
        if (offlineResult is RimeUserDictSyncResult.Failure &&
            offlineResult.reason == RimeUserDictSyncFailureReason.WORKSPACE_BUSY &&
            offlineResult.detail != SYNC_DEFERRED_ACTIVE_SESSION
        ) {
            val liveRetry = tryRunUserDictSyncOnLiveController(
                controller = controller,
                installationId = installationId,
                syncDir = syncDir,
                shouldProceed = shouldProceed,
                onSyncedLocked = onSyncedLocked
            )
            if (liveRetry != null) return liveRetry
        }
        return offlineResult
    }

    private suspend fun tryRunUserDictSyncOnLiveController(
        controller: KeyboardController?,
        installationId: String,
        syncDir: File,
        shouldProceed: () -> Boolean,
        onSyncedLocked: () -> Unit
    ): RimeUserDictSyncResult? {
        if (controller == null) return null
        return try {
            controller.withActiveEngine { activeEngine ->
                if (activeEngine !is RimeInputEngine && activeEngine !is RimeUserDictSyncer) {
                    return@withActiveEngine null
                }
                if (!shouldProceed()) {
                    return@withActiveEngine RimeUserDictSyncResult.Failure(
                        RimeUserDictSyncFailureReason.WORKSPACE_BUSY,
                        SYNC_DEFERRED_ACTIVE_SESSION
                    )
                }
                val result = when (activeEngine) {
                    is RimeInputEngine -> activeEngine.syncUserData(installationId, syncDir)
                    is RimeUserDictSyncer -> activeEngine.syncUserData(installationId, syncDir)
                    else -> return@withActiveEngine null
                }
                if (result is RimeUserDictSyncResult.Success) {
                    onSyncedLocked()
                }
                result
            }
        } catch (cancelled: CancellationException) {
            if (!currentCoroutineContext().isActive) throw cancelled
            null
        }
    }

    private suspend fun runUserDictImport(
        controller: KeyboardController?,
        liveEngineAction: (RimeInputEngine) -> RimeUserDictImportResult,
        liveImporterAction: (RimeUserDictImporter) -> RimeUserDictImportResult,
        offlineAction: (RimeUserDictImporter) -> RimeUserDictImportResult
    ): RimeUserDictImportResult {
        val liveFirst = tryRunUserDictOnLiveController(controller, liveEngineAction, liveImporterAction)
        if (liveFirst != null) return liveFirst

        val offline = offlineUserDictImporter ?: return RimeUserDictImportResult.Failure(
            RimeUserDictImportFailureReason.NOT_INITIALIZED,
            "Offline Rime user dictionary importer is not configured"
        )
        val offlineResult = withContext(ioDispatcher) { offlineAction(offline) }
        if (offlineResult is RimeUserDictImportResult.Failure &&
            offlineResult.reason == RimeUserDictImportFailureReason.WORKSPACE_BUSY
        ) {
            val liveRetry = tryRunUserDictOnLiveController(controller, liveEngineAction, liveImporterAction)
            if (liveRetry != null) return liveRetry
        }
        return offlineResult
    }

    private suspend fun tryRunUserDictOnLiveController(
        controller: KeyboardController?,
        liveEngineAction: (RimeInputEngine) -> RimeUserDictImportResult,
        liveImporterAction: (RimeUserDictImporter) -> RimeUserDictImportResult
    ): RimeUserDictImportResult? {
        if (controller == null) return null
        return try {
            controller.withActiveEngine { activeEngine ->
                when (activeEngine) {
                    is RimeInputEngine -> liveEngineAction(activeEngine)
                    is RimeUserDictImporter -> liveImporterAction(activeEngine)
                    else -> null
                }
            }
        } catch (cancelled: CancellationException) {
            if (!currentCoroutineContext().isActive) throw cancelled
            null
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun createRimeEngineLoggingFailures(settings: DuoImeSettings): InputEngine = try {
        rimeEngineCreator(settings)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (err: Throwable) {
        onRimeFailure(err)
        throw err
    }

    private fun publishIfLatest(gen: Long, next: ActiveEngineStatus) {
        val shouldNotify = synchronized(statusLock) {
            if (generation.get() == gen) {
                currentStatus = next
                _status.value = next
                true
            } else {
                false
            }
        }
        if (shouldNotify) {
            statusSink?.invoke(next)
        }
    }

    private class AndroidOfflineRimeUserDictImporter(
        private val appContext: Context,
        private val distributionVersion: String,
        private val workspaceRoot: File
    ) : RimeUserDictImporter {
        override fun importFile(dictName: String, textFile: File): RimeUserDictImportResult =
            RimeNativeExecutor.importUserDictFile(
                context = appContext,
                dictName = dictName,
                textFile = textFile,
                distributionVersion = distributionVersion,
                workspaceRoot = workspaceRoot
            )

        override fun importText(dictName: String, text: String): RimeUserDictImportResult =
            RimeNativeExecutor.importUserDictText(
                context = appContext,
                dictName = dictName,
                text = text,
                distributionVersion = distributionVersion,
                workspaceRoot = workspaceRoot
            )

        override fun importEntries(dictName: String, entries: Iterable<RimeUserDictEntry>): RimeUserDictImportResult =
            RimeNativeExecutor.importUserDictEntries(
                context = appContext,
                dictName = dictName,
                entries = entries,
                distributionVersion = distributionVersion,
                workspaceRoot = workspaceRoot
            )
    }

    private class AndroidOfflineRimeUserDictSyncer(
        private val appContext: Context,
        private val distributionVersion: String,
        private val workspaceRoot: File
    ) : RimeUserDictSyncer {
        override fun syncUserData(installationId: String, syncDir: File): RimeUserDictSyncResult =
            RimeNativeExecutor.syncUserData(
                context = appContext,
                installationId = installationId,
                syncDir = syncDir,
                distributionVersion = distributionVersion,
                workspaceRoot = workspaceRoot
            )
    }

    public companion object {
        public const val DEFAULT_DISTRIBUTION_VERSION: String = "0.1.0"
        internal const val SYNC_DEFERRED_ACTIVE_SESSION: String = "Input session resumed before Rime sync"
        private const val LOG_TAG: String = "DuoImeEngine"
        private const val LITE_USER_LEARNING_FILE: String = "lite_user_learning.json"

        internal fun createPersistentLiteEngineFactory(
            workspaceRoot: File,
            asyncSaveExecutor: Executor? = Dispatchers.IO.asExecutor()
        ): suspend () -> InputEngine {
            val learningFile = File(workspaceRoot, LITE_USER_LEARNING_FILE)
            return {
                val learningStore = UserLearningStore(
                    backingFile = learningFile,
                    asyncSaveExecutor = asyncSaveExecutor
                )
                LiteInputEngine.createDefault(learningStore = learningStore)
            }
        }

        private val DEFAULT_RIME_FAILURE_LOGGER: (Throwable) -> Unit = { err ->
            Log.w(LOG_TAG, "Rime bootstrap failed (${err::class.simpleName}): ${err.message.orEmpty()}")
        }
    }
}
