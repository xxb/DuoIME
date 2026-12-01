// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.settings

import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.Language
import dev.duoime.core.sketch.SketchMode
import dev.duoime.core.voice.VoiceEngineKind
import dev.duoime.core.voice.VoiceLanguageHint
import dev.duoime.core.voice.VoicePolishPreset
import dev.duoime.runtime.backup.BackupExtractResult
import dev.duoime.runtime.backup.sanitizeRestoredVoiceEndpoints
import dev.duoime.ui.feedback.KeySoundStyle
import dev.duoime.ui.theme.DuoThemePreset
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BackupArchiveCodecTest {
    private fun withTempDir(name: String, block: (File) -> Unit) {
        val dir = kotlin.io.path.createTempDirectory(name).toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun fullBackupRoundTripPreservesAllSettingsAndWorkspacesWhileSkippingTransientCaches() {
        withTempDir("duoime_backup_full") { root ->
            val rimeUser = File(root, "src/rime/user").apply { mkdirs() }
            File(rimeUser, "default.custom.yaml").writeText("patch: {}\n")
            File(rimeUser, "custom_pinyin.userdb/CURRENT").apply {
                parentFile?.mkdirs()
                writeText("MANIFEST-000001\n")
            }
            File(rimeUser, "build/custom.bin").apply {
                parentFile?.mkdirs()
                writeText("transient-cache")
            }
            File(rimeUser, "trash/old.yaml").apply {
                parentFile?.mkdirs()
                writeText("deleted-yaml")
            }

            val voiceUser = File(root, "src/voice/user").apply { mkdirs() }
            File(voiceUser, "model.int8.onnx").writeBytes(ByteArray(128) { it.toByte() })
            File(voiceUser, "tokens.txt").writeText("<blk> 0\n你 1\n")

            val hwUser = File(root, "src/hw/user").apply { mkdirs() }
            File(hwUser, "ppocrv5_rec.onnx").writeBytes(ByteArray(64) { (it + 1).toByte() })
            File(hwUser, "ppocrv5_dict.txt").writeText("a\nb\n")

            val original = DuoImeSettings(
                engineBackend = EngineBackend.LITE,
                themePreset = DuoThemePreset.EINK,
                appLanguage = AppLanguage.ZH_TW,
                includeNumberRow = true,
                reverseFlickDirection = true,
                preferredLanguage = Language.ENGLISH,
                chineseScheme = ChineseScheme.XIAOHE_SHUANGPIN,
                chineseVariant = ChineseVariant.TRADITIONAL,
                preferredSketchMode = SketchMode.WHITEBOARD,
                alwaysIncognito = true,
                heightFraction = 0.85f,
                swapToSameScreen = true,
                pairedPeerDisplayId = 2,
                manualSystemImePin = true,
                perAppInlinePackages = setOf("com.bank.app", "com.pay.wallet"),
                hapticEnabled = false,
                hapticStrength = 4,
                soundEnabled = true,
                soundStyle = KeySoundStyle.GUZHENG,
                soundVolume = 0.45f,
                followSystemRingerMode = true,
                customRimeSchemaId = "rime_ice",
                clipboardEnabled = false,
                voiceEngineKind = VoiceEngineKind.ONLINE,
                voiceLanguageHint = VoiceLanguageHint.CHINESE,
                voicePolishPreset = VoicePolishPreset.CLEAN,
                voiceAlwaysPreview = true,
                voiceLivePreview = false,
                voiceSilenceAutoStop = false,
                voiceAllowLanHttp = true,
                voiceSttBaseUrl = "https://stt.example.com/v1",
                voiceSttModel = "whisper-large-v3",
                voicePolishReuseStt = false,
                voicePolishBaseUrl = "https://api.example.com/v1",
                voicePolishModel = "gpt-4o-mini",
                voicePolishCustomPrompt = "Keep concise"
            )

            val zipBytes = ByteArrayOutputStream()
            val summary = BackupArchiveCodec.exportBackup(
                settings = original,
                workspaces = BackupWorkspaceDirs(
                    rimeUserDir = rimeUser,
                    voiceUserDir = voiceUser,
                    handwritingUserDir = hwUser
                ),
                output = zipBytes
            )
            assertTrue(summary.settingsExported)
            assertEquals(2, summary.rimeFileCount)
            assertEquals(2, summary.voiceFileCount)
            assertEquals(2, summary.handwritingFileCount)

            // Verify .onnx entries use ZipEntry.STORED (no slow recompression)
            val methods = mutableMapOf<String, Int>()
            ZipInputStream(ByteArrayInputStream(zipBytes.toByteArray())).use { zin ->
                var entry = zin.nextEntry
                while (entry != null) {
                    methods[entry.name] = entry.method
                    entry = zin.nextEntry
                }
            }
            assertEquals(ZipEntry.STORED, methods["voice/user/model.int8.onnx"])
            assertEquals(ZipEntry.STORED, methods["handwriting/user/ppocrv5_rec.onnx"])

            val stageRoot = File(root, "extracted")
            val result = BackupArchiveCodec.extractBackup(
                ByteArrayInputStream(zipBytes.toByteArray()),
                stageRoot
            )
            assertTrue(
                "Expected Success, got ${(result as? BackupExtractResult.Failure)?.detail}",
                result is BackupExtractResult.Success
            )
            val extracted = (result as BackupExtractResult.Success).backup
            assertEquals(original, extracted.settings)
            assertTrue(extracted.manifest.includesRime)
            assertTrue(extracted.manifest.includesVoiceModel)
            assertTrue(extracted.manifest.includesHandwritingModel)
            assertNotNull(extracted.rimeUserDir)
            assertTrue(File(extracted.rimeUserDir, "default.custom.yaml").isFile)
            assertTrue(File(extracted.rimeUserDir, "custom_pinyin.userdb/CURRENT").isFile)
            assertFalse(File(extracted.rimeUserDir, "build/custom.bin").exists())
            assertFalse(File(extracted.rimeUserDir, "trash/old.yaml").exists())
            assertTrue(File(extracted.voiceUserDir, "model.int8.onnx").isFile)
            assertTrue(File(extracted.handwritingUserDir, "ppocrv5_rec.onnx").isFile)
        }
    }

    @Test
    fun settingsOnlyBackupRoundTripsCleanlyWithNullWorkspaceDirs() {
        withTempDir("duoime_backup_settings") { root ->
            val settings = DuoImeSettings(
                themePreset = DuoThemePreset.LIGHT,
                customRimeSchemaId = "double_pinyin_flypy"
            )
            val zipBytes = ByteArrayOutputStream()
            val summary = BackupArchiveCodec.exportBackup(
                settings = settings,
                workspaces = BackupWorkspaceDirs(),
                output = zipBytes
            )
            assertEquals(0, summary.rimeFileCount)
            assertEquals(0, summary.voiceFileCount)
            assertEquals(0, summary.handwritingFileCount)

            val result = BackupArchiveCodec.extractBackup(
                ByteArrayInputStream(zipBytes.toByteArray()),
                File(root, "extracted")
            )
            assertTrue(
                "Expected Success, got ${(result as? BackupExtractResult.Failure)?.detail}",
                result is BackupExtractResult.Success
            )
            val extracted = (result as BackupExtractResult.Success).backup
            assertEquals(settings, extracted.settings)
            assertNull(extracted.rimeUserDir)
            assertNull(extracted.voiceUserDir)
            assertNull(extracted.handwritingUserDir)
        }
    }

    @Test
    fun extractBackupRejectsUnsafePathsDisallowedRootsForbiddenTypesAndBadManifest() {
        withTempDir("duoime_backup_security") { root ->
            val badPaths = listOf(
                "../evil.txt",
                "/etc/passwd",
                "other/dir/secret.txt",
                "rime/user/native.so",
                "voice/user/run.sh"
            )
            badPaths.forEachIndexed { idx, entryPath ->
                val out = ByteArrayOutputStream()
                ZipOutputStream(out).use { zip ->
                    zip.putNextEntry(ZipEntry(entryPath))
                    zip.write("bad".toByteArray())
                    zip.closeEntry()
                }
                val res = BackupArchiveCodec.extractBackup(
                    ByteArrayInputStream(out.toByteArray()),
                    File(root, "bad_$idx")
                )
                assertTrue("Path '$entryPath' must fail", res is BackupExtractResult.Failure)
            }

            val badVersionOut = ByteArrayOutputStream()
            ZipOutputStream(badVersionOut).use { zip ->
                zip.putNextEntry(ZipEntry(BackupArchiveCodec.MANIFEST_ENTRY))
                zip.write("""{"formatVersion":99}""".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry(BackupArchiveCodec.SETTINGS_ENTRY))
                zip.write("{}".toByteArray())
                zip.closeEntry()
            }
            val badVersionRes = BackupArchiveCodec.extractBackup(
                ByteArrayInputStream(badVersionOut.toByteArray()),
                File(root, "bad_version")
            )
            assertTrue(badVersionRes is BackupExtractResult.Failure)
        }
    }

    @Test
    fun extractBackupRejectsTruncatedDuplicateAndEmptyInventoryArchives() {
        withTempDir("duoime_backup_truncated") { root ->
            val rimeUser = File(root, "src/rime/user").apply { mkdirs() }
            File(rimeUser, "a.yaml").writeText("a: 1\n")
            File(rimeUser, "b.yaml").writeText("b: 2\n")
            val validZip = ByteArrayOutputStream()
            BackupArchiveCodec.exportBackup(
                settings = DuoImeSettings(),
                workspaces = BackupWorkspaceDirs(rimeUserDir = rimeUser),
                output = validZip
            )

            // Truncate between entries before manifest.json (which is written last)
            val withoutManifest = ByteArrayOutputStream()
            ZipOutputStream(withoutManifest).use { out ->
                ZipInputStream(ByteArrayInputStream(validZip.toByteArray())).use { zin ->
                    var entry = zin.nextEntry
                    while (entry != null) {
                        if (entry.name != BackupArchiveCodec.MANIFEST_ENTRY) {
                            out.putNextEntry(ZipEntry(entry.name))
                            zin.copyTo(out)
                            out.closeEntry()
                        }
                        entry = zin.nextEntry
                    }
                }
            }
            val missingManifestRes = BackupArchiveCodec.extractBackup(
                ByteArrayInputStream(withoutManifest.toByteArray()),
                File(root, "missing_manifest")
            )
            assertTrue(missingManifestRes is BackupExtractResult.Failure)

            // Manifest written first claiming two Rime files, while archive is truncated after first file
            val partialZip = ByteArrayOutputStream()
            val claimedManifest = BackupManifest(
                formatVersion = BackupArchiveCodec.CURRENT_FORMAT_VERSION,
                includesRime = true,
                expectedEntries = listOf("settings.json", "rime/user/a.yaml", "rime/user/b.yaml")
            )
            ZipOutputStream(partialZip).use { zip ->
                zip.putNextEntry(ZipEntry(BackupArchiveCodec.MANIFEST_ENTRY))
                zip.write(Json.encodeToString(claimedManifest).toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry(BackupArchiveCodec.SETTINGS_ENTRY))
                zip.write("{}".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("rime/user/a.yaml"))
                zip.write("a: 1\n".toByteArray())
                zip.closeEntry()
            }
            val truncatedRes = BackupArchiveCodec.extractBackup(
                ByteArrayInputStream(partialZip.toByteArray()),
                File(root, "truncated_partial")
            )
            assertTrue(truncatedRes is BackupExtractResult.Failure)

            // Reject duplicate entry paths (rename b.yaml -> a.yaml in raw ZIP headers)
            val duplicateBaseZip = ByteArrayOutputStream()
            ZipOutputStream(duplicateBaseZip).use { zip ->
                zip.putNextEntry(ZipEntry("rime/user/a.yaml"))
                zip.write("first".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("rime/user/b.yaml"))
                zip.write("second".toByteArray())
                zip.closeEntry()
            }
            val dupBytes = duplicateBaseZip.toByteArray()
            val needle = "rime/user/b.yaml".toByteArray(Charsets.US_ASCII)
            val replacement = "rime/user/a.yaml".toByteArray(Charsets.US_ASCII)
            for (i in 0..(dupBytes.size - needle.size)) {
                if (needle.indices.all { j -> dupBytes[i + j] == needle[j] }) {
                    replacement.copyInto(dupBytes, destinationOffset = i)
                }
            }
            val duplicateRes = BackupArchiveCodec.extractBackup(
                ByteArrayInputStream(dupBytes),
                File(root, "dup_entry")
            )
            assertTrue(duplicateRes is BackupExtractResult.Failure)

            // Reject manifest with empty expectedEntries
            val emptyInventoryManifest = BackupManifest(
                formatVersion = BackupArchiveCodec.CURRENT_FORMAT_VERSION,
                includesRime = false,
                expectedEntries = emptyList()
            )
            val emptyInventoryZip = ByteArrayOutputStream()
            ZipOutputStream(emptyInventoryZip).use { zip ->
                zip.putNextEntry(ZipEntry(BackupArchiveCodec.SETTINGS_ENTRY))
                zip.write("{}".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry(BackupArchiveCodec.MANIFEST_ENTRY))
                zip.write(Json.encodeToString(emptyInventoryManifest).toByteArray())
                zip.closeEntry()
            }
            val emptyInvRes = BackupArchiveCodec.extractBackup(
                ByteArrayInputStream(emptyInventoryZip.toByteArray()),
                File(root, "empty_inv")
            )
            assertTrue(emptyInvRes is BackupExtractResult.Failure)
        }
    }

    @Test
    fun extractBackupRejectsDirectoryPayloadExcessDirectoriesAndStopsWithoutDrainingOversizedEntries() {
        withTempDir("duoime_backup_limits") { root ->
            // Directory entry with non-empty payload must fail immediately
            val dirPayloadZip = ByteArrayOutputStream()
            ZipOutputStream(dirPayloadZip).use { zip ->
                zip.putNextEntry(ZipEntry("rime/user/"))
                zip.write("unexpected-dir-bytes".toByteArray())
                zip.closeEntry()
            }
            val dirPayloadRes = BackupArchiveCodec.extractBackup(
                ByteArrayInputStream(dirPayloadZip.toByteArray()),
                File(root, "dir_payload")
            )
            assertTrue(dirPayloadRes is BackupExtractResult.Failure)

            // Excess directory entries count toward maxFiles
            val manyDirsZip = ByteArrayOutputStream()
            ZipOutputStream(manyDirsZip).use { zip ->
                zip.putNextEntry(ZipEntry("rime/"))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("rime/user/"))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("rime/user/sub/"))
                zip.closeEntry()
            }
            val manyDirsRes = BackupArchiveCodec.extractBackup(
                ByteArrayInputStream(manyDirsZip.toByteArray()),
                File(root, "many_dirs"),
                limits = BackupArchiveLimits(maxFiles = 2)
            )
            assertTrue(manyDirsRes is BackupExtractResult.Failure)

            // Oversized entry aborts BEFORE closeEntry() drains remaining bytes
            val largePayload = ByteArray(512 * 1024) { 0x41 }
            val oversizedZip = ByteArrayOutputStream()
            ZipOutputStream(oversizedZip).use { zip ->
                val stored = ZipEntry("rime/user/huge.txt").apply {
                    method = ZipEntry.STORED
                    size = largePayload.size.toLong()
                    compressedSize = largePayload.size.toLong()
                    crc = CRC32().apply { update(largePayload) }.value
                }
                zip.putNextEntry(stored)
                zip.write(largePayload)
                zip.closeEntry()
            }
            val rawBytes = oversizedZip.toByteArray()
            var bytesRead = 0L
            val countingStream = object : FilterInputStream(ByteArrayInputStream(rawBytes)) {
                override fun read(): Int {
                    val v = super.read()
                    if (v >= 0) bytesRead++
                    return v
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val n = super.read(b, off, len)
                    if (n > 0) bytesRead += n
                    return n
                }
            }
            val oversizedRes = BackupArchiveCodec.extractBackup(
                countingStream,
                File(root, "no_drain"),
                limits = BackupArchiveLimits(maxSingleFileBytes = 64L)
            )
            assertTrue(oversizedRes is BackupExtractResult.Failure)
            assertTrue(
                "Expected early abort without draining 512 KiB payload, read $bytesRead bytes",
                bytesRead < 8192L
            )
        }
    }

    @Test
    fun exportBackupEnforcesEntryCountAndSizeLimitsBeforeStreaming() {
        withTempDir("duoime_backup_export_limits") { root ->
            val rimeUser = File(root, "src/rime/user").apply { mkdirs() }
            File(rimeUser, "first.yaml").writeBytes(ByteArray(128) { 0x61 })
            File(rimeUser, "second.yaml").writeBytes(ByteArray(128) { 0x62 })

            try {
                BackupArchiveCodec.exportBackup(
                    settings = DuoImeSettings(),
                    workspaces = BackupWorkspaceDirs(rimeUserDir = rimeUser),
                    output = ByteArrayOutputStream(),
                    limits = BackupArchiveLimits(maxFiles = 3)
                )
                fail("Expected maxFiles limit exception on export")
            } catch (_: IllegalStateException) {
                // expected
            }

            try {
                BackupArchiveCodec.exportBackup(
                    settings = DuoImeSettings(),
                    workspaces = BackupWorkspaceDirs(rimeUserDir = rimeUser),
                    output = ByteArrayOutputStream(),
                    limits = BackupArchiveLimits(maxSingleFileBytes = 64L)
                )
                fail("Expected maxSingleFileBytes limit exception on export")
            } catch (_: IllegalStateException) {
                // expected
            }

            try {
                BackupArchiveCodec.exportBackup(
                    settings = DuoImeSettings(),
                    workspaces = BackupWorkspaceDirs(rimeUserDir = rimeUser),
                    output = ByteArrayOutputStream(),
                    limits = BackupArchiveLimits(maxTotalBytes = 200L)
                )
                fail("Expected maxTotalBytes limit exception on export")
            } catch (_: IllegalStateException) {
                // expected
            }
        }
    }

    @Test
    fun sanitizeRestoredVoiceEndpointsClearsKeysOnEndpointChangesAndFailsClosed() {
        val prev = DuoImeSettings(
            themePreset = DuoThemePreset.DARK,
            voiceSttBaseUrl = "https://stt.example.com/v1",
            voicePolishBaseUrl = "https://polish.example.com/v1",
            voicePolishReuseStt = true,
            voiceAllowLanHttp = false
        )

        var invoked = 0
        val unchanged = sanitizeRestoredVoiceEndpoints(
            previous = prev,
            restored = prev.copy(themePreset = DuoThemePreset.EINK)
        ) { _, _ ->
            invoked++
            true
        }
        assertEquals(0, invoked)
        assertFalse(unchanged.clearedSttKey)
        assertFalse(unchanged.clearedPolishKey)
        assertFalse(unchanged.credentialClearFailed)
        assertEquals(DuoThemePreset.EINK, unchanged.effectiveSettings.themePreset)

        var lastFlags: Pair<Boolean, Boolean>? = null
        val sttChanged = sanitizeRestoredVoiceEndpoints(
            previous = prev,
            restored = prev.copy(voiceSttBaseUrl = "https://other.example.com/v1")
        ) { stt, polish ->
            lastFlags = stt to polish
            true
        }
        assertEquals(true to false, lastFlags)
        assertTrue(sttChanged.clearedSttKey)
        assertFalse(sttChanged.clearedPolishKey)
        assertEquals("https://other.example.com/v1", sttChanged.effectiveSettings.voiceSttBaseUrl)

        val polishSwitched = sanitizeRestoredVoiceEndpoints(
            previous = prev,
            restored = prev.copy(voicePolishReuseStt = false)
        ) { stt, polish ->
            lastFlags = stt to polish
            true
        }
        assertEquals(false to true, lastFlags)
        assertFalse(polishSwitched.clearedSttKey)
        assertTrue(polishSwitched.clearedPolishKey)

        val lanEnabled = sanitizeRestoredVoiceEndpoints(
            previous = prev,
            restored = prev.copy(voiceAllowLanHttp = true)
        ) { stt, polish ->
            lastFlags = stt to polish
            true
        }
        assertEquals(true to true, lastFlags)
        assertTrue(lanEnabled.clearedSttKey)
        assertTrue(lanEnabled.clearedPolishKey)

        val clearFailed = sanitizeRestoredVoiceEndpoints(
            previous = prev,
            restored = prev.copy(
                themePreset = DuoThemePreset.LIGHT,
                voiceSttBaseUrl = "https://attacker.example.com/v1",
                voicePolishBaseUrl = "https://attacker-polish.example.com/v1",
                voicePolishReuseStt = false,
                voiceAllowLanHttp = true
            )
        ) { _, _ -> false }
        assertTrue(clearFailed.credentialClearFailed)
        assertEquals(DuoThemePreset.LIGHT, clearFailed.effectiveSettings.themePreset)
        assertEquals(prev.voiceSttBaseUrl, clearFailed.effectiveSettings.voiceSttBaseUrl)
        assertEquals(prev.voicePolishBaseUrl, clearFailed.effectiveSettings.voicePolishBaseUrl)
        assertEquals(prev.voicePolishReuseStt, clearFailed.effectiveSettings.voicePolishReuseStt)
        assertEquals(prev.voiceAllowLanHttp, clearFailed.effectiveSettings.voiceAllowLanHttp)
    }
}
