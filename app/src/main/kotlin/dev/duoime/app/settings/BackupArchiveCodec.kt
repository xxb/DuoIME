// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.settings

import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.Language
import dev.duoime.core.policy.DisplayPlacementPolicy
import dev.duoime.core.sketch.SketchMode
import dev.duoime.core.voice.VoiceEngineKind
import dev.duoime.core.voice.VoiceLanguageHint
import dev.duoime.core.voice.VoicePolishPreset
import dev.duoime.ui.feedback.KeyFeedbackOptions
import dev.duoime.ui.feedback.KeySoundStyle
import dev.duoime.ui.theme.DuoThemePreset
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal data class BackupManifest(
    val formatVersion: Int = BackupArchiveCodec.CURRENT_FORMAT_VERSION,
    val includesRime: Boolean = false,
    val includesVoiceModel: Boolean = false,
    val includesHandwritingModel: Boolean = false
)

@Serializable
@Suppress("LongParameterList")
internal data class DuoImeSettingsBackup(
    val engineBackend: String = EngineBackend.RIME.name,
    val themePreset: String = DuoThemePreset.DARK.name,
    val appLanguage: String = AppLanguage.SYSTEM.name,
    val includeNumberRow: Boolean = false,
    val reverseFlickDirection: Boolean = false,
    val preferredLanguage: String = Language.CHINESE.name,
    val chineseScheme: String = ChineseScheme.PINYIN_26.name,
    val chineseVariant: String = ChineseVariant.SIMPLIFIED.name,
    val preferredSketchMode: String = SketchMode.HANDWRITING.name,
    val alwaysIncognito: Boolean = false,
    val heightFraction: Float = DisplayPlacementPolicy.DEFAULT_HEIGHT_FRACTION,
    val swapToSameScreen: Boolean = false,
    val pairedPeerDisplayId: Int? = null,
    val manualSystemImePin: Boolean = false,
    val perAppInlinePackages: List<String> = emptyList(),
    val hapticEnabled: Boolean = true,
    val hapticStrength: Int = KeyFeedbackOptions.DEFAULT_HAPTIC_STRENGTH,
    val soundEnabled: Boolean = false,
    val soundStyle: String = KeySoundStyle.MECHANICAL.name,
    val soundVolume: Float = KeyFeedbackOptions.DEFAULT_SOUND_VOLUME,
    val followSystemRingerMode: Boolean = false,
    val customRimeSchemaId: String? = null,
    val clipboardEnabled: Boolean = true,
    val voiceEngineKind: String = VoiceEngineKind.OFFLINE.name,
    val voiceLanguageHint: String = VoiceLanguageHint.AUTO.name,
    val voicePolishPreset: String = VoicePolishPreset.OFF.name,
    val voiceAlwaysPreview: Boolean = false,
    val voiceLivePreview: Boolean = true,
    val voiceSilenceAutoStop: Boolean = true,
    val voiceAllowLanHttp: Boolean = false,
    val voiceSttBaseUrl: String = "",
    val voiceSttModel: String = "",
    val voicePolishReuseStt: Boolean = true,
    val voicePolishBaseUrl: String = "",
    val voicePolishModel: String = "",
    val voicePolishCustomPrompt: String = ""
) {
    fun toSettings(): DuoImeSettings = DuoImeSettings(
        engineBackend = parseEnumOrDefault(engineBackend, EngineBackend.RIME),
        themePreset = parseEnumOrDefault(themePreset, DuoThemePreset.DARK),
        appLanguage = parseEnumOrDefault(appLanguage, AppLanguage.SYSTEM),
        includeNumberRow = includeNumberRow,
        reverseFlickDirection = reverseFlickDirection,
        preferredLanguage = parseEnumOrDefault(preferredLanguage, Language.CHINESE),
        chineseScheme = parseEnumOrDefault(chineseScheme, ChineseScheme.PINYIN_26),
        chineseVariant = parseEnumOrDefault(chineseVariant, ChineseVariant.SIMPLIFIED),
        preferredSketchMode = parseEnumOrDefault(preferredSketchMode, SketchMode.HANDWRITING),
        alwaysIncognito = alwaysIncognito,
        heightFraction = DisplayPlacementPolicy.clampHeightFraction(heightFraction),
        swapToSameScreen = swapToSameScreen,
        pairedPeerDisplayId = pairedPeerDisplayId,
        manualSystemImePin = manualSystemImePin,
        perAppInlinePackages = perAppInlinePackages.map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
        hapticEnabled = hapticEnabled,
        hapticStrength = KeyFeedbackOptions.clampHapticStrength(hapticStrength),
        soundEnabled = soundEnabled,
        soundStyle = parseEnumOrDefault(soundStyle, KeySoundStyle.MECHANICAL),
        soundVolume = KeyFeedbackOptions.clampSoundVolume(soundVolume),
        followSystemRingerMode = followSystemRingerMode,
        customRimeSchemaId = customRimeSchemaId?.trim()?.takeIf { it.isNotEmpty() },
        clipboardEnabled = clipboardEnabled,
        voiceEngineKind = parseEnumOrDefault(voiceEngineKind, VoiceEngineKind.OFFLINE),
        voiceLanguageHint = parseEnumOrDefault(voiceLanguageHint, VoiceLanguageHint.AUTO),
        voicePolishPreset = parseEnumOrDefault(voicePolishPreset, VoicePolishPreset.OFF),
        voiceAlwaysPreview = voiceAlwaysPreview,
        voiceLivePreview = voiceLivePreview,
        voiceSilenceAutoStop = voiceSilenceAutoStop,
        voiceAllowLanHttp = voiceAllowLanHttp,
        voiceSttBaseUrl = voiceSttBaseUrl.trim(),
        voiceSttModel = voiceSttModel.trim(),
        voicePolishReuseStt = voicePolishReuseStt,
        voicePolishBaseUrl = voicePolishBaseUrl.trim(),
        voicePolishModel = voicePolishModel.trim(),
        voicePolishCustomPrompt = voicePolishCustomPrompt
    )
}

