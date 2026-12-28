// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.model

import dev.duoime.core.protocol.ExtensionConfig

/**
 * Platform-independent Enter key action resolved from [EditorContext.imeOptions].
 */
public sealed interface EnterBehavior {
    public data object Newline : EnterBehavior

    public data class EditorAction(val actionId: Int) : EnterBehavior
}

/**
 * Platform-independent snapshot of the focused editor or embedded host context.
 */
public data class EditorContext(
    val packageName: String? = null,
    val inputType: Int = 0,
    val imeOptions: Int = 0,
    val incognito: Boolean = false,
    val isPassword: Boolean = false,
    val extension: ExtensionConfig? = null,
    val fieldKind: FieldKind = FieldKind.TEXT
) {
    /**
     * Resolves whether pressing Enter with no active composition should insert a newline
     * (`KEYCODE_ENTER`) or invoke `performEditorAction(actionId)`.
     *
     * Mirrors Android `EditorInfo` semantics purely on JVM:
     * - If [IME_FLAG_NO_ENTER_ACTION] is set, always insert a newline.
     * - Otherwise mask with [IME_MASK_ACTION]; if [IME_ACTION_UNSPECIFIED] or [IME_ACTION_NONE],
     *   insert a newline; otherwise trigger the masked editor action.
     */
    public fun resolveEnterBehavior(): EnterBehavior {
        if ((imeOptions and IME_FLAG_NO_ENTER_ACTION) != 0) {
            return EnterBehavior.Newline
        }
        val action = imeOptions and IME_MASK_ACTION
        return if (action == IME_ACTION_UNSPECIFIED || action == IME_ACTION_NONE) {
            EnterBehavior.Newline
        } else {
            EnterBehavior.EditorAction(action)
        }
    }

    /**
     * Returns `true` when the focused editor is expected to accept an explicit literal newline:
     * - Password, URI, Email, and numeric/phone/datetime fields always return `false`.
     * - Terminal editors always return `true`.
     * - Multiline flags or [IME_FLAG_NO_ENTER_ACTION] always return `true` (so multi-line chat
     *   fields with `IME_ACTION_SEND` still keep the explicit Newline key enabled alongside Send).
     * - Single-line text fields return `true` only when no explicit editor action is requested.
     */
    @dev.duoime.core.util.PlatformJvmOverloads
    public fun supportsNewline(effectiveKindOverride: FieldKind? = null): Boolean {
        val effectiveKind = mergeFieldKindConstraint(
            platformKind = effectiveKindOverride ?: fieldKind,
            extensionKind = extension?.fieldKind,
            platformIsPassword = isPassword
        )
        val rawClass = inputType and TYPE_MASK_CLASS
        val hasNonTextRawClass = rawClass == TYPE_CLASS_NUMBER ||
            rawClass == TYPE_CLASS_PHONE ||
            rawClass == TYPE_CLASS_DATETIME
        if (isPassword ||
            effectiveKind == FieldKind.PASSWORD ||
            !effectiveKind.allowsNewline() ||
            effectiveKind.isNumericFieldKind() ||
            hasNonTextRawClass
        ) {
            return false
        }
        if (effectiveKind == FieldKind.TERMINAL) {
            return true
        }
        val hasMultiLineFlag = (inputType and (TYPE_TEXT_FLAG_MULTI_LINE or TYPE_TEXT_FLAG_IME_MULTI_LINE)) != 0
        if (hasMultiLineFlag || (imeOptions and IME_FLAG_NO_ENTER_ACTION) != 0) {
            return true
        }
        return resolveEnterBehavior() == EnterBehavior.Newline
    }

    /**
     * Returns `true` when English lexicon suggestions/completions should be suppressed for this
     * editor context:
     * - Password editors ([isPassword], [FieldKind.PASSWORD] on [fieldKind] or [extension], or
     *   any raw `TYPE_*_VARIATION_*PASSWORD` bitmask on [inputType]).
     * - Incognito / no-learning editors ([incognito] or `extension.noLearning == true`).
     * - Android `TYPE_CLASS_TEXT | TYPE_TEXT_FLAG_NO_SUGGESTIONS` editors (such as revealed
     *   "show password" fields in WebView/Flutter/React Native or custom
     *   `PasswordTransformationMethod` fields with `textNoSuggestions`), unless the host
     *   explicitly opted into DuoIME's terminal extension protocol
     *   (`extension.fieldKind == FieldKind.TERMINAL`).
     */
    public fun suppressesEnglishSuggestions(): Boolean {
        val effectiveKind = mergeFieldKindConstraint(
            platformKind = fieldKind,
            extensionKind = extension?.fieldKind,
            platformIsPassword = isPassword
        )
        if (isPassword ||
            incognito ||
            extension?.noLearning == true ||
            effectiveKind == FieldKind.PASSWORD ||
            hasRawPasswordVariation(inputType)
        ) {
            return true
        }
        val isTextNoSuggestions = (inputType and TYPE_MASK_CLASS) == TYPE_CLASS_TEXT &&
            (inputType and TYPE_TEXT_FLAG_NO_SUGGESTIONS) != 0
        return isTextNoSuggestions && extension?.fieldKind != FieldKind.TERMINAL
    }

    public companion object {
        public const val IME_MASK_ACTION: Int = 0x000000ff
        public const val IME_ACTION_UNSPECIFIED: Int = 0x00000000
        public const val IME_ACTION_NONE: Int = 0x00000001
        public const val IME_ACTION_GO: Int = 0x00000002
        public const val IME_ACTION_SEARCH: Int = 0x00000003
        public const val IME_ACTION_SEND: Int = 0x00000004
        public const val IME_ACTION_NEXT: Int = 0x00000005
        public const val IME_ACTION_DONE: Int = 0x00000006
        public const val IME_ACTION_PREVIOUS: Int = 0x00000007
        public const val IME_FLAG_NO_ENTER_ACTION: Int = 0x40000000
        public const val IME_FLAG_NO_EXTRACT_UI: Int = 0x10000000
        public const val IME_FLAG_FORCE_ASCII: Int = Int.MIN_VALUE

        public const val TYPE_MASK_CLASS: Int = 0x0000000f
        public const val TYPE_MASK_VARIATION: Int = 0x00000ff0
        public const val TYPE_CLASS_TEXT: Int = 0x00000001
        public const val TYPE_CLASS_NUMBER: Int = 0x00000002
        public const val TYPE_CLASS_PHONE: Int = 0x00000003
        public const val TYPE_CLASS_DATETIME: Int = 0x00000004
        public const val TYPE_TEXT_VARIATION_PASSWORD: Int = 0x00000080
        public const val TYPE_TEXT_VARIATION_VISIBLE_PASSWORD: Int = 0x00000090
        public const val TYPE_TEXT_VARIATION_WEB_PASSWORD: Int = 0x000000e0
        public const val TYPE_NUMBER_VARIATION_PASSWORD: Int = 0x00000010
        public const val TYPE_TEXT_FLAG_MULTI_LINE: Int = 0x00020000
        public const val TYPE_TEXT_FLAG_IME_MULTI_LINE: Int = 0x00040000
        public const val TYPE_TEXT_FLAG_NO_SUGGESTIONS: Int = 0x00080000
    }
}

