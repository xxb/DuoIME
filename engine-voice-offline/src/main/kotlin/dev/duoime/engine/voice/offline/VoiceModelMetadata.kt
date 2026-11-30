// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.voice.offline

import java.io.File
import java.io.InputStream

/**
 * Supported offline ONNX ASR model architectures dispatched via embedded ONNX custom metadata.
 */
public enum class VoiceModelArchitecture(public val metadataKey: String) {
    SENSE_VOICE_CTC("sense_voice_ctc"),
    PARAFORMER("paraformer");

    public companion object {
        public fun fromMetadataKey(raw: String?): VoiceModelArchitecture? {
            val normalized = raw?.trim()?.lowercase().orEmpty()
            return when {
                normalized.contains("sense_voice") -> SENSE_VOICE_CTC
                normalized.contains("paraformer") -> PARAFORMER
                else -> null
            }
        }
    }
}

/**
 * License classification displayed in DuoIME Settings for installed offline voice models.
 */
public enum class VoiceModelLicenseId(public val wireKey: String) {
    FUNASR_MODEL_LICENSE_V1_1("funasr_model_license_v1_1"),
    APACHE_2_0("apache_2_0"),
    UNKNOWN("unknown");

    public companion object {
        public fun fromWireKey(raw: String?): VoiceModelLicenseId =
            entries.firstOrNull { it.wireKey.equals(raw?.trim(), ignoreCase = true) } ?: UNKNOWN

        public fun defaultFor(architecture: VoiceModelArchitecture): VoiceModelLicenseId = when (architecture) {
            VoiceModelArchitecture.SENSE_VOICE_CTC -> FUNASR_MODEL_LICENSE_V1_1
            VoiceModelArchitecture.PARAFORMER -> APACHE_2_0
        }
    }
}

/**
 * Lightweight persisted manifest (`manifest.json`) stored beside an imported offline voice model
 * so Settings UI can inspect installed model details without initializing ONNX Runtime.
 */
public data class VoiceModelManifest(
    public val architecture: VoiceModelArchitecture,
    public val modelType: String,
    public val displayName: String,
    public val modelSizeBytes: Long,
    public val vocabSize: Int,
    public val licenseId: VoiceModelLicenseId,
    public val installedAtEpochMs: Long
) {
    public fun toJson(): String = buildString {
        append('{')
        append("\"schemaVersion\":").append(SCHEMA_VERSION).append(',')
        append("\"architecture\":\"").append(escapeJson(architecture.metadataKey)).append("\",")
        append("\"modelType\":\"").append(escapeJson(modelType)).append("\",")
        append("\"displayName\":\"").append(escapeJson(displayName)).append("\",")
        append("\"modelSizeBytes\":").append(modelSizeBytes).append(',')
        append("\"vocabSize\":").append(vocabSize).append(',')
        append("\"licenseId\":\"").append(escapeJson(licenseId.wireKey)).append("\",")
        append("\"installedAtEpochMs\":").append(installedAtEpochMs)
        append('}')
    }

    public companion object {
        public const val SCHEMA_VERSION: Int = 1

        public fun defaultDisplayName(architecture: VoiceModelArchitecture): String = when (architecture) {
            VoiceModelArchitecture.SENSE_VOICE_CTC -> "SenseVoice-Small"
            VoiceModelArchitecture.PARAFORMER -> "Paraformer-zh"
        }

        public fun parseJson(raw: String): VoiceModelManifest? {
            val archRaw = extractStringField(raw, "architecture") ?: return null
            val arch = VoiceModelArchitecture.fromMetadataKey(archRaw) ?: return null
            val modelType = extractStringField(raw, "modelType") ?: arch.metadataKey
            val displayName = extractStringField(raw, "displayName") ?: defaultDisplayName(arch)
            val modelSizeBytes = extractLongField(raw, "modelSizeBytes") ?: return null
            val vocabSize = extractLongField(raw, "vocabSize")?.toInt() ?: return null
            val licenseId = VoiceModelLicenseId.fromWireKey(extractStringField(raw, "licenseId"))
            val installedAt = extractLongField(raw, "installedAtEpochMs") ?: 0L
            if (modelSizeBytes <= 0L || vocabSize <= 0) return null
            return VoiceModelManifest(
                architecture = arch,
                modelType = modelType,
                displayName = displayName,
                modelSizeBytes = modelSizeBytes,
                vocabSize = vocabSize,
                licenseId = licenseId,
                installedAtEpochMs = installedAt
            )
        }

        private fun escapeJson(value: String): String = buildString(value.length) {
            for (ch in value) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(ch)
                }
            }
        }

        private fun extractStringField(json: String, key: String): String? {
            val regex = Regex(""""$key"\s*:\s*"((?:[^"\\]|\\.)*)"""")
            val rawVal = regex.find(json)?.groupValues?.getOrNull(1) ?: return null
            return unescapeJson(rawVal)
        }

        private fun extractLongField(json: String, key: String): Long? {
            val regex = Regex(""""$key"\s*:\s*(-?\d+)""")
            return regex.find(json)?.groupValues?.getOrNull(1)?.toLongOrNull()
        }

        private fun unescapeJson(raw: String): String = buildString(raw.length) {
            var i = 0
            while (i < raw.length) {
                val ch = raw[i]
                if (ch == '\\' && i + 1 < raw.length) {
                    when (val next = raw[i + 1]) {
                        '\\' -> append('\\')
                        '"' -> append('"')
                        'n' -> append('\n')
                        'r' -> append('\r')
                        't' -> append('\t')
                        else -> append(next)
                    }
                    i += 2
                } else {
                    append(ch)
                    i++
                }
            }
        }
    }
}

