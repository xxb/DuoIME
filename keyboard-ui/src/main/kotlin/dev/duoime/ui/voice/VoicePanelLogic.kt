// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.voice

internal const val VOICE_EINK_MIN_FRAME_INTERVAL_MS: Long = 200L
internal const val VOICE_INLINE_WAVEFORM_BAR_COUNT: Int = 12

/**
 * Formats elapsed capture duration compactly as `MM:SS` on pure JVM.
 */
internal fun formatClockMmSs(durationMs: Long): String {
    val totalSeconds = (durationMs.coerceAtLeast(0L) / 1000L)
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    val minStr = if (minutes < 10L) "0$minutes" else minutes.toString()
    val secStr = if (seconds < 10L) "0$seconds" else seconds.toString()
    return "$minStr:$secStr"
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
 * Throttles E-Ink waveform and timer redraws to at least [minIntervalMs] (`200 ms`) between frames.
 */
internal fun shouldEmitEinkWaveformFrame(
    lastRenderMs: Long,
    nowMs: Long,
    minIntervalMs: Long = VOICE_EINK_MIN_FRAME_INTERVAL_MS
): Boolean = lastRenderMs < 0L || (nowMs - lastRenderMs) >= minIntervalMs
