// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.protocol

import dev.duoime.core.DuoImeCoreInfo
import dev.duoime.core.model.CandidatePaging
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.LangKeyPlacement
import dev.duoime.core.model.Language
import dev.duoime.core.model.SymbolTabId
import dev.duoime.core.util.countCodePoints
import dev.duoime.core.util.decodeBase64Strict
import dev.duoime.core.util.utf16OffsetByCodePoints
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Explicit sandboxed action types permitted for host-declared extension toolbar keys.
 * Extension payloads can never invoke clipboard, filesystem, or network operations.
 */
public enum class ExtensionActionType {
    SEND_TEXT,
    SEND_KEY,
    HOST_COMMAND,
    MODIFIER
}

/**
 * Validated host-declared custom toolbar or accessory button.
 */
public data class ExtensionToolbarButton(
    val id: String,
    val label: String,
    val actionType: ExtensionActionType,
    val value: String = "",
    val repeatable: Boolean = false,
    val longPressActionType: ExtensionActionType? = null,
    val longPressValue: String = "",
    val longPressSubmit: Boolean = false,
    val longPressLabel: String = ""
) {
    public val hasLongPressAction: Boolean
        get() = actionType != ExtensionActionType.MODIFIER &&
            !repeatable &&
            (longPressActionType != null || (actionType == ExtensionActionType.SEND_TEXT && longPressSubmit))

    /**
     * Resolves a concise corner badge for compound / long-press buttons:
     * explicit [longPressLabel] > semantic fallback (`⇧` for `shift+*`, `^` for `ctrl+*`,
     * `⌥` for `alt+*`, `↵` for `longPressSubmit`) > `·` when another long-press action is wired.
     */
    public fun resolveLongPressBadge(): String? {
        if (!hasLongPressAction) return null
        if (longPressLabel.isNotBlank()) return longPressLabel
        if (longPressActionType == ExtensionActionType.SEND_KEY) {
            val spec = longPressValue.trim().lowercase()
            return when {
                spec.startsWith("shift+") -> "⇧"
                spec.startsWith("ctrl+") -> "^"
                spec.startsWith("alt+") -> "⌥"
                else -> "·"
            }
        }
        if (actionType == ExtensionActionType.SEND_TEXT && longPressSubmit) return "↵"
        return "·"
    }
}

/**
 * Optional sandboxed visual theme hint supplied by a host application via `dev.duoime.ext.v1`
 * under `"theme"`. All fields are optional and soft-validated so unrecognized values fall back
 * cleanly without invalidating the rest of [ExtensionConfig].
 */
public data class ExtensionThemeHint(
    val preset: String? = null,
    val skinId: String? = null,
    val accentColorArgb: Long? = null,
    val backgroundColorArgb: Long? = null,
    val surfaceColorArgb: Long? = null
)

/**
 * Sandboxed configuration parsed from `EditorInfo.extras["dev.duoime.ext.v1"]` or, as a fallback
 * when `EditorInfo.extras` is unavailable, from `EditorInfo.privateImeOptions`.
 *
 * Additive v1 fields (`fieldKind`, `initialLanguage`, `defaultSymbolTab`, `langKeyPlacement`,
 * `candidatePaging`, `noLearning`, `allowVoice`, `gamepadPassthrough`, `accessoryButtons`, `theme`)
 * fall back per-field when unrecognized or wrong-typed, while unknown top-level keys are ignored
 * and unsupported `"version"` values fail closed to `null`.
 */
public data class ExtensionConfig(
    val schemaVersion: Int = SUPPORTED_SCHEMA_VERSION,
    val hostName: String? = null,
    val toolbarButtons: List<ExtensionToolbarButton> = emptyList(),
    val preferInline: Boolean = false,
    val acceptImageMimes: List<String> = emptyList(),
    val fieldKind: FieldKind? = null,
    val initialLanguage: Language? = null,
    val defaultSymbolTab: SymbolTabId? = null,
    val langKeyPlacement: LangKeyPlacement? = null,
    val candidatePaging: CandidatePaging? = null,
    val noLearning: Boolean? = null,
    val allowVoice: Boolean? = null,
    val gamepadPassthrough: Boolean? = null,
    val accessoryButtons: List<ExtensionToolbarButton> = emptyList(),
    val theme: ExtensionThemeHint? = null
) {
    public companion object {
        public const val SUPPORTED_SCHEMA_VERSION: Int = 1
    }
}

