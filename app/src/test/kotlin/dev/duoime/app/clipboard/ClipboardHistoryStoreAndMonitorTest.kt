// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.clipboard

import java.io.File
import java.nio.file.Files
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

        // Surrogate-pair-safe truncation at MAX_CLIP_CHARS (4096)
        val emoji = "\uD83D\uDE00" // 2 UTF-16 code units
        val boundaryInput = "a".repeat(ClipboardHistoryStore.MAX_CLIP_CHARS - 1) + emoji
        val truncated = ClipboardHistoryStore.normalizeClipText(boundaryInput)
        assertNotNull(truncated)
        assertEquals(ClipboardHistoryStore.MAX_CLIP_CHARS - 1, truncated!!.length)
        assertFalse(truncated.last().isHighSurrogate())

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
}
