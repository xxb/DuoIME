// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.sketch

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SketchMimeMatcherTest {

    @Test
    fun acceptsExactWildcardCaseInsensitiveAndParameterSuffixedMimes() {
        assertTrue(SketchMimeMatcher.acceptsImageMime(listOf("image/png")))
        assertTrue(SketchMimeMatcher.acceptsImageMime(listOf("IMAGE/PNG")))
        assertTrue(SketchMimeMatcher.acceptsImageMime(listOf("  image/png ; charset=binary ")))
        assertTrue(SketchMimeMatcher.acceptsImageMime(listOf("image/*")))
        assertTrue(SketchMimeMatcher.acceptsImageMime(listOf("IMAGE/*; q=0.9")))
        assertTrue(SketchMimeMatcher.acceptsImageMime(listOf("*/*")))
        assertTrue(SketchMimeMatcher.acceptsImageMime(listOf("text/plain", "", "  ", "image/webp", "image/png")))
        assertTrue(SketchMimeMatcher.acceptsImageMime(listOf("image/jpeg"), targetMime = "IMAGE/JPEG"))
    }

    @Test
    fun rejectsUnrelatedMalformedOrEmptyMimes() {
        assertFalse(SketchMimeMatcher.acceptsImageMime(emptyList()))
        assertFalse(SketchMimeMatcher.acceptsImageMime(listOf("", "   ", "image/", "/png", "image/png/extra")))
        assertFalse(SketchMimeMatcher.acceptsImageMime(listOf("image/jpeg", "image/webp", "text/plain", "text/*")))
        assertFalse(SketchMimeMatcher.acceptsImageMime(listOf("application/octet-stream")))
        assertFalse(SketchMimeMatcher.acceptsImageMime(listOf("image/png"), targetMime = ""))
        assertFalse(SketchMimeMatcher.acceptsImageMime(listOf("image/png"), targetMime = "not-a-mime"))
    }
}
