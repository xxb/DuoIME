// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.sketch

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap

public actual typealias PlatformBitmap = android.graphics.Bitmap

public actual fun platformBitmapFromImageBitmap(imageBitmap: ImageBitmap): PlatformBitmap =
    imageBitmap.asAndroidBitmap()

internal actual fun PlatformBitmap.toComposeImageBitmap(): ImageBitmap = asImageBitmap()

internal actual fun PlatformBitmap.bitmapWidthPx(): Int = width

internal actual fun PlatformBitmap.bitmapHeightPx(): Int = height

internal actual fun PlatformBitmap.isBitmapRecycled(): Boolean = isRecycled

internal actual val isPlatformWhiteboardPngExportSupported: Boolean = true

internal actual fun renderPlatformWhiteboardPngBytes(
    snapshot: SketchExportSnapshot,
    palette: DuoSketchPalette
): ByteArray? = SketchBitmapExporter.renderWhiteboardPngBytes(snapshot, palette)
