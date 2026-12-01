// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.rime

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files

/**
 * Native error codes returned by `JniRimeNativeBridge.nativeImportUserDict`.
 * Values `>= 0` indicate the exact number of entries imported by `librime`.
 */
internal object RimeUserDictImportCodes {
    const val ERR_INVALID_ARGS: Int = -1
    const val ERR_NOT_INITIALIZED: Int = -2
    const val ERR_ACTIVE_SESSIONS: Int = -3
    const val ERR_FILE_NOT_READABLE: Int = -4
    const val ERR_API_UNAVAILABLE: Int = -5
    const val ERR_NATIVE_FAILED: Int = -6
}

/**
 * Single entry formatted for standard Rime user-dictionary text import (`text\tcode\tweight`).
 *
 * @property text Phrase or word text (non-blank, single line, no tab/control characters).
 * @property code Space-separated Rime input code (for example `"ni hao"`), non-blank, single line.
 * @property weight Non-negative commit weight written as the third TSV column. Defaults to `1` so
 *   `librime`'s `UserDbImporter` records/boosts the phrase.
 */
public data class RimeUserDictEntry(
    public val text: String,
    public val code: String,
    public val weight: Int = 1
)

/**
 * Structured failure reasons returned by [RimeUserDictImportResult.Failure].
 */
public enum class RimeUserDictImportFailureReason {
    INVALID_DICT_NAME,
    INVALID_TEXT_FILE,
    INVALID_ENTRIES,
    ENGINE_CLOSED,
    WORKSPACE_BUSY,
    NOT_INITIALIZED,
    API_UNAVAILABLE,
    IO_ERROR,
    NATIVE_IMPORT_FAILED
}

/**
 * Outcome of importing a Rime user-dictionary text file or entry batch into a `.userdb`.
 */
public sealed interface RimeUserDictImportResult {
    public data class Success(
        public val dictName: String,
        public val importedEntries: Int
    ) : RimeUserDictImportResult

    public data class Failure(
        public val reason: RimeUserDictImportFailureReason,
        public val detail: String
    ) : RimeUserDictImportResult
}

/**
 * Pure-JVM validation and TSV formatting utilities for standard Rime user-dictionary text import
 * (`text\tcode\tweight`).
 */
public object RimeUserDictFormat {
    public const val MAX_DICT_NAME_BYTES: Int = 240
    public const val MAX_TEXT_FILE_BYTES: Long = 64L * 1024L * 1024L
    public const val MAX_ENTRY_COUNT: Int = 200_000

    private val FORBIDDEN_DICT_NAME_CHARS: Set<Char> = setOf(
        '/', '\\', ':', '*', '?', '"', '<', '>', '|'
    )

    /**
     * Validates a bare Rime user-dictionary name (for example, `"duoime_pinyin"` without the
     * `".userdb"` extension). Returns `null` when valid, or a human-readable error message.
     */
    public fun validateDictName(dictName: String): String? {
        if (dictName.isEmpty()) {
            return "User dictionary name must not be empty"
        }
        if (hasLoneUtf16Surrogate(dictName)) {
            return "User dictionary name contains an unpaired UTF-16 surrogate"
        }
        val utf8Bytes = dictName.toByteArray(Charsets.UTF_8)
        if (utf8Bytes.size > MAX_DICT_NAME_BYTES) {
            return "User dictionary name exceeds $MAX_DICT_NAME_BYTES UTF-8 bytes"
        }
        if (dictName.startsWith('.') || dictName.contains("..")) {
            return "User dictionary name must not start with '.' or contain '..'"
        }
        if (hasForbiddenDictNameChar(dictName)) {
            return "User dictionary name contains forbidden path, whitespace, or control characters"
        }
        val lower = dictName.lowercase()
        if (lower.endsWith(".userdb") || lower.endsWith(".userdb.txt")) {
            return "User dictionary name must omit the '.userdb' extension"
        }
        return null
    }

    /**
     * Validates a single [RimeUserDictEntry]. Returns `null` when valid, or an error description.
     */
    public fun validateEntry(entry: RimeUserDictEntry): String? {
        if (entry.text.isBlank()) {
            return "User dictionary entry text must not be blank"
        }
        if (hasLoneUtf16Surrogate(entry.text) || hasTsvControlChar(entry.text)) {
            return "User dictionary entry text contains invalid control, tab, newline, or surrogate characters"
        }
        val trimmedCode = entry.code.trim()
        if (trimmedCode.isEmpty()) {
            return "User dictionary entry code must not be blank"
        }
        if (hasLoneUtf16Surrogate(trimmedCode) || hasTsvControlChar(trimmedCode)) {
            return "User dictionary entry code contains invalid control, tab, newline, or surrogate characters"
        }
        if (entry.weight < 0) {
            return "User dictionary entry weight must be non-negative"
        }
        return null
    }

