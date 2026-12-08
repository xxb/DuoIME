// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.rime

import dev.duoime.engine.rime.RimeUserDictSyncFailureReason
import dev.duoime.engine.rime.RimeUserDictSyncResult
import dev.duoime.runtime.settings.DuoImeSettings
import dev.duoime.runtime.settings.DuoImeSettingsStore
import dev.duoime.runtime.settings.EngineBackend
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RimeSyncCoordinatorTest {

    private class FakeSettingsStore(initial: DuoImeSettings = DuoImeSettings()) : DuoImeSettingsStore {
        private var current: DuoImeSettings = initial
        private val observers = LinkedHashSet<(DuoImeSettings) -> Unit>()

        override fun load(): DuoImeSettings = current

        override fun save(settings: DuoImeSettings) {
            current = settings
            observers.forEach { it(settings) }
        }

        override fun observe(onChanged: (DuoImeSettings) -> Unit): AutoCloseable {
            observers.add(onChanged)
            return AutoCloseable { observers.remove(onChanged) }
        }
    }

    private class FakeSafMirror : RimeSyncSafMirror {
        var grantPermission: Boolean = true
        var permissionValid: Boolean = true
        var folderDisplayName: String = "RimeSync"
        var peerNewer: Boolean = false
        val releasedUris = mutableListOf<String>()
        val pulledCalls = mutableListOf<Pair<String, String>>()
        val pushedFiles = LinkedHashMap<String, String>()
        var pullPeerCount: Int = 1
        var onPull: (() -> Unit)? = null
        var onPush: (() -> Unit)? = null

        override fun takePersistablePermission(treeUriString: String): Boolean = grantPermission

        override fun hasValidPermission(treeUriString: String): Boolean = permissionValid

        override fun releasePersistablePermission(treeUriString: String) {
            releasedUris.add(treeUriString)
        }

        override fun resolveDisplayName(treeUriString: String): String = folderDisplayName

        override fun hasNewerPeerSnapshot(
            treeUriString: String,
            selfInstallationId: String,
            sinceEpochMs: Long
        ): Boolean = peerNewer

        override fun pullPeerSnapshots(
            treeUriString: String,
            selfInstallationId: String,
            stagingSyncDir: File
        ): RimeSyncPullSummary {
            onPull?.invoke()
            pulledCalls.add(treeUriString to selfInstallationId)
            val peerDir = File(stagingSyncDir, "peer-device").apply { mkdirs() }
            File(peerDir, "luna_pinyin.userdb.txt").writeText("詞條\tci tiao\t5\n", Charsets.UTF_8)
            return RimeSyncPullSummary(peerCount = pullPeerCount, fileCount = 1)
        }

        override fun pushSelfSnapshots(
            treeUriString: String,
            selfInstallationId: String,
            stagingSyncDir: File
        ): RimeSyncPushSummary {
            onPush?.invoke()
            val selfDir = File(stagingSyncDir, selfInstallationId)
            val snapshots = selfDir.listFiles()
                ?.filter { it.isFile && RimeSyncSafRules.isSafeUserDictSnapshotName(it.name) }
                .orEmpty()
            snapshots.forEach { file ->
                pushedFiles[file.name] = file.readText(Charsets.UTF_8)
            }
            return RimeSyncPushSummary(pushedCount = snapshots.size)
        }
    }

    @Test
    fun safRulesStrictlyAllowUserdbSnapshotsAndSafePeerNames() {
        assertTrue(RimeSyncSafRules.isSafeUserDictSnapshotName("luna_pinyin.userdb.txt"))
        assertTrue(RimeSyncSafRules.isSafeUserDictSnapshotName("rime_ice.USERDB.TXT"))
        assertFalse(RimeSyncSafRules.isSafeUserDictSnapshotName(".userdb.txt"))
        assertFalse(RimeSyncSafRules.isSafeUserDictSnapshotName("default.custom.yaml"))
        assertFalse(RimeSyncSafRules.isSafeUserDictSnapshotName("../evil.userdb.txt"))

        assertTrue(RimeSyncSafRules.isSafePeerDirName("duoime-1234abcd"))
        assertFalse(RimeSyncSafRules.isSafePeerDirName(".hidden"))
        assertFalse(RimeSyncSafRules.isSafePeerDirName(".."))
    }

    @Test
    fun selectFolderGeneratesInstallationIdRunsInitialSyncAndPushesOnlyUserdbTxt() = runBlocking {
        val workspace = Files.createTempDirectory("rime_sync_coord").toFile()
        try {
            val store = FakeSettingsStore()
            val mirror = FakeSafMirror()
            var nowMs = 1_000_000L
            var nativeCalls = 0
            val engine = RimeSyncCoordinatorEngine(
                settingsStore = store,
                safMirror = mirror,
                workspaceRoot = workspace,
                runNativeSync = { installId, stagingDir ->
                    nativeCalls++
                    val outDir = File(stagingDir, installId).apply { mkdirs() }
                    File(outDir, "luna_pinyin.userdb.txt").writeText("自造詞\tzi zao ci\t3\n", Charsets.UTF_8)
                    File(outDir, "installation.yaml").writeText("must-not-push: true\n", Charsets.UTF_8)
                    RimeUserDictSyncResult.Success(installId, listOf("luna_pinyin.userdb.txt"))
                },
                packageName = "dev.shelldeck.app",
                ioDispatcher = Dispatchers.Unconfined,
                clockMs = { nowMs },
                randomHex8Generator = { "a1b2c3d4" }
            )

            val ok = engine.selectSyncFolder("content://com.android.externalstorage.documents/tree/primary%3ARimeSync")
            assertTrue(ok)
            assertEquals(1, nativeCalls)
            assertEquals("shelldeck-a1b2c3d4", store.load().rimeSyncInstallationId)
            assertEquals("RimeSync", store.load().rimeSyncFolderLabel)
            assertEquals(setOf("luna_pinyin.userdb.txt"), mirror.pushedFiles.keys)
            val feedback = engine.uiState.value.feedback
            assertTrue(feedback is RimeSyncFeedback.Synced)
            assertEquals(1, (feedback as RimeSyncFeedback.Synced).exportedDictCount)
            assertEquals(1, feedback.peerCount)
            assertTrue(store.load().rimeLastSyncEpochMs >= nowMs)
        } finally {
            workspace.deleteRecursively()
        }
    }

    @Test
    fun autoSyncRespectsCooldownsPeerUpdatesLocalDirtyAndIgnoresLockFiles() = runBlocking {
        val workspace = Files.createTempDirectory("rime_sync_auto").toFile()
        try {
            val userDbDir = File(workspace, "user/luna_pinyin.userdb").apply { mkdirs() }
            val lockFile = File(userDbDir, "LOCK").apply { writeText("") }
            val dataFile = File(userDbDir, "000003.log").apply { writeText("entry") }
            dataFile.setLastModified(50_000L)
            lockFile.setLastModified(90_000L)

            val store = FakeSettingsStore(
                DuoImeSettings(
                    engineBackend = EngineBackend.RIME,
                    rimeSyncTreeUri = "content://sync/tree",
                    rimeSyncFolderLabel = "RimeSync",
                    rimeSyncInstallationId = "duoime-11112222",
                    rimeSyncAutoEnabled = true,
                    rimeLastSyncEpochMs = 60_000L
                )
            )
            val mirror = FakeSafMirror().apply { peerNewer = false }
            var nowMs = 70_000L
            var syncCount = 0

            val engine = RimeSyncCoordinatorEngine(
                settingsStore = store,
                safMirror = mirror,
                workspaceRoot = workspace,
                runNativeSync = { installId, _ ->
                    syncCount++
                    RimeUserDictSyncResult.Success(installId, emptyList())
                },
                ioDispatcher = Dispatchers.Unconfined,
                clockMs = { nowMs },
                localDirtyCooldownMs = 300_000L,
                peerUpdateCooldownMs = 15_000L
            )

            // Within cooldown and no peer update -> skipped
            assertFalse(engine.maybeAutoSyncIfIdle())
            assertEquals(0, syncCount)

            // Advance past local cooldown: only LOCK is newer than lastSyncMs -> still skipped!
            nowMs = 400_000L
            assertFalse(engine.maybeAutoSyncIfIdle())
            assertEquals(0, syncCount)

            // Actual LevelDB log updated -> auto-sync triggers
            dataFile.setLastModified(350_000L)
            assertTrue(engine.maybeAutoSyncIfIdle())
            assertEquals(1, syncCount)

            // Peer updated 20s later (past 15s peer cooldown, before 5min local cooldown) -> triggers!
            mirror.peerNewer = true
            nowMs = 420_000L
            assertTrue(engine.maybeAutoSyncIfIdle())
            assertEquals(2, syncCount)

            // Disabled auto-sync -> skipped
            engine.setAutoSyncEnabled(false)
            nowMs = 900_000L
            assertFalse(engine.maybeAutoSyncIfIdle())
            assertEquals(2, syncCount)
        } finally {
            workspace.deleteRecursively()
        }
    }

    @Test
    fun syncReportsPermissionExpiredAndNonRimeAndClearsCleanly() = runBlocking {
        val workspace = Files.createTempDirectory("rime_sync_err").toFile()
        try {
            val store = FakeSettingsStore(
                DuoImeSettings(
                    engineBackend = EngineBackend.LITE,
                    rimeSyncTreeUri = "content://sync/tree",
                    rimeSyncFolderLabel = "RimeSync",
                    rimeSyncInstallationId = "duoime-99990000"
                )
            )
            val mirror = FakeSafMirror().apply { permissionValid = false }
            val engine = RimeSyncCoordinatorEngine(
                settingsStore = store,
                safMirror = mirror,
                workspaceRoot = workspace,
                runNativeSync = { _, _ ->
                    RimeUserDictSyncResult.Failure(RimeUserDictSyncFailureReason.NATIVE_SYNC_FAILED, "boom")
                },
                ioDispatcher = Dispatchers.Unconfined
            )

            assertFalse(engine.syncNow())
            assertEquals(RimeSyncFeedback.NotRimeBackend, engine.uiState.value.feedback)

            store.save(store.load().copy(engineBackend = EngineBackend.RIME))
            assertFalse(engine.syncNow())
            assertEquals(RimeSyncFeedback.PermissionExpired, engine.uiState.value.feedback)

            engine.clearSyncFolder()
            assertNull(store.load().rimeSyncTreeUri)
            assertNull(store.load().rimeSyncFolderLabel)
            assertEquals(listOf("content://sync/tree"), mirror.releasedUris)
        } finally {
            workspace.deleteRecursively()
        }
    }

    @Test
    fun autoSyncDefersWhenInputResumesDuringPullAndCapturesWatermarkBeforePush() = runBlocking {
        val workspace = Files.createTempDirectory("rime_sync_guards").toFile()
        try {
            val userDbDir = File(workspace, "user/luna_pinyin.userdb").apply { mkdirs() }
            val dataFile = File(userDbDir, "000003.log").apply {
                writeText("initial")
                setLastModified(100_000L)
            }
            val store = FakeSettingsStore(
                DuoImeSettings(
                    engineBackend = EngineBackend.RIME,
                    rimeSyncTreeUri = "content://sync/tree",
                    rimeSyncFolderLabel = "RimeSync",
                    rimeSyncInstallationId = "duoime-11112222",
                    rimeSyncAutoEnabled = true,
                    rimeLastSyncEpochMs = 50_000L
                )
            )
            val mirror = FakeSafMirror().apply { peerNewer = true }
            var nowMs = 200_000L
            var nativeSyncCalls = 0
            lateinit var engine: RimeSyncCoordinatorEngine
            engine = RimeSyncCoordinatorEngine(
                settingsStore = store,
                safMirror = mirror,
                workspaceRoot = workspace,
                runNativeSync = { installId, _ ->
                    nativeSyncCalls++
                    RimeUserDictSyncResult.Success(installId, emptyList())
                },
                ioDispatcher = Dispatchers.Unconfined,
                clockMs = { nowMs },
                localDirtyCooldownMs = 10_000L,
                peerUpdateCooldownMs = 5_000L
            )

            // User reopens keyboard while SAF pull is running -> must defer without calling native sync or erroring
            val idleGen1 = engine.markInputSessionIdle()
            mirror.onPull = { engine.markInputSessionActive() }
            assertFalse(engine.maybeAutoSyncIfIdle(expectedIdleGeneration = idleGen1))
            assertEquals(0, nativeSyncCalls)
            assertNull(engine.uiState.value.feedback)

            // Next idle session runs immediately (no failure backoff); new edit during SAF push must not be swallowed
            mirror.onPull = null
            mirror.peerNewer = false
            mirror.onPush = {
                dataFile.setLastModified(250_000L)
            }
            val idleGen2 = engine.markInputSessionIdle()
            assertTrue(engine.maybeAutoSyncIfIdle(expectedIdleGeneration = idleGen2))
            assertEquals(1, nativeSyncCalls)
            assertEquals(200_000L, store.load().rimeLastSyncEpochMs)

            // Because the edit during push has mtime 250_000 > watermark 200_000, the next idle sync detects it
            mirror.onPush = null
            nowMs = 260_000L
            val idleGen3 = engine.markInputSessionIdle()
            assertTrue(engine.maybeAutoSyncIfIdle(expectedIdleGeneration = idleGen3))
            assertEquals(2, nativeSyncCalls)
        } finally {
            workspace.deleteRecursively()
        }
    }
}
