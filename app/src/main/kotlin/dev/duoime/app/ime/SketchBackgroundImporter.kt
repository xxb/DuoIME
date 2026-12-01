// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.ime

import android.content.Context
import android.content.Intent
import dev.duoime.core.engine.InputSink
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.sketch.SketchExportTarget
import dev.duoime.core.sketch.SketchMode
import dev.duoime.core.sketch.SketchStatusCode
import dev.duoime.embed.KeyboardController
import dev.duoime.ui.theme.DuoThemePreset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal typealias SketchBackgroundImporter = dev.duoime.runtime.sketch.SketchBackgroundImporter

/**
 * Pure-JVM guard ensuring an asynchronous clipboard background paste only applies when the
 * originating editor session is still active and the whiteboard was not reset or replaced while
 * decoding was in flight.
 */
internal fun shouldApplyBackgroundPaste(
    startGen: Long,
    currentGen: Long,
    startSession: Long,
    currentSession: Long
): Boolean = startSession > NO_EDITOR_SESSION &&
    currentSession == startSession &&
    currentGen == startGen

/**
 * Pure-JVM guard ensuring a pending SAF photo pick only applies while the input view and
 * captured editor session remain active across the engine fence.
 */
internal fun shouldApplyPendingPhotoPick(
    isInputViewActive: Boolean,
    startSession: Long,
    currentSession: Long
): Boolean = isInputViewActive &&
    startSession > NO_EDITOR_SESSION &&
    currentSession == startSession

/**
 * Encapsulates whiteboard export, clipboard image paste, and SAF photo-picker result delivery for
 * [DuoImeService] to keep the IME service lean and lifecycle-safe.
 */
@Suppress("LongParameterList")
internal class SketchImeSessionHelper(
    private val context: Context,
    private val scope: CoroutineScope,
    private val controller: KeyboardController,
    private val sinkProvider: () -> InputSink,
    private val themePresetProvider: () -> DuoThemePreset,
    private val editorContextProvider: () -> EditorContext?,
    private val currentEditorPackageProvider: () -> String?,
    private val currentEditorSessionProvider: () -> Long,
    private val isInputViewActiveProvider: () -> Boolean
) {
    private val appContext: Context = context.applicationContext
    private val exportCoordinator = SketchExportCoordinator(
        platform = AndroidSketchExportPlatform(
            context = appContext,
            cacheManager = createAppSketchCacheManager(appContext),
            sinkProvider = sinkProvider,
            currentEditorPackageProvider = currentEditorPackageProvider,
            currentEditorSessionProvider = currentEditorSessionProvider
        )
    )
    private var collectorJob: Job? = null

    fun start() {
        if (collectorJob != null) return
        collectorJob = scope.launch {
            SketchPhotoPickerBridge.signals.collect {
                if (isInputViewActiveProvider() && currentEditorSessionProvider() > NO_EDITOR_SESSION) {
                    consumeAndApplyPendingPhotoPick()
                }
            }
        }
    }

    fun onInputViewActive() {
        if (SketchPhotoPickerBridge.hasPending()) {
            scope.launch {
                consumeAndApplyPendingPhotoPick()
            }
        }
    }

    fun onRequestExport(target: SketchExportTarget) {
        val boardState = controller.sketchBoardState
        val snapshot = boardState.exportSnapshot()
        val uiState = controller.uiState.value
        val exportContext = SketchExportContext(
            themePreset = themePresetProvider(),
            effectiveIncognito = uiState.derived.effectiveIncognito,
            sinkCapabilities = sinkProvider().capabilities,
            editorContext = editorContextProvider(),
            editorSessionToken = currentEditorSessionProvider()
        )
        scope.launch {
            val status = exportCoordinator.export(target, snapshot, exportContext) ?: return@launch
            boardState.showStatus(
                code = status,
                isError = status == SketchStatusCode.EXPORT_FAILED
            )
        }
    }

    @Suppress("TooGenericExceptionCaught")
    fun onPasteBackground() {
        val startSession = currentEditorSessionProvider()
        if (startSession <= NO_EDITOR_SESSION) return
        val boardState = controller.sketchBoardState
        val startGen = boardState.boardResetGeneration
        val uri = SketchBackgroundImporter.readClipboardImageUri(appContext)
        if (uri == null) {
            boardState.showStatus(SketchStatusCode.BG_NO_CLIPBOARD_IMAGE)
            return
        }
        scope.launch {
            val bitmap = try {
                withContext(Dispatchers.IO) {
                    SketchBackgroundImporter.decodeBoundedSoftwareBitmap(appContext, uri)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                null
            }
            // Fence behind any in-flight EditorChanged transition so clearAllSilent() completes first.
            runCatching { controller.withActiveEngine { Unit } }
            if (!shouldApplyBackgroundPaste(
                    startGen = startGen,
                    currentGen = boardState.boardResetGeneration,
                    startSession = startSession,
                    currentSession = currentEditorSessionProvider()
                )
            ) {
                return@launch
            }
            if (bitmap != null) {
                boardState.setBackgroundBitmap(bitmap)
                boardState.showStatus(SketchStatusCode.BG_PASTED)
            } else {
                boardState.showStatus(SketchStatusCode.BG_LOAD_FAILED, isError = true)
            }
        }
    }

    fun onPickBackground() {
        val intent = Intent(appContext, SketchPhotoPickerActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        runCatching { appContext.startActivity(intent) }
    }

    fun onDestroy() {
        collectorJob?.cancel()
        collectorJob = null
        SketchPhotoPickerBridge.clear()
    }

    private suspend fun consumeAndApplyPendingPhotoPick() {
        val startSession = currentEditorSessionProvider()
        if (!shouldApplyPendingPhotoPick(isInputViewActiveProvider(), startSession, startSession)) return
        // Fence behind any in-flight EditorChanged transition so clearAllSilent() completes first.
        runCatching { controller.withActiveEngine { Unit } }
        if (!shouldApplyPendingPhotoPick(
                isInputViewActive = isInputViewActiveProvider(),
                startSession = startSession,
                currentSession = currentEditorSessionProvider()
            )
        ) {
            return
        }
        val outcome = SketchPhotoPickerBridge.consumePending() ?: return
        val boardState = controller.sketchBoardState
        when (outcome) {
            is SketchPhotoPickOutcome.Loaded -> {
                controller.openPanel(KeyboardPanel.SKETCH)
                controller.dispatchKeyAction(KeyAction.SetSketchMode(SketchMode.WHITEBOARD))
                boardState.setBackgroundBitmap(outcome.bitmap)
                boardState.showStatus(SketchStatusCode.BG_IMPORTED)
            }
            SketchPhotoPickOutcome.Failed -> {
                boardState.showStatus(SketchStatusCode.BG_LOAD_FAILED, isError = true)
            }
        }
    }
}
