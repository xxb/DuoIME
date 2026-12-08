// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.duoime.runtime.DuoImeRuntime
import dev.duoime.runtime.rime.RimeSafImporter
import dev.duoime.runtime.settings.DuoImeSettings

private const val DEFAULT_BACKUP_FILENAME: String = "duoime-backup.zip"

/**
 * Zero-permission SAF Local Backup & Restore Material 3 card exporting/importing settings, Rime
 * user schemas/userdb, offline voice ASR model, and custom handwriting model into a portable `.zip`
 * archive.
 */
@Suppress("LongParameterList")
@Composable
public fun DuoImeBackupSettingsCard(
    runtime: DuoImeRuntime,
    onSettingsRestored: (DuoImeSettings) -> Unit,
    modifier: Modifier = Modifier,
    title: String? = null,
    coordinator: DuoImeBackupCoordinator? = null,
    collapsible: Boolean = false,
    initiallyExpanded: Boolean = !collapsible
) {
    val context = LocalContext.current
    val ownedCoordinator = remember(context, runtime, coordinator) {
        if (coordinator == null) DuoImeBackupCoordinator(context, runtime) else null
    }
    DisposableEffect(ownedCoordinator) {
        onDispose { ownedCoordinator?.close() }
    }
    val activeCoordinator = coordinator ?: ownedCoordinator!!
    val state by activeCoordinator.uiState.collectAsState()

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) {
            activeCoordinator.exportBackup(uri)
        }
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            activeCoordinator.importBackup(uri, onSettingsRestored)
        }
    }

    val backupSummary = formatBackupCardSummary(state)

    DuoImeCollapsibleCard(
        title = title ?: stringResource(R.string.duoime_card_backup_title),
        summary = backupSummary,
        modifier = modifier,
        collapsible = collapsible,
        initiallyExpanded = initiallyExpanded
    ) {
        Text(
            text = stringResource(R.string.duoime_backup_description),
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
                Text(text = stringResource(R.string.duoime_btn_export_backup))
            }
            OutlinedButton(
                onClick = { importLauncher.launch(RimeSafImporter.zipMimeTypes()) },
                enabled = !state.isBusy,
                modifier = Modifier.weight(1f)
            ) {
                Text(text = stringResource(R.string.duoime_btn_import_backup))
            }
        }
        if (state.isBusy) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            val busyRes = when (state.busyOp) {
                DuoImeBackupBusyOp.EXPORTING -> R.string.duoime_backup_busy_exporting
                DuoImeBackupBusyOp.IMPORTING, null -> R.string.duoime_backup_busy_importing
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

@Composable
private fun formatBackupCardSummary(state: DuoImeBackupUiState): String = when {
    state.isBusy -> stringResource(
        when (state.busyOp) {
            DuoImeBackupBusyOp.EXPORTING -> R.string.duoime_backup_busy_exporting
            DuoImeBackupBusyOp.IMPORTING, null -> R.string.duoime_backup_busy_importing
        }
    )
    state.feedback != null -> formatBackupFeedback(state.feedback)
    else -> "${stringResource(
        R.string.duoime_btn_export_backup
    )} · ${stringResource(R.string.duoime_btn_import_backup)}"
}

@Composable
private fun formatBackupFeedback(feedback: DuoImeBackupFeedback): String = when (feedback) {
    is DuoImeBackupFeedback.Exported -> stringResource(
        R.string.duoime_backup_feedback_exported,
        feedback.summary.rimeFileCount,
        feedback.summary.voiceFileCount,
        feedback.summary.handwritingFileCount
    )
    is DuoImeBackupFeedback.Imported -> if (feedback.warningDetail.isNullOrBlank()) {
        stringResource(R.string.duoime_backup_feedback_imported)
    } else {
        stringResource(R.string.duoime_backup_feedback_imported_partial, feedback.warningDetail)
    }
    is DuoImeBackupFeedback.Failed -> stringResource(R.string.duoime_backup_feedback_failed, feedback.detail)
}
