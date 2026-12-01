// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.ime

import android.content.Context
import dev.duoime.app.DuoImeAppRuntime

internal typealias CachedSketchPng = dev.duoime.runtime.sketch.CachedSketchPng
internal typealias SketchCacheManager = dev.duoime.runtime.sketch.SketchCacheManager

internal fun sketchFileProviderAuthority(packageName: String): String = "$packageName.fileprovider"

/**
 * Resolves a [SketchCacheManager] backed by `:app`'s `${applicationId}.fileprovider` via
 * [DuoImeAppRuntime]'s host file-share bridge so `FileProvider` remains strictly isolated in `:app`.
 */
internal fun createAppSketchCacheManager(context: Context): SketchCacheManager =
    requireNotNull(DuoImeAppRuntime.get(context).createSketchCacheManager()) {
        "DuoImeAppRuntime fileShareHost is required for SketchCacheManager"
    }
