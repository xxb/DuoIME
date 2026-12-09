// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.CursorTextWindow
import dev.duoime.core.engine.EditorSurroundingText
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.CandidateItem
import dev.duoime.core.model.DerivedKeyboardState
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.core.model.WindowCandidateItem
import dev.duoime.engine.lite.ChineseReconversionIndex
import dev.duoime.engine.lite.LiteBundledResources
import dev.duoime.engine.lite.ReconversionMatch

/**
 * Extracts bounded text before, inside, and after the active selection from a [CursorTextWindow].
 */
public fun extractSurroundingTextFromWindow(window: CursorTextWindow, maxAround: Int): EditorSurroundingText {
    val safeAround = maxAround.coerceAtLeast(0)
    val len = window.text.length
    val selLo = minOf(window.selectionStart, window.selectionEnd).coerceIn(0, len)
    val selHi = maxOf(window.selectionStart, window.selectionEnd).coerceIn(0, len)
    val beforeStart = (selLo - safeAround).coerceAtLeast(0)
    val afterEnd = (selHi + safeAround).coerceAtMost(len)
    return EditorSurroundingText(
        textBeforeCursor = window.text.subSequence(beforeStart, selLo).toString(),
        selectedText = window.text.subSequence(selLo, selHi).toString(),
        textAfterCursor = window.text.subSequence(selHi, afterEnd).toString()
    )
}

internal data class PendingPinyinUndo(
    val committedText: String,
    val rawKeysyms: List<Int>,
    val activeMode: InputMode,
    val schemaId: String
)

/**
 * Tracks raw Pinyin keystrokes during Chinese composition and remembers the most recent single
 * committed Chinese phrase so an immediate Backspace tap (before any intervening input, cursor
 * move, or mode/panel change) restores the Pinyin composition for re-selection.
 */
internal class PostCommitPinyinUndoTracker {
    private val activeRawKeys = ArrayList<Int>(16)
    private var invalidatedForUndo: Boolean = false
    private var pendingUndo: PendingPinyinUndo? = null

    val hasPendingUndo: Boolean
        get() = pendingUndo != null

    fun onChineseEngineKey(keysym: Int, activeMode: InputMode, engineWasComposing: Boolean) {
        pendingUndo = null
        if (!isChineseMode(activeMode)) {
            clearActiveKeys()
            return
        }
        if (!isComposableInputKey(keysym, activeMode)) {
            if (!engineWasComposing) clearActiveKeys()
            return
        }
        if (!engineWasComposing) {
            activeRawKeys.clear()
            invalidatedForUndo = false
        }
        if (!invalidatedForUndo) {
            if (activeRawKeys.size < MAX_RAW_KEYS) {
                activeRawKeys.add(keysym)
            } else {
                invalidatedForUndo = true
            }
        }
    }

    fun invalidateActiveComposition() {
        invalidatedForUndo = true
        pendingUndo = null
    }

    fun onComposingBackspace() {
        pendingUndo = null
        if (!invalidatedForUndo && activeRawKeys.isNotEmpty()) {
            activeRawKeys.removeAt(activeRawKeys.lastIndex)
        }
    }

    fun onEngineCommitResult(
        committedText: String,
        engineStillComposing: Boolean,
        activeMode: InputMode,
        schemaId: String
    ) {
        if (engineStillComposing) {
            invalidatedForUndo = true
            pendingUndo = null
            return
        }
        val canRecord = !invalidatedForUndo &&
            activeRawKeys.isNotEmpty() &&
            isChineseMode(activeMode) &&
            committedText.isNotEmpty() &&
            containsHanzi(committedText)
        pendingUndo = if (canRecord) {
            PendingPinyinUndo(
                committedText = committedText,
                rawKeysyms = activeRawKeys.toList(),
                activeMode = activeMode,
                schemaId = schemaId
            )
        } else {
            null
        }
        clearActiveKeys()
    }

    fun clearPendingUndo() {
        pendingUndo = null
    }

    fun clearActiveKeys() {
        activeRawKeys.clear()
        invalidatedForUndo = false
    }

    fun clearAll() {
        clearActiveKeys()
        pendingUndo = null
    }

    fun consumeUndoIfEligible(
        activeMode: InputMode,
        schemaId: String,
        panel: KeyboardPanel,
        chordActive: Boolean,
        isComposing: Boolean
    ): PendingPinyinUndo? {
        val undo = pendingUndo ?: return null
        pendingUndo = null
        if (isComposing || chordActive || panel != KeyboardPanel.PRIMARY) return null
        if (undo.activeMode != activeMode || undo.schemaId != schemaId) return null
        return undo
    }

    fun restoreRawKeysAfterUndo(rawKeysyms: List<Int>) {
        activeRawKeys.clear()
        activeRawKeys.addAll(rawKeysyms)
        invalidatedForUndo = false
        pendingUndo = null
    }

