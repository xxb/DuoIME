// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.duoime.core.voice.VoicePolishPreset
import dev.duoime.engine.voice.offline.VoiceModelArchitecture
import dev.duoime.runtime.DuoImeRuntime
import dev.duoime.runtime.download.DuoImeVoiceDownloadCapability
import dev.duoime.runtime.download.ModelDownloadFeedback
import dev.duoime.runtime.download.ModelDownloadPhase
import dev.duoime.runtime.download.ModelDownloadUiState
import dev.duoime.runtime.settings.DuoImeSettings
import dev.duoime.runtime.settings.DuoImeSettingsStore
import dev.duoime.runtime.voice.DuoImeOnlineVoiceCapability
import dev.duoime.runtime.voice.DuoImeVoiceSecretStore
import dev.duoime.runtime.voice.VoiceEndpointTestResult
import dev.duoime.runtime.voice.VoiceWorkspaceCoordinator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

public const val DUOIME_MAX_CUSTOM_POLISH_PROMPT_CHARS: Int = 500

private const val PRESET_OPENAI_URL: String = "https://api.openai.com/v1"
private const val PRESET_OPENAI_STT_MODEL: String = "gpt-4o-mini-transcribe"
private const val PRESET_OPENAI_CHAT_MODEL: String = "gpt-4o-mini"
private const val PRESET_GROQ_URL: String = "https://api.groq.com/openai/v1"
private const val PRESET_GROQ_STT_MODEL: String = "whisper-large-v3-turbo"
private const val PRESET_GROQ_CHAT_MODEL: String = "llama-3.3-70b-versatile"
private const val PRESET_SILICONFLOW_URL: String = "https://api.siliconflow.cn/v1"
private const val PRESET_SILICONFLOW_STT_MODEL: String = "FunAudioLLM/SenseVoiceSmall"
private const val PRESET_SILICONFLOW_CHAT_MODEL: String = "Qwen/Qwen2.5-7B-Instruct"
private const val PRESET_LAN_URL: String = "http://localhost:8000/v1"
private const val PRESET_LAN_STT_MODEL: String = "whisper-1"

private enum class OnlineSttPreset(
    val baseUrl: String,
    val sttModel: String,
    val suggestedPolishModel: String
) {
    OPENAI(
        baseUrl = PRESET_OPENAI_URL,
        sttModel = PRESET_OPENAI_STT_MODEL,
        suggestedPolishModel = PRESET_OPENAI_CHAT_MODEL
    ),
    GROQ(
        baseUrl = PRESET_GROQ_URL,
        sttModel = PRESET_GROQ_STT_MODEL,
        suggestedPolishModel = PRESET_GROQ_CHAT_MODEL
    ),
    SILICONFLOW(
        baseUrl = PRESET_SILICONFLOW_URL,
        sttModel = PRESET_SILICONFLOW_STT_MODEL,
        suggestedPolishModel = PRESET_SILICONFLOW_CHAT_MODEL
    ),
    CUSTOM_LAN(
        baseUrl = PRESET_LAN_URL,
        sttModel = PRESET_LAN_STT_MODEL,
        suggestedPolishModel = ""
    )
}

/**
 * Presentation mode for one-tap offline ASR model download buttons.
 */
public enum class OnlineModelButtonMode {
    DOWNLOAD,
    RE_DOWNLOAD,
    SWITCH_AND_DOWNLOAD
}

/**
 * Computed button label mode & highlight state for one-tap offline ASR model downloads.
 */
public data class OnlineModelButtonPresentation(
    public val mode: OnlineModelButtonMode,
    public val highlighted: Boolean
)

/**
 * Resolves download / re-download / switch presentation for an offline ASR model button without
 * coupling callers to `:engine-voice-online`.
 */
