// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.handwriting

import android.content.Context
import android.content.res.AssetManager
import dev.duoime.core.model.catalog.HandwritingAdapterParams
import dev.duoime.core.model.catalog.InstalledModelManifest
import dev.duoime.core.model.catalog.InstalledModelManifestValidator
import dev.duoime.core.model.catalog.ModelCapability
import dev.duoime.core.model.catalog.ModelCatalog
import dev.duoime.core.model.catalog.ModelManifestValidationResult
import dev.duoime.core.model.catalog.VersionedActiveModel
import dev.duoime.core.model.catalog.VersionedModelStore
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/**
 * Origin of the currently resolved offline handwriting model.
 */
public enum class HandwritingModelSource {
    NONE,
    BUNDLED,
    USER_IMPORTED
}

/**
 * Resolved on-disk files and summary metadata for the active offline handwriting model.
 */
public data class HandwritingModelInfo(
    public val source: HandwritingModelSource,
    public val modelFile: File?,
    public val dictFile: File?,
    public val modelSizeBytes: Long = 0L,
    public val dictLineCount: Int = 0,
    public val modelId: String? = null,
    public val version: String? = null,
    public val adapterId: String? = null,
    public val canRollback: Boolean = false,
    public val incompatibleAdapterId: String? = null,
    public val hasBundledFallback: Boolean = false
) {
    public val isInstalled: Boolean
        get() = source != HandwritingModelSource.NONE &&
            incompatibleAdapterId == null &&
            modelFile != null &&
            dictFile != null
}

internal interface HandwritingAssetSource {
    fun list(): List<String>

    fun open(fileName: String): InputStream
}

private class AndroidHandwritingAssetSource(
    private val assetManager: AssetManager,
    private val rootPath: String
) : HandwritingAssetSource {
    override fun list(): List<String> = assetManager.list(rootPath)?.sorted().orEmpty()

    override fun open(fileName: String): InputStream = assetManager.open("$rootPath/$fileName")
}

/**
 * Extracts bundled PP-OCRv5 handwriting assets into `noBackupFilesDir/duoime/handwriting/bundled/<hash>/`
 * on first use and resolves active model paths preferring custom user-imported models in
 * `filesDir/duoime/handwriting/user/` over bundled assets.
 */
public object HandwritingWorkspaceInstaller {
    private const val BUNDLED_SUBDIR: String = "duoime/handwriting/bundled"
    private const val WORKSPACE_SUBDIR: String = "duoime/handwriting"
    private const val USER_SUBDIR: String = "duoime/handwriting/user"
    private const val READY_STAMP_FILE: String = ".extracted_ok"
    private const val HASH_HEX_LENGTH: Int = 16

    /**
     * Returns `noBackupFilesDir/duoime/handwriting/bundled`.
     */
    public fun bundledRootDir(context: Context): File =
        File(context.applicationContext.noBackupFilesDir, BUNDLED_SUBDIR)

    /**
     * Returns `filesDir/duoime/handwriting` housing versioned installs (`models/<id>/<ver>/`) and `active.json`.
     */
    public fun workspaceRootDir(context: Context): File = File(context.applicationContext.filesDir, WORKSPACE_SUBDIR)

    /**
     * Returns legacy `filesDir/duoime/handwriting/user` directory path (adopted automatically on upgrade).
     */
    public fun userModelDir(context: Context): File = File(context.applicationContext.filesDir, USER_SUBDIR)

    /**
     * Returns `true` when bundled PP-OCRv5 model assets exist inside this APK without extracting them.
     */
    public fun hasBundledAssets(context: Context): Boolean {
        val names = AndroidHandwritingAssetSource(
            assetManager = context.applicationContext.assets,
            rootPath = HandwritingEngineMetadata.ASSET_ROOT_PATH
        ).list()
        return HandwritingEngineMetadata.MODEL_FILE_NAME in names &&
            HandwritingEngineMetadata.DICT_FILE_NAME in names
    }

    /**
     * Resolves the active handwriting model on disk, extracting bundled APK assets on first use
     * if no valid user-imported model is present. Must NOT be called on the Android main thread.
     */
    public fun resolveActiveModel(context: Context): HandwritingModelInfo {
        val appContext = context.applicationContext
        val source = AndroidHandwritingAssetSource(
            assetManager = appContext.assets,
            rootPath = HandwritingEngineMetadata.ASSET_ROOT_PATH
        )
        return resolveActiveModelInternal(
            assetSource = source,
            bundledRoot = bundledRootDir(appContext),
            userDir = userModelDir(appContext)
        )
    }

