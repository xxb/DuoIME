// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.model.catalog

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Required adapter contract parameters for `ppocrv5-ctc-v1` offline handwriting models.
 */
@Serializable
public data class HandwritingAdapterParams(
    val inputHeight: Int,
    val blankIndex: Int,
    val postSoftmax: Boolean,
    val dictLineCount: Int
)

/**
 * Required adapter contract parameters for offline ONNX voice models (`sense-voice-ctc-v1`,
 * `paraformer-zh-v1`). [hasCmvn] must always be `true`.
 */
@Serializable
public data class VoiceAdapterParams(
    val melBins: Int,
    val lfrWindowSize: Int,
    val lfrWindowShift: Int,
    val vocabSize: Int,
    val hasCmvn: Boolean
)

/**
 * Schema-versioned persisted `manifest.json` written inside each installed model directory
 * (`<capability>/models/<modelId>/<version>/manifest.json`).
 */
@Serializable
public data class InstalledModelManifest(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val modelId: String,
    val version: String,
    val capability: ModelCapability,
    val adapterId: String,
    val displayName: String,
    val licenseId: String,
    val sha256: String,
    val modelSizeBytes: Long,
    val installedAtEpochMs: Long,
    val handwritingParams: HandwritingAdapterParams? = null,
    val voiceParams: VoiceAdapterParams? = null
) {
    public companion object {
        public const val CURRENT_SCHEMA_VERSION: Int = 1
    }
}

/**
 * Result of fail-closed runtime `manifest.json` validation.
 */
public sealed interface ModelManifestValidationResult {
    public data class Valid(val manifest: InstalledModelManifest) : ModelManifestValidationResult

    public data class IncompatibleAdapter(
        val adapterId: String,
        val detail: String
    ) : ModelManifestValidationResult

    public data class Invalid(val detail: String) : ModelManifestValidationResult
}

/**
 * Fail-closed JSON codec and runtime validator for [InstalledModelManifest].
 */
public object InstalledModelManifestValidator {
    private const val HANDWRITING_INPUT_HEIGHT: Int = 48
    private const val HANDWRITING_BLANK_INDEX: Int = 0
    private const val MIN_HANDWRITING_DICT_LINES: Int = 10
    private const val VOICE_MEL_BINS: Int = 80
    private const val MIN_VOICE_VOCAB_SIZE: Int = 10

    private val SAFE_SEGMENT_REGEX: Regex = Regex("^[A-Za-z0-9._-]{1,96}$")
    private val SHA256_REGEX: Regex = Regex("^[0-9a-fA-F]{64}$")

    private val jsonCodec: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    public fun encodeJson(manifest: InstalledModelManifest): String = jsonCodec.encodeToString(manifest) + "\n"

    @Suppress("TooGenericExceptionCaught")
    public fun parseAndValidate(
        rawJson: String,
        expectedCapability: ModelCapability? = null
    ): ModelManifestValidationResult {
        val decoded = try {
            jsonCodec.decodeFromString<InstalledModelManifest>(rawJson)
        } catch (err: Exception) {
            return ModelManifestValidationResult.Invalid(
                "Malformed manifest JSON: ${err.message ?: err::class.simpleName.orEmpty()}"
            )
        }
        return validate(decoded, expectedCapability)
    }

    public fun validate(
        manifest: InstalledModelManifest,
        expectedCapability: ModelCapability? = null
    ): ModelManifestValidationResult {
        val headerErr = validateHeaderFields(manifest, expectedCapability)
        if (headerErr != null) {
            return ModelManifestValidationResult.Invalid(headerErr)
        }
        if (manifest.adapterId !in ModelCatalog.SUPPORTED_ADAPTER_IDS) {
            return ModelManifestValidationResult.IncompatibleAdapter(
                adapterId = manifest.adapterId,
                detail = "Unsupported model adapterId '${manifest.adapterId}'"
            )
        }
        return when (manifest.adapterId) {
            ModelCatalog.ADAPTER_HANDWRITING_PPOCRV5 -> validateHandwritingManifest(manifest)
            ModelCatalog.ADAPTER_VOICE_SENSEVOICE_CTC,
            ModelCatalog.ADAPTER_VOICE_PARAFORMER -> validateVoiceManifest(manifest)
            else -> ModelManifestValidationResult.IncompatibleAdapter(
                adapterId = manifest.adapterId,
                detail = "Unsupported model adapterId '${manifest.adapterId}'"
            )
        }
    }