public fun resolveOnlineModelButtonPresentation(
    isInstalled: Boolean,
    installedArchitecture: VoiceModelArchitecture?,
    targetModelId: String
): OnlineModelButtonPresentation {
    if (!isInstalled) {
        return OnlineModelButtonPresentation(
            mode = OnlineModelButtonMode.DOWNLOAD,
            highlighted = targetModelId == DuoImeVoiceDownloadCapability.MODEL_ID_SENSE_VOICE_SMALL
        )
    }
    val matchesTarget = when (targetModelId) {
        DuoImeVoiceDownloadCapability.MODEL_ID_SENSE_VOICE_SMALL ->
            installedArchitecture == VoiceModelArchitecture.SENSE_VOICE_CTC
        DuoImeVoiceDownloadCapability.MODEL_ID_PARAFORMER_ZH ->
            installedArchitecture == VoiceModelArchitecture.PARAFORMER
        else -> false
    }
    return OnlineModelButtonPresentation(
        mode = if (matchesTarget) OnlineModelButtonMode.RE_DOWNLOAD else OnlineModelButtonMode.SWITCH_AND_DOWNLOAD,
        highlighted = false
    )
}

/**
 * Clamps a custom Stage-2 LLM polish prompt to [maxCodePoints] Unicode code points safely without
 * splitting surrogate pairs.
 */
public fun clampVoicePromptCodePoints(
    text: String,
    maxCodePoints: Int = DUOIME_MAX_CUSTOM_POLISH_PROMPT_CHARS
): String {
    if (maxCodePoints <= 0) return ""
    if (text.codePointCount(0, text.length) <= maxCodePoints) return text
    return text.substring(0, text.offsetByCodePoints(0, maxCodePoints))
}

@Composable
internal fun OnlineVoiceCapabilitySections(
    runtime: DuoImeRuntime,
    settings: DuoImeSettings,
    onSettingsChanged: (DuoImeSettings) -> Unit
) {
    runtime.modelDownloadCapabilities.voiceDownloader?.let { downloader ->
        HorizontalDivider()
        OnlineVoiceModelDownloadSection(
            downloader = downloader,
            voiceWorkspace = runtime.voiceWorkspace
        )
    }

    runtime.voiceCapabilities.onlineCapability?.let { onlineCap ->
        HorizontalDivider()
        OnlineSttConfigSection(
            onlineCapability = onlineCap,
            settings = settings,
            onSettingsChanged = onSettingsChanged
        )
        HorizontalDivider()
        OnlinePolishConfigSection(
            onlineCapability = onlineCap,
            settingsStore = runtime.settingsStore,
            settings = settings,
            onSettingsChanged = onSettingsChanged
        )
    }
}

@Composable
private fun OnlineVoiceModelDownloadSection(
    downloader: DuoImeVoiceDownloadCapability,
    voiceWorkspace: VoiceWorkspaceCoordinator
) {
    val dlState by downloader.uiState.collectAsState()
    val workspaceState by voiceWorkspace.uiState.collectAsState()
    var showSenseVoiceConsent by remember { mutableStateOf(false) }

    if (showSenseVoiceConsent) {
        SenseVoiceDownloadConsentDialog(
            onConfirm = {
                showSenseVoiceConsent = false
                downloader.startDownload(
                    modelId = DuoImeVoiceDownloadCapability.MODEL_ID_SENSE_VOICE_SMALL,
                    licenseConsentAccepted = true
                )
            },
            onDismiss = { showSenseVoiceConsent = false }
        )
    }

    val senseVoicePresentation = resolveOnlineModelButtonPresentation(
        isInstalled = workspaceState.isInstalled,
        installedArchitecture = workspaceState.architecture,
        targetModelId = DuoImeVoiceDownloadCapability.MODEL_ID_SENSE_VOICE_SMALL
    )
    val paraformerPresentation = resolveOnlineModelButtonPresentation(
        isInstalled = workspaceState.isInstalled,
        installedArchitecture = workspaceState.architecture,
        targetModelId = DuoImeVoiceDownloadCapability.MODEL_ID_PARAFORMER_ZH
    )

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.duoime_voice_online_dl_section_title),
            style = MaterialTheme.typography.titleSmall
        )
        Text(
            text = stringResource(R.string.duoime_voice_online_dl_desc),
            style = MaterialTheme.typography.bodySmall
        )
        val buttonsEnabled = !dlState.isBusy && !workspaceState.isBusy
        OnlineModelDownloadButton(
            label = resolveSenseVoiceButtonLabel(senseVoicePresentation.mode),
            highlighted = senseVoicePresentation.highlighted,
            enabled = buttonsEnabled,
            onClick = { showSenseVoiceConsent = true }
        )
        OnlineModelDownloadButton(
            label = resolveParaformerButtonLabel(paraformerPresentation.mode),
            highlighted = paraformerPresentation.highlighted,
            enabled = buttonsEnabled,
            onClick = {
                downloader.startDownload(
                    modelId = DuoImeVoiceDownloadCapability.MODEL_ID_PARAFORMER_ZH,
                    licenseConsentAccepted = false
                )
            }
        )
        OnlineModelDownloadProgressAndFeedback(
            dlState = dlState,
            onCancel = downloader::cancelDownload
        )
    }
}

