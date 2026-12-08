// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.settings

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.duoime.core.voice.VoiceEngineKind
import dev.duoime.core.voice.VoiceLanguageHint
import dev.duoime.engine.voice.offline.VoiceModelImportFailureReason
import dev.duoime.engine.voice.offline.VoiceModelLicenseId
import dev.duoime.runtime.DuoImeRuntime
import dev.duoime.runtime.settings.DuoImeSettings
import dev.duoime.runtime.voice.VoiceModelSafImporter
import dev.duoime.runtime.voice.VoiceWorkspaceBusyOp
import dev.duoime.runtime.voice.VoiceWorkspaceCoordinator
import dev.duoime.runtime.voice.VoiceWorkspaceFeedback
import dev.duoime.runtime.voice.VoiceWorkspaceUiState

private enum class PendingVoiceImportMode {
    FILES_OR_ZIP,
    FOLDER
}

/**
 * Material 3 Settings card for DuoIME Voice Input: connectivity capability badge (offline vs
 * online), live `RECORD_AUDIO` permission status & action, insertion/live-preview/silence behavior
 * toggles, Offline Voice ASR Model management (SAF `.zip`, 2-file, or folder import + license
 * notice + removal), and capability-gated online model downloads, OpenAI-compatible STT/LLM polish
 * settings, and encrypted API-key management when supplied on [runtime].
 */
@Suppress("LongParameterList")
@Composable
public fun DuoImeVoiceSettingsCard(
    runtime: DuoImeRuntime,
    settings: DuoImeSettings,
    onSettingsChanged: (DuoImeSettings) -> Unit,
    modifier: Modifier = Modifier,
    title: String? = null,
    collapsible: Boolean = false,
    initiallyExpanded: Boolean = !collapsible
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val isOnlineSupported = runtime.isOnlineVoiceSupported
    var hasMicPermission by remember { mutableStateOf(checkMicPermission(context)) }
    var deniedOnce by remember { mutableStateOf(false) }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasMicPermission = granted || checkMicPermission(context)
        if (!hasMicPermission) {
            deniedOnce = true
        }
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasMicPermission = checkMicPermission(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val voiceSummary = if (!hasMicPermission) {
        stringResource(R.string.duoime_voice_perm_summary, stringResource(R.string.duoime_voice_perm_denied))
    } else if (isOnlineSupported) {
        stringResource(R.string.duoime_voice_flavor_badge_online)
    } else {
        stringResource(R.string.duoime_voice_flavor_badge_offline)
    }
    DuoImeCollapsibleCard(
        title = title ?: stringResource(R.string.duoime_card_voice_title),
        summary = voiceSummary,
        modifier = modifier,
        collapsible = collapsible,
        initiallyExpanded = initiallyExpanded,
        summaryIsWarning = !hasMicPermission
    ) {
        VoiceConnectivityBadge(isOnlineSupported = isOnlineSupported)

        VoiceMicPermissionSection(
            hasMicPermission = hasMicPermission,
            deniedOnce = deniedOnce,
            onRequestPermission = { micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) },
            onOpenAppSettings = { openAppDetailsSettings(context) }
        )

        VoiceBehaviorTogglesSection(
            runtime = runtime,
            settings = settings,
            isOnlineSupported = isOnlineSupported,
            onSettingsChanged = onSettingsChanged
        )

        HorizontalDivider()

        OfflineVoiceModelSection(voiceWorkspace = runtime.voiceWorkspace)

        OnlineVoiceCapabilitySections(
            runtime = runtime,
            settings = settings,
            onSettingsChanged = onSettingsChanged
        )
    }
}

@Composable
private fun VoiceMicPermissionSection(
    hasMicPermission: Boolean,
    deniedOnce: Boolean,
    onRequestPermission: () -> Unit,
    onOpenAppSettings: () -> Unit
) {
    val micStatusText = if (hasMicPermission) {
        stringResource(R.string.duoime_voice_perm_granted)
    } else {
        stringResource(R.string.duoime_voice_perm_denied)
    }
    Text(
        text = stringResource(R.string.duoime_voice_perm_summary, micStatusText),
        style = MaterialTheme.typography.bodySmall
    )
    if (!hasMicPermission) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = onRequestPermission,
                modifier = Modifier.weight(1f)
            ) {
                Text(text = stringResource(R.string.duoime_voice_btn_grant_mic))
            }
            if (deniedOnce) {
                OutlinedButton(
                    onClick = onOpenAppSettings,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(text = stringResource(R.string.duoime_voice_btn_open_app_settings))
                }
            }
        }
    }
}

