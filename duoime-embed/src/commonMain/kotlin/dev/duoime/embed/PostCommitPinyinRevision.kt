// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.CursorTextWindow
import dev.duoime.core.engine.EditorSurroundingText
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
