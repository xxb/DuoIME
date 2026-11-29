// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.voice

import android.content.Context
import dev.duoime.app.settings.DuoImeSettings
import dev.duoime.core.voice.VoiceEngineKind
import dev.duoime.core.voice.VoicePolishPreset
import dev.duoime.core.voice.VoiceRecognizer
import dev.duoime.core.voice.VoiceTextPolisher
import dev.duoime.engine.voice.offline.OnnxVoiceRecognizer

/**
 * `online` flavor bridge: enables switching between [VoiceEngineKind.OFFLINE] (local ONNX ASR) and
 * [VoiceEngineKind.ONLINE] plus optional Stage-2 LLM polish (full HTTP engines land in M4-3).
 */
internal object VoiceFlavorBridge {
    val isOnlineFlavor: Boolean
        get() = true

    fun resolveEffectiveEngine(requested: VoiceEngineKind): VoiceEngineKind = requested

    fun resolveEffectivePolishPreset(requested: VoicePolishPreset): VoicePolishPreset = requested

    fun createOfflineRecognizer(context: Context): VoiceRecognizer = OnnxVoiceRecognizer(context.applicationContext)

    fun createOnlineRecognizer(context: Context, settings: DuoImeSettings): VoiceRecognizer =
        UnconfiguredVoiceRecognizer(VoiceEngineKind.ONLINE)

    fun createTextPolisher(context: Context, settings: DuoImeSettings): VoiceTextPolisher? = null
}
