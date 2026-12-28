// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.sketch

import androidx.compose.ui.graphics.ImageBitmap
import dev.duoime.core.sketch.SketchStroke

/**
 * Platform bitmap backing whiteboard backgrounds (`android.graphics.Bitmap` on Android via
 * `actual typealias` for 100% binary compatibility; Compose [ImageBitmap] wrapper on iOS).
 */
public expect class PlatformBitmap

/**
 * Creates a [PlatformBitmap] from a Compose [ImageBitmap] uniformly across Android and Apple/iOS.
 *
 * On Android this delegates to `ImageBitmap.asAndroidBitmap()`, so [imageBitmap] must be backed by
 * an `android.graphics.Bitmap` (otherwise Android Compose throws `UnsupportedOperationException`).
 */
public expect fun platformBitmapFromImageBitmap(imageBitmap: ImageBitmap): PlatformBitmap

internal expect fun PlatformBitmap.toComposeImageBitmap(): ImageBitmap

internal expect fun PlatformBitmap.bitmapWidthPx(): Int

internal expect fun PlatformBitmap.bitmapHeightPx(): Int

internal expect fun PlatformBitmap.isBitmapRecycled(): Boolean

internal expect val isPlatformWhiteboardPngExportSupported: Boolean

/**
 * Immutable snapshot captured on the Main thread for off-Main-thread whiteboard PNG export.
 */
public data class SketchExportSnapshot(
    public val strokes: List<SketchStroke>,
    public val backgroundBitmap: PlatformBitmap?,
    public val aspectRatio: Float
) {
    public val isEmpty: Boolean
        get() = strokes.isEmpty() && backgroundBitmap == null
}

/**
 * Compressed PNG output produced off the Main thread by the platform whiteboard exporter.
 */
public class RenderedSketchPng(
    public val pngBytes: ByteArray,
    public val widthPx: Int,
    public val heightPx: Int
)

internal expect fun renderPlatformWhiteboardPngBytes(
    snapshot: SketchExportSnapshot,
    palette: DuoSketchPalette
): ByteArray?
