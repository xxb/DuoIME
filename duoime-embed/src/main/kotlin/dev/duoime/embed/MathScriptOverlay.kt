// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import dev.duoime.core.engine.InputSink
import dev.duoime.core.engine.TrailingDeleteResult
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.layout.MathScriptCatalog
import dev.duoime.core.model.CandidateItem
import dev.duoime.core.model.DerivedKeyboardState
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.InputMode
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.WindowCandidateItem

internal data class MathScriptContext(
    val derived: DerivedKeyboardState,
    val editorContext: EditorContext,
    val chordActive: Boolean,
    val handwritingShowing: Boolean = false
)

internal data class MathScriptCommit(
    val expectedPrefix: String,
    val replacement: String
)

internal sealed interface MathScriptComposingSelection {
    data class CommitConverted(
        val triggerText: String,
        val replacement: String
    ) : MathScriptComposingSelection

    data class ForwardToEngine(val engineIndex: Int) : MathScriptComposingSelection
}

/**
 * Pure-Kotlin quick superscript/subscript overlay triggered after typing `^` or `_` on the
 * primary keyboard:
 * - Passive mode (idle editor, English or Chinese direct text): shows quick presets immediately
 *   after `^`/`_` and live converted candidates while subsequent mappable characters are typed.
 * - Composing mode (Chinese 26-key): injects a converted candidate (e.g. `^` + `n` -> `ⁿ`) at
 *   index 1 without displacing the primary index 0 Chinese candidate.
 * - Strictly non-blocking: Space, Enter, and unmapped punctuation pass straight through untouched.
 */
internal class MathScriptOverlay {
    private var trigger: Char? = null
    private var disarmedTrigger: Char? = null
    private val directArg = StringBuilder()
    private val composingArg = StringBuilder()

    val isActive: Boolean
        get() = trigger != null

    fun isEligible(ctx: MathScriptContext): Boolean = ctx.derived.panel == KeyboardPanel.PRIMARY &&
        !ctx.derived.drawerOpen &&
        !ctx.chordActive &&
        !ctx.handwritingShowing &&
        !ctx.editorContext.isPassword &&
        ctx.derived.fieldKind !in INELIGIBLE_FIELDS

    fun onCommittedText(text: String, eligible: Boolean) {
        composingArg.clear()
        if (!eligible || text.length != 1) {
            clear()
            return
        }
        val ch = text[0]
        if (ch == disarmedTrigger) return
        disarmedTrigger = null
        val activeTrigger = trigger
        if (activeTrigger == null) {
            if (ch == SUPERSCRIPT_TRIGGER || ch == SUBSCRIPT_TRIGGER) {
                trigger = ch
                directArg.clear()
            }
            return
        }
        when {
            ch == activeTrigger && directArg.isEmpty() -> {
                clear()
                disarmedTrigger = ch
            }
            ch == SUPERSCRIPT_TRIGGER || ch == SUBSCRIPT_TRIGGER -> {
                trigger = ch
                directArg.clear()
            }
            directArg.length < MAX_DIRECT_ARG_LEN && convertChar(activeTrigger, ch) != null -> {
                directArg.append(ch)
            }
            else -> clear()
        }
    }

    fun onEngineKey(keysym: Int, mask: Int, derived: DerivedKeyboardState, eligible: Boolean) {
        val activeTrigger = trigger ?: run {
            disarmedTrigger = null
            return
        }
        if (mask != 0 || directArg.isNotEmpty() || !eligible || derived.activeMode != InputMode.PINYIN_26) {
            clear()
            return
        }
        val ch = KeyCodes.charForKeysym(keysym)
        if (ch != null &&
            ch in 'a'..'z' &&
            composingArg.length < MAX_COMPOSING_ARG_LEN &&
            convertChar(activeTrigger, ch) != null
        ) {
            composingArg.append(ch)
        } else {
            clear()
        }
    }

    fun onComposingBackspace() {
        if (composingArg.isNotEmpty()) {
            composingArg.deleteCharAt(composingArg.length - 1)
        }
    }

    fun onNonComposingBackspace() {
        if (trigger == null) {
            disarmedTrigger = null
            return
        }
        if (directArg.isNotEmpty()) {
            directArg.deleteCharAt(directArg.length - 1)
        } else {
            clear()
        }
    }

    fun clear(): Boolean {
        val had = trigger != null
        trigger = null
        disarmedTrigger = null
        directArg.clear()
        composingArg.clear()
        return had
    }

    fun syncWithEngineSnapshot(engineSnap: EngineSnapshot) {
        if (!engineSnap.isComposing) {
            if (composingArg.isNotEmpty()) clear()
        } else if (engineSnap.lockedSyllables.isNotEmpty() || hasConfirmedPrefix(engineSnap)) {
            clear()
        }
    }

