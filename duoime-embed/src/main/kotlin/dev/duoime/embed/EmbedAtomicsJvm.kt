// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Thin internal atomic-long wrapper isolating `java.util.concurrent.atomic.AtomicLong` so shared
 * `:duoime-embed` classes become KMP-ready via `expect`/`actual`.
 */
internal class EmbedAtomicLong(initialValue: Long) {
    private val delegate = AtomicLong(initialValue)

    fun get(): Long = delegate.get()

    fun set(value: Long) {
        delegate.set(value)
    }

    fun incrementAndGet(): Long = delegate.incrementAndGet()

    fun compareAndSet(expect: Long, update: Long): Boolean = delegate.compareAndSet(expect, update)
}

/**
 * Thin internal atomic-reference wrapper isolating `java.util.concurrent.atomic.AtomicReference`
 * so shared `:duoime-embed` classes become KMP-ready via `expect`/`actual`.
 */
internal class EmbedAtomicRef<T>(initialValue: T) {
    private val delegate = AtomicReference(initialValue)

    fun get(): T = delegate.get()

    fun set(value: T) {
        delegate.set(value)
    }

    fun getAndSet(value: T): T = delegate.getAndSet(value)

    fun compareAndSet(expect: T, update: T): Boolean = delegate.compareAndSet(expect, update)
}