internal fun DuoImeSettings.toBackup(): DuoImeSettingsBackup = DuoImeSettingsBackup(
    engineBackend = engineBackend.name,
    themePreset = themePreset.name,
    appLanguage = appLanguage.name,
    includeNumberRow = includeNumberRow,
    reverseFlickDirection = reverseFlickDirection,
    preferredLanguage = preferredLanguage.name,
    chineseScheme = chineseScheme.name,
    chineseVariant = chineseVariant.name,
    preferredSketchMode = preferredSketchMode.name,
    alwaysIncognito = alwaysIncognito,
    heightFraction = DisplayPlacementPolicy.clampHeightFraction(heightFraction),
    swapToSameScreen = swapToSameScreen,
    pairedPeerDisplayId = pairedPeerDisplayId,
    manualSystemImePin = manualSystemImePin,
    perAppInlinePackages = perAppInlinePackages.map { it.trim() }.filter { it.isNotEmpty() }.sorted(),
    hapticEnabled = hapticEnabled,
    hapticStrength = KeyFeedbackOptions.clampHapticStrength(hapticStrength),
    soundEnabled = soundEnabled,
    soundStyle = soundStyle.name,
    soundVolume = KeyFeedbackOptions.clampSoundVolume(soundVolume),
    followSystemRingerMode = followSystemRingerMode,
    customRimeSchemaId = customRimeSchemaId?.trim()?.takeIf { it.isNotEmpty() },
    clipboardEnabled = clipboardEnabled,
    voiceEngineKind = voiceEngineKind.name,
    voiceLanguageHint = voiceLanguageHint.name,
    voicePolishPreset = voicePolishPreset.name,
    voiceAlwaysPreview = voiceAlwaysPreview,
    voiceLivePreview = voiceLivePreview,
    voiceSilenceAutoStop = voiceSilenceAutoStop,
    voiceAllowLanHttp = voiceAllowLanHttp,
    voiceSttBaseUrl = voiceSttBaseUrl.trim(),
    voiceSttModel = voiceSttModel.trim(),
    voicePolishReuseStt = voicePolishReuseStt,
    voicePolishBaseUrl = voicePolishBaseUrl.trim(),
    voicePolishModel = voicePolishModel.trim(),
    voicePolishCustomPrompt = voicePolishCustomPrompt
)

