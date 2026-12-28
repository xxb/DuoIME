// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.handwriting

import dev.duoime.core.model.ChineseVariant
import dev.duoime.core.sketch.SketchStroke

/**
 * Runtime readiness state for offline handwriting recognition.
 */
public enum class HandwritingStatus {
    READY,
    MODEL_NOT_INSTALLED,
    INITIALIZING,
    ERROR
}

/**
 * Single recognized handwriting candidate ranked by descending confidence score.
 */
public data class HandwritingCandidate(
    val text: String,
    val score: Float
)

/**
 * Immutable recognition request captured from active handwriting strokes.
 */
public data class HandwritingRequest(
    val strokes: List<SketchStroke>,
    val aspectRatio: Float,
    val variant: ChineseVariant,
    val maxCandidates: Int = DEFAULT_MAX_CANDIDATES
) {
    public companion object {
        public const val DEFAULT_MAX_CANDIDATES: Int = 20
    }
}

/**
 * Immutable recognition outcome produced by a [HandwritingRecognizer].
 */
public data class HandwritingResult(
    val candidates: List<HandwritingCandidate>,
    val status: HandwritingStatus
)

/**
 * Decoupled offline handwriting recognizer contract implemented by optional `:engine-handwriting`
 * so `:core`, `:keyboard-ui`, and `:duoime-embed` stay 100% pure Kotlin / zero native `.so`.
 */
public interface HandwritingRecognizer : AutoCloseable {
    public val status: HandwritingStatus

    public suspend fun recognize(request: HandwritingRequest): HandwritingResult

    public fun reloadModel(): HandwritingStatus
}
