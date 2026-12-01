// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.settings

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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.duoime.app.DuoImeAppRuntime
import dev.duoime.app.R
import dev.duoime.app.voice.VoiceDownloadPhase
import dev.duoime.app.voice.VoiceDownloadUiFeedback
import dev.duoime.app.voice.VoiceDownloadUiState
import dev.duoime.app.voice.VoiceFlavorBridge
import dev.duoime.app.voice.VoiceOnlineDownloadCoordinator
import dev.duoime.core.voice.VoiceErrorCode
import dev.duoime.core.voice.VoicePolishPreset
import dev.duoime.engine.voice.offline.VoiceModelArchitecture
import dev.duoime.engine.voice.online.OnlinePolishConfig
import dev.duoime.engine.voice.online.OnlineSttConfig
import dev.duoime.engine.voice.online.OpenAiCompatibleTextPolisher
import dev.duoime.engine.voice.online.OpenAiCompatibleVoiceRecognizer
import dev.duoime.engine.voice.online.VoiceConnectionTestResult
import dev.duoime.engine.voice.online.VoiceDownloadFailureReason
import dev.duoime.engine.voice.online.VoiceDownloadableModelId
import dev.duoime.engine.voice.online.VoiceEndpointPolicy
import dev.duoime.engine.voice.online.VoiceEndpointValidation
import dev.duoime.runtime.voice.DuoImeVoiceSecretStore
import dev.duoime.runtime.voice.VoiceSecretReadResult
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val ONLINE_BYTES_PER_MIB: Double = 1024.0 * 1024.0
private const val PRESET_GROQ_CHAT_MODEL: String = "llama-3.3-70b-versatile"
private const val PRESET_SILICONFLOW_CHAT_MODEL: String = "Qwen/Qwen2.5-7B-Instruct"
private const val PRESET_LAN_URL: String = "http://localhost:8000/v1"
private const val PRESET_LAN_STT_MODEL: String = "whisper-1"

private enum class OnlineSttPreset(
    val baseUrl: String,
    val sttModel: String,
    val suggestedPolishModel: String
) {
    OPENAI(
        baseUrl = OnlineSttConfig.PRESET_OPENAI_URL,
        sttModel = OnlineSttConfig.PRESET_OPENAI_MODEL,
        suggestedPolishModel = OnlinePolishConfig.DEFAULT_MODEL_OPENAI
    ),
    GROQ(
        baseUrl = OnlineSttConfig.PRESET_GROQ_URL,
        sttModel = OnlineSttConfig.PRESET_GROQ_MODEL,
        suggestedPolishModel = PRESET_GROQ_CHAT_MODEL
    ),
    SILICONFLOW(
        baseUrl = OnlineSttConfig.PRESET_SILICONFLOW_URL,
        sttModel = OnlineSttConfig.PRESET_SILICONFLOW_MODEL,
        suggestedPolishModel = PRESET_SILICONFLOW_CHAT_MODEL
    ),
    CUSTOM_LAN(
        baseUrl = PRESET_LAN_URL,
        sttModel = PRESET_LAN_STT_MODEL,
        suggestedPolishModel = ""
    )
}

/**
 * `online`-flavor Settings controls: one-tap verified HTTPS offline model downloads, OpenAI-compatible
 * STT endpoint + Android Keystore API key management, and independent Stage-2 LLM polish config.
 */
@Composable
internal fun OnlineVoiceSettingsContent(settings: DuoImeSettings, onSettingsChanged: (DuoImeSettings) -> Unit) {
    HorizontalDivider()
    OnlineModelDownloadSection()

    HorizontalDivider()
    OnlineSttConfigSection(
        settings = settings,
        onSettingsChanged = onSettingsChanged
    )

    HorizontalDivider()
    OnlinePolishConfigSection(
        settings = settings,
        onSettingsChanged = onSettingsChanged
    )
}

internal enum class OnlineModelButtonMode {
    DOWNLOAD,
    RE_DOWNLOAD,
    SWITCH_AND_DOWNLOAD
}

