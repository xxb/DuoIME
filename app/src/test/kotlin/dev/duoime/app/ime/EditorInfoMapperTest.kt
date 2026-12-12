// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.ime

import dev.duoime.app.settings.DuoImePreferences
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.EnterBehavior
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.core.model.Language
import dev.duoime.core.model.SessionState
import dev.duoime.core.model.SymbolTabId
import dev.duoime.core.model.deriveKeyboardState
import dev.duoime.core.model.toInputConstraints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorInfoMapperTest {

    @Test
    fun passwordVariationsAndIncognitoFlagsAreDetectedAccurately() {
        val passwordTypes = listOf(
            EditorInfoMapper.TYPE_CLASS_TEXT or EditorInfoMapper.TYPE_TEXT_VARIATION_PASSWORD,
            EditorInfoMapper.TYPE_CLASS_TEXT or EditorInfoMapper.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            EditorInfoMapper.TYPE_CLASS_TEXT or EditorInfoMapper.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            EditorInfoMapper.TYPE_CLASS_NUMBER or EditorInfoMapper.TYPE_NUMBER_VARIATION_PASSWORD
        )
        passwordTypes.forEach { inputType ->
            val ctx = EditorInfoMapper.buildEditorContext(
                packageName = "dev.example.auth",
                inputType = inputType,
                imeOptions = EditorContext.IME_ACTION_DONE
            )
            assertTrue("Expected password for 0x${inputType.toString(16)}", ctx.isPassword)
            assertTrue("Password must also set incognito", ctx.incognito)
        }

        val incognitoOnly = EditorInfoMapper.buildEditorContext(
            packageName = "dev.example.browser",
            inputType = EditorInfoMapper.TYPE_CLASS_TEXT,
            imeOptions = EditorContext.IME_ACTION_GO or EditorInfoMapper.IME_FLAG_NO_PERSONALIZED_LEARNING
        )
        assertFalse(incognitoOnly.isPassword)
        assertTrue(incognitoOnly.incognito)
        assertEquals(EnterBehavior.EditorAction(EditorContext.IME_ACTION_GO), incognitoOnly.resolveEnterBehavior())
    }

    @Test
    fun terminalTypeNullDisablesComposingAndParsesSandboxedExtensionJson() {
        val terminalCaps = EditorInfoMapper.resolveSinkCapabilities(inputType = 0)
        assertFalse(terminalCaps.composing)
        assertTrue(terminalCaps.rawKeys)

        val standardCaps = EditorInfoMapper.resolveSinkCapabilities(
            inputType = EditorInfoMapper.TYPE_CLASS_TEXT,
            imageMimeTypes = listOf("image/png")
        )
        assertTrue(standardCaps.composing)
        assertFalse(standardCaps.rawKeys)
        assertEquals(listOf("image/png"), standardCaps.imageMimeTypes)

        val extJson = """{"version":1,"toolbarButtons":[{"id":"esc","label":"ESC","action":"send_key","value":"111"}]}"""
        val ctx = EditorInfoMapper.buildEditorContext(
            packageName = "dev.example.term",
            inputType = 0,
            imeOptions = 0,
            rawExtensionJson = extJson,
            userIncognito = false
        )
        assertNotNull(ctx.extension)
        assertEquals("esc", ctx.extension?.toolbarButtons?.single()?.id)
    }

    @Test
    fun inlineKeyboardHeightScalesMonotonicallyAcross40To95PercentOnAllDisplayProfiles() {
        val profiles = listOf(
            Triple(960, 2.0f, "1280x960"),
            Triple(1920, 3.0f, "1080x1920"),
            Triple(2400, 3.0f, "1080x2400"),
            Triple(2160, 3.5f, "1440x2160"),
            Triple(1080, 3.0f, "1920x1080_landscape")
        )
        for ((windowHeightPx, density, label) in profiles) {
            var prev = DuoImePreferences.computeInlineKeyboardHeightPx(windowHeightPx, 0.40f, density)
            assertTrue("Expected readable 40% height on $label, got $prev", prev >= (windowHeightPx * 0.18f).toInt())
            for (pct in 41..100) {
                val curr = DuoImePreferences.computeInlineKeyboardHeightPx(windowHeightPx, pct / 100f, density)
                assertTrue(
                    "Inline height must increase monotonically at $pct% on $label ($prev -> $curr)",
                    curr > prev
                )
                prev = curr
            }
            assertTrue(
                "100% inline height must preserve editor space above on $label (got $prev / $windowHeightPx)",
                prev <= (windowHeightPx * DuoImePreferences.INLINE_MAX_HEIGHT_SCALE).toInt() + 1
            )
        }

        // Derived inline & overlay ranges across continuous 40%..100% bounds
        assertEquals(0.26f, DuoImePreferences.INLINE_MIN_HEIGHT_SCALE, 0.0001f)
        assertEquals(0.54f, DuoImePreferences.INLINE_MAX_HEIGHT_SCALE, 0.0001f)
        assertEquals(26..54, DuoImePreferences.inlineHeightPercentRange(listOf(0.40f, 1.00f)))
        assertEquals(40..100, DuoImePreferences.overlayHeightPercentRange(listOf(0.40f, 1.00f)))
    }

    @Test
    fun selectionUpdateResetsComposingOnlyWhenSpanDroppedOrCursorLeavesComposingRange() {
        // Not composing -> never reset
        assertFalse(
            EditorInfoMapper.shouldResetComposingOnSelectionUpdate(
                isComposing = false,
                newSelStart = 0,
                newSelEnd = 0,
                candidatesStart = -1,
                candidatesEnd = -1
            )
        )
        // Normal cursor movement inside active composing span [5, 11] -> keep composing
        assertFalse(
            EditorInfoMapper.shouldResetComposingOnSelectionUpdate(
                isComposing = true,
                newSelStart = 11,
                newSelEnd = 11,
                candidatesStart = 5,
                candidatesEnd = 11
            )
        )
        // Editor dropped composing span (candidatesStart == -1) -> must reset
        assertTrue(
            EditorInfoMapper.shouldResetComposingOnSelectionUpdate(
                isComposing = true,
                newSelStart = 2,
                newSelEnd = 2,
                candidatesStart = -1,
                candidatesEnd = -1
            )
        )
        // Cursor tapped before composing span -> must reset
        assertTrue(
            EditorInfoMapper.shouldResetComposingOnSelectionUpdate(
                isComposing = true,
                newSelStart = 1,
                newSelEnd = 1,
                candidatesStart = 5,
                candidatesEnd = 11
            )
        )
        // Selection extends past composing span -> must reset
        assertTrue(
            EditorInfoMapper.shouldResetComposingOnSelectionUpdate(
                isComposing = true,
                newSelStart = 5,
                newSelEnd = 14,
                candidatesStart = 5,
                candidatesEnd = 11
            )
        )
    }

    @Test
    fun classifiesAllFieldKindsAndEnforcesSecurityFailClosedWithExtensionConfig() {
        assertEquals(FieldKind.TERMINAL, EditorInfoMapper.classifyFieldKind(EditorInfoMapper.TYPE_NULL))
        assertEquals(FieldKind.TEXT, EditorInfoMapper.classifyFieldKind(EditorInfoMapper.TYPE_CLASS_TEXT))
        assertEquals(FieldKind.NUMBER, EditorInfoMapper.classifyFieldKind(EditorInfoMapper.TYPE_CLASS_NUMBER))
        assertEquals(
            FieldKind.DECIMAL,
            EditorInfoMapper.classifyFieldKind(
                EditorInfoMapper.TYPE_CLASS_NUMBER or EditorInfoMapper.TYPE_NUMBER_FLAG_DECIMAL
            )
        )
        assertEquals(
            FieldKind.SIGNED_NUMBER,
            EditorInfoMapper.classifyFieldKind(
                EditorInfoMapper.TYPE_CLASS_NUMBER or EditorInfoMapper.TYPE_NUMBER_FLAG_SIGNED
            )
        )
        assertEquals(FieldKind.PHONE, EditorInfoMapper.classifyFieldKind(EditorInfoMapper.TYPE_CLASS_PHONE))
        assertEquals(FieldKind.DATETIME, EditorInfoMapper.classifyFieldKind(EditorInfoMapper.TYPE_CLASS_DATETIME))
        assertEquals(
            FieldKind.URI,
            EditorInfoMapper.classifyFieldKind(
                EditorInfoMapper.TYPE_CLASS_TEXT or EditorInfoMapper.TYPE_TEXT_VARIATION_URI
            )
        )
        assertEquals(
            FieldKind.EMAIL,
            EditorInfoMapper.classifyFieldKind(
                EditorInfoMapper.TYPE_CLASS_TEXT or EditorInfoMapper.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            )
        )
        assertEquals(
            FieldKind.EMAIL,
            EditorInfoMapper.classifyFieldKind(
                EditorInfoMapper.TYPE_CLASS_TEXT or EditorInfoMapper.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS
            )
        )
        assertEquals(
            FieldKind.PASSWORD,
            EditorInfoMapper.classifyFieldKind(
                EditorInfoMapper.TYPE_CLASS_TEXT or EditorInfoMapper.TYPE_TEXT_VARIATION_PASSWORD
            )
        )

        // Password CANNOT be weakened by extension JSON
        val pwdCtx = EditorInfoMapper.buildEditorContext(
            packageName = "dev.example.auth",
            inputType = EditorInfoMapper.TYPE_CLASS_TEXT or EditorInfoMapper.TYPE_TEXT_VARIATION_PASSWORD,
            imeOptions = 0,
            rawExtensionJson = """{"version":1,"fieldKind":"text","initialLanguage":"chinese","noLearning":false}""",
            userIncognito = false
        )
        assertEquals(FieldKind.PASSWORD, pwdCtx.fieldKind)
        assertTrue(pwdCtx.isPassword)
        assertTrue(pwdCtx.incognito)
        val pwdConstraints = pwdCtx.toInputConstraints()
        assertTrue(pwdConstraints.allowChinese)
        assertEquals(Language.ENGLISH, pwdConstraints.initialLanguage)
        assertTrue(pwdConstraints.forceNumberRow)
        assertTrue(pwdConstraints.noLearning)

        // Extension can specialize TEXT into TERMINAL and tighten noLearning
        val termCtx = EditorInfoMapper.buildEditorContext(
            packageName = "dev.example.shell",
            inputType = EditorInfoMapper.TYPE_CLASS_TEXT,
            imeOptions = 0,
            rawExtensionJson = """{"version":1,"fieldKind":"terminal","noLearning":true}""",
            userIncognito = false
        )
        assertEquals(FieldKind.TERMINAL, termCtx.fieldKind)
        assertTrue(termCtx.incognito)
        val termConstraints = termCtx.toInputConstraints()
        assertEquals(SymbolTabId.CLI, termConstraints.defaultSymbolTab)
        assertEquals(Language.ENGLISH, termConstraints.initialLanguage)
        assertTrue(termConstraints.allowChinese)

        // IME_FLAG_FORCE_ASCII defaults to ENGLISH on TEXT while keeping manual Chinese toggle enabled
        val asciiCtx = EditorInfoMapper.buildEditorContext(
            packageName = "dev.example.ascii",
            inputType = EditorInfoMapper.TYPE_CLASS_TEXT,
            imeOptions = EditorInfoMapper.IME_FLAG_FORCE_ASCII
        )
        val asciiConstraints = asciiCtx.toInputConstraints()
        assertTrue(asciiConstraints.allowChinese)
        assertEquals(Language.ENGLISH, asciiConstraints.initialLanguage)

        // NUMBER class forces NUMBER panel
        val numConstraints = EditorInfoMapper.buildEditorContext(
            packageName = "dev.example.calc",
            inputType = EditorInfoMapper.TYPE_CLASS_NUMBER or EditorInfoMapper.TYPE_NUMBER_FLAG_DECIMAL,
            imeOptions = 0
        ).toInputConstraints()
        assertEquals(FieldKind.DECIMAL, numConstraints.kind)
        assertEquals(KeyboardPanel.NUMBER, numConstraints.forcedPanel)
        assertFalse(numConstraints.allowChinese)
    }

    @Test
    fun extensionTextHintCannotRelaxPlatformNumericPhoneDatetimeOrTerminalFields() {
        val relaxJson = """
            {"version":1,"fieldKind":"text","initialLanguage":"chinese","defaultSymbolTab":"common","noLearning":false}
        """.trimIndent()
        val numericPlatformInputs = listOf(
            EditorInfoMapper.TYPE_CLASS_NUMBER to FieldKind.NUMBER,
            (EditorInfoMapper.TYPE_CLASS_NUMBER or EditorInfoMapper.TYPE_NUMBER_FLAG_DECIMAL) to FieldKind.DECIMAL,
            (EditorInfoMapper.TYPE_CLASS_NUMBER or EditorInfoMapper.TYPE_NUMBER_FLAG_SIGNED) to
                FieldKind.SIGNED_NUMBER,
            EditorInfoMapper.TYPE_CLASS_PHONE to FieldKind.PHONE,
            EditorInfoMapper.TYPE_CLASS_DATETIME to FieldKind.DATETIME
        )
        numericPlatformInputs.forEach { (inputType, expectedKind) ->
            val ctx = EditorInfoMapper.buildEditorContext(
                packageName = "dev.example.form",
                inputType = inputType,
                imeOptions = 0,
                rawExtensionJson = relaxJson
            )
            assertEquals("Platform $expectedKind must not relax to TEXT", expectedKind, ctx.fieldKind)
            val constraints = ctx.toInputConstraints()
            assertEquals(expectedKind, constraints.kind)
            assertFalse(constraints.allowChinese)
            assertEquals(KeyboardPanel.NUMBER, constraints.forcedPanel)
            assertEquals(Language.ENGLISH, constraints.initialLanguage)
        }

        val terminalCtx = EditorInfoMapper.buildEditorContext(
            packageName = "dev.example.term",
            inputType = EditorInfoMapper.TYPE_NULL,
            imeOptions = 0,
            rawExtensionJson = relaxJson
        )
        assertEquals(FieldKind.TERMINAL, terminalCtx.fieldKind)
        val termConstraints = terminalCtx.toInputConstraints()
        assertEquals(FieldKind.TERMINAL, termConstraints.kind)
        assertFalse(termConstraints.noLearning)
        assertEquals(Language.ENGLISH, termConstraints.initialLanguage)
        assertEquals(SymbolTabId.CLI, termConstraints.defaultSymbolTab)

        val noLearnTerminalCtx = EditorInfoMapper.buildEditorContext(
            packageName = "dev.example.term",
            inputType = EditorInfoMapper.TYPE_NULL,
            imeOptions = EditorInfoMapper.IME_FLAG_NO_PERSONALIZED_LEARNING
        )
        assertTrue(noLearnTerminalCtx.incognito)
        assertTrue(noLearnTerminalCtx.toInputConstraints().noLearning)

        // URI & EMAIL also keep ENGLISH initialLanguage against ext.initialLanguage = "chinese"
        val uriAndEmailInputs = listOf(
            (EditorInfoMapper.TYPE_CLASS_TEXT or EditorInfoMapper.TYPE_TEXT_VARIATION_URI) to FieldKind.URI,
            (EditorInfoMapper.TYPE_CLASS_TEXT or EditorInfoMapper.TYPE_TEXT_VARIATION_EMAIL_ADDRESS) to FieldKind.EMAIL
        )
        uriAndEmailInputs.forEach { (inputType, expectedKind) ->
            val ctx = EditorInfoMapper.buildEditorContext(
                packageName = "dev.example.browser",
                inputType = inputType,
                imeOptions = 0,
                rawExtensionJson = relaxJson
            )
            assertEquals(expectedKind, ctx.fieldKind)
            val c = ctx.toInputConstraints()
            assertEquals(expectedKind, c.kind)
            assertTrue(c.allowChinese)
            assertEquals(Language.ENGLISH, c.initialLanguage)
        }
    }

    @Test
    fun terminalStyleVisiblePasswordClassifiesAsTerminalWithRawKeysAndNoComposing() {
        val terminalCases = listOf(
            Triple("de.lobianco.saftssh", 0x80091, 0x12000001),
            Triple("com.vibessh", 0x91, 0x1),
            Triple("com.termux", 0x80091, 0x02000000)
        )
        terminalCases.forEach { (pkg, inputType, imeOptions) ->
            val ctx = EditorInfoMapper.buildEditorContext(
                packageName = pkg,
                inputType = inputType,
                imeOptions = imeOptions
            )
            assertFalse("Terminal visible-password for $pkg must not be isPassword", ctx.isPassword)
            assertTrue("Terminal visible-password for $pkg stays fail-closed incognito", ctx.incognito)
            assertEquals(FieldKind.TERMINAL, ctx.fieldKind)
            assertTrue(ctx.supportsNewline())

            val constraints = ctx.toInputConstraints()
            assertEquals(FieldKind.TERMINAL, constraints.kind)
            assertTrue(constraints.allowChinese)
            assertEquals(Language.ENGLISH, constraints.initialLanguage)
            assertTrue(constraints.noLearning)
            assertFalse(constraints.forceNumberRow)
            assertEquals(SymbolTabId.CLI, constraints.defaultSymbolTab)
            assertTrue(deriveKeyboardState(KeyboardPrefs(), SessionState(), constraints).effectiveIncognito)

            val caps = EditorInfoMapper.resolveSinkCapabilities(
                inputType = inputType,
                imeOptions = imeOptions
            )
            assertFalse("Terminal $pkg must disable composing", caps.composing)
            assertTrue("Terminal $pkg must enable rawKeys", caps.rawKeys)
        }
    }

    @Test
    fun unlistedAndEmbedNullPackageVisiblePasswordWithNoActionClassifiesAsTerminal() {
        val packages = listOf("com.example.customssh", "com.termius.fork", null)
        val inputTypes = listOf(0x91, 0x80091)
        val actions = listOf(0, EditorContext.IME_ACTION_NONE, EditorContext.IME_ACTION_UNSPECIFIED)
        packages.forEach { pkg ->
            inputTypes.forEach { inputType ->
                actions.forEach { action ->
                    assertTrue(EditorInfoMapper.isTerminalStyleVisiblePassword(inputType, action))
                    assertFalse(EditorInfoMapper.isPasswordInputType(inputType, action))
                    assertEquals(FieldKind.TERMINAL, EditorInfoMapper.classifyFieldKind(inputType, action))

                    val ctx = EditorInfoMapper.buildEditorContext(
                        packageName = pkg,
                        inputType = inputType,
                        imeOptions = action
                    )
                    assertFalse("Terminal-style visible-password for $pkg must not lock", ctx.isPassword)
                    assertEquals(FieldKind.TERMINAL, ctx.fieldKind)
                    val constraints = ctx.toInputConstraints()
                    assertTrue(constraints.allowChinese)
                    assertEquals(Language.ENGLISH, constraints.initialLanguage)
                    assertTrue(constraints.noLearning)
                    assertEquals(SymbolTabId.CLI, constraints.defaultSymbolTab)

                    val caps = EditorInfoMapper.resolveSinkCapabilities(
                        inputType = inputType,
                        imeOptions = action
                    )
                    assertFalse(caps.composing)
                    assertTrue(caps.rawKeys)
                }

                assertFalse(EditorInfoMapper.isPasswordInputType(inputType))
                assertEquals(FieldKind.TERMINAL, EditorInfoMapper.classifyFieldKind(inputType))
                val defaultCaps = EditorInfoMapper.resolveSinkCapabilities(inputType = inputType)
                assertFalse(defaultCaps.composing)
                assertTrue(defaultCaps.rawKeys)
            }
        }
    }

    @Test
    fun visiblePasswordWithExplicitEditorActionRemainsPasswordField() {
        val actions = listOf(
            EditorContext.IME_ACTION_DONE,
            EditorContext.IME_ACTION_NEXT,
            EditorContext.IME_ACTION_GO,
            EditorContext.IME_ACTION_SEND,
            EditorContext.IME_ACTION_SEARCH,
            EditorContext.IME_ACTION_PREVIOUS
        )
        val packages = listOf("dev.example.auth", "com.vibessh", "de.lobianco.saftssh")
        val inputTypes = listOf(0x91, 0x80091)
        packages.forEach { pkg ->
            inputTypes.forEach { inputType ->
                actions.forEach { action ->
                    val ctx = EditorInfoMapper.buildEditorContext(
                        packageName = pkg,
                        inputType = inputType,
                        imeOptions = action
                    )
                    assertTrue(ctx.isPassword)
                    assertTrue(ctx.incognito)
                    assertEquals(FieldKind.PASSWORD, ctx.fieldKind)
                    val constraints = ctx.toInputConstraints()
                    assertTrue(constraints.allowChinese)
                    assertEquals(Language.ENGLISH, constraints.initialLanguage)
                    assertTrue(constraints.forceNumberRow)
                    assertTrue(constraints.noLearning)
                    val caps = EditorInfoMapper.resolveSinkCapabilities(
                        inputType = inputType,
                        imeOptions = action
                    )
                    assertTrue(caps.composing)
                    assertFalse(caps.rawKeys)
                }
            }
        }
    }

    @Test
    fun maskedPasswordVariationsAlwaysRemainPasswordEvenWithActionNoneOrUnspecified() {
        val maskedTypes = listOf(
            EditorInfoMapper.TYPE_CLASS_TEXT or EditorInfoMapper.TYPE_TEXT_VARIATION_PASSWORD,
            EditorInfoMapper.TYPE_CLASS_TEXT or EditorInfoMapper.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            EditorInfoMapper.TYPE_CLASS_NUMBER or EditorInfoMapper.TYPE_NUMBER_VARIATION_PASSWORD
        )
        val packages = listOf("dev.example.auth", "com.vibessh")
        val actions = listOf(EditorContext.IME_ACTION_NONE, EditorContext.IME_ACTION_UNSPECIFIED)
        packages.forEach { pkg ->
            maskedTypes.forEach { inputType ->
                actions.forEach { action ->
                    val ctx = EditorInfoMapper.buildEditorContext(
                        packageName = pkg,
                        inputType = inputType,
                        imeOptions = action
                    )
                    assertTrue("Masked 0x${inputType.toString(16)} must remain password", ctx.isPassword)
                    assertTrue(ctx.incognito)
                    assertEquals(FieldKind.PASSWORD, ctx.fieldKind)
                    val caps = EditorInfoMapper.resolveSinkCapabilities(
                        inputType = inputType,
                        imeOptions = action
                    )
                    assertTrue(caps.composing)
                    assertFalse(caps.rawKeys)
                }
            }
        }
    }

    @Test
    fun extensionCanTightenTerminalStyleVisiblePasswordToPasswordButCannotRelaxToText() {
        val tightenedCtx = EditorInfoMapper.buildEditorContext(
            packageName = "com.vibessh",
            inputType = 0x91,
            imeOptions = EditorContext.IME_ACTION_NONE,
            rawExtensionJson = """{"version":1,"fieldKind":"password"}"""
        )
        assertEquals(FieldKind.PASSWORD, tightenedCtx.fieldKind)
        assertTrue(tightenedCtx.isPassword)
        val tightenedCaps = EditorInfoMapper.resolveSinkCapabilities(
            inputType = 0x91,
            imeOptions = EditorContext.IME_ACTION_NONE,
            forcePassword = true
        )
        assertTrue(tightenedCaps.composing)
        assertFalse(tightenedCaps.rawKeys)

        val relaxCtx = EditorInfoMapper.buildEditorContext(
            packageName = "com.vibessh",
            inputType = 0x91,
            imeOptions = EditorContext.IME_ACTION_NONE,
            rawExtensionJson = """{"version":1,"fieldKind":"text","noLearning":false}"""
        )
        assertEquals(FieldKind.TERMINAL, relaxCtx.fieldKind)
        assertFalse(relaxCtx.isPassword)
        assertTrue(relaxCtx.toInputConstraints().noLearning)
    }

    @Test
    fun buildEditorContextFallsBackToPrivateImeOptionsWhenExtrasUnavailable() {
        val fallbackCtx = EditorInfoMapper.buildEditorContext(
            packageName = "dev.example.host",
            inputType = EditorInfoMapper.TYPE_CLASS_TEXT,
            imeOptions = 0,
            rawExtensionJson = null,
            privateImeOptions = """nm,dev.duoime.ext.v1={"version":1,"hostName":"FallbackHost","fieldKind":"terminal","allowVoice":false}"""
        )
        assertNotNull(fallbackCtx.extension)
        assertEquals("FallbackHost", fallbackCtx.extension?.hostName)
        assertEquals(FieldKind.TERMINAL, fallbackCtx.fieldKind)
        assertEquals(false, fallbackCtx.extension?.allowVoice)

        val extrasPreferredCtx = EditorInfoMapper.buildEditorContext(
            packageName = "dev.example.host",
            inputType = EditorInfoMapper.TYPE_CLASS_TEXT,
            imeOptions = 0,
            rawExtensionJson = """{"version":1,"hostName":"ExtrasPrimary"}""",
            privateImeOptions = """dev.duoime.ext.v1={"version":1,"hostName":"FallbackHost","fieldKind":"terminal"}"""
        )
        assertEquals("ExtrasPrimary", extrasPreferredCtx.extension?.hostName)
        assertEquals(FieldKind.TEXT, extrasPreferredCtx.fieldKind)
    }

    @Test
    fun noSuggestionsTextFieldSuppressesEnglishSuggestionsWhilePreservingTextFieldAndChineseToggle() {
        val revealedPasswordCtx = EditorInfoMapper.buildEditorContext(
            packageName = "dev.example.browser",
            inputType = EditorInfoMapper.TYPE_CLASS_TEXT or EditorInfoMapper.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
            imeOptions = EditorContext.IME_ACTION_DONE
        )
        assertEquals(FieldKind.TEXT, revealedPasswordCtx.fieldKind)
        assertFalse(revealedPasswordCtx.isPassword)
        assertTrue(revealedPasswordCtx.suppressesEnglishSuggestions())
        assertTrue(revealedPasswordCtx.toInputConstraints().allowChinese)
    }
}
