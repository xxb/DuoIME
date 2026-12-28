// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.model.catalog

import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Atomic pointer persisted at `<capabilityRoot>/active.json` identifying the currently active
 * model version and optional previous rollback version (`active + 1` retention).
 */
@Serializable
public data class ActiveModelPointer(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val activeModelId: String,
    val activeVersion: String,
    val previousModelId: String? = null,
    val previousVersion: String? = null,
    val updatedAtEpochMs: Long
) {
    public companion object {
        public const val CURRENT_SCHEMA_VERSION: Int = 1
    }
}

/**
 * Resolution result for `<capabilityRoot>/active.json` and its pointed version directory.
 */
public sealed interface VersionedActiveModel {
    public data object None : VersionedActiveModel

    public data class Ready(
        val modelId: String,
        val version: String,
        val modelDir: File,
        val manifest: InstalledModelManifest,
        val hasPrevious: Boolean
    ) : VersionedActiveModel

    public data class Incompatible(
        val modelId: String,
        val version: String,
        val adapterId: String,
        val detail: String
    ) : VersionedActiveModel

    public data class Invalid(val detail: String) : VersionedActiveModel
}

/**
 * Outcome of installing a validated model directory into `<capabilityRoot>/models/<id>/<ver>/`.
 */
public sealed interface VersionedInstallOutcome {
    public data class Success(
        val activeDir: File,
        val manifest: InstalledModelManifest,
        val hasPrevious: Boolean
    ) : VersionedInstallOutcome

    public data class Failure(
        val detail: String,
        val rolledBack: Boolean
    ) : VersionedInstallOutcome
}

/**
 * Pure-JVM storage engine managing `<capabilityRoot>/models/<modelId>/<version>/` directories,
 * atomic `active.json` pointer switches, `active + 1` retention pruning, instant rollback, and
 * one-shot legacy `user/` workspace migration without shadowing newer versioned installs.
 */
@Suppress("TooManyFunctions")
public object VersionedModelStore {
    public const val POINTER_FILE_NAME: String = "active.json"
    public const val MANIFEST_FILE_NAME: String = "manifest.json"
    public const val MODELS_DIR_NAME: String = "models"
    public const val LEGACY_MIGRATED_VERSION: String = "legacy-v1"

    private const val HASH_BUFFER_BYTES: Int = 32 * 1024

    private val pointerJson: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    public fun versionDir(capabilityRoot: File, modelId: String, version: String): File {
        require(InstalledModelManifestValidator.isSafeSegment(modelId)) {
            "Unsafe modelId segment: '$modelId'"
        }
        require(InstalledModelManifestValidator.isSafeSegment(version)) {
            "Unsafe version segment: '$version'"
        }
        return File(File(File(capabilityRoot, MODELS_DIR_NAME), modelId), version)
    }

    public fun resolveActive(capabilityRoot: File, expectedCapability: ModelCapability): VersionedActiveModel {
        val pointerFile = File(capabilityRoot, POINTER_FILE_NAME)
        if (!pointerFile.isFile) {
            return VersionedActiveModel.None
        }
        val pointer = readPointerOrNull(pointerFile)
            ?: return VersionedActiveModel.Invalid("Malformed active.json pointer")
        if (pointer.schemaVersion != ActiveModelPointer.CURRENT_SCHEMA_VERSION ||
            !InstalledModelManifestValidator.isSafeSegment(pointer.activeModelId) ||
            !InstalledModelManifestValidator.isSafeSegment(pointer.activeVersion)
        ) {
            return VersionedActiveModel.Invalid("Invalid active.json model reference")
        }
        val dir = versionDir(capabilityRoot, pointer.activeModelId, pointer.activeVersion)
        if (!dir.isDirectory) {
            return VersionedActiveModel.Invalid("Active model directory does not exist")
        }
        val manifestFile = File(dir, MANIFEST_FILE_NAME)
        if (!manifestFile.isFile) {
            return VersionedActiveModel.Invalid("Missing manifest.json in active model directory")
        }
        val validation = InstalledModelManifestValidator.parseAndValidate(
            manifestFile.readText(Charsets.UTF_8),
            expectedCapability = expectedCapability
        )
        return when (validation) {
            is ModelManifestValidationResult.IncompatibleAdapter -> VersionedActiveModel.Incompatible(
                modelId = pointer.activeModelId,
                version = pointer.activeVersion,
                adapterId = validation.adapterId,
                detail = validation.detail
            )
            is ModelManifestValidationResult.Invalid -> VersionedActiveModel.Invalid(validation.detail)
            is ModelManifestValidationResult.Valid -> buildReadyResult(
                capabilityRoot,
                pointer,
                dir,
                validation.manifest
            )
        }
    }

