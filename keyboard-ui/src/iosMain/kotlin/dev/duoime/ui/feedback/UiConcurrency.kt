// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.feedback

import kotlin.concurrent.AtomicInt
import kotlin.concurrent.AtomicLong
import platform.Foundation.NSRecursiveLock

internal actual class UiLock {
    val nativeLock = NSRecursiveLock()
}

internal actual fun <T> uiSynchronized(lock: UiLock, block: () -> T): T {
    lock.nativeLock.lock()
    try {
        return block()
    } finally {
        lock.nativeLock.unlock()
    }
}

internal actual class UiAtomicBoolean actual constructor(initialValue: Boolean) {
    private val delegate = AtomicInt(if (initialValue) 1 else 0)

    actual fun get(): Boolean = delegate.value != 0

    actual fun set(value: Boolean) {
        delegate.value = if (value) 1 else 0
    }

    actual fun compareAndSet(expect: Boolean, update: Boolean): Boolean =
        delegate.compareAndSet(if (expect) 1 else 0, if (update) 1 else 0)
}

internal actual class UiAtomicLong actual constructor(initialValue: Long) {
    private val delegate = AtomicLong(initialValue)

    actual fun get(): Long = delegate.value

    actual fun set(value: Long) {
        delegate.value = value
    }

    actual fun compareAndSet(expect: Long, update: Long): Boolean = delegate.compareAndSet(expect, update)
}
