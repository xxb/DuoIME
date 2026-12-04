// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.settings

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.LocaleList
import androidx.compose.runtime.Composable
import dev.duoime.ui.i18n.ProvideDuoLocale

typealias AppLanguage = dev.duoime.runtime.settings.AppLanguage

/**
 * Pure-JVM locale configuration target resolved by [DuoLocaleHelper], enabling deterministic unit
 * testing of `SYSTEM` vs explicit language tags and display-configuration preservation without
 * mutating `Locale.setDefault` or process resources.
 */
internal data class ResolvedLocaleSpec(
    val languageTags: String,
    val fromSystem: Boolean
)

/**
 * Zero-dependency (no AppCompat) per-context locale helper preserving display-specific
 * [Configuration] bounds/metrics/density on both primary and opposite-screen overlay windows.
 */
object DuoLocaleHelper {
    internal fun resolveLocaleSpec(
        appLanguage: AppLanguage,
        systemLanguageTagsProvider: () -> String
    ): ResolvedLocaleSpec {
        val explicitTag = appLanguage.languageTag
        if (explicitTag != null) {
            return ResolvedLocaleSpec(languageTags = explicitTag, fromSystem = false)
        }
        val systemTags = systemLanguageTagsProvider().trim().ifEmpty { DEFAULT_FALLBACK_TAG }
        return ResolvedLocaleSpec(languageTags = systemTags, fromSystem = true)
    }

    /**
     * Pure-JVM seam verifying that applying [appLanguage] clones the caller's configuration
     * (preserving display metrics/orientation/density) and writes only the resolved locale tags.
     */
    internal fun <C> applyToConfigModel(
        baseConfig: C,
        appLanguage: AppLanguage,
        systemLanguageTagsProvider: () -> String,
        cloneConfig: (C) -> C,
        setLanguageTags: (C, String) -> Unit
    ): C {
        val spec = resolveLocaleSpec(appLanguage, systemLanguageTagsProvider)
        val cloned = cloneConfig(baseConfig)
        setLanguageTags(cloned, spec.languageTags)
        return cloned
    }

    fun resolveTargetLocaleList(
        appLanguage: AppLanguage,
        systemLocalesProvider: () -> LocaleList = { Resources.getSystem().configuration.locales }
    ): LocaleList {
        val explicitTag = appLanguage.languageTag
        return if (explicitTag != null) {
            LocaleList.forLanguageTags(explicitTag)
        } else {
            systemLocalesProvider()
        }
    }

    fun applyToConfiguration(
        baseConfig: Configuration,
        appLanguage: AppLanguage,
        systemLocalesProvider: () -> LocaleList = { Resources.getSystem().configuration.locales }
    ): Configuration = Configuration(baseConfig).apply {
        setLocales(resolveTargetLocaleList(appLanguage, systemLocalesProvider))
    }

    fun wrapContext(
        baseContext: Context,
        appLanguage: AppLanguage,
        baseConfig: Configuration = baseContext.resources.configuration
    ): Context {
        val localizedConfig = applyToConfiguration(baseConfig, appLanguage)
        return baseContext.createConfigurationContext(localizedConfig)
    }

    private const val DEFAULT_FALLBACK_TAG: String = "en"
}

/**
 * Delegates standalone `:app` Compose localization to `:keyboard-ui`'s shared [ProvideDuoLocale]
 * so standalone IME surfaces and embedded hosts share one locale-wrapping implementation.
 */
@Composable
internal fun ProvideLocalizedContext(appLanguage: AppLanguage, content: @Composable () -> Unit) {
    ProvideDuoLocale(locale = appLanguage.toLocale(), content = content)
}
