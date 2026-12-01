// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.voice.offline

import dev.duoime.core.model.catalog.InstalledModelManifest
import dev.duoime.core.model.catalog.ModelCapability
import dev.duoime.core.model.catalog.ModelCatalog
import dev.duoime.core.model.catalog.VersionedActiveModel
import dev.duoime.core.model.catalog.VersionedInstallOutcome
import dev.duoime.core.model.catalog.VersionedModelStore
import dev.duoime.core.model.catalog.VoiceAdapterParams
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Single streamed entry supplied from a SAF `.zip` archive, SAF folder tree, or multi-file pick.
 */
public data class VoiceModelImportEntry(
    public val relativePath: String,
    public val sizeBytes: Long = -1L,
    public val openStream: () -> InputStream
)

/**
 * Structured failure reasons for offline voice ASR model SAF import and removal flows.
 */
public enum class VoiceModelImportFailureReason {
    EMPTY_ARCHIVE,
    MISSING_MODEL,
    MISSING_TOKENS,
    INVALID_MODEL,
    INVALID_TOKENS,
    TOO_MANY_FILES,
    FILE_TOO_LARGE,
    TOTAL_SIZE_TOO_LARGE,
    UNSAFE_PATH,
    FORBIDDEN_FILE_TYPE,
    IO_ERROR,
    VALIDATION_FAILED
}

/**
 * Result of Phase 1 isolated staging before touching `filesDir/duoime/voice/user/`.
 */
public sealed interface VoiceModelStagingResult {
    public data class Success(
        public val stagedDir: File,
        public val modelFile: File,
        public val tokensFile: File,
        public val modelSizeBytes: Long,
        public val vocabSize: Int
    ) : VoiceModelStagingResult

    public data class Failure(
        public val reason: VoiceModelImportFailureReason,
        public val detail: String
    ) : VoiceModelStagingResult
}

/**
 * Result of ORT contract & smoke-probe validation run prior to finalizing an atomic model swap.
 */
public sealed interface VoiceModelValidationResult {
    public data class Valid(public val manifest: VoiceModelManifest) : VoiceModelValidationResult

    public data class Invalid(public val detail: String) : VoiceModelValidationResult
}

/**
 * Result of a full staged atomic swap transaction into `filesDir/duoime/voice/user/`.
 */
public sealed interface VoiceModelImportResult {
    public data class Success(public val manifest: VoiceModelManifest) : VoiceModelImportResult

    public data class Failure(
        public val reason: VoiceModelImportFailureReason,
        public val detail: String,
        public val rolledBack: Boolean
    ) : VoiceModelImportResult
}

/**
 * Pure-JVM two-phase offline voice ASR model workspace manager enforcing path-traversal checks,
 * file-type allow/deny guards, size caps (`320 MiB` `.onnx` / `350 MiB` total), bounded skipped
 * entry draining, ONNX protobuf + `tokens.txt` sanity checks, atomic backup/swap into
 * `filesDir/duoime/voice/user/`, `manifest.json` persistence, rollback on validation failure,
 * and clean removal.
 */
public object VoiceModelWorkspaceManager {
    public const val MAX_IMPORT_FILES: Int = 32
    public const val MAX_ONNX_FILE_BYTES: Long = 320L * 1024L * 1024L
    public const val MAX_TOKENS_FILE_BYTES: Long = 8L * 1024L * 1024L
    public const val MAX_TOTAL_IMPORT_BYTES: Long = 350L * 1024L * 1024L
    private const val MIN_ONNX_BYTES: Long = 64L
    private const val COPY_BUFFER_BYTES: Int = 32 * 1024

    private val IGNORED_DIR_SEGMENTS: Set<String> = setOf("__MACOSX", ".git", ".svn", ".hg")
    private val IGNORED_FILE_NAMES: Set<String> = setOf(".ds_store", "thumbs.db", "desktop.ini")
    private val FORBIDDEN_EXTENSIONS: Set<String> = setOf(
        "so", "a", "o", "dex", "odex", "vdex", "art", "apk", "jar", "class",
        "exe", "dll", "dylib", "sh", "bat", "cmd", "ps1", "elf", "com", "msi", "vbs", "js"
    )

