/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 ShellDeck Contributors
 * Adapted for DuoIME
 */
package dev.duoime.ui.feedback

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import dev.duoime.core.model.FeedbackKey
import dev.duoime.core.model.FeedbackZone
import dev.duoime.core.model.KeyAction
import dev.duoime.ui.util.DuoMonotonicClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Pure-Kotlin state machine driving smooth combo pitch escalation for [KeySoundStyle.ARCADE_COMBO]:
 * - Rapid non-repeat key strikes within [windowNs] (`<= 220ms`) step playback rate from `1.00f` up to `1.18f`.
 * - Idle gaps `> 220ms`, [KeySoundSlot.ENTER_HEAVY] confirmations, or non-combo styles reset the streak cleanly.
 */
internal class ComboPitchEscalator(
    private val windowNs: Long = DEFAULT_COMBO_WINDOW_NS,
    private val maxSteps: Int = DEFAULT_MAX_STEPS,
    private val stepIncrement: Float = DEFAULT_STEP_INCREMENT
) {
    private val lock = UiLock()
    private var streak = 0
    private var lastStrikeNs = Long.MIN_VALUE

    val currentStep: Int
        get() = uiSynchronized(lock) { streak }

    fun nextRate(nowNs: Long, style: KeySoundStyle, slot: KeySoundSlot): Float = uiSynchronized(lock) {
        if (style != KeySoundStyle.ARCADE_COMBO || slot == KeySoundSlot.ENTER_HEAVY) {
            streak = 0
            lastStrikeNs = Long.MIN_VALUE
            return@uiSynchronized 1.0f
        }
        val withinWindow = lastStrikeNs != Long.MIN_VALUE &&
            nowNs >= lastStrikeNs &&
            (nowNs - lastStrikeNs) <= windowNs
        streak = if (withinWindow) {
            (streak + 1).coerceAtMost(maxSteps)
        } else {
            0
        }
        lastStrikeNs = nowNs
        (1.0f + streak * stepIncrement).coerceAtMost(MAX_COMBO_RATE)
    }

    fun reset() = uiSynchronized(lock) {
        streak = 0
        lastStrikeNs = Long.MIN_VALUE
    }

    companion object {
        const val DEFAULT_COMBO_WINDOW_NS = 220_000_000L
        const val DEFAULT_MAX_STEPS = 9
        const val DEFAULT_STEP_INCREMENT = 0.02f
        const val MAX_COMBO_RATE = 1.18f
    }
}

private data class SoundCacheKey(
    val style: KeySoundStyle,
    val slot: KeySoundSlot
)

private data class SoundTriggerSpec(
    val slot: KeySoundSlot,
    val style: KeySoundStyle,
    val volume: Float,
    val baseRate: Float,
    val minGapNs: Long,
    val useComboEscalation: Boolean = false,
    val useSonificationUsage: Boolean = false
)

internal class KeyFeedbackPlatformDeps(
    val hapticDriver: KeyHapticBackend,
    val audioDriverFactory: ((KeySoundStyle, KeySoundSlot) -> ShortArray) -> KeyAudioNoteBackend,
    val fallbackHapticPerformer: FallbackHapticPerformer,
    val ringerModeProvider: () -> Int,
    val pcmStore: KeySoundPcmStore = NoOpKeySoundPcmStore,
    val clockNanos: () -> Long = DuoMonotonicClock::nowNanos
)

/**
 * Pure-Kotlin shared feedback engine driving tactile & acoustic key feedback across Android and iOS.
 */
