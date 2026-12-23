// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.settings

import android.content.Context
import android.content.SharedPreferences
import dev.duoime.core.layout.ExpressiveCatalog
import dev.duoime.core.layout.MAX_TRACKED_SYMBOLS
import dev.duoime.core.layout.isTrackableSymbol
import dev.duoime.core.layout.recordSymbolUsageInMap
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.core.model.Language
import dev.duoime.core.model.migrateLegacyInputMode
import dev.duoime.core.policy.DisplayPlacementPolicy
import dev.duoime.core.sketch.SketchMode
import dev.duoime.core.voice.VoiceEngineKind
import dev.duoime.core.voice.VoiceLanguageHint
import dev.duoime.core.voice.VoicePolishPreset
import dev.duoime.ui.feedback.KeyFeedbackOptions
import dev.duoime.ui.feedback.KeySoundStyle
import dev.duoime.ui.theme.DuoThemeCatalog
import dev.duoime.ui.theme.DuoThemePreset
import java.util.Locale

/**
 * Selectable IME input engine backend.
 *
 * [RIME] is the default backend backed by `:engine-rime` (`librime` + OpenCC), falling back
 * automatically to `:engine-lite` when the native library is unavailable. [LITE] selects the
 * lightweight pure-Kotlin `:engine-lite` backend directly.
 */
public enum class EngineBackend {
    RIME,
    LITE;

    public companion object {
        public fun fromNameOrDefault(raw: String?, fallback: EngineBackend = RIME): EngineBackend {
            val normalized = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return fallback
            return entries.firstOrNull { it.name.equals(normalized, ignoreCase = true) } ?: fallback
        }
    }
}

/**
 * In-app UI language selection for DuoIME Settings and standalone IME surfaces.
 */
public enum class AppLanguage(public val languageTag: String?) {
    SYSTEM(null),
    ZH_CN("zh-CN"),
    ZH_TW("zh-TW"),
    EN("en");

    /**
     * Converts this in-app language selection into a [Locale] override for
     * [dev.duoime.embed.ChromePolicy.uiLocale] / [dev.duoime.ui.i18n.ProvideDuoLocale], or `null`
     * when [SYSTEM] should inherit ambient host/OS localization.
     */
    public fun toLocale(): Locale? = languageTag?.let(Locale::forLanguageTag)

    public companion object {
        public fun fromNameOrDefault(raw: String?, fallback: AppLanguage = SYSTEM): AppLanguage {
            val normalized = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return fallback
            return entries.firstOrNull { it.name.equals(normalized, ignoreCase = true) } ?: fallback
        }
    }
}

/**
 * Ownership domain for persisted DuoIME settings when embedded inside a host application vs.
 * running as the standalone `:app` IME shell.
 *
 * - [SDK]: Owned and mutated by DuoIME runtime, keyboard, and settings SDK components (engine
 *   backend, Rime schema, typing preferences, feedback options, clipboard opt-in, and non-secret
 *   voice settings).
 * - [HOST]: Owned by the host application or standalone IME shell (visual theme preset, app UI
 *   locale, keyboard container height, and dual-screen IME placement/override policies). Embedded
 *   hosts that control their own theme, locale, or container height may override or ignore
 *   [HOST]-owned fields in their [DuoImeSettingsStore] implementation.
 */
public enum class DuoImeSettingOwnership {
    SDK,
    HOST
}

/**
 * Persisted user preferences for DuoIME stored strictly in app-private storage (`allowBackup=false`).
 * Defaults keep acoustic key sounds OFF and haptic feedback ON. Zero API keys or secrets are
 * stored here (hardware-backed Keystore manages credentials separately).
 *
 * ### Explicit Host-vs-SDK Setting Ownership
 * - **SDK-owned** ([DuoImeSettingOwnership.SDK]): [engineBackend], [includeNumberRow],
 *   [reverseFlickDirection], [chineseSwipeDownLowercaseAscii], [einkKeycapStampMs],
 *   [preferredLanguage], [chineseScheme],
 *   [chineseVariant],
 *   [preferredSketchMode], [alwaysIncognito], [hapticEnabled], [hapticStrength], [soundEnabled],
 *   [soundStyle], [soundVolume], [followSystemRingerMode], [customRimeSchemaId],
 *   [clipboardEnabled], [voiceEngineKind], [voiceLanguageHint], [voicePolishPreset],
 *   [voiceLivePreview], [voiceSilenceAutoStop], [voiceAllowLanHttp],
 *   [voiceSttBaseUrl], [voiceSttModel], [voicePolishReuseStt], [voicePolishBaseUrl],
 *   [voicePolishModel], [voicePolishCustomPrompt].
 * - **Host-owned** ([DuoImeSettingOwnership.HOST]): [themePreset], [appLanguage],
 *   [heightFraction], [swapToSameScreen], [pairedPeerDisplayId], [manualSystemImePin],
 *   [perAppInlinePackages]. Embedded hosts controlling their own UI shell should hide or project
 *   host-owned fields rather than allowing SDK UI controls to mutate them.
 */
