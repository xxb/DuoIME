// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.settings

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import dev.duoime.runtime.settings.DuoImeSettings
import dev.duoime.ui.feedback.KeyFeedbackOptions
import dev.duoime.ui.feedback.KeySoundStyle
import dev.duoime.ui.feedback.rememberKeyFeedbackController
import kotlin.math.roundToInt

/**
 * Material 3 Settings card for DuoIME haptic & sound feedback preferences with live preview.
 */
@Suppress("LongParameterList")
@OptIn(ExperimentalLayoutApi::class)
@Composable
public fun DuoImeFeedbackSettingsCard(
    settings: DuoImeSettings,
    onSettingsChanged: (DuoImeSettings) -> Unit,
    modifier: Modifier = Modifier,
    title: String? = null,
    collapsible: Boolean = false,
    initiallyExpanded: Boolean = !collapsible
) {
    val context = LocalContext.current
    val feedbackController = rememberKeyFeedbackController()
    var previewStep by remember { mutableIntStateOf(0) }
    var systemRingerMuted by remember(feedbackController) { mutableStateOf(false) }

    DisposableEffect(context, feedbackController, settings.soundEnabled, settings.followSystemRingerMode) {
        if (!settings.soundEnabled || !settings.followSystemRingerMode) {
            systemRingerMuted = false
            return@DisposableEffect onDispose {}
        }
        val appContext = context.applicationContext ?: context
        systemRingerMuted = feedbackController.isSystemRingerMuted()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                systemRingerMuted = feedbackController.isSystemRingerMuted()
            }
        }
        val registered = runCatching {
            ContextCompat.registerReceiver(
                appContext,
                receiver,
                IntentFilter(AudioManager.RINGER_MODE_CHANGED_ACTION),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            true
        }.getOrDefault(false)
        onDispose {
            if (registered) {
                runCatching { appContext.unregisterReceiver(receiver) }
            }
        }
    }

    val summaryParts = buildList {
        if (settings.hapticEnabled) {
            val activeHaptic = settings.hapticStrength.coerceIn(
                KeyFeedbackOptions.MIN_ACTIVE_HAPTIC_STRENGTH,
                KeyFeedbackOptions.MAX_HAPTIC_STRENGTH
            )
            add(stringResource(R.string.duoime_pref_haptic_strength_label, activeHaptic))
        }
        if (settings.soundEnabled) {
            add(stringResource(R.string.duoime_pref_sound_volume_label, (settings.soundVolume * 100f).roundToInt()))
        }
    }
    val feedbackSummary = summaryParts.joinToString(" · ").ifEmpty {
        stringResource(R.string.duoime_voice_online_polish_off)
    }

    DuoImeCollapsibleCard(
        title = title ?: stringResource(R.string.duoime_card_feedback_title),
        summary = feedbackSummary,
        modifier = modifier,
        collapsible = collapsible,
        initiallyExpanded = initiallyExpanded,
        contentSpacing = 12.dp
    ) {
        DuoImeSettingSwitchRow(
            title = stringResource(R.string.duoime_pref_haptic_enabled),
            checked = settings.hapticEnabled,
            onCheckedChange = { enabled ->
                onSettingsChanged(settings.copy(hapticEnabled = enabled))
                if (enabled) {
                    feedbackController.previewHapticStrength(settings.hapticStrength)
                }
            }
        )

        if (settings.hapticEnabled) {
            HapticStrengthSection(
                strength = settings.hapticStrength,
                onStrengthChanged = { level ->
                    onSettingsChanged(settings.copy(hapticStrength = level))
                    feedbackController.previewHapticStrength(level)
                }
            )
        }

        DuoImeSettingSwitchRow(
            title = stringResource(R.string.duoime_pref_sound_enabled),
            checked = settings.soundEnabled,
            onCheckedChange = { enabled ->
                onSettingsChanged(settings.copy(soundEnabled = enabled))
                if (enabled) {
                    feedbackController.playPreview(
                        style = settings.soundStyle,
                        volume = settings.soundVolume,
                        previewStep = previewStep++,
                        followSystemRingerMode = settings.followSystemRingerMode
                    )
                }
            }
        )

        if (settings.soundEnabled) {
            SoundSettingsSection(
                settings = settings,
                isSystemRingerMuted = settings.followSystemRingerMode && systemRingerMuted,
                onSettingsChanged = onSettingsChanged,
                onPreviewSound = { style, followRinger ->
                    feedbackController.playPreview(
                        style = style,
                        volume = settings.soundVolume,
                        previewStep = previewStep++,
                        followSystemRingerMode = followRinger
                    )
                }
            )
        }
    }
}

