// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.lite

internal expect fun currentEpochMillis(): Long

internal expect class LiteLock()

internal expect fun <T> liteSynchronized(lock: LiteLock, block: () -> T): T

internal expect class LiteAtomicBoolean(initialValue: Boolean) {
    fun get(): Boolean
    fun set(value: Boolean)
    fun compareAndSet(expect: Boolean, update: Boolean): Boolean
}
