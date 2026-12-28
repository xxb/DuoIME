// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui

import dev.duoime.ui.feedback.KeySoundSlot
import dev.duoime.ui.feedback.KeySoundStyle
import dev.duoime.ui.feedback.KeySoundSynthesizer
import dev.duoime.ui.i18n.DefaultEnglishDuoKeyboardStrings
import dev.duoime.ui.i18n.DuoStringKey
import dev.duoime.ui.theme.DuoThemeCatalog
import dev.duoime.ui.util.DuoMonotonicClock
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CommonKeyboardUiTest {

    @Test
    fun stringsClockThemeAndWavCodecRunOnAllKmpTargets() {
        assertTrue(DuoMonotonicClock.nowMillis() >= 1_000_000L)
        assertNotNull(DuoThemeCatalog.skinById("MIDNIGHT"))
        assertEquals(
            "Erased 3 strokes",
            DefaultEnglishDuoKeyboardStrings.formatPlain(DuoStringKey.DUO_SKETCH_STATUS_ERASED_STROKES, 3)
        )
        val pcm = KeySoundSynthesizer.synthesizePcm16(KeySoundSlot.ALPHA, KeySoundStyle.MECHANICAL)
        val wav = KeySoundSynthesizer.encodePcm16ToWav(pcm)
        assertTrue(KeySoundSynthesizer.isValidWavBytes(wav))
        assertContentEquals(pcm, KeySoundSynthesizer.decodeWavPcm16OrNull(wav))
    }
}
