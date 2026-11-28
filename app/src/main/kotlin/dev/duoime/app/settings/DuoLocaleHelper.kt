// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.settings

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.LocaleList
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext

/**
 * In-app UI language selection for DuoIME Settings and live IME keyboards (`:app`).
 */
enum class AppLanguage(val languageTag: String?) {
    SYSTEM(null),
    ZH_CN("zh-CN"),
    ZH_TW("zh-TW"),
    EN("en");

    companion object {
        fun fromNameOrDefault(raw: String?, fallback: AppLanguage = SYSTEM): AppLanguage {
            val normalized = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return fallback
            return entries.firstOrNull { it.name.equals(normalized, ignoreCase = true) } ?: fallback
        }
    }
}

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
 * Provides BOTH localized [LocalContext] AND [LocalConfiguration] derived strictly from the
 * current display's context/configuration so Compose `stringResource(...)` both invalidates and
 * resolves live without mutating process globals or losing opposite-screen display metrics.
 */
@Composable
internal fun ProvideLocalizedContext(appLanguage: AppLanguage, content: @Composable () -> Unit) {
    val baseContext = LocalContext.current
    val baseConfig = LocalConfiguration.current
    val localizedContext = remember(baseContext, baseConfig, appLanguage) {
        DuoLocaleHelper.wrapContext(
            baseContext = baseContext,
            appLanguage = appLanguage,
            baseConfig = baseConfig
        )
    }
    CompositionLocalProvider(
        LocalContext provides localizedContext,
        LocalConfiguration provides localizedContext.resources.configuration,
        content = content
    )
}
