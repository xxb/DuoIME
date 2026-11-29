// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.engine

import dev.duoime.core.model.SinkCapabilities

/**
 * Outcome of an atomic [InputSink.deleteTrailingText] attempt.
 */
enum class TrailingDeleteResult {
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
 * Output boundary for committing text, key events, images, and host commands.
 * Backed by `InputConnection` in `:app` and by host-supplied callbacks in `:duoime-embed`.
 */
interface InputSink {
    val capabilities: SinkCapabilities

    fun commitText(text: CharSequence)

    /**
     * Commits [text] and returns `true` iff the underlying editor connection accepted the write.
     * Defaults to delegating to [commitText] and returning `true` for source compatibility.
     */
    fun commitTextConfirmed(text: CharSequence): Boolean {
        commitText(text)
        return true
    }

    fun setComposing(text: CharSequence?)

    fun deleteBackward(count: Int = 1)

    /**
     * Atomically verifies and deletes [expectedText] immediately before the cursor when supported
     * by the host sink.
     */
    fun deleteTrailingText(expectedText: String): TrailingDeleteResult = TrailingDeleteResult.UNSUPPORTED

    fun sendKey(keyCode: Int, metaState: Int = 0)

    fun performEditorAction(action: Int)

    /**
     * Commits an exported image (e.g., whiteboard sketch) identified by a URI string.
     * Kept as [String] in pure-JVM `:core` and converted to `android.net.Uri` in Android modules.
     */
    fun commitImage(uri: String, mime: String, label: String? = null): Boolean = false

    /**
     * Sends an opaque extension command to the host app (`performPrivateCommand` or embed callback).
     */
    fun sendHostCommand(id: String, payload: String): Boolean = false
}
