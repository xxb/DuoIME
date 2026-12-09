// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import android.content.ClipDescription
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import androidx.compose.runtime.Immutable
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

/**
 * Snapshot of the current editor selection read from an embedded [InputConnection].
 */
@Immutable
public data class EmbedSelectionSnapshot(
    public val selStart: Int,
    public val selEnd: Int
)

/**
 * Thin, pure-JVM-testable bridge over an Android [InputConnection] used by [EmbedInputConnectionSink].
 */
public interface EmbedConnectionBridge : CursorNavigationBridge {
    public fun commitText(text: CharSequence, newCursorPosition: Int): Boolean

    public fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean

    public fun finishComposingText(): Boolean

    public fun sendDownUpKeyEvent(keyCode: Int, metaState: Int): Boolean

    public fun sendTextAsKeyEvents(text: CharSequence): Boolean = false

    public fun performEditorAction(editorAction: Int): Boolean

    public fun performPrivateCommand(action: String, payload: String): Boolean

    public fun commitContent(uri: String, mime: String, label: String?): Boolean = false

    public fun readSelectionSnapshot(): EmbedSelectionSnapshot? = null

    public override fun getTextBeforeCursor(length: Int): CharSequence? = null

    public fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean = false
}

/**
 * Reads the active text/selection window from [ic] via `getSurroundingText` (API 31+) with
 * `getExtractedText` fallback so directional navigation stays inside the active field.
 */
@Suppress("TooGenericExceptionCaught")
public fun readInputConnectionCursorWindow(
    ic: InputConnection,
    maxAround: Int = CursorNavigation.SURROUNDING_WINDOW_CHARS
): CursorTextWindow? {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val surrounding = runCatching { ic.getSurroundingText(maxAround, maxAround, 0) }.getOrNull()
        if (surrounding != null) {
            val offset = surrounding.offset
            val selStart = surrounding.selectionStart
            val selEnd = surrounding.selectionEnd
            if (offset >= 0 && selStart >= 0 && selEnd >= 0) {
                return CursorTextWindow(surrounding.text, offset, selStart, selEnd)
            }
        }
    }
    val extracted = runCatching { ic.getExtractedText(ExtractedTextRequest(), 0) }.getOrNull()
    val extractedText = extracted?.text
    if (extractedText != null && extracted.selectionStart >= 0 && extracted.selectionEnd >= 0) {
        return CursorTextWindow(
            text = extractedText,
            windowStartOffset = extracted.startOffset.coerceAtLeast(0),
            selectionStart = extracted.selectionStart,
            selectionEnd = extracted.selectionEnd
        )
    }
    return null
}

/**
 * Returns `true` only when [ic] explicitly reports a non-negative collapsed selection
 * (`selectionStart == selectionEnd`) via `getSurroundingText` (API 31+) or `getExtractedText`,
 * returning `false` whenever text is selected or selection state cannot be confirmed.
 */
@Suppress("TooGenericExceptionCaught")
public fun readInputConnectionHasCollapsedSelection(ic: InputConnection): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val surrounding = runCatching { ic.getSurroundingText(0, 0, 0) }.getOrNull()
        if (surrounding != null) {
            val selStart = surrounding.selectionStart
            val selEnd = surrounding.selectionEnd
            if (selStart >= 0 && selEnd >= 0) {
                return selStart == selEnd
            }
        }
    }
    val extracted = runCatching { ic.getExtractedText(ExtractedTextRequest(), 0) }.getOrNull() ?: return false
    return extracted.selectionStart >= 0 &&
        extracted.selectionEnd >= 0 &&
        extracted.selectionStart == extracted.selectionEnd
}

/**
 * Dispatches printable ASCII [text] as virtual-keyboard [KeyEvent]s through [ic] without
 * short-circuiting so replacement text stays strictly ordered on the same key-event FIFO queue
 * as preceding `KEYCODE_DEL` events in non-composing / `TYPE_NULL` terminals.
 *
 * Returns `true` once at least one key event was accepted (preventing callers from replaying
 * `commitText` and duplicating already-delivered characters), and `false` only when no key events
 * were delivered (for example, non-ASCII text or a disconnected connection).
 */
@Suppress("TooGenericExceptionCaught")
public fun sendPrintableAsciiTextAsKeyEvents(ic: InputConnection, text: CharSequence): Boolean {
    if (text.isEmpty()) return true
    val raw = text.toString()
    if (!raw.all { it in ' '..'~' }) return false
    val events = runCatching {
        KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(raw.toCharArray())
    }.getOrNull() ?: return false
    if (events.isEmpty()) return false
    var anySent = false
    for (event in events) {
        val flagged = KeyEvent.changeFlags(
            event,
            event.flags or KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE
        )
        if (ic.sendKeyEvent(flagged)) {
            anySent = true
        }
    }
    return anySent
}

