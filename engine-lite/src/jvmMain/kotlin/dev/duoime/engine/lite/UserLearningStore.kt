/*
 * SPDX-License-Identifier: MIT
 * MIT License
 * Copyright (c) 2026 ShellDeck Contributors
 * Adapted for DuoIME by DuoIME Contributors (2026).
 */
package dev.duoime.engine.lite

import java.io.File
import java.util.concurrent.Executor

public actual class UserLearningStore actual constructor(
    storage: UserLearningStorage,
    asyncSaveScheduler: ((() -> Unit) -> Unit)?
) {
    private val core = UserLearningStoreCore(storage, asyncSaveScheduler)

    public actual constructor() : this(NoOpUserLearningStorage, null)

    public constructor(
        backingFile: File? = null,
        asyncSaveExecutor: Executor? = null
    ) : this(
        storage = backingFile?.let(::FileUserLearningStorage) ?: NoOpUserLearningStorage,
        asyncSaveScheduler = asyncSaveExecutor?.let { exec -> { task -> exec.execute(task) } }
    )

    public actual fun recordCommit(pinyinKey: String, simplifiedWord: String, nowMs: Long) {
        core.recordCommit(pinyinKey, simplifiedWord, nowMs)
    }

    public actual fun getBoost(pinyinKey: String, simplifiedWord: String): Long =
        core.getBoost(pinyinKey, simplifiedWord)

    public actual fun entriesForPinyin(pinyinKey: String): List<LearnedEntry> = core.entriesForPinyin(pinyinKey)

    public actual fun matchingEntriesForTokens(tokens: List<SyllableToken>): List<LearnedEntry> =
        core.matchingEntriesForTokens(tokens)

    public actual fun load() {
        core.load()
    }

    public actual fun save() {
        core.save()
    }

    public actual companion object
}
