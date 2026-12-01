// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.duoime.engine.handwriting.HandwritingImportFailureReason
import dev.duoime.engine.handwriting.HandwritingModelSource
import dev.duoime.runtime.DuoImeRuntime
import dev.duoime.runtime.download.DuoImeHandwritingDownloadCapability
import dev.duoime.runtime.download.ModelDownloadFeedback
import dev.duoime.runtime.download.ModelDownloadPhase
import dev.duoime.runtime.handwriting.HandwritingBusyOp
import dev.duoime.runtime.handwriting.HandwritingSafImporter
import dev.duoime.runtime.handwriting.HandwritingWorkspaceFeedback
import dev.duoime.runtime.handwriting.HandwritingWorkspaceUiState

/**
 * Material 3 Settings card managing DuoIME's offline PP-OCRv5 handwriting model: active status,
 * SAF import (`.zip` or `.onnx` + `ppocrv5_dict.txt`) gated behind an upfront Apache-2.0 notice
 * dialog, reset/removal, and capability-gated online model download when supplied on [runtime].
 */
@Composable
public fun DuoImeHandwritingSettingsCard(runtime: DuoImeRuntime, modifier: Modifier = Modifier, title: String? = null) {
    val handwritingWorkspace = runtime.handwritingWorkspace
    val state by handwritingWorkspace.uiState.collectAsState()
    var showImportNotice by remember { mutableStateOf(false) }
    var showResetConfirm by remember { mutableStateOf(false) }

    val modelLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            handwritingWorkspace.importDocuments(uris)
        }
    }

    LaunchedEffect(handwritingWorkspace) {
        handwritingWorkspace.refreshStatus()
    }

    if (showImportNotice) {
        HandwritingImportNoticeDialog(
            onConfirm = {
                showImportNotice = false
                modelLauncher.launch(HandwritingSafImporter.importMimeTypes())
            },
            onDismiss = { showImportNotice = false }
        )
    }

    if (showResetConfirm) {
        HandwritingResetConfirmDialog(
            hasBundledModel = state.hasBundledModel,
            onConfirm = {
                showResetConfirm = false
                handwritingWorkspace.resetToBundled()
            },
            onDismiss = { showResetConfirm = false }
        )
    }

    Card(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = title ?: stringResource(R.string.duoime_card_handwriting_title),
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = formatHandwritingModelStatus(state),
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                text = stringResource(R.string.duoime_hw_model_description),
                style = MaterialTheme.typography.bodySmall
            )
            HandwritingActionsRow(
                state = state,
                onImportClick = { showImportNotice = true },
                onResetClick = { showResetConfirm = true }
            )
            HandwritingBusyAndFeedback(state = state)
            runtime.modelDownloadCapabilities.handwritingDownloader?.let { downloader ->
                HandwritingOnlineDownloadSection(
                    downloader = downloader,
                    hasCustomModel = state.hasCustomModel,
                    isWorkspaceBusy = state.isBusy
                )
            }
        }
    }
}

@Composable
private fun HandwritingActionsRow(
    state: HandwritingWorkspaceUiState,
    onImportClick: () -> Unit,
    onResetClick: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        OutlinedButton(
            onClick = onImportClick,
            enabled = !state.isBusy,
            modifier = Modifier.weight(1f)
        ) {
            Text(text = stringResource(R.string.duoime_hw_btn_import_model))
        }
        OutlinedButton(
            onClick = onResetClick,
            enabled = !state.isBusy && state.hasCustomModel,
            modifier = Modifier.weight(1f)
        ) {
            val resetLabel = if (state.hasBundledModel) {
                stringResource(R.string.duoime_hw_btn_reset_bundled)
            } else {
                stringResource(R.string.duoime_hw_btn_remove_model)
            }
            Text(text = resetLabel)
        }
    }
}

@Composable
private fun HandwritingBusyAndFeedback(state: HandwritingWorkspaceUiState) {
    state.busyOp?.let { busyOp ->
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        val busyLabel = when (busyOp) {
            HandwritingBusyOp.IMPORTING -> stringResource(R.string.duoime_hw_busy_importing)
            HandwritingBusyOp.RESETTING -> if (state.hasBundledModel) {
                stringResource(R.string.duoime_hw_busy_resetting)
            } else {
                stringResource(R.string.duoime_hw_busy_removing)
            }
        }
        Text(text = busyLabel, style = MaterialTheme.typography.bodySmall)
    }
    state.feedback?.let { feedback ->
        val color = if (feedback is HandwritingWorkspaceFeedback.Failed) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.primary
        }
        Text(
            text = formatHandwritingFeedback(feedback, hasBundledModel = state.hasBundledModel),
            style = MaterialTheme.typography.bodySmall,
            color = color
        )
    }
}

