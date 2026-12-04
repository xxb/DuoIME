// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.rime

internal data class ConfirmedT9Segment(
    val text: String,
    val priorRawDigits: String,
    val priorLocked: List<String>,
    val nativeConfirmed: Boolean = true,
    val priorNativeConfirmedInputLen: Int = 0
)

internal data class T9SelectionOutcome(
    val commitText: String?,
    val needsReplay: Boolean,
    val needsNativeCommit: Boolean = false
)

/**
 * Pure-JVM T9 syllable-rail coordinator layered over `duoime_t9.schema.yaml`'s dual `a-z` + `2-9`
 * `derive` speller.
 *
 * Maintains raw T9 digits alongside progressively locked prefix syllables (`lockedSyllables`) and
 * a stack of partially confirmed Hanzi segments ([ConfirmedT9Segment]), so locking, unlocking,
 * Backspace undo, and candidate selection continue working seamlessly on remaining uncommitted
 * digits after partial candidate selection without touching native C++/JNI code.
 */
internal class T9SyllableCoordinator {
    private val rawDigits = StringBuilder()
    private val locked = ArrayList<String>()
    private val confirmedSegments = ArrayList<ConfirmedT9Segment>()

    val isActive: Boolean
        get() = rawDigits.isNotEmpty() || confirmedSegments.isNotEmpty()

    val hasConfirmedPrefix: Boolean
        get() = confirmedSegments.isNotEmpty()

    val hasNativeConfirmedPrefix: Boolean
        get() = confirmedSegments.isNotEmpty() && confirmedSegments.all { it.nativeConfirmed }

    val hasPendingDigits: Boolean
        get() = rawDigits.isNotEmpty()

    val lockedSyllables: List<String>
        get() = locked.toList()

    fun confirmedPrefixText(): String = confirmedSegments.joinToString(separator = "") { it.text }

    fun consumeConfirmedPrefix(): String {
        val text = confirmedPrefixText()
        clear()
        return text
    }

    fun appendDigit(digit: Char): Boolean {
        if (digit !in '2'..'9') return false
        rawDigits.append(digit)
        return true
    }

    fun appendDelimiter(): Boolean {
        if (rawDigits.isEmpty() || rawDigits.last() == '\'') return false
        rawDigits.append('\'')
        return true
    }

    fun backspace(): Boolean {
        if (rawDigits.isNotEmpty()) {
            rawDigits.deleteCharAt(rawDigits.length - 1)
            trimInvalidLockedPrefix()
            return true
        }
        return popLastConfirmedSegment() != null
    }

    fun popLastConfirmedSegment(): ConfirmedT9Segment? {
        if (rawDigits.isNotEmpty() || confirmedSegments.isEmpty()) return null
        val popped = confirmedSegments.removeAt(confirmedSegments.lastIndex)
        rawDigits.clear()
        rawDigits.append(popped.priorRawDigits)
        locked.clear()
        locked.addAll(popped.priorLocked)
        trimInvalidLockedPrefix()
        return popped
    }

    fun markConfirmedDetached() {
        for (i in confirmedSegments.indices) {
            if (confirmedSegments[i].nativeConfirmed) {
                confirmedSegments[i] = confirmedSegments[i].copy(nativeConfirmed = false)
            }
        }
    }

    fun clear() {
        rawDigits.clear()
        locked.clear()
        confirmedSegments.clear()
    }

    fun currentOptions(): List<String> {
        val remaining = remainingDigitPrefix()
        if (remaining.isEmpty()) return emptyList()
        val seen = LinkedHashSet<String>()
        val maxLen = minOf(remaining.length, MAX_SYLLABLE_LENGTH)
        // Prefer exact complete syllables matching prefixes of the remaining digits (longest first,
        // down to 2-digit then 1-digit), followed by completion prefixes when still mid-syllable.
        for (len in maxLen downTo 1) {
            val slice = remaining.substring(0, len)
            T9PinyinSyllableTable.exactByDigits[slice]?.let { seen.addAll(it) }
        }
        appendPrefixCompletions(remaining, seen)
        return seen.take(MAX_RAIL_OPTIONS)
    }

