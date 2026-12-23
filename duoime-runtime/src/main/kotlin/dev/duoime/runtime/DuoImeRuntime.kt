// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime

import android.content.ClipboardManager
import android.content.Context
import dev.duoime.core.handwriting.HandwritingRecognizer
import dev.duoime.core.model.GamepadKeymap
import dev.duoime.embed.KeyboardController
import dev.duoime.embed.KeyboardControllerConfig
import dev.duoime.embed.KeyboardHostCallbacks
import dev.duoime.engine.rime.RimeEngineMetadata
import dev.duoime.engine.rime.RimeUserDictEntry
import dev.duoime.engine.rime.RimeUserDictImportResult
import dev.duoime.engine.rime.RimeWorkspaceInstaller
import dev.duoime.runtime.clipboard.ClipCandidate
import dev.duoime.runtime.clipboard.ClipSignatureStore
import dev.duoime.runtime.clipboard.ClipboardHistoryStore
import dev.duoime.runtime.clipboard.ClipboardRecordingPolicy
import dev.duoime.runtime.clipboard.ClipboardSyncEngine
import dev.duoime.runtime.clipboard.SharedPreferencesClipSignatureStore
import dev.duoime.runtime.clipboard.SystemClipboardMonitor
import dev.duoime.runtime.clipboard.clearClipboardWithSuppression
import dev.duoime.runtime.clipboard.readPrimaryClipCandidate
import dev.duoime.runtime.download.DuoImeModelDownloadCapabilities
import dev.duoime.runtime.engine.ActiveEngineStatus
import dev.duoime.runtime.engine.DuoImeEngineSessionFactory
import dev.duoime.runtime.engine.resolveModeSchemaIds
import dev.duoime.runtime.handwriting.HandwritingS2tConverter
import dev.duoime.runtime.handwriting.HandwritingWorkspaceCoordinator
import dev.duoime.runtime.handwriting.HandwritingWorkspaceCoordinatorConfig
import dev.duoime.runtime.host.DuoImeHostBridges
import dev.duoime.runtime.host.DuoImeSafPickKind
import dev.duoime.runtime.rime.AndroidRimeSyncSafMirror
import dev.duoime.runtime.rime.NoOpRimeSyncSafMirror
import dev.duoime.runtime.rime.RimeSyncCoordinator
import dev.duoime.runtime.rime.RimeSyncCoordinatorConfig
import dev.duoime.runtime.rime.RimeWorkspaceCoordinator
import dev.duoime.runtime.rime.RimeWorkspaceCoordinatorConfig
import dev.duoime.runtime.settings.DuoImeSettings
import dev.duoime.runtime.settings.DuoImeSettingsStore
import dev.duoime.runtime.settings.SharedPreferencesDuoImeSettingsStore
import dev.duoime.runtime.settings.normalizePostureSchemeKey
import dev.duoime.runtime.sketch.SketchCacheManager
import dev.duoime.runtime.voice.AndroidVoiceAudioRecorder
import dev.duoime.runtime.voice.DuoImeVoiceCapabilities
import dev.duoime.runtime.voice.RuntimeVoiceSessionPlatform
import dev.duoime.runtime.voice.VoiceImeSessionHelper
import dev.duoime.runtime.voice.VoicePermissionChannel
import dev.duoime.runtime.voice.VoiceSessionCallbacks
import dev.duoime.runtime.voice.VoiceSessionPlatform
import dev.duoime.runtime.voice.VoiceWorkspaceCoordinator
import dev.duoime.runtime.voice.VoiceWorkspaceCoordinatorConfig
import dev.duoime.ui.sketch.SketchBoardState
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow

/**
 * Configuration for constructing a host-owned, lifecycle-scoped [DuoImeRuntime].
 */
public data class DuoImeRuntimeConfig(
    public val distributionVersion: String = DuoImeEngineSessionFactory.DEFAULT_DISTRIBUTION_VERSION,
    public val rimeWorkspaceRoot: File? = null,
    public val clipboardStorageFile: File? = null,
    public val hostBridges: DuoImeHostBridges = DuoImeHostBridges(),
    public val voiceCapabilities: DuoImeVoiceCapabilities = DuoImeVoiceCapabilities(),
    public val modelDownloadCapabilities: DuoImeModelDownloadCapabilities = DuoImeModelDownloadCapabilities()
)

