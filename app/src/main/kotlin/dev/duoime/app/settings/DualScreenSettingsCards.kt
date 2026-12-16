/*
 * SPDX-License-Identifier: BSD-3-Clause
 * Copyright (c) 2026 DuoIME Contributors
 */
package dev.duoime.app.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.duoime.app.R
import dev.duoime.app.dualscreen.DisplayClassifier
import dev.duoime.app.dualscreen.RawDisplayInfo
import dev.duoime.app.dualscreen.SystemImePinDetector
import dev.duoime.app.dualscreen.SystemImePinStatus
import dev.duoime.core.policy.DisplayKind
import dev.duoime.settings.DuoImeSettingSwitchRow

@Composable
internal fun OverlayPermissionCard(
    apiSupportsOverlay: Boolean,
    hasOverlayPermission: Boolean,
    onRequestOverlayPermission: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(text = stringResource(R.string.card_overlay_title), style = MaterialTheme.typography.titleMedium)
            val statusText = when {
                !apiSupportsOverlay -> stringResource(R.string.status_overlay_api_unsupported)
                hasOverlayPermission -> stringResource(R.string.status_overlay_granted)
                else -> stringResource(R.string.status_overlay_denied)
            }
            Text(
                text = stringResource(R.string.status_overlay_summary, statusText),
                style = MaterialTheme.typography.bodySmall
            )
            if (apiSupportsOverlay && !hasOverlayPermission) {
                Button(onClick = onRequestOverlayPermission) {
                    Text(text = stringResource(R.string.btn_grant_overlay))
                }
            }
        }
    }
}

internal enum class SystemPinCardState {
    ACTIVE,
    RESIDUAL_SHOW_ON_SECOND_HAZARD,
    OFF,
    UNKNOWN
}

internal fun resolveSystemPinCardState(pinStatus: SystemImePinStatus): SystemPinCardState = when {
    pinStatus.hasResidualShowOnSecondHazard -> SystemPinCardState.RESIDUAL_SHOW_ON_SECOND_HAZARD
    pinStatus.systemImePin == true -> SystemPinCardState.ACTIVE
    pinStatus.systemImePin == false -> SystemPinCardState.OFF
    else -> SystemPinCardState.UNKNOWN
}

@Composable
internal fun SystemPinImeCard(
    pinStatus: SystemImePinStatus,
    manualPinEnabled: Boolean,
    onManualPinChanged: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val detectedSystemPin = pinStatus.systemImePin
    val cardState = resolveSystemPinCardState(pinStatus)
    var adbCommandCopied by remember(pinStatus.hasResidualShowOnSecondHazard) { mutableStateOf(false) }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(text = stringResource(R.string.card_pin_title), style = MaterialTheme.typography.titleMedium)
            val stateText = when (cardState) {
                SystemPinCardState.ACTIVE -> stringResource(R.string.status_pin_active)
                SystemPinCardState.RESIDUAL_SHOW_ON_SECOND_HAZARD ->
                    stringResource(R.string.status_pin_residual_hazard)
                SystemPinCardState.OFF -> stringResource(R.string.status_pin_off)
                SystemPinCardState.UNKNOWN -> stringResource(R.string.status_pin_unknown)
            }
            Text(
                text = stringResource(R.string.status_pin_summary, stateText),
                style = MaterialTheme.typography.bodySmall
            )
            if (pinStatus.hasResidualShowOnSecondHazard) {
                val clipLabel = stringResource(R.string.clip_label_adb_reset)
                ResidualShowOnSecondWarningBanner(
                    adbCommand = SystemImePinDetector.ADB_CLEAR_SHOW_ON_SECOND_COMMAND,
                    copied = adbCommandCopied,
                    onCopyAdbCommand = {
                        adbCommandCopied = copyPlainTextToClipboard(
                            context = context,
                            label = clipLabel,
                            text = SystemImePinDetector.ADB_CLEAR_SHOW_ON_SECOND_COMMAND
                        )
                    }
                )
            } else {
                Text(
                    text = stringResource(R.string.pin_instructions),
                    style = MaterialTheme.typography.bodySmall
                )
            }
            if (detectedSystemPin == null || manualPinEnabled) {
                if (detectedSystemPin != null) {
                    Text(
                        text = stringResource(R.string.status_pin_manual_overridden),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                DuoImeSettingSwitchRow(
                    title = stringResource(R.string.toggle_manual_pin),
                    checked = manualPinEnabled,
                    onCheckedChange = onManualPinChanged
                )
            }
        }
    }
}