@Composable
private fun VoiceBehaviorTogglesSection(
    runtime: DuoImeRuntime,
    settings: DuoImeSettings,
    isOnlineSupported: Boolean,
    onSettingsChanged: (DuoImeSettings) -> Unit
) {
    if (isOnlineSupported) {
        Text(
            text = stringResource(R.string.duoime_voice_pref_engine_title),
            style = MaterialTheme.typography.titleSmall
        )
        VoiceOptionRow(
            options = listOf(
                VoiceEngineKind.OFFLINE to stringResource(R.string.duoime_voice_pref_engine_offline),
                VoiceEngineKind.ONLINE to stringResource(R.string.duoime_voice_pref_engine_online)
            ),
            selected = settings.voiceEngineKind,
            onSelected = { kind -> runtime.settingsStore.updateVoiceQuickSelection(engineKind = kind) }
        )
    }

    Text(
        text = stringResource(R.string.duoime_voice_pref_lang_title),
        style = MaterialTheme.typography.titleSmall
    )
    VoiceOptionRow(
        options = listOf(
            VoiceLanguageHint.AUTO to stringResource(R.string.duoime_voice_pref_lang_auto),
            VoiceLanguageHint.CHINESE to stringResource(R.string.duoime_voice_pref_lang_zh),
            VoiceLanguageHint.ENGLISH to stringResource(R.string.duoime_voice_pref_lang_en)
        ),
        selected = settings.voiceLanguageHint,
        onSelected = { hint -> runtime.settingsStore.updateVoiceQuickSelection(languageHint = hint) }
    )

    DuoImeSettingSwitchRow(
        title = stringResource(R.string.duoime_voice_pref_live_preview),
        checked = settings.voiceLivePreview,
        onCheckedChange = { onSettingsChanged(settings.copy(voiceLivePreview = it)) }
    )
    Text(
        text = stringResource(R.string.duoime_voice_pref_live_preview_desc),
        style = MaterialTheme.typography.bodySmall
    )

    DuoImeSettingSwitchRow(
        title = stringResource(R.string.duoime_voice_pref_silence_auto_stop),
        checked = settings.voiceSilenceAutoStop,
        onCheckedChange = { onSettingsChanged(settings.copy(voiceSilenceAutoStop = it)) }
    )
    Text(
        text = stringResource(R.string.duoime_voice_pref_silence_auto_stop_desc),
        style = MaterialTheme.typography.bodySmall
    )

    if (isOnlineSupported) {
        DuoImeSettingSwitchRow(
            title = stringResource(R.string.duoime_voice_pref_allow_lan_http),
            checked = settings.voiceAllowLanHttp,
            onCheckedChange = { onSettingsChanged(settings.copy(voiceAllowLanHttp = it)) }
        )
        Text(
            text = stringResource(R.string.duoime_voice_pref_allow_lan_http_desc),
            style = MaterialTheme.typography.bodySmall
        )
    }
}

