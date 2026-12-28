// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.embed

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CommonDuoImeEmbedTest {

    @Test
    fun embedAtomicsPrimitivesSortedMapAndGraphemeCountRunOnAllKmpTargets() {
        val map = SortedIntPageMap<String>()
        map[5] = "five"
        map[1] = "one"
        map[3] = "three"
        assertEquals(5, map.lastKey())
        assertEquals(listOf(1, 3, 5), buildList { for ((k, _) in map) add(k) })

        val atomicLong = EmbedAtomicLong(10L)
        assertEquals(11L, atomicLong.incrementAndGet())
        assertTrue(atomicLong.compareAndSet(11L, 20L))
        assertEquals(20L, atomicLong.get())

        val atomicRef = EmbedAtomicRef<String?>("a")
        assertEquals("a", atomicRef.getAndSet("b"))
        assertTrue(atomicRef.compareAndSet("b", null))
        assertNull(atomicRef.get())

        assertEquals("github", asciiLowercase("GitHub"))
        assertEquals("GITHUB", asciiUppercase("GitHub"))
        assertTrue(isIsoControlChar('\u001B'))
        assertFalse(isIsoControlChar('x'))
        assertEquals(3, countGraphemeClusters("a👨‍👩‍👧‍👦b"))
    }
}