@Composable
private fun OnlineModelDownloadButton(label: String, highlighted: Boolean, enabled: Boolean, onClick: () -> Unit) {
    if (highlighted) {
        Button(
            onClick = onClick,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(text = label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    } else {
        OutlinedButton(
            onClick = onClick,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(text = label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun resolveSenseVoiceButtonLabel(mode: OnlineModelButtonMode): String = stringResource(
    when (mode) {
        OnlineModelButtonMode.DOWNLOAD -> R.string.duoime_voice_online_dl_btn_sensevoice
        OnlineModelButtonMode.RE_DOWNLOAD -> R.string.duoime_voice_online_dl_btn_sensevoice_redownload
        OnlineModelButtonMode.SWITCH_AND_DOWNLOAD -> R.string.duoime_voice_online_dl_btn_sensevoice_switch
    }
)

@Composable
private fun resolveParaformerButtonLabel(mode: OnlineModelButtonMode): String = stringResource(
    when (mode) {
        OnlineModelButtonMode.DOWNLOAD -> R.string.duoime_voice_online_dl_btn_paraformer
        OnlineModelButtonMode.RE_DOWNLOAD -> R.string.duoime_voice_online_dl_btn_paraformer_redownload
        OnlineModelButtonMode.SWITCH_AND_DOWNLOAD -> R.string.duoime_voice_online_dl_btn_paraformer_switch
    }
)

@Composable
private fun OnlineModelDownloadProgressAndFeedback(dlState: ModelDownloadUiState, onCancel: () -> Unit) {
    if (dlState.phase == ModelDownloadPhase.DOWNLOADING) {
        LinearProgressIndicator(
            progress = { dlState.fraction },
            modifier = Modifier.fillMaxWidth()
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = stringResource(
                    R.string.duoime_voice_online_dl_progress,
                    formatSettingsMiB(dlState.bytesDownloaded),
                    formatSettingsMiB(dlState.totalBytes)
                ),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f)
            )
            OutlinedButton(onClick = onCancel) {
                Text(text = stringResource(R.string.duoime_btn_cancel))
            }
        }
    } else if (dlState.phase == ModelDownloadPhase.INSTALLING) {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        Text(
            text = stringResource(R.string.duoime_voice_online_dl_installing),
            style = MaterialTheme.typography.bodySmall
        )
    }

    dlState.feedback?.let { feedback ->
        val isError = feedback is ModelDownloadFeedback.Failed
        val color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
        Text(
            text = formatModelDownloadFeedback(feedback),
            style = MaterialTheme.typography.bodySmall,
            color = color
        )
    }
}

@Composable
private fun SenseVoiceDownloadConsentDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.duoime_voice_online_dl_sensevoice_dialog_title)) },
        text = { Text(text = stringResource(R.string.duoime_voice_online_dl_sensevoice_dialog_body)) },
        confirmButton = {
            Button(onClick = onConfirm) {
                Text(text = stringResource(R.string.duoime_voice_online_dl_sensevoice_dialog_confirm))
            }
        },
        dismissButton = {
            OutlinedButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.duoime_btn_cancel))
            }
        }
    )
}

private enum class SecretKeySlot {
    STT,
    POLISH;

    fun hasKey(store: DuoImeVoiceSecretStore): Boolean = when (this) {
        STT -> store.hasSttApiKey()
        POLISH -> store.hasPolishApiKey()
    }

    fun saveKey(store: DuoImeVoiceSecretStore, key: String): Boolean = when (this) {
        STT -> store.saveSttApiKey(key)
        POLISH -> store.savePolishApiKey(key)
    }