    /**
     * Formats [entries] into UTF-8 Rime user-dictionary text (`text\tcode\tweight\n`).
     *
     * Automatically prepends `# no comment\n` only if an entry's text starts with `'#'` so
     * `librime`'s `TsvReader` does not skip it as a comment line.
     *
     * @throws IllegalArgumentException if any entry is invalid or limits are exceeded.
     */
    public fun formatEntries(entries: Iterable<RimeUserDictEntry>): String {
        val builder = StringBuilder()
        var count = 0
        var needsNoCommentDirective = false
        val validated = ArrayList<RimeUserDictEntry>()
        for (entry in entries) {
            count++
            require(count <= MAX_ENTRY_COUNT) {
                "User dictionary batch exceeds maximum of $MAX_ENTRY_COUNT entries"
            }
            val err = validateEntry(entry)
            require(err == null) { err ?: "Invalid user dictionary entry" }
            if (entry.text.startsWith('#')) {
                needsNoCommentDirective = true
            }
            validated.add(entry)
        }
        if (validated.isEmpty()) {
            return ""
        }
        if (needsNoCommentDirective) {
            builder.append("# no comment\n")
        }
        for (entry in validated) {
            builder.append(entry.text)
                .append('\t')
                .append(entry.code.trim())
                .append('\t')
                .append(entry.weight)
                .append('\n')
        }
        val formatted = builder.toString()
        require(formatted.toByteArray(Charsets.UTF_8).size.toLong() <= MAX_TEXT_FILE_BYTES) {
            "Formatted user dictionary text exceeds 64 MiB limit"
        }
        return formatted
    }

    /**
     * Normalizes raw Rime user-dictionary text for import: strips any leading UTF-8 BOM
     * (`\uFEFF`), converts `\r\n` / `\r` line endings to `\n`, and rejects embedded NUL bytes,
     * unpaired UTF-16 surrogates, or payloads exceeding [MAX_TEXT_FILE_BYTES].
     *
     * @throws IllegalArgumentException if [rawText] contains NUL/invalid surrogates or exceeds bounds.
     */
    public fun normalizeTextContent(rawText: String): String {
        require(rawText.indexOf('\u0000') < 0) {
            "User dictionary text must not contain NUL characters"
        }
        require(!hasLoneUtf16Surrogate(rawText)) {
            "User dictionary text contains an unpaired UTF-16 surrogate"
        }
        val withoutBom = if (rawText.startsWith('\uFEFF')) rawText.substring(1) else rawText
        val normalized = withoutBom.replace("\r\n", "\n").replace('\r', '\n')
        require(normalized.toByteArray(Charsets.UTF_8).size.toLong() <= MAX_TEXT_FILE_BYTES) {
            "User dictionary text exceeds 64 MiB limit"
        }
        return normalized
    }

    private fun hasForbiddenDictNameChar(value: String): Boolean {
        for (ch in value) {
            val code = ch.code
            if (code < ASCII_LIMIT && (code <= ASCII_SPACE || code == ASCII_DEL || ch in FORBIDDEN_DICT_NAME_CHARS)) {
                return true
            }
        }
        return false
    }

    private fun hasTsvControlChar(value: String): Boolean {
        for (ch in value) {
            val code = ch.code
            if (code < ASCII_SPACE || code == ASCII_DEL) {
                return true
            }
        }
        return false
    }
}

private const val ASCII_SPACE: Int = 0x20
private const val ASCII_DEL: Int = 0x7F
private const val ASCII_LIMIT: Int = 0x80
private const val UTF8_BOM_0: Byte = 0xEF.toByte()
private const val UTF8_BOM_1: Byte = 0xBB.toByte()
private const val UTF8_BOM_2: Byte = 0xBF.toByte()
private const val UTF8_BOM_LENGTH: Int = 3

internal fun hasLoneUtf16Surrogate(value: String): Boolean {
    var i = 0
    while (i < value.length) {
        val ch = value[i]
        if (ch.isHighSurrogate()) {
            if (i + 1 >= value.length || !value[i + 1].isLowSurrogate()) {
                return true
            }
            i += 2
        } else if (ch.isLowSurrogate()) {
            return true
        } else {
            i += 1
        }
    }
    return false
}

