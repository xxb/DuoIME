// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.runtime.DuoImeRuntime
import dev.duoime.runtime.settings.DuoImeSettings
import dev.duoime.ui.theme.DuoThemePreset

/**
 * Presentation options for [DuoImeKeyboardPreferencesCard].
 *
 * Embedded hosts managing their own visual tokens (`DuoKeyboardTokens`) or container height
 * (`ChromePolicy.hostOwnsHeight = true`) can set [showThemePresetSelector] or [showHeightControl]
 * to `false` to hide those host-owned controls.
 */
public data class DuoImeKeyboardPrefsCardOptions(
    public val title: String? = null,
    public val showThemePresetSelector: Boolean = true,
    public val showHeightControl: Boolean = true,
    public val showSameScreenToggle: Boolean = false,
    public val showDualScreenHeightRanges: Boolean = false
)

/**
 * Material 3 Settings card for keyboard theme presets, number row, flick direction, always
 * incognito, clipboard history recording/clearing, optional dual-screen placement toggle, and
 * keyboard height fraction controls.
 */
@Suppress("LongParameterList")
@Composable
public fun DuoImeKeyboardPreferencesCard(
    runtime: DuoImeRuntime,
    settings: DuoImeSettings,
    onSettingsChanged: (DuoImeSettings) -> Unit,
    modifier: Modifier = Modifier,
    options: DuoImeKeyboardPrefsCardOptions = DuoImeKeyboardPrefsCardOptions(),
    collapsible: Boolean = false,
    initiallyExpanded: Boolean = !collapsible
) {
    val clipboardEntries by runtime.clipboardStore.entries.collectAsState()
    val clipSummary = stringResource(
        R.string.duoime_pref_clipboard_summary,
        clipboardEntries.size,
        clipboardEntries.count { it.pinned }
    )
    val themeSummary = when (settings.themePreset) {
        DuoThemePreset.DARK -> stringResource(R.string.duoime_theme_preset_dark)
        DuoThemePreset.LIGHT -> stringResource(R.string.duoime_theme_preset_light)
        DuoThemePreset.EINK -> stringResource(R.string.duoime_theme_preset_eink)
    }
    val cardSummary = if (options.showThemePresetSelector) {
        "$themeSummary · $clipSummary"
    } else {
        clipSummary
    }

    DuoImeCollapsibleCard(
        title = options.title ?: stringResource(R.string.duoime_card_prefs_title),
        summary = cardSummary,
        modifier = modifier,
        collapsible = collapsible,
        initiallyExpanded = initiallyExpanded,
        contentSpacing = 12.dp
    ) {
        if (options.showThemePresetSelector) {
            ThemePresetSelector(
                selected = settings.themePreset,
                onSelected = { preset -> onSettingsChanged(settings.copy(themePreset = preset)) }
            )
        }
        DuoImeSettingSwitchRow(
            title = stringResource(R.string.duoime_pref_eink_keycap_stamp),
            checked = settings.einkKeycapStampMs > 0L,
            onCheckedChange = { enabled ->
                onSettingsChanged(
                    settings.copy(
                        einkKeycapStampMs = if (enabled) KeyboardPrefs.DEFAULT_EINK_KEYCAP_STAMP_MS else 0L
                    )
                )
            }
        )
        DuoImeSettingSwitchRow(
            title = stringResource(R.string.duoime_pref_number_row),
            checked = settings.includeNumberRow,
            onCheckedChange = { onSettingsChanged(settings.copy(includeNumberRow = it)) }
        )
        DuoImeSettingSwitchRow(
            title = stringResource(R.string.duoime_pref_reverse_flick),
            checked = settings.reverseFlickDirection,
            onCheckedChange = { onSettingsChanged(settings.copy(reverseFlickDirection = it)) }
        )
        DuoImeSettingSwitchRow(
            title = stringResource(R.string.duoime_pref_chinese_swipe_down_lowercase_ascii),
            checked = settings.chineseSwipeDownLowercaseAscii,
            onCheckedChange = { onSettingsChanged(settings.copy(chineseSwipeDownLowercaseAscii = it)) }
        )
        DuoImeSettingSwitchRow(
            title = stringResource(R.string.duoime_pref_always_incognito),
            checked = settings.alwaysIncognito,
            onCheckedChange = { onSettingsChanged(settings.copy(alwaysIncognito = it)) }
        )
        DuoImeSettingSwitchRow(
            title = stringResource(R.string.duoime_pref_clipboard_enabled),
            checked = settings.clipboardEnabled,
            onCheckedChange = { onSettingsChanged(settings.copy(clipboardEnabled = it)) }
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = clipSummary,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f)
            )
            OutlinedButton(
                onClick = { runtime.clearClipboardHistory() },
                enabled = clipboardEntries.isNotEmpty()
            ) {
                Text(text = stringResource(R.string.duoime_btn_clear_clipboard))
            }
        }
        if (options.showSameScreenToggle) {
            DuoImeSettingSwitchRow(
                title = stringResource(R.string.duoime_pref_same_screen),
                checked = settings.swapToSameScreen,
                onCheckedChange = { onSettingsChanged(settings.copy(swapToSameScreen = it)) }
            )
        }
        if (options.showHeightControl) {
            DuoImeHeightControlSection(
                heightFraction = settings.heightFraction,
                onHeightChanged = { onSettingsChanged(settings.copy(heightFraction = it)) },
                showDualScreenRanges = options.showDualScreenHeightRanges
            )
        }
    }
}

@Composable
private fun ThemePresetSelector(selected: DuoThemePreset, onSelected: (DuoThemePreset) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.duoime_pref_theme_label),
            style = MaterialTheme.typography.bodyMedium
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val presets = listOf(
                DuoThemePreset.DARK to stringResource(R.string.duoime_theme_preset_dark),
                DuoThemePreset.LIGHT to stringResource(R.string.duoime_theme_preset_light),
                DuoThemePreset.EINK to stringResource(R.string.duoime_theme_preset_eink)
            )
            for ((preset, label) in presets) {
                if (selected == preset) {
                    Button(
                        onClick = { onSelected(preset) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(text = label)
                    }
                } else {
                    OutlinedButton(
                        onClick = { onSelected(preset) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(text = label)
                    }
                }
            }
        }
    }
}
