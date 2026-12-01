// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.voice.offline

import android.content.Context
import dev.duoime.core.model.catalog.InstalledModelManifest
import dev.duoime.core.model.catalog.InstalledModelManifestValidator
import dev.duoime.core.model.catalog.ModelCapability
import dev.duoime.core.model.catalog.ModelCatalog
import dev.duoime.core.model.catalog.ModelManifestValidationResult
import dev.duoime.core.model.catalog.VersionedActiveModel
import dev.duoime.core.model.catalog.VersionedModelStore
import dev.duoime.core.model.catalog.VoiceAdapterParams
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
    public val licenseId: VoiceModelLicenseId = VoiceModelLicenseId.UNKNOWN,
    public val modelId: String? = null,
    public val version: String? = null,
    public val adapterId: String? = null,
    public val canRollback: Boolean = false,
    public val incompatibleAdapterId: String? = null
)

/**
 * Resolves and inspects the active offline voice ASR workspace under `filesDir/duoime/voice/`
 * (`models/<id>/<ver>/` + `active.json`), adopting any legacy `filesDir/duoime/voice/user/` install
 * cleanly on upgrade. Offline voice models are never bundled in the APK.
 */
public object VoiceModelInstaller {
    public const val WORKSPACE_RELATIVE_PATH: String = "duoime/voice"
    public const val USER_MODEL_RELATIVE_PATH: String = "duoime/voice/user"
    private const val LEGACY_MODEL_ID: String = "legacy-voice"

    public fun workspaceRootDir(context: Context): File =
        File(context.applicationContext.filesDir, WORKSPACE_RELATIVE_PATH)

    public fun userModelDir(context: Context): File =
        File(context.applicationContext.filesDir, USER_MODEL_RELATIVE_PATH)

    public fun inspectInstalledModel(context: Context): VoiceInstalledModelInfo =
        inspectWorkspaceRoot(workspaceRootDir(context), userModelDir(context))

    public fun resolveActiveModelDir(context: Context): File? =
        inspectInstalledModel(context).takeIf { it.isInstalled }?.modelFile?.parentFile

    /**
     * Inspects a versioned workspace anchored at [workspaceRoot] (migrating [legacyUserDir] if needed)
     * without initializing ONNX Runtime.
     */
    @Suppress("TooGenericExceptionCaught")
    public fun inspectWorkspaceRoot(
        workspaceRoot: File,
        legacyUserDir: File = File(workspaceRoot, "user")
    ): VoiceInstalledModelInfo = VoiceModelWorkspaceManager.withLock {
        VersionedModelStore.migrateLegacyUserDir(
            capabilityRoot = workspaceRoot,
            legacyUserDir = legacyUserDir,
            expectedCapability = ModelCapability.VOICE_OFFLINE
        ) { legacyDir ->
            buildLegacyInstalledManifest(legacyDir)
        }

        when (val resolved = VersionedModelStore.resolveActive(workspaceRoot, ModelCapability.VOICE_OFFLINE)) {
            is VersionedActiveModel.Incompatible -> VoiceInstalledModelInfo(
                isInstalled = false,
                modelId = resolved.modelId,
                version = resolved.version,
                adapterId = resolved.adapterId,
                incompatibleAdapterId = resolved.adapterId
            )
            is VersionedActiveModel.Ready -> buildInstalledInfoFromVersionedDir(
                dir = resolved.modelDir,
                canonical = resolved.manifest,
                hasPrevious = resolved.hasPrevious
            )
            VersionedActiveModel.None,
            is VersionedActiveModel.Invalid -> VoiceInstalledModelInfo(isInstalled = false)
        }
    }

