// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.handwriting

import dev.duoime.core.model.catalog.HandwritingAdapterParams
import dev.duoime.core.model.catalog.InstalledModelManifest
import dev.duoime.core.model.catalog.ModelCapability
import dev.duoime.core.model.catalog.ModelCatalog
import dev.duoime.core.model.catalog.VersionedActiveModel
import dev.duoime.core.model.catalog.VersionedInstallOutcome
import dev.duoime.core.model.catalog.VersionedModelStore
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Single streamed entry supplied from a SAF `.zip` archive or single `.onnx` selection.
 */
public data class HandwritingImportEntry(
    public val relativePath: String,
    public val sizeBytes: Long = -1L,
    public val openStream: () -> InputStream
)

/**
 * Structured failure reasons for offline handwriting model SAF import and reset flows.
 */
public enum class HandwritingImportFailureReason {
    EMPTY_ARCHIVE,
    MISSING_MODEL,
    MISSING_DICTIONARY,
    INVALID_MODEL,
    INVALID_DICTIONARY,
    TOO_MANY_FILES,
    FILE_TOO_LARGE,
    TOTAL_SIZE_TOO_LARGE,
    UNSAFE_PATH,
    FORBIDDEN_FILE_TYPE,
    IO_ERROR,
    VALIDATION_FAILED
}

/**
 * Result of Phase 1 isolated staging before touching `filesDir/duoime/handwriting/user/`.
 */
public sealed interface HandwritingStagingResult {
    public data class Success(
        public val stagedDir: File,
        public val modelFile: File,
        public val dictFile: File,
        public val modelSizeBytes: Long,
        public val dictLineCount: Int
    ) : HandwritingStagingResult

    public data class Failure(
        public val reason: HandwritingImportFailureReason,
        public val detail: String
    ) : HandwritingStagingResult
}

/**
 * Result of a full staged atomic swap or reset-to-bundled workspace transaction.
 */
public sealed interface HandwritingImportResult {
    public data class Success(
        public val modelSizeBytes: Long,
        public val dictLineCount: Int
    ) : HandwritingImportResult

    public data class Failure(
        public val reason: HandwritingImportFailureReason,
        public val detail: String,
        public val rolledBack: Boolean
    ) : HandwritingImportResult
}

/**
 * Pure-JVM two-phase handwriting model workspace manager enforcing path-traversal checks,
 * file-type allow/deny guards, size caps, ONNX/dictionary sanity checks, atomic backup/swap
 * into `filesDir/duoime/handwriting/user/`, rollback on validation failure, and reset to bundled.
 */
public object HandwritingWorkspaceManager {
    public const val MAX_IMPORT_FILES: Int = 32
    public const val MAX_ONNX_FILE_BYTES: Long = 128L * 1024L * 1024L
    public const val MAX_DICT_FILE_BYTES: Long = 4L * 1024L * 1024L
    public const val MAX_TOTAL_IMPORT_BYTES: Long = 140L * 1024L * 1024L
    private const val MIN_ONNX_BYTES: Long = 64L
    private const val MIN_DICT_LINES: Int = 10
    private const val COPY_BUFFER_BYTES: Int = 16 * 1024

    private val IGNORED_DIR_SEGMENTS: Set<String> = setOf("__MACOSX", ".git", ".svn", ".hg")
    private val IGNORED_FILE_NAMES: Set<String> = setOf(".ds_store", "thumbs.db", "desktop.ini")
    private val FORBIDDEN_EXTENSIONS: Set<String> = setOf(
        "so", "a", "o", "dex", "odex", "vdex", "art", "apk", "jar", "class",
        "exe", "dll", "dylib", "sh", "bat", "cmd", "ps1", "elf", "com", "msi", "vbs", "js"
    )

    private val workspaceLock = Any()

    internal fun <T> withLock(block: () -> T): T = synchronized(workspaceLock, block)

    /**
     * Stages a sequence of archive entries (`.zip`) into [stageDir], locating the `.onnx` model
     * and dictionary (falling back to [fallbackDictFile] when the archive ships only `.onnx`).
     */
    public fun stageArchiveEntries(
        entries: Sequence<HandwritingImportEntry>,
        stageDir: File,
        fallbackDictFile: File? = null
    ): HandwritingStagingResult = stageArchiveEntries(
        entries = entries,
        stageDir = stageDir,
        fallbackDictFile = fallbackDictFile,
        maxTotalImportBytes = MAX_TOTAL_IMPORT_BYTES
    )

