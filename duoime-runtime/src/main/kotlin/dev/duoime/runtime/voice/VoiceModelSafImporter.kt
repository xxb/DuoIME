// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.voice

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import dev.duoime.engine.voice.offline.VoiceModelImportEntry
import dev.duoime.engine.voice.offline.VoiceModelImportFailureReason
import dev.duoime.engine.voice.offline.VoiceModelStagingResult
import dev.duoime.engine.voice.offline.VoiceModelWorkspaceManager
import dev.duoime.runtime.rime.RimeSafImporter
import dev.duoime.runtime.rime.SafDocumentNode
import dev.duoime.runtime.rime.SafTreeNodeSource
import java.io.BufferedInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.PushbackInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/**
 * Pure-JVM representation of a user-selected offline voice model or tokens file from SAF.
 */
public data class VoicePickedDocument(
    public val displayName: String,
    public val sizeBytes: Long = -1L,
    public val openStream: () -> InputStream?
)

/**
 * Pure framework-SAF (zero `androidx.documentfile`, zero storage permissions) importer streaming
 * user-selected `.zip` bundles, multi-file `.onnx` + `tokens.txt` pairs, or `DocumentsContract`
 * folder trees into Phase 1 offline voice model staging.
 */
public object VoiceModelSafImporter {
    public const val MAX_TREE_DEPTH: Int = 8
    public const val MAX_TREE_DIRS: Int = 128

    public val IMPORT_MIME_TYPES: List<String> = listOf(
        "application/zip",
        "application/x-zip-compressed",
        "application/octet-stream",
        "text/plain",
        "*/*"
    )

    public fun importMimeTypes(): Array<String> = IMPORT_MIME_TYPES.toTypedArray()

    @Suppress("TooGenericExceptionCaught")
    public fun stageDocumentUris(context: Context, uris: List<Uri>, stageDir: File): VoiceModelStagingResult {
        if (uris.isEmpty()) {
            return VoiceModelStagingResult.Failure(
                VoiceModelImportFailureReason.EMPTY_ARCHIVE,
                "No model files were selected"
            )
        }
        return try {
            val resolver = context.contentResolver
            val docs = uris.mapIndexed { idx, uri ->
                val meta = queryDocumentMeta(resolver, uri, fallbackName = "file_$idx")
                VoicePickedDocument(
                    displayName = meta.first,
                    sizeBytes = meta.second,
                    openStream = { resolver.openInputStream(uri) }
                )
            }
            stagePickedDocuments(docs, stageDir)
        } catch (err: Throwable) {
            VoiceModelStagingResult.Failure(
                VoiceModelImportFailureReason.IO_ERROR,
                err.message ?: err::class.simpleName.orEmpty()
            )
        }
    }

    @Suppress("TooGenericExceptionCaught")
    public fun stageTreeUri(context: Context, treeUri: Uri, stageDir: File): VoiceModelStagingResult = try {
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        if (rootDocId.isNullOrBlank()) {
            VoiceModelStagingResult.Failure(VoiceModelImportFailureReason.IO_ERROR, "Invalid SAF tree URI")
        } else {
            val source = AndroidVoiceSafTreeNodeSource(context.contentResolver, treeUri)
            stageTreeNodes(rootDocId, source, stageDir)
        }
    } catch (err: Throwable) {
        VoiceModelStagingResult.Failure(
            VoiceModelImportFailureReason.IO_ERROR,
            err.message ?: err::class.simpleName.orEmpty()
        )
    }

    @Suppress("TooGenericExceptionCaught")
    public fun stagePickedDocuments(
        documents: List<VoicePickedDocument>,
        stageDir: File,
        maxTotalImportBytes: Long = VoiceModelWorkspaceManager.MAX_TOTAL_IMPORT_BYTES
    ): VoiceModelStagingResult {
        if (documents.isEmpty()) {
            return VoiceModelStagingResult.Failure(
                VoiceModelImportFailureReason.EMPTY_ARCHIVE,
                "No model files were selected"
            )
        }
        if (documents.size == 1) {
            return stageSinglePickedDocument(documents.first(), stageDir, maxTotalImportBytes)
        }
        val entries = ArrayList<VoiceModelImportEntry>(documents.size)
        for (doc in documents) {
            val safeName = RimeSafImporter.validateSafDisplayName(doc.displayName)
                ?: return VoiceModelStagingResult.Failure(
                    VoiceModelImportFailureReason.UNSAFE_PATH,
                    "Unsafe document name: ${doc.displayName}"
                )
            entries.add(
                VoiceModelImportEntry(
                    relativePath = safeName,
                    sizeBytes = doc.sizeBytes,
                    openStream = {
                        doc.openStream() ?: throw IOException("Unable to open selected file: $safeName")
                    }
                )
            )
        }
        return VoiceModelWorkspaceManager.stageArchiveEntries(
            entries = entries.asSequence(),
            stageDir = stageDir,
            maxTotalImportBytes = maxTotalImportBytes
        )
    }

