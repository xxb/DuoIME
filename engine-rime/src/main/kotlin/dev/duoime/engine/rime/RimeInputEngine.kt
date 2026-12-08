// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.rime

import android.content.Context
import dev.duoime.core.engine.EngineKeyEvent
import dev.duoime.core.engine.EngineOptions
import dev.duoime.core.engine.EngineSchemas
import dev.duoime.core.engine.InputEngine
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.CandidateItem
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.KeyProcessResult
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class RimeInitialConfig(
    val schemaId: String = EngineSchemas.PINYIN_26,
    val variant: ChineseVariant = ChineseVariant.SIMPLIFIED,
    val incognito: Boolean = false
)

/**
 * [InputEngine] backed by DuoIME's self-built Option A `librime` + `librime-lua` + OpenCC native
 * runtime (`libduoime_rime.so`).
 *
 * - Confines all native calls onto one dedicated single-thread native executor.
 * - Maps logical schemas (`pinyin_26`, `t9_pinyin`, `double_pinyin_flypy`, `english`) onto
 *   DuoIME's clean-room starter schemas and transparently swaps to `*_incognito` companion schemas
 *   (`enable_user_dict: false`) whenever `INCOGNITO` or `DISABLE_USER_DICT` is active.
 * - Coordinates progressive T9 syllable locking over `duoime_t9`'s dual `a-z` + `2-9` speller
 *   while degrading cleanly with an empty rail on custom user schemas.
 */
