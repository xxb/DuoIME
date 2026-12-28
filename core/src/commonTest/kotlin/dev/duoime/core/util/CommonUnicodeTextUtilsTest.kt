// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.util

import dev.duoime.core.engine.GraphemeClusters
import dev.duoime.core.engine.PureKotlinGraphemeBreakProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CommonUnicodeTextUtilsTest {

    @Test
    fun base64AndRtlAndGraphemeContractsRunOnAllTargets() {
        assertEquals("hello", decodeBase64Strict("aGVsbG8=", maxDecodedBytes = 64)?.decodeToString())
        assertNull(decodeBase64Strict("aGVsbG8==", maxDecodedBytes = 64))
        assertTrue(isRtlOrBidiControlCodePoint(0x05D0))
        assertTrue(isRtlOrBidiControlCodePoint(0x0627))
        assertFalse(isRtlOrBidiControlCodePoint(0x060C))
        assertFalse(isRtlOrBidiControlCodePoint(0x06F0))
        assertFalse(isRtlOrBidiControlCodePoint('A'.code))

        val emojiText = "a👨‍👩‍👧‍👦🇺🇸\u0915\u093E\u1100\u1161\u11A8b"
        assertEquals(6, GraphemeClusters.count(emojiText))
        assertEquals(6, PureKotlinGraphemeBreakProvider.countClusters(emojiText))
    }
}
