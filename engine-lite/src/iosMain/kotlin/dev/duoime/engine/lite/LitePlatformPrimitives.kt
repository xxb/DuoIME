// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.lite

import kotlin.concurrent.AtomicInt
import platform.Foundation.NSDate
import platform.Foundation.NSRecursiveLock
import platform.Foundation.timeIntervalSince1970

internal actual fun currentEpochMillis(): Long = (NSDate().timeIntervalSince1970 * 1000.0).toLong()

internal actual class LiteLock {
    val nativeLock = NSRecursiveLock()
}

internal actual fun <T> liteSynchronized(lock: LiteLock, block: () -> T): T {
    lock.nativeLock.lock()
    try {
        return block()
    } finally {
        lock.nativeLock.unlock()
    }
}

internal actual class LiteAtomicBoolean actual constructor(initialValue: Boolean) {
    private val delegate = AtomicInt(if (initialValue) 1 else 0)

    actual fun get(): Boolean = delegate.value != 0

    actual fun set(value: Boolean) {
        delegate.value = if (value) 1 else 0
    }

    actual fun compareAndSet(expect: Boolean, update: Boolean): Boolean =
        delegate.compareAndSet(if (expect) 1 else 0, if (update) 1 else 0)
}