/**
 * Android [InputConnection] implementation of [EmbedConnectionBridge] dispatching paired
 * `ACTION_DOWN` and `ACTION_UP` key events without short-circuiting.
 */
public class AndroidEmbedConnectionBridge @JvmOverloads public constructor(
    private val ic: InputConnection,
    private val editorInfo: EditorInfo? = null
) : EmbedConnectionBridge {
    public override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean =
        ic.commitText(text, newCursorPosition)

    public override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean =
        ic.setComposingText(text, newCursorPosition)

    public override fun finishComposingText(): Boolean = ic.finishComposingText()

    public override fun sendDownUpKeyEvent(keyCode: Int, metaState: Int): Boolean {
        val now = SystemClock.uptimeMillis()
        val flags = KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE
        val downEvent = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, metaState, -1, 0, flags)
        val upEvent = KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, metaState, -1, 0, flags)
        val downSent = ic.sendKeyEvent(downEvent)
        val upSent = ic.sendKeyEvent(upEvent)
        return downSent && upSent
    }

    public override fun sendTextAsKeyEvents(text: CharSequence): Boolean = sendPrintableAsciiTextAsKeyEvents(ic, text)

    public override fun performEditorAction(editorAction: Int): Boolean = ic.performEditorAction(editorAction)

    public override fun performPrivateCommand(action: String, payload: String): Boolean {
        val bundle = Bundle().apply { putString(PAYLOAD_KEY, payload) }
        return ic.performPrivateCommand(action, bundle)
    }

    @Suppress("TooGenericExceptionCaught")
    public override fun commitContent(uri: String, mime: String, label: String?): Boolean {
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

    public override fun readSelectionSnapshot(): EmbedSelectionSnapshot? {
        val extracted = ic.getExtractedText(ExtractedTextRequest(), 0) ?: return null
        val selStart = extracted.selectionStart
        val selEnd = extracted.selectionEnd
        if (selStart < 0 || selEnd < 0) return null
        val offset = extracted.startOffset.coerceAtLeast(0)
        return EmbedSelectionSnapshot(
            selStart = offset + selStart,
            selEnd = offset + selEnd
        )
    }

    public override fun getCursorTextWindow(maxAround: Int): CursorTextWindow? =
        readInputConnectionCursorWindow(ic, maxAround)

    public override fun getTextBeforeCursor(length: Int): CharSequence? =
        if (length <= 0) "" else ic.getTextBeforeCursor(length, 0)

    public override fun getTextAfterCursor(length: Int): CharSequence? =
        if (length <= 0) "" else ic.getTextAfterCursor(length, 0)

    public override fun setSelection(start: Int, end: Int): Boolean = ic.setSelection(start, end)

    public override fun hasCollapsedSelection(): Boolean = readInputConnectionHasCollapsedSelection(ic)

    public override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean =
        ic.deleteSurroundingText(beforeLength, afterLength)

    public companion object {
        public const val PAYLOAD_KEY: String = "payload"
        public const val DEFAULT_CONTENT_LABEL: String = "DuoIME Sketch"
    }
}

/**
 * Lightweight, JVM-testable [InputSink] for embedded hosts (`DuoImeTextInputHost` and third-party
 * Compose apps) wrapping an [EmbedConnectionBridge] with expected-state selection synchronization.
 */
