// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.voice

import android.content.Context
import androidx.compose.runtime.Composable
import dev.duoime.app.settings.DuoImeSettings
import dev.duoime.app.settings.HandwritingOnlineDownloadCoordinator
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
import dev.duoime.engine.voice.online.VoiceConnectionTestResult
import dev.duoime.engine.voice.online.VoiceDownloadableModelId
import dev.duoime.engine.voice.online.VoiceEndpointPolicy
import dev.duoime.engine.voice.online.VoiceEndpointValidation
import dev.duoime.runtime.download.DuoImeHandwritingDownloadCapability
import dev.duoime.runtime.download.DuoImeModelDownloadCapabilities
import dev.duoime.runtime.download.DuoImeVoiceDownloadCapability
import dev.duoime.runtime.download.ModelDownloadUiState
import dev.duoime.runtime.voice.AndroidKeystoreSecretStore
import dev.duoime.runtime.voice.DefaultOfflineVoiceCapability
import dev.duoime.runtime.voice.DuoImeOnlineVoiceCapability
import dev.duoime.runtime.voice.DuoImeVoiceCapabilities
import dev.duoime.runtime.voice.DuoImeVoiceSecretStore
import dev.duoime.runtime.voice.VoiceEndpointTestResult
import dev.duoime.runtime.voice.VoiceSecretReadResult
import kotlinx.coroutines.flow.StateFlow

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
 * (compatible with BOTH Offline ONNX ASR and Online STT), host-owned [AndroidKeystoreSecretStore]
 * API key lookup (failing closed on transient Keystore faults without sending unauthenticated
 * requests), model-download capabilities, and `online`-only Settings UI sections.
 */
internal object VoiceFlavorBridge {
    private val secretStoreLock = Any()

    @Volatile
    private var secretStoreInstance: AndroidKeystoreSecretStore? = null

    val isOnlineFlavor: Boolean
        get() = true

    fun getSecretStore(context: Context): AndroidKeystoreSecretStore {
        secretStoreInstance?.let { return it }
        return synchronized(secretStoreLock) {
            secretStoreInstance ?: AndroidKeystoreSecretStore(
                context = context.applicationContext ?: context
            ).also { secretStoreInstance = it }
        }
    }

    fun createVoiceCapabilities(context: Context): DuoImeVoiceCapabilities {
        val appContext = context.applicationContext ?: context
        return DuoImeVoiceCapabilities(
            offlineCapability = DefaultOfflineVoiceCapability(appContext),
            onlineCapability = AppOnlineVoiceCapability(getSecretStore(appContext))
        )
    }

    fun createModelDownloadCapabilities(context: Context): DuoImeModelDownloadCapabilities {
        val appContext = context.applicationContext ?: context
        return DuoImeModelDownloadCapabilities(
            handwritingDownloader = object : DuoImeHandwritingDownloadCapability {
                override val uiState: StateFlow<ModelDownloadUiState> =
                    HandwritingOnlineDownloadCoordinator.runtimeUiState

                override fun startDownload() {
                    HandwritingOnlineDownloadCoordinator.startDownload(appContext)
                }

                override fun cancelDownload() {
                    HandwritingOnlineDownloadCoordinator.cancelDownload()
                }
            },
            voiceDownloader = object : DuoImeVoiceDownloadCapability {
                override val uiState: StateFlow<ModelDownloadUiState> =
                    VoiceOnlineDownloadCoordinator.runtimeUiState

                override fun startDownload(modelId: String, licenseConsentAccepted: Boolean) {
                    val parsed = runCatching { VoiceDownloadableModelId.valueOf(modelId) }.getOrNull() ?: return
                    VoiceOnlineDownloadCoordinator.startDownload(
                        context = appContext,
                        modelId = parsed,
                        licenseConsentAccepted = licenseConsentAccepted
                    )
                }

                override fun cancelDownload() {
                    VoiceOnlineDownloadCoordinator.cancelDownload()
                }
            }
        )
    }

    fun resolveEffectiveEngine(requested: VoiceEngineKind): VoiceEngineKind = requested

    fun resolveEffectivePolishPreset(requested: VoicePolishPreset): VoicePolishPreset = requested

    fun createOfflineRecognizer(context: Context): VoiceRecognizer = OnnxVoiceRecognizer(context.applicationContext)

    fun createOnlineRecognizer(context: Context, settings: DuoImeSettings): VoiceRecognizer =
        buildOnlineRecognizer(getSecretStore(context), settings)

    fun createTextPolisher(context: Context, settings: DuoImeSettings): VoiceTextPolisher =
        buildTextPolisher(getSecretStore(context), settings)