    /**
     * Extracts (if needed) and returns the bundled `ppocrv5_dict.txt` file, or `null` if no
     * bundled model assets exist in the APK. Useful as fallback dictionary for single `.onnx` SAF
     * imports.
     */
    public fun ensureBundledDictionaryFile(context: Context): File? {
        val appContext = context.applicationContext
        val source = AndroidHandwritingAssetSource(
            assetManager = appContext.assets,
            rootPath = HandwritingEngineMetadata.ASSET_ROOT_PATH
        )
        return HandwritingWorkspaceManager.withLock {
            ensureBundledExtracted(assetSource = source, bundledRoot = bundledRootDir(appContext))?.dictFile
        }
    }

    /**
     * Inspects whether a user-imported model is currently active in the workspace.
     */
    public fun hasUserImportedModel(context: Context): Boolean =
        resolveActiveModel(context).source == HandwritingModelSource.USER_IMPORTED

    /**
     * Lightweight inspection of active model status for Settings UI without initializing ONNX Runtime.
     */
    public fun inspectModelStatus(context: Context): HandwritingModelInfo = resolveActiveModel(context)

    internal fun resolveActiveModelInternal(
        assetSource: HandwritingAssetSource,
        bundledRoot: File,
        userDir: File
    ): HandwritingModelInfo = HandwritingWorkspaceManager.withLock {
        val assetNames = assetSource.list()
        val hasBundled = HandwritingEngineMetadata.MODEL_FILE_NAME in assetNames &&
            HandwritingEngineMetadata.DICT_FILE_NAME in assetNames
        val workspaceRoot = userDir.parentFile ?: userDir

        VersionedModelStore.migrateLegacyUserDir(
            capabilityRoot = workspaceRoot,
            legacyUserDir = userDir,
            expectedCapability = ModelCapability.HANDWRITING
        ) { legacyDir ->
            val validated = inspectValidModelDir(legacyDir) ?: return@migrateLegacyUserDir null
            InstalledModelManifest(
                modelId = HandwritingEngineMetadata.LEGACY_MODEL_ID,
                version = VersionedModelStore.LEGACY_MIGRATED_VERSION,
                capability = ModelCapability.HANDWRITING,
                adapterId = ModelCatalog.ADAPTER_HANDWRITING_PPOCRV5,
                displayName = "Custom PP-OCRv5",
                licenseId = ModelCatalog.LICENSE_APACHE_2_0,
                sha256 = VersionedModelStore.sha256Hex(validated.modelFile),
                modelSizeBytes = validated.modelFile.length(),
                installedAtEpochMs = System.currentTimeMillis(),
                handwritingParams = HandwritingAdapterParams(
                    inputHeight = HandwritingEngineMetadata.INPUT_HEIGHT,
                    blankIndex = 0,
                    postSoftmax = true,
                    dictLineCount = validated.dictLines
                )
            )
        }

        when (val resolved = VersionedModelStore.resolveActive(workspaceRoot, ModelCapability.HANDWRITING)) {
            is VersionedActiveModel.Ready -> {
                val files = inspectValidModelDir(resolved.modelDir)
                if (files != null) {
                    return@withLock HandwritingModelInfo(
                        source = HandwritingModelSource.USER_IMPORTED,
                        modelFile = files.modelFile,
                        dictFile = files.dictFile,
                        modelSizeBytes = files.modelFile.length(),
                        dictLineCount = files.dictLines,
                        modelId = resolved.modelId,
                        version = resolved.version,
                        adapterId = resolved.manifest.adapterId,
                        canRollback = resolved.hasPrevious,
                        hasBundledFallback = hasBundled
                    )
                }
            }
            is VersionedActiveModel.Incompatible -> return@withLock HandwritingModelInfo(
                source = HandwritingModelSource.NONE,
                modelFile = null,
                dictFile = null,
                modelId = resolved.modelId,
                version = resolved.version,
                adapterId = resolved.adapterId,
                incompatibleAdapterId = resolved.adapterId,
                hasBundledFallback = hasBundled
            )
            VersionedActiveModel.None,
            is VersionedActiveModel.Invalid -> Unit
        }

        ensureBundledExtracted(assetSource, assetNames, bundledRoot)?.let { return@withLock it }
        HandwritingModelInfo(
            source = HandwritingModelSource.NONE,
            modelFile = null,
            dictFile = null,
            hasBundledFallback = hasBundled
        )
    }