    private val workspaceLock = Any()

    internal fun <T> withLock(block: () -> T): T = synchronized(workspaceLock, block)

    public fun isIgnoredImportDirectory(dirName: String): Boolean = dirName in IGNORED_DIR_SEGMENTS

    public fun isIgnoredImportFile(fileName: String): Boolean =
        fileName.lowercase() in IGNORED_FILE_NAMES || fileName.startsWith("._")

    /**
     * Stages a sequence of archive or folder entries into [stageDir], locating both the `.onnx`
     * ASR model and `tokens.txt` vocabulary under [maxTotalImportBytes] (covering accepted and
     * skipped entries alike).
     */
    public fun stageArchiveEntries(
        entries: Sequence<VoiceModelImportEntry>,
        stageDir: File,
        maxTotalImportBytes: Long = MAX_TOTAL_IMPORT_BYTES
    ): VoiceModelStagingResult {
        val initError = prepareEmptyStageDir(stageDir)
        if (initError != null) return initError

        val extractDir = File(stageDir, ".raw_extract").apply { mkdirs() }
        val budget = StagingBudget(maxTotalImportBytes = maxTotalImportBytes, buffer = ByteArray(COPY_BUFFER_BYTES))

        for (entry in entries) {
            val failure = processArchiveEntry(entry, extractDir, budget)
            if (failure != null) return failure
        }

        if (budget.acceptedFiles == 0) {
            return VoiceModelStagingResult.Failure(
                VoiceModelImportFailureReason.EMPTY_ARCHIVE,
                "Import contains no usable voice model files"
            )
        }
        return normalizeStagedFiles(extractDir, stageDir)
    }

    /**
     * Stages a directly selected pair of streams (`.onnx` model + `tokens.txt`) into [stageDir].
     */
    @Suppress("TooGenericExceptionCaught")
    public fun stageModelAndTokensStreams(
        modelStream: InputStream,
        tokensStream: InputStream,
        stageDir: File,
        maxTotalImportBytes: Long = MAX_TOTAL_IMPORT_BYTES
    ): VoiceModelStagingResult {
        val initError = prepareEmptyStageDir(stageDir)
        if (initError != null) return initError

        val buffer = ByteArray(COPY_BUFFER_BYTES)
        val stagedModel = File(stageDir, VoiceOfflineEngineMetadata.MODEL_FILE_NAME)
        val modelOutcome = copyStreamToFileBounded(
            input = modelStream,
            target = stagedModel,
            limits = StreamBounds(
                label = stagedModel.name,
                maxSingleBytes = MAX_ONNX_FILE_BYTES,
                currentTotalBytes = 0L,
                maxTotalImportBytes = maxTotalImportBytes
            ),
            buffer = buffer
        )
        if (modelOutcome is CopyOutcome.Failure) {
            return VoiceModelStagingResult.Failure(modelOutcome.reason, modelOutcome.detail)
        }
        val modelBytes = (modelOutcome as CopyOutcome.Copied).bytesWritten

        val stagedTokens = File(stageDir, VoiceOfflineEngineMetadata.TOKENS_FILE_NAME)
        val tokensOutcome = copyStreamToFileBounded(
            input = tokensStream,
            target = stagedTokens,
            limits = StreamBounds(
                label = stagedTokens.name,
                maxSingleBytes = MAX_TOKENS_FILE_BYTES,
                currentTotalBytes = modelBytes,
                maxTotalImportBytes = maxTotalImportBytes
            ),
            buffer = buffer
        )
        if (tokensOutcome is CopyOutcome.Failure) {
            return VoiceModelStagingResult.Failure(tokensOutcome.reason, tokensOutcome.detail)
        }
        return validateNormalizedStage(stageDir, stagedModel, stagedTokens)
    }

