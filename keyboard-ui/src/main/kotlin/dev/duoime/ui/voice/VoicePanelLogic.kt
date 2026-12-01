// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.voice

import androidx.compose.runtime.Immutable
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.EnterBehavior
import dev.duoime.core.voice.VoiceLanguageHint
import dev.duoime.core.voice.VoicePhase
import dev.duoime.core.voice.VoicePolishPreset
import dev.duoime.core.voice.VoiceUiAction

internal const val VOICE_COMPACT_PANEL_THRESHOLD_DP: Float = 210f
private const val VOICE_MAX_CHROME_HEIGHT_RATIO: Float = 0.62f
internal const val VOICE_EINK_MIN_FRAME_INTERVAL_MS: Long = 200L
internal const val VOICE_PTT_HOLD_THRESHOLD_MS: Long = 300L
internal const val VOICE_WAVEFORM_BAR_COUNT: Int = 24

/**
 * Pure-JVM adaptive vertical chrome metrics for [DuoVoicePanel], mirroring
 * `SketchPanelLayoutMetrics` so the panel fits Display 0 (`1920x1080`), Display 2 (`1280x960`),
 * compact inline heights (`40%–95%`), and opposite-screen overlays without clipping.
 */
@Immutable
internal data class VoicePanelLayoutMetrics(
    val topStripHeightDp: Float,
    val bottomBarHeightDp: Float,
    val rowSpacingDp: Float,
    val verticalPaddingDp: Float
) {
    fun totalChromeHeightDp(): Float = verticalPaddingDp * 2f +
        topStripHeightDp +
        rowSpacingDp * 2f +
        bottomBarHeightDp
}

internal fun resolveVoicePanelLayoutMetrics(
    availableHeightDp: Float,
    defaultVerticalPaddingDp: Float = 6f
): VoicePanelLayoutMetrics {
    if (!availableHeightDp.isFinite() || availableHeightDp <= 0f || availableHeightDp >= VOICE_COMPACT_PANEL_THRESHOLD_DP) {
        return VoicePanelLayoutMetrics(
            topStripHeightDp = 34f,
            bottomBarHeightDp = 48f,
            rowSpacingDp = 6f,
            verticalPaddingDp = defaultVerticalPaddingDp
        )
    }
    val compact = VoicePanelLayoutMetrics(
        topStripHeightDp = 26f,
        bottomBarHeightDp = 34f,
        rowSpacingDp = 3f,
        verticalPaddingDp = 2f
    )
    val maxChromeDp = availableHeightDp * VOICE_MAX_CHROME_HEIGHT_RATIO
    val compactChromeDp = compact.totalChromeHeightDp()
    if (compactChromeDp <= maxChromeDp || compactChromeDp <= 0f) {
        return compact
    }
    val scale = (maxChromeDp / compactChromeDp).coerceIn(0.1f, 1f)
    return VoicePanelLayoutMetrics(
        topStripHeightDp = compact.topStripHeightDp * scale,
        bottomBarHeightDp = compact.bottomBarHeightDp * scale,
        rowSpacingDp = compact.rowSpacingDp * scale,
        verticalPaddingDp = compact.verticalPaddingDp * scale
    )
}

/**
 * Formats elapsed / maximum voice capture duration as `MM:SS / MM:SS` cleanly on pure JVM.
 */
internal fun formatVoiceDuration(elapsedMs: Long, maxDurationMs: Long): String =
    "${formatClockMmSs(elapsedMs)} / ${formatClockMmSs(maxDurationMs)}"

internal fun formatClockMmSs(durationMs: Long): String {
    val totalSeconds = (durationMs.coerceAtLeast(0L) / 1000L)
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    val minStr = if (minutes < 10L) "0$minutes" else minutes.toString()
    val secStr = if (seconds < 10L) "0$seconds" else seconds.toString()
    return "$minStr:$secStr"
}

