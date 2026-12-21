// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.layout.MathScriptCatalog
import dev.duoime.core.model.CandidateItem
import dev.duoime.core.model.DerivedKeyboardState
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.core.model.WindowCandidateItem
import dev.duoime.engine.lite.EnglishLexicon
import dev.duoime.engine.lite.LiteBundledResources
import java.util.Locale

internal data class PassiveEnglishContext(
    val derived: DerivedKeyboardState,
    val prefs: KeyboardPrefs,
    val editorContext: EditorContext,
    val chordActive: Boolean,
    val handwritingShowing: Boolean = false
)

internal fun isEnglishSuggestionSuppressed(
    derived: DerivedKeyboardState,
    prefs: KeyboardPrefs,
    editorContext: EditorContext
): Boolean = prefs.incognito ||
    derived.effectiveIncognito ||
    derived.fieldKind == FieldKind.PASSWORD ||
    editorContext.suppressesEnglishSuggestions()

internal sealed interface PassiveEnglishCommit {
    data class AppendSuffix(val suffix: String) : PassiveEnglishCommit

    data class ReplacePrefix(
        val expectedPrefix: String,
        val replacement: String,
        val requireReplacement: Boolean = false
    ) : PassiveEnglishCommit
}

private data class PassiveSuggestion(
    val display: String,
    val commit: PassiveEnglishCommit
)

/**
 * Pure-Kotlin, terminal- and Vim-safe passive English word predictor backed by the bundled
 * offline [EnglishLexicon], unified with lightweight mathematical superscript/subscript
 * suggestions (`a1` -> `a₁`/`a¹`, `x2` -> `x²`/`x₂`, `a^n` -> `aⁿ`, `a_n` -> `aₙ`, and
 * sequence terms `an` -> `aₙ`/`aⁿ`, `bn` -> `bₙ`/`bⁿ`, `Sn` -> `Sₙ`, `Tn` -> `Tₙ`).
 *
 * Design invariants:
 * - Zero pre-edit buffering: keystrokes commit immediately to the editor/terminal without delay.
 * - Zero auto-correction: Space/Enter/punctuation pass straight through untouched.
 * - Safe explicit-tap commits: English completions commit ONLY the remaining suffix (`doc` -> tap
 *   `docker` commits `"ker"` with zero backspaces); math script replacements delete only the
 *   trigger/argument suffix (`a1` -> `1` replaced with `₁`) when explicitly tapped.
 * - Immediate invalidation on delimiters, non-token characters, modifier chords, Esc,
 *   cursor navigation keys, panel/mode transitions, resets, and editor changes.
 */