    /**
     * Moves a verified local pair ([modelFile] + [tokensFile], e.g. from the HTTPS downloader)
     * into [stageDir] with O(1) same-filesystem moves and validates them prior to atomic commit.
     */
    @Suppress("TooGenericExceptionCaught")
    public fun stageLocalModelFiles(modelFile: File, tokensFile: File, stageDir: File): VoiceModelStagingResult {
        val initError = prepareEmptyStageDir(stageDir)
        if (initError != null) return initError
        if (!modelFile.isFile) {
            return VoiceModelStagingResult.Failure(
                VoiceModelImportFailureReason.MISSING_MODEL,
                "Downloaded model file is missing"
            )
        }
        if (!tokensFile.isFile) {
            return VoiceModelStagingResult.Failure(
                VoiceModelImportFailureReason.MISSING_TOKENS,
                "Downloaded tokens.txt file is missing"
            )
        }
        val modelLen = modelFile.length()
        val tokensLen = tokensFile.length()
        if (modelLen > MAX_ONNX_FILE_BYTES || tokensLen > MAX_TOKENS_FILE_BYTES) {
            return VoiceModelStagingResult.Failure(
                VoiceModelImportFailureReason.FILE_TOO_LARGE,
                "Downloaded file exceeds size limit"
            )
        }
        if (modelLen + tokensLen > MAX_TOTAL_IMPORT_BYTES) {
            return VoiceModelStagingResult.Failure(
                VoiceModelImportFailureReason.TOTAL_SIZE_TOO_LARGE,
                "Downloaded files exceed total size limit"
            )
        }
        val stagedModel = File(stageDir, VoiceOfflineEngineMetadata.MODEL_FILE_NAME)
        val stagedTokens = File(stageDir, VoiceOfflineEngineMetadata.TOKENS_FILE_NAME)
        return try {
            movePath(modelFile, stagedModel)
            movePath(tokensFile, stagedTokens)
            validateNormalizedStage(stageDir, stagedModel, stagedTokens)
        } catch (err: Throwable) {
            VoiceModelStagingResult.Failure(
                VoiceModelImportFailureReason.IO_ERROR,
                err.message ?: err::class.simpleName.orEmpty()
            )
        }
    }