    /**
     * Inspects [dir] for an installed offline voice model without touching ONNX Runtime. When [dir]
     * points to a legacy `user/` slot inside a workspace root, delegates to [inspectWorkspaceRoot].
     */
    @Suppress("TooGenericExceptionCaught")
    public fun inspectModelDir(dir: File): VoiceInstalledModelInfo {
        val parent = dir.parentFile
        if (dir.name == "user" && parent != null) {
            val versioned = inspectWorkspaceRoot(workspaceRoot = parent, legacyUserDir = dir)
            val hasPointer = File(parent, VersionedModelStore.POINTER_FILE_NAME).isFile
            return if (versioned.isInstalled || versioned.incompatibleAdapterId != null || hasPointer) {
                versioned
            } else {
                VoiceModelWorkspaceManager.withLock { inspectFlatModelDirLocked(dir) }
            }
        }
        return VoiceModelWorkspaceManager.withLock {
            inspectFlatModelDirLocked(dir)
        }
    }

    private fun inspectFlatModelDirLocked(dir: File): VoiceInstalledModelInfo {
        val modelFile = File(dir, VoiceOfflineEngineMetadata.MODEL_FILE_NAME)
        val tokensFile = File(dir, VoiceOfflineEngineMetadata.TOKENS_FILE_NAME)
        if (!hasValidModelFiles(modelFile, tokensFile)) {
            return VoiceInstalledModelInfo(isInstalled = false)
        }
        val manifestFile = File(dir, VoiceOfflineEngineMetadata.MANIFEST_FILE_NAME)
        val rawManifest = if (manifestFile.isFile) manifestFile.readText(Charsets.UTF_8) else null
        if (rawManifest != null && rawManifest.contains("\"capability\"")) {
            return inspectCanonicalFlatManifest(dir, rawManifest)
        }
        val legacyManifest = rawManifest?.let { runCatching { VoiceModelManifest.parseJson(it) }.getOrNull() }
        val vocabSize = legacyManifest?.vocabSize
            ?: runCatching { VoiceTokens.fromFile(tokensFile).size }.getOrDefault(0)
        return VoiceInstalledModelInfo(
            isInstalled = true,
            modelFile = modelFile,
            tokensFile = tokensFile,
            manifest = legacyManifest,
            modelSizeBytes = modelFile.length(),
            vocabSize = vocabSize,
            architecture = legacyManifest?.architecture,
            displayName = legacyManifest?.displayName,
            licenseId = legacyManifest?.licenseId ?: VoiceModelLicenseId.UNKNOWN
        )
    }

    private fun inspectCanonicalFlatManifest(dir: File, rawManifest: String): VoiceInstalledModelInfo = when (
        val parsed = InstalledModelManifestValidator.parseAndValidate(
            rawManifest,
            expectedCapability = ModelCapability.VOICE_OFFLINE
        )
    ) {
        is ModelManifestValidationResult.Valid -> buildInstalledInfoFromVersionedDir(
            dir = dir,
            canonical = parsed.manifest,
            hasPrevious = false
        )
        is ModelManifestValidationResult.IncompatibleAdapter -> VoiceInstalledModelInfo(
            isInstalled = false,
            incompatibleAdapterId = parsed.adapterId
        )
        is ModelManifestValidationResult.Invalid -> VoiceInstalledModelInfo(isInstalled = false)
    }

    private fun hasValidModelFiles(modelFile: File, tokensFile: File): Boolean =
        modelFile.isFile && modelFile.length() > 0L && tokensFile.isFile && tokensFile.length() > 0L

