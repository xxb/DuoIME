// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.settings

import android.content.SharedPreferences
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.core.model.Language
import dev.duoime.core.sketch.SketchMode
import dev.duoime.core.voice.VoiceEngineKind
import dev.duoime.core.voice.VoiceLanguageHint
import dev.duoime.core.voice.VoicePolishPreset
import dev.duoime.ui.feedback.KeySoundStyle
import dev.duoime.ui.theme.DuoThemePreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DuoImeSettingsStoreTest {

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()
        private val listeners = LinkedHashSet<SharedPreferences.OnSharedPreferenceChangeListener>()

        fun putRawString(key: String, value: String) {
            data[key] = value
        }

        fun putRawBoolean(key: String, value: Boolean) {
            data[key] = value
        }

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)

        override fun getString(key: String, defValue: String?): String? = data[key] as? String ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues

        override fun getInt(key: String, defValue: Int): Int = data[key] as? Int ?: defValue

        override fun getLong(key: String, defValue: Long): Long = data[key] as? Long ?: defValue

        override fun getFloat(key: String, defValue: Float): Float = data[key] as? Float ?: defValue

        override fun getBoolean(key: String, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue

        override fun contains(key: String): Boolean = data.containsKey(key)

        override fun edit(): SharedPreferences.Editor = InMemoryEditor()

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener
        ) {
            listeners.add(listener)
        }

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener
        ) {
            listeners.remove(listener)
        }

        private inner class InMemoryEditor : SharedPreferences.Editor {
            private val updates = LinkedHashMap<String, Any?>()
            private val removals = LinkedHashSet<String>()
            private var clearAll = false

            override fun putString(key: String, value: String?): SharedPreferences.Editor = apply {
                updates[key] = value
            }

            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                updates[key] = values?.toSet()
            }

            override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply {
                updates[key] = value
            }

            override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply {
                updates[key] = value
            }

            override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply {
                updates[key] = value
            }

            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply {
                updates[key] = value
            }

            override fun remove(key: String): SharedPreferences.Editor = apply {
                removals.add(key)
            }

            override fun clear(): SharedPreferences.Editor = apply {
                clearAll = true
            }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                val changedKeys = LinkedHashSet<String>()
                if (clearAll) {
                    changedKeys.addAll(data.keys)
                    data.clear()
                }
                for (key in removals) {
                    if (data.containsKey(key)) {
                        data.remove(key)
                        changedKeys.add(key)
                    }
                }
                for ((key, value) in updates) {
                    if (value == null) {
                        if (data.containsKey(key)) {
                            data.remove(key)
                            changedKeys.add(key)
                        }
                    } else if (data[key] != value) {
                        data[key] = value
                        changedKeys.add(key)
                    }
                }
                for (listener in listeners.toList()) {
                    for (key in changedKeys) {
                        listener.onSharedPreferenceChanged(this@InMemorySharedPreferences, key)
                    }
                }
            }
        }
    }

    /**
     * Minimal custom host [DuoImeSettingsStore] verifying host-vs-SDK ownership: pins host-owned
     * fields (`themePreset`, `appLanguage`, `heightFraction`) while inheriting all default SDK
     * merge/mutation logic from [DuoImeSettingsStore].
     */
    private class HostProjectedSettingsStore(
        private val hostTheme: DuoThemePreset,
        private val hostLanguage: AppLanguage,
        private val hostHeight: Float
    ) : DuoImeSettingsStore {
        private var state = DuoImeSettings()
        private val observers = LinkedHashSet<(DuoImeSettings) -> Unit>()

        override fun load(): DuoImeSettings = state.copy(
            themePreset = hostTheme,
            appLanguage = hostLanguage,
            heightFraction = hostHeight
        )

        override fun save(settings: DuoImeSettings) {
            state = settings.copy(
                themePreset = hostTheme,
                appLanguage = hostLanguage,
                heightFraction = hostHeight
            )
            observers.toList().forEach { it(state) }
        }

        override fun observe(onChanged: (DuoImeSettings) -> Unit): AutoCloseable {
            observers.add(onChanged)
            return AutoCloseable { observers.remove(onChanged) }
        }
    }

    @Test
    fun defaultPrefsNameMatchesLegacyDuoImeSettingsFile() {
        assertEquals("duoime_settings", SharedPreferencesDuoImeSettingsStore.DEFAULT_PREFS_NAME)
        assertEquals(listOf(DuoImeSettingOwnership.SDK, DuoImeSettingOwnership.HOST), DuoImeSettingOwnership.entries)
    }

    @Test
    fun keyboardPrefsLegacyMigrationAndThemeMigrationWorkDeterministically() {
        val backing = InMemorySharedPreferences().apply {
            putRawString(SharedPreferencesDuoImeSettingsStore.KEY_LEGACY_INPUT_MODE, "PINYIN_T9")
            putRawBoolean(SharedPreferencesDuoImeSettingsStore.KEY_DARK_THEME, false)
        }
        val store = SharedPreferencesDuoImeSettingsStore(backing)
        val loaded = store.load()
        assertEquals(Language.CHINESE, loaded.preferredLanguage)
        assertEquals(ChineseScheme.PINYIN_T9, loaded.chineseScheme)
        assertEquals(DuoThemePreset.LIGHT, loaded.themePreset)
        assertFalse(loaded.darkTheme)

        store.updateKeyboardPrefs(loaded.toKeyboardPrefs())
        assertFalse(backing.contains(SharedPreferencesDuoImeSettingsStore.KEY_LEGACY_INPUT_MODE))

        // No-op update does not trigger observers
        var notifications = 0
        val handle = store.observe { notifications++ }
        store.updateKeyboardPrefs(loaded.toKeyboardPrefs())
        assertEquals(0, notifications)

        // Real update triggers observers
        val next = KeyboardPrefs(
            language = Language.ENGLISH,
            chineseScheme = ChineseScheme.XIAOHE_SHUANGPIN,
            variant = ChineseVariant.TRADITIONAL,
            includeNumberRow = true,
            incognito = true,
            reverseFlickDirection = true,
            preferredSketchMode = SketchMode.WHITEBOARD,
            chineseSwipeDownLowercaseAscii = true,
            einkKeycapStampMs = 0L
        )
        store.updateKeyboardPrefs(next)
        assertTrue(notifications > 0)
        assertEquals(next, SharedPreferencesDuoImeSettingsStore(backing).load().toKeyboardPrefs())
        assertTrue(SharedPreferencesDuoImeSettingsStore(backing).load().chineseSwipeDownLowercaseAscii)
        assertEquals(0L, SharedPreferencesDuoImeSettingsStore(backing).load().einkKeycapStampMs)
        handle.close()
    }

    @Test
    fun generalSavePreservesLiveImeFieldsAndNeverPersistsSecrets() {
        val backing = InMemorySharedPreferences()
        val store = SharedPreferencesDuoImeSettingsStore(backing)
        val staleUiSnapshot = store.load()

        store.updateKeyboardPrefs(
            KeyboardPrefs(
                language = Language.ENGLISH,
                chineseScheme = ChineseScheme.PINYIN_T9,
                variant = ChineseVariant.TRADITIONAL,
                preferredSketchMode = SketchMode.WHITEBOARD
            )
        )
        store.updateRimeSchemaSelection("custom_schema")
        store.updateVoiceQuickSelection(
            engineKind = VoiceEngineKind.ONLINE,
            languageHint = VoiceLanguageHint.ENGLISH,
            polishPreset = VoicePolishPreset.CLEAN
        )

        val merged = store.saveGeneralSettingsPreservingKeyboardPrefs(
            staleUiSnapshot.copy(
                engineBackend = EngineBackend.LITE,
                themePreset = DuoThemePreset.EINK,
                appLanguage = AppLanguage.ZH_TW,
                includeNumberRow = true,
                alwaysIncognito = true,
                soundEnabled = true,
                soundStyle = KeySoundStyle.GUZHENG,
                soundVolume = 0.8f,
                clipboardEnabled = false,
                voiceSttBaseUrl = " https://api.example.com/v1 ",
                voiceSttModel = " whisper-1 ",
                voicePolishCustomPrompt = "Keep line\n"
            )
        )
        assertEquals(EngineBackend.LITE, merged.engineBackend)
        assertEquals(DuoThemePreset.EINK, merged.themePreset)
        assertEquals(AppLanguage.ZH_TW, merged.appLanguage)
        assertTrue(merged.includeNumberRow)
        assertTrue(merged.alwaysIncognito)
        assertEquals(Language.CHINESE, merged.preferredLanguage)
        assertEquals(ChineseScheme.PINYIN_26, merged.chineseScheme)
        assertEquals(ChineseVariant.TRADITIONAL, merged.chineseVariant)
        assertEquals(SketchMode.WHITEBOARD, merged.preferredSketchMode)
        assertEquals("custom_schema", merged.customRimeSchemaId)
        assertEquals(VoiceEngineKind.ONLINE, merged.voiceEngineKind)
        assertEquals(VoiceLanguageHint.ENGLISH, merged.voiceLanguageHint)
        assertEquals(VoicePolishPreset.CLEAN, merged.voicePolishPreset)
        assertFalse(merged.clipboardEnabled)

        val reloaded = SharedPreferencesDuoImeSettingsStore(backing).load()
        assertEquals("https://api.example.com/v1", reloaded.voiceSttBaseUrl)
        assertEquals("whisper-1", reloaded.voiceSttModel)
        assertEquals("Keep line\n", reloaded.voicePolishCustomPrompt)
        assertEquals(KeySoundStyle.GUZHENG, reloaded.toFeedbackOptions().soundStyle)
        assertTrue(reloaded.showHostAccessoryBar)
        store.updateKeyboardPrefs(reloaded.toKeyboardPrefs().copy(showHostAccessoryBar = false))
        assertFalse(SharedPreferencesDuoImeSettingsStore(backing).load().showHostAccessoryBar)
        assertTrue(
            backing.all.keys.none { it.contains("key", ignoreCase = true) || it.contains("secret", ignoreCase = true) }
        )
    }

    @Test
    fun rimeSchemaSelectionMapsBuiltInAndCustomSchemasAndClearsNullCleanly() {
        val backing = InMemorySharedPreferences()
        val store = SharedPreferencesDuoImeSettingsStore(backing)

        val custom = store.updateRimeSchemaSelection("  my_wubi  ")
        assertEquals("my_wubi", custom.customRimeSchemaId)
        assertEquals(Language.CHINESE, custom.preferredLanguage)
        assertEquals(ChineseScheme.PINYIN_26, custom.chineseScheme)

        val t9 = store.updateRimeSchemaSelection("duoime_t9")
        assertNull(t9.customRimeSchemaId)
        assertEquals(ChineseScheme.PINYIN_T9, t9.chineseScheme)

        val flypy = store.updateRimeSchemaSelection("duoime_flypy")
        assertNull(flypy.customRimeSchemaId)
        assertEquals(ChineseScheme.XIAOHE_SHUANGPIN, flypy.chineseScheme)

        val pinyin26 = store.updateRimeSchemaSelection("duoime_pinyin_26")
        assertNull(pinyin26.customRimeSchemaId)
        assertEquals(ChineseScheme.PINYIN_26, pinyin26.chineseScheme)

        store.updateRimeSchemaSelection("another_custom")
        assertTrue(backing.contains(SharedPreferencesDuoImeSettingsStore.KEY_CUSTOM_RIME_SCHEMA_ID))
        assertNull(store.updateRimeSchemaSelection(null).customRimeSchemaId)
        assertFalse(backing.contains(SharedPreferencesDuoImeSettingsStore.KEY_CUSTOM_RIME_SCHEMA_ID))
    }

    @Test
    fun customHostStoreOverridesHostOwnedFieldsWhileInheritingSdkDefaultMutations() {
        val hostStore = HostProjectedSettingsStore(
            hostTheme = DuoThemePreset.EINK,
            hostLanguage = AppLanguage.EN,
            hostHeight = 0.50f
        )
        val observed = mutableListOf<DuoImeSettings>()
        val handle = hostStore.observe { observed += it }

        val updated = hostStore.saveGeneralSettingsPreservingKeyboardPrefs(
            DuoImeSettings(
                engineBackend = EngineBackend.LITE,
                themePreset = DuoThemePreset.DARK,
                appLanguage = AppLanguage.ZH_CN,
                heightFraction = 0.90f,
                clipboardEnabled = false
            )
        )
        assertEquals(EngineBackend.LITE, updated.engineBackend)
        assertFalse(updated.clipboardEnabled)
        assertEquals(DuoThemePreset.EINK, hostStore.load().themePreset)
        assertEquals(AppLanguage.EN, hostStore.load().appLanguage)
        assertEquals(0.50f, hostStore.load().heightFraction, 0.0001f)

        val schemaSelected = hostStore.updateRimeSchemaSelection("custom_cn")
        assertEquals("custom_cn", schemaSelected.customRimeSchemaId)
        assertEquals(DuoThemePreset.EINK, hostStore.load().themePreset)

        assertTrue(hostStore.toggleSwapToSameScreen().swapToSameScreen)
        assertFalse(hostStore.toggleHapticEnabled().hapticEnabled)
        assertTrue(hostStore.toggleHapticEnabled().hapticEnabled)
        assertTrue(hostStore.toggleSoundEnabled().soundEnabled)
        assertFalse(hostStore.toggleSoundEnabled().soundEnabled)
        assertEquals(0.50f, hostStore.updateHeightFraction(0.80f).let { hostStore.load().heightFraction }, 0.0001f)
        assertEquals(8, observed.size)
        handle.close()
    }

    @Test
    fun postureSchemesPersistCappedAtEightEntriesWithoutGlobalMutationOrKeySubstrings() {
        val backing = InMemorySharedPreferences()
        val store = SharedPreferencesDuoImeSettingsStore(backing)

        val notifications = mutableListOf<DuoImeSettings>()
        val handle = store.observe { notifications.add(it) }

        val updated = store.updatePostureScheme("portrait", ChineseScheme.PINYIN_T9)
        assertEquals(ChineseScheme.PINYIN_26, updated.chineseScheme)
        assertEquals(mapOf("portrait" to ChineseScheme.PINYIN_T9), updated.postureSchemes)
        assertTrue(notifications.isNotEmpty())

        // Saving identical MRU posture scheme is a strict no-op
        val notificationsAfterFirstSave = notifications.size
        store.updatePostureScheme("portrait", ChineseScheme.PINYIN_T9)
        assertEquals(notificationsAfterFirstSave, notifications.size)

        // General settings save preserves live postureSchemes map
        val generalSaved = store.saveGeneralSettingsPreservingKeyboardPrefs(
            DuoImeSettings(alwaysIncognito = true)
        )
        assertEquals(mapOf("portrait" to ChineseScheme.PINYIN_T9), generalSaved.postureSchemes)
        assertEquals(
            mapOf("portrait" to ChineseScheme.PINYIN_T9),
            SharedPreferencesDuoImeSettingsStore(backing).load().postureSchemes
        )

        // LRU cap at MAX_POSTURE_SCHEMES (8): touching "portrait" keeps it while evicting "p2"
        for (i in 2..8) {
            store.updatePostureScheme("p$i", ChineseScheme.XIAOHE_SHUANGPIN)
        }
        store.updatePostureScheme("portrait", ChineseScheme.PINYIN_T9)
        store.updatePostureScheme("p9", ChineseScheme.PINYIN_26)

        val capped = SharedPreferencesDuoImeSettingsStore(backing).load().postureSchemes
        assertEquals(SharedPreferencesDuoImeSettingsStore.MAX_POSTURE_SCHEMES, capped.size)
        assertFalse("Oldest untouched entry p2 must be evicted", "p2" in capped)
        assertEquals(ChineseScheme.PINYIN_T9, capped["portrait"])
        assertEquals(ChineseScheme.PINYIN_26, capped["p9"])
        assertTrue(
            backing.all.keys.none { it.contains("key", ignoreCase = true) || it.contains("secret", ignoreCase = true) }
        )

        handle.close()
    }

    @Test
    fun symbolUsageCountsHexRoundTripDelimitedCharactersCapAndSurviveGeneralSettingsSave() {
        val backing = InMemorySharedPreferences()
        val store = SharedPreferencesDuoImeSettingsStore(backing)

        val notifications = mutableListOf<DuoImeSettings>()
        val handle = store.observe { notifications.add(it) }

        store.recordSymbolUsage("=")
        store.recordSymbolUsage(":")
        store.recordSymbolUsage("()")
        store.recordSymbolUsage("=")
        // Non-symbol tokens must be ignored cleanly
        val countBeforeInvalid = notifications.size
        store.recordSymbolUsage("abc")
        assertEquals(countBeforeInvalid, notifications.size)

        val reloaded = SharedPreferencesDuoImeSettingsStore(backing).load()
        assertEquals(mapOf("=" to 2, ":" to 1, "()" to 1), reloaded.symbolUsageCounts)

        // General settings save preserves live symbolUsageCounts
        val generalSaved = store.saveGeneralSettingsPreservingKeyboardPrefs(
            DuoImeSettings(alwaysIncognito = true)
        )
        assertEquals(mapOf("=" to 2, ":" to 1, "()" to 1), generalSaved.symbolUsageCounts)
        assertEquals(
            mapOf("=" to 2, ":" to 1, "()" to 1),
            SharedPreferencesDuoImeSettingsStore(backing).load().symbolUsageCounts
        )

        handle.close()
    }

    @Test
    fun rimeSyncSettingsRoundTripAndSurviveGeneralSettingsSave() {
        val backing = InMemorySharedPreferences()
        val store = SharedPreferencesDuoImeSettingsStore(backing)

        store.updateRimeSyncConfig(
            treeUri = "content://com.android.externalstorage.documents/tree/primary%3ARimeSync",
            folderLabel = "RimeSync",
            installationId = "duoime-aabbccdd",
            autoEnabled = false
        )
        store.recordRimeSyncTimestamp(1_700_000_000_000L)

        val reloaded = SharedPreferencesDuoImeSettingsStore(backing).load()
        assertEquals(
            "content://com.android.externalstorage.documents/tree/primary%3ARimeSync",
            reloaded.rimeSyncTreeUri
        )
        assertEquals("RimeSync", reloaded.rimeSyncFolderLabel)
        assertEquals("duoime-aabbccdd", reloaded.rimeSyncInstallationId)
        assertFalse(reloaded.rimeSyncAutoEnabled)
        assertEquals(1_700_000_000_000L, reloaded.rimeLastSyncEpochMs)

        // General settings save must preserve Rime sync config and timestamp
        val generalSaved = store.saveGeneralSettingsPreservingKeyboardPrefs(
            DuoImeSettings(alwaysIncognito = true)
        )
        assertEquals(reloaded.rimeSyncTreeUri, generalSaved.rimeSyncTreeUri)
        assertEquals("RimeSync", generalSaved.rimeSyncFolderLabel)
        assertEquals("duoime-aabbccdd", generalSaved.rimeSyncInstallationId)
        assertFalse(generalSaved.rimeSyncAutoEnabled)
        assertEquals(1_700_000_000_000L, generalSaved.rimeLastSyncEpochMs)

        store.updateRimeSyncAutoEnabled(true)
        assertTrue(SharedPreferencesDuoImeSettingsStore(backing).load().rimeSyncAutoEnabled)
    }

    @Test
    fun recentExpressiveListsRoundTripDelimiterSafelyAndSurviveGeneralSettingsSave() {
        val backing = InMemorySharedPreferences()
        val store = SharedPreferencesDuoImeSettingsStore(backing)

        store.recordEmojiUsage("✨")
        store.recordEmojiUsage("😂")
        store.recordEmojiUsage("✨")
        store.recordKaomojiUsage("¯\\_(ツ)_/¯")
        store.recordKaomojiUsage("(╯°□°）╯︵ ┻━┻")
        store.recordKaomojiUsage("(=^･ω･^=)")
        store.recordKaomojiUsage("(:з」∠)_")
        store.recordKaomojiUsage("unknown_not_saved")
        store.recordEmojiUsage("invalid_emoji")

        val reloaded = SharedPreferencesDuoImeSettingsStore(backing).load()
        assertEquals(listOf("✨", "😂"), reloaded.recentEmojis)
        assertEquals(
            listOf("(:з」∠)_", "(=^･ω･^=)", "(╯°□°）╯︵ ┻━┻", "¯\\_(ツ)_/¯"),
            reloaded.recentKaomoji
        )

        val generalSaved = store.saveGeneralSettingsPreservingKeyboardPrefs(
            DuoImeSettings(alwaysIncognito = true)
        )
        assertEquals(reloaded.recentEmojis, generalSaved.recentEmojis)
        assertEquals(reloaded.recentKaomoji, generalSaved.recentKaomoji)

        // Malformed lines are silently dropped during decode
        backing.putRawString(SharedPreferencesDuoImeSettingsStore.KEY_RECENT_EMOJIS, "!!!not-base64!!!\n")
        assertTrue(SharedPreferencesDuoImeSettingsStore(backing).load().recentEmojis.isEmpty())
    }
}
