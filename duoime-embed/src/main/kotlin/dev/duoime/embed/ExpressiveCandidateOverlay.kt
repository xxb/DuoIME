// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import android.graphics.Paint
import dev.duoime.core.layout.ExpressiveCatalog
import dev.duoime.core.layout.ExpressiveTriggerCatalog
import dev.duoime.core.model.CandidateItem
import dev.duoime.core.model.DerivedKeyboardState
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.EngineSnapshot
import dev.duoime.core.model.FieldKind
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.Language
import dev.duoime.core.model.WindowCandidateItem
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

internal fun createExpressiveRecentsTracker(
    config: KeyboardControllerConfig,
    callbacks: KeyboardHostCallbacks
): ExpressiveRecentsTracker = ExpressiveRecentsTracker(
    initialEmojis = config.initialRecentEmojis,
    initialKaomoji = config.initialRecentKaomoji,
    sinkDispatcher = config.sinkDispatcher,
    onEmojiUsed = callbacks.onEmojiUsed,
    onKaomojiUsed = callbacks.onKaomojiUsed
)

internal class ExpressiveRecentsTracker(
    initialEmojis: List<String>,
    initialKaomoji: List<String>,
    private val sinkDispatcher: CoroutineDispatcher,
    private val onEmojiUsed: (String) -> Unit,
    private val onKaomojiUsed: (String) -> Unit
) {
    fun toHooks(): ExpressiveRecentsHooks = ExpressiveRecentsHooks(::recentEmojis, ::recentKaomoji, ::recordIfAllowed)
    var recentEmojis: List<String> = ExpressiveCatalog.sanitizeRecentExpressive(
        initialEmojis,
        ExpressiveCatalog.MAX_RECENT_EMOJIS,
        ExpressiveCatalog::isKnownEmoji
    )
        private set

    var recentKaomoji: List<String> = ExpressiveCatalog.sanitizeRecentExpressive(
        initialKaomoji,
        ExpressiveCatalog.MAX_RECENT_KAOMOJI,
        ExpressiveCatalog::isKnownKaomoji
    )
        private set

    suspend fun recordIfAllowed(text: String, effectiveIncognito: Boolean) {
        if (effectiveIncognito) return
        when {
            ExpressiveCatalog.isKnownEmoji(text) -> {
                recentEmojis = ExpressiveCatalog.recordRecentExpressive(
                    recentEmojis,
                    text,
                    ExpressiveCatalog.MAX_RECENT_EMOJIS,
                    ExpressiveCatalog::isKnownEmoji
                )
                withContext(sinkDispatcher) { onEmojiUsed(text) }
            }
            ExpressiveCatalog.isKnownKaomoji(text) -> {
                recentKaomoji = ExpressiveCatalog.recordRecentExpressive(
                    recentKaomoji,
                    text,
                    ExpressiveCatalog.MAX_RECENT_KAOMOJI,
                    ExpressiveCatalog::isKnownKaomoji
                )
                withContext(sinkDispatcher) { onKaomojiUsed(text) }
            }
        }
    }
}

internal sealed interface ExpressiveOverlaySelection {
    data class CommitInjectedExpressive(val text: String) : ExpressiveOverlaySelection

    data class ForwardToPrevious(val index: Int) : ExpressiveOverlaySelection
}

internal class ExpressiveRecentsHooks(
    val recentEmojis: () -> List<String> = { emptyList() },
    val recentKaomoji: () -> List<String> = { emptyList() },
    val onCommitted: suspend (text: String, effectiveIncognito: Boolean) -> Unit = { _, _ -> }
)

internal object AndroidEmojiGlyphChecker {
    private const val BASELINE_EMOJI: String = "\uD83D\uDE00"
    private val paint = ThreadLocal.withInitial { Paint() }
    private val cache = ConcurrentHashMap<String, Boolean>()

    @Volatile
    private var baselineChecked: Boolean = false

    @Volatile
    private var glyphCheckOperational: Boolean = false

    fun isSupported(emoji: String): Boolean {
        if (!isOperational()) return true
        return cache.computeIfAbsent(emoji, ::queryHasGlyph)
    }

    private fun isOperational(): Boolean {
        if (baselineChecked) return glyphCheckOperational
        synchronized(this) {
            if (!baselineChecked) {
                glyphCheckOperational = queryHasGlyph(BASELINE_EMOJI)
                baselineChecked = true
            }
        }
        return glyphCheckOperational
    }

    private fun queryHasGlyph(text: String): Boolean = runCatching {
        paint.get()?.hasGlyph(text) ?: false
    }.getOrDefault(false)
}

