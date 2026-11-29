// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.ime

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import androidx.annotation.RequiresApi
import dev.duoime.core.engine.InputSink
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.sketch.SketchExportTarget
import dev.duoime.core.sketch.SketchMode
import dev.duoime.core.sketch.SketchStatusCode
import dev.duoime.embed.KeyboardController
import dev.duoime.ui.theme.DuoThemePreset
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Pure-Android framework-only background image importer for the DuoIME whiteboard.
 *
 * - Reads clipboard image URIs inside the IME with zero Activity transition.
 * - Enforces a `<= 32 MiB` stream read cap before decoding.
 * - Decodes EXIF-oriented, `<= 1280px` long-side software `Bitmap`s (`ImageDecoder` on API 28+,
 *   `BitmapFactory` + `android.media.ExifInterface` on API 26–27).
 */
internal object SketchBackgroundImporter {
    const val MAX_BACKGROUND_DIM_PX: Int = 1280
    const val MAX_IMAGE_STREAM_BYTES: Long = 32L * 1024L * 1024L
    private const val STREAM_BUFFER_BYTES: Int = 16 * 1024

    internal data class ExifOrientationOp(
        val rotationDegrees: Float = 0f,
        val flipHorizontal: Boolean = false,
        val flipVertical: Boolean = false
    ) {
        val isIdentity: Boolean
            get() = rotationDegrees == 0f && !flipHorizontal && !flipVertical
    }

    internal fun hasAnyImageMime(mimeTypes: List<String>): Boolean = mimeTypes.any { raw ->
        val base = raw.substringBefore(';').trim().lowercase()
        base.startsWith("image/") && base.length > "image/".length
    }

    internal fun computeTargetDecodeSize(
        srcWidth: Int,
        srcHeight: Int,
        maxLongSidePx: Int = MAX_BACKGROUND_DIM_PX
    ): Pair<Int, Int> {
        if (srcWidth <= 0 || srcHeight <= 0 || maxLongSidePx <= 0) return 1 to 1
        val longSide = maxOf(srcWidth, srcHeight)
        if (longSide <= maxLongSidePx) return srcWidth to srcHeight
        val scale = maxLongSidePx.toFloat() / longSide.toFloat()
        val w = (srcWidth * scale).roundToInt().coerceIn(1, maxLongSidePx)
        val h = (srcHeight * scale).roundToInt().coerceIn(1, maxLongSidePx)
        return w to h
    }

    internal fun computeSampleSize(srcWidth: Int, srcHeight: Int, maxLongSidePx: Int = MAX_BACKGROUND_DIM_PX): Int {
        if (srcWidth <= 0 || srcHeight <= 0 || maxLongSidePx <= 0) return 1
        var sample = 1
        while (maxOf(srcWidth / sample, srcHeight / sample) > maxLongSidePx * 2) {
            sample *= 2
        }
        return sample.coerceAtLeast(1)
    }