internal data class OnlineModelButtonPresentation(
    val mode: OnlineModelButtonMode,
    val highlighted: Boolean
)

internal fun resolveOnlineModelButtonPresentation(
    isInstalled: Boolean,
    installedArchitecture: VoiceModelArchitecture?,
    target: VoiceDownloadableModelId
): OnlineModelButtonPresentation {
    if (!isInstalled) {
        return OnlineModelButtonPresentation(
            mode = OnlineModelButtonMode.DOWNLOAD,
            highlighted = target == VoiceDownloadableModelId.SENSE_VOICE_SMALL
        )
    }
    val matchesTarget = when (target) {
        VoiceDownloadableModelId.SENSE_VOICE_SMALL -> installedArchitecture == VoiceModelArchitecture.SENSE_VOICE_CTC
        VoiceDownloadableModelId.PARAFORMER_ZH -> installedArchitecture == VoiceModelArchitecture.PARAFORMER
    }
    return OnlineModelButtonPresentation(
        mode = if (matchesTarget) OnlineModelButtonMode.RE_DOWNLOAD else OnlineModelButtonMode.SWITCH_AND_DOWNLOAD,
        highlighted = false
    )
}

@Composable
private fun OnlineModelDownloadSection() {
    val context = LocalContext.current
    val dlState by VoiceOnlineDownloadCoordinator.uiState.collectAsState()
    val voiceWorkspace = remember(context) { DuoImeAppRuntime.get(context).voiceWorkspace }
    val workspaceState by voiceWorkspace.uiState.collectAsState()
    var showSenseVoiceConsent by remember { mutableStateOf(false) }

    if (showSenseVoiceConsent) {
        SenseVoiceDownloadConsentDialog(
            onConfirm = {
                showSenseVoiceConsent = false
                VoiceOnlineDownloadCoordinator.startDownload(
                    context = context,
                    modelId = VoiceDownloadableModelId.SENSE_VOICE_SMALL,
                    licenseConsentAccepted = true
                )
            },
            onDismiss = { showSenseVoiceConsent = false }
        )
    }

    val senseVoicePresentation = resolveOnlineModelButtonPresentation(
        isInstalled = workspaceState.isInstalled,
        installedArchitecture = workspaceState.architecture,
        target = VoiceDownloadableModelId.SENSE_VOICE_SMALL
    )
    val paraformerPresentation = resolveOnlineModelButtonPresentation(
        isInstalled = workspaceState.isInstalled,
        installedArchitecture = workspaceState.architecture,
        target = VoiceDownloadableModelId.PARAFORMER_ZH
    )

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.voice_online_dl_section_title),
            style = MaterialTheme.typography.titleSmall
        )
        Text(
            text = stringResource(R.string.voice_online_dl_desc),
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
                VoiceOnlineDownloadCoordinator.startDownload(context, VoiceDownloadableModelId.PARAFORMER_ZH)
            }
        )
        OnlineModelDownloadProgressAndFeedback(
            dlState = dlState,
            onCancel = VoiceOnlineDownloadCoordinator::cancelDownload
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
        OnlineModelButtonMode.DOWNLOAD -> R.string.voice_online_dl_btn_sensevoice
        OnlineModelButtonMode.RE_DOWNLOAD -> R.string.voice_online_dl_btn_sensevoice_redownload
        OnlineModelButtonMode.SWITCH_AND_DOWNLOAD -> R.string.voice_online_dl_btn_sensevoice_switch
    }
)

@Composable
private fun resolveParaformerButtonLabel(mode: OnlineModelButtonMode): String = stringResource(
    when (mode) {
        OnlineModelButtonMode.DOWNLOAD -> R.string.voice_online_dl_btn_paraformer
        OnlineModelButtonMode.RE_DOWNLOAD -> R.string.voice_online_dl_btn_paraformer_redownload
        OnlineModelButtonMode.SWITCH_AND_DOWNLOAD -> R.string.voice_online_dl_btn_paraformer_switch
    }
)

