// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.sketch

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/**
 * Pure-Android framework-only background image decode, EXIF orientation, and bounded sampling
 * helpers for the DuoIME whiteboard.
 *
 * - Zero permissions, zero Activity components, zero `FileProvider`.
 * - Reads clipboard image URIs without launching any Activity.
 * - Enforces a `<= 32 MiB` stream read cap before decoding.
 * - Decodes EXIF-oriented, `<= 1280px` long-side software [Bitmap]s (`ImageDecoder` on API 28+,
 *   `BitmapFactory` + `android.media.ExifInterface` on API 26–27).
 */
public object SketchBackgroundImporter {
    public const val MAX_BACKGROUND_DIM_PX: Int = 1280
    public const val MAX_IMAGE_STREAM_BYTES: Long = 32L * 1024L * 1024L
    private const val STREAM_BUFFER_BYTES: Int = 16 * 1024

    public data class ExifOrientationOp(
        public val rotationDegrees: Float = 0f,
        public val flipHorizontal: Boolean = false,
        public val flipVertical: Boolean = false
    ) {
        public val isIdentity: Boolean
            get() = rotationDegrees == 0f && !flipHorizontal && !flipVertical
    }

    public fun hasAnyImageMime(mimeTypes: List<String>): Boolean = mimeTypes.any { raw ->
        val base = raw.substringBefore(';').trim().lowercase()
        base.startsWith("image/") && base.length > "image/".length
    }

    public fun computeTargetDecodeSize(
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

    public fun computeSampleSize(srcWidth: Int, srcHeight: Int, maxLongSidePx: Int = MAX_BACKGROUND_DIM_PX): Int {
        if (srcWidth <= 0 || srcHeight <= 0 || maxLongSidePx <= 0) return 1
        var sample = 1
        while (maxOf(srcWidth / sample, srcHeight / sample) > maxLongSidePx * 2) {
            sample *= 2
        }
        return sample.coerceAtLeast(1)
    }

    @SuppressLint("ExifInterface")
    public fun resolveExifOrientation(orientation: Int): ExifOrientationOp = when (orientation) {
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> ExifOrientationOp(flipHorizontal = true)
        ExifInterface.ORIENTATION_ROTATE_180 -> ExifOrientationOp(rotationDegrees = 180f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> ExifOrientationOp(flipVertical = true)
        ExifInterface.ORIENTATION_TRANSPOSE -> ExifOrientationOp(rotationDegrees = 270f, flipHorizontal = true)
        ExifInterface.ORIENTATION_ROTATE_90 -> ExifOrientationOp(rotationDegrees = 90f)
        ExifInterface.ORIENTATION_TRANSVERSE -> ExifOrientationOp(rotationDegrees = 90f, flipHorizontal = true)
        ExifInterface.ORIENTATION_ROTATE_270 -> ExifOrientationOp(rotationDegrees = 270f)
        else -> ExifOrientationOp()
    }

    public fun readBoundedStreamBytes(input: InputStream, maxBytes: Long = MAX_IMAGE_STREAM_BYTES): ByteArray? {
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
    public fun readClipboardImageUri(context: Context): Uri? {
        val appContext = context.applicationContext ?: context
        val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
        return try {
            extractClipboardImageUri(cm.primaryClip) { uri -> appContext.contentResolver.getType(uri) }
        } catch (_: Throwable) {
            null
        }
    }

    public fun extractClipboardImageUri(clip: ClipData?, mimeResolver: (Uri) -> String? = { null }): Uri? {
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
    public fun decodeBoundedSoftwareBitmap(
        context: Context,
        uri: Uri,
        maxLongSidePx: Int = MAX_BACKGROUND_DIM_PX,
        maxStreamBytes: Long = MAX_IMAGE_STREAM_BYTES
    ): Bitmap? {
        val appContext = context.applicationContext ?: context
        val bytes = try {
            appContext.contentResolver.openInputStream(uri)?.use { stream ->
                readBoundedStreamBytes(stream, maxStreamBytes)
            }
        } catch (_: Throwable) {
            null
        } ?: return null

        return decodeBoundedSoftwareBitmap(bytes, maxLongSidePx)
    }

    @Suppress("TooGenericExceptionCaught")
    public fun decodeBoundedSoftwareBitmap(bytes: ByteArray, maxLongSidePx: Int = MAX_BACKGROUND_DIM_PX): Bitmap? {
        if (bytes.isEmpty() || maxLongSidePx <= 0) return null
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