    /**
     * Stages a sequence of archive entries (`.zip`) into [stageDir] with a custom
     * [maxTotalImportBytes] cap across both accepted and skipped archive entries.
     */
    public fun stageArchiveEntries(
        entries: Sequence<HandwritingImportEntry>,
        stageDir: File,
        fallbackDictFile: File? = null,
        maxTotalImportBytes: Long
    ): HandwritingStagingResult {
        val initError = prepareEmptyStageDir(stageDir)
        if (initError != null) return initError

        val extractDir = File(stageDir, ".raw_extract").apply { mkdirs() }
        var scannedEntries = 0
        var acceptedFileCount = 0
        var totalBytes = 0L
        val buffer = ByteArray(COPY_BUFFER_BYTES)

        for (entry in entries) {
            if (scannedEntries >= MAX_IMPORT_FILES) {
                return HandwritingStagingResult.Failure(
                    HandwritingImportFailureReason.TOO_MANY_FILES,
                    "Archive exceeds maximum of $MAX_IMPORT_FILES entries"
                )
            }
            scannedEntries++

            val check = sanitizeRelativePath(entry.relativePath)
            if (check is PathCheck.Unsafe) {
                return HandwritingStagingResult.Failure(HandwritingImportFailureReason.UNSAFE_PATH, check.reason)
            }
            if (check is PathCheck.Skip) {
                val drained = drainSkippedEntryBounded(entry, totalBytes, maxTotalImportBytes, buffer)
                if (drained is CopyOutcome.Failure) {
                    return HandwritingStagingResult.Failure(drained.reason, drained.detail)
                }
                totalBytes += (drained as CopyOutcome.Copied).bytesWritten
                continue
            }
            val relPath = (check as PathCheck.Accept).relativePath

            val preflightError = validateEntryPreflight(relPath, entry.sizeBytes, totalBytes, maxTotalImportBytes)
            if (preflightError != null) return preflightError

            val maxForFile = resolveSingleFileLimit(relPath)
            val copied = copyEntryBounded(
                entry = entry,
                extractDir = extractDir,
                relPath = relPath,
                maxSingleBytes = maxForFile,
                currentTotalBytes = totalBytes,
                maxTotalImportBytes = maxTotalImportBytes,
                buffer = buffer
            )
            if (copied is CopyOutcome.Failure) {
                return HandwritingStagingResult.Failure(copied.reason, copied.detail)
            }
            acceptedFileCount++
            totalBytes += (copied as CopyOutcome.Copied).bytesWritten
        }

        if (acceptedFileCount == 0) {
            return HandwritingStagingResult.Failure(
                HandwritingImportFailureReason.EMPTY_ARCHIVE,
                "Archive contains no importable model files"
            )
        }
        return normalizeStagedFiles(extractDir, stageDir, fallbackDictFile)
    }

    /**
     * Stages a single standalone `.onnx` stream into [stageDir], pairing it with
     * [fallbackDictFile] (e.g. bundled `ppocrv5_dict.txt`).
     */
    @Suppress("TooGenericExceptionCaught")
    public fun stageSingleOnnxStream(
        inputStream: InputStream,
        stageDir: File,
        fallbackDictFile: File?
    ): HandwritingStagingResult {
        val initError = prepareEmptyStageDir(stageDir)
        if (initError != null) return initError

        if (fallbackDictFile == null || !fallbackDictFile.isFile) {
            return HandwritingStagingResult.Failure(
                HandwritingImportFailureReason.MISSING_DICTIONARY,
                "Importing a standalone .onnx requires an installed dictionary or a .zip bundle with ppocrv5_dict.txt"
            )
        }
        val stagedModel = File(stageDir, HandwritingEngineMetadata.MODEL_FILE_NAME)
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        val copied = try {
            stagedModel.outputStream().use { output ->
                streamWithBounds(
                    input = inputStream,
                    output = output,
                    label = stagedModel.name,
                    maxSingleBytes = MAX_ONNX_FILE_BYTES,
                    currentTotalBytes = 0L,
                    maxTotalImportBytes = MAX_TOTAL_IMPORT_BYTES,
                    buffer = buffer
                )
            }
        } catch (err: Throwable) {
            CopyOutcome.Failure(
                HandwritingImportFailureReason.IO_ERROR,
                err.message ?: err::class.simpleName.orEmpty()
            )
        }
        if (copied is CopyOutcome.Failure) {
            return HandwritingStagingResult.Failure(copied.reason, copied.detail)
        }
        val stagedDict = File(stageDir, HandwritingEngineMetadata.DICT_FILE_NAME)
        fallbackDictFile.copyTo(stagedDict, overwrite = true)
        return validateNormalizedStage(stageDir, stagedModel, stagedDict)
    }

