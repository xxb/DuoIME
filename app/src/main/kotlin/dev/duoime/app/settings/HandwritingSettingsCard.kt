// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.settings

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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.duoime.app.DuoImeAppRuntime
import dev.duoime.app.R
import dev.duoime.engine.handwriting.HandwritingImportFailureReason
import dev.duoime.engine.handwriting.HandwritingModelSource
import dev.duoime.runtime.handwriting.HandwritingBusyOp
import dev.duoime.runtime.handwriting.HandwritingSafImporter
import dev.duoime.runtime.handwriting.HandwritingWorkspaceFeedback
import dev.duoime.runtime.handwriting.HandwritingWorkspaceUiState
import java.util.Locale

private const val BYTES_PER_MIB: Double = 1024.0 * 1024.0

/**
 * Settings card managing DuoIME's offline PP-OCRv5 handwriting model: active status, SAF import
 * (`.zip` or `.onnx` + `ppocrv5_dict.txt`) gated behind an upfront Apache-2.0 notice dialog,
 * reset/removal, and optional `online`-flavor resumable model download.
 */
@Composable
internal fun HandwritingSettingsCard() {
    val context = LocalContext.current
    val runtime = remember(context) { DuoImeAppRuntime.get(context) }
    val handwritingWorkspace = runtime.handwritingWorkspace
    val state by handwritingWorkspace.uiState.collectAsState()
    var showImportNotice by remember { mutableStateOf(false) }
    var showResetConfirm by remember { mutableStateOf(false) }

    val modelLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            handwritingWorkspace.importDocuments(uris)
        }
    }

    LaunchedEffect(Unit) {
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

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = stringResource(R.string.card_handwriting_title),
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = formatHandwritingModelStatus(state),
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                text = stringResource(R.string.hw_model_description),
                style = MaterialTheme.typography.bodySmall
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = { showImportNotice = true },
                    enabled = !state.isBusy,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(text = stringResource(R.string.hw_btn_import_model))
                }
                OutlinedButton(
                    onClick = { showResetConfirm = true },
                    enabled = !state.isBusy && state.hasCustomModel,
                    modifier = Modifier.weight(1f)
                ) {
                    val resetLabel = if (state.hasBundledModel) {
                        stringResource(R.string.hw_btn_reset_bundled)
                    } else {
                        stringResource(R.string.hw_btn_remove_model)
                    }
                    Text(text = resetLabel)
                }
            }
            state.busyOp?.let { busyOp ->
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                val busyLabel = when (busyOp) {
                    HandwritingBusyOp.IMPORTING -> stringResource(R.string.hw_busy_importing)
                    HandwritingBusyOp.RESETTING -> if (state.hasBundledModel) {
                        stringResource(R.string.hw_busy_resetting)
                    } else {
                        stringResource(R.string.hw_busy_removing)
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
            HandwritingFlavorBridge.OnlineHandwritingDownloadSection(isWorkspaceBusy = state.isBusy)
        }
    }
}

@Composable
private fun HandwritingImportNoticeDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.hw_license_dialog_title)) },
        text = { Text(text = stringResource(R.string.hw_license_dialog_body)) },
        confirmButton = {
            Button(onClick = onConfirm) {
                Text(text = stringResource(R.string.hw_license_dialog_confirm))
            }
        },
        dismissButton = {
            OutlinedButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.btn_cancel))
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
                    stringResource(R.string.hw_reset_dialog_title)
                } else {
                    stringResource(R.string.hw_remove_dialog_title)
                }
            )
        },
        text = {
            Text(
                text = if (hasBundledModel) {
                    stringResource(R.string.hw_reset_dialog_body)
                } else {
                    stringResource(R.string.hw_remove_dialog_body)
                }
            )
        },
        confirmButton = {
            Button(onClick = onConfirm) {
                Text(
                    text = if (hasBundledModel) {
                        stringResource(R.string.hw_btn_reset_bundled)
                    } else {
                        stringResource(R.string.hw_btn_remove_model)
                    }
                )
            }
        },
        dismissButton = {
            OutlinedButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.btn_cancel))
            }
        }
    )
}

@Composable
private fun formatHandwritingModelStatus(state: HandwritingWorkspaceUiState): String {
    if (!state.loaded) {
        return stringResource(R.string.hw_status_checking)
    }
    val sizeMb = formatMiB(state.modelSizeBytes)
    return when (state.modelSource) {
        HandwritingModelSource.BUNDLED -> stringResource(R.string.hw_status_bundled, sizeMb, state.dictLineCount)
        HandwritingModelSource.USER_IMPORTED -> stringResource(R.string.hw_status_custom, sizeMb, state.dictLineCount)
        HandwritingModelSource.NONE -> stringResource(R.string.hw_status_missing)
    }
}

@Composable
private fun formatHandwritingFeedback(feedback: HandwritingWorkspaceFeedback, hasBundledModel: Boolean): String =
    when (feedback) {
        is HandwritingWorkspaceFeedback.Imported -> stringResource(
            R.string.hw_feedback_imported,
            formatMiB(feedback.modelSizeBytes),
            feedback.dictLineCount
        )
        HandwritingWorkspaceFeedback.ResetComplete -> if (hasBundledModel) {
            stringResource(R.string.hw_feedback_reset)
        } else {
            stringResource(R.string.hw_feedback_removed)
        }
        is HandwritingWorkspaceFeedback.Failed -> {
            val reasonText = formatHandwritingFailureReason(feedback.reason)
            if (feedback.rolledBack) {
                stringResource(R.string.hw_feedback_failed_rolled_back, reasonText)
            } else {
                stringResource(R.string.hw_feedback_failed, reasonText)
            }
        }
    }

@Composable
private fun formatHandwritingFailureReason(reason: HandwritingImportFailureReason): String = when (reason) {
    HandwritingImportFailureReason.EMPTY_ARCHIVE -> stringResource(R.string.hw_err_empty_archive)
    HandwritingImportFailureReason.MISSING_MODEL -> stringResource(R.string.hw_err_missing_model)
    HandwritingImportFailureReason.MISSING_DICTIONARY -> stringResource(R.string.hw_err_missing_dict)
    HandwritingImportFailureReason.INVALID_MODEL -> stringResource(R.string.hw_err_invalid_model)
    HandwritingImportFailureReason.INVALID_DICTIONARY -> stringResource(R.string.hw_err_invalid_dict)
    HandwritingImportFailureReason.TOO_MANY_FILES -> stringResource(R.string.hw_err_too_many_files)
    HandwritingImportFailureReason.FILE_TOO_LARGE -> stringResource(R.string.hw_err_file_too_large)
    HandwritingImportFailureReason.TOTAL_SIZE_TOO_LARGE -> stringResource(R.string.hw_err_total_too_large)
    HandwritingImportFailureReason.UNSAFE_PATH -> stringResource(R.string.hw_err_unsafe_path)
    HandwritingImportFailureReason.FORBIDDEN_FILE_TYPE -> stringResource(R.string.hw_err_forbidden_type)
    HandwritingImportFailureReason.IO_ERROR -> stringResource(R.string.hw_err_io)
    HandwritingImportFailureReason.VALIDATION_FAILED -> stringResource(R.string.hw_err_validation_failed)
}

private fun formatMiB(bytes: Long): String =
    String.format(Locale.US, "%.1f", bytes.coerceAtLeast(0L).toDouble() / BYTES_PER_MIB)
