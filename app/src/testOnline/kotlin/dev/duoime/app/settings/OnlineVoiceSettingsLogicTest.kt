// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.settings

import dev.duoime.engine.voice.offline.VoiceModelArchitecture
import dev.duoime.engine.voice.online.VoiceDownloadableModelId
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class OnlineVoiceSettingsLogicTest {

    @Test
    fun offlineModelButtonPresentationDemotesHighlightOnceAnyModelIsInstalled() {
        // Nothing installed yet -> highlight recommended SenseVoice only
        assertEquals(
            OnlineModelButtonPresentation(OnlineModelButtonMode.DOWNLOAD, highlighted = true),
            resolveOnlineModelButtonPresentation(
                isInstalled = false,
                installedArchitecture = null,
                target = VoiceDownloadableModelId.SENSE_VOICE_SMALL
            )
        )
        assertEquals(
            OnlineModelButtonPresentation(OnlineModelButtonMode.DOWNLOAD, highlighted = false),
            resolveOnlineModelButtonPresentation(
                isInstalled = false,
                installedArchitecture = null,
                target = VoiceDownloadableModelId.PARAFORMER_ZH
            )
        )

        // SenseVoice installed -> NEITHER button is highlighted; SenseVoice is RE_DOWNLOAD, Paraformer is SWITCH
        assertEquals(
            OnlineModelButtonPresentation(OnlineModelButtonMode.RE_DOWNLOAD, highlighted = false),
            resolveOnlineModelButtonPresentation(
                isInstalled = true,
                installedArchitecture = VoiceModelArchitecture.SENSE_VOICE_CTC,
                target = VoiceDownloadableModelId.SENSE_VOICE_SMALL
            )
        )
        assertEquals(
            OnlineModelButtonPresentation(OnlineModelButtonMode.SWITCH_AND_DOWNLOAD, highlighted = false),
            resolveOnlineModelButtonPresentation(
                isInstalled = true,
                installedArchitecture = VoiceModelArchitecture.SENSE_VOICE_CTC,
                target = VoiceDownloadableModelId.PARAFORMER_ZH
            )
        )

        // Paraformer installed -> NEITHER button is highlighted; Paraformer is RE_DOWNLOAD, SenseVoice is SWITCH
        assertEquals(
            OnlineModelButtonPresentation(OnlineModelButtonMode.SWITCH_AND_DOWNLOAD, highlighted = false),
            resolveOnlineModelButtonPresentation(
                isInstalled = true,
                installedArchitecture = VoiceModelArchitecture.PARAFORMER,
                target = VoiceDownloadableModelId.SENSE_VOICE_SMALL
            )
        )
        assertEquals(
            OnlineModelButtonPresentation(OnlineModelButtonMode.RE_DOWNLOAD, highlighted = false),
            resolveOnlineModelButtonPresentation(
                isInstalled = true,
                installedArchitecture = VoiceModelArchitecture.PARAFORMER,
                target = VoiceDownloadableModelId.PARAFORMER_ZH
            )
        )

        // Installed model with unknown architecture -> NEITHER highlighted, both switch/download
        assertEquals(
            OnlineModelButtonPresentation(OnlineModelButtonMode.SWITCH_AND_DOWNLOAD, highlighted = false),
            resolveOnlineModelButtonPresentation(
                isInstalled = true,
                installedArchitecture = null,
                target = VoiceDownloadableModelId.SENSE_VOICE_SMALL
            )
        )
    }

    @Test
    fun onlineAppStringsHaveExactKeyAndPlaceholderParityAcrossFiveQualifiers() {
        val direct = File("src/online/res")
        val resRoot = if (direct.isDirectory) direct else File("app/src/online/res")
        assertTrue("Missing app/src/online/res", resRoot.isDirectory)

        val qualifiers = listOf("values", "values-zh", "values-zh-rCN", "values-zh-rTW", "values-zh-rHK")
        val parsed = qualifiers.associateWith { q ->
            val file = File(resRoot, "$q/strings.xml")
            assertTrue("Missing online $q/strings.xml", file.isFile)
            parseStringResources(file)
        }
        val base = parsed.getValue("values")
        for ((q, entries) in parsed) {
            assertEquals("Key set mismatch in online $q", base.keys, entries.keys)
            for ((k, v) in entries) {
                assertTrue("Blank value for $k in online $q", v.isNotBlank())
                assertEquals(
                    "Placeholder mismatch for $k in online $q",
                    extractPlaceholders(base.getValue(k)),
                    extractPlaceholders(v)
                )
            }
        }
        val forbiddenSimp = listOf("下载", "切换", "推荐", "网络", "设置", "识别")
        for (trad in listOf("values-zh-rTW", "values-zh-rHK")) {
            for ((k, v) in parsed.getValue(trad)) {
                for (simp in forbiddenSimp) {
                    assertFalse("Simplified term '$simp' in online $trad/$k: $v", v.contains(simp))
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
