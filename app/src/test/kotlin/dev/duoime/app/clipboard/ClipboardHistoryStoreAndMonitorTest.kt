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

    private fun newTempHistoryFile(): File =
        Files.createTempDirectory("duoime-clip-test").toFile().resolve("history.json")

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

        // Blank & whitespace rejected
        assertFalse(store.addClip(""))
        assertFalse(store.addClip("   \n\t  "))
        assertTrue(store.entries.value.isEmpty())

        // Surrogate-pair-safe truncation at MAX_CLIP_CHARS (4096) via shared truncateText helper
        assertNull(ClipboardHistoryStore.truncateText(""))
        assertEquals("  ", ClipboardHistoryStore.truncateText("  "))
        val emoji = "\uD83D\uDE00" // 2 UTF-16 code units
        val boundaryInput = "a".repeat(ClipboardHistoryStore.MAX_CLIP_CHARS - 1) + emoji
        val truncated = ClipboardHistoryStore.truncateText(boundaryInput)
        assertNotNull(truncated)
        assertEquals(ClipboardHistoryStore.MAX_CLIP_CHARS - 1, truncated!!.length)
        assertFalse(truncated.last().isHighSurrogate())
        assertEquals(truncated, ClipboardHistoryStore.normalizeClipText(boundaryInput))

        val exactOverlong = "b".repeat(ClipboardHistoryStore.MAX_CLIP_CHARS + 50)
        assertEquals(
            ClipboardHistoryStore.MAX_CLIP_CHARS,
            ClipboardHistoryStore.normalizeClipText(exactOverlong)!!.length
        )

        // Add 35 unpinned -> capped at 30 newest-first
        for (i in 1..35) {
            assertTrue(store.addClip("clip-$i"))
        }
        assertEquals(ClipboardHistoryStore.MAX_UNPINNED, store.entries.value.size)
        assertEquals("clip-35", store.entries.value.first().text)
        assertEquals("clip-6", store.entries.value.last().text)

        // Pin clip-10 and clip-20 -> pinned appear above unpinned, newest pinned first
        val id10 = store.entries.value.first { it.text == "clip-10" }.id
        val id20 = store.entries.value.first { it.text == "clip-20" }.id
        assertTrue(store.togglePin(id10))
        assertTrue(store.togglePin(id20))
        assertEquals(listOf("clip-20", "clip-10"), store.entries.value.take(2).map { it.text })
        assertTrue(store.entries.value.take(2).all { it.pinned })

        // Re-copying an existing pinned clip dedupes in-place, preserves pinned=true, and bumps to top of pinned
        assertTrue(store.addClip("clip-10"))
        assertEquals(1, store.entries.value.count { it.text == "clip-10" })
        assertEquals("clip-10", store.entries.value.first().text)
        assertTrue(store.entries.value.first().pinned)

        // Pinning > 20 entries demotes the oldest pinned to unpinned
        for (i in 1..20) {
            val text = "pin-extra-$i"
            assertTrue(store.addClip(text))
            val id = store.entries.value.first { it.text == text }.id
            assertTrue(store.togglePin(id))
        }
        val pinned = store.entries.value.filter { it.pinned }
        val unpinned = store.entries.value.filterNot { it.pinned }
        assertEquals(ClipboardHistoryStore.MAX_PINNED, pinned.size)
        assertEquals("pin-extra-20", pinned.first().text)
        assertEquals("pin-extra-1", pinned.last().text)
        assertTrue("Oldest pinned clip-20 should be demoted to unpinned", unpinned.any { it.text == "clip-20" })
        assertTrue("Oldest pinned clip-10 should be demoted to unpinned", unpinned.any { it.text == "clip-10" })

        // Clear recent keeps pinned, clear all removes everything
        store.clear(includePinned = false)
        assertEquals(ClipboardHistoryStore.MAX_PINNED, store.entries.value.size)
        assertTrue(store.entries.value.all { it.pinned })

        store.clear(includePinned = true)
        assertTrue(store.entries.value.isEmpty())

        store.awaitPendingIo()
        store.shutdown()
    }

    @Test
    fun storePersistsAtomicallyAcrossRestartsAndDegradesCleanlyOnCorruptJson() {
        val file = newTempHistoryFile()
        var now = 5_000L
        val first = ClipboardHistoryStore(
            storageFile = file,
            clockMillis = {
                now += 100L
                now
            }
        )
        first.awaitPendingIo()
        first.addClip("alpha")
        first.addClip("beta")
        val alphaId = first.entries.value.first { it.text == "alpha" }.id
        first.togglePin(alphaId)
        first.awaitPendingIo()
        val expected = first.entries.value
        first.shutdown()

        assertTrue(file.isFile)
        val restarted = ClipboardHistoryStore(storageFile = file)
        restarted.awaitPendingIo()
        assertEquals(expected, restarted.entries.value)
        restarted.shutdown()

        // Corrupt JSON degrades cleanly to emptyList()
        file.writeText("{not valid json!!", Charsets.UTF_8)
        val corruptStore = ClipboardHistoryStore(storageFile = file)
        corruptStore.awaitPendingIo()
        assertTrue(corruptStore.entries.value.isEmpty())
        corruptStore.shutdown()
    }

    @Test
    fun coldStartPreHydrationMutationsReplayOverDiskWithoutWipingOrResurrecting() {
        val file = newTempHistoryFile()
        var now = 10_000L
        val seed = ClipboardHistoryStore(storageFile = file, clockMillis = {
            now += 10L
            now
        })
        seed.awaitPendingIo()
        seed.addClip("disk-pinned")
        seed.addClip("disk-recent")
        seed.addClip("disk-to-delete")
        val diskPinnedId = seed.entries.value.first { it.text == "disk-pinned" }.id
        seed.togglePin(diskPinnedId)
        seed.awaitPendingIo()
        seed.shutdown()

        // Case 1: Pre-hydration add + dedup + togglePin + delete with ID remapping
        val exec1 = ManualExecutorService()
        var seq1 = 0
        val cold1 = ClipboardHistoryStore(
            storageFile = file,
            ioExecutor = exec1,
            clockMillis = {
                now += 10L
                now
            },
            idGenerator = { "pre-${++seq1}" }
        )
        // Before hydration runs: add fresh clip, re-add disk-recent and pin it, re-add disk-to-delete and delete it
        cold1.addClip("brand-new")
        cold1.addClip("disk-recent")
        val tempRecentId = cold1.entries.value.first { it.text == "disk-recent" }.id
        cold1.togglePin(tempRecentId)
        cold1.addClip("disk-to-delete")
        val tempDeleteId = cold1.entries.value.first { it.text == "disk-to-delete" }.id
        cold1.delete(tempDeleteId)

        // Now let hydrateFromDisk() execute
        exec1.drainAll()

        val texts1 = cold1.entries.value.map { it.text }
        assertTrue("Existing disk-pinned must survive cold-start add", "disk-pinned" in texts1)
        assertTrue("New pre-hydration clip must survive", "brand-new" in texts1)
        assertTrue(
            "Deduped disk-recent must be pinned via ID remapping",
            cold1.entries.value.first {
                it.text == "disk-recent"
            }.pinned
        )
        assertFalse("Deleted disk-to-delete must not resurrect", "disk-to-delete" in texts1)
        exec1.shutdown()

        // Verify disk file itself reflects the merged state (not wiped)
        val verify1 = ClipboardHistoryStore(storageFile = file)
        verify1.awaitPendingIo()
        assertEquals(cold1.entries.value, verify1.entries.value)
        verify1.shutdown()

        // Case 2: Pre-hydration clear(includePinned = false) keeps pinned from disk, clears unpinned from disk
        val exec2 = ManualExecutorService()
        val cold2 = ClipboardHistoryStore(storageFile = file, ioExecutor = exec2)
        cold2.clear(includePinned = false)
        exec2.drainAll()
        assertEquals(listOf("disk-recent", "disk-pinned"), cold2.entries.value.map { it.text })
        assertTrue(cold2.entries.value.all { it.pinned })
        exec2.shutdown()

        // Case 3: Pre-hydration clear(includePinned = true) wipes disk entries without resurrection
        val exec3 = ManualExecutorService()
        val cold3 = ClipboardHistoryStore(storageFile = file, ioExecutor = exec3)
        cold3.clear(includePinned = true)
        exec3.drainAll()
        assertTrue(cold3.entries.value.isEmpty())
        exec3.shutdown()

        val verify3 = ClipboardHistoryStore(storageFile = file)
        verify3.awaitPendingIo()
        assertTrue(verify3.entries.value.isEmpty())
        verify3.shutdown()
    }

    @Test
    fun syncEngineEnforcesPrivacyGatesPreservesSignatureOnNullAndPreventsZombieResurrection() {
        val openPolicy = ClipboardRecordingPolicy(recordingEnabled = true, isIncognito = false, isPasswordField = false)
        val disabledPolicy =
            ClipboardRecordingPolicy(recordingEnabled = false, isIncognito = false, isPasswordField = false)
        val incognitoPolicy =
            ClipboardRecordingPolicy(recordingEnabled = true, isIncognito = true, isPasswordField = false)
        val passwordPolicy =
            ClipboardRecordingPolicy(recordingEnabled = true, isIncognito = false, isPasswordField = true)

        assertTrue(shouldRecordSystemClip(ClipCandidate("hello", isSensitive = false), true, false, false))
        assertFalse(shouldRecordSystemClip(ClipCandidate("hello", isSensitive = true), true, false, false))
        assertFalse(shouldRecordSystemClip(ClipCandidate("hello", isSensitive = false), false, false, false))
        assertFalse(shouldRecordSystemClip(ClipCandidate("hello", isSensitive = false), true, true, false))
        assertFalse(shouldRecordSystemClip(ClipCandidate("hello", isSensitive = false), true, false, true))
        assertFalse(shouldRecordSystemClip(ClipCandidate("   ", isSensitive = false), true, false, false))

        val recorded = mutableListOf<String>()
        val engine = ClipboardSyncEngine()

        // Normal clip records once and deduplicates identical signature
        val clip1 = ClipCandidate(text = "first-clip", isSensitive = false, timestampMillis = 100L)
        assertTrue(engine.processCandidate(clip1, openPolicy) { recorded += it })
        assertFalse(engine.processCandidate(clip1, openPolicy) { recorded += it })
        assertEquals(listOf("first-clip"), recorded)

        // Android 10+ background null read preserves lastSeenClipSignature (does not re-record clip1 later)
        val sigBeforeNull = engine.currentSignatureForTest
        assertFalse(engine.processCandidate(null, openPolicy) { recorded += it })
        assertEquals(sigBeforeNull, engine.currentSignatureForTest)
        assertFalse(engine.processCandidate(clip1, openPolicy) { recorded += it })

        // Sensitive / password / incognito / disabled clips are skipped AND advance signature so
        // switching back to a normal text field does NOT retroactively capture them!
        val secretSensitive = ClipCandidate(text = "otp-123456", isSensitive = true, timestampMillis = 200L)
        assertFalse(engine.processCandidate(secretSensitive, openPolicy) { recorded += it })
        assertFalse(
            "Sensitive clip must not be captured on retry",
            engine.processCandidate(secretSensitive.copy(isSensitive = false), openPolicy) { recorded += it }
        )

        val secretPassword = ClipCandidate(text = "my-password", isSensitive = false, timestampMillis = 300L)
        assertFalse(engine.processCandidate(secretPassword, passwordPolicy) { recorded += it })
        assertFalse(
            "Clip copied in password field must not retroactively record in normal field",
            engine.processCandidate(secretPassword, openPolicy) { recorded += it }
        )

        val secretIncognito = ClipCandidate(text = "incognito-note", isSensitive = false, timestampMillis = 400L)
        assertFalse(engine.processCandidate(secretIncognito, incognitoPolicy) { recorded += it })
        assertFalse(
            "Clip copied in incognito must not retroactively record when incognito ends",
            engine.processCandidate(secretIncognito, openPolicy) { recorded += it }
        )

        val pausedClip = ClipCandidate(text = "while-disabled", isSensitive = false, timestampMillis = 500L)
        assertFalse(engine.processCandidate(pausedClip, disabledPolicy) { recorded += it })
        assertFalse(
            "Clip copied while disabled must not retroactively record on re-enable",
            engine.processCandidate(pausedClip, openPolicy) { recorded += it }
        )
        assertEquals(listOf("first-clip"), recorded)

        // Explicit markCurrentClipSeen prevents zombie resurrection on delete/clear, while a
        // genuinely re-copied clip with a newer timestamp IS recorded.
        val deletedClip = ClipCandidate(text = "ephemeral", isSensitive = false, timestampMillis = 600L)
        engine.markCurrentClipSeen(deletedClip)
        assertFalse(engine.processCandidate(deletedClip, openPolicy) { recorded += it })

        val recopiedClip = deletedClip.copy(timestampMillis = 700L)
        assertTrue(engine.processCandidate(recopiedClip, openPolicy) { recorded += it })
        assertEquals(listOf("first-clip", "ephemeral"), recorded)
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

    @Test
    fun persistedSignatureStoreSuppressesSkippedAndClearedClipsAcrossServiceRecreationAndDeadServiceClear() {
        val backingPrefs = SimpleSharedPreferences()
        val file = newTempHistoryFile()
        val openPolicy = ClipboardRecordingPolicy(recordingEnabled = true, isIncognito = false, isPasswordField = false)
        val passwordPolicy =
            ClipboardRecordingPolicy(recordingEnabled = true, isIncognito = false, isPasswordField = true)

        // 1) Service instance #1 skips a password clip, then is destroyed; instance #2 restores signature
        var systemClip: ClipCandidate? =
            ClipCandidate(text = "secret-pass", isSensitive = false, timestampMillis = 100L)
        val store1 = ClipboardHistoryStore(storageFile = file)
        store1.awaitPendingIo()
        val monitor1 = SystemClipboardMonitor(
            clipReader = { systemClip },
            listenerRegistrar = FakeListenerRegistrar(),
            store = store1,
            signatureStore = SharedPreferencesClipSignatureStore(backingPrefs),
            policyProvider = { passwordPolicy }
        )
        assertFalse(monitor1.syncCurrentPrimaryClip())
        assertTrue(store1.entries.value.isEmpty())

        // Simulated service recreation: fresh SystemClipboardMonitor backed by the same persisted prefs
        val monitor2 = SystemClipboardMonitor(
            clipReader = { systemClip },
            listenerRegistrar = FakeListenerRegistrar(),
            store = store1,
            signatureStore = SharedPreferencesClipSignatureStore(backingPrefs),
            policyProvider = { openPolicy }
        )
        assertFalse(
            "Password clip skipped before service recreation must not be recorded on next IME start",
            monitor2.syncCurrentPrimaryClip()
        )
        assertTrue(store1.entries.value.isEmpty())

        // 2) Record a normal clip, then run Settings Clear All while NO service monitor is active
        systemClip = ClipCandidate(text = "normal-clip", isSensitive = false, timestampMillis = 200L)
        assertTrue(monitor2.syncCurrentPrimaryClip())
        assertEquals(listOf("normal-clip"), store1.entries.value.map { it.text })

        // New clip copied before Clear All while service is dead
        systemClip = ClipCandidate(text = "pre-clear-clip", isSensitive = false, timestampMillis = 300L)
        DuoImeClipboardRegistry.clearAllWithSuppression(
            store = store1,
            clipReader = { systemClip },
            signatureStore = SharedPreferencesClipSignatureStore(backingPrefs)
        )
        assertTrue(store1.entries.value.isEmpty())
        assertNotNull(SharedPreferencesClipSignatureStore(backingPrefs).read())

        // Fresh service monitor #3 starts after dead-service Clear All -> clip must NOT resurrect
        val monitor3 = SystemClipboardMonitor(
            clipReader = { systemClip },
            listenerRegistrar = FakeListenerRegistrar(),
            store = store1,
            signatureStore = SharedPreferencesClipSignatureStore(backingPrefs),
            policyProvider = { openPolicy }
        )
        assertFalse(
            "Cleared clip must not resurrect after dead-service Settings Clear All",
            monitor3.syncCurrentPrimaryClip()
        )
        assertTrue(store1.entries.value.isEmpty())

        // Genuinely re-copied clip with newer timestamp IS recorded
        systemClip = ClipCandidate(text = "pre-clear-clip", isSensitive = false, timestampMillis = 400L)
        assertTrue(monitor3.syncCurrentPrimaryClip())
        assertEquals(listOf("pre-clear-clip"), store1.entries.value.map { it.text })

        store1.awaitPendingIo()
        store1.shutdown()
    }

    @Test
    fun monitorGatesListenerOnActiveInputViewAndFailsClosedWhenEditorContextIsCleared() {
        val file = newTempHistoryFile()
        val store = ClipboardHistoryStore(storageFile = file)
        store.awaitPendingIo()
        val sigStore = InMemoryClipSignatureStore()
        val registrar = FakeListenerRegistrar()
        var currentClip: ClipCandidate? = ClipCandidate(text = "bg-secret", isSensitive = false, timestampMillis = 100L)
        var isViewActive = false
        var activeContext: EditorContext? = null

        val monitor = SystemClipboardMonitor(
            clipReader = { currentClip },
            listenerRegistrar = registrar,
            store = store,
            signatureStore = sigStore,
            policyProvider = {
                resolveClipboardRecordingPolicy(
                    isInputViewActive = isViewActive,
                    settings = DuoImeSettings(clipboardEnabled = true),
                    editorContext = activeContext
                )
            }
        )

        // Before start(): not registered and null policy fails closed without advancing signature
        assertFalse(registrar.isRegistered)
        assertNull(resolveClipboardRecordingPolicy(false, DuoImeSettings(), EditorContext(fieldKind = FieldKind.TEXT)))
        assertNull(resolveClipboardRecordingPolicy(true, DuoImeSettings(), null))
        assertFalse(monitor.syncCurrentPrimaryClip())
        assertNull(sigStore.read())
        assertTrue(store.entries.value.isEmpty())

        // Start on active normal editor -> registers listener & records
        isViewActive = true
        activeContext = EditorContext(fieldKind = FieldKind.TEXT)
        monitor.start()
        assertTrue(registrar.isRegistered)
        assertEquals(1, registrar.registerCount)
        assertTrue(monitor.syncCurrentPrimaryClip())
        assertEquals(listOf("bg-secret"), store.entries.value.map { it.text })

        // Stop on finishInputView/windowHidden/finishInput -> unregisters AND ignores late in-flight callbacks
        isViewActive = false
        activeContext = null
        monitor.stop()
        assertFalse(registrar.isRegistered)
        assertEquals(1, registrar.unregisterCount)

        currentClip = ClipCandidate(text = "copied-while-hidden", isSensitive = false, timestampMillis = 200L)
        registrar.fireLastCallback()
        assertEquals(
            "Late listener callback after stop() must not record",
            listOf("bg-secret"),
            store.entries.value.map { it.text }
        )
        assertEquals(
            "Late listener callback after stop() must not advance signature",
            extractClipSignature("bg-secret", 100L),
            sigStore.read()
        )

        // Active password editor policy sets isPasswordField = true
        val pwdPolicy = resolveClipboardRecordingPolicy(
            isInputViewActive = true,
            settings = DuoImeSettings(clipboardEnabled = true),
            editorContext = EditorContext(isPassword = true, fieldKind = FieldKind.PASSWORD)
        )
        assertNotNull(pwdPolicy)
        assertTrue(pwdPolicy!!.isPasswordField)
        assertTrue(pwdPolicy.isIncognito)

        // Null/empty ClipData snapshot safely returns null without throwing
        assertNull(extractCandidateFromClipData(null))

        store.awaitPendingIo()
        store.shutdown()
    }

    @Test
    fun coldStartHydrationReplaysTargetPinStateWithoutUnpinningAlreadyPinnedDiskEntry() {
        val file = newTempHistoryFile()
        var now = 20_000L
        val seed = ClipboardHistoryStore(storageFile = file, clockMillis = {
            now += 10L
            now
        })
        seed.awaitPendingIo()
        seed.addClip("already-pinned")
        val seedId = seed.entries.value.first().id
        seed.togglePin(seedId)
        assertTrue(seed.entries.value.first().pinned)
        seed.awaitPendingIo()
        seed.shutdown()

        // Cold start: before hydration runs, re-copying "already-pinned" exposes provisional unpinned entry;
        // user taps Pin (intending pinned = true) -> replay must KEEP pinned = true, not flip to false!
        val exec1 = ManualExecutorService()
        var seq1 = 0
        val cold1 = ClipboardHistoryStore(
            storageFile = file,
            ioExecutor = exec1,
            clockMillis = {
                now += 10L
                now
            },
            idGenerator = { "pre-${++seq1}" }
        )
        cold1.addClip("already-pinned")
        val provisionalId = cold1.entries.value.first().id
        assertFalse(cold1.entries.value.first().pinned)
        assertTrue(cold1.togglePin(provisionalId))
        assertTrue(cold1.entries.value.first().pinned)

        exec1.drainAll()
        assertEquals(1, cold1.entries.value.size)
        assertTrue(
            "Replaying SetPinned(true) over already-pinned disk entry must keep pinned = true",
            cold1.entries.value.first().pinned
        )
        // Subsequent clear recent must preserve it
        cold1.clear(includePinned = false)
        assertEquals(listOf("already-pinned"), cold1.entries.value.map { it.text })
        exec1.drainAll()
        exec1.shutdown()

        // Also verify pin -> unpin before hydration ends unpinned
        val exec2 = ManualExecutorService()
        val cold2 = ClipboardHistoryStore(
            storageFile = file,
            ioExecutor = exec2,
            clockMillis = {
                now += 10L
                now
            },
            idGenerator = { "pre2-${++seq1}" }
        )
        cold2.addClip("already-pinned")
        val prov2 = cold2.entries.value.first().id
        assertTrue(cold2.togglePin(prov2)) // targetPinned = true
        assertTrue(cold2.togglePin(prov2)) // targetPinned = false
        exec2.drainAll()
        assertFalse(
            "Replaying SetPinned(true) followed by SetPinned(false) must end unpinned",
            cold2.entries.value.first().pinned
        )
        exec2.shutdown()
    }

    @Test
    fun directPastePreservesFullOverlongLiveClipAndFallsBackToNewestEntryByTimestamp() {
        val longLiveText = "x".repeat(ClipboardHistoryStore.MAX_CLIP_CHARS + 512) + "_END"
        val historyWithOlderPinFirst = listOf(
            ClipboardEntry(
                id = "p1",
                text = "older-pinned",
                pinned = true,
                createdAtMillis = 10L,
                updatedAtMillis = 100L
            ),
            ClipboardEntry(
                id = "u1",
                text = "newest-recent",
                pinned = false,
                createdAtMillis = 20L,
                updatedAtMillis = 500L
            ),
            ClipboardEntry(
                id = "u2",
                text = "mid-recent",
                pinned = false,
                createdAtMillis = 15L,
                updatedAtMillis = 300L
            )
        )

        // Full live system clip (> 4096 chars) is returned intact without history truncation
        val liveResult = resolveDirectPasteText(
            liveCandidate = ClipCandidate(text = longLiveText, isSensitive = false, timestampMillis = 999L),
            historyEntries = historyWithOlderPinFirst
        )
        assertEquals(longLiveText.length, liveResult?.length)
        assertEquals(longLiveText, liveResult)

        // When live clip is unavailable/empty, fallback picks newest entry by updatedAtMillis (not older pinned head)
        assertEquals(
            "newest-recent",
            resolveDirectPasteText(liveCandidate = null, historyEntries = historyWithOlderPinFirst)
        )
        assertEquals(
            "newest-recent",
            resolveDirectPasteText(
                liveCandidate = ClipCandidate(text = "", isSensitive = false, timestampMillis = 1000L),
                historyEntries = historyWithOlderPinFirst
            )
        )

        // When pinned entry IS the newest by updatedAtMillis, it wins
        val pinnedNewest = listOf(
            ClipboardEntry(
                id = "p1",
                text = "newest-pinned",
                pinned = true,
                createdAtMillis = 10L,
                updatedAtMillis = 800L
            ),
            ClipboardEntry(
                id = "u1",
                text = "older-recent",
                pinned = false,
                createdAtMillis = 20L,
                updatedAtMillis = 500L
            )
        )
        assertEquals("newest-pinned", resolveDirectPasteText(liveCandidate = null, historyEntries = pinnedNewest))
        assertNull(resolveDirectPasteText(liveCandidate = null, historyEntries = emptyList()))
    }

    @Test
    fun monitorIgnoresImageOnlyClipsSoCopiedWhiteboardUrisNeverEnterTextHistory() {
        assertTrue(isImageOnlyClipDescription(listOf("image/png")))
        assertTrue(isImageOnlyClipDescription(listOf("IMAGE/JPEG; charset=binary")))
        assertTrue(isImageOnlyClipDescription(listOf("image/png", "image/webp")))
        assertFalse(isImageOnlyClipDescription(emptyList()))
        assertFalse(isImageOnlyClipDescription(listOf("text/plain")))
        assertFalse(isImageOnlyClipDescription(listOf("image/png", "text/plain")))

        // Image-only ClipData (e.g. ClipData.newUri with image/png, even if raw content:// text were attached) -> null
        assertNull(
            extractCandidateFromClipParts(
                mimeTypes = listOf("image/png"),
                itemText = "content://dev.duoime.app.fileprovider/sketch_exports/sketch_1.png",
                isSensitive = false,
                timestampMillis = 1_000L
            )
        )
        assertNull(
            extractCandidateFromClipParts(
                mimeTypes = listOf("image/png"),
                itemText = null,
                isSensitive = false,
                timestampMillis = 1_000L
            )
        )
        val textClip = extractCandidateFromClipParts(
            mimeTypes = listOf("text/plain"),
            itemText = "hello",
            isSensitive = false,
            timestampMillis = 1_500L
        )
        assertEquals("hello", textClip?.text)

        val file = newTempHistoryFile()
        val store = ClipboardHistoryStore(storageFile = file)
        store.awaitPendingIo()
        val sigStore = InMemoryClipSignatureStore()
        val openPolicy = ClipboardRecordingPolicy(recordingEnabled = true, isIncognito = false, isPasswordField = false)
        var currentClip: ClipCandidate? = ClipCandidate("prior-text", isSensitive = false, timestampMillis = 100L)
        val monitor = SystemClipboardMonitor(
            clipReader = { currentClip },
            listenerRegistrar = FakeListenerRegistrar(),
            store = store,
            signatureStore = sigStore,
            policyProvider = { openPolicy }
        )

        assertTrue(monitor.syncCurrentPrimaryClip())
        val priorSig = sigStore.read()
        assertEquals(listOf("prior-text"), store.entries.value.map { it.text })

        // Simulated image-only ClipData.newUri (extractCandidateFromClipParts returns null, or null text)
        currentClip = extractCandidateFromClipParts(
            mimeTypes = listOf("image/png"),
            itemText = null,
            isSensitive = false,
            timestampMillis = 200L
        )
        assertFalse(monitor.syncCurrentPrimaryClip())
        currentClip = ClipCandidate(text = null, isSensitive = false, timestampMillis = 250L)
        assertFalse(monitor.syncCurrentPrimaryClip())
        assertEquals(listOf("prior-text"), store.entries.value.map { it.text })
        assertEquals("Image-only clips must not disturb text clip signature", priorSig, sigStore.read())

        store.awaitPendingIo()
        store.shutdown()
    }
}
