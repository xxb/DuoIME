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
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.duoime.runtime.DuoImeRuntime
import dev.duoime.runtime.rime.RimeSyncFeedback
import dev.duoime.runtime.rime.RimeSyncUiState
import java.text.DateFormat
import java.util.Date

/**
 * Material 3 Settings card configuring a standard Rime Sync Folder (`<sync_dir>/<id>/<dict>.userdb.txt`)
 * via Android SAF so personal user dictionaries synchronize seamlessly across standalone DuoIME,
 * embedded hosts, and desktop Rime clients with zero proprietary coupling.
 */
@Composable
public fun DuoImeRimeSyncCard(
    runtime: DuoImeRuntime,
    modifier: Modifier = Modifier,
    title: String? = null,
    collapsible: Boolean = false,
    initiallyExpanded: Boolean = !collapsible
) {
    val rimeSync = runtime.rimeSync
    val syncState by rimeSync.uiState.collectAsState()

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            rimeSync.selectSyncFolder(uri)
        }
    }

    LaunchedEffect(rimeSync) {
        rimeSync.refreshState()
    }

    val summaryIsWarning = syncState.feedback is RimeSyncFeedback.PermissionExpired ||
        syncState.feedback is RimeSyncFeedback.Failed ||
        syncState.feedback is RimeSyncFeedback.NotRimeBackend
    DuoImeCollapsibleCard(
        title = title ?: stringResource(R.string.duoime_rime_sync_card_title),
        summary = formatRimeSyncCardSummary(syncState),
        modifier = modifier,
        collapsible = collapsible,
        initiallyExpanded = initiallyExpanded,
        summaryIsWarning = summaryIsWarning
    ) {
        Text(
            text = stringResource(R.string.duoime_rime_sync_card_desc),
            style = MaterialTheme.typography.bodySmall
        )
        RimeSyncStatusSummary(syncState = syncState)
        RimeSyncActionButtons(
            syncState = syncState,
            onPickFolder = { folderPicker.launch(null) },
            onClearFolder = { rimeSync.clearSyncFolder() },
            onSyncNow = { rimeSync.syncNow() }
        )
        if (syncState.isConfigured) {
            RimeSyncAutoToggleRow(
                enabled = syncState.autoSyncEnabled,
                interactive = !syncState.isBusy,
                onCheckedChange = { rimeSync.setAutoSyncEnabled(it) }
            )
        }
        if (syncState.isBusy) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Text(
                text = stringResource(R.string.duoime_rime_sync_busy),
                style = MaterialTheme.typography.bodySmall
            )
        }
        syncState.feedback?.let { feedback ->
            val isError = feedback is RimeSyncFeedback.Failed ||
                feedback is RimeSyncFeedback.PermissionExpired ||
                feedback is RimeSyncFeedback.NotRimeBackend
            Text(
                text = formatRimeSyncFeedback(feedback),
                style = MaterialTheme.typography.bodySmall,
                color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
            )
        }
    }
}

@Composable
private fun formatRimeSyncCardSummary(syncState: RimeSyncUiState): String {
    if (syncState.isBusy) return stringResource(R.string.duoime_rime_sync_busy)
    val feedback = syncState.feedback
    if (feedback is RimeSyncFeedback.PermissionExpired ||
        feedback is RimeSyncFeedback.Failed ||
        feedback is RimeSyncFeedback.NotRimeBackend
    ) {
        return formatRimeSyncFeedback(feedback)
    }
    if (!syncState.isConfigured) {
        return stringResource(R.string.duoime_rime_sync_folder_unset)
    }
    val folder = syncState.folderLabel?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.duoime_rime_sync_folder_unset)
    if (syncState.lastSyncEpochMs <= 0L) return folder
    val formattedTime = remember(syncState.lastSyncEpochMs) {
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
            .format(Date(syncState.lastSyncEpochMs))
    }
    return "$folder · $formattedTime"
}

@Composable
private fun RimeSyncStatusSummary(syncState: RimeSyncUiState) {
    val folderText = syncState.folderLabel?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.duoime_rime_sync_folder_unset)
    Text(
        text = stringResource(R.string.duoime_rime_sync_folder_summary, folderText),
        style = MaterialTheme.typography.bodySmall,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
    )
    val installId = syncState.installationId?.takeIf { it.isNotBlank() }
    if (syncState.isConfigured && installId != null) {
        Text(
            text = stringResource(R.string.duoime_rime_sync_instance_summary, installId),
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
    if (syncState.lastSyncEpochMs > 0L) {
        val formattedTime = remember(syncState.lastSyncEpochMs) {
            DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                .format(Date(syncState.lastSyncEpochMs))
        }
        Text(
            text = stringResource(R.string.duoime_rime_sync_last_time_summary, formattedTime),
            style = MaterialTheme.typography.bodySmall
        )
    }
}

@Composable
private fun RimeSyncActionButtons(
    syncState: RimeSyncUiState,
    onPickFolder: () -> Unit,
    onClearFolder: () -> Unit,
    onSyncNow: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = onPickFolder,
                enabled = !syncState.isBusy,
                modifier = Modifier.weight(1f)
            ) {
                val btnLabel = if (syncState.isConfigured) {
                    stringResource(R.string.duoime_rime_sync_btn_change_folder)
                } else {
                    stringResource(R.string.duoime_rime_sync_btn_choose_folder)
                }
                Text(text = btnLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (syncState.isConfigured) {
                OutlinedButton(
                    onClick = onClearFolder,
                    enabled = !syncState.isBusy,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = stringResource(R.string.duoime_rime_sync_btn_clear_folder),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        if (syncState.isConfigured) {
            Button(
                onClick = onSyncNow,
                enabled = !syncState.isBusy,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(text = stringResource(R.string.duoime_rime_sync_btn_sync_now))
            }
        }
    }
}

@Composable
private fun RimeSyncAutoToggleRow(enabled: Boolean, interactive: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = stringResource(R.string.duoime_rime_sync_auto_title),
                style = MaterialTheme.typography.bodyMedium
            )
            Text(
                text = stringResource(R.string.duoime_rime_sync_auto_desc),
                style = MaterialTheme.typography.bodySmall
            )
        }
        Switch(
            checked = enabled,
            enabled = interactive,
            onCheckedChange = onCheckedChange
        )
    }
}

@Composable
private fun formatRimeSyncFeedback(feedback: RimeSyncFeedback): String = when (feedback) {
    is RimeSyncFeedback.Synced -> stringResource(
        R.string.duoime_rime_sync_feedback_synced,
        feedback.exportedDictCount,
        feedback.peerCount
    )
    is RimeSyncFeedback.FolderSelected -> stringResource(
        R.string.duoime_rime_sync_feedback_folder_selected,
        feedback.folderLabel
    )
    RimeSyncFeedback.PermissionExpired -> stringResource(R.string.duoime_rime_sync_feedback_permission_expired)
    RimeSyncFeedback.NotRimeBackend -> stringResource(R.string.duoime_rime_sync_feedback_not_rime)
    is RimeSyncFeedback.Failed -> stringResource(R.string.duoime_rime_sync_feedback_failed, feedback.detail)
}