    /**
     * Moves verified local files ([modelFile] + [dictFile], e.g. from the HTTPS downloader)
     * into [stageDir] and validates them prior to atomic versioned commit.
     */
    @Suppress("TooGenericExceptionCaught")
    public fun stageLocalModelFiles(modelFile: File, dictFile: File, stageDir: File): HandwritingStagingResult {
        val initError = prepareEmptyStageDir(stageDir)
        if (initError != null) return initError
        if (!modelFile.isFile) {
            return HandwritingStagingResult.Failure(
                HandwritingImportFailureReason.MISSING_MODEL,
                "Downloaded handwriting model file is missing"
            )
        }
        if (!dictFile.isFile) {
            return HandwritingStagingResult.Failure(
                HandwritingImportFailureReason.MISSING_DICTIONARY,
                "Downloaded handwriting dictionary file is missing"
            )
        }
        val modelLen = modelFile.length()
        val dictLen = dictFile.length()
        if (modelLen > MAX_ONNX_FILE_BYTES || dictLen > MAX_DICT_FILE_BYTES) {
            return HandwritingStagingResult.Failure(
                HandwritingImportFailureReason.FILE_TOO_LARGE,
                "Downloaded file exceeds size limit"
            )
        }
        if (modelLen + dictLen > MAX_TOTAL_IMPORT_BYTES) {
            return HandwritingStagingResult.Failure(
                HandwritingImportFailureReason.TOTAL_SIZE_TOO_LARGE,
                "Downloaded files exceed total size limit"
            )
        }
        val stagedModel = File(stageDir, HandwritingEngineMetadata.MODEL_FILE_NAME)
        val stagedDict = File(stageDir, HandwritingEngineMetadata.DICT_FILE_NAME)
        return try {
            movePath(modelFile, stagedModel)
            movePath(dictFile, stagedDict)
            validateNormalizedStage(stageDir, stagedModel, stagedDict)
        } catch (err: Throwable) {
            HandwritingStagingResult.Failure(
                HandwritingImportFailureReason.IO_ERROR,
                err.message ?: err::class.simpleName.orEmpty()
            )
        }
    }