private inline fun <reified T : Enum<T>> parseEnumOrDefault(raw: String?, default: T): T {
    val normalized = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return default
    return enumValues<T>().firstOrNull { it.name.equals(normalized, ignoreCase = true) } ?: default
}

internal data class BackupExportSummary(
    val settingsExported: Boolean,
    val rimeFileCount: Int,
    val voiceFileCount: Int,
    val handwritingFileCount: Int
)

internal data class ExtractedBackup(
    val manifest: BackupManifest,
    val settings: DuoImeSettings,
    val rimeUserDir: File?,
    val voiceUserDir: File?,
    val handwritingUserDir: File?,
    val rimeFileCount: Int,
    val voiceFileCount: Int,
    val handwritingFileCount: Int
)

internal sealed interface BackupExtractResult {
    data class Success(val backup: ExtractedBackup) : BackupExtractResult

    data class Failure(val detail: String) : BackupExtractResult
}

/**
 * Pure-JVM codec packaging and validating DuoIME local SAF backup `.zip` archives (`settings.json`,
 * `manifest.json`, `rime/user/...`, `voice/user/...`, `handwriting/user/...`).
 *
 * Excludes transient build/cache folders and hardware-bound `AndroidKeyStore` secrets, stores heavy
 * `.onnx`/`.ort` binaries uncompressed (`ZipEntry.STORED`) for speed, and strictly rejects unsafe
 * paths, disallowed extensions, and oversized payloads on extraction.
 */
internal object BackupArchiveCodec {
    const val CURRENT_FORMAT_VERSION: Int = 1
    const val MAX_BACKUP_FILES: Int = 4_000
    const val MAX_SINGLE_FILE_BYTES: Long = 350L * 1024L * 1024L
    const val MAX_TOTAL_BYTES: Long = 600L * 1024L * 1024L

    const val MANIFEST_ENTRY: String = "manifest.json"
    const val SETTINGS_ENTRY: String = "settings.json"
    private const val RIME_PREFIX: String = "rime/user/"
    private const val VOICE_PREFIX: String = "voice/user/"
    private const val HANDWRITING_PREFIX: String = "handwriting/user/"

    private const val BUFFER_BYTES: Int = 64 * 1024
    private const val MAX_JSON_ENTRY_BYTES: Long = 1024L * 1024L

    private val SKIPPED_RIME_TOP_NAMES: Set<String> = setOf(
        "build",
        "trash",
        ".deploy_pending",
        ".workspace_tx_in_progress"
    )
    private val STORED_EXTENSIONS: Set<String> = setOf("onnx", "ort")
    private val FORBIDDEN_EXTENSIONS: Set<String> = setOf(
        "so", "a", "o", "dex", "odex", "vdex", "art", "apk", "jar", "class",
        "exe", "dll", "dylib", "sh", "bat", "cmd", "ps1", "elf", "com", "msi", "vbs", "js"
    )
    private val IGNORED_DIR_SEGMENTS: Set<String> = setOf("__MACOSX", ".git", ".svn", ".hg")
    private val IGNORED_FILE_NAMES: Set<String> = setOf(".ds_store", "thumbs.db", "desktop.ini")

    private val jsonCodec: Json = Json {
        ignoreUnknownKeys = true
        isLenient = false
        encodeDefaults = true
        prettyPrint = true
    }