    /**
     * Validates [staged] in isolation via [validator] BEFORE acquiring [workspaceLock] or touching
     * active versioned state, persists canonical `manifest.json`, and atomically promotes it into
     * `workspaceRoot/models/<modelId>/<version>/` + `active.json` (`active + 1` retention).
     */
    @Suppress("TooGenericExceptionCaught", "LongParameterList")
    public fun commitVersionedModel(
        workspaceRoot: File,
        staged: VoiceModelStagingResult.Success,
        modelId: String? = null,
        version: String? = null,
        validator: (modelFile: File, tokensFile: File) -> VoiceModelValidationResult
    ): VoiceModelImportResult {
        return try {
            val validation = try {
                validator(staged.modelFile, staged.tokensFile)
            } catch (err: Throwable) {
                VoiceModelValidationResult.Invalid(err.message ?: err::class.simpleName.orEmpty())
            }
            if (validation is VoiceModelValidationResult.Invalid) {
                val preservedExisting = withLock {
                    VersionedModelStore.resolveActive(
                        workspaceRoot,
                        ModelCapability.VOICE_OFFLINE
                    ) is VersionedActiveModel.Ready
                }
                return VoiceModelImportResult.Failure(
                    reason = VoiceModelImportFailureReason.VALIDATION_FAILED,
                    detail = validation.detail,
                    rolledBack = preservedExisting
                )
            }
            val manifest = (validation as VoiceModelValidationResult.Valid).manifest
            val sha256 = VersionedModelStore.sha256Hex(staged.modelFile)
            val resolvedId = modelId ?: defaultModelIdFor(manifest.architecture)
            val resolvedVersion = version ?: "custom-${sha256.take(VERSION_HASH_PREFIX_LEN)}"
            val adapterId = adapterIdFor(manifest.architecture)
            val canonical = InstalledModelManifest(
                modelId = resolvedId,
                version = resolvedVersion,
                capability = ModelCapability.VOICE_OFFLINE,
                adapterId = adapterId,
                displayName = manifest.displayName,
                licenseId = manifest.licenseId.wireKey,
                sha256 = sha256,
                modelSizeBytes = manifest.modelSizeBytes,
                installedAtEpochMs = manifest.installedAtEpochMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
                voiceParams = VoiceAdapterParams(
                    melBins = KaldiFbankExtractor.DEFAULT_NUM_MEL_BINS,
                    lfrWindowSize = LfrCmvnProcessor.DEFAULT_LFR_WINDOW_SIZE,
                    lfrWindowShift = LfrCmvnProcessor.DEFAULT_LFR_WINDOW_SHIFT,
                    vocabSize = manifest.vocabSize,
                    hasCmvn = true
                )
            )
            withLock {
                when (val outcome = VersionedModelStore.installVersioned(workspaceRoot, staged.stagedDir, canonical)) {
                    is VersionedInstallOutcome.Success -> VoiceModelImportResult.Success(manifest)
                    is VersionedInstallOutcome.Failure -> VoiceModelImportResult.Failure(
                        reason = VoiceModelImportFailureReason.IO_ERROR,
                        detail = outcome.detail,
                        rolledBack = outcome.rolledBack
                    )
                }
            }
        } catch (err: Throwable) {
            val preserved = withLock {
                VersionedModelStore.resolveActive(
                    workspaceRoot,
                    ModelCapability.VOICE_OFFLINE
                ) is VersionedActiveModel.Ready
            }
            VoiceModelImportResult.Failure(
                reason = VoiceModelImportFailureReason.IO_ERROR,
                detail = err.message ?: err::class.simpleName.orEmpty(),
                rolledBack = preserved
            )
        } finally {
            if (staged.stagedDir.exists()) {
                staged.stagedDir.deleteRecursively()
            }
        }
    }

    /**
     * Validates [staged] in isolation via [validator] BEFORE acquiring [workspaceLock], then commits
     * into the versioned workspace anchored at [userModelDir]'s parent directory.
     */
    @Suppress("TooGenericExceptionCaught")
    public fun commitStagedModel(
        userModelDir: File,
        staged: VoiceModelStagingResult.Success,
        validator: (modelFile: File, tokensFile: File) -> VoiceModelValidationResult
    ): VoiceModelImportResult {
        val parent = userModelDir.parentFile
            ?: return VoiceModelImportResult.Failure(
                VoiceModelImportFailureReason.IO_ERROR,
                "Invalid voice model directory",
                rolledBack = false
            )
        val result = commitVersionedModel(
            workspaceRoot = parent,
            staged = staged,
            validator = validator
        )
        if (result is VoiceModelImportResult.Success && userModelDir.exists()) {
            withLock {
                if (userModelDir.exists()) {
                    userModelDir.deleteRecursively()
                }
            }
        }
        return result
    }

    public fun rollbackToPrevious(workspaceRoot: File): Boolean = withLock {
        VersionedModelStore.rollbackToPrevious(
            workspaceRoot,
            ModelCapability.VOICE_OFFLINE
        ) is VersionedActiveModel.Ready
    }

    private const val VERSION_HASH_PREFIX_LEN: Int = 12

    private fun defaultModelIdFor(architecture: VoiceModelArchitecture): String = when (architecture) {
        VoiceModelArchitecture.SENSE_VOICE_CTC -> ModelCatalog.SENSE_VOICE_SMALL.modelId
        VoiceModelArchitecture.PARAFORMER -> ModelCatalog.PARAFORMER_ZH.modelId
    }

    private fun adapterIdFor(architecture: VoiceModelArchitecture): String = when (architecture) {
        VoiceModelArchitecture.SENSE_VOICE_CTC -> ModelCatalog.ADAPTER_VOICE_SENSEVOICE_CTC
        VoiceModelArchitecture.PARAFORMER -> ModelCatalog.ADAPTER_VOICE_PARAFORMER
    }

