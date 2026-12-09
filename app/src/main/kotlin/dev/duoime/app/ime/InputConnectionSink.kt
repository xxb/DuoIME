// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.ime

import android.content.ClipDescription
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.core.view.inputmethod.InputContentInfoCompat
import dev.duoime.core.engine.CursorDispatchOutcome
import dev.duoime.core.engine.CursorNavigation
import dev.duoime.core.engine.CursorNavigationBridge
import dev.duoime.core.engine.CursorTextWindow
import dev.duoime.core.engine.EditorSurroundingText
import dev.duoime.core.engine.InputSink
import dev.duoime.core.engine.TrailingDeleteResult
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.SinkCapabilities
import dev.duoime.embed.SelectionUpdateOutcome
import dev.duoime.embed.extractSurroundingTextFromWindow
import dev.duoime.embed.readInputConnectionCursorWindow
import dev.duoime.embed.readInputConnectionHasCollapsedSelection
import dev.duoime.embed.sendPrintableAsciiTextAsKeyEvents

/**
 * Thin, JVM-testable bridge over Android's [InputConnection].
 */
interface ImeConnectionBridge : CursorNavigationBridge {
    fun commitText(text: CharSequence, newCursorPosition: Int): Boolean

    fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean

    fun finishComposingText(): Boolean

    fun sendDownUpKeyEvent(keyCode: Int, metaState: Int): Boolean

    fun sendTextAsKeyEvents(text: CharSequence): Boolean = false

    fun performEditorAction(editorAction: Int): Boolean

    fun performPrivateCommand(action: String, payload: String): Boolean

    fun commitContent(uri: String, mime: String, label: String?): Boolean = false

    override fun getTextBeforeCursor(length: Int): CharSequence? = null

    fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean = false
}

/**
 * Dispatches paired `ACTION_DOWN` and `ACTION_UP` key events without short-circuiting so
 * `ACTION_UP` is always sent even when the target reports `false` on `ACTION_DOWN`.
 */
internal fun dispatchDownUpKeyEvents(sendDown: () -> Boolean, sendUp: () -> Boolean): Boolean {
    val downSent = sendDown()
    val upSent = sendUp()
    return downSent && upSent
}

class AndroidInputConnectionBridge @JvmOverloads constructor(
    private val ic: InputConnection,
    private val editorInfo: EditorInfo? = null
) : ImeConnectionBridge {
    override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean =
        ic.commitText(text, newCursorPosition)

    override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean =
        ic.setComposingText(text, newCursorPosition)

    override fun finishComposingText(): Boolean = ic.finishComposingText()

    override fun sendDownUpKeyEvent(keyCode: Int, metaState: Int): Boolean {
        val now = SystemClock.uptimeMillis()
        val flags = KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE
        val downEvent = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, metaState, -1, 0, flags)
        val upEvent = KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, metaState, -1, 0, flags)
        return dispatchDownUpKeyEvents(
            sendDown = { ic.sendKeyEvent(downEvent) },
            sendUp = { ic.sendKeyEvent(upEvent) }
        )
    }

    override fun sendTextAsKeyEvents(text: CharSequence): Boolean = sendPrintableAsciiTextAsKeyEvents(ic, text)

    override fun performEditorAction(editorAction: Int): Boolean = ic.performEditorAction(editorAction)

    override fun performPrivateCommand(action: String, payload: String): Boolean {
        val bundle = Bundle().apply { putString(PAYLOAD_KEY, payload) }
        return ic.performPrivateCommand(action, bundle)
    }

    @Suppress("TooGenericExceptionCaught")
    override fun commitContent(uri: String, mime: String, label: String?): Boolean {
        val info = editorInfo ?: return false
        return try {
            val parsedUri = Uri.parse(uri) ?: return false
            val description = ClipDescription(label ?: DEFAULT_CONTENT_LABEL, arrayOf(mime))
            val contentInfo = InputContentInfoCompat(parsedUri, description, null)
            InputConnectionCompat.commitContent(
                ic,
                info,
                contentInfo,
                InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION,
                null
            )
        } catch (_: Throwable) {
            false
        }
    }

    override fun getCursorTextWindow(maxAround: Int): CursorTextWindow? = readInputConnectionCursorWindow(ic, maxAround)

    override fun getTextBeforeCursor(length: Int): CharSequence? =
        if (length <= 0) "" else ic.getTextBeforeCursor(length, 0)

    override fun getTextAfterCursor(length: Int): CharSequence? =
        if (length <= 0) "" else ic.getTextAfterCursor(length, 0)

    override fun setSelection(start: Int, end: Int): Boolean = ic.setSelection(start, end)

    override fun hasCollapsedSelection(): Boolean = readInputConnectionHasCollapsedSelection(ic)

    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean =
        ic.deleteSurroundingText(beforeLength, afterLength)

    companion object {
        const val PAYLOAD_KEY: String = "payload"
        const val DEFAULT_CONTENT_LABEL: String = "DuoIME Sketch"
    }
}