/**
 * Boundary parser and sanitizer for untrusted host JSON in `dev.duoime.ext.v1`.
 *
 * Uses strict JSON DOM type inspection on core protocol fields (`version`, `preferInline`,
 * `hostName`, `toolbarButtons`, `acceptImageMimes`) so unsupported versions or wrong-typed core
 * fields fail closed to `null`. Unknown keys are ignored, and invalid values on additive optional
 * v1 fields (`fieldKind`, `initialLanguage`, `defaultSymbolTab`, `langKeyPlacement`,
 * `candidatePaging`, `noLearning`, `allowVoice`, `gamepadPassthrough`, `accessoryButtons`) fall
 * back per-field without discarding the rest of the valid configuration.
 */
public object ExtensionConfigParser {
    public const val MAX_RAW_JSON_BYTES: Int = 8_192
    public const val MAX_PRIVATE_IME_OPTIONS_BYTES: Int = 32_768
    public const val MAX_TOOLBAR_BUTTONS: Int = 12
    public const val MAX_ACCESSORY_BUTTONS: Int = 24
    public val ALLOWED_MODIFIER_VALUES: Set<String> = setOf("ctrl", "alt", "shift", "meta")
    public const val MAX_ID_LENGTH: Int = 48
    public const val MAX_LABEL_LENGTH: Int = 16
    public const val MAX_LONG_PRESS_LABEL_LENGTH: Int = 8
    public const val MAX_VALUE_LENGTH: Int = 64
    public const val MAX_HOST_NAME_LENGTH: Int = 48
    public const val MAX_IMAGE_MIMES: Int = 8

    private const val PRIVATE_IME_OPTION_PREFIX: String = "${DuoImeCoreInfo.EXTENSION_SCHEMA_KEY}="
    private const val BASE64_VALUE_PREFIX: String = "base64:"

    private val safeIdRegex = Regex("""^[A-Za-z0-9._-]{1,48}$""")
    private val safeSkinIdRegex = Regex("""^[a-z0-9_-]{1,32}$""")
    private val hexColorRegex = Regex("""^#([0-9a-fA-F]{6}|[0-9a-fA-F]{8})$""")
    private val imageMimeRegex = Regex("""^image/[a-z0-9.+-]{1,48}$""")
    private val controlCharRegex = Regex("""[\p{Cc}\p{Cf}]""")
    private val base64TokenRegex = Regex("""^[A-Za-z0-9+/_-]+={0,2}$""")

    private val json = Json {
        isLenient = false
    }

    /**
     * Parses [rawExtrasJson] when present (failing closed if non-blank and invalid), falling back
     * to `dev.duoime.ext.v1=...` inside [privateImeOptions] when [rawExtrasJson] is null or blank.
     */
    public fun parseWithFallback(rawExtrasJson: String?, privateImeOptions: String?): ExtensionConfig? =
        if (!rawExtrasJson.isNullOrBlank()) {
            parse(rawExtrasJson)
        } else {
            parseFromPrivateImeOptions(privateImeOptions)
        }

    /**
     * Extracts and parses a `dev.duoime.ext.v1=<payload>` entry from `EditorInfo.privateImeOptions`.
     *
     * Supports raw inline JSON (`dev.duoime.ext.v1={...}`), RFC 3986 percent-encoded JSON
     * (`dev.duoime.ext.v1=%7B...%7D`), and standard/URL-safe Base64 JSON (with optional `base64:`
     * prefix). Returns `null` without throwing for missing, malformed, or oversized entries.
     */
    public fun parseFromPrivateImeOptions(privateImeOptions: String?): ExtensionConfig? =
        parse(extractJsonFromPrivateImeOptions(privateImeOptions))

    /**
     * Extracts the decoded JSON object string for `dev.duoime.ext.v1=...` from
     * [privateImeOptions], or `null` if absent, malformed, or exceeding size limits.
     */
    public fun extractJsonFromPrivateImeOptions(privateImeOptions: String?): String? {
        if (privateImeOptions.isNullOrBlank()) return null
        if (privateImeOptions.encodeToByteArray().size > MAX_PRIVATE_IME_OPTIONS_BYTES) return null

        var idx = 0
        val length = privateImeOptions.length
        while (idx < length) {
            idx = skipWhitespace(privateImeOptions, idx)
            if (idx >= length) return null
            if (privateImeOptions.startsWith(PRIVATE_IME_OPTION_PREFIX, startIndex = idx)) {
                return decodePrivateImeOptionValue(
                    source = privateImeOptions,
                    valueStart = idx + PRIVATE_IME_OPTION_PREFIX.length
                )
            }
            val nextComma = privateImeOptions.indexOf(',', startIndex = idx)
            if (nextComma < 0) return null
            idx = nextComma + 1
        }
        return null
    }

