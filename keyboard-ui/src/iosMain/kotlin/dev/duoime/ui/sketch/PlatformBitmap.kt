// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.sketch

import androidx.compose.ui.graphics.ImageBitmap

public actual class PlatformBitmap(
    public val imageBitmap: ImageBitmap
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is PlatformBitmap && imageBitmap == other.imageBitmap)

    override fun hashCode(): Int = imageBitmap.hashCode()

    override fun toString(): String = "PlatformBitmap(${imageBitmap.width}x${imageBitmap.height})"
}

internal actual fun PlatformBitmap.toComposeImageBitmap(): ImageBitmap = imageBitmap

internal actual fun PlatformBitmap.bitmapWidthPx(): Int = imageBitmap.width

internal actual fun PlatformBitmap.bitmapHeightPx(): Int = imageBitmap.height

internal actual fun PlatformBitmap.isBitmapRecycled(): Boolean = false

internal actual fun renderPlatformWhiteboardPngBytes(
    snapshot: SketchExportSnapshot,
    palette: DuoSketchPalette
): ByteArray? = null
