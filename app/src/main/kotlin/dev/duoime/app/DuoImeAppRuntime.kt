// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import dev.duoime.app.ime.SketchPhotoPickerActivity
import dev.duoime.app.ime.sketchFileProviderAuthority
import dev.duoime.runtime.DuoImeRuntime
import dev.duoime.runtime.DuoImeRuntimeConfig
import dev.duoime.runtime.host.DuoImeFileShareHost
import dev.duoime.runtime.host.DuoImeHostBridges
import dev.duoime.runtime.host.DuoImeSafPickKind
import dev.duoime.runtime.host.DuoImeSafPickerHost
import java.io.File

/**
 * `:app`-owned process holder providing one shared lifecycle-scoped [DuoImeRuntime] across
 * `DuoImeService`, `MainActivity`, and `:app` backup/download coordinators, while keeping
 * `FileProvider`, `SketchPhotoPickerActivity`, `VoicePermissionActivity`, and `MainActivity`
 * strictly owned by `:app`.
 */
internal object DuoImeAppRuntime {
    private val lock = Any()

    @Volatile
    private var instance: DuoImeRuntime? = null

    fun get(context: Context): DuoImeRuntime {
        val existing = instance
        if (existing != null && !existing.isClosed) return existing
        return synchronized(lock) {
            val current = instance
            if (current != null && !current.isClosed) {
                current
            } else {
                val appContext = context.applicationContext ?: context
                DuoImeRuntime(
                    context = appContext,
                    config = DuoImeRuntimeConfig(
                        distributionVersion = BuildConfig.VERSION_NAME,
                        hostBridges = DuoImeHostBridges(
                            safPickerHost = AppDuoImeSafPickerHost(appContext),
                            fileShareHost = AppDuoImeFileShareHost(appContext),
                            openSettings = {
                                runCatching {
                                    appContext.startActivity(
                                        Intent(appContext, MainActivity::class.java)
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                }
                            }
                        )
                    )
                ).also { instance = it }
            }
        }
    }

    private class AppDuoImeSafPickerHost(
        private val appContext: Context
    ) : DuoImeSafPickerHost {
        override fun requestPick(kind: DuoImeSafPickKind): Boolean = when (kind) {
            DuoImeSafPickKind.SKETCH_BACKGROUND_PHOTO -> {
                val intent = Intent(appContext, SketchPhotoPickerActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                }
                runCatching { appContext.startActivity(intent) }.isSuccess
            }
            else -> false
        }
    }

    private class AppDuoImeFileShareHost(
        private val appContext: Context
    ) : DuoImeFileShareHost {
        private val authority: String = sketchFileProviderAuthority(appContext.packageName)

        override fun contentUriForFile(file: File): String? = runCatching {
            FileProvider.getUriForFile(appContext, authority, file).toString()
        }.getOrNull()

        override fun revokeReadUriPermission(contentUri: String) {
            runCatching {
                appContext.revokeUriPermission(
                    Uri.parse(contentUri),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
        }

        override fun shareContentUri(contentUri: String, mimeType: String, label: String): Boolean = runCatching {
            val parsed = Uri.parse(contentUri)
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, parsed)
                clipData = ClipData.newRawUri(label, parsed)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(sendIntent, null).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            appContext.startActivity(chooser)
            true
        }.getOrDefault(false)
    }
}