    @Suppress("TooGenericExceptionCaught")
    public fun installVersioned(
        capabilityRoot: File,
        stagedDir: File,
        manifest: InstalledModelManifest,
        nowMs: Long = System.currentTimeMillis()
    ): VersionedInstallOutcome {
        val validation = InstalledModelManifestValidator.validate(manifest)
        if (validation !is ModelManifestValidationResult.Valid) {
            val detail = when (validation) {
                is ModelManifestValidationResult.IncompatibleAdapter -> validation.detail
                is ModelManifestValidationResult.Invalid -> validation.detail
                is ModelManifestValidationResult.Valid -> ""
            }
            return VersionedInstallOutcome.Failure(detail, rolledBack = true)
        }
        capabilityRoot.mkdirs()
        val pointerFile = File(capabilityRoot, POINTER_FILE_NAME)
        val oldPointer = if (pointerFile.isFile) readPointerOrNull(pointerFile) else null
        val targetDir = versionDir(capabilityRoot, manifest.modelId, manifest.version)
        val backupSameVersion = File(capabilityRoot, ".ver_backup_${System.nanoTime()}")
        var backedUp = false
        return try {
            writeTextAtomic(
                File(stagedDir, MANIFEST_FILE_NAME),
                InstalledModelManifestValidator.encodeJson(manifest)
            )
            targetDir.parentFile?.mkdirs()
            if (targetDir.exists()) {
                movePath(targetDir, backupSameVersion)
                backedUp = true
            }
            movePath(stagedDir, targetDir)
            val newPointer = computeNextPointer(capabilityRoot, oldPointer, manifest, nowMs)
            writeTextAtomic(pointerFile, pointerJson.encodeToString(newPointer) + "\n")
            if (backupSameVersion.exists()) {
                backupSameVersion.deleteRecursively()
            }
            pruneRetainedVersions(capabilityRoot, newPointer)
            val hasPrev = hasValidPreviousDir(capabilityRoot, newPointer)
            VersionedInstallOutcome.Success(targetDir, manifest, hasPrev)
        } catch (err: Throwable) {
            val rolledBack = recoverSameVersionSwap(targetDir, backupSameVersion, backedUp)
            VersionedInstallOutcome.Failure(
                detail = err.message ?: err::class.simpleName.orEmpty(),
                rolledBack = rolledBack
            )
        }
    }

    @Suppress("TooGenericExceptionCaught")
    public fun rollbackToPrevious(
        capabilityRoot: File,
        expectedCapability: ModelCapability,
        nowMs: Long = System.currentTimeMillis()
    ): VersionedActiveModel {
        val pointerFile = File(capabilityRoot, POINTER_FILE_NAME)
        val pointer = if (pointerFile.isFile) readPointerOrNull(pointerFile) else null
        if (pointer == null || !hasValidPreviousDir(capabilityRoot, pointer)) {
            return resolveActive(capabilityRoot, expectedCapability)
        }
        val prevId = pointer.previousModelId!!
        val prevVer = pointer.previousVersion!!
        val prevDir = versionDir(capabilityRoot, prevId, prevVer)
        val prevManifestFile = File(prevDir, MANIFEST_FILE_NAME)
        if (!prevManifestFile.isFile) {
            return resolveActive(capabilityRoot, expectedCapability)
        }
        val prevValidation = InstalledModelManifestValidator.parseAndValidate(
            prevManifestFile.readText(Charsets.UTF_8),
            expectedCapability = expectedCapability
        )
        if (prevValidation !is ModelManifestValidationResult.Valid) {
            return resolveActive(capabilityRoot, expectedCapability)
        }
        val nextPointer = ActiveModelPointer(
            activeModelId = prevId,
            activeVersion = prevVer,
            previousModelId = null,
            previousVersion = null,
            updatedAtEpochMs = nowMs
        )
        try {
            writeTextAtomic(pointerFile, pointerJson.encodeToString(nextPointer) + "\n")
            pruneRetainedVersions(capabilityRoot, nextPointer)
        } catch (_: Throwable) {
            // Leave existing pointer unchanged if atomic update fails.
        }
        return resolveActive(capabilityRoot, expectedCapability)
    }

