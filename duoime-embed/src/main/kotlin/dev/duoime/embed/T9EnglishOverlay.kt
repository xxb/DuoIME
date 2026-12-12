// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.CandidateItem
import dev.duoime.core.model.DerivedKeyboardState
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.WindowCandidateItem
import dev.duoime.engine.lite.EnglishLexicon
import dev.duoime.engine.lite.LiteBundledResources
import java.util.Locale

internal sealed interface T9OverlaySelection {
    data class CommitInjectedWord(val word: String) : T9OverlaySelection

    data class ForwardToEngine(val engineIndex: Int) : T9OverlaySelection
}

/**
 * Pure-Kotlin T9 mixed-English candidate overlay and one-shot English burst tracker.
 *
 * - For non-Lite engines (such as Rime T9) that do not inject English T9 candidates natively,
 *   tracks the active raw T9 digit sequence and overlays up to 2 offline English words (e.g.
 *   `9434` -> `wifi`, `277` -> `app`, `65` -> `ok`) after the top 2 Chinese candidates without
 *   displacing the primary Chinese candidate or duplicating words already provided by Lite.
 * - Tracks whether non-space text has been typed during a one-shot temporary English burst from
 *   Chinese T9 so committing Space/Enter cleanly returns to Chinese T9.
 */
internal class T9EnglishOverlay(
    private val lexiconProvider: () -> EnglishLexicon? = { LiteBundledResources.defaultEnglishLexicon() }
) {
    private val rawDigits = StringBuilder()
    private var suppressedForCurrentComposition: Boolean = false
    var oneShotHasTypedText: Boolean = false
        private set

    fun onT9EngineKey(keysym: Int, suppressed: Boolean = false) {
        if (suppressed) {
            suppressForCurrentComposition()
            return
        }
        if (suppressedForCurrentComposition) return
        val ch = KeyCodes.charForKeysym(keysym)
        if (ch != null && ch in '2'..'9' && rawDigits.length < MAX_T9_DIGITS) {
            rawDigits.append(ch)
        } else {
            suppressForCurrentComposition()
        }
    }

    fun onT9Backspace() {
        if (rawDigits.isNotEmpty()) {
            rawDigits.deleteCharAt(rawDigits.length - 1)
        }
    }

    fun clearDigits() {
        rawDigits.clear()
    }

    /**
     * Suppresses synthetic overlay injection for the remainder of the current composition
     * (e.g. after a partial Chinese candidate selection that leaves a confirmed prefix in Rime).
     */
    fun suppressForCurrentComposition() {
        rawDigits.clear()
        suppressedForCurrentComposition = true
    }

    fun resetOneShotBurst() {
        oneShotHasTypedText = false
    }

    fun recordOneShotCommittedText(text: String) {
        if (text.any { !it.isWhitespace() }) {
            oneShotHasTypedText = true
        }
    }

    fun syncWithEngineSnapshot(engineSnap: EngineSnapshot, derived: DerivedKeyboardState) {
        if (derived.activeMode != InputMode.PINYIN_T9 || !engineSnap.isComposing) {
            rawDigits.clear()
            suppressedForCurrentComposition = false
            return
        }
        if (engineSnap.lockedSyllables.isNotEmpty() || hasConfirmedPrefixSegment(engineSnap)) {
            rawDigits.clear()
            suppressedForCurrentComposition = true
        }
    }

    fun augmentSnapshot(
        engineSnap: EngineSnapshot,
        derived: DerivedKeyboardState,
        suppressed: Boolean = false
    ): EngineSnapshot {
        if (engineSnap.pageIndex != 0) return engineSnap
        val injected = resolveInjectedWords(engineSnap, derived, engineSnap.candidates.map { it.text }, suppressed)
        if (injected.isEmpty()) return engineSnap

        val offset = minOf(INSERT_OFFSET, engineSnap.candidates.size)
        val merged = ArrayList<CandidateItem>(engineSnap.candidates.size + injected.size)
        for (i in 0 until offset) {
            merged.add(engineSnap.candidates[i].copy(indexOnPage = merged.size))
        }
        for (word in injected) {
            merged.add(CandidateItem(text = word, indexOnPage = merged.size))
        }
        for (i in offset until engineSnap.candidates.size) {
            merged.add(engineSnap.candidates[i].copy(indexOnPage = merged.size))
        }
        val nextHighlight = if (engineSnap.highlightedIndex >= offset) {
            engineSnap.highlightedIndex + injected.size
        } else {
            engineSnap.highlightedIndex
        }
        return engineSnap.copy(candidates = merged, highlightedIndex = nextHighlight)
    }

    fun augmentWindowCandidates(
        windowItems: List<WindowCandidateItem>,
        engineSnap: EngineSnapshot,
        derived: DerivedKeyboardState,
        suppressed: Boolean = false
    ): List<WindowCandidateItem> {
        if (windowItems.isEmpty() || windowItems.first().pageIndex != 0) return windowItems
        val page0Texts = windowItems.asSequence().filter { it.pageIndex == 0 }.map { it.text }.toList()
        val injected = resolveInjectedWords(engineSnap, derived, page0Texts, suppressed)
        if (injected.isEmpty()) return windowItems

        val offset = minOf(INSERT_OFFSET, windowItems.size)
        val merged = ArrayList<WindowCandidateItem>(windowItems.size + injected.size)
        for (i in 0 until offset) {
            merged.add(windowItems[i].copy(globalIndex = merged.size))
        }
        for (word in injected) {
            merged.add(
                WindowCandidateItem(
                    globalIndex = merged.size,
                    pageIndex = 0,
                    indexOnPage = merged.size,
                    text = word,
                    highlighted = false
                )
            )
        }
        for (i in offset until windowItems.size) {
            merged.add(windowItems[i].copy(globalIndex = merged.size))
        }
        return merged
    }

    fun resolvePageSelection(
        indexOnPage: Int,
        engineSnap: EngineSnapshot,
        derived: DerivedKeyboardState,
        suppressed: Boolean = false
    ): T9OverlaySelection {
        if (engineSnap.pageIndex != 0) return T9OverlaySelection.ForwardToEngine(indexOnPage)
        val injected = resolveInjectedWords(engineSnap, derived, engineSnap.candidates.map { it.text }, suppressed)
        return mapSelectionIndex(indexOnPage, engineSnap.candidates.size, injected)
    }

    fun resolveWindowSelection(
        globalIndex: Int,
        windowItems: List<WindowCandidateItem>,
        engineSnap: EngineSnapshot,
        derived: DerivedKeyboardState,
        suppressed: Boolean = false
    ): T9OverlaySelection {
        if (windowItems.isEmpty() || windowItems.first().pageIndex != 0) {
            return T9OverlaySelection.ForwardToEngine(globalIndex)
        }
        val page0Texts = windowItems.asSequence().filter { it.pageIndex == 0 }.map { it.text }.toList()
        val injected = resolveInjectedWords(engineSnap, derived, page0Texts, suppressed)
        return mapSelectionIndex(globalIndex, windowItems.size, injected)
    }

    private fun mapSelectionIndex(displayedIndex: Int, baseSize: Int, injected: List<String>): T9OverlaySelection {
        if (injected.isEmpty()) return T9OverlaySelection.ForwardToEngine(displayedIndex)
        val offset = minOf(INSERT_OFFSET, baseSize)
        return when {
            displayedIndex in offset until (offset + injected.size) ->
                T9OverlaySelection.CommitInjectedWord(injected[displayedIndex - offset])
            displayedIndex >= offset + injected.size ->
                T9OverlaySelection.ForwardToEngine(displayedIndex - injected.size)
            else -> T9OverlaySelection.ForwardToEngine(displayedIndex)
        }
    }

    private fun resolveInjectedWords(
        engineSnap: EngineSnapshot,
        derived: DerivedKeyboardState,
        existingTexts: List<String>,
        suppressed: Boolean = false
    ): List<String> {
        if (suppressed ||
            suppressedForCurrentComposition ||
            derived.fieldKind == FieldKind.PASSWORD ||
            derived.effectiveIncognito ||
            derived.activeMode != InputMode.PINYIN_T9 ||
            !engineSnap.isComposing ||
            engineSnap.lockedSyllables.isNotEmpty() ||
            hasConfirmedPrefixSegment(engineSnap) ||
            rawDigits.length < MIN_T9_DIGITS
        ) {
            return emptyList()
        }
        val lexicon = lexiconProvider() ?: return emptyList()
        val matches = lexicon.suggestT9Words(rawDigits.toString(), maxResults = MAX_INJECTED_WORDS)
        if (matches.isEmpty()) return emptyList()
        val existingSet = existingTexts.mapTo(HashSet(existingTexts.size)) { it.lowercase(Locale.ROOT) }
        return matches.filter { it.lowercase(Locale.ROOT) !in existingSet }
    }

    private fun hasConfirmedPrefixSegment(engineSnap: EngineSnapshot): Boolean =
        engineSnap.preedit.any { it.code > MAX_ASCII_CODE } ||
            engineSnap.composingText.any { it.code > MAX_ASCII_CODE }

    private companion object {
        private const val MIN_T9_DIGITS: Int = 2
        private const val MAX_T9_DIGITS: Int = 24
        private const val MAX_INJECTED_WORDS: Int = 2
        private const val INSERT_OFFSET: Int = 2
        private const val MAX_ASCII_CODE: Int = 0x7F
    }
}