    private fun ensureBundledExtracted(
        assetSource: HandwritingAssetSource,
        assetNames: List<String> = assetSource.list(),
        bundledRoot: File
    ): HandwritingModelInfo? {
        if (HandwritingEngineMetadata.MODEL_FILE_NAME !in assetNames ||
            HandwritingEngineMetadata.DICT_FILE_NAME !in assetNames
        ) {
            return null
        }

        val hash = computeAssetHash(assetSource, assetNames)
        val versionDir = File(bundledRoot, hash)
        val readyStamp = File(versionDir, READY_STAMP_FILE)
        val modelFile = File(versionDir, HandwritingEngineMetadata.MODEL_FILE_NAME)
        val dictFile = File(versionDir, HandwritingEngineMetadata.DICT_FILE_NAME)
        val bundledManifest = File(versionDir, HandwritingEngineMetadata.MANIFEST_FILE_NAME)

        if (!readyStamp.isFile || !modelFile.isFile || !dictFile.isFile) {
            extractBundledToVersionDir(assetSource, assetNames, bundledRoot, versionDir)
        }
        if (bundledManifest.isFile) {
            val rawManifest = bundledManifest.readText(Charsets.UTF_8)
            if (rawManifest.contains("\"schemaVersion\"")) {
                val manifestResult = InstalledModelManifestValidator.parseAndValidate(
                    rawManifest,
                    expectedCapability = ModelCapability.HANDWRITING
                )
                if (manifestResult !is ModelManifestValidationResult.Valid) {
                    return null
                }
            }
        }
        val inspected = inspectValidModelDir(versionDir) ?: return null
        return HandwritingModelInfo(
            source = HandwritingModelSource.BUNDLED,
            modelFile = inspected.modelFile,
            dictFile = inspected.dictFile,
            modelSizeBytes = inspected.modelFile.length(),
            dictLineCount = inspected.dictLines,
            modelId = ModelCatalog.PPOCRV5_HANDWRITING.modelId,
            version = ModelCatalog.PPOCRV5_HANDWRITING.version,
            adapterId = ModelCatalog.ADAPTER_HANDWRITING_PPOCRV5,
            hasBundledFallback = true
        )
    }

    private fun extractBundledToVersionDir(
        assetSource: HandwritingAssetSource,
        assetNames: List<String>,
        bundledRoot: File,
        versionDir: File
    ) {
        bundledRoot.mkdirs()
        val tempDir = File(bundledRoot, ".extract_${System.nanoTime()}")
        try {
            tempDir.mkdirs()
            val filesToCopy = listOfNotNull(
                HandwritingEngineMetadata.MODEL_FILE_NAME,
                HandwritingEngineMetadata.DICT_FILE_NAME,
                HandwritingEngineMetadata.MANIFEST_FILE_NAME.takeIf { it in assetNames }
            )
            for (name in filesToCopy) {
                copyAssetToFile(assetSource, name, File(tempDir, name))
            }
            File(tempDir, READY_STAMP_FILE).writeText("${versionDir.name}\n", Charsets.UTF_8)
            if (versionDir.exists()) {
                versionDir.deleteRecursively()
            }
            if (!tempDir.renameTo(versionDir)) {
                tempDir.copyRecursively(versionDir, overwrite = true)
                tempDir.deleteRecursively()
            }
            cleanupStaleBundledDirs(bundledRoot, keepName = versionDir.name)
        } finally {
            if (tempDir.exists()) {
                tempDir.deleteRecursively()
            }
        }
    }

    private fun copyAssetToFile(assetSource: HandwritingAssetSource, name: String, target: File) {
        assetSource.open(name).use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        }
    }

    private fun cleanupStaleBundledDirs(bundledRoot: File, keepName: String) {
        bundledRoot.listFiles().orEmpty()
            .filter { it.name != keepName }
            .forEach { it.deleteRecursively() }
    }

    private fun computeAssetHash(assetSource: HandwritingAssetSource, assetNames: List<String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        if (HandwritingEngineMetadata.MANIFEST_FILE_NAME in assetNames) {
            assetSource.open(HandwritingEngineMetadata.MANIFEST_FILE_NAME).use { input ->
                digest.update(input.readBytes())
            }
        } else {
            val buffer = ByteArray(16 * 1024)
            for (name in listOf(HandwritingEngineMetadata.MODEL_FILE_NAME, HandwritingEngineMetadata.DICT_FILE_NAME)) {
                updateDigestFromAsset(digest, assetSource, name, buffer)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }.take(HASH_HEX_LENGTH)
    }

    private fun updateDigestFromAsset(
        digest: MessageDigest,
        assetSource: HandwritingAssetSource,
        name: String,
        buffer: ByteArray
    ) {
        digest.update(name.toByteArray(Charsets.UTF_8))
        digest.update(0.toByte())
        assetSource.open(name).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
    }

    private data class ValidatedFiles(
        val modelFile: File,
        val dictFile: File,
        val dictLines: Int
    )

    @Suppress("TooGenericExceptionCaught")
    private fun inspectValidModelDir(dir: File): ValidatedFiles? {
        if (!dir.isDirectory) return null
        val model = File(dir, HandwritingEngineMetadata.MODEL_FILE_NAME)
        val dict = File(dir, HandwritingEngineMetadata.DICT_FILE_NAME)
        if (!model.isFile || !dict.isFile || !HandwritingWorkspaceManager.isPlausibleOnnxFile(model)) {
            return null
        }
        val lines = try {
            PpOcrV5Dictionary.fromFile(dict).lineCount
        } catch (_: Throwable) {
            return null
        }
        if (lines <= 0) return null
        return ValidatedFiles(modelFile = model, dictFile = dict, dictLines = lines)
    }
}