@Composable
private fun ResidualShowOnSecondWarningBanner(adbCommand: String, copied: Boolean, onCopyAdbCommand: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = stringResource(R.string.pin_residual_warning_title),
                style = MaterialTheme.typography.titleSmall
            )
            Text(
                text = stringResource(R.string.pin_residual_warning_body),
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                text = stringResource(R.string.pin_residual_reset_steps),
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                text = stringResource(R.string.pin_residual_adb_label),
                style = MaterialTheme.typography.labelMedium
            )
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface
            ) {
                SelectionContainer {
                    Text(
                        text = adbCommand,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                    )
                }
            }
            Button(
                onClick = onCopyAdbCommand,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError
                )
            ) {
                Text(
                    text = stringResource(
                        if (copied) R.string.btn_adb_command_copied else R.string.btn_copy_adb_command
                    )
                )
            }
        }
    }
}

private fun copyPlainTextToClipboard(context: Context, label: String, text: String): Boolean = runCatching {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
    true
}.getOrDefault(false)

@Composable
internal fun DisplayCalibrationCard(
    rawDisplays: List<RawDisplayInfo>,
    pairedPeerDisplayId: Int?,
    onPairPeerDisplay: (Int?) -> Unit
) {
    val classified = DisplayClassifier.classifyDisplays(rawDisplays, pairedPeerDisplayId)
    val calibratablePeer = DisplayClassifier.findCalibratablePeerDisplay(rawDisplays, pairedPeerDisplayId)

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(text = stringResource(R.string.card_calibration_title), style = MaterialTheme.typography.titleMedium)
            val pairLabel = pairedPeerDisplayId?.let { stringResource(R.string.status_paired_peer, it) }
                ?: stringResource(R.string.status_unpaired_peer)
            Text(text = pairLabel, style = MaterialTheme.typography.bodySmall)

            classified.forEach { display ->
                val stateStr = if (display.isOn) {
                    stringResource(R.string.display_state_on)
                } else {
                    stringResource(R.string.display_state_off)
                }
                val kindStr = displayKindLabel(display.kind)
                Text(
                    text = stringResource(
                        R.string.display_list_item,
                        display.displayId,
                        display.widthPx,
                        display.heightPx,
                        kindStr,
                        stateStr
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    enabled = calibratablePeer != null,
                    onClick = { calibratablePeer?.let { onPairPeerDisplay(it.displayId) } }
                ) {
                    Text(
                        text = calibratablePeer?.let { stringResource(R.string.btn_pair_display, it.displayId) }
                            ?: stringResource(R.string.btn_no_peer_found)
                    )
                }
                if (pairedPeerDisplayId != null) {
                    OutlinedButton(onClick = { onPairPeerDisplay(null) }) {
                        Text(text = stringResource(R.string.btn_clear_pairing))
                    }
                }
            }
        }
    }
}

@Composable
private fun displayKindLabel(kind: DisplayKind): String = when (kind) {
    DisplayKind.BUILT_IN -> stringResource(R.string.display_kind_built_in)
    DisplayKind.EXTERNAL -> stringResource(R.string.display_kind_external)
    DisplayKind.WIRELESS -> stringResource(R.string.display_kind_wireless)
    DisplayKind.VIRTUAL -> stringResource(R.string.display_kind_virtual)
    DisplayKind.PRESENTATION_ONLY -> stringResource(R.string.display_kind_presentation_only)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PerAppInlineOverridesCard(
    packages: Set<String>,
    onAddPackage: (String) -> Unit,
    onRemovePackage: (String) -> Unit
) {
    var draftPackage by remember { mutableStateOf("") }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(text = stringResource(R.string.card_overrides_title), style = MaterialTheme.typography.titleMedium)
            Text(
                text = stringResource(R.string.overrides_description),
                style = MaterialTheme.typography.bodySmall
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = draftPackage,
                    onValueChange = { draftPackage = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    label = { Text(stringResource(R.string.overrides_package_hint)) }
                )
                Button(
                    enabled = draftPackage.trim().isNotEmpty(),
                    onClick = {
                        val trimmed = draftPackage.trim()
                        if (trimmed.isNotEmpty()) {
                            onAddPackage(trimmed)
                            draftPackage = ""
                        }
                    }
                ) {
                    Text(text = stringResource(R.string.btn_add_package))
                }
            }
            if (packages.isEmpty()) {
                Text(text = stringResource(R.string.overrides_empty), style = MaterialTheme.typography.bodySmall)
            } else {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    packages.sorted().forEach { pkg ->
                        FilterChip(
                            selected = true,
                            onClick = { onRemovePackage(pkg) },
                            label = { Text("$pkg ×") }
                        )
                    }
                }
            }
        }
    }
}
