// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.ime

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PersistableBundle
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import dev.duoime.app.clipboard.EXTRA_IS_SENSITIVE_COMPAT
import dev.duoime.core.engine.InputSink
import dev.duoime.core.model.EditorContext
import dev.duoime.core.model.SinkCapabilities
import dev.duoime.core.sketch.SketchExportTarget
import dev.duoime.core.sketch.SketchMimeMatcher
import dev.duoime.core.sketch.SketchStatusCode
import dev.duoime.ui.sketch.RenderedSketchPng
import dev.duoime.ui.sketch.SketchBitmapExporter
import dev.duoime.ui.sketch.SketchExportSnapshot
import dev.duoime.ui.theme.DuoThemePreset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class SketchExportContext(
    val themePreset: DuoThemePreset,
    val effectiveIncognito: Boolean,
    val sinkCapabilities: SinkCapabilities,
    val editorContext: EditorContext?
)

/**
 * Pure-JVM testable platform boundary for [SketchExportCoordinator].
 */
internal interface SketchExportPlatform {
    val sdkInt: Int

    fun renderPng(snapshot: SketchExportSnapshot, themePreset: DuoThemePreset): RenderedSketchPng?

    fun writeCachePng(pngBytes: ByteArray): CachedSketchPng

    fun currentEditorPackageName(): String?

    fun commitImageToSink(uri: String, mime: String, label: String): Boolean

    fun grantReadUriPermission(targetPackage: String, uri: String)

    fun sendHostImageCommand(commandId: String, jsonPayload: String): Boolean

    fun copyImageUriToClipboard(uri: String, label: String, isSensitive: Boolean): Boolean

    fun savePngToGalleryApi29Plus(pngBytes: ByteArray, displayName: String): Boolean

    fun launchShareIntentApi26To28(uri: String, mime: String): Boolean
}

internal fun buildSketchImageUriPayload(uri: String, mime: String, width: Int, height: Int): String = buildJsonObject {
    put("uri", uri)
    put("mime", mime)
    put("width", width)
    put("height", height)
}.toString()

/**
 * Single-flight whiteboard PNG export coordinator handling:
 * 1. `COMMIT_CONTENT`: `InputConnectionCompat.commitContent` -> `dev.duoime.ext.v1`
 *    `sketch_image_uri` (with Main-thread TOCTOU package check and read-only URI grant) ->
 *    Decision `4A` clipboard fallback (`EXPORT_COPIED_FALLBACK`).
 * 2. `CLIPBOARD_PNG`: `ClipData.newUri` with API 33+ `EXTRA_IS_SENSITIVE` when incognito.
 * 3. `SAVE_GALLERY`: zero-permission `MediaStore` (`Pictures/DuoIME`, `IS_PENDING`) on API 29+,
 *    or zero-permission `ACTION_SEND` chooser on API 26–28 (`EXPORT_SHARED`).
 */