    /**
     * Atomically swaps a validated [staged] directory into `workspaceRoot/models/<modelId>/<version>/`
     * + `active.json` (retaining `active + 1` versions), invokes [validator] in isolation BEFORE
     * mutating active state, and rolls back automatically if validation or swap fails.
     */
    @Suppress("TooGenericExceptionCaught", "LongParameterList")
    public fun commitVersionedModel(
        workspaceRoot: File,
        staged: HandwritingStagingResult.Success,
        modelId: String? = null,
        version: String? = null,
        displayName: String = ModelCatalog.PPOCRV5_HANDWRITING.displayName,
        licenseId: String = ModelCatalog.LICENSE_APACHE_2_0,
        validator: (modelFile: File, dictFile: File) -> String? = { _, _ -> null }
    ): HandwritingImportResult {
        val validationError = runCatching { validator(staged.modelFile, staged.dictFile) }.getOrElse { err ->
            err.message ?: err::class.simpleName.orEmpty()
        }
        if (validationError != null) {
            val hadPrevious = withLock {
                VersionedModelStore.resolveActive(
                    workspaceRoot,
                    ModelCapability.HANDWRITING
                ) is VersionedActiveModel.Ready
            }
            if (staged.stagedDir.exists()) {
                staged.stagedDir.deleteRecursively()
            }
            return HandwritingImportResult.Failure(
                reason = HandwritingImportFailureReason.VALIDATION_FAILED,
                detail = validationError,
                rolledBack = hadPrevious
            )
        }
        return withLock {
            try {
                val sha256 = VersionedModelStore.sha256Hex(staged.modelFile)
                val resolvedId = modelId ?: HandwritingEngineMetadata.CUSTOM_MODEL_ID
                val resolvedVersion = version ?: "custom-${sha256.take(VERSION_HASH_PREFIX_LEN)}"
                val manifest = InstalledModelManifest(
                    modelId = resolvedId,
                    version = resolvedVersion,
                    capability = ModelCapability.HANDWRITING,
                    adapterId = ModelCatalog.ADAPTER_HANDWRITING_PPOCRV5,
                    displayName = displayName,
                    licenseId = licenseId,
                    sha256 = sha256,
                    modelSizeBytes = staged.modelFile.length(),
                    installedAtEpochMs = System.currentTimeMillis(),
                    handwritingParams = HandwritingAdapterParams(
                        inputHeight = HandwritingEngineMetadata.INPUT_HEIGHT,
                        blankIndex = 0,
                        postSoftmax = true,
                        dictLineCount = staged.dictLineCount
                    )
                )
                when (val outcome = VersionedModelStore.installVersioned(workspaceRoot, staged.stagedDir, manifest)) {
                    is VersionedInstallOutcome.Success -> HandwritingImportResult.Success(
                        modelSizeBytes = manifest.modelSizeBytes,
                        dictLineCount = staged.dictLineCount
                    )
                    is VersionedInstallOutcome.Failure -> HandwritingImportResult.Failure(
                        reason = HandwritingImportFailureReason.IO_ERROR,
                        detail = outcome.detail,
                        rolledBack = outcome.rolledBack
                    )
                }
            } catch (err: Throwable) {
                HandwritingImportResult.Failure(
                    reason = HandwritingImportFailureReason.IO_ERROR,
                    detail = err.message ?: err::class.simpleName.orEmpty(),
                    rolledBack = false
                )
            } finally {
                if (staged.stagedDir.exists()) {
                    staged.stagedDir.deleteRecursively()
                }
            }
        }
    }

    /**
     * Atomically swaps a validated [staged] directory into the versioned workspace anchored at
     * [userModelDir]'s parent directory, migrating or removing any legacy `user/` folder cleanly.
     */
    public fun commitStagedModel(
        userModelDir: File,
        staged: HandwritingStagingResult.Success,
        validator: (modelFile: File, dictFile: File) -> String? = { _, _ -> null }
    ): HandwritingImportResult {
        val parent = userModelDir.parentFile
            ?: return HandwritingImportResult.Failure(
                HandwritingImportFailureReason.IO_ERROR,
                "Invalid user model directory",
                rolledBack = false
            )
        val result = commitVersionedModel(
            workspaceRoot = parent,
            staged = staged,
            validator = validator
        )
        if (result is HandwritingImportResult.Success && userModelDir.exists()) {
            withLock {
                if (userModelDir.exists()) {
                    userModelDir.deleteRecursively()
                }
            }
        }
        return result
    }

    /**
     * Switches `active.json` back to the retained previous handwriting version when present.
     */
    public fun rollbackToPrevious(workspaceRoot: File): Boolean = withLock {
        VersionedModelStore.rollbackToPrevious(
            workspaceRoot,
            ModelCapability.HANDWRITING
        ) is VersionedActiveModel.Ready
    }

    /**
     * Removes all versioned user handwriting models and any legacy `user/` folder so the engine
     * falls back cleanly to bundled assets (or reports [HandwritingStatus.MODEL_NOT_INSTALLED]).
     */
    @Suppress("TooGenericExceptionCaught")
    public fun resetUserModel(userModelDir: File): Boolean = withLock {
        try {
            val workspaceOk = userModelDir.parentFile?.let { VersionedModelStore.clearAll(it) } ?: true
            val legacyOk = if (userModelDir.exists()) userModelDir.deleteRecursively() else true
            workspaceOk && legacyOk
        } catch (_: Throwable) {
            false
        }
    }

