// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.clipboard

import android.content.SharedPreferences
import dev.duoime.core.model.ClipboardEntry
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.FieldKind
import dev.duoime.runtime.settings.DuoImeSettings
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
        Files.createTempDirectory("duoime-runtime-clip-test").toFile().resolve("history.json")

    @Test
    fun storeOrdersPinnedAboveUnpinnedDedupesPreservingPinCapsAndTruncatesSafely() {
        val file = newTempHistoryFile()
        var now = 1_000L
        var seq = 0
        val store = ClipboardHistoryStore(
            storageFile = file,
            clockMillis = {
                now += 10L
                now
            },
            idGenerator = { "id-${++seq}" }
        )
        store.awaitPendingIo()

        assertFalse(store.addClip(""))
        assertFalse(store.addClip("   \n\t  "))
        assertTrue(store.entries.value.isEmpty())

        assertNull(ClipboardHistoryStore.truncateText(""))
        assertEquals("  ", ClipboardHistoryStore.truncateText("  "))
        val emoji = "\uD83D\uDE00"
        val boundaryInput = "a".repeat(ClipboardHistoryStore.MAX_CLIP_CHARS - 1) + emoji
        val truncated = ClipboardHistoryStore.truncateText(boundaryInput)
        assertNotNull(truncated)
        assertEquals(ClipboardHistoryStore.MAX_CLIP_CHARS - 1, truncated!!.length)
        assertFalse(truncated.last().isHighSurrogate())

        for (i in 1..35) {
            assertTrue(store.addClip("clip-$i"))
        }
        assertEquals(ClipboardHistoryStore.MAX_UNPINNED, store.entries.value.size)
        assertEquals("clip-35", store.entries.value.first().text)

        val id10 = store.entries.value.first { it.text == "clip-10" }.id
        val id20 = store.entries.value.first { it.text == "clip-20" }.id
        assertTrue(store.togglePin(id10))
        assertTrue(store.togglePin(id20))
        assertEquals(listOf("clip-20", "clip-10"), store.entries.value.take(2).map { it.text })

        assertTrue(store.addClip("clip-10"))
        assertEquals("clip-10", store.entries.value.first().text)
        assertTrue(store.entries.value.first().pinned)

        for (i in 1..20) {
            val text = "pin-extra-$i"
            assertTrue(store.addClip(text))
            val id = store.entries.value.first { it.text == text }.id
            assertTrue(store.togglePin(id))
        }
        assertEquals(ClipboardHistoryStore.MAX_PINNED, store.entries.value.count { it.pinned })

        store.clear(includePinned = false)
        assertEquals(ClipboardHistoryStore.MAX_PINNED, store.entries.value.size)
        store.clear(includePinned = true)
        assertTrue(store.entries.value.isEmpty())

        store.awaitPendingIo()
        store.close()
    }

    @Test
    fun storeReplaysPreHydrationOpsAndPersistsAcrossRestartsAndLeavesExternalExecutorOpen() {
        val file = newTempHistoryFile()
        var now = 5_000L
        val seed = ClipboardHistoryStore(storageFile = file, clockMillis = {
            now += 10L
            now
        })
        seed.awaitPendingIo()
        seed.addClip("disk-pinned")
        seed.addClip("disk-recent")
        seed.addClip("disk-delete")
        seed.togglePin(seed.entries.value.first { it.text == "disk-pinned" }.id)
        seed.awaitPendingIo()
        seed.close()

        val exec = ManualExecutorService()
        var seq = 0
        val cold = ClipboardHistoryStore(
            storageFile = file,
            ioExecutor = exec,
            clockMillis = {
                now += 10L
                now
            },
            idGenerator = { "pre-${++seq}" }
        )
        cold.addClip("fresh")
        cold.addClip("disk-recent")
        cold.togglePin(cold.entries.value.first { it.text == "disk-recent" }.id)
        cold.addClip("disk-delete")
        cold.delete(cold.entries.value.first { it.text == "disk-delete" }.id)
        exec.drainAll()

        val texts = cold.entries.value.map { it.text }
        assertTrue("disk-pinned" in texts)
        assertTrue("fresh" in texts)
        assertTrue(cold.entries.value.first { it.text == "disk-recent" }.pinned)
        assertFalse("disk-delete" in texts)

        // Closing store with caller-owned executor must not shut down caller's executor
        cold.close()
        assertFalse(exec.isShutdown)
        exec.shutdown()

        // Corrupt JSON degrades cleanly
        file.writeText("{broken-json", Charsets.UTF_8)
        val corrupt = ClipboardHistoryStore(storageFile = file)
        corrupt.awaitPendingIo()
        assertTrue(corrupt.entries.value.isEmpty())
        corrupt.close()
    }

    @Test
    fun syncEngineAndMonitorEnforcePrivacyPersistenceClearSuppressionAndImageFiltering() {
        val openPolicy = ClipboardRecordingPolicy(recordingEnabled = true, isIncognito = false, isPasswordField = false)
        val pwdPolicy = ClipboardRecordingPolicy(recordingEnabled = true, isIncognito = false, isPasswordField = true)
        val backingPrefs = SimpleSharedPreferences()
        val file = newTempHistoryFile()
        val store = ClipboardHistoryStore(storageFile = file)
        store.awaitPendingIo()

        var systemClip: ClipCandidate? = ClipCandidate("secret-pwd", isSensitive = false, timestampMillis = 100L)
        val registrar = FakeListenerRegistrar()
        val monitor1 = SystemClipboardMonitor(
            clipReader = { systemClip },
            listenerRegistrar = registrar,
            store = store,
            signatureStore = SharedPreferencesClipSignatureStore(backingPrefs),
            policyProvider = { pwdPolicy }
        )
        assertFalse(monitor1.syncCurrentPrimaryClip())
        assertTrue(store.entries.value.isEmpty())

        // Recreated monitor restores persisted signature and skips retroactive capture
        val monitor2 = SystemClipboardMonitor(
            clipReader = { systemClip },
            listenerRegistrar = FakeListenerRegistrar(),
            store = store,
            signatureStore = SharedPreferencesClipSignatureStore(backingPrefs),
            policyProvider = { openPolicy }
        )
        assertFalse(monitor2.syncCurrentPrimaryClip())
        assertTrue(store.entries.value.isEmpty())

        // Normal clip records, then clearClipboardWithSuppression suppresses resurrection
        systemClip = ClipCandidate("normal-text", isSensitive = false, timestampMillis = 200L)
        assertTrue(monitor2.syncCurrentPrimaryClip())
        assertEquals(listOf("normal-text"), store.entries.value.map { it.text })

        systemClip = ClipCandidate("cleared-text", isSensitive = false, timestampMillis = 300L)
        clearClipboardWithSuppression(store, { systemClip }, SharedPreferencesClipSignatureStore(backingPrefs))
        assertTrue(store.entries.value.isEmpty())
        assertFalse(monitor2.syncCurrentPrimaryClip())

        // Image-only clip is ignored without disturbing text dedup
        assertTrue(isImageOnlyClipDescription(listOf("image/png")))
        assertNull(extractCandidateFromClipParts(listOf("image/png"), "content://img", false, 400L))
        assertNull(extractCandidateFromClipData(null))

        // Direct paste prefers live clip and falls back to newest history item
        val history = listOf(
            ClipboardEntry("p1", "older-pin", pinned = true, createdAtMillis = 1L, updatedAtMillis = 10L),
            ClipboardEntry("u1", "newer-item", pinned = false, createdAtMillis = 2L, updatedAtMillis = 50L)
        )
        assertEquals("live", ClipboardHistoryStore.resolveDirectPasteText(ClipCandidate("live", false, 1L), history))
        assertEquals("newer-item", ClipboardHistoryStore.resolveDirectPasteText(null, history))

        // Policy resolver fails closed when inactive or context missing
        assertNull(resolveClipboardRecordingPolicy(false, DuoImeSettings(), EditorContext()))
        assertNull(resolveClipboardRecordingPolicy(true, DuoImeSettings(), null))
        val resolvedPwd = resolveClipboardRecordingPolicy(
            true,
            DuoImeSettings(clipboardEnabled = true),
            EditorContext(isPassword = true, fieldKind = FieldKind.PASSWORD)
        )
        assertNotNull(resolvedPwd)
        assertTrue(resolvedPwd!!.isPasswordField)
        assertTrue(resolvedPwd.isIncognito)

        monitor1.start()
        assertTrue(registrar.isRegistered)
        monitor1.close()
        assertFalse(registrar.isRegistered)
        registrar.fireLastCallback()

        store.awaitPendingIo()
        store.close()
    }

    @Test
    fun mutationsAfterCloseAndShutdownExecutorNeverThrowRejectedExecution() {
        val file = newTempHistoryFile()
        val store = ClipboardHistoryStore(storageFile = file)
        store.awaitPendingIo()
        store.addClip("before-close")
        val id = store.entries.value.single().id
        store.close()

        // Mutating after close must never throw RejectedExecutionException
        assertTrue(store.addClip("after-close"))
        assertTrue(store.togglePin(id))
        assertTrue(store.delete(id))
        store.clear(includePinned = true)
        store.awaitPendingIo()

        // Already-shutdown injected executor must also degrade cleanly without throwing
        val rejectingExec = java.util.concurrent.Executors.newSingleThreadExecutor()
        rejectingExec.shutdown()
        val closedExecStore = ClipboardHistoryStore(storageFile = file, ioExecutor = rejectingExec)
        assertTrue(closedExecStore.addClip("with-shutdown-executor"))
        closedExecStore.clear(includePinned = true)
        closedExecStore.close()
    }
}
