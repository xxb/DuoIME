// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.voice

import dev.duoime.core.model.ChineseVariant

/**
 * Voice recognition backend selected by the user (only [OFFLINE] is available in the `offline`
 * flavor; `online` flavor supports switching between [OFFLINE] and [ONLINE]).
 */
enum class VoiceEngineKind {
    OFFLINE,
    ONLINE
}

/**
 * Runtime readiness state for a [VoiceRecognizer].
 */
enum class VoiceRecognizerStatus {
    READY,
    MODEL_NOT_INSTALLED,
    NOT_CONFIGURED,
    INITIALIZING,
    ERROR
}

/**
 * Lifecycle phase rendered by `DuoVoicePanel`.
 */
enum class VoicePhase {
    IDLE,
    RECORDING,
    TRANSCRIBING,
    POLISHING,
    PREVIEW,
    ERROR
}

/**
 * Fail-closed voice lockout reason blocking both offline mic capture and online network I/O when
 * the user explicitly enables Incognito mode or a host opts out via `"allowVoice": false`.
 */
enum class VoiceLockoutReason {
    NONE,
    INCOGNITO,
    HOST_DISABLED
}

/**
 * Optional Stage-2 LLM polish preset (`online` flavor only).
 */
enum class VoicePolishPreset {
    OFF,
    CLEAN,
    CONCISE,
    TRANSLATE_EN_ZH,
    CUSTOM
}

/**
 * Optional spoken-language hint passed to ASR / polish backends.
 */
enum class VoiceLanguageHint {
    AUTO,
    CHINESE,
    ENGLISH
}

/**
 * Structured error & actionable inline card codes for `DuoVoicePanel`.
 */
enum class VoiceErrorCode {
    NO_PERMISSION,
    PERMISSION_PERMANENTLY_DENIED,
    NO_MODEL,
    NOT_CONFIGURED,
    LOCKED_OUT,
    AUDIO_UNAVAILABLE,
    TOO_SHORT,
    EMPTY_SPEECH,
    RECOGNITION_FAILED,
    NETWORK_ERROR,
    TIMEOUT
}

/**
 * Immutable audio recognition request handed to a [VoiceRecognizer].
 *
 * Callers own the backing [pcm16Samples] array and MUST zero it (`pcm16Samples.fill(0)`) once
 * recognition finishes, cancels, or fails.
 */
data class VoiceRecognitionRequest(
    val pcm16Samples: ShortArray,
    val sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ,
    val languageHint: VoiceLanguageHint = VoiceLanguageHint.AUTO,
    val variant: ChineseVariant = ChineseVariant.SIMPLIFIED
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VoiceRecognitionRequest) return false
        return pcm16Samples.contentEquals(other.pcm16Samples) &&
            sampleRateHz == other.sampleRateHz &&
            languageHint == other.languageHint &&
            variant == other.variant
    }

    override fun hashCode(): Int {
        var result = pcm16Samples.contentHashCode()
        result = 31 * result + sampleRateHz
        result = 31 * result + languageHint.hashCode()
        result = 31 * result + variant.hashCode()
        return result
    }

    companion object {
        const val DEFAULT_SAMPLE_RATE_HZ: Int = 16_000
    }
}

/**
 * Immutable recognition outcome produced by a [VoiceRecognizer].
 *
 * Recognizers return cleaned raw text WITHOUT running OpenCC S2T so `VoiceTranscriptPostProcessor`
 * remains the single owner of strict single-pass S2T conversion.
 */
data class VoiceRecognitionResult(
    val rawText: String,
    val status: VoiceRecognizerStatus = VoiceRecognizerStatus.READY,
    val errorCode: VoiceErrorCode? = null,
    val errorDetail: String? = null,
    val detectedLanguage: String? = null
) {
    val isSuccess: Boolean
        get() = errorCode == null && status == VoiceRecognizerStatus.READY
}

/**
 * Decoupled ASR recognizer contract implemented by `:engine-voice-offline` (M4-2) and
 * `:engine-voice-online` (M4-3) so `:core`, `:keyboard-ui`, and `:duoime-embed` stay pure Kotlin.
 */
interface VoiceRecognizer : AutoCloseable {
    val kind: VoiceEngineKind
    val status: VoiceRecognizerStatus

    suspend fun recognize(request: VoiceRecognitionRequest): VoiceRecognitionResult

    fun warmUpSession() {}

    fun cancelWarmUp() {}

    fun reloadModel(): VoiceRecognizerStatus

