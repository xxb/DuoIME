// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.handwriting

internal actual class HandwritingPlatformLock actual constructor()

internal actual inline fun <T> handwritingSynchronized(lock: HandwritingPlatformLock, block: () -> T): T =
    synchronized(lock) { block() }