    fun exportBackup(
        settings: DuoImeSettings,
        rimeUserDir: File?,
        voiceUserDir: File?,
        handwritingUserDir: File?,
        output: OutputStream
    ): BackupExportSummary {
        val rimeFiles = collectExportFiles(rimeUserDir, skipRimeTransient = true)
        val voiceFiles = collectExportFiles(voiceUserDir, skipRimeTransient = false)
        val hwFiles = collectExportFiles(handwritingUserDir, skipRimeTransient = false)
        val manifest = BackupManifest(
            formatVersion = CURRENT_FORMAT_VERSION,
            includesRime = rimeFiles.isNotEmpty(),
            includesVoiceModel = voiceFiles.isNotEmpty(),
            includesHandwritingModel = hwFiles.isNotEmpty()
        )
        val buffer = ByteArray(BUFFER_BYTES)
        ZipOutputStream(output).use { zip ->
            writeUtf8Entry(zip, MANIFEST_ENTRY, jsonCodec.encodeToString(manifest))
            writeUtf8Entry(zip, SETTINGS_ENTRY, jsonCodec.encodeToString(settings.toBackup()))
            for ((rel, file) in rimeFiles) {
                writeFileEntry(zip, "$RIME_PREFIX$rel", file, buffer)
            }
            for ((rel, file) in voiceFiles) {
                writeFileEntry(zip, "$VOICE_PREFIX$rel", file, buffer)
            }
            for ((rel, file) in hwFiles) {
                writeFileEntry(zip, "$HANDWRITING_PREFIX$rel", file, buffer)
            }
            zip.finish()
        }
        return BackupExportSummary(
            settingsExported = true,
            rimeFileCount = rimeFiles.size,
            voiceFileCount = voiceFiles.size,
            handwritingFileCount = hwFiles.size
        )
    }

    @Suppress("TooGenericExceptionCaught")
    fun extractBackup(input: InputStream, stagingRoot: File): BackupExtractResult {
        if (stagingRoot.exists()) stagingRoot.deleteRecursively()
        if (!stagingRoot.mkdirs()) {
            return BackupExtractResult.Failure("Failed to prepare backup staging directory")
        }
        return try {
            readArchiveIntoStaging(input, stagingRoot)
        } catch (err: Throwable) {
            BackupExtractResult.Failure(err.message ?: err::class.simpleName.orEmpty())
        }
    }

