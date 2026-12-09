// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.settings

import android.content.pm.PackageManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.duoime.runtime.settings.DuoImeSettings
import dev.duoime.runtime.settings.DuoThemeFollowMode
import dev.duoime.ui.theme.DuoDynamicColorResolver
import dev.duoime.ui.theme.DuoThemeCatalog
import dev.duoime.ui.theme.DuoThemeCategory
import dev.duoime.ui.theme.DuoThemeSkin

@Composable
internal fun localizedSkinName(skinId: String): String = when (skinId) {
    DuoThemeCatalog.SKIN_CHARCOAL -> stringResource(R.string.duoime_theme_skin_charcoal)
    DuoThemeCatalog.SKIN_NEON_GLASS -> stringResource(R.string.duoime_theme_skin_neon_glass)
    DuoThemeCatalog.SKIN_NORD -> stringResource(R.string.duoime_theme_skin_nord)
    DuoThemeCatalog.SKIN_WARM_ESPRESSO -> stringResource(R.string.duoime_theme_skin_warm_espresso)
    DuoThemeCatalog.SKIN_FOREST_NIGHT -> stringResource(R.string.duoime_theme_skin_forest_night)
    DuoThemeCatalog.SKIN_CLOUD_LIGHT -> stringResource(R.string.duoime_theme_skin_cloud_light)
    DuoThemeCatalog.SKIN_PARCHMENT -> stringResource(R.string.duoime_theme_skin_parchment)
    DuoThemeCatalog.SKIN_MATCHA_MIST -> stringResource(R.string.duoime_theme_skin_matcha_mist)
    DuoThemeCatalog.SKIN_LAVENDER_FOG -> stringResource(R.string.duoime_theme_skin_lavender_fog)
    DuoThemeCatalog.SKIN_EINK_MONO -> stringResource(R.string.duoime_theme_skin_eink_mono)
    DuoThemeCatalog.SKIN_EINK_KALEIDO -> stringResource(R.string.duoime_theme_skin_eink_kaleido)
    DuoThemeCatalog.SKIN_DYNAMIC -> stringResource(R.string.duoime_theme_skin_dynamic)
    else -> stringResource(R.string.duoime_theme_skin_midnight)
}

@Composable
internal fun localizedThemeSummary(settings: DuoImeSettings): String = when (settings.themeFollowMode) {
    DuoThemeFollowMode.FOLLOW_SYSTEM -> stringResource(R.string.duoime_theme_mode_follow_system)
    DuoThemeFollowMode.MANUAL -> localizedSkinName(settings.effectiveManualSkinId())
}