@Composable
private fun <T> VoiceOptionRow(options: List<Pair<T, String>>, selected: T, onSelected: (T) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        for ((value, label) in options) {
            if (selected == value) {
                Button(
                    onClick = { onSelected(value) },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(text = label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            } else {
                OutlinedButton(
                    onClick = { onSelected(value) },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(text = label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun OfflineVoiceModelSection(voiceWorkspace: VoiceWorkspaceCoordinator) {
    val modelState by voiceWorkspace.uiState.collectAsState()
    var pendingImportMode by remember { mutableStateOf<PendingVoiceImportMode?>(null) }
    var showRemoveConfirm by remember { mutableStateOf(false) }

    val filesLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            voiceWorkspace.importDocuments(uris)
        }
    }
    val folderLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            voiceWorkspace.importFolder(treeUri)
        }
    }

    LaunchedEffect(voiceWorkspace) {
        voiceWorkspace.refreshStatus()
    }

    pendingImportMode?.let { mode ->
        VoiceImportLicenseDialog(
            onConfirm = {
                pendingImportMode = null
                when (mode) {
                    PendingVoiceImportMode.FILES_OR_ZIP ->
                        filesLauncher.launch(VoiceModelSafImporter.importMimeTypes())
                    PendingVoiceImportMode.FOLDER -> folderLauncher.launch(null)
                }
            },
            onDismiss = { pendingImportMode = null }
        )
    }

    if (showRemoveConfirm) {
        VoiceRemoveModelDialog(
            onConfirm = {
                showRemoveConfirm = false
                voiceWorkspace.removeModel()
            },
            onDismiss = { showRemoveConfirm = false }
        )
    }

    OfflineVoiceModelStatusAndActions(
        modelState = modelState,
        onImportFiles = { pendingImportMode = PendingVoiceImportMode.FILES_OR_ZIP },
        onImportFolder = { pendingImportMode = PendingVoiceImportMode.FOLDER },
        onRemoveClick = { showRemoveConfirm = true }
    )
}

@Composable
private fun OfflineVoiceModelStatusAndActions(
    modelState: VoiceWorkspaceUiState,
    onImportFiles: () -> Unit,
    onImportFolder: () -> Unit,
    onRemoveClick: () -> Unit
) {
    Text(
        text = stringResource(R.string.duoime_voice_model_section_title),
        style = MaterialTheme.typography.titleSmall
    )
    Text(
        text = formatVoiceModelStatus(modelState),
        style = MaterialTheme.typography.bodySmall
    )
    if (modelState.isInstalled) {
        VoiceModelLicenseBadge(licenseId = modelState.licenseId)
    }
    Text(
        text = stringResource(R.string.duoime_voice_model_description),
        style = MaterialTheme.typography.bodySmall
    )

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        OutlinedButton(
            onClick = onImportFiles,
            enabled = !modelState.isBusy,
            modifier = Modifier.weight(1f)
        ) {
            Text(text = stringResource(R.string.duoime_voice_model_btn_import_files))
        }
        OutlinedButton(
            onClick = onImportFolder,
            enabled = !modelState.isBusy,
            modifier = Modifier.weight(1f)
        ) {
            Text(text = stringResource(R.string.duoime_voice_model_btn_import_folder))
        }
    }

    if (modelState.isInstalled) {
        OutlinedButton(
            onClick = onRemoveClick,
            enabled = !modelState.isBusy,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(text = stringResource(R.string.duoime_voice_model_btn_remove))
        }
    }

    OfflineVoiceModelBusyAndFeedback(modelState = modelState)
}

@Composable
private fun OfflineVoiceModelBusyAndFeedback(modelState: VoiceWorkspaceUiState) {
    modelState.busyOp?.let { busyOp ->
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        val busyLabel = when (busyOp) {
            VoiceWorkspaceBusyOp.IMPORTING -> stringResource(R.string.duoime_voice_model_busy_importing)
            VoiceWorkspaceBusyOp.REMOVING -> stringResource(R.string.duoime_voice_model_busy_removing)
        }
        Text(text = busyLabel, style = MaterialTheme.typography.bodySmall)
    }

    modelState.feedback?.let { feedback ->
        val color = if (feedback is VoiceWorkspaceFeedback.Failed) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.primary
        }
        Text(
            text = formatVoiceFeedback(feedback),
            style = MaterialTheme.typography.bodySmall,
            color = color
        )
    }
}

@Composable
private fun VoiceImportLicenseDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.duoime_voice_model_license_dialog_title)) },
        text = { Text(text = stringResource(R.string.duoime_voice_model_license_dialog_body)) },
        confirmButton = {
            Button(onClick = onConfirm) {
                Text(text = stringResource(R.string.duoime_voice_model_license_dialog_confirm))
            }
        },
        dismissButton = {
            OutlinedButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.duoime_btn_cancel))
            }
        }
    )
}

@Composable
private fun VoiceRemoveModelDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.duoime_voice_model_remove_dialog_title)) },
        text = { Text(text = stringResource(R.string.duoime_voice_model_remove_dialog_body)) },
        confirmButton = {
            Button(onClick = onConfirm) {
                Text(text = stringResource(R.string.duoime_voice_model_btn_remove))
            }
        },
        dismissButton = {
            OutlinedButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.duoime_btn_cancel))
            }
        }
    )
}

