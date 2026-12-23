// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.backup

import dev.duoime.core.layout.ExpressiveCatalog
import dev.duoime.core.model.ChineseScheme
import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.core.model.Language
import dev.duoime.core.policy.DisplayPlacementPolicy
import dev.duoime.core.sketch.SketchMode
import dev.duoime.core.voice.VoiceEngineKind
import dev.duoime.core.voice.VoiceLanguageHint
import dev.duoime.core.voice.VoicePolishPreset
import dev.duoime.runtime.settings.AppLanguage
import dev.duoime.runtime.settings.DuoImeSettings
import dev.duoime.runtime.settings.DuoThemeFollowMode
import dev.duoime.runtime.settings.EngineBackend
import dev.duoime.ui.feedback.KeyFeedbackOptions
import dev.duoime.ui.feedback.KeySoundStyle
import dev.duoime.ui.theme.DuoThemeCatalog
import dev.duoime.ui.theme.DuoThemePreset
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
public data class BackupManifest(
    public val formatVersion: Int = BackupArchiveCodec.CURRENT_FORMAT_VERSION,
    public val includesRime: Boolean = false,
    public val includesVoiceModel: Boolean = false,
    public val includesHandwritingModel: Boolean = false,
    public val expectedEntries: List<String> = emptyList()
)

public data class BackupWorkspaceDirs(
    public val rimeUserDir: File? = null,
    public val voiceUserDir: File? = null,
    public val handwritingUserDir: File? = null
)

public data class BackupArchiveLimits(
    public val maxFiles: Int = BackupArchiveCodec.MAX_BACKUP_FILES,
    public val maxSingleFileBytes: Long = BackupArchiveCodec.MAX_SINGLE_FILE_BYTES,
    public val maxTotalBytes: Long = BackupArchiveCodec.MAX_TOTAL_BYTES,
    public val maxJsonEntryBytes: Long = BackupArchiveCodec.MAX_JSON_ENTRY_BYTES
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
    val voiceLivePreview: Boolean = true,
    val voiceSilenceAutoStop: Boolean = true,
    val voiceAllowLanHttp: Boolean = false,
    val voiceSttBaseUrl: String = "",
    val voiceSttModel: String = "",
    val voicePolishReuseStt: Boolean = true,
    val voicePolishBaseUrl: String = "",
    val voicePolishModel: String = "",
    val voicePolishCustomPrompt: String = "",
    val chineseSwipeDownLowercaseAscii: Boolean = false,
    val einkKeycapStampMs: Long = KeyboardPrefs.DEFAULT_EINK_KEYCAP_STAMP_MS,
    val showHostAccessoryBar: Boolean = true,
    val rimeSyncAutoEnabled: Boolean = true,
    val themeFollowMode: String = DuoThemeFollowMode.MANUAL.name,
    val selectedSkinId: String = "",
    val darkSkinId: String = DuoThemeCatalog.SKIN_MIDNIGHT,
    val lightSkinId: String = DuoThemeCatalog.SKIN_PARCHMENT,
    val allowHostThemeOverride: Boolean = true,
    val perAppSkinIds: Map<String, String> = emptyMap(),
    val recentEmojis: List<String> = emptyList(),
    val recentKaomoji: List<String> = emptyList()
) {
    fun toSettings(): DuoImeSettings = DuoImeSettings(
        engineBackend = parseEnumOrDefault(engineBackend, EngineBackend.RIME),
        themePreset = parseEnumOrDefault(themePreset, DuoThemePreset.DARK),
        themeFollowMode = parseEnumOrDefault(themeFollowMode, DuoThemeFollowMode.MANUAL),
        selectedSkinId = selectedSkinId.trim().takeIf { DuoThemeCatalog.skinById(it) != null }.orEmpty(),
        darkSkinId = DuoThemeCatalog.skinById(darkSkinId.trim())?.id ?: DuoThemeCatalog.SKIN_MIDNIGHT,
        lightSkinId = DuoThemeCatalog.skinById(lightSkinId.trim())?.id ?: DuoThemeCatalog.SKIN_PARCHMENT,
        allowHostThemeOverride = allowHostThemeOverride,
        perAppSkinIds = sanitizeBackupPerAppSkinIds(perAppSkinIds),
        recentEmojis = ExpressiveCatalog.sanitizeRecentExpressive(
            recentEmojis,
            ExpressiveCatalog.MAX_RECENT_EMOJIS,
            ExpressiveCatalog::isKnownEmoji
        ),
        recentKaomoji = ExpressiveCatalog.sanitizeRecentExpressive(
            recentKaomoji,
            ExpressiveCatalog.MAX_RECENT_KAOMOJI,
            ExpressiveCatalog::isKnownKaomoji
        ),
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
        voiceLivePreview = voiceLivePreview,
        voiceSilenceAutoStop = voiceSilenceAutoStop,
        voiceAllowLanHttp = voiceAllowLanHttp,
        voiceSttBaseUrl = voiceSttBaseUrl.trim(),
        voiceSttModel = voiceSttModel.trim(),
        voicePolishReuseStt = voicePolishReuseStt,
        voicePolishBaseUrl = voicePolishBaseUrl.trim(),
        voicePolishModel = voicePolishModel.trim(),
        voicePolishCustomPrompt = voicePolishCustomPrompt,
        chineseSwipeDownLowercaseAscii = chineseSwipeDownLowercaseAscii,
        einkKeycapStampMs = KeyboardPrefs.clampEinkKeycapStampMs(einkKeycapStampMs),
        showHostAccessoryBar = showHostAccessoryBar,
        rimeSyncAutoEnabled = rimeSyncAutoEnabled
    )
}

