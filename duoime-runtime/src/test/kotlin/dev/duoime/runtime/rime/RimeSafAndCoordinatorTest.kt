// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.rime

import dev.duoime.engine.rime.RimeImportFailureReason
import dev.duoime.engine.rime.RimeImportResult
import dev.duoime.engine.rime.RimeSchemaInfo
import dev.duoime.engine.rime.RimeStagingResult
import dev.duoime.engine.rime.RimeUserDictEntry
import dev.duoime.engine.rime.RimeUserDictImportResult
import dev.duoime.engine.rime.RimeWorkspaceDeployer
import dev.duoime.engine.rime.RimeWorkspacePaths
import dev.duoime.runtime.engine.DuoImeEngineSessionFactory
import dev.duoime.runtime.engine.RimeUserDictImporter
import dev.duoime.runtime.settings.DuoImeSettings
import dev.duoime.runtime.settings.DuoImeSettingsStore
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class RimeSafAndCoordinatorTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private class InMemorySettingsStore : DuoImeSettingsStore {
        private var current = DuoImeSettings()
        override fun load(): DuoImeSettings = current
        override fun save(settings: DuoImeSettings) {
            current = settings
        }
        override fun observe(onChanged: (DuoImeSettings) -> Unit): AutoCloseable = AutoCloseable {}
    }

    private fun buildZipBytes(entries: Map<String, String>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, content) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    @Test
    fun safImporterStagesZipAndTreeSafelyAndProtectsDefensiveMimeArray() {
        val copy = RimeSafImporter.zipMimeTypes()
        copy[0] = "mutated/type"
        assertNotEquals("mutated/type", RimeSafImporter.ZIP_MIME_TYPES[0])

        val validZip = buildZipBytes(
            mapOf(
                "pack/my_schema.schema.yaml" to "schema:\n  schema_id: my_schema\n  name: MySchema\n",
                "pack/.DS_Store" to "junk"
            )
        )
        val stageOk = File(tempFolder.root, "stage_ok")
        val ok = RimeSafImporter.stageZipStream(ByteArrayInputStream(validZip), stageOk)
        assertTrue(ok is RimeStagingResult.Success)
        assertTrue(File(stageOk, "my_schema.schema.yaml").isFile)

        val evilZip = buildZipBytes(mapOf("../escape.yaml" to "schema:\n  schema_id: evil\n"))
        val evil = RimeSafImporter.stageZipStream(ByteArrayInputStream(evilZip), File(tempFolder.root, "stage_evil"))
        assertTrue(evil is RimeStagingResult.Failure)
        assertEquals(RimeImportFailureReason.UNSAFE_PATH, (evil as RimeStagingResult.Failure).reason)

        val cyclicSource = object : SafTreeNodeSource {
            override fun listChildren(parentDocumentId: String): List<SafDocumentNode> = listOf(
                SafDocumentNode("doc1", "tree.schema.yaml", isDirectory = false, sizeBytes = 40),
                SafDocumentNode("root", "loop", isDirectory = true)
            )
            override fun openStream(documentId: String): InputStream? =
                ByteArrayInputStream("schema:\n  schema_id: tree\n  name: Tree\n".toByteArray(Charsets.UTF_8))
        }
        val treeRes = RimeSafImporter.stageTreeNodes("root", cyclicSource, File(tempFolder.root, "stage_tree"))
        assertTrue(treeRes is RimeStagingResult.Success)
        assertNull(RimeSafImporter.validateSafDisplayName("../bad"))
    }

    @Test
    fun coordinatorEngineAndLifecycleCoordinatorManageWorkspaceAndUserDictImport() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = tempFolder.newFolder("rime_ws")
        val sharedDir = File(root, "shared").apply { mkdirs() }
        val userDir = File(root, "user").apply { mkdirs() }
        val prebuiltDir = File(root, "prebuilt").apply { mkdirs() }
        val stagingDir = File(root, "build").apply { mkdirs() }
        File(sharedDir, "duoime_pinyin_26.schema.yaml").writeText(
            "schema:\n  schema_id: duoime_pinyin_26\n  name: Starter\n"
        )
        val paths = RimeWorkspacePaths(sharedDir, userDir, prebuiltDir, stagingDir, assetsUpdated = false)

        val settingsStore = InMemorySettingsStore()
        val host = object : RimeWorkspaceHost {
            override suspend fun ensureWorkspacePaths(): RimeWorkspacePaths = paths
            override suspend fun listLiveSchemas(): List<RimeSchemaInfo>? = null
            override suspend fun <T> runTransaction(block: (RimeWorkspacePaths, RimeWorkspaceDeployer) -> T): T {
                val deployer = RimeWorkspaceDeployer {
                    val custom = File(userDir, "custom.schema.yaml").isFile
                    buildList {
                        add(RimeSchemaInfo("duoime_pinyin_26", "Starter", isBuiltIn = true))
                        if (custom) add(RimeSchemaInfo("custom", "Custom", isBuiltIn = false))
                    }
                }
                return block(paths, deployer)
            }
            override fun selectSchemaPreference(schemaId: String?) {
                settingsStore.updateRimeSchemaSelection(schemaId)
            }
        }

        val engine = RimeWorkspaceCoordinatorEngine(ioDispatcher = dispatcher)
        engine.refreshSchemas(host)
        assertEquals(1, engine.uiState.value.schemas.size)

        val packBytes = buildZipBytes(
            mapOf("custom.schema.yaml" to "schema:\n  schema_id: custom\n  name: Custom\n")
        )
        val importRes = engine.importStaged(host) { stageDir ->
            RimeSafImporter.stageZipStream(ByteArrayInputStream(packBytes), stageDir)
        }
        assertTrue(importRes is RimeImportResult.Success)
        assertEquals("custom", settingsStore.load().customRimeSchemaId)
        assertEquals(RimeWorkspaceFeedback.Imported(1, 1), engine.uiState.value.feedback)

        val snapshotDir = File(tempFolder.root, "rime_snapshot")
        assertTrue(engine.snapshotUserDirectory(host, snapshotDir))
        assertTrue(File(snapshotDir, "custom.schema.yaml").isFile)

        assertTrue(engine.resetWorkspace(host) is RimeImportResult.Success)
        assertNull(settingsStore.load().customRimeSchemaId)
        assertEquals(RimeWorkspaceFeedback.ResetComplete, engine.uiState.value.feedback)

        assertTrue(engine.restoreUserDirectory(host, snapshotDir))
        assertTrue(File(userDir, "custom.schema.yaml").isFile)

        // Lifecycle-scoped RimeWorkspaceCoordinator owns its scope & delegates user-dict import.
        val ownedScope = CoroutineScope(SupervisorJob() + dispatcher)
        val offlineImporter = object : RimeUserDictImporter {
            override fun importFile(dictName: String, textFile: File): RimeUserDictImportResult =
                RimeUserDictImportResult.Success(dictName, 7)
            override fun importText(dictName: String, text: String): RimeUserDictImportResult =
                RimeUserDictImportResult.Success(dictName, 2)
            override fun importEntries(
                dictName: String,
                entries: Iterable<RimeUserDictEntry>
            ): RimeUserDictImportResult = RimeUserDictImportResult.Success(dictName, entries.count())
        }
        val factory = DuoImeEngineSessionFactory(
            rimeEngineCreator = { error("offline test") },
            offlineUserDictImporter = offlineImporter,
            ioDispatcher = dispatcher
        )
        val coordinator = RimeWorkspaceCoordinator(
            RimeWorkspaceCoordinatorConfig(
                appContext = null,
                settingsStore = settingsStore,
                distributionVersion = "1.0.0",
                workspaceRoot = root,
                coordinatorScope = ownedScope,
                ownsScope = true,
                engineSessionFactory = factory,
                customHost = host
            )
        )
        coordinator.selectSchema("custom")
        assertEquals("custom", settingsStore.load().customRimeSchemaId)

        val textRes = coordinator.importUserDictText("词语\tci yu\t1\n", dictName = "duoime_pinyin")
        assertEquals(RimeUserDictImportResult.Success("duoime_pinyin", 2), textRes)

        val entriesRes = coordinator.importUserDictEntries(listOf(RimeUserDictEntry("词", "ci", 1)))
        assertEquals(RimeUserDictImportResult.Success("duoime_pinyin", 1), entriesRes)

        assertTrue(ownedScope.isActive)
        coordinator.close()
        assertFalse(ownedScope.isActive)
    }
}