@Composable
private fun HapticStrengthSection(strength: Int, onStrengthChanged: (Int) -> Unit) {
    val activeStrength = strength.coerceIn(
        KeyFeedbackOptions.MIN_ACTIVE_HAPTIC_STRENGTH,
        KeyFeedbackOptions.MAX_HAPTIC_STRENGTH
    )
    Text(
        text = stringResource(R.string.duoime_pref_haptic_strength_label, activeStrength),
        style = MaterialTheme.typography.bodyMedium
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (level in KeyFeedbackOptions.MIN_ACTIVE_HAPTIC_STRENGTH..KeyFeedbackOptions.MAX_HAPTIC_STRENGTH) {
            FilterChip(
                selected = activeStrength == level,
                onClick = { onStrengthChanged(level) },
                label = { Text("$level") }
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SoundSettingsSection(
    settings: DuoImeSettings,
    isSystemRingerMuted: Boolean,
    onSettingsChanged: (DuoImeSettings) -> Unit,
    onPreviewSound: (KeySoundStyle, Boolean) -> Unit
) {
    val volumePct = (KeyFeedbackOptions.clampSoundVolume(settings.soundVolume) * 100f).roundToInt()
    Text(
        text = stringResource(R.string.duoime_pref_sound_volume_label, volumePct),
        style = MaterialTheme.typography.bodyMedium
    )
    Slider(
        value = KeyFeedbackOptions.clampSoundVolume(settings.soundVolume),
        onValueChange = { vol -> onSettingsChanged(settings.copy(soundVolume = vol)) },
        onValueChangeFinished = { onPreviewSound(settings.soundStyle, settings.followSystemRingerMode) },
        valueRange = KeyFeedbackOptions.MIN_SOUND_VOLUME..KeyFeedbackOptions.MAX_SOUND_VOLUME
    )

    DuoImeSettingSwitchRow(
        title = stringResource(R.string.duoime_pref_sound_follow_ringer),
        checked = settings.followSystemRingerMode,
        onCheckedChange = { follow ->
            onSettingsChanged(settings.copy(followSystemRingerMode = follow))
            onPreviewSound(settings.soundStyle, follow)
        }
    )
    Text(
        text = stringResource(R.string.duoime_pref_sound_follow_ringer_desc),
        style = MaterialTheme.typography.bodySmall
    )
    if (isSystemRingerMuted) {
        Text(
            text = stringResource(R.string.duoime_pref_sound_ringer_muted_warning),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error
        )
    }

    Text(
        text = stringResource(R.string.duoime_pref_sound_style_label),
        style = MaterialTheme.typography.bodyMedium
    )
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        KeySoundStyle.entries.forEach { style ->
            FilterChip(
                selected = settings.soundStyle == style,
                onClick = {
                    onSettingsChanged(settings.copy(soundStyle = style))
                    onPreviewSound(style, settings.followSystemRingerMode)
                },
                label = { Text(stringResource(duoImeSoundStyleLabelRes(style))) }
            )
        }
    }

    OutlinedButton(onClick = { onPreviewSound(settings.soundStyle, settings.followSystemRingerMode) }) {
        Text(text = stringResource(R.string.duoime_btn_preview_sound))
    }
}

/**
 * Returns the localized string resource ID for a [KeySoundStyle].
 */
@StringRes
public fun duoImeSoundStyleLabelRes(style: KeySoundStyle): Int = when (style) {
    KeySoundStyle.MECHANICAL -> R.string.duoime_sound_style_mechanical
    KeySoundStyle.ARCADE_COMBO -> R.string.duoime_sound_style_arcade_combo
    KeySoundStyle.RETRO_8BIT -> R.string.duoime_sound_style_retro_8bit
    KeySoundStyle.SCIFI_SYNTH -> R.string.duoime_sound_style_scifi_synth
    KeySoundStyle.GRAND_PIANO -> R.string.duoime_sound_style_grand_piano
    KeySoundStyle.GUZHENG -> R.string.duoime_sound_style_guzheng
    KeySoundStyle.KALIMBA_MUSIC_BOX -> R.string.duoime_sound_style_kalimba
    KeySoundStyle.MARIMBA_HANDPAN -> R.string.duoime_sound_style_marimba
    KeySoundStyle.JAZZ_RHODES -> R.string.duoime_sound_style_jazz_rhodes
    KeySoundStyle.HARP_NYLON -> R.string.duoime_sound_style_harp_nylon
    KeySoundStyle.BRONZE_CHIME_JADE -> R.string.duoime_sound_style_bronze_chime
    KeySoundStyle.ACOUSTIC_DRUM_KIT -> R.string.duoime_sound_style_drum_kit
    KeySoundStyle.BAND_ENSEMBLE -> R.string.duoime_sound_style_band_ensemble
}