@Composable
private fun OnlineModelDownloadProgressAndFeedback(dlState: VoiceDownloadUiState, onCancel: () -> Unit) {
    if (dlState.phase == VoiceDownloadPhase.DOWNLOADING) {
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
                    R.string.voice_online_dl_progress,
                    formatOnlineMiB(dlState.bytesDownloaded),
                    formatOnlineMiB(dlState.totalBytes)
                ),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f)
            )
            OutlinedButton(onClick = onCancel) {
                Text(text = stringResource(R.string.btn_cancel))
            }
        }
    } else if (dlState.phase == VoiceDownloadPhase.INSTALLING) {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        Text(
            text = stringResource(R.string.voice_online_dl_installing),
            style = MaterialTheme.typography.bodySmall
        )
    }

    dlState.feedback?.let { feedback ->
        val isError = feedback is VoiceDownloadUiFeedback.DownloadFailed ||
            feedback is VoiceDownloadUiFeedback.InstallFailed
        val color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
        Text(
            text = formatDownloadFeedback(feedback),
            style = MaterialTheme.typography.bodySmall,
            color = color
        )
    }
}

@Composable
private fun SenseVoiceDownloadConsentDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.voice_online_dl_sensevoice_dialog_title)) },
        text = { Text(text = stringResource(R.string.voice_online_dl_sensevoice_dialog_body)) },
        confirmButton = {
            Button(onClick = onConfirm) {
                Text(text = stringResource(R.string.voice_online_dl_sensevoice_dialog_confirm))
            }
        },
        dismissButton = {
            OutlinedButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.btn_cancel))
            }
        }
    )
}

