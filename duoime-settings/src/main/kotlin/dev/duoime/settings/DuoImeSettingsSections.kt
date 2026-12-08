// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.duoime.runtime.DuoImeRuntime
import dev.duoime.runtime.settings.DuoImeSettings
import dev.duoime.runtime.settings.EngineBackend

/**
 * Configuration toggling optional sections in [DuoImeSettingsSections].
 */
public data class DuoImeSettingsSectionsConfig(
    public val showEngineCard: Boolean = true,
    public val showHandwritingCard: Boolean = true,
    public val showVoiceCard: Boolean = true,
    public val showKeyboardPreferencesCard: Boolean = true,
    public val showFeedbackCard: Boolean = true,
    public val showBackupCard: Boolean = true,
    public val keyboardPrefsOptions: DuoImeKeyboardPrefsCardOptions = DuoImeKeyboardPrefsCardOptions()
)

/**
 * Drop-in Material 3 settings stack rendering DuoIME's capability-gated configuration cards
 * (Engine/Rime, Handwriting, Offline/Online Voice, Keyboard Preferences, Sound & Haptics, and
 * Local Backup/Restore) for any host embedding [DuoImeRuntime].
 */
@Composable
public fun DuoImeSettingsSections(
    runtime: DuoImeRuntime,
    settings: DuoImeSettings,
    onSettingsChanged: (DuoImeSettings) -> Unit,
    modifier: Modifier = Modifier,
    config: DuoImeSettingsSectionsConfig = DuoImeSettingsSectionsConfig()
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        if (config.showEngineCard) {
            DuoImeEngineSettingsCard(
                runtime = runtime,
                settings = settings,
                onBackendSelected = { backend -> onSettingsChanged(settings.copy(engineBackend = backend)) }
            )
            if (settings.engineBackend == EngineBackend.RIME) {
                DuoImeRimeSyncCard(runtime = runtime)
            }
        }
        if (config.showHandwritingCard) {
            DuoImeHandwritingSettingsCard(runtime = runtime)
        }
        if (config.showVoiceCard) {
            DuoImeVoiceSettingsCard(
                runtime = runtime,
                settings = settings,
                onSettingsChanged = onSettingsChanged
            )
        }
        if (config.showKeyboardPreferencesCard) {
            DuoImeKeyboardPreferencesCard(
                runtime = runtime,
                settings = settings,
                onSettingsChanged = onSettingsChanged,
                options = config.keyboardPrefsOptions
            )
        }
        if (config.showFeedbackCard) {
            DuoImeFeedbackSettingsCard(
                settings = settings,
                onSettingsChanged = onSettingsChanged
            )
        }
        if (config.showBackupCard) {
            DuoImeBackupSettingsCard(
                runtime = runtime,
                onSettingsRestored = onSettingsChanged
            )
        }
    }
}
