// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

internal expect class EmbedAtomicLong(initialValue: Long) {
    fun get(): Long
    fun set(value: Long)
    fun incrementAndGet(): Long
    fun compareAndSet(expect: Long, update: Long): Boolean
}

internal expect class EmbedAtomicRef<T>(initialValue: T) {
    fun get(): T
    fun set(value: T)
    fun getAndSet(value: T): T
    fun compareAndSet(expect: T, update: T): Boolean
}
