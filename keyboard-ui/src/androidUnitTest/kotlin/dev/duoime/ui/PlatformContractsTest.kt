// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui

import android.media.AudioManager
import android.os.Build
import android.os.VibrationEffect
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.KeyAction
import dev.duoime.ui.feedback.FallbackHapticKind
import dev.duoime.ui.feedback.FallbackHapticPerformer
import dev.duoime.ui.feedback.HapticEffectPlanner
import dev.duoime.ui.feedback.KeyAudioNoteBackend
import dev.duoime.ui.feedback.KeyFeedbackController
import dev.duoime.ui.feedback.KeyFeedbackOptions
import dev.duoime.ui.feedback.KeyFeedbackProfile
import dev.duoime.ui.feedback.KeyHapticBackend
import dev.duoime.ui.feedback.KeySoundSlot
import dev.duoime.ui.feedback.KeySoundStyle
import dev.duoime.ui.feedback.KeySoundSynthesizer
import dev.duoime.ui.feedback.NoOpKeyAudioNoteBackend
import dev.duoime.ui.feedback.NoOpKeySoundPcmStore
import dev.duoime.ui.i18n.AndroidDuoKeyboardStrings
import dev.duoime.ui.i18n.DefaultEnglishDuoKeyboardStrings
import dev.duoime.ui.i18n.DuoStringKey
import dev.duoime.ui.i18n.normalizeLocaleTag
import dev.duoime.ui.panel.AllowAllGlyphSupportChecker
import dev.duoime.ui.panel.AndroidPaintGlyphSupportChecker
import dev.duoime.ui.util.DuoMonotonicClock
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class PlatformContractsTest {

    @Test
    fun monotonicClockIsStrictlyPositiveAndNonDecreasing() {
        val ms1 = DuoMonotonicClock.nowMillis()
        val ns1 = DuoMonotonicClock.nowNanos()
        val ms2 = DuoMonotonicClock.nowMillis()
        val ns2 = DuoMonotonicClock.nowNanos()
        assertTrue("Expected positive base offset ms >= 1_000_000", ms1 >= 1_000_000L)
        assertTrue("Expected positive base offset ns >= 1_000_000_000_000", ns1 >= 1_000_000_000_000L)
        assertTrue("Monotonic millis went backwards", ms2 >= ms1)
        assertTrue("Monotonic nanos went backwards", ns2 >= ns1)
    }

    @Test
    fun hapticEffectPlannerConstantsMatchAndroidSdkConstants() {
        assertEquals(Build.VERSION_CODES.S, HapticEffectPlanner.MIN_PRIMITIVE_COMPOSITION_SDK_INT)
        assertEquals(VibrationEffect.Composition.PRIMITIVE_CLICK, HapticEffectPlanner.PRIMITIVE_ID_CLICK)
        assertEquals(VibrationEffect.Composition.PRIMITIVE_TICK, HapticEffectPlanner.PRIMITIVE_ID_TICK)
        assertEquals(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, HapticEffectPlanner.PRIMITIVE_ID_LOW_TICK)
    }

    @Test
    fun pureKotlinWavCodecRoundTripsPcm16AndRejectsCorruptedHeaders() {
        val edgeSamples = shortArrayOf(Short.MIN_VALUE, -12345, -1, 0, 1, 12345, Short.MAX_VALUE)
        val wav = KeySoundSynthesizer.encodePcm16ToWav(edgeSamples)
        assertTrue(KeySoundSynthesizer.isValidWavBytes(wav))
        assertArrayEquals(edgeSamples, KeySoundSynthesizer.decodeWavPcm16OrNull(wav))

        val synthPcm = KeySoundSynthesizer.synthesizePcm16(KeySoundSlot.ALPHA, KeySoundStyle.MECHANICAL)
        val synthWav = KeySoundSynthesizer.encodePcm16ToWav(synthPcm)
        assertArrayEquals(synthPcm, KeySoundSynthesizer.decodeWavPcm16OrNull(synthWav))

        // Corrupt RIFF tag
        val badTag = wav.copyOf().apply { this[0] = 'X'.code.toByte() }
        assertFalse(KeySoundSynthesizer.isValidWavBytes(badTag))
        assertNull(KeySoundSynthesizer.decodeWavPcm16OrNull(badTag))

        // Truncated payload
        val truncated = wav.copyOf(wav.size - 2)
        assertFalse(KeySoundSynthesizer.isValidWavBytes(truncated))
        assertNull(KeySoundSynthesizer.decodeWavPcm16OrNull(truncated))

        // Header-only (zero PCM bytes)
        val headerOnly = wav.copyOf(44)
        assertFalse(KeySoundSynthesizer.isValidWavBytes(headerOnly))
        assertNull(KeySoundSynthesizer.decodeWavPcm16OrNull(headerOnly))
    }

    @Test
    fun keyFeedbackControllerPlatformNeutralDispatchSentinelAndReleaseGuards() {
        var nowNs = 0L
        var hapticAccepts = false
        val hapticCalls = mutableListOf<Pair<KeyFeedbackProfile, Int>>()
        val fallbackCalls = mutableListOf<FallbackHapticKind>()
        val audioCalls = mutableListOf<Triple<KeySoundStyle, KeySoundSlot, Boolean>>()
        var hiddenCalls = 0
        var releasedHaptic = false
        var releasedAudio = false
        var ringerMode = AudioManager.RINGER_MODE_NORMAL

        val fakeHaptic = object : KeyHapticBackend {
            override fun trigger(profile: KeyFeedbackProfile, strength: Int): Boolean {
                hapticCalls += profile to strength
                return hapticAccepts
            }

            override fun release() {
                releasedHaptic = true
            }
        }
        val fakeAudio = object : KeyAudioNoteBackend {
            override fun enqueue(
                style: KeySoundStyle,
                slot: KeySoundSlot,
                gain: Float,
                rate: Float,
                useSonificationUsage: Boolean
            ) {
                audioCalls += Triple(style, slot, useSonificationUsage)
            }

            override fun releaseAfterIdleTail() {
                hiddenCalls++
            }

            override fun release() {
                releasedAudio = true
            }
        }

        val controller = KeyFeedbackController(
            dev.duoime.ui.feedback.KeyFeedbackPlatformDeps(
                hapticDriver = fakeHaptic,
                audioDriverFactory = { fakeAudio },
                fallbackHapticPerformer = FallbackHapticPerformer { kind -> fallbackCalls += kind },
                ringerModeProvider = { ringerMode },
                pcmStore = NoOpKeySoundPcmStore,
                clockNanos = { nowNs }
            )
        )

        val alphaKey = FeedbackKey(
            action = KeyAction.Text("a"),
            label = "a",
            zone = FeedbackZone.LETTER
        )
        val opts = KeyFeedbackOptions(
            hapticEnabled = true,
            hapticStrength = 3,
            soundEnabled = true,
            soundStyle = KeySoundStyle.MECHANICAL,
            followSystemRingerMode = true
        )

        // First tap at t = 0L must fire cleanly (Long.MIN_VALUE sentinel) and fall back to KEYBOARD_TAP
        controller.onKeyPress(alphaKey, opts)
        assertEquals(1, hapticCalls.size)
        assertEquals(listOf(FallbackHapticKind.KEYBOARD_TAP), fallbackCalls)
        assertEquals(1, audioCalls.size)
        assertFalse(controller.isSystemRingerMuted())

        // Flick armed after 20ms fires CLOCK_TICK fallback when hardware returns false
        nowNs = 20_000_000L
        controller.onFlickArmed(alphaKey, opts)
        assertEquals(listOf(FallbackHapticKind.KEYBOARD_TAP, FallbackHapticKind.CLOCK_TICK), fallbackCalls)

        // When hardware driver handles haptic, fallback performer is NOT invoked
        nowNs = 50_000_000L
        hapticAccepts = true
        controller.onKeyPress(alphaKey, opts)
        assertEquals(2, fallbackCalls.size)
        assertEquals(3, hapticCalls.size)

        // Ringer mute + onInputHidden invalidation suppresses sonification sound
        ringerMode = AudioManager.RINGER_MODE_SILENT
        assertTrue(controller.isSystemRingerMuted())
        controller.onInputHidden()
        assertEquals(1, hiddenCalls)
        nowNs = 80_000_000L
        val audioBeforeMute = audioCalls.size
        controller.onKeyPress(alphaKey, opts)
        assertEquals(audioBeforeMute, audioCalls.size)

        // Release stops all subsequent haptic, fallback, and sound calls
        controller.release()
        assertTrue(releasedHaptic)
        assertTrue(releasedAudio)
        val hapticsBefore = hapticCalls.size
        val fallbacksBefore = fallbackCalls.size
        val audioBefore = audioCalls.size
        hapticAccepts = false
        ringerMode = AudioManager.RINGER_MODE_NORMAL
        nowNs = 200_000_000L
        controller.onKeyPress(alphaKey, opts)
        controller.onKeyRepeat(alphaKey, opts)
        controller.onFlickArmed(alphaKey, opts)
        controller.playPreview(KeySoundStyle.MECHANICAL)
        controller.previewHapticStrength(4)
        controller.onInputHidden()
        assertEquals(hapticsBefore, hapticCalls.size)
        assertEquals(fallbacksBefore, fallbackCalls.size)
        assertEquals(audioBefore, audioCalls.size)
        assertEquals(1, hiddenCalls)

        // If release() races inside hapticDriver.trigger(), fallback performer must be skipped
        var racedFallbackCount = 0
        lateinit var racingController: KeyFeedbackController
        racingController = KeyFeedbackController(
            dev.duoime.ui.feedback.KeyFeedbackPlatformDeps(
                hapticDriver = object : KeyHapticBackend {
                    override fun trigger(profile: KeyFeedbackProfile, strength: Int): Boolean {
                        racingController.release()
                        return false
                    }

                    override fun release() = Unit
                },
                audioDriverFactory = { NoOpKeyAudioNoteBackend },
                fallbackHapticPerformer = FallbackHapticPerformer { racedFallbackCount++ },
                ringerModeProvider = { AudioManager.RINGER_MODE_NORMAL },
                pcmStore = NoOpKeySoundPcmStore,
                clockNanos = { 100L }
            )
        )
        racingController.previewHapticStrength(3)
        assertEquals(0, racedFallbackCount)
    }

    @Test
    fun duoKeyboardStringsHasFullKeyParityWithAndroidXmlAndSinglePassFormatting() {
        val xmlFile = resolveBaseStringsXml()
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xmlFile)
        val nodes = doc.getElementsByTagName("string")
        val xmlEntries = LinkedHashMap<String, String>()
        for (i in 0 until nodes.length) {
            val elem = nodes.item(i) as Element
            xmlEntries[elem.getAttribute("name")] = elem.textContent.orEmpty()
        }

        // Every DuoStringKey has a unique Android R.string ID and matches values/strings.xml 1-to-1
        assertEquals(xmlEntries.size, DuoStringKey.entries.size)
        val seenResIds = HashSet<Int>(DuoStringKey.entries.size)
        for (key in DuoStringKey.entries) {
            assertTrue("Duplicate R.string resId for $key", seenResIds.add(AndroidDuoKeyboardStrings.resIdFor(key)))
            val xmlName = key.name.lowercase()
            assertTrue("Missing XML key '$xmlName'", xmlName in xmlEntries)
            assertEquals(
                "DefaultEnglishDuoKeyboardStrings mismatch for $key",
                xmlEntries.getValue(xmlName),
                DefaultEnglishDuoKeyboardStrings.resolve(key)
            )
        }

        // Single-pass positional formatting never re-expands placeholder tokens inside arguments
        assertEquals(
            "Erased 4 strokes",
            DefaultEnglishDuoKeyboardStrings.formatPlain(DuoStringKey.DUO_SKETCH_STATUS_ERASED_STROKES, 4)
        )
        assertEquals(
            "Chinese, %3\$s, Simplified",
            DefaultEnglishDuoKeyboardStrings.formatPlain(
                DuoStringKey.DUO_LANG_CHIP_DESCRIPTION,
                "Chinese",
                "%3\$s",
                "Simplified"
            )
        )

        assertNull(normalizeLocaleTag(null))
        assertNull(normalizeLocaleTag("  "))
        assertNull(normalizeLocaleTag("und"))
        assertNull(normalizeLocaleTag("UND"))
        assertEquals("zh-TW", normalizeLocaleTag(" zh-TW "))
    }

    @Test
    fun glyphSupportCheckerRespectsBaselineFailOpenAndBoundedCache() {
        assertTrue(AllowAllGlyphSupportChecker.isSupported("😀"))

        // Fail-open when baseline emoji isn't supported (e.g. pure-JVM stubs)
        var queryCount = 0
        val stubChecker = AndroidPaintGlyphSupportChecker {
            queryCount++
            false
        }
        assertTrue(stubChecker.isSupported("🫶"))
        assertTrue(stubChecker.isSupported("🫠"))
        assertEquals(1, queryCount)

        // Operational checker caches results and respects bounded maxCacheEntries
        val opsQueries = mutableListOf<String>()
        val realChecker = AndroidPaintGlyphSupportChecker(maxCacheEntries = 2) { glyph ->
            opsQueries += glyph
            glyph != "UNSUPPORTED"
        }
        assertTrue(realChecker.isSupported("😀"))
        assertFalse(realChecker.isSupported("UNSUPPORTED"))
        assertFalse(realChecker.isSupported("UNSUPPORTED"))
        // Baseline + 1st "😀" + 1st "UNSUPPORTED" (2nd "UNSUPPORTED" served from cache)
        assertEquals(3, opsQueries.size)
        // Inserting a 3rd distinct glyph triggers bounded cache clear without throwing
        assertTrue(realChecker.isSupported("🚀"))
        assertEquals(4, opsQueries.size)

        // Transient exception on baseline probe fails open once without latching filtering off
        var throwOnFirstProbe = true
        val recoveringChecker = AndroidPaintGlyphSupportChecker { glyph ->
            if (throwOnFirstProbe) {
                throwOnFirstProbe = false
                error("transient Paint init failure")
            }
            glyph != "UNSUPPORTED"
        }
        assertTrue(recoveringChecker.isSupported("UNSUPPORTED"))
        assertFalse(recoveringChecker.isSupported("UNSUPPORTED"))

        // No-op audio backend compiles and executes cleanly
        NoOpKeyAudioNoteBackend.enqueue(KeySoundStyle.MECHANICAL, KeySoundSlot.ALPHA, 0.5f, 1f, false)
        NoOpKeyAudioNoteBackend.releaseAfterIdleTail()
        NoOpKeyAudioNoteBackend.release()
    }

    private fun resolveBaseStringsXml(): File {
        val direct = File("src/androidMain/res/values/strings.xml")
        if (direct.isFile) return direct
        val nested = File("keyboard-ui/src/androidMain/res/values/strings.xml")
        assertTrue("Could not locate keyboard-ui strings.xml", nested.isFile)
        return nested
    }
}
