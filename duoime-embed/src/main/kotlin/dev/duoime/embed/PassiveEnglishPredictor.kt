// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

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
    val handwritingShowing: Boolean = false,
    val allowPrefixReplacement: Boolean = false
)

internal sealed interface PassiveEnglishCommit {
    data class AppendSuffix(val suffix: String) : PassiveEnglishCommit

    data class ReplacePrefix(
        val expectedPrefix: String,
        val replacement: String
    ) : PassiveEnglishCommit
}

/**
 * Pure-Kotlin, terminal- and Vim-safe passive English word predictor backed by the bundled
 * offline [EnglishLexicon].
 *
 * Design invariants:
 * - Zero pre-edit buffering: keystrokes commit immediately to the editor/terminal without delay.
 * - Zero auto-correction: Space/Enter/punctuation pass straight through untouched.
 * - Safe suffix-only completion: only strictly longer prefix completions are offered so explicit
 *   taps commit ONLY the remaining suffix (`doc` -> tap `docker` commits `"ker"`) with zero
 *   backspaces, making it safe for terminals, Vim, SSH, and tmux.
 * - Immediate invalidation on delimiters, non-alpha token characters, modifier chords, Esc,
 *   cursor navigation keys, panel/mode transitions, resets, and editor changes.
 */
internal class PassiveEnglishPredictor(
    private val lexiconProvider: () -> EnglishLexicon? = { LiteBundledResources.defaultEnglishLexicon() }
) {
    private val rawBuffer = StringBuilder()
    private var tokenExempt: Boolean = false

    val trackedPrefix: String
        get() = rawBuffer.toString()

    fun isEligible(ctx: PassiveEnglishContext): Boolean = ctx.derived.activeMode == InputMode.ENGLISH &&
        ctx.derived.panel == KeyboardPanel.PRIMARY &&
        !ctx.derived.drawerOpen &&
        !ctx.chordActive &&
        !ctx.prefs.incognito &&
        !ctx.editorContext.incognito &&
        !ctx.editorContext.isPassword &&
        ctx.derived.fieldKind != FieldKind.PASSWORD

    fun onCommittedText(text: String, eligible: Boolean) {
        if (!eligible || text.length != 1) {
            clear()
            return
        }
        val ch = text[0]
        if (isBoundaryChar(ch)) {
            clear()
            return
        }
        if (ch in 'a'..'z' || ch in 'A'..'Z') {
            if (!tokenExempt && rawBuffer.length < MAX_PREFIX_LEN) {
                rawBuffer.append(ch)
            }
        } else {
            tokenExempt = true
            rawBuffer.clear()
        }
    }

    fun onBackspace() {
        if (rawBuffer.isNotEmpty()) {
            rawBuffer.deleteCharAt(rawBuffer.length - 1)
        }
        if (rawBuffer.isEmpty()) {
            tokenExempt = false
        }
    }

    fun clear() {
        rawBuffer.clear()
        tokenExempt = false
    }

    fun currentSuggestions(ctx: PassiveEnglishContext): List<String> {
        if (!isEligible(ctx) || tokenExempt || rawBuffer.length < MIN_PREFIX_LEN) return emptyList()
        val raw = rawBuffer.toString()
        val lower = raw.lowercase(Locale.ROOT)
        val lexicon = lexiconProvider() ?: return emptyList()
        val out = ArrayList<String>(MAX_SUGGESTIONS)
        val seen = HashSet<String>(MAX_SUGGESTIONS * 2)
        if (ctx.allowPrefixReplacement) {
            resolveCanonicalExactSuggestion(lexicon, raw, lower)?.let {
                if (seen.add(it)) out.add(it)
            }
        }
        val completions = lexicon.suggestPrefixCompletions(lower, maxResults = MAX_SUGGESTIONS)
        for (candidate in completions) {
            if (out.size >= MAX_SUGGESTIONS) break
            val formatted = formatSuggestion(raw, candidate, ctx.allowPrefixReplacement)
            if (seen.add(formatted)) out.add(formatted)
        }
        return out
    }

    private fun resolveCanonicalExactSuggestion(lexicon: EnglishLexicon, raw: String, lower: String): String? {
        if (!lexicon.contains(lower)) return null
        val canonical = lexicon.canonicalDisplayOf(lower)
        val isAllUpper = raw.length >= 2 && raw.all { it in 'A'..'Z' }
        return canonical.takeIf { it != lower && it != raw && !isAllUpper }
    }

    fun hasActiveSuggestions(engineSnap: EngineSnapshot, ctx: PassiveEnglishContext): Boolean =
        !ctx.handwritingShowing &&
            !engineSnap.isComposing &&
            engineSnap.candidates.isEmpty() &&
            currentSuggestions(ctx).isNotEmpty()

    fun effectiveSnapshot(engineSnap: EngineSnapshot, ctx: PassiveEnglishContext): EngineSnapshot {
        if (ctx.handwritingShowing || engineSnap.isComposing || engineSnap.candidates.isNotEmpty()) {
            return engineSnap
        }
        val suggestions = currentSuggestions(ctx)
        if (suggestions.isEmpty()) return engineSnap
        return EngineSnapshot(
            mode = InputMode.ENGLISH,
            schemaId = engineSnap.schemaId,
            variant = engineSnap.variant,
            isComposing = false,
            preedit = "",
            composingText = "",
            candidates = suggestions.mapIndexed { idx, word -> CandidateItem(text = word, indexOnPage = idx) },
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
        val suggestions = currentSuggestions(ctx)
        if (suggestions.isEmpty()) return windowItems to hasMore
        val items = suggestions.mapIndexed { idx, word ->
            WindowCandidateItem(
                globalIndex = idx,
                pageIndex = 0,
                indexOnPage = idx,
                text = word,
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
        val suggestions = currentSuggestions(ctx)
        val chosen = suggestions.getOrNull(index) ?: return null
        val raw = rawBuffer.toString()
        clear()
        if (raw.isEmpty()) return null
        if (chosen.startsWith(raw) && chosen.length > raw.length) {
            return PassiveEnglishCommit.AppendSuffix(chosen.substring(raw.length))
        }
        if (ctx.allowPrefixReplacement && chosen != raw) {
            return PassiveEnglishCommit.ReplacePrefix(expectedPrefix = raw, replacement = chosen)
        }
        return null
    }

    private fun formatSuggestion(
        rawPrefix: String,
        canonicalCompletion: String,
        allowPrefixReplacement: Boolean
    ): String {
        if (canonicalCompletion.length <= rawPrefix.length) return rawPrefix
        val isAllUpper = rawPrefix.length >= 2 && rawPrefix.all { it in 'A'..'Z' }
        val hasCanonicalCase = canonicalCompletion != canonicalCompletion.lowercase(Locale.ROOT)
        if (allowPrefixReplacement) {
            return when {
                isAllUpper -> canonicalCompletion.uppercase(Locale.ROOT)
                hasCanonicalCase -> canonicalCompletion
                else -> rawPrefix + canonicalCompletion.substring(rawPrefix.length)
            }
        }
        if (canonicalCompletion.startsWith(rawPrefix)) {
            return canonicalCompletion
        }
        val lowerSuffix = canonicalCompletion.lowercase(Locale.ROOT).substring(rawPrefix.length)
        return if (isAllUpper) {
            rawPrefix + lowerSuffix.uppercase(Locale.ROOT)
        } else {
            rawPrefix + lowerSuffix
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
    }
}
