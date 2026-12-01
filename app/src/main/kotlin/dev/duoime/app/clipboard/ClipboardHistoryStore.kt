// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.clipboard

import android.content.ClipboardManager
import android.content.Context
import dev.duoime.runtime.clipboard.clearClipboardWithSuppression

typealias ClipboardHistoryStore = dev.duoime.runtime.clipboard.ClipboardHistoryStore

/**
 * Single-process registry sharing one [ClipboardHistoryStore] and persisted [ClipSignatureStore]
 * across `DuoImeService` and `MainActivity`.
 *
 * `clearAllFromSettings()` persists the active system clip signature directly into the shared
 * [ClipSignatureStore] (even if `DuoImeService` is not running) before clearing history so the
 * cleared clip is never resurrected on the next IME start.
 */
internal object DuoImeClipboardRegistry {
    private val lock = Any()
    private var storeInstance: ClipboardHistoryStore? = null
    private var signatureStoreInstance: ClipSignatureStore? = null

    fun getStore(context: Context): ClipboardHistoryStore {
        val existing = storeInstance
        if (existing != null) return existing
        return synchronized(lock) {
            storeInstance ?: ClipboardHistoryStore.forContext(context.applicationContext)
                .also { storeInstance = it }
        }
    }

    fun getSignatureStore(context: Context): ClipSignatureStore {
        val existing = signatureStoreInstance
        if (existing != null) return existing
        return synchronized(lock) {
            signatureStoreInstance ?: SharedPreferencesClipSignatureStore(context.applicationContext)
                .also { signatureStoreInstance = it }
        }
    }

    fun clearAllFromSettings(context: Context) {
        val appContext = context.applicationContext
        val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clearAllWithSuppression(
            store = getStore(appContext),
            clipReader = { readPrimaryClipCandidate(cm) },
            signatureStore = getSignatureStore(appContext)
        )
    }

    internal fun clearAllWithSuppression(
        store: ClipboardHistoryStore,
        clipReader: () -> ClipCandidate?,
        signatureStore: ClipSignatureStore
    ) {
        clearClipboardWithSuppression(store, clipReader, signatureStore)
    }
}
