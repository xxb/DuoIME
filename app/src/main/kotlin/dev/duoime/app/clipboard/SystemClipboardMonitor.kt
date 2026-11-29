// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.clipboard

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import java.security.MessageDigest

/**
 * Pure-JVM snapshot of a candidate clip read atomically from a single Android `ClipData` object.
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

/**
 * Persistence seam for `lastSeenClipSignature` (SHA-256 hash + timestamp only, zero plaintext)
 * stored independently of history entries under `allowBackup=false` so skipped sensitive/password/
 * incognito clips and deleted/cleared clips stay suppressed across IME service recreation and
 * Settings-initiated Clear All.
 */
internal interface ClipSignatureStore {
    fun read(): String?

    fun write(signature: String)
}

internal class InMemoryClipSignatureStore(
    initialSignature: String? = null
) : ClipSignatureStore {
    @Volatile
    private var signature: String? = initialSignature

    override fun read(): String? = signature

    override fun write(signature: String) {
        this.signature = signature
    }
}

internal class SharedPreferencesClipSignatureStore(
    private val prefs: SharedPreferences
) : ClipSignatureStore {
    override fun read(): String? = prefs.getString(KEY_LAST_SEEN_CLIP_SIGNATURE, null)
        ?.takeIf { it.isNotEmpty() }

    override fun write(signature: String) {
        prefs.edit().putString(KEY_LAST_SEEN_CLIP_SIGNATURE, signature).apply()
    }

    companion object {
        internal const val PREFS_NAME: String = "duoime_clipboard_state"
        internal const val KEY_LAST_SEEN_CLIP_SIGNATURE: String = "last_seen_clip_signature"
    }
}

/**
 * Platform-neutral registration seam for `ClipboardManager.OnPrimaryClipChangedListener`,
 * enabling pure-JVM lifecycle testing of start/stop gating.
 */
internal interface ClipboardListenerRegistrar {
    fun register(onClipChanged: () -> Unit)

    fun unregister()
}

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

internal fun markCandidateSeen(candidate: ClipCandidate?, signatureStore: ClipSignatureStore) {
    if (candidate == null) return
    val sig = extractClipSignature(candidate.text, candidate.timestampMillis) ?: return
    signatureStore.write(sig)
}

/**
 * Pure-JVM stateful clipboard sync engine backed by a persistent [ClipSignatureStore]:
 * - Restores `lastSeenClipSignature` synchronously from [signatureStore] before first sync.
 * - Preserves `lastSeenClipSignature` when [candidate] is `null` (Android 10+ background reads).
 * - Advances & persists `lastSeenClipSignature` on BOTH recorded and privacy-skipped clips so a
 *   secret clip copied in a password/incognito/disabled/sensitive context is not retroactively
 *   captured on returning to a normal field or after IME service recreation.
 * - Supports explicit [markCurrentClipSeen] on delete/clear to prevent zombie resurrection.
 */
