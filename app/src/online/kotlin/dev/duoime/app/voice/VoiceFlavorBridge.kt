// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.voice

import android.content.Context
import androidx.compose.runtime.Composable
import dev.duoime.app.settings.DuoImeSettings
import dev.duoime.app.settings.OnlineVoiceSettingsContent
import dev.duoime.core.voice.VoiceEngineKind
import dev.duoime.core.voice.VoicePolishPreset
import dev.duoime.core.voice.VoiceRecognizer
import dev.duoime.core.voice.VoiceTextPolisher
import dev.duoime.engine.voice.offline.OnnxVoiceRecognizer
import dev.duoime.engine.voice.online.OnlinePolishConfig
import dev.duoime.engine.voice.online.OnlineSttConfig
import dev.duoime.engine.voice.online.OpenAiCompatibleTextPolisher
import dev.duoime.engine.voice.online.OpenAiCompatibleVoiceRecognizer

/**
 * `online` flavor bridge: wires OpenAI-compatible online STT, independent Stage-2 LLM polish
 * (compatible with BOTH Offline ONNX ASR and Online STT), Android Keystore API key lookup, and
 * `online`-only Settings UI sections.
 */
internal object VoiceFlavorBridge {
    val isOnlineFlavor: Boolean
        get() = true

    fun resolveEffectiveEngine(requested: VoiceEngineKind): VoiceEngineKind = requested

    fun resolveEffectivePolishPreset(requested: VoicePolishPreset): VoicePolishPreset = requested

    fun createOfflineRecognizer(context: Context): VoiceRecognizer = OnnxVoiceRecognizer(context.applicationContext)

    fun createOnlineRecognizer(context: Context, settings: DuoImeSettings): VoiceRecognizer {
        val secrets = AndroidKeystoreSecretStore.get(context).readSecrets()
        val config = OnlineSttConfig(
            baseUrl = settings.voiceSttBaseUrl,
            apiKey = secrets.sttApiKey,
            model = settings.voiceSttModel,
            allowLocalHttp = settings.voiceAllowLanHttp
        )
        return OpenAiCompatibleVoiceRecognizer(config)
    }

    fun createTextPolisher(context: Context, settings: DuoImeSettings): VoiceTextPolisher? {
        if (settings.voicePolishPreset == VoicePolishPreset.OFF) return null
        val secrets = AndroidKeystoreSecretStore.get(context).readSecrets()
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
}
