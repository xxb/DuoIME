// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.util

import kotlin.time.TimeSource

/**
 * Pure-Kotlin monotonic clock backed by [TimeSource.Monotonic] with a strictly positive base
 * offset so callers comparing timestamps against `0L` or `Long.MIN_VALUE` sentinels never observe
 * zero or negative timestamps immediately after process startup.
 */
public object DuoMonotonicClock {
    private const val BASE_OFFSET_MILLIS: Long = 1_000_000L
    private const val NANOS_PER_MILLI: Long = 1_000_000L
    private const val BASE_OFFSET_NANOS: Long = BASE_OFFSET_MILLIS * NANOS_PER_MILLI

    private val origin: TimeSource.Monotonic.ValueTimeMark = TimeSource.Monotonic.markNow()

    /** Returns monotonic elapsed nanoseconds plus a positive base offset. */
    public fun nowNanos(): Long = BASE_OFFSET_NANOS + origin.elapsedNow().inWholeNanoseconds

    /** Returns monotonic elapsed milliseconds plus a positive base offset. */
    public fun nowMillis(): Long = BASE_OFFSET_MILLIS + origin.elapsedNow().inWholeMilliseconds
}
