// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.download

import kotlinx.coroutines.flow.StateFlow

/**
 * High-level lifecycle phase for an optional host-injected online model download.
 */
public enum class ModelDownloadPhase {
    IDLE,
    DOWNLOADING,
    INSTALLING
}

/**
 * Network-module-agnostic failure classification surfaced by optional model download capabilities.
 */
public enum class ModelDownloadFailureKind {
    CONSENT_REQUIRED,
    UNSAFE_URL,
    HTTP_ERROR,
    NETWORK_ERROR,
    TIMEOUT,
    SHA256_MISMATCH,
    SIZE_LIMIT_EXCEEDED,
    IO_ERROR,
    INSTALL_FAILED
}

/**
 * Outcome feedback for an optional host-injected model download operation.
 */
public sealed interface ModelDownloadFeedback {
    public data class Installed(public val displayName: String) : ModelDownloadFeedback

    public data object Cancelled : ModelDownloadFeedback

    public data class Failed(
        public val kind: ModelDownloadFailureKind,
        public val detail: String = ""
    ) : ModelDownloadFeedback
}

/**
 * Progress and status snapshot exposed by optional handwriting/voice model download capabilities.
 */
public data class ModelDownloadUiState(
    public val activeModelId: String? = null,
    public val phase: ModelDownloadPhase = ModelDownloadPhase.IDLE,
    public val bytesDownloaded: Long = 0L,
    public val totalBytes: Long = 0L,
    public val fraction: Float = 0f,
    public val feedback: ModelDownloadFeedback? = null
) {
    public val isBusy: Boolean
        get() = phase != ModelDownloadPhase.IDLE
}

/**
 * Capability interface for optional online handwriting model downloads (injected strictly by online
 * hosts/flavors so `:duoime-runtime` and offline builds retain zero network dependencies).
 */
public interface DuoImeHandwritingDownloadCapability {
    public val uiState: StateFlow<ModelDownloadUiState>

    public fun startDownload()

    public fun cancelDownload()
}

/**
 * Capability interface for optional online offline-voice ASR model downloads (injected strictly by
 * online hosts/flavors so `:duoime-runtime` and offline builds retain zero network dependencies).
 */
public interface DuoImeVoiceDownloadCapability {
    public val uiState: StateFlow<ModelDownloadUiState>

    public fun startDownload(modelId: String, licenseConsentAccepted: Boolean = false)

    public fun cancelDownload()

    public companion object {
        public const val MODEL_ID_SENSE_VOICE_SMALL: String = "SENSE_VOICE_SMALL"
        public const val MODEL_ID_PARAFORMER_ZH: String = "PARAFORMER_ZH"
    }
}

/**
 * Bundle of optional model-download capabilities supplied to [dev.duoime.runtime.DuoImeRuntime].
 * Offline hosts leave both fields `null`.
 */
public data class DuoImeModelDownloadCapabilities(
    public val handwritingDownloader: DuoImeHandwritingDownloadCapability? = null,
    public val voiceDownloader: DuoImeVoiceDownloadCapability? = null
)