/**
 * [InputSink] backed by the active Android [InputConnection] via [ImeConnectionBridge].
 *
 * - Tracks active composing spans accurately so `commitText` clears local composing state,
 *   backspace-to-empty removes the span cleanly without committing raw pinyin, and external
 *   cursor jumps call [markComposingExternallyCleared] without clobbering the new cursor position.
 * - Uses [SelectionTracker] (LatinIME-style expected-state queue) to distinguish our own
 *   asynchronous `onUpdateSelection` echoes from external cursor/text edits with zero counter drift.
 * - Switching editors invokes [finishComposingOnEditorSwitch] on the previous [InputConnection]
 *   before binding to the next editor.
 * - Uses `KEYCODE_DEL` key events for [deleteBackward] (no blocking synchronous `getSelectedText`
 *   IPC; handles selections, grapheme/emoji clusters, WebViews, Flutter, and terminals uniformly).
 */
class InputConnectionSink(
    private val connectionProvider: () -> ImeConnectionBridge?,
    clockMs: () -> Long = { System.nanoTime() / NANOS_PER_MS }
) : InputSink {

    @Volatile
    override var capabilities: SinkCapabilities = SinkCapabilities.STANDARD_IME

    private val selectionTracker = SelectionTracker(clockMs)
    private var hasActiveComposing: Boolean = false

    fun updateCapabilities(newCapabilities: SinkCapabilities) {
        capabilities = newCapabilities
    }

    fun onStartInput(initialSelStart: Int, initialSelEnd: Int) {
        selectionTracker.onStartInput(initialSelStart, initialSelEnd)
    }

    /**
     * Evaluates an incoming `InputMethodService.onUpdateSelection` callback against our expected
     * selection queue and returns `true` iff active composition should be reset.
     */
    fun shouldResetOnSelectionUpdate(
        isComposing: Boolean,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int
    ): Boolean = selectionTracker.onUpdateSelection(
        isComposing = isComposing,
        newSelStart = newSelStart,
        newSelEnd = newSelEnd,
        candidatesStart = candidatesStart,
        candidatesEnd = candidatesEnd
    )

    fun evaluateSelectionUpdate(
        isComposing: Boolean,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int
    ): SelectionUpdateOutcome = selectionTracker.evaluateSelectionUpdate(
        isComposing = isComposing,
        newSelStart = newSelStart,
        newSelEnd = newSelEnd,
        candidatesStart = candidatesStart,
        candidatesEnd = candidatesEnd
    )

    /**
     * Marks the composing span as already dropped by the editor (e.g. cursor tap in
     * `onUpdateSelection`) so a subsequent `controller.reset()` does not clobber text at the new
     * cursor location.
     */
    fun markComposingExternallyCleared() {
        hasActiveComposing = false
        selectionTracker.clearPredictions()
    }

    /**
     * Flushes any active composing span on [previousConnection] when the focused editor changes or
     * the input view hides, and clears pending selection predictions for the previous editor.
     */
    fun finishComposingOnEditorSwitch(previousConnection: ImeConnectionBridge?) {
        if (hasActiveComposing) {
            previousConnection?.finishComposingText()
            hasActiveComposing = false
            selectionTracker.recordFinishComposing()
        }
        selectionTracker.clearPredictions()
    }

    override fun commitText(text: CharSequence) {
        commitTextConfirmed(text)
    }

    override fun commitTextConfirmed(text: CharSequence): Boolean {
        val ic = connectionProvider() ?: return false
        val accepted = ic.commitText(text, 1)
        if (accepted) {
            hasActiveComposing = false
            selectionTracker.recordCommitText(text)
        }
        return accepted
    }

    override fun setComposing(text: CharSequence?) {
        if (!capabilities.composing) return
        val ic = connectionProvider() ?: return
        if (text.isNullOrEmpty()) {
            if (hasActiveComposing) {
                ic.setComposingText("", 1)
                ic.finishComposingText()
                hasActiveComposing = false
                selectionTracker.recordClearComposing()
            }
        } else {
            ic.setComposingText(text, 1)
            hasActiveComposing = true
            selectionTracker.recordSetComposing(text)
        }
    }

    override fun deleteBackward(count: Int) {
        if (count <= 0) return
        val ic = connectionProvider() ?: return
        repeat(count) {
            ic.sendDownUpKeyEvent(KeyCodes.KEYCODE_DEL, 0)
            selectionTracker.recordUnpredictableEdit()
        }
    }

    override fun replaceBackwardAndCommit(deleteCount: Int, replacement: CharSequence): Boolean {
        val ic = connectionProvider() ?: return false
        if (capabilities.composing) {
            if (deleteCount > 0) {
                val deleted = ic.deleteSurroundingText(deleteCount, 0)
                if (deleted) {
                    selectionTracker.recordUnpredictableEdit()
                } else {
                    deleteBackwardOnConnection(ic, deleteCount)
                }
            }
            return if (replacement.isEmpty()) true else commitTextConfirmed(replacement)
        }
        if (deleteCount > 0) {
            deleteBackwardOnConnection(ic, deleteCount)
        }
        if (replacement.isEmpty()) return true
        if (ic.sendTextAsKeyEvents(replacement)) {
            hasActiveComposing = false
            selectionTracker.recordUnpredictableEdit()
            return true
        }
        return commitTextConfirmed(replacement)
    }

    private fun deleteBackwardOnConnection(ic: ImeConnectionBridge, deleteCount: Int) {
        repeat(deleteCount) {
            ic.sendDownUpKeyEvent(KeyCodes.KEYCODE_DEL, 0)
            selectionTracker.recordUnpredictableEdit()
        }
    }

    override fun deleteTrailingText(expectedText: String): TrailingDeleteResult {
        if (expectedText.isEmpty()) return TrailingDeleteResult.DELETED
        val ic = connectionProvider() ?: return TrailingDeleteResult.ABORTED
        val before = ic.getTextBeforeCursor(expectedText.length)?.toString()
            ?: return TrailingDeleteResult.ABORTED
        if (before != expectedText) {
            return TrailingDeleteResult.ABORTED
        }
        val deleted = ic.deleteSurroundingText(expectedText.length, 0)
        if (!deleted) return TrailingDeleteResult.ABORTED
        selectionTracker.recordUnpredictableEdit()
        return TrailingDeleteResult.DELETED
    }

    override fun readSurroundingText(maxAround: Int): EditorSurroundingText? {
        if (!capabilities.composing) return null
        val ic = connectionProvider() ?: return null
        val safeAround = maxAround.coerceAtLeast(1)
        ic.getCursorTextWindow(safeAround)?.let { win ->
            return extractSurroundingTextFromWindow(win, safeAround)
        }
        if (!ic.hasCollapsedSelection()) return null
        val before = ic.getTextBeforeCursor(safeAround)?.toString().orEmpty()
        val after = ic.getTextAfterCursor(safeAround)?.toString().orEmpty()
        return EditorSurroundingText(textBeforeCursor = before, selectedText = "", textAfterCursor = after)
    }

    override fun replaceSelectedText(expectedSelected: String, replacement: String): Boolean {
        if (!capabilities.composing || expectedSelected.isEmpty()) return false
        val ic = connectionProvider() ?: return false
        val win = ic.getCursorTextWindow(expectedSelected.length.coerceAtLeast(InputSink.DEFAULT_SURROUNDING_CHARS))
            ?: return false
        val currentSelected = extractSurroundingTextFromWindow(win, 0).selectedText
        if (currentSelected != expectedSelected) return false
        val accepted = ic.commitText(replacement, 1)
        if (!accepted) return false
        hasActiveComposing = false
        selectionTracker.recordUnpredictableEdit()
        return true
    }

    override fun sendKey(keyCode: Int, metaState: Int) {
        val ic = connectionProvider() ?: return
        when (CursorNavigation.dispatchCursorMove(keyCode, metaState, capabilities.rawKeys, ic)) {
            CursorDispatchOutcome.CONSUMED_NOOP -> return
            CursorDispatchOutcome.MOVED -> {
                selectionTracker.recordUnpredictableEdit()
                return
            }
            CursorDispatchOutcome.FALLBACK_KEY -> Unit
        }
        ic.sendDownUpKeyEvent(keyCode, metaState)
        if (keyCode == KeyCodes.KEYCODE_DEL ||
            keyCode == KeyCodes.KEYCODE_ENTER ||
            CursorNavigation.isDpadKeyCode(keyCode)
        ) {
            selectionTracker.recordUnpredictableEdit()
        }
    }

    override fun performEditorAction(action: Int) {
        val ic = connectionProvider() ?: return
        ic.performEditorAction(action)
        selectionTracker.recordUnpredictableEdit()
    }

    override fun commitImage(uri: String, mime: String, label: String?): Boolean {
        if (uri.isBlank() || mime.isBlank()) return false
        val ic = connectionProvider() ?: return false
        return ic.commitContent(uri, mime, label)
    }

    override fun sendHostCommand(id: String, payload: String): Boolean {
        val ic = connectionProvider() ?: return false
        return ic.performPrivateCommand("$PRIVATE_CMD_PREFIX$id", payload)
    }

    companion object {
        const val PRIVATE_CMD_PREFIX: String = "dev.duoime.cmd."
        private const val NANOS_PER_MS: Long = 1_000_000L
    }
}
