// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.engine.lite

import kotlin.concurrent.Volatile

/**
 * Pure-Kotlin persistence contract for [UserLearningStore] so non-JVM platforms (iOS/iPadOS)
 * and tests can back user phrase learning without coupling to `java.io.File`.
 */
public interface UserLearningStorage {
    /** Reads the serialized JSON payload, or returns `null` if no persisted payload exists yet. */
    public fun readPayload(): String?

    /** Atomically or durably persists [payload]. */
    public fun writePayload(payload: String)
}

/**
 * Ephemeral no-op [UserLearningStorage] used when persistence is disabled.
 */
public object NoOpUserLearningStorage : UserLearningStorage {
    override fun readPayload(): String? = null

    override fun writePayload(payload: String): Unit = Unit
}

/**
 * Pure-Kotlin in-memory [UserLearningStorage] suitable for unit tests and non-file hosts.
 */
public class InMemoryUserLearningStorage(
    initialPayload: String? = null
) : UserLearningStorage {
    @Volatile
    private var payload: String? = initialPayload

    override fun readPayload(): String? = payload

    override fun writePayload(payload: String) {
        this.payload = payload
    }

    /** Returns the latest stored JSON payload, or `null` if nothing has been written. */
    public fun snapshotPayload(): String? = payload
}
