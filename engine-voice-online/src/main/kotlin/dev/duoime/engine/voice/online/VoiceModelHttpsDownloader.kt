// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.voice.online

import dev.duoime.core.model.catalog.ModelArtifactSpec
import dev.duoime.core.model.catalog.ModelCapability
import dev.duoime.core.model.catalog.ModelCatalog
import dev.duoime.core.model.catalog.ModelCatalogEntry
import dev.duoime.model.download.ModelDownloadFailureReason
import dev.duoime.model.download.ModelDownloadResult
import dev.duoime.model.download.ResumableModelDownloader
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * Curated offline ONNX ASR models available for optional HTTPS download in the `online` flavor.
 */
public enum class VoiceDownloadableModelId {
    SENSE_VOICE_SMALL,
    PARAFORMER_ZH
}

/**
 * Single pinned file downloaded over HTTPS with mandatory streaming SHA-256 verification.
 */
public data class VoiceDownloadFileSpec(
    public val targetFileName: String,
    public val url: String,
    public val sha256Hex: String,
    public val expectedSizeBytes: Long,
    public val maxBytes: Long
)

/**
 * Catalog entry describing a pinned 2-file offline ASR model (`model.onnx` + `tokens.txt`).
 */
public data class VoiceDownloadCatalogEntry(
    public val id: VoiceDownloadableModelId,
    public val displayName: String,
    public val pinnedCommit: String,
    public val requiresFunAsrLicenseConsent: Boolean,
    public val modelFile: VoiceDownloadFileSpec,
    public val tokensFile: VoiceDownloadFileSpec
) {
    public val totalExpectedBytes: Long
        get() = modelFile.expectedSizeBytes + tokensFile.expectedSizeBytes
}

/**
 * Progress snapshot emitted during verified 2-file HTTPS download.
 */