internal class PassiveEnglishPredictor(
    private val lexiconProvider: () -> EnglishLexicon? = { LiteBundledResources.defaultEnglishLexicon() }
) {
    private val rawBuffer = StringBuilder()
    private var tokenExempt: Boolean = false
    private var disarmedScriptTrigger: Char? = null

    val trackedPrefix: String
        get() = rawBuffer.toString()

    fun isEligible(ctx: PassiveEnglishContext): Boolean = ctx.derived.activeMode == InputMode.ENGLISH &&
        ctx.derived.panel == KeyboardPanel.PRIMARY &&
        !ctx.derived.drawerOpen &&
        !ctx.chordActive &&
        !isEnglishSuggestionSuppressed(ctx.derived, ctx.prefs, ctx.editorContext)

    fun onCommittedText(text: String, eligible: Boolean) {
        if (!eligible || text.length != 1) {
            clear()
            return
        }
        val ch = text[0]
        val triggerIdx = indexOfScriptTrigger(rawBuffer)
        if (triggerIdx >= 0) {
            handleScriptArgumentChar(ch, triggerIdx)
            return
        }
        if (ch == disarmedScriptTrigger) return
        disarmedScriptTrigger = null
        if (isBoundaryChar(ch)) {
            clear()
            return
        }
        if (tokenExempt) return
        handleNormalTokenChar(ch)
    }

    fun onBackspace() {
        if (rawBuffer.isNotEmpty()) {
            rawBuffer.deleteCharAt(rawBuffer.length - 1)
        }
        if (rawBuffer.isEmpty()) {
            tokenExempt = false
            disarmedScriptTrigger = null
        }
    }

    fun clear() {
        rawBuffer.clear()
        tokenExempt = false
        disarmedScriptTrigger = null
    }

    fun currentSuggestions(ctx: PassiveEnglishContext): List<String> = resolveSuggestions(ctx).map { it.display }

    fun hasActiveSuggestions(engineSnap: EngineSnapshot, ctx: PassiveEnglishContext): Boolean =
        !ctx.handwritingShowing &&
            !engineSnap.isComposing &&
            engineSnap.candidates.isEmpty() &&
            resolveSuggestions(ctx).isNotEmpty()

    fun effectiveSnapshot(engineSnap: EngineSnapshot, ctx: PassiveEnglishContext): EngineSnapshot {
        if (ctx.handwritingShowing || engineSnap.isComposing || engineSnap.candidates.isNotEmpty()) {
            return engineSnap
        }
        val suggestions = resolveSuggestions(ctx)
        if (suggestions.isEmpty()) return engineSnap
        return EngineSnapshot(
            mode = InputMode.ENGLISH,
            schemaId = engineSnap.schemaId,
            variant = engineSnap.variant,
            isComposing = false,
            preedit = "",
            composingText = "",
            candidates = suggestions.mapIndexed { idx, entry ->
                CandidateItem(text = entry.display, indexOnPage = idx)
            },
            highlightedIndex = -1,
            pageIndex = 0,
            hasPrevPage = false,
            hasNextPage = false
        )
    }

    fun effectiveWindowCandidates(
        windowItems: List<WindowCandidateItem>,
        hasMore: Boolean,
        engineSnap: EngineSnapshot,
        ctx: PassiveEnglishContext
    ): Pair<List<WindowCandidateItem>, Boolean> {
        if (ctx.handwritingShowing || engineSnap.isComposing || engineSnap.candidates.isNotEmpty()) {
            return windowItems to hasMore
        }
        val suggestions = resolveSuggestions(ctx)
        if (suggestions.isEmpty()) return windowItems to hasMore
        val items = suggestions.mapIndexed { idx, entry ->
            WindowCandidateItem(
                globalIndex = idx,
                pageIndex = 0,
                indexOnPage = idx,
                text = entry.display,
                highlighted = false
            )
        }
        return items to false
    }

    /**
     * Resolves and consumes the commit operation when the user explicitly taps suggestion [index],
     * clearing the tracked buffer immediately so the toolbar returns.
     */
    fun consumeSuggestion(index: Int, ctx: PassiveEnglishContext): PassiveEnglishCommit? {
        val chosen = resolveSuggestions(ctx).getOrNull(index) ?: return null
        clear()
        return chosen.commit
    }

    private fun handleScriptArgumentChar(ch: Char, triggerIdx: Int) {
        val trigger = rawBuffer[triggerIdx]
        val argLen = rawBuffer.length - triggerIdx - 1
        if (argLen == 0 && ch == trigger) {
            rawBuffer.clear()
            tokenExempt = true
            disarmedScriptTrigger = ch
            return
        }
        if (ch.isWhitespace() || ch in SCRIPT_HARD_BOUNDARY_PUNCTUATION) {
            clear()
            return
        }
        if (argLen < MAX_SCRIPT_ARG_LEN && convertScriptChar(trigger, ch) != null) {
            rawBuffer.append(ch)
        } else {
            tokenExempt = true
            rawBuffer.clear()
        }
    }

    private fun handleNormalTokenChar(ch: Char) {
        when {
            ch == SUPERSCRIPT_TRIGGER || ch == SUBSCRIPT_TRIGGER -> {
                if (rawBuffer.length <= MAX_SCRIPT_BASE_LEN && rawBuffer.all(::isAsciiAlphaNum)) {
                    rawBuffer.append(ch)
                } else {
                    markExempt()
                }
            }
            isAsciiLetter(ch) -> {
                if (rawBuffer.none(::isAsciiDigit) && rawBuffer.length < MAX_PREFIX_LEN) {
                    rawBuffer.append(ch)
                } else {
                    markExempt()
                }
            }
            isAsciiDigit(ch) -> {
                if (canAppendDigit(rawBuffer)) {
                    rawBuffer.append(ch)
                } else {
                    markExempt()
                }
            }
            else -> markExempt()
        }
    }

    private fun markExempt() {
        tokenExempt = true
        rawBuffer.clear()
    }

    private fun resolveSuggestions(ctx: PassiveEnglishContext): List<PassiveSuggestion> {
        if (!isEligible(ctx) || tokenExempt || rawBuffer.isEmpty()) return emptyList()
        val raw = rawBuffer.toString()
        resolveExplicitScriptSuggestions(raw)?.let { return it }
        resolveShorthandScriptSuggestions(raw)?.let { return it }
        if (raw.length < MIN_PREFIX_LEN || !raw.all(::isAsciiLetter)) return emptyList()
        val english = resolveEnglishLexiconSuggestions(raw)
        val sequence = resolveSequenceTermSuggestions(raw)
        return mergeSequenceTermSuggestions(raw, english, sequence, MAX_SUGGESTIONS)
    }

    private fun resolveEnglishLexiconSuggestions(raw: String): List<PassiveSuggestion> {
        val lower = raw.lowercase(Locale.ROOT)
        val lexicon = lexiconProvider() ?: return emptyList()
        val out = ArrayList<PassiveSuggestion>(MAX_SUGGESTIONS)
        val seen = HashSet<String>(MAX_SUGGESTIONS * 2)
        resolveCanonicalExactSuggestion(lexicon, raw, lower)?.let { canonical ->
            if (seen.add(canonical)) {
                out.add(buildEnglishSuggestion(raw, canonical))
            }
        }
        val completions = lexicon.suggestPrefixCompletions(lower, maxResults = MAX_SUGGESTIONS)
        for (candidate in completions) {
            if (out.size >= MAX_SUGGESTIONS) break
            val formatted = formatSuggestion(raw, candidate)
            if (seen.add(formatted)) {
                out.add(buildEnglishSuggestion(raw, formatted))
            }
        }
        return out
    }

    private fun resolveCanonicalExactSuggestion(lexicon: EnglishLexicon, raw: String, lower: String): String? {
        if (!lexicon.contains(lower)) return null
        val canonical = lexicon.canonicalDisplayOf(lower)
        val isAllUpper = raw.length >= 2 && raw.all { it in 'A'..'Z' }
        return canonical.takeIf { it != lower && it != raw && !isAllUpper }
    }

    private fun buildEnglishSuggestion(raw: String, chosen: String): PassiveSuggestion {
        val commit = if (chosen.startsWith(raw) && chosen.length > raw.length) {
            PassiveEnglishCommit.AppendSuffix(chosen.substring(raw.length))
        } else {
            PassiveEnglishCommit.ReplacePrefix(expectedPrefix = raw, replacement = chosen)
        }
        return PassiveSuggestion(display = chosen, commit = commit)
    }

    private fun formatSuggestion(rawPrefix: String, canonicalCompletion: String): String {
        if (canonicalCompletion.length <= rawPrefix.length) return rawPrefix
        val isAllUpper = rawPrefix.length >= 2 && rawPrefix.all { it in 'A'..'Z' }
        val hasCanonicalCase = canonicalCompletion != canonicalCompletion.lowercase(Locale.ROOT)
        return when {
            isAllUpper -> canonicalCompletion.uppercase(Locale.ROOT)
            hasCanonicalCase -> canonicalCompletion
            else -> rawPrefix + canonicalCompletion.substring(rawPrefix.length)
        }
    }

    private fun isBoundaryChar(ch: Char): Boolean = ch.isWhitespace() || ch in BOUNDARY_PUNCTUATION

    private companion object {
        private const val MIN_PREFIX_LEN: Int = 2
        private const val MAX_PREFIX_LEN: Int = 32
        private const val MAX_SUGGESTIONS: Int = 6
        private val BOUNDARY_PUNCTUATION = setOf(
            ',', '.', ';', ':', '!', '?', '(', ')', '[', ']', '{', '}', '"', '\'', '/', '\\', '<', '>'
        )
        private val SCRIPT_HARD_BOUNDARY_PUNCTUATION = BOUNDARY_PUNCTUATION - setOf('(', ')')
    }
}

