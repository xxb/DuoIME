// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.settings

import dev.duoime.core.protocol.ExtensionThemeHint
import dev.duoime.ui.theme.DuoColorTokens
import dev.duoime.ui.theme.DuoResolvedTheme
import dev.duoime.ui.theme.DuoThemeCatalog
import dev.duoime.ui.theme.DuoThemePreset

/**
 * Global theme selection strategy for standalone DuoIME.
 *
 * - [MANUAL]: Always uses the user's selected skin ([DuoImeSettings.effectiveManualSkinId]).
 * - [FOLLOW_SYSTEM]: Switches automatically between [DuoImeSettings.darkSkinId] and
 *   [DuoImeSettings.lightSkinId] based on Android's active system night mode.
 */
public enum class DuoThemeFollowMode {
    MANUAL,
    FOLLOW_SYSTEM;

    public companion object {
        public fun fromNameOrDefault(raw: String?, fallback: DuoThemeFollowMode = MANUAL): DuoThemeFollowMode {
            val normalized = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return fallback
            return entries.firstOrNull { it.name.equals(normalized, ignoreCase = true) } ?: fallback
        }
    }
}

/**
 * Pure-JVM deterministic theme resolver combining user settings, system dark mode, per-app
 * overrides, and optional third-party `dev.duoime.ext.v1` theme hints.
 *
 * Resolution priority:
 * 1. Explicit per-app user override ([DuoImeSettings.perAppSkinIds]) for [hostPackageName].
 * 2. Host app protocol [hostThemeHint] when [DuoImeSettings.allowHostThemeOverride] is enabled.
 * 3. User global mode ([DuoThemeFollowMode.FOLLOW_SYSTEM] -> `darkSkinId` / `lightSkinId`, or
 *    [DuoThemeFollowMode.MANUAL] -> `selectedSkinId`).
 */
public object DuoThemePolicyResolver {

    public fun resolveEffectiveTheme(
        settings: DuoImeSettings,
        systemIsDark: Boolean,
        hostPackageName: String? = null,
        hostThemeHint: ExtensionThemeHint? = null,
        dynamicColorsProvider: ((Boolean) -> DuoColorTokens?)? = null
    ): DuoResolvedTheme {
        val cleanPkg = hostPackageName?.trim()?.takeIf { it.isNotEmpty() }
        val perAppSkin = cleanPkg?.let { settings.perAppSkinIds[it] }
            ?.takeIf { DuoThemeCatalog.skinById(it) != null }
        if (perAppSkin != null) {
            return DuoThemeCatalog.resolveSkin(
                skinId = perAppSkin,
                systemIsDark = systemIsDark,
                fallbackPreset = settings.themePreset,
                dynamicColorsProvider = dynamicColorsProvider
            )
        }

        val globalSkinId = when (settings.themeFollowMode) {
            DuoThemeFollowMode.FOLLOW_SYSTEM -> if (systemIsDark) settings.darkSkinId else settings.lightSkinId
            DuoThemeFollowMode.MANUAL -> settings.effectiveManualSkinId()
        }
        val fallbackPreset = if (settings.themeFollowMode == DuoThemeFollowMode.FOLLOW_SYSTEM) {
            if (systemIsDark) DuoThemePreset.DARK else DuoThemePreset.LIGHT
        } else {
            settings.themePreset
        }
        val baseResolved = DuoThemeCatalog.resolveSkin(
            skinId = globalSkinId,
            systemIsDark = systemIsDark,
            fallbackPreset = fallbackPreset,
            dynamicColorsProvider = dynamicColorsProvider
        )

        if (settings.allowHostThemeOverride && hostThemeHint != null) {
            return DuoThemeCatalog.resolveHostHint(
                hint = hostThemeHint,
                systemIsDark = systemIsDark,
                fallback = baseResolved,
                dynamicColorsProvider = dynamicColorsProvider
            )
        }
        return baseResolved
    }
}