/**
 * Formats ASR recognition / LLM polish elapsed milliseconds compactly cleanly on pure JVM:
 * `< 1000ms` as `<n>ms`, `>= 1000ms` as `<s.cc>s` (2 decimal places rounded to nearest 10ms).
 */
internal fun formatVoiceLatency(latencyMs: Long): String {
    val safeMs = latencyMs.coerceAtLeast(0L)
    if (safeMs < 1_000L) {
        return "${safeMs}ms"
    }
    val hundredths = (safeMs + 5L) / 10L
    val wholeSeconds = hundredths / 100L
    val remHundredths = (hundredths % 100L).toString().padStart(2, '0')
    return "$wholeSeconds.${remHundredths}s"
}

/**
 * Quantizes a normalized `0f..1f` waveform amplitude into 4 crisp discrete steps for E-Ink displays
 * so black-on-white bars render sharply without half-tone smearing.
 */
internal fun quantizeEinkBarLevel(level: Float): Float {
    val clamped = if (level.isFinite()) level.coerceIn(0f, 1f) else 0f
    return when {
        clamped < 0.22f -> 0.18f
        clamped < 0.48f -> 0.45f
        clamped < 0.75f -> 0.72f
        else -> 1.0f
    }
}

/**
 * Throttles E-Ink waveform redraws to at least [minIntervalMs] (`200 ms`) between frames.
 */
internal fun shouldEmitEinkWaveformFrame(
    lastRenderMs: Long,
    nowMs: Long,
    minIntervalMs: Long = VOICE_EINK_MIN_FRAME_INTERVAL_MS
): Boolean = lastRenderMs < 0L || (nowMs - lastRenderMs) >= minIntervalMs

internal fun nextVoiceLanguageHint(current: VoiceLanguageHint): VoiceLanguageHint = when (current) {
    VoiceLanguageHint.AUTO -> VoiceLanguageHint.CHINESE
    VoiceLanguageHint.CHINESE -> VoiceLanguageHint.ENGLISH
    VoiceLanguageHint.ENGLISH -> VoiceLanguageHint.AUTO
}

internal fun nextVoicePolishPreset(current: VoicePolishPreset): VoicePolishPreset = when (current) {
    VoicePolishPreset.OFF -> VoicePolishPreset.CLEAN
    VoicePolishPreset.CLEAN -> VoicePolishPreset.CONCISE
    VoicePolishPreset.CONCISE -> VoicePolishPreset.TRANSLATE_EN_ZH
    VoicePolishPreset.TRANSLATE_EN_ZH -> VoicePolishPreset.CUSTOM
    VoicePolishPreset.CUSTOM -> VoicePolishPreset.OFF
}

/**
 * Pure-JVM gesture state machine supporting BOTH tap-to-toggle AND press-and-hold (`> 300ms`)
 * push-to-talk on the center Mic/Stop pad:
 * - Press from `IDLE`/`ERROR`: immediately starts recording (`StartRecording`).
 *   * Release `< 300ms`: remains in hands-free tap-to-toggle recording.
 *   * Hold `>= 300ms`: promotes to push-to-talk (`PromoteToPushToTalk`); release stops recording (`StopRecording`).
 * - Press while already `RECORDING` (tap-to-toggle): release stops recording (`StopRecording`).
 */