internal fun DuoImeSettings.toBackup(): DuoImeSettingsBackup = DuoImeSettingsBackup(
    engineBackend = engineBackend.name,
    themePreset = themePreset.name,
    appLanguage = appLanguage.name,
    includeNumberRow = includeNumberRow,
    reverseFlickDirection = reverseFlickDirection,
    showHostAccessoryBar = showHostAccessoryBar,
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
    voiceLivePreview = voiceLivePreview,
    voiceSilenceAutoStop = voiceSilenceAutoStop,
    voiceAllowLanHttp = voiceAllowLanHttp,
    voiceSttBaseUrl = voiceSttBaseUrl.trim(),
    voiceSttModel = voiceSttModel.trim(),
    voicePolishReuseStt = voicePolishReuseStt,
    voicePolishBaseUrl = voicePolishBaseUrl.trim(),
    voicePolishModel = voicePolishModel.trim(),
    voicePolishCustomPrompt = voicePolishCustomPrompt,
    chineseSwipeDownLowercaseAscii = chineseSwipeDownLowercaseAscii,
    einkKeycapStampMs = KeyboardPrefs.clampEinkKeycapStampMs(einkKeycapStampMs),
    rimeSyncAutoEnabled = rimeSyncAutoEnabled,
    themeFollowMode = themeFollowMode.name,
    selectedSkinId = selectedSkinId.trim().takeIf { DuoThemeCatalog.skinById(it) != null }.orEmpty(),
    darkSkinId = DuoThemeCatalog.skinById(darkSkinId.trim())?.id ?: DuoThemeCatalog.SKIN_MIDNIGHT,
    lightSkinId = DuoThemeCatalog.skinById(lightSkinId.trim())?.id ?: DuoThemeCatalog.SKIN_PARCHMENT,
    allowHostThemeOverride = allowHostThemeOverride,
    perAppSkinIds = sanitizeBackupPerAppSkinIds(perAppSkinIds).toSortedMap(),
    recentEmojis = ExpressiveCatalog.sanitizeRecentExpressive(
        recentEmojis,
        ExpressiveCatalog.MAX_RECENT_EMOJIS,
        ExpressiveCatalog::isKnownEmoji
    ),
    recentKaomoji = ExpressiveCatalog.sanitizeRecentExpressive(
        recentKaomoji,
        ExpressiveCatalog.MAX_RECENT_KAOMOJI,
        ExpressiveCatalog::isKnownKaomoji
    )
)