@Composable
private fun VoiceModelLicenseBadge(licenseId: VoiceModelLicenseId) {
    val label = when (licenseId) {
        VoiceModelLicenseId.FUNASR_MODEL_LICENSE_V1_1 -> stringResource(R.string.duoime_voice_model_license_funasr)
        VoiceModelLicenseId.APACHE_2_0 -> stringResource(R.string.duoime_voice_model_license_apache2)
        VoiceModelLicenseId.UNKNOWN -> stringResource(R.string.duoime_voice_model_license_unknown)
    }
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        shape = MaterialTheme.shapes.small
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

@Composable
private fun VoiceConnectivityBadge(isOnlineSupported: Boolean) {
    val containerColor = if (isOnlineSupported) {
        MaterialTheme.colorScheme.secondaryContainer
    } else {
        MaterialTheme.colorScheme.primaryContainer
    }
    val contentColor = if (isOnlineSupported) {
        MaterialTheme.colorScheme.onSecondaryContainer
    } else {
        MaterialTheme.colorScheme.onPrimaryContainer
    }
    Surface(
        color = containerColor,
        contentColor = contentColor,
        shape = MaterialTheme.shapes.small
    ) {
        Text(
            text = stringResource(
                if (isOnlineSupported) {
                    R.string.duoime_voice_flavor_badge_online
                } else {
                    R.string.duoime_voice_flavor_badge_offline
                }
            ),
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        )
    }
}

@Composable
private fun formatVoiceModelStatus(state: VoiceWorkspaceUiState): String {
    if (!state.loaded) {
        return stringResource(R.string.duoime_voice_model_status_checking)
    }
    if (!state.isInstalled) {
        return stringResource(R.string.duoime_voice_model_status_missing)
    }
    val name = state.displayName ?: stringResource(R.string.duoime_voice_model_name_custom)
    return stringResource(
        R.string.duoime_voice_model_status_installed,
        name,
        formatSettingsMiB(state.modelSizeBytes),
        state.vocabSize
    )
}

@Composable
private fun formatVoiceFeedback(feedback: VoiceWorkspaceFeedback): String = when (feedback) {
    is VoiceWorkspaceFeedback.Imported -> stringResource(
        R.string.duoime_voice_model_feedback_imported,
        feedback.displayName,
        formatSettingsMiB(feedback.modelSizeBytes),
        feedback.vocabSize
    )
    VoiceWorkspaceFeedback.Removed -> stringResource(R.string.duoime_voice_model_feedback_removed)
    is VoiceWorkspaceFeedback.Failed -> {
        val reasonText = formatVoiceFailureReason(feedback.reason)
        if (feedback.rolledBack) {
            stringResource(R.string.duoime_voice_model_feedback_failed_rolled_back, reasonText)
        } else {
            stringResource(R.string.duoime_voice_model_feedback_failed, reasonText)
        }
    }
}

@Composable
private fun formatVoiceFailureReason(reason: VoiceModelImportFailureReason): String = when (reason) {
    VoiceModelImportFailureReason.EMPTY_ARCHIVE -> stringResource(R.string.duoime_voice_model_err_empty)
    VoiceModelImportFailureReason.MISSING_MODEL -> stringResource(R.string.duoime_voice_model_err_missing_model)
    VoiceModelImportFailureReason.MISSING_TOKENS -> stringResource(R.string.duoime_voice_model_err_missing_tokens)
    VoiceModelImportFailureReason.INVALID_MODEL -> stringResource(R.string.duoime_voice_model_err_invalid_model)
    VoiceModelImportFailureReason.INVALID_TOKENS -> stringResource(R.string.duoime_voice_model_err_invalid_tokens)
    VoiceModelImportFailureReason.TOO_MANY_FILES -> stringResource(R.string.duoime_voice_model_err_too_many_files)
    VoiceModelImportFailureReason.FILE_TOO_LARGE -> stringResource(R.string.duoime_voice_model_err_file_too_large)
    VoiceModelImportFailureReason.TOTAL_SIZE_TOO_LARGE -> stringResource(
        R.string.duoime_voice_model_err_total_too_large
    )
    VoiceModelImportFailureReason.UNSAFE_PATH -> stringResource(R.string.duoime_voice_model_err_unsafe_path)
    VoiceModelImportFailureReason.FORBIDDEN_FILE_TYPE -> stringResource(R.string.duoime_voice_model_err_forbidden_type)
    VoiceModelImportFailureReason.IO_ERROR -> stringResource(R.string.duoime_voice_model_err_io)
    VoiceModelImportFailureReason.VALIDATION_FAILED -> stringResource(R.string.duoime_voice_model_err_validation_failed)
}

private fun checkMicPermission(context: Context): Boolean = ContextCompat.checkSelfPermission(
    context,
    Manifest.permission.RECORD_AUDIO
) == PackageManager.PERMISSION_GRANTED

private fun openAppDetailsSettings(context: Context) {
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null)
    )
    runCatching { context.startActivity(intent) }
}
