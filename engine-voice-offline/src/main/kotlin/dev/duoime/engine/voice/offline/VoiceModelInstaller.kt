// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.voice.offline

import android.content.Context
import java.io.File

/**
 * Lightweight status snapshot of the user-installed offline voice ASR model under
 * `filesDir/duoime/voice/user/`, readable without initializing ONNX Runtime.
 */
public data class VoiceInstalledModelInfo(
    public val isInstalled: Boolean,
    public val modelFile: File? = null,
    public val tokensFile: File? = null,
    public val manifest: VoiceModelManifest? = null,
    public val modelSizeBytes: Long = 0L,
    public val vocabSize: Int = 0,
    public val architecture: VoiceModelArchitecture? = null,
    public val displayName: String? = null,
    public val licenseId: VoiceModelLicenseId = VoiceModelLicenseId.UNKNOWN
)

/**
 * Resolves and inspects the user-installed offline voice ASR workspace under
 * `filesDir/duoime/voice/user/`. Offline voice models are never bundled in the APK.
 */
public object VoiceModelInstaller {
    public const val USER_MODEL_RELATIVE_PATH: String = "duoime/voice/user"

    public fun userModelDir(context: Context): File =
        File(context.applicationContext.filesDir, USER_MODEL_RELATIVE_PATH)

    public fun inspectInstalledModel(context: Context): VoiceInstalledModelInfo = inspectModelDir(userModelDir(context))

    /**
     * Inspects [dir] for an installed offline voice model without touching ONNX Runtime.
     */
    @Suppress("TooGenericExceptionCaught")
    public fun inspectModelDir(dir: File): VoiceInstalledModelInfo = VoiceModelWorkspaceManager.withLock {
        val modelFile = File(dir, VoiceOfflineEngineMetadata.MODEL_FILE_NAME)
        val tokensFile = File(dir, VoiceOfflineEngineMetadata.TOKENS_FILE_NAME)
        if (!modelFile.isFile || modelFile.length() <= 0L || !tokensFile.isFile || tokensFile.length() <= 0L) {
            return@withLock VoiceInstalledModelInfo(isInstalled = false)
        }

        val manifestFile = File(dir, VoiceOfflineEngineMetadata.MANIFEST_FILE_NAME)
        val manifest = if (manifestFile.isFile) {
            runCatching { VoiceModelManifest.parseJson(manifestFile.readText(Charsets.UTF_8)) }.getOrNull()
        } else {
            null
        }
        val vocabSize = manifest?.vocabSize ?: runCatching { VoiceTokens.fromFile(tokensFile).size }.getOrDefault(0)
        VoiceInstalledModelInfo(
            isInstalled = true,
            modelFile = modelFile,
            tokensFile = tokensFile,
            manifest = manifest,
            modelSizeBytes = modelFile.length(),
            vocabSize = vocabSize,
            architecture = manifest?.architecture,
            displayName = manifest?.displayName,
            licenseId = manifest?.licenseId ?: VoiceModelLicenseId.UNKNOWN
        )
    }
}
