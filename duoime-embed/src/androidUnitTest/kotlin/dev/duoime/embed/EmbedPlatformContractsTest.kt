// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmbedPlatformContractsTest {

    @Test
    fun sortedIntPageMapPreservesAscendingOrderLastKeyOverwriteAndClear() {
        val map = SortedIntPageMap<String>()
        assertTrue(map.isEmpty())
        assertEquals(0, map.size)
        assertTrue(runCatching { map.lastKey() }.exceptionOrNull() is NoSuchElementException)

        map[10] = "p10"
        map[0] = "p0"
        map[5] = "p5"
        map[2] = "p2"
        map[5] = "p5-updated"

        assertEquals(4, map.size)
        assertEquals(10, map.lastKey())
        assertEquals("p0", map[0])
        assertEquals("p5-updated", map[5])
        assertNull(map[3])

        val ordered = mutableListOf<Pair<Int, String>>()
        for ((k, v) in map) {
            ordered += k to v
        }
        assertEquals(
            listOf(0 to "p0", 2 to "p2", 5 to "p5-updated", 10 to "p10"),
            ordered
        )

        map.clear()
        assertTrue(map.isEmpty())
        assertNull(map[0])
    }

    @Test
    fun embedPlatformPrimitivesAndAtomicsBehaveDeterministically() {
        assertEquals("github_cli", asciiLowercase("GitHub_CLI"))
        assertEquals("GITHUB_CLI", asciiUppercase("GitHub_cli"))
        assertTrue(isIsoControlChar('\u0000'))
        assertTrue(isIsoControlChar('\u001F'))
        assertTrue(isIsoControlChar('\u007F'))
        assertFalse(isIsoControlChar(' '))
        assertFalse(isIsoControlChar('中'))

        val atomicLong = EmbedAtomicLong(5L)
        assertEquals(5L, atomicLong.get())
        assertEquals(6L, atomicLong.incrementAndGet())
        assertFalse(atomicLong.compareAndSet(5L, 10L))
        assertTrue(atomicLong.compareAndSet(6L, 10L))
        assertEquals(10L, atomicLong.get())
        atomicLong.set(42L)
        assertEquals(42L, atomicLong.get())

        val atomicRef = EmbedAtomicRef<String?>("a")
        assertEquals("a", atomicRef.getAndSet("b"))
        assertFalse(atomicRef.compareAndSet("a", "c"))
        assertTrue(atomicRef.compareAndSet("b", "c"))
        assertEquals("c", atomicRef.get())
        atomicRef.set(null)
        assertNull(atomicRef.get())
    }

    @Test
    fun chromePolicyEffectiveLocaleTagNormalizesLocaleAndUndeterminedRoot() {
        assertNull(ChromePolicy(uiLocale = null).effectiveLocaleTag())
        assertNull(ChromePolicy(uiLocale = Locale.ROOT).effectiveLocaleTag())
        assertEquals("zh-TW", ChromePolicy(uiLocale = Locale.forLanguageTag("zh-TW")).effectiveLocaleTag())
        assertEquals("en-US", ChromePolicy(uiLocale = Locale.US).effectiveLocaleTag())
    }

    @Test
    fun countGraphemeClustersDelegatesToCoreGraphemeClustersAccurately() {
        assertEquals(0, countGraphemeClusters(""))
        assertEquals(3, countGraphemeClusters("abc"))
        assertEquals(2, countGraphemeClusters("你好"))
        assertEquals(3, countGraphemeClusters("a👨‍👩‍👧‍👦b"))
        assertEquals(2, countGraphemeClusters("🇺🇸🇯🇵"))
        assertEquals(2, countGraphemeClusters("e\u0301x"))
    }
}
