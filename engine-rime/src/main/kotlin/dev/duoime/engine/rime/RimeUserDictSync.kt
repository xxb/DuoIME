// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.rime

import java.io.File
import java.io.IOException

/**
 * Stable JNI result codes returned by `JniRimeNativeBridge.nativeSyncUserData`.
 * `0` indicates success; negative values mirror `user_dict_sync.h`.
 */
internal object RimeUserDictSyncCodes {
    const val OK: Int = 0
    const val ERR_NOT_INITIALIZED: Int = -2
    const val ERR_ACTIVE_SESSIONS: Int = -3
    const val ERR_API_UNAVAILABLE: Int = -5
    const val ERR_NATIVE_FAILED: Int = -6
}

/**
 * Structured failure reasons returned by [RimeUserDictSyncResult.Failure].
 */
public enum class RimeUserDictSyncFailureReason {
    INVALID_INSTALLATION_ID,
    ENGINE_CLOSED,
    WORKSPACE_BUSY,
    NOT_INITIALIZED,
    API_UNAVAILABLE,
    IO_ERROR,
    NATIVE_SYNC_FAILED
}

/**
 * Outcome of running `librime`'s native `sync_user_data` against a staged sync directory.
 */
public sealed interface RimeUserDictSyncResult {
    public data class Success(
        public val installationId: String,
        public val exportedDictFiles: List<String>
    ) : RimeUserDictSyncResult

    public data class Failure(
        public val reason: RimeUserDictSyncFailureReason,
        public val detail: String
    ) : RimeUserDictSyncResult
}

/**
 * Pure-JVM validator and `installation.yaml` serializer for standard Rime `sync_user_data`
 * directory layout (`<sync_dir>/<installation_id>/<dict>.userdb.txt`).
 */
public object RimeInstallationConfig {
    public const val INSTALLATION_YAML_NAME: String = "installation.yaml"
    public const val MAX_INSTALLATION_ID_LENGTH: Int = 64

    private val SAFE_ID_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")

    /**
     * Validates a Rime `installation_id` so it is safe as a single path segment across POSIX and
     * Android SAF tree providers. Returns `null` when valid, or an error description.
     */
    public fun validateInstallationId(installationId: String): String? {
        if (installationId.isEmpty() || installationId.length > MAX_INSTALLATION_ID_LENGTH) {
            return "Installation ID must be 1..$MAX_INSTALLATION_ID_LENGTH ASCII characters"
        }
        if (installationId.contains("..") || !SAFE_ID_REGEX.matches(installationId)) {
            return "Installation ID contains unsupported characters"
        }
        return null
    }

    /**
     * Derives a clean, human-readable prefix from an Android application/package name
     * (e.g. `"dev.duoime.app"` -> `"duoime"`, `"dev.shelldeck.app"` -> `"shelldeck"`).
     */
    public fun deriveAppPrefix(packageName: String?): String {
        val segments = packageName.orEmpty()
            .split('.')
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
        val preferred = segments.lastOrNull { it != "app" && it != "android" && it != "ime" }
            ?: segments.lastOrNull()
            ?: "duoime"
        val cleaned = preferred.replace(Regex("[^a-z0-9_-]"), "").take(24)
        return cleaned.ifEmpty { "duoime" }
    }

    /**
     * Builds a stable, unique Rime `installation_id` (`<prefix>-<8hex>`).
     */
    public fun generateInstallationId(packageName: String?, randomHex8: String): String {
        val prefix = deriveAppPrefix(packageName)
        val suffix = randomHex8.lowercase().replace(Regex("[^a-f0-9]"), "").take(8).padEnd(8, '0')
        return "$prefix-$suffix"
    }

    /**
     * Formats standard Rime `installation.yaml` pointing `sync_dir` to [syncDirPath].
     */
    public fun formatInstallationYaml(
        installationId: String,
        syncDirPath: String,
        distributionVersion: String = "0.1.0"
    ): String {
        val idErr = validateInstallationId(installationId)
        require(idErr == null) { idErr ?: "Invalid installation_id" }
        require(syncDirPath.isNotBlank() && '\n' !in syncDirPath && '\r' !in syncDirPath) {
            "sync_dir must be a non-blank single-line path"
        }
        val cleanVer = distributionVersion.replace("\r", "").replace("\n", "").trim().ifEmpty { "0.1.0" }
        return buildString {
            append("distribution_code_name: DuoIME\n")
            append("distribution_name: DuoIME\n")
            append("distribution_version: ").append(yamlDoubleQuoted(cleanVer)).append('\n')
            append("installation_id: ").append(yamlDoubleQuoted(installationId)).append('\n')
            append("sync_dir: ").append(yamlDoubleQuoted(syncDirPath)).append('\n')
        }
    }

