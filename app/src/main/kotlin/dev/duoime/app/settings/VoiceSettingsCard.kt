// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.settings

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.duoime.app.R
import dev.duoime.app.voice.VoiceFlavorBridge

/**
 * Settings card for DuoIME Voice Input: displays connectivity flavor badge (`offline` vs `online`),
 * live `RECORD_AUDIO` permission status & action, insertion/silence behavior toggles, opt-in LAN
 * HTTP toggle (on `online` flavor), and offline/online engine status placeholder.
 */
@Composable
internal fun VoiceSettingsCard(settings: DuoImeSettings, onSettingsChanged: (DuoImeSettings) -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val isOnlineFlavor = VoiceFlavorBridge.isOnlineFlavor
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

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = stringResource(R.string.card_voice_title),
                style = MaterialTheme.typography.titleMedium
            )

            VoiceFlavorBadge(isOnlineFlavor = isOnlineFlavor)

            val micStatusText = if (hasMicPermission) {
                stringResource(R.string.voice_perm_granted)
            } else {
                stringResource(R.string.voice_perm_denied)
            }
            Text(
                text = stringResource(R.string.voice_perm_summary, micStatusText),
                style = MaterialTheme.typography.bodySmall
            )

            if (!hasMicPermission) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(text = stringResource(R.string.voice_btn_grant_mic))
                    }
                    if (deniedOnce) {
                        OutlinedButton(
                            onClick = { openAppDetailsSettings(context) },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(text = stringResource(R.string.voice_btn_open_app_settings))
                        }
                    }
                }
            }

            SettingSwitchRow(
                title = stringResource(R.string.voice_pref_always_preview),
                checked = settings.voiceAlwaysPreview,
                onCheckedChange = { onSettingsChanged(settings.copy(voiceAlwaysPreview = it)) }
            )
            Text(
                text = stringResource(R.string.voice_pref_always_preview_desc),
                style = MaterialTheme.typography.bodySmall
            )

            SettingSwitchRow(
                title = stringResource(R.string.voice_pref_silence_auto_stop),
                checked = settings.voiceSilenceAutoStop,
                onCheckedChange = { onSettingsChanged(settings.copy(voiceSilenceAutoStop = it)) }
            )
            Text(
                text = stringResource(R.string.voice_pref_silence_auto_stop_desc),
                style = MaterialTheme.typography.bodySmall
            )

            if (isOnlineFlavor) {
                SettingSwitchRow(
                    title = stringResource(R.string.voice_pref_allow_lan_http),
                    checked = settings.voiceAllowLanHttp,
                    onCheckedChange = { onSettingsChanged(settings.copy(voiceAllowLanHttp = it)) }
                )
                Text(
                    text = stringResource(R.string.voice_pref_allow_lan_http_desc),
                    style = MaterialTheme.typography.bodySmall
                )
            }

            Text(
                text = stringResource(
                    if (isOnlineFlavor) {
                        R.string.voice_engine_status_placeholder_online
                    } else {
                        R.string.voice_engine_status_placeholder_offline
                    }
                ),
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}

@Composable
private fun VoiceFlavorBadge(isOnlineFlavor: Boolean) {
    val containerColor = if (isOnlineFlavor) {
        MaterialTheme.colorScheme.secondaryContainer
    } else {
        MaterialTheme.colorScheme.primaryContainer
    }
    val contentColor = if (isOnlineFlavor) {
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
                if (isOnlineFlavor) R.string.voice_flavor_badge_online else R.string.voice_flavor_badge_offline
            ),
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        )
    }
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
