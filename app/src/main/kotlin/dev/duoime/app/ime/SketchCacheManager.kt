// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.ime

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider

internal typealias CachedSketchPng = dev.duoime.runtime.sketch.CachedSketchPng
internal typealias SketchCacheManager = dev.duoime.runtime.sketch.SketchCacheManager

internal fun sketchFileProviderAuthority(packageName: String): String = "$packageName.fileprovider"

/**
 * Wires `:duoime-runtime`'s [SketchCacheManager] to `:app`'s `${applicationId}.fileprovider`
 * so `FileProvider` remains strictly isolated inside `:app`.
 */
internal fun createAppSketchCacheManager(context: Context): SketchCacheManager {
    val appContext = context.applicationContext
    val auth = sketchFileProviderAuthority(appContext.packageName)
    val dir = SketchCacheManager.defaultExportDir(appContext)
    return SketchCacheManager(
        exportDir = dir,
        uriForFile = { file -> FileProvider.getUriForFile(appContext, auth, file).toString() },
        revokeUriReadPermission = { uriString ->
            runCatching {
                appContext.revokeUriPermission(
                    Uri.parse(uriString),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
        }
    )
}
