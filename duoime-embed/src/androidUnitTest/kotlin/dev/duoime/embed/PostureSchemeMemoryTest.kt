// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.InputSink
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.core.model.SinkCapabilities
import dev.duoime.engine.lite.LiteInputEngine
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PostureSchemeMemoryTest {

    private class RecordingSink : InputSink {
        override val capabilities: SinkCapabilities = SinkCapabilities.STANDARD_IME
        val committed = mutableListOf<String>()

        override fun commitText(text: CharSequence) {
            committed.add(text.toString())
        }

        override fun setComposing(text: CharSequence?) = Unit

        override fun deleteBackward(count: Int) = Unit

        override fun sendKey(keyCode: Int, metaState: Int) = Unit

        override fun performEditorAction(action: Int) = Unit
    }

    @Test
    fun postureOverrideDoesNotMutateGlobalPrefsOrInvokeOnPrefsChanged() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val prefsEvents = mutableListOf<KeyboardPrefs>()
        val postureEvents = mutableListOf<Pair<String, ChineseScheme>>()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                initialPrefs = KeyboardPrefs(chineseScheme = ChineseScheme.PINYIN_26),
                initialPostureKey = "landscape",
                initialPostureScheme = null
            ),
            engineFactory = { LiteInputEngine.createDefault() },
            hostCallbacks = KeyboardHostCallbacks(
                onPrefsChanged = { prefsEvents.add(it) },
                onPostureSchemeChanged = { key, scheme -> postureEvents.add(key to scheme) }
            )
        )
        advanceUntilIdle()

        assertEquals(ChineseScheme.PINYIN_26, controller.uiState.value.derived.effectiveChineseScheme)
        assertEquals("landscape", controller.uiState.value.activePostureKey)

        // Switching to a posture with remembered T9 updates active mode & engine without touching prefs
        controller.updatePosture("portrait", ChineseScheme.PINYIN_T9)
        advanceUntilIdle()

        val state = controller.uiState.value
        assertEquals("portrait", state.activePostureKey)
        assertEquals(ChineseScheme.PINYIN_T9, state.derived.effectiveChineseScheme)
        assertEquals(InputMode.PINYIN_T9, state.activeLayout.mode)
        assertEquals(ChineseScheme.PINYIN_26, state.prefs.chineseScheme)
        assertTrue(prefsEvents.isEmpty())
        assertTrue(postureEvents.isEmpty())

        // Explicit user switch while posture key is active emits onPostureSchemeChanged and restores global default
        controller.cycleChineseScheme()
        advanceUntilIdle()
        assertEquals(ChineseScheme.XIAOHE_SHUANGPIN, controller.uiState.value.derived.effectiveChineseScheme)
        assertEquals(ChineseScheme.PINYIN_26, controller.uiState.value.prefs.chineseScheme)
        assertEquals(listOf("portrait" to ChineseScheme.XIAOHE_SHUANGPIN), postureEvents)
        assertTrue(prefsEvents.isEmpty())

        // Switching back to uncustomized posture reverts cleanly to global default (PINYIN_26)
        controller.updatePosture("landscape", null)
        advanceUntilIdle()
        assertEquals(ChineseScheme.PINYIN_26, controller.uiState.value.derived.effectiveChineseScheme)
        assertEquals(InputMode.PINYIN_26, controller.uiState.value.activeLayout.mode)
        assertTrue(prefsEvents.isEmpty())

        // With null posture key, explicit scheme change mutates global prefs.chineseScheme normally
        controller.updatePosture(null, null)
        advanceUntilIdle()
        assertNull(controller.uiState.value.activePostureKey)
        controller.setChineseScheme(ChineseScheme.PINYIN_T9)
        advanceUntilIdle()
        assertEquals(ChineseScheme.PINYIN_T9, controller.uiState.value.prefs.chineseScheme)
        assertEquals(1, prefsEvents.size)
        assertEquals(ChineseScheme.PINYIN_T9, prefsEvents.single().chineseScheme)
        assertEquals(1, postureEvents.size)

        controller.close()
    }

    @Test
    fun midWordPostureFlipDefersUntilComposingFinishesAcrossCommitCancelAndRevertToGlobal() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                initialPrefs = KeyboardPrefs(chineseScheme = ChineseScheme.PINYIN_26),
                initialPostureKey = "portrait",
                initialPostureScheme = ChineseScheme.PINYIN_26
            ),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        controller.attachSink(RecordingSink())
        advanceUntilIdle()

        // 1) Flip to T9 mid-word -> preserved composition & QWERTY layout until Space commits
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('n')))
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('i')))
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.isComposing)

        controller.updatePosture("one_handed", ChineseScheme.PINYIN_T9)
        advanceUntilIdle()
        assertEquals("one_handed", controller.uiState.value.activePostureKey)
        assertTrue("Active composition must survive mid-word rotation", controller.uiState.value.snapshot.isComposing)
        assertEquals(ChineseScheme.PINYIN_26, controller.uiState.value.derived.effectiveChineseScheme)
        assertEquals(InputMode.PINYIN_26, controller.uiState.value.activeLayout.mode)

        controller.dispatchKeyAction(KeyAction.Space)
        advanceUntilIdle()
        assertFalse(controller.uiState.value.snapshot.isComposing)
        assertEquals(ChineseScheme.PINYIN_T9, controller.uiState.value.derived.effectiveChineseScheme)
        assertEquals(InputMode.PINYIN_T9, controller.uiState.value.activeLayout.mode)

        // 2) Flip back to null override (global PINYIN_26) while composing T9 -> applied after Backspace clears
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('6')))
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.isComposing)

        controller.updatePosture("dual_screen", null)
        advanceUntilIdle()
        assertTrue(controller.uiState.value.snapshot.isComposing)
        assertEquals(ChineseScheme.PINYIN_T9, controller.uiState.value.derived.effectiveChineseScheme)

        controller.dispatchKeyAction(KeyAction.Backspace)
        advanceUntilIdle()
        assertFalse(controller.uiState.value.snapshot.isComposing)
        assertEquals(ChineseScheme.PINYIN_26, controller.uiState.value.derived.effectiveChineseScheme)
        assertEquals(InputMode.PINYIN_26, controller.uiState.value.activeLayout.mode)

        // 3) Explicit user SwitchMode mid-word cancels any pending flip and saves explicit choice
        controller.dispatchKeyAction(KeyAction.Engine(KeyCodes.keysymForChar('h')))
        advanceUntilIdle()
        controller.updatePosture("overlay", ChineseScheme.PINYIN_T9)
        advanceUntilIdle()
        controller.dispatchKeyAction(KeyAction.SwitchMode(InputMode.PINYIN_26))
        advanceUntilIdle()
        assertEquals(ChineseScheme.PINYIN_26, controller.uiState.value.derived.effectiveChineseScheme)
        controller.dispatchKeyAction(KeyAction.ClearPreedit)
        advanceUntilIdle()
        assertEquals(ChineseScheme.PINYIN_26, controller.uiState.value.derived.effectiveChineseScheme)

        controller.close()
    }

    @Test
    fun symbolUsageTracksCommittedSymbolsWithoutPrefsLoopAndSkipsIncognito() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val sink = RecordingSink()
        val recordedCallbacks = mutableListOf<String>()
        var prefsChangedCount = 0
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                initialPrefs = KeyboardPrefs(chineseScheme = ChineseScheme.PINYIN_T9),
                initialSymbolUsageCounts = mapOf("：" to 2)
            ),
            engineFactory = { LiteInputEngine.createDefault() },
            hostCallbacks = KeyboardHostCallbacks(
                onPrefsChanged = { prefsChangedCount++ },
                onSymbolUsed = { recordedCallbacks += it }
            )
        )
        controller.attachSink(sink)
        advanceUntilIdle()

        assertEquals(mapOf("：" to 2), controller.uiState.value.symbolUsageCounts)

        // Normal symbol commits update counts + notify host without triggering onPrefsChanged
        controller.dispatchKeyAction(KeyAction.Text("："))
        controller.dispatchKeyAction(KeyAction.CommitPanelSymbol("|", keepOpen = false))
        // Non-symbol text ("abc") must not pollute symbol counts
        controller.dispatchKeyAction(KeyAction.Text("abc"))
        advanceUntilIdle()

        assertEquals(3, controller.uiState.value.symbolUsageCounts["："])
        assertEquals(1, controller.uiState.value.symbolUsageCounts["|"])
        assertFalse(controller.uiState.value.symbolUsageCounts.containsKey("abc"))
        assertEquals(listOf("：", "|"), recordedCallbacks)
        assertEquals(0, prefsChangedCount)

        // Incognito suppresses both controller count updates and host callbacks
        controller.updateEditorContext(EditorContext(packageName = "other.app", incognito = true))
        advanceUntilIdle()
        controller.dispatchKeyAction(KeyAction.Text("~"))
        advanceUntilIdle()

        assertFalse(controller.uiState.value.symbolUsageCounts.containsKey("~"))
        assertEquals(listOf("：", "|"), recordedCallbacks)

        controller.close()
    }
}