private fun sanitizeBackupPerAppSkinIds(raw: Map<String, String>): Map<String, String> =
    raw.entries.mapNotNull { (pkg, skinId) ->
        val cleanPkg = pkg.trim()
        val cleanSkin = DuoThemeCatalog.skinById(skinId.trim())?.id
        if (cleanPkg.isEmpty() || cleanPkg.contains('=') || cleanPkg.contains('\n') || cleanPkg.contains('\r') ||
            cleanSkin == null
        ) {
            null
        } else {
            cleanPkg to cleanSkin
        }
    }.toMap()

private inline fun <reified T : Enum<T>> parseEnumOrDefault(raw: String?, default: T): T {
    val normalized = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return default
    return enumValues<T>().firstOrNull { it.name.equals(normalized, ignoreCase = true) } ?: default
}

public data class BackupExportSummary(
    public val settingsExported: Boolean,
    public val rimeFileCount: Int,
    public val voiceFileCount: Int,
    public val handwritingFileCount: Int
)

public data class ExtractedBackup(
    public val manifest: BackupManifest,
    public val settings: DuoImeSettings,
    public val rimeUserDir: File?,
    public val voiceUserDir: File?,
    public val handwritingUserDir: File?,
    public val rimeFileCount: Int,
    public val voiceFileCount: Int,
    public val handwritingFileCount: Int
)

public sealed interface BackupExtractResult {
    public data class Success(public val backup: ExtractedBackup) : BackupExtractResult

    public data class Failure(public val detail: String) : BackupExtractResult
}

public data class RestoredEndpointGuardResult(
    public val effectiveSettings: DuoImeSettings,
    public val clearedSttKey: Boolean,
    public val clearedPolishKey: Boolean,
    public val credentialClearFailed: Boolean
)

/**
 * Fail-closed guard applied when restoring [DuoImeSettings] from a backup archive: whenever online
 * endpoint URLs, key-reuse mode, or LAN HTTP allowance change relative to [previous], [clearKeys]
 * is invoked to wipe saved credentials. If credential clearing fails, previous endpoint routing
 * and LAN HTTP flags are retained so existing API keys can never be redirected to an untrusted host.
 */
public fun sanitizeRestoredVoiceEndpoints(
    previous: DuoImeSettings,
    restored: DuoImeSettings,
    clearKeys: (clearStt: Boolean, clearPolish: Boolean) -> Boolean
): RestoredEndpointGuardResult {
    val lanHttpEnabled = restored.voiceAllowLanHttp && !previous.voiceAllowLanHttp
    val sttUrlChanged = restored.voiceSttBaseUrl.trim() != previous.voiceSttBaseUrl.trim()
    val polishUrlChanged = restored.voicePolishBaseUrl.trim() != previous.voicePolishBaseUrl.trim()
    val polishSwitchedToOwnKey = !restored.voicePolishReuseStt && previous.voicePolishReuseStt
    val clearStt = sttUrlChanged || lanHttpEnabled
    val clearPolish = polishUrlChanged || polishSwitchedToOwnKey || lanHttpEnabled
    if (!clearStt && !clearPolish) {
        return RestoredEndpointGuardResult(
            effectiveSettings = restored,
            clearedSttKey = false,
            clearedPolishKey = false,
            credentialClearFailed = false
        )
    }
    if (clearKeys(clearStt, clearPolish)) {
        return RestoredEndpointGuardResult(
            effectiveSettings = restored,
            clearedSttKey = clearStt,
            clearedPolishKey = clearPolish,
            credentialClearFailed = false
        )
    }
    val safeSettings = restored.copy(
        voiceSttBaseUrl = previous.voiceSttBaseUrl,
        voicePolishBaseUrl = previous.voicePolishBaseUrl,
        voicePolishReuseStt = previous.voicePolishReuseStt,
        voiceAllowLanHttp = previous.voiceAllowLanHttp
    )
    return RestoredEndpointGuardResult(
        effectiveSettings = safeSettings,
        clearedSttKey = false,
        clearedPolishKey = false,
        credentialClearFailed = true
    )
}