public data class VoiceDownloadProgress(
    public val fileIndex: Int,
    public val totalFiles: Int,
    public val bytesDownloaded: Long,
    public val totalBytes: Long
) {
    public val fraction: Float
        get() = if (totalBytes > 0L) (bytesDownloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

/**
 * Failure categories for [VoiceModelHttpsDownloader].
 */
public enum class VoiceDownloadFailureReason {
    CONSENT_REQUIRED,
    UNSAFE_URL,
    NETWORK_ERROR,
    HTTP_ERROR,
    TIMEOUT,
    SIZE_LIMIT_EXCEEDED,
    SHA256_MISMATCH,
    IO_ERROR
}

/**
 * Result of downloading and SHA-256 verifying both model files into a staging directory.
 */
public sealed interface VoiceDownloadResult {
    public data class Success(
        public val modelFile: File,
        public val tokensFile: File
    ) : VoiceDownloadResult

    public data class Failure(
        public val reason: VoiceDownloadFailureReason,
        public val detail: String
    ) : VoiceDownloadResult

    public data object Cancelled : VoiceDownloadResult
}

/**
 * Direct 2-file HTTPS-only offline model downloader (`model.int8.onnx` + `tokens.txt`) delegating
 * to [ResumableModelDownloader] and code-pinned [ModelCatalog] metadata for HTTP `Range` /
 * `If-Range` resume, streaming SHA-256 digest verification, hard byte caps, HTTPS-only redirect
 * validation, and cooperative cancellation.
 */
public object VoiceModelHttpsDownloader {
    public const val MAX_MODEL_BYTES: Long = 320L * 1024L * 1024L
    public const val MAX_TOKENS_BYTES: Long = 8L * 1024L * 1024L

    public val SENSE_VOICE_SMALL: VoiceDownloadCatalogEntry = fromCatalogEntry(
        id = VoiceDownloadableModelId.SENSE_VOICE_SMALL,
        pinnedCommit = "2365baeacb507f821a0c8120fcee3d484dba7a07",
        catalogEntry = ModelCatalog.SENSE_VOICE_SMALL
    )

    public val PARAFORMER_ZH: VoiceDownloadCatalogEntry = fromCatalogEntry(
        id = VoiceDownloadableModelId.PARAFORMER_ZH,
        pinnedCommit = "def027084691107096b5ebba69785756d63de6c5",
        catalogEntry = ModelCatalog.PARAFORMER_ZH
    )

    public fun catalogEntry(id: VoiceDownloadableModelId): VoiceDownloadCatalogEntry = when (id) {
        VoiceDownloadableModelId.SENSE_VOICE_SMALL -> SENSE_VOICE_SMALL
        VoiceDownloadableModelId.PARAFORMER_ZH -> PARAFORMER_ZH
    }

    /**
     * Downloads and SHA-256 verifies both files of [entry] strictly over HTTPS into [destDir].
     * Entries requiring FunASR MODEL_LICENSE v1.1 consent fail closed unless
     * [licenseConsentAccepted] is explicitly `true`.
     */
    @Suppress("LongParameterList")
    public suspend fun downloadModelFiles(
        entry: VoiceDownloadCatalogEntry,
        destDir: File,
        licenseConsentAccepted: Boolean = false,
        preservePartialOnInterrupt: Boolean = false,
        onProgress: (VoiceDownloadProgress) -> Unit = {},
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ): VoiceDownloadResult = downloadModelFilesInternal(
        entry = entry,
        destDir = destDir,
        licenseConsentAccepted = licenseConsentAccepted,
        preservePartialOnInterrupt = preservePartialOnInterrupt,
        onProgress = onProgress,
        ioDispatcher = ioDispatcher,
        allowLocalHttpForTesting = false
    )

    @Suppress("LongParameterList")
    internal suspend fun downloadModelFilesInternal(
        entry: VoiceDownloadCatalogEntry,
        destDir: File,
        licenseConsentAccepted: Boolean = false,
        preservePartialOnInterrupt: Boolean = false,
        onProgress: (VoiceDownloadProgress) -> Unit,
        ioDispatcher: CoroutineDispatcher,
        allowLocalHttpForTesting: Boolean
    ): VoiceDownloadResult {
        val modelSpec = entry.modelFile.toArtifactSpec()
        val tokensSpec = entry.tokensFile.toArtifactSpec()
        val catalogEntry = ModelCatalogEntry(
            modelId = entry.id.name.lowercase(),
            version = entry.pinnedCommit,
            capability = ModelCapability.VOICE_OFFLINE,
            adapterId = when (entry.id) {
                VoiceDownloadableModelId.SENSE_VOICE_SMALL -> ModelCatalog.ADAPTER_VOICE_SENSEVOICE_CTC
                VoiceDownloadableModelId.PARAFORMER_ZH -> ModelCatalog.ADAPTER_VOICE_PARAFORMER
            },
            displayName = entry.displayName,
            sizeBytes = entry.totalExpectedBytes,
            licenseId = if (entry.requiresFunAsrLicenseConsent) {
                ModelCatalog.LICENSE_FUNASR_V1_1
            } else {
                ModelCatalog.LICENSE_APACHE_2_0
            },
            requiresUpfrontConsent = entry.requiresFunAsrLicenseConsent,
            artifacts = listOf(tokensSpec, modelSpec)
        )
        val forwardProgress: (dev.duoime.model.download.ModelDownloadProgress) -> Unit = { progress ->
            onProgress(
                VoiceDownloadProgress(
                    fileIndex = progress.fileIndex,
                    totalFiles = progress.totalFiles,
                    bytesDownloaded = progress.bytesDownloaded,
                    totalBytes = progress.totalBytes
                )
            )
        }
        val result = if (allowLocalHttpForTesting) {
            ResumableModelDownloader.downloadCatalogEntryForLoopbackTest(
                entry = catalogEntry,
                destDir = destDir,
                licenseConsentAccepted = licenseConsentAccepted,
                preservePartialOnInterrupt = preservePartialOnInterrupt,
                onProgress = forwardProgress,
                ioDispatcher = ioDispatcher
            )
        } else {
            ResumableModelDownloader.downloadCatalogEntry(
                entry = catalogEntry,
                destDir = destDir,
                licenseConsentAccepted = licenseConsentAccepted,
                preservePartialOnInterrupt = preservePartialOnInterrupt,
                onProgress = forwardProgress,
                ioDispatcher = ioDispatcher
            )
        }
        return when (result) {
            is ModelDownloadResult.Success -> {
                val modelOut = result.files[entry.modelFile.targetFileName]
                    ?: File(destDir, entry.modelFile.targetFileName)
                val tokensOut = result.files[entry.tokensFile.targetFileName]
                    ?: File(destDir, entry.tokensFile.targetFileName)
                VoiceDownloadResult.Success(modelFile = modelOut, tokensFile = tokensOut)
            }
            is ModelDownloadResult.Failure -> VoiceDownloadResult.Failure(
                reason = mapFailureReason(result.reason),
                detail = result.detail
            )
            ModelDownloadResult.Cancelled -> VoiceDownloadResult.Cancelled
        }
    }

    private fun fromCatalogEntry(
        id: VoiceDownloadableModelId,
        pinnedCommit: String,
        catalogEntry: ModelCatalogEntry
    ): VoiceDownloadCatalogEntry {
        val modelSpec = catalogEntry.artifacts.first { it.targetFileName == "model.onnx" }
        val tokensSpec = catalogEntry.artifacts.first { it.targetFileName == "tokens.txt" }
        return VoiceDownloadCatalogEntry(
            id = id,
            displayName = catalogEntry.displayName,
            pinnedCommit = pinnedCommit,
            requiresFunAsrLicenseConsent = catalogEntry.requiresUpfrontConsent,
            modelFile = VoiceDownloadFileSpec(
                targetFileName = modelSpec.targetFileName,
                url = modelSpec.url,
                sha256Hex = modelSpec.sha256Hex,
                expectedSizeBytes = modelSpec.expectedSizeBytes,
                maxBytes = modelSpec.maxBytes
            ),
            tokensFile = VoiceDownloadFileSpec(
                targetFileName = tokensSpec.targetFileName,
                url = tokensSpec.url,
                sha256Hex = tokensSpec.sha256Hex,
                expectedSizeBytes = tokensSpec.expectedSizeBytes,
                maxBytes = tokensSpec.maxBytes
            )
        )
    }

    private fun VoiceDownloadFileSpec.toArtifactSpec(): ModelArtifactSpec = ModelArtifactSpec(
        targetFileName = targetFileName,
        url = url,
        sha256Hex = sha256Hex,
        expectedSizeBytes = expectedSizeBytes,
        maxBytes = maxBytes
    )

    private fun mapFailureReason(reason: ModelDownloadFailureReason): VoiceDownloadFailureReason = when (reason) {
        ModelDownloadFailureReason.CONSENT_REQUIRED -> VoiceDownloadFailureReason.CONSENT_REQUIRED
        ModelDownloadFailureReason.UNSAFE_URL -> VoiceDownloadFailureReason.UNSAFE_URL
        ModelDownloadFailureReason.NETWORK_ERROR -> VoiceDownloadFailureReason.NETWORK_ERROR
        ModelDownloadFailureReason.HTTP_ERROR -> VoiceDownloadFailureReason.HTTP_ERROR
        ModelDownloadFailureReason.TIMEOUT -> VoiceDownloadFailureReason.TIMEOUT
        ModelDownloadFailureReason.SIZE_LIMIT_EXCEEDED -> VoiceDownloadFailureReason.SIZE_LIMIT_EXCEEDED
        ModelDownloadFailureReason.SHA256_MISMATCH -> VoiceDownloadFailureReason.SHA256_MISMATCH
        ModelDownloadFailureReason.IO_ERROR -> VoiceDownloadFailureReason.IO_ERROR
    }
}
