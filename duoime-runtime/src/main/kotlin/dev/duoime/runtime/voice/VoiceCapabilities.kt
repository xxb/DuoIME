// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.voice

import android.content.Context
import dev.duoime.core.voice.VoiceEngineKind
import dev.duoime.core.voice.VoiceErrorCode
import dev.duoime.core.voice.VoicePolishPreset
import dev.duoime.core.voice.VoiceRecognitionRequest
import dev.duoime.core.voice.VoiceRecognitionResult
import dev.duoime.core.voice.VoiceRecognizer
import dev.duoime.core.voice.VoiceRecognizerStatus
import dev.duoime.core.voice.VoiceTextPolisher
import dev.duoime.engine.voice.offline.OnnxVoiceRecognizer
import dev.duoime.runtime.settings.DuoImeSettings

/**
 * Clean default [VoiceRecognizer] fallback when an offline or online voice engine is not wired:
 * never fabricates transcripts and surfaces actionable `NO_MODEL` / `NOT_CONFIGURED` errors.
 */
public class UnconfiguredVoiceRecognizer(
    public override val kind: VoiceEngineKind
) : VoiceRecognizer {
    public override val status: VoiceRecognizerStatus = when (kind) {
        VoiceEngineKind.OFFLINE -> VoiceRecognizerStatus.MODEL_NOT_INSTALLED
        VoiceEngineKind.ONLINE -> VoiceRecognizerStatus.NOT_CONFIGURED
    }

    public override suspend fun recognize(request: VoiceRecognitionRequest): VoiceRecognitionResult =
        VoiceRecognitionResult(
            rawText = "",
            status = status,
            errorCode = when (kind) {
                VoiceEngineKind.OFFLINE -> VoiceErrorCode.NO_MODEL
                VoiceEngineKind.ONLINE -> VoiceErrorCode.NOT_CONFIGURED
            }
        )

    public override fun reloadModel(): VoiceRecognizerStatus = status

    public override fun unloadSession(): Unit = Unit

    public override fun close(): Unit = Unit
}

/**
 * Capability interface supplying an offline [VoiceRecognizer] (defaults to `:engine-voice-offline`'s
 * [OnnxVoiceRecognizer]).
 */
public fun interface DuoImeOfflineVoiceCapability {
    public fun createRecognizer(): VoiceRecognizer
}

/**
 * Default offline voice capability backed by `:engine-voice-offline`'s [OnnxVoiceRecognizer].
 */
public class DefaultOfflineVoiceCapability(
    context: Context
) : DuoImeOfflineVoiceCapability {
    private val appContext: Context = context.applicationContext ?: context

    public override fun createRecognizer(): VoiceRecognizer = OnnxVoiceRecognizer(appContext)
}

/**
 * Outcome of an optional host-injected online STT or Stage-2 LLM polish endpoint connection check.
 */
public sealed interface VoiceEndpointTestResult {
    public data class Success(
        public val httpStatus: Int,
        public val detail: String
    ) : VoiceEndpointTestResult

    public data class Failure(
        public val errorCode: VoiceErrorCode,
        public val detail: String
    ) : VoiceEndpointTestResult
}

/**
 * Capability interface supplying optional online STT recognition, Stage-2 LLM polish, and encrypted
 * API-key storage to [dev.duoime.runtime.DuoImeRuntime] without coupling `:duoime-runtime` or
 * offline builds to `:engine-voice-online`.
 */
public interface DuoImeOnlineVoiceCapability {
    /**
     * Optional host-supplied encrypted secret store for capability-gated settings UIs.
     */
    public val secretStore: DuoImeVoiceSecretStore?
        get() = null

    /**
     * Creates an online [VoiceRecognizer] configured from [settings], or `null` if unavailable.
     * Implementations own any shared HTTP client pool and release it in [close].
     */
    public fun createRecognizer(settings: DuoImeSettings): VoiceRecognizer?

    /**
     * Creates an optional Stage-2 [VoiceTextPolisher] configured from [settings].
     */
    public fun createTextPolisher(settings: DuoImeSettings): VoiceTextPolisher? = null

    /**
     * Validates an online STT or polish endpoint base URL against the host's transport policy.
     * Returns `null` when valid or a concise error message when invalid.
     */
    public fun validateEndpointUrl(url: String, allowLocalHttp: Boolean): String? = null

    /**
     * Performs a lightweight connectivity check against the configured online STT endpoint.
     */
    public suspend fun testSttConnection(settings: DuoImeSettings): VoiceEndpointTestResult =
        VoiceEndpointTestResult.Failure(VoiceErrorCode.NOT_CONFIGURED, "Online STT not configured")

    /**
     * Performs a lightweight connectivity check against the configured online LLM polish endpoint.
     */
    public suspend fun testPolishConnection(settings: DuoImeSettings): VoiceEndpointTestResult =
        VoiceEndpointTestResult.Failure(VoiceErrorCode.NOT_CONFIGURED, "Online polish not configured")

    /**
     * Clears stored API keys when a restored backup changes STT or polish endpoints.
     * Returns `true` when all requested keys were cleared.
     */
    public fun clearApiKeysOnRestore(clearStt: Boolean, clearPolish: Boolean): Boolean = true

    /**
     * Releases any shared network resources owned by this capability.
     */
    public fun close(): Unit = Unit
}

/**
 * Bundle of offline and optional online voice capabilities injected into
 * [dev.duoime.runtime.DuoImeRuntimeConfig].
 *
 * When [onlineCapability] is `null`, engine selection is clamped to [VoiceEngineKind.OFFLINE] and
 * polish presets are clamped to [VoicePolishPreset.OFF].
 */
public data class DuoImeVoiceCapabilities(
    public val offlineCapability: DuoImeOfflineVoiceCapability? = null,
    public val onlineCapability: DuoImeOnlineVoiceCapability? = null
) {
    public val isOnlineSupported: Boolean
        get() = onlineCapability != null

    public fun resolveEffectiveEngine(requested: VoiceEngineKind): VoiceEngineKind =
        if (isOnlineSupported) requested else VoiceEngineKind.OFFLINE

    public fun resolveEffectivePolishPreset(requested: VoicePolishPreset): VoicePolishPreset =
        if (isOnlineSupported) requested else VoicePolishPreset.OFF
}