public data class DuoImeSettings(
    public val engineBackend: EngineBackend = EngineBackend.RIME,
    public val themePreset: DuoThemePreset = DuoThemePreset.DARK,
    public val appLanguage: AppLanguage = AppLanguage.SYSTEM,
    public val includeNumberRow: Boolean = false,
    public val reverseFlickDirection: Boolean = false,
    public val preferredLanguage: Language = Language.CHINESE,
    public val chineseScheme: ChineseScheme = ChineseScheme.PINYIN_26,
    public val chineseVariant: ChineseVariant = ChineseVariant.SIMPLIFIED,
    public val preferredSketchMode: SketchMode = SketchMode.HANDWRITING,
    public val alwaysIncognito: Boolean = false,
    public val heightFraction: Float = DisplayPlacementPolicy.DEFAULT_HEIGHT_FRACTION,
    public val swapToSameScreen: Boolean = false,
    public val pairedPeerDisplayId: Int? = null,
    public val manualSystemImePin: Boolean = false,
    public val perAppInlinePackages: Set<String> = emptySet(),
    public val hapticEnabled: Boolean = true,
    public val hapticStrength: Int = KeyFeedbackOptions.DEFAULT_HAPTIC_STRENGTH,
    public val soundEnabled: Boolean = false,
    public val soundStyle: KeySoundStyle = KeySoundStyle.MECHANICAL,
    public val soundVolume: Float = KeyFeedbackOptions.DEFAULT_SOUND_VOLUME,
    public val followSystemRingerMode: Boolean = false,
    public val customRimeSchemaId: String? = null,
    public val clipboardEnabled: Boolean = true,
    public val voiceEngineKind: VoiceEngineKind = VoiceEngineKind.OFFLINE,
    public val voiceLanguageHint: VoiceLanguageHint = VoiceLanguageHint.AUTO,
    public val voicePolishPreset: VoicePolishPreset = VoicePolishPreset.OFF,
    public val voiceLivePreview: Boolean = true,
    public val voiceSilenceAutoStop: Boolean = true,
    public val voiceAllowLanHttp: Boolean = false,
    public val voiceSttBaseUrl: String = "",
    public val voiceSttModel: String = "",
    public val voicePolishReuseStt: Boolean = true,
    public val voicePolishBaseUrl: String = "",
    public val voicePolishModel: String = "",
    public val voicePolishCustomPrompt: String = "",
    public val chineseSwipeDownLowercaseAscii: Boolean = false,
    public val einkKeycapStampMs: Long = KeyboardPrefs.DEFAULT_EINK_KEYCAP_STAMP_MS,
    public val showHostAccessoryBar: Boolean = true,
    public val postureSchemes: Map<String, ChineseScheme> = emptyMap(),
    public val symbolUsageCounts: Map<String, Int> = emptyMap(),
    public val recentEmojis: List<String> = emptyList(),
    public val recentKaomoji: List<String> = emptyList(),
    public val rimeSyncTreeUri: String? = null,
    public val rimeSyncFolderLabel: String? = null,
    public val rimeSyncAutoEnabled: Boolean = true,
    public val rimeSyncInstallationId: String? = null,
    public val rimeLastSyncEpochMs: Long = 0L,
    public val themeFollowMode: DuoThemeFollowMode = DuoThemeFollowMode.MANUAL,
    public val selectedSkinId: String = "",
    public val darkSkinId: String = DuoThemeCatalog.SKIN_MIDNIGHT,
    public val lightSkinId: String = DuoThemeCatalog.SKIN_PARCHMENT,
    public val allowHostThemeOverride: Boolean = true,
    public val perAppSkinIds: Map<String, String> = emptyMap(),
    public val recentHostPackages: List<String> = emptyList()
) {
    public val darkTheme: Boolean
        get() = themePreset == DuoThemePreset.DARK

    /**
     * Resolves the active manual skin ID, migrating legacy installs (where [selectedSkinId] is
     * blank) cleanly from [themePreset].
     */
    public fun effectiveManualSkinId(): String =
        DuoThemeCatalog.skinById(selectedSkinId)?.id ?: DuoThemeCatalog.defaultSkinIdForPreset(themePreset)

    public fun toKeyboardPrefs(): KeyboardPrefs = KeyboardPrefs(
        language = preferredLanguage,
        chineseScheme = chineseScheme,
        variant = chineseVariant,
        includeNumberRow = includeNumberRow,
        incognito = alwaysIncognito,
        reverseFlickDirection = reverseFlickDirection,
        preferredSketchMode = preferredSketchMode,
        chineseSwipeDownLowercaseAscii = chineseSwipeDownLowercaseAscii,
        einkKeycapStampMs = KeyboardPrefs.clampEinkKeycapStampMs(einkKeycapStampMs),
        showHostAccessoryBar = showHostAccessoryBar
    )

    public fun withKeyboardPrefs(keyboardPrefs: KeyboardPrefs): DuoImeSettings = copy(
        preferredLanguage = keyboardPrefs.language,
        chineseScheme = keyboardPrefs.chineseScheme,
        chineseVariant = keyboardPrefs.variant,
        includeNumberRow = keyboardPrefs.includeNumberRow,
        alwaysIncognito = keyboardPrefs.incognito,
        reverseFlickDirection = keyboardPrefs.reverseFlickDirection,
        preferredSketchMode = keyboardPrefs.preferredSketchMode,
        chineseSwipeDownLowercaseAscii = keyboardPrefs.chineseSwipeDownLowercaseAscii,
        einkKeycapStampMs = KeyboardPrefs.clampEinkKeycapStampMs(keyboardPrefs.einkKeycapStampMs),
        showHostAccessoryBar = keyboardPrefs.showHostAccessoryBar
    )

    public fun toFeedbackOptions(): KeyFeedbackOptions = KeyFeedbackOptions(
        hapticEnabled = hapticEnabled,
        hapticStrength = KeyFeedbackOptions.clampHapticStrength(hapticStrength),
        soundEnabled = soundEnabled,
        soundVolume = KeyFeedbackOptions.clampSoundVolume(soundVolume),
        soundStyle = soundStyle,
        followSystemRingerMode = followSystemRingerMode
    )
}

/**
 * Pluggable persistence contract for [DuoImeSettings].
 *
 * ### Host-vs-SDK Ownership & Concurrent Write Rules
 * 1. **SDK vs Host fields**: See [DuoImeSettings] and [DuoImeSettingOwnership]. Hosts that own
 *    theme, locale, height, or window placement may project fixed values on [load] and preserve
 *    their host-managed fields on [save] without duplicating SDK settings logic.
 * 2. **Live IME vs Settings UI concurrency**: Live keyboard, Rime, and voice panels mutate
 *    [DuoImeSettings.preferredLanguage], [DuoImeSettings.chineseScheme],
 *    [DuoImeSettings.chineseVariant], [DuoImeSettings.preferredSketchMode],
 *    [DuoImeSettings.customRimeSchemaId], [DuoImeSettings.voiceEngineKind],
 *    [DuoImeSettings.voiceLanguageHint], and [DuoImeSettings.voicePolishPreset] via
 *    [updateKeyboardPrefs], [updateRimeSchemaSelection], and [updateVoiceQuickSelection]. Settings
 *    screens MUST write via [saveGeneralSettingsPreservingKeyboardPrefs] so stale UI snapshots
 *    never clobber live IME state.
 * 3. **Zero secrets**: Implementations MUST NOT store API keys or credentials; only non-secret
 *    endpoint URLs, model names, and user preferences belong in this store.
 */
public interface DuoImeSettingsStore {
    public fun load(): DuoImeSettings

    public fun save(settings: DuoImeSettings)

    /**
     * Observes persisted preference updates across components in the same process.
     * Callers MUST close the returned [AutoCloseable] handle when done.
     */
    public fun observe(onChanged: (DuoImeSettings) -> Unit): AutoCloseable

    public fun updateKeyboardPrefs(keyboardPrefs: KeyboardPrefs): DuoImeSettings {
        val current = load()
        val updated = current.withKeyboardPrefs(keyboardPrefs)
        if (updated == current) return current
        save(updated)
        return updated
    }

    /**
     * Persists general settings edited from a Settings screen while preserving live keyboard
     * language, Chinese scheme, variant, sketch mode, custom Rime schema, and voice quick
     * selections written concurrently by the IME or voice panel.
     */
    public fun saveGeneralSettingsPreservingKeyboardPrefs(updated: DuoImeSettings): DuoImeSettings {
        val live = load()
        val merged = updated.copy(
            preferredLanguage = live.preferredLanguage,
            chineseScheme = live.chineseScheme,
            chineseVariant = live.chineseVariant,
            preferredSketchMode = live.preferredSketchMode,
            customRimeSchemaId = live.customRimeSchemaId,
            voiceEngineKind = live.voiceEngineKind,
            voiceLanguageHint = live.voiceLanguageHint,
            voicePolishPreset = live.voicePolishPreset,
            postureSchemes = live.postureSchemes,
            symbolUsageCounts = live.symbolUsageCounts,
            recentEmojis = live.recentEmojis,
            recentKaomoji = live.recentKaomoji,
            showHostAccessoryBar = live.showHostAccessoryBar,
            rimeSyncTreeUri = live.rimeSyncTreeUri,
            rimeSyncFolderLabel = live.rimeSyncFolderLabel,
            rimeSyncAutoEnabled = live.rimeSyncAutoEnabled,
            rimeSyncInstallationId = live.rimeSyncInstallationId,
            rimeLastSyncEpochMs = live.rimeLastSyncEpochMs,
            recentHostPackages = live.recentHostPackages
        )
        save(merged)
        return merged
    }