public class RimeInputEngine internal constructor(
    private val bridge: RimeNativeBridge,
    private val paths: RimeWorkspacePaths,
    private val distributionVersion: String,
    initialConfig: RimeInitialConfig = RimeInitialConfig(),
    private val runNative: (() -> Any?) -> Any? = { block -> RimeNativeExecutor.runBlocking(block) }
) : InputEngine {

    private var sessionId: Long = 0L

    @Volatile
    private var closed: Boolean = false
    private var logicalSchemaId: String = canonicalLogicalSchema(initialConfig.schemaId)
    private var lastChineseLogicalSchemaId: String =
        if (logicalSchemaId == EngineSchemas.ENGLISH) EngineSchemas.PINYIN_26 else logicalSchemaId
    private var traditional: Boolean = initialConfig.variant == ChineseVariant.TRADITIONAL
    private var incognitoOption: Boolean = initialConfig.incognito
    private var disableUserDictOption: Boolean = false
    private var currentNativeSchemaId: String = ""
    private var forcedIncognitoAscii: Boolean = false
    private val t9Coordinator = T9SyllableCoordinator()
    private val t9Helper = T9NativeCompositionHelper(bridge, t9Coordinator)

    private val _state = MutableStateFlow(EngineSnapshot.EMPTY)
    public override val state: StateFlow<EngineSnapshot> = _state.asStateFlow()

    public override val isClosed: Boolean
        get() = closed

    public val rimeVersion: String

    init {
        rimeVersion = invokeNative {
            check(bridge.acquireRuntime(paths, distributionVersion)) {
                "Failed to initialize librime runtime"
            }
            var createdSession = 0L
            try {
                if (paths.assetsUpdated || !File(paths.stagingDir, DEFAULT_YAML_FILE).isFile) {
                    check(bridge.deployWorkspace()) { "Failed to deploy Rime starter workspace" }
                    RimeWorkspaceInstaller.markWorkspaceDeployed(paths)
                }
                createdSession = bridge.createSession()
                check(createdSession != 0L) { "librime createSession failed (returned 0)" }
                sessionId = createdSession
                check(applyInitialOrFallbackSchemaLocked()) {
                    "Failed to select initial Rime schema: $logicalSchemaId"
                }
                publishSnapshotLocked()
                bridge.getVersion()
            } catch (err: Throwable) {
                if (createdSession != 0L) {
                    runCatching { bridge.destroySession(createdSession) }
                }
                sessionId = 0L
                runCatching { bridge.releaseRuntime() }
                throw err
            }
        }
    }

    public override fun onKey(event: EngineKeyEvent): KeyProcessResult = invokeNative {
        if (closed || sessionId == 0L) return@invokeNative KeyProcessResult.PassThrough
        if ((event.mask and KeyCodes.MASK_RELEASE) != 0) {
            return@invokeNative KeyProcessResult.Consumed
        }
        if ((event.mask and PASSTHROUGH_MODIFIER_MASK) != 0) {
            return@invokeNative KeyProcessResult.PassThrough
        }
        if (logicalSchemaId == EngineSchemas.ENGLISH || forcedIncognitoAscii) {
            return@invokeNative KeyProcessResult.PassThrough
        }
        val result = if (isDuoImeT9SchemaActive()) {
            t9Helper.handleKey(sessionId, event, ::processStandardKeyLocked)
        } else {
            processStandardKeyLocked(event.keysym, event.mask)
        }
        publishSnapshotLocked()
        result
    }

    public override fun selectCandidate(indexOnPage: Int): KeyProcessResult = invokeNative {
        if (closed || sessionId == 0L || indexOnPage < 0) {
            return@invokeNative KeyProcessResult.PassThrough
        }
        val isT9 = isDuoImeT9SchemaActive()
        if (isT9 && t9Helper.isSyntheticConfirmedPrefixOnly(sessionId)) {
            val res = t9Helper.selectSyntheticConfirmedPrefix(sessionId, indexOnPage)
            if (res !is KeyProcessResult.PassThrough) publishSnapshotLocked()
            return@invokeNative res
        }
        val priorConfirmedLen = if (isT9) t9Helper.currentConfirmedInputLen(sessionId) else 0
        if (!bridge.selectCandidateOnCurrentPage(sessionId, indexOnPage)) {
            return@invokeNative KeyProcessResult.PassThrough
        }
        val commit = bridge.getCommitText(sessionId)
        val snap = bridge.getSnapshot(sessionId)
        if (isT9) {
            val applied = t9Helper.handleSelectionAfterCandidate(sessionId, commit, snap, priorConfirmedLen)
            publishSnapshotLocked(applied.snapshotForPublish)
            return@invokeNative applied.result
        }
        publishSnapshotLocked(snap)
        if (!commit.isNullOrEmpty()) KeyProcessResult.CommitText(commit) else KeyProcessResult.Consumed
    }

    public override fun selectSyllable(index: Int): Boolean = invokeNative {
        if (closed || sessionId == 0L || !isDuoImeT9SchemaActive() || !t9Coordinator.hasPendingDigits) {
            return@invokeNative false
        }
        if (!t9Coordinator.lockSyllableByIndex(index)) {
            return@invokeNative false
        }
        t9Helper.syncTail(sessionId, hadNativeTail = true)
        publishSnapshotLocked()
        true
    }

    public override fun unlockSyllablesFrom(index: Int): Boolean = invokeNative {
        if (closed || sessionId == 0L || !isDuoImeT9SchemaActive() || !t9Coordinator.hasPendingDigits) {
            return@invokeNative false
        }
        if (!t9Coordinator.unlockFrom(index)) {
            return@invokeNative false
        }
        t9Helper.syncTail(sessionId, hadNativeTail = true)
        publishSnapshotLocked()
        true
    }

    public override fun page(forward: Boolean): Boolean = invokeNative {
        if (closed || sessionId == 0L || logicalSchemaId == EngineSchemas.ENGLISH || forcedIncognitoAscii) {
            return@invokeNative false
        }
        val beforeSnap = _state.value
        if (!beforeSnap.isComposing) return@invokeNative false
        if (forward && !beforeSnap.hasNextPage) return@invokeNative false
        if (!forward && !beforeSnap.hasPrevPage) return@invokeNative false

        val changed = bridge.changePage(sessionId, backward = !forward)
        val afterNative = bridge.getSnapshot(sessionId)
        publishSnapshotLocked(afterNative)
        changed && afterNative != null && afterNative.pageIndex != beforeSnap.pageIndex
    }

    public override fun setOption(name: String, on: Boolean): Unit = invokeNative {
        if (closed || sessionId == 0L) return@invokeNative
        when (name.trim().lowercase()) {
            EngineOptions.TRADITIONALIZATION -> {
                traditional = on
                if (logicalSchemaId != EngineSchemas.ENGLISH) {
                    bridge.setOption(sessionId, OPTION_TRADITIONALIZATION, on)
                }
            }
            EngineOptions.ASCII_MODE -> {
                val target = if (on) EngineSchemas.ENGLISH else lastChineseLogicalSchemaId
                applyLogicalSchemaLocked(target)
            }
            EngineOptions.INCOGNITO -> {
                val prev = effectiveIncognito()
                incognitoOption = on
                if (prev != effectiveIncognito() && logicalSchemaId != EngineSchemas.ENGLISH) {
                    applyLogicalSchemaLocked(logicalSchemaId)
                }
            }
            EngineOptions.DISABLE_USER_DICT -> {
                val prev = effectiveIncognito()
                disableUserDictOption = on
                if (prev != effectiveIncognito() && logicalSchemaId != EngineSchemas.ENGLISH) {
                    applyLogicalSchemaLocked(logicalSchemaId)
                }
            }
            else -> {
                bridge.setOption(sessionId, name, on)
            }
        }
        publishSnapshotLocked()
    }

    public override fun selectSchema(id: String): Boolean = invokeNative {
        if (closed || sessionId == 0L) return@invokeNative false
        val canonical = canonicalLogicalSchema(id)
        val ok = applyLogicalSchemaLocked(canonical)
        publishSnapshotLocked()
        ok
    }

    public override fun reset(): Unit = invokeNative {
        if (closed || sessionId == 0L) return@invokeNative
        t9Coordinator.clear()
        t9Helper.clearDisplayCache()
        bridge.clearComposition(sessionId)
        publishSnapshotLocked()
    }

    /**
     * Lists deployed schemas reported by `librime`. By default hides `*_incognito` companion
     * schemas unless [includeIncognito] is `true`.
     */
    public fun listSchemas(includeIncognito: Boolean = false): List<RimeSchemaInfo> = invokeNative {
        if (closed || sessionId == 0L) {
            emptyList()
        } else {
            toRimeSchemaInfos(bridge.getSchemaList(), includeIncognito)
        }
    }

    /**
     * Executes an exclusive workspace mutation/deploy transaction on the dedicated native thread.
     * Destroys the active native session BEFORE invoking [block] (required by `nativeDeployWorkspace`),
     * and recreates the session + re-applies/falls back the schema + publishes state in `finally`.
     */
    public fun <T> runWorkspaceTransaction(block: (RimeWorkspacePaths, RimeWorkspaceDeployer) -> T): T =
        runDetachedSession("Cannot run workspace transaction on closed RimeInputEngine") { txPaths, nativeBridge ->
            val deployer = RimeWorkspaceDeployer {
                if (!nativeBridge.deployWorkspace()) {
                    null
                } else {
                    RimeWorkspaceInstaller.markWorkspaceDeployed(txPaths)
                    toRimeSchemaInfos(nativeBridge.getSchemaList(), includeIncognito = false)
                }
            }
            block(txPaths, deployer)
        }

    /**
     * Flushes and finalizes `librime` (closing all open LevelDB `.userdb` handles cleanly on the
     * dedicated native thread), runs [block] while the runtime is quiesced, and cleanly re-opens
     * `librime` and the active session afterward.
     */
    @Suppress("ThrowsCount")
    public fun <T> runQuiescedWorkspaceAction(block: (RimeWorkspacePaths) -> T): T = invokeNative {
        check(!closed && sessionId != 0L) { "Cannot quiesce closed RimeInputEngine" }
        teardownActiveSessionLocked()
        bridge.releaseRuntime()
        var runtimeReacquired = false
        var sessionRestored = false
        try {
            val (result, blockError) = invokeSafely { bridge.runWhileQuiesced { block(paths) } }
            runtimeReacquired = bridge.acquireRuntime(paths, distributionVersion)
            if (runtimeReacquired) {
                sessionRestored = restoreSessionAfterDeployLocked()
            }
            if (blockError != null) throw blockError
            check(runtimeReacquired && sessionRestored) {
                "Failed to restore Rime runtime after quiesced workspace action"
            }
            @Suppress("UNCHECKED_CAST")
            result as T
        } finally {
            if (!sessionRestored && !closed) {
                if (runtimeReacquired) {
                    closeLocked()
                } else {
                    closed = true
                    _state.value = EngineSnapshot.EMPTY
                }
            }
        }
    }

    /**
     * Triggers a synchronous Rime workspace re-deploy (for M2-2 schema reload / user import),
     * destroying the active native session prior to deploy and recreating it cleanly afterward so
     * no session handle remains bound to stale deployed tables.
     *
     * Exception-safe: if session recreation fails or throws, closes this engine and releases its
     * runtime refcount so no open sessionless engine or leaked native handle remains.
     */
    public fun deployWorkspace(): Boolean = invokeNative {
        if (closed || sessionId == 0L) return@invokeNative false
        teardownActiveSessionLocked()

        var sessionRestored = false
        try {
            val (deployed, deployError) = invokeSafely { bridge.deployWorkspace() }
            if (deployed == true) {
                RimeWorkspaceInstaller.markWorkspaceDeployed(paths)
            }
            sessionRestored = restoreSessionAfterDeployLocked()
            if (deployError != null) throw deployError
            deployed == true && sessionRestored
        } finally {
            if (!sessionRestored && !closed) {
                closeLocked()
            }
        }
    }

    /**
     * Imports a standard Rime user-dictionary text file (`text\tcode[\tweight]`) into [dictName]'s
     * `.userdb`, tearing down the active session first so LevelDB locks are released cleanly and
     * recreating the session afterward so imported phrases are immediately live.
     */
    public fun importUserDictFile(dictName: String, textFile: File): RimeUserDictImportResult =
        importEngineUserDictFile(this, dictName, textFile)

    /**
     * Normalizes raw standard Rime user-dictionary text (`text\tcode[\tweight]`) and imports it
     * into [dictName]'s `.userdb` via a private temporary UTF-8 file.
     */
    public fun importUserDictText(dictName: String, text: String): RimeUserDictImportResult =
        importEngineUserDictText(this, dictName, text)

    /**
     * Formats [entries] into standard Rime user-dictionary text (`text\tcode\tweight`) and imports
     * them into [dictName]'s `.userdb`.
     */
    public fun importUserDictEntries(dictName: String, entries: Iterable<RimeUserDictEntry>): RimeUserDictImportResult =
        importEngineUserDictEntries(this, dictName, entries)

    /**
     * Runs `librime`'s native `sync_user_data()` against [syncDir] using [installationId] in
     * `installation.yaml`, briefly tearing down and restoring the active session so LevelDB locks
     * are released cleanly and merged peer phrases become immediately live.
     */
    public fun syncUserData(
        installationId: String,
        syncDir: File,
        distributionVersion: String = "0.1.0"
    ): RimeUserDictSyncResult = syncEngineUserData(
        engine = this,
        installationId = installationId,
        syncDir = syncDir,
        distributionVersion = distributionVersion
    )

    internal val workspacePaths: RimeWorkspacePaths
        get() = paths

    internal fun isSessionOpenLocked(): Boolean = invokeNative { !closed && sessionId != 0L }

    internal fun <T> runDetachedSession(closedMessage: String, block: (RimeWorkspacePaths, RimeNativeBridge) -> T): T =
        invokeNative {
            check(!closed && sessionId != 0L) { closedMessage }
            teardownActiveSessionLocked()
            var sessionRestored = false
            try {
                val (result, blockError) = invokeSafely { block(paths, bridge) }
                sessionRestored = restoreSessionAfterDeployLocked()
                if (blockError != null) throw blockError
                check(sessionRestored) { "Failed to restore Rime session after workspace transaction" }
                @Suppress("UNCHECKED_CAST")
                result as T
            } finally {
                if (!sessionRestored && !closed) {
                    closeLocked()
                }
            }
        }

    public override fun close(): Unit = invokeNative {
        closeLocked()
    }

    private fun teardownActiveSessionLocked() {
        t9Coordinator.clear()
        t9Helper.clearDisplayCache()
        val previousSession = sessionId
        sessionId = 0L
        runCatching { bridge.clearComposition(previousSession) }
        runCatching { bridge.destroySession(previousSession) }
    }

    private fun restoreSessionAfterDeployLocked(): Boolean {
        val recreated = bridge.createSession()
        if (recreated == 0L) return false
        sessionId = recreated
        if (!applyInitialOrFallbackSchemaLocked()) return false
        publishSnapshotLocked()
        return true
    }

    @Suppress("TooGenericExceptionCaught")
    private fun <T> invokeSafely(block: () -> T): Pair<T?, Throwable?> = try {
        block() to null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (err: Throwable) {
        null to err
    }

    private fun closeLocked() {
        if (closed) return
        closed = true
        val sid = sessionId
        sessionId = 0L
        t9Coordinator.clear()
        t9Helper.clearDisplayCache()
        if (sid != 0L) {
            runCatching { bridge.destroySession(sid) }
        }
        runCatching { bridge.releaseRuntime() }
        _state.value = EngineSnapshot.EMPTY
    }

    private fun processStandardKeyLocked(keysym: Int, mask: Int): KeyProcessResult {
        val handled = bridge.processKey(sessionId, keysym, mask)
        val commit = if (handled) bridge.getCommitText(sessionId) else null
        return when {
            !commit.isNullOrEmpty() -> KeyProcessResult.CommitText(commit)
            handled -> KeyProcessResult.Consumed
            else -> KeyProcessResult.PassThrough
        }
    }

    private fun applyInitialOrFallbackSchemaLocked(): Boolean {
        if (logicalSchemaId == EngineSchemas.ENGLISH) {
            return applyLogicalSchemaLocked(EngineSchemas.ENGLISH)
        }
        val availableIds = bridge.getSchemaList().map { it.first }.toSet()
        val trustedIncognitoIds = trustedBuiltInIncognitoIds(paths.userDir)
        val primary = resolveNativeSchemaTarget(
            canonicalId = logicalSchemaId,
            incognito = effectiveIncognito(),
            availableIds = availableIds,
            trustedIncognitoIds = trustedIncognitoIds
        )
        if (primary !is NativeSchemaResolution.NotFound) {
            return applyResolvedSchemaLocked(logicalSchemaId, primary)
        }
        val fallbacks = buildList {
            add(EngineSchemas.PINYIN_26)
            add(EngineSchemas.T9_PINYIN)
            add(EngineSchemas.DOUBLE_PINYIN_FLYPY)
            for (id in availableIds) {
                if (!id.endsWith(RimeEngineMetadata.INCOGNITO_SUFFIX)) {
                    add(id)
                }
            }
        }
        for (candidate in fallbacks) {
            if (candidate == logicalSchemaId) continue
            val resolution = resolveNativeSchemaTarget(
                canonicalId = candidate,
                incognito = effectiveIncognito(),
                availableIds = availableIds,
                trustedIncognitoIds = trustedIncognitoIds
            )
            if (resolution !is NativeSchemaResolution.NotFound) {
                return applyResolvedSchemaLocked(candidate, resolution)
            }
        }
        return false
    }

    private fun applyLogicalSchemaLocked(canonicalId: String): Boolean {
        if (canonicalId == EngineSchemas.ENGLISH) {
            t9Coordinator.clear()
            t9Helper.clearDisplayCache()
            bridge.clearComposition(sessionId)
            logicalSchemaId = EngineSchemas.ENGLISH
            forcedIncognitoAscii = false
            bridge.setOption(sessionId, EngineOptions.ASCII_MODE, true)
            return true
        }
        val availableIds = bridge.getSchemaList().map { it.first }.toSet()
        val resolution = resolveNativeSchemaTarget(
            canonicalId = canonicalId,
            incognito = effectiveIncognito(),
            availableIds = availableIds,
            trustedIncognitoIds = trustedBuiltInIncognitoIds(paths.userDir)
        )
        if (resolution is NativeSchemaResolution.NotFound) {
            return false
        }
        return applyResolvedSchemaLocked(canonicalId, resolution)
    }

    private fun applyResolvedSchemaLocked(canonicalId: String, resolution: NativeSchemaResolution): Boolean {
        t9Coordinator.clear()
        t9Helper.clearDisplayCache()
        bridge.clearComposition(sessionId)
        return when (resolution) {
            NativeSchemaResolution.NotFound -> false
            NativeSchemaResolution.FailClosedAscii -> {
                logicalSchemaId = canonicalId
                lastChineseLogicalSchemaId = canonicalId
                currentNativeSchemaId = ""
                forcedIncognitoAscii = true
                bridge.setOption(sessionId, EngineOptions.ASCII_MODE, true)
                true
            }
            is NativeSchemaResolution.Select -> {
                if (!bridge.selectSchema(sessionId, resolution.nativeSchemaId)) {
                    return false
                }
                logicalSchemaId = canonicalId
                lastChineseLogicalSchemaId = canonicalId
                currentNativeSchemaId = resolution.nativeSchemaId
                forcedIncognitoAscii = false
                bridge.setOption(sessionId, EngineOptions.ASCII_MODE, false)
                bridge.setOption(sessionId, OPTION_TRADITIONALIZATION, traditional)
                true
            }
        }
    }

    private fun publishSnapshotLocked(preFetched: RimeNativeSnapshot? = null) {
        if (sessionId == 0L) {
            _state.value = EngineSnapshot.EMPTY
            return
        }
        if (logicalSchemaId == EngineSchemas.ENGLISH || forcedIncognitoAscii) {
            _state.value = EngineSnapshot(
                mode = InputMode.ENGLISH,
                variant = currentVariant(),
                schemaId = EngineSchemas.ENGLISH,
                isComposing = false
            )
            return
        }
        val nativeSnap = preFetched ?: bridge.getSnapshot(sessionId)
        _state.value = buildChineseSnapshot(nativeSnap)
    }

    private fun buildChineseSnapshot(nativeSnap: RimeNativeSnapshot?): EngineSnapshot {
        val isT9 = isDuoImeT9SchemaActive()
        if (isT9 && t9Helper.isSyntheticConfirmedPrefixOnly(sessionId, nativeSnap)) {
            return buildSyntheticConfirmedPrefixSnapshot(nativeSnap)
        }
        val items = buildCandidateItems(nativeSnap)
        val isComposing = nativeSnap?.isComposing == true
        val pageIndex = nativeSnap?.pageIndex ?: 0
        val highlightedIndex = resolveHighlightedIndex(items, nativeSnap?.highlightedIndex ?: 0)
        val preedit = resolveCompositePreedit(isT9, nativeSnap, isComposing, highlightedIndex, pageIndex)
        val showT9Rail = isT9 && isComposing && t9Coordinator.hasPendingDigits
        return EngineSnapshot(
            mode = if (isT9) InputMode.PINYIN_T9 else InputMode.PINYIN_26,
            variant = resolveEffectiveVariant(nativeSnap),
            schemaId = logicalSchemaId,
            preedit = preedit,
            composingText = preedit,
            candidates = items,
            highlightedIndex = highlightedIndex,
            pageIndex = pageIndex,
            hasPrevPage = isComposing && pageIndex > 0,
            hasNextPage = isComposing && items.isNotEmpty() && nativeSnap?.isLastPage == false,
            syllables = if (showT9Rail) t9Coordinator.currentOptions() else emptyList(),
            selectedSyllableIndex = -1,
            isComposing = isComposing,
            lockedSyllables = if (showT9Rail) t9Coordinator.lockedSyllables else emptyList()
        )
    }

    private fun buildSyntheticConfirmedPrefixSnapshot(nativeSnap: RimeNativeSnapshot?): EngineSnapshot {
        val prefix = t9Coordinator.confirmedPrefixText()
        return EngineSnapshot(
            mode = InputMode.PINYIN_T9,
            variant = resolveEffectiveVariant(nativeSnap),
            schemaId = logicalSchemaId,
            preedit = prefix,
            composingText = prefix,
            candidates = listOf(CandidateItem(text = prefix, comment = null, indexOnPage = 0)),
            highlightedIndex = 0,
            pageIndex = 0,
            hasPrevPage = false,
            hasNextPage = false,
            syllables = emptyList(),
            selectedSyllableIndex = -1,
            isComposing = true,
            lockedSyllables = emptyList()
        )
    }

    private fun resolveCompositePreedit(
        isT9: Boolean,
        nativeSnap: RimeNativeSnapshot?,
        isComposing: Boolean,
        highlightedIndex: Int,
        pageIndex: Int
    ): String {
        val nativePreedit = resolvePreeditText(nativeSnap, isComposing)
        if (!isT9) return nativePreedit
        val highlightedComment = nativeSnap?.candidateComments?.getOrNull(highlightedIndex)
        return t9Helper.resolveCompositePreedit(
            nativePreedit = nativePreedit,
            isComposing = isComposing,
            highlightedComment = highlightedComment,
            pageIndex = pageIndex
        )
    }

    private fun resolveEffectiveVariant(nativeSnap: RimeNativeSnapshot?): ChineseVariant =
        if (nativeSnap?.isTraditional == true || traditional) {
            ChineseVariant.TRADITIONAL
        } else {
            ChineseVariant.SIMPLIFIED
        }

    private fun isDuoImeT9SchemaActive(): Boolean = logicalSchemaId == EngineSchemas.T9_PINYIN &&
        (
            currentNativeSchemaId == RimeEngineMetadata.SCHEMA_T9_PINYIN ||
                currentNativeSchemaId == "${RimeEngineMetadata.SCHEMA_T9_PINYIN}${RimeEngineMetadata.INCOGNITO_SUFFIX}"
            )

    private fun effectiveIncognito(): Boolean = incognitoOption || disableUserDictOption

    private fun currentVariant(): ChineseVariant =
        if (traditional) ChineseVariant.TRADITIONAL else ChineseVariant.SIMPLIFIED

    @Suppress("UNCHECKED_CAST")
    private fun <T> invokeNative(block: () -> T): T = runNative { block() } as T

    public companion object {
        private const val DEFAULT_YAML_FILE: String = "default.yaml"
        private const val OPTION_TRADITIONALIZATION: String = EngineOptions.TRADITIONALIZATION
        private const val PASSTHROUGH_MODIFIER_MASK: Int =
            KeyCodes.MASK_CONTROL or KeyCodes.MASK_ALT or KeyCodes.MASK_SUPER

        internal fun canonicalLogicalSchema(rawId: String): String = when (rawId.trim().lowercase()) {
            "pinyin_26", "pinyin", "quanpin", RimeEngineMetadata.SCHEMA_PINYIN_26 -> EngineSchemas.PINYIN_26
            "t9_pinyin", "t9", RimeEngineMetadata.SCHEMA_T9_PINYIN -> EngineSchemas.T9_PINYIN
            "double_pinyin_flypy", "xiaohe", "xiaohe_shuangpin", RimeEngineMetadata.SCHEMA_FLYPY ->
                EngineSchemas.DOUBLE_PINYIN_FLYPY
            "english", "en" -> EngineSchemas.ENGLISH
            else -> rawId.trim()
        }

        internal fun resolveNativeSchemaId(logicalId: String, incognito: Boolean): String {
            val base = when (logicalId) {
                EngineSchemas.PINYIN_26 -> RimeEngineMetadata.SCHEMA_PINYIN_26
                EngineSchemas.T9_PINYIN -> RimeEngineMetadata.SCHEMA_T9_PINYIN
                EngineSchemas.DOUBLE_PINYIN_FLYPY -> RimeEngineMetadata.SCHEMA_FLYPY
                else -> return logicalId
            }
            return if (incognito) "$base${RimeEngineMetadata.INCOGNITO_SUFFIX}" else base
        }

        internal sealed interface NativeSchemaResolution {
            data class Select(val nativeSchemaId: String) : NativeSchemaResolution

            data object FailClosedAscii : NativeSchemaResolution

            data object NotFound : NativeSchemaResolution
        }

        /**
         * Resolves the concrete native Rime schema ID against the actual deployed [availableIds]
         * reported by `librime`'s `RimeGetSchemaList()` (because `RimeSelectSchema` always returns
         * `true` even for nonexistent schemas).
         *
         * In incognito mode, guarantees fail-closed non-learning execution by trusting ONLY
         * verified built-in incognito companion schemas in [trustedIncognitoIds] (never untrusted
         * user-imported `*_incognito` schemas whose YAML could still write userdb), falling back
         * cleanly to `duoime_pinyin_26_incognito`, another trusted built-in incognito schema, or
         * [FailClosedAscii].
         */
        internal fun resolveNativeSchemaTarget(
            canonicalId: String,
            incognito: Boolean,
            availableIds: Set<String>,
            trustedIncognitoIds: Set<String> = RimeEngineMetadata.BUILT_IN_INCOGNITO_SCHEMA_IDS
        ): NativeSchemaResolution {
            val baseId = resolveBaseNativeSchemaId(canonicalId)
            if (!incognito) {
                return if (baseId in availableIds) {
                    NativeSchemaResolution.Select(baseId)
                } else {
                    NativeSchemaResolution.NotFound
                }
            }
            return resolveIncognitoSchemaTarget(baseId, availableIds, trustedIncognitoIds)
        }

        private fun resolveBaseNativeSchemaId(canonicalId: String): String = when (canonicalId) {
            EngineSchemas.PINYIN_26 -> RimeEngineMetadata.SCHEMA_PINYIN_26
            EngineSchemas.T9_PINYIN -> RimeEngineMetadata.SCHEMA_T9_PINYIN
            EngineSchemas.DOUBLE_PINYIN_FLYPY -> RimeEngineMetadata.SCHEMA_FLYPY
            else -> canonicalId
        }

        private fun resolveIncognitoSchemaTarget(
            baseId: String,
            availableIds: Set<String>,
            trustedIncognitoIds: Set<String>
        ): NativeSchemaResolution {
            val companion = "$baseId${RimeEngineMetadata.INCOGNITO_SUFFIX}"
            val isBuiltIn = baseId in RimeEngineMetadata.BUILT_IN_SCHEMA_IDS
            if (isBuiltIn && companion in trustedIncognitoIds && companion in availableIds) {
                return NativeSchemaResolution.Select(companion)
            }
            if (baseId !in availableIds && !(isBuiltIn && companion in availableIds)) {
                return NativeSchemaResolution.NotFound
            }
            val defaultIncognito = "${RimeEngineMetadata.SCHEMA_PINYIN_26}${RimeEngineMetadata.INCOGNITO_SUFFIX}"
            val fallback = when {
                defaultIncognito in trustedIncognitoIds && defaultIncognito in availableIds -> defaultIncognito
                else -> trustedIncognitoIds.firstOrNull { it in availableIds }
            }
            return if (fallback != null) {
                NativeSchemaResolution.Select(fallback)
            } else {
                NativeSchemaResolution.FailClosedAscii
            }
        }

        /**
         * Installs bundled permissive starter assets into app-private storage and initializes a
         * [RimeInputEngine] backed by `libduoime_rime.so`.
         *
         * **Threading:** Performs blocking asset extraction & native Rime deployment. Never invoke
         * on the Android main thread. Throws cleanly (e.g., [UnsatisfiedLinkError]) if the native
         * library is absent so `KeyboardController` falls back to `:engine-lite`.
         */
        @Suppress("LongParameterList")
        public fun create(
            context: Context,
            distributionVersion: String = "0.1.0",
            initialSchemaId: String = EngineSchemas.PINYIN_26,
            initialVariant: ChineseVariant = ChineseVariant.SIMPLIFIED,
            initialIncognito: Boolean = false,
            workspaceRoot: File = File(context.applicationContext.filesDir, RimeEngineMetadata.ASSET_ROOT_PATH)
        ): RimeInputEngine {
            val paths = RimeWorkspaceInstaller.installStarterAssets(context, workspaceRoot)
            return RimeInputEngine(
                bridge = JniRimeNativeBridge.sharedBridge,
                paths = paths,
                distributionVersion = distributionVersion,
                initialConfig = RimeInitialConfig(
                    schemaId = initialSchemaId,
                    variant = initialVariant,
                    incognito = initialIncognito
                )
            )
        }
    }
}

private fun buildCandidateItems(nativeSnap: RimeNativeSnapshot?): List<CandidateItem> =
    nativeSnap?.candidateTexts?.mapIndexed { idx, text ->
        CandidateItem(
            text = text,
            comment = nativeSnap.candidateComments.getOrNull(idx),
            indexOnPage = idx
        )
    }.orEmpty()

private fun resolvePreeditText(nativeSnap: RimeNativeSnapshot?, isComposing: Boolean): String {
    if (!isComposing || nativeSnap == null) return ""
    return nativeSnap.preedit.ifEmpty { nativeSnap.rawInput }
}

private fun resolveHighlightedIndex(items: List<CandidateItem>, rawIndex: Int): Int =
    if (items.isEmpty()) 0 else rawIndex.coerceIn(0, items.lastIndex)

private fun trustedBuiltInIncognitoIds(userDir: File): Set<String> {
    if (!userDir.isDirectory) return RimeEngineMetadata.BUILT_IN_INCOGNITO_SCHEMA_IDS
    val userFiles = userDir.listFiles()?.filter { it.isFile }.orEmpty()
    val userFileNames = userFiles.mapTo(HashSet()) { it.name.lowercase() }
    val declaredSchemaIds = userFiles
        .filter { it.name.endsWith(".schema.yaml", ignoreCase = true) }
        .mapNotNull { RimeYamlOverlay.parseSchemaYaml(it)?.id?.lowercase() }
        .toSet()
    return RimeEngineMetadata.BUILT_IN_INCOGNITO_SCHEMA_IDS.filterTo(LinkedHashSet()) { id ->
        val lower = id.lowercase()
        lower !in declaredSchemaIds &&
            "$lower.schema.yaml" !in userFileNames &&
            "$lower.custom.yaml" !in userFileNames &&
            "$lower.yaml" !in userFileNames
    }
}