/**
 * Pure-JVM codec packaging and validating DuoIME local SAF backup `.zip` archives (`settings.json`,
 * `manifest.json`, `rime/user/...`, `voice/user/...`, `handwriting/user/...`).
 *
 * Excludes transient build/cache folders and hardware-bound `AndroidKeyStore` secrets, stores heavy
 * `.onnx`/`.ort` binaries uncompressed (`ZipEntry.STORED`) for speed, and strictly rejects unsafe
 * paths, disallowed extensions, and oversized payloads on extraction.
 */
public object BackupArchiveCodec {
    public const val CURRENT_FORMAT_VERSION: Int = 1
    public const val MAX_BACKUP_FILES: Int = 4_000
    public const val MAX_SINGLE_FILE_BYTES: Long = 350L * 1024L * 1024L
    public const val MAX_TOTAL_BYTES: Long = 1024L * 1024L * 1024L
    public const val MAX_JSON_ENTRY_BYTES: Long = 2L * 1024L * 1024L

    public const val MANIFEST_ENTRY: String = "manifest.json"
    public const val SETTINGS_ENTRY: String = "settings.json"
    private const val RIME_PREFIX: String = "rime/user/"
    private const val VOICE_PREFIX: String = "voice/user/"
    private const val HANDWRITING_PREFIX: String = "handwriting/user/"

    private const val BUFFER_BYTES: Int = 64 * 1024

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

    public fun exportBackup(
        settings: DuoImeSettings,
        workspaces: BackupWorkspaceDirs,
        output: OutputStream,
        limits: BackupArchiveLimits = BackupArchiveLimits()
    ): BackupExportSummary {
        val rimeFiles = collectExportFiles(workspaces.rimeUserDir, skipRimeTransient = true)
        val voiceFiles = collectExportFiles(workspaces.voiceUserDir, skipRimeTransient = false)
        val hwFiles = collectExportFiles(workspaces.handwritingUserDir, skipRimeTransient = false)
        val workspaceEntries = buildList {
            for ((rel, file) in rimeFiles) add("$RIME_PREFIX$rel" to file)
            for ((rel, file) in voiceFiles) add("$VOICE_PREFIX$rel" to file)
            for ((rel, file) in hwFiles) add("$HANDWRITING_PREFIX$rel" to file)
        }
        val expectedEntries = listOf(SETTINGS_ENTRY) + workspaceEntries.map { it.first }
        val manifest = BackupManifest(
            formatVersion = CURRENT_FORMAT_VERSION,
            includesRime = rimeFiles.isNotEmpty(),
            includesVoiceModel = voiceFiles.isNotEmpty(),
            includesHandwritingModel = hwFiles.isNotEmpty(),
            expectedEntries = expectedEntries
        )
        val settingsBytes = jsonCodec.encodeToString(settings.toBackup()).toByteArray(Charsets.UTF_8)
        val manifestBytes = jsonCodec.encodeToString(manifest).toByteArray(Charsets.UTF_8)
        validateExportBounds(workspaceEntries, settingsBytes.size, manifestBytes.size, limits)
        writeExportZip(output, settingsBytes, manifestBytes, workspaceEntries, limits)
        return BackupExportSummary(
            settingsExported = true,
            rimeFileCount = rimeFiles.size,
            voiceFileCount = voiceFiles.size,
            handwritingFileCount = hwFiles.size
        )
    }

    @Suppress("TooGenericExceptionCaught")
    public fun extractBackup(
        input: InputStream,
        stagingRoot: File,
        limits: BackupArchiveLimits = BackupArchiveLimits()
    ): BackupExtractResult {
        if (stagingRoot.exists()) stagingRoot.deleteRecursively()
        if (!stagingRoot.mkdirs()) {
            return BackupExtractResult.Failure("Failed to prepare backup staging directory")
        }
        return try {
            readArchiveIntoStaging(input, stagingRoot, limits)
        } catch (err: Throwable) {
            BackupExtractResult.Failure(err.message ?: err::class.simpleName.orEmpty())
        }
    }