private const val SUPERSCRIPT_TRIGGER: Char = '^'
private const val SUBSCRIPT_TRIGGER: Char = '_'
private const val MAX_SCRIPT_BASE_LEN: Int = 3
private const val MAX_SCRIPT_ARG_LEN: Int = 12
private const val MAX_SHORTHAND_DIGITS: Int = 4

private val POWER_FIRST_VARIABLES: Set<String> = setOf("x", "y", "z")
private val POWER_FIRST_BASES: Set<String> = setOf("m", "cm", "mm", "km", "dm", "sin", "cos", "tan")

private fun isAsciiLetter(ch: Char): Boolean = ch in 'a'..'z' || ch in 'A'..'Z'

private fun isAsciiDigit(ch: Char): Boolean = ch in '0'..'9'

private fun isAsciiAlphaNum(ch: Char): Boolean = isAsciiLetter(ch) || isAsciiDigit(ch)

private fun indexOfScriptTrigger(buffer: CharSequence): Int {
    for (i in 0 until buffer.length) {
        val ch = buffer[i]
        if (ch == SUPERSCRIPT_TRIGGER || ch == SUBSCRIPT_TRIGGER) return i
    }
    return -1
}

private fun canAppendDigit(buffer: CharSequence): Boolean {
    if (buffer.isEmpty()) return true
    var firstDigit = -1
    for (i in 0 until buffer.length) {
        if (isAsciiDigit(buffer[i])) {
            firstDigit = i
            break
        }
    }
    return when {
        firstDigit < 0 -> buffer.length <= MAX_SCRIPT_BASE_LEN
        firstDigit == 0 -> buffer.length < MAX_SCRIPT_BASE_LEN
        firstDigit <= MAX_SCRIPT_BASE_LEN -> buffer.length - firstDigit < MAX_SHORTHAND_DIGITS
        else -> false
    }
}

