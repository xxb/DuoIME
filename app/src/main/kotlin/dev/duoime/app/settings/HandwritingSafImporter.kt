// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.settings

import android.content.Context
import android.net.Uri
import dev.duoime.engine.handwriting.HandwritingImportEntry
import dev.duoime.engine.handwriting.HandwritingImportFailureReason
import dev.duoime.engine.handwriting.HandwritingStagingResult
import dev.duoime.engine.handwriting.HandwritingWorkspaceManager
import java.io.BufferedInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.io.PushbackInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/**
 * Pure framework-SAF (zero `androidx.documentfile`, zero storage permissions) importer streaming
 * user-selected `.zip` bundles or standalone `.onnx` handwriting models into Phase 1 staging.
 */
internal object HandwritingSafImporter {
    internal val IMPORT_MIME_TYPES: Array<String> = arrayOf(
        "application/zip",
        "application/x-zip-compressed",
        "application/octet-stream",
        "*/*"
    )

    @Suppress("TooGenericExceptionCaught")
    fun stageDocumentUri(
        context: Context,
        uri: Uri,
        stageDir: File,
        fallbackDictFile: File?
    ): HandwritingStagingResult = try {
        val stream = context.contentResolver.openInputStream(uri)
            ?: return HandwritingStagingResult.Failure(
                HandwritingImportFailureReason.IO_ERROR,
                "Unable to open selected model file"
            )
        stream.use { input ->
            stageDocumentStream(input, stageDir, fallbackDictFile)
        }
    } catch (err: Throwable) {
        HandwritingStagingResult.Failure(
            HandwritingImportFailureReason.IO_ERROR,
            err.message ?: err::class.simpleName.orEmpty()
        )
    }

    @Suppress("TooGenericExceptionCaught")
    internal fun stageDocumentStream(
        inputStream: InputStream,
        stageDir: File,
        fallbackDictFile: File?
    ): HandwritingStagingResult {
        return try {
            val pushback = PushbackInputStream(BufferedInputStream(inputStream), 4)
            val header = ByteArray(4)
            val read = pushback.read(header)
            if (read <= 0) {
                return HandwritingStagingResult.Failure(
                    HandwritingImportFailureReason.EMPTY_ARCHIVE,
                    "Selected model file is empty"
                )
            }
            pushback.unread(header, 0, read)
            if (isZipMagic(header, read)) {
                stageZipStream(pushback, stageDir, fallbackDictFile)
            } else {
                HandwritingWorkspaceManager.stageSingleOnnxStream(pushback, stageDir, fallbackDictFile)
            }
        } catch (err: Throwable) {
            HandwritingStagingResult.Failure(
                HandwritingImportFailureReason.IO_ERROR,
                err.message ?: err::class.simpleName.orEmpty()
            )
        }
    }

    @Suppress("TooGenericExceptionCaught")
    internal fun stageZipStream(
        inputStream: InputStream,
        stageDir: File,
        fallbackDictFile: File?,
        maxTotalImportBytes: Long = HandwritingWorkspaceManager.MAX_TOTAL_IMPORT_BYTES
    ): HandwritingStagingResult = try {
        ZipInputStream(BufferedInputStream(inputStream)).use { zis ->
            val entries = sequence {
                while (true) {
                    val entry: ZipEntry = zis.nextEntry ?: break
                    val rawName = entry.name
                    val normalizedName = if (entry.isDirectory && !rawName.endsWith("/")) {
                        "$rawName/"
                    } else {
                        rawName
                    }
                    yield(
                        HandwritingImportEntry(
                            relativePath = normalizedName,
                            sizeBytes = entry.size,
                            openStream = { NonClosingInputStream(zis) }
                        )
                    )
                    zis.closeEntry()
                }
            }
            HandwritingWorkspaceManager.stageArchiveEntries(
                entries = entries,
                stageDir = stageDir,
                fallbackDictFile = fallbackDictFile,
                maxTotalImportBytes = maxTotalImportBytes
            )
        }
    } catch (err: Throwable) {
        HandwritingStagingResult.Failure(
            HandwritingImportFailureReason.IO_ERROR,
            err.message ?: err::class.simpleName.orEmpty()
        )
    }

    private fun isZipMagic(header: ByteArray, length: Int): Boolean {
        if (length < 4) return false
        val b0 = header[0].toInt() and 0xFF
        val b1 = header[1].toInt() and 0xFF
        val b2 = header[2].toInt() and 0xFF
        val b3 = header[3].toInt() and 0xFF
        return b0 == 0x50 && b1 == 0x4B &&
            ((b2 == 0x03 && b3 == 0x04) || (b2 == 0x05 && b3 == 0x06) || (b2 == 0x07 && b3 == 0x08))
    }

    private class NonClosingInputStream(delegate: InputStream) : FilterInputStream(delegate) {
        override fun close() = Unit
    }
}
