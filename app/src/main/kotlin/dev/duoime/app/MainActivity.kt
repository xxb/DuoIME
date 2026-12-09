/*
 * SPDX-License-Identifier: BSD-3-Clause
 * Copyright (c) 2026 DuoIME Contributors
 */
package dev.duoime.app

import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.duoime.app.dualscreen.DisplayClassifier
import dev.duoime.app.dualscreen.RawDisplayInfo
import dev.duoime.app.dualscreen.SystemImePinDetector
import dev.duoime.app.dualscreen.SystemImePinStatus
import dev.duoime.app.settings.AppLanguage
import dev.duoime.app.settings.DisplayCalibrationCard
import dev.duoime.app.settings.DuoImePreferences
import dev.duoime.app.settings.DuoImeSettings
import dev.duoime.app.settings.DuoLocaleHelper
import dev.duoime.app.settings.OverlayPermissionCard
import dev.duoime.app.settings.PerAppInlineOverridesCard
import dev.duoime.app.settings.SystemPinImeCard
import dev.duoime.runtime.DuoImeRuntime
import dev.duoime.runtime.settings.DuoThemePolicyResolver
import dev.duoime.settings.DuoImeCollapsibleCard
import dev.duoime.settings.DuoImeKeyboardPrefsCardOptions
import dev.duoime.settings.DuoImeSettingsSections
import dev.duoime.settings.DuoImeSettingsSectionsConfig
import dev.duoime.settings.formatDuoImeEngineStatusLabel
import dev.duoime.ui.theme.DuoDynamicColorResolver
import dev.duoime.ui.theme.DuoThemePreset

/**
 * Onboarding, dual-screen calibration, live typing testbed, and thin host shell delegating
 * reusable engine/model/voice/keyboard/feedback/backup cards to `:duoime-settings`.
 */
class MainActivity : ComponentActivity() {
    private var appliedAppLanguage: AppLanguage = AppLanguage.SYSTEM

    override fun attachBaseContext(newBase: Context) {
        val appLanguage = DuoImePreferences(newBase).load().appLanguage
        appliedAppLanguage = appLanguage
        val wrapped = if (appLanguage == AppLanguage.SYSTEM) {
            newBase
        } else {
            DuoLocaleHelper.wrapContext(newBase, appLanguage)
        }
        super.attachBaseContext(wrapped)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = DuoImePreferences(this)
        setContent {
            var settings by remember { mutableStateOf(prefs.load()) }
            DisposableEffect(prefs) {
                val handle = prefs.observe { latest ->
                    if (Looper.myLooper() == Looper.getMainLooper()) {
                        settings = latest
                    } else {
                        runOnUiThread { settings = latest }
                    }
                }
                onDispose { handle.close() }
            }
            val systemDark = isSystemInDarkTheme()
            val resolvedTheme = remember(settings, systemDark) {
                DuoThemePolicyResolver.resolveEffectiveTheme(
                    settings = settings,
                    systemIsDark = systemDark,
                    dynamicColorsProvider = { isDark -> DuoDynamicColorResolver.resolveColors(this, isDark) }
                )
            }
            val scheme = if (resolvedTheme.preset == DuoThemePreset.DARK) darkColorScheme() else lightColorScheme()
            MaterialTheme(colorScheme = scheme) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    DuoImeSettingsScreen(
                        settings = settings,
                        onSettingsChanged = { updated ->
                            settings = prefs.saveGeneralSettingsPreservingKeyboardPrefs(updated)
                        },
                        onAppLanguageSelected = { selected ->
                            if (selected != settings.appLanguage) {
                                settings = prefs.saveGeneralSettingsPreservingKeyboardPrefs(
                                    settings.copy(appLanguage = selected)
                                )
                                recreate()
                            }
                        },
                        onBackupRestored = { restored ->
                            settings = restored
                            if (restored.appLanguage != appliedAppLanguage) {
                                recreate()
                            }
                        }
                    )
                }
            }
        }
    }
}

internal object MainAppInfo {
    const val APP_TITLE: String = "DuoIME"
}

private data class DeviceOnboardingSnapshot(
    val imeEnabled: Boolean,
    val imeSelected: Boolean,
    val apiSupportsOverlay: Boolean,
    val hasOverlayPermission: Boolean,
    val systemImePinStatus: SystemImePinStatus,
    val rawDisplays: List<RawDisplayInfo>
)

private fun queryOnboardingSnapshot(context: Context): DeviceOnboardingSnapshot {
    val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
    val pkg = context.packageName
    val enabled = imm?.enabledInputMethodList?.any { it.packageName == pkg } == true
    val defaultIme = runCatching {
        Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
    }.getOrNull().orEmpty()
    val selected = defaultIme.startsWith("$pkg/")
    val supportsOverlay = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
    val overlayPerm = supportsOverlay && Settings.canDrawOverlays(context)
    val pinStatus = SystemImePinDetector.readSystemImePinStatus(context.contentResolver)
    val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
    val displays = dm?.displays?.map(DisplayClassifier::fromAndroidDisplay).orEmpty()
    return DeviceOnboardingSnapshot(
        imeEnabled = enabled,
        imeSelected = selected,
        apiSupportsOverlay = supportsOverlay,
        hasOverlayPermission = overlayPerm,
        systemImePinStatus = pinStatus,
        rawDisplays = displays
    )
}

