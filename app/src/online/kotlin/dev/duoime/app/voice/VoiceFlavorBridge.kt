// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.voice

import android.content.Context
import androidx.compose.runtime.Composable
import dev.duoime.app.settings.DuoImeSettings
import dev.duoime.app.settings.OnlineVoiceSettingsContent
import dev.duoime.core.voice.VoiceEngineKind
import dev.duoime.core.voice.VoiceErrorCode
import dev.duoime.core.voice.VoicePolishPreset
import dev.duoime.core.voice.VoicePolishRequest
import dev.duoime.core.voice.VoicePolishResult
import dev.duoime.core.voice.VoiceRecognitionRequest
import dev.duoime.core.voice.VoiceRecognitionResult
import dev.duoime.core.voice.VoiceRecognizer
import dev.duoime.core.voice.VoiceRecognizerStatus
import dev.duoime.core.voice.VoiceTextPolisher
import dev.duoime.engine.voice.offline.OnnxVoiceRecognizer
import dev.duoime.engine.voice.online.OnlinePolishConfig
import dev.duoime.engine.voice.online.OnlineSttConfig
import dev.duoime.engine.voice.online.OpenAiCompatibleTextPolisher
import dev.duoime.engine.voice.online.OpenAiCompatibleVoiceRecognizer

private const val KEYSTORE_UNAVAILABLE_DETAIL: String = "Android Keystore temporarily unavailable"

private object KeystoreUnavailableOnlineRecognizer : VoiceRecognizer {
    override val kind: VoiceEngineKind = VoiceEngineKind.ONLINE
    override val status: VoiceRecognizerStatus = VoiceRecognizerStatus.ERROR

    override suspend fun recognize(request: VoiceRecognitionRequest): VoiceRecognitionResult = VoiceRecognitionResult(
        rawText = "",
        status = VoiceRecognizerStatus.ERROR,
        errorCode = VoiceErrorCode.RECOGNITION_FAILED,
        errorDetail = KEYSTORE_UNAVAILABLE_DETAIL
    )

    override fun reloadModel(): VoiceRecognizerStatus = status

    override fun unloadSession() = Unit

    override fun close() = Unit
}

private object KeystoreUnavailablePolisher : VoiceTextPolisher {
    override suspend fun polish(request: VoicePolishRequest): VoicePolishResult = VoicePolishResult(
        polishedText = null,
        targetVariantApplied = false,
        fellBackToRaw = true,
        errorCode = VoiceErrorCode.RECOGNITION_FAILED,
        errorDetail = KEYSTORE_UNAVAILABLE_DETAIL
    )
}

/**
 * `online` flavor bridge: wires OpenAI-compatible online STT, independent Stage-2 LLM polish
 * (compatible with BOTH Offline ONNX ASR and Online STT), Android Keystore API key lookup (failing
 * closed on transient Keystore faults without sending unauthenticated requests), and `online`-only
 * Settings UI sections.
 */
internal object VoiceFlavorBridge {
    val isOnlineFlavor: Boolean
        get() = true

    fun resolveEffectiveEngine(requested: VoiceEngineKind): VoiceEngineKind = requested

    fun resolveEffectivePolishPreset(requested: VoicePolishPreset): VoicePolishPreset = requested

    fun createOfflineRecognizer(context: Context): VoiceRecognizer = OnnxVoiceRecognizer(context.applicationContext)

    fun createOnlineRecognizer(context: Context, settings: DuoImeSettings): VoiceRecognizer {
        val secrets = when (val read = AndroidKeystoreSecretStore.get(context).readSecretsResult()) {
            is VoiceSecretReadResult.Loaded -> read.secrets
            VoiceSecretReadResult.TransientUnavailable -> return KeystoreUnavailableOnlineRecognizer
        }
        val config = OnlineSttConfig(
            baseUrl = settings.voiceSttBaseUrl,
            apiKey = secrets.sttApiKey,
            model = settings.voiceSttModel,
            allowLocalHttp = settings.voiceAllowLanHttp
        )
        return OpenAiCompatibleVoiceRecognizer(config)
    }

    fun createTextPolisher(context: Context, settings: DuoImeSettings): VoiceTextPolisher {
        val secrets = when (val read = AndroidKeystoreSecretStore.get(context).readSecretsResult()) {
            is VoiceSecretReadResult.Loaded -> read.secrets
            VoiceSecretReadResult.TransientUnavailable -> return KeystoreUnavailablePolisher
        }
        val effectiveBaseUrl = if (settings.voicePolishReuseStt) {
            settings.voiceSttBaseUrl
        } else {
            settings.voicePolishBaseUrl
        }
        val effectiveApiKey = if (settings.voicePolishReuseStt) {
            secrets.sttApiKey
        } else {
            secrets.polishApiKey
        }
        val config = OnlinePolishConfig(
            baseUrl = effectiveBaseUrl,
            apiKey = effectiveApiKey,
            model = settings.voicePolishModel,
            customPrompt = settings.voicePolishCustomPrompt,
            allowLocalHttp = settings.voiceAllowLanHttp
        )
        return OpenAiCompatibleTextPolisher(config)
    }

    @Composable
    fun OnlineVoiceSettingsSection(settings: DuoImeSettings, onSettingsChanged: (DuoImeSettings) -> Unit) {
        OnlineVoiceSettingsContent(
            settings = settings,
            onSettingsChanged = onSettingsChanged
        )
    }

    fun clearOnlineApiKeysOnRestore(context: Context, clearStt: Boolean, clearPolish: Boolean): Boolean {
        if (!clearStt && !clearPolish) return true
        val store = AndroidKeystoreSecretStore.get(context.applicationContext)
        val sttOk = !clearStt || store.clearSttApiKey()
        val polishOk = !clearPolish || store.clearPolishApiKey()
        return sttOk && polishOk
    }
}