private enum class KeystoreKeySlot {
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
private fun OnlineSttConfigSection(settings: DuoImeSettings, onSettingsChanged: (DuoImeSettings) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val secretStore = remember(context) { VoiceFlavorBridge.getSecretStore(context) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<VoiceConnectionTestResult?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.voice_online_stt_title),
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
            label = stringResource(R.string.voice_online_base_url_label),
            placeholder = stringResource(R.string.voice_online_base_url_hint),
            value = settings.voiceSttBaseUrl,
            allowLocalHttp = settings.voiceAllowLanHttp,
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
            label = { Text(stringResource(R.string.voice_online_stt_model_label)) },
            placeholder = { Text(OnlineSttConfig.PRESET_OPENAI_MODEL) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        ManagedKeystoreApiKeyEditor(
            slot = KeystoreKeySlot.STT,
            onKeyMutated = { testResult = null }
        )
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
                            when (val read = secretStore.readSecretsResult()) {
                                VoiceSecretReadResult.TransientUnavailable -> VoiceConnectionTestResult.Failure(
                                    VoiceErrorCode.RECOGNITION_FAILED,
                                    "Android Keystore temporarily unavailable"
                                )
                                is VoiceSecretReadResult.Loaded -> OpenAiCompatibleVoiceRecognizer.testConnection(
                                    OnlineSttConfig(
                                        baseUrl = settings.voiceSttBaseUrl,
                                        apiKey = read.secrets.sttApiKey,
                                        model = settings.voiceSttModel,
                                        allowLocalHttp = settings.voiceAllowLanHttp
                                    )
                                )
                            }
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
            OnlineSttPreset.OPENAI to stringResource(R.string.voice_online_preset_openai),
            OnlineSttPreset.GROQ to stringResource(R.string.voice_online_preset_groq)
        ),
        listOf(
            OnlineSttPreset.SILICONFLOW to stringResource(R.string.voice_online_preset_siliconflow),
            OnlineSttPreset.CUSTOM_LAN to stringResource(R.string.voice_online_preset_custom_lan)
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
private fun OnlinePolishConfigSection(settings: DuoImeSettings, onSettingsChanged: (DuoImeSettings) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val secretStore = remember(context) { VoiceFlavorBridge.getSecretStore(context) }
    val prefs = remember(context) { DuoImePreferences(context) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<VoiceConnectionTestResult?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.voice_online_polish_title),
            style = MaterialTheme.typography.titleSmall
        )
        Text(
            text = stringResource(R.string.voice_online_polish_desc),
            style = MaterialTheme.typography.bodySmall
        )
        PolishPresetSelector(
            selected = settings.voicePolishPreset,
            onSelected = { preset -> prefs.updateVoiceQuickSelection(polishPreset = preset) }
        )
        if (settings.voicePolishPreset == VoicePolishPreset.CUSTOM) {
            CustomPolishPromptField(
                prompt = settings.voicePolishCustomPrompt,
                onPromptChanged = { onSettingsChanged(settings.copy(voicePolishCustomPrompt = it)) }
            )
        }
        SettingSwitchRow(
            title = stringResource(R.string.voice_online_polish_reuse_stt),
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
            label = { Text(stringResource(R.string.voice_online_polish_model_label)) },
            placeholder = { Text(OnlinePolishConfig.DEFAULT_MODEL_OPENAI) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        if (!settings.voicePolishReuseStt) {
            EndpointUrlField(
                label = stringResource(R.string.voice_online_polish_url_label),
                placeholder = stringResource(R.string.voice_online_base_url_hint),
                value = settings.voicePolishBaseUrl,
                allowLocalHttp = settings.voiceAllowLanHttp,
                onValueChange = {
                    testResult = null
                    onSettingsChanged(settings.copy(voicePolishBaseUrl = it))
                }
            )
            ManagedKeystoreApiKeyEditor(
                slot = KeystoreKeySlot.POLISH,
                onKeyMutated = { testResult = null }
            )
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
                            when (val read = secretStore.readSecretsResult()) {
                                VoiceSecretReadResult.TransientUnavailable -> VoiceConnectionTestResult.Failure(
                                    VoiceErrorCode.RECOGNITION_FAILED,
                                    "Android Keystore temporarily unavailable"
                                )
                                is VoiceSecretReadResult.Loaded -> {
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
                                    )
                                }
                            }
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
            VoicePolishPreset.OFF to stringResource(R.string.voice_online_polish_off),
            VoicePolishPreset.CLEAN to stringResource(R.string.voice_online_polish_clean),
            VoicePolishPreset.CONCISE to stringResource(R.string.voice_online_polish_concise)
        ),
        listOf(
            VoicePolishPreset.TRANSLATE_EN_ZH to stringResource(R.string.voice_online_polish_translate),
            VoicePolishPreset.CUSTOM to stringResource(R.string.voice_online_polish_custom)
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
    val maxChars = OnlinePolishConfig.MAX_CUSTOM_PROMPT_CHARS
    OutlinedTextField(
        value = prompt,
        onValueChange = { next ->
            val clamped = clampPromptCodePoints(next, maxChars)
            onPromptChanged(clamped)
        },
        label = { Text(stringResource(R.string.voice_online_polish_custom_prompt_label)) },
        supportingText = {
            Text(
                text = stringResource(
                    R.string.voice_online_polish_custom_prompt_counter,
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
    allowLocalHttp: Boolean,
    onValueChange: (String) -> Unit
) {
    val validation = remember(value, allowLocalHttp) {
        if (value.isBlank()) null else VoiceEndpointPolicy.validateBaseUrl(value, allowLocalHttp)
    }
    val errorReason = (validation as? VoiceEndpointValidation.Invalid)?.reason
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
private fun ManagedKeystoreApiKeyEditor(slot: KeystoreKeySlot, onKeyMutated: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val secretStore = remember(context) { VoiceFlavorBridge.getSecretStore(context) }
    var hasSavedKey by remember(secretStore, slot) { mutableStateOf(false) }
    var keyDraft by remember(slot) { mutableStateOf("") }
    var busy by remember(slot) { mutableStateOf(false) }

    LaunchedEffect(secretStore, slot) {
        hasSavedKey = withContext(Dispatchers.IO) { slot.hasKey(secretStore) }
    }

    val statusText = if (hasSavedKey) {
        stringResource(R.string.voice_online_key_status_saved)
    } else {
        stringResource(R.string.voice_online_key_status_unset)
    }
    Text(
        text = stringResource(R.string.voice_online_key_status_summary, statusText),
        style = MaterialTheme.typography.bodySmall
    )
    OutlinedTextField(
        value = keyDraft,
        onValueChange = { keyDraft = it },
        label = { Text(stringResource(R.string.voice_online_key_input_label)) },
        placeholder = {
            Text(
                stringResource(
                    if (hasSavedKey) R.string.voice_online_key_hint_replace else R.string.voice_online_key_hint_new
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
            Text(text = stringResource(R.string.voice_online_key_btn_save))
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
            Text(text = stringResource(R.string.voice_online_key_btn_clear))
        }
    }
}

@Composable
private fun ConnectionTestRow(
    testing: Boolean,
    result: VoiceConnectionTestResult?,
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
                if (testing) R.string.voice_online_test_running else R.string.voice_online_test_btn
            )
        )
    }
    result?.let { res ->
        val (text, color) = when (res) {
            is VoiceConnectionTestResult.Success -> stringResource(
                R.string.voice_online_test_ok,
                res.httpStatus,
                res.detail
            ) to MaterialTheme.colorScheme.primary
            is VoiceConnectionTestResult.Failure -> stringResource(
                R.string.voice_online_test_failed,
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

@Composable
private fun formatDownloadFeedback(feedback: VoiceDownloadUiFeedback): String = when (feedback) {
    is VoiceDownloadUiFeedback.Installed -> stringResource(
        R.string.voice_online_dl_feedback_installed,
        feedback.displayName
    )
    VoiceDownloadUiFeedback.Cancelled -> stringResource(R.string.voice_online_dl_feedback_cancelled)
    is VoiceDownloadUiFeedback.DownloadFailed -> stringResource(
        R.string.voice_online_dl_feedback_failed,
        formatDownloadFailureReason(feedback.reason)
    )
    is VoiceDownloadUiFeedback.InstallFailed -> stringResource(
        R.string.voice_online_dl_feedback_install_failed,
        feedback.reason.name
    )
}

@Composable
private fun formatDownloadFailureReason(reason: VoiceDownloadFailureReason): String = when (reason) {
    VoiceDownloadFailureReason.CONSENT_REQUIRED -> stringResource(R.string.voice_online_dl_err_consent_required)
    VoiceDownloadFailureReason.UNSAFE_URL -> stringResource(R.string.voice_online_dl_err_unsafe_url)
    VoiceDownloadFailureReason.HTTP_ERROR -> stringResource(R.string.voice_online_dl_err_http)
    VoiceDownloadFailureReason.NETWORK_ERROR -> stringResource(R.string.voice_online_dl_err_network)
    VoiceDownloadFailureReason.TIMEOUT -> stringResource(R.string.voice_online_dl_err_timeout)
    VoiceDownloadFailureReason.SHA256_MISMATCH -> stringResource(R.string.voice_online_dl_err_sha256)
    VoiceDownloadFailureReason.SIZE_LIMIT_EXCEEDED -> stringResource(R.string.voice_online_dl_err_size)
    VoiceDownloadFailureReason.IO_ERROR -> stringResource(R.string.voice_online_dl_err_io)
}

private fun formatOnlineMiB(bytes: Long): String =
    String.format(Locale.US, "%.1f", bytes.coerceAtLeast(0L).toDouble() / ONLINE_BYTES_PER_MIB)

private fun clampPromptCodePoints(text: String, maxCodePoints: Int): String {
    if (text.codePointCount(0, text.length) <= maxCodePoints) return text
    return text.substring(0, text.offsetByCodePoints(0, maxCodePoints))
}