    private fun readArchiveIntoStaging(
        input: InputStream,
        stagingRoot: File,
        limits: BackupArchiveLimits
    ): BackupExtractResult {
        val canonicalRoot = stagingRoot.canonicalFile
        val state = ExtractState(limits = limits)
        val buffer = ByteArray(BUFFER_BYTES)

        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val err = processArchiveEntry(zip, entry, canonicalRoot, state, buffer)
                // Return BEFORE closeEntry() so failing entries are closed cleanly without draining
                // arbitrarily large compressed payloads.
                if (err != null) return BackupExtractResult.Failure(err)
                zip.closeEntry()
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
        state.counts.fileCount++
        if (state.counts.fileCount > state.limits.maxFiles) {
            return "Backup exceeds max entry limit (${state.limits.maxFiles})"
        }
        if (entry.isDirectory) {
            return validateDirectoryEntry(zip, entry.name, buffer)
        }
        val path = sanitizeArchiveEntryPath(entry.name)
            ?: return "Unsafe or unsupported archive entry: ${entry.name}"
        if (!state.extractedPaths.add(path)) {
            return "Duplicate archive entry: $path"
        }
        return when (path) {
            MANIFEST_ENTRY -> readJsonIntoState(zip, state, buffer, "Invalid manifest entry size") {
                state.manifestJson = it
            }
            SETTINGS_ENTRY -> readJsonIntoState(zip, state, buffer, "Invalid settings entry size") {
                state.settingsJson = it
            }
            else -> extractWorkspaceEntry(zip, canonicalRoot, path, state, buffer)
        }
    }

    private fun validateDirectoryEntry(zip: ZipInputStream, rawName: String, buffer: ByteArray): String? {
        if (rawName.startsWith('/') || rawName.contains('\\') || rawName.contains('\u0000')) {
            return "Unsafe directory entry: $rawName"
        }
        val trimmed = rawName.trimEnd('/')
        if (trimmed.isNotEmpty() && !hasSafePathSegments(trimmed.split('/'))) {
            return "Unsafe directory entry: $rawName"
        }
        if (zip.read(buffer, 0, 1) >= 0) {
            return "Directory entry must not contain payload data: $rawName"
        }
        return null
    }

    private inline fun readJsonIntoState(
        zip: ZipInputStream,
        state: ExtractState,
        buffer: ByteArray,
        errorMessage: String,
        assign: (String) -> Unit
    ): String? {
        val text = readJsonEntry(zip, state, buffer) ?: return errorMessage
        assign(text)
        return null
    }

