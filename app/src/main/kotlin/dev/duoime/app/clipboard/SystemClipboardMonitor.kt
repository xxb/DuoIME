// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.clipboard

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import java.security.MessageDigest

/**
 * Pure-JVM snapshot of a candidate clip read from Android's `ClipboardManager`.
 */
internal data class ClipCandidate(
    val text: String?,
    val isSensitive: Boolean,
    val timestampMillis: Long = 0L
)

/**
 * Snapshot of active privacy & recording gates evaluated synchronously at clip-check time.
 */
internal data class ClipboardRecordingPolicy(
    val recordingEnabled: Boolean,
    val isIncognito: Boolean,
    val isPasswordField: Boolean
)

internal const val EXTRA_IS_SENSITIVE_COMPAT: String = "android.content.extra.IS_SENSITIVE"

/**
 * Pure-JVM privacy gate deciding whether [candidate] may be stored in local offline history.
 */
internal fun shouldRecordSystemClip(
    candidate: ClipCandidate,
    recordingEnabled: Boolean,
    isIncognito: Boolean,
    isPasswordField: Boolean
): Boolean {
    if (!recordingEnabled || isIncognito || isPasswordField) return false
    if (candidate.isSensitive) return false
    return !candidate.text.isNullOrBlank()
}

/**
 * Deterministic pure-JVM signature for deduplicating system clipboard reads and preventing
 * deleted/cleared or skipped-while-paused clips from being retroactively resurrected.
 */
internal fun extractClipSignature(text: String?, timestampMillis: Long = 0L): String? {
    if (text.isNullOrBlank()) return null
    val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
    val hex = digest.joinToString("") { "%02x".format(it) }
    return "$timestampMillis:$hex"
}

/**
 * Pure-JVM stateful clipboard sync engine tracking `lastSeenClipSignature`:
 * - Preserves `lastSeenClipSignature` when [candidate] is `null` (Android 10+ background reads).
 * - Advances `lastSeenClipSignature` on BOTH recorded and privacy-skipped clips so a secret clip
 *   copied in a password/incognito field is not retroactively captured on returning to a normal field.
 * - Supports explicit [markCurrentClipSeen] on delete/clear to prevent zombie resurrection.
 */
internal class ClipboardSyncEngine {
    private val lock = Any()
    private var lastSeenClipSignature: String? = null

    internal val currentSignatureForTest: String?
        get() = synchronized(lock) { lastSeenClipSignature }

    fun processCandidate(
        candidate: ClipCandidate?,
        policy: ClipboardRecordingPolicy,
        onRecord: (String) -> Unit
    ): Boolean {
        if (candidate == null) return false
        val sig = extractClipSignature(candidate.text, candidate.timestampMillis) ?: return false
        val shouldRecord: Boolean
        synchronized(lock) {
            if (sig == lastSeenClipSignature) return false
            lastSeenClipSignature = sig
            shouldRecord = shouldRecordSystemClip(
                candidate = candidate,
                recordingEnabled = policy.recordingEnabled,
                isIncognito = policy.isIncognito,
                isPasswordField = policy.isPasswordField
            )
        }
        if (shouldRecord) {
            onRecord(candidate.text!!)
            return true
        }
        return false
    }

    fun markCurrentClipSeen(candidate: ClipCandidate?) {
        if (candidate == null) return
        val sig = extractClipSignature(candidate.text, candidate.timestampMillis) ?: return
        synchronized(lock) {
            lastSeenClipSignature = sig
        }
    }
}

/**
 * Checks BOTH Android 13+ [ClipDescription.EXTRA_IS_SENSITIVE] and the backward-compatible
 * `"android.content.extra.IS_SENSITIVE"` extra key without triggering Android Lint `NewApi`.
 */
internal fun isClipDescriptionSensitive(description: ClipDescription?): Boolean {
    val extras = description?.extras ?: return false
    val compatSensitive = extras.getBoolean(EXTRA_IS_SENSITIVE_COMPAT, false)
    val apiSensitive = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false)
    } else {
        false
    }
    return compatSensitive || apiSensitive
}

/**
 * Android framework [ClipboardManager] listener + on-demand `onStartInputView()` sync wrapper.
 * Zero extra manifest permissions (`InputMethodService` has foreground clipboard read access).
 */
internal class SystemClipboardMonitor(
    context: Context,
    private val store: ClipboardHistoryStore,
    private val policyProvider: () -> ClipboardRecordingPolicy
) {
    private val clipboardManager: ClipboardManager? =
        context.applicationContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    private val syncEngine = ClipboardSyncEngine()
    private var started: Boolean = false

    private val listener = ClipboardManager.OnPrimaryClipChangedListener {
        syncCurrentPrimaryClip()
    }

    fun start() {
        if (started) return
        started = true
        runCatching { clipboardManager?.addPrimaryClipChangedListener(listener) }
    }

    fun stop() {
        if (!started) return
        started = false
        runCatching { clipboardManager?.removePrimaryClipChangedListener(listener) }
    }

    fun syncCurrentPrimaryClip(policyOverride: ClipboardRecordingPolicy? = null) {
        val candidate = readPrimaryClipCandidate() ?: return
        val policy = policyOverride ?: policyProvider()
        syncEngine.processCandidate(candidate, policy) { text ->
            store.addClip(text)
        }
    }

    fun markCurrentClipSeen() {
        syncEngine.markCurrentClipSeen(readPrimaryClipCandidate())
    }

    @Suppress("TooGenericExceptionCaught")
    private fun readPrimaryClipCandidate(): ClipCandidate? {
        val cm = clipboardManager ?: return null
        return try {
            val description = cm.primaryClipDescription ?: return null
            val clip = cm.primaryClip ?: return null
            if (clip.itemCount <= 0) return null
            val text = clip.getItemAt(0)?.text?.toString()
            ClipCandidate(
                text = text,
                isSensitive = isClipDescriptionSensitive(description),
                timestampMillis = description.timestamp
            )
        } catch (_: Throwable) {
            null
        }
    }
}
