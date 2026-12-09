// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.voice.online

import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.voice.VoiceErrorCode
import dev.duoime.core.voice.VoicePolishPreset
import dev.duoime.core.voice.VoicePolishRequest
import dev.duoime.core.voice.VoicePolishResult
import dev.duoime.core.voice.VoiceTextPolisher
import dev.duoime.core.voice.VoiceTranscriptPostProcessor
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Configuration for optional Stage-2 LLM text polishing (`POST {baseUrl}/chat/completions`).
 * Supports independent endpoints/keys (e.g. DeepSeek, OpenRouter, or self-hosted LAN LLMs) and
 * pairs seamlessly with either Offline Local ONNX ASR or Online STT.
 */
public data class OnlinePolishConfig(
    public val baseUrl: String,
    public val apiKey: String = "",
    public val model: String,
    public val customPrompt: String = "",
    public val allowLocalHttp: Boolean = false,
    public val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    public val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS
) {
    public val isConfigured: Boolean
        get() = baseUrl.isNotBlank() &&
            model.isNotBlank() &&
            VoiceEndpointPolicy.validateBaseUrl(baseUrl, allowLocalHttp) is VoiceEndpointValidation.Valid

    public companion object {
        public const val DEFAULT_CONNECT_TIMEOUT_MS: Int = 8_000
        public const val DEFAULT_READ_TIMEOUT_MS: Int = 12_000
        public const val MAX_CUSTOM_PROMPT_CHARS: Int = 500
        public const val DEFAULT_MODEL_OPENAI: String = "gpt-4o-mini"
    }
}

/**
 * OpenAI-compatible Stage-2 LLM text polisher (`POST {baseUrl}/chat/completions`) with tight
 * timeouts (`8s` connect / `12s` read), active [ChineseVariant] targeting, length-expansion sanity
 * guard, and zero-data-loss fallback to raw transcript on any error.
 */