internal fun validateImportTextFile(textFile: File): String? {
    val path = textFile.absolutePath
    if (path.isEmpty() || hasLoneUtf16Surrogate(path) || hasPathControlChar(path)) {
        return "User dictionary text file path is invalid"
    }
    if (!textFile.exists() || !textFile.isFile) {
        return "User dictionary text file does not exist or is not a regular file"
    }
    if (!textFile.canRead()) {
        return "User dictionary text file is not readable"
    }
    if (textFile.length() > RimeUserDictFormat.MAX_TEXT_FILE_BYTES) {
        return "User dictionary text file exceeds 64 MiB limit"
    }
    return null
}

private fun hasPathControlChar(path: String): Boolean {
    for (ch in path) {
        val code = ch.code
        if (code < ASCII_SPACE || code == ASCII_DEL) {
            return true
        }
    }
    return false
}

internal fun mapNativeImportCode(dictName: String, nativeResult: Int): RimeUserDictImportResult = when {
    nativeResult >= 0 -> RimeUserDictImportResult.Success(dictName = dictName, importedEntries = nativeResult)
    nativeResult == RimeUserDictImportCodes.ERR_INVALID_ARGS -> RimeUserDictImportResult.Failure(
        RimeUserDictImportFailureReason.INVALID_DICT_NAME,
        "Native Rime rejected user dictionary name or file path"
    )
    nativeResult == RimeUserDictImportCodes.ERR_NOT_INITIALIZED -> RimeUserDictImportResult.Failure(
        RimeUserDictImportFailureReason.NOT_INITIALIZED,
        "Native Rime runtime is not initialized"
    )
    nativeResult == RimeUserDictImportCodes.ERR_ACTIVE_SESSIONS -> RimeUserDictImportResult.Failure(
        RimeUserDictImportFailureReason.WORKSPACE_BUSY,
        "Cannot import user dictionary while another Rime session is active"
    )
    nativeResult == RimeUserDictImportCodes.ERR_FILE_NOT_READABLE -> RimeUserDictImportResult.Failure(
        RimeUserDictImportFailureReason.INVALID_TEXT_FILE,
        "Native Rime could not open user dictionary text file for reading"
    )
    nativeResult == RimeUserDictImportCodes.ERR_API_UNAVAILABLE -> RimeUserDictImportResult.Failure(
        RimeUserDictImportFailureReason.API_UNAVAILABLE,
        "librime levers import_user_dict API is unavailable"
    )
    else -> RimeUserDictImportResult.Failure(
        RimeUserDictImportFailureReason.NATIVE_IMPORT_FAILED,
        "librime import_user_dict failed (code=$nativeResult)"
    )
}

internal fun <T> withNormalizedImportFile(workspacePaths: RimeWorkspacePaths, sourceFile: File, block: (File) -> T): T {
    if (!startsWithUtf8Bom(sourceFile)) {
        return block(sourceFile)
    }
    val tempFile = createPrivateUserDictTempFile(workspacePaths)
    return try {
        copyWithoutUtf8Bom(sourceFile, tempFile)
        block(tempFile)
    } finally {
        runCatching { Files.deleteIfExists(tempFile.toPath()) }
    }
}

internal fun <T> withTempUserDictFile(workspacePaths: RimeWorkspacePaths, utf8Text: String, block: (File) -> T): T {
    val tempFile = createPrivateUserDictTempFile(workspacePaths)
    return try {
        tempFile.writeText(utf8Text, Charsets.UTF_8)
        block(tempFile)
    } finally {
        runCatching { Files.deleteIfExists(tempFile.toPath()) }
    }
}

internal fun formatUserDictEntriesSafely(entries: Iterable<RimeUserDictEntry>): Pair<String?, String?> = try {
    RimeUserDictFormat.formatEntries(entries) to null
} catch (err: IllegalArgumentException) {
    null to (err.message ?: "Invalid user dictionary entries")
}

internal fun normalizeUserDictTextSafely(rawText: String): Pair<String?, String?> = try {
    RimeUserDictFormat.normalizeTextContent(rawText) to null
} catch (err: IllegalArgumentException) {
    null to (err.message ?: "Invalid user dictionary text")
}

private fun createPrivateUserDictTempFile(workspacePaths: RimeWorkspacePaths): File {
    val parent = workspacePaths.userDir.parentFile ?: workspacePaths.userDir
    if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
        throw IOException("Failed to create private temp directory for user dictionary import")
    }
    return File.createTempFile(".user_dict_import_", ".txt", parent)
}

private fun startsWithUtf8Bom(file: File): Boolean {
    if (file.length() < 3L) return false
    val header = ByteArray(3)
    val read = file.inputStream().use { it.read(header) }
    return read == 3 && header[0] == UTF8_BOM_0 && header[1] == UTF8_BOM_1 && header[2] == UTF8_BOM_2
}