    private const val VERSION_HASH_PREFIX_LEN: Int = 12

    private fun movePath(source: File, target: File) {
        try {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            return
        } catch (_: IOException) {
            // Fall back to rename / copy below.
        }
        if (source.renameTo(target)) return
        source.copyTo(target, overwrite = true)
        source.delete()
    }

    /**
     * Quick pure-JVM ONNX protobuf header sanity check rejecting empty files, HTML/JSON/ZIP/ELF,
     * and non-protobuf garbage before passing bytes into ONNX Runtime.
     */
    public fun isPlausibleOnnxFile(file: File): Boolean {
        if (!file.isFile || file.length() < MIN_ONNX_BYTES) return false
        val header = ByteArray(8)
        val read = file.inputStream().use { it.read(header) }
        if (read < 4) return false
        if (isDisallowedMagicHeader(header)) return false
        val first = header[0].toInt() and 0xFF
        val wireType = first and 0x07
        val fieldNumber = first ushr 3
        if (wireType !in setOf(0, 2) || fieldNumber !in 1..15) return false
        if (first == 0x08) {
            val irVersion = header[1].toInt() and 0xFF
            if (irVersion !in 1..32) return false
        }
        return true
    }

    private fun isDisallowedMagicHeader(header: ByteArray): Boolean {
        val b0 = header[0].toInt() and 0xFF
        val b1 = header[1].toInt() and 0xFF
        val b2 = header[2].toInt() and 0xFF
        val b3 = header[3].toInt() and 0xFF
        val isZip = b0 == 0x50 && b1 == 0x4B
        val isElf = b0 == 0x7F && b1 == 0x45 && b2 == 0x4C && b3 == 0x46
        val isTextTag = b0 == '<'.code || b0 == '{'.code || b0 == '['.code
        return isZip || isElf || isTextTag
    }

    private fun prepareEmptyStageDir(stageDir: File): HandwritingStagingResult.Failure? {
        if (stageDir.exists()) {
            stageDir.deleteRecursively()
        }
        return if (stageDir.mkdirs()) {
            null
        } else {
            HandwritingStagingResult.Failure(
                HandwritingImportFailureReason.IO_ERROR,
                "Failed to create handwriting staging directory"
            )
        }
    }

    private fun validateEntryPreflight(
        relPath: String,
        declaredSizeBytes: Long,
        currentTotalBytes: Long,
        maxTotalImportBytes: Long
    ): HandwritingStagingResult.Failure? {
        val forbiddenExt = findForbiddenExtension(relPath)
        if (forbiddenExt != null) {
            return HandwritingStagingResult.Failure(
                HandwritingImportFailureReason.FORBIDDEN_FILE_TYPE,
                "Disallowed file type '.$forbiddenExt': $relPath"
            )
        }
        val maxForFile = resolveSingleFileLimit(relPath)
        if (declaredSizeBytes > maxForFile) {
            return HandwritingStagingResult.Failure(
                HandwritingImportFailureReason.FILE_TOO_LARGE,
                "File exceeds size limit: $relPath"
            )
        }
        if (declaredSizeBytes > maxTotalImportBytes - currentTotalBytes) {
            return HandwritingStagingResult.Failure(
                HandwritingImportFailureReason.TOTAL_SIZE_TOO_LARGE,
                "Import exceeds total size limit"
            )
        }
        return null
    }

    private fun resolveSingleFileLimit(relPath: String): Long =
        if (relPath.endsWith(".onnx", ignoreCase = true)) MAX_ONNX_FILE_BYTES else MAX_DICT_FILE_BYTES

