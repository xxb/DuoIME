// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.i18n

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import java.util.Locale

/**
 * Explicit host UI [Locale] override active in the current Compose subtree, or `null` when
 * inheriting the ambient Android/host configuration locale.
 */
public val LocalDuoLocale: ProvidableCompositionLocal<Locale?> = compositionLocalOf { null }

/**
 * Zero-dependency (no AppCompat) per-context locale helper preserving display-specific
 * [Configuration] bounds, metrics, orientation, and density on both primary and opposite-screen
 * overlay windows.
 */
public object DuoLocaleContext {
    /**
     * Clones [baseConfig] and applies [locale] as the sole [LocaleList] entry without mutating
     * [baseConfig] or process-global defaults (`Locale.setDefault`).
     */
    public fun applyToConfiguration(baseConfig: Configuration, locale: Locale): Configuration =
        Configuration(baseConfig).apply {
            setLocales(LocaleList(locale))
        }

    /**
     * Returns a localized [Context] derived from [baseContext] and [baseConfig] for [locale], or
     * [baseContext] unchanged when [locale] is `null` / undetermined or already matches the sole
     * configured locale on [baseContext].
     */
    public fun wrapContext(
        baseContext: Context,
        locale: Locale?,
        baseConfig: Configuration = baseContext.resources.configuration
    ): Context {
        val target = normalizeLocaleOverride(locale) ?: return baseContext
        if (isAlreadyLocalized(baseContext.resources.configuration, baseConfig, target)) {
            return baseContext
        }
        return baseContext.createConfigurationContext(applyToConfiguration(baseConfig, target))
    }

    internal fun normalizeLocaleOverride(locale: Locale?): Locale? {
        val candidate = locale ?: return null
        val tag = candidate.toLanguageTag()
        if (tag.isBlank() || tag.equals(UNDETERMINED_TAG, ignoreCase = true)) return null
        return candidate
    }

    internal fun isSingleLocaleTagMatch(languageTags: String, target: Locale): Boolean {
        val trimmed = languageTags.trim()
        if (trimmed.isEmpty() || ',' in trimmed) return false
        return trimmed.equals(target.toLanguageTag(), ignoreCase = true)
    }

    /**
     * Pure-JVM seam verifying that applying [locale] clones the caller's display configuration
     * (preserving display metrics/orientation/density) and leaves `null` / undetermined overrides
     * untouched.
     */
    internal fun <C> applyToConfigModel(
        baseConfig: C,
        locale: Locale?,
        cloneConfig: (C) -> C,
        setLanguageTags: (C, String) -> Unit
    ): C {
        val target = normalizeLocaleOverride(locale) ?: return baseConfig
        val cloned = cloneConfig(baseConfig)
        setLanguageTags(cloned, target.toLanguageTag())
        return cloned
    }

    private fun isAlreadyLocalized(contextConfig: Configuration, targetConfig: Configuration, target: Locale): Boolean {
        if (contextConfig != targetConfig) return false
        val locales = contextConfig.locales
        if (locales.size() != 1) return false
        return locales[0].toLanguageTag().equals(target.toLanguageTag(), ignoreCase = true)
    }

    private const val UNDETERMINED_TAG: String = "und"
}

/**
 * Provides BOTH localized [LocalContext] AND [LocalConfiguration] derived strictly from the
 * current display's context/configuration so Compose `stringResource(...)` both invalidates and
 * resolves live without mutating process globals or losing opposite-screen display metrics.
 *
 * When [locale] is `null` (or undetermined, such as [Locale.ROOT]), renders [content] directly
 * without overriding ambient host or Android OS localization.
 */
@Composable
public fun ProvideDuoLocale(locale: Locale?, content: @Composable () -> Unit) {
    val target = DuoLocaleContext.normalizeLocaleOverride(locale)
    if (target == null) {
        content()
        return
    }
    val baseContext = LocalContext.current
    val baseConfig = LocalConfiguration.current
    val localizedContext = remember(baseContext, baseConfig, target) {
        DuoLocaleContext.wrapContext(
            baseContext = baseContext,
            locale = target,
            baseConfig = baseConfig
        )
    }
    CompositionLocalProvider(
        LocalContext provides localizedContext,
        LocalConfiguration provides localizedContext.resources.configuration,
        LocalDuoLocale provides target,
        LocalDuoLocaleTag provides target.toLanguageTag(),
        content = content
    )
}

/**
 * Returns the active UI [Locale] for DuoIME composables: the explicit [LocalDuoLocale] override
 * when set, otherwise the primary locale from [LocalConfiguration], falling back to
 * [Locale.getDefault].
 */
@Composable
public fun currentDuoLocale(): Locale {
    LocalDuoLocale.current?.let { return it }
    val locales = LocalConfiguration.current.locales
    return if (!locales.isEmpty) locales[0] else Locale.getDefault()
}
