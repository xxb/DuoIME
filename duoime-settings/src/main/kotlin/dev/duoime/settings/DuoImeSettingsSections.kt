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
    public val keyboardPrefsOptions: DuoImeKeyboardPrefsCardOptions = DuoImeKeyboardPrefsCardOptions(),
    public val collapsibleCards: Boolean = true
)

/**
 * Drop-in Material 3 settings stack rendering DuoIME's capability-gated configuration cards
 * (Engine/Rime, Rime Sync, Keyboard Preferences, Handwriting, Offline/Online Voice, Sound &
 * Haptics, and Local Backup/Restore) for any host embedding [DuoImeRuntime].
 */
@Suppress("LongParameterList")
@Composable
public fun DuoImeSettingsSections(
    runtime: DuoImeRuntime,
    settings: DuoImeSettings,
    onSettingsChanged: (DuoImeSettings) -> Unit,
    modifier: Modifier = Modifier,
    config: DuoImeSettingsSectionsConfig = DuoImeSettingsSectionsConfig(),
    onBackupRestored: (DuoImeSettings) -> Unit = onSettingsChanged
) {
    val collapsible = config.collapsibleCards
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (config.showEngineCard) {
            DuoImeEngineSettingsCard(
                runtime = runtime,
                settings = settings,
                onBackendSelected = { backend -> onSettingsChanged(settings.copy(engineBackend = backend)) },
                collapsible = collapsible
            )
            if (settings.engineBackend == EngineBackend.RIME) {
                DuoImeRimeSyncCard(
                    runtime = runtime,
                    collapsible = collapsible
                )
            }
        }
        if (config.showKeyboardPreferencesCard) {
            DuoImeKeyboardPreferencesCard(
                runtime = runtime,
                settings = settings,
                onSettingsChanged = onSettingsChanged,
                options = config.keyboardPrefsOptions,
                collapsible = collapsible
            )
        }
        if (config.showHandwritingCard) {
            DuoImeHandwritingSettingsCard(
                runtime = runtime,
                collapsible = collapsible
            )
        }
        if (config.showVoiceCard) {
            DuoImeVoiceSettingsCard(
                runtime = runtime,
                settings = settings,
                onSettingsChanged = onSettingsChanged,
                collapsible = collapsible
            )
        }
        if (config.showFeedbackCard) {
            DuoImeFeedbackSettingsCard(
                settings = settings,
                onSettingsChanged = onSettingsChanged,
                collapsible = collapsible
            )
        }
        if (config.showBackupCard) {
            DuoImeBackupSettingsCard(
                runtime = runtime,
                onSettingsRestored = onBackupRestored,
                collapsible = collapsible
            )
        }
    }
}
