// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.voice

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

internal enum class VoicePermissionInitAction {
    ALREADY_GRANTED,
    LAUNCH_REQUEST,
    WAIT_FOR_RESULT
}

internal fun resolveVoicePermissionInitAction(
    launchedRequest: Boolean,
    alreadyGranted: Boolean
): VoicePermissionInitAction = when {
    alreadyGranted -> VoicePermissionInitAction.ALREADY_GRANTED
    !launchedRequest -> VoicePermissionInitAction.LAUNCH_REQUEST
    else -> VoicePermissionInitAction.WAIT_FOR_RESULT
}

internal sealed interface VoicePermissionOutcome {
    data object Granted : VoicePermissionOutcome

    data object Denied : VoicePermissionOutcome

    data object PermanentlyDenied : VoicePermissionOutcome
}

internal fun classifyVoicePermissionResult(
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
 * App-local in-process delivery channel between [VoicePermissionActivity] and [VoiceImeSessionHelper].
 */
internal object VoicePermissionBridge {
    private val pendingRef = AtomicReference<VoicePermissionOutcome?>(null)
    private val _signals = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val signals: SharedFlow<Unit> = _signals.asSharedFlow()

    fun deliver(outcome: VoicePermissionOutcome) {
        pendingRef.set(outcome)
        _signals.tryEmit(Unit)
    }

    fun hasPending(): Boolean = pendingRef.get() != null

    fun consumePending(): VoicePermissionOutcome? = pendingRef.getAndSet(null)

    fun clear() {
        pendingRef.set(null)
    }
}

/**
 * Translucent, non-exported trampoline activity requesting runtime `RECORD_AUDIO` permission on
 * behalf of `DuoImeService`.
 *
 * Mirrors M3-3 `SketchPhotoPickerActivity` lifecycle hardening:
 * - `exported="false"`, `excludeFromRecents="true"`, `finishOnTaskLaunch="true"`, `taskAffinity=""`
 * - NO `android:noHistory="true"` so the system permission dialog never prematurely destroys it.
 * - Persists [launchedRequest] across activity recreation via [onSaveInstanceState].
 */
class VoicePermissionActivity : ComponentActivity() {
    private var launchedRequest: Boolean = false
    private var shouldShowRationaleBefore: Boolean = false
    private var hadPriorPrompt: Boolean = false

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val showRationaleAfter = ActivityCompat.shouldShowRequestPermissionRationale(
            this,
            Manifest.permission.RECORD_AUDIO
        )
        val outcome = classifyVoicePermissionResult(
            granted = granted,
            shouldShowRationaleBefore = shouldShowRationaleBefore,
            shouldShowRationaleAfter = showRationaleAfter,
            hadPriorPrompt = hadPriorPrompt
        )
        VoicePermissionBridge.deliver(outcome)
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launchedRequest = savedInstanceState?.getBoolean(KEY_LAUNCHED_REQUEST, false) == true
        shouldShowRationaleBefore = savedInstanceState?.getBoolean(KEY_RATIONALE_BEFORE, false) == true
        hadPriorPrompt = savedInstanceState?.getBoolean(KEY_HAD_PRIOR_PROMPT)
            ?: intent.getBooleanExtra(EXTRA_HAD_PRIOR_PROMPT, false)
        val alreadyGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        when (resolveVoicePermissionInitAction(launchedRequest, alreadyGranted)) {
            VoicePermissionInitAction.ALREADY_GRANTED -> {
                VoicePermissionBridge.deliver(VoicePermissionOutcome.Granted)
                finish()
            }
            VoicePermissionInitAction.LAUNCH_REQUEST -> {
                launchedRequest = true
                shouldShowRationaleBefore = ActivityCompat.shouldShowRequestPermissionRationale(
                    this,
                    Manifest.permission.RECORD_AUDIO
                )
                runCatching {
                    requestPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }.onFailure {
                    VoicePermissionBridge.deliver(VoicePermissionOutcome.Denied)
                    finish()
                }
            }
            VoicePermissionInitAction.WAIT_FOR_RESULT -> Unit
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_LAUNCHED_REQUEST, launchedRequest)
        outState.putBoolean(KEY_RATIONALE_BEFORE, shouldShowRationaleBefore)
        outState.putBoolean(KEY_HAD_PRIOR_PROMPT, hadPriorPrompt)
    }

    internal companion object {
        const val EXTRA_HAD_PRIOR_PROMPT: String = "duoime_voice_perm_had_prior"
        private const val KEY_LAUNCHED_REQUEST: String = "duoime_voice_perm_launched"
        private const val KEY_RATIONALE_BEFORE: String = "duoime_voice_perm_rationale_before"
        private const val KEY_HAD_PRIOR_PROMPT: String = "duoime_voice_perm_had_prior_saved"
    }
}