    private fun extractWorkspaceEntry(
        zip: ZipInputStream,
        canonicalRoot: File,
        path: String,
        state: ExtractState,
        buffer: ByteArray
    ): String? {
        val target = resolveConfinedTarget(canonicalRoot, path)
            ?: return "Path escapes staging root: $path"
        val copyError = copyBoundedStream(zip, target, state, buffer)
        if (copyError == null) {
            state.counts.recordPath(path)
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
        val completenessError = validateArchiveCompleteness(manifest, state)
        if (completenessError != null) {
            return BackupExtractResult.Failure(completenessError)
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

    private fun validateArchiveCompleteness(manifest: BackupManifest, state: ExtractState): String? {
        val expectedSet = parseExpectedEntrySet(manifest) ?: return "Backup manifest has invalid expectedEntries"
        val actualNonManifest = state.extractedPaths - MANIFEST_ENTRY
        if (actualNonManifest != expectedSet) {
            return "Backup archive is incomplete or modified " +
                "(expected ${expectedSet.size}, got ${actualNonManifest.size})"
        }
        val counts = state.counts
        val flagsMatch = manifest.includesRime == (counts.rimeCount > 0) &&
            manifest.includesVoiceModel == (counts.voiceCount > 0) &&
            manifest.includesHandwritingModel == (counts.handwritingCount > 0)
        return if (flagsMatch) null else "Backup manifest workspace flags do not match archive contents"
    }

    private fun parseExpectedEntrySet(manifest: BackupManifest): Set<String>? {
        if (manifest.expectedEntries.isEmpty()) return null
        val expectedSet = HashSet<String>(manifest.expectedEntries.size)
        for (rawExpected in manifest.expectedEntries) {
            val normalized = sanitizeArchiveEntryPath(rawExpected) ?: return null
            if (normalized != rawExpected || normalized == MANIFEST_ENTRY) return null
            if (!expectedSet.add(normalized)) return null
        }
        return expectedSet.takeIf { SETTINGS_ENTRY in it }
    }

    private fun validateExportBounds(
        workspaceEntries: List<Pair<String, File>>,
        settingsBytes: Int,
        manifestBytes: Int,
        limits: BackupArchiveLimits
    ) {
        val totalEntries = 2 + workspaceEntries.size
        if (totalEntries > limits.maxFiles) {
            throw IllegalStateException("Backup exceeds max entry limit (${limits.maxFiles})")
        }
        if (settingsBytes.toLong() > limits.maxJsonEntryBytes || manifestBytes.toLong() > limits.maxJsonEntryBytes) {
            throw IllegalStateException("Backup metadata exceeds max JSON entry size")
        }
        var totalBytes = settingsBytes.toLong() + manifestBytes.toLong()
        for ((entryName, file) in workspaceEntries) {
            check(sanitizeArchiveEntryPath(entryName) != null) { "Unsupported export path: $entryName" }
            val len = file.length()
            if (len > limits.maxSingleFileBytes) {
                throw IllegalStateException("Backup entry exceeds max single-file size: $entryName")
            }
            totalBytes += len
            if (totalBytes > limits.maxTotalBytes) {
                throw IllegalStateException("Backup exceeds max total size limit")
            }
        }
    }

    private fun writeExportZip(
        output: OutputStream,
        settingsBytes: ByteArray,
        manifestBytes: ByteArray,
        workspaceEntries: List<Pair<String, File>>,
        limits: BackupArchiveLimits
    ) {
        val exportState = ExportStreamState(
            buffer = ByteArray(BUFFER_BYTES),
            totalBytes = settingsBytes.size.toLong()
        )
        ZipOutputStream(output).use { zip ->
            writeBytesEntry(zip, SETTINGS_ENTRY, settingsBytes)
            for ((entryName, file) in workspaceEntries) {
                writeFileEntry(zip, entryName, file, exportState, limits)
            }
            exportState.totalBytes += manifestBytes.size
            check(exportState.totalBytes <= limits.maxTotalBytes) {
                "Backup exceeds max total size limit"
            }
            // Write manifest.json LAST with full expectedEntries so mid-archive truncation is
            // always detectable even across valid complete ZIP entry boundaries.
            writeBytesEntry(zip, MANIFEST_ENTRY, manifestBytes)
            zip.finish()
        }
    }

    private fun collectExportFiles(root: File?, skipRimeTransient: Boolean): List<Pair<String, File>> {
        if (root == null || !root.isDirectory || Files.isSymbolicLink(root.toPath())) return emptyList()
        val collected = mutableListOf<Pair<String, File>>()
        val walker = root.walkTopDown().onEnter { dir ->
            dir == root || !Files.isSymbolicLink(dir.toPath())
        }
        for (item in walker) {
            if (item == root || !item.isFile || Files.isSymbolicLink(item.toPath())) continue
            val rel = item.relativeTo(root).invariantSeparatorsPath
            if (shouldSkipOnExport(rel, skipRimeTransient)) continue
            collected += rel to item
        }
        return collected.sortedBy { it.first }
    }

    private fun shouldSkipOnExport(relPath: String, skipRimeTransient: Boolean): Boolean {
        if (!hasSafeRawCharacters(relPath)) return true
        val segments = relPath.split('/')
        if (!hasSafePathSegments(segments)) return true
        val firstLower = segments.firstOrNull()?.lowercase() ?: return true
        if (skipRimeTransient && firstLower in SKIPPED_RIME_TOP_NAMES) return true
        if (segments.any { it in IGNORED_DIR_SEGMENTS }) return true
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

    private fun writeBytesEntry(zip: ZipOutputStream, entryName: String, content: ByteArray) {
        zip.putNextEntry(ZipEntry(entryName))
        zip.write(content)
        zip.closeEntry()
    }

    private fun writeFileEntry(
        zip: ZipOutputStream,
        entryName: String,
        file: File,
        exportState: ExportStreamState,
        limits: BackupArchiveLimits
    ) {
        val ext = file.extension.lowercase()
        val entry = ZipEntry(entryName)
        if (ext in STORED_EXTENSIONS) {
            entry.method = ZipEntry.STORED
            val (size, crc) = computeSizeAndCrc(file, exportState, entryName, limits)
            entry.size = size
            entry.compressedSize = size
            entry.crc = crc
        }
        zip.putNextEntry(entry)
        var entryBytes = 0L
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(exportState.buffer)
                if (n < 0) break
                entryBytes += n
                exportState.totalBytes += n
                check(entryBytes <= limits.maxSingleFileBytes) {
                    "Backup entry exceeds max single-file size: $entryName"
                }
                check(exportState.totalBytes <= limits.maxTotalBytes) {
                    "Backup exceeds max total size limit"
                }
                zip.write(exportState.buffer, 0, n)
            }
        }
        zip.closeEntry()
    }

    private fun computeSizeAndCrc(
        file: File,
        exportState: ExportStreamState,
        entryName: String,
        limits: BackupArchiveLimits
    ): Pair<Long, Long> {
        val crc = CRC32()
        var size = 0L
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(exportState.buffer)
                if (n < 0) break
                size += n
                check(size <= limits.maxSingleFileBytes) {
                    "Backup entry exceeds max single-file size: $entryName"
                }
                check(exportState.totalBytes + size <= limits.maxTotalBytes) {
                    "Backup exceeds max total size limit"
                }
                crc.update(exportState.buffer, 0, n)
            }
        }
        return size to crc.value
    }