    @SuppressLint("ExifInterface")
    internal fun resolveExifOrientation(orientation: Int): ExifOrientationOp = when (orientation) {
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> ExifOrientationOp(flipHorizontal = true)
        ExifInterface.ORIENTATION_ROTATE_180 -> ExifOrientationOp(rotationDegrees = 180f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> ExifOrientationOp(flipVertical = true)
        ExifInterface.ORIENTATION_TRANSPOSE -> ExifOrientationOp(rotationDegrees = 270f, flipHorizontal = true)
        ExifInterface.ORIENTATION_ROTATE_90 -> ExifOrientationOp(rotationDegrees = 90f)
        ExifInterface.ORIENTATION_TRANSVERSE -> ExifOrientationOp(rotationDegrees = 90f, flipHorizontal = true)
        ExifInterface.ORIENTATION_ROTATE_270 -> ExifOrientationOp(rotationDegrees = 270f)
        else -> ExifOrientationOp()
    }

    internal fun readBoundedStreamBytes(input: InputStream, maxBytes: Long = MAX_IMAGE_STREAM_BYTES): ByteArray? {
        if (maxBytes <= 0L) return null
        val out = ByteArrayOutputStream()
        val buf = ByteArray(STREAM_BUFFER_BYTES)
        var total = 0L
        while (true) {
            val read = input.read(buf)
            if (read < 0) break
            total += read
            if (total > maxBytes) return null
            out.write(buf, 0, read)
        }
        return if (total == 0L) null else out.toByteArray()
    }

    @Suppress("TooGenericExceptionCaught")
    fun readClipboardImageUri(context: Context): Uri? {
        val appContext = context.applicationContext
        val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
        return try {
            extractClipboardImageUri(cm.primaryClip) { uri -> appContext.contentResolver.getType(uri) }
        } catch (_: Throwable) {
            null
        }
    }

    internal fun extractClipboardImageUri(clip: ClipData?, mimeResolver: (Uri) -> String? = { null }): Uri? {
        if (clip == null || clip.itemCount <= 0) return null
        val desc = clip.description
        val descMimes = if (desc != null) {
            List(desc.mimeTypeCount) { idx -> desc.getMimeType(idx).orEmpty() }
        } else {
            emptyList()
        }
        val descHasImage = hasAnyImageMime(descMimes)
        for (i in 0 until clip.itemCount) {
            val uri = clip.getItemAt(i)?.uri ?: continue
            if (descHasImage) return uri
            val resolvedMime = mimeResolver(uri)
            if (resolvedMime != null && hasAnyImageMime(listOf(resolvedMime))) {
                return uri
            }
        }
        return null
    }

    @Suppress("TooGenericExceptionCaught")
    fun decodeBoundedSoftwareBitmap(
        context: Context,
        uri: Uri,
        maxLongSidePx: Int = MAX_BACKGROUND_DIM_PX,
        maxStreamBytes: Long = MAX_IMAGE_STREAM_BYTES
    ): Bitmap? {
        val bytes = try {
            context.applicationContext.contentResolver.openInputStream(uri)?.use { stream ->
                readBoundedStreamBytes(stream, maxStreamBytes)
            }
        } catch (_: Throwable) {
            null
        } ?: return null

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                decodeWithImageDecoderApi28Plus(bytes, maxLongSidePx)
            } else {
                decodeWithBitmapFactoryLegacy(bytes, maxLongSidePx)
            }
        } catch (_: Throwable) {
            null
        }
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun decodeWithImageDecoderApi28Plus(bytes: ByteArray, maxLongSidePx: Int): Bitmap {
        val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
        return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val (targetW, targetH) = computeTargetDecodeSize(
                srcWidth = info.size.width,
                srcHeight = info.size.height,
                maxLongSidePx = maxLongSidePx
            )
            decoder.setTargetSize(targetW, targetH)
        }
    }

    @SuppressLint("ExifInterface")
    private fun decodeWithBitmapFactoryLegacy(bytes: ByteArray, maxLongSidePx: Int): Bitmap? {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)
        if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = computeSampleSize(boundsOpts.outWidth, boundsOpts.outHeight, maxLongSidePx)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) ?: return null
        val orientation = runCatching {
            ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val oriented = applyExifOrientationLegacy(decoded, resolveExifOrientation(orientation))
        return scaleDownLegacyIfNeeded(oriented, maxLongSidePx)
    }

    private fun applyExifOrientationLegacy(source: Bitmap, op: ExifOrientationOp): Bitmap {
        if (op.isIdentity) return source
        val matrix = Matrix()
        if (op.flipHorizontal) matrix.postScale(-1f, 1f)
        if (op.flipVertical) matrix.postScale(1f, -1f)
        if (op.rotationDegrees != 0f) matrix.postRotate(op.rotationDegrees)
        val transformed = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
        if (transformed !== source) {
            source.recycle()
        }
        return transformed
    }

    private fun scaleDownLegacyIfNeeded(source: Bitmap, maxLongSidePx: Int): Bitmap {
        val (targetW, targetH) = computeTargetDecodeSize(source.width, source.height, maxLongSidePx)
        if (targetW == source.width && targetH == source.height) return source
        val scaled = Bitmap.createScaledBitmap(source, targetW, targetH, true)
        if (scaled !== source) {
            source.recycle()
        }
        return scaled
    }
}

/**
 * Pure-JVM guard ensuring an asynchronous clipboard background paste only applies when the
 * originating editor session is still active and the whiteboard was not reset or replaced while
 * decoding was in flight.
 */
internal fun shouldApplyBackgroundPaste(
    startGen: Long,
    currentGen: Long,
    startSession: Long,
    currentSession: Long
): Boolean = startSession > NO_EDITOR_SESSION &&
    currentSession == startSession &&
    currentGen == startGen

/**
 * Pure-JVM guard ensuring a pending SAF photo pick only applies while the input view and
 * captured editor session remain active across the engine fence.
 */
internal fun shouldApplyPendingPhotoPick(
    isInputViewActive: Boolean,
    startSession: Long,
    currentSession: Long
): Boolean = isInputViewActive &&
    startSession > NO_EDITOR_SESSION &&
    currentSession == startSession

/**
 * Encapsulates whiteboard export, clipboard image paste, and SAF photo-picker result delivery for
 * [DuoImeService] to keep the IME service lean and lifecycle-safe.
 */