/**
 * Pure-Kotlin trailing expressive candidate overlay for Pinyin & Chinese word triggers.
 *
 * Works uniformly across Rime and Lite engines and across 26-key, T9, and Xiaohe Shuangpin:
 * - Inserts matched Emoji & Kaomoji after the top Chinese candidates ([INSERT_OFFSET] = 4, never
 *   displacing index 0 / Spacebar).
 * - Suppresses injection for the remainder of the current composition after a partial selection,
 *   locked T9 syllables, or confirmed Chinese prefix segment so `engine.reset()` on expressive
 *   commit never discards already-confirmed text.
 */
internal class ExpressiveCandidateOverlay(
    private val isEmojiSupported: (String) -> Boolean = AndroidEmojiGlyphChecker::isSupported
) {
    private var suppressedForCurrentComposition: Boolean = false

    fun suppressForCurrentComposition() {
        suppressedForCurrentComposition = true
    }

    fun clearSuppression() {
        suppressedForCurrentComposition = false
    }

    fun syncWithEngineSnapshot(engineSnap: EngineSnapshot, derived: DerivedKeyboardState) {
        if (!engineSnap.isComposing || derived.effectiveLanguage != Language.CHINESE) {
            suppressedForCurrentComposition = false
            return
        }
        if (engineSnap.lockedSyllables.isNotEmpty() || hasConfirmedPrefixSegment(engineSnap)) {
            suppressedForCurrentComposition = true
        }
    }

    @Suppress("LongParameterList")
    fun augmentSnapshot(
        baseSnap: EngineSnapshot,
        rawEngineSnap: EngineSnapshot,
        derived: DerivedKeyboardState,
        editorContext: EditorContext,
        recentEmojis: List<String>,
        recentKaomoji: List<String>
    ): EngineSnapshot {
        if (baseSnap.pageIndex != 0 || baseSnap.candidates.isEmpty()) return baseSnap
        val injected = resolveInjected(
            existingTexts = baseSnap.candidates.map { it.text },
            rawEngineSnap = rawEngineSnap,
            derived = derived,
            editorContext = editorContext,
            recentEmojis = recentEmojis,
            recentKaomoji = recentKaomoji
        )
        if (injected.isEmpty()) return baseSnap

        val offset = minOf(INSERT_OFFSET, baseSnap.candidates.size).coerceAtLeast(1)
        val merged = ArrayList<CandidateItem>(baseSnap.candidates.size + injected.size)
        for (i in 0 until offset) {
            merged.add(baseSnap.candidates[i].copy(indexOnPage = merged.size))
        }
        for (item in injected) {
            merged.add(CandidateItem(text = item, indexOnPage = merged.size))
        }
        for (i in offset until baseSnap.candidates.size) {
            merged.add(baseSnap.candidates[i].copy(indexOnPage = merged.size))
        }
        val nextHighlight = if (baseSnap.highlightedIndex >= offset) {
            baseSnap.highlightedIndex + injected.size
        } else {
            baseSnap.highlightedIndex
        }
        return baseSnap.copy(candidates = merged, highlightedIndex = nextHighlight)
    }

    @Suppress("LongParameterList")
    fun augmentWindowCandidates(
        baseWindowItems: List<WindowCandidateItem>,
        rawEngineSnap: EngineSnapshot,
        derived: DerivedKeyboardState,
        editorContext: EditorContext,
        recentEmojis: List<String>,
        recentKaomoji: List<String>,
        page0TriggerTexts: List<String>? = null
    ): List<WindowCandidateItem> {
        if (baseWindowItems.isEmpty() || baseWindowItems.first().pageIndex != 0) return baseWindowItems
        val page0Items = baseWindowItems.filter { it.pageIndex == 0 }
        val injected = resolveInjected(
            existingTexts = page0Items.map { it.text },
            rawEngineSnap = rawEngineSnap,
            derived = derived,
            editorContext = editorContext,
            recentEmojis = recentEmojis,
            recentKaomoji = recentKaomoji,
            triggerCandidateTexts = page0TriggerTexts ?: page0Items.take(2).map { it.text }
        )
        if (injected.isEmpty()) return baseWindowItems

        val offset = minOf(INSERT_OFFSET, page0Items.size).coerceAtLeast(1)
        val merged = ArrayList<WindowCandidateItem>(baseWindowItems.size + injected.size)
        for (i in 0 until offset) {
            merged.add(baseWindowItems[i].copy(globalIndex = merged.size))
        }
        for (item in injected) {
            merged.add(
                WindowCandidateItem(
                    globalIndex = merged.size,
                    pageIndex = 0,
                    indexOnPage = merged.size,
                    text = item,
                    highlighted = false
                )
            )
        }
        for (i in offset until baseWindowItems.size) {
            merged.add(baseWindowItems[i].copy(globalIndex = merged.size))
        }
        return merged
    }

    @Suppress("LongParameterList")
    fun resolvePageSelection(
        indexOnPage: Int,
        baseSnapBeforeExpressive: EngineSnapshot,
        rawEngineSnap: EngineSnapshot,
        derived: DerivedKeyboardState,
        editorContext: EditorContext,
        recentEmojis: List<String>,
        recentKaomoji: List<String>
    ): ExpressiveOverlaySelection {
        if (baseSnapBeforeExpressive.pageIndex != 0 || baseSnapBeforeExpressive.candidates.isEmpty()) {
            return ExpressiveOverlaySelection.ForwardToPrevious(indexOnPage)
        }
        val injected = resolveInjected(
            existingTexts = baseSnapBeforeExpressive.candidates.map { it.text },
            rawEngineSnap = rawEngineSnap,
            derived = derived,
            editorContext = editorContext,
            recentEmojis = recentEmojis,
            recentKaomoji = recentKaomoji
        )
        return mapSelectionIndex(indexOnPage, baseSnapBeforeExpressive.candidates.size, injected)
    }

    @Suppress("LongParameterList")
    fun resolveWindowSelection(
        globalIndex: Int,
        baseWindowItemsBeforeExpressive: List<WindowCandidateItem>,
        rawEngineSnap: EngineSnapshot,
        derived: DerivedKeyboardState,
        editorContext: EditorContext,
        recentEmojis: List<String>,
        recentKaomoji: List<String>,
        page0TriggerTexts: List<String>? = null
    ): ExpressiveOverlaySelection {
        if (baseWindowItemsBeforeExpressive.isEmpty() || baseWindowItemsBeforeExpressive.first().pageIndex != 0) {
            return ExpressiveOverlaySelection.ForwardToPrevious(globalIndex)
        }
        val page0Items = baseWindowItemsBeforeExpressive.filter { it.pageIndex == 0 }
        val injected = resolveInjected(
            existingTexts = page0Items.map { it.text },
            rawEngineSnap = rawEngineSnap,
            derived = derived,
            editorContext = editorContext,
            recentEmojis = recentEmojis,
            recentKaomoji = recentKaomoji,
            triggerCandidateTexts = page0TriggerTexts ?: page0Items.take(2).map { it.text }
        )
        return mapSelectionIndex(globalIndex, page0Items.size, injected)
    }

    private fun mapSelectionIndex(
        displayedIndex: Int,
        basePage0Count: Int,
        injected: List<String>
    ): ExpressiveOverlaySelection {
        if (injected.isEmpty()) return ExpressiveOverlaySelection.ForwardToPrevious(displayedIndex)
        val offset = minOf(INSERT_OFFSET, basePage0Count).coerceAtLeast(1)
        return when {
            displayedIndex in offset until (offset + injected.size) ->
                ExpressiveOverlaySelection.CommitInjectedExpressive(injected[displayedIndex - offset])
            displayedIndex >= offset + injected.size ->
                ExpressiveOverlaySelection.ForwardToPrevious(displayedIndex - injected.size)
            else -> ExpressiveOverlaySelection.ForwardToPrevious(displayedIndex)
        }
    }

    @Suppress("LongParameterList")
    private fun resolveInjected(
        existingTexts: List<String>,
        rawEngineSnap: EngineSnapshot,
        derived: DerivedKeyboardState,
        editorContext: EditorContext,
        recentEmojis: List<String>,
        recentKaomoji: List<String>,
        triggerCandidateTexts: List<String> = rawEngineSnap.candidates.take(2).map { it.text }
    ): List<String> {
        val blocked = suppressedForCurrentComposition ||
            derived.panel != KeyboardPanel.PRIMARY ||
            derived.effectiveLanguage != Language.CHINESE ||
            derived.fieldKind != FieldKind.TEXT ||
            editorContext.isPassword ||
            !rawEngineSnap.isComposing ||
            triggerCandidateTexts.isEmpty() ||
            rawEngineSnap.lockedSyllables.isNotEmpty() ||
            hasConfirmedPrefixSegment(rawEngineSnap)
        if (blocked) return emptyList()

        val effectiveRecentEmojis = if (derived.effectiveIncognito) emptyList() else recentEmojis
        val effectiveRecentKaomoji = if (derived.effectiveIncognito) emptyList() else recentKaomoji
        return ExpressiveTriggerCatalog.matchCandidates(
            topCandidateTexts = triggerCandidateTexts.take(2),
            rawPreedit = rawEngineSnap.preedit,
            recentEmojis = effectiveRecentEmojis,
            recentKaomoji = effectiveRecentKaomoji,
            existingTexts = existingTexts.toHashSet(),
            isEmojiSupported = isEmojiSupported
        )
    }

    private fun hasConfirmedPrefixSegment(engineSnap: EngineSnapshot): Boolean =
        engineSnap.preedit.any { it.code > MAX_ASCII_CODE } ||
            engineSnap.composingText.any { it.code > MAX_ASCII_CODE }

    private companion object {
        private const val INSERT_OFFSET: Int = 4
        private const val MAX_ASCII_CODE: Int = 0x7F
    }
}
