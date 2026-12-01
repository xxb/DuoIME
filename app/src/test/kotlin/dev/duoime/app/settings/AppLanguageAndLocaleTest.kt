// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.settings

import android.content.SharedPreferences
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.core.model.Language
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class AppLanguageAndLocaleTest {

    private data class FakeDisplayConfig(
        val displayId: Int,
        val densityDpi: Int,
        val screenWidthDp: Int,
        val screenHeightDp: Int,
        var languageTags: String
    )

    private class SimplePrefs : SharedPreferences {
        private val map = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)

        override fun getString(key: String, defValue: String?): String? = map[key] as? String ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            (map[key] as? Set<String>)?.toMutableSet() ?: defValues

        override fun getInt(key: String, defValue: Int): Int = map[key] as? Int ?: defValue

        override fun getLong(key: String, defValue: Long): Long = map[key] as? Long ?: defValue

        override fun getFloat(key: String, defValue: Float): Float = map[key] as? Float ?: defValue

        override fun getBoolean(key: String, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue

        override fun contains(key: String): Boolean = map.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val updates = LinkedHashMap<String, Any?>()
            private val removals = LinkedHashSet<String>()
            private var clearAll = false

            override fun putString(key: String, value: String?) = apply { updates[key] = value }

            override fun putStringSet(key: String, values: MutableSet<String>?) =
                apply { updates[key] = values?.toSet() }

            override fun putInt(key: String, value: Int) = apply { updates[key] = value }

            override fun putLong(key: String, value: Long) = apply { updates[key] = value }

            override fun putFloat(key: String, value: Float) = apply { updates[key] = value }

            override fun putBoolean(key: String, value: Boolean) = apply { updates[key] = value }

            override fun remove(key: String) = apply { removals.add(key) }

            override fun clear() = apply { clearAll = true }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) map.clear()
                removals.forEach { map.remove(it) }
                updates.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
            }
        }

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener
        ) = Unit
    }

    @Test
    fun appLanguageAndReverseFlickPersistAndSurviveGeneralAndKeyboardPrefUpdates() {
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromNameOrDefault(null))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromNameOrDefault("unknown"))
        assertEquals(AppLanguage.ZH_TW, AppLanguage.fromNameOrDefault("  zh_tw "))
        assertEquals(AppLanguage.ZH_CN, AppLanguage.fromNameOrDefault("ZH_CN"))
        assertEquals(AppLanguage.EN, AppLanguage.fromNameOrDefault("en"))

        val backing = SimplePrefs()
        val prefs = DuoImePreferences(backing)
        val initial = prefs.load()
        assertEquals(AppLanguage.SYSTEM, initial.appLanguage)
        assertFalse(initial.reverseFlickDirection)
        assertFalse(initial.toKeyboardPrefs().reverseFlickDirection)

        // IME updates language/scheme/variant & toggles reverseFlickDirection via Quick Drawer
        prefs.updateKeyboardPrefs(
            KeyboardPrefs(
                language = Language.ENGLISH,
                chineseScheme = ChineseScheme.PINYIN_T9,
                variant = ChineseVariant.TRADITIONAL,
                includeNumberRow = true,
                reverseFlickDirection = true
            )
        )
        val afterDrawer = DuoImePreferences(backing).load()
        assertTrue(afterDrawer.reverseFlickDirection)
        assertTrue(afterDrawer.toKeyboardPrefs().reverseFlickDirection)

        // Settings updates appLanguage to ZH_TW while preserving live IME language/scheme/variant
        val staleSnapshot = initial.copy(appLanguage = AppLanguage.ZH_TW, reverseFlickDirection = true)
        val merged = prefs.saveGeneralSettingsPreservingKeyboardPrefs(staleSnapshot)
        assertEquals(AppLanguage.ZH_TW, merged.appLanguage)
        assertTrue(merged.reverseFlickDirection)
        assertEquals(Language.ENGLISH, merged.preferredLanguage)
        assertEquals(ChineseScheme.PINYIN_T9, merged.chineseScheme)
        assertEquals(ChineseVariant.TRADITIONAL, merged.chineseVariant)

        // Reload confirms persistence of both keys
        val reloaded = DuoImePreferences(backing).load()
        assertEquals(AppLanguage.ZH_TW, reloaded.appLanguage)
        assertTrue(reloaded.reverseFlickDirection)

        // Switching back to SYSTEM & disabling reverseFlickDirection persists cleanly
        val reset = prefs.saveGeneralSettingsPreservingKeyboardPrefs(
            reloaded.copy(appLanguage = AppLanguage.SYSTEM, reverseFlickDirection = false)
        )
        assertEquals(AppLanguage.SYSTEM, reset.appLanguage)
        assertFalse(reset.reverseFlickDirection)
        assertEquals(AppLanguage.SYSTEM, DuoImePreferences(backing).load().appLanguage)
        assertFalse(DuoImePreferences(backing).load().reverseFlickDirection)
    }

    @Test
    fun duoLocaleHelperPreservesDisplayConfigAndRestoresTrueSystemLocale() {
        var currentOsLocale = "zh-TW"
        val peerDisplayConfig = FakeDisplayConfig(
            displayId = 2,
            densityDpi = 320,
            screenWidthDp = 420,
            screenHeightDp = 360,
            languageTags = "en-US"
        )

        // Explicit ZH_CN clones peer display config without mutating base or losing opposite-screen metrics
        val zhCnConfig = DuoLocaleHelper.applyToConfigModel(
            baseConfig = peerDisplayConfig,
            appLanguage = AppLanguage.ZH_CN,
            systemLanguageTagsProvider = { currentOsLocale },
            cloneConfig = { it.copy() },
            setLanguageTags = { cfg, tags -> cfg.languageTags = tags }
        )
        assertNotSame(peerDisplayConfig, zhCnConfig)
        assertEquals("en-US", peerDisplayConfig.languageTags)
        assertEquals("zh-CN", zhCnConfig.languageTags)
        assertEquals(2, zhCnConfig.displayId)
        assertEquals(320, zhCnConfig.densityDpi)
        assertEquals(420, zhCnConfig.screenWidthDp)
        assertEquals(360, zhCnConfig.screenHeightDp)

        // Explicit ZH_TW and EN resolve exact BCP-47 tags
        assertEquals(
            ResolvedLocaleSpec(languageTags = "zh-TW", fromSystem = false),
            DuoLocaleHelper.resolveLocaleSpec(AppLanguage.ZH_TW) { currentOsLocale }
        )
        assertEquals(
            ResolvedLocaleSpec(languageTags = "en", fromSystem = false),
            DuoLocaleHelper.resolveLocaleSpec(AppLanguage.EN) { currentOsLocale }
        )

        // Switching back from overridden zhCnConfig to SYSTEM restores live OS locale without caching old override
        val restoredSystem = DuoLocaleHelper.applyToConfigModel(
            baseConfig = zhCnConfig,
            appLanguage = AppLanguage.SYSTEM,
            systemLanguageTagsProvider = { currentOsLocale },
            cloneConfig = { it.copy() },
            setLanguageTags = { cfg, tags -> cfg.languageTags = tags }
        )
        assertEquals("zh-TW", restoredSystem.languageTags)
        assertEquals(2, restoredSystem.displayId)
        assertEquals(320, restoredSystem.densityDpi)

        // If OS locale changes later, SYSTEM resolves the fresh OS locale dynamically
        currentOsLocale = "ja-JP,en-US"
        assertEquals(
            ResolvedLocaleSpec(languageTags = "ja-JP,en-US", fromSystem = true),
            DuoLocaleHelper.resolveLocaleSpec(AppLanguage.SYSTEM) { currentOsLocale }
        )
    }

    @Test
    fun appStringsHaveExactKeyAndPlaceholderParityAcrossAllFiveQualifiers() {
        val resRoot = resolveModuleResRoot("app")
        val qualifiers = listOf("values", "values-zh", "values-zh-rCN", "values-zh-rTW", "values-zh-rHK")
        val parsed = qualifiers.associateWith { q ->
            val file = File(resRoot, "$q/strings.xml")
            assertTrue("Missing $q/strings.xml at ${file.absolutePath}", file.isFile)
            parseStringResources(file)
        }

        val base = parsed.getValue("values")
        assertTrue("Expected non-empty base app strings.xml", base.size >= 50)

        for ((qualifier, entries) in parsed) {
            assertEquals("Key set mismatch in app $qualifier", base.keys, entries.keys)
            for ((key, value) in entries) {
                assertTrue("Blank value for $key in app $qualifier", value.isNotBlank())
                assertEquals(
                    "Format placeholders mismatch for $key in app $qualifier",
                    extractPlaceholders(base.getValue(key)),
                    extractPlaceholders(value)
                )
            }
        }

        // Verify Traditional Chinese translations in values-zh-rTW & values-zh-rHK (excluding native-script app_lang_zh_cn)
        val forbiddenSimplified = listOf(
            "键盘",
            "剪贴板",
            "反馈",
            "内置屏",
            "外接屏",
            "虚拟屏",
            "设置",
            "启用",
            "语音",
            "麦克风",
            "离线",
            "在线",
            "网络",
            "识别",
            "撤销"
        )
        for (tradQualifier in listOf("values-zh-rTW", "values-zh-rHK")) {
            val trad = parsed.getValue(tradQualifier)
            assertEquals("介面語言", trad["card_language_title"])
            assertEquals("內建螢幕", trad["display_kind_built_in"])
            assertEquals("7. 鍵盤偏好設定", trad["card_prefs_title"])
            assertEquals("10. 本機備份與還原", trad["card_backup_title"])
            for ((key, value) in trad) {
                if (key == "app_lang_zh_cn") continue
                for (simp in forbiddenSimplified) {
                    assertFalse(
                        "Found Simplified term '$simp' in app $tradQualifier/$key: $value",
                        value.contains(simp)
                    )
                }
            }
        }
    }

    private fun resolveModuleResRoot(moduleName: String): File {
        val direct = File("src/main/res")
        if (direct.isDirectory) return direct
        val nested = File("$moduleName/src/main/res")
        assertTrue("Could not locate $moduleName res directory from ${File(".").absolutePath}", nested.isDirectory)
        return nested
    }

    private fun parseStringResources(file: File): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val result = LinkedHashMap<String, String>()
        for (i in 0 until nodes.length) {
            val elem = nodes.item(i) as Element
            val name = elem.getAttribute("name")
            assertTrue("Empty string name in ${file.path}", name.isNotBlank())
            assertFalse("Duplicate string key '$name' in ${file.path}", name in result)
            result[name] = elem.textContent.orEmpty()
        }
        return result
    }

    private fun extractPlaceholders(value: String): List<String> =
        PLACEHOLDER_REGEX.findAll(value).map { it.value }.sorted().toList()

    companion object {
        private val PLACEHOLDER_REGEX = Regex("""%(?:\d+\$)?[sdfox]""")
    }
}
