// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.duoime.core.model.KeyboardPrefs
import dev.duoime.ui.theme.DuoThemePreset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Tracks E-Ink minimum-visible keycap stamps keyed strictly by `key.id` (never grid index):
 * - Guarantees short taps stay visibly stamped until `max(upTime, downTime + minVisibleMs)`.
 * - Long presses (`upTime - downTime >= minVisibleMs`) clear synchronously on lift with zero extra
 *   coroutine timer or extra e-paper refresh.
 */
internal class KeycapStampTracker(
    private val scope: CoroutineScope,
    private val onVisualChanged: () -> Unit,
    private val clockMs: () -> Long = { System.nanoTime() / NANOS_PER_MS }
) {
    private data class PointerStamp(
        val keyId: String,
        val downTimeMs: Long
    )

    private val activePointers = HashMap<Long, PointerStamp>(4)
    private val activeKeyIds = HashMap<String, Int>(4)
    private val lingeringStamps = LinkedHashMap<String, Job>(8)

    val hasActiveStamps: Boolean
        get() = activeKeyIds.isNotEmpty() || lingeringStamps.isNotEmpty()

    fun isStamped(keyId: String): Boolean = keyId in activeKeyIds || keyId in lingeringStamps

    fun onPointerDown(pointerId: Long, keyId: String, minVisibleMs: Long): Boolean {
        if (minVisibleMs <= 0L) return false
        lingeringStamps.remove(keyId)?.cancel()
        activePointers.remove(pointerId)?.let { prev ->
            decrementActiveKeyId(prev.keyId)
        }
        activePointers[pointerId] = PointerStamp(keyId = keyId, downTimeMs = clockMs())
        activeKeyIds[keyId] = (activeKeyIds[keyId] ?: 0) + 1
        return true
    }

    fun onPointerUp(pointerId: Long, minVisibleMs: Long): Boolean {
        val entry = activePointers.remove(pointerId) ?: return false
        decrementActiveKeyId(entry.keyId)
        if (entry.keyId in activeKeyIds) {
            return false
        }
        val safeMinMs = minVisibleMs.coerceAtLeast(0L)
        val upTimeMs = clockMs()
        val targetEndMs = maxOf(upTimeMs, entry.downTimeMs + safeMinMs)
        val remainingMs = targetEndMs - upTimeMs
        if (remainingMs <= 0L) {
            return true
        }
        val keyId = entry.keyId
        lingeringStamps.remove(keyId)?.cancel()
        lingeringStamps[keyId] = scope.launch {
            delay(remainingMs)
            if (lingeringStamps.remove(keyId) != null) {
                onVisualChanged()
            }
        }
        return false
    }

    fun onPointerCancel(pointerId: Long): Boolean {
        val entry = activePointers.remove(pointerId)
        var removed = entry != null
        if (entry != null) {
            decrementActiveKeyId(entry.keyId)
            if (entry.keyId !in activeKeyIds) {
                val cancelled = lingeringStamps.remove(entry.keyId)
                if (cancelled != null) {
                    cancelled.cancel()
                    removed = true
                }
            }
        }
        return removed
    }

    fun clearAll(): Boolean {
        val hadState = hasActiveStamps || activePointers.isNotEmpty()
        activePointers.clear()
        activeKeyIds.clear()
        if (lingeringStamps.isNotEmpty()) {
            lingeringStamps.values.forEach { it.cancel() }
            lingeringStamps.clear()
        }
        return hadState
    }

    private fun decrementActiveKeyId(keyId: String) {
        val count = activeKeyIds[keyId] ?: return
        if (count <= 1) {
            activeKeyIds.remove(keyId)
        } else {
            activeKeyIds[keyId] = count - 1
        }
    }

    private companion object {
        private const val NANOS_PER_MS = 1_000_000L
    }
}

internal fun resolveEffectiveEinkKeycapStampMs(themePreset: DuoThemePreset, configuredMs: Long): Long =
    if (themePreset == DuoThemePreset.EINK) KeyboardPrefs.clampEinkKeycapStampMs(configuredMs) else 0L