    /**
     * Records a foreground host app package into bounded MRU storage so DuoIME Settings can offer
     * quick per-app theme overrides without manual package-name typing.
     */
    public fun recordRecentHostPackage(packageName: String): DuoImeSettings {
        val current = load()
        val updatedRecent = putRecentHostPackage(current.recentHostPackages, packageName)
        if (updatedRecent == current.recentHostPackages) return current
        val updated = current.copy(recentHostPackages = updatedRecent)
        save(updated)
        return updated
    }

    public fun updateRimeSyncConfig(
        treeUri: String?,
        folderLabel: String?,
        installationId: String?,
        autoEnabled: Boolean? = null
    ): DuoImeSettings {
        val current = load()
        val updated = current.copy(
            rimeSyncTreeUri = treeUri?.trim()?.takeIf { it.isNotEmpty() },
            rimeSyncFolderLabel = folderLabel?.trim()?.takeIf { it.isNotEmpty() },
            rimeSyncInstallationId = installationId?.trim()?.takeIf { it.isNotEmpty() } ?: current.rimeSyncInstallationId,
            rimeSyncAutoEnabled = autoEnabled ?: current.rimeSyncAutoEnabled
        )
        if (updated == current) return current
        save(updated)
        return updated
    }

    public fun updateRimeSyncAutoEnabled(enabled: Boolean): DuoImeSettings {
        val current = load()
        if (current.rimeSyncAutoEnabled == enabled) return current
        val updated = current.copy(rimeSyncAutoEnabled = enabled)
        save(updated)
        return updated
    }

    public fun recordRimeSyncTimestamp(epochMs: Long): DuoImeSettings {
        val clean = epochMs.coerceAtLeast(0L)
        val current = load()
        if (current.rimeLastSyncEpochMs == clean) return current
        val updated = current.copy(rimeLastSyncEpochMs = clean)
        save(updated)
        return updated
    }

    /**
     * Records a committed punctuation/symbol into bounded frequency storage without mutating
     * [KeyboardPrefs] or triggering preference echo loops.
     */
    public fun recordSymbolUsage(symbol: String): DuoImeSettings {
        val current = load()
        val updatedCounts = recordSymbolUsageInMap(current.symbolUsageCounts, symbol)
        if (updatedCounts.entries.toList() == current.symbolUsageCounts.entries.toList()) return current
        val updated = current.copy(symbolUsageCounts = updatedCounts)
        save(updated)
        return updated
    }

    /**
     * Records a committed emoji into bounded MRU storage without mutating [KeyboardPrefs] or
     * polluting the T9 dynamic punctuation rail.
     */
    public fun recordEmojiUsage(emoji: String): DuoImeSettings {
        val current = load()
        val updatedRecents = ExpressiveCatalog.recordRecentExpressive(
            current.recentEmojis,
            emoji,
            ExpressiveCatalog.MAX_RECENT_EMOJIS,
            ExpressiveCatalog::isKnownEmoji
        )
        if (updatedRecents == current.recentEmojis) return current
        val updated = current.copy(recentEmojis = updatedRecents)
        save(updated)
        return updated
    }

    /**
     * Records a committed kaomoji into bounded MRU storage without mutating [KeyboardPrefs] or
     * polluting the T9 dynamic punctuation rail.
     */
    public fun recordKaomojiUsage(kaomoji: String): DuoImeSettings {
        val current = load()
        val updatedRecents = ExpressiveCatalog.recordRecentExpressive(
            current.recentKaomoji,
            kaomoji,
            ExpressiveCatalog.MAX_RECENT_KAOMOJI,
            ExpressiveCatalog::isKnownKaomoji
        )
        if (updatedRecents == current.recentKaomoji) return current
        val updated = current.copy(recentKaomoji = updatedRecents)
        save(updated)
        return updated
    }

    /**
     * Persists a remembered [ChineseScheme] for host [postureKey] (capped at
     * [SharedPreferencesDuoImeSettingsStore.MAX_POSTURE_SCHEMES] entries) without modifying global
     * [DuoImeSettings.chineseScheme].
     */
    public fun updatePostureScheme(postureKey: String, scheme: ChineseScheme): DuoImeSettings {
        val current = load()
        val updatedSchemes = putPostureScheme(current.postureSchemes, postureKey, scheme)
        if (updatedSchemes.entries.toList() == current.postureSchemes.entries.toList()) return current
        val updated = current.copy(postureSchemes = updatedSchemes)
        save(updated)
        return updated
    }

    public fun updateVoiceQuickSelection(
        engineKind: VoiceEngineKind? = null,
        languageHint: VoiceLanguageHint? = null,
        polishPreset: VoicePolishPreset? = null
    ): DuoImeSettings {
        val current = load()
        val updated = current.copy(
            voiceEngineKind = engineKind ?: current.voiceEngineKind,
            voiceLanguageHint = languageHint ?: current.voiceLanguageHint,
            voicePolishPreset = polishPreset ?: current.voicePolishPreset
        )
        if (updated == current) return current
        save(updated)
        return updated
    }

    /**
     * Persists the user's selected Rime schema. Built-in starter schemas clear
     * [DuoImeSettings.customRimeSchemaId] and activate their matching [ChineseScheme]; custom
     * schemas set `customRimeSchemaId` and force `Language.CHINESE` + `ChineseScheme.PINYIN_26`
     * so `XIAOHE_SHUANGPIN` or `ENGLISH` cannot shadow the custom schema. Passing `null` clears
     * `customRimeSchemaId`.
     */
    public fun updateRimeSchemaSelection(schemaId: String?): DuoImeSettings {
        val current = load()
        val updated = resolveRimeSchemaSelectionUpdate(current, schemaId)
        if (updated == current) return current
        save(updated)
        return updated
    }

    public fun updateHeightFraction(fraction: Float): DuoImeSettings {
        val updated = load().copy(heightFraction = DisplayPlacementPolicy.clampHeightFraction(fraction))
        save(updated)
        return updated
    }

    public fun toggleSwapToSameScreen(): DuoImeSettings {
        val current = load()
        val updated = current.copy(swapToSameScreen = !current.swapToSameScreen)
        save(updated)
        return updated
    }

    public fun toggleHapticEnabled(): DuoImeSettings {
        val current = load()
        val updated = current.copy(hapticEnabled = !current.hapticEnabled)
        save(updated)
        return updated
    }

    public fun toggleSoundEnabled(): DuoImeSettings {
        val current = load()
        val updated = current.copy(soundEnabled = !current.soundEnabled)
        save(updated)
        return updated
    }
}

/**
 * Default Android [SharedPreferences]-backed [DuoImeSettingsStore], defaulting to the
 * `"duoime_settings"` private preferences file so standalone and embedded upgrades retain user
 * preferences seamlessly.
 */