@Composable
private fun HandwritingOnlineDownloadSection(
    downloader: DuoImeHandwritingDownloadCapability,
    hasCustomModel: Boolean,
    isWorkspaceBusy: Boolean
) {
    val dlState by downloader.uiState.collectAsState()

    HorizontalDivider()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.duoime_hw_online_dl_title),
            style = MaterialTheme.typography.titleSmall
        )
        Text(
            text = stringResource(R.string.duoime_hw_online_dl_desc),
            style = MaterialTheme.typography.bodySmall
        )
        Button(
            onClick = { downloader.startDownload() },
            enabled = !isWorkspaceBusy && !dlState.isBusy,
            modifier = Modifier.fillMaxWidth()
        ) {
            val label = if (hasCustomModel) {
                stringResource(R.string.duoime_hw_online_dl_btn_redownload)
            } else {
                stringResource(R.string.duoime_hw_online_dl_btn_download)
            }
            Text(text = label)
        }
        if (dlState.phase == ModelDownloadPhase.DOWNLOADING) {
            LinearProgressIndicator(
                progress = { dlState.fraction },
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                text = stringResource(
                    R.string.duoime_voice_online_dl_progress,
                    formatSettingsMiB(dlState.bytesDownloaded),
                    formatSettingsMiB(dlState.totalBytes)
                ),
                style = MaterialTheme.typography.bodySmall
            )
            OutlinedButton(
                onClick = { downloader.cancelDownload() },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(text = stringResource(R.string.duoime_btn_cancel))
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
            Text(
                text = formatModelDownloadFeedback(feedback),
                style = MaterialTheme.typography.bodySmall,
                color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
            )
        }
    }
}

@Composable
private fun HandwritingImportNoticeDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.duoime_hw_license_dialog_title)) },
        text = { Text(text = stringResource(R.string.duoime_hw_license_dialog_body)) },
        confirmButton = {
            Button(onClick = onConfirm) {
                Text(text = stringResource(R.string.duoime_hw_license_dialog_confirm))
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
private fun HandwritingResetConfirmDialog(hasBundledModel: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = if (hasBundledModel) {
                    stringResource(R.string.duoime_hw_reset_dialog_title)
                } else {
                    stringResource(R.string.duoime_hw_remove_dialog_title)
                }
            )
        },
        text = {
            Text(
                text = if (hasBundledModel) {
                    stringResource(R.string.duoime_hw_reset_dialog_body)
                } else {
                    stringResource(R.string.duoime_hw_remove_dialog_body)
                }
            )
        },
        confirmButton = {
            Button(onClick = onConfirm) {
                Text(
                    text = if (hasBundledModel) {
                        stringResource(R.string.duoime_hw_btn_reset_bundled)
                    } else {
                        stringResource(R.string.duoime_hw_btn_remove_model)
                    }
                )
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
private fun formatHandwritingModelStatus(state: HandwritingWorkspaceUiState): String {
    if (!state.loaded) {
        return stringResource(R.string.duoime_hw_status_checking)
    }
    val sizeMb = formatSettingsMiB(state.modelSizeBytes)
    return when (state.modelSource) {
        HandwritingModelSource.BUNDLED -> stringResource(R.string.duoime_hw_status_bundled, sizeMb, state.dictLineCount)
        HandwritingModelSource.USER_IMPORTED ->
            stringResource(R.string.duoime_hw_status_custom, sizeMb, state.dictLineCount)
        HandwritingModelSource.NONE -> stringResource(R.string.duoime_hw_status_missing)
    }
}

@Composable
private fun formatHandwritingFeedback(feedback: HandwritingWorkspaceFeedback, hasBundledModel: Boolean): String =
    when (feedback) {
        is HandwritingWorkspaceFeedback.Imported -> stringResource(
            R.string.duoime_hw_feedback_imported,
            formatSettingsMiB(feedback.modelSizeBytes),
            feedback.dictLineCount
        )
        HandwritingWorkspaceFeedback.ResetComplete -> if (hasBundledModel) {
            stringResource(R.string.duoime_hw_feedback_reset)
        } else {
            stringResource(R.string.duoime_hw_feedback_removed)
        }
        is HandwritingWorkspaceFeedback.Failed -> {
            val reasonText = formatHandwritingFailureReason(feedback.reason)
            if (feedback.rolledBack) {
                stringResource(R.string.duoime_hw_feedback_failed_rolled_back, reasonText)
            } else {
                stringResource(R.string.duoime_hw_feedback_failed, reasonText)
            }
        }
    }

@Composable
private fun formatHandwritingFailureReason(reason: HandwritingImportFailureReason): String = when (reason) {
    HandwritingImportFailureReason.EMPTY_ARCHIVE -> stringResource(R.string.duoime_hw_err_empty_archive)
    HandwritingImportFailureReason.MISSING_MODEL -> stringResource(R.string.duoime_hw_err_missing_model)
    HandwritingImportFailureReason.MISSING_DICTIONARY -> stringResource(R.string.duoime_hw_err_missing_dict)
    HandwritingImportFailureReason.INVALID_MODEL -> stringResource(R.string.duoime_hw_err_invalid_model)
    HandwritingImportFailureReason.INVALID_DICTIONARY -> stringResource(R.string.duoime_hw_err_invalid_dict)
    HandwritingImportFailureReason.TOO_MANY_FILES -> stringResource(R.string.duoime_hw_err_too_many_files)
    HandwritingImportFailureReason.FILE_TOO_LARGE -> stringResource(R.string.duoime_hw_err_file_too_large)
    HandwritingImportFailureReason.TOTAL_SIZE_TOO_LARGE -> stringResource(R.string.duoime_hw_err_total_too_large)
    HandwritingImportFailureReason.UNSAFE_PATH -> stringResource(R.string.duoime_hw_err_unsafe_path)
    HandwritingImportFailureReason.FORBIDDEN_FILE_TYPE -> stringResource(R.string.duoime_hw_err_forbidden_type)
    HandwritingImportFailureReason.IO_ERROR -> stringResource(R.string.duoime_hw_err_io)
    HandwritingImportFailureReason.VALIDATION_FAILED -> stringResource(R.string.duoime_hw_err_validation_failed)
}
