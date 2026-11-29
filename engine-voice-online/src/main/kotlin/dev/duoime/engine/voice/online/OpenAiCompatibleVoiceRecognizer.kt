// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.voice.online

import dev.duoime.core.voice.VoiceEngineKind
import dev.duoime.core.voice.VoiceErrorCode
import dev.duoime.core.voice.VoiceLanguageHint
import dev.duoime.core.voice.VoiceRecognitionRequest
import dev.duoime.core.voice.VoiceRecognitionResult
import dev.duoime.core.voice.VoiceRecognizer
import dev.duoime.core.voice.VoiceRecognizerStatus
import dev.duoime.core.voice.VoiceTranscriptPostProcessor
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Configuration for [OpenAiCompatibleVoiceRecognizer] (`POST {baseUrl}/audio/transcriptions`).
 */
public data class OnlineSttConfig(
    public val baseUrl: String,
    public val apiKey: String = "",
    public val model: String,
    public val allowLocalHttp: Boolean = false,
    public val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    public val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS
) {
    public val isConfigured: Boolean
        get() = baseUrl.isNotBlank() &&
            model.isNotBlank() &&
            VoiceEndpointPolicy.validateBaseUrl(baseUrl, allowLocalHttp) is VoiceEndpointValidation.Valid

    public companion object {
        public const val DEFAULT_CONNECT_TIMEOUT_MS: Int = 10_000
        public const val DEFAULT_READ_TIMEOUT_MS: Int = 30_000
        public const val PRESET_OPENAI_URL: String = "https://api.openai.com/v1"
        public const val PRESET_OPENAI_MODEL: String = "gpt-4o-mini-transcribe"
        public const val PRESET_GROQ_URL: String = "https://api.groq.com/openai/v1"
        public const val PRESET_GROQ_MODEL: String = "whisper-large-v3-turbo"
        public const val PRESET_SILICONFLOW_URL: String = "https://api.siliconflow.cn/v1"
        public const val PRESET_SILICONFLOW_MODEL: String = "FunAudioLLM/SenseVoiceSmall"
    }
}

/**
 * OpenAI-compatible online STT recognizer (`POST {baseUrl}/audio/transcriptions`) backed by
 * platform `HttpURLConnection` (zero OkHttp, zero disk writes).
 *
 * - Encodes PCM16 mono audio into an in-memory WAV buffer and wipes all audio/request buffers in
 *   `finally`.
 * - Sends `response_format=json` (tolerating `text/plain` fallback), omits `language` in `AUTO`
 *   mode for optimal mixed zh-en recognition, and omits `Authorization` when `apiKey` is blank for
 *   self-hosted LAN servers.
 * - Strips `<|...|>` control tags (e.g. SiliconFlow SenseVoice) and returns cleaned raw text
 *   WITHOUT running OpenCC S2T.
 */