    /**
     * Parses and sanitizes [rawJson]. Returns `null` for null, blank, oversized,
     * malformed, wrong-typed core fields, or unsupported-version payloads without throwing.
     */
    public fun parse(rawJson: String?): ExtensionConfig? {
        if (rawJson.isNullOrBlank()) return null
        if (rawJson.encodeToByteArray().size > MAX_RAW_JSON_BYTES) return null

        val root = runCatching { json.parseToJsonElement(rawJson) }.getOrNull() as? JsonObject
            ?: return null

        val version = parseOptionalStrictInt(root["version"], ExtensionConfig.SUPPORTED_SCHEMA_VERSION)
            ?: return null
        if (version != ExtensionConfig.SUPPORTED_SCHEMA_VERSION) return null

        val preferInline = parseOptionalStrictBoolean(root["preferInline"], default = false)
            ?: return null

        val rawHost = parseOptionalStrictString(root["hostName"]) ?: return null
        val sanitizedHost = rawHost.value
            ?.let { sanitizePlainText(it, MAX_HOST_NAME_LENGTH) }
            ?.takeIf { it.isNotEmpty() }

        val buttonsArray = parseOptionalJsonArray(root["toolbarButtons"]) ?: return null
        val mimesArray = parseOptionalJsonArray(root["acceptImageMimes"]) ?: return null
        val accessoryArray = (root["accessoryButtons"] as? JsonArray) ?: JsonArray(emptyList())

        return ExtensionConfig(
            schemaVersion = version,
            hostName = sanitizedHost,
            toolbarButtons = sanitizeButtons(buttonsArray, MAX_TOOLBAR_BUTTONS),
            preferInline = preferInline,
            acceptImageMimes = sanitizeImageMimes(mimesArray),
            fieldKind = parseSoftFieldKind(root["fieldKind"]),
            initialLanguage = parseSoftLanguage(root["initialLanguage"]),
            defaultSymbolTab = parseSoftSymbolTab(root["defaultSymbolTab"]),
            langKeyPlacement = parseSoftLangKeyPlacement(root["langKeyPlacement"]),
            candidatePaging = parseSoftCandidatePaging(root["candidatePaging"]),
            noLearning = parseSoftBoolean(root["noLearning"]),
            allowVoice = parseSoftBoolean(root["allowVoice"]),
            gamepadPassthrough = parseSoftBoolean(root["gamepadPassthrough"]),
            accessoryButtons = sanitizeButtons(accessoryArray, MAX_ACCESSORY_BUTTONS),
            theme = parseSoftThemeHint(root["theme"])
        )
    }

    private data class OptionalString(val value: String?)

    private fun parseOptionalStrictInt(element: JsonElement?, default: Int): Int? = when (element) {
        null, JsonNull -> default
        is JsonPrimitive -> if (!element.isString) element.intOrNull else null
        else -> null
    }

    private fun parseOptionalStrictBoolean(element: JsonElement?, default: Boolean): Boolean? = when (element) {
        null, JsonNull -> default
        is JsonPrimitive -> if (!element.isString) element.booleanOrNull else null
        else -> null
    }

    private fun parseOptionalStrictString(element: JsonElement?): OptionalString? = when (element) {
        null, JsonNull -> OptionalString(null)
        is JsonPrimitive -> if (element.isString) OptionalString(element.content) else null
        else -> null
    }

    private fun parseOptionalJsonArray(element: JsonElement?): JsonArray? = when (element) {
        null, JsonNull -> JsonArray(emptyList())
        is JsonArray -> element
        else -> null
    }

