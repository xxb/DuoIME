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
import androidx.compose.material3.Card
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
import dev.duoime.settings.DuoImeBackupSettingsCard
import dev.duoime.settings.DuoImeEngineSettingsCard
import dev.duoime.settings.DuoImeFeedbackSettingsCard
import dev.duoime.settings.DuoImeHandwritingSettingsCard
import dev.duoime.settings.DuoImeKeyboardPreferencesCard
import dev.duoime.settings.DuoImeKeyboardPrefsCardOptions
import dev.duoime.settings.DuoImeVoiceSettingsCard
import dev.duoime.settings.formatDuoImeEngineStatusLabel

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
            val scheme = if (settings.darkTheme) darkColorScheme() else lightColorScheme()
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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        AppHeaderSection(
            engineSubtitle = stringResource(
                R.string.app_subtitle,
                formatDuoImeEngineStatusLabel(settings.engineBackend, engineStatus)
            )
        )

        AppLanguageCard(
            selected = settings.appLanguage,
            onSelected = onAppLanguageSelected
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

        OverlayPermissionCard(
            apiSupportsOverlay = snapshot.apiSupportsOverlay,
            hasOverlayPermission = snapshot.hasOverlayPermission,
            onRequestOverlayPermission = {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${context.packageName}")
                )
                context.startActivity(intent)
            }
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

        TypingTestCard(
            text = scratchText,
            onTextChanged = { scratchText = it }
        )

        DuoImeEngineSettingsCard(
            runtime = runtime,
            settings = settings,
            onBackendSelected = { backend -> onSettingsChanged(settings.copy(engineBackend = backend)) },
            title = stringResource(R.string.card_engine_title)
        )

        DuoImeHandwritingSettingsCard(runtime = runtime)

        DuoImeVoiceSettingsCard(
            runtime = runtime,
            settings = settings,
            onSettingsChanged = onSettingsChanged
        )

        DuoImeKeyboardPreferencesCard(
            runtime = runtime,
            settings = settings,
            onSettingsChanged = onSettingsChanged,
            options = DuoImeKeyboardPrefsCardOptions(
                title = stringResource(R.string.card_prefs_title),
                showSameScreenToggle = true,
                showDualScreenHeightRanges = true
            )
        )

        DuoImeFeedbackSettingsCard(
            settings = settings,
            onSettingsChanged = onSettingsChanged,
            title = stringResource(R.string.card_feedback_title)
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

        DuoImeBackupSettingsCard(
            runtime = runtime,
            onSettingsRestored = onBackupRestored,
            title = stringResource(R.string.card_backup_title)
        )

        PrivacyLicenseCard(isOnlineFlavor = runtime.isOnlineVoiceSupported)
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
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(text = stringResource(R.string.card_setup_title), style = MaterialTheme.typography.titleMedium)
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
            Text(
                text = stringResource(R.string.status_ime_summary, enabledText, selectedText),
                style = MaterialTheme.typography.bodySmall
            )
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
}

@Composable
private fun TypingTestCard(text: String, onTextChanged: (String) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(text = stringResource(R.string.card_scratchpad_title), style = MaterialTheme.typography.titleMedium)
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
}

@Composable
private fun AppLanguageCard(selected: AppLanguage, onSelected: (AppLanguage) -> Unit) {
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
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(text = stringResource(R.string.card_language_title), style = MaterialTheme.typography.titleMedium)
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
}

@Composable
private fun PrivacyLicenseCard(isOnlineFlavor: Boolean) {
    val flavorLabel = stringResource(
        if (isOnlineFlavor) R.string.app_flavor_online else R.string.app_flavor_offline
    )
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(text = stringResource(R.string.card_privacy_title), style = MaterialTheme.typography.titleMedium)
            Text(
                text = stringResource(R.string.privacy_version_line, BuildConfig.VERSION_NAME, flavorLabel),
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
}