/**
 * Single-entry parameters for creating a [KeyboardController] wired to [DuoImeRuntime]'s engine
 * session factory, handwriting recognizer, and default persistence/clipboard stores.
 *
 * When [autoWirePersistence] is `true` (default), [DuoImeRuntime.createKeyboardController]
 * automatically persists `onPrefsChanged`, `onPostureSchemeChanged`, `onSymbolUsed`,
 * `onHeightFractionChanged`, and clipboard pin/delete/clear/direct-paste callbacks into
 * [DuoImeRuntime.settingsStore] and [DuoImeRuntime.clipboardStore], and then invokes any matching
 * observer callbacks supplied on [hostCallbacks]. Callers using [autoWirePersistence] MUST NOT
 * duplicate non-idempotent writes (such as `recordSymbolUsage` or `clipboardStore.togglePin`)
 * inside [hostCallbacks].
 *
 * **Single-layer handwriting S2T contract:** [handwritingS2tTransform] defaults to `null` because
 * [DuoImeRuntime.createHandwritingRecognizer] already injects [DuoImeRuntime.s2tTransform] into
 * `OnnxHandwritingRecognizer`. Only supply a non-null transform when pairing with a custom
 * recognizer that does not perform internal S2T conversion, otherwise non-idempotent OpenCC
 * mappings (e.g. `"咸阳"` -> `"咸陽"`) would be double-converted.
 */
public data class KeyboardSessionConfig(
    public val initialSettings: DuoImeSettings,
    public val engineDispatcher: CoroutineDispatcher,
    public val sinkDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    public val initialOverlayMode: Boolean = false,
    public val hostCallbacks: KeyboardHostCallbacks = KeyboardHostCallbacks(),
    public val autoAttach: Boolean = true,
    public val initialPostureKey: String? = null,
    public val languageMemoryKey: String? = null,
    public val externalWhiteboardBoard: SketchBoardState? = null,
    public val gamepadKeymap: GamepadKeymap = GamepadKeymap.DEFAULT,
    public val handwritingS2tTransform: ((String) -> String)? = null,
    public val handwritingDebounceMs: Long = KeyboardControllerConfig.DEFAULT_HANDWRITING_DEBOUNCE_MS,
    public val autoWirePersistence: Boolean = true
)

internal data class DuoImeRuntimeComponents(
    val appContext: Context?,
    val config: DuoImeRuntimeConfig,
    val settingsStore: DuoImeSettingsStore,
    val clipboardStore: ClipboardHistoryStore,
    val clipSignatureStore: ClipSignatureStore,
    val engineSessionFactory: DuoImeEngineSessionFactory,
    val rimeWorkspace: RimeWorkspaceCoordinator,
    val handwritingWorkspace: HandwritingWorkspaceCoordinator,
    val voicePermissionChannel: VoicePermissionChannel,
    val voiceWorkspace: VoiceWorkspaceCoordinator,
    val runtimeScope: CoroutineScope,
    val ownsScope: Boolean,
    val rimeSync: RimeSyncCoordinator = RimeSyncCoordinator(
        RimeSyncCoordinatorConfig(
            settingsStore = settingsStore,
            safMirror = NoOpRimeSyncSafMirror,
            workspaceRoot = rimeWorkspace.workspaceRoot,
            rimeWorkspace = rimeWorkspace,
            packageName = appContext?.packageName,
            coordinatorScope = runtimeScope,
            ownsScope = false
        )
    )
)

/**
 * Host-owned, lifecycle-scoped runtime container unifying DuoIME's non-UI runtime services:
 * - [settingsStore] ([DuoImeSettingsStore])
 * - [clipboardStore] & [clipSignatureStore]
 * - [engineSessionFactory] (Rime primary + automatic Lite fallback + generation-ordered [engineStatus])
 * - [rimeWorkspace] (Rime schema/SAF import, deploy, backup snapshot/restore, user-dict import)
 * - [handwritingWorkspace] (offline PP-OCRv5 handwriting workspace & recognizer factory)
 * - [hostBridges] (optional host delegates for SAF/photo pickers, `FileProvider`/sharing, and settings)
 *
 * Zero hidden global singletons: hosts create and own one [DuoImeRuntime] per desired lifecycle
 * (e.g., application process, Activity, or feature scope) and call [close] during teardown.
 */
