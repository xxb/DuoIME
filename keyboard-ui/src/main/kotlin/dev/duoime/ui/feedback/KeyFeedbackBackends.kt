// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.feedback

/**
 * Platform-neutral tactile haptic driver contract consumed by [KeyFeedbackController].
 */
internal interface KeyHapticBackend {
    fun trigger(profile: KeyFeedbackProfile, strength: Int): Boolean
    fun release()
}

internal object NoOpKeyHapticBackend : KeyHapticBackend {
    override fun trigger(profile: KeyFeedbackProfile, strength: Int): Boolean = false
    override fun release() = Unit
}

/**
 * Platform-neutral polyphonic key audio output contract consumed by [KeyFeedbackController].
 */
internal interface KeyAudioNoteBackend {
    fun enqueue(style: KeySoundStyle, slot: KeySoundSlot, gain: Float, rate: Float, useSonificationUsage: Boolean)

    fun releaseAfterIdleTail()
    fun release()
}

internal object NoOpKeyAudioNoteBackend : KeyAudioNoteBackend {
    override fun enqueue(
        style: KeySoundStyle,
        slot: KeySoundSlot,
        gain: Float,
        rate: Float,
        useSonificationUsage: Boolean
    ) = Unit

    override fun releaseAfterIdleTail() = Unit
    override fun release() = Unit
}

internal enum class FallbackHapticKind {
    KEYBOARD_TAP,
    CLOCK_TICK
}

internal fun interface FallbackHapticPerformer {
    fun perform(kind: FallbackHapticKind)
}

internal interface KeySoundPcmStore {
    fun readPcm16(style: KeySoundStyle, slot: KeySoundSlot): ShortArray?
    fun writePcm16(style: KeySoundStyle, slot: KeySoundSlot, pcm: ShortArray)
    fun hasValidCache(style: KeySoundStyle, slot: KeySoundSlot): Boolean
    fun prepareCacheDir()
}

internal object NoOpKeySoundPcmStore : KeySoundPcmStore {
    override fun readPcm16(style: KeySoundStyle, slot: KeySoundSlot): ShortArray? = null
    override fun writePcm16(style: KeySoundStyle, slot: KeySoundSlot, pcm: ShortArray) = Unit
    override fun hasValidCache(style: KeySoundStyle, slot: KeySoundSlot): Boolean = false
    override fun prepareCacheDir() = Unit
}