@Composable
private fun rememberOnboardingSnapshot(context: Context, runtime: DuoImeRuntime): DeviceOnboardingSnapshot {
    val lifecycleOwner = LocalLifecycleOwner.current
    var snapshot by remember { mutableStateOf(queryOnboardingSnapshot(context)) }

    DisposableEffect(lifecycleOwner, context, runtime) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                snapshot = queryOnboardingSnapshot(context)
                runtime.rimeWorkspace.refreshSchemas()
                runtime.rimeSync.refreshState()
                runtime.handwritingWorkspace.refreshStatus()
                runtime.voiceWorkspace.refreshStatus()
            }
        }
        val pinObserver = SystemImePinDetector.observe(
            contentResolver = context.contentResolver,
            handler = Handler(Looper.getMainLooper())
        ) {
            snapshot = queryOnboardingSnapshot(context)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            pinObserver.close()
        }
    }

    return snapshot
}

@Composable
private fun DuoImeSettingsScreen(
    settings: DuoImeSettings,
    onSettingsChanged: (DuoImeSettings) -> Unit,
    onAppLanguageSelected: (AppLanguage) -> Unit,
    onBackupRestored: (DuoImeSettings) -> Unit
) {
    val context = LocalContext.current
    val runtime = remember(context) { DuoImeAppRuntime.get(context) }
    val engineStatus by runtime.engineStatus.collectAsState()
    val snapshot = rememberOnboardingSnapshot(context, runtime)
    var scratchText by remember { mutableStateOf("") }

    val sectionsConfig = remember {
        DuoImeSettingsSectionsConfig(
            showEngineCard = true,
            showKeyboardPreferencesCard = true,
            showHandwritingCard = true,
            showVoiceCard = true,
            showFeedbackCard = true,
            showBackupCard = true,
            keyboardPrefsOptions = DuoImeKeyboardPrefsCardOptions(
                showSameScreenToggle = true,
                showDualScreenHeightRanges = true
            ),
            collapsibleCards = true
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        AppHeaderSection(
            engineSubtitle = stringResource(
                R.string.app_subtitle,
                formatDuoImeEngineStatusLabel(settings.engineBackend, engineStatus)
            )
        )

        SetupStatusCard(
            enabled = snapshot.imeEnabled,
            selected = snapshot.imeSelected,
            onOpenImeSettings = {
                context.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
            },
            onOpenImePicker = {
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showInputMethodPicker()
            }
        )

        DuoImeSettingsSections(
            runtime = runtime,
            settings = settings,
            onSettingsChanged = onSettingsChanged,
            modifier = Modifier.fillMaxWidth(),
            config = sectionsConfig,
            onBackupRestored = onBackupRestored
        )

        DualScreenSettingsGroupCard(
            snapshot = snapshot,
            settings = settings,
            onRequestOverlayPermission = {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${context.packageName}")
                )
                context.startActivity(intent)
            },
            onSettingsChanged = onSettingsChanged
        )

        TypingTestCard(
            text = scratchText,
            onTextChanged = { scratchText = it }
        )

        AppLanguageCard(
            selected = settings.appLanguage,
            onSelected = onAppLanguageSelected
        )

        PrivacyLicenseCard(isOnlineFlavor = runtime.isOnlineVoiceSupported)
    }
}

@Composable
private fun DualScreenSettingsGroupCard(
    snapshot: DeviceOnboardingSnapshot,
    settings: DuoImeSettings,
    onRequestOverlayPermission: () -> Unit,
    onSettingsChanged: (DuoImeSettings) -> Unit
) {
    val hasHazard = snapshot.systemImePinStatus.hasResidualShowOnSecondHazard
    val needsOverlay = snapshot.apiSupportsOverlay && !snapshot.hasOverlayPermission
    val summary = when {
        hasHazard -> stringResource(R.string.status_pin_residual_hazard)
        !snapshot.apiSupportsOverlay -> stringResource(R.string.status_overlay_api_unsupported)
        snapshot.hasOverlayPermission -> stringResource(R.string.status_overlay_granted)
        else -> stringResource(R.string.status_overlay_denied)
    }
    DuoImeCollapsibleCard(
        title = stringResource(R.string.card_dualscreen_title),
        summary = summary,
        collapsible = true,
        initiallyExpanded = hasHazard,
        summaryIsWarning = hasHazard || needsOverlay,
        contentSpacing = 12.dp
    ) {
        OverlayPermissionCard(
            apiSupportsOverlay = snapshot.apiSupportsOverlay,
            hasOverlayPermission = snapshot.hasOverlayPermission,
            onRequestOverlayPermission = onRequestOverlayPermission
        )
        SystemPinImeCard(
            pinStatus = snapshot.systemImePinStatus,
            manualPinEnabled = settings.manualSystemImePin,
            onManualPinChanged = { onSettingsChanged(settings.copy(manualSystemImePin = it)) }
        )
        DisplayCalibrationCard(
            rawDisplays = snapshot.rawDisplays,
            pairedPeerDisplayId = settings.pairedPeerDisplayId,
            onPairPeerDisplay = { peerId -> onSettingsChanged(settings.copy(pairedPeerDisplayId = peerId)) }
        )
        PerAppInlineOverridesCard(
            packages = settings.perAppInlinePackages,
            onAddPackage = { pkg ->
                onSettingsChanged(settings.copy(perAppInlinePackages = settings.perAppInlinePackages + pkg))
            },
            onRemovePackage = { pkg ->
                onSettingsChanged(settings.copy(perAppInlinePackages = settings.perAppInlinePackages - pkg))
            }
        )
    }
}

