// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.model

/**
 * Active logical keyboard input mode (orthogonal to [KeyboardPanel]).
 */
public enum class InputMode {
    PINYIN_26,
    PINYIN_T9,
    ENGLISH
}

/**
 * Migrates legacy persisted [InputMode] string values into orthogonal [Language] and
 * [ChineseScheme] preferences (`"SYMBOLS"` and unknown values fall back to Chinese 26-key Pinyin).
 */
public fun migrateLegacyInputMode(raw: String?): Pair<Language, ChineseScheme> = when (raw?.trim()?.uppercase()) {
    "PINYIN_T9" -> Language.CHINESE to ChineseScheme.PINYIN_T9
    "ENGLISH" -> Language.ENGLISH to ChineseScheme.PINYIN_26
    else -> Language.CHINESE to ChineseScheme.PINYIN_26
}

/**
 * Chinese character output variant.
 */
public enum class ChineseVariant {
    SIMPLIFIED,
    TRADITIONAL
}

/**
 * Single selectable candidate on the current engine page.
 */
public data class CandidateItem(
    val text: String,
    val comment: String? = null,
    val indexOnPage: Int = 0
)

/**
 * Multi-page accumulated candidate item exposed for smooth horizontal scrolling in `CandidateBar`,
 * preserving the backing [pageIndex] and [indexOnPage] needed to step [dev.duoime.core.engine.InputEngine]
 * before selection.
 */
public data class WindowCandidateItem(
    val globalIndex: Int,
    val pageIndex: Int,
    val indexOnPage: Int,
    val text: String,
    val comment: String? = null,
    val highlighted: Boolean = false
)

/**
 * Immutable engine UI snapshot observed by `:keyboard-ui` and `:duoime-embed`.
 *
 * @property preedit Raw segmented input displayed in the candidate bar (for example, `"ni'hao"`).
 * @property composingText Inline editor text passed to `InputSink.setComposing`; ignored by the
 * controller when `!sink.capabilities.composing` (such as commit-only terminal hosts).
 */
public data class EngineSnapshot(
    val mode: InputMode = InputMode.PINYIN_26,
    val variant: ChineseVariant = ChineseVariant.SIMPLIFIED,
    val schemaId: String = "pinyin_26",
    val preedit: String = "",
    val composingText: String = "",
    val candidates: List<CandidateItem> = emptyList(),
    val highlightedIndex: Int = 0,
    val pageIndex: Int = 0,
    val hasPrevPage: Boolean = false,
    val hasNextPage: Boolean = false,
    val syllables: List<String> = emptyList(),
    val selectedSyllableIndex: Int = -1,
    val isComposing: Boolean = false,
    val lockedSyllables: List<String> = emptyList()
) {
    public companion object {
        public val EMPTY: EngineSnapshot = EngineSnapshot()
    }
}

/**
 * Outcome returned by [dev.duoime.core.engine.InputEngine] after handling a key or selection.
 */
public sealed interface KeyProcessResult {
    public data object Consumed : KeyProcessResult

    public data class CommitText(val text: String) : KeyProcessResult

    /**
     * Indicates the engine did not handle the event (matching librime's `process_key() == false`
     * contract). Callers already hold the dispatched event and perform their default action for it.
     */
    public data object PassThrough : KeyProcessResult
}

/**
 * Logical key zone used by audio/haptic feedback engines.
 */
public enum class FeedbackZone {
    LETTER,
    DIGIT,
    SPACE,
    ACTION,
    BACKSPACE,
    ENTER,
    TOOLBAR,
    CANDIDATE,
    SYMBOL
}

/**
 * Axis-aligned key bounds in window pixel coordinates alongside its normalized center position
 * (`0f..1f`) within the originating key grid.
 */
public data class FeedbackKeyBounds(
    val leftPx: Float,
    val topPx: Float,
    val rightPx: Float,
    val bottomPx: Float,
    val normalizedCenterX: Float = 0.5f,
    val normalizedCenterY: Float = 0.5f
) {
    public val widthPx: Float
        get() = (rightPx - leftPx).coerceAtLeast(0f)

    public val heightPx: Float
        get() = (bottomPx - topPx).coerceAtLeast(0f)

    public val centerXPx: Float
        get() = (leftPx + rightPx) * 0.5f

    public val centerYPx: Float
        get() = (topPx + bottomPx) * 0.5f
}

/**
 * Decoupled key descriptor passed to feedback generators (sound DSP / haptics / host overlays).
 */
public data class FeedbackKey(
    val action: KeyAction,
    val label: String,
    val zone: FeedbackZone,
    val bounds: FeedbackKeyBounds? = null
)
