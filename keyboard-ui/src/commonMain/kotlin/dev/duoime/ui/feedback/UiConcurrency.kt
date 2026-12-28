// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.feedback

internal expect class UiLock()

internal expect fun <T> uiSynchronized(lock: UiLock, block: () -> T): T

internal expect class UiAtomicBoolean(initialValue: Boolean) {
    fun get(): Boolean
    fun set(value: Boolean)
    fun compareAndSet(expect: Boolean, update: Boolean): Boolean
}

internal expect class UiAtomicLong(initialValue: Long) {
    fun get(): Long
    fun set(value: Long)
    fun compareAndSet(expect: Long, update: Long): Boolean
}
