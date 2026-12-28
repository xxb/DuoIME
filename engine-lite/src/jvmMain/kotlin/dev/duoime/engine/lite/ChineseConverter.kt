/*
 * SPDX-License-Identifier: MIT
 * MIT License
 * Copyright (c) 2026 ShellDeck Contributors
 * Adapted for DuoIME by DuoIME Contributors (2026).
 */
package dev.duoime.engine.lite

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader

public actual class ChineseConverter actual constructor(
    charMap: Map<Char, String>,
    phraseMap: Map<String, String>,
    maxPhraseLen: Int
) {
    private val core = ChineseConverterCore(charMap, phraseMap, maxPhraseLen)

    public actual fun toTraditional(simplified: String): String = core.toTraditional(simplified)

    public actual companion object {
        public actual fun fromLines(lines: Sequence<String>): ChineseConverter {
            val (chars, phrases, maxLen) = ChineseConverterCore.parseLines(lines)
            return ChineseConverter(chars, phrases, maxLen)
        }

        public fun fromStream(inputStream: InputStream): ChineseConverter =
            BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8)).useLines(::fromLines)
    }
}