    private fun appendPrefixCompletions(remaining: String, seen: MutableSet<String>) {
        if (seen.size >= MAX_RAIL_OPTIONS || remaining.length > MAX_SYLLABLE_LENGTH) return
        val candidates = T9PinyinSyllableTable.prefixByDigits[remaining] ?: return
        for (syl in candidates) {
            if (seen.size >= MAX_RAIL_OPTIONS) break
            seen.add(syl)
        }
    }

    fun lockSyllableByIndex(index: Int): Boolean {
        if (index == -1) {
            return unlockFrom(0)
        }
        val option = currentOptions().getOrNull(index) ?: return false
        return lockSyllable(option)
    }

    fun lockSyllable(syllable: String): Boolean {
        val normalized = syllable.trim().lowercase()
        if (normalized !in T9PinyinSyllableTable.validSyllables) return false
        val expectedDigits = T9PinyinSyllableTable.toT9Digits(normalized)
        val start = skipDelimiters(lockedCursorIndex())
        val remaining = remainingDigitPrefixFrom(start)
        if (remaining.isEmpty()) return false
        if (!remaining.startsWith(expectedDigits) && !expectedDigits.startsWith(remaining)) {
            return false
        }
        // If user tapped a longer completion option (e.g. "ni" while only "6" typed before "'62"),
        // insert missing digits at the end of the current unlocked segment before any delimiter.
        if (expectedDigits.length > remaining.length) {
            val missing = expectedDigits.substring(remaining.length)
            rawDigits.insert(start + remaining.length, missing)
        }
        locked.add(normalized)
        trimInvalidLockedPrefix()
        return true
    }

    fun unlockFrom(fromIndex: Int): Boolean {
        if (locked.isEmpty()) return false
        val safeIndex = fromIndex.coerceAtLeast(0)
        if (safeIndex >= locked.size) return false
        while (locked.size > safeIndex) {
            locked.removeAt(locked.lastIndex)
        }
        return true
    }

    fun buildReplaySequence(): String {
        trimInvalidLockedPrefix()
        if (rawDigits.isEmpty()) return ""
        val cursor = lockedCursorIndex()
        val tail = rawDigits.substring(cursor).trimStart('\'')
        if (locked.isEmpty()) return rawDigits.toString()
        if (tail.isEmpty()) return locked.joinToString("'")
        return "${locked.joinToString("'")}'$tail"
    }

    fun displayCacheKey(): String {
        trimInvalidLockedPrefix()
        return "${confirmedPrefixText()}|${locked.joinToString("'")}|$rawDigits"
    }

    fun formatDisplayPreedit(highlightedComment: String? = null): String {
        trimInvalidLockedPrefix()
        return T9PreeditDecoder.formatTail(
            rawDigits = rawDigits.toString(),
            lockedSyllables = locked,
            lockedCursorIndex = lockedCursorIndex(),
            highlightedComment = highlightedComment
        )
    }

    fun splitConfirmedAndTrailing(preedit: String): Pair<String, String> = splitConfirmedPreedit(preedit)

