// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.settings

import android.content.Context
import android.content.SharedPreferences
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
import dev.duoime.engine.rime.RimeEngineMetadata
import dev.duoime.ui.feedback.KeyFeedbackOptions
import dev.duoime.ui.feedback.KeySoundStyle
import dev.duoime.ui.theme.DuoThemePreset
import kotlin.math.roundToInt

/**
 * Selectable IME input engine backend for `:app`.
 *
 * [RIME] is the default M2 backend backed by `:engine-rime` (`librime` + OpenCC), falling back
 * automatically to `:engine-lite` when the native library is unavailable. [LITE] selects the
 * lightweight pure-Kotlin `:engine-lite` backend directly.
 */
enum class EngineBackend {
    RIME,
    LITE;

    companion object {
        fun fromNameOrDefault(raw: String?, fallback: EngineBackend = RIME): EngineBackend {
            val normalized = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return fallback
            return entries.firstOrNull { it.name.equals(normalized, ignoreCase = true) } ?: fallback
        }
    }
}

/**
 * Persisted user preferences for DuoIME stored strictly in app-private storage (`allowBackup=false`).
 * Defaults keep acoustic key sounds OFF and haptic feedback ON.
 */
data class DuoImeSettings(
    val engineBackend: EngineBackend = EngineBackend.RIME,
    val themePreset: DuoThemePreset = DuoThemePreset.DARK,
    val appLanguage: AppLanguage = AppLanguage.SYSTEM,
    val includeNumberRow: Boolean = false,
    val reverseFlickDirection: Boolean = false,
    val preferredLanguage: Language = Language.CHINESE,
    val chineseScheme: ChineseScheme = ChineseScheme.PINYIN_26,
    val chineseVariant: ChineseVariant = ChineseVariant.SIMPLIFIED,
    val preferredSketchMode: SketchMode = SketchMode.HANDWRITING,
    val alwaysIncognito: Boolean = false,
    val heightFraction: Float = DisplayPlacementPolicy.DEFAULT_HEIGHT_FRACTION,
    val swapToSameScreen: Boolean = false,
    val pairedPeerDisplayId: Int? = null,
    val manualSystemImePin: Boolean = false,
    val perAppInlinePackages: Set<String> = emptySet(),
    val hapticEnabled: Boolean = true,
    val hapticStrength: Int = KeyFeedbackOptions.DEFAULT_HAPTIC_STRENGTH,
    val soundEnabled: Boolean = false,
    val soundStyle: KeySoundStyle = KeySoundStyle.MECHANICAL,
    val soundVolume: Float = KeyFeedbackOptions.DEFAULT_SOUND_VOLUME,
    val followSystemRingerMode: Boolean = false,
    val customRimeSchemaId: String? = null,
    val clipboardEnabled: Boolean = true,
    val voiceEngineKind: VoiceEngineKind = VoiceEngineKind.OFFLINE,
    val voiceLanguageHint: VoiceLanguageHint = VoiceLanguageHint.AUTO,
    val voicePolishPreset: VoicePolishPreset = VoicePolishPreset.OFF,
    val voiceAlwaysPreview: Boolean = false,
    val voiceLivePreview: Boolean = true,
    val voiceSilenceAutoStop: Boolean = true,
    val voiceAllowLanHttp: Boolean = false,
    val voiceSttBaseUrl: String = "",
    val voiceSttModel: String = "",
    val voicePolishReuseStt: Boolean = true,
    val voicePolishBaseUrl: String = "",
    val voicePolishModel: String = "",
    val voicePolishCustomPrompt: String = ""
) {
    val darkTheme: Boolean
        get() = themePreset == DuoThemePreset.DARK
    fun toKeyboardPrefs(): KeyboardPrefs = KeyboardPrefs(
        language = preferredLanguage,
        chineseScheme = chineseScheme,
        variant = chineseVariant,
        includeNumberRow = includeNumberRow,
        incognito = alwaysIncognito,
        reverseFlickDirection = reverseFlickDirection,
        preferredSketchMode = preferredSketchMode
    )

    fun withKeyboardPrefs(keyboardPrefs: KeyboardPrefs): DuoImeSettings = copy(
        preferredLanguage = keyboardPrefs.language,
        chineseScheme = keyboardPrefs.chineseScheme,
        chineseVariant = keyboardPrefs.variant,
        includeNumberRow = keyboardPrefs.includeNumberRow,
        alwaysIncognito = keyboardPrefs.incognito,
        reverseFlickDirection = keyboardPrefs.reverseFlickDirection,
        preferredSketchMode = keyboardPrefs.preferredSketchMode
    )

    fun toFeedbackOptions(): KeyFeedbackOptions = KeyFeedbackOptions(
        hapticEnabled = hapticEnabled,
        hapticStrength = KeyFeedbackOptions.clampHapticStrength(hapticStrength),
        soundEnabled = soundEnabled,
        soundVolume = KeyFeedbackOptions.clampSoundVolume(soundVolume),
        soundStyle = soundStyle,
        followSystemRingerMode = followSystemRingerMode
    )
}