    private fun parseSoftString(element: JsonElement?): String? =
        (element as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.lowercase()

    private fun parseSoftBoolean(element: JsonElement?): Boolean? =
        (element as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

    private fun parseSoftFieldKind(element: JsonElement?): FieldKind? = when (parseSoftString(element)) {
        "text" -> FieldKind.TEXT
        "number" -> FieldKind.NUMBER
        "decimal" -> FieldKind.DECIMAL
        "signed_number" -> FieldKind.SIGNED_NUMBER
        "phone" -> FieldKind.PHONE
        "datetime" -> FieldKind.DATETIME
        "password" -> FieldKind.PASSWORD
        "uri", "url" -> FieldKind.URI
        "email" -> FieldKind.EMAIL
        "terminal" -> FieldKind.TERMINAL
        else -> null
    }

    private fun parseSoftLanguage(element: JsonElement?): Language? = when (parseSoftString(element)) {
        "chinese", "zh", "cn" -> Language.CHINESE
        "english", "en" -> Language.ENGLISH
        else -> null
    }

    private fun parseSoftSymbolTab(element: JsonElement?): SymbolTabId? = when (parseSoftString(element)) {
        "common" -> SymbolTabId.COMMON
        "chinese", "zh", "cn" -> SymbolTabId.CHINESE
        "cli" -> SymbolTabId.CLI
        "english", "en" -> SymbolTabId.ENGLISH
        "pair" -> SymbolTabId.PAIR
        "math_unit" -> SymbolTabId.MATH_UNIT
        "superscript_subscript", "sup_sub", "scripts" -> SymbolTabId.SUPERSCRIPT_SUBSCRIPT
        "sequence" -> SymbolTabId.SEQUENCE
        "arrow_special" -> SymbolTabId.ARROW_SPECIAL
        "greek_phonetic" -> SymbolTabId.GREEK_PHONETIC
        "emoji", "emojis" -> SymbolTabId.EMOJI
        "kaomoji", "emoticon", "emoticons" -> SymbolTabId.KAOMOJI
        else -> null
    }

    private fun parseSoftLangKeyPlacement(element: JsonElement?): LangKeyPlacement? = when (parseSoftString(element)) {
        "grid" -> LangKeyPlacement.GRID
        "host" -> LangKeyPlacement.HOST
        "toolbar" -> LangKeyPlacement.TOOLBAR
        else -> null
    }

    private fun parseSoftCandidatePaging(element: JsonElement?): CandidatePaging? = when (parseSoftString(element)) {
        "scroll" -> CandidatePaging.SCROLL
        "paged" -> CandidatePaging.PAGED
        else -> null
    }

    private fun parseSoftThemeHint(element: JsonElement?): ExtensionThemeHint? {
        val obj = element as? JsonObject ?: return null
        val preset = parseSoftString(obj["preset"])?.takeIf {
            it == "dark" || it == "light" || it == "eink"
        }
        val rawSkin = parseSoftString(obj["skin"]) ?: parseSoftString(obj["skinId"])
        val skinId = rawSkin?.takeIf { safeSkinIdRegex.matches(it) }
        val accent = parseSoftHexArgb(obj["accentColor"])
        val background = parseSoftHexArgb(obj["backgroundColor"])
        val surface = parseSoftHexArgb(obj["surfaceColor"])
        if (preset == null && skinId == null && accent == null && background == null && surface == null) {
            return null
        }
        return ExtensionThemeHint(
            preset = preset,
            skinId = skinId,
            accentColorArgb = accent,
            backgroundColorArgb = background,
            surfaceColorArgb = surface
        )
    }

    private fun parseSoftHexArgb(element: JsonElement?): Long? {
        val raw = (element as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim() ?: return null
        if (!hexColorRegex.matches(raw)) return null
        val hex = raw.substring(1)
        val parsed = hex.toLongOrNull(16) ?: return null
        return if (hex.length == 6) 0xFF000000L or parsed else parsed
    }

    private fun sanitizeButtons(rawButtons: JsonArray, maxButtons: Int): List<ExtensionToolbarButton> {
        val seenIds = LinkedHashSet<String>()
        val result = ArrayList<ExtensionToolbarButton>()
        for (element in rawButtons) {
            if (result.size >= maxButtons) break
            val obj = element as? JsonObject ?: continue
            val button = sanitizeButton(obj) ?: continue
            if (seenIds.add(button.id)) {
                result.add(button)
            }
        }
        return result
    }

    private fun sanitizeButton(obj: JsonObject): ExtensionToolbarButton? {
        val rawId = parseOptionalStrictString(obj["id"])?.value?.trim().orEmpty()
        if (rawId.length > MAX_ID_LENGTH || !safeIdRegex.matches(rawId)) return null

        val rawLabel = parseOptionalStrictString(obj["label"])?.value.orEmpty()
        val label = sanitizePlainText(rawLabel, MAX_LABEL_LENGTH)
        if (label.isEmpty()) return null

        val rawAction = parseOptionalStrictString(obj["action"])?.value.orEmpty()
        val actionType = parseActionType(rawAction) ?: return null

        val rawValue = parseOptionalStrictString(obj["value"]) ?: return null
        val sanitizedValue = sanitizePlainText(rawValue.value.orEmpty(), MAX_VALUE_LENGTH)
        val value = when (actionType) {
            ExtensionActionType.SEND_TEXT -> if (sanitizedValue.isEmpty()) return null else sanitizedValue
            ExtensionActionType.MODIFIER -> {
                val normalized = sanitizedValue.lowercase()
                if (normalized !in ALLOWED_MODIFIER_VALUES) return null
                normalized
            }
            ExtensionActionType.SEND_KEY,
            ExtensionActionType.HOST_COMMAND -> sanitizedValue
        }
        val repeatable = if (actionType == ExtensionActionType.MODIFIER) {
            false
        } else {
            parseSoftBoolean(obj["repeatable"]) ?: false
        }
        val longPress = sanitizeLongPress(obj, actionType, repeatable)

        return ExtensionToolbarButton(
            id = rawId,
            label = label,
            actionType = actionType,
            value = value,
            repeatable = repeatable,
            longPressActionType = longPress.actionType,
            longPressValue = longPress.value,
            longPressSubmit = longPress.submit,
            longPressLabel = longPress.label
        )
    }

    private data class SanitizedLongPress(
        val actionType: ExtensionActionType? = null,
        val value: String = "",
        val submit: Boolean = false,
        val label: String = ""
    )

    private fun sanitizeLongPress(
        obj: JsonObject,
        actionType: ExtensionActionType,
        repeatable: Boolean
    ): SanitizedLongPress {
        if (actionType == ExtensionActionType.MODIFIER || repeatable) {
            return SanitizedLongPress()
        }
        val parsedAction = parseSoftString(obj["longPressAction"])
            ?.let(::parseActionType)
            ?.takeIf { it != ExtensionActionType.MODIFIER }
        val rawValue = (obj["longPressValue"] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            .orEmpty()
        val sanitizedValue = sanitizePlainText(rawValue, MAX_VALUE_LENGTH)
        val effectiveAction = when {
            parsedAction == null -> null
            parsedAction == ExtensionActionType.SEND_TEXT && sanitizedValue.isEmpty() -> null
            else -> parsedAction
        }
        val effectiveValue = if (effectiveAction != null) sanitizedValue else ""
        val submit = if (actionType == ExtensionActionType.SEND_TEXT) {
            parseSoftBoolean(obj["longPressSubmit"]) ?: false
        } else {
            false
        }
        val rawLongPressLabel = (obj["longPressLabel"] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            .orEmpty()
        val effectiveLabel = if (effectiveAction != null || submit) {
            sanitizePlainText(rawLongPressLabel, MAX_LONG_PRESS_LABEL_LENGTH)
        } else {
            ""
        }
        return SanitizedLongPress(
            actionType = effectiveAction,
            value = effectiveValue,
            submit = submit,
            label = effectiveLabel
        )
    }

    private fun parseActionType(rawAction: String): ExtensionActionType? = when (rawAction.trim().lowercase()) {
        "send_text" -> ExtensionActionType.SEND_TEXT
        "send_key" -> ExtensionActionType.SEND_KEY
        "host_command" -> ExtensionActionType.HOST_COMMAND
        "modifier" -> ExtensionActionType.MODIFIER
        else -> null
    }

    private fun sanitizeImageMimes(rawMimes: JsonArray): List<String> = rawMimes
        .asSequence()
        .mapNotNull { elem -> (elem as? JsonPrimitive)?.takeIf { it.isString }?.content }
        .map { it.trim().lowercase() }
        .filter { imageMimeRegex.matches(it) }
        .distinct()
        .take(MAX_IMAGE_MIMES)
        .toList()

    /**
     * Strips control and format characters (including `\p{Cf}` bidi-override characters to prevent
     * label spoofing) and truncates by Unicode code points so supplementary-plane characters
     * (e.g. emoji surrogate pairs) are never split into lone surrogates.
     */
    private fun sanitizePlainText(raw: String, maxCodePoints: Int): String {
        val cleaned = controlCharRegex.replace(raw, "").trim()
        if (countCodePoints(cleaned) <= maxCodePoints) {
            return cleaned
        }
        val endIndex = utf16OffsetByCodePoints(cleaned, 0, maxCodePoints)
        return cleaned.substring(0, endIndex)
    }

    private fun skipWhitespace(source: String, startIndex: Int): Int {
        var idx = startIndex
        while (idx < source.length && source[idx].isWhitespace()) {
            idx++
        }
        return idx
    }

    private fun decodePrivateImeOptionValue(source: String, valueStart: Int): String? {
        val pos = skipWhitespace(source, valueStart)
        if (pos >= source.length) return null
        if (source[pos] == '{') {
            return scanInlineJsonObjectToken(source, pos)
        }
        val nextComma = source.indexOf(',', startIndex = pos)
        val tokenEnd = if (nextComma >= 0) nextComma else source.length
        val token = source.substring(pos, tokenEnd).trim()
        if (token.isEmpty()) return null
        val decoded = decodeEncodedJsonToken(token) ?: return null
        return decoded.takeIf { it.trimStart().startsWith("{") }
    }

    private fun scanInlineJsonObjectToken(source: String, startIndex: Int): String? {
        var depth = 0
        var inString = false
        var escaped = false
        val scanLimit = minOf(source.length, startIndex + MAX_RAW_JSON_BYTES * 2)
        for (i in startIndex until scanLimit) {
            val ch = source[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> if (--depth == 0) return validateJsonObjectTokenBoundary(source, startIndex, i + 1)
            }
        }
        return null
    }

    private fun validateJsonObjectTokenBoundary(source: String, startIndex: Int, endExclusive: Int): String? {
        val after = skipWhitespace(source, endExclusive)
        if (after < source.length && source[after] != ',') return null
        return source.substring(startIndex, endExclusive)
    }

    private fun decodeEncodedJsonToken(token: String): String? = when {
        token.startsWith("%") -> decodePercentEncodedUtf8(token)
        token.startsWith(BASE64_VALUE_PREFIX, ignoreCase = true) ->
            decodeBase64Utf8(token.substring(BASE64_VALUE_PREFIX.length))
        else -> decodeBase64Utf8(token)
    }

    private class BoundedByteBuffer(initialCapacity: Int, private val maxBytes: Int) {
        var bytes: ByteArray = ByteArray(initialCapacity.coerceIn(16, maxBytes))
            private set
        var size: Int = 0
            private set

        fun append(byteVal: Byte): Boolean {
            if (size >= maxBytes) return false
            if (size == bytes.size) {
                bytes = bytes.copyOf(minOf(bytes.size * 2, maxBytes))
            }
            bytes[size++] = byteVal
            return true
        }

        fun appendAll(source: ByteArray): Boolean {
            for (b in source) {
                if (!append(b)) return false
            }
            return true
        }
    }

    private fun decodePercentEncodedUtf8(raw: String): String? {
        val out = BoundedByteBuffer(initialCapacity = raw.length, maxBytes = MAX_RAW_JSON_BYTES)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            val nextIdx = when {
                ch == '%' -> appendPercentEscape(raw, i, out)
                ch.code < 0x80 -> if (out.append(ch.code.toByte())) i + 1 else -1
                else -> appendUtf8CodePoint(raw, i, out)
            }
            if (nextIdx < 0) return null
            i = nextIdx
        }
        return decodeStrictUtf8(out.bytes, out.size)
    }

    private fun appendPercentEscape(raw: String, index: Int, out: BoundedByteBuffer): Int {
        if (index + 2 >= raw.length) return -1
        val hi = hexDigitValue(raw[index + 1])
        val lo = hexDigitValue(raw[index + 2])
        if (hi < 0 || lo < 0) return -1
        return if (out.append(((hi shl 4) or lo).toByte())) index + 3 else -1
    }

    private fun appendUtf8CodePoint(raw: String, index: Int, out: BoundedByteBuffer): Int {
        val ch = raw[index]
        val isSurrogatePair = ch.isHighSurrogate() && index + 1 < raw.length && raw[index + 1].isLowSurrogate()
        val endIndex = if (isSurrogatePair) index + 2 else index + 1
        val utf8 = raw.substring(index, endIndex).encodeToByteArray()
        return if (out.appendAll(utf8)) endIndex else -1
    }

    private fun hexDigitValue(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> -1
    }

    private fun decodeBase64Utf8(raw: String): String? {
        if (raw.isEmpty() || !base64TokenRegex.matches(raw)) return null
        val bytes = decodeBase64Strict(raw, MAX_RAW_JSON_BYTES) ?: return null
        return decodeStrictUtf8(bytes, bytes.size)
    }

    private fun decodeStrictUtf8(bytes: ByteArray, length: Int): String? = runCatching {
        bytes.decodeToString(startIndex = 0, endIndex = length, throwOnInvalidSequence = true)
    }.getOrNull()
}