    /**
     * Re-synchronizes local T9 digit/lock/confirmed-segment state after Rime handles candidate
     * selection or commit:
     * - Non-empty [committedText]: when prior confirmed segments remained native in Rime,
     *   [committedText] already contains the full committed phrase; otherwise prepends the
     *   detached confirmed prefix. Clears confirmed segments and syncs any remaining tail.
     * - In-composition confirmed Hanzi prefix (`committedText` empty and [postSnapshot.preedit]
     *   contains non-ASCII): splits strictly from `postSnapshot.preedit` (never falling back to
     *   `postSnapshot.rawInput`), appends the newly confirmed [ConfirmedT9Segment], replaces
     *   `rawDigits`/`locked` with the remaining tail, and preserves Rime's native multi-segment
     *   composition (`needsReplay = false` when native) so `ScriptTranslator::Memorize` sees the
     *   full phrase upon final commit.
     */
    fun syncAfterSelection(
        committedText: String?,
        postSnapshot: RimeNativeSnapshot?,
        priorNativeConfirmedInputLen: Int = 0
    ): T9SelectionOutcome {
        if (!committedText.isNullOrEmpty()) {
            return syncAfterCommit(committedText, postSnapshot)
        }
        if (postSnapshot == null || !postSnapshot.isComposing) {
            clear()
            return T9SelectionOutcome(commitText = null, needsReplay = false)
        }
        if (hasNonAsciiConfirmedPrefix(postSnapshot.preedit)) {
            return syncAfterInCompositionConfirm(postSnapshot.preedit, priorNativeConfirmedInputLen)
        }
        val priorDigits = rawDigits.toString()
        val trailingAscii = extractTrailingUncommittedInput(postSnapshot.preedit, postSnapshot.rawInput)
        replaceDigitsFromTrailing(trailingAscii, priorDigits)
        return T9SelectionOutcome(commitText = null, needsReplay = false)
    }

    private fun syncAfterCommit(committedText: String, postSnapshot: RimeNativeSnapshot?): T9SelectionOutcome {
        val combinedCommit = if (hasNativeConfirmedPrefix) {
            committedText
        } else {
            confirmedPrefixText() + committedText
        }
        if (postSnapshot == null || !postSnapshot.isComposing) {
            clear()
            return T9SelectionOutcome(commitText = combinedCommit, needsReplay = false)
        }
        val priorDigits = rawDigits.toString()
        confirmedSegments.clear()
        val trailingAscii = extractTrailingUncommittedInput(postSnapshot.preedit, postSnapshot.rawInput)
        if (trailingAscii.isEmpty()) {
            clear()
        } else {
            replaceDigitsFromTrailing(trailingAscii, priorDigits)
        }
        return T9SelectionOutcome(commitText = combinedCommit, needsReplay = false)
    }

    private fun syncAfterInCompositionConfirm(preedit: String, priorNativeConfirmedInputLen: Int): T9SelectionOutcome {
        val (confirmedAll, trailingAscii) = splitConfirmedPreedit(preedit)
        val priorDigits = rawDigits.toString()
        appendConfirmedSegmentDelta(
            confirmedAll = confirmedAll,
            priorDigits = priorDigits,
            priorLocked = locked.toList(),
            priorNativeConfirmedInputLen = priorNativeConfirmedInputLen
        )
        if (trailingAscii.isEmpty()) {
            return emptyTailConfirmOutcome()
        }
        replaceDigitsFromTrailing(trailingAscii, priorDigits)
        if (rawDigits.isEmpty()) {
            return emptyTailConfirmOutcome()
        }
        val preserveNative = hasNativeConfirmedPrefix
        return T9SelectionOutcome(commitText = null, needsReplay = !preserveNative)
    }

    private fun appendConfirmedSegmentDelta(
        confirmedAll: String,
        priorDigits: String,
        priorLocked: List<String>,
        priorNativeConfirmedInputLen: Int
    ) {
        val existingNativePrefix = if (hasNativeConfirmedPrefix) confirmedPrefixText() else ""
        if (existingNativePrefix.isNotEmpty() && !confirmedAll.startsWith(existingNativePrefix)) {
            confirmedSegments.clear()
            if (confirmedAll.isNotEmpty()) {
                confirmedSegments.add(
                    ConfirmedT9Segment(
                        text = confirmedAll,
                        priorRawDigits = priorDigits,
                        priorLocked = priorLocked,
                        nativeConfirmed = false,
                        priorNativeConfirmedInputLen = priorNativeConfirmedInputLen
                    )
                )
            }
            return
        }
        val addedConfirmed = if (existingNativePrefix.isNotEmpty()) {
            confirmedAll.removePrefix(existingNativePrefix)
        } else {
            confirmedAll
        }
        if (addedConfirmed.isNotEmpty()) {
            confirmedSegments.add(
                ConfirmedT9Segment(
                    text = addedConfirmed,
                    priorRawDigits = priorDigits,
                    priorLocked = priorLocked,
                    nativeConfirmed = confirmedSegments.isEmpty() || hasNativeConfirmedPrefix,
                    priorNativeConfirmedInputLen = priorNativeConfirmedInputLen
                )
            )
        }
    }

