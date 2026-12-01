// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.clipboard

import android.content.SharedPreferences
import dev.duoime.app.ime.resolveClipboardRecordingPolicy
import dev.duoime.app.ime.resolveDirectPasteText
import dev.duoime.app.settings.DuoImeSettings
import dev.duoime.core.model.ClipboardEntry
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.FieldKind
import dev.duoime.runtime.clipboard.clearClipboardWithSuppression
import java.io.File
import java.nio.file.Files
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardHistoryStoreAndMonitorTest {

    private class ManualExecutorService : AbstractExecutorService() {
        private val queue = ArrayDeque<Runnable>()
        private var isShutdownFlag = false

        override fun execute(command: Runnable) {
            synchronized(queue) {
                queue.addLast(command)
            }
        }

        fun drainAll() {
            while (true) {
                val next = synchronized(queue) {
                    if (queue.isEmpty()) null else queue.removeFirst()
                } ?: break
                next.run()
            }
        }

        override fun shutdown() {
            isShutdownFlag = true
        }

        override fun shutdownNow(): MutableList<Runnable> {
            isShutdownFlag = true
            return synchronized(queue) {
                val list = queue.toMutableList()
                queue.clear()
                list
            }
        }

        override fun isShutdown(): Boolean = isShutdownFlag

        override fun isTerminated(): Boolean = isShutdownFlag && synchronized(queue) { queue.isEmpty() }

        override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true
    }

    private class FakeListenerRegistrar : ClipboardListenerRegistrar {
        var registerCount: Int = 0
        var unregisterCount: Int = 0
        var isRegistered: Boolean = false
        private var callback: (() -> Unit)? = null

        override fun register(onClipChanged: () -> Unit) {
            registerCount++
            isRegistered = true
            callback = onClipChanged
        }

        override fun unregister() {
            unregisterCount++
            isRegistered = false
        }

        fun fireLastCallback() {
            callback?.invoke()
        }
    }

    private class SimpleSharedPreferences : SharedPreferences {
        private val map = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)

        override fun getString(key: String, defValue: String?): String? = map[key] as? String ?: defValue

        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = defValues

        override fun getInt(key: String, defValue: Int): Int = map[key] as? Int ?: defValue

        override fun getLong(key: String, defValue: Long): Long = map[key] as? Long ?: defValue

        override fun getFloat(key: String, defValue: Float): Float = map[key] as? Float ?: defValue

        override fun getBoolean(key: String, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue

        override fun contains(key: String): Boolean = map.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val updates = LinkedHashMap<String, Any?>()

            override fun putString(key: String, value: String?): SharedPreferences.Editor = apply {
                updates[key] = value
            }

            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor = this

            override fun putInt(key: String, value: Int): SharedPreferences.Editor = this

            override fun putLong(key: String, value: Long): SharedPreferences.Editor = this

            override fun putFloat(key: String, value: Float): SharedPreferences.Editor = this

            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = this

            override fun remove(key: String): SharedPreferences.Editor = apply { updates[key] = null }

            override fun clear(): SharedPreferences.Editor = this

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                for ((k, v) in updates) {
                    if (v == null) map.remove(k) else map[k] = v
                }
            }
        }

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener
        ) = Unit
    }

    private fun newTempHistoryFile(): File =
        Files.createTempDirectory("duoime-clip-test").toFile().resolve("history.json")

    @Test
    fun appDelegationPersistsClipboardRegistryClearSuppressionAndPolicyGates() {
        val backingPrefs = SimpleSharedPreferences()
        val file = newTempHistoryFile()
        val exec = ManualExecutorService()
        val store = ClipboardHistoryStore(storageFile = file, ioExecutor = exec)
        exec.drainAll()

        val openPolicy = ClipboardRecordingPolicy(recordingEnabled = true, isIncognito = false, isPasswordField = false)
        val pwdPolicy = ClipboardRecordingPolicy(recordingEnabled = true, isIncognito = false, isPasswordField = true)
        var systemClip: ClipCandidate? =
            ClipCandidate(text = "secret-pass", isSensitive = false, timestampMillis = 100L)

        val monitor1 = SystemClipboardMonitor(
            clipReader = { systemClip },
            listenerRegistrar = FakeListenerRegistrar(),
            store = store,
            signatureStore = SharedPreferencesClipSignatureStore(backingPrefs),
            policyProvider = { pwdPolicy }
        )
        assertFalse(monitor1.syncCurrentPrimaryClip())
        assertTrue(store.entries.value.isEmpty())

        val monitor2 = SystemClipboardMonitor(
            clipReader = { systemClip },
            listenerRegistrar = FakeListenerRegistrar(),
            store = store,
            signatureStore = SharedPreferencesClipSignatureStore(backingPrefs),
            policyProvider = { openPolicy }
        )
        assertFalse(monitor2.syncCurrentPrimaryClip())

        systemClip = ClipCandidate(text = "normal-clip", isSensitive = false, timestampMillis = 200L)
        assertTrue(monitor2.syncCurrentPrimaryClip())
        assertEquals(listOf("normal-clip"), store.entries.value.map { it.text })

        systemClip = ClipCandidate(text = "pre-clear-clip", isSensitive = false, timestampMillis = 300L)
        clearClipboardWithSuppression(
            store = store,
            clipReader = { systemClip },
            signatureStore = SharedPreferencesClipSignatureStore(backingPrefs)
        )
        assertTrue(store.entries.value.isEmpty())
        assertNotNull(SharedPreferencesClipSignatureStore(backingPrefs).read())
        assertFalse(monitor2.syncCurrentPrimaryClip())

        exec.drainAll()
        store.close()
        exec.shutdown()
    }

    @Test
    fun appDelegationResolvesPolicyDirectPasteAndImageOnlyFiltering() {
        assertNull(resolveClipboardRecordingPolicy(false, DuoImeSettings(), EditorContext(fieldKind = FieldKind.TEXT)))
        assertNull(resolveClipboardRecordingPolicy(true, DuoImeSettings(), null))
        val pwdPolicy = resolveClipboardRecordingPolicy(
            isInputViewActive = true,
            settings = DuoImeSettings(clipboardEnabled = true),
            editorContext = EditorContext(isPassword = true, fieldKind = FieldKind.PASSWORD)
        )
        assertNotNull(pwdPolicy)
        assertTrue(pwdPolicy!!.isPasswordField)
        assertTrue(pwdPolicy.isIncognito)

        val history = listOf(
            ClipboardEntry("p1", "older-pinned", pinned = true, createdAtMillis = 10L, updatedAtMillis = 100L),
            ClipboardEntry("u1", "newest-recent", pinned = false, createdAtMillis = 20L, updatedAtMillis = 500L)
        )
        assertEquals("newest-recent", resolveDirectPasteText(liveCandidate = null, historyEntries = history))
        assertEquals(
            "live-text",
            resolveDirectPasteText(ClipCandidate("live-text", isSensitive = false, timestampMillis = 999L), history)
        )
        assertTrue(isImageOnlyClipDescription(listOf("image/png")))
        assertNull(extractCandidateFromClipParts(listOf("image/png"), "content://img", false, 1_000L))
        assertNull(extractCandidateFromClipData(null))

        val registrar = FakeListenerRegistrar()
        val file = newTempHistoryFile()
        val exec = ManualExecutorService()
        val store = ClipboardHistoryStore(storageFile = file, ioExecutor = exec)
        exec.drainAll()
        val sigStore = InMemoryClipSignatureStore()
        var currentClip: ClipCandidate? = ClipCandidate("clip", isSensitive = false, timestampMillis = 100L)
        val monitor = SystemClipboardMonitor(
            clipReader = { currentClip },
            listenerRegistrar = registrar,
            store = store,
            signatureStore = sigStore,
            policyProvider = { ClipboardRecordingPolicy(true, false, false) }
        )
        monitor.start()
        assertTrue(registrar.isRegistered)
        registrar.fireLastCallback()
        assertEquals(listOf("clip"), store.entries.value.map { it.text })
        monitor.stop()
        assertFalse(registrar.isRegistered)
        currentClip = ClipCandidate("after-stop", isSensitive = false, timestampMillis = 200L)
        registrar.fireLastCallback()
        assertEquals(listOf("clip"), store.entries.value.map { it.text })
        assertEquals(extractClipSignature("clip", 100L), sigStore.read())

        exec.drainAll()
        store.close()
        exec.shutdown()
    }
}