    @Composable
    fun OnlineVoiceSettingsSection(settings: DuoImeSettings, onSettingsChanged: (DuoImeSettings) -> Unit) {
        OnlineVoiceSettingsContent(
            settings = settings,
            onSettingsChanged = onSettingsChanged
        )
    }

    fun clearOnlineApiKeysOnRestore(context: Context, clearStt: Boolean, clearPolish: Boolean): Boolean =
        clearKeysOnStore(getSecretStore(context), clearStt, clearPolish)

    private class AppOnlineVoiceCapability(
        private val store: AndroidKeystoreSecretStore
    ) : DuoImeOnlineVoiceCapability {
        override val secretStore: DuoImeVoiceSecretStore = store

        override fun createRecognizer(settings: DuoImeSettings): VoiceRecognizer =
            buildOnlineRecognizer(store, settings)

        override fun createTextPolisher(settings: DuoImeSettings): VoiceTextPolisher =
            buildTextPolisher(store, settings)

        override fun validateEndpointUrl(url: String, allowLocalHttp: Boolean): String? =
            (VoiceEndpointPolicy.validateBaseUrl(url, allowLocalHttp) as? VoiceEndpointValidation.Invalid)?.reason

        override suspend fun testSttConnection(settings: DuoImeSettings): VoiceEndpointTestResult =
            when (val read = store.readSecretsResult()) {
                VoiceSecretReadResult.TransientUnavailable -> VoiceEndpointTestResult.Failure(
                    VoiceErrorCode.RECOGNITION_FAILED,
                    KEYSTORE_UNAVAILABLE_DETAIL
                )
                is VoiceSecretReadResult.Loaded -> OpenAiCompatibleVoiceRecognizer.testConnection(
                    OnlineSttConfig(
                        baseUrl = settings.voiceSttBaseUrl,
                        apiKey = read.secrets.sttApiKey,
                        model = settings.voiceSttModel,
                        allowLocalHttp = settings.voiceAllowLanHttp
                    )
                ).toRuntimeTestResult()
            }

        override suspend fun testPolishConnection(settings: DuoImeSettings): VoiceEndpointTestResult =
            when (val read = store.readSecretsResult()) {
                VoiceSecretReadResult.TransientUnavailable -> VoiceEndpointTestResult.Failure(
                    VoiceErrorCode.RECOGNITION_FAILED,
                    KEYSTORE_UNAVAILABLE_DETAIL
                )
                is VoiceSecretReadResult.Loaded -> {
                    val effectiveBaseUrl = if (settings.voicePolishReuseStt) {
                        settings.voiceSttBaseUrl
                    } else {
                        settings.voicePolishBaseUrl
                    }
                    val effectiveKey = if (settings.voicePolishReuseStt) {
                        read.secrets.sttApiKey
                    } else {
                        read.secrets.polishApiKey
                    }
                    OpenAiCompatibleTextPolisher.testConnection(
                        OnlinePolishConfig(
                            baseUrl = effectiveBaseUrl,
                            apiKey = effectiveKey,
                            model = settings.voicePolishModel,
                            customPrompt = settings.voicePolishCustomPrompt,
                            allowLocalHttp = settings.voiceAllowLanHttp
                        )
                    ).toRuntimeTestResult()
                }
            }

        override fun clearApiKeysOnRestore(clearStt: Boolean, clearPolish: Boolean): Boolean =
            clearKeysOnStore(store, clearStt, clearPolish)
    }

    private fun buildOnlineRecognizer(store: DuoImeVoiceSecretStore, settings: DuoImeSettings): VoiceRecognizer {
        val secrets = when (val read = store.readSecretsResult()) {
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

    private fun buildTextPolisher(store: DuoImeVoiceSecretStore, settings: DuoImeSettings): VoiceTextPolisher {
        val secrets = when (val read = store.readSecretsResult()) {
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

    private fun clearKeysOnStore(store: DuoImeVoiceSecretStore, clearStt: Boolean, clearPolish: Boolean): Boolean {
        if (!clearStt && !clearPolish) return true
        val sttOk = !clearStt || store.clearSttApiKey()
        val polishOk = !clearPolish || store.clearPolishApiKey()
        return sttOk && polishOk
    }

    private fun VoiceConnectionTestResult.toRuntimeTestResult(): VoiceEndpointTestResult = when (this) {
        is VoiceConnectionTestResult.Success -> VoiceEndpointTestResult.Success(httpStatus, detail)
        is VoiceConnectionTestResult.Failure -> VoiceEndpointTestResult.Failure(errorCode, detail)
    }
}
