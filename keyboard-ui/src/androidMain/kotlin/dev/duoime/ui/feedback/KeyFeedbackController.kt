/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 ShellDeck Contributors
 * Adapted for DuoIME
 */
package dev.duoime.ui.feedback

import android.content.Context
import android.media.AudioManager
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import dev.duoime.core.model.FeedbackKey
import dev.duoime.ui.util.DuoMonotonicClock
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicReference

internal fun resolveRingerMode(audioManager: AudioManager?): Int =
    runCatching { audioManager?.ringerMode }.getOrNull() ?: AudioManager.RINGER_MODE_SILENT

/**
 * Android [KeyFeedbackController] wiring [KeyFeedbackEngine] to [AsyncHapticDriver],
 * [StreamingKeyAudioDriver], [FileKeySoundPcmStore], and `View.performHapticFeedback` fallback.
 */
@Stable
public actual class KeyFeedbackController internal constructor(
    deps: KeyFeedbackPlatformDeps,
    private val fallbackViewRef: AtomicReference<WeakReference<View>?> = AtomicReference(null)
) {
    public constructor(
        context: Context,
        fallbackView: View? = null
    ) : this(androidDepsPair(context.applicationContext, fallbackView))

    private constructor(
        pair: Pair<KeyFeedbackPlatformDeps, AtomicReference<WeakReference<View>?>>
    ) : this(pair.first, pair.second)

    private val engine = KeyFeedbackEngine(
        deps = deps,
        onReleaseCleanup = { fallbackViewRef.set(null) }
    )

    public fun attachFallbackView(view: View?) {
        fallbackViewRef.set(view?.let(::WeakReference))
    }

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
        playPreviewInternal(
            style = style,
            volume = volume,
            slot = KeySoundSlot.ALPHA,
            bandConfig = bandConfig,
            previewStep = previewStep,
            followSystemRingerMode = followSystemRingerMode
        )
    }

    @Suppress("LongParameterList")
    internal fun playPreviewInternal(
        style: KeySoundStyle,
        volume: Float = KeyFeedbackOptions.DEFAULT_SOUND_VOLUME,
        slot: KeySoundSlot = KeySoundSlot.ALPHA,
        bandConfig: BandInstrumentConfig = BandInstrumentConfig(),
        previewStep: Int = 0,
        followSystemRingerMode: Boolean = false
    ) {
        engine.playPreviewInternal(
            style = style,
            volume = volume,
            slot = slot,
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

    private companion object {
        private const val CACHE_DIR_NAME = "duoime_key_sfx_v1"

        private fun androidDepsPair(
            appContext: Context,
            fallbackView: View?
        ): Pair<KeyFeedbackPlatformDeps, AtomicReference<WeakReference<View>?>> {
            val viewRef = AtomicReference<WeakReference<View>?>(fallbackView?.let(::WeakReference))
            val audioManagerLazy = lazy(LazyThreadSafetyMode.PUBLICATION) {
                runCatching { appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }.getOrNull()
            }
            val performer = FallbackHapticPerformer { kind ->
                val view = viewRef.get()?.get() ?: return@FallbackHapticPerformer
                val constant = when (kind) {
                    FallbackHapticKind.KEYBOARD_TAP -> HapticFeedbackConstants.KEYBOARD_TAP
                    FallbackHapticKind.CLOCK_TICK -> HapticFeedbackConstants.CLOCK_TICK
                }
                runCatching {
                    view.performHapticFeedback(constant, HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING)
                }
            }
            val deps = KeyFeedbackPlatformDeps(
                hapticDriver = AsyncHapticDriver(appContext),
                audioDriverFactory = { resolver -> StreamingKeyAudioDriver(appContext, resolver) },
                fallbackHapticPerformer = performer,
                ringerModeProvider = { resolveRingerMode(audioManagerLazy.value) },
                pcmStore = FileKeySoundPcmStore(File(appContext.cacheDir, CACHE_DIR_NAME)),
                clockNanos = DuoMonotonicClock::nowNanos
            )
            return deps to viewRef
        }
    }
}

@Composable
public actual fun rememberKeyFeedbackController(): KeyFeedbackController {
    val context = LocalContext.current
    val view = LocalView.current
    val controller = remember(context) { KeyFeedbackController(context, view) }
    SideEffect {
        controller.attachFallbackView(view)
    }
    DisposableEffect(controller) {
        onDispose {
            controller.release()
        }
    }
    return controller
}
