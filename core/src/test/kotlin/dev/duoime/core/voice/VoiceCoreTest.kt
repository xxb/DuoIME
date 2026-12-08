// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.voice

import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.KeyboardNavReducer
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.core.model.SessionState
import dev.duoime.core.model.deriveKeyboardState
import dev.duoime.core.model.toInputConstraints
import dev.duoime.core.protocol.ExtensionConfig
import dev.duoime.core.protocol.ExtensionConfigParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCoreTest {

    @Test
    fun resolveVoiceLockoutFollowsInputFirstUserIncognitoAndHostPolicy() {
        val basePrefs = KeyboardPrefs()
        val session = SessionState(panel = KeyboardPanel.PRIMARY)

        // Normal text field -> NONE
        val normalCtx = EditorContext(packageName = "com.example.notes", fieldKind = FieldKind.TEXT)
        val normalDerived = deriveKeyboardState(basePrefs, session, normalCtx.toInputConstraints())
        assertEquals(VoiceLockoutReason.NONE, resolveVoiceLockoutReason(normalDerived, normalCtx))

        // Host explicitly disables voice -> HOST_DISABLED
        val hostDisabledCtx = normalCtx.copy(extension = ExtensionConfig(allowVoice = false))
        val hostDisabledDerived = deriveKeyboardState(basePrefs, session, hostDisabledCtx.toInputConstraints())
        assertEquals(VoiceLockoutReason.HOST_DISABLED, resolveVoiceLockoutReason(hostDisabledDerived, hostDisabledCtx))

        // Password field keeps voice unlocked when user incognito is off (host allowVoice=false still blocks)
        val pwCtx = EditorContext(
            isPassword = true,
            fieldKind = FieldKind.PASSWORD
        )
        val pwDerived = deriveKeyboardState(basePrefs, session, pwCtx.toInputConstraints())
        assertEquals(VoiceLockoutReason.NONE, resolveVoiceLockoutReason(pwDerived, pwCtx))

        val pwHostDisabledCtx = pwCtx.copy(extension = ExtensionConfig(allowVoice = false))
        val pwHostDisabledDerived = deriveKeyboardState(basePrefs, session, pwHostDisabledCtx.toInputConstraints())
        assertEquals(
            VoiceLockoutReason.HOST_DISABLED,
            resolveVoiceLockoutReason(pwHostDisabledDerived, pwHostDisabledCtx)
        )

        // Terminal & editor-side noLearning keep voice unlocked when user incognito is off
        val termCtx = EditorContext(fieldKind = FieldKind.TERMINAL)
        val termDerived = deriveKeyboardState(basePrefs, session, termCtx.toInputConstraints())
        assertEquals(VoiceLockoutReason.NONE, resolveVoiceLockoutReason(termDerived, termCtx))

        val editorIncognitoCtx = normalCtx.copy(
            incognito = true,
            extension = ExtensionConfig(allowVoice = true, noLearning = true)
        )
        val editorIncognitoDerived = deriveKeyboardState(basePrefs, session, editorIncognitoCtx.toInputConstraints())
        assertEquals(VoiceLockoutReason.NONE, resolveVoiceLockoutReason(editorIncognitoDerived, editorIncognitoCtx))

        // User manual incognito ALWAYS locks out (overriding allowVoice=true and across PASSWORD/TERMINAL/null)
        val userIncognitoPrefs = basePrefs.copy(incognito = true)
        val userIncognitoDerived = deriveKeyboardState(
            userIncognitoPrefs,
            session,
            normalCtx.copy(extension = ExtensionConfig(allowVoice = true)).toInputConstraints()
        )
        assertEquals(
            VoiceLockoutReason.INCOGNITO,
            resolveVoiceLockoutReason(
                userIncognitoDerived,
                normalCtx.copy(extension = ExtensionConfig(allowVoice = true))
            )
        )
        val pwIncognitoDerived = deriveKeyboardState(userIncognitoPrefs, session, pwCtx.toInputConstraints())
        assertEquals(VoiceLockoutReason.INCOGNITO, resolveVoiceLockoutReason(pwIncognitoDerived, pwCtx))
        val termIncognitoDerived = deriveKeyboardState(userIncognitoPrefs, session, termCtx.toInputConstraints())
        assertEquals(VoiceLockoutReason.INCOGNITO, resolveVoiceLockoutReason(termIncognitoDerived, termCtx))
        assertEquals(VoiceLockoutReason.INCOGNITO, resolveVoiceLockoutReason(userIncognitoDerived, hostDisabledCtx))
        assertEquals(VoiceLockoutReason.INCOGNITO, resolveVoiceLockoutReason(userIncognitoDerived, null))
        assertEquals(VoiceLockoutReason.NONE, resolveVoiceLockoutReason(pwDerived, null))
    }

    @Test
    fun extensionConfigParserParsesAllowVoiceFailSoftAndPreservesCoreConfig() {
        val allowFalse = ExtensionConfigParser.parse("""{"version":1,"allowVoice":false}""")
        assertEquals(false, allowFalse?.allowVoice)

        val allowTrue = ExtensionConfigParser.parse("""{"version":1,"allowVoice":true}""")
        assertEquals(true, allowTrue?.allowVoice)

        // Wrong-typed string falls back per-field to null without discarding valid config
        val wrongType = ExtensionConfigParser.parse("""{"version":1,"hostName":"Notes","allowVoice":"false"}""")
        assertEquals("Notes", wrongType?.hostName)
        assertNull(wrongType?.allowVoice)

        val omitted = ExtensionConfigParser.parse("""{"version":1}""")
        assertNull(omitted?.allowVoice)
    }

    @Test
    fun postProcessorStripsAsrTagsAndEnforcesStrictSinglePassNonIdempotentS2t() {
        // Simulate non-idempotent OpenCC mapping: 干扰 -> 干擾, re-running maps 干 -> 幹!
        val nonIdempotentS2t: (String) -> String = { input ->
            if (input.contains("干扰")) {
                input.replace("干扰", "干擾")
            } else {
                input.replace("干", "幹")
            }
        }

        val rawWithTags = "<|zh|><|NEUTRAL|><|Speech|><|withitn|>  干扰\u202E  test\nline  "
        val (canonical, traditional) = VoiceTranscriptPostProcessor.processRawTranscript(
            raw = rawWithTags,
            targetVariant = ChineseVariant.TRADITIONAL,
            s2tTransform = nonIdempotentS2t
        )
        assertEquals("干扰 test line", canonical)
        assertEquals("干擾 test line", traditional)

        // Toggling Simplified -> Traditional again from preserved canonical never double-converts
        val simplified = VoiceTranscriptPostProcessor.applySinglePassVariant(
            cleanedText = canonical,
            targetVariant = ChineseVariant.SIMPLIFIED,
            s2tTransform = nonIdempotentS2t
        )
        assertEquals("干扰 test line", simplified)
        val traditionalAgain = VoiceTranscriptPostProcessor.applySinglePassVariant(
            cleanedText = canonical,
            targetVariant = ChineseVariant.TRADITIONAL,
            s2tTransform = nonIdempotentS2t
        )
        assertEquals("干擾 test line", traditionalAgain)

        // Stage-2 LLM polish already returned Traditional -> skip S2T completely!
        val llmPolished = VoiceTranscriptPostProcessor.applySinglePassVariant(
            cleanedText = "干擾 test line",
            targetVariant = ChineseVariant.TRADITIONAL,
            alreadyInTargetVariant = true,
            s2tTransform = nonIdempotentS2t
        )
        assertEquals("干擾 test line", llmPolished)

        // Trailing sentence-final periods are stripped while internal punctuation, ?, !, ellipses, and initialisms stay
        assertEquals("今天天气很好", VoiceTranscriptPostProcessor.cleanRawTranscript("今天天气很好。"))
        assertEquals("今天天气很好，出去走走", VoiceTranscriptPostProcessor.cleanRawTranscript("今天天气很好，出去走走。 "))
        assertEquals("Hello world", VoiceTranscriptPostProcessor.cleanRawTranscript("Hello world."))
        assertEquals("你好吗？", VoiceTranscriptPostProcessor.cleanRawTranscript("你好吗？"))
        assertEquals("太棒了！", VoiceTranscriptPostProcessor.cleanRawTranscript("太棒了！"))
        assertEquals("等等...", VoiceTranscriptPostProcessor.cleanRawTranscript("等等..."))
        assertEquals("等等……", VoiceTranscriptPostProcessor.cleanRawTranscript("等等……"))
        assertEquals("U.S.", VoiceTranscriptPostProcessor.cleanRawTranscript("U.S."))
        assertEquals("v1.2.3", VoiceTranscriptPostProcessor.cleanRawTranscript("v1.2.3"))
        assertEquals("", VoiceTranscriptPostProcessor.cleanRawTranscript("。"))
    }

    @Test
    fun voiceContractsStateAndReducerHandleInlineVoiceHelpersCleanly() {
        val prefs = KeyboardPrefs()
        val constraints = EditorContext(fieldKind = FieldKind.NUMBER).toInputConstraints()
        val opened = KeyboardNavReducer.openPanel(prefs, SessionState(), constraints, KeyboardPanel.SKETCH)
        val derived = deriveKeyboardState(opened.prefs, opened.session, constraints)
        assertEquals(KeyboardPanel.SKETCH, derived.panel)
        assertFalse(derived.panelLocked)
        assertFalse(derived.candidatesExpanded)

        // Closing returns to forced NUMBER base panel without clobbering prefs
        val closed = KeyboardNavReducer.closePanel(opened.prefs, opened.session, constraints)
        assertEquals(KeyboardPanel.NUMBER, deriveKeyboardState(closed.prefs, closed.session, constraints).panel)
        assertEquals(prefs, closed.prefs)

        // VoiceRecognitionRequest equality compares PCM contents properly
        val req1 = VoiceRecognitionRequest(shortArrayOf(1, -2, 3))
        val req2 = VoiceRecognitionRequest(shortArrayOf(1, -2, 3))
        val req3 = VoiceRecognitionRequest(shortArrayOf(1, -2, 4))
        assertEquals(req1, req2)
        assertEquals(req1.hashCode(), req2.hashCode())
        assertNotEquals(req1, req3)

        // VoicePanelState derived helpers
        val idle = VoicePanelState(phase = VoicePhase.IDLE)
        assertFalse(idle.isBusy)
        assertFalse(idle.showsInlineStrip)
        assertTrue(idle.copy(lastAutoInsertedText = "你好").showsInlineStrip)
        assertTrue(idle.copy(permissionGrantedNotice = true).showsInlineStrip)
        assertTrue(VoicePanelState(phase = VoicePhase.RECORDING).isBusy)
        assertTrue(VoicePanelState(phase = VoicePhase.TRANSCRIBING).isBusy)
        assertTrue(VoicePanelState(phase = VoicePhase.POLISHING).isBusy)
        assertTrue(VoicePanelState(phase = VoicePhase.ERROR).showsInlineStrip)

        val nearLimit = VoicePanelState(phase = VoicePhase.RECORDING, elapsedMs = 50_000L)
        assertTrue(nearLimit.isNearLimit)
        assertFalse(nearLimit.copy(elapsedMs = 49_999L).isNearLimit)
        assertFalse(VoicePanelState.UNAVAILABLE.available)
    }
}