/**
 * Vocabulary parsed from a `sherpa-onnx` `tokens.txt` file (`<token> <id>` or one-token-per-line).
 */
public class VoiceTokens(
    private val idToToken: Array<String>
) {
    public val size: Int
        get() = idToToken.size

    public fun tokenAt(id: Int): String = if (id in idToToken.indices) idToToken[id] else ""

    public fun findId(token: String): Int = idToToken.indexOfFirst { it == token }

    public companion object {
        public const val MIN_TOKEN_COUNT: Int = 10
        public const val MAX_VOCAB_SIZE: Int = 250_000

        public fun fromFile(file: File): VoiceTokens = file.inputStream().use(::fromStream)

        public fun fromStream(inputStream: InputStream): VoiceTokens {
            val lines = inputStream.bufferedReader(Charsets.UTF_8).useLines { seq ->
                val collected = ArrayList<String>()
                for (raw in seq) {
                    val trimmed = raw.trimEnd('\r', '\n')
                    if (trimmed.isEmpty()) continue
                    require(collected.size < MAX_VOCAB_SIZE) {
                        "tokens.txt exceeds maximum supported vocabulary size ($MAX_VOCAB_SIZE)"
                    }
                    collected.add(trimmed)
                }
                collected
            }
            return fromLines(lines)
        }

        public fun fromLines(lines: List<String>): VoiceTokens {
            require(lines.size <= MAX_VOCAB_SIZE) {
                "tokens.txt exceeds maximum supported vocabulary size ($MAX_VOCAB_SIZE)"
            }
            val parsed = LinkedHashMap<Int, String>(lines.size)
            var maxId = -1
            for ((idx, rawLine) in lines.withIndex()) {
                val (token, id) = parseTokenLine(rawLine, idx)
                require(id in 0 until MAX_VOCAB_SIZE) {
                    "Token ID $id exceeds maximum supported vocabulary size ($MAX_VOCAB_SIZE)"
                }
                parsed[id] = token
                if (id > maxId) maxId = id
            }
            require(maxId >= 0) { "tokens.txt contains no valid token entries" }
            val table = Array(maxId + 1) { id -> parsed[id].orEmpty() }
            return VoiceTokens(table)
        }

        private fun parseTokenLine(rawLine: String, fallbackIdx: Int): Pair<String, Int> {
            val withoutEol = rawLine.trimEnd('\r', '\n')
            val trimmedRight = withoutEol.trimEnd(' ', '\t')
            if (trimmedRight.isEmpty()) return withoutEol to fallbackIdx
            val sepIdx = trimmedRight.lastIndexOfAny(charArrayOf(' ', '\t'))
            val explicitId = if (sepIdx >= 0) trimmedRight.substring(sepIdx + 1).toIntOrNull() else null
            if (explicitId == null || explicitId < 0) return withoutEol to fallbackIdx
            val token = if (sepIdx == 0) " " else trimmedRight.substring(0, sepIdx)
            return token to explicitId
        }
    }
}

