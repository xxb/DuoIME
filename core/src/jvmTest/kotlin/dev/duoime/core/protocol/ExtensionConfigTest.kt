// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.protocol

import dev.duoime.core.model.CandidatePaging
import dev.duoime.core.model.ExtensionModifierLatch
import dev.duoime.core.model.ExtensionModifierState
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.HostModifiers
import dev.duoime.core.model.LangKeyPlacement
import dev.duoime.core.model.Language
import dev.duoime.core.model.SymbolTabId
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtensionConfigTest {
    @Test
    fun parsesValidExtensionPayloadCleanly() {
        val payload = """
            {
              "version": 1,
              "hostName": "TerminalHost",
              "preferInline": true,
              "acceptImageMimes": ["image/png", "IMAGE/WEBP", "image/png"],
              "toolbarButtons": [
                {"id": "esc", "label": "ESC", "action": "send_key", "value": "111"},
                {"id": "tab_text", "label": "Tab", "action": "send_text", "value": "  "},
                {"id": "sketch", "label": "Sketch", "action": "host_command", "value": "open_board"}
              ]
            }
        """.trimIndent()

        val parsed = ExtensionConfigParser.parse(payload)
        assertNotNull(parsed)
        requireNotNull(parsed)
        assertEquals(1, parsed.schemaVersion)
        assertEquals("TerminalHost", parsed.hostName)
        assertTrue(parsed.preferInline)
        assertEquals(listOf("image/png", "image/webp"), parsed.acceptImageMimes)
        // Blank send_text value is dropped, valid send_key and host_command remain.
        assertEquals(2, parsed.toolbarButtons.size)
        assertEquals(
            ExtensionToolbarButton(
                id = "esc",
                label = "ESC",
                actionType = ExtensionActionType.SEND_KEY,
                value = "111"
            ),
            parsed.toolbarButtons[0]
        )
        assertEquals(
            ExtensionToolbarButton(
                id = "sketch",
                label = "Sketch",
                actionType = ExtensionActionType.HOST_COMMAND,
                value = "open_board"
            ),
            parsed.toolbarButtons[1]
        )
    }

    @Test
    fun enforcesBoundsSanitizationAndDropsUnsafeEntries() {
        val manyButtons = (1..20).joinToString(",") { idx ->
            """{"id":"btn_$idx","label":"Label\nWithControlChars_$idx","action":"host_command","value":"v"}"""
        }
        val payload = """
            {
              "version": 1,
              "hostName": "Host\u0000NameWithVeryLongSuffixThatMustBeClampedAtFortyEightCharacters",
              "acceptImageMimes": ["text/plain", "application/pdf", "image/jpeg", "image/svg+xml"],
              "toolbarButtons": [
                {"id": "bad id with spaces", "label": "Bad", "action": "host_command"},
                {"id": "unsafe_action", "label": "Clip", "action": "read_clipboard"},
                {"id": "btn_1", "label": "First\u0007ButtonExceedingLimit", "action": "host_command"},
                {"id": "btn_1", "label": "Duplicate", "action": "host_command"},
                $manyButtons
              ]
            }
        """.trimIndent()

        val parsed = ExtensionConfigParser.parse(payload)
        requireNotNull(parsed)
        assertEquals(ExtensionConfigParser.MAX_HOST_NAME_LENGTH, parsed.hostName!!.length)
        assertTrue(!parsed.hostName!!.contains('\u0000'))
        assertEquals(listOf("image/jpeg", "image/svg+xml"), parsed.acceptImageMimes)
        assertEquals(ExtensionConfigParser.MAX_TOOLBAR_BUTTONS, parsed.toolbarButtons.size)
        assertEquals("btn_1", parsed.toolbarButtons.first().id)
        assertEquals("FirstButtonExcee", parsed.toolbarButtons.first().label)
        assertTrue(parsed.toolbarButtons.all { it.label.length <= ExtensionConfigParser.MAX_LABEL_LENGTH })
    }

    @Test
    fun truncatesEmojiAtBoundaryWithoutLoneSurrogatesAndStripsBidiOverrides() {
        val exactBoundary = "a".repeat(15) + "\uD83D\uDE00" // 15 ASCII + 1 emoji = 16 code points (17 UTF-16 chars)
        val pastBoundary = "a".repeat(15) + "\uD83D\uDE00\uD83C\uDF89" // 17 code points -> must keep first emoji intact
        val bidiSpoof = "\u202EOK\u202C"
        val payload = """
            {
              "version": 1,
              "toolbarButtons": [
                {"id": "exact_emoji", "label": "$exactBoundary", "action": "host_command"},
                {"id": "past_emoji", "label": "$pastBoundary", "action": "host_command"},
                {"id": "bidi_btn", "label": "$bidiSpoof", "action": "host_command"}
              ]
            }
        """.trimIndent()

        val parsed = ExtensionConfigParser.parse(payload)
        requireNotNull(parsed)
        assertEquals(3, parsed.toolbarButtons.size)

        val exactLabel = parsed.toolbarButtons[0].label
        val pastLabel = parsed.toolbarButtons[1].label
        val bidiLabel = parsed.toolbarButtons[2].label

        assertEquals(exactBoundary, exactLabel)
        assertEquals(exactBoundary, pastLabel)
        assertEquals(ExtensionConfigParser.MAX_LABEL_LENGTH, exactLabel.codePointCount(0, exactLabel.length))
        assertEquals(ExtensionConfigParser.MAX_LABEL_LENGTH, pastLabel.codePointCount(0, pastLabel.length))
        assertNoLoneSurrogates(exactLabel)
        assertNoLoneSurrogates(pastLabel)
        assertEquals("OK", bidiLabel)
    }

    @Test
    fun dropsOnlyEntriesContainingExplicitJsonNullsInsteadOfFailingWholeConfig() {
        val payload = """
            {
              "version": 1,
              "hostName": "NullTolerantHost",
              "preferInline": null,
              "acceptImageMimes": [null, "image/png"],
              "toolbarButtons": [
                null,
                {"id": "null_label", "label": null, "action": "host_command", "value": "x"},
                {"id": "ok_btn", "label": "Run", "action": "host_command", "value": null}
              ]
            }
        """.trimIndent()

        val parsed = ExtensionConfigParser.parse(payload)
        assertNotNull(parsed)
        requireNotNull(parsed)
        assertEquals("NullTolerantHost", parsed.hostName)
        assertEquals(listOf("image/png"), parsed.acceptImageMimes)
        assertEquals(1, parsed.toolbarButtons.size)
        assertEquals(
            ExtensionToolbarButton(
                id = "ok_btn",
                label = "Run",
                actionType = ExtensionActionType.HOST_COMMAND,
                value = ""
            ),
            parsed.toolbarButtons.single()
        )
    }

    @Test
    fun rejectsMalformedOversizedWrongTypedOrUnsupportedPayloadsSafely() {
        assertNull(ExtensionConfigParser.parse(null))
        assertNull(ExtensionConfigParser.parse("   "))
        assertNull(ExtensionConfigParser.parse("{not valid json"))
        assertNull(ExtensionConfigParser.parse("""{"version": 2}"""))
        assertNull(ExtensionConfigParser.parse("""{"version": "1"}"""))
        assertNull(ExtensionConfigParser.parse("""{"version": 1, "preferInline": "true"}"""))
        assertNull(ExtensionConfigParser.parse("""{"version": 1, "hostName": 7}"""))
        val oversized = """{"version":1,"hostName":"${"a".repeat(ExtensionConfigParser.MAX_RAW_JSON_BYTES + 64)}"}"""
        assertNull(ExtensionConfigParser.parse(oversized))

        // Explicit JSON null on top-level fields stays tolerant and falls back to defaults
        val explicitNulls = ExtensionConfigParser.parse(
            """{"version": null, "hostName": null, "preferInline": null, "toolbarButtons": null, "acceptImageMimes": null}"""
        )
        assertNotNull(explicitNulls)
        requireNotNull(explicitNulls)
        assertEquals(1, explicitNulls.schemaVersion)
        assertNull(explicitNulls.hostName)
        assertEquals(false, explicitNulls.preferInline)
        assertTrue(explicitNulls.toolbarButtons.isEmpty())
        assertTrue(explicitNulls.acceptImageMimes.isEmpty())
    }

    @Test
    fun parsesAdditiveV1HintsIgnoresUnknownKeysAndSoftFallsBackPerInvalidOptionalField() {
        val validPayload = """
            {
              "version": 1,
              "hostName": "ShellDeck",
              "unknownFutureBlock": {"nested": [1, 2, 3]},
              "fieldKind": "terminal",
              "initialLanguage": "en",
              "defaultSymbolTab": "cli",
              "langKeyPlacement": "host",
              "candidatePaging": "paged",
              "noLearning": true
            }
        """.trimIndent()
        val parsed = ExtensionConfigParser.parse(validPayload)
        requireNotNull(parsed)
        assertEquals("ShellDeck", parsed.hostName)
        assertEquals(FieldKind.TERMINAL, parsed.fieldKind)
        assertEquals(Language.ENGLISH, parsed.initialLanguage)
        assertEquals(SymbolTabId.CLI, parsed.defaultSymbolTab)
        assertEquals(LangKeyPlacement.HOST, parsed.langKeyPlacement)
        assertEquals(CandidatePaging.PAGED, parsed.candidatePaging)
        assertEquals(true, parsed.noLearning)

        // Invalid additive optional field values fall back per-field without discarding valid config
        val partialInvalidPayload = """
            {
              "version": 1,
              "hostName": "MixedHost",
              "fieldKind": "alien_kind",
              "initialLanguage": 42,
              "defaultSymbolTab": "cli",
              "langKeyPlacement": "floating",
              "candidatePaging": "scroll",
              "noLearning": "true"
            }
        """.trimIndent()
        val partial = ExtensionConfigParser.parse(partialInvalidPayload)
        requireNotNull(partial)
        assertEquals("MixedHost", partial.hostName)
        assertNull(partial.fieldKind)
        assertNull(partial.initialLanguage)
        assertEquals(SymbolTabId.CLI, partial.defaultSymbolTab)
        assertNull(partial.langKeyPlacement)
        assertEquals(CandidatePaging.SCROLL, partial.candidatePaging)
        assertNull(partial.noLearning)

        for (alias in listOf("superscript_subscript", "sup_sub", "scripts")) {
            val parsedAlias = ExtensionConfigParser.parse("""{"version": 1, "defaultSymbolTab": "$alias"}""")
            requireNotNull(parsedAlias)
            assertEquals(SymbolTabId.SUPERSCRIPT_SUBSCRIPT, parsedAlias.defaultSymbolTab)
        }
        for (alias in listOf("emoji", "emojis")) {
            val parsedAlias = ExtensionConfigParser.parse("""{"version": 1, "defaultSymbolTab": "$alias"}""")
            requireNotNull(parsedAlias)
            assertEquals(SymbolTabId.EMOJI, parsedAlias.defaultSymbolTab)
        }
        for (alias in listOf("kaomoji", "emoticon", "emoticons")) {
            val parsedAlias = ExtensionConfigParser.parse("""{"version": 1, "defaultSymbolTab": "$alias"}""")
            requireNotNull(parsedAlias)
            assertEquals(SymbolTabId.KAOMOJI, parsedAlias.defaultSymbolTab)
        }

        // Explicit boolean false parses cleanly (security fail-closed is enforced when merging constraints)
        val explicitFalse = ExtensionConfigParser.parse("""{"version": 1, "noLearning": false}""")
        requireNotNull(explicitFalse)
        assertFalse(explicitFalse.noLearning!!)

        // Additive gamepadPassthrough parses booleans and soft-falls-back to null on invalid types
        val gpTrue = ExtensionConfigParser.parse("""{"version": 1, "gamepadPassthrough": true}""")
        requireNotNull(gpTrue)
        assertEquals(true, gpTrue.gamepadPassthrough)

        val gpFalse = ExtensionConfigParser.parse("""{"version": 1, "gamepadPassthrough": false}""")
        requireNotNull(gpFalse)
        assertEquals(false, gpFalse.gamepadPassthrough)

        val gpWrongType = ExtensionConfigParser.parse(
            """{"version": 1, "hostName": "PadHost", "gamepadPassthrough": "yes"}"""
        )
        requireNotNull(gpWrongType)
        assertEquals("PadHost", gpWrongType.hostName)
        assertNull(gpWrongType.gamepadPassthrough)

        val gpPrivate = ExtensionConfigParser.parseFromPrivateImeOptions(
            """dev.duoime.ext.v1={"version":1,"gamepadPassthrough":true}"""
        )
        requireNotNull(gpPrivate)
        assertEquals(true, gpPrivate.gamepadPassthrough)
    }

    @Test
    fun parsesPrivateImeOptionsInlinePercentEncodedAndBase64PayloadsWithFallbackPrecedence() {
        val rawJson = """{"version":1,"hostName":"Term,A}\"B","fieldKind":"terminal","acceptImageMimes":["image/svg+xml"],"allowVoice":false}"""

        // 1) Inline JSON embedded among other comma-separated privateImeOptions
        val inlineOpts = "nm, dev.duoime.ext.v1=$rawJson, com.example.flag=1"
        val inlineParsed = ExtensionConfigParser.parseFromPrivateImeOptions(inlineOpts)
        requireNotNull(inlineParsed)
        assertEquals("Term,A}\"B", inlineParsed.hostName)
        assertEquals(FieldKind.TERMINAL, inlineParsed.fieldKind)
        assertEquals(listOf("image/svg+xml"), inlineParsed.acceptImageMimes)
        assertEquals(false, inlineParsed.allowVoice)

        // 2) Percent-encoded JSON preserving literal '+' (RFC 3986, not form-urlencoded)
        val percentEncoded = "%7B%22version%22%3A1%2C%22hostName%22%3A%22Plus+Host%22%2C%22acceptImageMimes%22%3A%5B%22image%2Fsvg+xml%22%5D%7D"
        val percentParsed = ExtensionConfigParser.parseFromPrivateImeOptions(
            "nm,dev.duoime.ext.v1=$percentEncoded,extra=true"
        )
        requireNotNull(percentParsed)
        assertEquals("Plus+Host", percentParsed.hostName)
        assertEquals(listOf("image/svg+xml"), percentParsed.acceptImageMimes)

        // 3) Standard Base64 with explicit base64: prefix and raw unpadded Base64URL
        val b64Std = Base64.getEncoder().encodeToString(rawJson.toByteArray(Charsets.UTF_8))
        val b64Url = Base64.getUrlEncoder().withoutPadding().encodeToString(rawJson.toByteArray(Charsets.UTF_8))
        val stdParsed = ExtensionConfigParser.parseFromPrivateImeOptions("dev.duoime.ext.v1=base64:$b64Std")
        val urlParsed = ExtensionConfigParser.parseFromPrivateImeOptions("foo=bar,dev.duoime.ext.v1=$b64Url")
        assertEquals(inlineParsed, stdParsed)
        assertEquals(inlineParsed, urlParsed)

        // 4) Fallback precedence: extras wins over privateImeOptions; invalid non-blank extras fails closed
        val extrasJson = """{"version":1,"hostName":"ExtrasHost","fieldKind":"text"}"""
        val fromExtras = ExtensionConfigParser.parseWithFallback(extrasJson, inlineOpts)
        requireNotNull(fromExtras)
        assertEquals("ExtrasHost", fromExtras.hostName)

        val fromFallback = ExtensionConfigParser.parseWithFallback(null, inlineOpts)
        assertEquals(inlineParsed, fromFallback)
        assertEquals(inlineParsed, ExtensionConfigParser.parseWithFallback("   ", inlineOpts))
        assertNull(
            "Invalid non-blank extras payload must fail closed instead of falling back to privateImeOptions",
            ExtensionConfigParser.parseWithFallback("""{"version":2}""", inlineOpts)
        )
    }

    @Test
    fun rejectsMalformedUnanchoredOrOversizedPrivateImeOptionsSafely() {
        assertNull(ExtensionConfigParser.parseFromPrivateImeOptions(null))
        assertNull(ExtensionConfigParser.parseFromPrivateImeOptions("   "))
        assertNull(ExtensionConfigParser.parseFromPrivateImeOptions("nm,other=1"))
        // Must not match when key is a suffix of another namespace or inside another value
        assertNull(ExtensionConfigParser.parseFromPrivateImeOptions("""com.other.dev.duoime.ext.v1={"version":1}"""))
        assertNull(ExtensionConfigParser.parseFromPrivateImeOptions("""other=dev.duoime.ext.v1={"version":1}"""))
        // Trailing junk after closing brace, unbalanced braces, bad percent escapes, bad Base64, non-UTF-8
        assertNull(ExtensionConfigParser.parseFromPrivateImeOptions("""dev.duoime.ext.v1={"version":1}junk"""))
        assertNull(ExtensionConfigParser.parseFromPrivateImeOptions("""dev.duoime.ext.v1={"version":1"""))
        assertNull(ExtensionConfigParser.parseFromPrivateImeOptions("dev.duoime.ext.v1=%7B%2"))
        assertNull(ExtensionConfigParser.parseFromPrivateImeOptions("dev.duoime.ext.v1=%ZZ"))
        assertNull(ExtensionConfigParser.parseFromPrivateImeOptions("dev.duoime.ext.v1=not_valid_base64!"))
        assertNull(ExtensionConfigParser.parseFromPrivateImeOptions("dev.duoime.ext.v1=%FF%FE"))
        // Oversized privateImeOptions rejected cleanly
        val huge = "dev.duoime.ext.v1=" + "a".repeat(ExtensionConfigParser.MAX_PRIVATE_IME_OPTIONS_BYTES + 16)
        assertNull(ExtensionConfigParser.parseFromPrivateImeOptions(huge))
    }

    @Test
    fun parsesAccessoryButtonsRepeatableFlagAndModifierActionWithinBounds() {
        val buttonEntries = (1..25).joinToString(",") { idx ->
            when (idx) {
                1 -> """{"id":"mod_ctrl","label":"CTRL","action":"modifier","value":"CTRL","repeatable":true}"""
                2 -> """{"id":"mod_bad","label":"BAD","action":"modifier","value":"hyper"}"""
                3 -> """{"id":"arr_left","label":"←","action":"send_key","value":"21","repeatable":true}"""
                4 -> """{"id":"text_slash","label":"/","action":"send_text","value":"/","repeatable":"bad"}"""
                else -> """{"id":"extra_$idx","label":"K$idx","action":"send_text","value":"x"}"""
            }
        }
        val payload = """{"version":1,"hostName":"Term","accessoryButtons":[$buttonEntries]}"""
        val parsed = ExtensionConfigParser.parse(payload)
        requireNotNull(parsed)
        // mod_bad is dropped, remaining 24 entries capped to MAX_ACCESSORY_BUTTONS (24)
        assertEquals(ExtensionConfigParser.MAX_ACCESSORY_BUTTONS, parsed.accessoryButtons.size)
        val ctrl = parsed.accessoryButtons[0]
        assertEquals(ExtensionActionType.MODIFIER, ctrl.actionType)
        assertEquals("ctrl", ctrl.value)
        assertFalse("modifier buttons must never repeat", ctrl.repeatable)
        val left = parsed.accessoryButtons[1]
        assertEquals(ExtensionActionType.SEND_KEY, left.actionType)
        assertTrue(left.repeatable)
        val slash = parsed.accessoryButtons[2]
        assertEquals(ExtensionActionType.SEND_TEXT, slash.actionType)
        assertFalse(slash.repeatable)

        // Wrong-typed additive accessoryButtons falls back cleanly without discarding valid config
        val wrongAccessory = ExtensionConfigParser.parse("""{"version":1,"hostName":"Safe","accessoryButtons":"bad"}""")
        requireNotNull(wrongAccessory)
        assertEquals("Safe", wrongAccessory.hostName)
        assertTrue(wrongAccessory.accessoryButtons.isEmpty())
    }

    @Test
    fun accessoryButtonsParseOptionalLongPressActionAndSubmitCleanly() {
        val payload = """
            {
              "version": 1,
              "hostName": "Term",
              "accessoryButtons": [
                {"id":"tab","label":"Tab","action":"send_key","value":"61","longPressAction":"send_key","longPressValue":"shift+tab"},
                {"id":"usage","label":"/usage","action":"send_text","value":"/usage","longPressSubmit":true},
                {"id":"ctrl","label":"CTRL","action":"modifier","value":"ctrl","longPressAction":"send_key","longPressValue":"61","longPressSubmit":true},
                {"id":"left","label":"←","action":"send_key","value":"21","repeatable":true,"longPressAction":"send_key","longPressValue":"22"},
                {"id":"bad_lp","label":"OK","action":"send_text","value":"ok","longPressAction":"modifier","longPressValue":"ctrl","longPressSubmit":"bad"}
              ]
            }
        """.trimIndent()
        val parsed = ExtensionConfigParser.parse(payload)
        requireNotNull(parsed)
        assertEquals(5, parsed.accessoryButtons.size)

        val tab = parsed.accessoryButtons[0]
        assertEquals(ExtensionActionType.SEND_KEY, tab.longPressActionType)
        assertEquals("shift+tab", tab.longPressValue)
        assertFalse(tab.longPressSubmit)
        assertTrue(tab.hasLongPressAction)
        assertEquals("⇧", tab.resolveLongPressBadge())

        val usage = parsed.accessoryButtons[1]
        assertEquals(null, usage.longPressActionType)
        assertTrue(usage.longPressSubmit)
        assertTrue(usage.hasLongPressAction)
        assertEquals("↵", usage.resolveLongPressBadge())

        val ctrl = parsed.accessoryButtons[2]
        assertEquals(null, ctrl.longPressActionType)
        assertFalse(ctrl.longPressSubmit)
        assertFalse(ctrl.hasLongPressAction)
        assertEquals(null, ctrl.resolveLongPressBadge())

        val left = parsed.accessoryButtons[3]
        assertEquals(null, left.longPressActionType)
        assertFalse(left.hasLongPressAction)
        assertEquals(null, left.resolveLongPressBadge())

        val badLp = parsed.accessoryButtons[4]
        assertEquals(null, badLp.longPressActionType)
        assertFalse(badLp.longPressSubmit)
        assertFalse(badLp.hasLongPressAction)
        assertEquals(null, badLp.resolveLongPressBadge())
    }

    @Test
    fun longPressLabelSanitizesTruncatesAndResolvesBadgesCleanly() {
        val payload = """
            {
              "version": 1,
              "hostName": "Term",
              "accessoryButtons": [
                {"id":"tab_custom","label":"Tab","action":"send_key","value":"61","longPressAction":"send_key","longPressValue":"shift+tab","longPressLabel":"↑"},
                {"id":"ctrl_combo","label":"C","action":"send_key","value":"31","longPressAction":"send_key","longPressValue":"ctrl+31"},
                {"id":"alt_combo","label":"A","action":"send_key","value":"29","longPressAction":"send_key","longPressValue":"alt+29"},
                {"id":"long_lbl","label":"X","action":"send_text","value":"x","longPressSubmit":true,"longPressLabel":"1234567890"},
                {"id":"no_lp","label":"Plain","action":"send_text","value":"p","longPressLabel":"↑"}
              ]
            }
        """.trimIndent()
        val parsed = ExtensionConfigParser.parse(payload)
        requireNotNull(parsed)
        assertEquals(5, parsed.accessoryButtons.size)
        assertEquals("↑", parsed.accessoryButtons[0].longPressLabel)
        assertEquals("↑", parsed.accessoryButtons[0].resolveLongPressBadge())
        assertEquals("^", parsed.accessoryButtons[1].resolveLongPressBadge())
        assertEquals("⌥", parsed.accessoryButtons[2].resolveLongPressBadge())
        assertEquals("12345678", parsed.accessoryButtons[3].longPressLabel)
        assertEquals("12345678", parsed.accessoryButtons[3].resolveLongPressBadge())
        assertEquals("", parsed.accessoryButtons[4].longPressLabel)
        assertEquals(null, parsed.accessoryButtons[4].resolveLongPressBadge())
    }

    @Test
    fun extensionModifierStateAndHostModifierMergeWorkCleanly() {
        var state = ExtensionModifierState.NONE
        assertFalse(state.anyActive)

        // Single tap -> ONE_SHOT; tap outside double-tap window -> OFF
        state = state.tap("ctrl", withinDoubleTapWindow = false)
        assertEquals(ExtensionModifierLatch.ONE_SHOT, state.latchOf("ctrl"))
        assertTrue(state.anyActive)
        assertEquals(HostModifiers(ctrl = true), state.toHostModifiers())

        val clearedOutsideWindow = state.tap("ctrl", withinDoubleTapWindow = false)
        assertEquals(ExtensionModifierLatch.OFF, clearedOutsideWindow.latchOf("ctrl"))

        // Double tap -> LOCKED; clearOneShots preserves LOCKED but clears ONE_SHOT
        state = state.tap("ctrl", withinDoubleTapWindow = true)
        assertEquals(ExtensionModifierLatch.LOCKED, state.latchOf("ctrl"))
        state = state.tap("alt", withinDoubleTapWindow = false)
        assertEquals(ExtensionModifierLatch.ONE_SHOT, state.latchOf("alt"))

        val afterClear = state.clearOneShots()
        assertEquals(ExtensionModifierLatch.LOCKED, afterClear.latchOf("ctrl"))
        assertEquals(ExtensionModifierLatch.OFF, afterClear.latchOf("alt"))

        // Long press toggles LOCKED directly
        val longLocked = ExtensionModifierState.NONE.longPress("shift")
        assertEquals(ExtensionModifierLatch.LOCKED, longLocked.latchOf("shift"))
        assertEquals(ExtensionModifierLatch.OFF, longLocked.longPress("shift").latchOf("shift"))

        // HostModifiers.merge ORs flags
        assertEquals(
            HostModifiers(ctrl = true, alt = true),
            HostModifiers(ctrl = true).merge(HostModifiers(alt = true))
        )
    }

    @Test
    fun parsesAndSanitizesOptionalThemeHintSoftlyWithoutInvalidatingPayload() {
        val full = ExtensionConfigParser.parse(
            """{
                "version": 1,
                "hostName": "ShellDeck",
                "theme": {
                    "preset": "DARK",
                    "skin": "Neon_Glass",
                    "accentColor": "#1CE8FF",
                    "backgroundColor": "#FF0C0A1A",
                    "surfaceColor": "#2A1B44"
                }
            }"""
        )
        requireNotNull(full)
        assertEquals(
            ExtensionThemeHint(
                preset = "dark",
                skinId = "neon_glass",
                accentColorArgb = 0xFF1CE8FFL,
                backgroundColorArgb = 0xFF0C0A1AL,
                surfaceColorArgb = 0xFF2A1B44L
            ),
            full.theme
        )

        val aliasSkin = ExtensionConfigParser.parse(
            """{"version":1,"theme":{"skinId":"parchment","accentColor":"invalid","preset":"unknown"}}"""
        )
        requireNotNull(aliasSkin)
        assertEquals(
            ExtensionThemeHint(preset = null, skinId = "parchment"),
            aliasSkin.theme
        )

        val emptyOrInvalid = ExtensionConfigParser.parse(
            """{"version":1,"hostName":"Safe","theme":{"preset":"neon","skin":"bad id!","accentColor":"#123"}}"""
        )
        requireNotNull(emptyOrInvalid)
        assertEquals("Safe", emptyOrInvalid.hostName)
        assertNull(emptyOrInvalid.theme)

        val wrongType = ExtensionConfigParser.parse("""{"version":1,"hostName":"Safe","theme":"dark"}""")
        requireNotNull(wrongType)
        assertEquals("Safe", wrongType.hostName)
        assertNull(wrongType.theme)
    }

    private fun assertNoLoneSurrogates(text: String) {
        var idx = 0
        while (idx < text.length) {
            val ch = text[idx]
            if (Character.isHighSurrogate(ch)) {
                assertTrue("Expected low surrogate after high surrogate at $idx", idx + 1 < text.length)
                assertTrue("Expected valid low surrogate at ${idx + 1}", Character.isLowSurrogate(text[idx + 1]))
                idx += 2
            } else {
                assertTrue("Unexpected lone low surrogate at $idx", !Character.isLowSurrogate(ch))
                idx += 1
            }
        }
    }
}
