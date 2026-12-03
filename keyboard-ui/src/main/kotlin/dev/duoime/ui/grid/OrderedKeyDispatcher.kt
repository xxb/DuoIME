// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.grid

import dev.duoime.core.layout.KeySpec
import dev.duoime.core.model.KeyAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Surface-level multi-touch rollover reorder buffer preserving touch-down order (`A, B, C`)
 * without changing commit-on-lift flick/long-press/abort gestures.
 *
 * When a later typing key lifts while an earlier-landed typing key is still unresolved, its
 * resolved [KeyAction] is held briefly until the earlier key resolves, aborts, or hits the shared
 * [BUFFER_TIMEOUT_MS] deadline from the first buffered release. Resting thumbs (`>= 380 ms`),
 * flick-armed keys, long-pressed keys, and explicit non-typing barriers never stall buffered taps.
 */
internal class OrderedKeyDispatcher(
    private val scope: CoroutineScope,
    private val onDispatch: (KeyAction) -> Unit,
    private val clockMs: () -> Long = { System.nanoTime() / NANOS_PER_MS }
) {
    private class TrackedEntry(
        val pointerId: Long,
        val downTimeMs: Long
    ) {
        var resolved: Boolean = false
        var action: KeyAction? = null
        var flickArmed: Boolean = false
        var longPressed: Boolean = false
    }

    private val entries = ArrayList<TrackedEntry>(INITIAL_CAPACITY)
    private var flushJob: Job? = null

    fun onPointerDown(pointerId: Long) {
        val existingIdx = entries.indexOfFirst { it.pointerId == pointerId }
        if (existingIdx >= 0) {
            entries.removeAt(existingIdx)
            drainResolvedHead()
        }
        entries.add(TrackedEntry(pointerId = pointerId, downTimeMs = clockMs()))
    }

    fun onBarrierDown() {
        flushBuffered()
    }

    fun setPointerFlickArmed(pointerId: Long, armed: Boolean) {
        val entry = entries.firstOrNull { it.pointerId == pointerId } ?: return
        entry.flickArmed = armed
    }

    fun markPointerLongPressed(pointerId: Long) {
        val entry = entries.firstOrNull { it.pointerId == pointerId } ?: return
        entry.longPressed = true
    }

    fun onPointerCancelled(pointerId: Long) {
        val removed = entries.removeAll { it.pointerId == pointerId }
        if (removed) {
            drainResolvedHead()
        }
    }

    fun onPointerUp(pointerId: Long, action: KeyAction?) {
        if (action == null) {
            onPointerCancelled(pointerId)
            return
        }
        val idx = entries.indexOfFirst { it.pointerId == pointerId }
        if (idx < 0) {
            if (!isTypingAction(action)) flushBuffered()
            onDispatch(action)
            return
        }
        if (!isTypingAction(action)) {
            entries.removeAt(idx)
            flushBuffered()
            onDispatch(action)
            return
        }

        val entry = entries[idx]
        pruneExemptUnresolvedBefore(entry, clockMs())
        entry.resolved = true
        entry.action = action

        val newIdx = entries.indexOf(entry)
        val blockedByEarlier = (0 until newIdx).any { !entries[it].resolved }
        if (!blockedByEarlier) {
            drainResolvedHead()
        } else {
            ensureFlushTimerStarted()
        }
    }

    fun flushBuffered() {
        flushJob?.cancel()
        flushJob = null
        if (entries.isEmpty()) return
        val toDispatch = buildList {
            for (entry in entries) {
                val resolvedAction = entry.action
                if (entry.resolved && resolvedAction != null) {
                    add(resolvedAction)
                }
            }
        }
        entries.clear()
        for (action in toDispatch) {
            onDispatch(action)
        }
    }

    private fun pruneExemptUnresolvedBefore(target: TrackedEntry, nowMs: Long) {
        val iterator = entries.iterator()
        while (iterator.hasNext()) {
            val candidate = iterator.next()
            if (candidate === target) break
            val timedOutHold = (nowMs - candidate.downTimeMs) >= RESTING_HOLD_SKIP_MS
            if (!candidate.resolved && (candidate.flickArmed || candidate.longPressed || timedOutHold)) {
                iterator.remove()
            }
        }
    }

    private fun drainResolvedHead() {
        val toDispatch = ArrayList<KeyAction>(entries.size)
        while (entries.isNotEmpty() && entries[0].resolved) {
            entries.removeAt(0).action?.let(toDispatch::add)
        }
        if (entries.none { it.resolved }) {
            flushJob?.cancel()
            flushJob = null
        }
        for (action in toDispatch) {
            onDispatch(action)
        }
    }

    private fun ensureFlushTimerStarted() {
        if (flushJob != null) return
        flushJob = scope.launch {
            delay(BUFFER_TIMEOUT_MS)
            flushJob = null
            flushBuffered()
        }
    }

    internal companion object {
        const val BUFFER_TIMEOUT_MS: Long = 200L
        const val RESTING_HOLD_SKIP_MS: Long = 380L
        private const val INITIAL_CAPACITY: Int = 8
        private const val NANOS_PER_MS: Long = 1_000_000L

        fun isTypingKey(key: KeySpec): Boolean = key.enabled && !key.repeatable && isTypingAction(key.action)

        fun isTypingAction(action: KeyAction): Boolean = action is KeyAction.Engine || action is KeyAction.Text
    }
}