    private fun normalizeStagedFiles(
        extractDir: File,
        stageDir: File,
        fallbackDictFile: File?
    ): HandwritingStagingResult {
        val files = extractDir.walkTopDown().filter { it.isFile }.toList()
        val onnxCandidates = files.filter { it.name.endsWith(".onnx", ignoreCase = true) }
        val chosenOnnx = onnxCandidates.firstOrNull {
            it.name.equals(HandwritingEngineMetadata.MODEL_FILE_NAME, ignoreCase = true)
        } ?: onnxCandidates.maxByOrNull { it.length() }
            ?: return HandwritingStagingResult.Failure(
                HandwritingImportFailureReason.MISSING_MODEL,
                "Archive does not contain an .onnx handwriting model"
            )

        val dictCandidates = files.filter { it.name.endsWith(".txt", ignoreCase = true) }
        val chosenDict = dictCandidates.firstOrNull {
            it.name.equals(HandwritingEngineMetadata.DICT_FILE_NAME, ignoreCase = true)
        } ?: dictCandidates.firstOrNull {
            it.name.contains("dict", ignoreCase = true)
        } ?: dictCandidates.singleOrNull()
            ?: fallbackDictFile?.takeIf { it.isFile }
            ?: return HandwritingStagingResult.Failure(
                HandwritingImportFailureReason.MISSING_DICTIONARY,
                "Archive does not contain ppocrv5_dict.txt and no bundled dictionary is available"
            )

        val targetModel = File(stageDir, HandwritingEngineMetadata.MODEL_FILE_NAME)
        val targetDict = File(stageDir, HandwritingEngineMetadata.DICT_FILE_NAME)
        chosenOnnx.copyTo(targetModel, overwrite = true)
        chosenDict.copyTo(targetDict, overwrite = true)
        extractDir.deleteRecursively()
        return validateNormalizedStage(stageDir, targetModel, targetDict)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun validateNormalizedStage(stageDir: File, modelFile: File, dictFile: File): HandwritingStagingResult {
        if (!isPlausibleOnnxFile(modelFile)) {
            return HandwritingStagingResult.Failure(
                HandwritingImportFailureReason.INVALID_MODEL,
                "Selected file is not a valid ONNX model"
            )
        }
        val dict = try {
            PpOcrV5Dictionary.fromFile(dictFile)
        } catch (err: Throwable) {
            return HandwritingStagingResult.Failure(
                HandwritingImportFailureReason.INVALID_DICTIONARY,
                "Failed to parse dictionary: ${err.message ?: err::class.simpleName.orEmpty()}"
            )
        }
        if (dict.lineCount < MIN_DICT_LINES) {
            return HandwritingStagingResult.Failure(
                HandwritingImportFailureReason.INVALID_DICTIONARY,
                "Dictionary has too few entries (${dict.lineCount})"
            )
        }
        return HandwritingStagingResult.Success(
            stagedDir = stageDir,
            modelFile = modelFile,
            dictFile = dictFile,
            modelSizeBytes = modelFile.length(),
            dictLineCount = dict.lineCount
        )
    }

    private sealed interface PathCheck {
        data class Accept(val relativePath: String) : PathCheck

        data object Skip : PathCheck

        data class Unsafe(val reason: String) : PathCheck
    }

    private fun sanitizeRelativePath(rawPath: String): PathCheck {
        if (rawPath.isEmpty()) return PathCheck.Skip
        if (rawPath.indexOf('\u0000') >= 0 || rawPath.contains('\\')) {
            return PathCheck.Unsafe("Unsafe path separator or NUL byte: $rawPath")
        }
        if (rawPath.startsWith('/')) {
            return PathCheck.Unsafe("Absolute path is not allowed: $rawPath")
        }
        val isDirectory = rawPath.endsWith('/')
        val trimmed = if (isDirectory) rawPath.dropLast(1) else rawPath
        if (trimmed.isEmpty()) return PathCheck.Skip
        val segments = trimmed.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
            return PathCheck.Unsafe("Path traversal segment rejected: $rawPath")
        }
        if (segments.first().contains(':')) {
            return PathCheck.Unsafe("Drive prefix is not allowed: $rawPath")
        }
        if (isDirectory || isIgnoredImportPath(segments)) return PathCheck.Skip
        return PathCheck.Accept(segments.joinToString("/"))
    }

    private fun isIgnoredImportPath(segments: List<String>): Boolean {
        if (segments.any { it in IGNORED_DIR_SEGMENTS }) return true
        val fileName = segments.last()
        return fileName.lowercase() in IGNORED_FILE_NAMES || fileName.startsWith("._")
    }

