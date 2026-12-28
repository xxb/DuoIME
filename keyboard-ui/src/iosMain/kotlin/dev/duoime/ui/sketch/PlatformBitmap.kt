// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.sketch

import androidx.compose.ui.graphics.ImageBitmap

public actual class PlatformBitmap internal constructor(
    internal val imageBitmap: ImageBitmap
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is PlatformBitmap && imageBitmap == other.imageBitmap)

    override fun hashCode(): Int = imageBitmap.hashCode()

    override fun toString(): String = "PlatformBitmap(${imageBitmap.width}x${imageBitmap.height})"
}

public actual fun platformBitmapFromImageBitmap(imageBitmap: ImageBitmap): PlatformBitmap = PlatformBitmap(imageBitmap)

internal actual fun PlatformBitmap.toComposeImageBitmap(): ImageBitmap = imageBitmap

internal actual fun PlatformBitmap.bitmapWidthPx(): Int = imageBitmap.width

internal actual fun PlatformBitmap.bitmapHeightPx(): Int = imageBitmap.height

internal actual fun PlatformBitmap.isBitmapRecycled(): Boolean = false

internal actual val isPlatformWhiteboardPngExportSupported: Boolean = false

internal actual fun renderPlatformWhiteboardPngBytes(
    snapshot: SketchExportSnapshot,
    palette: DuoSketchPalette
): ByteArray? = null