public class OpenAiCompatibleVoiceRecognizer(
    private val config: OnlineSttConfig,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : VoiceRecognizer {
    private val json = Json { ignoreUnknownKeys = true }

    override val kind: VoiceEngineKind = VoiceEngineKind.ONLINE

    override val status: VoiceRecognizerStatus
        get() = if (config.isConfigured) {
            VoiceRecognizerStatus.READY
        } else {
            VoiceRecognizerStatus.NOT_CONFIGURED
        }

    override suspend fun recognize(request: VoiceRecognitionRequest): VoiceRecognitionResult {
        val endpoint = VoiceEndpointPolicy.resolveApiEndpoint(
            baseUrl = config.baseUrl,
            relativePath = "audio/transcriptions",
            allowLocalHttp = config.allowLocalHttp
        )
        if (config.model.isBlank() || endpoint !is VoiceEndpointValidation.Valid) {
            val detail = (endpoint as? VoiceEndpointValidation.Invalid)?.reason ?: "Online STT model is not configured"
            return VoiceRecognitionResult(
                rawText = "",
                status = VoiceRecognizerStatus.NOT_CONFIGURED,
                errorCode = VoiceErrorCode.NOT_CONFIGURED,
                errorDetail = detail
            )
        }
        if (request.sampleRateHz <= 0 || request.pcm16Samples.isEmpty()) {
            return VoiceRecognitionResult(
                rawText = "",
                status = VoiceRecognizerStatus.READY,
                errorCode = VoiceErrorCode.EMPTY_SPEECH
            )
        }

        val boundary = "DuoImeVoiceBoundary-${UUID.randomUUID().toString().replace("-", "")}"
        val wavBytes = WavEncoder.encodePcm16Mono(request.pcm16Samples, request.sampleRateHz)
        val multipartBody = try {
            buildMultipartBody(
                boundary = boundary,
                wavBytes = wavBytes,
                model = sanitizeFormValue(config.model),
                languageIso = resolveLanguageIsoOrNull(request.languageHint)
            )
        } finally {
            wavBytes.fill(0)
        }

        val outcome = try {
            VoiceHttpTransport.execute(
                request = VoiceHttpRequest(
                    uri = endpoint.uri,
                    method = "POST",
                    allowLocalHttp = config.allowLocalHttp,
                    apiKey = config.apiKey.trim(),
                    contentType = "multipart/form-data; boundary=$boundary",
                    body = multipartBody,
                    connectTimeoutMs = config.connectTimeoutMs,
                    readTimeoutMs = config.readTimeoutMs
                ),
                ioDispatcher = ioDispatcher
            )
        } finally {
            multipartBody.fill(0)
        }

        return handleSttOutcome(outcome)
    }

    override fun reloadModel(): VoiceRecognizerStatus = status

    override fun unloadSession(): Unit = Unit

    override fun close(): Unit = Unit

    private fun handleSttOutcome(outcome: VoiceHttpOutcome): VoiceRecognitionResult = when (outcome) {
        is VoiceHttpOutcome.Failure -> VoiceRecognitionResult(
            rawText = "",
            status = VoiceRecognizerStatus.READY,
            errorCode = outcome.errorCode,
            errorDetail = outcome.detail
        )
        is VoiceHttpOutcome.Response -> parseSttResponse(outcome)
    }

    private fun parseSttResponse(resp: VoiceHttpOutcome.Response): VoiceRecognitionResult {
        if (resp.statusCode !in 200..299) {
            val errDetail = extractApiErrorMessage(resp.bodyText)
                ?: "HTTP ${resp.statusCode}"
            return VoiceRecognitionResult(
                rawText = "",
                status = VoiceRecognizerStatus.READY,
                errorCode = if (resp.statusCode in 500..599) {
                    VoiceErrorCode.NETWORK_ERROR
                } else {
                    VoiceErrorCode.RECOGNITION_FAILED
                },
                errorDetail = VoiceHttpTransport.sanitizeErrorMessage(errDetail, config.apiKey.trim())
            )
        }
        val rawText = extractTranscriptText(resp.bodyText, resp.contentType)
            ?: return VoiceRecognitionResult(
                rawText = "",
                status = VoiceRecognizerStatus.READY,
                errorCode = VoiceErrorCode.RECOGNITION_FAILED,
                errorDetail = "Invalid transcription response format"
            )
        val cleaned = VoiceTranscriptPostProcessor.cleanRawTranscript(rawText)
        return VoiceRecognitionResult(rawText = cleaned, status = VoiceRecognizerStatus.READY)
    }

    private fun extractTranscriptText(body: String, contentType: String?): String? {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return ""
        val isPlain = contentType?.lowercase()?.startsWith("text/plain") == true
        if (isPlain && !trimmed.startsWith("{")) {
            return trimmed
        }
        val parsed = runCatching { json.parseToJsonElement(trimmed) }.getOrNull() as? JsonObject
        if (parsed != null) {
            return (parsed["text"] as? JsonPrimitive)?.contentOrNull
        }
        return if (isPlain) trimmed else null
    }

    private fun extractApiErrorMessage(body: String): String? {
        val root = runCatching { json.parseToJsonElement(body.trim()) }.getOrNull() as? JsonObject ?: return null
        val errObj = root["error"] as? JsonObject
        val msg = (errObj?.get("message") as? JsonPrimitive)?.contentOrNull
            ?: (root["message"] as? JsonPrimitive)?.contentOrNull
            ?: (root["detail"] as? JsonPrimitive)?.contentOrNull
        return msg?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun buildMultipartBody(
        boundary: String,
        wavBytes: ByteArray,
        model: String,
        languageIso: String?
    ): ByteArray {
        val prefix = buildString {
            append("--").append(boundary).append("\r\n")
            append("Content-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\n")
            append("Content-Type: audio/wav\r\n\r\n")
        }.toByteArray(Charsets.UTF_8)
        val suffix = buildString {
            append("\r\n")
            appendTextPart(boundary, "model", model)
            appendTextPart(boundary, "response_format", "json")
            if (languageIso != null) {
                appendTextPart(boundary, "language", languageIso)
            }
            append("--").append(boundary).append("--\r\n")
        }.toByteArray(Charsets.UTF_8)

        // Single exact-size allocation (zero ByteArrayOutputStream resize copies left unzeroed on heap).
        val body = ByteArray(prefix.size + wavBytes.size + suffix.size)
        System.arraycopy(prefix, 0, body, 0, prefix.size)
        System.arraycopy(wavBytes, 0, body, prefix.size, wavBytes.size)
        System.arraycopy(suffix, 0, body, prefix.size + wavBytes.size, suffix.size)
        return body
    }

    private fun StringBuilder.appendTextPart(boundary: String, name: String, value: String) {
        append("--").append(boundary).append("\r\n")
        append("Content-Disposition: form-data; name=\"").append(name).append("\"\r\n\r\n")
        append(value).append("\r\n")
    }

    private fun resolveLanguageIsoOrNull(hint: VoiceLanguageHint): String? = when (hint) {
        VoiceLanguageHint.AUTO -> null
        VoiceLanguageHint.CHINESE -> "zh"
        VoiceLanguageHint.ENGLISH -> "en"
    }

    private fun sanitizeFormValue(raw: String): String = raw.replace("\r", "").replace("\n", "").trim()

    public companion object {
        public suspend fun testConnection(
            config: OnlineSttConfig,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO
        ): VoiceConnectionTestResult = VoiceHttpTransport.testOpenAiModelsEndpoint(
            baseUrl = config.baseUrl,
            apiKey = config.apiKey.trim(),
            allowLocalHttp = config.allowLocalHttp,
            ioDispatcher = ioDispatcher
        )
    }
}
