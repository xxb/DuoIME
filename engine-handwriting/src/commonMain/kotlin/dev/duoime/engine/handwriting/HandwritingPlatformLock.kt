// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.handwriting

internal expect class HandwritingPlatformLock()

internal expect inline fun <T> handwritingSynchronized(lock: HandwritingPlatformLock, block: () -> T): T