public class SharedPreferencesDuoImeSettingsStore(
    private val prefs: SharedPreferences
) : DuoImeSettingsStore {

    public constructor(
        context: Context,
        prefsName: String = DEFAULT_PREFS_NAME
    ) : this(
        (context.applicationContext ?: context).getSharedPreferences(prefsName, Context.MODE_PRIVATE)
    )

    public override fun load(): DuoImeSettings {
        val rawPeerId = prefs.getInt(KEY_PAIRED_PEER_DISPLAY_ID, NO_PAIRED_DISPLAY)
        val packages = prefs.getStringSet(KEY_PER_APP_INLINE_PACKAGES, emptySet())
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            .orEmpty()
        val alwaysIncognito = prefs.getBoolean(KEY_ALWAYS_INCOGNITO, false)
        val reverseFlickDirection = prefs.getBoolean(KEY_REVERSE_FLICK_DIRECTION, false)
        val chineseSwipeDownLowercaseAscii =
            prefs.getBoolean(KEY_CHINESE_SWIPE_DOWN_LOWERCASE_ASCII, false)
        val einkKeycapStampMs = KeyboardPrefs.clampEinkKeycapStampMs(
            prefs.getLong(KEY_EINK_KEYCAP_STAMP_MS, KeyboardPrefs.DEFAULT_EINK_KEYCAP_STAMP_MS)
        )
        val showHostAccessoryBar = prefs.getBoolean(KEY_SHOW_HOST_ACCESSORY_BAR, true)
        val keyboardPrefs = resolvePersistedKeyboardPrefs(
            rawLanguage = prefs.getString(KEY_PREFERRED_LANGUAGE, null),
            rawScheme = prefs.getString(KEY_CHINESE_SCHEME, null),
            rawVariant = prefs.getString(KEY_CHINESE_VARIANT, null),
            rawLegacyInputMode = prefs.getString(KEY_LEGACY_INPUT_MODE, null),
            includeNumberRow = prefs.getBoolean(KEY_NUMBER_ROW, false),
            rawSketchMode = prefs.getString(KEY_PREFERRED_SKETCH_MODE, null)
        ).copy(
            incognito = alwaysIncognito,
            reverseFlickDirection = reverseFlickDirection,
            chineseSwipeDownLowercaseAscii = chineseSwipeDownLowercaseAscii,
            einkKeycapStampMs = einkKeycapStampMs,
            showHostAccessoryBar = showHostAccessoryBar
        )
        val themePreset = resolvePersistedThemePreset(
            rawThemePreset = prefs.getString(KEY_THEME_PRESET, null),
            legacyDarkTheme = prefs.getBoolean(KEY_DARK_THEME, true)
        )
        val appLanguage = AppLanguage.fromNameOrDefault(prefs.getString(KEY_APP_LANGUAGE, null))
        val engineBackend = EngineBackend.fromNameOrDefault(prefs.getString(KEY_ENGINE_BACKEND, null))
        val customRimeSchemaId = prefs.getString(KEY_CUSTOM_RIME_SCHEMA_ID, null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        return DuoImeSettings(
            engineBackend = engineBackend,
            themePreset = themePreset,
            appLanguage = appLanguage,
            includeNumberRow = keyboardPrefs.includeNumberRow,
            reverseFlickDirection = keyboardPrefs.reverseFlickDirection,
            preferredLanguage = keyboardPrefs.language,
            chineseScheme = keyboardPrefs.chineseScheme,
            chineseVariant = keyboardPrefs.variant,
            preferredSketchMode = keyboardPrefs.preferredSketchMode,
            alwaysIncognito = keyboardPrefs.incognito,
            heightFraction = DisplayPlacementPolicy.clampHeightFraction(
                prefs.getFloat(KEY_HEIGHT_FRACTION, DisplayPlacementPolicy.DEFAULT_HEIGHT_FRACTION)
            ),
            swapToSameScreen = prefs.getBoolean(KEY_SWAP_TO_SAME_SCREEN, false),
            pairedPeerDisplayId = rawPeerId.takeIf { it != NO_PAIRED_DISPLAY },
            manualSystemImePin = prefs.getBoolean(KEY_MANUAL_SYSTEM_IME_PIN, false),
            perAppInlinePackages = packages,
            hapticEnabled = prefs.getBoolean(KEY_HAPTIC_ENABLED, true),
            hapticStrength = KeyFeedbackOptions.clampHapticStrength(
                prefs.getInt(KEY_HAPTIC_STRENGTH, KeyFeedbackOptions.DEFAULT_HAPTIC_STRENGTH)
            ),
            soundEnabled = prefs.getBoolean(KEY_SOUND_ENABLED, false),
            soundStyle = KeySoundStyle.fromNameOrDefault(prefs.getString(KEY_SOUND_STYLE, null)),
            soundVolume = KeyFeedbackOptions.clampSoundVolume(
                prefs.getFloat(KEY_SOUND_VOLUME, KeyFeedbackOptions.DEFAULT_SOUND_VOLUME)
            ),
            followSystemRingerMode = prefs.getBoolean(KEY_FOLLOW_SYSTEM_RINGER_MODE, false),
            customRimeSchemaId = customRimeSchemaId,
            clipboardEnabled = prefs.getBoolean(KEY_CLIPBOARD_ENABLED, true),
            voiceEngineKind = parseEnumOrNull<VoiceEngineKind>(prefs.getString(KEY_VOICE_ENGINE_KIND, null))
                ?: VoiceEngineKind.OFFLINE,
            voiceLanguageHint = parseEnumOrNull<VoiceLanguageHint>(prefs.getString(KEY_VOICE_LANGUAGE_HINT, null))
                ?: VoiceLanguageHint.AUTO,
            voicePolishPreset = parseEnumOrNull<VoicePolishPreset>(prefs.getString(KEY_VOICE_POLISH_PRESET, null))
                ?: VoicePolishPreset.OFF,
            voiceLivePreview = prefs.getBoolean(KEY_VOICE_LIVE_PREVIEW, true),
            voiceSilenceAutoStop = prefs.getBoolean(KEY_VOICE_SILENCE_AUTO_STOP, true),
            voiceAllowLanHttp = prefs.getBoolean(KEY_VOICE_ALLOW_LAN_HTTP, false),
            voiceSttBaseUrl = prefs.getString(KEY_VOICE_STT_BASE_URL, null)?.trim().orEmpty(),
            voiceSttModel = prefs.getString(KEY_VOICE_STT_MODEL, null)?.trim().orEmpty(),
            voicePolishReuseStt = prefs.getBoolean(KEY_VOICE_POLISH_REUSE_STT, true),
            voicePolishBaseUrl = prefs.getString(KEY_VOICE_POLISH_BASE_URL, null)?.trim().orEmpty(),
            voicePolishModel = prefs.getString(KEY_VOICE_POLISH_MODEL, null)?.trim().orEmpty(),
            voicePolishCustomPrompt = prefs.getString(KEY_VOICE_POLISH_CUSTOM_PROMPT, null).orEmpty(),
            chineseSwipeDownLowercaseAscii = keyboardPrefs.chineseSwipeDownLowercaseAscii,
            einkKeycapStampMs = keyboardPrefs.einkKeycapStampMs,
            showHostAccessoryBar = keyboardPrefs.showHostAccessoryBar,
            postureSchemes = decodePostureSchemes(prefs.getString(KEY_POSTURE_SCHEMES, null)),
            symbolUsageCounts = decodeSymbolUsageCounts(prefs.getString(KEY_SYMBOL_USAGE_COUNTS, null)),
            recentEmojis = ExpressiveRecentsCodec.decode(
                prefs.getString(KEY_RECENT_EMOJIS, null),
                ExpressiveCatalog.MAX_RECENT_EMOJIS,
                ExpressiveCatalog::isKnownEmoji
            ),
            recentKaomoji = ExpressiveRecentsCodec.decode(
                prefs.getString(KEY_RECENT_KAOMOJI, null),
                ExpressiveCatalog.MAX_RECENT_KAOMOJI,
                ExpressiveCatalog::isKnownKaomoji
            ),
            rimeSyncTreeUri = prefs.getString(KEY_RIME_SYNC_TREE_URI, null)?.trim()?.takeIf { it.isNotEmpty() },
            rimeSyncFolderLabel = prefs.getString(KEY_RIME_SYNC_FOLDER_LABEL, null)?.trim()?.takeIf { it.isNotEmpty() },
            rimeSyncAutoEnabled = prefs.getBoolean(KEY_RIME_SYNC_AUTO_ENABLED, true),
            rimeSyncInstallationId = prefs.getString(KEY_RIME_SYNC_INSTALLATION_ID, null)
                ?.trim()
                ?.takeIf { it.isNotEmpty() },
            rimeLastSyncEpochMs = prefs.getLong(KEY_RIME_LAST_SYNC_EPOCH_MS, 0L).coerceAtLeast(0L),
            themeFollowMode = DuoThemeFollowMode.fromNameOrDefault(prefs.getString(KEY_THEME_FOLLOW_MODE, null)),
            selectedSkinId = DuoThemeCatalog.skinById(prefs.getString(KEY_THEME_SKIN_ID, null))?.id.orEmpty(),
            darkSkinId = DuoThemeCatalog.skinById(prefs.getString(KEY_THEME_DARK_SKIN_ID, null))?.id
                ?: DuoThemeCatalog.SKIN_MIDNIGHT,
            lightSkinId = DuoThemeCatalog.skinById(prefs.getString(KEY_THEME_LIGHT_SKIN_ID, null))?.id
                ?: DuoThemeCatalog.SKIN_PARCHMENT,
            allowHostThemeOverride = prefs.getBoolean(KEY_ALLOW_HOST_THEME_OVERRIDE, true),
            perAppSkinIds = decodePerAppSkinIds(prefs.getString(KEY_PER_APP_SKIN_IDS, null)),
            recentHostPackages = decodeRecentHostPackages(prefs.getString(KEY_RECENT_HOST_PACKAGES, null))
        )
    }

    public override fun save(settings: DuoImeSettings) {
        val sanitizedPackages = settings.perAppInlinePackages
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        val sanitizedCustomSchema = settings.customRimeSchemaId?.trim()?.takeIf { it.isNotEmpty() }
        val encodedPostureSchemes = encodePostureSchemes(settings.postureSchemes)
        val encodedSymbolCounts = encodeSymbolUsageCounts(settings.symbolUsageCounts)
        val encodedPerAppSkins = encodePerAppSkinIds(settings.perAppSkinIds)
        val encodedRecentHosts = encodeRecentHostPackages(settings.recentHostPackages)
        val sanitizedSkinId = DuoThemeCatalog.skinById(settings.selectedSkinId)?.id.orEmpty()
        val sanitizedDarkSkinId = DuoThemeCatalog.skinById(settings.darkSkinId)?.id
            ?: DuoThemeCatalog.SKIN_MIDNIGHT
        val sanitizedLightSkinId = DuoThemeCatalog.skinById(settings.lightSkinId)?.id
            ?: DuoThemeCatalog.SKIN_PARCHMENT
        val editor = prefs.edit()
            .putString(KEY_ENGINE_BACKEND, settings.engineBackend.name)
            .putString(KEY_THEME_PRESET, settings.themePreset.name)
            .putString(KEY_THEME_FOLLOW_MODE, settings.themeFollowMode.name)
            .putString(KEY_THEME_SKIN_ID, sanitizedSkinId)
            .putString(KEY_THEME_DARK_SKIN_ID, sanitizedDarkSkinId)
            .putString(KEY_THEME_LIGHT_SKIN_ID, sanitizedLightSkinId)
            .putBoolean(KEY_ALLOW_HOST_THEME_OVERRIDE, settings.allowHostThemeOverride)
            .putString(KEY_APP_LANGUAGE, settings.appLanguage.name)
            .putBoolean(KEY_DARK_THEME, settings.darkTheme)
            .putBoolean(KEY_NUMBER_ROW, settings.includeNumberRow)
            .putBoolean(KEY_REVERSE_FLICK_DIRECTION, settings.reverseFlickDirection)
            .putBoolean(KEY_CHINESE_SWIPE_DOWN_LOWERCASE_ASCII, settings.chineseSwipeDownLowercaseAscii)
            .putLong(KEY_EINK_KEYCAP_STAMP_MS, KeyboardPrefs.clampEinkKeycapStampMs(settings.einkKeycapStampMs))
            .putBoolean(KEY_SHOW_HOST_ACCESSORY_BAR, settings.showHostAccessoryBar)
            .putString(KEY_PREFERRED_LANGUAGE, settings.preferredLanguage.name)
            .putString(KEY_CHINESE_SCHEME, settings.chineseScheme.name)
            .putString(KEY_CHINESE_VARIANT, settings.chineseVariant.name)
            .putString(KEY_PREFERRED_SKETCH_MODE, settings.preferredSketchMode.name)
            .remove(KEY_LEGACY_INPUT_MODE)
            .putBoolean(KEY_ALWAYS_INCOGNITO, settings.alwaysIncognito)
            .putFloat(KEY_HEIGHT_FRACTION, DisplayPlacementPolicy.clampHeightFraction(settings.heightFraction))
            .putBoolean(KEY_SWAP_TO_SAME_SCREEN, settings.swapToSameScreen)
            .putInt(KEY_PAIRED_PEER_DISPLAY_ID, settings.pairedPeerDisplayId ?: NO_PAIRED_DISPLAY)
            .putBoolean(KEY_MANUAL_SYSTEM_IME_PIN, settings.manualSystemImePin)
            .putStringSet(KEY_PER_APP_INLINE_PACKAGES, sanitizedPackages)
            .putBoolean(KEY_HAPTIC_ENABLED, settings.hapticEnabled)
            .putInt(KEY_HAPTIC_STRENGTH, KeyFeedbackOptions.clampHapticStrength(settings.hapticStrength))
            .putBoolean(KEY_SOUND_ENABLED, settings.soundEnabled)
            .putString(KEY_SOUND_STYLE, settings.soundStyle.name)
            .putFloat(KEY_SOUND_VOLUME, KeyFeedbackOptions.clampSoundVolume(settings.soundVolume))
            .putBoolean(KEY_FOLLOW_SYSTEM_RINGER_MODE, settings.followSystemRingerMode)
            .putBoolean(KEY_CLIPBOARD_ENABLED, settings.clipboardEnabled)
            .putString(KEY_VOICE_ENGINE_KIND, settings.voiceEngineKind.name)
            .putString(KEY_VOICE_LANGUAGE_HINT, settings.voiceLanguageHint.name)
            .putString(KEY_VOICE_POLISH_PRESET, settings.voicePolishPreset.name)
            .putBoolean(KEY_VOICE_LIVE_PREVIEW, settings.voiceLivePreview)
            .putBoolean(KEY_VOICE_SILENCE_AUTO_STOP, settings.voiceSilenceAutoStop)
            .putBoolean(KEY_VOICE_ALLOW_LAN_HTTP, settings.voiceAllowLanHttp)
            .putString(KEY_VOICE_STT_BASE_URL, settings.voiceSttBaseUrl.trim())
            .putString(KEY_VOICE_STT_MODEL, settings.voiceSttModel.trim())
            .putBoolean(KEY_VOICE_POLISH_REUSE_STT, settings.voicePolishReuseStt)
            .putString(KEY_VOICE_POLISH_BASE_URL, settings.voicePolishBaseUrl.trim())
            .putString(KEY_VOICE_POLISH_MODEL, settings.voicePolishModel.trim())
            .putString(KEY_VOICE_POLISH_CUSTOM_PROMPT, settings.voicePolishCustomPrompt)
            .putBoolean(KEY_RIME_SYNC_AUTO_ENABLED, settings.rimeSyncAutoEnabled)
            .putLong(KEY_RIME_LAST_SYNC_EPOCH_MS, settings.rimeLastSyncEpochMs.coerceAtLeast(0L))
        val sanitizedSyncUri = settings.rimeSyncTreeUri?.trim()?.takeIf { it.isNotEmpty() }
        val sanitizedSyncLabel = settings.rimeSyncFolderLabel?.trim()?.takeIf { it.isNotEmpty() }
        val sanitizedSyncInstallId = settings.rimeSyncInstallationId?.trim()?.takeIf { it.isNotEmpty() }
        val encodedRecentEmojis = ExpressiveRecentsCodec.encode(
            settings.recentEmojis,
            ExpressiveCatalog.MAX_RECENT_EMOJIS,
            ExpressiveCatalog::isKnownEmoji
        )
        val encodedRecentKaomoji = ExpressiveRecentsCodec.encode(
            settings.recentKaomoji,
            ExpressiveCatalog.MAX_RECENT_KAOMOJI,
            ExpressiveCatalog::isKnownKaomoji
        )
        putOrRemoveString(editor, KEY_RIME_SYNC_TREE_URI, sanitizedSyncUri)
        putOrRemoveString(editor, KEY_RIME_SYNC_FOLDER_LABEL, sanitizedSyncLabel)
        putOrRemoveString(editor, KEY_RIME_SYNC_INSTALLATION_ID, sanitizedSyncInstallId)
        putOrRemoveString(editor, KEY_CUSTOM_RIME_SCHEMA_ID, sanitizedCustomSchema)
        putOrRemoveString(editor, KEY_POSTURE_SCHEMES, encodedPostureSchemes)
        putOrRemoveString(editor, KEY_SYMBOL_USAGE_COUNTS, encodedSymbolCounts)
        putOrRemoveString(editor, KEY_RECENT_EMOJIS, encodedRecentEmojis)
        putOrRemoveString(editor, KEY_RECENT_KAOMOJI, encodedRecentKaomoji)
        putOrRemoveString(editor, KEY_PER_APP_SKIN_IDS, encodedPerAppSkins)
        putOrRemoveString(editor, KEY_RECENT_HOST_PACKAGES, encodedRecentHosts)
        editor.apply()
    }

    private fun putOrRemoveString(editor: SharedPreferences.Editor, key: String, value: String?) {
        if (value == null) editor.remove(key) else editor.putString(key, value)
    }

    public override fun updateKeyboardPrefs(keyboardPrefs: KeyboardPrefs): DuoImeSettings {
        val current = load()
        val updated = current.withKeyboardPrefs(keyboardPrefs)
        if (updated == current && !prefs.contains(KEY_LEGACY_INPUT_MODE)) {
            return current
        }
        save(updated)
        return updated
    }

    /**
     * Retains the underlying [SharedPreferences.OnSharedPreferenceChangeListener] strongly inside
     * the returned [AutoCloseable] handle so Android's internal `WeakHashMap` cannot GC it early.
     */
    public override fun observe(onChanged: (DuoImeSettings) -> Unit): AutoCloseable {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            onChanged(load())
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return AutoCloseable {
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }

    public companion object {
        public const val DEFAULT_PREFS_NAME: String = "duoime_settings"
        public const val KEY_ENGINE_BACKEND: String = "engine_backend"
        public const val KEY_THEME_PRESET: String = "theme_preset"
        public const val KEY_THEME_FOLLOW_MODE: String = "theme_follow_mode"
        public const val KEY_THEME_SKIN_ID: String = "theme_skin_id"
        public const val KEY_THEME_DARK_SKIN_ID: String = "theme_dark_skin_id"
        public const val KEY_THEME_LIGHT_SKIN_ID: String = "theme_light_skin_id"
        public const val KEY_ALLOW_HOST_THEME_OVERRIDE: String = "allow_host_theme_override"
        public const val KEY_PER_APP_SKIN_IDS: String = "per_app_skin_ids"
        public const val KEY_RECENT_HOST_PACKAGES: String = "recent_host_packages"
        public const val MAX_PER_APP_SKINS: Int = 32
        public const val MAX_RECENT_HOST_PACKAGES: Int = 12
        public const val KEY_APP_LANGUAGE: String = "app_language"
        public const val KEY_DARK_THEME: String = "dark_theme"
        public const val KEY_NUMBER_ROW: String = "include_number_row"
        public const val KEY_REVERSE_FLICK_DIRECTION: String = "reverse_flick_direction"
        public const val KEY_SHOW_HOST_ACCESSORY_BAR: String = "show_host_accessory_bar"
        public const val KEY_RIME_SYNC_TREE_URI: String = "rime_sync_tree_uri"
        public const val KEY_RIME_SYNC_FOLDER_LABEL: String = "rime_sync_folder_label"
        public const val KEY_RIME_SYNC_AUTO_ENABLED: String = "rime_sync_auto_enabled"
        public const val KEY_RIME_SYNC_INSTALLATION_ID: String = "rime_sync_installation_id"
        public const val KEY_RIME_LAST_SYNC_EPOCH_MS: String = "rime_last_sync_epoch_ms"
        public const val KEY_CHINESE_SWIPE_DOWN_LOWERCASE_ASCII: String = "chinese_swipe_down_lowercase_ascii"
        public const val KEY_EINK_KEYCAP_STAMP_MS: String = "eink_stamp_ms"
        public const val KEY_PREFERRED_LANGUAGE: String = "preferred_language"
        public const val KEY_CHINESE_SCHEME: String = "chinese_scheme"
        public const val KEY_CHINESE_VARIANT: String = "chinese_variant"
        public const val KEY_PREFERRED_SKETCH_MODE: String = "preferred_sketch_mode"
        public const val KEY_LEGACY_INPUT_MODE: String = "input_mode"
        public const val KEY_ALWAYS_INCOGNITO: String = "always_incognito"
        public const val KEY_HEIGHT_FRACTION: String = "height_fraction"
        public const val KEY_SWAP_TO_SAME_SCREEN: String = "swap_to_same_screen"
        public const val KEY_PAIRED_PEER_DISPLAY_ID: String = "paired_peer_display_id"
        public const val KEY_MANUAL_SYSTEM_IME_PIN: String = "manual_system_ime_pin"
        public const val KEY_PER_APP_INLINE_PACKAGES: String = "per_app_inline_packages"
        public const val KEY_HAPTIC_ENABLED: String = "haptic_enabled"
        public const val KEY_HAPTIC_STRENGTH: String = "haptic_strength"
        public const val KEY_SOUND_ENABLED: String = "sound_enabled"
        public const val KEY_SOUND_STYLE: String = "sound_style"
        public const val KEY_SOUND_VOLUME: String = "sound_volume"
        public const val KEY_FOLLOW_SYSTEM_RINGER_MODE: String = "follow_system_ringer_mode"
        public const val KEY_CUSTOM_RIME_SCHEMA_ID: String = "custom_rime_schema_id"
        public const val KEY_CLIPBOARD_ENABLED: String = "clipboard_enabled"
        public const val KEY_VOICE_ENGINE_KIND: String = "voice_engine_kind"
        public const val KEY_VOICE_LANGUAGE_HINT: String = "voice_language_hint"
        public const val KEY_VOICE_POLISH_PRESET: String = "voice_polish_preset"
        public const val KEY_VOICE_LIVE_PREVIEW: String = "voice_live_preview"
        public const val KEY_VOICE_SILENCE_AUTO_STOP: String = "voice_silence_auto_stop"
        public const val KEY_VOICE_ALLOW_LAN_HTTP: String = "voice_allow_lan_http"
        public const val KEY_VOICE_STT_BASE_URL: String = "voice_stt_base_url"
        public const val KEY_VOICE_STT_MODEL: String = "voice_stt_model"
        public const val KEY_VOICE_POLISH_REUSE_STT: String = "voice_polish_reuse_stt"
        public const val KEY_VOICE_POLISH_BASE_URL: String = "voice_polish_base_url"
        public const val KEY_VOICE_POLISH_MODEL: String = "voice_polish_model"
        public const val KEY_VOICE_POLISH_CUSTOM_PROMPT: String = "voice_polish_custom_prompt"
        public const val KEY_POSTURE_SCHEMES: String = "posture_schemes"
        public const val MAX_POSTURE_SCHEMES: Int = 8
        public const val KEY_SYMBOL_USAGE_COUNTS: String = "symbol_usage_counts"
        public const val KEY_RECENT_EMOJIS: String = "recent_emojis"
        public const val KEY_RECENT_KAOMOJI: String = "recent_kaomoji"

        private const val NO_PAIRED_DISPLAY: Int = -1

        internal fun resolvePersistedThemePreset(rawThemePreset: String?, legacyDarkTheme: Boolean): DuoThemePreset {
            val fallback = if (legacyDarkTheme) DuoThemePreset.DARK else DuoThemePreset.LIGHT
            return DuoThemePreset.fromNameOrDefault(rawThemePreset, fallback = fallback)
        }

        @Suppress("LongParameterList")
        internal fun resolvePersistedKeyboardPrefs(
            rawLanguage: String?,
            rawScheme: String?,
            rawVariant: String?,
            rawLegacyInputMode: String?,
            includeNumberRow: Boolean,
            rawSketchMode: String? = null
        ): KeyboardPrefs {
            val migrated = if (rawLegacyInputMode != null) migrateLegacyInputMode(rawLegacyInputMode) else null
            val language = parseEnumOrNull<Language>(rawLanguage) ?: migrated?.first ?: Language.CHINESE
            val scheme = parseEnumOrNull<ChineseScheme>(rawScheme) ?: migrated?.second ?: ChineseScheme.PINYIN_26
            val variant = parseEnumOrNull<ChineseVariant>(rawVariant) ?: ChineseVariant.SIMPLIFIED
            val sketchMode = parseEnumOrNull<SketchMode>(rawSketchMode) ?: SketchMode.HANDWRITING
            return KeyboardPrefs(
                language = language,
                chineseScheme = scheme,
                variant = variant,
                includeNumberRow = includeNumberRow,
                preferredSketchMode = sketchMode
            )
        }

        private inline fun <reified T : Enum<T>> parseEnumOrNull(raw: String?): T? {
            val normalized = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return enumValues<T>().firstOrNull { it.name.equals(normalized, ignoreCase = true) }
        }
    }
}

private const val BUILT_IN_RIME_SCHEMA_PINYIN_26: String = "duoime_pinyin_26"
private const val BUILT_IN_RIME_SCHEMA_T9_PINYIN: String = "duoime_t9"
private const val BUILT_IN_RIME_SCHEMA_FLYPY: String = "duoime_flypy"

internal fun resolveRimeSchemaSelectionUpdate(current: DuoImeSettings, schemaId: String?): DuoImeSettings {
    val normalized = schemaId?.trim()?.takeIf { it.isNotEmpty() }
    return when (normalized) {
        null -> current.copy(customRimeSchemaId = null)
        BUILT_IN_RIME_SCHEMA_PINYIN_26 -> current.copy(
            customRimeSchemaId = null,
            preferredLanguage = Language.CHINESE,
            chineseScheme = ChineseScheme.PINYIN_26
        )
        BUILT_IN_RIME_SCHEMA_T9_PINYIN -> current.copy(
            customRimeSchemaId = null,
            preferredLanguage = Language.CHINESE,
            chineseScheme = ChineseScheme.PINYIN_T9
        )
        BUILT_IN_RIME_SCHEMA_FLYPY -> current.copy(
            customRimeSchemaId = null,
            preferredLanguage = Language.CHINESE,
            chineseScheme = ChineseScheme.XIAOHE_SHUANGPIN
        )
        else -> current.copy(
            customRimeSchemaId = normalized,
            preferredLanguage = Language.CHINESE,
            chineseScheme = ChineseScheme.PINYIN_26
        )
    }
}

internal fun normalizePostureSchemeKey(rawKey: String?): String? {
    val trimmed = rawKey?.trim() ?: return null
    if (trimmed.isEmpty()) return null
    if (trimmed.any { it == '=' || it == '\n' || it == '\r' || it == ';' }) return null
    return trimmed
}

internal fun putPostureScheme(
    existing: Map<String, ChineseScheme>,
    rawKey: String,
    scheme: ChineseScheme,
    maxEntries: Int = SharedPreferencesDuoImeSettingsStore.MAX_POSTURE_SCHEMES
): Map<String, ChineseScheme> {
    val normalizedKey = normalizePostureSchemeKey(rawKey) ?: return sanitizePostureSchemes(existing, maxEntries)
    val safeMax = maxEntries.coerceAtLeast(1)
    val lru = LinkedHashMap<String, ChineseScheme>(safeMax + 1)
    for ((k, v) in existing) {
        val cleanK = normalizePostureSchemeKey(k) ?: continue
        if (cleanK != normalizedKey) {
            lru[cleanK] = v
        }
    }
    lru[normalizedKey] = scheme
    trimOldestEntries(lru, safeMax)
    return lru
}

internal fun sanitizePostureSchemes(
    schemes: Map<String, ChineseScheme>,
    maxEntries: Int = SharedPreferencesDuoImeSettingsStore.MAX_POSTURE_SCHEMES
): Map<String, ChineseScheme> {
    if (schemes.isEmpty()) return emptyMap()
    val safeMax = maxEntries.coerceAtLeast(1)
    val clean = LinkedHashMap<String, ChineseScheme>(safeMax + 1)
    for ((k, v) in schemes) {
        val cleanK = normalizePostureSchemeKey(k) ?: continue
        clean[cleanK] = v
    }
    trimOldestEntries(clean, safeMax)
    return clean
}

internal fun encodePostureSchemes(schemes: Map<String, ChineseScheme>): String? {
    val clean = sanitizePostureSchemes(schemes)
    if (clean.isEmpty()) return null
    return clean.entries.joinToString(separator = "\n") { (k, v) -> "$k=${v.name}" }
}

internal fun decodePostureSchemes(raw: String?): Map<String, ChineseScheme> {
    if (raw.isNullOrBlank()) return emptyMap()
    val parsed = LinkedHashMap<String, ChineseScheme>(SharedPreferencesDuoImeSettingsStore.MAX_POSTURE_SCHEMES + 1)
    for (line in raw.lineSequence()) {
        val sep = line.indexOf('=')
        if (sep <= 0 || sep >= line.lastIndex) continue
        val key = normalizePostureSchemeKey(line.substring(0, sep)) ?: continue
        val rawScheme = line.substring(sep + 1).trim()
        val scheme = ChineseScheme.entries.firstOrNull { it.name.equals(rawScheme, ignoreCase = true) } ?: continue
        parsed[key] = scheme
    }
    trimOldestEntries(parsed, SharedPreferencesDuoImeSettingsStore.MAX_POSTURE_SCHEMES)
    return parsed
}

private fun trimOldestEntries(map: LinkedHashMap<String, ChineseScheme>, maxEntries: Int) {
    while (map.size > maxEntries) {
        val eldest = map.keys.firstOrNull() ?: break
        map.remove(eldest)
    }
}

private fun encodeSymbolKeyHex(symbol: String): String =
    symbol.map { it.code.toString(16).padStart(HEX_UTF16_WIDTH, '0') }.joinToString(separator = "")

private fun decodeSymbolKeyHex(rawHex: String): String? {
    if (rawHex.isEmpty() || rawHex.length % HEX_UTF16_WIDTH != 0 || rawHex.length > HEX_UTF16_MAX_LEN) {
        return null
    }
    val chars = CharArray(rawHex.length / HEX_UTF16_WIDTH)
    for (i in chars.indices) {
        val code = rawHex.substring(i * HEX_UTF16_WIDTH, i * HEX_UTF16_WIDTH + HEX_UTF16_WIDTH).toIntOrNull(16)
            ?: return null
        chars[i] = code.toChar()
    }
    val sym = String(chars)
    return sym.takeIf(::isTrackableSymbol)
}

internal fun sanitizeSymbolUsageCounts(
    counts: Map<String, Int>,
    maxEntries: Int = MAX_TRACKED_SYMBOLS
): Map<String, Int> {
    if (counts.isEmpty()) return emptyMap()
    val safeMax = maxEntries.coerceAtLeast(1)
    val clean = LinkedHashMap<String, Int>(safeMax + 2)
    for ((sym, count) in counts) {
        if (count > 0 && isTrackableSymbol(sym)) {
            clean[sym] = count
        }
    }
    while (clean.size > safeMax) {
        val evictKey = clean.entries.minByOrNull { it.value }?.key ?: break
        clean.remove(evictKey)
    }
    return clean
}

internal fun encodeSymbolUsageCounts(counts: Map<String, Int>): String? {
    val clean = sanitizeSymbolUsageCounts(counts)
    if (clean.isEmpty()) return null
    return clean.entries.joinToString(separator = "\n") { (sym, count) ->
        "${encodeSymbolKeyHex(sym)}:$count"
    }
}

internal fun decodeSymbolUsageCounts(raw: String?): Map<String, Int> {
    if (raw.isNullOrBlank()) return emptyMap()
    val parsed = LinkedHashMap<String, Int>(MAX_TRACKED_SYMBOLS + 2)
    for (line in raw.lineSequence()) {
        val sep = line.indexOf(':')
        if (sep <= 0 || sep >= line.lastIndex) continue
        val sym = decodeSymbolKeyHex(line.substring(0, sep).trim()) ?: continue
        val count = line.substring(sep + 1).trim().toIntOrNull() ?: continue
        if (count > 0) {
            parsed[sym] = count
        }
    }
    return sanitizeSymbolUsageCounts(parsed)
}

private const val HEX_UTF16_WIDTH: Int = 4
private const val HEX_UTF16_MAX_LEN: Int = 8

internal fun sanitizePerAppSkinIds(
    skins: Map<String, String>,
    maxEntries: Int = SharedPreferencesDuoImeSettingsStore.MAX_PER_APP_SKINS
): Map<String, String> {
    if (skins.isEmpty()) return emptyMap()
    val safeMax = maxEntries.coerceAtLeast(1)
    val clean = LinkedHashMap<String, String>(minOf(skins.size, safeMax) + 1)
    for ((rawPkg, rawSkin) in skins) {
        val pkg = normalizePostureSchemeKey(rawPkg) ?: continue
        val skinId = DuoThemeCatalog.skinById(rawSkin)?.id ?: continue
        clean[pkg] = skinId
        if (clean.size >= safeMax) break
    }
    return clean
}

internal fun encodePerAppSkinIds(skins: Map<String, String>): String? {
    val clean = sanitizePerAppSkinIds(skins)
    if (clean.isEmpty()) return null
    return clean.entries.joinToString(separator = "\n") { (pkg, skinId) -> "$pkg=$skinId" }
}

internal fun decodePerAppSkinIds(raw: String?): Map<String, String> {
    if (raw.isNullOrBlank()) return emptyMap()
    val parsed = LinkedHashMap<String, String>()
    for (line in raw.lineSequence()) {
        val sep = line.indexOf('=')
        if (sep <= 0 || sep >= line.lastIndex) continue
        val pkg = normalizePostureSchemeKey(line.substring(0, sep)) ?: continue
        val skinId = DuoThemeCatalog.skinById(line.substring(sep + 1))?.id ?: continue
        parsed[pkg] = skinId
        if (parsed.size >= SharedPreferencesDuoImeSettingsStore.MAX_PER_APP_SKINS) break
    }
    return parsed
}

internal fun putRecentHostPackage(
    existing: List<String>,
    rawPackage: String,
    maxEntries: Int = SharedPreferencesDuoImeSettingsStore.MAX_RECENT_HOST_PACKAGES
): List<String> {
    val pkg = normalizePostureSchemeKey(rawPackage) ?: return sanitizeRecentHostPackages(existing, maxEntries)
    val safeMax = maxEntries.coerceAtLeast(1)
    val out = ArrayList<String>(safeMax)
    out.add(pkg)
    for (item in existing) {
        val clean = normalizePostureSchemeKey(item) ?: continue
        if (clean != pkg && clean !in out) {
            out.add(clean)
            if (out.size >= safeMax) break
        }
    }
    return out
}

internal fun sanitizeRecentHostPackages(
    packages: List<String>,
    maxEntries: Int = SharedPreferencesDuoImeSettingsStore.MAX_RECENT_HOST_PACKAGES
): List<String> {
    if (packages.isEmpty()) return emptyList()
    val safeMax = maxEntries.coerceAtLeast(1)
    val out = ArrayList<String>(minOf(packages.size, safeMax))
    for (item in packages) {
        val clean = normalizePostureSchemeKey(item) ?: continue
        if (clean !in out) {
            out.add(clean)
            if (out.size >= safeMax) break
        }
    }
    return out
}

internal fun encodeRecentHostPackages(packages: List<String>): String? {
    val clean = sanitizeRecentHostPackages(packages)
    if (clean.isEmpty()) return null
    return clean.joinToString(separator = "\n")
}

internal fun decodeRecentHostPackages(raw: String?): List<String> {
    if (raw.isNullOrBlank()) return emptyList()
    return sanitizeRecentHostPackages(raw.lineSequence().toList())
}
