// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.rime

import dev.duoime.core.engine.EngineKeyEvent
import dev.duoime.core.layout.KeyCodes
import dev.duoime.core.model.KeyProcessResult

internal data class T9AppliedOutcome(
    val result: KeyProcessResult,
    val snapshotForPublish: RimeNativeSnapshot?
)

/**
 * Coordinates incremental T9 digit/delimiter updates, syllable-rail tail rewrites, and
 * segment-boundary backspace rewinds against `librime` while preserving confirmed Hanzi
 * segments inside the native composition until commit.
 */
internal class T9NativeCompositionHelper(
    private val bridge: RimeNativeBridge,
    private val coordinator: T9SyllableCoordinator
) {
    private var cachedDisplayKey: String = ""
    private var cachedDisplayTail: String = ""

    fun clearDisplayCache() {
        cachedDisplayKey = ""
        cachedDisplayTail = ""
    }
    fun isSyntheticConfirmedPrefixOnly(sessionId: Long, nativeSnap: RimeNativeSnapshot? = null): Boolean {
        if (!coordinator.hasConfirmedPrefix || coordinator.hasPendingDigits) return false
        val snap = nativeSnap ?: bridge.getSnapshot(sessionId)
        return snap == null || !snap.isComposing || snap.candidateTexts.isEmpty()
    }

    fun currentConfirmedInputLen(sessionId: Long): Int {
        if (!coordinator.hasNativeConfirmedPrefix) return 0
        val rawLen = bridge.getSnapshot(sessionId)?.rawInput?.length ?: 0
        val tailLen = coordinator.buildReplaySequence().length
        return (rawLen - tailLen).coerceAtLeast(0)
    }

    fun selectSyntheticConfirmedPrefix(sessionId: Long, indexOnPage: Int): KeyProcessResult {
        if (indexOnPage != 0) return KeyProcessResult.PassThrough
        return KeyProcessResult.CommitText(commitNativeOrSyntheticPrefix(sessionId))
    }

    fun handleSelectionAfterCandidate(
        sessionId: Long,
        commit: String?,
        snap: RimeNativeSnapshot?,
        priorConfirmedLen: Int
    ): T9AppliedOutcome {
        val outcome = coordinator.syncAfterSelection(commit, snap, priorConfirmedLen)
        return applyOutcome(sessionId, outcome, snap)
    }

    fun syncTail(sessionId: Long, hadNativeTail: Boolean) {
        if (!coordinator.hasNativeConfirmedPrefix) {
            replayToRime(sessionId)
            return
        }
        if (hadNativeTail) {
            bridge.processKey(sessionId, KeyCodes.KEYSYM_ESCAPE, 0)
            val afterClear = bridge.getSnapshot(sessionId)
            if (afterClear == null || !afterClear.isComposing) {
                coordinator.markConfirmedDetached()
                replayToRime(sessionId)
                return
            }
        }
        pushSequence(sessionId, coordinator.buildReplaySequence())
    }

    fun resolveCompositePreedit(
        nativePreedit: String,
        isComposing: Boolean,
        highlightedComment: String? = null,
        pageIndex: Int = 0
    ): String {
        if (!isComposing) {
            clearDisplayCache()
            return ""
        }
        val (nativeConfirmed, nativeTrailingAscii) = coordinator.splitConfirmedAndTrailing(nativePreedit)
        val confirmedPrefix = when {
            coordinator.hasConfirmedPrefix && !coordinator.hasNativeConfirmedPrefix ->
                coordinator.confirmedPrefixText() + nativeConfirmed
            coordinator.hasConfirmedPrefix ->
                nativeConfirmed.ifEmpty { coordinator.confirmedPrefixText() }
            else -> nativeConfirmed
        }
        val decodedTail = if (coordinator.hasPendingDigits) {
            resolveCachedDisplayTail(highlightedComment, pageIndex)
        } else {
            clearDisplayCache()
            T9PreeditDecoder.decodeMixedAsciiTail(nativeTrailingAscii)
        }
        return confirmedPrefix + decodedTail
    }

    private fun resolveCachedDisplayTail(highlightedComment: String?, pageIndex: Int): String {
        val key = coordinator.displayCacheKey()
        if (pageIndex > 0 && key == cachedDisplayKey && cachedDisplayTail.isNotEmpty()) {
            return cachedDisplayTail
        }
        val formatted = coordinator.formatDisplayPreedit(highlightedComment)
        if (pageIndex == 0 || key != cachedDisplayKey) {
            cachedDisplayKey = key
            cachedDisplayTail = formatted
        }
        return formatted
    }

    fun handleKey(
        sessionId: Long,
        event: EngineKeyEvent,
        processStandardKey: (Int, Int) -> KeyProcessResult
    ): KeyProcessResult = when (event.keysym) {
        KeyCodes.KEYSYM_BACKSPACE -> handleBackspace(sessionId)
        KeyCodes.KEYSYM_SPACE, KeyCodes.KEYSYM_RETURN -> handleConfirmKey(sessionId, processStandardKey)
        KeyCodes.KEYSYM_ESCAPE -> handleEscape(sessionId)
        else -> handleChar(sessionId, event, processStandardKey)
    }

    private fun handleEscape(sessionId: Long): KeyProcessResult {
        if (!coordinator.isActive) return KeyProcessResult.PassThrough
        coordinator.clear()
        clearDisplayCache()
        bridge.clearComposition(sessionId)
        return KeyProcessResult.Consumed
    }

    private fun handleBackspace(sessionId: Long): KeyProcessResult {
        if (!coordinator.isActive) return KeyProcessResult.PassThrough
        if (coordinator.hasPendingDigits) {
            coordinator.backspace()
            syncTail(sessionId, hadNativeTail = true)
            return KeyProcessResult.Consumed
        }
        val popped = coordinator.popLastConfirmedSegment() ?: return KeyProcessResult.PassThrough
        if (!coordinator.hasConfirmedPrefix || !popped.nativeConfirmed || !coordinator.hasNativeConfirmedPrefix) {
            replayToRime(sessionId)
            return KeyProcessResult.Consumed
        }
        rewindNativeTailToLength(sessionId, popped.priorNativeConfirmedInputLen)
        return KeyProcessResult.Consumed
    }

    private fun rewindNativeTailToLength(sessionId: Long, targetLen: Int) {
        var steps = 0
        while (steps++ < MAX_NATIVE_REWIND_STEPS) {
            val curSnap = bridge.getSnapshot(sessionId) ?: break
            if (!curSnap.isComposing || curSnap.rawInput.length <= targetLen) break
            val key = if (curSnap.candidateTexts.isNotEmpty()) KeyCodes.KEYSYM_ESCAPE else KeyCodes.KEYSYM_BACKSPACE
            if (!bridge.processKey(sessionId, key, 0)) break
        }
        val afterSnap = bridge.getSnapshot(sessionId)
        if (afterSnap != null && afterSnap.isComposing && afterSnap.rawInput.length == targetLen) {
            pushSequence(sessionId, coordinator.buildReplaySequence())
        } else {
            coordinator.markConfirmedDetached()
            replayToRime(sessionId)
        }
    }

    private fun handleConfirmKey(
        sessionId: Long,
        processStandardKey: (Int, Int) -> KeyProcessResult
    ): KeyProcessResult {
        if (!coordinator.isActive) return KeyProcessResult.PassThrough
        if (isSyntheticConfirmedPrefixOnly(sessionId)) {
            return KeyProcessResult.CommitText(commitNativeOrSyntheticPrefix(sessionId))
        }
        val priorConfirmedLen = currentConfirmedInputLen(sessionId)
        val res = processStandardKey(KeyCodes.KEYSYM_SPACE, 0)
        return finalizeSelection(sessionId, res, bridge.getSnapshot(sessionId), priorConfirmedLen)
    }

    private fun handleChar(
        sessionId: Long,
        event: EngineKeyEvent,
        processStandardKey: (Int, Int) -> KeyProcessResult
    ): KeyProcessResult {
        val ch = KeyCodes.charForKeysym(event.keysym)
            ?: return processStandardKey(event.keysym, event.mask)
        return when {
            ch in '2'..'9' -> {
                val prevSeq = coordinator.buildReplaySequence()
                val hadTail = coordinator.hasPendingDigits
                coordinator.appendDigit(ch)
                pushIncrementalDelta(sessionId, prevSeq, hadTail)
                KeyProcessResult.Consumed
            }
            (ch == '\'' || ch == '1') && coordinator.isActive -> {
                val prevSeq = coordinator.buildReplaySequence()
                val hadTail = coordinator.hasPendingDigits
                if (coordinator.appendDelimiter()) {
                    pushIncrementalDelta(sessionId, prevSeq, hadTail)
                }
                KeyProcessResult.Consumed
            }
            ch == '0' && coordinator.isActive -> handleConfirmKey(sessionId, processStandardKey)
            else -> handleOtherChar(sessionId, event, ch, processStandardKey)
        }
    }

    private fun handleOtherChar(
        sessionId: Long,
        event: EngineKeyEvent,
        ch: Char,
        processStandardKey: (Int, Int) -> KeyProcessResult
    ): KeyProcessResult {
        if (isSyntheticConfirmedPrefixOnly(sessionId)) {
            if (ch in 'A'..'Z') return KeyProcessResult.PassThrough
            val prefix = commitNativeOrSyntheticPrefix(sessionId)
            val punctRes = processStandardKey(event.keysym, event.mask)
            val suffix = when (punctRes) {
                is KeyProcessResult.CommitText -> punctRes.text
                KeyProcessResult.PassThrough -> ch.toString()
                KeyProcessResult.Consumed -> ""
            }
            return KeyProcessResult.CommitText(prefix + suffix)
        }
        val priorConfirmedLen = currentConfirmedInputLen(sessionId)
        val res = processStandardKey(event.keysym, event.mask)
        return if (res is KeyProcessResult.PassThrough) {
            KeyProcessResult.PassThrough
        } else {
            finalizeSelection(sessionId, res, bridge.getSnapshot(sessionId), priorConfirmedLen)
        }
    }

    private fun finalizeSelection(
        sessionId: Long,
        nativeResult: KeyProcessResult,
        postSnap: RimeNativeSnapshot?,
        priorConfirmedInputLen: Int
    ): KeyProcessResult {
        val nativeCommit = (nativeResult as? KeyProcessResult.CommitText)?.text
        val outcome = coordinator.syncAfterSelection(nativeCommit, postSnap, priorConfirmedInputLen)
        val applied = applyOutcome(sessionId, outcome, postSnap)
        return if (applied.result is KeyProcessResult.Consumed && nativeResult is KeyProcessResult.PassThrough) {
            KeyProcessResult.PassThrough
        } else {
            applied.result
        }
    }

    private fun applyOutcome(
        sessionId: Long,
        outcome: T9SelectionOutcome,
        postSnap: RimeNativeSnapshot?
    ): T9AppliedOutcome {
        var commitText = outcome.commitText
        var snapForPublish = postSnap
        if (outcome.needsNativeCommit) {
            commitText = commitNativeComposition(sessionId, fallbackText = commitText.orEmpty())
            snapForPublish = null
        } else if (outcome.needsReplay) {
            replayToRime(sessionId)
            snapForPublish = null
        }
        val result = if (!commitText.isNullOrEmpty()) {
            KeyProcessResult.CommitText(commitText)
        } else {
            KeyProcessResult.Consumed
        }
        return T9AppliedOutcome(result = result, snapshotForPublish = snapForPublish)
    }

    private fun commitNativeOrSyntheticPrefix(sessionId: Long): String {
        val fallback = coordinator.confirmedPrefixText()
        if (coordinator.hasNativeConfirmedPrefix) {
            return commitNativeComposition(sessionId, fallback)
        }
        val committed = coordinator.consumeConfirmedPrefix()
        bridge.clearComposition(sessionId)
        return committed
    }

    private fun commitNativeComposition(sessionId: Long, fallbackText: String): String {
        bridge.commitComposition(sessionId)
        val nativeCommit = bridge.getCommitText(sessionId)
        coordinator.clear()
        if (bridge.getSnapshot(sessionId)?.isComposing == true) {
            bridge.clearComposition(sessionId)
        }
        return if (!nativeCommit.isNullOrEmpty()) nativeCommit else fallbackText
    }

    private fun pushIncrementalDelta(sessionId: Long, prevSeq: String, hadTail: Boolean) {
        val nextSeq = coordinator.buildReplaySequence()
        if (nextSeq.startsWith(prevSeq)) {
            pushSequence(sessionId, nextSeq, startIndex = prevSeq.length)
        } else {
            syncTail(sessionId, hadNativeTail = hadTail)
        }
    }

    private fun replayToRime(sessionId: Long) {
        bridge.clearComposition(sessionId)
        pushSequence(sessionId, coordinator.buildReplaySequence())
    }

    private fun pushSequence(sessionId: Long, seq: String, startIndex: Int = 0) {
        for (i in startIndex until seq.length) {
            bridge.processKey(sessionId, KeyCodes.keysymForChar(seq[i]), 0)
        }
    }

    companion object {
        private const val MAX_NATIVE_REWIND_STEPS: Int = 16
    }
}
