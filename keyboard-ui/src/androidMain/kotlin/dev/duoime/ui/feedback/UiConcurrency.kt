// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.feedback

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal actual class UiLock

internal actual fun <T> uiSynchronized(lock: UiLock, block: () -> T): T = synchronized(lock, block)

internal actual class UiAtomicBoolean actual constructor(initialValue: Boolean) {
    private val delegate = AtomicBoolean(initialValue)

    actual fun get(): Boolean = delegate.get()

    actual fun set(value: Boolean) {
        delegate.set(value)
    }

    actual fun compareAndSet(expect: Boolean, update: Boolean): Boolean = delegate.compareAndSet(expect, update)
}

internal actual class UiAtomicLong actual constructor(initialValue: Long) {
    private val delegate = AtomicLong(initialValue)

    actual fun get(): Long = delegate.get()

    actual fun set(value: Long) {
        delegate.set(value)
    }

    actual fun compareAndSet(expect: Long, update: Long): Boolean = delegate.compareAndSet(expect, update)
}
