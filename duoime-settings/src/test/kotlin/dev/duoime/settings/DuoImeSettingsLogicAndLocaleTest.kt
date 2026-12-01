// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.settings

import dev.duoime.engine.voice.offline.VoiceModelArchitecture
import dev.duoime.runtime.download.DuoImeVoiceDownloadCapability
import dev.duoime.ui.feedback.KeySoundStyle
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class DuoImeSettingsLogicAndLocaleTest {

    @Test
    fun offlineModelButtonPresentationDemotesHighlightOnceAnyModelIsInstalled() {
        val senseVoice = DuoImeVoiceDownloadCapability.MODEL_ID_SENSE_VOICE_SMALL
        val paraformer = DuoImeVoiceDownloadCapability.MODEL_ID_PARAFORMER_ZH

        // Nothing installed yet -> highlight recommended SenseVoice only
        assertEquals(
            OnlineModelButtonPresentation(OnlineModelButtonMode.DOWNLOAD, highlighted = true),
            resolveOnlineModelButtonPresentation(
                isInstalled = false,
                installedArchitecture = null,
                targetModelId = senseVoice
            )
        )
        assertEquals(
            OnlineModelButtonPresentation(OnlineModelButtonMode.DOWNLOAD, highlighted = false),
            resolveOnlineModelButtonPresentation(
                isInstalled = false,
                installedArchitecture = null,
                targetModelId = paraformer
            )
        )

        // SenseVoice installed -> neither highlighted; SenseVoice is RE_DOWNLOAD, Paraformer is SWITCH
        assertEquals(
            OnlineModelButtonPresentation(OnlineModelButtonMode.RE_DOWNLOAD, highlighted = false),
            resolveOnlineModelButtonPresentation(
                isInstalled = true,
                installedArchitecture = VoiceModelArchitecture.SENSE_VOICE_CTC,
                targetModelId = senseVoice
            )
        )
        assertEquals(
            OnlineModelButtonPresentation(OnlineModelButtonMode.SWITCH_AND_DOWNLOAD, highlighted = false),
            resolveOnlineModelButtonPresentation(
                isInstalled = true,
                installedArchitecture = VoiceModelArchitecture.SENSE_VOICE_CTC,
                targetModelId = paraformer
            )
        )

        // Paraformer installed -> neither highlighted; Paraformer is RE_DOWNLOAD, SenseVoice is SWITCH
        assertEquals(
            OnlineModelButtonPresentation(OnlineModelButtonMode.SWITCH_AND_DOWNLOAD, highlighted = false),
            resolveOnlineModelButtonPresentation(
                isInstalled = true,
                installedArchitecture = VoiceModelArchitecture.PARAFORMER,
                targetModelId = senseVoice
            )
        )
        assertEquals(
            OnlineModelButtonPresentation(OnlineModelButtonMode.RE_DOWNLOAD, highlighted = false),
            resolveOnlineModelButtonPresentation(
                isInstalled = true,
                installedArchitecture = VoiceModelArchitecture.PARAFORMER,
                targetModelId = paraformer
            )
        )

        // Installed model with unknown architecture -> neither highlighted, both switch/download
        assertEquals(
            OnlineModelButtonPresentation(OnlineModelButtonMode.SWITCH_AND_DOWNLOAD, highlighted = false),
            resolveOnlineModelButtonPresentation(
                isInstalled = true,
                installedArchitecture = null,
                targetModelId = senseVoice
            )
        )
    }

    @Test
    fun clampVoicePromptCodePointsPreservesSurrogatePairs() {
        assertEquals("", clampVoicePromptCodePoints("abc", maxCodePoints = 0))
        assertEquals("hello", clampVoicePromptCodePoints("hello", maxCodePoints = 10))
        // Surrogate-pair emoji counts as 1 code point and must never be split into a lone surrogate
        val emoji = "A😀B🎉C"
        val clamped = clampVoicePromptCodePoints(emoji, maxCodePoints = 2)
        assertEquals("A😀", clamped)
        assertEquals(2, clamped.codePointCount(0, clamped.length))
    }

    @Test
    fun allSoundStylesMapToDistinctLocalizedStringResources() {
        val resIds = KeySoundStyle.entries.map { duoImeSoundStyleLabelRes(it) }
        assertEquals(KeySoundStyle.entries.size, resIds.toSet().size)
        assertTrue(resIds.all { it != 0 })
    }

    @Test
    fun backupUiStateAndOptionsDefaultsBehaveCleanly() {
        val idle = DuoImeBackupUiState()
        assertFalse(idle.isBusy)
        assertTrue(idle.copy(busyOp = DuoImeBackupBusyOp.EXPORTING).isBusy)
        assertTrue(idle.copy(busyOp = DuoImeBackupBusyOp.IMPORTING).isBusy)

        val defaultOpts = DuoImeKeyboardPrefsCardOptions()
        assertTrue(defaultOpts.showThemePresetSelector)
        assertTrue(defaultOpts.showHeightControl)
        assertFalse(defaultOpts.showSameScreenToggle)
        assertFalse(defaultOpts.showDualScreenHeightRanges)

        val hostManagedOpts = DuoImeKeyboardPrefsCardOptions(
            showThemePresetSelector = false,
            showHeightControl = false
        )
        assertFalse(hostManagedOpts.showThemePresetSelector)
        assertFalse(hostManagedOpts.showHeightControl)

        val defaultSections = DuoImeSettingsSectionsConfig()
        assertTrue(defaultSections.showEngineCard)
        assertTrue(defaultSections.showHandwritingCard)
        assertTrue(defaultSections.showVoiceCard)
        assertTrue(defaultSections.showKeyboardPreferencesCard)
        assertTrue(defaultSections.showFeedbackCard)
        assertTrue(defaultSections.showBackupCard)
    }

    @Test
    fun settingsStringsHaveExactPrefixKeyAndPlaceholderParityAcrossFiveQualifiers() {
        val direct = File("src/main/res")
        val resRoot = if (direct.isDirectory) direct else File("duoime-settings/src/main/res")
        assertTrue("Missing duoime-settings/src/main/res", resRoot.isDirectory)

        val qualifiers = listOf("values", "values-zh", "values-zh-rCN", "values-zh-rTW", "values-zh-rHK")
        val parsed = qualifiers.associateWith { q ->
            val file = File(resRoot, "$q/strings.xml")
            assertTrue("Missing settings $q/strings.xml", file.isFile)
            parseStringResources(file)
        }

        val base = parsed.getValue("values")
        assertTrue("Expected rich settings string table, got ${base.size}", base.size >= 200)
        for (key in base.keys) {
            assertTrue("Missing duoime_ resourcePrefix on key '$key'", key.startsWith("duoime_"))
        }

        for ((q, entries) in parsed) {
            assertEquals("Key set mismatch in settings $q", base.keys, entries.keys)
            for ((k, v) in entries) {
                assertTrue("Blank value for $k in settings $q", v.isNotBlank())
                assertEquals(
                    "Placeholder mismatch for $k in settings $q",
                    extractPlaceholders(base.getValue(k)),
                    extractPlaceholders(v)
                )
            }
        }

        val forbiddenSimplified = listOf(
            "键盘",
            "剪贴板",
            "反馈",
            "设置",
            "语音",
            "麦克风",
            "离线",
            "在线",
            "网络",
            "识别",
            "撤销",
            "下载",
            "切换",
            "推荐"
        )
        for (trad in listOf("values-zh-rTW", "values-zh-rHK")) {
            val entries = parsed.getValue(trad)
            assertEquals("輸入引擎", entries["duoime_card_engine_title"])
            assertEquals("語音輸入", entries["duoime_card_voice_title"])
            assertEquals("剪貼簿歷史紀錄", entries["duoime_pref_clipboard_enabled"])
            for ((k, v) in entries) {
                for (simp in forbiddenSimplified) {
                    assertFalse("Simplified term '$simp' in settings $trad/$k: $v", v.contains(simp))
                }
            }
        }
    }

    private fun parseStringResources(file: File): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val result = LinkedHashMap<String, String>()
        for (i in 0 until nodes.length) {
            val elem = nodes.item(i) as Element
            val name = elem.getAttribute("name")
            assertFalse("Duplicate $name in ${file.path}", name in result)
            result[name] = elem.textContent.orEmpty()
        }
        return result
    }

    private fun extractPlaceholders(value: String): List<String> =
        Regex("""%(?:\d+\$)?[sdfox]""").findAll(value).map { it.value }.sorted().toList()
}