    fun unloadSession()
}

/**
 * Immutable Stage-2 LLM polish request (`online` flavor only).
 */
data class VoicePolishRequest(
    val rawText: String,
    val preset: VoicePolishPreset,
    val targetVariant: ChineseVariant,
    val languageHint: VoiceLanguageHint = VoiceLanguageHint.AUTO,
    val customPrompt: String? = null
)

/**
 * Immutable Stage-2 LLM polish outcome.
 *
 * When [targetVariantApplied] is `true` and the active variant is [ChineseVariant.TRADITIONAL],
 * callers MUST skip local OpenCC S2T to avoid non-idempotent double conversion.
 */
data class VoicePolishResult(
    val polishedText: String?,
    val targetVariantApplied: Boolean = false,
    val fellBackToRaw: Boolean = false,
    val errorCode: VoiceErrorCode? = null,
    val errorDetail: String? = null
)

/**
 * Decoupled optional Stage-2 LLM text polisher contract (`online` flavor only).
 */
interface VoiceTextPolisher : AutoCloseable {
    suspend fun polish(request: VoicePolishRequest): VoicePolishResult

    override fun close() = Unit
}

/**
 * Immutable UI state snapshot rendered by `DuoVoicePanel` (marked Compose-stable via
 * `config/compose/stability.conf`).
 */
data class VoicePanelState(
    val available: Boolean = true,
    val phase: VoicePhase = VoicePhase.IDLE,
    val engineKind: VoiceEngineKind = VoiceEngineKind.OFFLINE,
    val onlineSupported: Boolean = false,
    val languageHint: VoiceLanguageHint = VoiceLanguageHint.AUTO,
    val polishPreset: VoicePolishPreset = VoicePolishPreset.OFF,
    val lockoutReason: VoiceLockoutReason = VoiceLockoutReason.NONE,
    val errorCode: VoiceErrorCode? = null,
    val errorDetail: String? = null,
    val elapsedMs: Long = 0L,
    val maxDurationMs: Long = DEFAULT_MAX_DURATION_MS,
    val warningDurationMs: Long = DEFAULT_WARNING_DURATION_MS,
    val waveformLevels: List<Float> = emptyList(),
    val interimText: String = "",
    val rawText: String = "",
    val polishedText: String? = null,
    val showingRaw: Boolean = false,
    val polishFellBackNotice: Boolean = false,
    val lastAutoInsertedText: String? = null,
    val recognitionLatencyMs: Long? = null,
    val polishLatencyMs: Long? = null,
    val canOpenSettings: Boolean = false,
    val isPushToTalkActive: Boolean = false
) {
    val isLockedOut: Boolean
        get() = lockoutReason != VoiceLockoutReason.NONE

    val isNearLimit: Boolean
        get() = phase == VoicePhase.RECORDING && elapsedMs >= warningDurationMs

    val activePreviewText: String
        get() = if (showingRaw || polishedText.isNullOrBlank()) rawText else polishedText

    companion object {
        const val DEFAULT_MAX_DURATION_MS: Long = 60_000L
        const val DEFAULT_WARNING_DURATION_MS: Long = 50_000L

        val UNAVAILABLE: VoicePanelState = VoicePanelState(available = false)
    }
}

/**
 * Semantic UI actions emitted by `DuoVoicePanel` to the voice session host.
 */
sealed interface VoiceUiAction {
    data object StartRecording : VoiceUiAction

    data object PromoteToPushToTalk : VoiceUiAction

    data object StopRecording : VoiceUiAction

    data object Cancel : VoiceUiAction

    data object InsertActive : VoiceUiAction

    data object InsertRaw : VoiceUiAction

    data object SubmitEnter : VoiceUiAction

    data object SubmitNewline : VoiceUiAction

    data object Redo : VoiceUiAction

    data object UndoLastInsert : VoiceUiAction

    data object ClearUndoBanner : VoiceUiAction

    data class SelectEngine(val kind: VoiceEngineKind) : VoiceUiAction

    data class SelectLanguageHint(val hint: VoiceLanguageHint) : VoiceUiAction

    data class SelectPolishPreset(val preset: VoicePolishPreset) : VoiceUiAction

    data class SetShowingRaw(val showRaw: Boolean) : VoiceUiAction

    data object RequestPermission : VoiceUiAction

    data object OpenAppSettings : VoiceUiAction

    data object OpenVoiceSettings : VoiceUiAction

    data object ClosePanel : VoiceUiAction
}
