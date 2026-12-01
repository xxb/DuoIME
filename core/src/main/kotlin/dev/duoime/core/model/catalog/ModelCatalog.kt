// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.model.catalog

/**
 * Runtime engine capability served by an entry in [ModelCatalog].
 */
public enum class ModelCapability {
    HANDWRITING,
    VOICE_OFFLINE
}

/**
 * Single verified artifact downloaded or imported for a cataloged on-device model.
 */
public data class ModelArtifactSpec(
    val targetFileName: String,
    val url: String,
    val sha256Hex: String,
    val expectedSizeBytes: Long,
    val maxBytes: Long
)

/**
 * Versioned on-device model descriptor shared across offline SAF import instructions and
 * optional HTTPS downloaders (`:model-download`). Zero network code lives in `:core`.
 */
public data class ModelCatalogEntry(
    val modelId: String,
    val version: String,
    val capability: ModelCapability,
    val adapterId: String,
    val displayName: String,
    val sizeBytes: Long,
    val licenseId: String,
    val requiresUpfrontConsent: Boolean,
    val artifacts: List<ModelArtifactSpec>
)

/**
 * Code-pinned catalog of curated on-device handwriting and offline voice models.
 * Same-family upgrades update catalog entries, whereas cross-family model architectures
 * introduce a distinct [ModelCatalogEntry.adapterId] checked by [InstalledModelManifestValidator].
 */
public object ModelCatalog {
    public const val SCHEMA_VERSION: Int = 1

    public const val ADAPTER_HANDWRITING_PPOCRV5: String = "ppocrv5-ctc-v1"
    public const val ADAPTER_VOICE_SENSEVOICE_CTC: String = "sense-voice-ctc-v1"
    public const val ADAPTER_VOICE_PARAFORMER: String = "paraformer-zh-v1"

    public const val LICENSE_APACHE_2_0: String = "Apache-2.0"
    public const val LICENSE_FUNASR_V1_1: String = "funasr_model_license_v1_1"

    private const val MAX_HANDWRITING_ONNX_BYTES: Long = 128L * 1024L * 1024L
    private const val MAX_HANDWRITING_DICT_BYTES: Long = 4L * 1024L * 1024L
    private const val MAX_VOICE_ONNX_BYTES: Long = 320L * 1024L * 1024L
    private const val MAX_VOICE_TOKENS_BYTES: Long = 8L * 1024L * 1024L

    private const val PPOCRV5_ONNX_BYTES: Long = 16_534_782L
    private const val PPOCRV5_DICT_BYTES: Long = 74_012L
    private const val SENSE_VOICE_ONNX_BYTES: Long = 239_233_841L
    private const val SENSE_VOICE_TOKENS_BYTES: Long = 315_894L
    private const val PARAFORMER_ONNX_BYTES: Long = 243_371_218L
    private const val PARAFORMER_TOKENS_BYTES: Long = 75_756L

    public val SUPPORTED_ADAPTER_IDS: Set<String> = setOf(
        ADAPTER_HANDWRITING_PPOCRV5,
        ADAPTER_VOICE_SENSEVOICE_CTC,
        ADAPTER_VOICE_PARAFORMER
    )

    public val PPOCRV5_HANDWRITING: ModelCatalogEntry = ModelCatalogEntry(
        modelId = "ppocrv5-mobile-rec",
        version = "ed152b8",
        capability = ModelCapability.HANDWRITING,
        adapterId = ADAPTER_HANDWRITING_PPOCRV5,
        displayName = "PP-OCRv5 Mobile",
        sizeBytes = PPOCRV5_ONNX_BYTES + PPOCRV5_DICT_BYTES,
        licenseId = LICENSE_APACHE_2_0,
        requiresUpfrontConsent = false,
        artifacts = listOf(
            ModelArtifactSpec(
                targetFileName = "inference.onnx",
                url = "https://huggingface.co/PaddlePaddle/PP-OCRv5_mobile_rec_onnx" +
                    "/resolve/ed152b8b495f84de93cda5709d768548a9127622/inference.onnx",
                sha256Hex = "da72dc72ca4dc220df0dfde68c1dedc31c58d3e76a25871122e5056227d50092",
                expectedSizeBytes = PPOCRV5_ONNX_BYTES,
                maxBytes = MAX_HANDWRITING_ONNX_BYTES
            ),
            ModelArtifactSpec(
                targetFileName = "ppocrv5_dict.txt",
                url = "https://raw.githubusercontent.com/PaddlePaddle/PaddleOCR" +
                    "/a38c087bcb2579f9ccc2068aea02ec893b1c2311/ppocr/utils/dict/ppocrv5_dict.txt",
                sha256Hex = "d1979e9f794c464c0d2e0b70a7fe14dd978e9dc644c0e71f14158cdf8342af1b",
                expectedSizeBytes = PPOCRV5_DICT_BYTES,
                maxBytes = MAX_HANDWRITING_DICT_BYTES
            )
        )
    )

