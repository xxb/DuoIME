// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.InputSink
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.CandidatePaging
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.HostModifiers
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.Language
import dev.duoime.core.model.QuickPin
import dev.duoime.core.model.SinkCapabilities
import dev.duoime.core.protocol.ExtensionActionType
import dev.duoime.core.protocol.ExtensionToolbarButton
import dev.duoime.core.sketch.SketchPoint
import dev.duoime.engine.lite.LiteInputEngine
import dev.duoime.ui.sketch.SketchBoardState
import dev.duoime.ui.theme.DuoThemePreset
import java.util.Locale
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EmbeddedHostContractTest {

    private class TerminalRecordingSink : InputSink {
        override val capabilities: SinkCapabilities = SinkCapabilities.TERMINAL
        val events = mutableListOf<String>()

        override fun commitText(text: CharSequence) {
            events += "commit:$text"
        }

        override fun setComposing(text: CharSequence?) {
            events += "compose:${text ?: "<clear>"}"
        }

        override fun deleteBackward(count: Int) {
            events += "delete:$count"
        }

        override fun sendKey(keyCode: Int, metaState: Int) {
            events += "key:$keyCode:$metaState"
        }

        override fun performEditorAction(action: Int) {
            events += "action:$action"
        }

        override fun sendHostCommand(id: String, payload: String): Boolean {
            events += "host:$id:$payload"
            return true
        }
    }

    @Test
    fun embedChromePolicyAndHostChromeHonorHostOwnedHeightAndCapabilities() {
        val policy = ChromePolicy.EMBED_DEFAULT.copy(
            pins = listOf(QuickPin.HEIGHT, QuickPin.SCHEME_SWITCH),
            hostOwnsHeight = true
        )
        assertEquals(listOf(QuickPin.SCHEME_SWITCH), policy.resolvedPins())
        assertEquals(
            CandidatePaging.PAGED,
            ChromePolicy(themePreset = DuoThemePreset.EINK).resolvedCandidatePaging(null)
        )
        assertEquals(
            CandidatePaging.SCROLL,
            ChromePolicy(themePreset = DuoThemePreset.DARK).resolvedCandidatePaging(null)
        )

        val none = HostChrome.NONE
        assertFalse(none.canSwapScreen)
        assertFalse(none.canSwitchIme)
        assertFalse(none.showDismiss)
        assertFalse(none.canUseVoice)

        assertNull(ChromePolicy.EMBED_DEFAULT.uiLocale)
        assertNull(ChromePolicy.APP_DEFAULT.uiLocale)
        val enPolicy = ChromePolicy.EMBED_DEFAULT.copy(uiLocale = Locale.ENGLISH)
        assertEquals("en", enPolicy.uiLocale?.toLanguageTag())
        val twPolicy = ChromePolicy.APP_DEFAULT.copy(uiLocale = Locale.forLanguageTag("zh-TW"))
        assertEquals("zh-TW", twPolicy.uiLocale?.toLanguageTag())
    }

    @Test
    fun terminalHostContractHandlesTextCommitFeedbackModifiersAndExtensionButtons() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = TerminalRecordingSink()
        val feedbackKeys = mutableListOf<FeedbackKey>()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                externalWhiteboardBoard = SketchBoardState()
            ),
            engineFactory = { LiteInputEngine.createDefault() },
            hostCallbacks = KeyboardHostCallbacks(onFeedbackKey = { feedbackKeys += it })
        )
        controller.attachSink(sink)
        controller.updateEditorContext(
            EditorContext(packageName = "dev.example.terminal", fieldKind = FieldKind.TERMINAL)
        )
        controller.setLanguage(Language.ENGLISH)
        advanceUntilIdle()

        sink.events.clear()
        feedbackKeys.clear()

        val keyA = KeyAction.Engine(KeyCodes.keysymForChar('a'))
        val feedbackA = FeedbackKey(action = keyA, label = "a", zone = FeedbackZone.LETTER)
        controller.onKeyPressDown(feedbackA)
        controller.dispatchKeyAction(keyA)
        advanceUntilIdle()
        assertEquals(listOf("commit:a"), sink.events)
        assertEquals(listOf(feedbackA), feedbackKeys)

        sink.events.clear()
        controller.setHostModifiers(ctrl = true)
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('c')))
        advanceUntilIdle()
        assertEquals(HostModifiers(ctrl = true), controller.uiState.value.hostModifiers)
        assertEquals(listOf("key:${KeyCodes.KEYCODE_C}:${KeyCodes.META_CTRL_ON}"), sink.events)

        sink.events.clear()
        controller.setHostModifiers()
        controller.dispatchExtensionButton(
            ExtensionToolbarButton(
                id = "esc",
                label = "ESC",
                actionType = ExtensionActionType.SEND_KEY,
                value = KeyCodes.KEYCODE_ESCAPE.toString()
            )
        )
        controller.dispatchExtensionButton(
            ExtensionToolbarButton(
                id = "pipe",
                label = "|",
                actionType = ExtensionActionType.SEND_TEXT,
                value = "|"
            )
        )
        advanceUntilIdle()
        assertEquals(
            listOf(
                "key:${KeyCodes.KEYCODE_ESCAPE}:0",
                "commit:|"
            ),
            sink.events
        )

        controller.close()
        advanceUntilIdle()
    }

    @Test
    fun externalWhiteboardStateSurvivesEmbeddedSessionResets() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val externalBoard = SketchBoardState()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                externalWhiteboardBoard = externalBoard
            ),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        advanceUntilIdle()

        assertSame(externalBoard, controller.whiteboardBoardState)
        assertNotSame(externalBoard, controller.handwritingBoardState)

        externalBoard.beginStroke(SketchPoint(0.1f, 0.2f))
        externalBoard.moveStroke(SketchPoint(0.8f, 0.6f))
        externalBoard.finishStroke()
        assertEquals(1, externalBoard.strokes.size)

        controller.updateEditorContext(EditorContext(packageName = "dev.example.other"), restarting = false)
        controller.reset()
        advanceUntilIdle()

        assertSame(externalBoard, controller.whiteboardBoardState)
        assertEquals(1, externalBoard.strokes.size)

        controller.close()
        advanceUntilIdle()
    }

    @Test
    fun hostChromeFeedbackTogglesProjectIntoSurfaceStateAndDispatchSynchronously() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        advanceUntilIdle()

        val disabledSurface = buildSurfaceState(
            state = controller.uiState.value,
            chromePolicy = ChromePolicy.EMBED_DEFAULT,
            hostChrome = HostChrome.NONE,
            effectiveHostLangPlacement = dev.duoime.core.model.LangKeyPlacement.TOOLBAR
        )
        assertFalse(disabledSurface.canToggleHaptic)
        assertFalse(disabledSurface.canToggleSound)

        var hapticToggles = 0
        var soundToggles = 0
        val chrome = HostChrome(
            hapticEnabled = false,
            onToggleHaptic = { hapticToggles++ },
            soundEnabled = true,
            onToggleSound = { soundToggles++ }
        )
        val enabledSurface = buildSurfaceState(
            state = controller.uiState.value,
            chromePolicy = ChromePolicy.EMBED_DEFAULT,
            hostChrome = chrome,
            effectiveHostLangPlacement = dev.duoime.core.model.LangKeyPlacement.TOOLBAR
        )
        assertTrue(enabledSurface.canToggleHaptic)
        assertFalse(enabledSurface.hapticEnabled)
        assertTrue(enabledSurface.canToggleSound)
        assertTrue(enabledSurface.soundEnabled)

        val callbacks = buildKeyboardCallbacks(
            controller = controller,
            hostChromeState = androidx.compose.runtime.mutableStateOf(chrome),
            preDispatchState = androidx.compose.runtime.mutableStateOf(SessionPreDispatch.NONE)
        )
        callbacks.onKeyAction(dev.duoime.core.model.KeyAction.ToggleHaptic)
        callbacks.onKeyAction(dev.duoime.core.model.KeyAction.ToggleSound)
        assertEquals(1, hapticToggles)
        assertEquals(1, soundToggles)

        controller.close()
        advanceUntilIdle()
    }
}
