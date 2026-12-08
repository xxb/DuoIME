// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.rime

import dev.duoime.core.model.ChineseVariant
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RimeUserDictSyncTest {

    private class RecordingSyncRawCalls(
        private val failInit: Boolean = false
    ) : RawRimeCalls {
        var nextSessionId: Long = 1L
        val activeSessions = LinkedHashSet<Long>()
        val events = mutableListOf<String>()
        var syncReturnCode: Int = RimeUserDictSyncCodes.OK
        var onSync: (() -> Unit)? = null

        override fun ensureLoaded() = Unit

        override fun nativeInitialize(
            sharedDataDir: String,
            userDataDir: String,
            prebuiltDataDir: String?,
            stagingDir: String?,
            distributionVersion: String
        ): Boolean {
            events.add("init")
            return !failInit
        }

        override fun nativeFinalize() {
            events.add("finalize")
        }

        override fun nativeDeployWorkspace(): Boolean = true

        override fun nativeImportUserDict(dictName: String, textFilePath: String): Int = 0

        override fun nativeSyncUserData(): Int {
            events.add("sync:sessions=${activeSessions.size}")
            onSync?.invoke()
            return syncReturnCode
        }

        override fun nativeCreateSession(): Long {
            val id = nextSessionId++
            activeSessions.add(id)
            events.add("create:$id")
            return id
        }

        override fun nativeDestroySession(sessionId: Long): Boolean {
            events.add("destroy:$sessionId")
            return activeSessions.remove(sessionId)
        }

        override fun nativeProcessKey(sessionId: Long, keysym: Int, mask: Int): Boolean = false

        override fun nativeGetCommitText(sessionId: Long): String? = null

        override fun nativeGetSnapshot(sessionId: Long): Array<Any?>? = null

        override fun nativeSelectCandidateOnCurrentPage(sessionId: Long, indexOnPage: Int): Boolean = false

        override fun nativeChangePage(sessionId: Long, backward: Boolean): Boolean = false

        override fun nativeSelectSchema(sessionId: Long, schemaId: String): Boolean = true

        override fun nativeGetCurrentSchema(sessionId: Long): String? = RimeEngineMetadata.SCHEMA_PINYIN_26

        override fun nativeGetOption(sessionId: Long, optionName: String): Boolean = false

        override fun nativeSetOption(sessionId: Long, optionName: String, value: Boolean) = Unit

        override fun nativeClearComposition(sessionId: Long) = Unit

        override fun nativeCommitComposition(sessionId: Long): Boolean = false

        override fun nativeGetSchemaList(): Array<String> = arrayOf(
            RimeEngineMetadata.SCHEMA_PINYIN_26,
            "DuoIME 26键拼音"
        )

        override fun nativeGetVersion(): String = "1.18.0"
    }

    private fun createTempPaths(): Pair<File, RimeWorkspacePaths> {
        val root = Files.createTempDirectory("rime_sync_test").toFile()
        val shared = File(root, "shared").apply { mkdirs() }
        val user = File(root, "user").apply { mkdirs() }
        val prebuilt = File(root, "prebuilt").apply { mkdirs() }
        val staging = File(root, "staging").apply { mkdirs() }
        return root to RimeWorkspacePaths(shared, user, prebuilt, staging)
    }

    @Test
    fun installationIdValidationAndPrefixDerivation() {
        assertNull(RimeInstallationConfig.validateInstallationId("duoime-1a2b3c4d"))
        assertNull(RimeInstallationConfig.validateInstallationId("shelldeck_device.1"))
        assertNotNull(RimeInstallationConfig.validateInstallationId(""))
        assertNotNull(RimeInstallationConfig.validateInstallationId("../escape"))
        assertNotNull(RimeInstallationConfig.validateInstallationId("bad/slash"))
        assertNotNull(RimeInstallationConfig.validateInstallationId("-leading-dash"))

        assertEquals("duoime", RimeInstallationConfig.deriveAppPrefix("dev.duoime.app"))
        assertEquals("shelldeck", RimeInstallationConfig.deriveAppPrefix("dev.shelldeck.app"))
        assertEquals("duoime-deadbeef", RimeInstallationConfig.generateInstallationId("dev.duoime.app", "DEADBEEF"))
    }

    @Test
    fun writeInstallationYamlFormatsAndEscapesProperly() {
        val (root, paths) = createTempPaths()
        try {
            val syncDir = File(root, "sync_staging")
            RimeInstallationConfig.writeInstallationYaml(
                userDir = paths.userDir,
                installationId = "shelldeck-a1b2c3d4",
                syncDir = syncDir,
                distributionVersion = "0.12.0"
            )
            val yaml = File(paths.userDir, RimeInstallationConfig.INSTALLATION_YAML_NAME).readText(Charsets.UTF_8)
            assertTrue(yaml.contains("distribution_code_name: DuoIME"))
            assertTrue(yaml.contains("installation_id: \"shelldeck-a1b2c3d4\""))
            assertTrue(yaml.contains("sync_dir: \"${syncDir.absolutePath}\""))
            assertTrue(yaml.contains("distribution_version: \"0.12.0\""))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun liveEngineSyncDetachesSessionWritesYamlAndRestoresSession() {
        val (root, paths) = createTempPaths()
        try {
            val syncDir = File(root, "sync_staging")
            val raw = RecordingSyncRawCalls().apply {
                onSync = {
                    val outDir = File(syncDir, "duoime-11223344").apply { mkdirs() }
                    File(outDir, "luna_pinyin.userdb.txt").writeText("# Rime user dict\n", Charsets.UTF_8)
                    File(outDir, "default.custom.yaml").writeText("ignored: true\n", Charsets.UTF_8)
                }
            }
            val bridge = RefCountedRimeBridge(raw)
            val engine = RimeInputEngine(
                bridge = bridge,
                paths = paths,
                distributionVersion = "0.12.0",
                initialConfig = RimeInitialConfig(
                    schemaId = RimeEngineMetadata.SCHEMA_PINYIN_26,
                    variant = ChineseVariant.SIMPLIFIED,
                    incognito = false
                ),
                runNative = { block -> block() }
            )
            try {
                val result = engine.syncUserData("duoime-11223344", syncDir, distributionVersion = "0.12.0")
                assertTrue(result is RimeUserDictSyncResult.Success)
                val ok = result as RimeUserDictSyncResult.Success
                assertEquals("duoime-11223344", ok.installationId)
                assertEquals(listOf("luna_pinyin.userdb.txt"), ok.exportedDictFiles)
                assertTrue(raw.events.contains("sync:sessions=0"))
                assertEquals(1, raw.activeSessions.size)
            } finally {
                engine.close()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun offlineSyncAcquiresExclusiveRuntimeAndMapsNativeFailureCodes() {
        val (root, paths) = createTempPaths()
        try {
            val syncDir = File(root, "sync_staging")
            val raw = RecordingSyncRawCalls().apply {
                syncReturnCode = RimeUserDictSyncCodes.ERR_API_UNAVAILABLE
            }
            val bridge = RefCountedRimeBridge(raw)
            val res = RimeNativeExecutor.syncUserData(
                bridge = bridge,
                paths = paths,
                installationId = "duoime-55667788",
                syncDir = syncDir
            )
            assertTrue(res is RimeUserDictSyncResult.Failure)
            assertEquals(
                RimeUserDictSyncFailureReason.API_UNAVAILABLE,
                (res as RimeUserDictSyncResult.Failure).reason
            )
            assertEquals(0, bridge.activeInstanceCount)

            val invalid = RimeNativeExecutor.syncUserData(
                bridge = bridge,
                paths = paths,
                installationId = "../bad",
                syncDir = syncDir
            )
            assertEquals(
                RimeUserDictSyncFailureReason.INVALID_INSTALLATION_ID,
                (invalid as RimeUserDictSyncResult.Failure).reason
            )
        } finally {
            root.deleteRecursively()
        }
    }
}