@Suppress("LongParameterList")
internal class SketchImeSessionHelper(
    private val context: Context,
    private val scope: CoroutineScope,
    private val controller: KeyboardController,
    private val sinkProvider: () -> InputSink,
    private val themePresetProvider: () -> DuoThemePreset,
    private val editorContextProvider: () -> EditorContext?,
    private val currentEditorPackageProvider: () -> String?,
    private val currentEditorSessionProvider: () -> Long,
    private val isInputViewActiveProvider: () -> Boolean
) {
    private val appContext: Context = context.applicationContext
    private val exportCoordinator = SketchExportCoordinator(
        platform = AndroidSketchExportPlatform(
            context = appContext,
            cacheManager = SketchCacheManager.forContext(appContext),
            sinkProvider = sinkProvider,
            currentEditorPackageProvider = currentEditorPackageProvider,
            currentEditorSessionProvider = currentEditorSessionProvider
        )
    )
    private var collectorJob: Job? = null

    fun start() {
        if (collectorJob != null) return
        collectorJob = scope.launch {
            SketchPhotoPickerBridge.signals.collect {
                if (isInputViewActiveProvider() && currentEditorSessionProvider() > NO_EDITOR_SESSION) {
                    consumeAndApplyPendingPhotoPick()
                }
            }
        }
    }

    fun onInputViewActive() {
        if (SketchPhotoPickerBridge.hasPending()) {
            scope.launch {
                consumeAndApplyPendingPhotoPick()
            }
        }
    }

    fun onRequestExport(target: SketchExportTarget) {
        val boardState = controller.sketchBoardState
        val snapshot = boardState.exportSnapshot()
        val uiState = controller.uiState.value
        val exportContext = SketchExportContext(
            themePreset = themePresetProvider(),
            effectiveIncognito = uiState.derived.effectiveIncognito,
            sinkCapabilities = sinkProvider().capabilities,
            editorContext = editorContextProvider(),
            editorSessionToken = currentEditorSessionProvider()
        )
        scope.launch {
            val status = exportCoordinator.export(target, snapshot, exportContext) ?: return@launch
            boardState.showStatus(
                code = status,
                isError = status == SketchStatusCode.EXPORT_FAILED
            )
        }
    }

    @Suppress("TooGenericExceptionCaught")
    fun onPasteBackground() {
        val startSession = currentEditorSessionProvider()
        if (startSession <= NO_EDITOR_SESSION) return
        val boardState = controller.sketchBoardState
        val startGen = boardState.boardResetGeneration
        val uri = SketchBackgroundImporter.readClipboardImageUri(appContext)
        if (uri == null) {
            boardState.showStatus(SketchStatusCode.BG_NO_CLIPBOARD_IMAGE)
            return
        }
        scope.launch {
            val bitmap = try {
                withContext(Dispatchers.IO) {
                    SketchBackgroundImporter.decodeBoundedSoftwareBitmap(appContext, uri)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                null
            }
            // Fence behind any in-flight EditorChanged transition so clearAllSilent() completes first.
            runCatching { controller.withActiveEngine { Unit } }
            if (!shouldApplyBackgroundPaste(
                    startGen = startGen,
                    currentGen = boardState.boardResetGeneration,
                    startSession = startSession,
                    currentSession = currentEditorSessionProvider()
                )
            ) {
                return@launch
            }
            if (bitmap != null) {
                boardState.setBackgroundBitmap(bitmap)
                boardState.showStatus(SketchStatusCode.BG_PASTED)
            } else {
                boardState.showStatus(SketchStatusCode.BG_LOAD_FAILED, isError = true)
            }
        }
    }

    fun onPickBackground() {
        val intent = Intent(appContext, SketchPhotoPickerActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        runCatching { appContext.startActivity(intent) }
    }

    fun onDestroy() {
        collectorJob?.cancel()
        collectorJob = null
        SketchPhotoPickerBridge.clear()
    }

    private suspend fun consumeAndApplyPendingPhotoPick() {
        val startSession = currentEditorSessionProvider()
        if (!shouldApplyPendingPhotoPick(isInputViewActiveProvider(), startSession, startSession)) return
        // Fence behind any in-flight EditorChanged transition so clearAllSilent() completes first.
        runCatching { controller.withActiveEngine { Unit } }
        if (!shouldApplyPendingPhotoPick(
                isInputViewActive = isInputViewActiveProvider(),
                startSession = startSession,
                currentSession = currentEditorSessionProvider()
            )
        ) {
            return
        }
        val outcome = SketchPhotoPickerBridge.consumePending() ?: return
        val boardState = controller.sketchBoardState
        when (outcome) {
            is SketchPhotoPickOutcome.Loaded -> {
                controller.openPanel(KeyboardPanel.SKETCH)
                controller.dispatchKeyAction(KeyAction.SetSketchMode(SketchMode.WHITEBOARD))
                boardState.setBackgroundBitmap(outcome.bitmap)
                boardState.showStatus(SketchStatusCode.BG_IMPORTED)
            }
            SketchPhotoPickOutcome.Failed -> {
                boardState.showStatus(SketchStatusCode.BG_LOAD_FAILED, isError = true)
            }
        }
    }
}