internal fun importEngineUserDictFile(
    engine: RimeInputEngine,
    dictName: String,
    textFile: File
): RimeUserDictImportResult {
    val nameError = RimeUserDictFormat.validateDictName(dictName)
    if (nameError != null) {
        return RimeUserDictImportResult.Failure(RimeUserDictImportFailureReason.INVALID_DICT_NAME, nameError)
    }
    val fileError = validateImportTextFile(textFile)
    if (fileError != null) {
        return RimeUserDictImportResult.Failure(RimeUserDictImportFailureReason.INVALID_TEXT_FILE, fileError)
    }
    return executeEngineUserDictImport(engine, dictName, textFile)
}

internal fun importEngineUserDictText(
    engine: RimeInputEngine,
    dictName: String,
    text: String
): RimeUserDictImportResult {
    val nameError = RimeUserDictFormat.validateDictName(dictName)
    if (nameError != null) {
        return RimeUserDictImportResult.Failure(RimeUserDictImportFailureReason.INVALID_DICT_NAME, nameError)
    }
    val (normalized, textError) = normalizeUserDictTextSafely(text)
    if (textError != null) {
        return RimeUserDictImportResult.Failure(RimeUserDictImportFailureReason.INVALID_ENTRIES, textError)
    }
    return importEngineFormattedText(engine, dictName, normalized!!)
}

internal fun importEngineUserDictEntries(
    engine: RimeInputEngine,
    dictName: String,
    entries: Iterable<RimeUserDictEntry>
): RimeUserDictImportResult {
    val nameError = RimeUserDictFormat.validateDictName(dictName)
    if (nameError != null) {
        return RimeUserDictImportResult.Failure(RimeUserDictImportFailureReason.INVALID_DICT_NAME, nameError)
    }
    val (formatted, entryError) = formatUserDictEntriesSafely(entries)
    if (entryError != null) {
        return RimeUserDictImportResult.Failure(RimeUserDictImportFailureReason.INVALID_ENTRIES, entryError)
    }
    return importEngineFormattedText(engine, dictName, formatted!!)
}

private fun importEngineFormattedText(
    engine: RimeInputEngine,
    dictName: String,
    utf8Text: String
): RimeUserDictImportResult {
    if (utf8Text.isEmpty()) {
        return if (engine.isSessionOpenLocked()) {
            RimeUserDictImportResult.Success(dictName = dictName, importedEntries = 0)
        } else {
            RimeUserDictImportResult.Failure(
                RimeUserDictImportFailureReason.ENGINE_CLOSED,
                "Cannot import user dictionary on closed RimeInputEngine"
            )
        }
    }
    return try {
        withTempUserDictFile(engine.workspacePaths, utf8Text) { tempFile ->
            executeEngineUserDictImport(engine, dictName, tempFile)
        }
    } catch (err: IOException) {
        RimeUserDictImportResult.Failure(
            RimeUserDictImportFailureReason.IO_ERROR,
            err.message ?: "Failed writing temporary user dictionary file"
        )
    }
}

private fun executeEngineUserDictImport(
    engine: RimeInputEngine,
    dictName: String,
    textFile: File
): RimeUserDictImportResult {
    if (!engine.isSessionOpenLocked()) {
        return RimeUserDictImportResult.Failure(
            RimeUserDictImportFailureReason.ENGINE_CLOSED,
            "Cannot import user dictionary on closed RimeInputEngine"
        )
    }
    return try {
        engine.runDetachedSession("Cannot import user dictionary on closed RimeInputEngine") { txPaths, nativeBridge ->
            try {
                withNormalizedImportFile(txPaths, textFile) { importFile ->
                    mapNativeImportCode(dictName, nativeBridge.importUserDict(dictName, importFile.absolutePath))
                }
            } catch (err: IOException) {
                RimeUserDictImportResult.Failure(
                    RimeUserDictImportFailureReason.IO_ERROR,
                    err.message ?: "Failed reading user dictionary text file"
                )
            }
        }
    } catch (err: IllegalStateException) {
        if (err.message == "Cannot import user dictionary on closed RimeInputEngine") {
            RimeUserDictImportResult.Failure(
                RimeUserDictImportFailureReason.ENGINE_CLOSED,
                err.message.orEmpty()
            )
        } else {
            throw err
        }
    }
}

private fun copyWithoutUtf8Bom(source: File, target: File) {
    source.inputStream().use { input ->
        skipLeadingBytes(input, UTF8_BOM_LENGTH)
        target.outputStream().use { output ->
            input.copyTo(output)
        }
    }
}

private fun skipLeadingBytes(input: InputStream, count: Int) {
    repeat(count) {
        if (input.read() < 0) return
    }
}