    /**
     * Migrates a legacy single-slot `user/` directory into `models/<id>/<ver>/` + `active.json`
     * when no `active.json` exists yet. When `active.json` already exists, stale legacy `user/`
     * files never shadow or overwrite the newer versioned installation.
     */
    @Suppress("TooGenericExceptionCaught")
    public fun migrateLegacyUserDir(
        capabilityRoot: File,
        legacyUserDir: File,
        expectedCapability: ModelCapability,
        nowMs: Long = System.currentTimeMillis(),
        buildManifest: (File) -> InstalledModelManifest?
    ): Boolean {
        val pointerFile = File(capabilityRoot, POINTER_FILE_NAME)
        if (pointerFile.isFile) {
            cleanupStaleLegacyIfActiveValid(capabilityRoot, legacyUserDir, expectedCapability)
            return false
        }
        if (!legacyUserDir.isDirectory) return false
        val manifest = try {
            buildManifest(legacyUserDir)
        } catch (_: Throwable) {
            null
        } ?: return false
        val outcome = installVersioned(capabilityRoot, legacyUserDir, manifest, nowMs)
        return outcome is VersionedInstallOutcome.Success
    }

    @Suppress("TooGenericExceptionCaught")
    public fun clearAll(capabilityRoot: File): Boolean = try {
        val pointer = File(capabilityRoot, POINTER_FILE_NAME)
        if (pointer.isFile) pointer.delete()
        val models = File(capabilityRoot, MODELS_DIR_NAME)
        if (models.exists()) models.deleteRecursively() else true
    } catch (_: Throwable) {
        false
    }

    public fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(HASH_BUFFER_BYTES)
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun buildReadyResult(
        capabilityRoot: File,
        pointer: ActiveModelPointer,
        dir: File,
        manifest: InstalledModelManifest
    ): VersionedActiveModel {
        if (manifest.modelId != pointer.activeModelId || manifest.version != pointer.activeVersion) {
            return VersionedActiveModel.Invalid("Active manifest identity mismatch")
        }
        return VersionedActiveModel.Ready(
            modelId = pointer.activeModelId,
            version = pointer.activeVersion,
            modelDir = dir,
            manifest = manifest,
            hasPrevious = hasValidPreviousDir(capabilityRoot, pointer)
        )
    }

    private fun computeNextPointer(
        capabilityRoot: File,
        oldPointer: ActiveModelPointer?,
        newManifest: InstalledModelManifest,
        nowMs: Long
    ): ActiveModelPointer {
        val newKey = newManifest.modelId to newManifest.version
        var prevId: String? = null
        var prevVer: String? = null
        if (oldPointer != null &&
            InstalledModelManifestValidator.isSafeSegment(oldPointer.activeModelId) &&
            InstalledModelManifestValidator.isSafeSegment(oldPointer.activeVersion)
        ) {
            val oldActiveKey = oldPointer.activeModelId to oldPointer.activeVersion
            if (oldActiveKey != newKey &&
                versionDir(capabilityRoot, oldPointer.activeModelId, oldPointer.activeVersion).isDirectory
            ) {
                prevId = oldPointer.activeModelId
                prevVer = oldPointer.activeVersion
            } else if (oldPointer.previousModelId != null &&
                oldPointer.previousVersion != null &&
                (oldPointer.previousModelId to oldPointer.previousVersion) != newKey &&
                hasValidPreviousDir(capabilityRoot, oldPointer)
            ) {
                prevId = oldPointer.previousModelId
                prevVer = oldPointer.previousVersion
            }
        }
        return ActiveModelPointer(
            activeModelId = newManifest.modelId,
            activeVersion = newManifest.version,
            previousModelId = prevId,
            previousVersion = prevVer,
            updatedAtEpochMs = nowMs
        )
    }

