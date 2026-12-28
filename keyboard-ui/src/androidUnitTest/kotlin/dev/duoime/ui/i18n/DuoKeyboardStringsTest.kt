// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.i18n

import dev.duoime.core.layout.BuiltInLayouts
import dev.duoime.core.layout.SymbolSectionKind
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.Language
import dev.duoime.core.model.SymbolTabId
import dev.duoime.ui.bar.formatUnifiedLangLabel
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class DuoKeyboardStringsTest {

    @Test
    fun keyGridLabelsResolveEveryLocalizedKeyAndInvalidateCacheKeyOnLocaleChange() {
        val enLabels = KeyGridLabels(
            sym = "Sym",
            langToggle = "CN/EN",
            variantTradBadge = "Trad",
            pinyinSpace = "Pinyin",
            englishSpace = "English",
            t9Space = "Space",
            newline = "Newline",
            t9Split = "Split",
            t9Clear = "Clear",
            back = "Back",
            swap = "Swap",
            dismiss = "Hide"
        )
        val zhTwLabels = KeyGridLabels(
            sym = "符號",
            langToggle = "中/EN",
            variantTradBadge = "繁",
            pinyinSpace = "拼音",
            englishSpace = "English",
            t9Space = "空格",
            newline = "換行",
            t9Split = "分詞",
            t9Clear = "重輸",
            back = "返回",
            swap = "換屏",
            dismiss = "收起"
        )
        assertNotEquals(KeyGridLabels.DEFAULT.cacheKey, enLabels.cacheKey)
        assertNotEquals(KeyGridLabels.DEFAULT.cacheKey, zhTwLabels.cacheKey)
        assertNotEquals(enLabels.cacheKey, zhTwLabels.cacheKey)

        // QWERTY Chinese + Traditional variant
        val qwerty = BuiltInLayouts.qwerty(variant = ChineseVariant.TRADITIONAL)
        val bottom = qwerty.rows.last().keys
        val modeSym = bottom.first { it.id == "mode_sym" }
        assertEquals("Sym", enLabels.resolvePrimary(modeSym))
        assertEquals("符號", zhTwLabels.resolvePrimary(modeSym))
        assertEquals("!?#", enLabels.resolveKeycapPrimary(modeSym))
        assertEquals("!?#", zhTwLabels.resolveKeycapPrimary(modeSym))
        val langKey = bottom.first { it.id == "mode_lang" }
        assertEquals("CN/EN", enLabels.resolvePrimary(langKey))
        assertEquals("Trad", enLabels.resolveSecondary(langKey))
        assertEquals("繁", zhTwLabels.resolveSecondary(langKey))
        assertEquals("Pinyin", enLabels.resolvePrimary(bottom.first { it.id == "space" }))
        val newlineKey = bottom.first { it.id == "newline" }
        assertEquals("Newline", enLabels.resolvePrimary(newlineKey))
        assertEquals("換行", zhTwLabels.resolvePrimary(newlineKey))
        assertEquals("↵", enLabels.resolveKeycapPrimary(newlineKey))
        assertEquals("↵", zhTwLabels.resolveKeycapPrimary(newlineKey))

        // T9 & Numpad symbol keys also stay language-neutral on keycaps
        val t9Sym = BuiltInLayouts.t9().rows.last().keys.first { it.id == "t9_sym" }
        val numSym = BuiltInLayouts.numberPad().rows.last().keys.first { it.id == "num_sym" }
        assertEquals("!?#", zhTwLabels.resolveKeycapPrimary(t9Sym))
        assertEquals("!?#", zhTwLabels.resolveKeycapPrimary(numSym))

        // QWERTY English space preserves English label
        val enSpace = BuiltInLayouts.qwerty(englishMode = true).rows.last().keys.first { it.id == "space" }
        assertEquals("English", enLabels.resolvePrimary(enSpace))

        // T9 composing vs idle key 1 & clear & space
        val t9Comp = BuiltInLayouts.t9(isComposing = true).rows.flatMap { it.keys }
        assertEquals("Split", enLabels.resolvePrimary(t9Comp.first { it.id == "t9_1" }))
        assertEquals("分詞", zhTwLabels.resolvePrimary(t9Comp.first { it.id == "t9_1" }))
        assertEquals("Clear", enLabels.resolvePrimary(t9Comp.first { it.id == "t9_clear" }))
        assertEquals("重輸", zhTwLabels.resolvePrimary(t9Comp.first { it.id == "t9_clear" }))
        assertEquals("Space", enLabels.resolvePrimary(t9Comp.first { it.id == "t9_space" }))

        val t9IdleKey1 = BuiltInLayouts.t9(isComposing = false).rows[0].keys[1]
        assertEquals("、", enLabels.resolvePrimary(t9IdleKey1))
        assertEquals("1", enLabels.resolveSecondary(t9IdleKey1))

        // Numpad back & default toolbar keys
        val numBack = BuiltInLayouts.numberPad().rows[3].keys[1]
        assertEquals("Back", enLabels.resolvePrimary(numBack))
        val tbKeys = BuiltInLayouts.defaultToolbarKeys()
        assertEquals("Swap", enLabels.resolvePrimary(tbKeys.first { it.id == "tb_swap" }))
        assertEquals("Hide", enLabels.resolvePrimary(tbKeys.first { it.id == "tb_dismiss" }))

        // All 10 SymbolTabId map to distinct resource IDs
        val tabResIds = SymbolTabId.entries.map(::symbolTabLabelRes)
        assertEquals(SymbolTabId.entries.size, tabResIds.toSet().size)

        // All SymbolSectionKind map to distinct resource IDs
        val sectionResIds = SymbolSectionKind.entries.map(::symbolSectionLabelRes)
        assertEquals(SymbolSectionKind.entries.size, sectionResIds.toSet().size)

        // Localized UnifiedLangModeChip label formatting
        assertEquals("ZH", formatUnifiedLangLabel(Language.CHINESE, ChineseScheme.PINYIN_26, "ZH", "EN", "XP"))
        assertEquals("ZH", formatUnifiedLangLabel(Language.CHINESE, ChineseScheme.PINYIN_T9, "ZH", "EN", "XP"))
        assertEquals("EN", formatUnifiedLangLabel(Language.ENGLISH, ChineseScheme.PINYIN_T9, "ZH", "EN", "XP"))
        assertEquals(
            "ZH·XP",
            formatUnifiedLangLabel(Language.CHINESE, ChineseScheme.XIAOHE_SHUANGPIN, "ZH", "EN", "XP")
        )
        assertEquals("中·雙", formatUnifiedLangLabel(Language.CHINESE, ChineseScheme.XIAOHE_SHUANGPIN, "中", "EN", "雙"))
        assertEquals("EN", formatUnifiedLangLabel(Language.ENGLISH, ChineseScheme.XIAOHE_SHUANGPIN, "中", "EN", "雙"))
    }

    @Test
    fun keyboardUiStringsHaveExactKeyAndPlaceholderParityAcrossAllFiveQualifiers() {
        val resRoot = resolveModuleResRoot("keyboard-ui")
        val qualifiers = listOf("values", "values-zh", "values-zh-rCN", "values-zh-rTW", "values-zh-rHK")
        val parsed = qualifiers.associateWith { q ->
            val file = File(resRoot, "$q/strings.xml")
            assertTrue("Missing $q/strings.xml at ${file.absolutePath}", file.isFile)
            parseStringResources(file)
        }

        val base = parsed.getValue("values")
        assertTrue("Expected non-empty base strings.xml", base.size >= 70)

        for ((qualifier, entries) in parsed) {
            assertEquals("Key set mismatch in keyboard-ui $qualifier", base.keys, entries.keys)
            for ((key, value) in entries) {
                assertTrue("Blank value for $key in keyboard-ui $qualifier", value.isNotBlank())
                assertEquals(
                    "Format placeholders mismatch for $key in keyboard-ui $qualifier",
                    extractPlaceholders(base.getValue(key)),
                    extractPlaceholders(value)
                )
            }
        }

        // Traditional Chinese files must use Traditional terminology without Simplified leftovers
        val forbiddenSimplified = listOf(
            "剪贴板",
            "切换输入法",
            "换行",
            "符号",
            "数字行",
            "九宫格",
            "语音",
            "麦克风",
            "离线",
            "在线",
            "润色",
            "识别",
            "撤销"
        )
        for (tradQualifier in listOf("values-zh-rTW", "values-zh-rHK")) {
            val trad = parsed.getValue(tradQualifier)
            assertEquals("換行", trad["duo_key_newline"])
            assertEquals("符號", trad["duo_key_sym"])
            assertEquals("剪貼簿", trad["duo_toolbar_clipboard"])
            assertEquals("切換輸入法", trad["duo_drawer_switch_ime"])
            assertEquals("語音輸入", trad["duo_toolbar_voice"])
            assertEquals("離線", trad["duo_voice_engine_offline"])
            assertEquals("線上", trad["duo_voice_engine_online"])
            assertEquals("↺ 復原", trad["duo_voice_undo"])
            for ((key, value) in trad) {
                for (simp in forbiddenSimplified) {
                    assertFalse(
                        "Found Simplified term '$simp' in keyboard-ui $tradQualifier/$key: $value",
                        value.contains(simp)
                    )
                }
            }
        }
    }

    private fun resolveModuleResRoot(moduleName: String): File {
        val direct = File("src/androidMain/res")
        if (direct.isDirectory) return direct
        val nested = File("$moduleName/src/androidMain/res")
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
