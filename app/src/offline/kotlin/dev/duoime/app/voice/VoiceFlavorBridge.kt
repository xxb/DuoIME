// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.voice

import android.content.Context
import androidx.compose.runtime.Composable
import dev.duoime.app.settings.DuoImeSettings
import dev.duoime.core.voice.VoiceEngineKind
import dev.duoime.core.voice.VoicePolishPreset
import dev.duoime.core.voice.VoiceRecognizer
import dev.duoime.core.voice.VoiceTextPolisher
import dev.duoime.engine.voice.offline.OnnxVoiceRecognizer
import dev.duoime.runtime.download.DuoImeModelDownloadCapabilities
import dev.duoime.runtime.voice.DefaultOfflineVoiceCapability
import dev.duoime.runtime.voice.DuoImeVoiceCapabilities

/**
 * `offline` flavor bridge: strictly offline, zero network dependencies, clamps engine selection to
 * [VoiceEngineKind.OFFLINE] and polish preset to [VoicePolishPreset.OFF].
 */
internal object VoiceFlavorBridge {
    val isOnlineFlavor: Boolean
        get() = false

    fun createVoiceCapabilities(context: Context): DuoImeVoiceCapabilities = DuoImeVoiceCapabilities(
        offlineCapability = DefaultOfflineVoiceCapability(context.applicationContext ?: context),
        onlineCapability = null
    )

    fun createModelDownloadCapabilities(context: Context): DuoImeModelDownloadCapabilities =
        DuoImeModelDownloadCapabilities()

    fun resolveEffectiveEngine(requested: VoiceEngineKind): VoiceEngineKind = VoiceEngineKind.OFFLINE

    fun resolveEffectivePolishPreset(requested: VoicePolishPreset): VoicePolishPreset = VoicePolishPreset.OFF

    fun createOfflineRecognizer(context: Context): VoiceRecognizer = OnnxVoiceRecognizer(context.applicationContext)

    fun createOnlineRecognizer(context: Context, settings: DuoImeSettings): VoiceRecognizer? = null

    fun createTextPolisher(context: Context, settings: DuoImeSettings): VoiceTextPolisher? = null

    fun clearOnlineApiKeysOnRestore(context: Context, clearStt: Boolean, clearPolish: Boolean): Boolean = true

    @Composable
    fun OnlineVoiceSettingsSection(settings: DuoImeSettings, onSettingsChanged: (DuoImeSettings) -> Unit) = Unit
}