    private fun emptyTailConfirmOutcome(): T9SelectionOutcome {
        val wasNative = hasNativeConfirmedPrefix
        val combined = consumeConfirmedPrefix()
        return T9SelectionOutcome(commitText = combined, needsReplay = !wasNative, needsNativeCommit = wasNative)
    }

    private fun replaceDigitsFromTrailing(trailingAscii: String, priorRawDigits: String) {
        val (nextDigits, nextLocked) = parseTrailingSegments(trailingAscii, priorRawDigits)
        rawDigits.clear()
        rawDigits.append(nextDigits)
        locked.clear()
        locked.addAll(nextLocked)
        trimInvalidLockedPrefix()
    }

    private fun splitConfirmedPreedit(preedit: String): Pair<String, String> {
        val trimmed = preedit.trim()
        var splitIdx = trimmed.length
        while (splitIdx > 0 && isTrailingUncommittedChar(trimmed[splitIdx - 1])) {
            splitIdx--
        }
        val confirmedPart = trimmed.substring(0, splitIdx).trim()
        val trailingAscii = trimmed.substring(splitIdx).trim().lowercase()
        return confirmedPart to trailingAscii
    }

    private fun hasNonAsciiConfirmedPrefix(preedit: String): Boolean = preedit.any { ch ->
        ch !in 'a'..'z' && ch !in 'A'..'Z' && ch !in '0'..'9' && ch != '\'' && ch != ' '
    }

    private fun isTrailingUncommittedChar(ch: Char): Boolean =
        ch in 'a'..'z' || ch in 'A'..'Z' || ch in '2'..'9' || ch == '\'' || ch == ' '

    private fun parseTrailingSegments(trailingAscii: String, priorRawDigits: String): Pair<String, List<String>> {
        val nextDigits = StringBuilder()
        val nextLocked = ArrayList<String>()
        var acceptingLocks = true
        var pendingExplicitDelimiter = false
        var idx = 0
        while (idx < trailingAscii.length) {
            val ch = trailingAscii[idx]
            if (ch == '\'' || ch == ' ') {
                if (ch == '\'') pendingExplicitDelimiter = true
                idx++
                continue
            }
            val start = idx
            while (idx < trailingAscii.length && trailingAscii[idx] != '\'' && trailingAscii[idx] != ' ') {
                idx++
            }
            val segment = trailingAscii.substring(start, idx)
            if (acceptingLocks && isValidLockedSyllable(segment)) {
                nextLocked.add(segment)
                nextDigits.append(T9PinyinSyllableTable.toT9Digits(segment))
            } else {
                acceptingLocks = false
                if (pendingExplicitDelimiter && nextDigits.isNotEmpty() && nextDigits.last() != '\'') {
                    nextDigits.append('\'')
                }
                appendDigitsFromSegment(segment, nextDigits)
            }
            pendingExplicitDelimiter = false
        }
        val mergedDigits = mergeExplicitDelimitersFromPrior(nextDigits.toString(), priorRawDigits)
        return mergedDigits to nextLocked
    }

    private fun mergeExplicitDelimitersFromPrior(parsedDigits: String, priorRawDigits: String): String {
        if (parsedDigits.isEmpty() || priorRawDigits.isEmpty()) return parsedDigits
        val plainTarget = parsedDigits.filter { it != '\'' }
        if (plainTarget.isEmpty()) return parsedDigits
        val suffixWithDelimiters = extractMatchingDigitSuffix(priorRawDigits, plainTarget) ?: return parsedDigits
        if ('\'' !in suffixWithDelimiters) return parsedDigits
        return unionInterDigitDelimiters(plainTarget, parsedDigits, suffixWithDelimiters)
    }