enum class LiveSettingsPlacementAction {
    NONE,
    SWAP_TOGGLED,
    RELEVANT_ENVIRONMENT_CHANGED
}

internal fun resolveLiveSettingsAction(previous: DuoImeSettings, updated: DuoImeSettings): LiveSettingsPlacementAction =
    when {
        updated == previous -> LiveSettingsPlacementAction.NONE
        updated.swapToSameScreen != previous.swapToSameScreen -> LiveSettingsPlacementAction.SWAP_TOGGLED
        updated.heightFraction != previous.heightFraction ||
            updated.themePreset != previous.themePreset ||
            updated.pairedPeerDisplayId != previous.pairedPeerDisplayId ||
            updated.manualSystemImePin != previous.manualSystemImePin ||
            updated.perAppInlinePackages != previous.perAppInlinePackages ->
            LiveSettingsPlacementAction.RELEVANT_ENVIRONMENT_CHANGED
        else -> LiveSettingsPlacementAction.NONE
    }

class DuoImePreferences internal constructor(
    private val prefs: SharedPreferences
) {
    constructor(context: Context) : this(
        (context.applicationContext ?: context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    )

    fun load(): DuoImeSettings {
        val rawPeerId = prefs.getInt(KEY_PAIRED_PEER_DISPLAY_ID, NO_PAIRED_DISPLAY)
        val packages = prefs.getStringSet(KEY_PER_APP_INLINE_PACKAGES, emptySet())
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            .orEmpty()
        val alwaysIncognito = prefs.getBoolean(KEY_ALWAYS_INCOGNITO, false)
        val reverseFlickDirection = prefs.getBoolean(KEY_REVERSE_FLICK_DIRECTION, false)
        val keyboardPrefs = resolvePersistedKeyboardPrefs(
            rawLanguage = prefs.getString(KEY_PREFERRED_LANGUAGE, null),
            rawScheme = prefs.getString(KEY_CHINESE_SCHEME, null),
            rawVariant = prefs.getString(KEY_CHINESE_VARIANT, null),
            rawLegacyInputMode = prefs.getString(KEY_LEGACY_INPUT_MODE, null),
            includeNumberRow = prefs.getBoolean(KEY_NUMBER_ROW, false),
            rawSketchMode = prefs.getString(KEY_PREFERRED_SKETCH_MODE, null)
        ).copy(
            incognito = alwaysIncognito,
            reverseFlickDirection = reverseFlickDirection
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
            voiceAlwaysPreview = prefs.getBoolean(KEY_VOICE_ALWAYS_PREVIEW, false),
            voiceLivePreview = prefs.getBoolean(KEY_VOICE_LIVE_PREVIEW, true),
            voiceSilenceAutoStop = prefs.getBoolean(KEY_VOICE_SILENCE_AUTO_STOP, true),
            voiceAllowLanHttp = prefs.getBoolean(KEY_VOICE_ALLOW_LAN_HTTP, false),
            voiceSttBaseUrl = prefs.getString(KEY_VOICE_STT_BASE_URL, null)?.trim().orEmpty(),
            voiceSttModel = prefs.getString(KEY_VOICE_STT_MODEL, null)?.trim().orEmpty(),
            voicePolishReuseStt = prefs.getBoolean(KEY_VOICE_POLISH_REUSE_STT, true),
            voicePolishBaseUrl = prefs.getString(KEY_VOICE_POLISH_BASE_URL, null)?.trim().orEmpty(),
            voicePolishModel = prefs.getString(KEY_VOICE_POLISH_MODEL, null)?.trim().orEmpty(),
            voicePolishCustomPrompt = prefs.getString(KEY_VOICE_POLISH_CUSTOM_PROMPT, null).orEmpty()
        )
    }

    fun save(settings: DuoImeSettings) {
        val sanitizedPackages = settings.perAppInlinePackages
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        val sanitizedCustomSchema = settings.customRimeSchemaId?.trim()?.takeIf { it.isNotEmpty() }
        val editor = prefs.edit()
            .putString(KEY_ENGINE_BACKEND, settings.engineBackend.name)
            .putString(KEY_THEME_PRESET, settings.themePreset.name)
            .putString(KEY_APP_LANGUAGE, settings.appLanguage.name)
            .putBoolean(KEY_DARK_THEME, settings.darkTheme)
            .putBoolean(KEY_NUMBER_ROW, settings.includeNumberRow)
            .putBoolean(KEY_REVERSE_FLICK_DIRECTION, settings.reverseFlickDirection)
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
            .putBoolean(KEY_VOICE_ALWAYS_PREVIEW, settings.voiceAlwaysPreview)
            .putBoolean(KEY_VOICE_LIVE_PREVIEW, settings.voiceLivePreview)
            .putBoolean(KEY_VOICE_SILENCE_AUTO_STOP, settings.voiceSilenceAutoStop)
            .putBoolean(KEY_VOICE_ALLOW_LAN_HTTP, settings.voiceAllowLanHttp)
            .putString(KEY_VOICE_STT_BASE_URL, settings.voiceSttBaseUrl.trim())
            .putString(KEY_VOICE_STT_MODEL, settings.voiceSttModel.trim())
            .putBoolean(KEY_VOICE_POLISH_REUSE_STT, settings.voicePolishReuseStt)
            .putString(KEY_VOICE_POLISH_BASE_URL, settings.voicePolishBaseUrl.trim())
            .putString(KEY_VOICE_POLISH_MODEL, settings.voicePolishModel.trim())
            .putString(KEY_VOICE_POLISH_CUSTOM_PROMPT, settings.voicePolishCustomPrompt)
        if (sanitizedCustomSchema == null) {
            editor.remove(KEY_CUSTOM_RIME_SCHEMA_ID)
        } else {
            editor.putString(KEY_CUSTOM_RIME_SCHEMA_ID, sanitizedCustomSchema)
        }
        editor.apply()
    }

    fun updateKeyboardPrefs(keyboardPrefs: KeyboardPrefs): DuoImeSettings {
        val current = load()
        val updated = current.withKeyboardPrefs(keyboardPrefs)
        if (updated == current && !prefs.contains(KEY_LEGACY_INPUT_MODE)) {
            return current
        }
        save(updated)
        return updated
    }

    /**
     * Persists general settings edited from `MainActivity` while preserving live keyboard
     * language, Chinese scheme, variant, and custom Rime schema preferences written from the IME
     * service or Rime coordinator (keeping [updated]'s `includeNumberRow` and `alwaysIncognito`,
     * which are controlled by `MainActivity`).
     */
    fun saveGeneralSettingsPreservingKeyboardPrefs(updated: DuoImeSettings): DuoImeSettings {
        val live = load()
        val merged = updated.copy(
            preferredLanguage = live.preferredLanguage,
            chineseScheme = live.chineseScheme,
            chineseVariant = live.chineseVariant,
            preferredSketchMode = live.preferredSketchMode,
            customRimeSchemaId = live.customRimeSchemaId,
            voiceEngineKind = live.voiceEngineKind,
            voiceLanguageHint = live.voiceLanguageHint,
            voicePolishPreset = live.voicePolishPreset
        )
        save(merged)
        return merged
    }

    fun updateVoiceQuickSelection(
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
     * Persists the user's selected Rime schema. Built-in starter schemas clear [DuoImeSettings.customRimeSchemaId]
     * and activate their matching [ChineseScheme]; custom schemas set `customRimeSchemaId` and
     * force `Language.CHINESE` + `ChineseScheme.PINYIN_26` so `XIAOHE_SHUANGPIN` or `ENGLISH`
     * cannot shadow the custom schema. Passing `null` clears `customRimeSchemaId`.
     */
    fun updateRimeSchemaSelection(schemaId: String?): DuoImeSettings {
        val current = load()
        val normalized = schemaId?.trim()?.takeIf { it.isNotEmpty() }
        val updated = when (normalized) {
            null -> current.copy(customRimeSchemaId = null)
            RimeEngineMetadata.SCHEMA_PINYIN_26 -> current.copy(
                customRimeSchemaId = null,
                preferredLanguage = Language.CHINESE,
                chineseScheme = ChineseScheme.PINYIN_26
            )
            RimeEngineMetadata.SCHEMA_T9_PINYIN -> current.copy(
                customRimeSchemaId = null,
                preferredLanguage = Language.CHINESE,
                chineseScheme = ChineseScheme.PINYIN_T9
            )
            RimeEngineMetadata.SCHEMA_FLYPY -> current.copy(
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
        if (updated == current) return current
        save(updated)
        return updated
    }

    fun updateHeightFraction(fraction: Float): DuoImeSettings {
        val updated = load().copy(heightFraction = DisplayPlacementPolicy.clampHeightFraction(fraction))
        save(updated)
        return updated
    }

    fun toggleSwapToSameScreen(): DuoImeSettings {
        val current = load()
        val updated = current.copy(swapToSameScreen = !current.swapToSameScreen)
        save(updated)
        return updated
    }

    /**
     * Observes persisted preference updates across components in the same process.
     *
     * Retains the underlying [SharedPreferences.OnSharedPreferenceChangeListener] strongly inside
     * the returned [AutoCloseable] handle so Android's internal `WeakHashMap` cannot GC it early.
     */
    fun observe(onChanged: (DuoImeSettings) -> Unit): AutoCloseable {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            onChanged(load())
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return AutoCloseable {
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }

    companion object {
        private const val PREFS_NAME = "duoime_settings"
        internal const val KEY_ENGINE_BACKEND = "engine_backend"
        internal const val KEY_THEME_PRESET = "theme_preset"
        internal const val KEY_APP_LANGUAGE = "app_language"
        internal const val KEY_DARK_THEME = "dark_theme"
        private const val KEY_NUMBER_ROW = "include_number_row"
        internal const val KEY_REVERSE_FLICK_DIRECTION = "reverse_flick_direction"
        internal const val KEY_PREFERRED_LANGUAGE = "preferred_language"
        internal const val KEY_CHINESE_SCHEME = "chinese_scheme"
        internal const val KEY_CHINESE_VARIANT = "chinese_variant"
        internal const val KEY_PREFERRED_SKETCH_MODE = "preferred_sketch_mode"
        internal const val KEY_LEGACY_INPUT_MODE = "input_mode"
        private const val KEY_ALWAYS_INCOGNITO = "always_incognito"
        private const val KEY_HEIGHT_FRACTION = "height_fraction"
        private const val KEY_SWAP_TO_SAME_SCREEN = "swap_to_same_screen"
        private const val KEY_PAIRED_PEER_DISPLAY_ID = "paired_peer_display_id"
        private const val KEY_MANUAL_SYSTEM_IME_PIN = "manual_system_ime_pin"
        private const val KEY_PER_APP_INLINE_PACKAGES = "per_app_inline_packages"
        private const val KEY_HAPTIC_ENABLED = "haptic_enabled"
        private const val KEY_HAPTIC_STRENGTH = "haptic_strength"
        private const val KEY_SOUND_ENABLED = "sound_enabled"
        private const val KEY_SOUND_STYLE = "sound_style"
        private const val KEY_SOUND_VOLUME = "sound_volume"
        private const val KEY_FOLLOW_SYSTEM_RINGER_MODE = "follow_system_ringer_mode"
        internal const val KEY_CUSTOM_RIME_SCHEMA_ID = "custom_rime_schema_id"
        internal const val KEY_CLIPBOARD_ENABLED = "clipboard_enabled"
        internal const val KEY_VOICE_ENGINE_KIND = "voice_engine_kind"
        internal const val KEY_VOICE_LANGUAGE_HINT = "voice_language_hint"
        internal const val KEY_VOICE_POLISH_PRESET = "voice_polish_preset"
        internal const val KEY_VOICE_ALWAYS_PREVIEW = "voice_always_preview"
        internal const val KEY_VOICE_LIVE_PREVIEW = "voice_live_preview"
        internal const val KEY_VOICE_SILENCE_AUTO_STOP = "voice_silence_auto_stop"
        internal const val KEY_VOICE_ALLOW_LAN_HTTP = "voice_allow_lan_http"
        internal const val KEY_VOICE_STT_BASE_URL = "voice_stt_base_url"
        internal const val KEY_VOICE_STT_MODEL = "voice_stt_model"
        internal const val KEY_VOICE_POLISH_REUSE_STT = "voice_polish_reuse_stt"
        internal const val KEY_VOICE_POLISH_BASE_URL = "voice_polish_base_url"
        internal const val KEY_VOICE_POLISH_MODEL = "voice_polish_model"
        internal const val KEY_VOICE_POLISH_CUSTOM_PROMPT = "voice_polish_custom_prompt"
        private const val NO_PAIRED_DISPLAY = -1

        internal fun resolvePersistedThemePreset(rawThemePreset: String?, legacyDarkTheme: Boolean): DuoThemePreset {
            val fallback = if (legacyDarkTheme) DuoThemePreset.DARK else DuoThemePreset.LIGHT
            return DuoThemePreset.fromNameOrDefault(rawThemePreset, fallback = fallback)
        }

        /**
         * Resolves persisted orthogonal [KeyboardPrefs], falling back to [migrateLegacyInputMode]
         * when upgrading from a legacy `input_mode` preference key.
         */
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

        /**
         * Inline keyboard window height scale bounds interpolated linearly across
         * [DisplayPlacementPolicy.MIN_HEIGHT_FRACTION]..[DisplayPlacementPolicy.MAX_HEIGHT_FRACTION]
         * (`40%..95%`), ensuring every 1% step is strictly monotonic while staying readable at
         * `40%` and preserving editor visibility above at `95%`.
         */
        const val INLINE_MIN_HEIGHT_SCALE: Float = 0.26f
        const val INLINE_MAX_HEIGHT_SCALE: Float = 0.54f
        const val INLINE_SKETCH_MIN_HEIGHT_DP: Float = 260f
        const val INLINE_SKETCH_EXPANDED_HEIGHT_SCALE: Float = 0.78f
        const val INLINE_HEIGHT_SCALE: Float = INLINE_MAX_HEIGHT_SCALE

        private fun inlineHeightScaleForFraction(fraction: Float): Float {
            val clamped = DisplayPlacementPolicy.clampHeightFraction(fraction)
            val span = (DisplayPlacementPolicy.MAX_HEIGHT_FRACTION - DisplayPlacementPolicy.MIN_HEIGHT_FRACTION)
                .coerceAtLeast(0.01f)
            val t = ((clamped - DisplayPlacementPolicy.MIN_HEIGHT_FRACTION) / span).coerceIn(0f, 1f)
            return INLINE_MIN_HEIGHT_SCALE + (INLINE_MAX_HEIGHT_SCALE - INLINE_MIN_HEIGHT_SCALE) * t
        }

        fun inlineHeightPercentRange(presets: List<Float>): IntRange {
            val minPreset = presets.minOrNull() ?: DisplayPlacementPolicy.MIN_HEIGHT_FRACTION
            val maxPreset = presets.maxOrNull() ?: DisplayPlacementPolicy.MAX_HEIGHT_FRACTION
            val minPct = (inlineHeightScaleForFraction(minPreset) * 100f).roundToInt()
            val maxPct = (inlineHeightScaleForFraction(maxPreset) * 100f).roundToInt()
            return minPct..maxPct
        }

        fun overlayHeightPercentRange(presets: List<Float>): IntRange {
            val minPreset = DisplayPlacementPolicy.clampHeightFraction(
                presets.minOrNull() ?: DisplayPlacementPolicy.MIN_HEIGHT_FRACTION
            )
            val maxPreset = DisplayPlacementPolicy.clampHeightFraction(
                presets.maxOrNull() ?: DisplayPlacementPolicy.MAX_HEIGHT_FRACTION
            )
            return (minPreset * 100f).roundToInt()..(maxPreset * 100f).roundToInt()
        }

        /**
         * Computes a strictly monotonic inline keyboard height in pixels across `40%–95%` via
         * linear interpolation between `minInlinePx` (`min(150dp, 26% * h)`) and `maxInlinePx`
         * (`min(560dp, 54% * h)`).
         *
         * When [expanded] is `true` (temporary `[⛶]` sketch canvas expansion), inline height
         * expands to `78%` ([INLINE_SKETCH_EXPANDED_HEIGHT_SCALE]) instead of the `95%`
         * opposite-display overlay height so the host editor remains visible above the canvas.
         * When `!expanded && sketchActive`, raises the minimum height floor to
         * `min(260dp, maxInlinePx)` ([INLINE_SKETCH_MIN_HEIGHT_DP]) so unexpanded inline sketching
         * at `40%` height always retains comfortable drawing room without affecting regular typing.
         */
        fun computeInlineKeyboardHeightPx(
            windowHeightPx: Int,
            heightFraction: Float,
            density: Float,
            expanded: Boolean = false,
            sketchActive: Boolean = false
        ): Int {
            val safeDensity = density.coerceAtLeast(1f)
            val clampedFraction = DisplayPlacementPolicy.clampHeightFraction(heightFraction)
            val fallbackHeight = (280f * safeDensity).roundToInt()
            if (windowHeightPx <= 0) return fallbackHeight

            val minInlinePx = minOf(
                (150f * safeDensity).roundToInt(),
                (windowHeightPx * INLINE_MIN_HEIGHT_SCALE).roundToInt().coerceAtLeast(1)
            )
            if (expanded) {
                return (windowHeightPx * INLINE_SKETCH_EXPANDED_HEIGHT_SCALE)
                    .roundToInt()
                    .coerceAtLeast(minInlinePx)
            }
            val maxInlinePx = minOf(
                (560f * safeDensity).roundToInt(),
                (windowHeightPx * INLINE_MAX_HEIGHT_SCALE).roundToInt().coerceAtLeast(1)
            ).coerceAtLeast(minInlinePx)
            val span = (DisplayPlacementPolicy.MAX_HEIGHT_FRACTION - DisplayPlacementPolicy.MIN_HEIGHT_FRACTION)
                .coerceAtLeast(0.01f)
            val t = ((clampedFraction - DisplayPlacementPolicy.MIN_HEIGHT_FRACTION) / span).coerceIn(0f, 1f)
            val baseHeightPx = (minInlinePx + (maxInlinePx - minInlinePx) * t).roundToInt()
            return if (sketchActive) {
                val sketchFloorPx = minOf((INLINE_SKETCH_MIN_HEIGHT_DP * safeDensity).roundToInt(), maxInlinePx)
                maxOf(baseHeightPx, sketchFloorPx)
            } else {
                baseHeightPx
            }
        }
    }
}
