// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.settings

import dev.duoime.engine.voice.offline.VoiceModelArchitecture
import dev.duoime.engine.voice.online.VoiceDownloadableModelId
import dev.duoime.runtime.download.DuoImeVoiceDownloadCapability
import dev.duoime.settings.OnlineModelButtonMode
import dev.duoime.settings.OnlineModelButtonPresentation
import dev.duoime.settings.resolveOnlineModelButtonPresentation
import org.junit.Assert.assertEquals
import org.junit.Test

class OnlineVoiceSettingsLogicTest {

    @Test
    fun downloadableModelIdsAlignWithSettingsCapabilityConstantsAndPresentation() {
        assertEquals(
            DuoImeVoiceDownloadCapability.MODEL_ID_SENSE_VOICE_SMALL,
            VoiceDownloadableModelId.SENSE_VOICE_SMALL.name
        )
        assertEquals(
            DuoImeVoiceDownloadCapability.MODEL_ID_PARAFORMER_ZH,
            VoiceDownloadableModelId.PARAFORMER_ZH.name
        )

        assertEquals(
            OnlineModelButtonPresentation(OnlineModelButtonMode.DOWNLOAD, highlighted = true),
            resolveOnlineModelButtonPresentation(
                isInstalled = false,
                installedArchitecture = null,
                targetModelId = VoiceDownloadableModelId.SENSE_VOICE_SMALL.name
            )
        )
        assertEquals(
            OnlineModelButtonPresentation(OnlineModelButtonMode.RE_DOWNLOAD, highlighted = false),
            resolveOnlineModelButtonPresentation(
                isInstalled = true,
                installedArchitecture = VoiceModelArchitecture.PARAFORMER,
                targetModelId = VoiceDownloadableModelId.PARAFORMER_ZH.name
            )
        )
    }
}
