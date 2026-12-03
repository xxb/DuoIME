// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.duoime.core.engine.CursorTextWindow
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.CandidatePaging
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.core.model.LangKeyPlacement
import dev.duoime.core.model.QuickPin
import dev.duoime.core.model.SinkCapabilities
import dev.duoime.core.model.SymbolTabId
import dev.duoime.core.model.ToolbarMode
import dev.duoime.core.protocol.ExtensionConfig
import dev.duoime.engine.lite.LiteInputEngine
import dev.duoime.ui.sketch.DuoDarkSketchPalette
import dev.duoime.ui.sketch.DuoEinkSketchPalette
import dev.duoime.ui.theme.DuoDarkColors
import dev.duoime.ui.theme.DuoDefaultDimensions
import dev.duoime.ui.theme.DuoDimensionTokens
import dev.duoime.ui.theme.DuoThemePreset
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DuoImeEmbedSdkTest {

    private class RecordingEmbedBridge(
        var selectionSnapshot: EmbedSelectionSnapshot? = null,
        var onCommitText: (() -> Unit)? = null,
        var onFinishComposing: (() -> Unit)? = null
    ) : EmbedConnectionBridge {
        val calls = mutableListOf<String>()
        var readSelectionCount: Int = 0
        var cursorWindow: CursorTextWindow? = null

        override fun getCursorTextWindow(maxAround: Int): CursorTextWindow? = cursorWindow

        override fun setSelection(start: Int, end: Int): Boolean {
            calls += "setSelection:$start:$end"
            cursorWindow = cursorWindow?.let { w ->
                w.copy(selectionStart = start - w.windowStartOffset, selectionEnd = end - w.windowStartOffset)
            }
            return true
        }

        override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
            calls += "commit:$text:$newCursorPosition"
            onCommitText?.invoke()
            return true
        }

        override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
            calls += "compose:$text:$newCursorPosition"
            return true
        }

        override fun finishComposingText(): Boolean {
            calls += "finish"
            onFinishComposing?.invoke()
            return true
        }

        override fun sendDownUpKeyEvent(keyCode: Int, metaState: Int): Boolean {
            calls += "key:$keyCode:$metaState"
            return true
        }

        override fun performEditorAction(editorAction: Int): Boolean {
            calls += "action:$editorAction"
            return true
        }

        override fun performPrivateCommand(action: String, payload: String): Boolean {
            calls += "cmd:$action:$payload"
            return true
        }

        override fun commitContent(uri: String, mime: String, label: String?): Boolean {
            calls += "commitContent:$uri:$mime:${label.orEmpty()}"
            return true
        }

        override fun readSelectionSnapshot(): EmbedSelectionSnapshot? {
            readSelectionCount++
            return selectionSnapshot
        }
    }

    @Test
    fun embedInputConnectionSinkHandlesComposingCommitDeleteKeysAndDisconnectCleanup() {
        val bridge = RecordingEmbedBridge()
        val sink = EmbedInputConnectionSink(connectionProvider = { bridge })

        sink.setComposing("ni")
        sink.setComposing(null)
        sink.setComposing("hao")
        sink.commitText("好")
        // Already committed -> disconnect must NOT send redundant finishComposingText
        sink.finishComposingOnDisconnect()

        sink.setComposing("shi")
        sink.finishComposingOnDisconnect()

        sink.deleteBackward(2)
        sink.sendKey(KeyCodes.KEYCODE_ENTER, 0)
        sink.performEditorAction(EditorContext.IME_ACTION_SEND)
        assertTrue(sink.sendHostCommand("esc", "1"))
        assertTrue(
            sink.commitImage("content://dev.duoime.app.fileprovider/sketch_exports/a.png", "image/png", "Sketch")
        )
        assertFalse(sink.commitImage("", "image/png", "Sketch"))
        assertFalse(sink.commitImage("content://a", "", "Sketch"))

        assertEquals(
            listOf(
                "compose:ni:1",
                "compose::1",
                "finish",
                "compose:hao:1",
                "commit:好:1",
                "compose:shi:1",
                "finish",
                "key:${KeyCodes.KEYCODE_DEL}:0",
                "key:${KeyCodes.KEYCODE_DEL}:0",
                "key:${KeyCodes.KEYCODE_ENTER}:0",
                "action:${EditorContext.IME_ACTION_SEND}",
                "cmd:${EmbedInputConnectionSink.PRIVATE_CMD_PREFIX}esc:1",
                "commitContent:content://dev.duoime.app.fileprovider/sketch_exports/a.png:image/png:Sketch"
            ),
            bridge.calls
        )

        // Terminal capabilities suppress setComposing
        bridge.calls.clear()
        sink.updateCapabilities(SinkCapabilities.TERMINAL)
        sink.setComposing("ls")
        sink.finishComposingOnDisconnect()
        assertTrue(bridge.calls.isEmpty())

        // Standard editor uses setSelection for DPAD and swallows boundaries cleanly
        bridge.calls.clear()
        sink.updateCapabilities(SinkCapabilities.STANDARD_IME)
        bridge.cursorWindow = CursorTextWindow("ab", windowStartOffset = 0, selectionStart = 1, selectionEnd = 1)
        sink.sendKey(KeyCodes.KEYCODE_DPAD_LEFT, 0)
        sink.sendKey(KeyCodes.KEYCODE_DPAD_LEFT, 0)
        assertEquals(listOf("setSelection:0:0"), bridge.calls)
    }

    @Test
    fun chromePolicyAndHostChromeResolveCapabilitiesAndEinkPagedDefault() {
        assertEquals(listOf(QuickPin.SCHEME_SWITCH), ChromePolicy.EMBED_DEFAULT.pins)
        assertEquals(
            listOf(
                QuickPin.SKETCH,
                QuickPin.VOICE,
                QuickPin.SCHEME_SWITCH,
                QuickPin.CLIPBOARD,
                QuickPin.SWAP_SCREEN
            ),
            ChromePolicy.APP_DEFAULT.pins
        )
        assertEquals(LangKeyPlacement.TOOLBAR, ChromePolicy.EMBED_DEFAULT.langKeyPlacement)
        assertEquals(LangKeyPlacement.TOOLBAR, ChromePolicy.APP_DEFAULT.langKeyPlacement)

        val darkPolicy = ChromePolicy(themePreset = DuoThemePreset.DARK)
        val einkPolicy = ChromePolicy(themePreset = DuoThemePreset.EINK)
        val explicitScrollOnEink = ChromePolicy(
            themePreset = DuoThemePreset.EINK,
            candidatePaging = CandidatePaging.SCROLL
        )

        assertEquals(CandidatePaging.SCROLL, darkPolicy.resolvedCandidatePaging(derivedOverride = null))
        assertEquals(CandidatePaging.PAGED, darkPolicy.resolvedCandidatePaging(derivedOverride = CandidatePaging.PAGED))
        assertEquals(CandidatePaging.PAGED, einkPolicy.resolvedCandidatePaging(derivedOverride = null))
        assertEquals(
            CandidatePaging.SCROLL,
            einkPolicy.resolvedCandidatePaging(derivedOverride = CandidatePaging.SCROLL)
        )
        assertEquals(
            CandidatePaging.SCROLL,
            explicitScrollOnEink.resolvedCandidatePaging(derivedOverride = CandidatePaging.PAGED)
        )

        assertFalse(HostChrome.NONE.canSwapScreen)
        assertFalse(HostChrome.NONE.canSwitchIme)
        assertFalse(HostChrome.NONE.showDismiss)
        assertFalse(HostChrome.NONE.canUseClipboard)
        assertNull(HostChrome.NONE.onRequestSketchExport)
        assertNull(HostChrome.NONE.onPasteSketchBackground)
        assertNull(HostChrome.NONE.onPickSketchBackground)
        assertFalse(HostChrome.NONE.canCommitSketchImage)
        assertFalse(HostChrome.NONE.allowSketchSendFallback)
        assertFalse(HostChrome.NONE.canUseVoice)
        assertNull(HostChrome.NONE.onVoiceEvent)

        val partial = HostChrome(onDismiss = {})
        assertFalse(partial.canSwapScreen)
        assertFalse(partial.canSwitchIme)
        assertTrue(partial.showDismiss)
        assertFalse(partial.canUseClipboard)

        val full = HostChrome(onSwapScreen = {}, onSwitchIme = {}, onDismiss = {}, canUseClipboard = true)
        assertTrue(full.canSwapScreen)
        assertTrue(full.canSwitchIme)
        assertTrue(full.showDismiss)
        assertTrue(full.canUseClipboard)
    }

    @Test
    fun updateHostPolicySetsDefaultsWithoutOverridingExplicitEditorExtensionOverrides() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        advanceUntilIdle()

        // Host policy sets HOST lang key placement and CLI default symbol tab
        controller.updateHostPolicy(
            langKeyPlacement = LangKeyPlacement.HOST,
            initialSymbolTab = SymbolTabId.CLI
        )
        advanceUntilIdle()
        assertEquals(LangKeyPlacement.HOST, controller.uiState.value.derived.langKeyPlacement)
        assertEquals(SymbolTabId.CLI, controller.uiState.value.derived.symbolTab)
        assertTrue(
            "HOST placement must omit ToggleLanguage on QWERTY",
            controller.uiState.value.activeLayout.rows.flattenKeys().none { it.action == KeyAction.ToggleLanguage }
        )

        // Opening SYMBOL panel picks up host policy's initialSymbolTab
        controller.openPanel(KeyboardPanel.SYMBOL)
        advanceUntilIdle()
        assertEquals(SymbolTabId.CLI, controller.uiState.value.derived.symbolTab)
        controller.closePanel()

        // Explicit dev.duoime.ext.v1 EditorInfo overrides MUST win over host policy
        controller.updateEditorContext(
            EditorContext(
                packageName = "dev.example.host",
                fieldKind = FieldKind.TEXT,
                extension = ExtensionConfig(
                    langKeyPlacement = LangKeyPlacement.GRID,
                    defaultSymbolTab = SymbolTabId.PAIR
                )
            )
        )
        advanceUntilIdle()
        assertEquals(LangKeyPlacement.GRID, controller.uiState.value.derived.langKeyPlacement)
        assertEquals(SymbolTabId.PAIR, controller.uiState.value.derived.symbolTab)
        assertTrue(
            controller.uiState.value.activeLayout.rows.flattenKeys().any { it.action == KeyAction.ToggleLanguage }
        )

        // Explicit extension defaultSymbolTab=COMMON also wins over hostPolicy initialSymbolTab=CLI
        controller.updateEditorContext(
            EditorContext(
                packageName = "dev.example.host2",
                fieldKind = FieldKind.TEXT,
                extension = ExtensionConfig(defaultSymbolTab = SymbolTabId.COMMON)
            )
        )
        advanceUntilIdle()
        assertEquals(SymbolTabId.COMMON, controller.uiState.value.derived.symbolTab)
        assertEquals(LangKeyPlacement.HOST, controller.uiState.value.derived.langKeyPlacement)

        // TOOLBAR placement under FULL omits grid ToggleLanguage; under CANDIDATE_ONLY / NONE falls back to GRID
        controller.updateHostPolicy(
            langKeyPlacement = LangKeyPlacement.TOOLBAR,
            toolbarMode = ToolbarMode.FULL
        )
        advanceUntilIdle()
        assertEquals(LangKeyPlacement.TOOLBAR, controller.uiState.value.derived.langKeyPlacement)
        assertTrue(
            controller.uiState.value.activeLayout.rows.flattenKeys().none { it.action == KeyAction.ToggleLanguage }
        )

        controller.updateHostPolicy(
            langKeyPlacement = LangKeyPlacement.TOOLBAR,
            toolbarMode = ToolbarMode.CANDIDATE_ONLY
        )
        advanceUntilIdle()
        assertEquals(LangKeyPlacement.GRID, controller.uiState.value.derived.langKeyPlacement)
        assertTrue(
            controller.uiState.value.activeLayout.rows.flattenKeys().any { it.action == KeyAction.ToggleLanguage }
        )
        controller.close()
    }

    @Test
    fun interceptDuoTextInputSessionDelegatesWhenDisabledAndCleansUpOnCancelWhenEnabled() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        val imeState = DuoImeState(controller)
        advanceUntilIdle()

        // 1) enabled = false delegates directly to nextHandler without activating session
        var delegated = false
        var bindingCreated = false
        val disabledJob = launch {
            try {
                interceptDuoTextInputSession(
                    enabled = false,
                    state = imeState,
                    createBinding = {
                        bindingCreated = true
                        error("Must not create binding when disabled")
                    },
                    delegateToNext = {
                        delegated = true
                        throw CancellationException("delegated-done")
                    }
                )
            } catch (_: CancellationException) {
                // Expected termination from test delegate
            }
        }
        runCurrent()
        assertTrue(delegated)
        assertFalse(bindingCreated)
        assertFalse(imeState.isInputSessionActive.value)
        assertNull(imeState.activeSink)
        disabledJob.cancel()

        // 2) enabled = true binds sink & EditorContext, tracks active session, flushes & detaches on cancel
        val bridge = RecordingEmbedBridge()
        val sink = EmbedInputConnectionSink(connectionProvider = { bridge })
        val editorCtx = EmbedEditorInfoMapper.buildEditorContext(
            packageName = "dev.example.embed",
            inputType = EmbedEditorInfoMapper.TYPE_CLASS_TEXT,
            imeOptions = EditorContext.IME_ACTION_GO
        )
        val sessionJob = launch {
            interceptDuoTextInputSession(
                enabled = true,
                state = imeState,
                createBinding = { TextInputSessionBinding(editorCtx, sink) },
                delegateToNext = { error("Must not delegate when enabled") }
            )
        }
        runCurrent()
        advanceUntilIdle()

        assertTrue(imeState.isInputSessionActive.value)
        assertEquals(sink, imeState.activeSink)
        assertEquals(FieldKind.TEXT, imeState.uiState.value.derived.fieldKind)

        // Drive real Chinese composition through controller, then cancel intercepted session ->
        // bridge receives finishComposingText AND engine/UI composing state is cleanly reset!
        controller.dispatchKeyAction(KeyAction.Engine('n'.code))
        runCurrent()
        assertTrue(imeState.uiState.value.snapshot.isComposing)
        assertTrue(imeState.uiState.value.snapshot.preedit.isNotEmpty())

        sessionJob.cancel()
        advanceUntilIdle()

        assertFalse(imeState.isInputSessionActive.value)
        assertNull(imeState.activeSink)
        assertFalse(
            "Disconnect must reset engine composing state so no ghost candidates remain",
            imeState.uiState.value.snapshot.isComposing
        )
        assertEquals("", imeState.uiState.value.snapshot.preedit)
        assertTrue(imeState.uiState.value.snapshot.candidates.isEmpty())
        assertTrue("Expected finishComposingText on disconnect, got ${bridge.calls}", "finish" in bridge.calls)
        imeState.close()
    }

    @Test
    fun embedSelectionTrackerObservedSelectionToleratesComposeAsyncLagAndDetectsExternalChanges() {
        var nowMs = 1_000L
        val tracker = EmbedSelectionTracker(clockMs = { nowMs })
        tracker.onStartInput(initialSelStart = 0, initialSelEnd = 0)

        // Prediction queued for "n"; Compose hasn't flushed the frame yet so baseline (0,0) is read
        tracker.recordSetComposing("n")
        assertEquals(1, tracker.pendingPredictionCount)
        nowMs += 10L
        assertFalse(
            "Pre-frame baseline read during Compose async lag must not false-reset",
            tracker.onObservedSelection(isComposing = true, selStart = 0, selEnd = 0)
        )
        assertEquals(1, tracker.pendingPredictionCount)

        // Frame flushes "n" -> (1,1) matches queued prediction and preserves compStart=0..1
        nowMs += 15L
        assertFalse(
            "Flushed composing prediction must match and drain cleanly",
            tracker.onObservedSelection(isComposing = true, selStart = 1, selEnd = 1)
        )
        assertEquals(0, tracker.pendingPredictionCount)

        // Next composing letter replaces 0..1 with "ni" -> predicts (2,2, comp=0..2)
        nowMs += 15L
        tracker.recordSetComposing("ni")
        assertFalse(
            "Pre-frame lag reading previous baseline (1,1) must not false-reset",
            tracker.onObservedSelection(isComposing = true, selStart = 1, selEnd = 1)
        )
        nowMs += 15L
        assertFalse(
            "Flushed composing prediction (2,2) must confirm compStart preservation",
            tracker.onObservedSelection(isComposing = true, selStart = 2, selEnd = 2)
        )
        assertEquals(0, tracker.pendingPredictionCount)

        // External cursor jump to (0,0) while composing -> reset immediately
        nowMs += 20L
        assertTrue(
            "External cursor move while composing must trigger reset",
            tracker.onObservedSelection(isComposing = true, selStart = 0, selEnd = 0)
        )
        assertEquals(0, tracker.pendingPredictionCount)

        // Negative indices are ignored safely without corrupting known baseline
        assertFalse(tracker.onObservedSelection(isComposing = true, selStart = -1, selEnd = -1))

        // Unknown baseline re-baselines first without false reset, then detects external selection
        tracker.onStartInput(initialSelStart = -1, initialSelEnd = -1)
        assertFalse(tracker.isBaselineKnown)
        assertFalse(tracker.onObservedSelection(isComposing = true, selStart = 4, selEnd = 4))
        assertTrue(tracker.isBaselineKnown)
        assertTrue(tracker.onObservedSelection(isComposing = true, selStart = 1, selEnd = 3))
    }

    @Test
    fun interceptDuoTextInputSessionMonitorResetsOnExternalMoveSelectionAndClearWithoutStaleWrites() = runTest {
        val imeState = createTestImeState()
        val controller = imeState.controller
        val bridge = RecordingEmbedBridge(selectionSnapshot = EmbedSelectionSnapshot(0, 0))
        val sink = EmbedInputConnectionSink(
            connectionProvider = { bridge },
            clockMs = { testScheduler.currentTime }
        ).apply {
            seedInitialSelection(initialSelStart = 0, initialSelEnd = 0)
        }
        val sessionJob = launch {
            interceptDuoTextInputSession(
                enabled = true,
                state = imeState,
                createBinding = { TextInputSessionBinding(defaultTextEditorContext(), sink) },
                delegateToNext = { error("Must not delegate when enabled") },
                selectionPollIntervalMs = 50L
            )
        }
        runCurrent()

        // Completely dormant while idle: advancing virtual time triggers zero selection polls
        advanceTimeBy(250L)
        runCurrent()
        assertEquals("Monitor must stay dormant while idle", 0, bridge.readSelectionCount)

        // 1) External cursor move mid-composition (with Compose async lag before flush)
        controller.dispatchKeyAction(KeyAction.Engine('n'.code))
        controller.dispatchKeyAction(KeyAction.Engine('i'.code))
        runCurrent()
        assertTrue(imeState.uiState.value.snapshot.isComposing)
        advanceTimeBy(50L)
        runCurrent()
        assertTrue("Async lag before flush must not reset composition", imeState.uiState.value.snapshot.isComposing)
        bridge.selectionSnapshot = EmbedSelectionSnapshot(2, 2)
        advanceTimeBy(50L)
        runCurrent()
        assertTrue(imeState.uiState.value.snapshot.isComposing)
        assertTrue(imeState.uiState.value.snapshot.candidates.isNotEmpty())

        bridge.calls.clear()
        bridge.selectionSnapshot = EmbedSelectionSnapshot(0, 0)
        advanceTimeBy(50L)
        runCurrent()
        assertResetWithoutStaleWrites(imeState, bridge)
        advanceUntilIdle()

        // 2) External range selection mid-composition (also verifies idle cursor move re-baselining)
        bridge.selectionSnapshot = EmbedSelectionSnapshot(6, 6)
        controller.dispatchKeyAction(KeyAction.Engine('n'.code))
        controller.dispatchKeyAction(KeyAction.Engine('i'.code))
        runCurrent()
        bridge.selectionSnapshot = EmbedSelectionSnapshot(8, 8)
        advanceTimeBy(50L)
        runCurrent()
        assertTrue(imeState.uiState.value.snapshot.isComposing)

        bridge.calls.clear()
        bridge.selectionSnapshot = EmbedSelectionSnapshot(0, 4)
        advanceTimeBy(50L)
        runCurrent()
        assertResetWithoutStaleWrites(imeState, bridge)
        advanceUntilIdle()

        // 3) External field clear mid-composition
        bridge.selectionSnapshot = EmbedSelectionSnapshot(6, 6)
        controller.dispatchKeyAction(KeyAction.Engine('n'.code))
        controller.dispatchKeyAction(KeyAction.Engine('i'.code))
        runCurrent()
        bridge.selectionSnapshot = EmbedSelectionSnapshot(8, 8)
        advanceTimeBy(50L)
        runCurrent()
        assertTrue(imeState.uiState.value.snapshot.isComposing)

        bridge.calls.clear()
        bridge.selectionSnapshot = EmbedSelectionSnapshot(0, 0)
        advanceTimeBy(50L)
        runCurrent()
        assertResetWithoutStaleWrites(imeState, bridge)

        sessionJob.cancel()
        advanceUntilIdle()
        imeState.close()
    }

    @Test
    fun subIntervalSyncSessionSelectionBeforeCandidateTapPreventsStaleCommitAtMovedCursor() = runTest {
        val imeState = createTestImeState()
        val controller = imeState.controller
        val bridge = RecordingEmbedBridge(selectionSnapshot = EmbedSelectionSnapshot(0, 0))
        val sink = EmbedInputConnectionSink(
            connectionProvider = { bridge },
            clockMs = { testScheduler.currentTime }
        ).apply { seedInitialSelection() }
        val sessionJob = launch {
            interceptDuoTextInputSession(
                enabled = true,
                state = imeState,
                createBinding = { TextInputSessionBinding(defaultTextEditorContext(), sink) },
                delegateToNext = { error("Must not delegate when enabled") },
                selectionPollIntervalMs = 50L
            )
        }
        runCurrent()

        controller.dispatchKeyAction(KeyAction.Engine('n'.code))
        controller.dispatchKeyAction(KeyAction.Engine('i'.code))
        runCurrent()
        bridge.selectionSnapshot = EmbedSelectionSnapshot(2, 2)
        advanceTimeBy(50L)
        runCurrent()
        assertTrue(imeState.uiState.value.snapshot.isComposing)
        assertTrue(imeState.uiState.value.snapshot.candidates.isNotEmpty())

        // User moves cursor to (0,0) and taps candidate #0 only 10ms later (before 50ms monitor tick)
        bridge.calls.clear()
        bridge.selectionSnapshot = EmbedSelectionSnapshot(0, 0)
        advanceTimeBy(10L)
        val wasReset = imeState.syncSessionSelectionIfComposing()
        if (!wasReset) {
            controller.selectCandidate(0)
        }
        runCurrent()
        assertTrue("Sub-interval pre-dispatch check must detect moved cursor immediately", wasReset)
        assertResetWithoutStaleWrites(imeState, bridge)

        // Subsequent keystroke right after sub-interval cursor jump starts fresh composition at (0,0)
        controller.dispatchKeyAction(KeyAction.Engine('n'.code))
        controller.dispatchKeyAction(KeyAction.Engine('i'.code))
        runCurrent()
        bridge.selectionSnapshot = EmbedSelectionSnapshot(2, 2)
        advanceTimeBy(50L)
        runCurrent()
        bridge.calls.clear()
        bridge.selectionSnapshot = EmbedSelectionSnapshot(0, 0)
        advanceTimeBy(10L)
        assertTrue(imeState.syncSessionSelectionIfComposing())
        imeState.clearExternalResetPending()
        controller.dispatchKeyAction(KeyAction.Engine('a'.code))
        runCurrent()
        assertTrue(imeState.uiState.value.snapshot.isComposing)
        assertEquals("a", imeState.uiState.value.snapshot.preedit)
        assertEquals(listOf("compose:a:1"), bridge.calls)

        sessionJob.cancel()
        advanceUntilIdle()
        imeState.close()
    }

    @Test
    fun duoImeStateCloseFlushesComposingSpanAndDetachesSinkIdempotently() = runTest {
        val imeState = createTestImeState()
        val bridge = RecordingEmbedBridge()
        val sink = EmbedInputConnectionSink(connectionProvider = { bridge })
        imeState.attachSessionSink(sink = sink, context = defaultTextEditorContext())
        imeState.controller.dispatchKeyAction(KeyAction.Engine('n'.code))
        runCurrent()

        assertTrue(imeState.isInputSessionActive.value)
        assertTrue(sink.hasActiveComposing)
        assertTrue(imeState.uiState.value.snapshot.isComposing)

        // Direct close() without prior detachSessionSink must flush composing span & detach cleanly
        imeState.close()
        assertFalse(imeState.isInputSessionActive.value)
        assertNull(imeState.activeSink)
        assertFalse(sink.hasActiveComposing)
        assertEquals(1, bridge.calls.count { it == "finish" })

        // Repeated close() is idempotent and must not emit a duplicate finishComposingText
        imeState.close()
        assertEquals(1, bridge.calls.count { it == "finish" })
    }

    @Test
    fun t9LeftRailSyllableTapAfterExternalCursorJumpSuppressesBothFeedbackAndSelectSyllable() = runTest {
        val feedbackKeys = mutableListOf<FeedbackKey>()
        val imeState = createTestImeState(
            initialPrefs = KeyboardPrefs(chineseScheme = ChineseScheme.PINYIN_T9),
            hostCallbacks = KeyboardHostCallbacks(onFeedbackKey = { feedbackKeys += it })
        )
        val controller = imeState.controller
        val bridge = RecordingEmbedBridge(selectionSnapshot = EmbedSelectionSnapshot(0, 0))
        val sink = EmbedInputConnectionSink(
            connectionProvider = { bridge },
            clockMs = { testScheduler.currentTime }
        ).apply { seedInitialSelection(0, 0) }
        val sessionJob = launch {
            interceptDuoTextInputSession(
                enabled = true,
                state = imeState,
                createBinding = { TextInputSessionBinding(defaultTextEditorContext(), sink) },
                delegateToNext = { error("Must not delegate when enabled") },
                selectionPollIntervalMs = 50L
            )
        }
        runCurrent()

        val callbacks = buildKeyboardCallbacks(
            controller = controller,
            hostChromeState = mutableStateOf(HostChrome.NONE),
            preDispatchState = mutableStateOf(
                SessionPreDispatch(
                    syncIfComposing = imeState::syncSessionSelectionIfComposing,
                    onNewInputAction = imeState::clearExternalResetPending
                )
            )
        )

        // Compose T9 "64" -> flush selection -> normal syllable tap plays feedback & applies syllable
        controller.dispatchKeyAction(KeyAction.Engine('6'.code))
        controller.dispatchKeyAction(KeyAction.Engine('4'.code))
        runCurrent()
        val initialComposingLen = imeState.uiState.value.snapshot.composingText.length
        bridge.selectionSnapshot = EmbedSelectionSnapshot(initialComposingLen, initialComposingLen)
        advanceTimeBy(50L)
        runCurrent()
        assertTrue(imeState.uiState.value.snapshot.isComposing)
        val firstSyllable = imeState.uiState.value.snapshot.syllables.first()
        bridge.calls.clear()
        callbacks.onKeyPressDown(FeedbackKey(KeyAction.SelectSyllable(0), firstSyllable, FeedbackZone.CANDIDATE))
        callbacks.onSelectSyllable(0)
        runCurrent()
        assertEquals(1, feedbackKeys.size)
        assertEquals(listOf("compose:$firstSyllable:1"), bridge.calls)
        val lockedLen = imeState.uiState.value.snapshot.composingText.length
        bridge.selectionSnapshot = EmbedSelectionSnapshot(lockedLen, lockedLen)
        advanceTimeBy(50L)
        runCurrent()

        // External cursor jump followed immediately by T9LeftRail "×" tap (onKeyPressDown + onSelectSyllable)
        feedbackKeys.clear()
        bridge.calls.clear()
        bridge.selectionSnapshot = EmbedSelectionSnapshot(0, 0)
        advanceTimeBy(10L)
        callbacks.onKeyPressDown(FeedbackKey(KeyAction.SelectSyllable(-1), "×", FeedbackZone.CANDIDATE))
        callbacks.onSelectSyllable(-1)
        runCurrent()
        assertTrue("Stale syllable tap after external jump must suppress feedback", feedbackKeys.isEmpty())
        assertResetWithoutStaleWrites(imeState, bridge)

        // Regular key press right after external cursor jump still plays feedback and starts a fresh word
        controller.dispatchKeyAction(KeyAction.Engine('6'.code))
        controller.dispatchKeyAction(KeyAction.Engine('4'.code))
        runCurrent()
        bridge.selectionSnapshot = EmbedSelectionSnapshot(2, 2)
        advanceTimeBy(50L)
        runCurrent()
        feedbackKeys.clear()
        bridge.calls.clear()
        bridge.selectionSnapshot = EmbedSelectionSnapshot(0, 0)
        advanceTimeBy(10L)
        val digit2 = FeedbackKey(KeyAction.Engine('2'.code), "2", FeedbackZone.LETTER)
        callbacks.onKeyPressDown(digit2)
        callbacks.onKeyAction(digit2.action)
        runCurrent()
        assertEquals(listOf(digit2), feedbackKeys)
        assertTrue(imeState.uiState.value.snapshot.isComposing)
        assertFalse("Fresh keystroke after external jump must not emit stale finish", "finish" in bridge.calls)

        sessionJob.cancel()
        advanceUntilIdle()
        imeState.close()
    }

    @Test
    fun commitTextAndClearComposingRebaselineSoPostCommitCaretShiftNeverFalseResetsNextWord() = runTest {
        val imeState = createTestImeState()
        val controller = imeState.controller
        val bridge = RecordingEmbedBridge(selectionSnapshot = EmbedSelectionSnapshot(0, 0))
        val sink = EmbedInputConnectionSink(
            connectionProvider = { bridge },
            clockMs = { testScheduler.currentTime }
        ).apply { seedInitialSelection(0, 0) }
        val sessionJob = launch {
            interceptDuoTextInputSession(
                enabled = true,
                state = imeState,
                createBinding = { TextInputSessionBinding(defaultTextEditorContext(), sink) },
                delegateToNext = { error("Must not delegate when enabled") },
                selectionPollIntervalMs = 50L
            )
        }
        runCurrent()

        // 1) Candidate commit where host immediately moves caret (e.g. auto-spacing to offset 5)
        controller.dispatchKeyAction(KeyAction.Engine('n'.code))
        controller.dispatchKeyAction(KeyAction.Engine('i'.code))
        runCurrent()
        bridge.selectionSnapshot = EmbedSelectionSnapshot(2, 2)
        advanceTimeBy(50L)
        runCurrent()
        assertTrue(imeState.uiState.value.snapshot.isComposing)

        bridge.onCommitText = { bridge.selectionSnapshot = EmbedSelectionSnapshot(5, 5) }
        controller.selectCandidate(0)
        runCurrent()
        assertFalse(imeState.uiState.value.snapshot.isComposing)
        assertFalse(sink.hasActiveComposing)

        // Even if host shifts caret again while idle (to offset 7), next word composes cleanly without reset
        bridge.selectionSnapshot = EmbedSelectionSnapshot(7, 7)
        assertFalse(imeState.syncSessionSelectionIfComposing())
        controller.dispatchKeyAction(KeyAction.Engine('h'.code))
        controller.dispatchKeyAction(KeyAction.Engine('a'.code))
        controller.dispatchKeyAction(KeyAction.Engine('o'.code))
        runCurrent()
        bridge.selectionSnapshot = EmbedSelectionSnapshot(10, 10)
        advanceTimeBy(50L)
        runCurrent()
        assertTrue(
            "Next word after post-commit caret shift must stay composing",
            imeState.uiState.value.snapshot.isComposing
        )

        // 2) Backspace-to-empty (setComposing(null)) followed immediately by host caret shift to offset 4
        bridge.onFinishComposing = { bridge.selectionSnapshot = EmbedSelectionSnapshot(4, 4) }
        repeat(3) { controller.dispatchKeyAction(KeyAction.Backspace) }
        runCurrent()
        assertFalse(imeState.uiState.value.snapshot.isComposing)
        assertFalse(sink.hasActiveComposing)
        advanceTimeBy(50L)
        runCurrent()

        controller.dispatchKeyAction(KeyAction.Engine('a'.code))
        runCurrent()
        bridge.selectionSnapshot = EmbedSelectionSnapshot(5, 5)
        advanceTimeBy(50L)
        runCurrent()
        assertTrue(
            "Fresh composition after clear-composing caret shift must not false-reset",
            imeState.uiState.value.snapshot.isComposing
        )
        assertEquals("a", imeState.uiState.value.snapshot.preedit)

        sessionJob.cancel()
        advanceUntilIdle()
        imeState.close()
    }

    @Test
    fun embedEditorInfoMapperDistinguishesTerminalVisiblePasswordFromFormPassword() {
        listOf("com.vibessh", "com.example.customssh", null).forEach { pkg ->
            val terminalCtx = EmbedEditorInfoMapper.buildEditorContext(
                packageName = pkg,
                inputType = 0x91,
                imeOptions = EditorContext.IME_ACTION_NONE
            )
            assertFalse(terminalCtx.isPassword)
            assertEquals(FieldKind.TERMINAL, terminalCtx.fieldKind)
            val terminalCaps = EmbedEditorInfoMapper.resolveSinkCapabilities(
                inputType = 0x91,
                imeOptions = EditorContext.IME_ACTION_NONE
            )
            assertFalse(terminalCaps.composing)
            assertTrue(terminalCaps.rawKeys)
        }

        val unspecifiedTerminalCaps = EmbedEditorInfoMapper.resolveSinkCapabilities(
            inputType = 0x91,
            imeOptions = EditorContext.IME_ACTION_UNSPECIFIED
        )
        assertFalse(unspecifiedTerminalCaps.composing)
        assertTrue(unspecifiedTerminalCaps.rawKeys)

        val formPwdCtx = EmbedEditorInfoMapper.buildEditorContext(
            packageName = "com.vibessh",
            inputType = 0x91,
            imeOptions = EditorContext.IME_ACTION_DONE
        )
        assertTrue(formPwdCtx.isPassword)
        assertEquals(FieldKind.PASSWORD, formPwdCtx.fieldKind)
        val formPwdCaps = EmbedEditorInfoMapper.resolveSinkCapabilities(
            inputType = 0x91,
            imeOptions = EditorContext.IME_ACTION_DONE
        )
        assertTrue(formPwdCaps.composing)
        assertFalse(formPwdCaps.rawKeys)
    }

    @Test
    fun chromePolicyDecouplesVisualTokensAndEnforcesHostOwnsHeight() = runTest {
        val transparentColors = DuoDarkColors.copy(keyboardBackground = Color.Transparent)
        val customDims = DuoDimensionTokens(keyCornerRadius = 12.dp, toolbarHeight = 48.dp, candidateBarHeight = 48.dp)
        val einkWithDarkExport = DuoEinkSketchPalette.copy(exportPalette = DuoDarkSketchPalette)
        val policy = ChromePolicy(
            pins = listOf(QuickPin.SKETCH, QuickPin.HEIGHT, QuickPin.SCHEME_SWITCH),
            themePreset = DuoThemePreset.EINK,
            colors = transparentColors,
            dimensions = customDims,
            sketchPalette = einkWithDarkExport,
            hostOwnsHeight = true
        )

        // Behavioral EINK preset stays PAGED while visual tokens & exportPalette override independently
        assertEquals(CandidatePaging.PAGED, policy.resolvedCandidatePaging(derivedOverride = null))
        assertEquals(transparentColors, policy.resolvedColors())
        assertEquals(Color.Transparent, policy.resolvedColors().keyboardBackground)
        assertEquals(customDims, policy.resolvedDimensions())
        assertEquals(einkWithDarkExport, policy.resolvedSketchPalette())
        assertEquals(DuoDarkSketchPalette, policy.resolvedSketchPalette().resolvedExportPalette())
        assertEquals(listOf(QuickPin.SKETCH, QuickPin.SCHEME_SWITCH), policy.resolvedPins())

        // Default policy falls back to preset visual tokens and keeps QuickPin.HEIGHT when hostOwnsHeight=false
        val defaults = ChromePolicy(pins = listOf(QuickPin.HEIGHT), themePreset = DuoThemePreset.DARK)
        assertEquals(DuoDarkColors, defaults.resolvedColors())
        assertEquals(DuoDefaultDimensions, defaults.resolvedDimensions())
        assertEquals(DuoDarkSketchPalette, defaults.resolvedSketchPalette())
        assertEquals(listOf(QuickPin.HEIGHT), defaults.resolvedPins())

        // KeyboardController ignores CycleHeight, SetHeightFraction, updateHeightFraction, and sketch expand height
        val heightChanges = mutableListOf<Float>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                initialHeightFraction = 0.65f
            ),
            engineFactory = { LiteInputEngine.createDefault() },
            hostCallbacks = KeyboardHostCallbacks(onHeightFractionChanged = { heightChanges += it })
        )
        advanceUntilIdle()
        controller.updateHostPolicy(hostOwnsHeight = true)
        controller.dispatchKeyAction(KeyAction.CycleHeight)
        controller.dispatchKeyAction(KeyAction.SetHeightFraction(0.90f, persist = true))
        controller.updateHeightFraction(0.50f)
        controller.dispatchKeyAction(KeyAction.OpenPanel(KeyboardPanel.SKETCH))
        controller.dispatchKeyAction(KeyAction.ToggleSketchExpand(true))
        advanceUntilIdle()

        assertEquals(0.65f, controller.uiState.value.heightFraction, 0.0001f)
        assertTrue("hostOwnsHeight=true must never emit onHeightFractionChanged", heightChanges.isEmpty())
        controller.close()
    }

    @Test
    fun forwardingHostCallbacksPreservesAllCallbacksIncludingClipboardAcrossUpdates() {
        val log = mutableListOf<String>()
        var current = KeyboardHostCallbacks(
            onSwapScreenRequested = { log += "swap1" },
            onSwitchImeRequested = { log += "ime1" },
            onDismissRequested = { log += "dismiss1" },
            onHeightFractionChanged = { log += "height1:$it" },
            onPrefsChanged = { log += "prefs1:${it.includeNumberRow}" },
            onFeedbackKey = { log += "fb1:${it.label}" },
            onRepeatFeedbackKey = { log += "rfb1:${it.label}" },
            onFlickArmed = { log += "fa1:${it.label}" },
            onToggleClipboardPin = { log += "pin1:$it" },
            onDeleteClipboardEntry = { log += "del1:$it" },
            onClearClipboard = { log += "clear1:$it" },
            readDirectPasteText = { "paste1" },
            shouldStartAsciiLatch = { it == "/" }
        )
        val forwarded = createForwardingHostCallbacks { current }
        val key = FeedbackKey(KeyAction.Space, " ", FeedbackZone.SPACE)

        forwarded.onSwapScreenRequested()
        forwarded.onSwitchImeRequested()
        forwarded.onDismissRequested()
        forwarded.onHeightFractionChanged(0.8f)
        forwarded.onPrefsChanged(KeyboardPrefs(includeNumberRow = true))
        forwarded.onFeedbackKey(key)
        forwarded.onRepeatFeedbackKey(key)
        forwarded.onFlickArmed(key)
        forwarded.onToggleClipboardPin("entry-1")
        forwarded.onDeleteClipboardEntry("entry-2")
        forwarded.onClearClipboard(true)
        assertEquals("paste1", forwarded.readDirectPasteText())
        assertTrue(forwarded.shouldStartAsciiLatch("/"))
        assertFalse(forwarded.shouldStartAsciiLatch("@"))

        assertEquals(
            listOf(
                "swap1",
                "ime1",
                "dismiss1",
                "height1:0.8",
                "prefs1:true",
                "fb1: ",
                "rfb1: ",
                "fa1: ",
                "pin1:entry-1",
                "del1:entry-2",
                "clear1:true"
            ),
            log
        )

        // Swapping backing callbacks live (matching rememberUpdatedState recomposition) routes clipboard & flick hooks too
        log.clear()
        current = KeyboardHostCallbacks(
            onFlickArmed = { log += "fa2:${it.label}" },
            onToggleClipboardPin = { log += "pin2:$it" },
            onDeleteClipboardEntry = { log += "del2:$it" },
            onClearClipboard = { log += "clear2:$it" },
            readDirectPasteText = { "paste2" },
            shouldStartAsciiLatch = { it == "@" }
        )
        forwarded.onFlickArmed(key)
        forwarded.onToggleClipboardPin("entry-3")
        forwarded.onDeleteClipboardEntry("entry-4")
        forwarded.onClearClipboard(false)
        assertEquals("paste2", forwarded.readDirectPasteText())
        assertFalse(forwarded.shouldStartAsciiLatch("/"))
        assertTrue(forwarded.shouldStartAsciiLatch("@"))
        assertEquals(listOf("fa2: ", "pin2:entry-3", "del2:entry-4", "clear2:false"), log)
    }

    @Test
    fun embedEditorInfoMapperParsesPrivateImeOptionsFallbackWithExtrasPrecedence() {
        val fallbackJson = """{"version":1,"hostName":"TermHost","fieldKind":"terminal","noLearning":true}"""
        val b64Fallback = Base64.getUrlEncoder().withoutPadding().encodeToString(
            fallbackJson.toByteArray(Charsets.UTF_8)
        )

        val fromInline = EmbedEditorInfoMapper.buildEditorContext(
            packageName = "dev.example.term",
            inputType = EmbedEditorInfoMapper.TYPE_CLASS_TEXT,
            imeOptions = 0,
            rawExtensionJson = null,
            privateImeOptions = "nm,dev.duoime.ext.v1=$fallbackJson"
        )
        assertEquals("TermHost", fromInline.extension?.hostName)
        assertEquals(FieldKind.TERMINAL, fromInline.fieldKind)
        assertTrue(fromInline.incognito)

        val fromB64 = EmbedEditorInfoMapper.buildEditorContext(
            packageName = "dev.example.term",
            inputType = EmbedEditorInfoMapper.TYPE_CLASS_TEXT,
            imeOptions = 0,
            rawExtensionJson = null,
            privateImeOptions = "dev.duoime.ext.v1=$b64Fallback"
        )
        assertEquals(fromInline.extension, fromB64.extension)

        val extrasWins = EmbedEditorInfoMapper.buildEditorContext(
            packageName = "dev.example.term",
            inputType = EmbedEditorInfoMapper.TYPE_CLASS_TEXT,
            imeOptions = 0,
            rawExtensionJson = """{"version":1,"hostName":"ExtrasHost"}""",
            privateImeOptions = "dev.duoime.ext.v1=$fallbackJson"
        )
        assertEquals("ExtrasHost", extrasWins.extension?.hostName)
        assertEquals(FieldKind.TEXT, extrasWins.fieldKind)

        // Invalid non-blank extras fails closed without resurrecting privateImeOptions
        val failedClosed = EmbedEditorInfoMapper.buildEditorContext(
            packageName = "dev.example.term",
            inputType = EmbedEditorInfoMapper.TYPE_CLASS_TEXT,
            imeOptions = 0,
            rawExtensionJson = """{"version":99}""",
            privateImeOptions = "dev.duoime.ext.v1=$fallbackJson"
        )
        assertNull(failedClosed.extension)
        assertEquals(FieldKind.TEXT, failedClosed.fieldKind)
    }

    @Test
    fun chromePolicyResolvesEinkKeycapStampOnlyForEinkPreset() {
        assertEquals(
            KeyboardPrefs.DEFAULT_EINK_KEYCAP_STAMP_MS,
            ChromePolicy.EMBED_DEFAULT.copy(themePreset = DuoThemePreset.EINK).resolvedEinkKeycapStampMs()
        )
        assertEquals(
            0L,
            ChromePolicy.EMBED_DEFAULT.copy(themePreset = DuoThemePreset.EINK).resolvedEinkKeycapStampMs(prefMs = 0L)
        )
        assertEquals(
            420L,
            ChromePolicy.EMBED_DEFAULT
                .copy(themePreset = DuoThemePreset.EINK, einkKeycapStampMs = 420L)
                .resolvedEinkKeycapStampMs(prefMs = 0L)
        )
        assertEquals(
            0L,
            ChromePolicy.EMBED_DEFAULT
                .copy(themePreset = DuoThemePreset.EINK, einkKeycapStampMs = 0L)
                .resolvedEinkKeycapStampMs(prefMs = 260L)
        )
        assertEquals(
            0L,
            ChromePolicy.EMBED_DEFAULT
                .copy(themePreset = DuoThemePreset.DARK, einkKeycapStampMs = 300L)
                .resolvedEinkKeycapStampMs(prefMs = 260L)
        )
        assertEquals(
            0L,
            ChromePolicy.EMBED_DEFAULT
                .copy(themePreset = DuoThemePreset.LIGHT)
                .resolvedEinkKeycapStampMs(prefMs = 260L)
        )
    }

    private fun TestScope.createTestImeState(
        initialPrefs: KeyboardPrefs = KeyboardPrefs(),
        hostCallbacks: KeyboardHostCallbacks = KeyboardHostCallbacks()
    ): DuoImeState {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                initialPrefs = initialPrefs
            ),
            engineFactory = { LiteInputEngine.createDefault() },
            hostCallbacks = hostCallbacks
        )
        advanceUntilIdle()
        return DuoImeState(controller)
    }

    private fun defaultTextEditorContext(): EditorContext = EmbedEditorInfoMapper.buildEditorContext(
        packageName = "dev.example.embed",
        inputType = EmbedEditorInfoMapper.TYPE_CLASS_TEXT,
        imeOptions = EditorContext.IME_ACTION_DONE
    )

    private fun assertResetWithoutStaleWrites(imeState: DuoImeState, bridge: RecordingEmbedBridge) {
        assertFalse(imeState.uiState.value.snapshot.isComposing)
        assertEquals("", imeState.uiState.value.snapshot.preedit)
        assertTrue(imeState.uiState.value.snapshot.candidates.isEmpty())
        assertTrue("External selection change must not emit stale writes: ${bridge.calls}", bridge.calls.isEmpty())
    }

    private fun List<dev.duoime.core.layout.KeyRowSpec>.flattenKeys() = flatMap { it.keys }
}