internal class ClipboardSyncEngine(
    private val signatureStore: ClipSignatureStore = InMemoryClipSignatureStore()
) {
    private val lock = Any()

    internal val currentSignatureForTest: String?
        get() = synchronized(lock) { signatureStore.read() }

    fun processCandidate(
        candidate: ClipCandidate?,
        policy: ClipboardRecordingPolicy,
        onRecord: (String) -> Unit
    ): Boolean {
        if (candidate == null) return false
        val sig = extractClipSignature(candidate.text, candidate.timestampMillis) ?: return false
        val shouldRecord: Boolean
        synchronized(lock) {
            if (sig == signatureStore.read()) return false
            signatureStore.write(sig)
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
            signatureStore.write(sig)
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
 * Reads a single atomic [ClipData] snapshot from [clipboardManager] so sensitivity metadata,
 * timestamp, and item text always originate from the exact same clip (eliminating TOCTOU races
 * between separate `primaryClipDescription` and `primaryClip` calls).
 */
@Suppress("TooGenericExceptionCaught")
internal fun readPrimaryClipCandidate(clipboardManager: ClipboardManager?): ClipCandidate? {
    val cm = clipboardManager ?: return null
    return try {
        extractCandidateFromClipData(cm.primaryClip)
    } catch (_: Throwable) {
        null
    }
}

/**
 * Returns `true` when a `ClipDescription` declares at least one image MIME type and zero
 * text MIME types so copied whiteboard PNGs (`ClipData.newUri` with `image/png`) never enter
 * text [ClipboardHistoryStore] or disturb text clip deduplication.
 */
internal fun isImageOnlyClipDescription(mimeTypes: List<String>): Boolean {
    var hasImage = false
    for (raw in mimeTypes) {
        val base = raw.substringBefore(';').trim().lowercase()
        if (base.isEmpty()) continue
        if (base.startsWith("text/")) return false
        if (base.startsWith("image/")) hasImage = true
    }
    return hasImage
}

internal fun extractCandidateFromClipParts(
    mimeTypes: List<String>,
    itemText: CharSequence?,
    isSensitive: Boolean,
    timestampMillis: Long
): ClipCandidate? {
    if (isImageOnlyClipDescription(mimeTypes)) return null
    val text = itemText?.toString()
    return ClipCandidate(
        text = text,
        isSensitive = isSensitive,
        timestampMillis = timestampMillis
    )
}

internal fun extractCandidateFromClipData(clip: ClipData?): ClipCandidate? {
    if (clip == null || clip.itemCount <= 0) return null
    val description = clip.description ?: return null
    val mimeTypes = List(description.mimeTypeCount) { idx -> description.getMimeType(idx).orEmpty() }
    return extractCandidateFromClipParts(
        mimeTypes = mimeTypes,
        itemText = clip.getItemAt(0)?.text,
        isSensitive = isClipDescriptionSensitive(description),
        timestampMillis = description.timestamp
    )
}

private class AndroidClipboardListenerRegistrar(
    private val clipboardManager: ClipboardManager?
) : ClipboardListenerRegistrar {
    private var activeListener: ClipboardManager.OnPrimaryClipChangedListener? = null

    override fun register(onClipChanged: () -> Unit) {
        if (activeListener != null) return
        val listener = ClipboardManager.OnPrimaryClipChangedListener { onClipChanged() }
        activeListener = listener
        runCatching { clipboardManager?.addPrimaryClipChangedListener(listener) }
    }

    override fun unregister() {
        val listener = activeListener ?: return
        activeListener = null
        runCatching { clipboardManager?.removePrimaryClipChangedListener(listener) }
    }
}

/**
 * Active-input-view-gated clipboard listener + on-demand `onStartInputView()` sync wrapper.
 * Zero extra manifest permissions (`InputMethodService` has foreground clipboard read access).
 *
 * Returning `null` from [policyProvider] (when no live `EditorInfo` / input view is active)
 * fails closed without mutating `lastSeenClipSignature`.
 */
internal class SystemClipboardMonitor internal constructor(
    private val clipReader: () -> ClipCandidate?,
    private val listenerRegistrar: ClipboardListenerRegistrar,
    private val store: ClipboardHistoryStore,
    signatureStore: ClipSignatureStore,
    private val policyProvider: () -> ClipboardRecordingPolicy?
) {
    constructor(
        context: Context,
        store: ClipboardHistoryStore,
        signatureStore: ClipSignatureStore,
        policyProvider: () -> ClipboardRecordingPolicy?
    ) : this(
        clipReader = createAndroidClipReader(context),
        listenerRegistrar = AndroidClipboardListenerRegistrar(resolveClipboardManager(context)),
        store = store,
        signatureStore = signatureStore,
        policyProvider = policyProvider
    )

    private val syncEngine = ClipboardSyncEngine(signatureStore)

    @Volatile
    private var started: Boolean = false

    fun start() {
        if (started) return
        started = true
        listenerRegistrar.register {
            if (!started) return@register
            syncCurrentPrimaryClip()
        }
    }

    fun stop() {
        if (!started) return
        started = false
        listenerRegistrar.unregister()
    }

    fun syncCurrentPrimaryClip(policyOverride: ClipboardRecordingPolicy? = null): Boolean {
        val policy = policyOverride ?: policyProvider() ?: return false
        val candidate = clipReader() ?: return false
        return syncEngine.processCandidate(candidate, policy) { text ->
            store.addClip(text)
        }
    }

    fun markCurrentClipSeen() {
        syncEngine.markCurrentClipSeen(clipReader())
    }

    companion object {
        private fun resolveClipboardManager(context: Context): ClipboardManager? =
            context.applicationContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager

        private fun createAndroidClipReader(context: Context): () -> ClipCandidate? {
            val cm = resolveClipboardManager(context)
            return { readPrimaryClipCandidate(cm) }
        }
    }
}
