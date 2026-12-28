// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.lite

import java.util.concurrent.atomic.AtomicBoolean

internal actual fun currentEpochMillis(): Long = System.currentTimeMillis()

internal actual class LiteLock

internal actual fun <T> liteSynchronized(lock: LiteLock, block: () -> T): T = synchronized(lock, block)

internal actual class LiteAtomicBoolean actual constructor(initialValue: Boolean) {
    private val delegate = AtomicBoolean(initialValue)

    actual fun get(): Boolean = delegate.get()

    actual fun set(value: Boolean) {
        delegate.set(value)
    }

    actual fun compareAndSet(expect: Boolean, update: Boolean): Boolean = delegate.compareAndSet(expect, update)
}
