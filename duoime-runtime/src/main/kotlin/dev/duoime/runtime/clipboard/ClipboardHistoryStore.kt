// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.clipboard

import android.content.ClipboardManager
import android.content.Context
import dev.duoime.core.model.ClipboardEntry
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
private data class PersistedClipboardFile(
    val version: Int = 1,
    val entries: List<PersistedClipboardEntry> = emptyList()
)

@Serializable
private data class PersistedClipboardEntry(
    val id: String,
    val text: String,
    val pinned: Boolean = false,
    val createdAtMillis: Long = 0L,
    val updatedAtMillis: Long = createdAtMillis
)

private sealed interface PendingClipboardOp {
    data class Add(val id: String, val text: String, val timestampMillis: Long) : PendingClipboardOp

    data class SetPinned(val id: String, val pinned: Boolean, val timestampMillis: Long) : PendingClipboardOp

    data class Delete(val id: String) : PendingClipboardOp

    data class Clear(val includePinned: Boolean) : PendingClipboardOp
}

/**
 * Local offline clipboard history store backed by atomic JSON persistence in app-private storage
 * (`filesDir/duoime/clipboard/history.json`, `allowBackup=false`).
 *
 * Cold-start hydration safety: initial disk hydration and all subsequent writes execute on the
 * same single-thread background executor. Any mutations arriving before disk hydration completes
 * update in-memory state immediately and are queued for deterministic replay over the loaded disk
 * state (with ID remapping on exact-text dedup), preventing both cold-start history wipes and
 * deleted/cleared item resurrection.
 *
 * Lifecycle: call [close] when the owning runtime/service is destroyed to shut down the internal
 * I/O executor cleanly (custom caller-supplied executors are left open for the caller to manage).
 */