    private fun buildInstalledInfoFromVersionedDir(
        dir: File,
        canonical: InstalledModelManifest,
        hasPrevious: Boolean
    ): VoiceInstalledModelInfo {
        val modelFile = File(dir, VoiceOfflineEngineMetadata.MODEL_FILE_NAME)
        val tokensFile = File(dir, VoiceOfflineEngineMetadata.TOKENS_FILE_NAME)
        if (!modelFile.isFile || modelFile.length() <= 0L || !tokensFile.isFile || tokensFile.length() <= 0L) {
            return VoiceInstalledModelInfo(isInstalled = false)
        }
        val arch = when (canonical.adapterId) {
            ModelCatalog.ADAPTER_VOICE_SENSEVOICE_CTC -> VoiceModelArchitecture.SENSE_VOICE_CTC
            ModelCatalog.ADAPTER_VOICE_PARAFORMER -> VoiceModelArchitecture.PARAFORMER
            else -> return VoiceInstalledModelInfo(
                isInstalled = false,
                modelId = canonical.modelId,
                version = canonical.version,
                adapterId = canonical.adapterId,
                incompatibleAdapterId = canonical.adapterId
            )
        }
        val vocabSize = canonical.voiceParams?.vocabSize
            ?: runCatching { VoiceTokens.fromFile(tokensFile).size }.getOrDefault(0)
        val license = VoiceModelLicenseId.fromWireKey(canonical.licenseId)
        val legacyView = VoiceModelManifest(
            architecture = arch,
            modelType = arch.metadataKey,
            displayName = canonical.displayName,
            modelSizeBytes = canonical.modelSizeBytes,
            vocabSize = vocabSize,
            licenseId = license,
            installedAtEpochMs = canonical.installedAtEpochMs
        )
        return VoiceInstalledModelInfo(
            isInstalled = true,
            modelFile = modelFile,
            tokensFile = tokensFile,
            manifest = legacyView,
            modelSizeBytes = modelFile.length(),
            vocabSize = vocabSize,
            architecture = arch,
            displayName = canonical.displayName,
            licenseId = license,
            modelId = canonical.modelId,
            version = canonical.version,
            adapterId = canonical.adapterId,
            canRollback = hasPrevious
        )
    }

    @Suppress("TooGenericExceptionCaught")
    private fun buildLegacyInstalledManifest(legacyDir: File): InstalledModelManifest? {
        val modelFile = File(legacyDir, VoiceOfflineEngineMetadata.MODEL_FILE_NAME)
        val tokensFile = File(legacyDir, VoiceOfflineEngineMetadata.TOKENS_FILE_NAME)
        if (!modelFile.isFile || modelFile.length() <= 0L || !tokensFile.isFile || tokensFile.length() <= 0L) {
            return null
        }
        val manifestFile = File(legacyDir, VoiceOfflineEngineMetadata.MANIFEST_FILE_NAME)
        val rawManifest = if (manifestFile.isFile) manifestFile.readText(Charsets.UTF_8) else ""
        if (rawManifest.contains("\"capability\"")) {
            val parsed = InstalledModelManifestValidator.parseAndValidate(
                rawManifest,
                expectedCapability = ModelCapability.VOICE_OFFLINE
            )
            return (parsed as? ModelManifestValidationResult.Valid)?.manifest
        }
        val legacy = VoiceModelManifest.parseJson(rawManifest) ?: return null
        val adapterId = when (legacy.architecture) {
            VoiceModelArchitecture.SENSE_VOICE_CTC -> ModelCatalog.ADAPTER_VOICE_SENSEVOICE_CTC
            VoiceModelArchitecture.PARAFORMER -> ModelCatalog.ADAPTER_VOICE_PARAFORMER
        }
        return InstalledModelManifest(
            modelId = LEGACY_MODEL_ID,
            version = VersionedModelStore.LEGACY_MIGRATED_VERSION,
            capability = ModelCapability.VOICE_OFFLINE,
            adapterId = adapterId,
            displayName = legacy.displayName,
            licenseId = legacy.licenseId.wireKey,
            sha256 = VersionedModelStore.sha256Hex(modelFile),
            modelSizeBytes = modelFile.length(),
            installedAtEpochMs = legacy.installedAtEpochMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
            voiceParams = VoiceAdapterParams(
                melBins = KaldiFbankExtractor.DEFAULT_NUM_MEL_BINS,
                lfrWindowSize = LfrCmvnProcessor.DEFAULT_LFR_WINDOW_SIZE,
                lfrWindowShift = LfrCmvnProcessor.DEFAULT_LFR_WINDOW_SHIFT,
                vocabSize = legacy.vocabSize,
                hasCmvn = true
            )
        )
    }
}
