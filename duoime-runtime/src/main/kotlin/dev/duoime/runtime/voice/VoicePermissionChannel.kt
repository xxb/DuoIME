// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.voice

import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Initial action decision for a host-owned runtime `RECORD_AUDIO` permission trampoline Activity.
 */
public enum class VoicePermissionInitAction {
    ALREADY_GRANTED,
    LAUNCH_REQUEST,
    WAIT_FOR_RESULT
}

public fun resolveVoicePermissionInitAction(
    launchedRequest: Boolean,
    alreadyGranted: Boolean
): VoicePermissionInitAction = when {
    alreadyGranted -> VoicePermissionInitAction.ALREADY_GRANTED
    !launchedRequest -> VoicePermissionInitAction.LAUNCH_REQUEST
    else -> VoicePermissionInitAction.WAIT_FOR_RESULT
}

/**
 * Outcome delivered by a host permission trampoline Activity into [VoicePermissionChannel].
 */
public sealed interface VoicePermissionOutcome {
    public data object Granted : VoicePermissionOutcome

    public data object Denied : VoicePermissionOutcome

    public data object PermanentlyDenied : VoicePermissionOutcome
}

public fun classifyVoicePermissionResult(
    granted: Boolean,
    shouldShowRationaleBefore: Boolean,
    shouldShowRationaleAfter: Boolean,
    hadPriorPrompt: Boolean = false
): VoicePermissionOutcome = when {
    granted -> VoicePermissionOutcome.Granted
    shouldShowRationaleAfter -> VoicePermissionOutcome.Denied
    shouldShowRationaleBefore || hadPriorPrompt -> VoicePermissionOutcome.PermanentlyDenied
    else -> VoicePermissionOutcome.Denied
}

/**
 * Instance-scoped, in-process delivery channel between a host's `RECORD_AUDIO` permission
 * trampoline Activity and [VoiceImeSessionHelper].
 */
public class VoicePermissionChannel {
    private val pendingRef = AtomicReference<VoicePermissionOutcome?>(null)
    private val _signals = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    public val signals: SharedFlow<Unit> = _signals.asSharedFlow()

    public fun deliver(outcome: VoicePermissionOutcome) {
        pendingRef.set(outcome)
        _signals.tryEmit(Unit)
    }

    public fun hasPending(): Boolean = pendingRef.get() != null

    public fun consumePending(): VoicePermissionOutcome? = pendingRef.getAndSet(null)

    public fun clear() {
        pendingRef.set(null)
    }
}
