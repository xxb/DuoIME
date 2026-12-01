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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.duoime.engine.rime.RimeSchemaInfo
import dev.duoime.runtime.DuoImeRuntime
import dev.duoime.runtime.engine.ActiveEngineRuntime
import dev.duoime.runtime.engine.ActiveEngineStatus
import dev.duoime.runtime.engine.resolveSelectedRimeSchemaId
import dev.duoime.runtime.rime.RimeSafImporter
import dev.duoime.runtime.rime.RimeWorkspaceBusyOp
import dev.duoime.runtime.rime.RimeWorkspaceFeedback
import dev.duoime.runtime.rime.RimeWorkspaceUiState
import dev.duoime.runtime.settings.DuoImeSettings
import dev.duoime.runtime.settings.EngineBackend

/**
 * Formats a localized summary label for the configured [EngineBackend] and live [ActiveEngineStatus].
 */
@Composable
public fun formatDuoImeEngineStatusLabel(configuredBackend: EngineBackend, status: ActiveEngineStatus): String =
    when (status.activeRuntime) {
        ActiveEngineRuntime.RIME -> {
            val ver = status.rimeVersion?.takeIf { it.isNotBlank() }
            if (ver != null) {
                stringResource(R.string.duoime_engine_status_rime_versioned, ver)
            } else {
                stringResource(R.string.duoime_engine_backend_rime)
            }
        }
        ActiveEngineRuntime.LITE -> {
            if (status.requestedBackend == EngineBackend.RIME) {
                stringResource(R.string.duoime_engine_status_lite_fallback)
            } else {
                stringResource(R.string.duoime_engine_backend_lite)
            }
        }
        ActiveEngineRuntime.PASS_THROUGH -> stringResource(R.string.duoime_engine_status_passthrough)
        ActiveEngineRuntime.STARTING -> stringResource(R.string.duoime_engine_status_starting)
        ActiveEngineRuntime.NOT_RUNNING -> when (configuredBackend) {
            EngineBackend.RIME -> stringResource(R.string.duoime_engine_status_configured_rime)
            EngineBackend.LITE -> stringResource(R.string.duoime_engine_status_configured_lite)
        }
    }

/**
 * Material 3 Settings card for DuoIME's input engine (Rime vs Lite), live engine status & fallback
 * notices, and Rime schema/SAF import/deploy/reset management.
 */
@Composable
public fun DuoImeEngineSettingsCard(
    runtime: DuoImeRuntime,
    settings: DuoImeSettings,
    onBackendSelected: (EngineBackend) -> Unit,
    modifier: Modifier = Modifier,
    title: String? = null
) {
    val engineStatus by runtime.engineStatus.collectAsState()
    val rimeWorkspace = runtime.rimeWorkspace
    val workspaceState by rimeWorkspace.uiState.collectAsState()
    var pendingPicker by remember { mutableStateOf<DuoImeRimeImportTarget?>(null) }
    var showResetConfirm by remember { mutableStateOf(false) }

    val zipLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            rimeWorkspace.importZip(uri)
        }
    }
    val folderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            rimeWorkspace.importTree(uri)
        }
    }

    LaunchedEffect(rimeWorkspace, settings.engineBackend) {
        if (settings.engineBackend == EngineBackend.RIME) {
            rimeWorkspace.refreshSchemas()
        }
    }

    pendingPicker?.let { target ->
        DuoImeRimeImportLicenseDialog(
            target = target,
            onConfirm = { confirmed ->
                pendingPicker = null
                when (confirmed) {
                    DuoImeRimeImportTarget.ZIP -> zipLauncher.launch(RimeSafImporter.zipMimeTypes())
                    DuoImeRimeImportTarget.FOLDER -> folderLauncher.launch(null)
                }
            },
            onDismiss = { pendingPicker = null }
        )
    }

    if (showResetConfirm) {
        DuoImeRimeResetConfirmDialog(
            onConfirm = {
                showResetConfirm = false
                rimeWorkspace.resetWorkspace()
            },
            onDismiss = { showResetConfirm = false }
        )
    }

    val activeLabel = formatDuoImeEngineStatusLabel(settings.engineBackend, engineStatus)
    Card(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = title ?: stringResource(R.string.duoime_card_engine_title),
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = stringResource(R.string.duoime_engine_active_summary, activeLabel),
                style = MaterialTheme.typography.bodySmall
            )
            EngineBackendSelectorRow(
                selected = settings.engineBackend,
                onSelected = onBackendSelected
            )
            if (engineStatus.isFallback) {
                Text(
                    text = stringResource(R.string.duoime_engine_fallback_warning),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
            Text(
                text = stringResource(R.string.duoime_engine_description),
                style = MaterialTheme.typography.bodySmall
            )
            if (settings.engineBackend == EngineBackend.RIME) {
                HorizontalDivider()
                RimeWorkspaceSection(
                    selectedSchemaId = resolveSelectedRimeSchemaId(settings),
                    workspaceState = workspaceState,
                    onSelectSchema = { schemaId -> rimeWorkspace.selectSchema(schemaId) },
                    onRequestImport = { target -> pendingPicker = target },
                    onRedeploy = { rimeWorkspace.redeployWorkspace() },
                    onRequestReset = { showResetConfirm = true }
                )
            }
        }
    }
}

