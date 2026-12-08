// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.rime

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import dev.duoime.engine.rime.RimeInstallationConfig
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Summary of peer `.userdb.txt` snapshots pulled from the shared SAF sync folder into local
 * staging prior to `librime` `sync_user_data()`.
 */
public data class RimeSyncPullSummary(
    public val peerCount: Int,
    public val fileCount: Int
)

/**
 * Summary of self `.userdb.txt` snapshots pushed from local staging back to the shared SAF sync
 * folder after `librime` `sync_user_data()`.
 */
public data class RimeSyncPushSummary(
    public val pushedCount: Int
)

/**
 * Pure-JVM validation and safety limits for standard Rime SAF sync folder mirroring
 * (`<sync_dir>/<installation_id>/<dict>.userdb.txt`).
 */
public object RimeSyncSafRules {
    public const val MAX_PEER_DIRS: Int = 64
    public const val MAX_FILES_PER_PEER: Int = 64
    public const val MAX_FILE_BYTES: Long = 64L * 1024L * 1024L
    public const val USERDB_SNAPSHOT_SUFFIX: String = ".userdb.txt"

    public fun isSafePeerDirName(rawName: String?): Boolean {
        val name = RimeSafImporter.validateSafDisplayName(rawName) ?: return false
        return !name.startsWith('.') && name.length <= RimeInstallationConfig.MAX_INSTALLATION_ID_LENGTH
    }

    public fun isSafeUserDictSnapshotName(rawName: String?): Boolean {
        val name = RimeSafImporter.validateSafDisplayName(rawName) ?: return false
        return name.length > USERDB_SNAPSHOT_SUFFIX.length &&
            name.lowercase().endsWith(USERDB_SNAPSHOT_SUFFIX)
    }

    public fun fallbackFolderLabel(rawTreeUri: String): String {
        val decoded = Uri.decode(rawTreeUri).trimEnd('/')
        val tail = decoded.substringAfterLast('/').substringAfterLast(':')
        return tail.trim().ifEmpty { "Rime Sync" }
    }
}

/**
 * Abstraction over Android Storage Access Framework (SAF) tree mirroring for standard Rime
 * `<sync_dir>/<installation_id>/<dict>.userdb.txt` sync folders. Pure-JVM implementations can be
 * injected in unit tests without Android `ContentResolver` or `DocumentsContract`.
 */
public interface RimeSyncSafMirror {
    public fun takePersistablePermission(treeUriString: String): Boolean

    public fun hasValidPermission(treeUriString: String): Boolean

    public fun releasePersistablePermission(treeUriString: String)

    public fun resolveDisplayName(treeUriString: String): String

    public fun hasNewerPeerSnapshot(treeUriString: String, selfInstallationId: String, sinceEpochMs: Long): Boolean

    public fun pullPeerSnapshots(
        treeUriString: String,
        selfInstallationId: String,
        stagingSyncDir: File
    ): RimeSyncPullSummary

    public fun pushSelfSnapshots(
        treeUriString: String,
        selfInstallationId: String,
        stagingSyncDir: File
    ): RimeSyncPushSummary
}

internal data class SafSyncNode(
    val documentId: String,
    val displayName: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val lastModifiedMs: Long
)

/**
 * Pure framework-SAF (`DocumentsContract`, zero extra dependencies) implementation of
 * [RimeSyncSafMirror]. Strictly reads and writes `*.userdb.txt` snapshots only, never schema YAML.
 */