private fun convertScriptChar(trigger: Char, ch: Char): Char? = if (trigger == SUPERSCRIPT_TRIGGER) {
    MathScriptCatalog.superscriptCharOf(ch)
} else {
    MathScriptCatalog.subscriptCharOf(ch)
}

private fun convertScriptString(trigger: Char, arg: String): String? = if (trigger == SUPERSCRIPT_TRIGGER) {
    MathScriptCatalog.toSuperscript(arg)
} else {
    MathScriptCatalog.toSubscript(arg)
}

private fun resolveExplicitScriptSuggestions(raw: String): List<PassiveSuggestion>? {
    val triggerIdx = indexOfScriptTrigger(raw)
    if (triggerIdx < 0) return null
    val base = raw.substring(0, triggerIdx)
    val trigger = raw[triggerIdx]
    val arg = raw.substring(triggerIdx + 1)
    if (arg.isEmpty()) {
        val presets = if (trigger == SUPERSCRIPT_TRIGGER) {
            MathScriptCatalog.QUICK_SUPERSCRIPTS
        } else {
            MathScriptCatalog.QUICK_SUBSCRIPTS
        }
        return presets.map { script ->
            PassiveSuggestion(
                display = "$base$script",
                commit = PassiveEnglishCommit.ReplacePrefix(
                    expectedPrefix = trigger.toString(),
                    replacement = script,
                    requireReplacement = true
                )
            )
        }
    }
    val converted = convertScriptString(trigger, arg) ?: return emptyList()
    return listOf(
        PassiveSuggestion(
            display = "$base$converted",
            commit = PassiveEnglishCommit.ReplacePrefix(
                expectedPrefix = "$trigger$arg",
                replacement = converted,
                requireReplacement = true
            )
        )
    )
}