    @Suppress("TooGenericExceptionCaught")
    public fun stageZipStream(
        inputStream: InputStream,
        stageDir: File,
        maxTotalImportBytes: Long = VoiceModelWorkspaceManager.MAX_TOTAL_IMPORT_BYTES
    ): VoiceModelStagingResult = try {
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
                        VoiceModelImportEntry(
                            relativePath = normalizedName,
                            sizeBytes = entry.size,
                            openStream = { NonClosingInputStream(zis) }
                        )
                    )
                    zis.closeEntry()
                }
            }
            VoiceModelWorkspaceManager.stageArchiveEntries(
                entries = entries,
                stageDir = stageDir,
                maxTotalImportBytes = maxTotalImportBytes
            )
        }
    } catch (err: Throwable) {
        VoiceModelStagingResult.Failure(
            VoiceModelImportFailureReason.IO_ERROR,
            err.message ?: err::class.simpleName.orEmpty()
        )
    }

    public fun stageTreeNodes(
        rootDocumentId: String,
        source: SafTreeNodeSource,
        stageDir: File,
        maxTotalImportBytes: Long = VoiceModelWorkspaceManager.MAX_TOTAL_IMPORT_BYTES
    ): VoiceModelStagingResult {
        val collected = ArrayList<VoiceModelImportEntry>()
        val walkError = collectTreeEntries(rootDocumentId, source, collected)
        if (walkError != null) return walkError
        return VoiceModelWorkspaceManager.stageArchiveEntries(
            entries = collected.asSequence(),
            stageDir = stageDir,
            maxTotalImportBytes = maxTotalImportBytes
        )
    }

    @Suppress("TooGenericExceptionCaught")
    private fun stageSinglePickedDocument(
        doc: VoicePickedDocument,
        stageDir: File,
        maxTotalImportBytes: Long
    ): VoiceModelStagingResult = try {
        val stream = doc.openStream()
            ?: return VoiceModelStagingResult.Failure(
                VoiceModelImportFailureReason.IO_ERROR,
                "Unable to open selected file: ${doc.displayName}"
            )
        stream.use { raw ->
            stageOpenedSingleStream(raw, doc.displayName, stageDir, maxTotalImportBytes)
        }
    } catch (err: Throwable) {
        VoiceModelStagingResult.Failure(
            VoiceModelImportFailureReason.IO_ERROR,
            err.message ?: err::class.simpleName.orEmpty()
        )
    }

    private fun stageOpenedSingleStream(
        raw: InputStream,
        displayName: String,
        stageDir: File,
        maxTotalImportBytes: Long
    ): VoiceModelStagingResult {
        val pushback = PushbackInputStream(BufferedInputStream(raw), 4)
        val header = ByteArray(4)
        val read = readFullyUpTo(pushback, header)
        if (read <= 0) {
            return VoiceModelStagingResult.Failure(
                VoiceModelImportFailureReason.EMPTY_ARCHIVE,
                "Selected model file is empty"
            )
        }
        pushback.unread(header, 0, read)
        if (isZipMagic(header, read)) {
            return stageZipStream(pushback, stageDir, maxTotalImportBytes)
        }
        val missingReason = if (displayName.endsWith(".txt", ignoreCase = true)) {
            VoiceModelImportFailureReason.MISSING_MODEL
        } else {
            VoiceModelImportFailureReason.MISSING_TOKENS
        }
        return VoiceModelStagingResult.Failure(
            missingReason,
            "Select a .zip archive or select both model.onnx and tokens.txt together"
        )
    }

    private fun readFullyUpTo(input: InputStream, dest: ByteArray): Int {
        var total = 0
        while (total < dest.size) {
            val n = input.read(dest, total, dest.size - total)
            if (n < 0) break
            total += n
        }
        return total
    }

    private class VoiceTreeWalkState(
        val source: SafTreeNodeSource,
        val visitedDirs: MutableSet<String> = HashSet(),
        val stack: ArrayDeque<VoiceTreeFrame> = ArrayDeque(),
        val outEntries: MutableList<VoiceModelImportEntry> = ArrayList()
    )

    private data class VoiceTreeFrame(
        val documentId: String,
        val prefix: String,
        val depth: Int
    )

    private fun collectTreeEntries(
        rootDocumentId: String,
        source: SafTreeNodeSource,
        outEntries: MutableList<VoiceModelImportEntry>
    ): VoiceModelStagingResult.Failure? {
        val state = VoiceTreeWalkState(source = source, outEntries = outEntries)
        state.visitedDirs.add(rootDocumentId)
        state.stack.addLast(VoiceTreeFrame(documentId = rootDocumentId, prefix = "", depth = 0))

        while (state.stack.isNotEmpty()) {
            val frame = state.stack.removeLast()
            for (child in source.listChildren(frame.documentId)) {
                val failure = processTreeChild(child, frame, state)
                if (failure != null) return failure
            }
        }
        return null
    }

    private fun processTreeChild(
        child: SafDocumentNode,
        frame: VoiceTreeFrame,
        state: VoiceTreeWalkState
    ): VoiceModelStagingResult.Failure? {
        val safeName = RimeSafImporter.validateSafDisplayName(child.displayName)
            ?: return VoiceModelStagingResult.Failure(
                VoiceModelImportFailureReason.UNSAFE_PATH,
                "Unsafe document name: ${child.displayName}"
            )
        val relPath = if (frame.prefix.isEmpty()) safeName else "${frame.prefix}/$safeName"
        if (child.isDirectory) {
            if (VoiceModelWorkspaceManager.isIgnoredImportDirectory(safeName)) return null
            val nextDepth = frame.depth + 1
            if (nextDepth > MAX_TREE_DEPTH) {
                return VoiceModelStagingResult.Failure(
                    VoiceModelImportFailureReason.UNSAFE_PATH,
                    "Folder nesting exceeds maximum depth ($MAX_TREE_DEPTH): $relPath"
                )
            }
            if (state.visitedDirs.size >= MAX_TREE_DIRS) {
                return VoiceModelStagingResult.Failure(
                    VoiceModelImportFailureReason.TOO_MANY_FILES,
                    "Folder exceeds maximum of $MAX_TREE_DIRS subdirectories"
                )
            }
            if (state.visitedDirs.add(child.documentId)) {
                state.stack.addLast(VoiceTreeFrame(child.documentId, relPath, nextDepth))
            }
            return null
        }
        if (VoiceModelWorkspaceManager.isIgnoredImportFile(safeName)) return null
        if (state.outEntries.size >= VoiceModelWorkspaceManager.MAX_IMPORT_FILES) {
            return VoiceModelStagingResult.Failure(
                VoiceModelImportFailureReason.TOO_MANY_FILES,
                "Folder exceeds maximum of ${VoiceModelWorkspaceManager.MAX_IMPORT_FILES} files"
            )
        }
        val docId = child.documentId
        state.outEntries.add(
            VoiceModelImportEntry(
                relativePath = relPath,
                sizeBytes = child.sizeBytes,
                openStream = {
                    state.source.openStream(docId)
                        ?: throw IOException("Unable to open SAF document: $relPath")
                }
            )
        )
        return null
    }

    private fun queryDocumentMeta(resolver: ContentResolver, uri: Uri, fallbackName: String): Pair<String, Long> {
        val projection = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        resolver.query(uri, projection, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameCol = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndex(OpenableColumns.SIZE)
                val name = if (nameCol >= 0) cursor.getString(nameCol)?.takeIf { it.isNotBlank() } else null
                val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else -1L
                return (name ?: fallbackName) to size
            }
        }
        val lastSeg = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
        return (lastSeg ?: fallbackName) to -1L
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

    private class AndroidVoiceSafTreeNodeSource(
        private val contentResolver: ContentResolver,
        private val treeUri: Uri
    ) : SafTreeNodeSource {
        override fun listChildren(parentDocumentId: String): List<SafDocumentNode> {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocumentId)
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE
            )
            val result = ArrayList<SafDocumentNode>()
            contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                while (cursor.moveToNext()) {
                    val docId = if (idCol >= 0) cursor.getString(idCol).orEmpty() else ""
                    val name = if (nameCol >= 0) cursor.getString(nameCol).orEmpty() else ""
                    val mime = if (mimeCol >= 0) cursor.getString(mimeCol).orEmpty() else ""
                    val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else -1L
                    if (docId.isNotEmpty()) {
                        result.add(
                            SafDocumentNode(
                                documentId = docId,
                                displayName = name,
                                isDirectory = mime == DocumentsContract.Document.MIME_TYPE_DIR,
                                sizeBytes = size
                            )
                        )
                    }
                }
            }
            return result
        }

        override fun openStream(documentId: String): InputStream? {
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
            return contentResolver.openInputStream(docUri)
        }
    }
}