public class AndroidRimeSyncSafMirror(
    private val appContext: Context
) : RimeSyncSafMirror {

    private val resolver: ContentResolver
        get() = appContext.contentResolver

    @Suppress("TooGenericExceptionCaught")
    override fun takePersistablePermission(treeUriString: String): Boolean {
        val uri = parseTreeUri(treeUriString) ?: return false
        return try {
            resolver.takePersistableUriPermission(uri, RW_PERMISSION_FLAGS)
            true
        } catch (_: Throwable) {
            false
        }
    }

    @Suppress("TooGenericExceptionCaught")
    override fun hasValidPermission(treeUriString: String): Boolean {
        val uri = parseTreeUri(treeUriString) ?: return false
        val hasGrant = try {
            resolver.persistedUriPermissions.any { perm ->
                perm.uri == uri && perm.isReadPermission && perm.isWritePermission
            }
        } catch (_: Throwable) {
            false
        }
        if (!hasGrant) return false
        return try {
            val rootDocId = DocumentsContract.getTreeDocumentId(uri)
            if (rootDocId.isNullOrBlank()) return false
            val rootUri = DocumentsContract.buildDocumentUriUsingTree(uri, rootDocId)
            resolver.query(rootUri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)
                ?.use { it.moveToFirst() } == true
        } catch (_: Throwable) {
            false
        }
    }

    @Suppress("TooGenericExceptionCaught")
    override fun releasePersistablePermission(treeUriString: String) {
        val uri = parseTreeUri(treeUriString) ?: return
        try {
            resolver.releasePersistableUriPermission(uri, RW_PERMISSION_FLAGS)
        } catch (_: Throwable) {
            // Ignore already-revoked URI grants.
        }
    }

    @Suppress("TooGenericExceptionCaught")
    override fun resolveDisplayName(treeUriString: String): String {
        val uri = parseTreeUri(treeUriString) ?: return RimeSyncSafRules.fallbackFolderLabel(treeUriString)
        return try {
            val rootDocId = DocumentsContract.getTreeDocumentId(uri)
            if (rootDocId.isNullOrBlank()) return RimeSyncSafRules.fallbackFolderLabel(treeUriString)
            val rootUri = DocumentsContract.buildDocumentUriUsingTree(uri, rootDocId)
            val queried = resolver.query(
                rootUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0)?.trim()?.takeIf { it.isNotEmpty() } else null
            }
            queried ?: RimeSyncSafRules.fallbackFolderLabel(treeUriString)
        } catch (_: Throwable) {
            RimeSyncSafRules.fallbackFolderLabel(treeUriString)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    override fun hasNewerPeerSnapshot(treeUriString: String, selfInstallationId: String, sinceEpochMs: Long): Boolean {
        val uri = parseTreeUri(treeUriString) ?: return false
        return try {
            val rootDocId = DocumentsContract.getTreeDocumentId(uri)
            if (rootDocId.isNullOrBlank()) return false
            val peerDirs = listPeerDirectories(uri, rootDocId, selfInstallationId)
            peerDirs.any { peer ->
                listUserDictSnapshots(uri, peer.documentId).any { snap ->
                    sinceEpochMs <= 0L || snap.lastModifiedMs <= 0L || snap.lastModifiedMs > sinceEpochMs
                }
            }
        } catch (_: Throwable) {
            false
        }
    }

    override fun pullPeerSnapshots(
        treeUriString: String,
        selfInstallationId: String,
        stagingSyncDir: File
    ): RimeSyncPullSummary {
        val uri = parseTreeUri(treeUriString) ?: throw IOException("Invalid Rime sync folder URI")
        val rootDocId = DocumentsContract.getTreeDocumentId(uri)
        if (rootDocId.isNullOrBlank()) throw IOException("Invalid Rime sync tree document ID")
        if (!stagingSyncDir.exists() && !stagingSyncDir.mkdirs()) {
            throw IOException("Failed to create Rime sync staging directory")
        }

        val peerDirs = listPeerDirectories(uri, rootDocId, selfInstallationId)
        val activePeerNames = HashSet<String>(peerDirs.size)
        var peerCount = 0
        var totalFiles = 0

        for (peer in peerDirs) {
            activePeerNames.add(peer.displayName)
            val pulledForPeer = pullSinglePeerDirectory(uri, peer, File(stagingSyncDir, peer.displayName))
            if (pulledForPeer > 0) {
                peerCount++
                totalFiles += pulledForPeer
            }
        }
        pruneStalePeerDirs(stagingSyncDir, activePeerNames, selfInstallationId)
        return RimeSyncPullSummary(peerCount = peerCount, fileCount = totalFiles)
    }

    override fun pushSelfSnapshots(
        treeUriString: String,
        selfInstallationId: String,
        stagingSyncDir: File
    ): RimeSyncPushSummary {
        val uri = parseTreeUri(treeUriString) ?: throw IOException("Invalid Rime sync folder URI")
        val rootDocId = DocumentsContract.getTreeDocumentId(uri)
        if (rootDocId.isNullOrBlank()) throw IOException("Invalid Rime sync tree document ID")

        val selfStageDir = File(stagingSyncDir, selfInstallationId)
        if (!selfStageDir.isDirectory) return RimeSyncPushSummary(pushedCount = 0)
        val localFiles = selfStageDir.listFiles()
            ?.asSequence()
            ?.filter { it.isFile && RimeSyncSafRules.isSafeUserDictSnapshotName(it.name) }
            ?.sortedBy { it.name }
            ?.take(RimeSyncSafRules.MAX_FILES_PER_PEER)
            ?.toList()
            .orEmpty()
        if (localFiles.isEmpty()) return RimeSyncPushSummary(pushedCount = 0)

        val selfDocId = findOrCreateSubdirectory(uri, rootDocId, selfInstallationId)
        val existingByName = listChildren(uri, selfDocId)
            .filter { !it.isDirectory }
            .associateBy { it.displayName }

        var pushed = 0
        for (file in localFiles) {
            pushSingleSnapshot(uri, selfDocId, existingByName[file.name]?.documentId, file)
            pushed++
        }
        return RimeSyncPushSummary(pushedCount = pushed)
    }

    private fun pullSinglePeerDirectory(treeUri: Uri, peer: SafSyncNode, targetDir: File): Int {
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            throw IOException("Failed to create staging peer directory: ${peer.displayName}")
        }
        val snapshots = listUserDictSnapshots(treeUri, peer.documentId)
        val activeFileNames = HashSet<String>(snapshots.size)
        for (snap in snapshots) {
            if (snap.sizeBytes > RimeSyncSafRules.MAX_FILE_BYTES) {
                throw IOException("Peer dictionary snapshot exceeds 64 MiB limit: ${snap.displayName}")
            }
            activeFileNames.add(snap.displayName)
            val dest = File(targetDir, snap.displayName)
            if (!isLocalSnapshotUpToDate(dest, snap)) {
                copySafDocumentBounded(treeUri, snap, dest)
            }
        }
        targetDir.listFiles()?.forEach { child ->
            if (child.name !in activeFileNames) {
                child.deleteRecursively()
            }
        }
        return snapshots.size
    }

    private fun isLocalSnapshotUpToDate(dest: File, snap: SafSyncNode): Boolean {
        if (!dest.isFile || snap.lastModifiedMs <= 0L) return false
        if (dest.lastModified() != snap.lastModifiedMs) return false
        return snap.sizeBytes < 0L || dest.length() == snap.sizeBytes
    }

    private fun copySafDocumentBounded(treeUri: Uri, snap: SafSyncNode, dest: File) {
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, snap.documentId)
        val tmp = File(dest.parentFile, ".${dest.name}.tmp")
        try {
            val input = resolver.openInputStream(docUri)
                ?: throw IOException("Unable to open peer snapshot: ${snap.displayName}")
            input.use { src ->
                tmp.outputStream().use { out ->
                    copyBounded(src, out, RimeSyncSafRules.MAX_FILE_BYTES, snap.displayName)
                }
            }
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            if (snap.lastModifiedMs > 0L) {
                dest.setLastModified(snap.lastModifiedMs)
            }
        } catch (err: IOException) {
            tmp.delete()
            throw err
        }
    }

    private fun pushSingleSnapshot(treeUri: Uri, selfDirDocId: String, existingDocId: String?, source: File) {
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, selfDirDocId)
        val tempName = ".${source.name}.${System.nanoTime()}.tmp"
        val tempUri = DocumentsContract.createDocument(resolver, parentUri, TEMP_MIME_TYPE, tempName)
            ?: throw IOException("Unable to create temporary SAF sync document: ${source.name}")
        try {
            writeSourceToSafUri(tempUri, source)
            publishTempSnapshot(treeUri, parentUri, tempUri, existingDocId, source)
        } catch (err: Throwable) {
            deleteSafDocumentQuietly(tempUri)
            throw err
        }
    }

    private fun writeSourceToSafUri(targetUri: Uri, source: File) {
        val out = openTruncatedOutputStream(targetUri)
            ?: throw IOException("Unable to open SAF output stream: ${source.name}")
        out.use { dst ->
            source.inputStream().use { src ->
                src.copyTo(dst, BUFFER_BYTES)
            }
            dst.flush()
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun publishTempSnapshot(treeUri: Uri, parentUri: Uri, tempUri: Uri, existingDocId: String?, source: File) {
        if (existingDocId == null) {
            val renamed = runCatching { DocumentsContract.renameDocument(resolver, tempUri, source.name) }.getOrNull()
            if (renamed != null) return
            val created = DocumentsContract.createDocument(resolver, parentUri, SNAPSHOT_MIME_TYPE, source.name)
                ?: throw IOException("Unable to create SAF sync document: ${source.name}")
            writeSourceToSafUri(created, source)
            deleteSafDocumentQuietly(tempUri)
            return
        }
        val existingUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, existingDocId)
        val backupName = ".${source.name}.${System.nanoTime()}.bak"
        val backupUri = runCatching { DocumentsContract.renameDocument(resolver, existingUri, backupName) }.getOrNull()
        if (backupUri == null) {
            // Provider does not support renameDocument; fall back to direct update after staging succeeded.
            writeSourceToSafUri(existingUri, source)
            deleteSafDocumentQuietly(tempUri)
            return
        }
        val published = runCatching { DocumentsContract.renameDocument(resolver, tempUri, source.name) }.getOrNull()
        if (published != null) {
            deleteSafDocumentQuietly(backupUri)
        } else {
            runCatching { DocumentsContract.renameDocument(resolver, backupUri, source.name) }
            throw IOException("Unable to publish SAF sync snapshot: ${source.name}")
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun deleteSafDocumentQuietly(uri: Uri) {
        try {
            DocumentsContract.deleteDocument(resolver, uri)
        } catch (_: Throwable) {
            // Best-effort cleanup of temporary SAF staging documents.
        }
    }

    private fun openTruncatedOutputStream(uri: Uri): OutputStream? = try {
        resolver.openOutputStream(uri, "wt")
    } catch (_: IllegalArgumentException) {
        resolver.openOutputStream(uri, "w")
    }

    private fun findOrCreateSubdirectory(treeUri: Uri, rootDocId: String, dirName: String): String {
        val existing = listChildren(treeUri, rootDocId)
            .firstOrNull { it.isDirectory && it.displayName == dirName }
        if (existing != null) return existing.documentId
        val rootUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
        val createdUri = DocumentsContract.createDocument(
            resolver,
            rootUri,
            DocumentsContract.Document.MIME_TYPE_DIR,
            dirName
        ) ?: throw IOException("Unable to create Rime sync subfolder: $dirName")
        return DocumentsContract.getDocumentId(createdUri)
    }

    private fun listPeerDirectories(treeUri: Uri, rootDocId: String, selfInstallationId: String): List<SafSyncNode> =
        listChildren(treeUri, rootDocId)
            .asSequence()
            .filter { node ->
                node.isDirectory &&
                    RimeSyncSafRules.isSafePeerDirName(node.displayName) &&
                    node.displayName != selfInstallationId
            }
            .sortedBy { it.displayName }
            .take(RimeSyncSafRules.MAX_PEER_DIRS)
            .toList()

    private fun listUserDictSnapshots(treeUri: Uri, parentDocId: String): List<SafSyncNode> =
        listChildren(treeUri, parentDocId)
            .asSequence()
            .filter { node ->
                !node.isDirectory && RimeSyncSafRules.isSafeUserDictSnapshotName(node.displayName)
            }
            .sortedBy { it.displayName }
            .take(RimeSyncSafRules.MAX_FILES_PER_PEER)
            .toList()

    private fun listChildren(treeUri: Uri, parentDocumentId: String): List<SafSyncNode> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocumentId)
        val result = ArrayList<SafSyncNode>()
        resolver.query(childrenUri, CHILD_PROJECTION, null, null, null)?.use { cursor ->
            val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            val modCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            while (cursor.moveToNext()) {
                val docId = if (idCol >= 0) cursor.getString(idCol).orEmpty() else ""
                val name = if (nameCol >= 0) cursor.getString(nameCol).orEmpty() else ""
                val mime = if (mimeCol >= 0) cursor.getString(mimeCol).orEmpty() else ""
                val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else -1L
                val modified = if (modCol >= 0 && !cursor.isNull(modCol)) cursor.getLong(modCol) else 0L
                if (docId.isNotEmpty()) {
                    result.add(
                        SafSyncNode(
                            documentId = docId,
                            displayName = name,
                            isDirectory = mime == DocumentsContract.Document.MIME_TYPE_DIR,
                            sizeBytes = size,
                            lastModifiedMs = modified
                        )
                    )
                }
            }
        }
        return result
    }

    private fun pruneStalePeerDirs(stagingSyncDir: File, activePeerNames: Set<String>, selfInstallationId: String) {
        stagingSyncDir.listFiles()?.forEach { child ->
            if (child.name != selfInstallationId && child.name !in activePeerNames) {
                child.deleteRecursively()
            }
        }
    }

    private fun copyBounded(src: InputStream, dst: OutputStream, maxBytes: Long, label: String) {
        val buffer = ByteArray(BUFFER_BYTES)
        var total = 0L
        while (true) {
            val read = src.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) {
                throw IOException("Peer dictionary snapshot exceeds 64 MiB limit: $label")
            }
            dst.write(buffer, 0, read)
        }
    }

    private fun parseTreeUri(raw: String): Uri? = raw.trim().takeIf { it.isNotEmpty() }?.let {
        runCatching { Uri.parse(it) }.getOrNull()
    }

    private companion object {
        const val RW_PERMISSION_FLAGS: Int =
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        const val SNAPSHOT_MIME_TYPE: String = "text/plain"
        const val TEMP_MIME_TYPE: String = "application/octet-stream"
        const val BUFFER_BYTES: Int = 64 * 1024

        val CHILD_PROJECTION: Array<String> = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
    }
}
