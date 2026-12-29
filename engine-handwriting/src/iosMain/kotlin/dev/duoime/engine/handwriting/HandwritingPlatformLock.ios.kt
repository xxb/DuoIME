// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.handwriting

import platform.Foundation.NSRecursiveLock

internal actual class HandwritingPlatformLock actual constructor() {
    val nativeLock: NSRecursiveLock = NSRecursiveLock()
}

internal actual inline fun <T> handwritingSynchronized(lock: HandwritingPlatformLock, block: () -> T): T {
    lock.nativeLock.lock()
    return try {
        block()
    } finally {
        lock.nativeLock.unlock()
    }
}
