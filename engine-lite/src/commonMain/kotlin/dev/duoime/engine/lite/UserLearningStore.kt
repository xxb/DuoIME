/*
 * SPDX-License-Identifier: MIT
 * MIT License
 * Copyright (c) 2026 ShellDeck Contributors
 * Adapted for DuoIME by DuoIME Contributors (2026).
 */
package dev.duoime.engine.lite

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
public data class LearnedEntry(
    val pinyinKey: String,
    val word: String,
    val count: Int,
    val lastUsedEpochMs: Long
)

/**
 * Persistent self-learning user dictionary storing committed Simplified words & phrases
 * keyed by `pinyinKey|word`, with frequency boosting and async persistence coalescing.
 */
public expect class UserLearningStore {
    public constructor()
    public constructor(
        storage: UserLearningStorage,
        asyncSaveScheduler: ((() -> Unit) -> Unit)? = null
    )

    public fun recordCommit(pinyinKey: String, simplifiedWord: String, nowMs: Long = currentEpochMillis())
    public fun getBoost(pinyinKey: String, simplifiedWord: String): Long
    public fun entriesForPinyin(pinyinKey: String): List<LearnedEntry>
    public fun matchingEntriesForTokens(tokens: List<SyllableToken>): List<LearnedEntry>
    public fun load()
    public fun save()

    public companion object
}

internal class UserLearningStoreCore(
    private val storage: UserLearningStorage,
    private val asyncSaveScheduler: ((() -> Unit) -> Unit)? = null
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val map = LinkedHashMap<String, LearnedEntry>()
    private val stateLock = LiteLock()
    private val writeIoLock = LiteLock()
    private val saveScheduled = LiteAtomicBoolean(false)
    private var saveDirty: Boolean = false
    private var mutationVersion: Long = 0L
    private var lastWrittenVersion: Long = 0L

    init {
        load()
    }

    private fun compositeKey(pinyinKey: String, word: String): String = "$pinyinKey|$word"

    fun recordCommit(pinyinKey: String, simplifiedWord: String, nowMs: Long = currentEpochMillis()) {
        if (pinyinKey.isBlank() || simplifiedWord.isBlank()) return
        val schedulerToInvoke = liteSynchronized(stateLock) {
            recordCommitLocked(pinyinKey, simplifiedWord, nowMs)
        }
        if (schedulerToInvoke != null) {
            dispatchDrainTask(schedulerToInvoke)
        }
    }

    private fun recordCommitLocked(pinyinKey: String, simplifiedWord: String, nowMs: Long): ((() -> Unit) -> Unit)? {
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
            writeTrimmedEntries(mutationVersion, buildTrimmedEntriesLocked())
            return null
        }
        saveDirty = true
        return if (saveScheduled.compareAndSet(false, true)) scheduler else null
    }

    fun getBoost(pinyinKey: String, simplifiedWord: String): Long = liteSynchronized(stateLock) {
        val entry = map[compositeKey(pinyinKey, simplifiedWord)] ?: return@liteSynchronized 0L
        250_000L + minOf(entry.count, 50) * 35_000L
    }

    fun entriesForPinyin(pinyinKey: String): List<LearnedEntry> = liteSynchronized(stateLock) {
        map.values.filter { it.pinyinKey == pinyinKey }
    }

    fun matchingEntriesForTokens(tokens: List<SyllableToken>): List<LearnedEntry> = liteSynchronized(stateLock) {
        if (tokens.isEmpty() || map.isEmpty()) return@liteSynchronized emptyList()
        val n = tokens.size
        map.values.filter { entry ->
            val parts = entry.pinyinKey.split(' ')
            parts.size == n && parts.indices.all { idx -> parts[idx] in tokens[idx].options }
        }
    }

    fun load() = liteSynchronized(stateLock) {
        if (storage === NoOpUserLearningStorage) return@liteSynchronized
        runCatching {
            liteSynchronized(writeIoLock) {
                val raw = storage.readPayload() ?: return@liteSynchronized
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

    fun save() {
        if (storage === NoOpUserLearningStorage) return
        val snapshot = liteSynchronized(stateLock) {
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
                liteSynchronized(stateLock) { saveDirty = false }
                return
            }
            while (true) {
                val snapshot = liteSynchronized(stateLock) {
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
        val schedulerToInvoke = liteSynchronized(stateLock) {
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
            liteSynchronized(writeIoLock) {
                if (version < lastWrittenVersion) return@liteSynchronized
                storage.writePayload(encoded)
                lastWrittenVersion = version
            }
        }
    }

    companion object {
        private const val MAX_PERSISTED_ENTRIES = 2000
    }
}