    fun clearKey(store: DuoImeVoiceSecretStore): Boolean = when (this) {
        STT -> store.clearSttApiKey()
        POLISH -> store.clearPolishApiKey()
    }
}

@Composable
private fun OnlineSttConfigSection(
    onlineCapability: DuoImeOnlineVoiceCapability,
    settings: DuoImeSettings,
    onSettingsChanged: (DuoImeSettings) -> Unit
) {
    val scope = rememberCoroutineScope()
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<VoiceEndpointTestResult?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.duoime_voice_online_stt_title),
            style = MaterialTheme.typography.titleSmall
        )
        OnlineSttPresetButtons(
            onPresetSelected = { preset ->
                testResult = null
                val nextPolishModel = if (settings.voicePolishReuseStt && settings.voicePolishModel.isBlank()) {
                    preset.suggestedPolishModel
                } else {
                    settings.voicePolishModel
                }
                onSettingsChanged(
                    settings.copy(
                        voiceSttBaseUrl = preset.baseUrl,
                        voiceSttModel = preset.sttModel,
                        voicePolishModel = nextPolishModel
                    )
                )
            }
        )
        EndpointUrlField(
            label = stringResource(R.string.duoime_voice_online_base_url_label),
            placeholder = stringResource(R.string.duoime_voice_online_base_url_hint),
            value = settings.voiceSttBaseUrl,
            errorReason = remember(settings.voiceSttBaseUrl, settings.voiceAllowLanHttp, onlineCapability) {
                if (settings.voiceSttBaseUrl.isBlank()) {
                    null
                } else {
                    onlineCapability.validateEndpointUrl(settings.voiceSttBaseUrl, settings.voiceAllowLanHttp)
                }
            },
            onValueChange = {
                testResult = null
                onSettingsChanged(settings.copy(voiceSttBaseUrl = it))
            }
        )
        OutlinedTextField(
            value = settings.voiceSttModel,
            onValueChange = {
                testResult = null
                onSettingsChanged(settings.copy(voiceSttModel = it))
            },
            label = { Text(stringResource(R.string.duoime_voice_online_stt_model_label)) },
            placeholder = { Text(PRESET_OPENAI_STT_MODEL) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        onlineCapability.secretStore?.let { store ->
            ManagedSecretApiKeyEditor(
                secretStore = store,
                slot = SecretKeySlot.STT,
                onKeyMutated = { testResult = null }
            )
        }
        ConnectionTestRow(
            testing = testing,
            result = testResult,
            enabled = settings.voiceSttBaseUrl.isNotBlank(),
            onTest = {
                testing = true
                testResult = null
                scope.launch {
                    try {
                        testResult = withContext(Dispatchers.IO) {
                            onlineCapability.testSttConnection(settings)
                        }
                    } finally {
                        testing = false
                    }
                }
            }
        )
    }
}