internal class VoiceMicGestureMachine(
    private val holdThresholdMs: Long = VOICE_PTT_HOLD_THRESHOLD_MS
) {
    private var pressDownTimeMs: Long = -1L
    private var startedRecordingOnDown: Boolean = false
    private var promotedToPushToTalk: Boolean = false
    private var wasAlreadyRecordingOnDown: Boolean = false

    val isPressed: Boolean
        get() = pressDownTimeMs >= 0L

    fun onPressDown(phase: VoicePhase, nowMs: Long): VoiceUiAction? {
        reset()
        return when (phase) {
            VoicePhase.IDLE, VoicePhase.ERROR -> {
                pressDownTimeMs = nowMs
                startedRecordingOnDown = true
                VoiceUiAction.StartRecording
            }
            VoicePhase.RECORDING -> {
                pressDownTimeMs = nowMs
                wasAlreadyRecordingOnDown = true
                null
            }
            VoicePhase.TRANSCRIBING, VoicePhase.POLISHING, VoicePhase.PREVIEW -> null
        }
    }

    fun onHoldThresholdElapsed(phase: VoicePhase, nowMs: Long): VoiceUiAction? {
        if (!startedRecordingOnDown || promotedToPushToTalk || pressDownTimeMs < 0L) return null
        if (phase != VoicePhase.RECORDING) return null
        if ((nowMs - pressDownTimeMs) < holdThresholdMs) return null
        promotedToPushToTalk = true
        return VoiceUiAction.PromoteToPushToTalk
    }

    fun onRelease(phase: VoicePhase, nowMs: Long, cancelled: Boolean = false): VoiceUiAction? {
        if (pressDownTimeMs < 0L) return null
        val heldMs = (nowMs - pressDownTimeMs).coerceAtLeast(0L)
        val startedHere = startedRecordingOnDown
        val alreadyRecording = wasAlreadyRecordingOnDown
        val wasPtt = promotedToPushToTalk || (startedHere && heldMs >= holdThresholdMs)
        reset()

        if (cancelled) {
            return if (startedHere && wasPtt && phase == VoicePhase.RECORDING) {
                VoiceUiAction.StopRecording
            } else {
                null
            }
        }
        return when {
            alreadyRecording && phase == VoicePhase.RECORDING -> VoiceUiAction.StopRecording
            startedHere && wasPtt && phase == VoicePhase.RECORDING -> VoiceUiAction.StopRecording
            else -> null
        }
    }

    fun reset() {
        pressDownTimeMs = -1L
        startedRecordingOnDown = false
        promotedToPushToTalk = false
        wasAlreadyRecordingOnDown = false
    }
}

/**
 * Resolves the tap-to-toggle accessibility click action (TalkBack / Switch Access) for `VoiceMicPad`.
 */
internal fun resolveVoiceMicAccessibilityAction(phase: VoicePhase, enabled: Boolean): VoiceUiAction? {
    if (!enabled) return null
    return when (phase) {
        VoicePhase.IDLE, VoicePhase.ERROR -> VoiceUiAction.StartRecording
        VoicePhase.RECORDING -> VoiceUiAction.StopRecording
        VoicePhase.TRANSCRIBING, VoicePhase.POLISHING, VoicePhase.PREVIEW -> null
    }
}

/**
 * Pure-JVM presentation kind for the adaptive Enter/Action button in [DuoVoicePanel].
 */
internal enum class VoiceEnterActionKind {
    SEND,
    SEARCH,
    GO,
    DONE,
    NEXT,
    PREVIOUS,
    CUSTOM_ACTION,
    NEWLINE;

    val isHighlightedAction: Boolean
        get() = this != NEWLINE
}

/**
 * Maps an editor's [EnterBehavior] to a localized [VoiceEnterActionKind] without touching Android APIs.
 */
internal fun resolveVoiceEnterActionKind(enterBehavior: EnterBehavior): VoiceEnterActionKind = when (enterBehavior) {
    EnterBehavior.Newline -> VoiceEnterActionKind.NEWLINE
    is EnterBehavior.EditorAction -> when (enterBehavior.actionId) {
        EditorContext.IME_ACTION_SEND -> VoiceEnterActionKind.SEND
        EditorContext.IME_ACTION_SEARCH -> VoiceEnterActionKind.SEARCH
        EditorContext.IME_ACTION_GO -> VoiceEnterActionKind.GO
        EditorContext.IME_ACTION_DONE -> VoiceEnterActionKind.DONE
        EditorContext.IME_ACTION_NEXT -> VoiceEnterActionKind.NEXT
        EditorContext.IME_ACTION_PREVIOUS -> VoiceEnterActionKind.PREVIOUS
        else -> VoiceEnterActionKind.CUSTOM_ACTION
    }
}
