// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.util

import kotlin.math.PI

internal fun degreesToRadians(degrees: Double): Double = degrees * (PI / 180.0)

internal fun radiansToDegrees(radians: Double): Double = radians * (180.0 / PI)

internal fun countUnicodeCodePoints(text: String): Int {
    var count = 0
    var i = 0
    val len = text.length
    while (i < len) {
        val ch = text[i]
        i += if (ch.isHighSurrogate() && i + 1 < len && text[i + 1].isLowSurrogate()) 2 else 1
        count++
    }
    return count
}
