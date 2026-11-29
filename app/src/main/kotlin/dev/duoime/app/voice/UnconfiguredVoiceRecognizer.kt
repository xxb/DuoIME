// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.voice

import dev.duoime.core.voice.VoiceEngineKind
import dev.duoime.core.voice.VoiceErrorCode
import dev.duoime.core.voice.VoiceRecognitionRequest
import dev.duoime.core.voice.VoiceRecognitionResult
import dev.duoime.core.voice.VoiceRecognizer
import dev.duoime.core.voice.VoiceRecognizerStatus

/**
 * Clean default [VoiceRecognizer] seam used before M4-2 (`:engine-voice-offline`) and M4-3
 * (`:engine-voice-online`) engines are wired: never fabricates transcripts and surfaces the exact
 * actionable `NO_MODEL` / `NOT_CONFIGURED` state once recording finishes.
 */
internal class UnconfiguredVoiceRecognizer(
    override val kind: VoiceEngineKind
) : VoiceRecognizer {
    override val status: VoiceRecognizerStatus = when (kind) {
        VoiceEngineKind.OFFLINE -> VoiceRecognizerStatus.MODEL_NOT_INSTALLED
        VoiceEngineKind.ONLINE -> VoiceRecognizerStatus.NOT_CONFIGURED
    }

    override suspend fun recognize(request: VoiceRecognitionRequest): VoiceRecognitionResult = VoiceRecognitionResult(
        rawText = "",
        status = status,
        errorCode = when (kind) {
            VoiceEngineKind.OFFLINE -> VoiceErrorCode.NO_MODEL
            VoiceEngineKind.ONLINE -> VoiceErrorCode.NOT_CONFIGURED
        }
    )

    override fun reloadModel(): VoiceRecognizerStatus = status

    override fun unloadSession() = Unit

    override fun close() = Unit
}
