// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.rime

internal data class ConfirmedT9Segment(
    val text: String,
    val priorRawDigits: String,
    val priorLocked: List<String>
)

internal data class T9SelectionOutcome(
    val commitText: String?,
    val needsReplay: Boolean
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
        if (confirmedSegments.isNotEmpty()) {
            val popped = confirmedSegments.removeAt(confirmedSegments.lastIndex)
            rawDigits.clear()
            rawDigits.append(popped.priorRawDigits)
            locked.clear()
            locked.addAll(popped.priorLocked)
            trimInvalidLockedPrefix()
            return true
        }
        return false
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

    /**
     * Re-synchronizes local T9 digit/lock/confirmed-segment state after Rime handles candidate
     * selection or commit:
     * - Non-empty [committedText]: prepends any stacked confirmed prefix, clears confirmed segments,
     *   and either clears completely (`!postSnapshot.isComposing`) or syncs the remaining tail
     *   (immediate partial-commit mode).
     * - In-composition confirmed Hanzi prefix (`committedText` empty and [postSnapshot.preedit]
     *   contains non-ASCII): splits strictly from `postSnapshot.preedit` (never falling back to
     *   `postSnapshot.rawInput`), pushes a [ConfirmedT9Segment], replaces `rawDigits`/`locked`
     *   with the remaining tail, and requests a clean native replay (`needsReplay = true`) — or
     *   commits the combined prefix immediately if no uncommitted tail remains.
     */
    fun syncAfterSelection(committedText: String?, postSnapshot: RimeNativeSnapshot?): T9SelectionOutcome {
        if (!committedText.isNullOrEmpty()) {
            return syncAfterCommit(committedText, postSnapshot)
        }
        if (postSnapshot == null || !postSnapshot.isComposing) {
            clear()
            return T9SelectionOutcome(commitText = null, needsReplay = false)
        }
        if (hasNonAsciiConfirmedPrefix(postSnapshot.preedit)) {
            return syncAfterInCompositionConfirm(postSnapshot.preedit)
        }
        val trailingAscii = extractTrailingUncommittedInput(postSnapshot.preedit, postSnapshot.rawInput)
        replaceDigitsFromTrailing(trailingAscii)
        return T9SelectionOutcome(commitText = null, needsReplay = false)
    }

    private fun syncAfterCommit(committedText: String, postSnapshot: RimeNativeSnapshot?): T9SelectionOutcome {
        val combinedCommit = confirmedPrefixText() + committedText
        if (postSnapshot == null || !postSnapshot.isComposing) {
            clear()
            return T9SelectionOutcome(commitText = combinedCommit, needsReplay = false)
        }
        confirmedSegments.clear()
        val trailingAscii = extractTrailingUncommittedInput(postSnapshot.preedit, postSnapshot.rawInput)
        if (trailingAscii.isEmpty()) {
            clear()
        } else {
            replaceDigitsFromTrailing(trailingAscii)
        }
        return T9SelectionOutcome(commitText = combinedCommit, needsReplay = false)
    }

    private fun syncAfterInCompositionConfirm(preedit: String): T9SelectionOutcome {
        val (confirmedPart, trailingAscii) = splitConfirmedPreedit(preedit)
        val priorDigits = rawDigits.toString()
        val priorLocked = locked.toList()
        if (confirmedPart.isNotEmpty()) {
            confirmedSegments.add(
                ConfirmedT9Segment(
                    text = confirmedPart,
                    priorRawDigits = priorDigits,
                    priorLocked = priorLocked
                )
            )
        }
        if (trailingAscii.isEmpty()) {
            val combined = consumeConfirmedPrefix()
            return T9SelectionOutcome(commitText = combined, needsReplay = true)
        }
        replaceDigitsFromTrailing(trailingAscii)
        if (rawDigits.isEmpty()) {
            val combined = consumeConfirmedPrefix()
            return T9SelectionOutcome(commitText = combined, needsReplay = true)
        }
        return T9SelectionOutcome(commitText = null, needsReplay = true)
    }

    private fun replaceDigitsFromTrailing(trailingAscii: String) {
        val (nextDigits, nextLocked) = parseTrailingSegments(trailingAscii)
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
        val trailingAscii = trimmed.substring(splitIdx).trim().replace(' ', '\'').lowercase()
        return confirmedPart to trailingAscii
    }

    private fun hasNonAsciiConfirmedPrefix(preedit: String): Boolean = preedit.any { ch ->
        ch !in 'a'..'z' && ch !in 'A'..'Z' && ch !in '0'..'9' && ch != '\'' && ch != ' '
    }

    private fun isTrailingUncommittedChar(ch: Char): Boolean =
        ch in 'a'..'z' || ch in 'A'..'Z' || ch in '2'..'9' || ch == '\'' || ch == ' '

    private fun parseTrailingSegments(trailingAscii: String): Pair<String, List<String>> {
        val nextDigits = StringBuilder()
        val nextLocked = ArrayList<String>()
        var acceptingLocks = true
        for (segment in trailingAscii.split('\'')) {
            if (segment.isEmpty()) continue
            if (acceptingLocks && isValidLockedSyllable(segment)) {
                nextLocked.add(segment)
                nextDigits.append(T9PinyinSyllableTable.toT9Digits(segment))
            } else {
                acceptingLocks = false
                appendDigitsFromSegment(segment, nextDigits)
            }
        }
        return nextDigits.toString() to nextLocked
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
            val tail = trimmedPreedit.substring(idx).trim().replace(' ', '\'').lowercase()
            if (tail.isNotEmpty()) return tail
        }
        return rawInput.trim().lowercase()
    }

    companion object {
        private const val MAX_SYLLABLE_LENGTH: Int = 6
        private const val MAX_RAIL_OPTIONS: Int = 12
    }
}
