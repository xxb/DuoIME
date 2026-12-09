// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.settings

import dev.duoime.core.protocol.ExtensionThemeHint
import dev.duoime.ui.theme.DuoCharcoalColors
import dev.duoime.ui.theme.DuoNeonGlassColors
import dev.duoime.ui.theme.DuoNordColors
import dev.duoime.ui.theme.DuoParchmentColors
import dev.duoime.ui.theme.DuoThemeCatalog
import dev.duoime.ui.theme.DuoThemePreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DuoThemePolicyResolverTest {

    @Test
    fun legacyBlankSkinIdMigratesCleanlyFromThemePreset() {
        val legacyDark = DuoImeSettings(themePreset = DuoThemePreset.DARK, selectedSkinId = "")
        val legacyLight = DuoImeSettings(themePreset = DuoThemePreset.LIGHT, selectedSkinId = "")
        val legacyEink = DuoImeSettings(themePreset = DuoThemePreset.EINK, selectedSkinId = "")

        assertEquals(DuoThemeCatalog.SKIN_MIDNIGHT, legacyDark.effectiveManualSkinId())
        assertEquals(DuoThemeCatalog.SKIN_CLOUD_LIGHT, legacyLight.effectiveManualSkinId())
        assertEquals(DuoThemeCatalog.SKIN_EINK_MONO, legacyEink.effectiveManualSkinId())
    }

    @Test
    fun followSystemSwitchesBetweenPairedDarkAndLightSkins() {
        val settings = DuoImeSettings(
            themeFollowMode = DuoThemeFollowMode.FOLLOW_SYSTEM,
            darkSkinId = DuoThemeCatalog.SKIN_NORD,
            lightSkinId = DuoThemeCatalog.SKIN_PARCHMENT
        )

        val darkResolved = DuoThemePolicyResolver.resolveEffectiveTheme(settings, systemIsDark = true)
        assertEquals(DuoThemeCatalog.SKIN_NORD, darkResolved.skinId)
        assertEquals(DuoThemePreset.DARK, darkResolved.preset)
        assertEquals(DuoNordColors, darkResolved.colors)

        val lightResolved = DuoThemePolicyResolver.resolveEffectiveTheme(settings, systemIsDark = false)
        assertEquals(DuoThemeCatalog.SKIN_PARCHMENT, lightResolved.skinId)
        assertEquals(DuoThemePreset.LIGHT, lightResolved.preset)
        assertEquals(DuoParchmentColors, lightResolved.colors)
    }

    @Test
    fun priorityEnforcesPerAppOverrideOverHostHintOverGlobalSetting() {
        val hostHint = ExtensionThemeHint(preset = "dark", skinId = DuoThemeCatalog.SKIN_NEON_GLASS)
        val baseSettings = DuoImeSettings(
            themeFollowMode = DuoThemeFollowMode.MANUAL,
            selectedSkinId = DuoThemeCatalog.SKIN_PARCHMENT,
            themePreset = DuoThemePreset.LIGHT,
            allowHostThemeOverride = true,
            perAppSkinIds = mapOf("dev.shelldeck.app" to DuoThemeCatalog.SKIN_CHARCOAL)
        )

        // 1) Explicit per-app override wins over both host hint and global setting
        val perAppWin = DuoThemePolicyResolver.resolveEffectiveTheme(
            settings = baseSettings,
            systemIsDark = false,
            hostPackageName = "dev.shelldeck.app",
            hostThemeHint = hostHint
        )
        assertEquals(DuoThemeCatalog.SKIN_CHARCOAL, perAppWin.skinId)
        assertEquals(DuoCharcoalColors, perAppWin.colors)

        // 2) Host hint applies when no per-app override exists and allowHostThemeOverride is true
        val hostWin = DuoThemePolicyResolver.resolveEffectiveTheme(
            settings = baseSettings,
            systemIsDark = false,
            hostPackageName = "com.example.other",
            hostThemeHint = hostHint
        )
        assertEquals(DuoThemeCatalog.SKIN_NEON_GLASS, hostWin.skinId)
        assertEquals(DuoNeonGlassColors, hostWin.colors)

        // 3) Disabling allowHostThemeOverride ignores host hint and falls back to global setting
        val hostDisabled = DuoThemePolicyResolver.resolveEffectiveTheme(
            settings = baseSettings.copy(allowHostThemeOverride = false),
            systemIsDark = false,
            hostPackageName = "com.example.other",
            hostThemeHint = hostHint
        )
        assertEquals(DuoThemeCatalog.SKIN_PARCHMENT, hostDisabled.skinId)
        assertEquals(DuoParchmentColors, hostDisabled.colors)
    }

    @Test
    fun perAppSkinsAndRecentHostPackagesEncodeDecodeAndCapCleanly() {
        val rawMap = mapOf(
            "dev.shelldeck.app" to DuoThemeCatalog.SKIN_NEON_GLASS,
            "com.bad=pkg" to DuoThemeCatalog.SKIN_NORD,
            "com.invalid.skin" to "not_a_real_skin",
            "com.tencent.mm" to DuoThemeCatalog.SKIN_PARCHMENT
        )
        val encoded = encodePerAppSkinIds(rawMap)
        val decoded = decodePerAppSkinIds(encoded)
        assertEquals(
            mapOf(
                "dev.shelldeck.app" to DuoThemeCatalog.SKIN_NEON_GLASS,
                "com.tencent.mm" to DuoThemeCatalog.SKIN_PARCHMENT
            ),
            decoded
        )

        var recent = emptyList<String>()
        for (i in 1..15) {
            recent = putRecentHostPackage(recent, "com.app.p$i")
        }
        assertEquals(SharedPreferencesDuoImeSettingsStore.MAX_RECENT_HOST_PACKAGES, recent.size)
        assertEquals("com.app.p15", recent.first())
        // Re-visiting an older package promotes it to MRU head without duplicating
        recent = putRecentHostPackage(recent, "com.app.p10")
        assertEquals("com.app.p10", recent.first())
        assertEquals(1, recent.count { it == "com.app.p10" })
        assertEquals(recent, decodeRecentHostPackages(encodeRecentHostPackages(recent)))
        assertTrue(decodeRecentHostPackages(null).isEmpty())
    }
}
