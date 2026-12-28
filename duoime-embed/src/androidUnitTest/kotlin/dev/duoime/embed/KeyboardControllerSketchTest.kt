// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.core.model.LangKeyPlacement
import dev.duoime.core.policy.DisplayPlacementPolicy
import dev.duoime.core.sketch.SketchMode
import dev.duoime.core.sketch.SketchPoint
import dev.duoime.engine.lite.LiteInputEngine
import dev.duoime.ui.sketch.SketchBoardState
import dev.duoime.ui.sketch.SketchHostAction
import dev.duoime.ui.sketch.SketchStrokeListener
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class KeyboardControllerSketchTest {

    @Test
    fun closingSketchClearsHandwritingStrokesPreservesWhiteboardAndFreshEditorClearsBoth() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val persistedPrefs = mutableListOf<KeyboardPrefs>()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                initialHeightFraction = 0.62f
            ),
            engineFactory = { LiteInputEngine.createDefault() },
            hostCallbacks = KeyboardHostCallbacks(onPrefsChanged = { persistedPrefs += it })
        )
        advanceUntilIdle()

        // 1) First open defaults to HANDWRITING
        controller.dispatchKeyAction(KeyAction.OpenPanel(KeyboardPanel.SKETCH))
        advanceUntilIdle()
        assertEquals(KeyboardPanel.SKETCH, controller.uiState.value.derived.panel)
        assertEquals(SketchMode.HANDWRITING, controller.uiState.value.derived.sketchMode)
        assertEquals(SketchMode.HANDWRITING, controller.sketchBoardState.mode)

        // Draw transient handwriting stroke and close SKETCH -> clears strokes cleanly
        controller.sketchBoardState.beginStroke(SketchPoint(0.2f, 0.2f))
        controller.sketchBoardState.moveStroke(SketchPoint(0.7f, 0.5f))
        controller.sketchBoardState.finishStroke()
        assertEquals(1, controller.sketchBoardState.strokes.size)

        controller.dispatchKeyAction(KeyAction.ClosePanel)
        advanceUntilIdle()
        assertEquals(KeyboardPanel.PRIMARY, controller.uiState.value.derived.panel)
        assertTrue(
            "Closing SKETCH from HANDWRITING must clear transient strokes",
            controller.sketchBoardState.strokes.isEmpty()
        )

        // 2) Switch to WHITEBOARD -> persists preferredSketchMode, preserves strokes across close & screen swap
        controller.dispatchKeyAction(KeyAction.OpenPanel(KeyboardPanel.SKETCH))
        controller.dispatchKeyAction(KeyAction.SetSketchMode(SketchMode.WHITEBOARD))
        advanceUntilIdle()
        assertEquals(SketchMode.WHITEBOARD, controller.uiState.value.derived.sketchMode)
        assertEquals(SketchMode.WHITEBOARD, controller.sketchBoardState.mode)
        assertEquals(SketchMode.WHITEBOARD, persistedPrefs.last().preferredSketchMode)

        controller.sketchBoardState.beginStroke(SketchPoint(0.15f, 0.25f))
        controller.sketchBoardState.moveStroke(SketchPoint(0.85f, 0.75f))
        controller.sketchBoardState.finishStroke()
        assertEquals(1, controller.sketchBoardState.strokes.size)

        // Swap overlay <-> inline preserves strokes
        controller.updateOverlayMode(true)
        advanceUntilIdle()
        assertEquals(1, controller.sketchBoardState.strokes.size)

        // Toggling SKETCH off in WHITEBOARD preserves strokes during the active editor session
        controller.dispatchKeyAction(KeyAction.OpenPanel(KeyboardPanel.SKETCH))
        advanceUntilIdle()
        assertEquals(KeyboardPanel.PRIMARY, controller.uiState.value.derived.panel)
        assertEquals(
            "Closing SKETCH from WHITEBOARD must preserve strokes in active editor session",
            1,
            controller.sketchBoardState.strokes.size
        )

        // Reopening SKETCH remembers WHITEBOARD and keeps strokes intact
        controller.dispatchKeyAction(KeyAction.OpenPanel(KeyboardPanel.SKETCH))
        advanceUntilIdle()
        assertEquals(SketchMode.WHITEBOARD, controller.uiState.value.derived.sketchMode)
        assertEquals(1, controller.sketchBoardState.strokes.size)

        // Restarting same editor preserves strokes; fresh editor clears both
        controller.updateEditorContext(EditorContext(packageName = "dev.example.a"), restarting = true)
        advanceUntilIdle()
        assertEquals(1, controller.sketchBoardState.strokes.size)

        controller.updateEditorContext(EditorContext(packageName = "dev.example.b"), restarting = false)
        advanceUntilIdle()
        assertEquals(KeyboardPanel.PRIMARY, controller.uiState.value.derived.panel)
        assertTrue(
            "Fresh editor entry must clear whiteboard strokes",
            controller.sketchBoardState.strokes.isEmpty()
        )
        controller.close()
    }

    @Test
    fun temporarySketchExpandUsesMaxHeightWithoutMutatingPersistedHeightFraction() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val persistedHeights = mutableListOf<Float>()
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                initialHeightFraction = 0.62f
            ),
            engineFactory = { LiteInputEngine.createDefault() },
            hostCallbacks = KeyboardHostCallbacks(onHeightFractionChanged = { persistedHeights += it })
        )
        advanceUntilIdle()
        assertEquals(0.62f, controller.uiState.value.heightFraction, 0.0001f)

        // Open SKETCH and expand temporarily to 0.95f
        controller.dispatchKeyAction(KeyAction.OpenPanel(KeyboardPanel.SKETCH))
        controller.dispatchKeyAction(KeyAction.ToggleSketchExpand())
        advanceUntilIdle()
        assertTrue(controller.uiState.value.derived.sketchExpanded)
        assertEquals(
            DisplayPlacementPolicy.MAX_HEIGHT_FRACTION,
            controller.uiState.value.heightFraction,
            0.0001f
        )
        assertTrue(
            "Temporary sketch expand must NEVER persist heightFraction",
            persistedHeights.isEmpty()
        )

        // Opening QuickDrawer drops temporary expand so slider shows real persisted height (0.62f)
        controller.dispatchKeyAction(KeyAction.ToggleDrawer)
        advanceUntilIdle()
        assertFalse(controller.uiState.value.derived.sketchExpanded)
        assertEquals(0.62f, controller.uiState.value.heightFraction, 0.0001f)

        // Close drawer, expand again, then close SKETCH -> restores persisted 0.62f cleanly
        controller.dispatchKeyAction(KeyAction.ToggleDrawer)
        controller.dispatchKeyAction(KeyAction.ToggleSketchExpand(true))
        advanceUntilIdle()
        assertEquals(DisplayPlacementPolicy.MAX_HEIGHT_FRACTION, controller.uiState.value.heightFraction, 0.0001f)

        controller.dispatchKeyAction(KeyAction.ClosePanel)
        advanceUntilIdle()
        assertFalse(controller.uiState.value.derived.sketchExpanded)
        assertEquals(0.62f, controller.uiState.value.heightFraction, 0.0001f)
        assertTrue(persistedHeights.isEmpty())

        // Forced NUMBER field still allows SKETCH and restores NUMBER on close
        controller.updateEditorContext(EditorContext(fieldKind = FieldKind.NUMBER), restarting = false)
        controller.dispatchKeyAction(KeyAction.OpenPanel(KeyboardPanel.SKETCH))
        advanceUntilIdle()
        assertEquals(KeyboardPanel.SKETCH, controller.uiState.value.derived.panel)
        controller.dispatchKeyAction(KeyAction.ClosePanel)
        advanceUntilIdle()
        assertEquals(KeyboardPanel.NUMBER, controller.uiState.value.derived.panel)
        controller.close()
    }

    @Test
    fun whiteboardToHandwritingCloseAndControllerResetPreserveWhiteboardWhileClearingHandwriting() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        advanceUntilIdle()

        // Draw a WHITEBOARD stroke, switch to HANDWRITING, draw a HANDWRITING stroke, then close SKETCH
        controller.dispatchKeyAction(KeyAction.OpenPanel(KeyboardPanel.SKETCH))
        controller.dispatchKeyAction(KeyAction.SetSketchMode(SketchMode.WHITEBOARD))
        advanceUntilIdle()
        controller.sketchBoardState.beginStroke(SketchPoint(0.1f, 0.2f))
        controller.sketchBoardState.moveStroke(SketchPoint(0.8f, 0.2f))
        controller.sketchBoardState.finishStroke()
        val whiteboardStrokeId = controller.sketchBoardState.strokes.single().id

        controller.dispatchKeyAction(KeyAction.SetSketchMode(SketchMode.HANDWRITING))
        advanceUntilIdle()
        controller.sketchBoardState.beginStroke(SketchPoint(0.3f, 0.5f))
        controller.sketchBoardState.moveStroke(SketchPoint(0.6f, 0.7f))
        controller.sketchBoardState.finishStroke()
        assertEquals(2, controller.sketchBoardState.strokes.size)

        // Closing SKETCH from HANDWRITING removes ONLY the HANDWRITING stroke and preserves WHITEBOARD art
        controller.dispatchKeyAction(KeyAction.ClosePanel)
        advanceUntilIdle()
        assertEquals(1, controller.sketchBoardState.strokes.size)
        assertEquals(whiteboardStrokeId, controller.sketchBoardState.strokes.single().id)
        assertEquals(SketchMode.WHITEBOARD, controller.sketchBoardState.strokes.single().originMode)

        // Reopen in HANDWRITING, draw transient stroke, then trigger ControllerEvent.Reset (e.g. onFinishInput)
        controller.dispatchKeyAction(KeyAction.OpenPanel(KeyboardPanel.SKETCH))
        advanceUntilIdle()
        controller.sketchBoardState.beginStroke(SketchPoint(0.2f, 0.6f))
        controller.sketchBoardState.moveStroke(SketchPoint(0.7f, 0.8f))
        controller.sketchBoardState.finishStroke()
        assertEquals(2, controller.sketchBoardState.strokes.size)

        controller.reset()
        advanceUntilIdle()
        assertEquals(
            "ControllerEvent.Reset must clear HANDWRITING strokes while preserving WHITEBOARD art",
            1,
            controller.sketchBoardState.strokes.size
        )
        assertEquals(whiteboardStrokeId, controller.sketchBoardState.strokes.single().id)

        // Fresh editor entry clears everything including WHITEBOARD strokes
        controller.updateEditorContext(EditorContext(packageName = "dev.example.next"), restarting = false)
        advanceUntilIdle()
        assertTrue(controller.sketchBoardState.strokes.isEmpty())
        controller.close()
    }

    @Test
    fun closingSketchFromWhiteboardStillClearsEarlierHandwritingStrokes() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        advanceUntilIdle()

        // Draw in HANDWRITING, switch to WHITEBOARD, draw in WHITEBOARD, then close SKETCH from WHITEBOARD
        controller.dispatchKeyAction(KeyAction.OpenPanel(KeyboardPanel.SKETCH))
        advanceUntilIdle()
        assertEquals(SketchMode.HANDWRITING, controller.sketchBoardState.mode)
        controller.sketchBoardState.beginStroke(SketchPoint(0.2f, 0.3f))
        controller.sketchBoardState.moveStroke(SketchPoint(0.5f, 0.4f))
        controller.sketchBoardState.finishStroke()

        controller.dispatchKeyAction(KeyAction.SetSketchMode(SketchMode.WHITEBOARD))
        advanceUntilIdle()
        controller.sketchBoardState.beginStroke(SketchPoint(0.1f, 0.7f))
        controller.sketchBoardState.moveStroke(SketchPoint(0.8f, 0.7f))
        controller.sketchBoardState.finishStroke()
        val whiteboardStrokeId = controller.sketchBoardState.strokes.last().id
        assertEquals(2, controller.sketchBoardState.strokes.size)

        controller.dispatchKeyAction(KeyAction.ClosePanel)
        advanceUntilIdle()
        assertEquals(KeyboardPanel.PRIMARY, controller.uiState.value.derived.panel)
        assertEquals(1, controller.sketchBoardState.strokes.size)
        assertEquals(whiteboardStrokeId, controller.sketchBoardState.strokes.single().id)
        assertEquals(SketchMode.WHITEBOARD, controller.sketchBoardState.strokes.single().originMode)
        controller.close()
    }

    @Test
    fun resetFollowedByRestartingEditorKeepsHandwritingClearedAndPreservesWhiteboard() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        advanceUntilIdle()

        controller.dispatchKeyAction(KeyAction.OpenPanel(KeyboardPanel.SKETCH))
        controller.dispatchKeyAction(KeyAction.SetSketchMode(SketchMode.WHITEBOARD))
        advanceUntilIdle()
        controller.sketchBoardState.beginStroke(SketchPoint(0.15f, 0.25f))
        controller.sketchBoardState.moveStroke(SketchPoint(0.75f, 0.25f))
        controller.sketchBoardState.finishStroke()
        val whiteboardStrokeId = controller.sketchBoardState.strokes.single().id

        controller.dispatchKeyAction(KeyAction.SetSketchMode(SketchMode.HANDWRITING))
        advanceUntilIdle()
        controller.sketchBoardState.beginStroke(SketchPoint(0.3f, 0.6f))
        controller.sketchBoardState.moveStroke(SketchPoint(0.6f, 0.8f))
        controller.sketchBoardState.finishStroke()
        assertEquals(2, controller.sketchBoardState.strokes.size)

        // Simulate onWindowHidden -> controller.reset(), followed by resuming same editor (restarting = true)
        controller.reset()
        controller.updateEditorContext(EditorContext(packageName = "dev.example.same"), restarting = true)
        advanceUntilIdle()
        assertEquals(1, controller.sketchBoardState.strokes.size)
        assertEquals(whiteboardStrokeId, controller.sketchBoardState.strokes.single().id)
        assertEquals(SketchMode.WHITEBOARD, controller.sketchBoardState.strokes.single().originMode)
        controller.close()
    }

    @Test
    fun externalWhiteboardBoardIsStrictlyIsolatedFromHandwritingAndSessionResets() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val externalWb = SketchBoardState(pinnedMode = SketchMode.WHITEBOARD)
        val hostListener = object : SketchStrokeListener {
            var strokesChanged = 0
            override fun onStrokesChanged(mode: SketchMode) {
                strokesChanged++
            }
        }
        externalWb.strokeListener = hostListener
        externalWb.beginStroke(SketchPoint(0.1f, 0.2f))
        externalWb.moveStroke(SketchPoint(0.8f, 0.2f))
        externalWb.finishStroke()
        val wbStrokeId = externalWb.strokes.single().id
        val initialHostCallbacks = hostListener.strokesChanged

        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(
                engineDispatcher = dispatcher,
                sinkDispatcher = dispatcher,
                externalWhiteboardBoard = externalWb
            ),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        advanceUntilIdle()

        assertNotSame(externalWb, controller.handwritingBoardState)
        assertEquals(SketchMode.HANDWRITING, controller.handwritingBoardState.pinnedMode)
        assertSame(externalWb, controller.whiteboardBoardState)
        assertSame(externalWb, controller.activeSketchBoardState(SketchMode.WHITEBOARD))
        assertSame(controller.handwritingBoardState, controller.activeSketchBoardState(SketchMode.HANDWRITING))
        assertSame(
            "Controller must never overwrite the host listener on externalWhiteboardBoard",
            hostListener,
            externalWb.strokeListener
        )

        // Open SKETCH in WHITEBOARD, then switch to HANDWRITING and draw a transient stroke
        controller.dispatchKeyAction(KeyAction.OpenPanel(KeyboardPanel.SKETCH))
        controller.dispatchKeyAction(KeyAction.SetSketchMode(SketchMode.WHITEBOARD))
        advanceUntilIdle()
        assertEquals(SketchMode.HANDWRITING, controller.handwritingBoardState.mode)
        assertEquals(SketchMode.WHITEBOARD, externalWb.mode)

        controller.dispatchKeyAction(KeyAction.SetSketchMode(SketchMode.HANDWRITING))
        advanceUntilIdle()
        controller.handwritingBoardState.beginStroke(SketchPoint(0.3f, 0.4f))
        controller.handwritingBoardState.moveStroke(SketchPoint(0.6f, 0.7f))
        controller.handwritingBoardState.finishStroke()
        assertEquals(1, controller.handwritingBoardState.strokes.size)

        // Close SKETCH -> clears internal handwriting only, never external whiteboard
        controller.dispatchKeyAction(KeyAction.ClosePanel)
        advanceUntilIdle()
        assertTrue(controller.handwritingBoardState.strokes.isEmpty())
        assertEquals(listOf(wbStrokeId), externalWb.strokes.map { it.id })
        assertEquals(0L, externalWb.boardResetGeneration)

        // Draw handwriting again, trigger reset() and fresh editor entry -> external whiteboard untouched
        controller.dispatchKeyAction(KeyAction.OpenPanel(KeyboardPanel.SKETCH))
        advanceUntilIdle()
        controller.handwritingBoardState.beginStroke(SketchPoint(0.2f, 0.5f))
        controller.handwritingBoardState.moveStroke(SketchPoint(0.7f, 0.5f))
        controller.handwritingBoardState.finishStroke()

        controller.reset()
        controller.updateEditorContext(EditorContext(packageName = "dev.example.fresh"), restarting = false)
        advanceUntilIdle()

        assertTrue(controller.handwritingBoardState.strokes.isEmpty())
        assertEquals(listOf(wbStrokeId), externalWb.strokes.map { it.id })
        assertEquals(0L, externalWb.boardResetGeneration)
        assertEquals(SketchMode.WHITEBOARD, externalWb.mode)
        assertSame(hostListener, externalWb.strokeListener)
        assertEquals(initialHostCallbacks, hostListener.strokesChanged)
        controller.close()
    }

    @Test
    fun singleActiveEditorSketchInputEnabledGatesWhiteboardWithoutDisablingHandwriting() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = KeyboardController(
            scope = this,
            config = KeyboardControllerConfig(engineDispatcher = dispatcher, sinkDispatcher = dispatcher),
            engineFactory = { LiteInputEngine.createDefault() }
        )
        advanceUntilIdle()

        val gatedChrome = HostChrome(
            sketchHostActions = listOf(SketchHostAction(id = "expand", label = "Full", onClick = {})),
            onSketchShapeSnapped = {},
            onExportSketchPngBytes = {},
            sketchInputEnabled = false
        )

        // HANDWRITING remains interactive even when external whiteboard input is gated by host
        controller.dispatchKeyAction(KeyAction.OpenPanel(KeyboardPanel.SKETCH))
        advanceUntilIdle()
        val hwState = buildSurfaceState(
            controller.uiState.value,
            ChromePolicy(),
            gatedChrome,
            LangKeyPlacement.TOOLBAR
        )
        assertEquals(SketchMode.HANDWRITING, hwState.sketchMode)
        assertTrue(hwState.sketchInputEnabled)

        // WHITEBOARD honors hostChrome.sketchInputEnabled == false for single-active-editor gating
        controller.dispatchKeyAction(KeyAction.SetSketchMode(SketchMode.WHITEBOARD))
        advanceUntilIdle()
        val wbState = buildSurfaceState(
            controller.uiState.value,
            ChromePolicy(),
            gatedChrome,
            LangKeyPlacement.TOOLBAR
        )
        assertEquals(SketchMode.WHITEBOARD, wbState.sketchMode)
        assertFalse(wbState.sketchInputEnabled)

        // Default HostChrome leaves WHITEBOARD input enabled
        val enabledState = buildSurfaceState(
            controller.uiState.value,
            ChromePolicy(),
            HostChrome(),
            LangKeyPlacement.TOOLBAR
        )
        assertTrue(enabledState.sketchInputEnabled)
        controller.close()
    }
}
