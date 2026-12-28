// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal actual class EmbedAtomicLong actual constructor(initialValue: Long) {
    private val delegate = AtomicLong(initialValue)

    actual fun get(): Long = delegate.get()

    actual fun set(value: Long) {
        delegate.set(value)
    }

    actual fun incrementAndGet(): Long = delegate.incrementAndGet()

    actual fun compareAndSet(expect: Long, update: Long): Boolean = delegate.compareAndSet(expect, update)
}

internal actual class EmbedAtomicRef<T> actual constructor(initialValue: T) {
    private val delegate = AtomicReference(initialValue)

    actual fun get(): T = delegate.get()

    actual fun set(value: T) {
        delegate.set(value)
    }

    actual fun getAndSet(value: T): T = delegate.getAndSet(value)

    actual fun compareAndSet(expect: T, update: T): Boolean = delegate.compareAndSet(expect, update)
}