    public val SENSE_VOICE_SMALL: ModelCatalogEntry = ModelCatalogEntry(
        modelId = "sense-voice-small",
        version = "2024-07-17-int8",
        capability = ModelCapability.VOICE_OFFLINE,
        adapterId = ADAPTER_VOICE_SENSEVOICE_CTC,
        displayName = "SenseVoice-Small",
        sizeBytes = SENSE_VOICE_ONNX_BYTES + SENSE_VOICE_TOKENS_BYTES,
        licenseId = LICENSE_FUNASR_V1_1,
        requiresUpfrontConsent = true,
        artifacts = listOf(
            ModelArtifactSpec(
                targetFileName = "model.onnx",
                url = "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17" +
                    "/resolve/2365baeacb507f821a0c8120fcee3d484dba7a07/model.int8.onnx",
                sha256Hex = "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51",
                expectedSizeBytes = SENSE_VOICE_ONNX_BYTES,
                maxBytes = MAX_VOICE_ONNX_BYTES
            ),
            ModelArtifactSpec(
                targetFileName = "tokens.txt",
                url = "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17" +
                    "/resolve/2365baeacb507f821a0c8120fcee3d484dba7a07/tokens.txt",
                sha256Hex = "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc",
                expectedSizeBytes = SENSE_VOICE_TOKENS_BYTES,
                maxBytes = MAX_VOICE_TOKENS_BYTES
            )
        )
    )

    public val PARAFORMER_ZH: ModelCatalogEntry = ModelCatalogEntry(
        modelId = "paraformer-zh",
        version = "2023-09-14-int8",
        capability = ModelCapability.VOICE_OFFLINE,
        adapterId = ADAPTER_VOICE_PARAFORMER,
        displayName = "Paraformer-zh",
        sizeBytes = PARAFORMER_ONNX_BYTES + PARAFORMER_TOKENS_BYTES,
        licenseId = LICENSE_APACHE_2_0,
        requiresUpfrontConsent = false,
        artifacts = listOf(
            ModelArtifactSpec(
                targetFileName = "model.onnx",
                url = "https://huggingface.co/csukuangfj/sherpa-onnx-paraformer-zh-2023-09-14" +
                    "/resolve/def027084691107096b5ebba69785756d63de6c5/model.int8.onnx",
                sha256Hex = "f36a0433bcf096bd6d6f11b80a3ac8bed110bdca632fe0d731df8d1a84475945",
                expectedSizeBytes = PARAFORMER_ONNX_BYTES,
                maxBytes = MAX_VOICE_ONNX_BYTES
            ),
            ModelArtifactSpec(
                targetFileName = "tokens.txt",
                url = "https://huggingface.co/csukuangfj/sherpa-onnx-paraformer-zh-2023-09-14" +
                    "/resolve/def027084691107096b5ebba69785756d63de6c5/tokens.txt",
                sha256Hex = "59aba8873a2ed1e122c25fee421e25f283b63290efbde85c1f01a853d83cb6e6",
                expectedSizeBytes = PARAFORMER_TOKENS_BYTES,
                maxBytes = MAX_VOICE_TOKENS_BYTES
            )
        )
    )

    public val entries: List<ModelCatalogEntry> = listOf(
        PPOCRV5_HANDWRITING,
        SENSE_VOICE_SMALL,
        PARAFORMER_ZH
    )

    public fun entriesFor(capability: ModelCapability): List<ModelCatalogEntry> =
        entries.filter { it.capability == capability }

    public fun findById(modelId: String): ModelCatalogEntry? = entries.firstOrNull { it.modelId == modelId }

    public fun find(modelId: String, version: String): ModelCatalogEntry? =
        entries.firstOrNull { it.modelId == modelId && it.version == version }
}