    fun currentPassiveCandidates(ctx: MathScriptContext): List<String> {
        val activeTrigger = trigger ?: return emptyList()
        if (!isEligible(ctx)) return emptyList()
        if (directArg.isEmpty()) {
            return if (activeTrigger == SUPERSCRIPT_TRIGGER) {
                MathScriptCatalog.QUICK_SUPERSCRIPTS
            } else {
                MathScriptCatalog.QUICK_SUBSCRIPTS
            }
        }
        return convertString(activeTrigger, directArg.toString())?.let(::listOf).orEmpty()
    }

    fun hasActivePassiveCandidates(engineSnap: EngineSnapshot, ctx: MathScriptContext): Boolean =
        !ctx.handwritingShowing &&
            !engineSnap.isComposing &&
            engineSnap.candidates.isEmpty() &&
            currentPassiveCandidates(ctx).isNotEmpty()

    fun effectivePassiveSnapshot(engineSnap: EngineSnapshot, ctx: MathScriptContext): EngineSnapshot {
        if (ctx.handwritingShowing || engineSnap.isComposing || engineSnap.candidates.isNotEmpty()) {
            return engineSnap
        }
        val candidates = currentPassiveCandidates(ctx)
        if (candidates.isEmpty()) return engineSnap
        return EngineSnapshot(
            mode = ctx.derived.activeMode,
            schemaId = engineSnap.schemaId,
            variant = engineSnap.variant,
            isComposing = false,
            preedit = "",
            composingText = "",
            candidates = candidates.mapIndexed { idx, text -> CandidateItem(text = text, indexOnPage = idx) },
            highlightedIndex = -1,
            pageIndex = 0,
            hasPrevPage = false,
            hasNextPage = false
        )
    }

    fun effectivePassiveWindowCandidates(
        windowItems: List<WindowCandidateItem>,
        hasMore: Boolean,
        engineSnap: EngineSnapshot,
        ctx: MathScriptContext
    ): Pair<List<WindowCandidateItem>, Boolean> {
        if (ctx.handwritingShowing || engineSnap.isComposing || engineSnap.candidates.isNotEmpty()) {
            return windowItems to hasMore
        }
        val candidates = currentPassiveCandidates(ctx)
        if (candidates.isEmpty()) return windowItems to hasMore
        val items = candidates.mapIndexed { idx, text ->
            WindowCandidateItem(
                globalIndex = idx,
                pageIndex = 0,
                indexOnPage = idx,
                text = text,
                highlighted = false
            )
        }
        return items to false
    }

    fun consumePassiveSelection(index: Int, ctx: MathScriptContext): MathScriptCommit? {
        val activeTrigger = trigger ?: return null
        val chosen = currentPassiveCandidates(ctx).getOrNull(index) ?: return null
        val expectedPrefix = "$activeTrigger$directArg"
        clear()
        return MathScriptCommit(expectedPrefix = expectedPrefix, replacement = chosen)
    }

    fun resolveComposingCandidate(
        engineSnap: EngineSnapshot,
        ctx: MathScriptContext,
        existingTexts: List<String> = engineSnap.candidates.map { it.text }
    ): String? {
        val activeTrigger = trigger ?: return null
        val canInject = engineSnap.isComposing &&
            directArg.isEmpty() &&
            composingArg.isNotEmpty() &&
            isEligible(ctx) &&
            ctx.derived.activeMode == InputMode.PINYIN_26 &&
            engineSnap.lockedSyllables.isEmpty() &&
            !hasConfirmedPrefix(engineSnap)
        if (!canInject) return null
        val converted = convertString(activeTrigger, composingArg.toString()) ?: return null
        return converted.takeIf { it !in existingTexts }
    }

    fun augmentComposingSnapshot(engineSnap: EngineSnapshot, ctx: MathScriptContext): EngineSnapshot {
        if (engineSnap.pageIndex != 0) return engineSnap
        val injected = resolveComposingCandidate(engineSnap, ctx) ?: return engineSnap
        val offset = minOf(COMPOSING_INSERT_OFFSET, engineSnap.candidates.size)
        val merged = ArrayList<CandidateItem>(engineSnap.candidates.size + 1)
        for (i in 0 until offset) {
            merged.add(engineSnap.candidates[i].copy(indexOnPage = merged.size))
        }
        merged.add(CandidateItem(text = injected, indexOnPage = merged.size))
        for (i in offset until engineSnap.candidates.size) {
            merged.add(engineSnap.candidates[i].copy(indexOnPage = merged.size))
        }
        val nextHighlight = if (engineSnap.highlightedIndex >= offset) {
            engineSnap.highlightedIndex + 1
        } else {
            engineSnap.highlightedIndex
        }
        return engineSnap.copy(candidates = merged, highlightedIndex = nextHighlight)
    }

