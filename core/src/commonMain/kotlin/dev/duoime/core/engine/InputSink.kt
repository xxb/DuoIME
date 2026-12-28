// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.engine

import dev.duoime.core.model.SinkCapabilities

/**
 * Outcome of an atomic [InputSink.deleteTrailingText] attempt.
 */
public enum class TrailingDeleteResult {
    /** Atomically verified and deleted the expected trailing text. */
    DELETED,

    /**
     * Sink handles trailing deletion natively but safely refused (disconnected/dead connection,
     * trailing text mismatch, or host rejected deletion). Callers must NOT fall back to blind
     * [InputSink.deleteBackward] loops.
     */
    ABORTED,

    /** Sink does not implement atomic trailing deletion; callers may fall back to [InputSink.deleteBackward]. */
    UNSUPPORTED
}

/**
 * Compact snapshot of text surrounding the active editor cursor/selection, used by standard
 * (non-terminal) editors for post-commit Chinese reconversion.
 */
public data class EditorSurroundingText(
    val textBeforeCursor: String = "",
    val selectedText: String = "",
    val textAfterCursor: String = ""
)

/**
 * Output boundary for committing text, key events, images, and host commands.
 * Backed by `InputConnection` in `:app` and by host-supplied callbacks in `:duoime-embed`.
 */
public interface InputSink {
    public val capabilities: SinkCapabilities

    public fun commitText(text: CharSequence)

    /**
     * Commits [text] and returns `true` iff the underlying editor connection accepted the write.
     * Defaults to delegating to [commitText] and returning `true` for source compatibility.
     */
    public fun commitTextConfirmed(text: CharSequence): Boolean {
        commitText(text)
        return true
    }

    public fun setComposing(text: CharSequence?)

    public fun deleteBackward(count: Int = 1)

    /**
     * Deletes [deleteCount] trailing characters and immediately commits [replacement] in strict
     * order. Sinks backed by Android `InputConnection` should prefer `deleteSurroundingText` on
     * the same IPC queue as `commitText` so asynchronous `KEYCODE_DEL` events cannot race ahead
     * of or behind the committed replacement text.
     */
    public fun replaceBackwardAndCommit(deleteCount: Int, replacement: CharSequence): Boolean {
        if (deleteCount > 0) deleteBackward(deleteCount)
        return if (replacement.isEmpty()) true else commitTextConfirmed(replacement)
    }

    /**
     * Atomically verifies and deletes [expectedText] immediately before the cursor when supported
     * by the host sink.
     */
    public fun deleteTrailingText(expectedText: String): TrailingDeleteResult = TrailingDeleteResult.UNSUPPORTED

    /**
     * Reads a small text window around the active cursor/selection when supported by a standard
     * editor sink. Returns `null` for terminals and sinks without surrounding-text access.
     */
    public fun readSurroundingText(maxAround: Int = DEFAULT_SURROUNDING_CHARS): EditorSurroundingText? = null

    /**
     * Atomically verifies that the current selection equals [expectedSelected] and replaces it with
     * [replacement], returning `true` iff the replacement succeeded.
     */
    public fun replaceSelectedText(expectedSelected: String, replacement: String): Boolean = false

    public fun sendKey(keyCode: Int, metaState: Int = 0)

    public fun performEditorAction(action: Int)

    /**
     * Commits an exported image (e.g., whiteboard sketch) identified by a URI string.
     * Kept as [String] in pure-JVM `:core` and converted to `android.net.Uri` in Android modules.
     */
    public fun commitImage(uri: String, mime: String, label: String? = null): Boolean = false

    /**
     * Sends an opaque extension command to the host app (`performPrivateCommand` or embed callback).
     */
    public fun sendHostCommand(id: String, payload: String): Boolean = false

    public companion object {
        public const val DEFAULT_SURROUNDING_CHARS: Int = 8
    }
}