@Composable
private fun OnlineSttPresetButtons(onPresetSelected: (OnlineSttPreset) -> Unit) {
    val rows = listOf(
        listOf(
            OnlineSttPreset.OPENAI to stringResource(R.string.duoime_voice_online_preset_openai),
            OnlineSttPreset.GROQ to stringResource(R.string.duoime_voice_online_preset_groq)
        ),
        listOf(
            OnlineSttPreset.SILICONFLOW to stringResource(R.string.duoime_voice_online_preset_siliconflow),
            OnlineSttPreset.CUSTOM_LAN to stringResource(R.string.duoime_voice_online_preset_custom_lan)
        )
    )
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (pair in rows) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                for ((preset, label) in pair) {
                    OutlinedButton(
                        onClick = { onPresetSelected(preset) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(text = label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@Composable
private fun OnlinePolishConfigSection(
    onlineCapability: DuoImeOnlineVoiceCapability,
    settingsStore: DuoImeSettingsStore,
    settings: DuoImeSettings,
    onSettingsChanged: (DuoImeSettings) -> Unit
) {
    val scope = rememberCoroutineScope()
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<VoiceEndpointTestResult?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.duoime_voice_online_polish_title),
            style = MaterialTheme.typography.titleSmall
        )
        Text(
            text = stringResource(R.string.duoime_voice_online_polish_desc),
            style = MaterialTheme.typography.bodySmall
        )
        PolishPresetSelector(
            selected = settings.voicePolishPreset,
            onSelected = { preset -> settingsStore.updateVoiceQuickSelection(polishPreset = preset) }
        )
        if (settings.voicePolishPreset == VoicePolishPreset.CUSTOM) {
            CustomPolishPromptField(
                prompt = settings.voicePolishCustomPrompt,
                onPromptChanged = { onSettingsChanged(settings.copy(voicePolishCustomPrompt = it)) }
            )
        }
        DuoImeSettingSwitchRow(
            title = stringResource(R.string.duoime_voice_online_polish_reuse_stt),
            checked = settings.voicePolishReuseStt,
            onCheckedChange = {
                testResult = null
                onSettingsChanged(settings.copy(voicePolishReuseStt = it))
            }
        )
        OutlinedTextField(
            value = settings.voicePolishModel,
            onValueChange = {
                testResult = null
                onSettingsChanged(settings.copy(voicePolishModel = it))
            },
            label = { Text(stringResource(R.string.duoime_voice_online_polish_model_label)) },
            placeholder = { Text(PRESET_OPENAI_CHAT_MODEL) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        if (!settings.voicePolishReuseStt) {
            EndpointUrlField(
                label = stringResource(R.string.duoime_voice_online_polish_url_label),
                placeholder = stringResource(R.string.duoime_voice_online_base_url_hint),
                value = settings.voicePolishBaseUrl,
                errorReason = remember(settings.voicePolishBaseUrl, settings.voiceAllowLanHttp, onlineCapability) {
                    if (settings.voicePolishBaseUrl.isBlank()) {
                        null
                    } else {
                        onlineCapability.validateEndpointUrl(settings.voicePolishBaseUrl, settings.voiceAllowLanHttp)
                    }
                },
                onValueChange = {
                    testResult = null
                    onSettingsChanged(settings.copy(voicePolishBaseUrl = it))
                }
            )
            onlineCapability.secretStore?.let { store ->
                ManagedSecretApiKeyEditor(
                    secretStore = store,
                    slot = SecretKeySlot.POLISH,
                    onKeyMutated = { testResult = null }
                )
            }
        }
        val effectiveBaseUrl = if (settings.voicePolishReuseStt) {
            settings.voiceSttBaseUrl
        } else {
            settings.voicePolishBaseUrl
        }
        ConnectionTestRow(
            testing = testing,
            result = testResult,
            enabled = effectiveBaseUrl.isNotBlank(),
            onTest = {
                testing = true
                testResult = null
                scope.launch {
                    try {
                        testResult = withContext(Dispatchers.IO) {
                            onlineCapability.testPolishConnection(settings)
                        }
                    } finally {
                        testing = false
                    }
                }
            }
        )
    }
}

@Composable
private fun PolishPresetSelector(selected: VoicePolishPreset, onSelected: (VoicePolishPreset) -> Unit) {
    val rows = listOf(
        listOf(
            VoicePolishPreset.OFF to stringResource(R.string.duoime_voice_online_polish_off),
            VoicePolishPreset.CLEAN to stringResource(R.string.duoime_voice_online_polish_clean),
            VoicePolishPreset.CONCISE to stringResource(R.string.duoime_voice_online_polish_concise)
        ),
        listOf(
            VoicePolishPreset.TRANSLATE_EN_ZH to stringResource(R.string.duoime_voice_online_polish_translate),
            VoicePolishPreset.CUSTOM to stringResource(R.string.duoime_voice_online_polish_custom)
        )
    )
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (row in rows) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                for ((preset, label) in row) {
                    if (selected == preset) {
                        Button(
                            onClick = { onSelected(preset) },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(text = label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    } else {
                        OutlinedButton(
                            onClick = { onSelected(preset) },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(text = label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CustomPolishPromptField(prompt: String, onPromptChanged: (String) -> Unit) {
    val maxChars = DUOIME_MAX_CUSTOM_POLISH_PROMPT_CHARS
    OutlinedTextField(
        value = prompt,
        onValueChange = { next ->
            onPromptChanged(clampVoicePromptCodePoints(next, maxChars))
        },
        label = { Text(stringResource(R.string.duoime_voice_online_polish_custom_prompt_label)) },
        supportingText = {
            Text(
                text = stringResource(
                    R.string.duoime_voice_online_polish_custom_prompt_counter,
                    prompt.codePointCount(0, prompt.length),
                    maxChars
                )
            )
        },
        minLines = 2,
        maxLines = 4,
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
private fun EndpointUrlField(
    label: String,
    placeholder: String,
    value: String,
    errorReason: String?,
    onValueChange: (String) -> Unit
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        placeholder = { Text(placeholder) },
        isError = errorReason != null,
        supportingText = errorReason?.let { reason ->
            { Text(text = reason, color = MaterialTheme.colorScheme.error) }
        },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
private fun ManagedSecretApiKeyEditor(
    secretStore: DuoImeVoiceSecretStore,
    slot: SecretKeySlot,
    onKeyMutated: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var hasSavedKey by remember(secretStore, slot) { mutableStateOf(false) }
    var keyDraft by remember(slot) { mutableStateOf("") }
    var busy by remember(slot) { mutableStateOf(false) }

    LaunchedEffect(secretStore, slot) {
        hasSavedKey = withContext(Dispatchers.IO) { slot.hasKey(secretStore) }
    }

    val statusText = if (hasSavedKey) {
        stringResource(R.string.duoime_voice_online_key_status_saved)
    } else {
        stringResource(R.string.duoime_voice_online_key_status_unset)
    }
    Text(
        text = stringResource(R.string.duoime_voice_online_key_status_summary, statusText),
        style = MaterialTheme.typography.bodySmall
    )
    OutlinedTextField(
        value = keyDraft,
        onValueChange = { keyDraft = it },
        label = { Text(stringResource(R.string.duoime_voice_online_key_input_label)) },
        placeholder = {
            Text(
                stringResource(
                    if (hasSavedKey) {
                        R.string.duoime_voice_online_key_hint_replace
                    } else {
                        R.string.duoime_voice_online_key_hint_new
                    }
                )
            )
        },
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Password,
            autoCorrectEnabled = false
        ),
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        OutlinedButton(
            onClick = {
                val candidate = keyDraft
                if (candidate.isBlank() || busy) return@OutlinedButton
                busy = true
                scope.launch {
                    try {
                        if (withContext(Dispatchers.IO) { slot.saveKey(secretStore, candidate) }) {
                            hasSavedKey = true
                            keyDraft = ""
                            onKeyMutated()
                        }
                    } finally {
                        busy = false
                    }
                }
            },
            enabled = keyDraft.isNotBlank() && !busy,
            modifier = Modifier.weight(1f)
        ) {
            Text(text = stringResource(R.string.duoime_voice_online_key_btn_save))
        }
        OutlinedButton(
            onClick = {
                if (busy) return@OutlinedButton
                busy = true
                scope.launch {
                    try {
                        if (withContext(Dispatchers.IO) { slot.clearKey(secretStore) }) {
                            hasSavedKey = false
                            keyDraft = ""
                            onKeyMutated()
                        }
                    } finally {
                        busy = false
                    }
                }
            },
            enabled = hasSavedKey && !busy,
            modifier = Modifier.weight(1f)
        ) {
            Text(text = stringResource(R.string.duoime_voice_online_key_btn_clear))
        }
    }
}

@Composable
private fun ConnectionTestRow(
    testing: Boolean,
    result: VoiceEndpointTestResult?,
    enabled: Boolean,
    onTest: () -> Unit
) {
    OutlinedButton(
        onClick = onTest,
        enabled = enabled && !testing,
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            text = stringResource(
                if (testing) R.string.duoime_voice_online_test_running else R.string.duoime_voice_online_test_btn
            )
        )
    }
    result?.let { res ->
        val (text, color) = when (res) {
            is VoiceEndpointTestResult.Success -> stringResource(
                R.string.duoime_voice_online_test_ok,
                res.httpStatus,
                res.detail
            ) to MaterialTheme.colorScheme.primary
            is VoiceEndpointTestResult.Failure -> stringResource(
                R.string.duoime_voice_online_test_failed,
                res.detail
            ) to MaterialTheme.colorScheme.error
        }
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = color,
            modifier = Modifier.padding(top = 2.dp)
        )
    }
}