private fun hasRawPasswordVariation(inputType: Int): Boolean {
    val variation = inputType and EditorContext.TYPE_MASK_VARIATION
    return when (inputType and EditorContext.TYPE_MASK_CLASS) {
        EditorContext.TYPE_CLASS_TEXT ->
            variation == EditorContext.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == EditorContext.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == EditorContext.TYPE_TEXT_VARIATION_WEB_PASSWORD
        EditorContext.TYPE_CLASS_NUMBER ->
            variation == EditorContext.TYPE_NUMBER_VARIATION_PASSWORD
        else -> false
    }
}

/**
 * Merges a platform-derived [FieldKind] with an optional host-declared [ExtensionConfig.fieldKind]
 * monotonically and fail-closed:
 * - `PASSWORD` always stays `PASSWORD` (and any field may tighten into `PASSWORD`).
 * - Authoritative platform numeric/phone/datetime/terminal fields cannot be weakened by extension hints.
 * - Platform `TEXT` may be specialized by any [extensionKind]; `URI`/`EMAIL` may tighten into
 *   `TERMINAL`, numeric kinds, or `PASSWORD`, but never relax back to `TEXT`.
 */
public fun mergeFieldKindConstraint(
    platformKind: FieldKind,
    extensionKind: FieldKind?,
    platformIsPassword: Boolean = false
): FieldKind {
    if (platformIsPassword || platformKind == FieldKind.PASSWORD || extensionKind == FieldKind.PASSWORD) {
        return FieldKind.PASSWORD
    }
    if (extensionKind == null) return platformKind
    return when (platformKind) {
        FieldKind.TEXT -> extensionKind
        FieldKind.URI, FieldKind.EMAIL -> when {
            extensionKind == FieldKind.TERMINAL || extensionKind.isNumericFieldKind() -> extensionKind
            else -> platformKind
        }
        FieldKind.NUMBER,
        FieldKind.DECIMAL,
        FieldKind.SIGNED_NUMBER,
        FieldKind.PHONE,
        FieldKind.DATETIME,
        FieldKind.TERMINAL,
        FieldKind.PASSWORD -> platformKind
    }
}