public class OpenAiCompatibleTextPolisher(
    private val config: OnlinePolishConfig,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : VoiceTextPolisher {
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun polish(request: VoicePolishRequest): VoicePolishResult {
        if (request.preset == VoicePolishPreset.OFF || request.rawText.isBlank()) {
            return VoicePolishResult(
                polishedText = request.rawText,
                targetVariantApplied = false,
                fellBackToRaw = false
            )
        }
        val endpoint = VoiceEndpointPolicy.resolveApiEndpoint(
            baseUrl = config.baseUrl,
            relativePath = "chat/completions",
            allowLocalHttp = config.allowLocalHttp
        )
        if (config.model.isBlank() || endpoint !is VoiceEndpointValidation.Valid) {
            val detail = (endpoint as? VoiceEndpointValidation.Invalid)?.reason ?: "Polish model is not configured"
            return fallback(VoiceErrorCode.NOT_CONFIGURED, detail)
        }

        val systemPrompt = buildSystemPrompt(request.preset, request.targetVariant, request.customPrompt)
        val maxTokens = (request.rawText.length * 2).coerceIn(MIN_MAX_TOKENS, MAX_MAX_TOKENS)
        val payloadJson = buildChatPayload(
            model = config.model.trim(),
            systemPrompt = systemPrompt,
            userText = request.rawText,
            maxTokens = maxTokens
        )
        val bodyBytes = payloadJson.toByteArray(Charsets.UTF_8)
        val outcome = try {
            VoiceHttpTransport.execute(
                request = VoiceHttpRequest(
                    uri = endpoint.uri,
                    method = "POST",
                    allowLocalHttp = config.allowLocalHttp,
                    apiKey = config.apiKey.trim(),
                    contentType = "application/json; charset=utf-8",
                    body = bodyBytes,
                    connectTimeoutMs = config.connectTimeoutMs,
                    readTimeoutMs = config.readTimeoutMs
                ),
                ioDispatcher = ioDispatcher
            )
        } finally {
            bodyBytes.fill(0)
        }
        return handlePolishOutcome(outcome, request)
    }

    private fun handlePolishOutcome(outcome: VoiceHttpOutcome, request: VoicePolishRequest): VoicePolishResult =
        when (outcome) {
            is VoiceHttpOutcome.Failure -> fallback(outcome.errorCode, outcome.detail)
            is VoiceHttpOutcome.Response -> parsePolishResponse(outcome, request)
        }

    private fun parsePolishResponse(resp: VoiceHttpOutcome.Response, request: VoicePolishRequest): VoicePolishResult {
        if (resp.statusCode !in 200..299) {
            val detail = extractErrorMessage(resp.bodyText) ?: "HTTP ${resp.statusCode}"
            val code = if (resp.statusCode in 500..599) {
                VoiceErrorCode.NETWORK_ERROR
            } else {
                VoiceErrorCode.RECOGNITION_FAILED
            }
            return fallback(code, VoiceHttpTransport.sanitizeErrorMessage(detail, config.apiKey.trim()))
        }
        val extracted = extractAssistantChoice(resp.bodyText)
            ?: return fallback(VoiceErrorCode.RECOGNITION_FAILED, "Empty LLM polish response")
        if (extracted.finishReason.equals("length", ignoreCase = true)) {
            return fallback(VoiceErrorCode.RECOGNITION_FAILED, "LLM polish response truncated (finish_reason=length)")
        }
        val cleaned = VoiceTranscriptPostProcessor.cleanRawTranscript(stripOuterFences(extracted.content))
        if (cleaned.isEmpty()) {
            return fallback(VoiceErrorCode.RECOGNITION_FAILED, "Empty LLM polish response")
        }
        if (tripsLengthSanityGuard(request.preset, request.rawText, cleaned)) {
            return fallback(VoiceErrorCode.RECOGNITION_FAILED, "Polish output exceeded length sanity guard")
        }
        return VoicePolishResult(
            polishedText = cleaned,
            targetVariantApplied = true,
            fellBackToRaw = false
        )
    }

    private fun tripsLengthSanityGuard(preset: VoicePolishPreset, raw: String, polished: String): Boolean {
        if (preset != VoicePolishPreset.CLEAN && preset != VoicePolishPreset.CONCISE) return false
        val maxAllowed = maxOf(MIN_SANITY_CHARS, raw.length * MAX_EXPANSION_FACTOR)
        return polished.length > maxAllowed
    }

    private fun buildSystemPrompt(
        preset: VoicePolishPreset,
        targetVariant: ChineseVariant,
        overrideCustomPrompt: String?
    ): String {
        val variantRule = when (targetVariant) {
            ChineseVariant.TRADITIONAL ->
                "Use standard Traditional Chinese (TW/HK characters) for all Chinese output."
            ChineseVariant.SIMPLIFIED ->
                "Use standard Simplified Chinese for all Chinese output."
        }
        val taskRule = when (preset) {
            VoicePolishPreset.OFF, VoicePolishPreset.CLEAN ->
                "Clean this speech-to-text transcript: fix obvious homophone or ASR errors, remove spoken " +
                    "fillers/stutters, add natural punctuation, and preserve mixed Chinese-English terms."
            VoicePolishPreset.CONCISE ->
                "Rewrite this speech-to-text transcript to be concise and clear while preserving exact " +
                    "meaning, technical terms, and mixed Chinese-English wording."
            VoicePolishPreset.TRANSLATE_EN_ZH ->
                "Translate this speech-to-text transcript between Chinese and English: if primarily Chinese, " +
                    "translate to natural English; if primarily English, translate to natural Chinese."
            VoicePolishPreset.CUSTOM -> {
                val rawCustom = (overrideCustomPrompt?.takeIf { it.isNotBlank() } ?: config.customPrompt).trim()
                val clamped = clampCodePoints(rawCustom, OnlinePolishConfig.MAX_CUSTOM_PROMPT_CHARS)
                clamped.ifEmpty {
                    "Clean this speech-to-text transcript with natural punctuation and zero preamble."
                }
            }
        }
        return "$taskRule $variantRule Do not add a trailing period at the end. Output ONLY the final text with zero explanations, quotes, or preamble."
    }

    private fun buildChatPayload(model: String, systemPrompt: String, userText: String, maxTokens: Int): String =
        buildJsonObject {
            put("model", model)
            put("temperature", TEMPERATURE)
            put("stream", false)
            put("max_tokens", maxTokens)
            put(
                "messages",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("role", "system")
                            put("content", systemPrompt)
                        }
                    )
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put("content", userText)
                        }
                    )
                }
            )
        }.toString()

    private data class AssistantChoice(
        val content: String,
        val finishReason: String?
    )

    private fun extractAssistantChoice(body: String): AssistantChoice? {
        val root = runCatching { json.parseToJsonElement(body.trim()) }.getOrNull() as? JsonObject ?: return null
        val choices = root["choices"] as? JsonArray ?: return null
        val first = choices.firstOrNull() as? JsonObject ?: return null
        val finishReason = (first["finish_reason"] as? JsonPrimitive)?.contentOrNull?.trim()
        val message = first["message"] as? JsonObject ?: return null
        val content = (message["content"] as? JsonPrimitive)?.contentOrNull?.trim() ?: return null
        return AssistantChoice(content = content, finishReason = finishReason)
    }

    private fun extractErrorMessage(body: String): String? {
        val root = runCatching { json.parseToJsonElement(body.trim()) }.getOrNull() as? JsonObject ?: return null
        val errObj = root["error"] as? JsonObject
        val msg = (errObj?.get("message") as? JsonPrimitive)?.contentOrNull
            ?: (root["message"] as? JsonPrimitive)?.contentOrNull
        return msg?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun stripOuterFences(raw: String): String {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("```") || !trimmed.endsWith("```") || trimmed.length < 6) return trimmed
        val firstNewline = trimmed.indexOf('\n')
        if (firstNewline < 0) return trimmed
        return trimmed.substring(firstNewline + 1, trimmed.length - 3).trim()
    }

    private fun clampCodePoints(text: String, maxCodePoints: Int): String {
        if (text.codePointCount(0, text.length) <= maxCodePoints) return text
        return text.substring(0, text.offsetByCodePoints(0, maxCodePoints))
    }

    private fun fallback(code: VoiceErrorCode, detail: String): VoicePolishResult = VoicePolishResult(
        polishedText = null,
        targetVariantApplied = false,
        fellBackToRaw = true,
        errorCode = code,
        errorDetail = detail
    )

    public companion object {
        private const val TEMPERATURE: Double = 0.1
        private const val MIN_MAX_TOKENS: Int = 256
        private const val MAX_MAX_TOKENS: Int = 2_048
        private const val MIN_SANITY_CHARS: Int = 32
        private const val MAX_EXPANSION_FACTOR: Int = 3

        public suspend fun testConnection(
            config: OnlinePolishConfig,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO
        ): VoiceConnectionTestResult = VoiceHttpTransport.testOpenAiModelsEndpoint(
            baseUrl = config.baseUrl,
            apiKey = config.apiKey.trim(),
            allowLocalHttp = config.allowLocalHttp,
            ioDispatcher = ioDispatcher
        )
    }
}