internal fun computeKeycapStampBorderWidthPx(hGapPx: Float, vGapPx: Float, density: Float): Float {
    val maxBorderPx = 2f * density.coerceAtLeast(1f)
    val halfGapPx = minOf(hGapPx, vGapPx).coerceAtLeast(0f) * 0.5f
    return minOf(maxBorderPx, halfGapPx)
}

internal fun DrawScope.drawKeycapStampPass(
    hitMap: KeyGridHitMap,
    stampTracker: KeycapStampTracker,
    borderColor: Color,
    borderWidthPx: Float,
    cornerRadiusPx: Float
) {
    if (!stampTracker.hasActiveStamps || borderWidthPx <= 0f) return
    val halfBorder = borderWidthPx * 0.5f
    val outerCornerRadius = CornerRadius(cornerRadiusPx + halfBorder, cornerRadiusPx + halfBorder)
    val outerStroke = Stroke(width = borderWidthPx)
    for (i in 0 until hitMap.size) {
        val key = hitMap.keys[i]
        if (!key.enabled || !stampTracker.isStamped(key.id)) continue
        val left = hitMap.left(i)
        val top = hitMap.top(i)
        val width = hitMap.right(i) - left
        val height = hitMap.bottom(i) - top
        drawRoundRect(
            color = borderColor,
            topLeft = Offset(left - halfBorder, top - halfBorder),
            size = Size(width + borderWidthPx, height + borderWidthPx),
            cornerRadius = outerCornerRadius,
            style = outerStroke
        )
    }
}

internal fun bindKeycapStampLifecycle(lifecycle: Lifecycle, onHide: () -> Unit): LifecycleEventObserver {
    val observer = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
            onHide()
        }
    }
    lifecycle.addObserver(observer)
    return observer
}

internal suspend fun collectInteractionSourceStamps(
    interactionSource: InteractionSource,
    keyId: String,
    tracker: KeycapStampTracker,
    minVisibleMsProvider: () -> Long,
    onVisualChanged: () -> Unit
) {
    val pointerIds = HashMap<PressInteraction.Press, Long>(2)
    var nextPointerId = 1L
    try {
        interactionSource.interactions.collect { interaction ->
            val (changed, nextId) = handleStampInteraction(
                interaction = interaction,
                keyId = keyId,
                tracker = tracker,
                minVisibleMsProvider = minVisibleMsProvider,
                pointerIds = pointerIds,
                nextPointerId = nextPointerId
            )
            nextPointerId = nextId
            if (changed) onVisualChanged()
        }
    } finally {
        if (cancelPendingStampPointers(tracker, pointerIds)) {
            onVisualChanged()
        }
    }
}

@Suppress("LongParameterList")
private fun handleStampInteraction(
    interaction: androidx.compose.foundation.interaction.Interaction,
    keyId: String,
    tracker: KeycapStampTracker,
    minVisibleMsProvider: () -> Long,
    pointerIds: MutableMap<PressInteraction.Press, Long>,
    nextPointerId: Long
): Pair<Boolean, Long> = when (interaction) {
    is PressInteraction.Press -> {
        val pid = nextPointerId
        pointerIds[interaction] = pid
        tracker.onPointerDown(pid, keyId, minVisibleMsProvider()) to (nextPointerId + 1L)
    }
    is PressInteraction.Release -> {
        val pid = pointerIds.remove(interaction.press)
        (pid != null && tracker.onPointerUp(pid, minVisibleMsProvider())) to nextPointerId
    }
    is PressInteraction.Cancel -> {
        val pid = pointerIds.remove(interaction.press)
        (pid != null && tracker.onPointerCancel(pid)) to nextPointerId
    }
    else -> false to nextPointerId
}

private fun cancelPendingStampPointers(
    tracker: KeycapStampTracker,
    pointerIds: MutableMap<PressInteraction.Press, Long>
): Boolean {
    if (pointerIds.isEmpty()) return false
    var anyCancelled = false
    for (pid in pointerIds.values) {
        if (tracker.onPointerCancel(pid)) anyCancelled = true
    }
    pointerIds.clear()
    return anyCancelled
}