public class DuoImeRuntime internal constructor(
    private val components: DuoImeRuntimeComponents
) : AutoCloseable {

    public constructor(
        context: Context,
        config: DuoImeRuntimeConfig = DuoImeRuntimeConfig(),
        settingsStore: DuoImeSettingsStore =
            SharedPreferencesDuoImeSettingsStore(context.applicationContext ?: context),
        clipSignatureStore: ClipSignatureStore = SharedPreferencesClipSignatureStore(
            context.applicationContext ?: context
        )
    ) : this(
        createAndroidComponents(
            context = context,
            config = config,
            settingsStore = settingsStore,
            clipSignatureStore = clipSignatureStore,
            externalScope = null
        )
    )

    public constructor(
        context: Context,
        scope: CoroutineScope,
        config: DuoImeRuntimeConfig = DuoImeRuntimeConfig(),
        settingsStore: DuoImeSettingsStore =
            SharedPreferencesDuoImeSettingsStore(context.applicationContext ?: context),
        clipSignatureStore: ClipSignatureStore = SharedPreferencesClipSignatureStore(
            context.applicationContext ?: context
        )
    ) : this(
        createAndroidComponents(
            context = context,
            config = config,
            settingsStore = settingsStore,
            clipSignatureStore = clipSignatureStore,
            externalScope = scope
        )
    )

    private val closed = AtomicBoolean(false)
    private val activeControllerRef = AtomicReference<KeyboardController?>(null)

    public val config: DuoImeRuntimeConfig
        get() = components.config

    public val hostBridges: DuoImeHostBridges
        get() = components.config.hostBridges

    public val settingsStore: DuoImeSettingsStore
        get() = components.settingsStore

    public val clipboardStore: ClipboardHistoryStore
        get() = components.clipboardStore

    public val clipSignatureStore: ClipSignatureStore
        get() = components.clipSignatureStore

    public val engineSessionFactory: DuoImeEngineSessionFactory
        get() = components.engineSessionFactory

    public val engineStatus: StateFlow<ActiveEngineStatus>
        get() = components.engineSessionFactory.status

    public val rimeWorkspace: RimeWorkspaceCoordinator
        get() = components.rimeWorkspace

    public val rimeSync: RimeSyncCoordinator
        get() = components.rimeSync

    public val handwritingWorkspace: HandwritingWorkspaceCoordinator
        get() = components.handwritingWorkspace

    public val voiceCapabilities: DuoImeVoiceCapabilities
        get() = components.config.voiceCapabilities

    public val isOnlineVoiceSupported: Boolean
        get() = components.config.voiceCapabilities.isOnlineSupported

    public val modelDownloadCapabilities: DuoImeModelDownloadCapabilities
        get() = components.config.modelDownloadCapabilities

    public val voicePermissionChannel: VoicePermissionChannel
        get() = components.voicePermissionChannel

    public val voiceWorkspace: VoiceWorkspaceCoordinator
        get() = components.voiceWorkspace

    public val s2tTransform: (String) -> String
        get() = HandwritingS2tConverter.transform

    public val isClosed: Boolean
        get() = closed.get()

    public fun createKeyboardController(
        scope: CoroutineScope,
        sessionConfig: KeyboardSessionConfig
    ): KeyboardController {
        val plan = engineSessionFactory.prepare(sessionConfig.initialSettings)
        val initialPostureKey = normalizePostureSchemeKey(sessionConfig.initialPostureKey)
        val initialPostureScheme = resolveEffectivePostureScheme(
            normalizedKey = initialPostureKey,
            postureSchemes = sessionConfig.initialSettings.postureSchemes,
            globalScheme = sessionConfig.initialSettings.chineseScheme
        )
        val resolvedCallbacks = resolveHostCallbacks(sessionConfig)
        val controller = KeyboardController(
            scope = scope,
            config = KeyboardControllerConfig(
                engineDispatcher = sessionConfig.engineDispatcher,
                sinkDispatcher = sessionConfig.sinkDispatcher,
                initialHeightFraction = sessionConfig.initialSettings.heightFraction,
                initialOverlayMode = sessionConfig.initialOverlayMode,
                modeSchemaIds = resolveModeSchemaIds(sessionConfig.initialSettings),
                initialPrefs = sessionConfig.initialSettings.toKeyboardPrefs(),
                languageMemoryKey = sessionConfig.languageMemoryKey,
                handwritingRecognizerFactory = { createHandwritingRecognizer() },
                handwritingS2tTransform = sessionConfig.handwritingS2tTransform,
                handwritingDebounceMs = sessionConfig.handwritingDebounceMs,
                gamepadKeymap = sessionConfig.gamepadKeymap,
                externalWhiteboardBoard = sessionConfig.externalWhiteboardBoard,
                initialPostureKey = initialPostureKey,
                initialPostureScheme = initialPostureScheme,
                initialSymbolUsageCounts = sessionConfig.initialSettings.symbolUsageCounts,
                initialRecentEmojis = sessionConfig.initialSettings.recentEmojis,
                initialRecentKaomoji = sessionConfig.initialSettings.recentKaomoji
            ),
            engineFactory = plan.primaryFactory,
            hostCallbacks = resolvedCallbacks,
            fallbackEngineFactory = plan.fallbackFactory
        )
        if (sessionConfig.autoAttach && !closed.get()) {
            attachController(controller)
        }
        return controller
    }

    /**
     * Creates a reusable [PostureSchemeCoordinator] bound to [settingsStore] and [controller] so
     * standalone IME and embedded hosts share identical per-posture 9/26-key memory behavior.
     */
    public fun createPostureCoordinator(
        controller: KeyboardController,
        initialPostureKey: String? = controller.uiState.value.activePostureKey,
        onPosturePersisted: ((DuoImeSettings) -> Unit)? = null
    ): PostureSchemeCoordinator = PostureSchemeCoordinator(
        settingsStore = settingsStore,
        onApplyPosture = { key, scheme -> controller.updatePosture(key, scheme) },
        initialPostureKey = initialPostureKey,
        onPosturePersisted = onPosturePersisted
    )

    public fun reloadEngine(controller: KeyboardController, settings: DuoImeSettings) {
        val plan = engineSessionFactory.prepare(settings)
        controller.reloadEngine(
            engineFactory = plan.primaryFactory,
            fallbackEngineFactory = plan.fallbackFactory,
            modeSchemaIds = resolveModeSchemaIds(settings)
        )
    }

    public fun attachController(controller: KeyboardController) {
        if (closed.get()) return
        activeControllerRef.set(controller)
        rimeWorkspace.attachController(controller)
        handwritingWorkspace.attachController(controller)
    }

    public fun detachController(controller: KeyboardController, resetEngineStatus: Boolean = true) {
        val wasActive = activeControllerRef.compareAndSet(controller, null)
        rimeWorkspace.detachController(controller)
        handwritingWorkspace.detachController(controller)
        if (resetEngineStatus && wasActive) {
            engineSessionFactory.resetStatus()
        }
    }

    public fun createHandwritingRecognizer(): HandwritingRecognizer = handwritingWorkspace.createRecognizer()

    public fun attachVoiceHelper(helper: VoiceImeSessionHelper) {
        if (closed.get()) return
        voiceWorkspace.attachVoiceHelper(helper)
    }

    public fun detachVoiceHelper(helper: VoiceImeSessionHelper) {
        voiceWorkspace.detachVoiceHelper(helper)
    }

    public fun createVoiceAudioRecorder(): AndroidVoiceAudioRecorder {
        val appContext = requireNotNull(components.appContext) {
            "Android Context is required to create AndroidVoiceAudioRecorder"
        }
        return AndroidVoiceAudioRecorder(appContext)
    }

    public fun createVoiceSessionPlatform(): VoiceSessionPlatform {
        val appContext = requireNotNull(components.appContext) {
            "Android Context is required to create RuntimeVoiceSessionPlatform"
        }
        return RuntimeVoiceSessionPlatform(
            context = appContext,
            settingsStore = settingsStore,
            capabilities = voiceCapabilities,
            hostBridges = hostBridges,
            isOfflineMutationBusy = voiceWorkspace::isMutationInProgress
        )
    }

    public fun createVoiceSessionHelper(
        scope: CoroutineScope,
        controller: KeyboardController,
        callbacks: VoiceSessionCallbacks,
        autoAttach: Boolean = true
    ): VoiceImeSessionHelper {
        val helper = VoiceImeSessionHelper(
            scope = scope,
            controller = controller,
            audioCapture = createVoiceAudioRecorder(),
            platform = createVoiceSessionPlatform(),
            callbacks = callbacks.copy(permissionChannel = voicePermissionChannel)
        )
        if (autoAttach && !closed.get()) {
            attachVoiceHelper(helper)
        }
        return helper
    }

    public fun createClipboardMonitor(policyProvider: () -> ClipboardRecordingPolicy?): SystemClipboardMonitor {
        val appContext = requireNotNull(components.appContext) {
            "Android Context is required to create SystemClipboardMonitor"
        }
        return SystemClipboardMonitor(
            context = appContext,
            store = clipboardStore,
            signatureStore = clipSignatureStore,
            policyProvider = policyProvider
        )
    }

    /**
     * Suppresses the active system clip in [clipSignatureStore] and deletes [id] from
     * [clipboardStore] so deleting the currently-copied clip never resurrects it on the next sync.
     */
    public fun deleteClipboardEntry(id: String): Boolean {
        val cm = components.appContext?.let { ctx ->
            runCatching { ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager }.getOrNull()
        }
        return deleteClipboardEntry(
            id = id,
            clipReader = { readPrimaryClipCandidate(cm) }
        )
    }

    /**
     * Pure-JVM testable overload of [deleteClipboardEntry] allowing hosts and tests to supply a
     * custom [clipReader].
     */
    public fun deleteClipboardEntry(id: String, clipReader: () -> ClipCandidate?): Boolean {
        ClipboardSyncEngine(clipSignatureStore).markCurrentClipSeen(clipReader())
        return clipboardStore.delete(id)
    }

    /**
     * Suppresses the active system clip in [clipSignatureStore] and clears [clipboardStore] so a
     * cleared clip is never resurrected on the next IME session start.
     */
    public fun clearClipboardHistory(includePinned: Boolean = true) {
        val cm = components.appContext?.let { ctx ->
            runCatching { ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager }.getOrNull()
        }
        clearClipboardHistory(
            clipReader = { readPrimaryClipCandidate(cm) },
            includePinned = includePinned
        )
    }

    /**
     * Pure-JVM testable overload of [clearClipboardHistory] allowing hosts and tests to supply a
     * custom [clipReader].
     */
    public fun clearClipboardHistory(clipReader: () -> ClipCandidate?, includePinned: Boolean = true) {
        if (includePinned) {
            clearClipboardWithSuppression(
                store = clipboardStore,
                clipReader = clipReader,
                signatureStore = clipSignatureStore
            )
        } else {
            ClipboardSyncEngine(clipSignatureStore).markCurrentClipSeen(clipReader())
            clipboardStore.clear(includePinned = false)
        }
    }

    /**
     * Creates a [SketchCacheManager] wired to [DuoImeHostBridges.fileShareHost], or returns `null`
     * if the host did not provide a [dev.duoime.runtime.host.DuoImeFileShareHost] or export dir.
     */
    public fun createSketchCacheManager(exportDir: File? = null): SketchCacheManager? {
        val shareHost = hostBridges.fileShareHost ?: return null
        val resolvedDir = exportDir
            ?: components.appContext?.let { SketchCacheManager.defaultExportDir(it) }
            ?: return null
        return SketchCacheManager(
            exportDir = resolvedDir,
            uriForFile = { file ->
                requireNotNull(shareHost.contentUriForFile(file)) {
                    "Host DuoImeFileShareHost returned null URI for ${file.name}"
                }
            },
            revokeUriReadPermission = shareHost::revokeReadUriPermission
        )
    }

    public fun requestSafPick(kind: DuoImeSafPickKind): Boolean = hostBridges.safPickerHost?.requestPick(kind) == true

    public fun shareContentUri(contentUri: String, mimeType: String, label: String = "DuoIME"): Boolean =
        hostBridges.fileShareHost?.shareContentUri(contentUri, mimeType, label) == true

    public fun openHostSettings(): Boolean {
        val opener = hostBridges.openSettings ?: return false
        opener()
        return true
    }

    /**
     * Notifies the runtime that an input session has become active (e.g., IME view shown or
     * embedded host panel opened) so any pending idle auto-sync defers before detaching the live
     * Rime session.
     */
    public fun onInputSessionActive() {
        if (closed.get()) return
        rimeSync.onInputSessionActive()
    }

    /**
     * Notifies the runtime that an active input session has gone idle (e.g., IME view hidden or
     * embedded host panel collapsed/paused), allowing background idle tasks such as standard Rime
     * sync folder synchronization to run with cooldown gating.
     */
    public fun onInputSessionIdle() {
        if (closed.get()) return
        rimeSync.onInputSessionIdle()
    }

    public suspend fun importRimeUserDictFile(
        textFile: File,
        dictName: String = RimeEngineMetadata.DEFAULT_USER_DICT_NAME
    ): RimeUserDictImportResult = rimeWorkspace.importUserDictFile(textFile = textFile, dictName = dictName)

    public suspend fun importRimeUserDictText(
        text: String,
        dictName: String = RimeEngineMetadata.DEFAULT_USER_DICT_NAME
    ): RimeUserDictImportResult = rimeWorkspace.importUserDictText(text = text, dictName = dictName)

    public suspend fun importRimeUserDictEntries(
        entries: Iterable<RimeUserDictEntry>,
        dictName: String = RimeEngineMetadata.DEFAULT_USER_DICT_NAME
    ): RimeUserDictImportResult = rimeWorkspace.importUserDictEntries(entries = entries, dictName = dictName)

    public override fun close() {
        if (!closed.compareAndSet(false, true)) return
        activeControllerRef.set(null)
        rimeSync.close()
        rimeWorkspace.close()
        handwritingWorkspace.close()
        voiceWorkspace.close()
        voicePermissionChannel.clear()
        runCatching { voiceCapabilities.onlineCapability?.close() }
        engineSessionFactory.resetStatus()
        clipboardStore.close()
        if (components.ownsScope) {
            components.runtimeScope.cancel()
        }
    }

    private fun resolveHostCallbacks(sessionConfig: KeyboardSessionConfig): KeyboardHostCallbacks {
        val raw = sessionConfig.hostCallbacks
        if (!sessionConfig.autoWirePersistence) return raw
        return raw.copy(
            onHeightFractionChanged = { fraction ->
                if (!closed.get()) {
                    settingsStore.updateHeightFraction(fraction)
                }
                raw.onHeightFractionChanged(fraction)
            },
            onPrefsChanged = { prefs ->
                if (!closed.get()) {
                    settingsStore.updateKeyboardPrefs(prefs)
                }
                raw.onPrefsChanged(prefs)
            },
            onToggleClipboardPin = { id ->
                if (!closed.get()) {
                    clipboardStore.togglePin(id)
                }
                raw.onToggleClipboardPin(id)
            },
            onDeleteClipboardEntry = { id ->
                if (!closed.get()) {
                    deleteClipboardEntry(id)
                }
                raw.onDeleteClipboardEntry(id)
            },
            onClearClipboard = { includePinned ->
                if (!closed.get()) {
                    clearClipboardHistory(includePinned)
                }
                raw.onClearClipboard(includePinned)
            },
            readDirectPasteText = {
                raw.readDirectPasteText() ?: readDirectPasteTextFromRuntime()
            },
            onPostureSchemeChanged = { postureKey, scheme ->
                if (!closed.get()) {
                    settingsStore.updatePostureScheme(postureKey, scheme)
                }
                raw.onPostureSchemeChanged(postureKey, scheme)
            },
            onSymbolUsed = { symbol ->
                if (!closed.get()) {
                    settingsStore.recordSymbolUsage(symbol)
                }
                raw.onSymbolUsed(symbol)
            },
            onEmojiUsed = { emoji ->
                if (!closed.get()) {
                    settingsStore.recordEmojiUsage(emoji)
                }
                raw.onEmojiUsed(emoji)
            },
            onKaomojiUsed = { kaomoji ->
                if (!closed.get()) {
                    settingsStore.recordKaomojiUsage(kaomoji)
                }
                raw.onKaomojiUsed(kaomoji)
            }
        )
    }

    private fun readDirectPasteTextFromRuntime(): String? = components.appContext?.let { ctx ->
        ClipboardHistoryStore.readDirectPasteText(ctx, clipboardStore)
    } ?: ClipboardHistoryStore.resolveDirectPasteText(
        liveCandidate = null,
        historyEntries = clipboardStore.entries.value
    )

    private companion object {
        fun createAndroidComponents(
            context: Context,
            config: DuoImeRuntimeConfig,
            settingsStore: DuoImeSettingsStore,
            clipSignatureStore: ClipSignatureStore,
            externalScope: CoroutineScope?
        ): DuoImeRuntimeComponents {
            val appContext = context.applicationContext ?: context
            val runtimeScope = externalScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val ownsScope = externalScope == null
            val rimeWorkspaceRoot = config.rimeWorkspaceRoot ?: RimeWorkspaceInstaller.defaultWorkspaceRoot(appContext)
            val clipboardFile = config.clipboardStorageFile ?: ClipboardHistoryStore.defaultStorageFile(appContext)

            val clipboardStore = ClipboardHistoryStore(storageFile = clipboardFile)
            val engineSessionFactory = DuoImeEngineSessionFactory(
                context = appContext,
                distributionVersion = config.distributionVersion,
                workspaceRoot = rimeWorkspaceRoot
            )
            val rimeWorkspace = RimeWorkspaceCoordinator(
                RimeWorkspaceCoordinatorConfig(
                    appContext = appContext,
                    settingsStore = settingsStore,
                    distributionVersion = config.distributionVersion,
                    workspaceRoot = rimeWorkspaceRoot,
                    coordinatorScope = runtimeScope,
                    ownsScope = false,
                    engineSessionFactory = engineSessionFactory
                )
            )
            val rimeSync = RimeSyncCoordinator(
                RimeSyncCoordinatorConfig(
                    settingsStore = settingsStore,
                    safMirror = AndroidRimeSyncSafMirror(appContext),
                    workspaceRoot = rimeWorkspaceRoot,
                    rimeWorkspace = rimeWorkspace,
                    packageName = appContext.packageName,
                    coordinatorScope = runtimeScope,
                    ownsScope = false
                )
            )
            val handwritingWorkspace = HandwritingWorkspaceCoordinator(
                HandwritingWorkspaceCoordinatorConfig(
                    appContext = appContext,
                    coordinatorScope = runtimeScope,
                    ownsScope = false
                )
            )
            val voicePermissionChannel = VoicePermissionChannel()
            val voiceWorkspace = VoiceWorkspaceCoordinator(
                VoiceWorkspaceCoordinatorConfig(
                    appContext = appContext,
                    coordinatorScope = runtimeScope,
                    ownsScope = false
                )
            )
            return DuoImeRuntimeComponents(
                appContext = appContext,
                config = config,
                settingsStore = settingsStore,
                clipboardStore = clipboardStore,
                clipSignatureStore = clipSignatureStore,
                engineSessionFactory = engineSessionFactory,
                rimeWorkspace = rimeWorkspace,
                handwritingWorkspace = handwritingWorkspace,
                voicePermissionChannel = voicePermissionChannel,
                voiceWorkspace = voiceWorkspace,
                runtimeScope = runtimeScope,
                ownsScope = ownsScope,
                rimeSync = rimeSync
            )
        }
    }
}
