// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.handwriting

import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader

/**
 * Android/JVM stream helper loading a [PpOcrV5Dictionary] from a UTF-8 [InputStream].
 */
public fun PpOcrV5Dictionary.Companion.fromStream(inputStream: InputStream): PpOcrV5Dictionary =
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

/**
 * Android/JVM file helper loading a [PpOcrV5Dictionary] from a local UTF-8 [File].
 */
public fun PpOcrV5Dictionary.Companion.fromFile(file: File): PpOcrV5Dictionary = file.inputStream().use(::fromStream)