    /**
     * Atomically writes `<userDir>/installation.yaml` so `librime`'s `deployer_initialize(nullptr)`
     * picks up [installationId] and [syncDir] prior to `sync_user_data()`.
     */
    public fun writeInstallationYaml(
        userDir: File,
        installationId: String,
        syncDir: File,
        distributionVersion: String = "0.1.0"
    ) {
        val content = formatInstallationYaml(
            installationId = installationId,
            syncDirPath = syncDir.absolutePath,
            distributionVersion = distributionVersion
        )
        userDir.mkdirs()
        syncDir.mkdirs()
        val target = File(userDir, INSTALLATION_YAML_NAME)
        val tmp = File(userDir, "$INSTALLATION_YAML_NAME.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
    }

    /**
     * Lists standard `.userdb.txt` snapshot filenames exported under `<syncDir>/<installationId>/`.
     */
    public fun listExportedUserDictFiles(syncDir: File, installationId: String): List<String> {
        val selfDir = File(syncDir, installationId)
        if (!selfDir.isDirectory) return emptyList()
        return selfDir.listFiles()
            ?.asSequence()
            ?.filter { it.isFile && it.name.lowercase().endsWith(".userdb.txt") }
            ?.map { it.name }
            ?.sorted()
            ?.toList()
            .orEmpty()
    }

    private fun yamlDoubleQuoted(raw: String): String {
        val escaped = raw
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
        return "\"$escaped\""
    }
}

internal fun mapNativeSyncCode(installationId: String, syncDir: File, nativeResult: Int): RimeUserDictSyncResult =
    when (nativeResult) {
        RimeUserDictSyncCodes.OK -> RimeUserDictSyncResult.Success(
            installationId = installationId,
            exportedDictFiles = RimeInstallationConfig.listExportedUserDictFiles(syncDir, installationId)
        )
        RimeUserDictSyncCodes.ERR_NOT_INITIALIZED -> RimeUserDictSyncResult.Failure(
            RimeUserDictSyncFailureReason.NOT_INITIALIZED,
            "Native librime runtime is not initialized"
        )
        RimeUserDictSyncCodes.ERR_ACTIVE_SESSIONS -> RimeUserDictSyncResult.Failure(
            RimeUserDictSyncFailureReason.WORKSPACE_BUSY,
            "Active Rime sessions must be closed before synchronizing user dictionaries"
        )
        RimeUserDictSyncCodes.ERR_API_UNAVAILABLE -> RimeUserDictSyncResult.Failure(
            RimeUserDictSyncFailureReason.API_UNAVAILABLE,
            "librime sync_user_data API is unavailable in the loaded native library"
        )
        else -> RimeUserDictSyncResult.Failure(
            RimeUserDictSyncFailureReason.NATIVE_SYNC_FAILED,
            "librime sync_user_data failed (code=$nativeResult)"
        )
    }

internal fun syncEngineUserData(
    engine: RimeInputEngine,
    installationId: String,
    syncDir: File,
    distributionVersion: String = "0.1.0"
): RimeUserDictSyncResult {
    val idErr = RimeInstallationConfig.validateInstallationId(installationId)
    if (idErr != null) {
        return RimeUserDictSyncResult.Failure(RimeUserDictSyncFailureReason.INVALID_INSTALLATION_ID, idErr)
    }
    if (!engine.isSessionOpenLocked()) {
        return RimeUserDictSyncResult.Failure(
            RimeUserDictSyncFailureReason.ENGINE_CLOSED,
            "Cannot sync user data on a closed RimeInputEngine"
        )
    }
    return try {
        engine.runDetachedSession("Cannot sync user data on a closed RimeInputEngine") { paths, bridge ->
            RimeInstallationConfig.writeInstallationYaml(
                userDir = paths.userDir,
                installationId = installationId,
                syncDir = syncDir,
                distributionVersion = distributionVersion
            )
            mapNativeSyncCode(installationId, syncDir, bridge.syncUserData())
        }
    } catch (err: IOException) {
        RimeUserDictSyncResult.Failure(
            RimeUserDictSyncFailureReason.IO_ERROR,
            err.message ?: "Failed writing installation.yaml for Rime sync"
        )
    }
}
