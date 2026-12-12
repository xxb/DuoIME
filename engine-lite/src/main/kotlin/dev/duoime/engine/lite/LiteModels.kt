/*
 * SPDX-License-Identifier: MIT
 * MIT License
 * Copyright (c) 2026 ShellDeck Contributors
 * Adapted for DuoIME by DuoIME Contributors (2026).
 */
package dev.duoime.engine.lite

import dev.duoime.core.model.ChineseVariant

/**
 * Input mode supported by [LocalChineseInputEngine].
 */
public enum class LiteSchemaMode {
    ENGLISH,
    QUANPIN,
    XIAOHE_SHUANGPIN,
    T9_PINYIN
}

/**
 * Single candidate produced by [LocalChineseInputEngine] or [PinyinDictionary].
 */
public data class LiteCandidate(
    val text: String,
    val simplifiedText: String,
    val consumedRawLength: Int,
    val matchedSyllables: Int,
    val score: Long,
    val isFullSentence: Boolean,
    val pinyin: String = "",
    val skipUserLearning: Boolean = false
)

public const val CANDIDATE_COLS_PER_ROW: Int = 5
public const val CANDIDATE_DEFAULT_WINDOW_ROWS: Int = 1
public const val CANDIDATE_EXPANDED_ROWS: Int = 4
public const val CANDIDATE_PAGE_SIZE: Int = 5

public data class LiteEngineSnapshot(
    val mode: LiteSchemaMode = LiteSchemaMode.ENGLISH,
    val variant: ChineseVariant = ChineseVariant.SIMPLIFIED,
    val rawBuffer: String = "",
    val formattedPreEdit: String = "",
    val candidates: List<LiteCandidate> = emptyList(),
    val candidatePage: Int = 0,
    val highlightedIndex: Int = 0,
    val windowRows: Int = CANDIDATE_DEFAULT_WINDOW_ROWS,
    val pageSize: Int = windowRows * CANDIDATE_COLS_PER_ROW,
    val rowRanges: List<IntRange> = emptyList(),
    val t9SyllableOptions: List<String> = emptyList(),
    val lockedT9Syllables: List<String> = emptyList(),
    val activeSyllableFilter: String? = lockedT9Syllables.firstOrNull()
) {
    val isExpandedWindow: Boolean get() = windowRows > 1
    val hasPreEdit: Boolean get() = rawBuffer.isNotEmpty()
    val highlightedCandidate: LiteCandidate?
        get() = candidates.getOrNull(highlightedIndex) ?: candidates.firstOrNull()
    val activeRowIndex: Int
        get() = when {
            candidates.isEmpty() -> 0
            rowRanges.isNotEmpty() -> rowRanges.indexOfFirst { highlightedIndex in it }.coerceAtLeast(0)
            else -> highlightedIndex.coerceIn(0, candidates.lastIndex) / CANDIDATE_COLS_PER_ROW
        }
    val totalRowCount: Int
        get() = when {
            candidates.isEmpty() -> 0
            rowRanges.isNotEmpty() -> rowRanges.size
            else -> (candidates.size + CANDIDATE_COLS_PER_ROW - 1) / CANDIDATE_COLS_PER_ROW
        }
    val totalPages: Int
        get() {
            val safeRows = windowRows.coerceAtLeast(1)
            return when {
                candidates.isEmpty() || pageSize <= 0 -> 0
                rowRanges.isNotEmpty() -> (rowRanges.size + safeRows - 1) / safeRows
                else -> (candidates.size + pageSize - 1) / pageSize
            }
        }
    val hasPrevPage: Boolean get() = candidatePage > 0
    val hasNextPage: Boolean get() = candidatePage + 1 < totalPages
    val candidateSubPage: Int
        get() = if (candidates.isEmpty()) 0 else activeRowIndex
    val totalSubPages: Int
        get() = if (candidates.isEmpty()) 0 else totalRowCount
    val hasPrevSubPage: Boolean get() = candidateSubPage > 0
    val hasNextSubPage: Boolean get() = candidateSubPage + 1 < totalSubPages
    val isSecondRowSubPage: Boolean
        get() = pageSize > CANDIDATE_COLS_PER_ROW &&
            (highlightedIndex.coerceAtLeast(0) % pageSize) >= CANDIDATE_COLS_PER_ROW
    val pageStartIndex: Int
        get() {
            if (rowRanges.isEmpty()) {
                return (candidatePage.coerceAtLeast(0) * pageSize).coerceAtMost(candidates.size)
            }
            val startRow = candidatePage.coerceAtLeast(0) * windowRows.coerceAtLeast(1)
            return rowRanges.getOrNull(startRow)?.first ?: candidates.size
        }
    val pageCandidates: List<LiteCandidate>
        get() {
            if (candidates.isEmpty() || pageSize <= 0) return emptyList()
            if (rowRanges.isEmpty()) {
                val start = pageStartIndex
                val end = (start + pageSize).coerceAtMost(candidates.size)
                return if (start < end) candidates.subList(start, end) else emptyList()
            }
            val safeRows = windowRows.coerceAtLeast(1)
            val startRow = candidatePage.coerceAtLeast(0) * safeRows
            if (startRow >= rowRanges.size) return emptyList()
            val endRow = (startRow + safeRows).coerceAtMost(rowRanges.size)
            val start = rowRanges[startRow].first.coerceIn(0, candidates.size)
            val end = (rowRanges[endRow - 1].last + 1).coerceIn(start, candidates.size)
            return if (start < end) candidates.subList(start, end) else emptyList()
        }
}

public sealed interface LiteKeyResult {
    public data object Consumed : LiteKeyResult

    public data class CommitText(val text: String) : LiteKeyResult

    public data class PassThrough(val text: String) : LiteKeyResult
}

/**
 * Rich offline local input engine contract ported from ShellDeck `:ime-core`.
 * Wrapped by [LiteInputEngine] to implement `:core`'s [dev.duoime.core.engine.InputEngine].
 */
public interface LiteLocalEngine {
    public val snapshot: LiteEngineSnapshot

    public fun setMode(mode: LiteSchemaMode)

    public fun toggleChineseEnglish(): LiteSchemaMode

    public fun setChineseVariant(variant: ChineseVariant)

    public fun toggleChineseVariant(): ChineseVariant

    public fun setLearningEnabled(enabled: Boolean) {}

    public fun setEnglishSuggestionsEnabled(enabled: Boolean) {}

    public fun onCharacter(ch: Char): LiteKeyResult

    public fun onReplaceLastCharacter(replacement: Char): LiteKeyResult?

    public fun onBackspace(): Boolean

    public fun onSpace(): LiteKeyResult

    public fun onEnter(): LiteKeyResult

    public fun selectCandidate(index: Int): LiteKeyResult?

    public fun nextCandidatePage(): Boolean = false

    public fun prevCandidatePage(): Boolean = false

    public fun nextCandidateSubPage(): Boolean = nextCandidatePage()

    public fun prevCandidateSubPage(): Boolean = prevCandidatePage()

    public fun setCompactSingleRowPaging(enabled: Boolean) {}

    public fun setCandidateWindowRows(rows: Int): Boolean = false

    public fun setCandidateRowWidthBudget(collapsedMaxUnits: Float? = null, expandedMaxUnits: Float? = null) {}

    public fun moveCandidateHighlightHorizontal(forward: Boolean): Boolean = false

    public fun moveCandidateHighlightVertical(down: Boolean): Boolean = false

    public fun selectSyllableFilter(syllable: String?): Boolean = false

    public fun unlockT9SyllablesFrom(index: Int): Boolean = false

    public fun clearPreEdit()
}