public class ClipboardHistoryStore private constructor(
    private val storageFile: File,
    private val ioExecutor: ExecutorService,
    private val ownsExecutor: Boolean,
    private val clockMillis: () -> Long,
    private val idGenerator: () -> String
) : AutoCloseable {

    public constructor(
        storageFile: File,
        clockMillis: () -> Long = System::currentTimeMillis,
        idGenerator: () -> String = { UUID.randomUUID().toString() }
    ) : this(
        storageFile = storageFile,
        ioExecutor = createDefaultIoExecutor(),
        ownsExecutor = true,
        clockMillis = clockMillis,
        idGenerator = idGenerator
    )

    public constructor(
        storageFile: File,
        ioExecutor: ExecutorService,
        clockMillis: () -> Long = System::currentTimeMillis,
        idGenerator: () -> String = { UUID.randomUUID().toString() }
    ) : this(
        storageFile = storageFile,
        ioExecutor = ioExecutor,
        ownsExecutor = false,
        clockMillis = clockMillis,
        idGenerator = idGenerator
    )

    private val lock = Any()
    private val pendingOps = ArrayList<PendingClipboardOp>()
    private var currentEntries: List<ClipboardEntry> = emptyList()
    private var hydrated: Boolean = false

    @Volatile
    private var closed: Boolean = false

    private val _entries = MutableStateFlow<List<ClipboardEntry>>(emptyList())
    public val entries: StateFlow<List<ClipboardEntry>> = _entries.asStateFlow()

    init {
        if (!ioExecutor.isShutdown) {
            try {
                ioExecutor.execute { hydrateFromDisk() }
            } catch (_: RejectedExecutionException) {
                synchronized(lock) {
                    hydrated = true
                }
            }
        } else {
            synchronized(lock) {
                hydrated = true
            }
        }
    }

    public fun addClip(rawText: String): Boolean {
        val normalized = normalizeClipText(rawText) ?: return false
        val now = clockMillis()
        val candidateId = idGenerator()
        val snapshotToWrite: List<ClipboardEntry>?
        synchronized(lock) {
            val (next, _) = applyAdd(currentEntries, candidateId, normalized, now)
            currentEntries = next
            _entries.value = next
            if (!hydrated) {
                pendingOps.add(PendingClipboardOp.Add(candidateId, normalized, now))
                snapshotToWrite = null
            } else {
                snapshotToWrite = next
            }
        }
        snapshotToWrite?.let { enqueueWrite(it) }
        return true
    }

    public fun togglePin(id: String): Boolean {
        val now = clockMillis()
        val snapshotToWrite: List<ClipboardEntry>?
        var changed = false
        synchronized(lock) {
            val target = currentEntries.firstOrNull { it.id == id }
            val targetPinned = target?.let { !it.pinned }
            if (targetPinned != null) {
                val next = applySetPinned(currentEntries, id, targetPinned, now)
                if (next != currentEntries) {
                    changed = true
                    currentEntries = next
                    _entries.value = next
                }
                if (!hydrated) {
                    pendingOps.add(PendingClipboardOp.SetPinned(id, targetPinned, now))
                    snapshotToWrite = null
                } else if (changed) {
                    snapshotToWrite = next
                } else {
                    snapshotToWrite = null
                }
            } else {
                snapshotToWrite = null
            }
        }
        snapshotToWrite?.let { enqueueWrite(it) }
        return changed
    }

    public fun delete(id: String): Boolean {
        val snapshotToWrite: List<ClipboardEntry>?
        var changed = false
        synchronized(lock) {
            val next = applyDelete(currentEntries, id)
            if (next != currentEntries) {
                changed = true
                currentEntries = next
                _entries.value = next
            }
            if (!hydrated) {
                pendingOps.add(PendingClipboardOp.Delete(id))
                snapshotToWrite = null
            } else if (changed) {
                snapshotToWrite = next
            } else {
                snapshotToWrite = null
            }
        }
        snapshotToWrite?.let { enqueueWrite(it) }
        return changed
    }

    public fun clear(includePinned: Boolean = false) {
        val snapshotToWrite: List<ClipboardEntry>?
        synchronized(lock) {
            val next = applyClear(currentEntries, includePinned)
            val changed = next != currentEntries
            currentEntries = next
            _entries.value = next
            if (!hydrated) {
                pendingOps.add(PendingClipboardOp.Clear(includePinned))
                snapshotToWrite = null
            } else if (changed) {
                snapshotToWrite = next
            } else {
                snapshotToWrite = null
            }
        }
        snapshotToWrite?.let { enqueueWrite(it) }
    }

    public override fun close() {
        closed = true
        if (ownsExecutor) {
            ioExecutor.shutdown()
        }
    }

    /**
     * Blocks until all queued hydration and persistence tasks complete (used by pure-JVM tests).
     */
    internal fun awaitPendingIo() {
        if (closed || ioExecutor.isShutdown) return
        try {
            ioExecutor.submit {}.get()
        } catch (_: RejectedExecutionException) {
            // Executor closed concurrently.
        }
    }

    private fun hydrateFromDisk() {
        val loaded = readSnapshotFromDisk(storageFile)
        val mergedToPersist: List<ClipboardEntry>?
        synchronized(lock) {
            val hadPending = pendingOps.isNotEmpty()
            val merged = replayPendingOps(loaded, pendingOps)
            pendingOps.clear()
            currentEntries = merged
            hydrated = true
            _entries.value = merged
            mergedToPersist = if (hadPending) merged else null
        }
        mergedToPersist?.let { writeSnapshotToDisk(storageFile, it) }
    }

    private fun enqueueWrite(snapshot: List<ClipboardEntry>) {
        if (closed || ioExecutor.isShutdown) return
        try {
            ioExecutor.execute { writeSnapshotToDisk(storageFile, snapshot) }
        } catch (_: RejectedExecutionException) {
            // Concurrent close() raced with a write; ignore gracefully during teardown.
        }
    }

    public companion object {
        public const val MAX_UNPINNED: Int = 30
        public const val MAX_PINNED: Int = 20
        public const val MAX_CLIP_CHARS: Int = 4_096
        public const val STORE_SUBPATH: String = "duoime/clipboard/history.json"

        private val json: Json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        public fun defaultStorageFile(context: Context): File =
            File((context.applicationContext ?: context).filesDir, STORE_SUBPATH)

        public fun forContext(context: Context): ClipboardHistoryStore =
            ClipboardHistoryStore(storageFile = defaultStorageFile(context))

        private fun createDefaultIoExecutor(): ExecutorService = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "duoime-clipboard-io").apply { isDaemon = true }
        }

        /**
         * Safely truncates [raw] to at most [MAX_CLIP_CHARS] UTF-16 code units without splitting
         * trailing surrogate pairs, returning `null` if [raw] is empty.
         */
        public fun truncateText(raw: String): String? {
            if (raw.isEmpty()) return null
            if (raw.length <= MAX_CLIP_CHARS) return raw
            val end = if (raw[MAX_CLIP_CHARS - 1].isHighSurrogate()) MAX_CLIP_CHARS - 1 else MAX_CLIP_CHARS
            return raw.substring(0, end)
        }

        /**
         * Rejects blank clips and delegates truncation to [truncateText].
         */
        public fun normalizeClipText(raw: String): String? {
            if (raw.isBlank()) return null
            return truncateText(raw)
        }

        /**
         * Resolves text for direct clipboard paste without modifying [ClipboardHistoryStore] or
         * `lastSeenClipSignature`: prefers the full non-empty live system clip (untruncated, since
         * it is not persisted to history) and falls back to the newest non-empty history entry by
         * [ClipboardEntry.updatedAtMillis] (rather than list head, where older pinned items appear
         * first).
         */
        public fun resolveDirectPasteText(
            liveCandidate: ClipCandidate?,
            historyEntries: List<ClipboardEntry>
        ): String? {
            val live = liveCandidate?.text?.takeIf { it.isNotEmpty() }
            if (live != null) return live
            return historyEntries
                .asSequence()
                .filter { it.text.isNotEmpty() }
                .maxByOrNull { it.updatedAtMillis }
                ?.text
        }

        /**
         * Reads the live Android system clipboard (zero extra manifest permissions) or falls back
         * to the newest entry in [store] for direct paste.
         */
        public fun readDirectPasteText(context: Context, store: ClipboardHistoryStore): String? {
            val appContext = context.applicationContext ?: context
            val cm = runCatching {
                appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            }.getOrNull()
            return resolveDirectPasteText(readPrimaryClipCandidate(cm), store.entries.value)
        }

        internal fun normalizeAndSort(entries: List<ClipboardEntry>): List<ClipboardEntry> {
            val deduped = LinkedHashMap<String, ClipboardEntry>(entries.size)
            for (entry in entries) {
                val safeText = normalizeClipText(entry.text) ?: continue
                val existing = deduped[safeText]
                if (existing == null || entry.updatedAtMillis > existing.updatedAtMillis) {
                    deduped[safeText] = entry.copy(
                        text = safeText,
                        pinned = entry.pinned || (existing?.pinned == true)
                    )
                } else if (entry.pinned && !existing.pinned) {
                    deduped[safeText] = existing.copy(pinned = true)
                }
            }
            val rawPinned = deduped.values.filter { it.pinned }.sortedByDescending { it.updatedAtMillis }
            val keptPinned = rawPinned.take(MAX_PINNED)
            val demotedPinned = rawPinned.drop(MAX_PINNED).map { it.copy(pinned = false) }
            val keptUnpinned = (deduped.values.filter { !it.pinned } + demotedPinned)
                .sortedByDescending { it.updatedAtMillis }
                .take(MAX_UNPINNED)
            return keptPinned + keptUnpinned
        }

        private fun applyAdd(
            entries: List<ClipboardEntry>,
            candidateId: String,
            normalizedText: String,
            nowMillis: Long
        ): Pair<List<ClipboardEntry>, String> {
            val existing = entries.firstOrNull { it.text == normalizedText }
            val updatedEntry = if (existing != null) {
                existing.copy(updatedAtMillis = nowMillis)
            } else {
                ClipboardEntry(
                    id = candidateId,
                    text = normalizedText,
                    pinned = false,
                    createdAtMillis = nowMillis,
                    updatedAtMillis = nowMillis
                )
            }
            val remaining = entries.filterNot { it.id == updatedEntry.id }
            val combined = listOf(updatedEntry) + remaining
            return normalizeAndSort(combined) to updatedEntry.id
        }

        private fun applySetPinned(
            entries: List<ClipboardEntry>,
            id: String,
            pinned: Boolean,
            nowMillis: Long
        ): List<ClipboardEntry> {
            val target = entries.firstOrNull { it.id == id } ?: return entries
            if (target.pinned == pinned) return entries
            val updated = target.copy(pinned = pinned, updatedAtMillis = nowMillis)
            val combined = listOf(updated) + entries.filterNot { it.id == id }
            return normalizeAndSort(combined)
        }

        private fun applyDelete(entries: List<ClipboardEntry>, id: String): List<ClipboardEntry> =
            entries.filterNot { it.id == id }

        private fun applyClear(entries: List<ClipboardEntry>, includePinned: Boolean): List<ClipboardEntry> =
            if (includePinned) emptyList() else entries.filter { it.pinned }

        private fun replayPendingOps(
            diskEntries: List<ClipboardEntry>,
            ops: List<PendingClipboardOp>
        ): List<ClipboardEntry> {
            var state = normalizeAndSort(diskEntries)
            val idRemap = HashMap<String, String>()
            for (op in ops) {
                when (op) {
                    is PendingClipboardOp.Add -> {
                        val (next, resolvedId) = applyAdd(state, op.id, op.text, op.timestampMillis)
                        if (resolvedId != op.id) {
                            idRemap[op.id] = resolvedId
                        }
                        state = next
                    }
                    is PendingClipboardOp.SetPinned -> {
                        val targetId = idRemap[op.id] ?: op.id
                        state = applySetPinned(state, targetId, op.pinned, op.timestampMillis)
                    }
                    is PendingClipboardOp.Delete -> {
                        val targetId = idRemap[op.id] ?: op.id
                        state = applyDelete(state, targetId)
                    }
                    is PendingClipboardOp.Clear -> {
                        state = applyClear(state, op.includePinned)
                    }
                }
            }
            return state
        }

        @Suppress("TooGenericExceptionCaught")
        private fun readSnapshotFromDisk(file: File): List<ClipboardEntry> {
            if (!file.isFile) return emptyList()
            return try {
                val raw = file.readText(Charsets.UTF_8)
                val parsed = json.decodeFromString<PersistedClipboardFile>(raw)
                val mapped = parsed.entries.mapNotNull { item ->
                    val safeText = normalizeClipText(item.text) ?: return@mapNotNull null
                    val safeId = item.id.trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    ClipboardEntry(
                        id = safeId,
                        text = safeText,
                        pinned = item.pinned,
                        createdAtMillis = item.createdAtMillis,
                        updatedAtMillis = item.updatedAtMillis
                    )
                }
                normalizeAndSort(mapped)
            } catch (_: Throwable) {
                emptyList()
            }
        }

        @Suppress("TooGenericExceptionCaught")
        private fun writeSnapshotToDisk(file: File, entries: List<ClipboardEntry>) {
            val parent = file.parentFile ?: return
            if (!parent.exists()) {
                parent.mkdirs()
            }
            val payload = PersistedClipboardFile(
                version = 1,
                entries = entries.map { item ->
                    PersistedClipboardEntry(
                        id = item.id,
                        text = item.text,
                        pinned = item.pinned,
                        createdAtMillis = item.createdAtMillis,
                        updatedAtMillis = item.updatedAtMillis
                    )
                }
            )
            val encoded = json.encodeToString(payload)
            val tmpFile = File(parent, ".${file.name}.tmp.${System.nanoTime()}")
            try {
                tmpFile.writeText(encoded, Charsets.UTF_8)
                try {
                    Files.move(
                        tmpFile.toPath(),
                        file.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE
                    )
                } catch (_: Throwable) {
                    Files.move(tmpFile.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            } catch (_: Throwable) {
                // Best-effort persistence: never crash host or IME service on transient storage failure.
            } finally {
                if (tmpFile.exists()) {
                    tmpFile.delete()
                }
            }
        }
    }
}