@Composable
private fun AppHeaderSection(engineSubtitle: String) {
    val flavorLabel = stringResource(
        if (BuildConfig.VOICE_ONLINE_ENABLED) R.string.app_flavor_online else R.string.app_flavor_offline
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium)
        Surface(
            shape = RoundedCornerShape(50),
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer
        ) {
            Text(
                text = stringResource(R.string.app_version_badge, BuildConfig.VERSION_NAME, flavorLabel),
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
    Text(text = engineSubtitle, style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun SetupStatusCard(
    enabled: Boolean,
    selected: Boolean,
    onOpenImeSettings: () -> Unit,
    onOpenImePicker: () -> Unit
) {
    val enabledText = if (enabled) {
        stringResource(R.string.status_ime_enabled)
    } else {
        stringResource(R.string.status_ime_disabled)
    }
    val selectedText = if (selected) {
        stringResource(R.string.status_ime_selected)
    } else {
        stringResource(R.string.status_ime_unselected)
    }
    val summary = stringResource(R.string.status_ime_summary, enabledText, selectedText)
    DuoImeCollapsibleCard(
        title = stringResource(R.string.card_setup_title),
        summary = summary,
        collapsible = true,
        initiallyExpanded = !enabled || !selected,
        summaryIsWarning = !enabled || !selected
    ) {
        Text(text = summary, style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(onClick = onOpenImeSettings) {
                Text(text = stringResource(R.string.btn_enable_ime))
            }
            OutlinedButton(onClick = onOpenImePicker) {
                Text(text = stringResource(R.string.btn_select_ime))
            }
        }
    }
}

@Composable
private fun TypingTestCard(text: String, onTextChanged: (String) -> Unit) {
    DuoImeCollapsibleCard(
        title = stringResource(R.string.card_scratchpad_title),
        summary = stringResource(R.string.scratchpad_label),
        collapsible = true,
        initiallyExpanded = false,
        contentSpacing = 8.dp
    ) {
        OutlinedTextField(
            value = text,
            onValueChange = onTextChanged,
            modifier = Modifier.fillMaxWidth(),
            minLines = 3,
            maxLines = 5,
            label = { Text(stringResource(R.string.scratchpad_label)) }
        )
    }
}

@Composable
private fun AppLanguageCard(selected: AppLanguage, onSelected: (AppLanguage) -> Unit) {
    val selectedLabel = when (selected) {
        AppLanguage.SYSTEM -> stringResource(R.string.app_lang_system)
        AppLanguage.ZH_CN -> stringResource(R.string.app_lang_zh_cn)
        AppLanguage.ZH_TW -> stringResource(R.string.app_lang_zh_tw)
        AppLanguage.EN -> stringResource(R.string.app_lang_en)
    }
    val rows = listOf(
        listOf(
            AppLanguage.SYSTEM to stringResource(R.string.app_lang_system),
            AppLanguage.ZH_CN to stringResource(R.string.app_lang_zh_cn)
        ),
        listOf(
            AppLanguage.ZH_TW to stringResource(R.string.app_lang_zh_tw),
            AppLanguage.EN to stringResource(R.string.app_lang_en)
        )
    )
    DuoImeCollapsibleCard(
        title = stringResource(R.string.card_language_title),
        summary = selectedLabel,
        collapsible = true,
        initiallyExpanded = false
    ) {
        for (pair in rows) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                for ((lang, label) in pair) {
                    if (selected == lang) {
                        Button(
                            onClick = { onSelected(lang) },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(text = label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    } else {
                        OutlinedButton(
                            onClick = { onSelected(lang) },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(text = label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PrivacyLicenseCard(isOnlineFlavor: Boolean) {
    val flavorLabel = stringResource(
        if (isOnlineFlavor) R.string.app_flavor_online else R.string.app_flavor_offline
    )
    val versionLine = stringResource(R.string.privacy_version_line, BuildConfig.VERSION_NAME, flavorLabel)
    DuoImeCollapsibleCard(
        title = stringResource(R.string.card_privacy_title),
        summary = versionLine,
        collapsible = true,
        initiallyExpanded = false,
        contentSpacing = 6.dp
    ) {
        Text(
            text = versionLine,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = stringResource(
                if (isOnlineFlavor) R.string.privacy_summary_online else R.string.privacy_summary
            ),
            style = MaterialTheme.typography.bodySmall
        )
        Text(text = stringResource(R.string.license_summary), style = MaterialTheme.typography.bodySmall)
    }
}
