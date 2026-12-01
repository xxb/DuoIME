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
import dev.duoime.ui.feedback.KeySoundStyle
import dev.duoime.ui.theme.DuoThemePreset
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
                rimeUserDir = rimeUser,
                voiceUserDir = voiceUser,
                handwritingUserDir = hwUser,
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
                rimeUserDir = null,
                voiceUserDir = null,
                handwritingUserDir = null,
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
}
