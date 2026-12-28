/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 ShellDeck Contributors
 * Adapted for DuoIME
 */
package dev.duoime.ui.feedback

import kotlin.math.abs
import kotlin.math.roundToInt

internal const val DEFAULT_AUDIO_USAGE_GAME: Int = 14

internal fun shouldAllowSound(followSystemRingerMode: Boolean, nowMs: Long, ringerModeGate: RingerModeGate): Boolean =
    !followSystemRingerMode || ringerModeGate.isSoundAllowed(nowMs)

internal interface ManagedAudioTrack {
    val isInitialized: Boolean

    fun release()
}

internal class TrackSessionLifecycle<T : ManagedAudioTrack>(
    initialUsage: Int = DEFAULT_AUDIO_USAGE_GAME,
    private val createTrack: (usage: Int) -> T?
) {
    var track: T? = null
        private set
    var activeAudioUsage: Int = initialUsage
        private set

    fun shouldContinueStreaming(released: Boolean, requestedUsage: Int, hasWork: Boolean): Boolean =
        !released && requestedUsage == activeAudioUsage && hasWork

    fun ensureTrack(requestedUsage: Int, onBeforeRelease: () -> Unit = {}, onCreated: (T) -> Unit = {}): T? {
        track?.let { existing ->
            if (existing.isInitialized && activeAudioUsage == requestedUsage) {
                return existing
            }
            releaseTrack(onBeforeRelease)
        }
        val created = createTrack(requestedUsage) ?: return null
        track = created
        activeAudioUsage = requestedUsage
        onCreated(created)
        return created
    }

    fun releaseTrack(onBeforeRelease: () -> Unit = {}) {
        val existing = track ?: return
        track = null
        onBeforeRelease()
        existing.release()
    }
}

/**
 * Pure-Kotlin burst-cached ringer mode gate matching AOSP IME expectations:
 * mutes key sounds whenever `AudioManager.ringerMode != RINGER_MODE_NORMAL`, while reading
 * `AudioManager.ringerMode` lazily once per typing burst rather than on every single keystroke.
 */
internal class RingerModeGate(
    private val burstGapMs: Long = DEFAULT_BURST_GAP_MS,
    private val maxStaleMs: Long = DEFAULT_MAX_STALE_MS,
    private val queryRingerMode: () -> Int
) {
    private var initialized: Boolean = false
    private var cachedAllowed: Boolean = false
    private var lastKeyTimeMs: Long = 0L
    private var lastQueryTimeMs: Long = 0L

    private val lock = UiLock()

    fun isSoundAllowed(nowMs: Long): Boolean = uiSynchronized(lock) {
        val needsRefresh = !initialized ||
            nowMs < lastKeyTimeMs ||
            (nowMs - lastKeyTimeMs) >= burstGapMs ||
            (nowMs - lastQueryTimeMs) >= maxStaleMs
        if (needsRefresh) {
            cachedAllowed = runCatching { queryRingerMode() == RINGER_MODE_NORMAL }.getOrDefault(false)
            lastQueryTimeMs = nowMs
            initialized = true
        }
        lastKeyTimeMs = nowMs
        cachedAllowed
    }

    fun invalidate() = uiSynchronized(lock) {
        initialized = false
    }

    companion object {
        const val DEFAULT_BURST_GAP_MS: Long = 600L
        const val DEFAULT_MAX_STALE_MS: Long = 2_000L
        const val RINGER_MODE_NORMAL: Int = 2
    }
}

/**
 * Pure-Kotlin lock-free polyphonic PCM mixer supporting fractional pitch-shifted playback
 * (`44.1 kHz` source banks resampled on the fly to the device HAL's native `48 kHz` mixer rate)
 * with smooth soft-knee limiting so concurrent multi-thumb chords never clip or allocate per frame.
 */