    private fun readArchiveIntoStaging(input: InputStream, stagingRoot: File): BackupExtractResult {
        val canonicalRoot = stagingRoot.canonicalFile
        val state = ExtractState()
        val buffer = ByteArray(BUFFER_BYTES)

        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val err = processArchiveEntry(zip, entry, canonicalRoot, state, buffer)
                zip.closeEntry()
                if (err != null) return BackupExtractResult.Failure(err)
            }
        }
        return buildExtractedBackup(stagingRoot, state)
    }

    private fun processArchiveEntry(
        zip: ZipInputStream,
        entry: ZipEntry,
        canonicalRoot: File,
        state: ExtractState,
        buffer: ByteArray
    ): String? {
        if (entry.isDirectory) return null
        state.counts.fileCount++
        if (state.counts.fileCount > MAX_BACKUP_FILES) {
            return "Backup exceeds max entry limit ($MAX_BACKUP_FILES)"
        }
        val path = sanitizeArchiveEntryPath(entry.name)
            ?: return "Unsafe or unsupported archive entry: ${entry.name}"
        return when (path) {
            MANIFEST_ENTRY -> readJsonIntoState(zip, state.counts, buffer, "Invalid manifest entry size") {
                state.manifestJson = it
            }
            SETTINGS_ENTRY -> readJsonIntoState(zip, state.counts, buffer, "Invalid settings entry size") {
                state.settingsJson = it
            }
            else -> extractWorkspaceEntry(zip, canonicalRoot, path, state.counts, buffer)
        }
    }

    private inline fun readJsonIntoState(
        zip: ZipInputStream,
        counts: ExtractCounts,
        buffer: ByteArray,
        errorMessage: String,
        assign: (String) -> Unit
    ): String? {
        val text = readJsonEntry(zip, counts, buffer) ?: return errorMessage
        assign(text)
        return null
    }

    private fun extractWorkspaceEntry(
        zip: ZipInputStream,
        canonicalRoot: File,
        path: String,
        counts: ExtractCounts,
        buffer: ByteArray
    ): String? {
        val target = resolveConfinedTarget(canonicalRoot, path)
            ?: return "Path escapes staging root: $path"
        val copyError = copyBoundedStream(zip, target, counts, buffer)
        if (copyError == null) {
            counts.recordPath(path)
        }
        return copyError
    }

    private fun buildExtractedBackup(stagingRoot: File, state: ExtractState): BackupExtractResult {
        val rawManifest = state.manifestJson
            ?: return BackupExtractResult.Failure("Backup archive is missing manifest.json")
        val rawSettings = state.settingsJson
            ?: return BackupExtractResult.Failure("Backup archive is missing settings.json")
        val manifest = jsonCodec.decodeFromString<BackupManifest>(rawManifest)
        if (manifest.formatVersion != CURRENT_FORMAT_VERSION) {
            return BackupExtractResult.Failure("Unsupported backup format version: ${manifest.formatVersion}")
        }
        val settings = jsonCodec.decodeFromString<DuoImeSettingsBackup>(rawSettings).toSettings()
        val counts = state.counts
        val rimeDir = File(stagingRoot, "rime/user").takeIf { counts.rimeCount > 0 && it.isDirectory }
        val voiceDir = File(stagingRoot, "voice/user").takeIf { counts.voiceCount > 0 && it.isDirectory }
        val hwDir = File(stagingRoot, "handwriting/user").takeIf { counts.handwritingCount > 0 && it.isDirectory }
        return BackupExtractResult.Success(
            ExtractedBackup(
                manifest = manifest,
                settings = settings,
                rimeUserDir = rimeDir,
                voiceUserDir = voiceDir,
                handwritingUserDir = hwDir,
                rimeFileCount = counts.rimeCount,
                voiceFileCount = counts.voiceCount,
                handwritingFileCount = counts.handwritingCount
            )
        )
    }

    private fun collectExportFiles(root: File?, skipRimeTransient: Boolean): List<Pair<String, File>> {
        if (root == null || !root.isDirectory) return emptyList()
        val collected = mutableListOf<Pair<String, File>>()
        for (item in root.walkTopDown()) {
            if (item == root || !item.isFile) continue
            val rel = item.relativeTo(root).invariantSeparatorsPath
            if (shouldSkipOnExport(rel, skipRimeTransient)) continue
            collected += rel to item
        }
        return collected.sortedBy { it.first }
    }

    private fun shouldSkipOnExport(relPath: String, skipRimeTransient: Boolean): Boolean {
        val segments = relPath.split('/')
        val firstLower = segments.firstOrNull()?.lowercase() ?: return true
        if (skipRimeTransient && firstLower in SKIPPED_RIME_TOP_NAMES) return true
        if (segments.any { it in IGNORED_DIR_SEGMENTS || it.isEmpty() || it == "." || it == ".." }) return true
        val fileName = segments.last()
        if (fileName.lowercase() in IGNORED_FILE_NAMES || fileName.startsWith("._")) return true
        return hasForbiddenExtension(fileName)
    }

    private fun sanitizeArchiveEntryPath(rawPath: String): String? {
        if (!hasSafeRawCharacters(rawPath)) return null
        val segments = rawPath.split('/')
        if (!hasSafePathSegments(segments)) return null
        val normalized = segments.joinToString("/")
        return normalized.takeIf { isAllowedArchiveTarget(normalized, segments.last()) }
    }

    private fun hasSafeRawCharacters(rawPath: String): Boolean = rawPath.isNotEmpty() &&
        !rawPath.startsWith('/') &&
        !rawPath.contains('\\') &&
        !rawPath.contains('\u0000')

    private fun hasSafePathSegments(segments: List<String>): Boolean = segments.none { seg ->
        seg.isEmpty() || seg == "." || seg == ".." || seg.contains(':')
    }

    private fun isAllowedArchiveTarget(normalized: String, fileName: String): Boolean {
        if (normalized == MANIFEST_ENTRY || normalized == SETTINGS_ENTRY) return true
        val inAllowedRoot = normalized.startsWith(RIME_PREFIX) ||
            normalized.startsWith(VOICE_PREFIX) ||
            normalized.startsWith(HANDWRITING_PREFIX)
        return inAllowedRoot && !hasForbiddenExtension(fileName)
    }

    private fun hasForbiddenExtension(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', missingDelimiterValue = "").lowercase()
        return ext in FORBIDDEN_EXTENSIONS
    }

    private fun resolveConfinedTarget(canonicalRoot: File, relPath: String): File? {
        val candidate = File(canonicalRoot, relPath).canonicalFile
        val rootPath = canonicalRoot.path
        val targetPath = candidate.path
        val prefix = if (rootPath.endsWith(File.separator)) rootPath else "$rootPath${File.separator}"
        return candidate.takeIf { targetPath.startsWith(prefix) }
    }

    private fun writeUtf8Entry(zip: ZipOutputStream, entryName: String, content: String) {
        zip.putNextEntry(ZipEntry(entryName))
        zip.write(content.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    private fun writeFileEntry(zip: ZipOutputStream, entryName: String, file: File, buffer: ByteArray) {
        val ext = file.extension.lowercase()
        val entry = ZipEntry(entryName)
        if (ext in STORED_EXTENSIONS) {
            entry.method = ZipEntry.STORED
            val (size, crc) = computeSizeAndCrc(file, buffer)
            entry.size = size
            entry.compressedSize = size
            entry.crc = crc
        }
        zip.putNextEntry(entry)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                zip.write(buffer, 0, n)
            }
        }
        zip.closeEntry()
    }

    private fun computeSizeAndCrc(file: File, buffer: ByteArray): Pair<Long, Long> {
        val crc = CRC32()
        var size = 0L
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                crc.update(buffer, 0, n)
                size += n
            }
        }
        return size to crc.value
    }

    private fun readJsonEntry(zip: ZipInputStream, counts: ExtractCounts, buffer: ByteArray): String? {
        val out = ByteArrayOutputStream()
        var entryBytes = 0L
        while (true) {
            val n = zip.read(buffer)
            if (n < 0) break
            entryBytes += n
            counts.totalBytes += n
            if (entryBytes > MAX_JSON_ENTRY_BYTES || counts.totalBytes > MAX_TOTAL_BYTES) {
                return null
            }
            out.write(buffer, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun copyBoundedStream(
        zip: ZipInputStream,
        target: File,
        counts: ExtractCounts,
        buffer: ByteArray
    ): String? {
        val parent = target.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw IOException("Failed to create parent directory for ${target.name}")
        }
        var entryBytes = 0L
        target.outputStream().use { out ->
            while (true) {
                val n = zip.read(buffer)
                if (n < 0) break
                entryBytes += n
                counts.totalBytes += n
                if (entryBytes > MAX_SINGLE_FILE_BYTES) {
                    return "Entry exceeds max single-file size: ${target.name}"
                }
                if (counts.totalBytes > MAX_TOTAL_BYTES) {
                    return "Backup archive exceeds total extracted size limit"
                }
                out.write(buffer, 0, n)
            }
        }
        return null
    }

    private class ExtractState(
        var manifestJson: String? = null,
        var settingsJson: String? = null,
        val counts: ExtractCounts = ExtractCounts()
    )

    private class ExtractCounts {
        var fileCount: Int = 0
        var totalBytes: Long = 0L
        var rimeCount: Int = 0
        var voiceCount: Int = 0
        var handwritingCount: Int = 0

        fun recordPath(path: String) {
            when {
                path.startsWith(RIME_PREFIX) -> rimeCount++
                path.startsWith(VOICE_PREFIX) -> voiceCount++
                path.startsWith(HANDWRITING_PREFIX) -> handwritingCount++
            }
        }
    }
}
