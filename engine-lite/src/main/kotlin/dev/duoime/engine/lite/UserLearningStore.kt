/*
 * SPDX-License-Identifier: MIT
 * MIT License
 * Copyright (c) 2026 ShellDeck Contributors
 * Adapted for DuoIME by DuoIME Contributors (2026).
 */
package dev.duoime.engine.lite

import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Persisted user word-frequency record stored by [UserLearningStore].
 */
@Serializable
public data class LearnedEntry(
    val pinyinKey: String,
    val word: String,
    val count: Int,
    val lastUsedEpochMs: Long
)

/**
 * Pure local user frequency & custom phrase learning store.
 * Persists via [UserLearningStorage] (or a local JSON file on JVM/Android) when provided; zero
 * network activity.
 */
public class UserLearningStore(
    private val storage: UserLearningStorage,
    private val asyncSaveScheduler: ((() -> Unit) -> Unit)? = null
) {
    public constructor() : this(
        storage = NoOpUserLearningStorage,
        asyncSaveScheduler = null
    )

    public constructor(
        backingFile: File? = null,
        asyncSaveExecutor: Executor? = null
    ) : this(
        storage = backingFile?.let(::FileUserLearningStorage) ?: NoOpUserLearningStorage,
        asyncSaveScheduler = asyncSaveExecutor?.let { executor -> { task -> executor.execute(task) } }
    )

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
    }
    private val map = HashMap<String, LearnedEntry>()
    private val writeIoLock = Any()
    private val saveScheduled = AtomicBoolean(false)
    private var saveDirty = false
    private var mutationVersion = 0L
    private var lastWrittenVersion = -1L

    init {
        load()
    }

    private fun compositeKey(pinyinKey: String, word: String): String = "$pinyinKey|$word"

    private sealed interface PostCommitAction {
        data class SyncWrite(val version: Long, val entries: List<LearnedEntry>) : PostCommitAction
        data class DispatchAsync(val scheduler: (() -> Unit) -> Unit) : PostCommitAction
    }

    public fun recordCommit(pinyinKey: String, simplifiedWord: String, nowMs: Long = System.currentTimeMillis()) {
        if (pinyinKey.isBlank() || simplifiedWord.isBlank()) return
        val action = synchronized(this) {
            recordCommitLocked(pinyinKey, simplifiedWord, nowMs)
        }
        when (action) {
            is PostCommitAction.SyncWrite -> writeTrimmedEntries(action.version, action.entries)
            is PostCommitAction.DispatchAsync -> dispatchDrainTask(action.scheduler)
            null -> Unit
        }
    }

    private fun recordCommitLocked(pinyinKey: String, simplifiedWord: String, nowMs: Long): PostCommitAction? {
        val k = compositeKey(pinyinKey, simplifiedWord)
        val prev = map[k]
        map[k] = LearnedEntry(
            pinyinKey = pinyinKey,
            word = simplifiedWord,
            count = (prev?.count ?: 0) + 1,
            lastUsedEpochMs = nowMs
        )
        mutationVersion++
        if (storage === NoOpUserLearningStorage) return null
        val scheduler = asyncSaveScheduler
        if (scheduler == null) {
            return PostCommitAction.SyncWrite(mutationVersion, buildTrimmedEntriesLocked())
        }
        saveDirty = true
        return if (saveScheduled.compareAndSet(false, true)) {
            PostCommitAction.DispatchAsync(scheduler)
        } else {
            null
        }
    }

    @Synchronized
    public fun getBoost(pinyinKey: String, simplifiedWord: String): Long {
        val entry = map[compositeKey(pinyinKey, simplifiedWord)] ?: return 0L
        return 250_000L + minOf(entry.count, 50) * 35_000L
    }

    @Synchronized
    public fun entriesForPinyin(pinyinKey: String): List<LearnedEntry> = map.values.filter { it.pinyinKey == pinyinKey }

    @Synchronized
    public fun matchingEntriesForTokens(tokens: List<SyllableToken>): List<LearnedEntry> {
        if (tokens.isEmpty() || map.isEmpty()) return emptyList()
        val n = tokens.size
        return map.values.filter { entry ->
            val parts = entry.pinyinKey.split(' ')
            parts.size == n && parts.indices.all { idx -> parts[idx] in tokens[idx].options }
        }
    }

    @Synchronized
    public fun load() {
        if (storage === NoOpUserLearningStorage) return
        runCatching {
            synchronized(writeIoLock) {
                val raw = storage.readPayload() ?: return
                val list = json.decodeFromString<List<LearnedEntry>>(raw)
                map.clear()
                for (item in list) {
                    map[compositeKey(item.pinyinKey, item.word)] = item
                }
                saveDirty = false
                mutationVersion++
                lastWrittenVersion = mutationVersion
            }
        }
    }

    public fun save() {
        if (storage === NoOpUserLearningStorage) return
        val snapshot = synchronized(this) {
            saveDirty = false
            mutationVersion to buildTrimmedEntriesLocked()
        }
        writeTrimmedEntries(snapshot.first, snapshot.second)
    }

    private fun buildTrimmedEntriesLocked(): List<LearnedEntry> = map.values
        .sortedByDescending { it.lastUsedEpochMs }
        .take(MAX_PERSISTED_ENTRIES)

    private fun dispatchDrainTask(scheduler: (() -> Unit) -> Unit) {
        runCatching {
            scheduler(::drainAsyncSaves)
        }.onFailure {
            saveScheduled.set(false)
        }
    }

    private fun drainAsyncSaves() {
        try {
            if (storage === NoOpUserLearningStorage) {
                synchronized(this) {
                    saveDirty = false
                }
                return
            }
            while (true) {
                val snapshot = synchronized(this) {
                    if (!saveDirty) {
                        null
                    } else {
                        saveDirty = false
                        mutationVersion to buildTrimmedEntriesLocked()
                    }
                } ?: break
                writeTrimmedEntries(snapshot.first, snapshot.second)
            }
        } finally {
            releaseOrRescheduleDrain()
        }
    }

    private fun releaseOrRescheduleDrain() {
        val schedulerToInvoke = synchronized(this) {
            val scheduler = asyncSaveScheduler
            if (saveDirty && scheduler != null) {
                scheduler
            } else {
                saveScheduled.set(false)
                null
            }
        }
        if (schedulerToInvoke != null) {
            dispatchDrainTask(schedulerToInvoke)
        }
    }

    private fun writeTrimmedEntries(version: Long, trimmed: List<LearnedEntry>) {
        runCatching {
            val encoded = json.encodeToString(trimmed)
            synchronized(writeIoLock) {
                if (version < lastWrittenVersion) return
                storage.writePayload(encoded)
                lastWrittenVersion = version
            }
        }
    }

    public companion object {
        private const val MAX_PERSISTED_ENTRIES = 2000
    }
}