    private fun extractMatchingDigitSuffix(priorRawDigits: String, plainTarget: String): String? {
        var targetIdx = plainTarget.lastIndex
        var priorIdx = priorRawDigits.lastIndex
        val reversed = StringBuilder()
        while (priorIdx >= 0 && targetIdx >= 0) {
            val ch = priorRawDigits[priorIdx]
            when {
                ch == '\'' -> {
                    if (reversed.isNotEmpty()) reversed.append('\'')
                    priorIdx--
                }
                ch == plainTarget[targetIdx] -> {
                    reversed.append(ch)
                    priorIdx--
                    targetIdx--
                }
                else -> return null
            }
        }
        return if (targetIdx < 0) reversed.reverse().toString() else null
    }

    private fun unionInterDigitDelimiters(plainTarget: String, first: String, second: String): String {
        val result = StringBuilder(plainTarget.length + 4)
        var firstIdx = 0
        var secondIdx = 0
        for (digit in plainTarget) {
            var sawDelimiter = false
            while (firstIdx < first.length && first[firstIdx] == '\'') {
                sawDelimiter = true
                firstIdx++
            }
            while (secondIdx < second.length && second[secondIdx] == '\'') {
                sawDelimiter = true
                secondIdx++
            }
            if (sawDelimiter && result.isNotEmpty()) {
                result.append('\'')
            }
            result.append(digit)
            firstIdx++
            secondIdx++
        }
        return result.toString()
    }

    private fun isValidLockedSyllable(segment: String): Boolean =
        segment.all { it in 'a'..'z' } && segment in T9PinyinSyllableTable.validSyllables

    private fun appendDigitsFromSegment(segment: String, target: StringBuilder) {
        for (ch in segment) {
            val digit = if (ch in '2'..'9') ch else T9PinyinSyllableTable.charToDigit(ch)
            if (digit != null) target.append(digit)
        }
    }

    private fun trimInvalidLockedPrefix() {
        var cursor = 0
        var validCount = 0
        for (syl in locked) {
            cursor = skipDelimiters(cursor)
            val code = T9PinyinSyllableTable.toT9Digits(syl)
            if (code.isEmpty() || cursor + code.length > rawDigits.length) break
            if (!matchesAt(cursor, code)) break
            cursor += code.length
            validCount++
        }
        while (locked.size > validCount) {
            locked.removeAt(locked.lastIndex)
        }
    }

    private fun lockedCursorIndex(): Int {
        var cursor = 0
        for (syl in locked) {
            cursor = skipDelimiters(cursor)
            cursor += T9PinyinSyllableTable.toT9Digits(syl).length
        }
        return cursor.coerceAtMost(rawDigits.length)
    }

    private fun remainingDigitPrefix(): String = remainingDigitPrefixFrom(skipDelimiters(lockedCursorIndex()))

    private fun remainingDigitPrefixFrom(start: Int): String {
        if (start >= rawDigits.length) return ""
        val sb = StringBuilder()
        var idx = start
        while (idx < rawDigits.length && rawDigits[idx] != '\'') {
            sb.append(rawDigits[idx])
            idx++
        }
        return sb.toString()
    }

    private fun skipDelimiters(from: Int): Int {
        var idx = from
        while (idx < rawDigits.length && rawDigits[idx] == '\'') {
            idx++
        }
        return idx
    }

    private fun matchesAt(offset: Int, digits: String): Boolean {
        for (i in digits.indices) {
            if (rawDigits[offset + i] != digits[i]) return false
        }
        return true
    }

    private fun extractTrailingUncommittedInput(preedit: String, rawInput: String): String {
        val trimmedPreedit = preedit.trim()
        if (trimmedPreedit.isNotEmpty()) {
            var idx = trimmedPreedit.length
            while (idx > 0 && isTrailingUncommittedChar(trimmedPreedit[idx - 1])) {
                idx--
            }
            val tail = trimmedPreedit.substring(idx).trim().lowercase()
            if (tail.isNotEmpty()) return tail
        }
        return rawInput.trim().lowercase()
    }

    companion object {
        private const val MAX_SYLLABLE_LENGTH: Int = 6
        private const val MAX_RAIL_OPTIONS: Int = 12
    }
}