/**
 * Parsed embedded ONNX custom metadata (`OrtSession.getMetadata().getCustomMetadata()`) governing
 * feature extraction, CMVN, language/ITN IDs, and decoder dispatch.
 */
public data class VoiceOnnxMetadata(
    public val architecture: VoiceModelArchitecture,
    public val modelType: String,
    public val vocabSize: Int,
    public val blankId: Int = 0,
    public val eosId: Int = DEFAULT_PARAFORMER_EOS_ID,
    public val lfrWindowSize: Int = LfrCmvnProcessor.DEFAULT_LFR_WINDOW_SIZE,
    public val lfrWindowShift: Int = LfrCmvnProcessor.DEFAULT_LFR_WINDOW_SHIFT,
    public val normalizeSamples: Boolean = false,
    public val negMean: FloatArray = FloatArray(0),
    public val invStddev: FloatArray = FloatArray(0),
    public val langAutoId: Int = DEFAULT_LANG_AUTO,
    public val langZhId: Int = DEFAULT_LANG_ZH,
    public val langEnId: Int = DEFAULT_LANG_EN,
    public val withItnId: Int = DEFAULT_WITH_ITN,
    public val withoutItnId: Int = DEFAULT_WITHOUT_ITN
) {
    public val featureDim: Int
        get() = lfrWindowSize * KaldiFbankExtractor.DEFAULT_NUM_MEL_BINS

    public val hasCmvn: Boolean
        get() = negMean.size == featureDim && invStddev.size == featureDim

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VoiceOnnxMetadata) return false
        return equalsCoreFields(other) && equalsLangAndCmvn(other)
    }

    private fun equalsCoreFields(other: VoiceOnnxMetadata): Boolean = architecture == other.architecture &&
        modelType == other.modelType &&
        vocabSize == other.vocabSize &&
        blankId == other.blankId &&
        eosId == other.eosId &&
        lfrWindowSize == other.lfrWindowSize &&
        lfrWindowShift == other.lfrWindowShift &&
        normalizeSamples == other.normalizeSamples

    private fun equalsLangAndCmvn(other: VoiceOnnxMetadata): Boolean = negMean.contentEquals(other.negMean) &&
        invStddev.contentEquals(other.invStddev) &&
        langAutoId == other.langAutoId &&
        langZhId == other.langZhId &&
        langEnId == other.langEnId &&
        withItnId == other.withItnId &&
        withoutItnId == other.withoutItnId

    override fun hashCode(): Int {
        var result = architecture.hashCode()
        result = 31 * result + modelType.hashCode()
        result = 31 * result + vocabSize
        result = 31 * result + blankId
        result = 31 * result + eosId
        result = 31 * result + lfrWindowSize
        result = 31 * result + lfrWindowShift
        result = 31 * result + normalizeSamples.hashCode()
        result = 31 * result + negMean.contentHashCode()
        result = 31 * result + invStddev.contentHashCode()
        result = 31 * result + langAutoId
        result = 31 * result + langZhId
        result = 31 * result + langEnId
        result = 31 * result + withItnId
        result = 31 * result + withoutItnId
        return result
    }

    public companion object {
        public const val DEFAULT_LANG_AUTO: Int = 0
        public const val DEFAULT_LANG_ZH: Int = 3
        public const val DEFAULT_LANG_EN: Int = 4
        public const val DEFAULT_WITH_ITN: Int = 14
        public const val DEFAULT_WITHOUT_ITN: Int = 15
        public const val DEFAULT_PARAFORMER_EOS_ID: Int = 2

        public fun parse(
            customMetadata: Map<String, String>,
            inputNames: Set<String>,
            tokens: VoiceTokens
        ): VoiceOnnxMetadata? {
            val rawType = customMetadata["model_type"]?.trim().orEmpty()
            val arch = VoiceModelArchitecture.fromMetadataKey(rawType)
                ?: inferArchitectureFromInputs(inputNames)
                ?: return null
            val lfrWindow =
                parseIntOrDefault(customMetadata, "lfr_window_size", LfrCmvnProcessor.DEFAULT_LFR_WINDOW_SIZE)
            val lfrShift =
                parseIntOrDefault(customMetadata, "lfr_window_shift", LfrCmvnProcessor.DEFAULT_LFR_WINDOW_SHIFT)
            if (lfrWindow <= 0 || lfrShift <= 0) return null

            val expectedDim = lfrWindow * KaldiFbankExtractor.DEFAULT_NUM_MEL_BINS
            val (negMean, invStddev) = parseCmvnPair(customMetadata, expectedDim) ?: return null
            val blankDefault = tokens.findId("<blank>").takeIf { it >= 0 } ?: 0
            val eosId = tokens.findId("</s>").takeIf { it >= 0 } ?: DEFAULT_PARAFORMER_EOS_ID
            val normalizeRaw = customMetadata["normalize_samples"]?.trim()?.lowercase()

            return VoiceOnnxMetadata(
                architecture = arch,
                modelType = rawType.ifEmpty { arch.metadataKey },
                vocabSize = parseIntOrDefault(customMetadata, "vocab_size", tokens.size),
                blankId = parseIntOrDefault(customMetadata, "blank_id", blankDefault),
                eosId = eosId,
                lfrWindowSize = lfrWindow,
                lfrWindowShift = lfrShift,
                normalizeSamples = normalizeRaw == "1" || normalizeRaw == "true",
                negMean = negMean,
                invStddev = invStddev,
                langAutoId = parseIntOrDefault(customMetadata, "lang_auto", DEFAULT_LANG_AUTO),
                langZhId = parseIntOrDefault(customMetadata, "lang_zh", DEFAULT_LANG_ZH),
                langEnId = parseIntOrDefault(customMetadata, "lang_en", DEFAULT_LANG_EN),
                withItnId = parseIntOrDefault(customMetadata, "with_itn", DEFAULT_WITH_ITN),
                withoutItnId = parseIntOrDefault(customMetadata, "without_itn", DEFAULT_WITHOUT_ITN)
            )
        }

        private fun parseIntOrDefault(map: Map<String, String>, key: String, defaultValue: Int): Int =
            map[key]?.trim()?.toIntOrNull() ?: defaultValue

        private fun parseCmvnPair(map: Map<String, String>, expectedDim: Int): Pair<FloatArray, FloatArray>? {
            val negMean = parseFloatVector(map["neg_mean"]) ?: return null
            val invStddev = parseFloatVector(map["inv_stddev"]) ?: return null
            val validSize = negMean.size == invStddev.size && (negMean.isEmpty() || negMean.size == expectedDim)
            return if (validSize) negMean to invStddev else null
        }

        private fun inferArchitectureFromInputs(inputNames: Set<String>): VoiceModelArchitecture? = when {
            "x" in inputNames && "language" in inputNames && "text_norm" in inputNames ->
                VoiceModelArchitecture.SENSE_VOICE_CTC
            "speech" in inputNames && "speech_lengths" in inputNames ->
                VoiceModelArchitecture.PARAFORMER
            else -> null
        }

        private fun parseFloatVector(raw: String?): FloatArray? {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return FloatArray(0)
            val parts = trimmed.split(',', ' ', '\t', '\n', '\r').filter { it.isNotEmpty() }
            val result = FloatArray(parts.size)
            for (i in parts.indices) {
                val value = parts[i].toFloatOrNull() ?: return null
                if (!value.isFinite()) return null
                result[i] = value
            }
            return result
        }
    }
}

/**
 * Constants shared across `:engine-voice-offline` workspace, installer, and ORT recognizer.
 */
public object VoiceOfflineEngineMetadata {
    public const val MODEL_FILE_NAME: String = "model.onnx"
    public const val TOKENS_FILE_NAME: String = "tokens.txt"
    public const val MANIFEST_FILE_NAME: String = "manifest.json"
    public const val DEFAULT_INTRA_OP_THREADS: Int = 2
    public const val MAX_DEFAULT_INTRA_OP_THREADS: Int = 4
    public const val DEFAULT_IDLE_UNLOAD_MS: Long = 90_000L
    public const val DEFAULT_WARM_UP_IDLE_UNLOAD_MS: Long = 20_000L
    public const val SMOKE_PROBE_FRAMES: Int = 10
    public const val SENSE_VOICE_PREFIX_FRAMES: Int = 4

    public fun resolveDefaultIntraOpThreads(
        availableProcessors: Int = Runtime.getRuntime().availableProcessors()
    ): Int = (availableProcessors / 2).coerceIn(DEFAULT_INTRA_OP_THREADS, MAX_DEFAULT_INTRA_OP_THREADS)
}