internal class PolyphonicVoiceEngine(
    val outputSampleRateHz: Int = DEFAULT_OUTPUT_SAMPLE_RATE_HZ,
    val sourceSampleRateHz: Int = KeySoundSynthesizer.SAMPLE_RATE_HZ,
    val maxVoices: Int = DEFAULT_MAX_VOICES
) {
    private class VoiceSlot {
        var active: Boolean = false
        var samples: ShortArray = EMPTY_SHORTS
        var framePos: Double = 0.0
        var step: Double = 1.0
        var gain: Float = 0f
    }

    private val voices = Array(maxVoices.coerceAtLeast(1)) { VoiceSlot() }
    private var mixAccum = FloatArray(DEFAULT_ACCUM_CAPACITY)

    val hasActiveVoices: Boolean
        get() = voices.any { it.active }

    fun noteOn(samples: ShortArray, gain: Float, rate: Float) {
        if (samples.isEmpty() || !gain.isFinite() || gain <= 0f) return
        val slot = findOrStealVoiceSlot()
        val safeRate = if (rate.isFinite()) {
            rate.coerceIn(MIN_PLAYBACK_RATE, MAX_PLAYBACK_RATE).toDouble()
        } else {
            1.0
        }
        val safeOutRate = outputSampleRateHz.coerceAtLeast(MIN_SAMPLE_RATE_HZ).toDouble()
        slot.samples = samples
        slot.framePos = 0.0
        slot.step = (safeRate * sourceSampleRateHz.toDouble()) / safeOutRate
        slot.gain = gain.coerceIn(MIN_VOICE_GAIN, MAX_VOICE_GAIN)
        slot.active = true
    }

    fun clear() {
        for (slot in voices) {
            slot.active = false
            slot.samples = EMPTY_SHORTS
            slot.framePos = 0.0
        }
    }

    fun mixFrames(outPcm: ShortArray, frameCount: Int): Boolean {
        val count = minOf(frameCount, outPcm.size)
        if (count <= 0) return hasActiveVoices
        ensureAccumCapacity(count)
        mixAccum.fill(0f, 0, count)

        var anyMixed = false
        for (slot in voices) {
            if (slot.active && mixSlotIntoAccum(slot, count)) {
                anyMixed = true
            }
        }

        if (!anyMixed) {
            outPcm.fill(0, 0, count)
            return false
        }

        for (i in 0 until count) {
            outPcm[i] = softKneeSampleToPcm16(mixAccum[i])
        }
        return hasActiveVoices
    }

    private fun findOrStealVoiceSlot(): VoiceSlot {
        var furthestSlot = voices[0]
        var highestProgress = -1.0
        for (slot in voices) {
            if (!slot.active) return slot
            val len = slot.samples.size.coerceAtLeast(1)
            val progress = slot.framePos / len.toDouble()
            if (progress > highestProgress) {
                highestProgress = progress
                furthestSlot = slot
            }
        }
        return furthestSlot
    }

    private fun ensureAccumCapacity(needed: Int) {
        if (needed > mixAccum.size) {
            mixAccum = FloatArray(needed)
        }
    }

    private fun mixSlotIntoAccum(slot: VoiceSlot, count: Int): Boolean {
        val src = slot.samples
        val lastIdx = src.size - 1
        if (lastIdx < 0) {
            slot.active = false
            return false
        }
        if (lastIdx == 0) {
            mixAccum[0] += src[0].toFloat() * slot.gain * INV_SHORT_SCALE
            slot.active = false
            return true
        }

        var pos = slot.framePos
        val step = slot.step
        val voiceScale = slot.gain * INV_SHORT_SCALE
        for (f in 0 until count) {
            val idx = pos.toInt()
            if (idx >= lastIdx) {
                slot.active = false
                slot.framePos = pos
                return true
            }
            val frac = (pos - idx).toFloat()
            val s0 = src[idx].toFloat()
            val s1 = src[idx + 1].toFloat()
            mixAccum[f] += (s0 + (s1 - s0) * frac) * voiceScale
            pos += step
        }
        slot.framePos = pos
        if (pos.toInt() >= lastIdx) {
            slot.active = false
        }
        return true
    }

    private fun softKneeSampleToPcm16(x: Float): Short {
        val mag = abs(x)
        if (mag <= SOFT_KNEE_THRESHOLD) {
            return (x * SHORT_MAX_FLOAT)
                .roundToInt()
                .coerceIn(-Short.MAX_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }
        val excess = mag - SOFT_KNEE_THRESHOLD
        val limitedMag = SOFT_KNEE_THRESHOLD + SOFT_KNEE_HEADROOM * excess / (excess + SOFT_KNEE_HEADROOM)
        val signed = if (x >= 0f) limitedMag else -limitedMag
        return (signed * SHORT_MAX_FLOAT)
            .roundToInt()
            .coerceIn(-Short.MAX_VALUE.toInt(), Short.MAX_VALUE.toInt())
            .toShort()
    }

    companion object {
        const val DEFAULT_OUTPUT_SAMPLE_RATE_HZ = 48_000
        const val DEFAULT_MAX_VOICES = 20

        private const val MIN_SAMPLE_RATE_HZ = 8_000
        private const val MIN_PLAYBACK_RATE = 0.5f
        private const val MAX_PLAYBACK_RATE = 2.0f
        private const val MIN_VOICE_GAIN = 0.01f
        private const val MAX_VOICE_GAIN = 1.0f
        private const val DEFAULT_ACCUM_CAPACITY = 1024
        private const val SHORT_MAX_FLOAT = 32767.0f
        private const val INV_SHORT_SCALE = 1.0f / 32768.0f
        private const val SOFT_KNEE_THRESHOLD = 0.85f
        private const val SOFT_KNEE_HEADROOM = 0.149f
        private val EMPTY_SHORTS = ShortArray(0)
    }
}