    private fun readJsonEntry(zip: ZipInputStream, state: ExtractState, buffer: ByteArray): String? {
        val out = ByteArrayOutputStream()
        var entryBytes = 0L
        while (true) {
            val remainingJson = (state.limits.maxJsonEntryBytes - entryBytes + 1L).coerceAtLeast(1L)
            val remainingTotal = (state.limits.maxTotalBytes - state.counts.totalBytes + 1L).coerceAtLeast(1L)
            val maxRead = minOf(buffer.size.toLong(), remainingJson, remainingTotal).toInt()
            val n = zip.read(buffer, 0, maxRead)
            if (n < 0) break
            entryBytes += n
            state.counts.totalBytes += n
            if (entryBytes > state.limits.maxJsonEntryBytes || state.counts.totalBytes > state.limits.maxTotalBytes) {
                return null
            }
            out.write(buffer, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun copyBoundedStream(zip: ZipInputStream, target: File, state: ExtractState, buffer: ByteArray): String? {
        val parent = target.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw IOException("Failed to create parent directory for ${target.name}")
        }
        var entryBytes = 0L
        target.outputStream().use { out ->
            while (true) {
                val remainingSingle = (state.limits.maxSingleFileBytes - entryBytes + 1L).coerceAtLeast(1L)
                val remainingTotal = (state.limits.maxTotalBytes - state.counts.totalBytes + 1L).coerceAtLeast(1L)
                val maxRead = minOf(buffer.size.toLong(), remainingSingle, remainingTotal).toInt()
                val n = zip.read(buffer, 0, maxRead)
                if (n < 0) break
                entryBytes += n
                state.counts.totalBytes += n
                if (entryBytes > state.limits.maxSingleFileBytes) {
                    return "Entry exceeds max single-file size: ${target.name}"
                }
                if (state.counts.totalBytes > state.limits.maxTotalBytes) {
                    return "Backup archive exceeds total extracted size limit"
                }
                out.write(buffer, 0, n)
            }
        }
        return null
    }

    private class ExportStreamState(
        val buffer: ByteArray,
        var totalBytes: Long = 0L
    )

    private class ExtractState(
        val limits: BackupArchiveLimits,
        var manifestJson: String? = null,
        var settingsJson: String? = null,
        val extractedPaths: MutableSet<String> = HashSet(),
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
