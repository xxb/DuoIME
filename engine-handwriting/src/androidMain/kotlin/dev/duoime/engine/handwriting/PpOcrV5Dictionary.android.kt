// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.handwriting

import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader

public actual class PpOcrV5Dictionary actual constructor(
    private val entries: List<String>
) {
    public actual val lineCount: Int
        get() = entries.size

    public actual val numClasses: Int
        get() = entries.size + 2

    public actual val spaceClassIndex: Int
        get() = entries.size + 1

    public actual fun tokenAt(classIndex: Int): String? = when {
        classIndex <= 0 -> null
        classIndex <= entries.size -> entries[classIndex - 1]
        classIndex == spaceClassIndex -> " "
        else -> null
    }

    public actual companion object {
        public actual fun fromLines(lines: Sequence<String>): PpOcrV5Dictionary =
            PpOcrV5Dictionary(parsePpOcrV5Lines(lines))

        public actual fun fromText(text: String): PpOcrV5Dictionary = fromLines(text.lineSequence())

        public fun fromStream(inputStream: InputStream): PpOcrV5Dictionary =
            BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8)).use { reader ->
                val tokens = ArrayList<String>(HandwritingEngineMetadata.EXPECTED_DICT_LINES)
                while (true) {
                    val line = reader.readLine() ?: break
                    val stripped = line.trimEnd('\r')
                    if (stripped.isNotEmpty()) {
                        tokens.add(stripped)
                    }
                }
                PpOcrV5Dictionary(tokens)
            }

        public fun fromFile(file: File): PpOcrV5Dictionary = file.inputStream().use(::fromStream)
    }
}
