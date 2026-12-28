// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.lite

import dev.duoime.core.model.ChineseVariant
import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineLitePureKotlinContractsTest {

    @Test
    fun dictionaryAndConverterFromLinesMatchFromStreamParity() {
        val coreDictText = """
            # comment
            ni hao	你好	5000
            ni hao	拟好	200
            shui guo	水果	3000
            shui	水	4000
            guo	国	3500
            guo	果	3200
        """.trimIndent()
        val s2tText = """
            # s2t sample
            国	國
            软件	軟體
        """.trimIndent()
        val englishText = """
            # english sample
            iPhone	50000
            GitHub	40000
            hello	60000
            help	30000
            wifi	45000
        """.trimIndent()

        val dictFromLines = PinyinDictionary.fromLines(coreDictText.lineSequence())
        val dictFromStream = PinyinDictionary.fromStream(ByteArrayInputStream(coreDictText.encodeToByteArray()))
        assertEquals(dictFromStream.entryCount, dictFromLines.entryCount)

        val convFromLines = ChineseConverter.fromLines(s2tText.lineSequence())
        val convFromStream = ChineseConverter.fromStream(ByteArrayInputStream(s2tText.encodeToByteArray()))
        assertEquals(convFromStream.toTraditional("中国软件"), convFromLines.toTraditional("中国软件"))
        assertEquals("中國軟體", convFromLines.toTraditional("中国软件"))

        val lexFromLines = EnglishLexicon.fromLines(englishText.lineSequence())
        val lexFromStream = EnglishLexicon.fromStream(ByteArrayInputStream(englishText.encodeToByteArray()))
        assertEquals(lexFromStream.entryCount, lexFromLines.entryCount)
        assertEquals("iPhone", lexFromLines.canonicalDisplayOf("IPHONE"))
        assertEquals("GitHub", lexFromLines.canonicalDisplayOf("github"))
        assertEquals(listOf("wifi"), lexFromLines.suggestT9Words("9434", maxResults = 2))
        assertEquals(lexFromStream.suggest("hel", maxResults = 3), lexFromLines.suggest("hel", maxResults = 3))

        val reconFromLines = ChineseReconversionIndex.fromLines(coreDictText.lineSequence(), s2tText.lineSequence())
        val reconFromStreams = ChineseReconversionIndex.fromStreams(
            ByteArrayInputStream(coreDictText.encodeToByteArray()),
            ByteArrayInputStream(s2tText.encodeToByteArray())
        )
        assertEquals(reconFromStreams.indexedWordCount, reconFromLines.indexedWordCount)
        assertEquals(
            reconFromStreams.lookup("你好", "", ChineseVariant.SIMPLIFIED),
            reconFromLines.lookup("你好", "", ChineseVariant.SIMPLIFIED)
        )
        assertEquals(
            reconFromStreams.lookup("中國", "", ChineseVariant.TRADITIONAL),
            reconFromLines.lookup("中國", "", ChineseVariant.TRADITIONAL)
        )

        val bundleWithEn = LiteBundledResources.loadFromLines(
            coreDictLines = coreDictText.lineSequence(),
            s2tLines = s2tText.lineSequence(),
            englishWordsLines = englishText.lineSequence()
        )
        assertEquals(dictFromLines.entryCount, bundleWithEn.pinyinDictionary.entryCount)
        assertEquals("中國軟體", bundleWithEn.chineseConverter.toTraditional("中国软件"))
        assertEquals("GitHub", bundleWithEn.englishLexicon.canonicalDisplayOf("GITHUB"))

        val bundleWithoutEn = LiteBundledResources.loadFromLines(
            coreDictLines = coreDictText.lineSequence(),
            s2tLines = s2tText.lineSequence()
        )
        assertEquals(0, bundleWithoutEn.englishLexicon.entryCount)
    }

    @Test
    fun userLearningStoreSupportsInMemoryStorageSyncAsyncAndNoOpWithoutFiles() {
        // Synchronous in-memory persistence and reload round-trip
        val storage = InMemoryUserLearningStorage()
        assertNull(storage.snapshotPayload())
        val store = UserLearningStore(storage)
        store.recordCommit("ni hao", "你好", nowMs = 1_000L)
        store.recordCommit("ni hao", "你好", nowMs = 2_000L)
        assertNotNull(storage.snapshotPayload())

        val reloaded = UserLearningStore(storage)
        assertEquals(store.getBoost("ni hao", "你好"), reloaded.getBoost("ni hao", "你好"))
        assertEquals(2, reloaded.entriesForPinyin("ni hao").single().count)

        // Deferred pure-Kotlin scheduler coalesces multiple commits into a single drain task
        val asyncStorage = InMemoryUserLearningStorage()
        val queued = ArrayDeque<() -> Unit>()
        val asyncStore = UserLearningStore(
            storage = asyncStorage,
            asyncSaveScheduler = { task -> queued.addLast(task) }
        )
        asyncStore.recordCommit("ce shi", "测试", nowMs = 10L)
        asyncStore.recordCommit("shi jie", "世界", nowMs = 20L)
        assertEquals(1, queued.size)
        assertNull(asyncStorage.snapshotPayload())
        while (queued.isNotEmpty()) {
            queued.removeFirst().invoke()
        }
        val reloadedAsync = UserLearningStore(asyncStorage)
        assertTrue(reloadedAsync.getBoost("ce shi", "测试") > 0L)
        assertTrue(reloadedAsync.getBoost("shi jie", "世界") > 0L)

        // NoOpUserLearningStorage never schedules or persists
        var scheduledCalls = 0
        val noOpStore = UserLearningStore(
            storage = NoOpUserLearningStorage,
            asyncSaveScheduler = { scheduledCalls++ }
        )
        noOpStore.recordCommit("ni hao", "你好", nowMs = 30L)
        noOpStore.save()
        assertEquals(0, scheduledCalls)
        assertTrue(noOpStore.getBoost("ni hao", "你好") > 0L)
    }

    @Test
    fun userLearningStorePreventsStaleAsyncDrainFromOverwritingNewerSyncSave() {
        val delegate = InMemoryUserLearningStorage()
        val enteredAsyncWrite = java.util.concurrent.CountDownLatch(1)
        val allowAsyncFinish = java.util.concurrent.CountDownLatch(1)
        val activeWriters = java.util.concurrent.atomic.AtomicInteger(0)
        val concurrencyViolations = java.util.concurrent.atomic.AtomicInteger(0)
        var firstWriteBlocked = false

        val gatedStorage = object : UserLearningStorage {
            override fun readPayload(): String? = delegate.readPayload()

            override fun writePayload(payload: String) {
                if (activeWriters.incrementAndGet() != 1) {
                    concurrencyViolations.incrementAndGet()
                }
                try {
                    if (!firstWriteBlocked && payload.contains("第一")) {
                        firstWriteBlocked = true
                        enteredAsyncWrite.countDown()
                        allowAsyncFinish.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    delegate.writePayload(payload)
                } finally {
                    activeWriters.decrementAndGet()
                }
            }
        }

        val queued = ArrayDeque<() -> Unit>()
        val store = UserLearningStore(
            storage = gatedStorage,
            asyncSaveScheduler = { task -> queued.addLast(task) }
        )
        store.recordCommit("di yi", "第一", nowMs = 1_000L)
        assertEquals(1, queued.size)

        val asyncThread = Thread { queued.removeFirst().invoke() }
        asyncThread.start()
        assertTrue(enteredAsyncWrite.await(5, java.util.concurrent.TimeUnit.SECONDS))

        // While async write of v1 is paused inside writeIoLock, record v2 and call save() on another thread.
        store.recordCommit("di er", "第二", nowMs = 2_000L)
        val syncSaveThread = Thread { store.save() }
        syncSaveThread.start()
        allowAsyncFinish.countDown()
        asyncThread.join(5_000L)
        syncSaveThread.join(5_000L)

        assertEquals(0, concurrencyViolations.get())
        val reloaded = UserLearningStore(delegate)
        assertTrue(reloaded.getBoost("di yi", "第一") > 0L)
        assertTrue(reloaded.getBoost("di er", "第二") > 0L)
    }

    @Test
    fun userLearningStoreLoadInvalidatesPendingPreLoadAsyncSnapshot() {
        val loadedSeed = InMemoryUserLearningStorage()
        UserLearningStore(loadedSeed).recordCommit("jia zai", "加载", nowMs = 5_000L)
        val externalLoadedJson = requireNotNull(loadedSeed.snapshotPayload())

        val storage = InMemoryUserLearningStorage()
        val queued = ArrayDeque<() -> Unit>()
        val store = UserLearningStore(
            storage = storage,
            asyncSaveScheduler = { task -> queued.addLast(task) }
        )
        store.recordCommit("jiu shu ju", "旧数据", nowMs = 1_000L)
        assertEquals(1, queued.size)

        // External backup restore writes new payload to storage and calls load() before queued drain runs.
        storage.writePayload(externalLoadedJson)
        store.load()
        assertTrue(store.getBoost("jia zai", "加载") > 0L)
        assertEquals(0L, store.getBoost("jiu shu ju", "旧数据"))

        // Draining the pre-load async task must NOT overwrite the loaded payload.
        while (queued.isNotEmpty()) {
            queued.removeFirst().invoke()
        }
        val reloaded = UserLearningStore(storage)
        assertTrue(reloaded.getBoost("jia zai", "加载") > 0L)
        assertEquals(0L, reloaded.getBoost("jiu shu ju", "旧数据"))
    }

    @Test
    fun userLearningStoreInlineSchedulerDispatchesOutsideMonitorWithoutLoadDeadlock() {
        val storage = InMemoryUserLearningStorage()
        var schedulerHeldMonitor = false
        lateinit var store: UserLearningStore
        store = UserLearningStore(
            storage = storage,
            asyncSaveScheduler = { task ->
                if (Thread.holdsLock(store)) {
                    schedulerHeldMonitor = true
                }
                task()
            }
        )
        store.recordCommit("chu shi", "初始", nowMs = 1L)
        assertFalse("Scheduler must never be invoked while holding store monitor", schedulerHeldMonitor)

        val writer = Thread {
            for (i in 0 until 200) {
                store.recordCommit("k$i", "词$i", nowMs = i.toLong() + 10L)
            }
        }
        val loader = Thread {
            repeat(200) {
                store.load()
            }
        }
        writer.start()
        loader.start()
        writer.join(5_000L)
        loader.join(5_000L)
        assertFalse("Writer thread deadlocked", writer.isAlive)
        assertFalse("Loader thread deadlocked", loader.isAlive)
        assertFalse("Scheduler must never hold store monitor", schedulerHeldMonitor)
    }

    @Test
    fun userLearningStoreSyncCommitRemainsAtomicWithConcurrentLoad() {
        val storage = InMemoryUserLearningStorage()
        val store = UserLearningStore(storage)
        store.recordCommit("seed", "初始", nowMs = 1L)

        val writer = Thread {
            for (i in 0 until 150) {
                store.recordCommit("sync_$i", "同步$i", nowMs = i.toLong() + 10L)
            }
        }
        val loader = Thread {
            repeat(150) {
                store.load()
            }
        }
        writer.start()
        loader.start()
        writer.join(5_000L)
        loader.join(5_000L)
        assertFalse("Sync writer deadlocked", writer.isAlive)
        assertFalse("Sync loader deadlocked", loader.isAlive)

        val reloaded = UserLearningStore(storage)
        for (i in 0 until 150) {
            assertTrue("Missing sync commit #$i after concurrent load", reloaded.getBoost("sync_$i", "同步$i") > 0L)
        }
    }

    @Test
    fun engineLiteTextUtilsMatchIsoControlAndCodePointBehavior() {
        assertTrue(isIsoControlChar('\u0000'))
        assertTrue(isIsoControlChar('\u001F'))
        assertTrue(isIsoControlChar('\u007F'))
        assertTrue(isIsoControlChar('\u009F'))
        assertFalse(isIsoControlChar(' '))
        assertFalse(isIsoControlChar('A'))
        assertFalse(isIsoControlChar('中'))

        assertEquals("hello_world", asciiLowercase("HeLLo_WoRLd"))
        assertEquals(3, countCodePoints("a😀b"))
        assertEquals(1, utf16OffsetByCodePoints("a😀b", 3, -1))
        assertEquals(0x1F600, codePointAtUtf16("a😀b", 1))
        assertEquals(2, utf16CharCount(0x1F600))
        assertTrue(
            runCatching { utf16OffsetByCodePoints("a😀b", 4, Int.MIN_VALUE) }
                .exceptionOrNull() is IndexOutOfBoundsException
        )
        assertTrue(
            runCatching { utf16OffsetByCodePoints("a😀b", 0, 4) }
                .exceptionOrNull() is IndexOutOfBoundsException
        )
    }
}
