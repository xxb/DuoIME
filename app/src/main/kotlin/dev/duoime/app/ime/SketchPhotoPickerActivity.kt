// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.ime

import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class PickerInitAction {
    LAUNCH_PICKER,
    RESUME_DECODE,
    WAIT_FOR_RESULT
}

internal fun resolvePickerInitAction(launchedPicker: Boolean, pendingUriString: String?): PickerInitAction = when {
    !pendingUriString.isNullOrBlank() -> PickerInitAction.RESUME_DECODE
    !launchedPicker -> PickerInitAction.LAUNCH_PICKER
    else -> PickerInitAction.WAIT_FOR_RESULT
}

internal sealed interface SketchPhotoPickOutcome {
    data class Loaded(val bitmap: Bitmap) : SketchPhotoPickOutcome

    data object Failed : SketchPhotoPickOutcome
}

/**
 * App-local in-process delivery channel between [SketchPhotoPickerActivity] and [DuoImeService].
 *
 * Stores at most one pending decoded software [Bitmap] (cleared cleanly in `DuoImeService.onDestroy`)
 * and never exposes URIs or files outside the app process.
 */
internal object SketchPhotoPickerBridge {
    private val pendingRef = AtomicReference<SketchPhotoPickOutcome?>(null)
    private val _signals = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val signals: SharedFlow<Unit> = _signals.asSharedFlow()

    fun deliver(outcome: SketchPhotoPickOutcome) {
        pendingRef.set(outcome)
        _signals.tryEmit(Unit)
    }

    fun hasPending(): Boolean = pendingRef.get() != null

    fun consumePending(): SketchPhotoPickOutcome? = pendingRef.getAndSet(null)

    fun clear() {
        pendingRef.set(null)
    }
}

/**
 * Translucent, non-exported trampoline activity launching the framework SAF document picker
 * (`ActivityResultContracts.OpenDocument` filtered to image MIME types) for whiteboard background
 * import.
 *
 * Decodes the selected URI into a bounded (`<= 1280px`) software [Bitmap] on [Dispatchers.IO]
 * before calling [finish] so the temporary SAF read grant is no longer required once control
 * returns to [DuoImeService].
 */
class SketchPhotoPickerActivity : ComponentActivity() {
    private var launchedPicker: Boolean = false
    private var pendingUriString: String? = null

    private val openDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) {
            pendingUriString = null
            finish()
            return@registerForActivityResult
        }
        pendingUriString = uri.toString()
        startDecodeAndFinish(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launchedPicker = savedInstanceState?.getBoolean(KEY_LAUNCHED_PICKER, false) == true
        pendingUriString = savedInstanceState?.getString(KEY_PENDING_URI)?.takeIf { it.isNotBlank() }
        when (resolvePickerInitAction(launchedPicker, pendingUriString)) {
            PickerInitAction.LAUNCH_PICKER -> {
                launchedPicker = true
                runCatching {
                    openDocumentLauncher.launch(arrayOf("image/*"))
                }.onFailure {
                    SketchPhotoPickerBridge.deliver(SketchPhotoPickOutcome.Failed)
                    finish()
                }
            }
            PickerInitAction.RESUME_DECODE -> {
                val uri = pendingUriString?.let { raw -> runCatching { Uri.parse(raw) }.getOrNull() }
                if (uri != null) {
                    startDecodeAndFinish(uri)
                } else {
                    pendingUriString = null
                    SketchPhotoPickerBridge.deliver(SketchPhotoPickOutcome.Failed)
                    finish()
                }
            }
            PickerInitAction.WAIT_FOR_RESULT -> Unit
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_LAUNCHED_PICKER, launchedPicker)
        pendingUriString?.let { outState.putString(KEY_PENDING_URI, it) }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun startDecodeAndFinish(uri: Uri) {
        lifecycleScope.launch {
            val bitmap = try {
                withContext(Dispatchers.IO) {
                    SketchBackgroundImporter.decodeBoundedSoftwareBitmap(applicationContext, uri)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                null
            }
            val outcome = if (bitmap != null) {
                SketchPhotoPickOutcome.Loaded(bitmap)
            } else {
                SketchPhotoPickOutcome.Failed
            }
            pendingUriString = null
            SketchPhotoPickerBridge.deliver(outcome)
            finish()
        }
    }

    private companion object {
        private const val KEY_LAUNCHED_PICKER: String = "duoime_sketch_picker_launched"
        private const val KEY_PENDING_URI: String = "duoime_sketch_picker_pending_uri"
    }
}