/**
 * Converts [EditorContext] into fail-closed [InputConstraints] for the orthogonal navigation state
 * machine. Background learning protections (`PASSWORD`, `incognito`, explicit host `noLearning`)
 * stay fail-closed, while standard text and `TERMINAL` fields allow user-dictionary learning
 * (with `TERMINAL` still defaulting to `Language.ENGLISH` and `SymbolTabId.CLI`).
 */
public fun EditorContext.toInputConstraints(): InputConstraints {
    val ext = extension
    val effectiveKind = mergeFieldKindConstraint(
        platformKind = fieldKind,
        extensionKind = ext?.fieldKind,
        platformIsPassword = isPassword
    )
    val forceAscii = (imeOptions and EditorContext.IME_FLAG_FORCE_ASCII) != 0
    val baseNoLearning = incognito || isPassword || ext?.noLearning == true
    val defaultSymbolTab = if (effectiveKind == FieldKind.TERMINAL) {
        SymbolTabId.CLI
    } else {
        ext?.defaultSymbolTab ?: SymbolTabId.COMMON
    }

    return InputConstraints(
        kind = effectiveKind,
        allowChinese = resolveAllowChinese(effectiveKind),
        forcedPanel = if (effectiveKind.isNumericFieldKind()) KeyboardPanel.NUMBER else null,
        forceNumberRow = effectiveKind == FieldKind.PASSWORD,
        noLearning = baseNoLearning || effectiveKind == FieldKind.PASSWORD,
        initialLanguage = resolveInitialLanguage(effectiveKind, forceAscii, ext?.initialLanguage),
        defaultSymbolTab = defaultSymbolTab,
        langKeyPlacementOverride = ext?.langKeyPlacement,
        candidatePagingOverride = ext?.candidatePaging
    )
}

/**
 * Returns `true` when this [FieldKind] supports inserting a literal newline via the dedicated
 * newline key (`PASSWORD`, `URI`, and `EMAIL` fields disable it).
 */
public fun FieldKind.allowsNewline(): Boolean = when (this) {
    FieldKind.PASSWORD, FieldKind.URI, FieldKind.EMAIL -> false
    else -> true
}

private fun FieldKind.isNumericFieldKind(): Boolean = when (this) {
    FieldKind.NUMBER,
    FieldKind.DECIMAL,
    FieldKind.SIGNED_NUMBER,
    FieldKind.PHONE,
    FieldKind.DATETIME -> true
    else -> false
}

private fun resolveAllowChinese(kind: FieldKind): Boolean = !kind.isNumericFieldKind()

private fun resolveInitialLanguage(kind: FieldKind, forceAscii: Boolean, extInitial: Language?): Language? = when {
    forceAscii ||
        kind == FieldKind.PASSWORD ||
        kind == FieldKind.URI ||
        kind == FieldKind.EMAIL ||
        kind == FieldKind.TERMINAL ||
        kind.isNumericFieldKind() -> Language.ENGLISH
    else -> extInitial
}

/**
 * Capabilities supported by an [dev.duoime.core.engine.InputSink] implementation.
 * For example, terminal hosts disable inline composing and accept raw navigation/control keys.
 */
public data class SinkCapabilities(
    val composing: Boolean = true,
    val imageMimeTypes: List<String> = emptyList(),
    val rawKeys: Boolean = false
) {
    public companion object {
        public val STANDARD_IME: SinkCapabilities = SinkCapabilities()
        public val TERMINAL: SinkCapabilities = SinkCapabilities(composing = false, rawKeys = true)
    }
}