@Composable
internal fun DuoImeThemeSettingsSection(settings: DuoImeSettings, onSettingsChanged: (DuoImeSettings) -> Unit) {
    val dynamicSupported = remember { DuoDynamicColorResolver.isSupported() }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = stringResource(R.string.duoime_pref_theme_label),
            style = MaterialTheme.typography.titleSmall
        )
        ThemeFollowModeRow(
            selected = settings.themeFollowMode,
            onSelected = { mode -> onSettingsChanged(settings.copy(themeFollowMode = mode)) }
        )
        if (settings.themeFollowMode == DuoThemeFollowMode.FOLLOW_SYSTEM) {
            FollowSystemSkinPickers(
                settings = settings,
                dynamicSupported = dynamicSupported,
                onSettingsChanged = onSettingsChanged
            )
        } else {
            ManualSkinCatalogPicker(
                selectedSkinId = settings.effectiveManualSkinId(),
                dynamicSupported = dynamicSupported,
                onSkinSelected = { skin ->
                    onSettingsChanged(
                        settings.copy(
                            selectedSkinId = skin.id,
                            themePreset = skin.basePreset
                        )
                    )
                }
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            DuoImeSettingSwitchRow(
                title = stringResource(R.string.duoime_theme_allow_host_override),
                checked = settings.allowHostThemeOverride,
                onCheckedChange = { enabled ->
                    onSettingsChanged(settings.copy(allowHostThemeOverride = enabled))
                }
            )
            Text(
                text = stringResource(R.string.duoime_theme_allow_host_override_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        PerAppThemeOverridesSection(
            settings = settings,
            dynamicSupported = dynamicSupported,
            onSettingsChanged = onSettingsChanged
        )
    }
}

@Composable
private fun ThemeFollowModeRow(selected: DuoThemeFollowMode, onSelected: (DuoThemeFollowMode) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        val options = listOf(
            DuoThemeFollowMode.MANUAL to stringResource(R.string.duoime_theme_mode_manual),
            DuoThemeFollowMode.FOLLOW_SYSTEM to stringResource(R.string.duoime_theme_mode_follow_system)
        )
        for ((mode, label) in options) {
            if (selected == mode) {
                Button(onClick = { onSelected(mode) }, modifier = Modifier.weight(1f)) {
                    Text(text = label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            } else {
                OutlinedButton(onClick = { onSelected(mode) }, modifier = Modifier.weight(1f)) {
                    Text(text = label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun ManualSkinCatalogPicker(
    selectedSkinId: String,
    dynamicSupported: Boolean,
    onSkinSelected: (DuoThemeSkin) -> Unit
) {
    val groups = buildList {
        add(stringResource(R.string.duoime_theme_group_dark) to DuoThemeCatalog.skinsForCategory(DuoThemeCategory.DARK))
        add(
            stringResource(R.string.duoime_theme_group_light) to DuoThemeCatalog.skinsForCategory(
                DuoThemeCategory.LIGHT
            )
        )
        add(stringResource(R.string.duoime_theme_group_eink) to DuoThemeCatalog.skinsForCategory(DuoThemeCategory.EINK))
        if (dynamicSupported) {
            add(
                stringResource(R.string.duoime_theme_group_dynamic) to DuoThemeCatalog.skinsForCategory(
                    DuoThemeCategory.DYNAMIC
                )
            )
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((title, skins) in groups) {
            SkinSwatchRow(
                label = title,
                skins = skins,
                selectedSkinId = selectedSkinId,
                onSkinSelected = onSkinSelected
            )
        }
    }
}

@Composable
private fun FollowSystemSkinPickers(
    settings: DuoImeSettings,
    dynamicSupported: Boolean,
    onSettingsChanged: (DuoImeSettings) -> Unit
) {
    val dynamicSkins = if (dynamicSupported) DuoThemeCatalog.skinsForCategory(DuoThemeCategory.DYNAMIC) else emptyList()
    val darkOptions = DuoThemeCatalog.skinsForCategory(DuoThemeCategory.DARK) + dynamicSkins
    val lightOptions = DuoThemeCatalog.skinsForCategory(DuoThemeCategory.LIGHT) +
        DuoThemeCatalog.skinsForCategory(DuoThemeCategory.EINK) + dynamicSkins
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SkinSwatchRow(
            label = stringResource(R.string.duoime_theme_follow_dark_label),
            skins = darkOptions,
            selectedSkinId = settings.darkSkinId,
            onSkinSelected = { skin -> onSettingsChanged(settings.copy(darkSkinId = skin.id)) }
        )
        SkinSwatchRow(
            label = stringResource(R.string.duoime_theme_follow_light_label),
            skins = lightOptions,
            selectedSkinId = settings.lightSkinId,
            onSkinSelected = { skin -> onSettingsChanged(settings.copy(lightSkinId = skin.id)) }
        )
    }
}

@Composable
private fun SkinSwatchRow(
    label: String,
    skins: List<DuoThemeSkin>,
    selectedSkinId: String,
    onSkinSelected: (DuoThemeSkin) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(horizontal = 2.dp)
        ) {
            items(items = skins, key = { it.id }) { skin ->
                SkinSwatchChip(
                    skin = skin,
                    selected = skin.id == selectedSkinId,
                    onClick = { onSkinSelected(skin) }
                )
            }
        }
    }
}

@Composable
private fun SkinSwatchChip(skin: DuoThemeSkin, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    val borderColor = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
    val borderWidth = if (selected) 2.dp else 1.dp
    val containerColor = if (selected) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
    } else {
        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
    }
    Row(
        modifier = Modifier
            .clip(shape)
            .background(containerColor)
            .border(width = borderWidth, color = borderColor, shape = shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        MiniThemeSwatch(skin = skin)
        Text(
            text = localizedSkinName(skin.id),
            style = MaterialTheme.typography.bodySmall,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1
        )
    }
}

@Composable
private fun MiniThemeSwatch(skin: DuoThemeSkin) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(skin.previewBackground)
            .border(
                width = 0.75.dp,
                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f),
                shape = RoundedCornerShape(6.dp)
            )
            .padding(horizontal = 4.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Box(
            modifier = Modifier
                .size(width = 10.dp, height = 10.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(skin.previewKey)
        )
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(skin.previewAccent)
        )
    }
}

@Composable
private fun PerAppThemeOverridesSection(
    settings: DuoImeSettings,
    dynamicSupported: Boolean,
    onSettingsChanged: (DuoImeSettings) -> Unit
) {
    val context = LocalContext.current
    var expanded by remember { mutableStateOf(settings.perAppSkinIds.isNotEmpty()) }
    var editingPackage by remember { mutableStateOf<String?>(null) }

    val candidatePackages = remember(settings.perAppSkinIds, settings.recentHostPackages) {
        val ordered = LinkedHashSet<String>()
        ordered.addAll(settings.perAppSkinIds.keys)
        ordered.addAll(settings.recentHostPackages)
        ordered.toList()
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .clickable { expanded = !expanded }
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = stringResource(R.string.duoime_theme_per_app_title),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = if (expanded) "▲" else "▼",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (expanded) {
            if (candidatePackages.isEmpty()) {
                Text(
                    text = stringResource(R.string.duoime_theme_per_app_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                for (pkg in candidatePackages) {
                    val appLabel = remember(pkg) { resolveAppLabel(context.packageManager, pkg) }
                    val overrideSkinId = settings.perAppSkinIds[pkg]
                    PerAppThemeRow(
                        appLabel = appLabel,
                        packageName = pkg,
                        overrideSkinId = overrideSkinId,
                        onClick = { editingPackage = pkg }
                    )
                }
            }
        }
    }

    val targetPkg = editingPackage
    if (targetPkg != null) {
        val appLabel = remember(targetPkg) { resolveAppLabel(context.packageManager, targetPkg) }
        PerAppSkinPickerDialog(
            appLabel = appLabel,
            currentSkinId = settings.perAppSkinIds[targetPkg],
            dynamicSupported = dynamicSupported,
            onDismiss = { editingPackage = null },
            onSelected = { chosenSkinId ->
                val nextMap = LinkedHashMap(settings.perAppSkinIds)
                if (chosenSkinId == null) {
                    nextMap.remove(targetPkg)
                } else {
                    nextMap[targetPkg] = chosenSkinId
                }
                onSettingsChanged(settings.copy(perAppSkinIds = nextMap))
                editingPackage = null
            }
        )
    }
}

@Composable
private fun PerAppThemeRow(appLabel: String, packageName: String, overrideSkinId: String?, onClick: () -> Unit) {
    val skinLabel = overrideSkinId?.let { localizedSkinName(it) }
        ?: stringResource(R.string.duoime_theme_per_app_default)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = appLabel,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (appLabel != packageName) {
                Text(
                    text = packageName,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Text(
            text = skinLabel,
            style = MaterialTheme.typography.labelMedium,
            color = if (overrideSkinId != null) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
        )
    }
}

@Composable
private fun PerAppSkinPickerDialog(
    appLabel: String,
    currentSkinId: String?,
    dynamicSupported: Boolean,
    onDismiss: () -> Unit,
    onSelected: (String?) -> Unit
) {
    val skins = remember(dynamicSupported) {
        if (dynamicSupported) {
            DuoThemeCatalog.skins
        } else {
            DuoThemeCatalog.skins.filterNot { it.category == DuoThemeCategory.DYNAMIC }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(R.string.duoime_theme_per_app_dialog_title, appLabel),
                style = MaterialTheme.typography.titleMedium
            )
        },
        text = {
            LazyColumn(
                modifier = Modifier.heightIn(max = 360.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                item(key = "default") {
                    DialogSkinOptionRow(
                        label = stringResource(R.string.duoime_theme_per_app_default),
                        skin = null,
                        selected = currentSkinId == null,
                        onClick = { onSelected(null) }
                    )
                }
                items(items = skins, key = { it.id }) { skin ->
                    DialogSkinOptionRow(
                        label = localizedSkinName(skin.id),
                        skin = skin,
                        selected = currentSkinId == skin.id,
                        onClick = { onSelected(skin.id) }
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(android.R.string.cancel))
            }
        }
    )
}

@Composable
private fun DialogSkinOptionRow(label: String, skin: DuoThemeSkin?, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(8.dp)
    val bg = if (selected) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
    } else {
        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (skin != null) {
            MiniThemeSwatch(skin = skin)
        }
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.weight(1f)
        )
        if (selected) {
            Text(
                text = "✓",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

private fun resolveAppLabel(pm: PackageManager, packageName: String): String = runCatching {
    val appInfo = pm.getApplicationInfo(packageName, 0)
    pm.getApplicationLabel(appInfo).toString().takeIf { it.isNotBlank() } ?: packageName
}.getOrDefault(packageName)
