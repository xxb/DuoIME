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
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.duoime.app.R
import dev.duoime.runtime.rime.RimeSafImporter

private const val DEFAULT_BACKUP_FILENAME: String = "duoime-backup.zip"

/**
 * Zero-permission SAF Local Backup & Restore card exporting/importing settings, Rime user schemas/userdb,
 * offline voice ASR model, and custom handwriting model into a portable `.zip` archive.
 */
@Composable
internal fun BackupSettingsCard(onSettingsRestored: (DuoImeSettings) -> Unit) {
    val context = LocalContext.current
    val state by DuoImeBackupCoordinator.uiState.collectAsState()

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) {
            DuoImeBackupCoordinator.exportBackup(context, uri)
        }
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            DuoImeBackupCoordinator.importBackup(context, uri, onSettingsRestored)
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = stringResource(R.string.card_backup_title),
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = stringResource(R.string.backup_description),
                style = MaterialTheme.typography.bodySmall
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = { exportLauncher.launch(DEFAULT_BACKUP_FILENAME) },
                    enabled = !state.isBusy,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(text = stringResource(R.string.btn_export_backup))
                }
                OutlinedButton(
                    onClick = { importLauncher.launch(RimeSafImporter.zipMimeTypes()) },
                    enabled = !state.isBusy,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(text = stringResource(R.string.btn_import_backup))
                }
            }
            if (state.isBusy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                val busyRes = when (state.busyOp) {
                    BackupBusyOp.EXPORTING -> R.string.backup_busy_exporting
                    BackupBusyOp.IMPORTING, null -> R.string.backup_busy_importing
                }
                Text(text = stringResource(busyRes), style = MaterialTheme.typography.bodySmall)
            }
            val feedback = state.feedback
            if (feedback != null) {
                Text(
                    text = formatBackupFeedback(feedback),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}

@Composable
private fun formatBackupFeedback(feedback: BackupFeedback): String = when (feedback) {
    is BackupFeedback.Exported -> stringResource(
        R.string.backup_feedback_exported,
        feedback.summary.rimeFileCount,
        feedback.summary.voiceFileCount,
        feedback.summary.handwritingFileCount
    )
    is BackupFeedback.Imported -> if (feedback.warningDetail.isNullOrBlank()) {
        stringResource(R.string.backup_feedback_imported)
    } else {
        stringResource(R.string.backup_feedback_imported_partial, feedback.warningDetail)
    }
    is BackupFeedback.Failed -> stringResource(R.string.backup_feedback_failed, feedback.detail)
}
