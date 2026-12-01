// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.handwriting

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import dev.duoime.engine.handwriting.HandwritingImportEntry
import dev.duoime.engine.handwriting.HandwritingImportFailureReason
import dev.duoime.engine.handwriting.HandwritingStagingResult
import dev.duoime.engine.handwriting.HandwritingWorkspaceManager
import dev.duoime.runtime.rime.RimeSafImporter
import java.io.BufferedInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.PushbackInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/**
 * Pure-JVM representation of a user-selected handwriting model or dictionary document from SAF.
 */
public data class HandwritingPickedDocument(
    public val displayName: String,
    public val sizeBytes: Long = -1L,
    public val openStream: () -> InputStream?
)

/**
 * Pure framework-SAF (zero `androidx.documentfile`, zero storage permissions) importer streaming
 * user-selected `.zip` bundles, paired `.onnx` + `.txt` files, or standalone `.onnx` handwriting
 * models into Phase 1 staging.
 */
public object HandwritingSafImporter {
    public val IMPORT_MIME_TYPES: List<String> = listOf(
        "application/zip",
        "application/x-zip-compressed",
        "application/octet-stream",
        "text/plain",
        "*/*"
    )

    public fun importMimeTypes(): Array<String> = IMPORT_MIME_TYPES.toTypedArray()

    @Suppress("TooGenericExceptionCaught")
    public fun stageDocumentUris(
        context: Context,
        uris: List<Uri>,
        stageDir: File,
        fallbackDictFile: File?
    ): HandwritingStagingResult {
        if (uris.isEmpty()) {
            return HandwritingStagingResult.Failure(
                HandwritingImportFailureReason.EMPTY_ARCHIVE,
                "No handwriting model files were selected"
            )
        }
        if (uris.size == 1) {
            return stageDocumentUri(context, uris.first(), stageDir, fallbackDictFile)
        }
        return try {
            val resolver = context.contentResolver
            val docs = uris.mapIndexed { idx, uri ->
                val meta = queryDocumentMeta(resolver, uri, fallbackName = "file_$idx")
                HandwritingPickedDocument(
                    displayName = meta.first,
                    sizeBytes = meta.second,
                    openStream = { resolver.openInputStream(uri) }
                )
            }
            stagePickedDocuments(docs, stageDir, fallbackDictFile)
        } catch (err: Throwable) {
            HandwritingStagingResult.Failure(
                HandwritingImportFailureReason.IO_ERROR,
                err.message ?: err::class.simpleName.orEmpty()
            )
        }
    }

    @Suppress("TooGenericExceptionCaught")
    public fun stagePickedDocuments(
        documents: List<HandwritingPickedDocument>,
        stageDir: File,
        fallbackDictFile: File?
    ): HandwritingStagingResult {
        if (documents.isEmpty()) {
            return HandwritingStagingResult.Failure(
                HandwritingImportFailureReason.EMPTY_ARCHIVE,
                "No handwriting model files were selected"
            )
        }
        if (documents.size == 1) {
            val doc = documents.first()
            val stream = doc.openStream()
                ?: return HandwritingStagingResult.Failure(
                    HandwritingImportFailureReason.IO_ERROR,
                    "Unable to open selected model file"
                )
            return stream.use { stageDocumentStream(it, stageDir, fallbackDictFile) }
        }
        val entries = ArrayList<HandwritingImportEntry>(documents.size)
        for (doc in documents) {
            val safeName = RimeSafImporter.validateSafDisplayName(doc.displayName)
                ?: return HandwritingStagingResult.Failure(
                    HandwritingImportFailureReason.UNSAFE_PATH,
                    "Unsafe document name: ${doc.displayName}"
                )
            entries.add(
                HandwritingImportEntry(
                    relativePath = safeName,
                    sizeBytes = doc.sizeBytes,
                    openStream = {
                        doc.openStream() ?: throw IOException("Unable to open selected file: $safeName")
                    }
                )
            )
        }
        return HandwritingWorkspaceManager.stageArchiveEntries(
            entries = entries.asSequence(),
            stageDir = stageDir,
            fallbackDictFile = fallbackDictFile
        )
    }

    @Suppress("TooGenericExceptionCaught")
    public fun stageDocumentUri(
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
    public fun stageDocumentStream(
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
    public fun stageZipStream(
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

    private fun queryDocumentMeta(resolver: ContentResolver, uri: Uri, fallbackName: String): Pair<String, Long> {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    val name = if (nameIdx >= 0 && !cursor.isNull(nameIdx)) cursor.getString(nameIdx) else fallbackName
                    val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else -1L
                    return name to size
                }
            }
        return (uri.lastPathSegment?.substringAfterLast('/') ?: fallbackName) to -1L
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