    @Suppress("TooGenericExceptionCaught")
    internal fun swapValidatedStageLocked(
        parent: File,
        userModelDir: File,
        stagedDir: File,
        manifest: VoiceModelManifest,
        mover: (File, File) -> Unit = ::movePath
    ): VoiceModelImportResult = withLock {
        parent.mkdirs()
        val backupDir = File(parent, ".voice_backup_${System.nanoTime()}")
        val hadPrevious = userModelDir.exists()
        var backupCompleted = false
        try {
            if (hadPrevious) {
                mover(userModelDir, backupDir)
                backupCompleted = true
            }
            mover(stagedDir, userModelDir)
            if (backupDir.exists()) {
                backupDir.deleteRecursively()
            }
            VoiceModelImportResult.Success(manifest)
        } catch (err: Throwable) {
            val rolledBack = rollbackUserDir(
                userModelDir = userModelDir,
                backupDir = backupDir,
                hadPrevious = hadPrevious,
                backupCompleted = backupCompleted,
                mover = mover
            )
            VoiceModelImportResult.Failure(
                reason = VoiceModelImportFailureReason.IO_ERROR,
                detail = err.message ?: err::class.simpleName.orEmpty(),
                rolledBack = rolledBack
            )
        }
    }

    /**
     * Removes all versioned user offline voice models and any legacy `user/` directory.
     */
    @Suppress("TooGenericExceptionCaught")
    public fun removeUserModel(userModelDir: File): Boolean = withLock {
        try {
            val workspaceOk = userModelDir.parentFile?.let { VersionedModelStore.clearAll(it) } ?: true
            val legacyOk = if (userModelDir.exists()) userModelDir.deleteRecursively() else true
            workspaceOk && legacyOk
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Quick pure-JVM ONNX protobuf header sanity check rejecting empty files, HTML/JSON/ZIP/ELF,
     * and non-protobuf garbage before passing bytes into ONNX Runtime.
     */
    public fun isPlausibleOnnxFile(file: File): Boolean {
        if (!file.isFile || file.length() < MIN_ONNX_BYTES) return false
        val header = ByteArray(8)
        val read = file.inputStream().use { it.read(header) }
        if (read < 4 || isDisallowedMagicHeader(header)) return false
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

    private fun processArchiveEntry(
        entry: VoiceModelImportEntry,
        extractDir: File,
        budget: StagingBudget
    ): VoiceModelStagingResult.Failure? {
        if (budget.scannedEntries >= MAX_IMPORT_FILES) {
            return VoiceModelStagingResult.Failure(
                VoiceModelImportFailureReason.TOO_MANY_FILES,
                "Import exceeds maximum of $MAX_IMPORT_FILES entries"
            )
        }
        budget.scannedEntries++

        return when (val check = sanitizeRelativePath(entry.relativePath)) {
            is PathCheck.Unsafe -> VoiceModelStagingResult.Failure(
                VoiceModelImportFailureReason.UNSAFE_PATH,
                check.reason
            )
            PathCheck.Skip -> handleSkippedEntry(entry, budget)
            is PathCheck.Accept -> handleAcceptedEntry(entry, check.relativePath, extractDir, budget)
        }
    }

    private fun handleSkippedEntry(
        entry: VoiceModelImportEntry,
        budget: StagingBudget
    ): VoiceModelStagingResult.Failure? {
        val drained = drainSkippedEntryBounded(entry, budget)
        return when (drained) {
            is CopyOutcome.Failure -> VoiceModelStagingResult.Failure(drained.reason, drained.detail)
            is CopyOutcome.Copied -> {
                budget.totalBytes += drained.bytesWritten
                null
            }
        }
    }

    private fun handleAcceptedEntry(
        entry: VoiceModelImportEntry,
        relPath: String,
        extractDir: File,
        budget: StagingBudget
    ): VoiceModelStagingResult.Failure? {
        val preflightError = validateEntryPreflight(relPath, entry.sizeBytes, budget)
        if (preflightError != null) return preflightError

        val copied = copyEntryBounded(entry, extractDir, relPath, budget)
        return when (copied) {
            is CopyOutcome.Failure -> VoiceModelStagingResult.Failure(copied.reason, copied.detail)
            is CopyOutcome.Copied -> {
                budget.acceptedFiles++
                budget.totalBytes += copied.bytesWritten
                null
            }
        }
    }

    private fun validateEntryPreflight(
        relPath: String,
        declaredSizeBytes: Long,
        budget: StagingBudget
    ): VoiceModelStagingResult.Failure? {
        val forbiddenExt = findForbiddenExtension(relPath)
        if (forbiddenExt != null) {
            return VoiceModelStagingResult.Failure(
                VoiceModelImportFailureReason.FORBIDDEN_FILE_TYPE,
                "Disallowed file type '.$forbiddenExt': $relPath"
            )
        }
        val maxForFile = resolveSingleFileLimit(relPath)
        if (declaredSizeBytes > maxForFile) {
            return VoiceModelStagingResult.Failure(
                VoiceModelImportFailureReason.FILE_TOO_LARGE,
                "File exceeds size limit: $relPath"
            )
        }
        if (declaredSizeBytes > budget.remainingBytes) {
            return VoiceModelStagingResult.Failure(
                VoiceModelImportFailureReason.TOTAL_SIZE_TOO_LARGE,
                "Import exceeds total size limit"
            )
        }
        return null
    }

    private fun normalizeStagedFiles(extractDir: File, stageDir: File): VoiceModelStagingResult {
        val files = extractDir.walkTopDown().filter { it.isFile }.toList()
        val chosenOnnx = selectPreferredOnnx(files)
            ?: return VoiceModelStagingResult.Failure(
                VoiceModelImportFailureReason.MISSING_MODEL,
                "Import does not contain an .onnx voice model"
            )
        val chosenTokens = selectPreferredTokens(files)
            ?: return VoiceModelStagingResult.Failure(
                VoiceModelImportFailureReason.MISSING_TOKENS,
                "Import does not contain tokens.txt"
            )

        val targetModel = File(stageDir, VoiceOfflineEngineMetadata.MODEL_FILE_NAME)
        val targetTokens = File(stageDir, VoiceOfflineEngineMetadata.TOKENS_FILE_NAME)
        movePath(chosenOnnx, targetModel)
        movePath(chosenTokens, targetTokens)
        extractDir.deleteRecursively()
        return validateNormalizedStage(stageDir, targetModel, targetTokens)
    }

    private fun selectPreferredOnnx(files: List<File>): File? {
        val candidates = files.filter { it.name.endsWith(".onnx", ignoreCase = true) }
        return candidates.firstOrNull { it.name.equals("model.int8.onnx", ignoreCase = true) }
            ?: candidates.firstOrNull { it.name.equals(VoiceOfflineEngineMetadata.MODEL_FILE_NAME, ignoreCase = true) }
            ?: candidates.maxByOrNull { it.length() }
    }

    private fun selectPreferredTokens(files: List<File>): File? {
        val candidates = files.filter { it.name.endsWith(".txt", ignoreCase = true) }
        return candidates.firstOrNull {
            it.name.equals(VoiceOfflineEngineMetadata.TOKENS_FILE_NAME, ignoreCase = true)
        } ?: candidates.firstOrNull {
            it.name.contains("token", ignoreCase = true)
        } ?: candidates.singleOrNull()
    }

    @Suppress("TooGenericExceptionCaught")
    private fun validateNormalizedStage(stageDir: File, modelFile: File, tokensFile: File): VoiceModelStagingResult {
        if (!isPlausibleOnnxFile(modelFile)) {
            return VoiceModelStagingResult.Failure(
                VoiceModelImportFailureReason.INVALID_MODEL,
                "Selected file is not a valid ONNX model"
            )
        }
        val tokens = try {
            VoiceTokens.fromFile(tokensFile)
        } catch (err: Throwable) {
            return VoiceModelStagingResult.Failure(
                VoiceModelImportFailureReason.INVALID_TOKENS,
                "Failed to parse tokens.txt: ${err.message ?: err::class.simpleName.orEmpty()}"
            )
        }
        if (tokens.size < VoiceTokens.MIN_TOKEN_COUNT) {
            return VoiceModelStagingResult.Failure(
                VoiceModelImportFailureReason.INVALID_TOKENS,
                "tokens.txt contains too few entries (${tokens.size})"
            )
        }
        return VoiceModelStagingResult.Success(
            stagedDir = stageDir,
            modelFile = modelFile,
            tokensFile = tokensFile,
            modelSizeBytes = modelFile.length(),
            vocabSize = tokens.size
        )
    }

    private fun resolveSingleFileLimit(relPath: String): Long =
        if (relPath.endsWith(".onnx", ignoreCase = true)) MAX_ONNX_FILE_BYTES else MAX_TOKENS_FILE_BYTES

    private fun findForbiddenExtension(relativePath: String): String? {
        val fileName = relativePath.substringAfterLast('/')
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot == fileName.lastIndex) return null
        val ext = fileName.substring(dot + 1).lowercase()
        return ext.takeIf { it in FORBIDDEN_EXTENSIONS }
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
        val ignored = isDirectory ||
            segments.any(::isIgnoredImportDirectory) ||
            isIgnoredImportFile(segments.last())
        return if (ignored) PathCheck.Skip else PathCheck.Accept(segments.joinToString("/"))
    }

    @Suppress("TooGenericExceptionCaught")
    private fun copyEntryBounded(
        entry: VoiceModelImportEntry,
        extractDir: File,
        relPath: String,
        budget: StagingBudget
    ): CopyOutcome {
        val canonicalRoot = extractDir.canonicalFile
        val target = File(canonicalRoot, relPath).canonicalFile
        if (!target.path.startsWith(canonicalRoot.path + File.separator)) {
            return CopyOutcome.Failure(
                VoiceModelImportFailureReason.UNSAFE_PATH,
                "Path escapes staging root: $relPath"
            )
        }
        target.parentFile?.mkdirs()
        return try {
            entry.openStream().use { input ->
                copyStreamToFileBounded(
                    input = input,
                    target = target,
                    limits = StreamBounds(
                        label = relPath,
                        maxSingleBytes = resolveSingleFileLimit(relPath),
                        currentTotalBytes = budget.totalBytes,
                        maxTotalImportBytes = budget.maxTotalImportBytes
                    ),
                    buffer = budget.buffer
                )
            }
        } catch (err: Throwable) {
            CopyOutcome.Failure(
                VoiceModelImportFailureReason.IO_ERROR,
                "Failed reading $relPath: ${err.message ?: err::class.simpleName.orEmpty()}"
            )
        }
    }

    private fun prepareEmptyStageDir(stageDir: File): VoiceModelStagingResult.Failure? {
        if (stageDir.exists()) {
            stageDir.deleteRecursively()
        }
        return if (stageDir.mkdirs()) {
            null
        } else {
            VoiceModelStagingResult.Failure(
                VoiceModelImportFailureReason.IO_ERROR,
                "Failed to create voice staging directory"
            )
        }
    }

    private fun rollbackUserDir(
        userModelDir: File,
        backupDir: File,
        hadPrevious: Boolean,
        backupCompleted: Boolean,
        mover: (File, File) -> Unit = ::movePath
    ): Boolean = runCatching {
        if (hadPrevious && !backupCompleted) {
            if (backupDir.exists()) {
                backupDir.deleteRecursively()
            }
            return@runCatching userModelDir.exists()
        }
        if (userModelDir.exists()) {
            userModelDir.deleteRecursively()
        }
        if (hadPrevious && backupDir.exists()) {
            mover(backupDir, userModelDir)
            return@runCatching userModelDir.exists()
        }
        !hadPrevious
    }.getOrDefault(false)
}

private class StagingBudget(
    val maxTotalImportBytes: Long,
    val buffer: ByteArray
) {
    var scannedEntries: Int = 0
    var acceptedFiles: Int = 0
    var totalBytes: Long = 0L

    val remainingBytes: Long
        get() = maxTotalImportBytes - totalBytes
}

private data class StreamBounds(
    val label: String,
    val maxSingleBytes: Long,
    val currentTotalBytes: Long,
    val maxTotalImportBytes: Long
)

private sealed interface PathCheck {
    data class Accept(val relativePath: String) : PathCheck

    data object Skip : PathCheck

    data class Unsafe(val reason: String) : PathCheck
}

private sealed interface CopyOutcome {
    data class Copied(val bytesWritten: Long) : CopyOutcome

    data class Failure(val reason: VoiceModelImportFailureReason, val detail: String) : CopyOutcome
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

@Suppress("TooGenericExceptionCaught")
private fun drainSkippedEntryBounded(entry: VoiceModelImportEntry, budget: StagingBudget): CopyOutcome {
    if (entry.sizeBytes > budget.remainingBytes) {
        return CopyOutcome.Failure(
            VoiceModelImportFailureReason.TOTAL_SIZE_TOO_LARGE,
            "Import exceeds total size limit"
        )
    }
    return try {
        entry.openStream().use { input -> drainStreamBounded(input, budget) }
    } catch (err: Throwable) {
        CopyOutcome.Failure(
            VoiceModelImportFailureReason.IO_ERROR,
            "Failed reading ${entry.relativePath}: ${err.message ?: err::class.simpleName.orEmpty()}"
        )
    }
}

private fun drainStreamBounded(input: InputStream, budget: StagingBudget): CopyOutcome {
    var drained = 0L
    val remaining = budget.remainingBytes
    while (true) {
        val read = input.read(budget.buffer)
        if (read < 0) break
        drained += read
        if (drained > remaining) {
            return CopyOutcome.Failure(
                VoiceModelImportFailureReason.TOTAL_SIZE_TOO_LARGE,
                "Import exceeds total size limit"
            )
        }
    }
    return CopyOutcome.Copied(drained)
}

@Suppress("TooGenericExceptionCaught")
private fun copyStreamToFileBounded(
    input: InputStream,
    target: File,
    limits: StreamBounds,
    buffer: ByteArray
): CopyOutcome = try {
    target.outputStream().use { output ->
        streamWithBounds(input, output, limits, buffer)
    }
} catch (err: Throwable) {
    CopyOutcome.Failure(
        VoiceModelImportFailureReason.IO_ERROR,
        "Failed reading ${limits.label}: ${err.message ?: err::class.simpleName.orEmpty()}"
    )
}

private fun streamWithBounds(
    input: InputStream,
    output: OutputStream,
    limits: StreamBounds,
    buffer: ByteArray
): CopyOutcome {
    var written = 0L
    val remaining = limits.maxTotalImportBytes - limits.currentTotalBytes
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        written += read
        if (written > limits.maxSingleBytes) {
            return CopyOutcome.Failure(
                VoiceModelImportFailureReason.FILE_TOO_LARGE,
                "File exceeds size limit while streaming: ${limits.label}"
            )
        }
        if (written > remaining) {
            return CopyOutcome.Failure(
                VoiceModelImportFailureReason.TOTAL_SIZE_TOO_LARGE,
                "Import exceeds total size limit"
            )
        }
        output.write(buffer, 0, read)
    }
    return CopyOutcome.Copied(written)
}

private fun movePath(source: File, target: File) {
    try {
        Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        return
    } catch (_: IOException) {
        // Fall back to rename / recursive copy when atomic move is unsupported.
    }
    if (source.renameTo(target)) return
    if (source.isDirectory) {
        if (!source.copyRecursively(target, overwrite = true)) {
            throw IOException("Failed to move ${source.name} -> ${target.name}")
        }
        source.deleteRecursively()
    } else {
        source.copyTo(target, overwrite = true)
        source.delete()
    }
}