@Composable
private fun EngineBackendSelectorRow(selected: EngineBackend, onSelected: (EngineBackend) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        val options = listOf(
            EngineBackend.RIME to stringResource(R.string.duoime_engine_backend_rime),
            EngineBackend.LITE to stringResource(R.string.duoime_engine_backend_lite)
        )
        for ((backend, label) in options) {
            if (selected == backend) {
                Button(onClick = { onSelected(backend) }, modifier = Modifier.weight(1f)) {
                    Text(text = label)
                }
            } else {
                OutlinedButton(onClick = { onSelected(backend) }, modifier = Modifier.weight(1f)) {
                    Text(text = label)
                }
            }
        }
    }
}

@Suppress("LongParameterList")
@Composable
private fun RimeWorkspaceSection(
    selectedSchemaId: String,
    workspaceState: RimeWorkspaceUiState,
    onSelectSchema: (String) -> Unit,
    onRequestImport: (DuoImeRimeImportTarget) -> Unit,
    onRedeploy: () -> Unit,
    onRequestReset: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(text = stringResource(R.string.duoime_rime_schemas_title), style = MaterialTheme.typography.titleSmall)
        if (workspaceState.schemas.isEmpty()) {
            Text(
                text = stringResource(R.string.duoime_rime_schemas_empty),
                style = MaterialTheme.typography.bodySmall
            )
        } else {
            RimeSchemaList(
                schemas = workspaceState.schemas,
                selectedSchemaId = selectedSchemaId,
                enabled = !workspaceState.isBusy,
                onSelectSchema = onSelectSchema
            )
        }
        RimeWorkspaceActionsRow(
            isBusy = workspaceState.isBusy,
            hasCustomFiles = workspaceState.hasCustomFiles,
            onImportZip = { onRequestImport(DuoImeRimeImportTarget.ZIP) },
            onImportFolder = { onRequestImport(DuoImeRimeImportTarget.FOLDER) },
            onRedeploy = onRedeploy,
            onReset = onRequestReset
        )
        workspaceState.busyOp?.let { busyOp ->
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            val busyLabel = when (busyOp) {
                RimeWorkspaceBusyOp.IMPORTING -> stringResource(R.string.duoime_rime_busy_importing)
                RimeWorkspaceBusyOp.DEPLOYING -> stringResource(R.string.duoime_rime_busy_deploying)
                RimeWorkspaceBusyOp.RESETTING -> stringResource(R.string.duoime_rime_busy_resetting)
            }
            Text(text = busyLabel, style = MaterialTheme.typography.bodySmall)
        }
        workspaceState.feedback?.let { feedback ->
            val color = if (feedback is RimeWorkspaceFeedback.Failed) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.primary
            }
            Text(
                text = formatRimeWorkspaceFeedback(feedback),
                style = MaterialTheme.typography.bodySmall,
                color = color
            )
        }
    }
}

@Composable
private fun RimeSchemaList(
    schemas: List<RimeSchemaInfo>,
    selectedSchemaId: String,
    enabled: Boolean,
    onSelectSchema: (String) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (schema in schemas) {
            val isSelected = schema.id == selectedSchemaId
            val tag = if (schema.isBuiltIn) {
                stringResource(R.string.duoime_rime_schema_tag_builtin)
            } else {
                stringResource(R.string.duoime_rime_schema_tag_custom)
            }
            val label = stringResource(R.string.duoime_rime_schema_item_label, schema.name, tag)
            if (isSelected) {
                Button(
                    onClick = { onSelectSchema(schema.id) },
                    enabled = enabled,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(text = label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            } else {
                OutlinedButton(
                    onClick = { onSelectSchema(schema.id) },
                    enabled = enabled,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(text = label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Suppress("LongParameterList")
@Composable
private fun RimeWorkspaceActionsRow(
    isBusy: Boolean,
    hasCustomFiles: Boolean,
    onImportZip: () -> Unit,
    onImportFolder: () -> Unit,
    onRedeploy: () -> Unit,
    onReset: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = onImportZip,
                enabled = !isBusy,
                modifier = Modifier.weight(1f)
            ) {
                Text(text = stringResource(R.string.duoime_rime_btn_import_zip))
            }
            OutlinedButton(
                onClick = onImportFolder,
                enabled = !isBusy,
                modifier = Modifier.weight(1f)
            ) {
                Text(text = stringResource(R.string.duoime_rime_btn_import_folder))
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = onRedeploy,
                enabled = !isBusy,
                modifier = Modifier.weight(1f)
            ) {
                Text(text = stringResource(R.string.duoime_rime_btn_deploy))
            }
            OutlinedButton(
                onClick = onReset,
                enabled = !isBusy && hasCustomFiles,
                modifier = Modifier.weight(1f)
            ) {
                Text(text = stringResource(R.string.duoime_rime_btn_reset))
            }
        }
    }
}