    private fun hasValidPreviousDir(capabilityRoot: File, pointer: ActiveModelPointer): Boolean {
        val prevId = pointer.previousModelId ?: return false
        val prevVer = pointer.previousVersion ?: return false
        if (!InstalledModelManifestValidator.isSafeSegment(prevId) ||
            !InstalledModelManifestValidator.isSafeSegment(prevVer)
        ) {
            return false
        }
        if (prevId == pointer.activeModelId && prevVer == pointer.activeVersion) return false
        return versionDir(capabilityRoot, prevId, prevVer).isDirectory
    }

    private fun pruneRetainedVersions(capabilityRoot: File, pointer: ActiveModelPointer) {
        val modelsRoot = File(capabilityRoot, MODELS_DIR_NAME)
        if (!modelsRoot.isDirectory) return
        val retain = buildSet {
            add(pointer.activeModelId to pointer.activeVersion)
            if (pointer.previousModelId != null && pointer.previousVersion != null) {
                add(pointer.previousModelId to pointer.previousVersion)
            }
        }
        for (modelDir in modelsRoot.listFiles().orEmpty()) {
            if (!modelDir.isDirectory) {
                modelDir.delete()
                continue
            }
            for (verDir in modelDir.listFiles().orEmpty()) {
                if ((modelDir.name to verDir.name) !in retain) {
                    verDir.deleteRecursively()
                }
            }
            if (modelDir.listFiles().orEmpty().isEmpty()) {
                modelDir.delete()
            }
        }
    }

    private fun cleanupStaleLegacyIfActiveValid(
        capabilityRoot: File,
        legacyUserDir: File,
        expectedCapability: ModelCapability
    ) {
        if (!legacyUserDir.exists()) return
        val active = resolveActive(capabilityRoot, expectedCapability)
        if (active is VersionedActiveModel.Ready || active is VersionedActiveModel.Incompatible) {
            legacyUserDir.deleteRecursively()
        }
    }

    private fun recoverSameVersionSwap(targetDir: File, backupDir: File, backedUp: Boolean): Boolean = try {
        if (backedUp && backupDir.exists()) {
            if (targetDir.exists()) targetDir.deleteRecursively()
            movePath(backupDir, targetDir)
            true
        } else {
            !backedUp
        }
    } catch (_: IOException) {
        false
    }

    @Suppress("TooGenericExceptionCaught")
    private fun readPointerOrNull(pointerFile: File): ActiveModelPointer? = try {
        pointerJson.decodeFromString<ActiveModelPointer>(pointerFile.readText(Charsets.UTF_8))
    } catch (_: Throwable) {
        null
    }

    private fun writeTextAtomic(target: File, content: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, ".tmp_${target.name}_${System.nanoTime()}")
        tmp.writeText(content, Charsets.UTF_8)
        movePath(tmp, target)
    }

    private fun movePath(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
            return
        } catch (_: AtomicMoveNotSupportedException) {
            // Retry without ATOMIC_MOVE when crossing filesystem/mount boundaries.
        } catch (_: IOException) {
            // Fall through to standard move or copy fallback below.
        }
        try {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            return
        } catch (_: IOException) {
            // Fall through to rename/recursive copy fallback.
        }
        if (source.renameTo(target)) return
        if (source.isDirectory) {
            if (!source.copyRecursively(target, overwrite = true)) {
                throw IOException("Failed to move directory ${source.name} -> ${target.name}")
            }
            source.deleteRecursively()
        } else {
            source.copyTo(target, overwrite = true)
            source.delete()
        }
    }
}