internal class SketchExportCoordinator(
    private val platform: SketchExportPlatform,
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val clockMillis: () -> Long = System::currentTimeMillis
) {
    private val exportMutex = Mutex()

    @Suppress("TooGenericExceptionCaught")
    suspend fun export(
        target: SketchExportTarget,
        snapshot: SketchExportSnapshot,
        context: SketchExportContext
    ): SketchStatusCode? {
        if (snapshot.isEmpty) return SketchStatusCode.EXPORT_EMPTY
        if (!exportMutex.tryLock()) return null
        return try {
            val rendered = withContext(computeDispatcher) {
                platform.renderPng(snapshot, context.themePreset)
            } ?: return SketchStatusCode.EXPORT_EMPTY

            when (target) {
                SketchExportTarget.COMMIT_CONTENT -> exportCommitContent(rendered, context)
                SketchExportTarget.CLIPBOARD_PNG -> exportClipboardPng(rendered, context)
                SketchExportTarget.SAVE_GALLERY -> exportGalleryOrShare(rendered)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            SketchStatusCode.EXPORT_FAILED
        } finally {
            exportMutex.unlock()
        }
    }

    private suspend fun exportCommitContent(
        rendered: RenderedSketchPng,
        context: SketchExportContext
    ): SketchStatusCode {
        val cached = withContext(ioDispatcher) { platform.writeCachePng(rendered.pngBytes) }
        return withContext(mainDispatcher) {
            val expectedPkg = context.editorContext?.packageName?.takeIf { it.isNotBlank() }
            val livePkg = platform.currentEditorPackageName()

            val supportsCommitContent = SketchMimeMatcher.acceptsImageMime(
                declaredMimes = context.sinkCapabilities.imageMimeTypes,
                targetMime = MIME_PNG
            )
            if (supportsCommitContent && (expectedPkg == null || livePkg == null || livePkg == expectedPkg)) {
                if (platform.commitImageToSink(cached.contentUri, MIME_PNG, SKETCH_CLIP_LABEL)) {
                    return@withContext SketchStatusCode.EXPORT_SENT
                }
            }

            val supportsExtension = expectedPkg != null && SketchMimeMatcher.acceptsImageMime(
                declaredMimes = context.editorContext?.extension?.acceptImageMimes.orEmpty(),
                targetMime = MIME_PNG
            )
            if (supportsExtension && livePkg == expectedPkg) {
                platform.grantReadUriPermission(expectedPkg, cached.contentUri)
                val payload = buildSketchImageUriPayload(
                    uri = cached.contentUri,
                    mime = MIME_PNG,
                    width = rendered.widthPx,
                    height = rendered.heightPx
                )
                if (platform.sendHostImageCommand(EXT_CMD_SKETCH_IMAGE_URI, payload)) {
                    return@withContext SketchStatusCode.EXPORT_SENT
                }
            }

            val copied = platform.copyImageUriToClipboard(
                uri = cached.contentUri,
                label = SKETCH_CLIP_LABEL,
                isSensitive = context.effectiveIncognito
            )
            if (copied) SketchStatusCode.EXPORT_COPIED_FALLBACK else SketchStatusCode.EXPORT_FAILED
        }
    }

    private suspend fun exportClipboardPng(
        rendered: RenderedSketchPng,
        context: SketchExportContext
    ): SketchStatusCode {
        val cached = withContext(ioDispatcher) { platform.writeCachePng(rendered.pngBytes) }
        val copied = withContext(mainDispatcher) {
            platform.copyImageUriToClipboard(
                uri = cached.contentUri,
                label = SKETCH_CLIP_LABEL,
                isSensitive = context.effectiveIncognito
            )
        }
        return if (copied) SketchStatusCode.EXPORT_COPIED else SketchStatusCode.EXPORT_FAILED
    }

    private suspend fun exportGalleryOrShare(rendered: RenderedSketchPng): SketchStatusCode {
        if (platform.sdkInt >= Build.VERSION_CODES.Q) {
            val displayName = "DuoIME_${clockMillis()}.png"
            val saved = withContext(ioDispatcher) {
                platform.savePngToGalleryApi29Plus(rendered.pngBytes, displayName)
            }
            return if (saved) SketchStatusCode.EXPORT_SAVED_GALLERY else SketchStatusCode.EXPORT_FAILED
        }
        val cached = withContext(ioDispatcher) { platform.writeCachePng(rendered.pngBytes) }
        val shared = withContext(mainDispatcher) {
            platform.launchShareIntentApi26To28(cached.contentUri, MIME_PNG)
        }
        return if (shared) SketchStatusCode.EXPORT_SHARED else SketchStatusCode.EXPORT_FAILED
    }

    companion object {
        const val MIME_PNG: String = "image/png"
        const val SKETCH_CLIP_LABEL: String = "DuoIME Sketch"
        const val EXT_CMD_SKETCH_IMAGE_URI: String = "sketch_image_uri"
    }
}

/**
 * Production Android implementation of [SketchExportPlatform] for [DuoImeService].
 */
internal class AndroidSketchExportPlatform(
    private val context: Context,
    private val cacheManager: SketchCacheManager,
    private val sinkProvider: () -> InputSink,
    private val currentEditorPackageProvider: () -> String?
) : SketchExportPlatform {
    private val appContext: Context = context.applicationContext

    override val sdkInt: Int
        get() = Build.VERSION.SDK_INT

    override fun renderPng(snapshot: SketchExportSnapshot, themePreset: DuoThemePreset): RenderedSketchPng? =
        SketchBitmapExporter.renderWhiteboardPng(snapshot, themePreset)

    override fun writeCachePng(pngBytes: ByteArray): CachedSketchPng = cacheManager.writePng(pngBytes)

    override fun currentEditorPackageName(): String? = currentEditorPackageProvider()

    override fun commitImageToSink(uri: String, mime: String, label: String): Boolean =
        sinkProvider().commitImage(uri, mime, label)

    override fun grantReadUriPermission(targetPackage: String, uri: String) {
        appContext.grantUriPermission(
            targetPackage,
            Uri.parse(uri),
            Intent.FLAG_GRANT_READ_URI_PERMISSION
        )
    }

    override fun sendHostImageCommand(commandId: String, jsonPayload: String): Boolean =
        sinkProvider().sendHostCommand(commandId, jsonPayload)

    @Suppress("TooGenericExceptionCaught")
    override fun copyImageUriToClipboard(uri: String, label: String, isSensitive: Boolean): Boolean {
        val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        return try {
            val clip = ClipData.newUri(appContext.contentResolver, label, Uri.parse(uri))
            if (isSensitive) {
                clip.description.extras = createSensitiveClipExtras()
            }
            cm.setPrimaryClip(clip)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun createSensitiveClipExtras(): PersistableBundle = PersistableBundle().apply {
        putBoolean(EXTRA_IS_SENSITIVE_COMPAT, true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }

    override fun savePngToGalleryApi29Plus(pngBytes: ByteArray, displayName: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return insertGalleryImageApi29Plus(pngBytes, displayName)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    @Suppress("TooGenericExceptionCaught")
    private fun insertGalleryImageApi29Plus(pngBytes: ByteArray, displayName: String): Boolean {
        val resolver = appContext.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, SketchExportCoordinator.MIME_PNG)
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/DuoIME")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val itemUri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
        return try {
            resolver.openOutputStream(itemUri)?.use { out ->
                out.write(pngBytes)
                out.flush()
            } ?: throw IllegalStateException("Unable to open MediaStore output stream")
            val publishValues = ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }
            resolver.update(itemUri, publishValues, null, null)
            true
        } catch (_: Throwable) {
            runCatching { resolver.delete(itemUri, null, null) }
            false
        }
    }

    @Suppress("TooGenericExceptionCaught")
    override fun launchShareIntentApi26To28(uri: String, mime: String): Boolean = try {
        val parsed = Uri.parse(uri)
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, parsed)
            clipData = ClipData.newRawUri(SketchExportCoordinator.SKETCH_CLIP_LABEL, parsed)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(sendIntent, null).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        appContext.startActivity(chooser)
        true
    } catch (_: Throwable) {
        false
    }
}