    private fun validateHeaderFields(manifest: InstalledModelManifest, expectedCapability: ModelCapability?): String? =
        when {
            manifest.schemaVersion != InstalledModelManifest.CURRENT_SCHEMA_VERSION ->
                "Unsupported manifest schemaVersion ${manifest.schemaVersion}"
            !isSafeSegment(manifest.modelId) ->
                "Invalid manifest modelId '${manifest.modelId}'"
            !isSafeSegment(manifest.version) ->
                "Invalid manifest version '${manifest.version}'"
            manifest.adapterId.isBlank() ->
                "Manifest adapterId must not be blank"
            manifest.displayName.isBlank() ->
                "Manifest displayName must not be blank"
            manifest.licenseId.isBlank() ->
                "Manifest licenseId must not be blank"
            !SHA256_REGEX.matches(manifest.sha256.trim()) ->
                "Invalid manifest sha256 digest"
            manifest.modelSizeBytes <= 0L ->
                "Manifest modelSizeBytes must be > 0"
            expectedCapability != null && manifest.capability != expectedCapability ->
                "Manifest capability ${manifest.capability} does not match expected $expectedCapability"
            else -> null
        }

    private fun validateHandwritingManifest(manifest: InstalledModelManifest): ModelManifestValidationResult {
        if (manifest.capability != ModelCapability.HANDWRITING) {
            return ModelManifestValidationResult.Invalid(
                "Adapter ${manifest.adapterId} requires HANDWRITING capability"
            )
        }
        val params = manifest.handwritingParams
            ?: return ModelManifestValidationResult.Invalid("Missing required handwritingParams")
        val error = when {
            params.inputHeight != HANDWRITING_INPUT_HEIGHT ->
                "Handwriting inputHeight must be $HANDWRITING_INPUT_HEIGHT, got ${params.inputHeight}"
            params.blankIndex != HANDWRITING_BLANK_INDEX ->
                "Handwriting blankIndex must be $HANDWRITING_BLANK_INDEX, got ${params.blankIndex}"
            !params.postSoftmax ->
                "Handwriting adapter requires postSoftmax=true"
            params.dictLineCount < MIN_HANDWRITING_DICT_LINES ->
                "Handwriting dictLineCount must be >= $MIN_HANDWRITING_DICT_LINES"
            else -> null
        }
        return if (error != null) {
            ModelManifestValidationResult.Invalid(error)
        } else {
            ModelManifestValidationResult.Valid(manifest)
        }
    }

    private fun validateVoiceManifest(manifest: InstalledModelManifest): ModelManifestValidationResult {
        if (manifest.capability != ModelCapability.VOICE_OFFLINE) {
            return ModelManifestValidationResult.Invalid(
                "Adapter ${manifest.adapterId} requires VOICE_OFFLINE capability"
            )
        }
        val params = manifest.voiceParams
            ?: return ModelManifestValidationResult.Invalid("Missing required voiceParams")
        val error = when {
            params.melBins != VOICE_MEL_BINS ->
                "Voice melBins must be $VOICE_MEL_BINS, got ${params.melBins}"
            params.lfrWindowSize <= 0 ->
                "Voice lfrWindowSize must be > 0"
            params.lfrWindowShift <= 0 ->
                "Voice lfrWindowShift must be > 0"
            params.vocabSize < MIN_VOICE_VOCAB_SIZE ->
                "Voice vocabSize must be >= $MIN_VOICE_VOCAB_SIZE"
            !params.hasCmvn ->
                "Voice model requires non-empty CMVN metadata (hasCmvn=true)"
            else -> null
        }
        return if (error != null) {
            ModelManifestValidationResult.Invalid(error)
        } else {
            ModelManifestValidationResult.Valid(manifest)
        }
    }

    internal fun isSafeSegment(segment: String): Boolean =
        SAFE_SEGMENT_REGEX.matches(segment) && segment != "." && segment != ".." && !segment.contains("..")
}