private fun resolveShorthandScriptSuggestions(raw: String): List<PassiveSuggestion>? {
    val firstDigit = raw.indexOfFirst(::isAsciiDigit)
    if (firstDigit !in 1..MAX_SCRIPT_BASE_LEN) return null
    val base = raw.substring(0, firstDigit)
    val digits = raw.substring(firstDigit)
    if (!base.all(::isAsciiLetter) || digits.isEmpty() || digits.length > MAX_SHORTHAND_DIGITS ||
        !digits.all(::isAsciiDigit)
    ) {
        return null
    }
    val sub = MathScriptCatalog.toSubscript(digits) ?: return null
    val sup = MathScriptCatalog.toSuperscript(digits) ?: return null
    val ordered = if (preferSuperscriptFirst(base, digits)) listOf(sup, sub) else listOf(sub, sup)
    return ordered.map { script ->
        PassiveSuggestion(
            display = "$base$script",
            commit = PassiveEnglishCommit.ReplacePrefix(
                expectedPrefix = digits,
                replacement = script,
                requireReplacement = true
            )
        )
    }
}

private fun preferSuperscriptFirst(base: String, digits: String): Boolean {
    val lower = base.lowercase(Locale.ROOT)
    return lower in POWER_FIRST_BASES || (lower in POWER_FIRST_VARIABLES && (digits == "2" || digits == "3"))
}

private fun resolveSequenceTermSuggestions(raw: String): List<PassiveSuggestion> = when (raw) {
    "an" -> listOf(
        sequenceScriptSuggestion(display = "aₙ", expectedPrefix = "n", replacement = "ₙ"),
        sequenceScriptSuggestion(display = "aⁿ", expectedPrefix = "n", replacement = "ⁿ")
    )
    "bn" -> listOf(
        sequenceScriptSuggestion(display = "bₙ", expectedPrefix = "n", replacement = "ₙ"),
        sequenceScriptSuggestion(display = "bⁿ", expectedPrefix = "n", replacement = "ⁿ")
    )
    "Sn" -> listOf(sequenceScriptSuggestion(display = "Sₙ", expectedPrefix = "n", replacement = "ₙ"))
    "sn" -> listOf(sequenceScriptSuggestion(display = "Sₙ", expectedPrefix = "sn", replacement = "Sₙ"))
    "Tn" -> listOf(sequenceScriptSuggestion(display = "Tₙ", expectedPrefix = "n", replacement = "ₙ"))
    "tn" -> listOf(sequenceScriptSuggestion(display = "Tₙ", expectedPrefix = "tn", replacement = "Tₙ"))
    else -> emptyList()
}

private fun sequenceScriptSuggestion(display: String, expectedPrefix: String, replacement: String): PassiveSuggestion =
    PassiveSuggestion(
        display = display,
        commit = PassiveEnglishCommit.ReplacePrefix(
            expectedPrefix = expectedPrefix,
            replacement = replacement,
            requireReplacement = true
        )
    )

private fun mergeSequenceTermSuggestions(
    raw: String,
    english: List<PassiveSuggestion>,
    sequence: List<PassiveSuggestion>,
    maxSuggestions: Int
): List<PassiveSuggestion> {
    if (sequence.isEmpty()) return english
    if (english.isEmpty()) return sequence.take(maxSuggestions)
    val out = ArrayList<PassiveSuggestion>(maxSuggestions)
    val seen = HashSet<String>(maxSuggestions * 2)
    fun appendUnique(items: List<PassiveSuggestion>) {
        for (item in items) {
            if (out.size >= maxSuggestions) break
            if (seen.add(item.display)) out.add(item)
        }
    }
    if (raw[0] in 'A'..'Z') {
        appendUnique(sequence)
        appendUnique(english)
    } else {
        appendUnique(english.take(1))
        appendUnique(sequence)
        appendUnique(english.drop(1))
    }
    return out
}
