/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 ShellDeck Contributors
 * Adapted for DuoIME
 */
package dev.duoime.ui.feedback

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import dev.duoime.core.model.FeedbackKey
import dev.duoime.ui.util.DuoMonotonicClock

/**
 * Apple/iOS [KeyFeedbackController] delegating to [KeyFeedbackEngine] with safe no-op hardware
 * backends until platform CoreHaptics/AVAudioEngine drivers are attached.
 */
@Stable
public actual class KeyFeedbackController internal constructor(
    deps: KeyFeedbackPlatformDeps = KeyFeedbackPlatformDeps(
        hapticDriver = NoOpKeyHapticBackend,
        audioDriverFactory = { NoOpKeyAudioNoteBackend },
        fallbackHapticPerformer = FallbackHapticPerformer {},
        ringerModeProvider = { RingerModeGate.RINGER_MODE_NORMAL },
        pcmStore = NoOpKeySoundPcmStore,
        clockNanos = DuoMonotonicClock::nowNanos
    )
) {
    private val engine = KeyFeedbackEngine(deps = deps)

    public actual fun isSystemRingerMuted(): Boolean = engine.isSystemRingerMuted()

    public actual fun onKeyPress(key: FeedbackKey, options: KeyFeedbackOptions) {
        engine.onKeyPress(key, options)
    }

    public actual fun onKeyRepeat(key: FeedbackKey, options: KeyFeedbackOptions) {
        engine.onKeyRepeat(key, options)
    }

    public actual fun onFlickArmed(key: FeedbackKey, options: KeyFeedbackOptions) {
        engine.onFlickArmed(key, options)
    }

    public actual fun playPreview(
        style: KeySoundStyle,
        volume: Float,
        bandConfig: BandInstrumentConfig,
        previewStep: Int,
        followSystemRingerMode: Boolean
    ) {
        engine.playPreviewInternal(
            style = style,
            volume = volume,
            slot = KeySoundSlot.ALPHA,
            bandConfig = bandConfig,
            previewStep = previewStep,
            followSystemRingerMode = followSystemRingerMode
        )
    }

    public actual fun previewHapticStrength(strength: Int) {
        engine.previewHapticStrength(strength)
    }

    public actual fun onInputHidden() {
        engine.onInputHidden()
    }

    public actual fun release() {
        engine.release()
    }
}

@Composable
public actual fun rememberKeyFeedbackController(): KeyFeedbackController {
    val controller = remember { KeyFeedbackController() }
    DisposableEffect(controller) {
        onDispose {
            controller.release()
        }
    }
    return controller
}