public class EmbedInputConnectionSink(
    private val connectionProvider: () -> EmbedConnectionBridge?,
    initialCapabilities: SinkCapabilities = SinkCapabilities.STANDARD_IME,
    clockMs: () -> Long = { System.nanoTime() / NANOS_PER_MS }
) : InputSink {

    private constructor(
        bridge: EmbedConnectionBridge,
        capabilities: SinkCapabilities,
        clockMs: () -> Long
    ) : this(
        connectionProvider = { bridge },
        initialCapabilities = capabilities,
        clockMs = clockMs
    )

    @JvmOverloads
    public constructor(
        inputConnection: InputConnection,
        capabilities: SinkCapabilities = SinkCapabilities.STANDARD_IME,
        editorInfo: EditorInfo? = null
    ) : this(
        bridge = AndroidEmbedConnectionBridge(inputConnection, editorInfo),
        capabilities = capabilities,
        clockMs = { System.nanoTime() / NANOS_PER_MS }
    )

    private val stateLock = Any()
    private val selectionTracker = EmbedSelectionTracker(clockMs)

    @Volatile
    public override var capabilities: SinkCapabilities = initialCapabilities

    @Volatile
    private var activeComposing: Boolean = false

    internal val hasActiveComposing: Boolean
        get() = activeComposing

    public fun updateCapabilities(newCapabilities: SinkCapabilities) {
        capabilities = newCapabilities
    }

    public fun onStartInput(initialSelStart: Int, initialSelEnd: Int) {
        synchronized(stateLock) {
            activeComposing = false
            selectionTracker.onStartInput(initialSelStart, initialSelEnd)
        }
    }

    /**
     * Seeds the selection baseline from non-negative [EditorInfo] indices, falling back to a live
     * [EmbedConnectionBridge.readSelectionSnapshot] query when the editor omitted initial indices.
     */
    public fun seedInitialSelection(
        initialSelStart: Int = SelectionState.NO_COMPOSING,
        initialSelEnd: Int = SelectionState.NO_COMPOSING
    ) {
        if (initialSelStart >= 0 && initialSelEnd >= 0) {
            onStartInput(initialSelStart, initialSelEnd)
            return
        }
        val snapshot = connectionProvider()?.readSelectionSnapshot()
        if (snapshot != null) {
            onStartInput(snapshot.selStart, snapshot.selEnd)
        } else {
            onStartInput(SelectionState.NO_COMPOSING, SelectionState.NO_COMPOSING)
        }
    }

    /**
     * Marks any local composing span as already superseded by an external editor change so a
     * subsequent `controller.reset()` will not clobber text at the moved cursor.
     */
    public fun markComposingExternallyCleared() {
        synchronized(stateLock) {
            activeComposing = false
            selectionTracker.clearPredictions()
        }
    }

    /**
     * Polls the editor's current selection and returns `true` iff an external selection/text
     * change invalidated active composition (clearing local composing state without emitting
     * stale `setComposingText("")` or `finishComposingText()` writes).
     */
    public fun syncExternalSelection(isComposing: Boolean): Boolean {
        val snapshot = connectionProvider()?.readSelectionSnapshot() ?: return false
        return synchronized(stateLock) {
            val shouldReset = selectionTracker.onObservedSelection(
                isComposing = isComposing,
                selStart = snapshot.selStart,
                selEnd = snapshot.selEnd
            )
            if (shouldReset) {
                activeComposing = false
                selectionTracker.clearPredictions()
            }
            shouldReset
        }
    }

    /**
     * Flushes any active composing span when the intercepted text input session disconnects.
     */
    public fun finishComposingOnDisconnect() {
        val shouldFinish = synchronized(stateLock) {
            if (!activeComposing) {
                selectionTracker.clearPredictions()
                return
            }
            activeComposing = false
            selectionTracker.recordFinishComposing()
            selectionTracker.clearPredictions()
            true
        }
        if (shouldFinish) {
            connectionProvider()?.finishComposingText()
        }
    }

    public override fun commitText(text: CharSequence) {
        commitTextConfirmed(text)
    }

    public override fun commitTextConfirmed(text: CharSequence): Boolean {
        val ic = connectionProvider() ?: return false
        val accepted = ic.commitText(text, 1)
        if (!accepted) return false
        synchronized(stateLock) {
            activeComposing = false
            selectionTracker.recordCommitText(text)
        }
        rebaselineAfterCompositionEnd(ic)
        return true
    }

    public override fun setComposing(text: CharSequence?) {
        if (!capabilities.composing) return
        val ic = connectionProvider() ?: return
        if (text.isNullOrEmpty()) {
            val shouldClear = synchronized(stateLock) {
                if (!activeComposing) return
                activeComposing = false
                selectionTracker.recordClearComposing()
                true
            }
            if (shouldClear) {
                ic.setComposingText("", 1)
                ic.finishComposingText()
                rebaselineAfterCompositionEnd(ic)
            }
        } else {
            val preComposeSnapshot = if (!activeComposing) ic.readSelectionSnapshot() else null
            synchronized(stateLock) {
                if (!activeComposing && preComposeSnapshot != null) {
                    selectionTracker.onObservedSelection(
                        isComposing = false,
                        selStart = preComposeSnapshot.selStart,
                        selEnd = preComposeSnapshot.selEnd
                    )
                }
                activeComposing = true
                selectionTracker.recordSetComposing(text)
            }
            ic.setComposingText(text, 1)
        }
    }

    private fun rebaselineAfterCompositionEnd(ic: EmbedConnectionBridge) {
        val postSnapshot = ic.readSelectionSnapshot()
        synchronized(stateLock) {
            if (activeComposing) return
            selectionTracker.recordUnpredictableEdit()
            if (postSnapshot != null) {
                selectionTracker.onObservedSelection(
                    isComposing = false,
                    selStart = postSnapshot.selStart,
                    selEnd = postSnapshot.selEnd
                )
            }
        }
    }

    public override fun deleteBackward(count: Int) {
        if (count <= 0) return
        val ic = connectionProvider() ?: return
        repeat(count) {
            synchronized(stateLock) {
                selectionTracker.recordUnpredictableEdit()
            }
            ic.sendDownUpKeyEvent(KeyCodes.KEYCODE_DEL, 0)
        }
    }

    public override fun replaceBackwardAndCommit(deleteCount: Int, replacement: CharSequence): Boolean {
        val ic = connectionProvider() ?: return false
        if (capabilities.composing) {
            if (deleteCount > 0) {
                val deleted = ic.deleteSurroundingText(deleteCount, 0)
                if (deleted) {
                    synchronized(stateLock) {
                        selectionTracker.recordUnpredictableEdit()
                    }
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
            synchronized(stateLock) {
                activeComposing = false
                selectionTracker.recordUnpredictableEdit()
            }
            return true
        }
        return commitTextConfirmed(replacement)
    }

    private fun deleteBackwardOnConnection(ic: EmbedConnectionBridge, deleteCount: Int) {
        repeat(deleteCount) {
            synchronized(stateLock) {
                selectionTracker.recordUnpredictableEdit()
            }
            ic.sendDownUpKeyEvent(KeyCodes.KEYCODE_DEL, 0)
        }
    }

    public override fun deleteTrailingText(expectedText: String): TrailingDeleteResult {
        if (expectedText.isEmpty()) return TrailingDeleteResult.DELETED
        val ic = connectionProvider() ?: return TrailingDeleteResult.ABORTED
        val before = ic.getTextBeforeCursor(expectedText.length)?.toString()
            ?: return TrailingDeleteResult.ABORTED
        if (before != expectedText) return TrailingDeleteResult.ABORTED
        val deleted = ic.deleteSurroundingText(expectedText.length, 0)
        if (!deleted) return TrailingDeleteResult.ABORTED
        rebaselineAfterCompositionEnd(ic)
        return TrailingDeleteResult.DELETED
    }

    public override fun readSurroundingText(maxAround: Int): EditorSurroundingText? {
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

    public override fun replaceSelectedText(expectedSelected: String, replacement: String): Boolean {
        if (!capabilities.composing || expectedSelected.isEmpty()) return false
        val ic = connectionProvider() ?: return false
        val win = ic.getCursorTextWindow(expectedSelected.length.coerceAtLeast(InputSink.DEFAULT_SURROUNDING_CHARS))
            ?: return false
        val currentSelected = extractSurroundingTextFromWindow(win, 0).selectedText
        if (currentSelected != expectedSelected) return false
        val accepted = ic.commitText(replacement, 1)
        if (!accepted) return false
        synchronized(stateLock) {
            activeComposing = false
        }
        rebaselineAfterCompositionEnd(ic)
        return true
    }

    public override fun sendKey(keyCode: Int, metaState: Int) {
        val ic = connectionProvider() ?: return
        when (CursorNavigation.dispatchCursorMove(keyCode, metaState, capabilities.rawKeys, ic)) {
            CursorDispatchOutcome.CONSUMED_NOOP -> return
            CursorDispatchOutcome.MOVED -> {
                synchronized(stateLock) {
                    selectionTracker.recordUnpredictableEdit()
                }
                return
            }
            CursorDispatchOutcome.FALLBACK_KEY -> Unit
        }
        synchronized(stateLock) {
            selectionTracker.recordUnpredictableEdit()
        }
        ic.sendDownUpKeyEvent(keyCode, metaState)
    }

    public override fun performEditorAction(action: Int) {
        val ic = connectionProvider() ?: return
        synchronized(stateLock) {
            selectionTracker.recordUnpredictableEdit()
        }
        ic.performEditorAction(action)
    }

    public override fun commitImage(uri: String, mime: String, label: String?): Boolean {
        if (uri.isBlank() || mime.isBlank()) return false
        val ic = connectionProvider() ?: return false
        return ic.commitContent(uri, mime, label)
    }

    public override fun sendHostCommand(id: String, payload: String): Boolean {
        val ic = connectionProvider() ?: return false
        return ic.performPrivateCommand("$PRIVATE_CMD_PREFIX$id", payload)
    }

    public companion object {
        public const val PRIVATE_CMD_PREFIX: String = "dev.duoime.cmd."
        private const val NANOS_PER_MS: Long = 1_000_000L
    }
}
