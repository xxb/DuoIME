// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.i18n

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DuoLocaleProviderTest {

    private data class FakeDisplayConfig(
        val displayId: Int,
        val densityDpi: Int,
        val screenWidthDp: Int,
        val screenHeightDp: Int,
        var languageTags: String
    )

    @Test
    fun normalizeLocaleOverrideRejectsNullAndRootAndPreservesExplicitTags() {
        assertNull(DuoLocaleContext.normalizeLocaleOverride(null))
        assertNull(DuoLocaleContext.normalizeLocaleOverride(Locale.ROOT))
        assertNull(DuoLocaleContext.normalizeLocaleOverride(Locale.forLanguageTag("und")))

        val en = DuoLocaleContext.normalizeLocaleOverride(Locale.ENGLISH)
        assertEquals("en", en?.toLanguageTag())

        val zhCn = DuoLocaleContext.normalizeLocaleOverride(Locale.forLanguageTag("zh-CN"))
        assertEquals("zh-CN", zhCn?.toLanguageTag())

        val zhTw = DuoLocaleContext.normalizeLocaleOverride(Locale.forLanguageTag("zh-TW"))
        assertEquals("zh-TW", zhTw?.toLanguageTag())
    }

    @Test
    fun applyToConfigModelClonesDisplayMetricsAndLeavesNullOverrideUntouched() {
        val peerDisplayConfig = FakeDisplayConfig(
            displayId = 2,
            densityDpi = 320,
            screenWidthDp = 420,
            screenHeightDp = 360,
            languageTags = "zh-CN"
        )

        val inherited = DuoLocaleContext.applyToConfigModel(
            baseConfig = peerDisplayConfig,
            locale = null,
            cloneConfig = { it.copy() },
            setLanguageTags = { cfg, tags -> cfg.languageTags = tags }
        )
        assertSame(peerDisplayConfig, inherited)
        assertEquals("zh-CN", inherited.languageTags)

        val rootInherited = DuoLocaleContext.applyToConfigModel(
            baseConfig = peerDisplayConfig,
            locale = Locale.ROOT,
            cloneConfig = { it.copy() },
            setLanguageTags = { cfg, tags -> cfg.languageTags = tags }
        )
        assertSame(peerDisplayConfig, rootInherited)

        val englishOverride = DuoLocaleContext.applyToConfigModel(
            baseConfig = peerDisplayConfig,
            locale = Locale.ENGLISH,
            cloneConfig = { it.copy() },
            setLanguageTags = { cfg, tags -> cfg.languageTags = tags }
        )
        assertNotSame(peerDisplayConfig, englishOverride)
        assertEquals("zh-CN", peerDisplayConfig.languageTags)
        assertEquals("en", englishOverride.languageTags)
        assertEquals(2, englishOverride.displayId)
        assertEquals(320, englishOverride.densityDpi)
        assertEquals(420, englishOverride.screenWidthDp)
        assertEquals(360, englishOverride.screenHeightDp)

        val tradOverride = DuoLocaleContext.applyToConfigModel(
            baseConfig = peerDisplayConfig,
            locale = Locale.forLanguageTag("zh-TW"),
            cloneConfig = { it.copy() },
            setLanguageTags = { cfg, tags -> cfg.languageTags = tags }
        )
        assertEquals("zh-TW", tradOverride.languageTags)
        assertEquals(320, tradOverride.densityDpi)
    }

    @Test
    fun singleLocaleTagMatchDetectsExactSingleEntryOnly() {
        assertTrue(DuoLocaleContext.isSingleLocaleTagMatch("en", Locale.ENGLISH))
        assertTrue(DuoLocaleContext.isSingleLocaleTagMatch("ZH-tw", Locale.forLanguageTag("zh-TW")))
        assertFalse(DuoLocaleContext.isSingleLocaleTagMatch("zh-CN,en-US", Locale.forLanguageTag("zh-CN")))
        assertFalse(DuoLocaleContext.isSingleLocaleTagMatch("zh-CN", Locale.forLanguageTag("zh-TW")))
        assertFalse(DuoLocaleContext.isSingleLocaleTagMatch("", Locale.ENGLISH))
    }
}
