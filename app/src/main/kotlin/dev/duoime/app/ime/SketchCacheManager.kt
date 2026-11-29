// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.ime

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicLong

/**
 * Result of persisting an exported whiteboard PNG under `cacheDir/duoime_sketch_exports/`.
 */
internal data class CachedSketchPng(
    val file: File,
    val contentUri: String
)

/**
 * Manages temporary whiteboard PNG exports under `cacheDir/duoime_sketch_exports/` exposed solely
 * through `${applicationId}.fileprovider`.
 *
 * Guarantees:
 * - Atomic `temp -> rename` writes so readers never observe truncated PNGs.
 * - Strict eviction bounds (`<= 20` PNG files AND `<= 32 MiB` total size).
 * - Revokes `FLAG_GRANT_READ_URI_PERMISSION` on every evicted URI **before** deleting the file.
 */
internal class SketchCacheManager(
    private val exportDir: File,
    private val uriForFile: (File) -> String,
    private val revokeUriReadPermission: (String) -> Unit,
    private val maxFiles: Int = DEFAULT_MAX_FILES,
    private val maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES,
    private val clockMillis: () -> Long = System::currentTimeMillis
) {
    private val lock = Any()
    private val sequence = AtomicLong(0L)

    fun writePng(pngBytes: ByteArray): CachedSketchPng = synchronized(lock) {
        if (!exportDir.exists() && !exportDir.mkdirs()) {
            throw IOException("Failed to create sketch export cache directory")
        }
        cleanupStaleTempsLocked()

        val seq = sequence.incrementAndGet()
        val fileName = "sketch_${clockMillis()}_$seq.png"
        val target = File(exportDir, fileName)
        val tmp = File(exportDir, ".$fileName.tmp")
        try {
            tmp.outputStream().use { out ->
                out.write(pngBytes)
                out.flush()
            }
            moveAtomically(tmp, target)
        } finally {
            if (tmp.exists()) {
                tmp.delete()
            }
        }

        val contentUri = uriForFile(target)
        evictIfNeededLocked(protectedFile = target)
        CachedSketchPng(file = target, contentUri = contentUri)
    }

    private fun cleanupStaleTempsLocked() {
        exportDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.endsWith(".tmp")) {
                file.delete()
            }
        }
    }

    private fun evictIfNeededLocked(protectedFile: File) {
        val pngFiles = exportDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".png", ignoreCase = true) }
            ?.sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
            .orEmpty()
        var remainingCount = pngFiles.size
        var totalBytes = pngFiles.sumOf { it.length() }
        for (candidate in pngFiles) {
            if (remainingCount <= maxFiles && totalBytes <= maxTotalBytes) break
            if (candidate == protectedFile) continue
            val candidateSize = candidate.length()
            val candidateUri = runCatching { uriForFile(candidate) }.getOrNull()
            if (candidateUri != null) {
                runCatching { revokeUriReadPermission(candidateUri) }
            }
            candidate.delete()
            remainingCount--
            totalBytes = (totalBytes - candidateSize).coerceAtLeast(0L)
        }
    }

    private fun moveAtomically(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
            return
        } catch (_: IOException) {
            // Fall back to standard replace move on filesystems without ATOMIC_MOVE.
        }
        try {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            return
        } catch (_: IOException) {
            if (source.renameTo(target)) return
            throw IOException("Failed to move staged sketch PNG into cache")
        }
    }

    companion object {
        const val EXPORT_SUBDIR: String = "duoime_sketch_exports"
        const val DEFAULT_MAX_FILES: Int = 20
        const val DEFAULT_MAX_TOTAL_BYTES: Long = 32L * 1024L * 1024L

        fun authority(packageName: String): String = "$packageName.fileprovider"

        fun forContext(context: Context): SketchCacheManager {
            val appContext = context.applicationContext
            val auth = authority(appContext.packageName)
            val dir = File(appContext.cacheDir, EXPORT_SUBDIR)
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
    }
}