internal class KeyFeedbackEngine(
    deps: KeyFeedbackPlatformDeps,
    private val onReleaseCleanup: () -> Unit = {}
) {
    private val hapticDriver: KeyHapticBackend = deps.hapticDriver
    private val fallbackHapticPerformer: FallbackHapticPerformer = deps.fallbackHapticPerformer
    private val ringerModeProvider: () -> Int = deps.ringerModeProvider
    private val pcmStore: KeySoundPcmStore = deps.pcmStore
    private val clockNanos: () -> Long = deps.clockNanos
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val released = UiAtomicBoolean(false)
    private val preloadStarted = UiAtomicBoolean(false)
    private val mapLock = UiLock()
    private val pcmBank = HashMap<SoundCacheKey, ShortArray>()
    private val scheduledDiskWrites = HashSet<SoundCacheKey>()
    private val lastStrikeBySignature = HashMap<Long, Long>()
    private val lastHapticNs = UiAtomicLong(Long.MIN_VALUE)
    private val comboEscalator = ComboPitchEscalator()

    private val ringerModeGate = RingerModeGate(queryRingerMode = ringerModeProvider)
    private val audioDriver: KeyAudioNoteBackend = deps.audioDriverFactory(::loadOrSynthesizePcm)

    fun isSystemRingerMuted(): Boolean = ringerModeProvider() != RingerModeGate.RINGER_MODE_NORMAL

    fun onKeyPress(key: FeedbackKey, options: KeyFeedbackOptions) {
        if (released.get()) return
        val profile = KeySoundSynthesizer.classifyKey(key)
        if (options.hapticEnabled && options.hapticStrength > 0) {
            triggerHaptic(profile = profile, strength = options.hapticStrength, minGapNs = 8_000_000L)
        }
        if (options.soundEnabled) {
            val resolved = KeySoundSynthesizer.resolveSoundTrigger(
                key = key,
                soundStyle = options.soundStyle,
                bandConfig = options.bandConfig
            )
            triggerSound(
                SoundTriggerSpec(
                    slot = resolved.slot,
                    style = resolved.style,
                    volume = options.soundVolume,
                    baseRate = resolved.rate,
                    minGapNs = 1_500_000L,
                    useComboEscalation = resolved.style == KeySoundStyle.ARCADE_COMBO,
                    useSonificationUsage = options.followSystemRingerMode
                )
            )
        }
    }

    fun onKeyRepeat(key: FeedbackKey, options: KeyFeedbackOptions) {
        if (released.get()) return
        if (options.hapticEnabled && options.hapticStrength > 0) {
            triggerHaptic(
                profile = KeyFeedbackProfile.MODIFIER,
                strength = (options.hapticStrength - 1).coerceAtLeast(1),
                minGapNs = 30_000_000L
            )
        }
        if (options.soundEnabled) {
            val effectiveStyle = if (options.soundStyle.isBandMode) {
                options.bandConfig.styleFor(KeySoundSynthesizer.classifyInstrumentZone(key))
            } else {
                options.soundStyle
            }
            val slot = if (effectiveStyle.isMelodyInstrument) KeySoundSlot.MODIFIER_LIGHT else KeySoundSlot.MODIFIER
            val isBackspace = key.zone == FeedbackZone.BACKSPACE || key.action is KeyAction.Backspace
            triggerSound(
                SoundTriggerSpec(
                    slot = slot,
                    style = effectiveStyle,
                    volume = (options.soundVolume * 0.55f).coerceIn(0.04f, 1.0f),
                    baseRate = if (isBackspace) 0.96f else 1.02f,
                    minGapNs = 30_000_000L,
                    useSonificationUsage = options.followSystemRingerMode
                )
            )
        }
    }

    @Suppress("UNUSED_PARAMETER")
    fun onFlickArmed(key: FeedbackKey, options: KeyFeedbackOptions) {
        if (released.get()) return
        if (options.hapticEnabled && options.hapticStrength > 0) {
            triggerHaptic(
                profile = KeyFeedbackProfile.MODIFIER,
                strength = (options.hapticStrength - 1).coerceAtLeast(1),
                minGapNs = 12_000_000L,
                fallbackKind = FallbackHapticKind.CLOCK_TICK
            )
        }
    }

    @Suppress("LongParameterList")
    fun playPreviewInternal(
        style: KeySoundStyle,
        volume: Float = KeyFeedbackOptions.DEFAULT_SOUND_VOLUME,
        slot: KeySoundSlot = KeySoundSlot.ALPHA,
        bandConfig: BandInstrumentConfig = BandInstrumentConfig(),
        previewStep: Int = 0,
        followSystemRingerMode: Boolean = false
    ) {
        if (released.get()) return
        if (followSystemRingerMode) {
            ringerModeGate.invalidate()
        }
        if (style.isBandMode) {
            playBandPreview(
                volume = volume,
                bandConfig = bandConfig,
                previewStep = previewStep,
                followSystemRingerMode = followSystemRingerMode
            )
            return
        }
        val (targetSlot, targetRate) = resolvePreviewTarget(
            style = style,
            slot = slot,
            previewStep = previewStep
        )
        triggerSound(
            SoundTriggerSpec(
                slot = targetSlot,
                style = style,
                volume = volume,
                baseRate = targetRate,
                minGapNs = 10_000_000L,
                useSonificationUsage = followSystemRingerMode
            )
        )
    }

    fun previewHapticStrength(strength: Int) {
        val clean = KeyFeedbackOptions.clampHapticStrength(strength)
        if (clean <= 0 || released.get()) return
        val now = clockNanos()
        if (released.get()) return
        lastHapticNs.set(now)
        dispatchHapticIfActive(
            profile = KeyFeedbackProfile.ALPHA,
            strength = clean,
            fallbackKind = FallbackHapticKind.KEYBOARD_TAP
        )
    }

    fun onInputHidden() {
        if (released.get()) return
        ringerModeGate.invalidate()
        comboEscalator.reset()
        if (released.get()) return
        audioDriver.releaseAfterIdleTail()
    }

    fun release() {
        if (released.compareAndSet(false, true)) {
            ringerModeGate.invalidate()
            ioScope.cancel()
            audioDriver.release()
            hapticDriver.release()
            uiSynchronized(mapLock) {
                pcmBank.clear()
                scheduledDiskWrites.clear()
                lastStrikeBySignature.clear()
            }
            onReleaseCleanup()
        }
    }

    private fun playBandPreview(
        volume: Float,
        bandConfig: BandInstrumentConfig,
        previewStep: Int,
        followSystemRingerMode: Boolean
    ) {
        val zones = KeyInstrumentZone.entries
        val zone = zones[previewStep.mod(zones.size)]
        val zoneStyle = bandConfig.styleFor(zone)
        val zoneStep = when (zone) {
            KeyInstrumentZone.LETTER -> 2
            KeyInstrumentZone.NUMBER -> 4
            KeyInstrumentZone.SYMBOL -> 6
            KeyInstrumentZone.FUNCTION -> 3
        }
        val zoneSlot = when {
            zone != KeyInstrumentZone.FUNCTION -> KeySoundSlot.ALPHA
            zoneStyle == KeySoundStyle.ACOUSTIC_DRUM_KIT -> KeySoundSlot.ENTER_HEAVY
            zoneStyle.isMelodyInstrument -> KeySoundSlot.ENTER_CHORD
            else -> KeySoundSlot.ALPHA
        }
        playPreviewInternal(
            style = zoneStyle,
            volume = volume,
            slot = zoneSlot,
            bandConfig = bandConfig,
            previewStep = zoneStep,
            followSystemRingerMode = followSystemRingerMode
        )
    }

    private fun resolvePreviewTarget(
        style: KeySoundStyle,
        slot: KeySoundSlot,
        previewStep: Int
    ): Pair<KeySoundSlot, Float> = when {
        style.isMelodyInstrument && slot == KeySoundSlot.ALPHA -> {
            val scale = KeySoundSynthesizer.scaleForStyle(style) ?: KeyMusicalScale.MAJOR
            val arpeggio = if (scale == KeyMusicalScale.PENTATONIC) {
                PENTATONIC_PREVIEW_DEGREES
            } else {
                MAJOR_PREVIEW_DEGREES
            }
            val deg = arpeggio[previewStep.mod(arpeggio.size)]
            val pitch = KeySoundSynthesizer.resolvePitchForDegree(deg, style)
            pitch.slot to pitch.rate
        }
        style == KeySoundStyle.ACOUSTIC_DRUM_KIT && slot == KeySoundSlot.ALPHA -> {
            DRUM_PREVIEW_SLOTS[previewStep.mod(DRUM_PREVIEW_SLOTS.size)] to 1.0f
        }
        else -> slot to 1.0f
    }

    private fun triggerSound(request: SoundTriggerSpec) {
        if (released.get()) return
        val nowNs = clockNanos()
        if (!shouldAllowSound(request.useSonificationUsage, nowNs / NANOS_PER_MILLI, ringerModeGate)) return
        ensureSoundBankPreload(request.style)
        if (released.get()) return

        val coercedSlot = KeySoundPitchRouter.coerceSlotForStyle(request.slot, request.style)
        val signature = buildStrikeSignature(request.style, coercedSlot, request.baseRate)
        val allowed = uiSynchronized(mapLock) {
            val prevForSig = lastStrikeBySignature[signature]
            if (prevForSig != null && (nowNs - prevForSig) < request.minGapNs) {
                false
            } else {
                if (lastStrikeBySignature.size >= MAX_SIGNATURE_ENTRIES) {
                    lastStrikeBySignature.clear()
                }
                lastStrikeBySignature[signature] = nowNs
                true
            }
        }
        if (!allowed) return

        val effectiveRate = if (request.useComboEscalation && request.style == KeySoundStyle.ARCADE_COMBO) {
            comboEscalator.nextRate(nowNs = nowNs, style = request.style, slot = coercedSlot)
        } else {
            if (request.style != KeySoundStyle.ARCADE_COMBO) {
                comboEscalator.reset()
            }
            request.baseRate
        }
        val gain = KeyFeedbackOptions.clampSoundVolume(request.volume)
        if (released.get()) return
        audioDriver.enqueue(
            style = request.style,
            slot = coercedSlot,
            gain = gain,
            rate = effectiveRate,
            useSonificationUsage = request.useSonificationUsage
        )
    }

    private fun ensureSoundBankPreload(priorityStyle: KeySoundStyle) {
        if (released.get() || pcmStore === NoOpKeySoundPcmStore) return
        if (!preloadStarted.compareAndSet(false, true)) return
        ioScope.launch {
            preloadSoundBank(priorityStyle)
        }
    }

    private fun preloadSoundBank(priorityStyle: KeySoundStyle) {
        runCatching {
            pcmStore.prepareCacheDir()
            val orderedStyles = buildList {
                if (!priorityStyle.isBandMode) add(priorityStyle)
                KeySoundStyle.entries.forEach { if (it != priorityStyle) add(it) }
            }
            for (style in orderedStyles) {
                for (slot in KeySoundSynthesizer.slotsForStyle(style)) {
                    if (released.get()) return
                    preloadSlot(style, slot)
                }
            }
        }
    }

    private fun preloadSlot(style: KeySoundStyle, slot: KeySoundSlot) {
        val coercedSlot = KeySoundPitchRouter.coerceSlotForStyle(slot, style)
        val key = SoundCacheKey(style, coercedSlot)
        val existingPcm = uiSynchronized(mapLock) { pcmBank[key] }
        if (existingPcm != null) {
            if (!pcmStore.hasValidCache(style, coercedSlot)) {
                pcmStore.writePcm16(style, coercedSlot, existingPcm)
            }
            return
        }
        val diskPcm = pcmStore.readPcm16(style, coercedSlot)
        val pcm = diskPcm ?: KeySoundSynthesizer.synthesizePcm16(coercedSlot, style).also { fresh ->
            pcmStore.writePcm16(style, coercedSlot, fresh)
        }
        uiSynchronized(mapLock) {
            if (key !in pcmBank) {
                pcmBank[key] = pcm
            }
        }
    }

    private fun loadOrSynthesizePcm(style: KeySoundStyle, slot: KeySoundSlot): ShortArray {
        val coercedSlot = KeySoundPitchRouter.coerceSlotForStyle(slot, style)
        val key = SoundCacheKey(style, coercedSlot)
        uiSynchronized(mapLock) { pcmBank[key] }?.let { return it }

        val diskPcm = pcmStore.readPcm16(style, coercedSlot)
        val resolved = if (diskPcm != null) {
            diskPcm
        } else {
            val fresh = KeySoundSynthesizer.synthesizePcm16(coercedSlot, style)
            scheduleWavCacheWrite(style, coercedSlot, fresh, key)
            fresh
        }
        return uiSynchronized(mapLock) {
            pcmBank[key] ?: resolved.also { pcmBank[key] = it }
        }
    }

    private fun scheduleWavCacheWrite(style: KeySoundStyle, slot: KeySoundSlot, pcm: ShortArray, key: SoundCacheKey) {
        if (pcmStore === NoOpKeySoundPcmStore || released.get()) return
        val shouldSchedule = uiSynchronized(mapLock) { scheduledDiskWrites.add(key) }
        if (!shouldSchedule) return
        ioScope.launch {
            runCatching {
                if (!released.get()) {
                    pcmStore.writePcm16(style, slot, pcm)
                }
            }
        }
    }

    private fun buildStrikeSignature(style: KeySoundStyle, slot: KeySoundSlot, baseRate: Float): Long {
        val styleBits = style.ordinal.toLong() shl 40
        val slotBits = slot.ordinal.toLong() shl 32
        val rateBits = baseRate.toRawBits().toLong() and UINT32_MASK
        return styleBits or slotBits or rateBits
    }

    private fun triggerHaptic(
        profile: KeyFeedbackProfile,
        strength: Int,
        minGapNs: Long,
        fallbackKind: FallbackHapticKind = FallbackHapticKind.KEYBOARD_TAP
    ) {
        if (released.get() || strength <= 0) return
        val now = clockNanos()
        if (released.get()) return
        val prev = lastHapticNs.get()
        if ((prev != Long.MIN_VALUE && now >= prev && (now - prev) < minGapNs) ||
            !lastHapticNs.compareAndSet(prev, now)
        ) {
            return
        }
        dispatchHapticIfActive(profile = profile, strength = strength, fallbackKind = fallbackKind)
    }

    private fun dispatchHapticIfActive(profile: KeyFeedbackProfile, strength: Int, fallbackKind: FallbackHapticKind) {
        if (released.get()) return
        if (!hapticDriver.trigger(profile = profile, strength = strength)) {
            performFallbackTap(fallbackKind)
        }
    }

    private fun performFallbackTap(kind: FallbackHapticKind = FallbackHapticKind.KEYBOARD_TAP) {
        if (released.get()) return
        fallbackHapticPerformer.perform(kind)
    }

    private companion object {
        private const val MAX_SIGNATURE_ENTRIES = 256
        private const val UINT32_MASK = 0xFFFF_FFFFL
        private const val NANOS_PER_MILLI = 1_000_000L
        private val PENTATONIC_PREVIEW_DEGREES = intArrayOf(5, 6, 7, 8, 9, 10, 11, 12)
        private val MAJOR_PREVIEW_DEGREES = intArrayOf(7, 9, 11, 14, 16, 18, 16, 14)
        private val DRUM_PREVIEW_SLOTS = listOf(
            KeySoundSlot.STABILIZED,
            KeySoundSlot.DRUM_RIMSHOT,
            KeySoundSlot.ALPHA,
            KeySoundSlot.ENTER_HEAVY
        )
    }
}

/**
 * Low-latency tactile & acoustic feedback controller decoupled strictly via `:core` [FeedbackKey].
 */
@Stable
public expect class KeyFeedbackController {
    public fun isSystemRingerMuted(): Boolean
    public fun onKeyPress(key: FeedbackKey, options: KeyFeedbackOptions)
    public fun onKeyRepeat(key: FeedbackKey, options: KeyFeedbackOptions)
    public fun onFlickArmed(key: FeedbackKey, options: KeyFeedbackOptions)

    public fun playPreview(
        style: KeySoundStyle,
        volume: Float = KeyFeedbackOptions.DEFAULT_SOUND_VOLUME,
        bandConfig: BandInstrumentConfig = BandInstrumentConfig(),
        previewStep: Int = 0,
        followSystemRingerMode: Boolean = false
    )

    public fun previewHapticStrength(strength: Int)
    public fun onInputHidden()
    public fun release()
}

@Composable
public expect fun rememberKeyFeedbackController(): KeyFeedbackController
