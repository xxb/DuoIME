// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.voice

import dev.duoime.core.model.ChineseVariant

/**
 * Pure-JVM transcript sanitizer and strict single-pass OpenCC S2T coordinator.
 *
 * Because OpenCC `s2t.tsv` is non-idempotent (e.g. `干扰 -> 干擾 -> 幹擾`), every voice transcript
 * MUST keep its cleaned pre-S2T form as canonical and pass through [applySinglePassVariant] at most
 * once — skipping S2T completely when Stage-2 LLM polish already produced Traditional output.
 */
public object VoiceTranscriptPostProcessor {
    private val SPECIAL_TAG_REGEX = Regex("""<\|[^|>]*\|>""")
    private val FORMAT_CHAR_REGEX = Regex("""\p{Cf}""")
    private val CONTROL_CHAR_REGEX = Regex("""\p{Cc}""")
    private val MULTI_SPACE_REGEX = Regex(""" {2,}""")

    /**
     * Defensively strips ASR metadata tags (such as SenseVoice `<|zh|>`, `<|NEUTRAL|>`,
     * `<|Speech|>`, `<|withitn|>`), strips invisible bidi/format characters (`\p{Cf}`), replaces
     * control characters with single ASCII spaces, trims leading/trailing whitespace, and removes
     * auto-appended sentence-final periods (`。` / standalone `.`) while preserving internal
     * punctuation, ellipses (`...` / `……`), initialisms (`U.S.`), `?`/`？`, and `!`/`！`.
     */
    public fun cleanRawTranscript(raw: String): String {
        if (raw.isEmpty()) return ""
        val withoutTags = SPECIAL_TAG_REGEX.replace(raw, "")
        val withoutFormat = FORMAT_CHAR_REGEX.replace(withoutTags, "")
        val withoutControls = CONTROL_CHAR_REGEX.replace(withoutFormat, " ")
        val normalized = MULTI_SPACE_REGEX.replace(withoutControls, " ").trim()
        return stripTrailingPeriod(normalized)
    }

    private fun stripTrailingPeriod(text: String): String {
        if (text.isEmpty()) return ""
        return when (text.last()) {
            '。', '｡' -> text.dropLast(1).trimEnd()
            '.' -> {
                val prevIsDot = text.length >= 2 && text[text.lastIndex - 1] == '.'
                val isInitialism = text.length >= 3 &&
                    text[text.lastIndex - 1].isLetter() &&
                    text[text.lastIndex - 2] == '.'
                if (prevIsDot || isInitialism) text else text.dropLast(1).trimEnd()
            }
            else -> text
        }
    }

    /**
     * Applies [s2tTransform] at most once on [cleanedText] when [targetVariant] is
     * [ChineseVariant.TRADITIONAL] and [alreadyInTargetVariant] is `false`.
     */
    public fun applySinglePassVariant(
        cleanedText: String,
        targetVariant: ChineseVariant,
        alreadyInTargetVariant: Boolean = false,
        s2tTransform: ((String) -> String)? = null
    ): String {
        if (cleanedText.isEmpty()) return ""
        if (targetVariant != ChineseVariant.TRADITIONAL || alreadyInTargetVariant || s2tTransform == null) {
            return cleanedText
        }
        return s2tTransform(cleanedText)
    }

    /**
     * Convenience pipeline cleaning raw ASR output and formatting it in a single pass for
     * [targetVariant].
     */
    public fun processRawTranscript(
        raw: String,
        targetVariant: ChineseVariant,
        s2tTransform: ((String) -> String)? = null
    ): Pair<String, String> {
        val canonical = cleanRawTranscript(raw)
        val display = applySinglePassVariant(
            cleanedText = canonical,
            targetVariant = targetVariant,
            alreadyInTargetVariant = false,
            s2tTransform = s2tTransform
        )
        return canonical to display
    }
}