    private fun isChineseMode(mode: InputMode): Boolean = mode != InputMode.ENGLISH

    private fun isComposableInputKey(keysym: Int, mode: InputMode): Boolean {
        val ch = KeyCodes.charForKeysym(keysym) ?: return false
        return when (mode) {
            InputMode.PINYIN_T9 -> ch in '2'..'9' || ch == '\''
            InputMode.PINYIN_26 -> ch in 'a'..'z' || ch in 'A'..'Z' || ch == '\''
            InputMode.ENGLISH -> false
        }
    }

    private fun containsHanzi(text: String): Boolean = text.any(ChineseReconversionIndex::isHanzi)

    private companion object {
        private const val MAX_RAW_KEYS: Int = 32
    }
}

internal data class ReconversionContext(
    val derived: DerivedKeyboardState,
    val prefs: KeyboardPrefs,
    val editorContext: EditorContext,
    val chordActive: Boolean,
    val handwritingShowing: Boolean,
    val sinkSupportsComposing: Boolean
)

internal data class ReconversionCommit(
    val targetText: String,
    val isSelection: Boolean,
    val replacement: String
)

/**
 * Non-blocking passive Chinese reconversion overlay for standard Android text editors.
 *
 * Activated only on external cursor/selection changes while idle in Chinese mode (strictly
 * disabled in terminals, password fields, incognito mode, and while composing or handwriting).
 */
internal class ChineseReconversionOverlay(
    private val indexProvider: () -> ChineseReconversionIndex? = { LiteBundledResources.defaultReconversionIndex() }
) {
    private var activeMatch: ReconversionMatch? = null

    val hasActiveMatch: Boolean
        get() = activeMatch != null

    fun isEligible(ctx: ReconversionContext): Boolean = ctx.sinkSupportsComposing &&
        ctx.derived.activeMode != InputMode.ENGLISH &&
        ctx.derived.panel == KeyboardPanel.PRIMARY &&
        !ctx.derived.drawerOpen &&
        !ctx.chordActive &&
        !ctx.handwritingShowing &&
        !ctx.prefs.incognito &&
        !ctx.editorContext.incognito &&
        !ctx.editorContext.isPassword &&
        ctx.derived.fieldKind != FieldKind.PASSWORD &&
        ctx.derived.fieldKind != FieldKind.TERMINAL

    fun updateFromSurrounding(surrounding: EditorSurroundingText?, ctx: ReconversionContext): Boolean {
        val next = if (surrounding != null && isEligible(ctx)) {
            indexProvider()?.lookup(
                textBeforeCursor = surrounding.textBeforeCursor,
                selectedText = surrounding.selectedText,
                variant = ctx.prefs.variant,
                maxCandidates = MAX_CANDIDATES
            )
        } else {
            null
        }
        val changed = next != activeMatch
        activeMatch = next
        return changed
    }

    fun clear(): Boolean {
        val had = activeMatch != null
        activeMatch = null
        return had
    }

    fun hasActiveCandidates(engineSnap: EngineSnapshot, ctx: ReconversionContext): Boolean = activeMatch != null &&
        !engineSnap.isComposing &&
        engineSnap.candidates.isEmpty() &&
        isEligible(ctx)

    fun effectiveSnapshot(engineSnap: EngineSnapshot, ctx: ReconversionContext): EngineSnapshot {
        val match = activeMatch ?: return engineSnap
        if (engineSnap.isComposing || engineSnap.candidates.isNotEmpty() || !isEligible(ctx)) {
            return engineSnap
        }
        return EngineSnapshot(
            mode = ctx.derived.activeMode,
            schemaId = engineSnap.schemaId,
            variant = ctx.prefs.variant,
            isComposing = false,
            preedit = "",
            composingText = "",
            candidates = match.candidates.mapIndexed { idx, word -> CandidateItem(text = word, indexOnPage = idx) },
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
        ctx: ReconversionContext
    ): Pair<List<WindowCandidateItem>, Boolean> {
        val match = activeMatch ?: return windowItems to hasMore
        if (engineSnap.isComposing || engineSnap.candidates.isNotEmpty() || !isEligible(ctx)) {
            return windowItems to hasMore
        }
        val items = match.candidates.mapIndexed { idx, word ->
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

    fun consumeSelection(index: Int, ctx: ReconversionContext): ReconversionCommit? {
        val match = activeMatch ?: return null
        val chosen = match.candidates.getOrNull(index) ?: return null
        activeMatch = null
        if (!isEligible(ctx)) return null
        return ReconversionCommit(
            targetText = match.targetText,
            isSelection = match.isSelection,
            replacement = chosen
        )
    }

    private companion object {
        private const val MAX_CANDIDATES: Int = 12
    }
}