    private fun findForbiddenExtension(relativePath: String): String? {
        val fileName = relativePath.substringAfterLast('/')
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot == fileName.lastIndex) return null
        val ext = fileName.substring(dot + 1).lowercase()
        return ext.takeIf { it in FORBIDDEN_EXTENSIONS }
    }

    private sealed interface CopyOutcome {
        data class Copied(val bytesWritten: Long) : CopyOutcome

        data class Failure(val reason: HandwritingImportFailureReason, val detail: String) : CopyOutcome
    }

    @Suppress("TooGenericExceptionCaught")
    private fun drainSkippedEntryBounded(
        entry: HandwritingImportEntry,
        currentTotalBytes: Long,
        maxTotalImportBytes: Long,
        buffer: ByteArray
    ): CopyOutcome {
        if (entry.sizeBytes > maxTotalImportBytes - currentTotalBytes) {
            return CopyOutcome.Failure(
                HandwritingImportFailureReason.TOTAL_SIZE_TOO_LARGE,
                "Import exceeds total size limit"
            )
        }
        return try {
            entry.openStream().use { input ->
                drainStreamBounded(input, currentTotalBytes, maxTotalImportBytes, buffer)
            }
        } catch (err: Throwable) {
            CopyOutcome.Failure(
                HandwritingImportFailureReason.IO_ERROR,
                "Failed reading ${entry.relativePath}: ${err.message ?: err::class.simpleName.orEmpty()}"
            )
        }
    }

    private fun drainStreamBounded(
        input: InputStream,
        currentTotalBytes: Long,
        maxTotalImportBytes: Long,
        buffer: ByteArray
    ): CopyOutcome {
        var drained = 0L
        val remaining = maxTotalImportBytes - currentTotalBytes
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            drained += read
            if (drained > remaining) {
                return CopyOutcome.Failure(
                    HandwritingImportFailureReason.TOTAL_SIZE_TOO_LARGE,
                    "Import exceeds total size limit"
                )
            }
        }
        return CopyOutcome.Copied(drained)
    }

    @Suppress("TooGenericExceptionCaught", "LongParameterList")
    private fun copyEntryBounded(
        entry: HandwritingImportEntry,
        extractDir: File,
        relPath: String,
        maxSingleBytes: Long,
        currentTotalBytes: Long,
        maxTotalImportBytes: Long,
        buffer: ByteArray
    ): CopyOutcome {
        val canonicalRoot = extractDir.canonicalFile
        val target = File(canonicalRoot, relPath).canonicalFile
        if (!target.path.startsWith(canonicalRoot.path + File.separator)) {
            return CopyOutcome.Failure(
                HandwritingImportFailureReason.UNSAFE_PATH,
                "Path escapes staging root: $relPath"
            )
        }
        target.parentFile?.mkdirs()
        return try {
            entry.openStream().use { input ->
                target.outputStream().use { output ->
                    streamWithBounds(
                        input = input,
                        output = output,
                        label = relPath,
                        maxSingleBytes = maxSingleBytes,
                        currentTotalBytes = currentTotalBytes,
                        maxTotalImportBytes = maxTotalImportBytes,
                        buffer = buffer
                    )
                }
            }
        } catch (err: Throwable) {
            CopyOutcome.Failure(
                HandwritingImportFailureReason.IO_ERROR,
                "Failed reading $relPath: ${err.message ?: err::class.simpleName.orEmpty()}"
            )
        }
    }

    @Suppress("LongParameterList")
    private fun streamWithBounds(
        input: InputStream,
        output: java.io.OutputStream,
        label: String,
        maxSingleBytes: Long,
        currentTotalBytes: Long,
        maxTotalImportBytes: Long,
        buffer: ByteArray
    ): CopyOutcome {
        var written = 0L
        val remaining = maxTotalImportBytes - currentTotalBytes
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            written += read
            if (written > maxSingleBytes) {
                return CopyOutcome.Failure(
                    HandwritingImportFailureReason.FILE_TOO_LARGE,
                    "File exceeds size limit while streaming: $label"
                )
            }
            if (written > remaining) {
                return CopyOutcome.Failure(
                    HandwritingImportFailureReason.TOTAL_SIZE_TOO_LARGE,
                    "Import exceeds total size limit"
                )
            }
            output.write(buffer, 0, read)
        }
        return CopyOutcome.Copied(written)
    }
}