    fun augmentComposingWindowCandidates(
        windowItems: List<WindowCandidateItem>,
        engineSnap: EngineSnapshot,
        ctx: MathScriptContext
    ): List<WindowCandidateItem> {
        if (windowItems.isEmpty() && engineSnap.pageIndex != 0) return windowItems
        if (windowItems.isNotEmpty() && windowItems.first().pageIndex != 0) return windowItems
        val page0Texts = windowItems.asSequence().filter { it.pageIndex == 0 }.map { it.text }.toList()
        val injected = resolveComposingCandidate(engineSnap, ctx, page0Texts) ?: return windowItems
        val offset = minOf(COMPOSING_INSERT_OFFSET, windowItems.size)
        val merged = ArrayList<WindowCandidateItem>(windowItems.size + 1)
        for (i in 0 until offset) {
            merged.add(windowItems[i].copy(globalIndex = merged.size))
        }
        merged.add(
            WindowCandidateItem(
                globalIndex = merged.size,
                pageIndex = 0,
                indexOnPage = merged.size,
                text = injected,
                highlighted = false
            )
        )
        for (i in offset until windowItems.size) {
            merged.add(windowItems[i].copy(globalIndex = merged.size))
        }
        return merged
    }

    fun resolveComposingPageSelection(
        indexOnPage: Int,
        engineSnap: EngineSnapshot,
        ctx: MathScriptContext
    ): MathScriptComposingSelection {
        if (engineSnap.pageIndex != 0) return MathScriptComposingSelection.ForwardToEngine(indexOnPage)
        val injected = resolveComposingCandidate(engineSnap, ctx)
            ?: return MathScriptComposingSelection.ForwardToEngine(indexOnPage)
        return mapComposingSelection(indexOnPage, engineSnap.candidates.size, injected)
    }

    fun resolveComposingWindowSelection(
        globalIndex: Int,
        windowItems: List<WindowCandidateItem>,
        engineSnap: EngineSnapshot,
        ctx: MathScriptContext
    ): MathScriptComposingSelection {
        if (windowItems.isEmpty() && engineSnap.pageIndex != 0) {
            return MathScriptComposingSelection.ForwardToEngine(globalIndex)
        }
        if (windowItems.isNotEmpty() && windowItems.first().pageIndex != 0) {
            return MathScriptComposingSelection.ForwardToEngine(globalIndex)
        }
        val page0Texts = windowItems.asSequence().filter { it.pageIndex == 0 }.map { it.text }.toList()
        val injected = resolveComposingCandidate(engineSnap, ctx, page0Texts)
            ?: return MathScriptComposingSelection.ForwardToEngine(globalIndex)
        return mapComposingSelection(globalIndex, windowItems.size, injected)
    }

    private fun mapComposingSelection(
        displayedIndex: Int,
        baseSize: Int,
        injected: String
    ): MathScriptComposingSelection {
        val activeTrigger = trigger ?: return MathScriptComposingSelection.ForwardToEngine(displayedIndex)
        val offset = minOf(COMPOSING_INSERT_OFFSET, baseSize)
        return when {
            displayedIndex == offset ->
                MathScriptComposingSelection.CommitConverted(
                    triggerText = activeTrigger.toString(),
                    replacement = injected
                )
            displayedIndex > offset -> MathScriptComposingSelection.ForwardToEngine(displayedIndex - 1)
            else -> MathScriptComposingSelection.ForwardToEngine(displayedIndex)
        }
    }

    private fun convertChar(activeTrigger: Char, ch: Char): Char? = if (activeTrigger == SUPERSCRIPT_TRIGGER) {
        MathScriptCatalog.superscriptCharOf(ch)
    } else {
        MathScriptCatalog.subscriptCharOf(ch)
    }

    private fun convertString(activeTrigger: Char, raw: String): String? = if (activeTrigger == SUPERSCRIPT_TRIGGER) {
        MathScriptCatalog.toSuperscript(raw)
    } else {
        MathScriptCatalog.toSubscript(raw)
    }

    private fun hasConfirmedPrefix(engineSnap: EngineSnapshot): Boolean =
        engineSnap.preedit.any { it.code > MAX_ASCII_CODE } ||
            engineSnap.composingText.any { it.code > MAX_ASCII_CODE }

    private companion object {
        private const val SUPERSCRIPT_TRIGGER: Char = '^'
        private const val SUBSCRIPT_TRIGGER: Char = '_'
        private const val MAX_DIRECT_ARG_LEN: Int = 12
        private const val MAX_COMPOSING_ARG_LEN: Int = 3
        private const val COMPOSING_INSERT_OFFSET: Int = 1
        private const val MAX_ASCII_CODE: Int = 0x7F
        private val INELIGIBLE_FIELDS: Set<FieldKind> = setOf(
            FieldKind.PASSWORD,
            FieldKind.TERMINAL,
            FieldKind.URI,
            FieldKind.EMAIL
        )
    }
}

internal fun applyMathScriptTrailingReplacement(sink: InputSink, expectedPrefix: String, replacement: String): String =
    when (sink.deleteTrailingText(expectedPrefix)) {
        TrailingDeleteResult.DELETED -> {
            sink.commitText(replacement)
            replacement
        }
        TrailingDeleteResult.ABORTED -> ""
        TrailingDeleteResult.UNSUPPORTED -> {
            val count = expectedPrefix.codePointCount(0, expectedPrefix.length)
            if (sink.replaceBackwardAndCommit(count, replacement)) replacement else ""
        }
    }
