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
import dev.duoime.app.DuoImeAppRuntime
import dev.duoime.runtime.voice.VoicePermissionInitAction
import dev.duoime.runtime.voice.VoicePermissionOutcome
import dev.duoime.runtime.voice.classifyVoicePermissionResult
import dev.duoime.runtime.voice.resolveVoicePermissionInitAction

/**
 * Translucent, non-exported trampoline activity requesting runtime `RECORD_AUDIO` permission on
 * behalf of `DuoImeService`, delivering outcomes into [DuoImeAppRuntime]'s instance-scoped
 * [dev.duoime.runtime.voice.VoicePermissionChannel].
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
        DuoImeAppRuntime.get(this).voicePermissionChannel.deliver(outcome)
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
                DuoImeAppRuntime.get(this).voicePermissionChannel.deliver(VoicePermissionOutcome.Granted)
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
                    DuoImeAppRuntime.get(this).voicePermissionChannel.deliver(VoicePermissionOutcome.Denied)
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
