// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.model

import dev.duoime.core.protocol.ExtensionConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorContextTest {

    @Test
    fun multilineAndUnspecifiedOptionsResolveToNewline() {
        val unspecified = EditorContext(
            inputType = EditorContext.TYPE_CLASS_TEXT or EditorContext.TYPE_TEXT_FLAG_MULTI_LINE,
            imeOptions = EditorContext.IME_ACTION_UNSPECIFIED
        )
        assertEquals(EnterBehavior.Newline, unspecified.resolveEnterBehavior())

        val none = EditorContext(
            inputType = EditorContext.TYPE_CLASS_TEXT or EditorContext.TYPE_TEXT_FLAG_MULTI_LINE,
            imeOptions = EditorContext.IME_ACTION_NONE
        )
        assertEquals(EnterBehavior.Newline, none.resolveEnterBehavior())
    }

    @Test
    fun noEnterActionFlagForcesNewlineEvenWhenActionBitsAreSet() {
        val multiLineChat = EditorContext(
            inputType = EditorContext.TYPE_CLASS_TEXT or EditorContext.TYPE_TEXT_FLAG_MULTI_LINE,
            imeOptions = EditorContext.IME_ACTION_SEND or EditorContext.IME_FLAG_NO_ENTER_ACTION
        )
        assertEquals(EnterBehavior.Newline, multiLineChat.resolveEnterBehavior())

        val notesDone = EditorContext(
            inputType = EditorContext.TYPE_CLASS_TEXT or EditorContext.TYPE_TEXT_FLAG_IME_MULTI_LINE,
            imeOptions = EditorContext.IME_ACTION_DONE or EditorContext.IME_FLAG_NO_ENTER_ACTION
        )
        assertEquals(EnterBehavior.Newline, notesDone.resolveEnterBehavior())
    }

    @Test
    fun explicitSearchAndSendActionsMaskOutHighFlags() {
        val search = EditorContext(
            inputType = EditorContext.TYPE_CLASS_TEXT,
            imeOptions = EditorContext.IME_ACTION_SEARCH or EditorContext.IME_FLAG_NO_EXTRACT_UI
        )
        assertEquals(EnterBehavior.EditorAction(EditorContext.IME_ACTION_SEARCH), search.resolveEnterBehavior())

        val send = EditorContext(
            inputType = EditorContext.TYPE_CLASS_TEXT,
            imeOptions = EditorContext.IME_ACTION_SEND or EditorContext.IME_FLAG_NO_EXTRACT_UI
        )
        assertEquals(EnterBehavior.EditorAction(EditorContext.IME_ACTION_SEND), send.resolveEnterBehavior())
    }

    @Test
    fun supportsNewlineAdaptsToMultilineSingleLineActionAndSpecialFields() {
        val multiLineChatWithSend = EditorContext(
            inputType = EditorContext.TYPE_CLASS_TEXT or EditorContext.TYPE_TEXT_FLAG_MULTI_LINE,
            imeOptions = EditorContext.IME_ACTION_SEND
        )
        assertTrue(multiLineChatWithSend.supportsNewline())
        assertEquals(
            EnterBehavior.EditorAction(EditorContext.IME_ACTION_SEND),
            multiLineChatWithSend.resolveEnterBehavior()
        )

        val multiLineChatNoEnterAction = EditorContext(
            inputType = EditorContext.TYPE_CLASS_TEXT or EditorContext.TYPE_TEXT_FLAG_MULTI_LINE,
            imeOptions = EditorContext.IME_ACTION_SEND or EditorContext.IME_FLAG_NO_ENTER_ACTION
        )
        assertTrue(multiLineChatNoEnterAction.supportsNewline())

        val singleLineSearch = EditorContext(
            inputType = EditorContext.TYPE_CLASS_TEXT,
            imeOptions = EditorContext.IME_ACTION_SEARCH
        )
        assertFalse(singleLineSearch.supportsNewline())

        val unspecifiedWebViewOrPlainText = EditorContext(
            inputType = EditorContext.TYPE_CLASS_TEXT,
            imeOptions = EditorContext.IME_ACTION_UNSPECIFIED
        )
        assertTrue(unspecifiedWebViewOrPlainText.supportsNewline())

        val uriWithGo = EditorContext(
            fieldKind = FieldKind.URI,
            imeOptions = EditorContext.IME_ACTION_GO
        )
        assertFalse(uriWithGo.supportsNewline())
        assertFalse(EditorContext(fieldKind = FieldKind.EMAIL).supportsNewline())
        assertFalse(
            EditorContext(
                inputType = EditorContext.TYPE_CLASS_TEXT or EditorContext.TYPE_TEXT_FLAG_MULTI_LINE,
                isPassword = true,
                fieldKind = FieldKind.PASSWORD
            ).supportsNewline()
        )
        assertFalse(EditorContext(fieldKind = FieldKind.NUMBER).supportsNewline())
        val terminalDone = EditorContext(
            fieldKind = FieldKind.TERMINAL,
            imeOptions = EditorContext.IME_ACTION_DONE
        )
        assertTrue(terminalDone.supportsNewline())

        // Fail-closed: raw un-preclassified numeric inputType & host ExtensionConfig.fieldKind tighten newline support
        assertFalse(EditorContext(inputType = EditorContext.TYPE_CLASS_NUMBER).supportsNewline())
        assertFalse(EditorContext(inputType = EditorContext.TYPE_CLASS_PHONE).supportsNewline())
        assertFalse(EditorContext(inputType = EditorContext.TYPE_CLASS_DATETIME).supportsNewline())
        for (restricted in listOf(FieldKind.PASSWORD, FieldKind.URI, FieldKind.EMAIL, FieldKind.NUMBER)) {
            val extTightened = EditorContext(
                inputType = EditorContext.TYPE_CLASS_TEXT or EditorContext.TYPE_TEXT_FLAG_MULTI_LINE,
                fieldKind = FieldKind.TEXT,
                extension = ExtensionConfig(fieldKind = restricted)
            )
            assertFalse("Expected $restricted extension hint to disable newline", extTightened.supportsNewline())
        }
        val overrideRestricted = EditorContext(
            inputType = EditorContext.TYPE_CLASS_TEXT or EditorContext.TYPE_TEXT_FLAG_MULTI_LINE,
            fieldKind = FieldKind.TEXT
        )
        assertFalse(overrideRestricted.supportsNewline(FieldKind.URI))
        assertFalse(overrideRestricted.supportsNewline(FieldKind.PASSWORD))
    }
}
