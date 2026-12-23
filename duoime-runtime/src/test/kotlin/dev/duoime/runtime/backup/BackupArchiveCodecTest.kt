// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.backup

import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.Language
import dev.duoime.core.sketch.SketchMode
import dev.duoime.core.voice.VoiceEngineKind
import dev.duoime.core.voice.VoiceLanguageHint
import dev.duoime.core.voice.VoicePolishPreset
import dev.duoime.runtime.settings.AppLanguage
import dev.duoime.runtime.settings.DuoImeSettings
import dev.duoime.runtime.settings.DuoThemeFollowMode
import dev.duoime.runtime.settings.EngineBackend
import dev.duoime.ui.feedback.KeySoundStyle
import dev.duoime.ui.theme.DuoThemeCatalog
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
    fun fullBackupRoundTripPreservesSettingsAndWorkspacesAndStoresOnnxUncompressed() {
        withTempDir("duoime_runtime_backup_full") { root ->
            val rimeUser = File(root, "src/rime/user").apply { mkdirs() }
            File(rimeUser, "default.custom.yaml").writeText("patch: {}\n")
            File(rimeUser, "build/transient.bin").apply {
                parentFile?.mkdirs()
                writeText("skip-me")
            }
            val voiceUser = File(root, "src/voice/user").apply { mkdirs() }
            File(voiceUser, "model.int8.onnx").writeBytes(ByteArray(128) { it.toByte() })
            File(voiceUser, "tokens.txt").writeText("<blk> 0\n")

            val hwUser = File(root, "src/hw/user").apply { mkdirs() }
            File(hwUser, "ppocrv5.onnx").writeBytes(ByteArray(64) { (it + 1).toByte() })
            File(hwUser, "ppocrv5_dict.txt").writeText("a\n")

            val original = DuoImeSettings(
                engineBackend = EngineBackend.LITE,
                themePreset = DuoThemePreset.EINK,
                themeFollowMode = DuoThemeFollowMode.FOLLOW_SYSTEM,
                selectedSkinId = DuoThemeCatalog.SKIN_NORD,
                darkSkinId = DuoThemeCatalog.SKIN_FOREST_NIGHT,
                lightSkinId = DuoThemeCatalog.SKIN_MATCHA_MIST,
                allowHostThemeOverride = false,
                perAppSkinIds = mapOf(
                    "dev.shelldeck.app" to DuoThemeCatalog.SKIN_NEON_GLASS,
                    "org.readera" to DuoThemeCatalog.SKIN_EINK_MONO
                ),
                appLanguage = AppLanguage.ZH_TW,
                includeNumberRow = true,
                reverseFlickDirection = true,
                chineseSwipeDownLowercaseAscii = true,
                einkKeycapStampMs = 0L,
                preferredLanguage = Language.ENGLISH,
                chineseScheme = ChineseScheme.XIAOHE_SHUANGPIN,
                chineseVariant = ChineseVariant.TRADITIONAL,
                preferredSketchMode = SketchMode.WHITEBOARD,
                alwaysIncognito = true,
                heightFraction = 0.85f,
                soundEnabled = true,
                soundStyle = KeySoundStyle.GUZHENG,
                customRimeSchemaId = "custom_schema",
                clipboardEnabled = false,
                voiceEngineKind = VoiceEngineKind.ONLINE,
                voiceLanguageHint = VoiceLanguageHint.CHINESE,
                voicePolishPreset = VoicePolishPreset.CLEAN,
                voiceSttBaseUrl = "https://stt.example.com/v1",
                voiceSttModel = "whisper-1",
                recentEmojis = listOf("😂", "✨", "👍"),
                recentKaomoji = listOf("¯\\_(ツ)_/¯", "(╯°□°）╯︵ ┻━┻", "QAQ")
            )

            val out = ByteArrayOutputStream()
            val summary = BackupArchiveCodec.exportBackup(
                settings = original,
                workspaces = BackupWorkspaceDirs(rimeUser, voiceUser, hwUser),
                output = out
            )
            assertTrue(summary.settingsExported)
            assertEquals(1, summary.rimeFileCount)
            assertEquals(2, summary.voiceFileCount)
            assertEquals(2, summary.handwritingFileCount)

            val methods = mutableMapOf<String, Int>()
            ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { zin ->
                var entry = zin.nextEntry
                while (entry != null) {
                    methods[entry.name] = entry.method
                    entry = zin.nextEntry
                }
            }
            assertEquals(ZipEntry.STORED, methods["voice/user/model.int8.onnx"])
            assertEquals(ZipEntry.STORED, methods["handwriting/user/ppocrv5.onnx"])

            val res = BackupArchiveCodec.extractBackup(
                ByteArrayInputStream(out.toByteArray()),
                File(root, "extracted")
            )
            assertTrue(res is BackupExtractResult.Success)
            val extracted = (res as BackupExtractResult.Success).backup
            assertEquals(original, extracted.settings)
            assertNotNull(extracted.rimeUserDir)
            assertFalse(File(extracted.rimeUserDir, "build/transient.bin").exists())
            assertTrue(File(extracted.voiceUserDir, "model.int8.onnx").isFile)
            assertTrue(File(extracted.handwritingUserDir, "ppocrv5.onnx").isFile)
        }
    }

    @Test
    fun extractBackupRejectsTraversalForbiddenTypesBadManifestAndOversizedWithoutDraining() {
        withTempDir("duoime_runtime_backup_sec") { root ->
            for ((idx, badPath) in listOf(
                "../evil.txt",
                "/etc/passwd",
                "other/x.txt",
                "rime/user/lib.so"
            ).withIndex()) {
                val out = ByteArrayOutputStream()
                ZipOutputStream(out).use { zip ->
                    zip.putNextEntry(ZipEntry(badPath))
                    zip.write("bad".toByteArray())
                    zip.closeEntry()
                }
                val res = BackupArchiveCodec.extractBackup(
                    ByteArrayInputStream(out.toByteArray()),
                    File(root, "b_$idx")
                )
                assertTrue("Expected failure for $badPath", res is BackupExtractResult.Failure)
            }

            // Reject empty expectedEntries
            val emptyInvZip = ByteArrayOutputStream()
            ZipOutputStream(emptyInvZip).use { zip ->
                zip.putNextEntry(ZipEntry(BackupArchiveCodec.SETTINGS_ENTRY))
                zip.write("{}".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry(BackupArchiveCodec.MANIFEST_ENTRY))
                zip.write(Json.encodeToString(BackupManifest()).toByteArray())
                zip.closeEntry()
            }
            assertTrue(
                BackupArchiveCodec.extractBackup(
                    ByteArrayInputStream(emptyInvZip.toByteArray()),
                    File(root, "empty_inv")
                ) is BackupExtractResult.Failure
            )

            // Early abort without draining oversized entry
            val largePayload = ByteArray(256 * 1024) { 0x41 }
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
            var bytesRead = 0L
            val counting = object : FilterInputStream(ByteArrayInputStream(oversizedZip.toByteArray())) {
                override fun read(): Int = super.read().also { if (it >= 0) bytesRead++ }

                override fun read(b: ByteArray, off: Int, len: Int): Int =
                    super.read(b, off, len).also { if (it > 0) bytesRead += it }
            }
            val oversizedRes = BackupArchiveCodec.extractBackup(
                counting,
                File(root, "no_drain"),
                limits = BackupArchiveLimits(maxSingleFileBytes = 64L)
            )
            assertTrue(oversizedRes is BackupExtractResult.Failure)
            assertTrue("Expected early abort, read $bytesRead bytes", bytesRead < 8192L)
        }
    }

    @Test
    fun exportLimitsAndRestoredVoiceEndpointGuardFailClosed() {
        withTempDir("duoime_runtime_backup_limits") { root ->
            val rimeUser = File(root, "src/rime/user").apply { mkdirs() }
            File(rimeUser, "a.yaml").writeBytes(ByteArray(128) { 0x61 })
            try {
                BackupArchiveCodec.exportBackup(
                    settings = DuoImeSettings(),
                    workspaces = BackupWorkspaceDirs(rimeUserDir = rimeUser),
                    output = ByteArrayOutputStream(),
                    limits = BackupArchiveLimits(maxSingleFileBytes = 64L)
                )
                fail("Expected maxSingleFileBytes limit exception")
            } catch (_: IllegalStateException) {
                // expected
            }
        }

        val prev = DuoImeSettings(
            voiceSttBaseUrl = "https://stt.example.com/v1",
            voicePolishBaseUrl = "https://polish.example.com/v1",
            voicePolishReuseStt = true,
            voiceAllowLanHttp = false
        )
        val unchanged = sanitizeRestoredVoiceEndpoints(prev, prev.copy(themePreset = DuoThemePreset.LIGHT)) { _, _ ->
            fail("Must not clear keys when endpoints did not change")
            true
        }
        assertFalse(unchanged.clearedSttKey)
        assertFalse(unchanged.clearedPolishKey)

        val failClosed = sanitizeRestoredVoiceEndpoints(
            previous = prev,
            restored = prev.copy(
                themePreset = DuoThemePreset.EINK,
                voiceSttBaseUrl = "https://other.example.com/v1",
                voiceAllowLanHttp = true
            )
        ) { _, _ -> false }
        assertTrue(failClosed.credentialClearFailed)
        assertEquals(DuoThemePreset.EINK, failClosed.effectiveSettings.themePreset)
        assertEquals(prev.voiceSttBaseUrl, failClosed.effectiveSettings.voiceSttBaseUrl)
        assertFalse(failClosed.effectiveSettings.voiceAllowLanHttp)
        assertNull(failClosed.effectiveSettings.customRimeSchemaId)
    }
}
