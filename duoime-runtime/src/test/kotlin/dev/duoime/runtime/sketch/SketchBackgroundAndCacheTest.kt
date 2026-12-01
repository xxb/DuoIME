// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.sketch

import android.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SketchBackgroundAndCacheTest {

    @Test
    fun backgroundImporterEnforcesMimeSizingSamplingExifAndStreamCaps() {
        assertTrue(SketchBackgroundImporter.hasAnyImageMime(listOf("image/png")))
        assertTrue(SketchBackgroundImporter.hasAnyImageMime(listOf("text/plain", "IMAGE/WEBP; q=0.9")))
        assertFalse(SketchBackgroundImporter.hasAnyImageMime(listOf("text/plain", "image/", "")))

        assertEquals(800 to 600, SketchBackgroundImporter.computeTargetDecodeSize(800, 600))
        assertEquals(1280 to 640, SketchBackgroundImporter.computeTargetDecodeSize(2560, 1280))
        assertEquals(640 to 1280, SketchBackgroundImporter.computeTargetDecodeSize(1500, 3000))
        assertEquals(1 to 1, SketchBackgroundImporter.computeTargetDecodeSize(0, 100))
        assertEquals(1 to 1, SketchBackgroundImporter.computeTargetDecodeSize(100, 100, maxLongSidePx = 0))

        assertEquals(1, SketchBackgroundImporter.computeSampleSize(1280, 960))
        assertEquals(1, SketchBackgroundImporter.computeSampleSize(2560, 1440))
        assertEquals(2, SketchBackgroundImporter.computeSampleSize(4000, 3000))
        assertEquals(4, SketchBackgroundImporter.computeSampleSize(8000, 6000))
        assertEquals(1, SketchBackgroundImporter.computeSampleSize(0, 100))

        assertTrue(SketchBackgroundImporter.resolveExifOrientation(ExifInterface.ORIENTATION_NORMAL).isIdentity)
        assertTrue(
            SketchBackgroundImporter.resolveExifOrientation(ExifInterface.ORIENTATION_FLIP_HORIZONTAL).flipHorizontal
        )
        assertEquals(
            180f,
            SketchBackgroundImporter.resolveExifOrientation(ExifInterface.ORIENTATION_ROTATE_180).rotationDegrees,
            0.01f
        )
        assertTrue(
            SketchBackgroundImporter.resolveExifOrientation(ExifInterface.ORIENTATION_FLIP_VERTICAL).flipVertical
        )
        val transpose = SketchBackgroundImporter.resolveExifOrientation(ExifInterface.ORIENTATION_TRANSPOSE)
        assertEquals(270f, transpose.rotationDegrees, 0.01f)
        assertTrue(transpose.flipHorizontal)
        assertEquals(
            90f,
            SketchBackgroundImporter.resolveExifOrientation(ExifInterface.ORIENTATION_ROTATE_90).rotationDegrees,
            0.01f
        )
        val transverse = SketchBackgroundImporter.resolveExifOrientation(ExifInterface.ORIENTATION_TRANSVERSE)
        assertEquals(90f, transverse.rotationDegrees, 0.01f)
        assertTrue(transverse.flipHorizontal)
        assertEquals(
            270f,
            SketchBackgroundImporter.resolveExifOrientation(ExifInterface.ORIENTATION_ROTATE_270).rotationDegrees,
            0.01f
        )

        assertNull(
            SketchBackgroundImporter.readBoundedStreamBytes(ByteArrayInputStream(ByteArray(0)), maxBytes = 1024L)
        )
        assertNull(SketchBackgroundImporter.readBoundedStreamBytes(ByteArrayInputStream(byteArrayOf(1)), maxBytes = 0L))
        val okBytes = SketchBackgroundImporter.readBoundedStreamBytes(
            ByteArrayInputStream(ByteArray(1024) { 7 }),
            maxBytes = 1024L
        )
        assertNotNull(okBytes)
        assertEquals(1024, okBytes!!.size)
        assertNull(
            SketchBackgroundImporter.readBoundedStreamBytes(
                ByteArrayInputStream(ByteArray(1025) { 7 }),
                maxBytes = 1024L
            )
        )
        assertNull(SketchBackgroundImporter.decodeBoundedSoftwareBitmap(ByteArray(0)))
        assertNull(SketchBackgroundImporter.extractClipboardImageUri(null))
    }

    @Test
    fun cacheManagerEnforcesFileAndByteCapsAndRevokesPermissionBeforeDelete() {
        val tmpRoot = Files.createTempDirectory("duoime_runtime_sketch_cache").toFile()
        try {
            val dir1 = File(tmpRoot, "count_cap")
            val events = mutableListOf<String>()
            var now = 10_000L
            val mgr1 = SketchCacheManager(
                exportDir = dir1,
                uriForFile = { f -> "content://host.authority/sketch/${f.name}" },
                revokeUriReadPermission = { uri ->
                    val name = uri.substringAfterLast('/')
                    val existed = File(dir1, name).exists()
                    events += "revoke:$name:existed=$existed"
                },
                maxFiles = 3,
                maxTotalBytes = 1024L * 1024L,
                clockMillis = {
                    now += 100L
                    now
                }
            )
            val written = (1..5).map { idx ->
                mgr1.writePng(ByteArray(128) { idx.toByte() }).also { it.file.setLastModified(now) }
            }
            assertEquals(3, dir1.listFiles()?.size)
            assertEquals(2, events.size)
            assertEquals("revoke:${written[0].file.name}:existed=true", events[0])
            assertEquals("revoke:${written[1].file.name}:existed=true", events[1])
            assertFalse(written[0].file.exists())
            assertFalse(written[1].file.exists())
            assertTrue(dir1.listFiles()?.none { it.name.endsWith(".tmp") } == true)

            val dir2 = File(tmpRoot, "byte_cap")
            val byteRevokes = mutableListOf<String>()
            val mgr2 = SketchCacheManager(
                exportDir = dir2,
                uriForFile = { f -> "content://host.authority/sketch/${f.name}" },
                revokeUriReadPermission = { uri ->
                    val name = uri.substringAfterLast('/')
                    assertTrue(File(dir2, name).exists())
                    byteRevokes += name
                },
                maxFiles = 20,
                maxTotalBytes = 1000L,
                clockMillis = {
                    now += 100L
                    now
                }
            )
            val a = mgr2.writePng(ByteArray(400)).also { it.file.setLastModified(1_000L) }
            val b = mgr2.writePng(ByteArray(400)).also { it.file.setLastModified(2_000L) }
            val c = mgr2.writePng(ByteArray(400)).also { it.file.setLastModified(3_000L) }
            assertEquals(listOf(a.file.name), byteRevokes)
            assertFalse(a.file.exists())
            assertTrue(b.file.exists())
            assertTrue(c.file.exists())
            assertTrue(dir2.listFiles()!!.sumOf { it.length() } <= 1000L)
        } finally {
            tmpRoot.deleteRecursively()
        }
    }
}
